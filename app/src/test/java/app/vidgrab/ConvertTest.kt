package app.vidgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ConvertOptionsTest {
    @Test
    fun namesTheNewFile() {
        assertEquals("720p", ConvertOptions(ConvertOptions.Format.MP4, 720).label())
        assertEquals("H.265", ConvertOptions(ConvertOptions.Format.HEVC).label())
        assertEquals("H.265 480p muted", ConvertOptions(ConvertOptions.Format.HEVC, 480, mute = true).label())
        assertEquals("MP4", ConvertOptions(ConvertOptions.Format.MP4).label())
        assertEquals("sound", ConvertOptions(ConvertOptions.Format.SOUND, 720, mute = true).label())
        assertEquals("m4a", ConvertOptions(ConvertOptions.Format.SOUND).ext)
    }

    @Test
    fun survivesBeingStored() {
        val o = ConvertOptions(ConvertOptions.Format.HEVC, 720, mute = true)
        assertEquals(o, ConvertOptions.decode(o.encode()))
        assertNull(ConvertOptions.decode("NOPE|1|0"))
        assertNull(ConvertOptions.decode(null))
    }

    @Test
    fun scalesByTheShortSideAndNeverUp() {
        assertEquals(720, ConvertOptions.outputHeight(1920, 1080, 720)) // landscape
        assertEquals(1280, ConvertOptions.outputHeight(1080, 1920, 720)) // portrait keeps its shape
        assertEquals(854, ConvertOptions.outputHeight(720, 1281, 480)) // rounded to an even number
        assertNull(ConvertOptions.outputHeight(1280, 720, 720)) // already that size
        assertNull(ConvertOptions.outputHeight(640, 360, 720)) // smaller: leave it
        assertNull(ConvertOptions.outputHeight(1920, 1080, 0)) // original size
    }

    @Test
    fun conversionJobsKeepTheirSettings() {
        val spec = JobSpec("content://x/1", null, "Falafel (720p)", "https://www.tiktok.com/@a/video/1", emptyMap(),
            convert = "MP4|720|0", sourceId = 42)
        val back = JobSpec.fromJson(spec.toJson())
        assertEquals("MP4|720|0", back.convert)
        assertEquals(42L, back.sourceId)
        assertNull(JobSpec.fromJson(JobSpec("u", null, "t", "p", emptyMap()).toJson()).convert)
    }
}

class SubtitlePlaybackTest {
    private val cues = Subtitles.parse(
        """
        1
        00:00:01,000 --> 00:00:03,000
        Add the chickpeas

        2
        00:00:02,500 --> 00:00:04,000
        <i>Blend</i> & taste

        3
        00:01:00,000 --> 00:01:02,000
        Done
        """.trimIndent(),
    ).sortedBy { it.start }

    @Test
    fun findsWhatShowsWhen() {
        assertNull(Subtitles.at(cues, 500))
        assertEquals("Add the chickpeas", Subtitles.at(cues, 1000))
        assertEquals("Add the chickpeas\n<i>Blend</i> & taste", Subtitles.at(cues, 2700)) // overlap stacks
        assertNull(Subtitles.at(cues, 4000)) // end is exclusive
        assertEquals("Done", Subtitles.at(cues, 61_000))
        assertNull(Subtitles.at(emptyList(), 1000))
    }

    @Test
    fun keepsItalicsButNothingElse() {
        assertEquals("<i>Blend</i> &amp; taste<br>&lt;script&gt;", Subtitles.html("<i>Blend</i> & taste\n<script>"))
    }

    @Test
    fun readsOldEncodings() {
        assertEquals("Crème brûlée", Subtitles.decode("Crème brûlée".toByteArray(Charsets.UTF_8)))
        assertEquals("Crème", Subtitles.decode(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "Crème".toByteArray()))
        assertEquals("Crème brûlée", Subtitles.decode("Crème brûlée".toByteArray(charset("windows-1252"))))
        assertEquals("Hi", Subtitles.decode(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "Hi".toByteArray(Charsets.UTF_16LE)))
    }
}
