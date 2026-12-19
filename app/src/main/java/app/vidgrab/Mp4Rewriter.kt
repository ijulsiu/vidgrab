package app.vidgrab

import android.media.MediaExtractor
import android.media.MediaFormat
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.TimestampAdjuster
import androidx.media3.common.util.UnstableApi
import androidx.media3.container.Mp4OrientationData
import androidx.media3.extractor.DefaultExtractorInput
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mp4.FragmentedMp4Extractor
import androidx.media3.extractor.mp4.Mp4Extractor
import androidx.media3.extractor.ts.AdtsExtractor
import androidx.media3.extractor.ts.DefaultTsPayloadReaderFactory
import androidx.media3.extractor.ts.TsExtractor
import androidx.media3.muxer.BufferInfo
import androidx.media3.muxer.Mp4Muxer
import java.io.EOFException
import java.io.File
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.channels.FileChannel

/**
 * Builds a standard MP4 from downloaded streams (MPEG-TS, fragmented MP4, ADTS sound) or from a
 * saved MP4, without re-encoding. Written by Media3's MP4 writer instead of Android's MediaMuxer,
 * whose files (B-frame video from HLS) play in Android's own player but stall in Media3-based
 * players such as Google Photos and Telegram.
 *
 * The result has its index at the end; [FastStart] moves it to the front when copying it out.
 */
@OptIn(UnstableApi::class)
object Mp4Rewriter {

    class Result(
        val videoSamples: Int,
        val audioSamples: Int,
        val keyframes: Int,
        val durationUs: Long,
        /** Video frames before the first keyframe, which no player can show. */
        val droppedLead: Int,
        val videoMime: String?,
        val audioMime: String?,
    ) {
        fun describe(): String = buildString {
            append(videoMime ?: "no video")
            if (videoSamples > 0) append(" ($videoSamples frames, $keyframes keyframes)")
            append(", ")
            append(audioMime ?: "no sound")
            if (audioSamples > 0) append(" ($audioSamples frames)")
            append(", %.1f s".format(java.util.Locale.US, durationUs / 1e6))
            if (droppedLead > 0) append(", $droppedLead leading frames dropped")
        }
    }

    /** Most samples a source may hold before its formats are known (memory guard). */
    private const val PRIME_SAMPLES = 120
    private const val PRIME_BYTES = 48L shl 20

    /** Downloads: [video] (which may also carry sound) plus an optional separate [audio] file. */
    fun fromFiles(video: File?, audio: File?, out: File, keepVideo: Boolean = true, keepAudio: Boolean = true): Result {
        val sources = ArrayList<Source>()
        try {
            if (video != null) sources += Media3Source.open(video, wantVideo = keepVideo, wantAudio = keepAudio && audio == null)
            if (audio != null && keepAudio) sources += Media3Source.open(audio, wantVideo = false, wantAudio = true)
            return write(sources, out)
        } finally {
            sources.forEach { runCatching { it.close() } }
        }
    }

    /** A saved file, read with Android's own reader (the one that already plays it). */
    fun fromSaved(fd: FileDescriptor, out: File): Result {
        val src = FrameworkSource(fd)
        try {
            return write(listOf(src), out)
        } finally {
            runCatching { src.close() }
        }
    }

    /* ------------------------------------------------------------------ */

    internal class Track(val video: Boolean) {
        var format: Format? = null
        var muxerId = -1
        var samples = 0
    }

    internal class Sample(val track: Track, val timeUs: Long, val key: Boolean, val data: ByteArray)

    internal abstract class Source {
        val queue = ArrayDeque<Sample>()
        var queuedBytes = 0L
        var ended = false
        var video: Track? = null
        var audio: Track? = null

        /** False for streams without timestamps of their own (plain AAC): they start at 0. */
        open val hasClock = true

        /** Reads a little more of the input, adding to [queue] or setting [ended]. */
        abstract fun step()

        /** True once every track this source will deliver has its format. */
        abstract val ready: Boolean
        abstract fun close()

        fun add(s: Sample) {
            queue.addLast(s); queuedBytes += s.data.size
        }

        fun take(): Sample = queue.removeFirst().also { queuedBytes -= it.data.size }
    }

