package app.vidgrab

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class SizeTest {

    @Test
    fun sizeTextStaysShort() {
        assertEquals("1 KB", MediaUtil.sizeText(200))
        assertEquals("820 KB", MediaUtil.sizeText(820L * 1024))
        assertEquals("4.2 MB", MediaUtil.sizeText((4.2 * 1048576).toLong()))
        assertEquals("45 MB", MediaUtil.sizeText(45L * 1048576 + 1000))
        assertEquals("1.3 GB", MediaUtil.sizeText((1.3 * 1073741824).toLong()))
    }

    @Test
    fun bitrateTimesLength() {
        // 2 Mbps for 60 s = 15,000,000 bytes.
        assertEquals(15_000_000L, MediaUtil.sizeFromBitrate(2_000_000, 60.0))
        assertNull(MediaUtil.sizeFromBitrate(0, 60.0))
        assertNull(MediaUtil.sizeFromBitrate(2_000_000, 0.0))
    }

    @Test
    fun playlistSizeExactFromRangesOrScaledFromFirstPart() {
        val ranged = HlsParser.parse("""
            #EXTM3U
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@0
            v.mp4
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:3000
            v.mp4
            #EXT-X-ENDLIST
        """.trimIndent(), "https://h.test/a/i.m3u8") as Playlist.Media
        assertEquals(4000L to false, MediaUtil.playlistSize(ranged, null))

        val parts = HlsParser.parse("""
            #EXTM3U
            #EXTINF:5.0,
            a.ts
            #EXTINF:5.0,
            b.ts
            #EXTINF:2.0,
            c.ts
            #EXT-X-ENDLIST
        """.trimIndent(), "https://h.test/a/i.m3u8") as Playlist.Media
        assertEquals(12.0, MediaUtil.duration(parts)!!, 0.001)
        assertEquals(2400L to true, MediaUtil.playlistSize(parts, 1000))
        assertNull(MediaUtil.playlistSize(parts, null))

        val live = HlsParser.parse("#EXTM3U\n#EXTINF:5.0,\na.ts\n", "https://h.test/i.m3u8") as Playlist.Media
        assertNull(MediaUtil.duration(live))
        assertNull(MediaUtil.playlistSize(live, 1000))
    }

    @Test
    fun dashSizeAddsTheSoundAndSkipsLive() {
        fun rep(kind: String, bw: Long, h: Int = 0) = DashRep("r$bw", kind, if (kind == "video") "video/mp4" else "audio/mp4", "", bw, 0, h, null, null, emptyList())
        val v = rep("video", 1_872_000, 720)
        val a = rep("audio", 128_000)
        val m = DashManifest(listOf(v, a), protectedOnly = false, live = false, durationSec = 100.0)
        assertEquals(25_000_000L, m.sizeOf(v))
        assertEquals(1_600_000L, m.sizeOf(null))
        assertNull(m.copy(live = true).sizeOf(v))
        assertNull(m.copy(durationSec = 0.0).sizeOf(v))
    }

    @Test
    fun dashParserKeepsTheLength() {
        val xml = """
            <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT1M30S">
              <Period><AdaptationSet mimeType="video/mp4">
                <Representation id="v" bandwidth="800000" height="480"><BaseURL>v.mp4</BaseURL></Representation>
              </AdaptationSet></Period>
            </MPD>
        """.trimIndent()
        assertEquals(90.0, DashParser.parse(xml, "https://h.test/m.mpd").durationSec, 0.001)
    }

    private lateinit var server: ServerSocket
    private lateinit var base: String
    private val body = ByteArray(5000) { it.toByte() }

    /** A tiny HTTP/1.0 server: /ranged honors Range, /plain ignores it, /chunked sends no length, anything else is 404. */
    @Before
    fun start() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        base = "http://127.0.0.1:${server.localPort}"
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        val lines = s.getInputStream().bufferedReader().let { r -> generateSequence { r.readLine() }.takeWhile { it.isNotEmpty() }.toList() }
                        val path = lines.first().split(' ')[1]
                        val range = lines.firstOrNull { it.startsWith("Range:", true) }?.substringAfter(':')?.trim()
                        val out = s.getOutputStream()
                        fun send(head: String, data: ByteArray) { out.write((head + "\r\n\r\n").toByteArray()); out.write(data); out.flush() }
                        when {
                            path == "/ranged" && range != null -> {
                                val (from, to) = range.removePrefix("bytes=").split('-').map { it.toInt() }
                                val end = minOf(to, body.size - 1)
                                send("HTTP/1.0 206 Partial Content\r\nContent-Range: bytes $from-$end/${body.size}\r\nContent-Length: ${end - from + 1}",
                                    body.copyOfRange(from, end + 1))
                            }
                            path == "/ranged" || path == "/plain" -> send("HTTP/1.0 200 OK\r\nContent-Length: ${body.size}", body)
                            path == "/chunked" -> send("HTTP/1.0 200 OK", body)
                            else -> send("HTTP/1.0 404 Not Found\r\nContent-Length: 0", ByteArray(0))
                        }
                    }
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    @Test
    fun readsSizeFromServerReplies() {
        val http = Http(emptyMap())
        assertEquals(5000L, http.size("$base/ranged"))
        assertEquals(5000L, http.size("$base/plain"))
        assertNull(http.size("$base/chunked"))
        assertNull(http.size("$base/missing"))

        val head = http.headWithSize("$base/ranged", 1024)
        assertEquals(1024, head.bytes.size)
        assertEquals(5000L, head.size)
        val plain = http.headWithSize("$base/plain", 1024)
        assertEquals(1024, plain.bytes.size)
        assertEquals(5000L, plain.size)
    }

    @Test
    fun videoCheckSaysWhatTheServerSent() {
        assertEquals("HTTP 206, no type, 5 KB", PrivateDns.check("$base/ranged", emptyMap()))
        val missing = PrivateDns.check("$base/missing", emptyMap())
        assertEquals("HTTP 404, no type", missing)
        // Through the Private DNS relay, as the browser's pages go.
        PrivateDns.LocalProxy.start()
        try {
            assertEquals("HTTP 206, no type, 5 KB (through Private DNS)", PrivateDns.check("$base/ranged", emptyMap()))
        } finally {
            PrivateDns.LocalProxy.stop()
        }
        assert(PrivateDns.check("http://127.0.0.1:1/x", emptyMap()).startsWith("failed: "))
    }

    @Test
    fun tokenInfoTellsExpiryAndBindingWithoutSecrets() {
        val now = 1_766_000_000L
        val url = "https://kw.phncdn.com/v/360P_fb.mp4?validfrom=${now - 600}&validto=${now + 2700}&rate=500k&ip=203.0.113.77&hash=SECRETabc%2Fdef"
        val info = MediaUtil.tokenInfo(url, now)!!
        assertEquals("valid for 45 min more, tied to address 203.0.x.x, fields validfrom,validto,rate,ip,hash", info)
        assert(!info.contains("SECRET") && !info.contains("113.77"))

        assertEquals("expired 3 h ago, fields validto,hash",
            MediaUtil.tokenInfo("https://h.test/a.mp4?validto=${now - 3 * 3600}&hash=x", now))
        // Akamai style, milliseconds, inside one field.
        assertEquals("expired 2 min ago, fields hdnea",
            MediaUtil.tokenInfo("https://h.test/a.mp4?hdnea=st=1~exp=${(now - 120) * 1000}~hmac=ff", now))
        assertEquals("not valid for another 2 h, fields validfrom",
            MediaUtil.tokenInfo("https://h.test/a.mp4?validfrom=${now + 7200}", now))
        assertNull(MediaUtil.tokenInfo("https://h.test/a.mp4", now))
    }

    @Test
    fun tokenExpiredByPhoneClock() {
        val now = 1_766_000_000L
        assertEquals(true, MediaUtil.tokenExpired("https://h.test/a.mp4?validfrom=1&validto=${now - 9 * 3600}&hash=x", now))
        assertEquals(false, MediaUtil.tokenExpired("https://h.test/a.mp4?validto=${now + 3000}", now))
        assertEquals(true, MediaUtil.tokenExpired("https://h.test/a.mp4?hdnea=exp=${(now - 60) * 1000}~hmac=f", now))
        assertNull(MediaUtil.tokenExpired("https://h.test/a.mp4?viewkey=abc", now))
        assertNull(MediaUtil.tokenExpired("https://h.test/a.mp4", now))
    }
}

