package app.vidgrab

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class DashTest {
    private val mpd = """
        <?xml version="1.0"?>
        <MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" mediaPresentationDuration="PT0M10.0S">
          <BaseURL>https://cdn.test/v/</BaseURL>
          <Period>
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <SegmentTemplate timescale="1000" duration="4000" startNumber="1"
                  initialization="${'$'}RepresentationID${'$'}/init.mp4" media="${'$'}RepresentationID${'$'}/seg-${'$'}Number%03d${'$'}.m4s"/>
              <Representation id="720" bandwidth="2500000" width="1280" height="720" codecs="avc1.64001f"/>
              <Representation id="1080" bandwidth="5000000" width="1920" height="1080" codecs="avc1.640028"/>
            </AdaptationSet>
            <AdaptationSet contentType="audio" mimeType="audio/mp4" lang="en">
              <Representation id="a1" bandwidth="128000" codecs="mp4a.40.2">
                <SegmentTemplate timescale="48000" initialization="a/init.mp4" media="a/${'$'}Time${'$'}.m4s">
                  <SegmentTimeline><S t="0" d="96000" r="2"/><S d="48000"/></SegmentTimeline>
                </SegmentTemplate>
              </Representation>
            </AdaptationSet>
            <AdaptationSet contentType="text" mimeType="text/vtt" lang="es">
              <Representation id="sub-es" bandwidth="100"><BaseURL>subs/es.vtt</BaseURL></Representation>
            </AdaptationSet>
            <AdaptationSet contentType="video" mimeType="video/mp4">
              <ContentProtection schemeIdUri="urn:uuid:edef8ba9-79d6-4ace-a3c8-27dcd51d21ed"/>
              <Representation id="drm" bandwidth="9000000" height="2160"/>
            </AdaptationSet>
          </Period>
        </MPD>
    """.trimIndent()

    @Test
    fun parsesTemplatesTimelinesAndSkipsDrm() {
        val m = DashParser.parse(mpd, "https://site.test/watch/manifest.mpd")
        assertTrue(!m.live && !m.protectedOnly)
        val best = m.videos.first()
        assertEquals("1080", best.id)
        assertEquals(1080, best.height)
        assertEquals("https://cdn.test/v/1080/init.mp4", best.init?.url)
        assertEquals(3, best.parts.size) // 10 s / 4 s
        assertEquals("https://cdn.test/v/1080/seg-001.m4s", best.parts[0].url)
        assertEquals("https://cdn.test/v/1080/seg-003.m4s", best.parts[2].url)
        assertTrue(m.reps.none { it.id == "drm" })

        val audio = m.audioFor(best)!!
        assertEquals("a1", audio.id)
        assertEquals(listOf("0", "96000", "192000", "288000"), audio.parts.map { it.url.substringAfterLast('/').removeSuffix(".m4s") })
        assertEquals("m4a", audio.ext)

        val sub = m.texts.single()
        assertEquals("es", sub.lang)
        assertEquals("https://cdn.test/v/subs/es.vtt", sub.parts.single().url)
    }

    @Test
    fun onlyProtectedVideoIsReported() {
        val drm = """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011"><Period><AdaptationSet mimeType="video/mp4">
            <ContentProtection schemeIdUri="x"/><Representation id="v" bandwidth="1"/></AdaptationSet></Period></MPD>"""
        assertTrue(DashParser.parse(drm, "https://a.test/m.mpd").protectedOnly)
    }

    @Test
    fun parsesDurationsAndTemplates() {
        assertEquals(3723.5, DashParser.parseDuration("PT1H2M3.5S")!!, 0.001)
        assertEquals(86400.0, DashParser.parseDuration("P1D")!!, 0.001)
        assertEquals("v1/00042-9000.m4s\$", DashParser.expand("\$RepresentationID\$/\$Number%05d\$-\$Time\$.m4s\$\$", "v1", 1, 42, 9000))
        assertTrue(DashParser.isManifest("<?xml version=\"1.0\"?><MPD></MPD>"))
    }
}

