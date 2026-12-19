package app.vidgrab

import java.io.ByteArrayOutputStream

/** Site-independent helpers for recognising and cleaning up media URLs. */
object MediaUtil {

    private val RANGE_PARAMS = Regex("""([?&])(bytestart|byteend)=[^&#]*""", RegexOption.IGNORE_CASE)

    /**
     * Some players (Instagram, Facebook) fetch a file in small pieces by adding
     * bytestart/byteend to the URL. Dropping them gives the whole file. Works on the
     * raw string so signed URLs keep their exact encoding.
     */
    fun wholeFileUrl(url: String): String {
        var u = url
        while (true) {
            val m = RANGE_PARAMS.find(u) ?: break
            val sep = m.groupValues[1]
            val after = u.substring(m.range.last + 1)
            u = if (sep == "?") {
                if (after.startsWith("&")) u.substring(0, m.range.first) + "?" + after.substring(1)
                else u.substring(0, m.range.first) + after
            } else {
                u.substring(0, m.range.first) + after
            }
        }
        return u
    }

    private val SECOND_LEVEL = setOf("co", "com", "net", "org", "gov", "edu", "ac", "ne", "or")

    /** "www.tiktok.com" and "vm.tiktok.com" -> "tiktok.com"; "news.bbc.co.uk" -> "bbc.co.uk". */
    fun siteOf(host: String): String {
        val labels = host.lowercase().trimEnd('.').split('.')
        if (labels.size <= 2) return labels.joinToString(".")
        val take = if (labels.last().length == 2 && labels[labels.size - 2] in SECOND_LEVEL) 3 else 2
        return labels.takeLast(take).joinToString(".")
    }

    /** Sites that count as one for redirects (short links, CDNs that belong to the same service). */
    private val SAME_SERVICE = mapOf(
        "instagr.am" to "instagram.com",
        "fb.watch" to "facebook.com",
        "fb.com" to "facebook.com",
        "fb.me" to "facebook.com",
        "tiktokv.com" to "tiktok.com",
        "tiktokcdn.com" to "tiktok.com",
        "twitter.com" to "x.com",
        "t.co" to "x.com",
        "twimg.com" to "x.com",
        "threads.net" to "threads.com",
        "redd.it" to "reddit.com",
        "redditmedia.com" to "reddit.com",
        "redditstatic.com" to "reddit.com",
        "phncdn.com" to "pornhub.com",
        // Facebook and Instagram share one video CDN.
        "cdninstagram.com" to "meta-cdn",
        "fbcdn.net" to "meta-cdn",
    )

    /** DoodStream hops between many mirror domains: dood.to, d000d.com, ds2play.com, dooood.com, ... */
    private val DOOD = Regex("""(^|\.)(d[o0]{2,}d[a-z0-9]*|doods?\.[a-z]+|ds2(play|video)|vide0|doodstream)\.?""")

    /** Pornhub's regional domains: pornhub.com, pornhub.org, rt.pornhub.com, ... */
    private val PORNHUB = Regex("""(^|\.)pornhub\.[a-z]+\.?$""")

    fun serviceOf(host: String): String {
        val h = host.lowercase()
        if (DOOD.containsMatchIn(h)) return "doodstream"
        if (PORNHUB.containsMatchIn(h)) return "pornhub.com"
        return siteOf(h).let { SAME_SERVICE[it] ?: it }
    }

    /** Sites whose description tags hold the site's own blurb, not the post's text: no caption is saved. */
    fun hasCaptions(host: String): Boolean {
        val h = host.lowercase()
        return !h.contains("vidara") && serviceOf(h) !in setOf("doodstream", "pornhub.com")
    }

    private val YOUTUBE = setOf("youtube.com", "youtu.be", "youtube-nocookie.com", "googlevideo.com")

    /** YouTube is deliberately not supported (its streams are protected; see README). */
    fun isYouTube(host: String) = siteOf(host) in YOUTUBE

    private val ASSET_EXT = listOf(".js", ".css", ".png", ".jpg", ".jpeg", ".gif", ".webp", ".svg", ".ico",
        ".woff", ".woff2", ".ttf", ".json", ".html", ".htm", ".php", ".txt", ".xml", ".wasm")