class SameVideoStreamsTest {
    private val base = "https://ev-h.phncdn.com/hls/videos/202311/15/441234"

    @Test
    fun qualitiesInNeighbouringFoldersAreOneVideo() {
        val hd = "$base/1080P_4000K_441234.mp4/master.m3u8?validfrom=1&validto=2&hash=x"
        val sd = "$base/480P_2000K_441234.mp4/master.m3u8?validfrom=1&validto=2&hash=y"
        org.junit.Assert.assertTrue(MediaUtil.sameVideoStreams(hd, null, sd, null))
    }

    @Test
    fun otherVideosAndSitesAreNot() {
        val a = "$base/1080P_4000K_441234.mp4/master.m3u8"
        val other = "https://ev-h.phncdn.com/hls/videos/202311/15/999999/720P_4000K_999999.mp4/master.m3u8"
        org.junit.Assert.assertFalse(MediaUtil.sameVideoStreams(a, 600.0, other, 412.0))
        org.junit.Assert.assertFalse(MediaUtil.sameVideoStreams(a, null, "https://cdn.example.test/v/441234/x.mp4/master.m3u8", null))
        // Shallow addresses share a folder by accident: only the same length counts there.
        org.junit.Assert.assertFalse(MediaUtil.sameVideoStreams("https://cdn.test/a/master.m3u8", null, "https://cdn.test/b/master.m3u8", null))
        org.junit.Assert.assertTrue(MediaUtil.sameVideoStreams("https://cdn.test/a/master.m3u8", 1020.0, "https://cdn.test/b/master.m3u8", 1020.4))
    }
}