class SubtitlesTest {
    @Test
    fun convertsAndMergesVtt() {
        val a = """
            WEBVTT
            X-TIMESTAMP-MAP=MPEGTS:900000,LOCAL:00:00:00.000

            NOTE a comment

            1
            00:00:01.000 --> 00:00:02.500 align:start position:10%
            <c.yellow>Hello</c> <i>world</i>

            00:00:03.000 --> 00:00:04.000
            Second &amp; last
        """.trimIndent()
        val b = """
            WEBVTT

            00:03.000 --> 00:04.000
            Second &amp; last

            01:00:05.000 --> 01:00:06.000
            Much later
        """.trimIndent()
        val srt = Subtitles.toSrt(Subtitles.merge(listOf(a, b)))
        assertEquals(
            "1\n00:00:01,000 --> 00:00:02,500\nHello <i>world</i>\n\n" +
                "2\n00:00:03,000 --> 00:00:04,000\nSecond & last\n\n" +
                "3\n01:00:05,000 --> 01:00:06,000\nMuch later\n\n",
            srt,
        )
    }
}

class TransferTest {
    @Test
    fun fetchOrderedKeepsOrderWithParallelWorkers() {
        val got = mutableListOf<Int>()
        fetchOrdered(20, 3, { false }, { i -> Thread.sleep(((20 - i) % 5).toLong()); byteArrayOf(i.toByte()) }) { i, d ->
            assertEquals(i, d[0].toInt()); got += i
        }
        assertEquals((0 until 20).toList(), got)
    }

    private lateinit var server: ServerSocket
    private val file = ByteArray(300_000) { (it * 31 % 251).toByte() }
    private val requests = AtomicInteger()

    @Before
    fun start() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    sock.use { s ->
                        val r = s.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                        r.readLine() ?: return@thread
                        var range: Long? = null
                        while (true) {
                            val l = r.readLine() ?: break
                            if (l.isEmpty()) break
                            if (l.startsWith("Range:", true)) range = l.substringAfter("bytes=").substringBefore('-').toLong()
                        }
                        val n = requests.incrementAndGet()
                        val out = s.getOutputStream()
                        if (range == null) {
                            // First request: promise the whole file, then drop the connection a third of the way in.
                            out.write("HTTP/1.0 200 OK\r\nContent-Length: ${file.size}\r\n\r\n".toByteArray())
                            out.write(file, 0, 100_000)
                        } else {
                            val rest = file.size - range.toInt()
                            out.write("HTTP/1.0 206 Partial\r\nContent-Length: $rest\r\nContent-Range: bytes $range-${file.size - 1}/${file.size}\r\n\r\n".toByteArray())
                            out.write(file, range.toInt(), rest)
                        }
                        out.flush()
                        check(n < 10)
                    }
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    @Test
    fun resumesAfterDroppedConnection() {
        val out = ByteArrayOutputStream()
        val n = downloadResumable(Http(emptyMap()), "http://127.0.0.1:${server.localPort}/big.mp4", out, {}, { false })
        assertEquals(file.size.toLong(), n)
        assertArrayEquals(file, out.toByteArray())
        assertEquals(2, requests.get())
    }
}

class CaptionTest {
    @Test
    fun unwrapsInstagramMetaDescription() {
        val raw = "1,234 likes, 56 comments - some.creator on December 1, 2026: \"Sunset run 🌅\n#running #sunset\". "
        assertEquals("Sunset run 🌅\n#running #sunset", MediaUtil.cleanCaption(raw))
        assertEquals("Hi", MediaUtil.cleanCaption("12K likes, 3 comments - a on May 2, 2026: \"Hi\""))
    }

    @Test
    fun unwrapsTikTokMetaDescription() {
        val raw = "1.2M Likes, 3400 Comments. TikTok video from Cook Daily (@cookdaily): \"5-minute pasta 🍝 #recipe\". original sound - Cook Daily"
        assertEquals("5-minute pasta 🍝 #recipe", MediaUtil.cleanCaption(raw))
    }