    /**
     * Media requests whose URL says nothing (DoodStream's ".../abc~token?token=..&expiry=..").
     * A <video> element asks for its file with "Range: bytes=0-", which page assets don't.
     */
    fun looksLikeMediaRequest(url: String, headers: Map<String, String>?): Boolean {
        if (isFrameImage(url)) return false
        if (looksLikeMedia(url)) return true
        val u = url.lowercase()
        val host = u.substringAfter("://").substringBefore('/').substringBefore(':')
        if (isYouTube(host) || isSegment(u)) return false
        val path = pathOf(u)
        if (ASSET_EXT.any { path.endsWith(it) }) return false
        if (u.contains("token=") && u.contains("expiry=")) return true
        val range = headers?.entries?.firstOrNull { it.key.equals("Range", true) }?.value ?: return false
        return range.trim().startsWith("bytes=0-")
    }

    /** Does this request look like a whole video (or a stream playlist) rather than a page asset? */
    fun looksLikeMedia(url: String): Boolean {
        val u = url.lowercase()
        if (isSegment(u)) return false
        if (isYouTube(u.substringAfter("://").substringBefore('/').substringBefore(':'))) return false
        val path = pathOf(u)
        if (u.contains(".m3u8")) return true
        if (path.endsWith(".mpd")) return true
        if (MEDIA_EXT.any { path.endsWith(it) }) return true
        // TikTok: https://v16-webapp-prime.tiktok.com/video/tos/...?mime_type=video_mp4
        if (u.contains("mime_type=video")) return true
        if (path.contains("/video/tos/")) return true
        return false
    }

    fun isSegment(url: String): Boolean {
        val path = pathOf(url.lowercase())
        return SEGMENT_EXT.any { path.endsWith(it) } || isFrameImage(path)
    }

    /** A picture cut from a video by an image server (Pornhub: .../original_1.mp4/plain/rs:fit:323:182/vts:620). */
    private val FRAME_IMAGE = Regex("""\.(mp4|webm|m4v)/(.+/)?(plain|rs|resize|vts|ex|bg)(:|/)""")
    fun isFrameImage(url: String) = FRAME_IMAGE.containsMatchIn(pathOf(url.lowercase()))

    fun isHls(url: String) = url.lowercase().contains("m3u8")

    fun isDash(url: String) = pathOf(url.lowercase()).endsWith(".mpd")

    private val IG_META = Regex("""^[\d.,]+[KkMm]?\s+likes?,\s*[\d.,]+[KkMm]?\s+comments?\s*-\s*.*?\s+on\s+[^:]+:\s*["“](.*)["”]\s*\.?\s*$""", RegexOption.DOT_MATCHES_ALL)
    private val TT_META = Regex("""^.*?TikTok video from [^:]*:\s*["“](.*?)["”]\s*\.?(\s.*)?$""", RegexOption.DOT_MATCHES_ALL)

