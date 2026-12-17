package app.vidgrab

/** WebVTT -> SRT, merging the many small pieces streaming sites split subtitles into. */
object Subtitles {

    data class Cue(val start: Long, val end: Long, val text: String)

    private val TIME = Regex("""(?:(\d+):)?(\d{1,2}):(\d{2})[.,](\d{1,3})""")
    private val ARROW = Regex("""^\s*(\S+)\s+-->\s+(\S+)""")
    private val TAG = Regex("""</?(?!/?(?:i|b|u)>)[^>]*>""")

    /** "01:02:03.450" or "02:03.450" -> milliseconds. */
    fun parseTime(s: String): Long? {
        val m = TIME.matchEntire(s.trim()) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0
        val min = m.groupValues[2].toLong()
        val sec = m.groupValues[3].toLong()
        val ms = m.groupValues[4].padEnd(3, '0').toLong()
        return ((h * 60 + min) * 60 + sec) * 1000 + ms
    }

    fun formatSrt(ms: Long): String {
        val h = ms / 3_600_000
        val m = ms / 60_000 % 60
        val s = ms / 1000 % 60
        return String.format(java.util.Locale.US, "%02d:%02d:%02d,%03d", h, m, s, ms % 1000)
    }

    /** Reads cues from WebVTT (or SRT) text, skipping headers, NOTE/STYLE/REGION blocks and cue settings. */
    fun parse(text: String): List<Cue> {
        val cues = ArrayList<Cue>()
        val blocks = text.replace("\r\n", "\n").replace('\r', '\n').split(Regex("\n\\s*\n"))
        for (block in blocks) {
            val lines = block.lines().filter { it.isNotBlank() }
            val idx = lines.indexOfFirst { it.contains("-->") }
            if (idx < 0) continue
            val m = ARROW.find(lines[idx]) ?: continue
            val start = parseTime(m.groupValues[1]) ?: continue
            val end = parseTime(m.groupValues[2]) ?: continue
            val body = lines.drop(idx + 1).joinToString("\n") { TAG.replace(it, "").trim() }.trim()
            if (body.isNotEmpty()) cues += Cue(start, end, body.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&nbsp;", " "))
        }
        return cues
    }

    /** Merges pieces in order, dropping cues repeated at piece boundaries. */
    fun merge(parts: List<String>): List<Cue> {
        val seen = HashSet<Triple<Long, Long, String>>()
        return parts.flatMap { parse(it) }.filter { seen.add(Triple(it.start, it.end, it.text)) }.sortedBy { it.start }
    }

    fun toSrt(cues: List<Cue>): String = buildString {
        cues.forEachIndexed { i, c ->
            append(i + 1).append('\n')
            append(formatSrt(c.start)).append(" --> ").append(formatSrt(c.end)).append('\n')
            append(c.text).append("\n\n")
        }
    }

    /** The text showing at [ms] (cues sorted by start); overlapping cues are stacked. Null when nothing shows. */
    fun at(cues: List<Cue>, ms: Long): String? {
        var lo = 0
        var hi = cues.size
        while (lo < hi) { val mid = (lo + hi) ushr 1; if (cues[mid].start <= ms) lo = mid + 1 else hi = mid }
        // Cues starting at or before ms are [0, lo). Look back a little for long ones still on screen.
        val on = ArrayList<String>(2)
        var i = lo - 1
        while (i >= 0 && i >= lo - 20) { if (ms < cues[i].end) on.add(0, cues[i].text); i-- }
        return if (on.isEmpty()) null else on.joinToString("\n")
    }

    /** Subtitle file bytes as text: UTF-8 (with or without BOM, or UTF-16 with BOM), else Windows-1252, common for old .srt files. */
    fun decode(bytes: ByteArray): String {
        if (bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16LE)
        if (bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte()) return String(bytes, 2, bytes.size - 2, Charsets.UTF_16BE)
        val start = if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) 3 else 0
        return try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                .decode(java.nio.ByteBuffer.wrap(bytes, start, bytes.size - start)).toString()
        } catch (e: java.nio.charset.CharacterCodingException) {
            String(bytes, start, bytes.size - start, charset("windows-1252"))
        }
    }

    /** Cue text as safe HTML, keeping only the <i>, <b> and <u> styling subtitles use. */
    fun html(text: String): String =
        text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
            .replace(Regex("&lt;(/?)([ibu])&gt;", RegexOption.IGNORE_CASE)) { "<${it.groupValues[1]}${it.groupValues[2].lowercase()}>" }
            .replace("\n", "<br>")
}
