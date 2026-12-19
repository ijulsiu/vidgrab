package app.vidgrab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.AttributeSet
import android.util.LruCache
import android.widget.FrameLayout
import java.io.File

/** A frame with a fixed shape (height = width x [ratio]): 4:5 in the grid, 16:9 for the newest video. */
class RatioFrame @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : FrameLayout(ctx, attrs) {
    var ratio = 1.25f
        set(v) { if (field != v) { field = v; requestLayout() } }

    init { clipToOutline = true } // the picture follows the tile's rounded corners

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        super.onMeasure(widthMeasureSpec, MeasureSpec.makeMeasureSpec((w * ratio).toInt(), MeasureSpec.EXACTLY))
    }
}

/** Text helpers shared by the screens. Pure, so they're unit tested. */
object Ui {
    /** "www.tiktok.com" -> "T", "9gag.com" -> "9": the first letter or digit, for a site's monogram. */
    fun monogram(name: String): String {
        val c = name.removePrefix("www.").removePrefix("m.").firstOrNull { it.isLetterOrDigit() } ?: return "+"
        return c.uppercaseChar().toString()
    }

    /** 42_000 -> "0:42", 3_723_000 -> "1:02:03". */
    fun duration(ms: Long): String {
        val s = (ms + 500) / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    /** A length in seconds as "24:31"; null when unknown (or under a second). */
    fun length(sec: Double?): String? = sec?.takeIf { it >= 1 && it.isFinite() }?.let { duration((it * 1000).toLong()) }

    /** "1080p" for a known height, else "Original". */
    fun quality(height: Int): String = if (height > 0) "${height}p" else "Original"

    /** Indices of the first option of each height, in order: several streams often share one height. */
    fun firstOfEachHeight(heights: List<Int>): List<Int> {
        val seen = HashSet<Int>()
        return heights.indices.filter { seen.add(heights[it]) }
    }

    /** The site name people know, from a page link: "www.instagram.com" -> "Instagram". */
    fun siteName(pageUrl: String): String {
        val host = Uri.parse(pageUrl).host?.lowercase() ?: return ""
        return when (val s = MediaUtil.serviceOf(host)) {
            "x.com" -> "X"
            "doodstream" -> "DoodStream"
            "tiktok.com" -> "TikTok"
            "instagram.com" -> "Instagram"
            "facebook.com" -> "Facebook"
            "threads.com" -> "Threads"
            "reddit.com" -> "Reddit"
            "pornhub.com" -> "Pornhub"
            else -> if (host.contains("vidara")) "vidara" else s.removePrefix("www.")
        }
    }
}

/**
 * Thumbnails and lengths for saved videos. A finished video gets a frame from the file itself;
 * one still downloading shows the post's cover image, if the page had one. Both are cached in app storage.
 */
object Thumbs {
    private const val WIDTH = 360
    private val memory = object : LruCache<Long, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: Long, value: Bitmap) = value.byteCount
    }

    private fun file(ctx: Context, id: Long) = File(ctx.filesDir, "thumbs/$id.jpg")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("thumbs", Context.MODE_PRIVATE)

    fun cached(id: Long): Bitmap? = memory.get(id)

    /** Blocking: call off the main thread. */
    fun load(ctx: Context, e: DownloadStore.Entry): Bitmap? {
        memory.get(e.id)?.let { return it }
        val f = file(ctx, e.id)
        var bmp = if (f.exists()) BitmapFactory.decodeFile(f.path) else null
        if (bmp == null && e.status == DownloadStore.DONE && e.spec.photo) bmp = still(ctx, e)?.also { save(f, it) }
        if (bmp == null && e.status == DownloadStore.DONE && !e.spec.audioOnly && !e.spec.photo) bmp = frame(ctx, e)?.also { save(f, it) }
        if (bmp == null && !e.spec.thumb.isNullOrBlank()) bmp = poster(e.spec)?.also { save(f, it) }
        bmp?.let { memory.put(e.id, it) }
        return bmp
    }

    /** Length in ms, read once from the saved file. */
    fun duration(ctx: Context, e: DownloadStore.Entry): Long? {
        if (e.status != DownloadStore.DONE || e.spec.photo) return null
        val p = prefs(ctx)
        val key = "d${e.id}"
        if (p.contains(key)) return p.getLong(key, 0).takeIf { it > 0 }
        val ms = retriever(ctx, e)?.use { it.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() } ?: 0L
        p.edit().putLong(key, ms).apply()
        return ms.takeIf { it > 0 }
    }

    fun forget(ctx: Context, id: Long) {
        memory.remove(id)
        file(ctx, id).delete()
        prefs(ctx).edit().remove("d$id").apply()
    }

    private fun retriever(ctx: Context, e: DownloadStore.Entry): MediaMetadataRetriever? {
        val uri = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) } ?: return null
        return runCatching { MediaMetadataRetriever().apply { setDataSource(ctx, uri) } }.getOrNull()
    }

    private fun frame(ctx: Context, e: DownloadStore.Entry): Bitmap? = retriever(ctx, e)?.use { r ->
        val len = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
        // A second in, or a third of the way for short clips: the first frame is often black.
        val atUs = minOf(1_000_000L, len * 1000 / 3)
        runCatching { r.getFrameAtTime(atUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) }.getOrNull()?.let { scale(it) }
    }

    /** A saved photo, shrunk for the grid. */
    private fun still(ctx: Context, e: DownloadStore.Entry): Bitmap? {
        val uri = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) } ?: return null
        return runCatching { ctx.contentResolver.openInputStream(uri)?.use { decode(it.readBytes()) } }.getOrNull()
    }

    fun poster(spec: JobSpec): Bitmap? = spec.thumb?.let { url ->
        val headers = spec.headers.filterKeys { it.equals("User-Agent", true) || it.equals("Referer", true) }
        runCatching { decode(Http(headers).bytes(url, retries = 1)) }.getOrNull()
    }

    fun decode(bytes: ByteArray): Bitmap? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0) return null
        var sample = 1
        while (o.outWidth / (sample * 2) >= WIDTH) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        return scale(bmp)
    }

    private fun scale(b: Bitmap): Bitmap =
        if (b.width <= WIDTH) b else Bitmap.createScaledBitmap(b, WIDTH, (b.height.toLong() * WIDTH / b.width).toInt().coerceAtLeast(1), true)

    private fun save(f: File, b: Bitmap) {
        runCatching {
            f.parentFile?.mkdirs()
            f.outputStream().use { b.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        }
    }

    private inline fun <T> MediaMetadataRetriever.use(block: (MediaMetadataRetriever) -> T): T? =
        try { block(this) } catch (_: Exception) { null } finally { runCatching { release() } }
}