    private val POST_TITLE = Regex("""^(.+?) on (X|Twitter|Threads|Instagram|TikTok|Facebook)\s*:\s*["“](.*)["”]\s*(?:/\s*(?:X|Twitter))?\s*$""", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val SITE_SUFFIX = Regex("""\s*[-|–•]\s*(Vidara|TikTok|Instagram|Facebook|DoodStream|Dood|Threads|Reddit|Pornhub)\b.*$""", RegexOption.IGNORE_CASE)
    private val REDDIT_SUB = Regex("""\s*:\s*r/[A-Za-z0-9_]+\s*$""")
    private val REDDIT_ON = Regex("""^r/[A-Za-z0-9_]+ on Reddit:\s*(.+)$""", RegexOption.DOT_MATCHES_ALL)
    private val SHORT_SUFFIX = Regex("""\s*[-|–•/]\s*(X|Twitter)\s*$""")
    private val JUNK_TITLES = setOf("vidara", "tiktok", "instagram", "facebook", "watch", "doodstream", "login", "log in",
        "x", "twitter", "threads", "home", "home / x", "reddit", "reddit - dive into anything", "reddit - the heart of the internet", "pornhub", "pornhub.com")

    /** Post text from titles like `Name on X: "text" / X` (X keeps the post text only there). */
    fun captionFromTitle(title: String?): String? = title?.trim()?.let { POST_TITLE.matchEntire(it) }?.groupValues?.get(3)?.let { cleanCaption(it) }

    /**
     * A short, readable file name from the page title: drops site names and notification counters,
     * turns `Name on X: "long post text" / X` into `Name - long post text` (trimmed later).
     */
    fun cleanTitle(pageTitle: String?, fallback: String): String {
        var t = pageTitle?.trim().orEmpty().replace(Regex("""^\(\d+\)\s*"""), "")
        POST_TITLE.matchEntire(t)?.let { m ->
            val text = m.groupValues[3].lineSequence().firstOrNull { it.isNotBlank() }?.trim().orEmpty()
            t = if (text.isEmpty()) m.groupValues[1] else "${m.groupValues[1]} - ${text.take(60).trim()}"
        }
        REDDIT_ON.matchEntire(t)?.let { t = it.groupValues[1] } // "r/pics on Reddit: Post title"
        t = REDDIT_SUB.replace(t, "")                         // "Post title : r/pics"
        t = SITE_SUFFIX.replace(t, "")
        t = SHORT_SUFFIX.replace(t, "")
        t = t.replace(Regex("""\s+on Threads$""", RegexOption.IGNORE_CASE), "").trim()
        return if (t.isEmpty() || t.startsWith("http") || t.lowercase() in JUNK_TITLES) fallback else t
    }

    /** URL without query or fragment, for matching the same playlist fetched with different tokens. */
    fun stripQuery(url: String) = url.substringBefore('#').substringBefore('?')

    /**
     * Two playlists that are qualities of one video, where the site gives each quality its own playlist (Pornhub:
     * .../441234/1080P_4000K_441234.mp4/master.m3u8 next to .../441234/720P_4000K_441234.mp4/master.m3u8).
     * Same site, and either the same folder above their own folders or the same length to the second.
     */
    fun sameVideoStreams(a: String, aSec: Double?, b: String, bSec: Double?): Boolean {
        val ha = runCatching { java.net.URI(stripQuery(a)).host }.getOrNull() ?: return false
        val hb = runCatching { java.net.URI(stripQuery(b)).host }.getOrNull() ?: return false
        if (serviceOf(ha) != serviceOf(hb)) return false
        if (aSec != null && bSec != null && aSec >= 30 && kotlin.math.abs(aSec - bSec) <= 1.0) return true
        val ga = folderOf(folderOf(a))
        val depth = pathOf(ga).trim('/').split('/').count { it.isNotEmpty() }
        return depth >= 2 && ga == folderOf(folderOf(b))
    }

    /**
     * What a signed media address says about itself, without its secret parts: whether it has expired (by this
     * phone's clock), the start of an internet address it is tied to if it names one, and its field names.
     * Null when the address has no query. For Debug info, so a server refusing the file can be explained.
     */
    fun tokenInfo(url: String, nowSec: Long): String? {
        val q = tokenQuery(url) ?: return null
        fun epoch(names: String) = tokenEpoch(q, names)
        fun span(sec: Long): String = when {
            sec < 90 -> "$sec s"
            sec < 5400 -> "${sec / 60} min"
            sec < 172_800 -> "${sec / 3600} h"
            else -> "${sec / 86_400} days"
        }
        val parts = ArrayList<String>()
        epoch(EXPIRY)?.let { to ->
            parts += if (to < nowSec) "expired ${span(nowSec - to)} ago" else "valid for ${span(to - nowSec)} more"
        }
        epoch("validfrom|start|st")?.let { from -> if (from > nowSec + 60) parts += "not valid for another ${span(from - nowSec)}" }
        Regex("""(?<![\d.])(\d{1,3})\.(\d{1,3})\.\d{1,3}\.\d{1,3}(?![\d.])""").find(q)?.let { m ->
            parts += "tied to address ${m.groupValues[1]}.${m.groupValues[2]}.x.x"
        }
        val names = q.split('&').map { it.substringBefore('=') }.filter { Regex("""[A-Za-z_][\w-]{0,20}""").matches(it) }.distinct()
        if (names.isNotEmpty()) parts += "fields " + names.joinToString(",")
        return parts.joinToString(", ").ifEmpty { null }
    }

    private const val EXPIRY = "validto|expires|expire|exp|e|et"

    private fun tokenQuery(url: String): String? =
        runCatching { java.net.URLDecoder.decode(url.substringAfter('?', "").substringBefore('#'), "UTF-8") }
            .getOrNull()?.takeIf { it.isNotEmpty() }

    private fun tokenEpoch(q: String, names: String): Long? = Regex("""(?:^|[&~;=])(?:$names)=(\d{10,13})(?:$|[&~;])""").find(q)
        ?.groupValues?.get(1)?.toLong()?.let { if (it > 100_000_000_000L) it / 1000 else it }

    /** True when the address carries an expiry time that has passed by this phone's clock; null when it has none. */
    fun tokenExpired(url: String, nowSec: Long): Boolean? = tokenQuery(url)?.let { tokenEpoch(it, EXPIRY) }?.let { it < nowSec }

    /** "820 KB", "4.2 MB", "45 MB", "1.3 GB": short enough for a quality chip. */
    fun sizeText(bytes: Long): String {
        val kb = bytes / 1024.0
        val mb = kb / 1024.0
        val gb = mb / 1024.0
        return when {
            mb < 1 -> "${maxOf(1, Math.round(kb))} KB"
            mb < 10 -> String.format(java.util.Locale.US, "%.1f MB", mb)
            gb < 1 -> "${Math.round(mb)} MB"
            else -> String.format(java.util.Locale.US, "%.1f GB", gb)
        }
    }

    /** A stream's size from its bit rate and length, or null when either is unknown. */
    fun sizeFromBitrate(bitsPerSecond: Long, seconds: Double): Long? =
        if (bitsPerSecond > 0 && seconds > 0) (bitsPerSecond * seconds / 8).toLong() else null

    /** Length of a playlist in seconds; null while it is still live (no end yet). */
    fun duration(pl: Playlist.Media): Double? = pl.segments.sumOf { it.duration }.takeIf { pl.ended && it > 0 }

    /**
     * Size of a single-quality playlist: exact when its parts are byte ranges of one file,
     * otherwise scaled up from the first part ([firstPartBytes]).
     */
    fun playlistSize(pl: Playlist.Media, firstPartBytes: Long?): Pair<Long, Boolean>? {
        val total = duration(pl) ?: return null
        if (pl.segments.all { it.byteRange != null }) return pl.segments.sumOf { it.byteRange!!.length } to false
        val first = pl.segments.first()
        if (firstPartBytes == null || firstPartBytes <= 0 || first.duration <= 0) return null
        return (firstPartBytes * total / first.duration).toLong() to true
    }

    /**
     * The folder a media URL sits in. Sites like Reddit keep a video's HLS playlist, DASH manifest
     * and per-quality files side by side (v.redd.it/<id>/...), so one folder = one video.
     */
    fun folderOf(url: String) = stripQuery(url).substringBeforeLast('/')

    /**
     * Turns what the page offers as its description into the post caption:
     * drops Instagram's "1,234 likes, 5 comments - user on Date: "…"" and TikTok's
     * "… TikTok video from user (@user): "…"" wrappers, tidies blank lines, caps the length.
     */
    fun cleanCaption(raw: String?): String? {
        var s = raw?.trim() ?: return null
        IG_META.matchEntire(s)?.let { s = it.groupValues[1] }
        TT_META.matchEntire(s)?.let { s = it.groupValues[1] }
        s = s.replace("\r\n", "\n")
        // The page's own "See more" / "more" buttons, picked up with the text on screen.
        s = s.lines().filterNot { FOLD_BUTTON.matches(it.trim()) }.joinToString("\n")
        s = s.replace(TRAILING_MORE, "")
        s = s.replace(Regex("\n{3,}"), "\n\n").trim()
        if (s.length < 2) return null
        return s.take(5000)
    }

    private val FOLD_BUTTON = Regex("""(?i)(see|show|read)?\s*(more|less)|…\s*more|\.\.\.\s*more""")
    private val TRAILING_MORE = Regex("""(?i)(…|\.\.\.)\s*(see |read )?more$""")

    private fun pathOf(u: String): String = u.substringAfter("://").substringAfter('/', "").substringBefore('?').substringBefore('#')

    private val MEDIA_EXT = listOf(".mp4", ".webm", ".mkv", ".mov", ".m4v")
    private val SEGMENT_EXT = listOf(".ts", ".m4s", ".aac", ".key", ".vtt", ".srt")
}

/** What an MP4 file contains, read from its first bytes. */
object Mp4Probe {
    data class Tracks(
        val video: Boolean, val audio: Boolean, val width: Int = 0, val height: Int = 0,
        /** The file's length from its movie header, or 0 when the index isn't in the first bytes. */
        val durationSec: Double = 0.0,
    ) {
        val known get() = video || audio
        val videoOnly get() = video && !audio
        val audioOnly get() = audio && !video
    }