class DebugReportTest {
    @Test
    fun longFoundListsAreSummed() {
        val found = listOf("Stream, up to 1080p, 1 qualities https://a/1080/master.m3u8") +
            (1..90).map { "360p, picture only https://ew.phncdn.com/v/$it/360P_360K_${it}_fb.mp4" } +
            (1..80).map { "Video file, ${it} KB https://ev.phncdn.com/v/$it.mp4" }
        val s = DebugLog.foundSummary(found)
        org.junit.Assert.assertEquals(found.first(), s.first())
        org.junit.Assert.assertTrue(s.size < 15)
        org.junit.Assert.assertTrue(s.contains("... 82 more: 360p, picture only"))
        org.junit.Assert.assertTrue(s.contains("... 80 more: Video file"))
    }

    @Test
    fun framePicturesAreNotVideos() {
        org.junit.Assert.assertTrue(MediaUtil.isSegment("https://pix-fl.phncdn.com/c6531/videos/202611/12/68845085/original_68845085.mp4/plain/ex:1:no/bg:0:0:0/rs:fit:258:145/vts:620"))
        org.junit.Assert.assertFalse(MediaUtil.isSegment("https://em-h.phncdn.com/hls/videos/202611/17/1/1080P_4000K_1.mp4/master.m3u8"))
        org.junit.Assert.assertFalse(MediaUtil.isSegment("https://ew.phncdn.com/c6541/videos/202611/03/67821245/360P_360K_67821245_fb.mp4"))
    }
}
