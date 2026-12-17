package app.vidgrab

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/* ------------------------------------------------------------------------- */
/*  Playlist model + parser (pure Kotlin, unit-tested on the JVM)             */
/* ------------------------------------------------------------------------- */

data class ByteRange(val length: Long, val offset: Long)

data class HlsKey(val method: String, val uri: String?, val iv: ByteArray?)

data class Segment(
    val uri: String,
    val duration: Double,
    val sequence: Long,
    val key: HlsKey?,
    val byteRange: ByteRange?,
)

data class Variant(
    val uri: String,
    val bandwidth: Long,
    val resolution: String?,
    val audioGroup: String?,
) {
    val height: Int get() = resolution?.substringAfter('x', "")?.toIntOrNull() ?: 0
    val pixels: Long
        get() {
            val p = resolution?.split('x') ?: return 0
            return (p.getOrNull(0)?.toLongOrNull() ?: 0) * (p.getOrNull(1)?.toLongOrNull() ?: 0)
        }

    fun label(): String {
        val q = if (height > 0) "${height}p" else resolution ?: "Unknown quality"
        val mbps = if (bandwidth > 0) String.format(java.util.Locale.US, " · %.1f Mbps", bandwidth / 1_000_000.0) else ""
        return q + mbps
    }
}

data class Rendition(
    val type: String,
    val groupId: String?,
    val name: String?,
    val uri: String?,
    val isDefault: Boolean,
    val language: String? = null,
)

sealed class Playlist {
    data class Master(val variants: List<Variant>, val renditions: List<Rendition>) : Playlist() {
        fun best(): Variant? = variants.maxWithOrNull(compareBy<Variant>({ it.pixels }, { it.bandwidth }))

        /** Separate audio playlist for a variant, if the stream keeps audio apart from video. */
        fun audioFor(v: Variant): Rendition? {
            val group = v.audioGroup ?: return null
            val cands = renditions.filter { it.type == "AUDIO" && it.groupId == group && it.uri != null }
            return cands.firstOrNull { it.isDefault } ?: cands.firstOrNull()
        }

        /** Subtitle playlists (WebVTT), one per language. */
        fun subtitles(): List<Rendition> = renditions.filter { it.type == "SUBTITLES" && it.uri != null }.distinctBy { it.uri }
    }

    data class Media(
        val segments: List<Segment>,
        val initUri: String?,
        val initRange: ByteRange?,
        val ended: Boolean,
    ) : Playlist()
}

object HlsParser {
    private val ATTR = Regex("""([A-Z0-9-]+)=("[^"]*"|[^,]*)""")

    fun isPlaylist(text: String): Boolean = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t').startsWith("#EXTM3U")