    /** Finds handler boxes ('hdlr' ... 'vide' / 'soun'). Unknown if the index sits at the end of the file. */
    fun tracks(head: ByteArray): Tracks {
        var video = false
        var audio = false
        var width = 0
        var height = 0
        var length = 0.0
        var i = 0
        while (i + 16 <= head.size) {
            // Movie header: timescale and duration (32-bit in v0, 64-bit duration in v1).
            if (length == 0.0 && head[i] == 'm'.code.toByte() && head[i + 1] == 'v'.code.toByte() &&
                head[i + 2] == 'h'.code.toByte() && head[i + 3] == 'd'.code.toByte()
            ) {
                val v = i + 4
                val v1 = head[v].toInt() == 1
                val ts = v + if (v1) 20 else 12
                if (ts + (if (v1) 12 else 8) <= head.size) {
                    val scale = int32(head, ts).toLong() and 0xFFFFFFFFL
                    val dur = if (v1) ((int32(head, ts + 4).toLong() and 0xFFFFFFFFL) shl 32) or (int32(head, ts + 8).toLong() and 0xFFFFFFFFL)
                    else int32(head, ts + 4).toLong() and 0xFFFFFFFFL
                    // All ones means "unknown"; fragmented files often say 0.
                    if (scale > 0 && dur > 0 && dur != 0xFFFFFFFFL && dur != -1L) length = dur.toDouble() / scale
                }
            }
            // Track header: width/height (16.16 fixed point) sit 76 (v0) or 88 (v1) bytes after the version byte.
            if (head[i] == 't'.code.toByte() && head[i + 1] == 'k'.code.toByte() &&
                head[i + 2] == 'h'.code.toByte() && head[i + 3] == 'd'.code.toByte()
            ) {
                val v = i + 4
                val off = v + if (head[v].toInt() == 1) 88 else 76
                if (off + 8 <= head.size) {
                    val w = int32(head, off) ushr 16
                    val h = int32(head, off + 4) ushr 16
                    if (h in 1..10_000 && h > height) { width = w; height = h }
                }
            }
            if (head[i] == 'h'.code.toByte() && head[i + 1] == 'd'.code.toByte() &&
                head[i + 2] == 'l'.code.toByte() && head[i + 3] == 'r'.code.toByte()
            ) {
                when (String(head, i + 12, 4, Charsets.ISO_8859_1)) {
                    "vide" -> video = true
                    "soun" -> audio = true
                }
            }
            i++
        }
        return Tracks(video, audio, width, height, length)
    }

