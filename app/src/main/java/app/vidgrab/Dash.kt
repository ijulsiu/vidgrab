package app.vidgrab

import org.w3c.dom.Element
import java.io.IOException
import java.io.OutputStream
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.math.ceil

/* ------------------------------------------------------------------------- */
/*  DASH (.mpd) manifests: parser + downloader (pure Kotlin, JVM-tested)      */
/* ------------------------------------------------------------------------- */

data class DashPart(val url: String, val range: ByteRange?)

data class DashRep(
    val id: String,
    val kind: String, // "video", "audio" or "text"
    val mimeType: String,
    val codecs: String,
    val bandwidth: Long,
    val width: Int,
    val height: Int,
    val lang: String?,
    val init: DashPart?,
    val parts: List<DashPart>,
) {
    val ext: String
        get() = when {
            mimeType.contains("webm") -> "webm"
            kind == "audio" -> "m4a"
            kind == "text" -> if (mimeType.contains("vtt") || codecs == "wvtt") "vtt" else "srt"
            else -> "mp4"
        }

    fun label(): String {
        val q = if (height > 0) "${height}p" else "Unknown quality"
        val mbps = if (bandwidth > 0) String.format(java.util.Locale.US, " · %.1f Mbps", bandwidth / 1_000_000.0) else ""
        return q + mbps
    }
}

data class DashManifest(val reps: List<DashRep>, val protectedOnly: Boolean, val live: Boolean, val durationSec: Double = 0.0) {
    /** Rough size of saving [video] (with its sound) or, with no video, the sound alone. Null if unknown. */
    fun sizeOf(video: DashRep?): Long? {
        if (live) return null
        val sound = audioFor(video)
        val bps = (video?.bandwidth ?: 0) + (sound?.bandwidth ?: 0)
        return if (video == null && sound == null) null else MediaUtil.sizeFromBitrate(bps, durationSec)
    }

    val videos get() = reps.filter { it.kind == "video" }.sortedWith(compareByDescending<DashRep> { it.height }.thenByDescending { it.bandwidth })
    val audios get() = reps.filter { it.kind == "audio" }.sortedByDescending { it.bandwidth }
    val texts get() = reps.filter { it.kind == "text" }

    /** Best sound to go with [video]: same container family first (MP4 with MP4, WebM with WebM). */
    fun audioFor(video: DashRep?): DashRep? {
        val all = audios
        if (video == null) return all.firstOrNull()
        val sameFamily = all.filter { it.mimeType.contains("webm") == video.mimeType.contains("webm") }
        return sameFamily.firstOrNull() ?: all.firstOrNull()
    }
}

object DashParser {

    fun isManifest(text: String): Boolean {
        val t = text.trimStart('\uFEFF', ' ', '\n', '\r', '\t')
        return t.startsWith("<") && t.contains("<MPD", ignoreCase = false)
    }

    /** "PT1H2M3.5S", "P1DT2H" -> seconds. */
    fun parseDuration(s: String?): Double? {
        if (s.isNullOrBlank()) return null
        val m = Regex("""P(?:(\d+(?:\.\d+)?)D)?(?:T(?:(\d+(?:\.\d+)?)H)?(?:(\d+(?:\.\d+)?)M)?(?:(\d+(?:\.\d+)?)S)?)?""")
            .matchEntire(s.trim()) ?: return null
        val (d, h, mi, sec) = m.destructured
        return (d.toDoubleOrNull() ?: 0.0) * 86400 + (h.toDoubleOrNull() ?: 0.0) * 3600 +
            (mi.toDoubleOrNull() ?: 0.0) * 60 + (sec.toDoubleOrNull() ?: 0.0)
    }

    private fun Element.children(name: String): List<Element> {
        val out = ArrayList<Element>()
        var n = firstChild
        while (n != null) {
            if (n is Element && (n.localName ?: n.tagName.substringAfter(':')) == name) out += n
            n = n.nextSibling
        }
        return out
    }

