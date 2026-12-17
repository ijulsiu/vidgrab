package app.vidgrab

import android.content.Context
import android.webkit.WebResourceResponse
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.concurrent.thread

/**
 * The browser's ad blocker, built on EasyList and EasyList Adult (assets/adblock, made by tools/adlists.py):
 * requests to ad servers and to ad addresses on normal sites get an empty answer, each site's ad boxes are hidden,
 * and sites known to send ads over WebSockets get none. Video hosts are never blocked.
 */
object AdBlock {
    /** Matched against the request's host and every parent domain (ads.example.com matches example.com). */
    private val BUILT_IN = setOf(
        // Google ad serving
        "doubleclick.net", "googlesyndication.com", "googleadservices.com", "adservice.google.com",
        "imasdk.googleapis.com", "pagead2.googlesyndication.com", "googletagservices.com",
        // Pop-under and redirect networks common on file and stream hosts
        "popads.net", "popcash.net", "propellerads.com", "propellerclick.com", "onclickads.net", "onclkds.com",
        "adsterra.com", "adsterratech.com", "highperformanceformat.com", "profitablegatecpm.com", "effectivegatecpm.com",
        "exoclick.com", "exosrv.com", "juicyads.com", "trafficjunky.net", "hilltopads.net", "hilltopads.com",
        "clickadu.com", "adcash.com", "admaven.com", "ad-maven.com", "monetag.com", "galaksion.com",
        "pushails.com", "realsrv.com", "a-ads.com", "bidvertiser.com", "revcontent.com", "mgid.com",
        "taboola.com", "outbrain.com", "zeropark.com", "richpush.co", "evadav.com", "rollerads.com",
        "adskeeper.com", "adnxs.com", "rubiconproject.com", "pubmatic.com", "openx.net", "criteo.com", "criteo.net",
        "amazon-adsystem.com", "advertising.com", "yieldmo.com", "smartadserver.com", "33across.com",
        // Trackers that slow the page down
        "scorecardresearch.com", "quantserve.com", "hotjar.com", "mc.yandex.ru",
    )

    /** Where the videos themselves come from: never refused, whatever a list says. */
    private val NEVER = setOf("phncdn.com", "fbcdn.net", "cdninstagram.com", "twimg.com", "redd.it", "redditmedia.com",
        "tiktokcdn.com", "tiktokcdn-us.com", "googlevideo.com")

    @Volatile private var hosts: Set<String> = BUILT_IN
    /** host, parent domain or "name.*" (any ending) to the ad addresses on it. */
    @Volatile private var paths: Map<String, List<Regex>> = emptyMap()
    @Volatile private var hide: Map<String, List<String>> = emptyMap()
    @Volatile private var noSocket: Set<String> = emptySet()
    @Volatile var ruleCount = BUILT_IN.size
        private set
    private var loading = false

    /** Reads the lists in the background; until then the short built-in list is used. */
    fun load(ctx: Context) {
        synchronized(this) { if (loading) return; loading = true }
        val assets = ctx.applicationContext.assets
        thread(name = "adblock-load", isDaemon = true) {
            runCatching { loadFrom { assets.open("adblock/$it") } }
                .onFailure { DebugLog.log("Ad block lists didn't load: ${it.message}") }
        }
    }

    internal fun loadFrom(open: (String) -> InputStream) {
        fun lines(name: String) = open(name).bufferedReader().useLines { seq -> seq.filter { it.isNotBlank() && !it.startsWith("#") }.toList() }
        val h = HashSet<String>(BUILT_IN)
        lines("hosts.txt").forEach { h += it.trim() }
        val p = HashMap<String, MutableList<Regex>>()
        lines("paths.txt").forEach { line ->
            val host = line.substringBefore('\t'); val pat = line.substringAfter('\t', "")
            if (pat.isNotEmpty()) runCatching { p.getOrPut(host) { ArrayList(1) } += pattern(pat) }
        }
        val c = HashMap<String, MutableList<String>>()
        lines("hide.txt").forEach { line ->
            val site = line.substringBefore('\t'); val sel = line.substringAfter('\t', "")
            if (sel.isNotEmpty()) c.getOrPut(site) { ArrayList(2) } += sel
        }
        val n = lines("nosocket.txt").map { it.trim() }.toSet()
        hosts = h; paths = p; hide = c; noSocket = n
        ruleCount = h.size + p.values.sumOf { it.size } + c.values.sumOf { it.size } + n.size
        DebugLog.log("Ad block lists loaded: ${h.size} ad servers, ${p.values.sumOf { it.size }} ad addresses, ${c.values.sumOf { it.size }} hiding rules")
    }