    private fun int32(b: ByteArray, o: Int): Int =
        ((b[o].toInt() and 0xFF) shl 24) or ((b[o + 1].toInt() and 0xFF) shl 16) or
            ((b[o + 2].toInt() and 0xFF) shl 8) or (b[o + 3].toInt() and 0xFF)
}

/** Whole-file size from a reply: the total in Content-Range for a range request, else Content-Length of a full reply. */
fun Http.Response.totalSize(): Long? {
    conn.getHeaderField("Content-Range")?.substringAfterLast('/')?.trim()?.toLongOrNull()?.let { return it.takeIf { n -> n > 0 } }
    return if (conn.responseCode == 200) conn.contentLengthLong.takeIf { it > 0 } else null
}

/** Size of the file at [url], asking for one byte so nothing big is downloaded. Null if the server doesn't say. */
fun Http.size(url: String): Long? = runCatching {
    val r = open(url, ByteRange(1, 0))
    try { r.totalSize() } finally { r.close() }
}.getOrNull()

/** The first bytes of a file, plus its whole size when the server tells it. */
class Head(val bytes: ByteArray, val size: Long?)

/** Reads the first [max] bytes of a URL (asks for a byte range, stops early if ignored). */
fun Http.head(url: String, max: Int): ByteArray = headWithSize(url, max).bytes

fun Http.headWithSize(url: String, max: Int): Head {
    val r = open(url, ByteRange(max.toLong(), 0))
    try {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        val s = r.stream
        while (out.size() < max) {
            val n = s.read(buf, 0, minOf(buf.size, max - out.size()))
            if (n < 0) break
            out.write(buf, 0, n)
        }
        return Head(out.toByteArray(), r.totalSize())
    } finally {
        r.close()
    }
}
