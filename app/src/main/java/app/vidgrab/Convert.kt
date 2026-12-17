package app.vidgrab

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Typeface
import android.media.MediaCodecList
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.Transformer

/** What a conversion makes. Stored on the job as a short string so it can be retried. */
data class ConvertOptions(val format: Format, val shortSide: Int = 0, val mute: Boolean = false) {
    enum class Format { MP4, HEVC, SOUND }

    val ext get() = if (format == Format.SOUND) "m4a" else "mp4"
    val mime get() = if (format == Format.SOUND) "audio/mp4" else "video/mp4"

    /** Goes after the original name: "Falafel (720p).mp4", "Falafel (sound).m4a". */
    fun label(): String {
        if (format == Format.SOUND) return "sound"
        val parts = ArrayList<String>()
        if (format == Format.HEVC) parts += "H.265"
        if (shortSide > 0) parts += "${shortSide}p"
        if (mute) parts += "muted"
        return parts.joinToString(" ").ifEmpty { "MP4" }
    }

    fun encode() = "${format.name}|$shortSide|${if (mute) 1 else 0}"

    companion object {
        fun decode(s: String?): ConvertOptions? {
            val p = s?.split('|') ?: return null
            val f = runCatching { Format.valueOf(p[0]) }.getOrNull() ?: return null
            return ConvertOptions(f, p.getOrNull(1)?.toIntOrNull() ?: 0, p.getOrNull(2) == "1")
        }

        /**
         * The output height that gives the picture a short side of [target], keeping its shape, or null
         * when the video is already that small (never upscale). Width and height are as shown on screen.
         */
        fun outputHeight(width: Int, height: Int, target: Int): Int? {
            if (target <= 0 || width <= 0 || height <= 0) return null
            val short = minOf(width, height)
            if (short <= target) return null
            val h = if (height <= width) target else Math.round(height.toDouble() * target / width).toInt()
            return h + (h and 1) // encoders want even sizes
        }
    }
}

/** Re-encodes a saved file with Media3 Transformer. Must be used on the thread of [looper]. */
@OptIn(UnstableApi::class)
object Converter {

    fun canMakeHevc(): Boolean = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MimeTypes.VIDEO_H265, true) }
        }
    }.getOrDefault(false)

    /** Width and height as displayed (rotation applied), or null if the file has no picture or can't be read. */
    fun videoSize(ctx: Context, uri: Uri): Pair<Int, Int>? {
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val w = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
            val h = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
            val rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) h to w else w to h
        } catch (e: Exception) {
            null
        } finally {
            runCatching { r.release() }
        }
    }

    interface Done {
        fun ok()
        fun failed(message: String)
    }

    fun start(ctx: Context, looper: Looper, src: Uri, opt: ConvertOptions, outHeight: Int?, outPath: String, done: Done): Transformer {
        val b = Transformer.Builder(ctx)
            .setLooper(looper)
            .setAudioMimeType(MimeTypes.AUDIO_AAC)
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: androidx.media3.transformer.Composition, exportResult: androidx.media3.transformer.ExportResult) = done.ok()
                override fun onError(
                    composition: androidx.media3.transformer.Composition,
                    exportResult: androidx.media3.transformer.ExportResult,
                    exportException: ExportException,
                ) = done.failed(explain(exportException))
            })
        if (opt.format != ConvertOptions.Format.SOUND) {
            b.setVideoMimeType(if (opt.format == ConvertOptions.Format.HEVC) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264)
        }
        val t = b.build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(src))
            .setRemoveVideo(opt.format == ConvertOptions.Format.SOUND)
            .setRemoveAudio(opt.mute && opt.format != ConvertOptions.Format.SOUND)
        if (outHeight != null && opt.format != ConvertOptions.Format.SOUND) {
            item.setEffects(Effects(emptyList(), listOf(Presentation.createForHeight(outHeight))))
        }
        t.start(item.build(), outPath)
        return t
    }

    private fun explain(e: ExportException): String = when (e.errorCode / 1000) {
        2 -> "Couldn't read the original file. It may have been moved or deleted."
        3 -> "This phone can't read this video's format."
        4 -> "This phone can't make that format. Try MP4 or a smaller size."
        else -> "Conversion failed (${e.errorCodeName})."
    }
}

/** The "Convert" sheet: pick a format, a size and what happens to the sound, then it runs in the background. */
object ConvertDialog {

    private val SIZES = listOf(0, 1080, 720, 480)