    private fun write(sources: List<Source>, out: File): Result {
        // Read ahead until each source's formats are known, so all tracks can be declared up front.
        for (s in sources) {
            while (!s.ended && (!s.ready || s.queue.size < PRIME_SAMPLES) && s.queuedBytes < PRIME_BYTES) s.step()
        }
        val tracks = sources.flatMap { listOfNotNull(it.video, it.audio) }.filter { it.format != null }
        val videoTrack = tracks.firstOrNull { it.video }
        val audioTrack = tracks.firstOrNull { !it.video }
        videoTrack?.format?.sampleMimeType?.let { if (it !in Mp4Muxer.SUPPORTED_VIDEO_SAMPLE_MIME_TYPES) throw IOException("MP4 can't hold $it video") }
        audioTrack?.format?.sampleMimeType?.let { if (it !in Mp4Muxer.SUPPORTED_AUDIO_SAMPLE_MIME_TYPES) throw IOException("MP4 can't hold $it sound") }
        if (videoTrack == null && audioTrack == null) throw IOException("No video or sound found")

        // Timestamps start near 0: TS carries clock values, HLS fragments carry stream time.
        // Sources sharing a clock keep their offset to each other (sound in sync with picture).
        fun start(s: Source) = s.queue.filter { it.track.format != null }.minOfOrNull { it.timeUs }
        val shared = sources.filter { it.hasClock }.mapNotNull { start(it) }.minOrNull() ?: 0L
        val bases = sources.associateWith { if (it.hasClock) shared else start(it) ?: 0L }

        var dropped = 0
        var keyframes = 0
        var lastUs = 0L
        FileOutputStream(out).use { fos ->
            val m = Mp4Muxer.Builder(fos).setAttemptStreamableOutputEnabled(false).build()
            try {
                videoTrack?.let { t ->
                    t.muxerId = m.addTrack(t.format!!)
                    val rot = t.format!!.rotationDegrees
                    if (rot == 90 || rot == 180 || rot == 270) m.addMetadataEntry(Mp4OrientationData(rot))
                }
                audioTrack?.let { t -> t.muxerId = m.addTrack(t.format!!) }

                var seenKey = false
                val active = sources.toMutableList()
                while (true) {
                    for (s in active) while (s.queue.isEmpty() && !s.ended) s.step()
                    active.removeAll { it.queue.isEmpty() && it.ended }
                    if (active.isEmpty()) break
                    // Interleave sources by time; a single source keeps its own order.
                    val src = active.minByOrNull { it.queue.first().timeUs - bases.getValue(it) }!!
                    val smp = src.take()
                    val t = smp.track
                    if (t.muxerId < 0) continue
                    if (t.video && !seenKey) {
                        if (!smp.key) { dropped++; continue }
                        seenKey = true
                    }
                    val us = maxOf(0L, smp.timeUs - bases.getValue(src))
                    val key = smp.key || !t.video
                    if (t.video && key) keyframes++
                    m.writeSampleData(t.muxerId, ByteBuffer.wrap(smp.data), BufferInfo(us, smp.data.size, if (key) C.BUFFER_FLAG_KEY_FRAME else 0))
                    t.samples++
                    lastUs = maxOf(lastUs, us)
                }
                if (videoTrack != null && videoTrack.samples == 0) throw IOException("No video frame could be shown (no keyframe)")
            } finally {
                m.close()
            }
        }
        return Result(
            videoTrack?.samples ?: 0, audioTrack?.samples ?: 0, keyframes, lastUs, dropped,
            videoTrack?.format?.sampleMimeType, audioTrack?.format?.sampleMimeType,
        )
    }

    /* ----------------------- Media3 extractors (files) ------------------------ */

    internal class Media3Source private constructor(
        private val raf: RandomAccessFile,
        private val extractor: Extractor,
        private val wantVideo: Boolean,
        private val wantAudio: Boolean,
    ) : Source(), ExtractorOutput {
        private val ch: FileChannel = raf.channel
        private val length = raf.length()
        private val reader = DataReader { b, off, len ->
            if (len == 0) 0 else ch.read(ByteBuffer.wrap(b, off, len)).let { if (it < 0) C.RESULT_END_OF_INPUT else it }
        }
        private var input = DefaultExtractorInput(reader, 0, length)
        private val pos = PositionHolder()
        private var tracksEnded = false

        override val hasClock = extractor !is AdtsExtractor

        init {
            ch.position(0)
            extractor.init(this)
        }

        override val ready: Boolean
            get() = tracksEnded && (video == null || video!!.format != null) && (audio == null || audio!!.format != null)

        override fun step() {
            when (extractor.read(input, pos)) {
                Extractor.RESULT_END_OF_INPUT -> ended = true
                Extractor.RESULT_SEEK -> {
                    ch.position(pos.position)
                    input = DefaultExtractorInput(reader, pos.position, length)
                }
            }
        }

        override fun close() {
            runCatching { extractor.release() }
            raf.close()
        }

        override fun track(id: Int, type: Int): TrackOutput {
            val t = when {
                type == C.TRACK_TYPE_VIDEO && wantVideo && video == null -> Track(true).also { video = it }
                type == C.TRACK_TYPE_AUDIO && wantAudio && audio == null -> Track(false).also { audio = it }
                else -> null
            }
            return Out(t)
        }

        override fun endTracks() {
            tracksEnded = true
        }

        override fun seekMap(seekMap: SeekMap) {}

        /** Collects a track's bytes and cuts them into samples as the extractor commits them. */
        private inner class Out(private val track: Track?) : TrackOutput {
            private var buf = ByteArray(if (track == null) 0 else 1 shl 16)
            private var len = 0
            private val scratch = ByteArray(8192)

            private fun room(n: Int) {
                if (len + n > buf.size) buf = buf.copyOf(maxOf(len + n, buf.size * 2))
            }

            override fun format(format: Format) {
                if (track != null && track.format == null) track.format = format
            }

            override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
                if (track == null) {
                    val n = input.read(scratch, 0, minOf(length, scratch.size))
                    if (n == C.RESULT_END_OF_INPUT && !allowEndOfInput) throw EOFException()
                    return n
                }
                room(length)
                val n = input.read(buf, len, length)
                if (n == C.RESULT_END_OF_INPUT) {
                    if (allowEndOfInput) return n
                    throw EOFException()
                }
                len += n
                return n
            }

            override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
                if (track == null) {
                    data.skipBytes(length); return
                }
                room(length)
                data.readBytes(buf, len, length)
                len += length
            }

