package app.vidgrab

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class HlsTest {

    @Test
    fun parsesMasterPlaylistAndPicksBest() {
        val text = """
            #EXTM3U
            #EXT-X-MEDIA:TYPE=AUDIO,GROUP-ID="aud",NAME="English",DEFAULT=YES,URI="audio/en.m3u8"
            #EXT-X-STREAM-INF:BANDWIDTH=800000,RESOLUTION=640x360,AUDIO="aud"
            360/index.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=5000000,RESOLUTION=1920x1080,CODECS="avc1.640028,mp4a.40.2",AUDIO="aud"
            https://cdn.example.com/1080/index.m3u8?t=abc
            #EXT-X-STREAM-INF:BANDWIDTH=2500000,RESOLUTION=1280x720
            720/index.m3u8
        """.trimIndent()
        val pl = HlsParser.parse(text, "https://host.test/hls/abc/master.m3u8") as Playlist.Master
        assertEquals(3, pl.variants.size)
        assertEquals("https://host.test/hls/abc/360/index.m3u8", pl.variants[0].uri)
        val best = pl.best()!!
        assertEquals(1080, best.height)
        assertEquals("https://cdn.example.com/1080/index.m3u8?t=abc", best.uri)
        assertEquals("https://host.test/hls/abc/audio/en.m3u8", pl.audioFor(best)?.uri)
        assertNull(pl.audioFor(pl.variants[2]))
        assertEquals("1080p · 5.0 Mbps", best.label())
    }

    @Test
    fun parsesMediaPlaylistWithKeysRangesAndMap() {
        val text = """
            #EXTM3U
            #EXT-X-VERSION:7
            #EXT-X-MEDIA-SEQUENCE:5
            #EXT-X-MAP:URI="init.mp4",BYTERANGE="700@0"
            #EXT-X-KEY:METHOD=AES-128,URI="https://keys.test/k",IV=0x0102
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:1000@700
            media.mp4
            #EXTINF:4.0,
            #EXT-X-BYTERANGE:500
            media.mp4
            #EXT-X-KEY:METHOD=NONE
            #EXTINF:2.5,
            seg3.m4s
            #EXT-X-ENDLIST
        """.trimIndent()
        val pl = HlsParser.parse(text, "https://h.test/a/b.m3u8") as Playlist.Media
        assertEquals("https://h.test/a/init.mp4", pl.initUri)
        assertEquals(ByteRange(700, 0), pl.initRange)
        assertEquals(3, pl.segments.size)
        assertEquals(ByteRange(1000, 700), pl.segments[0].byteRange)
        assertEquals(ByteRange(500, 1700), pl.segments[1].byteRange)
        assertEquals(5L, pl.segments[0].sequence)
        assertEquals(7L, pl.segments[2].sequence)
        assertEquals("AES-128", pl.segments[0].key?.method)
        assertEquals(2.toByte(), pl.segments[0].key!!.iv!![15])
        assertNull(pl.segments[2].key)
        assertTrue(pl.ended)
    }

    @Test
    fun sequenceIvIsBigEndian() {
        val iv = HlsDownloader.sequenceIv(0x0102L)
        assertEquals(16, iv.size)
        assertEquals(1.toByte(), iv[14])
        assertEquals(2.toByte(), iv[15])
    }

    @Test
    fun sniffsContainers() {
        assertEquals(Container.TS, HlsDownloader.sniff(byteArrayOf(0x47, 0, 0, 0)))
        assertEquals(Container.MP4, HlsDownloader.sniff(byteArrayOf(0, 0, 0, 24) + "ftypisom".toByteArray()))
        assertEquals(Container.AAC, HlsDownloader.sniff("ID3abc".toByteArray()))
    }

    /* ------------------- end-to-end against a local server ------------------ */

    /** Minimal HTTP/1.0 server: path -> (status, extra headers, body). */
    private class Reply(val status: Int, val body: ByteArray = ByteArray(0), val headers: Map<String, String> = emptyMap())

    private lateinit var server: ServerSocket
    private lateinit var base: String
    private val routes = HashMap<String, (Map<String, String>) -> Reply>()
    private val key = ByteArray(16) { (it * 7).toByte() }
    private val seg = (0 until 3).map { i -> ByteArray(188 * 50) { if (it % 188 == 0) 0x47 else (i + it).toByte() } }
    @Volatile private var lastReferer: String? = null

    private fun enc(data: ByteArray, seq: Long): ByteArray {
        val c = Cipher.getInstance("AES/CBC/PKCS5Padding")
        c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(HlsDownloader.sequenceIv(seq)))
        return c.doFinal(data)
    }

    @Before
    fun startServer() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        base = "http://127.0.0.1:${server.localPort}"
        fun text(t: String) = Reply(200, t.trimIndent().toByteArray())
        routes["/master.m3u8"] = { text("""
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=100,RESOLUTION=320x180
            low.m3u8
            #EXT-X-STREAM-INF:BANDWIDTH=900,RESOLUTION=1280x720
            redirect-me
            """) }
        routes["/redirect-me"] = { Reply(302, headers = mapOf("Location" to "/hd/index.m3u8")) }
        routes["/hd/index.m3u8"] = { text("""
            #EXTM3U
            #EXT-X-MEDIA-SEQUENCE:10
            #EXT-X-KEY:METHOD=AES-128,URI="/key.bin"
            #EXTINF:4,
            s0.ts
            #EXTINF:4,
            s1.ts
            #EXTINF:4,
            /protected
            #EXT-X-ENDLIST
            """) }
        routes["/key.bin"] = { Reply(200, key) }
        routes["/hd/s0.ts"] = { Reply(200, enc(seg[0], 10)) }
        routes["/hd/s1.ts"] = { Reply(200, enc(seg[1], 11)) }
        routes["/protected"] = { h -> if (h["referer"] == null) Reply(403) else Reply(200, enc(seg[2], 12)) }

        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        val path = r.readLine()?.split(' ')?.getOrNull(1) ?: return@thread
                        val headers = HashMap<String, String>()
                        while (true) {
                            val l = r.readLine() ?: break
                            if (l.isEmpty()) break
                            headers[l.substringBefore(':').trim().lowercase()] = l.substringAfter(':').trim()
                        }
                        lastReferer = headers["referer"]
                        val reply = routes[path]?.invoke(headers) ?: Reply(404)
                        val out = s.getOutputStream()
                        val head = StringBuilder("HTTP/1.0 ${reply.status} X\r\nContent-Length: ${reply.body.size}\r\nConnection: close\r\n")
                        reply.headers.forEach { (k, v) -> head.append("$k: $v\r\n") }
                        head.append("\r\n")
                        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
                        out.write(reply.body)
                        out.flush()
                    }
                }
            }
        }
    }

    @After
    fun stopServer() = server.close()

    @Test
    fun downloadsBestVariantDecryptsAndFollowsRedirects() {
        val out = ByteArrayOutputStream()
        val updates = mutableListOf<Int>()
        val type = HlsDownloader(Http(mapOf("Referer" to "https://vidara.so/v/x")))
            .download("$base/master.m3u8", out, { d, _, _ -> updates += d }, { false })
        assertEquals(Container.TS, type)
        assertArrayEquals(seg[0] + seg[1] + seg[2], out.toByteArray())
        assertEquals(listOf(1, 2, 3), updates)
        assertEquals("https://vidara.so/v/x", lastReferer)
    }

    @Test(expected = CancelledException::class)
    fun cancellationStopsDownload() {
        HlsDownloader(Http(emptyMap())).download("$base/hd/index.m3u8", ByteArrayOutputStream(), { _, _, _ -> }, { true })
    }
}