    fun show(a: Activity, e: DownloadStore.Entry) {
        val uri = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) } ?: return
        Thread {
            val size = Converter.videoSize(a, uri)
            val hevc = Converter.canMakeHevc()
            a.runOnUiThread { if (!a.isFinishing) build(a, e, uri, size, hevc) }
        }.start()
    }

    private fun build(a: Activity, e: DownloadStore.Entry, uri: Uri, size: Pair<Int, Int>?, hevc: Boolean) {
        val dp = a.resources.displayMetrics.density
        fun px(v: Int) = (v * dp).toInt()
        val short = size?.let { minOf(it.first, it.second) } ?: 0
        val hasVideo = size != null

        var format = if (hasVideo) ConvertOptions.Format.MP4 else ConvertOptions.Format.SOUND
        var side = 0
        var mute = false

        val col = LinearLayout(a).apply { orientation = LinearLayout.VERTICAL; setPadding(px(24), px(4), px(24), 0) }
        fun section(title: String): Pair<TextView, LinearLayout> {
            val t = TextView(a).apply {
                text = title
                setTextColor(a.getColor(R.color.text_dim))
                textSize = 13f
                setPadding(0, px(14), 0, px(6))
            }
            val row = LinearLayout(a).apply { orientation = LinearLayout.HORIZONTAL }
            col.addView(t)
            col.addView(HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false; addView(row) })
            return t to row
        }
        val (_, formatRow) = section("Format")
        val (sizeTitle, sizeRow) = section("Size")
        val (soundTitle, soundRow) = section("Sound")
        val note = TextView(a).apply {
            setTextColor(a.getColor(R.color.text_dim))
            textSize = 13f
            setPadding(0, px(16), 0, px(4))
            text = "Makes a new file next to the original. Long videos take a while, and you can leave the app while it works."
        }
        col.addView(note)

        lateinit var redraw: () -> Unit
        fun fill(row: LinearLayout, options: List<Pair<String, Boolean>>, pick: (Int) -> Unit) {
            row.removeAllViews()
            options.forEachIndexed { i, (label, on) ->
                row.addView(Ui.chip(a, label, on) { pick(i); redraw() }, LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginEnd = px(8) })
            }
        }
        val formats = buildList {
            if (hasVideo) add(ConvertOptions.Format.MP4 to "MP4")
            if (hasVideo && hevc) add(ConvertOptions.Format.HEVC to "Smaller (H.265)")
            add(ConvertOptions.Format.SOUND to "Sound only")
        }
        val sizes = SIZES.filter { it == 0 || it < short }
        redraw = {
            fill(formatRow, formats.map { it.second to (it.first == format) }) { format = formats[it].first }
            val video = format != ConvertOptions.Format.SOUND
            sizeTitle.visibility = if (video && sizes.size > 1) View.VISIBLE else View.GONE
            (sizeRow.parent as View).visibility = sizeTitle.visibility
            soundTitle.visibility = if (video) View.VISIBLE else View.GONE
            (soundRow.parent as View).visibility = soundTitle.visibility
            fill(sizeRow, sizes.map { (if (it == 0) "Original${if (short > 0) " (${short}p)" else ""}" else "${it}p") to (it == side) }) { side = sizes[it] }
            fill(soundRow, listOf("Keep" to !mute, "Mute" to mute)) { mute = it == 1 }
        }
        redraw()

        AlertDialog.Builder(a)
            .setTitle("Convert")
            .setView(android.widget.ScrollView(a).apply { addView(col) })
            .setPositiveButton("Convert") { _, _ ->
                val opt = ConvertOptions(format, if (format == ConvertOptions.Format.SOUND) 0 else side, mute && format != ConvertOptions.Format.SOUND)
                val base = (e.savedName ?: e.spec.title).substringBeforeLast('.')
                val spec = JobSpec(
                    url = uri.toString(), audioUrl = null, title = "$base (${opt.label()})", pageUrl = e.spec.pageUrl,
                    headers = emptyMap(), audioOnly = opt.format == ConvertOptions.Format.SOUND, caption = e.spec.caption,
                    thumb = e.spec.thumb, convert = opt.encode(), sourceId = e.id,
                )
                DownloadService.enqueue(a, spec)
                Toast.makeText(a, "Converting. It shows in your saved list.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}

/** A choice chip, matching the share panel's. */
fun Ui.chip(ctx: Context, label: String, on: Boolean, onClick: () -> Unit): TextView {
    val d = ctx.resources.displayMetrics.density
    return TextView(ctx).apply {
        text = if (on) "✓ $label" else label
        isSelected = on
        gravity = Gravity.CENTER
        minHeight = (44 * d).toInt()
        minWidth = (64 * d).toInt()
        setPadding((14 * d).toInt(), 0, (14 * d).toInt(), 0)
        textSize = 15f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        setTextColor(ctx.getColorStateList(R.color.chip_text))
        setBackgroundResource(R.drawable.chip)
        stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(ctx, R.animator.press)
        isClickable = true
        isFocusable = true
        contentDescription = label + if (on) ", selected" else ""
        setOnClickListener { onClick() }
    }
}
