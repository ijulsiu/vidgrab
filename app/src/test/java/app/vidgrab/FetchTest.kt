package app.vidgrab

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

class FetchTest {

    @Test
    fun splitCoversTheFileExactly() {
        for (total in listOf(1L, 3L, 4L, 10L, 9_437_185L)) {
            val parts = Fetch.split(total, 4)
            assertEquals(0L, parts.first().start)
            assertEquals(total - 1, parts.last().end)
            parts.zipWithNext().forEach { (a, b) -> assertEquals(a.end + 1, b.start) }
            assertEquals(total, parts.sumOf { it.length })
        }
        assertEquals(1, Fetch.split(1, 4).size)
    }

    @Test
    fun stateRoundTrips() {
        val parts = Fetch.split(100, 4).also { it[1].done = 7 }
        val (total, back) = Fetch.decode(Fetch.encode(100, parts))!!
        assertEquals(100L, total)
        assertEquals(listOf(0L, 7L, 0L, 0L), back.map { it.done })
        assertEquals(parts.map { it.end }, back.map { it.end })
        assertNull(Fetch.decode("not json"))
    }

    /* --------------------------------- server ------------------------------ */

    private val body = ByteArray(9 * 1024 * 1024 + 1) { (it * 31 + it / 7).toByte() }
    private lateinit var server: ServerSocket
    private lateinit var base: String
    private val served = AtomicLong()
    private val rangeRequests = AtomicInteger()

    /** /parts: says Accept-Ranges and honors them. /quiet: honors Range but doesn't advertise it. /liar: advertises, then ignores. */
    @Before
    fun start() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        base = "http://127.0.0.1:${server.localPort}"
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        sock.use { s ->
                            val r = s.getInputStream().bufferedReader()
                            val lines = generateSequence { r.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            val path = lines.first().split(' ')[1]
                            val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
                            val out = s.getOutputStream()
                            val honor = path == "/parts" || path == "/quiet"
                            val advertise = if (path == "/parts" || path == "/liar") "\r\nAccept-Ranges: bytes" else ""
                            var from = 0
                            var to = body.size - 1
                            val head = if (range != null && honor) {
                                rangeRequests.incrementAndGet()
                                val (a, b) = range.removePrefix("bytes=").split('-')
                                from = a.toInt(); to = if (b.isEmpty()) body.size - 1 else minOf(b.toInt(), body.size - 1)
                                "HTTP/1.0 206 Partial Content\r\nContent-Range: bytes $from-$to/${body.size}"
                            } else "HTTP/1.0 200 OK"
                            out.write("$head\r\nContent-Length: ${to - from + 1}$advertise\r\n\r\n".toByteArray())
                            var i = from
                            while (i <= to) {
                                val n = minOf(32 * 1024, to - i + 1)
                                out.write(body, i, n)
                                served.addAndGet(n.toLong())
                                i += n
                            }
                            out.flush()
                        }
                    }
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    private fun tempFile(): File = Files.createTempDirectory("fetch").toFile().let { File(it, "job_1_v.part") }

    /** Bytes the download reports as written to the file, as opposed to bytes the server pushed into the socket. */
    private val written = AtomicLong()

    private fun fetch(path: String, file: File, cancelled: () -> Boolean = { false }): Long =
        Fetch.toFile(Http(emptyMap()), "$base$path", file, null, null, { b, _ -> written.set(b) }, cancelled)

    @Test
    fun bigFileComesDownInParts() {
        val f = tempFile()
        assertEquals(body.size.toLong(), fetch("/parts", f))
        assertArrayEquals(body, f.readBytes())
        assertEquals(4, rangeRequests.get())
        assertFalse(Fetch.stateFile(f).exists())
    }

    @Test
    fun serverWithoutRangesGetsOneStream() {
        val f = tempFile()
        fetch("/quiet", f)
        assertArrayEquals(body, f.readBytes())
        assertEquals(0, rangeRequests.get())
    }

    @Test
    fun serverThatIgnoresRangesFallsBackToOneStream() {
        val f = tempFile()
        fetch("/liar", f)
        assertArrayEquals(body, f.readBytes())
        assertFalse(Fetch.stateFile(f).exists())
    }

    @Test
    fun pausedPartsContinueWhereTheyStopped() {
        val f = tempFile()
        try {
            written.set(0)
            fetch("/parts", f) { written.get() > 3 * 1024 * 1024 }
            fail("should have stopped")
        } catch (e: CancelledException) {
            // paused
        }
        assertTrue(Fetch.stateFile(f).exists())
        val before = served.get()
        fetch("/parts", f)
        assertArrayEquals(body, f.readBytes())
        assertTrue("fetched again: ${served.get() - before}", served.get() - before < body.size)
    }

    @Test
    fun pausedSingleStreamContinues() {
        val f = tempFile()
        try {
            written.set(0)
            fetch("/quiet", f) { written.get() > 2 * 1024 * 1024 }
            fail("should have stopped")
        } catch (e: CancelledException) {
            // paused
        }
        val have = f.length()
        assertTrue(have in 1 until body.size)
        fetch("/quiet", f)
        assertArrayEquals(body, f.readBytes())
        assertEquals(1, rangeRequests.get()) // the second run asked only for the rest
    }
}