    private fun Element.child(name: String): Element? = children(name).firstOrNull()
    private fun Element.attr(name: String): String? = getAttribute(name).takeIf { it.isNotEmpty() }

    private fun resolve(base: String, child: Element?): String {
        val b = child?.child("BaseURL")?.textContent?.trim()
        return if (b.isNullOrEmpty()) base else URL(URL(base), b).toString()
    }

    private fun range(s: String?): ByteRange? {
        if (s.isNullOrBlank()) return null
        val (a, b) = s.split('-').map { it.trim().toLong() }
        return ByteRange(b - a + 1, a)
    }

    /** Expands $RepresentationID$, $Bandwidth$, $Number%05d$, $Time$ and $$. */
    fun expand(template: String, id: String, bandwidth: Long, number: Long?, time: Long?): String =
        Regex("""\$(RepresentationID|Bandwidth|Number|Time|)(%0(\d+)d)?\$""").replace(template) { m ->
            val width = m.groupValues[3].toIntOrNull() ?: 0
            fun pad(v: Long) = v.toString().padStart(width, '0')
            when (m.groupValues[1]) {
                "RepresentationID" -> id
                "Bandwidth" -> pad(bandwidth)
                "Number" -> pad(number ?: 0)
                "Time" -> pad(time ?: 0)
                else -> "$"
            }
        }

    fun parse(xml: String, manifestUrl: String): DashManifest {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        }
        val doc = f.newDocumentBuilder().parse(xml.byteInputStream())
        val mpd = doc.documentElement
        val live = mpd.attr("type") == "dynamic"
        val mpdBase = resolve(manifestUrl, mpd)
        val period = mpd.children("Period").firstOrNull() ?: return DashManifest(emptyList(), false, live)
        val periodBase = resolve(mpdBase, period)
        val totalSeconds = parseDuration(period.attr("duration")) ?: parseDuration(mpd.attr("mediaPresentationDuration")) ?: 0.0

