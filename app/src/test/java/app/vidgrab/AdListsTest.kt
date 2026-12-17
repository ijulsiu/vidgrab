package app.vidgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.File

/** The EasyList-based blocker, with the lists the app ships. */
class AdListsTest {
    companion object {
        @BeforeClass @JvmStatic
        fun loadLists() {
            val dir = listOf("src/main/assets/adblock", "app/src/main/assets/adblock").map(::File).first { it.isDirectory }
            AdBlock.loadFrom { File(dir, it).inputStream() }
        }
    }

    @Test
    fun listsLoad() {
        assertTrue(AdBlock.ruleCount > 40_000)
    }

    @Test
    fun adServersAndSiteAdAddressesAreBlocked() {
        assertTrue(AdBlock.blocks("https://ads.trafficjunky.net/ads?zone=1", "www.pornhub.com"))
        assertTrue(AdBlock.blocks("https://www.pornhub.com/_xa/ads_batch?data=1", "www.pornhub.com"))
        assertTrue(AdBlock.blocks("https://rt.pornhub.org/_xa/ads?x=1", "rt.pornhub.org"))
        assertTrue(AdBlock.blocks("https://securepubads.g.doubleclick.net/tag/js/gpt.js", "example.com"))
    }

    @Test
    fun sitesAndTheirVideosAreNeverBlocked() {
        val pages = listOf(
            "https://vidara.so/v/abc", "https://www.instagram.com/reel/abc/", "https://www.tiktok.com/@a/video/1",
            "https://www.facebook.com/watch/?v=1", "https://x.com/a/status/1", "https://www.threads.net/@a/post/1",
            "https://www.reddit.com/r/a/comments/1/", "https://www.pornhub.com/view_video.php?viewkey=abc",
            "https://www.google.com/search?q=a", "https://duckduckgo.com/?q=a",
        )
        val videos = listOf(
            "https://ev-h.phncdn.com/hls/videos/202311/15/441234/1080P_4000K_441234.mp4/master.m3u8?validto=1",
            "https://video.twimg.com/ext_tw_video/1/pu/vid/720x1280/a.mp4", "https://scontent.cdninstagram.com/v/t50/a.mp4",
            "https://v16-webapp.tiktok.com/a/video.mp4", "https://v.redd.it/abc/DASH_720.mp4",
            "https://video.xx.fbcdn.net/v/t42/a.mp4", "https://rr1---sn-a.googlevideo.com/videoplayback",
        )
        pages.forEach { assertFalse(it, AdBlock.blocks(it, null)); assertFalse(it, AdBlock.blocks(it, java.net.URI(it).host)) }
        videos.forEach { assertFalse(it, AdBlock.blocks(it, "www.example.com")) }
    }

    @Test
    fun adBoxesAreHiddenAndWebSocketsSwitchedOffPerSite() {
        assertTrue(AdBlock.hideCss("m.pornhub.com").contains("#pb_template{display:none!important}"))
        assertEquals("", AdBlock.hideCss("vidara.so"))
        assertTrue(AdBlock.noSockets("www.pornhub.com"))
        assertFalse(AdBlock.noSockets("www.tiktok.com"))
    }

    @Test
    fun addressPatterns() {
        val p = AdBlock.pattern("/ad^")
        assertTrue(p.containsMatchIn("/ad?x=1"))
        assertTrue(p.containsMatchIn("/ad"))
        assertFalse(p.containsMatchIn("/adx"))
        assertTrue(AdBlock.pattern("/banner*.gif").containsMatchIn("/banner_300.gif"))
        assertFalse(AdBlock.pattern("/banner*.gif").containsMatchIn("/news/banner.gif"))
        assertEquals(listOf("www.pornhub.com", "www.pornhub.*", "pornhub.com", "pornhub.*"), AdBlock.keys("www.pornhub.com"))
    }
}
