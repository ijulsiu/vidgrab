package app.vidgrab

import android.content.ContentUris
import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Library > hold a video > Check file: what the phone's media library says about a saved file and what is
 * actually inside it, for when other players won't open it. Names, sizes and codecs only; no content.
 */
object FileCheck {

    /** The same file under the phone's video library, which galleries and players know best (null if it isn't there). */
    fun videoUri(ctx: Context, uri: Uri): Uri? {
        if (Build.VERSION.SDK_INT < 29 || uri.authority != MediaStore.AUTHORITY) return null
        val id = runCatching { ContentUris.parseId(uri) }.getOrNull()?.takeIf { it >= 0 } ?: return null
        val video = ContentUris.withAppendedId(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), id)
        val found = runCatching {
            ctx.contentResolver.query(video, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.count > 0 }
        }.getOrNull() == true
        return if (found) video else null
    }

    fun run(ctx: Context, uri: Uri): String = buildString {
        appendLine("File check: $uri")
        // 1. The media library's entry.
        val cols = buildList {
            add(MediaStore.MediaColumns.DISPLAY_NAME); add(MediaStore.MediaColumns.MIME_TYPE); add(MediaStore.MediaColumns.SIZE)
            if (Build.VERSION.SDK_INT >= 29) { add(MediaStore.MediaColumns.IS_PENDING); add(MediaStore.MediaColumns.RELATIVE_PATH); add(MediaStore.MediaColumns.DURATION) }
            add(MediaStore.MediaColumns.WIDTH); add(MediaStore.MediaColumns.HEIGHT)
        }
        var listedSize = -1L
        runCatching {
            ctx.contentResolver.query(uri, cols.toTypedArray(), null, null, null)?.use { c ->
                if (!c.moveToFirst()) { appendLine("  library: no entry"); return@use }
                appendLine("  library: " + cols.indices.joinToString(", ") { i -> "${cols[i]}=${c.getString(i)}" })
                listedSize = c.getLong(cols.indexOf(MediaStore.MediaColumns.SIZE))
            } ?: appendLine("  library: no answer")
        }.onFailure { appendLine("  library: ${it.javaClass.simpleName}: ${it.message}") }
        appendLine("  in the video library (what galleries and players read): " + (videoUri(ctx, uri)?.toString() ?: "no"))

        // 2. The bytes: length and the MP4 boxes at the top level.
        runCatching {
            ctx.contentResolver.openFileDescriptor(uri, "r")!!.use { pfd ->
                FileInputStream(pfd.fileDescriptor).channel.use { ch ->
                    val len = ch.size()
                    appendLine("  bytes: $len" + if (listedSize >= 0 && listedSize != len) " (library says $listedSize)" else "")
                    val head = ByteBuffer.allocate(16).order(ByteOrder.BIG_ENDIAN)
                    val boxes = ArrayList<String>()
                    var pos = 0L
                    while (pos + 8 <= len && boxes.size < 20) {
                        head.clear(); ch.read(head, pos); head.flip()
                        if (head.remaining() < 8) break
                        var size = head.int.toLong() and 0xffffffffL
                        val type = String(ByteArray(4).also { head.get(it) }, Charsets.US_ASCII)
                        if (size == 1L && head.remaining() >= 8) size = head.long
                        if (size == 0L) size = len - pos
                        boxes += "$type ${size}"
                        if (size < 8) { boxes += "(bad box size)"; break }
                        pos += size
                    }
                    appendLine("  boxes: ${boxes.joinToString(", ")}" + when {
                        pos == len -> ""
                        pos > len -> " (the file is ${pos - len} bytes shorter than its boxes say: cut off)"
                        else -> " (${len - pos} bytes after the last box)"
                    })
                }
            }
        }.onFailure { appendLine("  bytes: ${it.javaClass.simpleName}: ${it.message}") }

        // 3. The tracks, as Android's own media reader sees them (other players use it too).
        val ex = MediaExtractor()
        runCatching {
            ex.setDataSource(ctx, uri, null)
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                fun int(k: String) = if (f.containsKey(k)) f.getInteger(k).toString() else "-"
                val dur = if (f.containsKey(MediaFormat.KEY_DURATION)) "%.1f s".format(f.getLong(MediaFormat.KEY_DURATION) / 1e6) else "-"
                appendLine("  track $i: ${f.getString(MediaFormat.KEY_MIME)}, ${int(MediaFormat.KEY_WIDTH)}x${int(MediaFormat.KEY_HEIGHT)}, " +
                    "profile ${int(MediaFormat.KEY_PROFILE)}, level ${int(MediaFormat.KEY_LEVEL)}, ${int(MediaFormat.KEY_SAMPLE_RATE)} Hz, " +
                    "${int(MediaFormat.KEY_CHANNEL_COUNT)} ch, length $dur, setup data ${if (f.containsKey("csd-0")) "yes" else "no"}")
            }
            if (ex.trackCount == 0) appendLine("  tracks: none found")
        }.onFailure { appendLine("  tracks: Android can't read this file (${it.javaClass.simpleName}: ${it.message})") }
        ex.release()
    }
}
