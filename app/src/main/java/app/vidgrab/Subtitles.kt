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
}
