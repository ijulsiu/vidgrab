package app.vidgrab

import android.content.ContentValues
import android.content.Context
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream

/** A file being written to the phone's shared storage, in Download/VidGrab. */
class PendingFile private constructor(
    private val ctx: Context,
    val uri: Uri?,
    val file: File?,
    val displayName: String,
) {
    fun openStream(): OutputStream =
        if (uri != null) ctx.contentResolver.openOutputStream(uri, "wt") ?: throw IOException("Cannot open output")
        else FileOutputStream(file!!)

    private var pfd: ParcelFileDescriptor? = null

    fun newMuxer(fmt: Int = MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4): MediaMuxer {
        if (uri != null && Build.VERSION.SDK_INT >= 26) {
            closeFd()
            val fd = ctx.contentResolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot open output")
            pfd = fd
            return MediaMuxer(fd.fileDescriptor, fmt)
        }
        return MediaMuxer(file!!.absolutePath, fmt)
    }

    private fun closeFd() {
        runCatching { pfd?.close() }
        pfd = null
    }

    /** Makes the file visible to galleries and other apps. */
    fun commit(): Uri? {
        closeFd()
        if (uri != null) {
            if (Build.VERSION.SDK_INT >= 29) {
                ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            return uri
        }
        // Older Android: index the file and wait briefly for its content:// address (needed to open/share it).
        val latch = java.util.concurrent.CountDownLatch(1)
        var scanned: Uri? = null
        MediaScannerConnection.scanFile(ctx, arrayOf(file!!.absolutePath), null) { _, u -> scanned = u; latch.countDown() }
        latch.await(5, java.util.concurrent.TimeUnit.SECONDS)
        return scanned
    }

    fun abort() {
        closeFd()
        runCatching { if (uri != null) ctx.contentResolver.delete(uri, null, null) else file?.delete() }
    }

    companion object {
        private const val FOLDER = "VidGrab"

        /** Everything (videos, sound files, subtitles) goes to Download/VidGrab. */
        fun create(ctx: Context, baseName: String, ext: String, mime: String): PendingFile {
            val name = "$baseName.$ext"
            if (Build.VERSION.SDK_INT >= 29) {
                val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
                val dir = Environment.DIRECTORY_DOWNLOADS
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, "$dir/$FOLDER")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = ctx.contentResolver.insert(collection, values) ?: throw IOException("Cannot create file in shared storage")
                return PendingFile(ctx, uri, null, name)
            }
            @Suppress("DEPRECATION")
            val root = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val dir = File(root, FOLDER).apply { mkdirs() }
            var f = File(dir, name)
            var n = 1
            while (f.exists()) f = File(dir, "$baseName ($n).$ext").also { n++ }
            return PendingFile(ctx, null, f, f.name)
        }
    }
}