            override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
                if (track == null) return
                val start = len - offset - size
                if (start >= 0 && size > 0 && track.format != null) {
                    add(Sample(track, timeUs, flags and C.BUFFER_FLAG_KEY_FRAME != 0, buf.copyOfRange(start, start + size)))
                }
                // Bytes after this sample already belong to the next one.
                System.arraycopy(buf, len - offset, buf, 0, offset)
                len = offset
            }
        }

        companion object {
            fun open(f: File, wantVideo: Boolean, wantAudio: Boolean): Media3Source {
                val raf = RandomAccessFile(f, "r")
                try {
                    val ex = pick(raf) ?: throw IOException("Unknown stream type")
                    return Media3Source(raf, ex, wantVideo, wantAudio)
                } catch (e: Exception) {
                    raf.close(); throw e
                }
            }

            /** Chooses the reader from the file's first bytes. */
            internal fun pick(raf: RandomAccessFile): Extractor? {
                val head = ByteArray(12)
                raf.seek(0)
                val n = raf.read(head)
                if (n < 8) return null
                fun at(i: Int) = head[i].toInt() and 0xFF
                if (at(0) == 0x47) {
                    val second = if (raf.length() > 188) { raf.seek(188); raf.read() } else 0x47
                    if (second == 0x47) {
                        // Frames are split at access unit delimiters, as Media3's own players do for TS.
                        val payload = DefaultTsPayloadReaderFactory(0)
                        return TsExtractor(TsExtractor.MODE_SINGLE_PMT, TimestampAdjuster(TimestampAdjuster.MODE_NO_OFFSET), payload)
                    }
                }
                if ((at(0) == 0xFF && (at(1) and 0xF6) == 0xF0) || String(head, 0, 3, Charsets.ISO_8859_1) == "ID3") {
                    return AdtsExtractor()
                }
                val boxes = FastStart.boxes(raf)
                if (boxes.isEmpty()) return null
                return if (boxes.any { it.type == "moof" }) FragmentedMp4Extractor() else Mp4Extractor()
            }
        }
    }

    /* ----------------- Android's extractor (saved files on the phone) ----------------- */

    internal class FrameworkSource(fd: FileDescriptor) : Source() {
        private val ex = MediaExtractor()
        private val map = HashMap<Int, Track>()
        private var buf = ByteBuffer.allocate(1 shl 20)

        init {
            ex.setDataSource(fd)
            for (i in 0 until ex.trackCount) {
                val mf = ex.getTrackFormat(i)
                val mime = mf.getString(MediaFormat.KEY_MIME) ?: continue
                val isVideo = MimeTypes.isVideo(mime)
                if (!isVideo && !MimeTypes.isAudio(mime)) continue
                if ((isVideo && video != null) || (!isVideo && audio != null)) continue
                val t = Track(isVideo)
                t.format = MediaFormatUtil.createFormatFromMediaFormat(mf)
                if (isVideo) video = t else audio = t
                map[i] = t
                ex.selectTrack(i)
                if (mf.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                    buf = ByteBuffer.allocate(maxOf(buf.capacity(), mf.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)))
                }
            }
        }

        override val ready get() = true

        override fun step() {
            val idx = ex.sampleTrackIndex
            if (idx < 0) {
                ended = true; return
            }
            val t = map[idx]
            if (t != null) {
                var n: Int
                while (true) {
                    buf.clear()
                    n = try {
                        ex.readSampleData(buf, 0)
                    } catch (x: IllegalArgumentException) {
                        // Buffer too small for this frame.
                        if (buf.capacity() >= (64 shl 20)) throw IOException("A frame is too large")
                        buf = ByteBuffer.allocate(buf.capacity() * 2)
                        continue
                    }
                    break
                }
                if (n > 0) {
                    val data = ByteArray(n)
                    buf.position(0)
                    buf.get(data, 0, n)
                    add(Sample(t, ex.sampleTime, ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0, data))
                }
            }
            if (!ex.advance()) ended = true
        }

        override fun close() = ex.release()
    }
}