    fun attrs(s: String): Map<String, String> =
        ATTR.findAll(s).associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }

    fun resolve(base: String, uri: String): String = URL(URL(base), uri.trim()).toString()

    private fun parseRange(s: String, previousEnd: Long): ByteRange {
        val parts = s.trim().split('@')
        val len = parts[0].trim().toLong()
        val off = parts.getOrNull(1)?.trim()?.toLong() ?: previousEnd
        return ByteRange(len, off)
    }

    private fun parseIv(s: String?): ByteArray? {
        if (s.isNullOrBlank()) return null
        val hex = s.removePrefix("0x").removePrefix("0X").padStart(32, '0')
        return ByteArray(16) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
    }

    fun parse(text: String, baseUrl: String): Playlist {
        require(isPlaylist(text)) { "Not an HLS playlist" }
        val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }

        if (lines.any { it.startsWith("#EXT-X-STREAM-INF") }) {
            val variants = mutableListOf<Variant>()
            val renditions = mutableListOf<Rendition>()
            var pending: Map<String, String>? = null
            for (line in lines) {
                when {
                    line.startsWith("#EXT-X-STREAM-INF:") -> pending = attrs(line.substringAfter(':'))
                    line.startsWith("#EXT-X-MEDIA:") -> {
                        val a = attrs(line.substringAfter(':'))
                        renditions += Rendition(
                            type = a["TYPE"] ?: "",
                            groupId = a["GROUP-ID"],
                            name = a["NAME"],
                            uri = a["URI"]?.let { resolve(baseUrl, it) },
                            isDefault = a["DEFAULT"].equals("YES", ignoreCase = true),
                            language = a["LANGUAGE"],
                        )
                    }
                    line.startsWith("#") -> Unit
                    pending != null -> {
                        val a = pending!!
                        variants += Variant(
                            uri = resolve(baseUrl, line),
                            bandwidth = (a["AVERAGE-BANDWIDTH"] ?: a["BANDWIDTH"])?.toLongOrNull() ?: 0,
                            resolution = a["RESOLUTION"],
                            audioGroup = a["AUDIO"],
                        )
                        pending = null
                    }
                }
            }
            return Playlist.Master(variants, renditions)
        }

        val segments = mutableListOf<Segment>()
        var mediaSeq = 0L
        var key: HlsKey? = null
        var duration = 0.0
        var range: ByteRange? = null
        var lastEnd = 0L
        var initUri: String? = null
        var initRange: ByteRange? = null
        var ended = false
        for (line in lines) {
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> mediaSeq = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-KEY:") -> {
                    val a = attrs(line.substringAfter(':'))
                    val method = a["METHOD"] ?: "NONE"
                    key = if (method == "NONE") null else HlsKey(method, a["URI"]?.let { resolve(baseUrl, it) }, parseIv(a["IV"]))
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val a = attrs(line.substringAfter(':'))
                    initUri = a["URI"]?.let { resolve(baseUrl, it) }
                    initRange = a["BYTERANGE"]?.let { parseRange(it, 0) }
                }
                line.startsWith("#EXTINF:") -> duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-BYTERANGE:") -> range = parseRange(line.substringAfter(':'), lastEnd)
                line.startsWith("#EXT-X-ENDLIST") -> ended = true
                line.startsWith("#") -> Unit
                else -> {
                    val r = range
                    segments += Segment(resolve(baseUrl, line), duration, mediaSeq + segments.size, key, r)
                    if (r != null) lastEnd = r.offset + r.length
                    range = null
                    duration = 0.0
                }
            }
        }
        return Playlist.Media(segments, initUri, initRange, ended)
    }
}

/* ------------------------------------------------------------------------- */
/*  HTTP with the browser's headers (Referer, User-Agent, Cookie, ...)        */
/* ------------------------------------------------------------------------- */

class CancelledException : IOException("Cancelled")

class Http(private val headers: Map<String, String>) {

    class Response(val conn: HttpURLConnection, val finalUrl: String) {
        val length: Long get() = conn.contentLengthLong
        val contentType: String? get() = conn.contentType
        val stream: InputStream get() = conn.inputStream
        fun close() = conn.disconnect()
    }

    fun open(url: String, range: ByteRange? = null): Response =
        openWith(url, range?.let { "bytes=${it.offset}-${it.offset + it.length - 1}" })

    /** Continues a download from [offset] to the end of the file. */
    fun openFrom(url: String, offset: Long): Response = openWith(url, "bytes=$offset-")

    private fun openWith(url: String, rangeHeader: String?): Response {
        var current = url
        repeat(8) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 20_000
            c.readTimeout = 30_000
            for ((k, v) in headers) c.setRequestProperty(k, v)
            if (rangeHeader != null) c.setRequestProperty("Range", rangeHeader)
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location") ?: throw IOException("Redirect without Location")
                c.disconnect()
                current = URL(URL(current), loc).toString()
                return@repeat
            }
            if (code >= 400) {
                c.disconnect()
                throw IOException("Server answered HTTP $code")
            }
            return Response(c, current)
        }
        throw IOException("Too many redirects")
    }

    fun text(url: String): Pair<String, String> {
        val r = open(url)
        try {
            return r.stream.readBytes().toString(Charsets.UTF_8) to r.finalUrl
        } finally {
            r.close()
        }
    }

    fun bytes(url: String, range: ByteRange? = null, retries: Int = 4): ByteArray {
        var last: IOException? = null
        repeat(retries) { attempt ->
            try {
                val r = open(url, range)
                try {
                    val data = r.stream.readBytes()
                    // Server ignored the Range header: cut the part we need ourselves.
                    if (range != null && r.conn.responseCode == 200 && data.size.toLong() > range.length) {
                        return data.copyOfRange(range.offset.toInt(), (range.offset + range.length).toInt())
                    }
                    return data
                } finally {
                    r.close()
                }
            } catch (e: IOException) {
                last = e
                if (attempt < retries - 1) Thread.sleep(1000L * (attempt + 1))
            }
        }
        throw last ?: IOException("Download failed")
    }
}

