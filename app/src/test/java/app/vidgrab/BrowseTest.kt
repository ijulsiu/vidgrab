package app.vidgrab

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class PrivateDnsTest {
    @Test
    fun buildsAQuestion() {
        val q = PrivateDns.query("www.example.com.", 1)
        // Header: id 0, recursion desired, one question.
        assertArrayEquals(byteArrayOf(0, 0, 1, 0, 0, 1, 0, 0, 0, 0, 0, 0), q.copyOfRange(0, 12))
        val name = byteArrayOf(3) + "www".toByteArray() + byteArrayOf(7) + "example".toByteArray() + byteArrayOf(3) + "com".toByteArray() + byteArrayOf(0)
        assertArrayEquals(name, q.copyOfRange(12, 12 + name.size))
        assertArrayEquals(byteArrayOf(0, 1, 0, 1), q.copyOfRange(12 + name.size, q.size))
    }

    /** A response to [question]: a CNAME, then A records, all naming the question by a pointer. */
    private fun response(question: ByteArray, rcode: Int, records: List<Triple<Int, Int, ByteArray>>): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0x81.toByte(), (0x80 or rcode).toByte(), 0, 1, 0, records.size.toByte(), 0, 0, 0, 0))
        out.write(question.copyOfRange(12, question.size))
        records.forEach { (type, ttl, data) ->
            out.write(byteArrayOf(0xC0.toByte(), 12)) // pointer to the name in the question
            out.write(byteArrayOf(0, type.toByte(), 0, 1))
            out.write(byteArrayOf((ttl ushr 24).toByte(), (ttl ushr 16).toByte(), (ttl ushr 8).toByte(), ttl.toByte()))
            out.write(byteArrayOf((data.size ushr 8).toByte(), data.size.toByte()))
            out.write(data)
        }
        return out.toByteArray()
    }

    @Test
    fun readsAddressesPastCnamesWithTheSmallestTtl() {
        val q = PrivateDns.query("video.example.com", 1)
        val cname = byteArrayOf(3) + "cdn".toByteArray() + byteArrayOf(0xC0.toByte(), 18)
        val msg = response(q, 0, listOf(
            Triple(5, 3600, cname),
            Triple(1, 300, byteArrayOf(93, 184.toByte(), 216.toByte(), 34)),
            Triple(1, 120, byteArrayOf(10, 0, 0, 1)),
        ))
        val a = PrivateDns.parse(msg, 1)
        assertEquals(2, a.addresses.size)
        assertArrayEquals(byteArrayOf(93, 184.toByte(), 216.toByte(), 34), a.addresses[0])
        assertEquals(120, a.ttl)
        // Asking for AAAA in the same message finds none.
        assertTrue(PrivateDns.parse(msg, 28).addresses.isEmpty())
    }

    @Test
    fun readsIpv6AndRefusals() {
        val q = PrivateDns.query("example.com", 28)
        val v6 = ByteArray(16) { if (it == 15) 1 else 0 }
        assertArrayEquals(v6, PrivateDns.parse(response(q, 0, listOf(Triple(28, 60, v6))), 28).addresses.single())
        // NXDOMAIN (rcode 3): nothing, even if records were attached.
        val nx = PrivateDns.parse(response(q, 3, listOf(Triple(28, 60, v6))), 28)
        assertTrue(nx.addresses.isEmpty())
        assertEquals(0, nx.ttl)
    }
}

class HistoryListTest {
    @Test
    fun newestFirstWithoutRepeatsOfTheSamePage() {
        val h = HistoryList()
        h.add("https://a.test/", "A", 1)
        h.add("https://b.test/", "", 2)
        h.add("https://b.test/", "B", 3) // reload: refreshes, no copy
        h.add("about:blank", "x", 4) // not a web page
        assertEquals(listOf("https://b.test/", "https://a.test/"), h.items.map { it.url })
        assertEquals("B", h.items[0].title)
        assertEquals(3L, h.items[0].time)
        // Going back to a page further down is a new visit at the top.
        h.add("https://a.test/", "A", 5)
        assertEquals(3, h.items.size)
    }