    /** An EasyList address pattern ("/_xa/ads", "/banner*.gif", "/ad^") as a regex for the path and query. */
    internal fun pattern(p: String): Regex {
        val sb = StringBuilder("^")
        val body = p.removeSuffix("|")
        for (ch in body) when (ch) {
            '*' -> sb.append(".*")
            '^' -> sb.append("(?:[/?&=:;,]|$)")
            else -> sb.append(Regex.escape(ch.toString()).let { if (ch.isLetterOrDigit()) ch.toString() else it })
        }
        if (p.endsWith("|")) sb.append('$')
        return Regex(sb.toString(), RegexOption.IGNORE_CASE)
    }

    /** The names a rule can be filed under for [host]: itself, its parent domains, and each with any ending ("pornhub.*"). */
    internal fun keys(host: String): List<String> {
        val out = ArrayList<String>()
        var h = host.lowercase().trimEnd('.')
        while (true) {
            out += h
            val dot = h.lastIndexOf('.')
            if (dot > 0) out += h.substring(0, dot) + ".*"
            val first = h.indexOf('.')
            if (first < 0 || h.indexOf('.', first + 1) < 0) break
            h = h.substring(first + 1)
        }
        return out
    }

    private fun inList(set: Set<String>, host: String): Boolean {
        var h = host
        while (true) {
            if (h in set) return true
            val dot = h.indexOf('.')
            if (dot < 0 || h.indexOf('.', dot + 1) < 0) return false // stop at "example.com"
            h = h.substring(dot + 1)
        }
    }

    /** True if [host] is an ad server. */
    fun isAd(host: String?): Boolean {
        val h = host?.lowercase()?.trimEnd('.') ?: return false
        return !inList(NEVER, h) && inList(hosts, h)
    }

    /**
     * True if the request for [url], made by a page on [pageHost], is an ad. The site's own requests are only
     * refused when they match one of its ad addresses, so a list never takes a site's own pages away.
     */
    fun blocks(url: String, pageHost: String?): Boolean {
        val rest = url.substringAfter("://", "")
        val host = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfter('@').substringBefore(':').lowercase()
        if (host.isEmpty() || inList(NEVER, host)) return false
        val firstParty = pageHost != null && MediaUtil.serviceOf(host) == MediaUtil.serviceOf(pageHost.lowercase())
        if (!firstParty && inList(hosts, host)) return true
        val p = paths
        if (p.isEmpty()) return false
        val path = rest.substring(rest.indexOf('/').takeIf { it >= 0 } ?: rest.length).substringBefore('#').ifEmpty { "/" }
        return keys(host).any { k -> p[k]?.any { it.containsMatchIn(path) } == true }
    }

    /** CSS that hides [host]'s ad boxes: one rule per selector, so one the browser doesn't know can't spoil the rest. */
    fun hideCss(host: String?): String {
        if (host.isNullOrEmpty()) return ""
        val c = hide
        val sels = keys(host).flatMap { c[it].orEmpty() }.distinct()
        return sels.joinToString("\n") { "$it{display:none!important}" }
    }

    /** True if [host]'s ads come over WebSockets, so the page's WebSockets are switched off there. */
    fun noSockets(host: String?): Boolean = host != null && keys(host).any { it in noSocket }

    /** What the page gets instead of the ad: an empty, successful response. */
    fun empty(): WebResourceResponse = WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
}