        val reps = ArrayList<DashRep>()
        var sawProtected = false
        for (set in period.children("AdaptationSet")) {
            val setBase = resolve(periodBase, set)
            val setProtected = set.children("ContentProtection").isNotEmpty()
            val setTemplate = set.child("SegmentTemplate")
            val setList = set.child("SegmentList")
            for (rep in set.children("Representation")) {
                if (setProtected || rep.children("ContentProtection").isNotEmpty()) {
                    sawProtected = true
                    continue
                }
                val id = rep.attr("id") ?: "rep${reps.size}"
                val mime = rep.attr("mimeType") ?: set.attr("mimeType") ?: ""
                val codecs = rep.attr("codecs") ?: set.attr("codecs") ?: ""
                val contentType = set.attr("contentType") ?: ""
                val kind = when {
                    contentType == "video" || mime.startsWith("video/") -> "video"
                    contentType == "audio" || mime.startsWith("audio/") -> "audio"
                    contentType == "text" || mime.startsWith("text/") || codecs == "wvtt" -> "text"
                    else -> continue // TTML and other formats we can't use
                }
                if (kind == "text" && (mime.contains("ttml") || codecs.startsWith("stpp"))) continue
                val bandwidth = rep.attr("bandwidth")?.toLongOrNull() ?: 0
                val base = resolve(setBase, rep)
                val (init, parts) = segments(rep, setTemplate, setList, base, id, bandwidth, totalSeconds)
                reps += DashRep(
                    id = id, kind = kind, mimeType = mime, codecs = codecs, bandwidth = bandwidth,
                    width = (rep.attr("width") ?: set.attr("width"))?.toIntOrNull() ?: 0,
                    height = (rep.attr("height") ?: set.attr("height"))?.toIntOrNull() ?: 0,
                    lang = set.attr("lang") ?: rep.attr("lang"),
                    init = init, parts = parts,
                )
            }
        }
        val protectedOnly = sawProtected && reps.none { it.kind == "video" }
        return DashManifest(reps, protectedOnly, live, totalSeconds)
    }

    private fun segments(
        rep: Element, setTemplate: Element?, setList: Element?,
        base: String, id: String, bandwidth: Long, totalSeconds: Double,
    ): Pair<DashPart?, List<DashPart>> {
        fun url(u: String) = URL(URL(base), u).toString()

        val repTemplate = rep.child("SegmentTemplate")
        if (repTemplate != null || setTemplate != null) {
            fun a(name: String) = repTemplate?.attr(name) ?: setTemplate?.attr(name)
            val timescale = a("timescale")?.toLongOrNull() ?: 1L
            val startNumber = a("startNumber")?.toLongOrNull() ?: 1L
            val media = a("media") ?: throw IOException("DASH template without media pattern")
            val init = a("initialization")?.let { DashPart(url(expand(it, id, bandwidth, null, null)), null) }
            val timeline = (repTemplate?.child("SegmentTimeline") ?: setTemplate?.child("SegmentTimeline"))
            val parts = ArrayList<DashPart>()
            if (timeline != null) {
                var time = 0L
                var number = startNumber
                val entries = timeline.children("S")
                val end = (totalSeconds * timescale).toLong()
                entries.forEachIndexed { i, s ->
                    s.attr("t")?.toLongOrNull()?.let { time = it }
                    val d = s.attr("d")?.toLongOrNull() ?: return@forEachIndexed
                    var r = s.attr("r")?.toLongOrNull() ?: 0
                    if (r < 0) {
                        val until = entries.getOrNull(i + 1)?.attr("t")?.toLongOrNull() ?: end
                        r = maxOf(0L, ceil((until - time).toDouble() / d).toLong() - 1)
                    }
                    for (k in 0..r) {
                        parts += DashPart(url(expand(media, id, bandwidth, number, time)), null)
                        time += d
                        number++
                    }
                }
            } else {
                val duration = a("duration")?.toLongOrNull() ?: throw IOException("DASH template without duration")
                val count = ceil(totalSeconds * timescale / duration).toLong().coerceAtLeast(1)
                for (k in 0 until count) {
                    val n = startNumber + k
                    parts += DashPart(url(expand(media, id, bandwidth, n, k * duration)), null)
                }
            }
            return init to parts
        }

        val list = rep.child("SegmentList") ?: setList
        if (list != null) {
            val initEl = list.child("Initialization")
            val init = initEl?.let { DashPart(url(it.attr("sourceURL") ?: base), range(it.attr("range"))) }
            val parts = list.children("SegmentURL").map { DashPart(url(it.attr("media") ?: base), range(it.attr("mediaRange"))) }
            return init to parts
        }

        // SegmentBase or nothing: the whole representation is one file.
        return null to listOf(DashPart(base, null))
    }
}

class DashDownloader(private val http: Http) {
    fun download(rep: DashRep, out: OutputStream, progress: HlsDownloader.Progress, cancelled: () -> Boolean) {
        var bytes = 0L
        rep.init?.let {
            val b = http.bytes(it.url, it.range)
            out.write(b)
            bytes += b.size
        }
        if (rep.parts.size == 1 && rep.parts[0].range == null) {
            // One big file: stream it with resume support instead of holding it in memory.
            downloadResumable(http, rep.parts[0].url, out, { b -> progress.update(0, 1, bytes + b) }, cancelled)
            progress.update(1, 1, bytes)
            return
        }
        fetchOrdered(rep.parts.size, PARALLEL, cancelled, { i -> http.bytes(rep.parts[i].url, rep.parts[i].range, retries = 5) }) { i, data ->
            out.write(data)
            bytes += data.size
            progress.update(i + 1, rep.parts.size, bytes)
        }
        out.flush()
    }
}
