package app.vidgrab

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.util.Log
import java.nio.ByteBuffer

/**
 * Rewraps downloaded streams (MPEG-TS, fragmented MP4, WebM, AAC) into a regular MP4 or WebM
 * without re-encoding. Merges a video-only and an audio-only input, or keeps just the sound.
 */
object Remuxer {
    private const val TAG = "Remuxer"
    private val WEBM_CODECS = setOf("video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9", "audio/vorbis", "audio/opus")

    private class Source(val extractor: MediaExtractor, val tracks: Map<Int, MediaFormat>) {
        val muxerTracks = HashMap<Int, Int>()
    }

    /**
     * @param newMuxer creates the output for the chosen MediaMuxer.OutputFormat (MP4 or WebM).
     * @return the output format used, or null if the inputs couldn't be converted.
     */
    fun mux(
        inputs: List<String>,
        newMuxer: (Int) -> MediaMuxer,
        keepVideo: Boolean = true,
        keepAudio: Boolean = true,
    ): Int? {
        val extractors = mutableListOf<MediaExtractor>()
        var muxer: MediaMuxer? = null
        var started = false
        return try {
            val sources = mutableListOf<Source>()
            var haveVideo = false
            var haveAudio = false
            var maxInput = 1 shl 20
            for (path in inputs) {
                val ex = MediaExtractor()
                extractors += ex
                ex.setDataSource(path)
                val picked = LinkedHashMap<Int, MediaFormat>()
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    val isVideo = mime.startsWith("video/") && keepVideo
                    val isAudio = mime.startsWith("audio/") && keepAudio
                    if ((isVideo && !haveVideo) || (isAudio && !haveAudio)) {
                        ex.selectTrack(i)
                        picked[i] = f
                        if (f.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                            maxInput = maxOf(maxInput, f.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                        }
                        if (isVideo) haveVideo = true else haveAudio = true
                    }
                }
                if (picked.isNotEmpty()) sources += Source(ex, picked)
            }
            if (sources.isEmpty()) return null

            val mimes = sources.flatMap { s -> s.tracks.values.mapNotNull { it.getString(MediaFormat.KEY_MIME) } }
            val format = if (mimes.all { it in WEBM_CODECS }) MediaMuxer.OutputFormat.MUXER_OUTPUT_WEBM
            else MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4
            val m = newMuxer(format)
            muxer = m
            for (s in sources) for ((i, f) in s.tracks) s.muxerTracks[i] = m.addTrack(f)

            val base = sources.map { it.extractor.sampleTime }.filter { it >= 0 }.minOrNull() ?: 0L
            m.start()
            started = true
            val buf = ByteBuffer.allocateDirect(maxOf(maxInput, 4 shl 20))
            val info = MediaCodec.BufferInfo()
            val active = sources.toMutableList()
            while (active.isNotEmpty()) {
                // Interleave by timestamp across inputs.
                val src = active.minByOrNull { it.extractor.sampleTime.let { t -> if (t < 0) Long.MAX_VALUE else t } }!!
                val ex = src.extractor
                val track = src.muxerTracks[ex.sampleTrackIndex]
                if (track == null) {
                    if (!ex.advance()) active.remove(src)
                    continue
                }
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                if (size < 0) {
                    active.remove(src)
                    continue
                }
                val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                info.set(0, size, maxOf(0L, ex.sampleTime - base), flags)
                m.writeSampleData(track, buf, info)
                if (!ex.advance()) active.remove(src)
            }
            started = false
            m.stop()
            format
        } catch (e: Exception) {
            Log.w(TAG, "Remux failed", e)
            DebugLog.log("Remux failed: ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            extractors.forEach { runCatching { it.release() } }
            if (muxer != null) {
                if (started) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }
        }
    }
}