    @Test
    fun keepsPlainCaptionsAndDropsEmptyOnes() {
        assertEquals("Line one\n\nLine two", MediaUtil.cleanCaption("  Line one\n\n\n\nLine two  "))
        assertEquals(null, MediaUtil.cleanCaption(""))
        assertEquals(null, MediaUtil.cleanCaption(" x "))
        assertEquals(5000, MediaUtil.cleanCaption("a".repeat(6000))!!.length)
    }
}

class XThreadsTest {
    @Test
    fun groupsXAndThreadsHosts() {
        for (h in listOf("x.com", "twitter.com", "mobile.twitter.com", "t.co", "video.twimg.com")) assertEquals(h, "x.com", MediaUtil.serviceOf(h))
        assertEquals("threads.com", MediaUtil.serviceOf("www.threads.net"))
        assertEquals("threads.com", MediaUtil.serviceOf("www.threads.com"))
    }

    @Test
    fun cleansXAndThreadsTitles() {
        assertEquals("Space Fan - Launch day! Watch the booster land",
            MediaUtil.cleanTitle("(2) Space Fan on X: \"Launch day! Watch the booster land\nhttps://t.co/abc\" / X", "123"))
        assertEquals("Launch day! Watch the booster land\nhttps://t.co/abc",
            MediaUtil.captionFromTitle("Space Fan on X: \"Launch day! Watch the booster land\nhttps://t.co/abc\" / X"))
        assertEquals("Jane Doe (@jane)", MediaUtil.cleanTitle("Jane Doe (@jane) on Threads", "abc"))
        assertEquals("Funny cat", MediaUtil.cleanTitle("Funny cat | TikTok", "x"))
        assertEquals("fallback", MediaUtil.cleanTitle("Home / X", "fallback"))
        assertEquals("fallback", MediaUtil.cleanTitle("X", "fallback"))
        assertEquals("Xmas lights - part 2", MediaUtil.cleanTitle("Xmas lights - part 2", "f"))
        assertEquals(null, MediaUtil.captionFromTitle("Just a normal title"))
    }

    @Test
    fun stripsQueryForPlaylistMatching() {
        assertEquals("https://video.twimg.com/ext_tw_video/1/pu/pl/avc1/1280x720/a.m3u8",
            MediaUtil.stripQuery("https://video.twimg.com/ext_tw_video/1/pu/pl/avc1/1280x720/a.m3u8?container=cmaf"))
    }
}

class RedditTest {
    @Test
    fun groupsRedditHosts() {
        for (h in listOf("www.reddit.com", "old.reddit.com", "new.reddit.com", "sh.reddit.com", "redd.it", "v.redd.it", "preview.redd.it", "packaged-media.redd.it"))
            assertEquals(h, "reddit.com", MediaUtil.serviceOf(h))
    }

    @Test
    fun cleansRedditTitles() {
        assertEquals("My dog learned to skateboard", MediaUtil.cleanTitle("My dog learned to skateboard : r/aww", "id"))
        assertEquals("My dog learned to skateboard", MediaUtil.cleanTitle("r/aww on Reddit: My dog learned to skateboard", "id"))
        assertEquals("Ratio test: 16:9 vs 4:3", MediaUtil.cleanTitle("Ratio test: 16:9 vs 4:3 : r/videos", "id"))
        assertEquals("id", MediaUtil.cleanTitle("Reddit - Dive into anything", "id"))
    }

    @Test
    fun sameFolderMeansSameVideo() {
        val f = MediaUtil.folderOf("https://v.redd.it/abc123/HLSPlaylist.m3u8?a=1&v=1&f=sd")
        assertEquals("https://v.redd.it/abc123", f)
        assertEquals(f, MediaUtil.folderOf("https://v.redd.it/abc123/DASHPlaylist.mpd?a=1"))
        assertEquals(f, MediaUtil.folderOf("https://v.redd.it/abc123/DASH_720.mp4?source=fallback"))
        assertTrue(f != MediaUtil.folderOf("https://v.redd.it/zzz999/DASH_720.mp4"))
    }
}

