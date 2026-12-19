package app.vidgrab

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer

/**
 * Copies an MP4 with its index (the moov box) moved to the front, so players and apps such as
 * Telegram can start it before reading the whole file. Chunk offsets are shifted to match.
 */
object FastStart {

    class Box(val type: String, val offset: Long, val size: Long)

    /** The file's top-level boxes; empty if it isn't an MP4 (or is cut off in its first box). */
    fun boxes(raf: RandomAccessFile): List<Box> {
        val out = ArrayList<Box>()
        val len = raf.length()
        var pos = 0L
        val h = ByteArray(16)
        while (pos + 8 <= len) {
            raf.seek(pos)
            raf.readFully(h, 0, 8)
            var size = ByteBuffer.wrap(h, 0, 4).int.toLong() and 0xFFFFFFFFL
            val type = String(h, 4, 4, Charsets.ISO_8859_1)
            if (!type.all { it in ' '..'~' }) break
            if (size == 1L) {
                if (pos + 16 > len) break
                raf.readFully(h, 8, 8)
                size = ByteBuffer.wrap(h, 8, 8).long
            } else if (size == 0L) {
                size = len - pos
            }
            if (size < 8) break
            out += Box(type, pos, minOf(size, len - pos))
            pos += size
        }
        return out
    }

    /** True if the index already comes before the media data (or there is nothing to move). */
    fun isFastStart(f: File): Boolean = RandomAccessFile(f, "r").use { raf ->
        val b = boxes(raf)
        val moov = b.firstOrNull { it.type == "moov" } ?: return true
        val mdat = b.firstOrNull { it.type == "mdat" } ?: return true
        moov.offset < mdat.offset
    }

    /**
     * Writes [src] to [out] with moov placed right after ftyp.
     * @return true if the index was moved, false if the file was copied unchanged.
     */
    fun copy(src: File, out: OutputStream): Boolean = RandomAccessFile(src, "r").use { raf ->
        val boxes = boxes(raf)
        val moov = boxes.firstOrNull { it.type == "moov" }
        val firstMdat = boxes.firstOrNull { it.type == "mdat" }
        val ftyp = boxes.firstOrNull()?.takeIf { it.type == "ftyp" }
        val reorder = moov != null && firstMdat != null && moov.offset > firstMdat.offset && moov.size < (256L shl 20)
        val patched = if (reorder) {
            val bytes = ByteArray(moov!!.size.toInt())
            raf.seek(moov.offset)
            raf.readFully(bytes)
            // Everything between ftyp and the old moov moves down by the moov's size.
            val start = ftyp?.let { it.offset + it.size } ?: 0L
            if (shiftOffsets(bytes, 8, bytes.size, moov.size) { it in start until moov.offset }) bytes else null
        } else null

        if (patched == null) {
            copyRange(raf, 0, raf.length(), out)
            return@use false
        }
        var from = 0L
        if (ftyp != null) {
            copyRange(raf, ftyp.offset, ftyp.size, out)
            from = ftyp.offset + ftyp.size
        }
        out.write(patched)
        copyRange(raf, from, moov!!.offset - from, out)
        val after = moov.offset + moov.size
        copyRange(raf, after, raf.length() - after, out)
        true
    }

    private val CONTAINERS = setOf("moov", "trak", "mdia", "minf", "stbl", "edts", "mvex")

    /**
     * Adds [delta] to every stco/co64 entry inside [b] (from [from] to [to]) whose value passes [moves].
     * Returns false if a 32-bit offset would overflow.
     */
    private fun shiftOffsets(b: ByteArray, from: Int, to: Int, delta: Long, moves: (Long) -> Boolean): Boolean {
        val bb = ByteBuffer.wrap(b)
        var p = from
        while (p + 8 <= to) {
            val size = bb.getInt(p).toLong() and 0xFFFFFFFFL
            val type = String(b, p + 4, 4, Charsets.ISO_8859_1)
            if (size < 8 || p + size > to) return false
            val end = (p + size).toInt()
            when (type) {
                in CONTAINERS -> if (!shiftOffsets(b, p + 8, end, delta, moves)) return false
                "stco" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) {
                        val at = p + 16 + i * 4
                        if (at + 4 > end) break
                        val v = bb.getInt(at).toLong() and 0xFFFFFFFFL
                        if (moves(v)) {
                            val nv = v + delta
                            if (nv > 0xFFFFFFFFL) return false
                            bb.putInt(at, nv.toInt())
                        }
                    }
                }
                "co64" -> {
                    val n = bb.getInt(p + 12)
                    for (i in 0 until n) {
                        val at = p + 16 + i * 8
                        if (at + 8 > end) break
                        val v = bb.getLong(at)
                        if (moves(v)) bb.putLong(at, v + delta)
                    }
                }
            }
            p = end
        }
        return true
    }

    private fun copyRange(raf: RandomAccessFile, start: Long, length: Long, out: OutputStream) {
        if (length <= 0) return
        val buf = ByteArray(256 * 1024)
        raf.seek(start)
        var left = length
        while (left > 0) {
            val n = raf.read(buf, 0, minOf(left, buf.size.toLong()).toInt())
            if (n < 0) throw IOException("File ended early")
            out.write(buf, 0, n)
            left -= n
        }
    }
}