/* ------------------------------------------------------------------------- */
/*  HLS downloader: writes every segment, in order, into one stream           */
/* ------------------------------------------------------------------------- */

enum class Container(val ext: String, val mime: String) {
    TS("ts", "video/mp2t"),
    MP4("mp4", "video/mp4"),
    AAC("aac", "audio/aac"),
    M4A("m4a", "audio/mp4"),
    WEBM("webm", "video/webm"),
}

class HlsDownloader(private val http: Http) {

    fun interface Progress {
        fun update(done: Int, total: Int, bytes: Long)
    }

    /** Downloads [playlistUrl] (master or media playlist) into [out]. Returns the container detected. */
    fun download(
        playlistUrl: String,
        out: OutputStream,
        progress: Progress,
        cancelled: () -> Boolean,
    ): Container {
        val (text, finalUrl) = http.text(playlistUrl)
        val media = when (val pl = HlsParser.parse(text, finalUrl)) {
            is Playlist.Media -> pl
            is Playlist.Master -> {
                val best = pl.best() ?: throw IOException("Playlist lists no streams")
                val (t2, u2) = http.text(best.uri)
                HlsParser.parse(t2, u2) as? Playlist.Media ?: throw IOException("Unexpected nested playlist")
            }
        }
        if (media.segments.isEmpty()) throw IOException("Playlist has no segments")

        // Fetch each distinct key once, up front, so parallel workers only read the map.
        val keys = HashMap<String, ByteArray>()
        for (seg in media.segments) {
            val key = seg.key ?: continue
            if (!key.method.equals("AES-128", ignoreCase = true)) {
                throw IOException("This stream uses ${key.method} encryption, which is not supported")
            }
            val keyUri = key.uri ?: throw IOException("Encrypted stream without key URI")
            if (keyUri !in keys) keys[keyUri] = http.bytes(keyUri)
        }
        var bytes = 0L
        var container: Container? = if (media.initUri != null) Container.MP4 else null

        media.initUri?.let {
            val init = http.bytes(it, media.initRange)
            out.write(init)
            bytes += init.size
        }

        val segs = media.segments
        fetchOrdered(segs.size, PARALLEL, cancelled, { i ->
            val seg = segs[i]
            val data = http.bytes(seg.uri, seg.byteRange, retries = 5)
            val key = seg.key
            if (key == null) data else decrypt(data, keys.getValue(key.uri!!), key.iv ?: sequenceIv(seg.sequence))
        }) { i, data ->
            if (container == null) container = sniff(data)
            out.write(data)
            bytes += data.size
            progress.update(i + 1, segs.size, bytes)
        }
        out.flush()
        return container ?: Container.TS
    }

    companion object {
        fun sequenceIv(seq: Long): ByteArray {
            val iv = ByteArray(16)
            for (i in 0 until 8) iv[15 - i] = (seq ushr (8 * i)).toByte()
            return iv
        }

        fun decrypt(data: ByteArray, key: ByteArray, iv: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
            return c.doFinal(data)
        }

        fun sniff(d: ByteArray): Container {
            if (d.isNotEmpty() && d[0] == 0x47.toByte()) return Container.TS
            if (d.size >= 8) {
                val box = String(d, 4, 4, Charsets.ISO_8859_1)
                if (box == "ftyp" || box == "styp" || box == "moof" || box == "sidx") return Container.MP4
            }
            if (d.size >= 3 && String(d, 0, 3, Charsets.ISO_8859_1) == "ID3") return Container.AAC
            if (d.size >= 2 && d[0] == 0xFF.toByte() && (d[1].toInt() and 0xF0) == 0xF0) return Container.AAC
            return Container.TS
        }
    }
}