    @Test
    fun keepsOnlyTheNewestUpToTheCap() {
        val h = HistoryList(cap = 3)
        for (i in 1..5) h.add("https://s.test/$i", "", i.toLong())
        assertEquals(listOf("5", "4", "3"), h.items.map { it.url.substringAfterLast('/') })
    }

    @Test
    fun titlesArriveLateAndSearchMatchesTitleOrAddress() {
        val h = HistoryList()
        h.add("https://www.reddit.com/r/videos", "", 1)
        h.add("https://x.com/home", "", 2)
        h.setTitle("https://www.reddit.com/r/videos", "Videos")
        h.setTitle("https://x.com/home", "https://x.com/home") // an address isn't a title
        assertEquals("Videos", h.items[1].title)
        assertEquals("", h.items[0].title)
        assertEquals(listOf("https://www.reddit.com/r/videos"), h.search(" VIDEOS ").map { it.url })
        assertEquals(listOf("https://x.com/home"), h.search("x.com").map { it.url })
        assertEquals(2, h.search("").size)
    }
}

class MonogramTest {
    @Test
    fun firstLetterOrDigitOfTheSite() {
        assertEquals("T", Ui.monogram("www.tiktok.com"))
        assertEquals("F", Ui.monogram("m.facebook.com"))
        assertEquals("9", Ui.monogram("9gag.com"))
        assertEquals("X", Ui.monogram("x"))
        assertEquals("+", Ui.monogram(""))
    }
}

class CaptionCleanTest {
    @Test
    fun dropsThePagesSeeMoreButtons() {
        assertEquals(
            "FALAFEL written recipe below\nThis is the best falafel recipe",
            MediaUtil.cleanCaption("See more\nFALAFEL written recipe below\nThis is the best falafel recipe"),
        )
        assertEquals("Long caption text", MediaUtil.cleanCaption("Long caption text... more"))
        assertEquals("Long caption text", MediaUtil.cleanCaption("Long caption text\nSee less"))
        // Words inside a sentence stay.
        assertEquals("I want more falafel", MediaUtil.cleanCaption("I want more falafel"))
    }
}

class UpdaterTest {
    @Test
    fun comparesVersionsByNumber() {
        assertTrue(Updater.isNewer("3.10", "3.9"))
        assertTrue(Updater.isNewer("v3.7", "3.6"))
        assertTrue(Updater.isNewer("4.0", "3.12.1"))
        assertTrue(!Updater.isNewer("3.6", "3.6"))
        assertTrue(!Updater.isNewer("3.5.9", "3.6"))
    }

    @Test
    fun readsTheReleasesApk() {
        val json = """{"tag_name":"v3.8","body":"New things","assets":[
            {"name":"notes.txt","browser_download_url":"https://x.test/notes.txt"},
            {"name":"VidGrab-3.8.apk","browser_download_url":"https://x.test/VidGrab-3.8.apk"}]}"""
        val r = Updater.parse(json)!!
        assertEquals("3.8", r.version)
        assertEquals("https://x.test/VidGrab-3.8.apk", r.apkUrl)
        assertEquals("New things", r.notes)
        // A release without an APK isn't an update.
        assertTrue(Updater.parse("""{"tag_name":"v3.9","assets":[]}""") == null)
    }
}

class DesktopAgentTest {
    @Test
    fun keepsThePhonesChromeVersion() {
        val mobile = "Mozilla/5.0 (Linux; Android 15; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.6778.81 Mobile Safari/537.36"
        val d = BrowserActivity.desktopAgent(mobile)
        assertTrue(d.contains("Chrome/131.0.6778.81 Safari/537.36"))
        assertTrue(!d.contains("Mobile") && !d.contains("Android"))
    }
}
