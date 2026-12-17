package app.vidgrab

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Downloads one file into [file], keeping what's there so a paused or failed download continues instead of
 * starting over. Big files from servers that hand out byte ranges come down over several connections at once.
 */
object Fetch {
    /** Smaller files gain little from extra connections. */
    const val PARALLEL_MIN = 8L * 1024 * 1024
    const val PARTS = 4

    class Part(val start: Long, val end: Long, @Volatile var done: Long) {
        val length get() = end - start + 1
        val finished get() = done >= length
    }

    /** Splits [total] bytes into [n] neighbouring ranges (inclusive ends) that cover it exactly. */
    fun split(total: Long, n: Int): List<Part> {
        val count = if (total < n) maxOf(1L, total).toInt() else maxOf(1, n)
        val size = total / count
        return (0 until count).map { i ->
            val start = i * size
            val end = if (i == count - 1) total - 1 else start + size - 1
            Part(start, end, 0)
        }
    }

    fun stateFile(file: File) = File(file.path + ".state")

    fun encode(total: Long, parts: List<Part>): String = JSONObject().put("total", total)
        .put("parts", JSONArray().apply { parts.forEach { put(JSONArray().put(it.start).put(it.end).put(it.done)) } }).toString()

    fun decode(text: String): Pair<Long, List<Part>>? = runCatching {
        val o = JSONObject(text)
        val a = o.getJSONArray("parts")
        o.getLong("total") to (0 until a.length()).map { val p = a.getJSONArray(it); Part(p.getLong(0), p.getLong(1), p.getLong(2)) }
    }.getOrNull()

    /** Thrown inside a part when the server ignores byte ranges: the whole file is then fetched in one go. */
    class NoRanges : IOException("The server doesn't send parts of files")

    /**
     * Fetches [url] into [file] and returns the number of bytes. [first] is an already open answer for the
     * whole file (it is closed if not needed). [onBytes] gets (bytes so far, total or -1).
     */
    fun toFile(
        http: Http, url: String, file: File, first: Http.Response?, firstStream: InputStream?,
        onBytes: (Long, Long) -> Unit, cancelled: () -> Boolean, parts: Int = PARTS,
    ): Long {
        val state = stateFile(file)
        // Several parts were under way: carry on with them.
        decode(state.takeIf { it.exists() }?.readText().orEmpty())?.let { (total, saved) ->
            first?.close()
            try {
                return parallel(http, url, file, total, saved, onBytes, cancelled)
            } catch (e: NoRanges) {
                state.delete(); file.delete()
                return single(http, url, file, null, null, onBytes, cancelled)
            }
        }
        // One stream was under way: ask for the rest.
        if (file.exists() && file.length() > 0) {
            first?.close()
            val have = file.length()
            val rest = runCatching { http.openFrom(url, have) }.getOrNull()
            if (rest != null && rest.conn.responseCode == 206) {
                val total = rest.conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull() ?: -1
                return single(http, url, file, rest, rest.stream, onBytes, cancelled, startAt = have, total = total)
            }
            rest?.close()
            DebugLog.log("Can't continue ${DebugLog.clean(url)} from ${have} bytes: starting again")
            file.delete()
        }
        val resp = first ?: http.open(url)
        val total = resp.length
        val ranges = resp.conn.getHeaderField("Accept-Ranges")?.contains("bytes", ignoreCase = true) == true
        if (total >= PARALLEL_MIN && ranges && parts > 1) {
            resp.close()
            val list = split(total, parts)
            RandomAccessFile(file, "rw").use { it.setLength(total) }
            state.writeText(encode(total, list))
            DebugLog.log("Fetching ${total / 1_048_576} MB in ${list.size} parts")
            try {
                return parallel(http, url, file, total, list, onBytes, cancelled)
            } catch (e: NoRanges) {
                DebugLog.log("Parts refused: fetching in one go")
                state.delete(); file.delete()
                return single(http, url, file, null, null, onBytes, cancelled)
            }
        }
        return single(http, url, file, resp, if (resp === first) firstStream ?: resp.stream else resp.stream, onBytes, cancelled, total = total)
    }

    private fun single(
        http: Http, url: String, file: File, resp: Http.Response?, stream: InputStream?,
        onBytes: (Long, Long) -> Unit, cancelled: () -> Boolean, startAt: Long = 0, total: Long = -1,
    ): Long {
        val r = resp ?: http.open(url)
        val all = if (resp == null) r.length else total
        FileOutputStream(file, startAt > 0).buffered(256 * 1024).use { out ->
            return startAt + downloadResumable(http, url, out, { b -> onBytes(startAt + b, all) }, cancelled, r, stream ?: r.stream, startAt = startAt)
        }
    }

    private fun parallel(
        http: Http, url: String, file: File, total: Long, parts: List<Part>,
        onBytes: (Long, Long) -> Unit, cancelled: () -> Boolean,
    ): Long {
        val state = stateFile(file)
        val failure = AtomicReference<Throwable?>(null)
        val stop = { cancelled() || failure.get() != null }
        val pool = Executors.newFixedThreadPool(parts.size)
        try {
            val jobs: List<Future<*>> = parts.filter { !it.finished }.map { p ->
                pool.submit {
                    try { fetchPart(http, url, file, p, stop) } catch (t: Throwable) { failure.compareAndSet(null, t) }
                }
            }
            var lastSave = 0L
            while (jobs.any { !it.isDone }) {
                Thread.sleep(250)
                onBytes(parts.sumOf { it.done }, total)
                val now = System.currentTimeMillis()
                if (now - lastSave > 2000) { lastSave = now; state.writeText(encode(total, parts)) }
            }
            state.writeText(encode(total, parts))
            failure.get()?.let { throw it }
            if (cancelled()) throw CancelledException()
            if (parts.any { !it.finished }) throw IOException("Download stopped early")
        } finally {
            pool.shutdownNow()
            pool.awaitTermination(5, TimeUnit.SECONDS)
        }
        state.delete()
        onBytes(total, total)
        return total
    }

    /** One part: asks for its range from where it stopped, and tries again a few times if the connection drops. */
    private fun fetchPart(http: Http, url: String, file: File, p: Part, stop: () -> Boolean) {
        var tries = 0
        val buf = ByteArray(128 * 1024)
        while (!p.finished) {
            if (stop()) return
            try {
                val from = p.start + p.done
                val r = http.open(url, ByteRange(p.end - from + 1, from))
                try {
                    if (r.conn.responseCode != 206) throw NoRanges()
                    RandomAccessFile(file, "rw").use { raf ->
                        raf.seek(from)
                        val input = r.stream
                        while (!p.finished) {
                            if (stop()) return
                            val n = input.read(buf, 0, minOf(buf.size.toLong(), p.length - p.done).toInt())
                            if (n < 0) break
                            raf.write(buf, 0, n)
                            p.done += n
                        }
                    }
                } finally {
                    r.close()
                }
                if (!p.finished) throw IOException("Connection closed early")
            } catch (e: NoRanges) {
                throw e
            } catch (e: IOException) {
                if (++tries > 6) throw e
                Thread.sleep(1000L * tries)
            }
        }
    }
}