/** How many pieces of a stream are fetched at once: faster, still gentle on the server. */
const val PARALLEL = 3

/**
 * Fetches [count] items with [workers] threads but hands them to [sink] strictly in order,
 * keeping only a small window in memory.
 */
fun fetchOrdered(
    count: Int,
    workers: Int,
    cancelled: () -> Boolean,
    fetch: (Int) -> ByteArray,
    sink: (Int, ByteArray) -> Unit,
) {
    val pool = Executors.newFixedThreadPool(workers)
    try {
        val window = ArrayDeque<Future<ByteArray>>()
        var next = 0
        fun fill() {
            while (next < count && window.size < workers * 2) {
                val i = next++
                window.addLast(pool.submit(Callable { if (cancelled()) throw CancelledException(); fetch(i) }))
            }
        }
        fill()
        for (i in 0 until count) {
            if (cancelled()) throw CancelledException()
            val data = try {
                window.removeFirst().get()
            } catch (e: ExecutionException) {
                throw (e.cause as? IOException) ?: IOException(e.cause?.message ?: "Download failed", e.cause)
            }
            sink(i, data)
            fill()
        }
    } finally {
        pool.shutdownNow()
    }
}

/**
 * Downloads a whole file, picking up where it stopped if the connection drops
 * (as long as the server supports byte ranges). [first] may be an already open response.
 */
fun downloadResumable(
    http: Http,
    url: String,
    out: OutputStream,
    onBytes: (Long) -> Unit,
    cancelled: () -> Boolean,
    first: Http.Response? = null,
    firstStream: InputStream? = null,
    maxResumes: Int = 6,
    /** Bytes of the file already saved before this call (the request was for the rest). */
    startAt: Long = 0,
): Long {
    var written = 0L
    var resp = first ?: http.open(url)
    var input = firstStream ?: resp.stream
    var resumes = 0
    val buf = ByteArray(256 * 1024)
    while (true) {
        try {
            while (true) {
                if (cancelled()) throw CancelledException()
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                written += n
                onBytes(written)
            }
            val expected = resp.length
            resp.close()
            if (expected > 0 && written < expected && resp.conn.responseCode == 200) throw IOException("Connection closed early")
            out.flush()
            return written
        } catch (e: CancelledException) {
            resp.close(); throw e
        } catch (e: IOException) {
            resp.close()
            if (++resumes > maxResumes) throw e
            Thread.sleep(1500L * resumes)
            val again = try { http.openFrom(url, startAt + written) } catch (e2: IOException) { if (resumes >= maxResumes) throw e2 else continue }
            if (again.conn.responseCode != 206) {
                again.close()
                throw IOException("Connection lost and the server can't continue the download")
            }
            resp = again
            input = again.stream
        }
    }
}

/** Copies a stream while reporting progress and honouring cancellation. */
fun copyWithProgress(input: InputStream, out: OutputStream, onBytes: (Long) -> Unit, cancelled: () -> Boolean) {
    val buf = ByteArray(256 * 1024)
    var total = 0L
    while (true) {
        if (cancelled()) throw CancelledException()
        val n = input.read(buf)
        if (n < 0) break
        out.write(buf, 0, n)
        total += n
        onBytes(total)
    }
    out.flush()
}

/** Reads at most [max] bytes without consuming more than needed (stream must support mark). */
fun peek(input: InputStream, max: Int): ByteArray {
    input.mark(max)
    val bos = ByteArrayOutputStream()
    val buf = ByteArray(max)
    var read = 0
    while (read < max) {
        val n = input.read(buf, read, max - read)
        if (n < 0) break
        read += n
    }
    bos.write(buf, 0, read)
    input.reset()
    return bos.toByteArray()
}