class UiTest {
    @org.junit.Test
    fun durations() {
        org.junit.Assert.assertEquals("0:42", Ui.duration(42_000))
        org.junit.Assert.assertEquals("0:42", Ui.duration(41_600))
        org.junit.Assert.assertEquals("10:05", Ui.duration(605_000))
        org.junit.Assert.assertEquals("1:02:03", Ui.duration(3_723_000))
    }

    @org.junit.Test
    fun qualities() {
        org.junit.Assert.assertEquals("1080p", Ui.quality(1080))
        org.junit.Assert.assertEquals("Original", Ui.quality(0))
        // Two 720p streams (different bitrates) collapse to one button; order is kept.
        org.junit.Assert.assertEquals(listOf(0, 1, 3), Ui.firstOfEachHeight(listOf(1080, 720, 720, 480)))
        org.junit.Assert.assertEquals(listOf(0), Ui.firstOfEachHeight(listOf(0, 0)))
    }
}

class AdBlockTest {
    @org.junit.Test
    fun matchesAdNetworksAndTheirSubdomains() {
        org.junit.Assert.assertTrue(AdBlock.isAd("securepubads.g.doubleclick.net"))
        org.junit.Assert.assertTrue(AdBlock.isAd("pagead2.googlesyndication.com"))
        org.junit.Assert.assertTrue(AdBlock.isAd("Cdn.PopAds.net."))
        org.junit.Assert.assertTrue(AdBlock.isAd("imasdk.googleapis.com"))
    }

    @org.junit.Test
    fun leavesSitesAndVideoHostsAlone() {
        listOf("vidara.so", "www.tiktok.com", "v16-webapp.tiktok.com", "scontent.cdninstagram.com", "video.twimg.com",
            "v.redd.it", "fonts.googleapis.com", "googleapis.com", "net", null, "").forEach {
            org.junit.Assert.assertFalse("$it", AdBlock.isAd(it))
        }
    }
}

class BrowserAddressTest {
    @org.junit.Test
    fun addressesOpenAndWordsSearch() {
        org.junit.Assert.assertEquals("https://www.tiktok.com/@a/video/1", BrowserActivity.addressFor(" https://www.tiktok.com/@a/video/1 "))
        org.junit.Assert.assertEquals("https://reddit.com/r/videos", BrowserActivity.addressFor("reddit.com/r/videos"))
        org.junit.Assert.assertEquals("https://duckduckgo.com/?q=funny+cat+video", BrowserActivity.addressFor("funny cat video"))
        org.junit.Assert.assertEquals("https://duckduckgo.com/?q=cats", BrowserActivity.addressFor("cats"))
        org.junit.Assert.assertNull(BrowserActivity.addressFor("   "))
    }
}

class PornhubTest {
    @org.junit.Test
    fun domainsAndCdnAreOneSite() {
        listOf("www.pornhub.com", "rt.pornhub.com", "pornhub.org", "ev-h.phncdn.com").forEach {
            org.junit.Assert.assertEquals(it, "pornhub.com", MediaUtil.serviceOf(it))
        }
        org.junit.Assert.assertNotEquals("pornhub.com", MediaUtil.serviceOf("notpornhub.example.com"))
    }

    @org.junit.Test
    fun titlesAndCaptions() {
        org.junit.Assert.assertEquals("Evening walk by the lake", MediaUtil.cleanTitle("Evening walk by the lake - Pornhub.com", "abc"))
        org.junit.Assert.assertEquals("ph123", MediaUtil.cleanTitle("Pornhub.com", "ph123"))
        org.junit.Assert.assertFalse(MediaUtil.hasCaptions("www.pornhub.com"))
        org.junit.Assert.assertFalse(MediaUtil.hasCaptions("vidara.so"))
        org.junit.Assert.assertTrue(MediaUtil.hasCaptions("www.tiktok.com"))
    }

    @org.junit.Test
    fun hlsFromItsCdnIsDetected() {
        val u = "https://ev-h.phncdn.com/hls/videos/202401/01/123/1080P_4000K_123.mp4/master.m3u8?validfrom=1&validto=2&hash=x"
        org.junit.Assert.assertTrue(MediaUtil.looksLikeMedia(u))
        org.junit.Assert.assertTrue(MediaUtil.isHls(u))
    }
}