class MediaUtilTest {
    @Test
    fun stripsInstagramByteRanges() {
        assertEquals(
            "https://scontent.cdninstagram.com/o1/v/t2/f2/m69/AQ.mp4?_nc_ht=x&oh=00_A%3D&oe=6",
            MediaUtil.wholeFileUrl("https://scontent.cdninstagram.com/o1/v/t2/f2/m69/AQ.mp4?_nc_ht=x&oh=00_A%3D&oe=6&bytestart=0&byteend=1234"),
        )
        assertEquals("https://a.test/v.mp4?x=1", MediaUtil.wholeFileUrl("https://a.test/v.mp4?bytestart=10&byteend=99&x=1"))
        assertEquals("https://a.test/v.mp4", MediaUtil.wholeFileUrl("https://a.test/v.mp4?bytestart=10"))
        assertEquals("https://a.test/v.mp4?x=1", MediaUtil.wholeFileUrl("https://a.test/v.mp4?x=1"))
    }

    @Test
    fun groupsHostsBySite() {
        assertEquals("tiktok.com", MediaUtil.serviceOf("vm.tiktok.com"))
        assertEquals("tiktok.com", MediaUtil.serviceOf("www.tiktok.com"))
        assertEquals("meta-cdn", MediaUtil.serviceOf("scontent-sin6-2.cdninstagram.com"))
        assertEquals("meta-cdn", MediaUtil.serviceOf("video.fsub1-1.fna.fbcdn.net"))
        assertEquals("facebook.com", MediaUtil.serviceOf("fb.watch"))
        assertEquals("facebook.com", MediaUtil.serviceOf("m.facebook.com"))
        assertEquals("facebook.com", MediaUtil.serviceOf("web.facebook.com"))
        assertEquals("bbc.co.uk", MediaUtil.siteOf("news.bbc.co.uk"))
        assertEquals("vidara.so", MediaUtil.siteOf("vidara.so"))
    }

    @Test
    fun recognisesMediaUrls() {
        assertTrue(MediaUtil.looksLikeMedia("https://v16-webapp-prime.tiktok.com/video/tos/useast2a/tos-abc/o4/?a=1988&mime_type=video_mp4&qs=0"))
        assertTrue(MediaUtil.looksLikeMedia("https://h.test/hls/x/master.m3u8?t=1"))
        assertTrue(MediaUtil.looksLikeMedia("https://scontent.cdninstagram.com/o1/v/AQ.mp4?efg=x&bytestart=0&byteend=100"))
        assertTrue(!MediaUtil.looksLikeMedia("https://h.test/hls/x/seg-1-v1.ts"))
        assertTrue(!MediaUtil.looksLikeMedia("https://h.test/app.js"))
    }

