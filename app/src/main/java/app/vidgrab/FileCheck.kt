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

    /** Reads the moov box: per track what players need to start playing. */
    internal fun describeIndex(m: ByteArray, fileLen: Long): List<String> {
        val bb = ByteBuffer.wrap(m).order(ByteOrder.BIG_ENDIAN)
        fun u32(p: Int) = bb.getInt(p).toLong() and 0xffffffffL
        fun type(p: Int) = String(m, p + 4, 4, Charsets.US_ASCII)
        /** Child boxes of the box whose content runs from [from] to [to]: (type, start, end). */
        fun children(from: Int, to: Int): List<Triple<String, Int, Int>> {
            val out = ArrayList<Triple<String, Int, Int>>()
            var p = from
            while (p + 8 <= to) {
                var size = u32(p)
                var head = 8
                if (size == 1L && p + 16 <= to) { size = bb.getLong(p + 8); head = 16 }
                if (size == 0L) size = (to - p).toLong()
                if (size < head || p + size > to) break
                out += Triple(type(p), p + head, (p + size).toInt())
                p += size.toInt()
            }
            return out
        }
        fun find(from: Int, to: Int, vararg path: String): Triple<String, Int, Int>? {
            var box: Triple<String, Int, Int>? = null
            var a = from; var b = to
            for (name in path) {
                box = children(a, b).firstOrNull { it.first == name } ?: return null
                a = box.second; b = box.third
            }
            return box
        }
        val out = ArrayList<String>()
        val top = children(8, m.size) // skip moov's own header
        find(8, m.size, "mvhd")?.let { (_, s, _) ->
            val v = m[s].toInt()
            val scale = if (v == 1) u32(s + 20) else u32(s + 12)
            val dur = if (v == 1) bb.getLong(s + 24) else u32(s + 16)
            if (scale > 0) out += "movie length %.1f s".format(dur.toDouble() / scale)
        }
        val starts = ArrayList<Pair<String, Long>>()
        top.filter { it.first == "trak" }.forEachIndexed { i, (_, ts, te) ->
            val kind = find(ts, te, "mdia", "hdlr")?.let { String(m, it.second + 8, 4, Charsets.US_ASCII) } ?: "?"
            val mdhd = find(ts, te, "mdia", "mdhd")
            val scale = mdhd?.let { if (m[it.second].toInt() == 1) u32(it.second + 20) else u32(it.second + 12) } ?: 0L
            val stbl = find(ts, te, "mdia", "minf", "stbl")
            val parts = ArrayList<String>()
            parts += "track $i ($kind)"
            if (stbl != null) {
                val (_, a, b) = stbl
                val boxes = children(a, b).associateBy { it.first }
                boxes["stsd"]?.let { if (it.second + 16 <= it.third) parts += String(m, it.second + 12, 4, Charsets.US_ASCII) }
                val samples = boxes["stsz"]?.let { u32(it.second + 8) } ?: boxes["stz2"]?.let { u32(it.second + 8) } ?: -1
                parts += "$samples samples"
                if (kind == "vide") {
                    val stss = boxes["stss"]
                    parts += if (stss == null) "no keyframe list (all count as keyframes)" else {
                        val n = u32(stss.second + 4)
                        val first = if (n > 0) u32(stss.second + 8) else -1
                        "$n keyframes" + when { n == 0L -> " (none: players can't start)"; first != 1L -> ", first at sample $first (not the first sample)"; else -> "" }
                    }
                    parts += if (boxes["ctts"] != null) "picture reordering (B-frames) listed" else "no reordering table"
                }
                val co = boxes["stco"] ?: boxes["co64"]
                co?.let { (t, s, _) ->
                    val n = u32(s + 4)
                    if (n > 0) {
                        val first = if (t == "co64") bb.getLong(s + 8) else u32(s + 8)
                        val last = if (t == "co64") bb.getLong(s + 8 + 8 * (n - 1).toInt()) else u32(s + 8 + 4 * (n - 1).toInt())
                        parts += "$n chunks from byte $first to $last" + if (last > fileLen) " (past the end of the file)" else ""
                        starts += kind to first
                    }
                }
            }
            find(ts, te, "edts", "elst")?.let { (_, s, _) ->
                val v = m[s].toInt()
                val n = u32(s + 4)
                val list = (0 until minOf(n, 3L).toInt()).map { k ->
                    val p = s + 8 + k * (if (v == 1) 20 else 12)
                    val media = if (v == 1) bb.getLong(p + 8) else bb.getInt(p + 4).toLong()
                    if (media < 0) "gap" else if (scale > 0) "start at %.3f s".format(media.toDouble() / scale) else "start at $media"
                }
                parts += "edit list: ${list.joinToString(", ")}"
            }
            if (scale > 0) mdhd?.let {
                val dur = if (m[it.second].toInt() == 1) bb.getLong(it.second + 24) else u32(it.second + 16)
                parts += "length %.1f s".format(dur.toDouble() / scale)
            }
            out += parts.joinToString(", ")
        }
        if (starts.size >= 2) {
            val v = starts.firstOrNull { it.first == "vide" }?.second
            val a = starts.firstOrNull { it.first == "soun" }?.second
            if (v != null && a != null && kotlin.math.abs(v - a) > 8L shl 20)
                out += "picture and sound start ${kotlin.math.abs(v - a) shr 20} MB apart in the file (not interleaved)"
        }
        return out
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
                    var moov: Pair<Long, Long>? = null
                    var pos = 0L
                    while (pos + 8 <= len && boxes.size < 20) {
                        head.clear(); ch.read(head, pos); head.flip()
                        if (head.remaining() < 8) break
                        var size = head.int.toLong() and 0xffffffffL
                        val type = String(ByteArray(4).also { head.get(it) }, Charsets.US_ASCII)
                        if (size == 1L && head.remaining() >= 8) size = head.long
                        if (size == 0L) size = len - pos
                        boxes += "$type ${size}"
                        if (type == "moov") moov = pos to size
                        if (size < 8) { boxes += "(bad box size)"; break }
                        pos += size
                    }
                    appendLine("  boxes: ${boxes.joinToString(", ")}" + when {
                        pos == len -> ""
                        pos > len -> " (the file is ${pos - len} bytes shorter than its boxes say: cut off)"
                        else -> " (${len - pos} bytes after the last box)"
                    })
                    // The index: per track, keyframes, timing tables and where its data starts.
                    moov?.let { (at, size) ->
                        if (size > 64L shl 20) { appendLine("  index: too big to read (${size shr 20} MB)"); return@let }
                        val buf = ByteBuffer.allocate(size.toInt()).order(ByteOrder.BIG_ENDIAN)
                        while (buf.hasRemaining() && ch.read(buf, at + buf.position()) > 0) {}
                        describeIndex(buf.array(), len).forEach { appendLine("  $it") }
                    } ?: appendLine("  index: no moov box, so players can't find anything in the file")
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
            // The first picture frames: a player starts at the first keyframe, at the time listed.
            val v = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            if (v != null) {
                ex.selectTrack(v)
                val first = ArrayList<String>()
                while (first.size < 6) {
                    val t = ex.sampleTime
                    if (t < 0) break
                    first += "%.3f s%s".format(t / 1e6, if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) " key" else "")
                    if (!ex.advance()) break
                }
                appendLine("  first picture frames: ${first.joinToString(", ").ifEmpty { "none" }}")
            }
        }.onFailure { appendLine("  tracks: Android can't read this file (${it.javaClass.simpleName}: ${it.message})") }
        ex.release()
    }
}
