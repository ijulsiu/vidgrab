package app.vidgrab

import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.Mp4Extractor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Downloads rebuilt as MP4, then read back with Media3's MP4 reader: the reader used by
 * Google Photos, Telegram and most other players outside VidGrab.
 * Set REWRAP_KEEP to a folder to keep the outputs for checking with ffprobe.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class Mp4RewriterTest {

    private fun fixture(name: String): File {
        val url = javaClass.classLoader!!.getResource("media/$name")!!
        return File(url.toURI())
    }

    private class ReadTrack(val type: Int) {
        var format: Format? = null
        val times = ArrayList<Long>()
        val keys = ArrayList<Boolean>()
        var bytes = 0L
    }

    /** Every sample's time and key flag, as Media3's Mp4Extractor reports them. */
    private fun readBack(f: File): List<ReadTrack> {
        val tracks = ArrayList<ReadTrack>()
        RandomAccessFile(f, "r").use { raf ->
            val ch = raf.channel
            val reader = DataReader { b, o, l -> if (l == 0) 0 else ch.read(ByteBuffer.wrap(b, o, l)).let { if (it < 0) C.RESULT_END_OF_INPUT else it } }
            val ex = Mp4Extractor()
            ex.init(object : ExtractorOutput {
                override fun track(id: Int, type: Int): TrackOutput {
                    val t = ReadTrack(type).also { tracks += it }
                    return object : TrackOutput {
                        val scratch = ByteArray(1 shl 16)
                        override fun format(format: Format) { t.format = format }
                        override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                            val n = input.read(scratch, 0, minOf(length, scratch.size))
                            if (n > 0) t.bytes += n
                            return n
                        }
                        override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                            data.skipBytes(length); t.bytes += length
                        }
                        override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                            t.times += timeUs; t.keys += flags and C.BUFFER_FLAG_KEY_FRAME != 0
                        }
                    }
                }
                override fun endTracks() {}
                override fun seekMap(seekMap: SeekMap) {}
            })
            var input = DefaultExtractorInput(reader, 0, raf.length())
            val pos = PositionHolder()
            while (true) {
                when (ex.read(input, pos)) {
                    Extractor.RESULT_END_OF_INPUT -> break
                    Extractor.RESULT_SEEK -> {
                        ch.position(pos.position); input = DefaultExtractorInput(reader, pos.position, raf.length())
                    }
                }
            }
        }
        return tracks
    }

    /** Rewrites, moves the index to the front, and checks what a Media3 player would see. */
    private fun check(label: String, video: File?, audio: File?, expectFrames: Int, expectAudio: Boolean, maxStartUs: Long = 70_000) {
        val tmp = File.createTempFile("rewrite", ".mp4")
        val r = Mp4Rewriter.fromFiles(video, audio, tmp)
        val bytes = ByteArrayOutputStream()
        assertTrue("index moved to the front", FastStart.copy(tmp, bytes))
        val out = File.createTempFile("final", ".mp4")
        out.writeBytes(bytes.toByteArray())
        System.getenv("REWRAP_KEEP")?.let { dir -> out.copyTo(File(dir, "$label.mp4"), overwrite = true) }

        val order = RandomAccessFile(out, "r").use { raf -> FastStart.boxes(raf).map { it.type } }
        assertEquals("ftyp", order.first())
        assertTrue("moov before mdat: $order", order.indexOf("moov") < order.indexOf("mdat"))
        assertTrue(FastStart.isFastStart(out))

        val back = readBack(out)
        val v = back.first { it.type == C.TRACK_TYPE_VIDEO }
        assertEquals("video/avc", v.format!!.sampleMimeType)
        assertEquals(expectFrames, v.times.size)
        assertEquals(expectFrames, r.videoSamples)
        assertTrue("first frame is a keyframe", v.keys.first())
        assertTrue("more than one keyframe", v.keys.count { it } >= 2)
        // B-frames: decode order differs from display order, but display times are all distinct and start at 0.
        val shown = v.times.sorted()
        assertTrue("first frame shown at ${shown.first()}", shown.first() in 0..maxStartUs)
        assertEquals("no repeated times", shown.size, shown.toSet().size)
        assertFalse("B-frame order kept", v.times == shown)
        val step = shown.zipWithNext { a, b -> b - a }
        assertTrue("even frame spacing: ${step.distinct()}", step.all { it in 33_000L..34_000L })
        val a = back.firstOrNull { it.type == C.TRACK_TYPE_AUDIO }
        if (expectAudio) {
            assertEquals("audio/mp4a-latm", a!!.format!!.sampleMimeType)
            assertTrue(a.times.size > 200)
            assertTrue("sound starts with the picture", a.times.first() < 100_000)
        } else {
            assertTrue(a == null)
        }
        tmp.delete(); out.delete()
    }

    @Test
    fun tsWithBFramesAndSound() = check("ts", fixture("hls_ts.ts"), null, 180, expectAudio = true)

    @Test
    fun fragmentedMp4() = check("fmp4", fixture("hls_fmp4.mp4"), null, 180, expectAudio = true)

    @Test
    fun separateVideoAndSound() = check("split", fixture("video_only.ts"), fixture("audio_only.aac"), 180, expectAudio = true)

    @Test
    fun soundOnly() {
        val tmp = File.createTempFile("rewrite", ".m4a")
        val r = Mp4Rewriter.fromFiles(fixture("hls_ts.ts"), null, tmp, keepVideo = false)
        assertEquals(0, r.videoSamples)
        assertTrue(r.audioSamples > 200)
        val back = readBack(tmp)
        assertEquals(listOf(C.TRACK_TYPE_AUDIO), back.map { it.type })
        tmp.delete()
    }

    @Test
    fun alreadyFastStartIsCopiedUnchanged() {
        val src = fixture("tiny.mp4")
        val bytes = ByteArrayOutputStream()
        val moved = FastStart.copy(src, bytes)
        if (!moved) assertTrue(bytes.toByteArray().contentEquals(src.readBytes()))
    }
}