    private fun hdlr(type: String): ByteArray =
        byteArrayOf(0, 0, 0, 33) + "hdlr".toByteArray() + ByteArray(8) + type.toByteArray() + ByteArray(13)

    @Test
    fun probesMp4Tracks() {
        val ftyp = byteArrayOf(0, 0, 0, 16) + "ftypisom".toByteArray() + ByteArray(4)
        assertEquals(Mp4Probe.Tracks(video = true, audio = false), Mp4Probe.tracks(ftyp + hdlr("vide")))
        assertTrue(Mp4Probe.tracks(ftyp + hdlr("soun")).audioOnly)
        val both = Mp4Probe.tracks(ftyp + hdlr("vide") + hdlr("soun"))
        assertTrue(both.video && both.audio)
        assertTrue(!Mp4Probe.tracks(ftyp).known)
    }

    @Test
    fun probesMp4Length() {
        val tiny = javaClass.classLoader!!.getResource("media/tiny.mp4")!!.readBytes()
        assertEquals(1.0, Mp4Probe.tracks(tiny).durationSec, 0.05)
        // Version 1 header: 64-bit times, 90 kHz clock, 2 h 5 min.
        val mvhd1 = byteArrayOf(0, 0, 0, 120) + "mvhd".toByteArray() + byteArrayOf(1, 0, 0, 0) + ByteArray(16) +
            java.nio.ByteBuffer.allocate(12).putInt(90_000).putLong(90_000L * 7500).array() + ByteArray(80)
        assertEquals(7500.0, Mp4Probe.tracks(mvhd1).durationSec, 0.001)
        assertEquals("2:05:00", Ui.length(7500.0))
        assertEquals("0:42", Ui.length(42.3))
        assertEquals(null, Ui.length(0.0))
        assertEquals(null, Ui.length(null))
    }
}

class DoodAndQualityTest {
    @Test
    fun groupsDoodStreamMirrors() {
        for (h in listOf("dood.to", "d000d.com", "d0000d.com", "dooood.com", "ds2play.com", "www.dood.li", "doods.pro", "dood.wf")) {
            assertEquals(h, "doodstream", MediaUtil.serviceOf(h))
        }
        assertEquals("doordash.com", MediaUtil.serviceOf("www.doordash.com"))
        assertEquals("google.com", MediaUtil.serviceOf("www.google.com"))
    }

    @Test
    fun detectsExtensionlessMediaRequests() {
        val dood = "https://ab12cd.cloudatacdn.com/u5kj7dskqbb3sdgge6x4bidkfcwqmlbmnnodgm2glqzo5bu7jcokfxsbkcja/xyz~AbCd1234?token=k2p8v&expiry=1765900000000"
        assertTrue(MediaUtil.looksLikeMediaRequest(dood, emptyMap()))
        assertTrue(MediaUtil.looksLikeMediaRequest("https://cdn.test/stream/abc", mapOf("Range" to "bytes=0-")))
        assertTrue(!MediaUtil.looksLikeMediaRequest("https://cdn.test/app.js", mapOf("Range" to "bytes=0-")))
        assertTrue(!MediaUtil.looksLikeMediaRequest("https://cdn.test/stream/abc", mapOf("Accept" to "*/*")))
        assertTrue(!MediaUtil.looksLikeMediaRequest("https://rr1---sn-abc.googlevideo.com/videoplayback?expire=1&token=1&expiry=2", mapOf("Range" to "bytes=0-")))
        assertTrue(MediaUtil.isYouTube("m.youtube.com"))
        assertTrue(MediaUtil.isYouTube("youtu.be"))
    }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val size = 8 + payload.size
        return byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()) +
            type.toByteArray() + payload
    }

    private fun fixed(v: Int): ByteArray { val x = v shl 16; return byteArrayOf((x ushr 24).toByte(), (x ushr 16).toByte(), (x ushr 8).toByte(), x.toByte()) }

    private fun tkhdV0(w: Int, h: Int) = box("tkhd", ByteArray(76) + fixed(w) + fixed(h))
    private fun tkhdV1(w: Int, h: Int) = box("tkhd", byteArrayOf(1, 0, 0, 0) + ByteArray(84) + fixed(w) + fixed(h))
    private fun hdlr(type: String) = box("hdlr", ByteArray(8) + type.toByteArray() + ByteArray(13))

    @Test
    fun readsResolutionFromTrackHeaders() {
        val ftyp = box("ftyp", "isom".toByteArray() + ByteArray(4))
        val file = ftyp + tkhdV0(1280, 720) + hdlr("vide") + tkhdV0(0, 0) + hdlr("soun")
        val t = Mp4Probe.tracks(file)
        assertEquals(1280, t.width)
        assertEquals(720, t.height)
        assertTrue(t.video && t.audio)
        assertEquals(1080, Mp4Probe.tracks(ftyp + tkhdV1(1920, 1080) + hdlr("vide")).height)
    }
}
