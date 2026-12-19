package app.vidgrab

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.io.File
import java.io.IOException

/**
 * Library > hold a video > Fix for other players. Videos saved before 4.3 were written by
 * Android's MediaMuxer; this rebuilds one with Media3's MP4 writer (same frames and sound,
 * nothing re-encoded), puts the index first, and replaces the saved file.
 */
object FixFile {
    private val running = java.util.Collections.synchronizedSet(HashSet<Long>())

    fun canFix(e: DownloadStore.Entry): Boolean =
        !e.spec.photo && (e.savedName ?: "").endsWith(".mp4", ignoreCase = true)

    /** Runs on a background thread. Returns the message to show. */
    fun run(ctx: Context, e: DownloadStore.Entry, uri: Uri): String {
        if (!running.add(e.id)) return "This video is already being fixed."
        val tmp = File(ctx.cacheDir, "fix_${System.nanoTime()}.mp4")
        try {
            val r = (ctx.contentResolver.openFileDescriptor(uri, "r") ?: throw IOException("The file couldn't be opened"))
                .use { Mp4Rewriter.fromSaved(it.fileDescriptor, tmp) }
            val name = e.savedName ?: "${e.spec.title}.mp4"
            val f = PendingFile.create(ctx, name.substringBeforeLast('.'), "mp4", "video/mp4")
            try {
                f.openStream().use { FastStart.copy(tmp, it) }
            } catch (x: Exception) {
                f.abort(); throw x
            }
            val newUri = f.commit() ?: throw IOException("The new file couldn't be added to the phone's library")
            val oldGone = runCatching { ctx.contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
            // With the old file gone, the new one can take back its name.
            val finalName = if (oldGone) rename(ctx, newUri, name) ?: f.displayName else f.displayName
            DownloadStore.update(e.id, savedUri = newUri.toString(), savedName = finalName)
            DebugLog.log("Fixed for other players: ${r.describe()}")
            return buildString {
                append("Rebuilt as a standard MP4: the same frames and sound, nothing re-encoded, so the quality is unchanged.\n\n")
                append(r.describe())
                append("\n\nOpen it in Google Photos or send it on Telegram to try it.")
                if (!oldGone) append("\n\nThe old copy couldn't be deleted (it may be from an earlier install). It's still in Download/VidGrab as $name.")
            }
        } catch (x: Exception) {
            DebugLog.log("Fix for other players failed: ${x.javaClass.simpleName}: ${x.message}")
            return "Couldn't fix this file: ${x.message ?: x.javaClass.simpleName}\n\nThe original is unchanged."
        } catch (x: OutOfMemoryError) {
            return "Couldn't fix this file: the phone ran out of memory.\n\nThe original is unchanged."
        } finally {
            tmp.delete()
            running.remove(e.id)
        }
    }

    private fun rename(ctx: Context, uri: Uri, name: String): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        return runCatching {
            val n = ctx.contentResolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
            if (n > 0) name else null
        }.getOrNull()
    }
}
