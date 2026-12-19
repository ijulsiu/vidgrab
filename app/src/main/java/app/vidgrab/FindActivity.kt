package app.vidgrab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executors

/**
 * The panel that opens over another app when a link is shared to VidGrab (or pasted in the app).
 * It plays the page, catches the video's address, offers the qualities, and closes once the download starts.
 */
class FindActivity : Activity() {

    private lateinit var panel: LinearLayout
    private lateinit var slot: FrameLayout
    private lateinit var web: WebView
    private lateinit var poster: ImageView
    private lateinit var line: ProgressBar
    private lateinit var source: TextView
    private lateinit var showPage: Button
    private lateinit var fullPage: Button
    private lateinit var details: ScrollView
    private lateinit var titleView: TextView
    private lateinit var captionView: TextView
    private lateinit var copyCaption: Button
    private lateinit var status: TextView
    private lateinit var choicesScroll: HorizontalScrollView
    private lateinit var choices: LinearLayout
    private lateinit var save: Button
    private lateinit var allFound: Button
    private lateinit var foundList: LinearLayout

    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newCachedThreadPool()

    private enum class Kind { HLS, DASH, FILE }

    /** Media URLs seen while the page plays, with the request headers the player used. */
    private class Candidate(val url: String, val headers: Map<String, String>, val kind: Kind) {
        /** Filled in by a quick probe of the file's first bytes (plain files only). */
        @Volatile var tracks: Mp4Probe.Tracks? = null
        var label: TextView? = null
        var row: View? = null
        val isStream get() = kind != Kind.FILE
        /** For streams: "up to 1080p" etc., once the playlist has been read. */
        @Volatile var streamInfo: String? = null
        @Volatile var master: Playlist.Master? = null
        @Volatile var dash: DashManifest? = null
        @Volatile var problem: String? = null
        /** True once the probe or playlist read has finished, whatever it found. */
        @Volatile var ready = false
        /** Plain files: the whole file's size, when the server says it. */
        @Volatile var size: Long? = null
        /** HLS: the video's length in seconds, read from one quality's playlist. */
        @Volatile var durationSec: Double? = null
        /** Single-quality HLS: its size, and whether that is an estimate. */
        @Volatile var streamSize: Pair<Long, Boolean>? = null
    }

    /** One quality button under the video. */
    private class Choice(
        val label: String, val height: Int, val sound: Boolean, val photo: Boolean = false,
        /** Bytes the download will take, or null when the source doesn't tell. */
        val size: Long? = null, val estimate: Boolean = false,
        /** The video's length in seconds, when the source says. */
        val lengthSec: Double? = null,
        val run: (done: () -> Unit) -> Unit,
    ) {
        /** "45 MB", or "~45 MB" when worked out from the stream's bit rate. */
        val sizeText: String? get() = size?.let { (if (estimate) "~" else "") + MediaUtil.sizeText(it) }

        /** The line under the label: "~1.2 GB · 24:31", either part when only one is known. */
        val detailText: String? get() = listOfNotNull(sizeText, Ui.length(lengthSec)).joinToString(" · ").ifEmpty { null }
    }

    /** Quality playlists listed by a main playlist we already show: hidden as duplicates. */
    private val coveredStreams: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private val candidates = LinkedHashMap<String, Candidate>()
    private var filesLogged = 0
    private var pageUrl: String = ""
    private var pageTitle: String = ""
    /** Services the page may navigate within (the link's own, plus mirrors it redirected to). */
    private val sites = HashSet<String>()
    private var docStartScript = false
    private var userAgent = ""

    private var choiceList: List<Choice> = emptyList()
    private var picked = -1
    private var saving = false
    private var fullPageMode = false
    private var posterUrl: String? = null
    private var caption: String? = null
    private var infoAsked = false
    /** Opened from the in-app browser: the videos are already known, so no page is loaded here. */
    private var handoff = false
    @Volatile private var blockedAds = 0
    /** Pictures in a photo post (carousel), in order. */
    private val photos = LinkedHashSet<String>()
    /** Size of each photo, filled in as the servers answer. */
    private val photoSizes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val photoSizeAsked = HashSet<String>()
    private var photoScans = 0

    private val refreshTask = Runnable { refresh() }

    /**
     * Looks for a photo post's pictures a few times as the page settles. On a carousel it taps the post's own
     * Next button between looks, since pictures further along only load when you swipe to them.
     */
    private val photoScan: Runnable = object : Runnable {
        override fun run() {
            if (isDestroyed || saving || handoff) return
            photoScans++
            web.evaluateJavascript(PHOTOS_JS) { json ->
                val list = runCatching { org.json.JSONArray(org.json.JSONArray("[$json]").optString(0)) }.getOrNull()
                val before = photos.size
                if (list != null) for (i in 0 until list.length()) list.optString(i).takeIf { it.startsWith("http") }?.let { photos += it }
                if (photos.size != before) { DebugLog.log("Photos on page: ${photos.size}"); scheduleRefresh() }
                if (photoScans >= 25) return@evaluateJavascript
                if (photos.isNotEmpty()) {
                    web.evaluateJavascript(NEXT_PHOTO_JS) { moved -> if (moved == "true") main.postDelayed(this, 700) }
                } else if (photoScans < 4) {
                    main.postDelayed(this, 2500)
                }
            }
        }
    }

    private val noVideoTimeout = Runnable {
        if (candidates.isEmpty()) {
            line.visibility = View.GONE
            setStatus("No video yet. Tap play on the page above. If an ad covers it, close the ad first.")
            DebugLog.log("No video detected after 20 s")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        setContentView(R.layout.activity_find)
        AdBlock.load(this)
        panel = findViewById(R.id.panel)
        slot = findViewById(R.id.slot)
        slot.clipToOutline = true // the page and poster follow the rounded corners
        web = findViewById(R.id.web)
        poster = findViewById(R.id.poster)
        line = findViewById(R.id.line)
        source = findViewById(R.id.source)
        showPage = findViewById(R.id.show_page)
        fullPage = findViewById(R.id.full_page)
        details = findViewById(R.id.details)
        titleView = findViewById(R.id.title)
        captionView = findViewById(R.id.caption)
        copyCaption = findViewById(R.id.copy_caption)
        copyCaption.setOnClickListener { caption?.let { copyText(it) } }
        captionView.setOnClickListener {
            val open = captionView.maxLines == 3
            captionView.maxLines = if (open) Int.MAX_VALUE else 3
            captionView.contentDescription = null
        }
        status = findViewById(R.id.status)
        choicesScroll = findViewById(R.id.choices_scroll)
        choices = findViewById(R.id.choices)
        save = findViewById(R.id.save)
        allFound = findViewById(R.id.all_found)
        foundList = findViewById(R.id.found_list)

        findViewById<View>(R.id.scrim).setOnClickListener { finish() }
        findViewById<Button>(R.id.close).setOnClickListener { finish() }
        showPage.setOnClickListener { setPosterShown(poster.visibility != View.VISIBLE) }
        fullPage.setOnClickListener { setFullPage(!fullPageMode) }
        save.setOnClickListener { saveSelected() }
        allFound.setOnClickListener {
            val open = foundList.visibility != View.VISIBLE
            foundList.visibility = if (open) View.VISIBLE else View.GONE
            updateAllFoundLabel()
        }
        limitPanelHeight()

        setupWebView()
        askPermissions()
        handleIntent(intent)
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        web.destroy()
        io.shutdownNow()
        super.onDestroy()
    }

    override fun finish() {
        super.finish()
        @Suppress("DEPRECATION") overridePendingTransition(0, R.anim.sheet_out)
    }

    /* ----------------------------- input ---------------------------------- */

    private fun handleIntent(intent: Intent?) {
        intent?.getStringExtra(EXTRA_HANDOFF)?.let { startHandoff(it); return }
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> intent?.getStringExtra(EXTRA_URL)
        }
        val link = text?.let { MainActivity.extractUrl(it) }
        if (link == null) {
            showProblem("There's no link in what you shared. Copy the post's link, then share or paste that instead.")
            return
        }
        startSearch(link)
    }

    private fun startSearch(link: String) {
        val host = Uri.parse(link).host?.lowercase()
        if (host == null) {
            showProblem("That doesn't look like a link to a post.")
            return
        }
        pageUrl = link
        pageTitle = ""
        source.text = Ui.siteName(link)
        DebugLog.log("Open ${DebugLog.clean(link)}")
        DebugLog.lastPage = link
        DebugLog.lastFound = emptyList()
        if (MediaUtil.isYouTube(host)) {
            showProblem("YouTube isn't supported. YouTube protects its video streams, and downloading them is against its terms. To watch offline, use the Download button in the YouTube app (YouTube Premium), or YouTube Studio for your own videos.")
            return
        }
        synchronized(sites) { sites.clear(); sites += MediaUtil.serviceOf(host) }
        setStatus("Looking for the video on this page")
        PrivateDns.apply(this) { if (!isDestroyed) web.loadUrl(link) }
        main.postDelayed(noVideoTimeout, 20_000)
    }

    private fun startHandoff(json: String) {
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return showProblem("Something went wrong passing the video over. Tap Save again.")
        handoff = true
        infoAsked = true
        pageUrl = o.optString("page")
        pageTitle = o.optString("title")
        source.text = Ui.siteName(pageUrl)
        DebugLog.lastPage = pageUrl
        line.visibility = View.GONE
        fullPage.visibility = View.GONE
        web.visibility = View.GONE
        titleView.text = MediaUtil.cleanTitle(pageTitle, linkCode())
        titleView.visibility = View.VISIBLE
        caption = if (!MediaUtil.hasCaptions(Uri.parse(pageUrl).host.orEmpty())) null
            else MediaUtil.cleanCaption(o.optString("caption")) ?: MediaUtil.captionFromTitle(pageTitle)
        showCaption()
        val cover = o.optString("poster").takeIf { it.startsWith("http") }
        if (cover == null) slot.visibility = View.GONE else showPoster(cover, pageBehind = false)
        val items = o.optJSONArray("items") ?: org.json.JSONArray()
        if (items.length() == 0) return showProblem("No video was found on that page. Play the video, then tap Save again.")
        setStatus("Reading the available qualities")
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            val h = HashMap<String, String>()
            it.optJSONObject("headers")?.let { hj -> hj.keys().forEach { k -> h[k] = hj.getString(k) } }
            onMediaFound(it.getString("url"), h)
        }
        DebugLog.log("From the browser: ${items.length()} item(s) on ${DebugLog.clean(pageUrl)}")
    }

    /** A dead end before any page loads: no player, just the message and Close. */
    private fun showProblem(msg: String) {
        slot.visibility = View.GONE
        fullPage.visibility = View.GONE
        save.visibility = View.GONE
        setStatus(msg)
    }

    /* ----------------------------- panel ---------------------------------- */

    /** The details part scrolls if a long caption or list would push the panel past the screen. */
    private fun limitPanelHeight() {
        panel.viewTreeObserver.addOnGlobalLayoutListener {
            if (fullPageMode) return@addOnGlobalLayoutListener
            val max = (resources.displayMetrics.heightPixels * 0.88).toInt()
            val lp = details.layoutParams as LinearLayout.LayoutParams
            val others = panel.height - details.height
            val room = (max - others).coerceAtLeast(dp(160))
            val want = if (details.getChildAt(0).height > room) room else ViewGroup.LayoutParams.WRAP_CONTENT
            if (lp.height != want) { lp.height = want; details.layoutParams = lp }
        }
    }

    /** Full height for logging in or closing a stubborn ad; back to the panel afterwards. */
    private fun setFullPage(on: Boolean) {
        fullPageMode = on
        panel.layoutParams = (panel.layoutParams as FrameLayout.LayoutParams).apply {
            height = if (on) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
        }
        slot.layoutParams = (slot.layoutParams as LinearLayout.LayoutParams).apply {
            height = if (on) 0 else dp(200)
            weight = if (on) 1f else 0f
        }
        details.visibility = if (on) View.GONE else View.VISIBLE
        if (on) setPosterShown(false)
        showPage.visibility = if (!on && posterUrl != null && poster.drawable != null) View.VISIBLE else View.GONE
        fullPage.text = if (on) "Back to the video" else "Open full page to log in"
        if (!on && poster.drawable != null) setPosterShown(true)
    }

    private fun setPosterShown(show: Boolean) {
        poster.visibility = if (show) View.VISIBLE else View.GONE
        showPage.text = if (show) "Show page" else "Show cover"
    }

    private fun showCaption() {
        val c = caption ?: return
        captionView.text = c
        captionView.visibility = View.VISIBLE
        copyCaption.visibility = View.VISIBLE
    }

    private fun copyText(text: String) {
        getSystemService(android.content.ClipboardManager::class.java)
            .setPrimaryClip(android.content.ClipData.newPlainText("Caption", text))
        // Android 13+ shows its own "Copied" notice.
        if (android.os.Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Caption copied", Toast.LENGTH_SHORT).show()
    }

    /** Title, caption, and cover image from the page: read once the video is found. */
    private fun readPageInfo() {
        if (infoAsked) return
        infoAsked = true
        titleView.text = MediaUtil.cleanTitle(pageTitle, linkCode())
        titleView.visibility = View.VISIBLE
        // File hosts have no captions, only their own site blurb in the meta tags: skip them.
        if (MediaUtil.hasCaptions(Uri.parse(pageUrl).host.orEmpty())) {
            web.evaluateJavascript(CAPTION_JS) { json ->
                val raw = runCatching { org.json.JSONArray("[$json]").optString(0) }.getOrNull()
                caption = MediaUtil.cleanCaption(raw) ?: MediaUtil.captionFromTitle(pageTitle)
                showCaption()
            }
        }
        web.evaluateJavascript(POSTER_JS) { json ->
            val url = runCatching { org.json.JSONArray("[$json]").optString(0) }.getOrNull()
            if (url.isNullOrBlank() || !url.startsWith("http")) return@evaluateJavascript
            showPoster(url, pageBehind = true)
        }
    }

    /** Loads the post's cover into the panel. [pageBehind]: the live page is underneath and can be shown instead. */
    private fun showPoster(url: String, pageBehind: Boolean) {
        posterUrl = url
        val headers = mapOf("User-Agent" to userAgent, "Referer" to pageUrl)
        io.execute {
            val bmp = runCatching { Thumbs.decode(Http(headers).bytes(url, retries = 1)) }.getOrNull()
            main.post {
                if (bmp == null) { if (!pageBehind) slot.visibility = View.GONE; return@post }
                poster.setImageBitmap(bmp)
                if (!fullPageMode) setPosterShown(true)
                if (pageBehind && !fullPageMode) showPage.visibility = View.VISIBLE
            }
        }
    }

    private fun linkCode() = Uri.parse(pageUrl).pathSegments.lastOrNull { it.isNotBlank() } ?: "video"

    /* ---------------------------- web view -------------------------------- */

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.setSupportMultipleWindows(true) // lets us swallow pop-up ads in onCreateWindow
        s.javaScriptCanOpenWindowsAutomatically = false
        // Look like regular Chrome: some players refuse to run inside "wv" web views.
        userAgent = s.userAgentString.replace("; wv", "").replace(Regex("""Version/\S+ """), "")
        s.userAgentString = userAgent
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(Bridge(), "VidGrab")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            // Runs in every frame, including the embedded player iframe.
            WebViewCompat.addDocumentStartJavaScript(web, SNIFF_JS, setOf("*"))
            docStartScript = true
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme != "http" && url.scheme != "https") return true // intent://, market:// ad links
                if (!request.isForMainFrame) return false
                val host = url.host?.lowercase() ?: return true
                // Same service is fine (vm.tiktok.com -> www.tiktok.com, login pages); anything else is an ad redirect.
                val service = MediaUtil.serviceOf(host)
                if (MediaUtil.isYouTube(host)) return true
                synchronized(sites) {
                    if (host.contains("vidara") || service in sites) return false
                    // Server redirects (HTTP 30x) while the page loads are mirror hops, not ads:
                    // ads redirect with scripts or on taps, which arrive here without isRedirect.
                    if (request.isRedirect) {
                        sites += service
                        DebugLog.log("Allowed redirect to $host")
                        return false
                    }
                }
                DebugLog.log("Blocked navigation to $host")
                return true
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (Prefs.blockAds && AdBlock.blocks(request.url.toString(), Uri.parse(pageUrl).host)) {
                    blockedAds++
                    return AdBlock.empty()
                }
                val url = request.url.toString()
                if (MediaUtil.looksLikeMediaRequest(url, request.requestHeaders)) onMediaFound(url, request.requestHeaders)
                return null // never change what the page loads
            }

            override fun onPageFinished(view: WebView, url: String) {
                CookieManager.getInstance().flush() // keep a login made in "Open full page to log in"
                if (!docStartScript) view.evaluateJavascript(SNIFF_JS, null)
                view.evaluateJavascript(PLAY_JS, null)
                main.postDelayed({ web.evaluateJavascript(PLAY_JS, null) }, 2500)
                if (photoScans == 0) main.postDelayed(photoScan, 1500)
                if (candidates.isEmpty()) setStatus("Page loaded. Still looking for the video.")
                view.title?.let { if (it.isNotBlank() && !it.startsWith("http")) pageTitle = it }
                DebugLog.log("Page loaded: ${DebugLog.clean(url)}" + if (blockedAds > 0) ", $blockedAds ad requests blocked" else "")
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onCreateWindow(view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message): Boolean = false
            override fun onReceivedTitle(view: WebView, title: String?) {
                if (!title.isNullOrBlank() && !title.startsWith("http")) pageTitle = title
            }
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun hideCss(host: String?): String = if (Prefs.blockAds) AdBlock.hideCss(host) else ""

        @JavascriptInterface
        fun noSockets(host: String?): Boolean = Prefs.blockAds && AdBlock.noSockets(host)

        @JavascriptInterface
        fun found(url: String?, frameUrl: String?) {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return
            if (MediaUtil.isSegment(url)) return
            val headers = HashMap<String, String>()
            frameUrl?.takeIf { it.startsWith("http") }?.let { headers["Referer"] = it }
            onMediaFound(url, headers)
        }
    }

    private fun onMediaFound(rawUrl: String, requestHeaders: Map<String, String>?) {
        val url = MediaUtil.wholeFileUrl(rawUrl)
        val kind = when {
            MediaUtil.isHls(url) -> Kind.HLS
            MediaUtil.isDash(url) -> Kind.DASH
            else -> Kind.FILE
        }
        val keep = HashMap<String, String>()
        requestHeaders?.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("Origin", true) || k.equals("User-Agent", true)) keep[k] = v
        }
        val c = Candidate(url, keep, kind)
        val folder = MediaUtil.folderOf(url)
        val replaced: List<Candidate>
        synchronized(candidates) {
            if (candidates.containsKey(url)) return
            // A quality's own playlist under a main playlist we already show is just noise.
            if (kind == Kind.HLS && MediaUtil.stripQuery(url) in coveredStreams) return
            // One video per folder (Reddit): a stream beats loose files, HLS beats DASH.
            val sameFolder = candidates.values.filter { MediaUtil.folderOf(it.url) == folder }
            if (kind == Kind.FILE && sameFolder.any { it.isStream }) return
            if (kind == Kind.DASH && sameFolder.any { it.kind == Kind.HLS }) return
            replaced = when (kind) {
                Kind.HLS -> sameFolder.filter { it.kind != Kind.HLS }
                Kind.DASH -> sameFolder.filter { it.kind == Kind.FILE }
                Kind.FILE -> emptyList()
            }
            replaced.forEach { candidates.remove(it.url) }
            candidates[url] = c
        }
        // Long thumbnail pages find hundreds of files: log the first few so the rest of the log survives.
        if (kind != Kind.FILE || ++filesLogged <= 10) DebugLog.log("Found $kind ${DebugLog.clean(url)}" + if (replaced.isNotEmpty()) " (replaces ${replaced.size} in the same folder)" else "")
        main.post {
            replaced.forEach { r -> r.row?.let { foundList.removeView(it) } }
            addCandidateRow(c)
        }
        if (kind == Kind.FILE) io.execute { probe(c); main.post { updateLabel(c) } }
        if (kind == Kind.HLS) io.execute { classifyStream(c) }
        if (kind == Kind.DASH) io.execute { classifyDash(c) }
    }


    /** Reads an HLS playlist: labels it, and hides the per-quality playlists a main playlist lists. */
    private fun classifyStream(c: Candidate) {
        val pl = runCatching { Http(headersFor(c)).text(c.url).let { (t, u) -> HlsParser.parse(t, u) } }
            .onFailure { DebugLog.log("Playlist check failed ${DebugLog.clean(c.url)}: ${it.message}") }.getOrNull()
        if (pl == null) { c.ready = true; main.post { updateLabel(c) }; return }
        when (pl) {
            is Playlist.Master -> {
                val best = pl.best()
                c.master = pl.takeIf { it.variants.isNotEmpty() }
                c.streamInfo = if (best != null && best.height > 0) "up to ${best.height}p, ${pl.variants.size} qualities" else "${pl.variants.size} qualities"
                val covered = (pl.variants.map { it.uri } + pl.renditions.mapNotNull { it.uri }).map { MediaUtil.stripQuery(it) }
                coveredStreams += covered
                val dupes = synchronized(candidates) {
                    candidates.values.filter { it !== c && it.kind == Kind.HLS && MediaUtil.stripQuery(it.url) in covered }
                        .onEach { candidates.remove(it.url) }
                }
                c.ready = true
                main.post {
                    dupes.forEach { d -> d.row?.let { foundList.removeView(it) } }
                    updateLabel(c)
                }
                // Every quality is the same length: read the lightest one's playlist to learn it.
                pl.variants.minByOrNull { it.bandwidth }?.let { v ->
                    val media = runCatching { Http(headersFor(c)).text(v.uri).let { (t, u) -> HlsParser.parse(t, u) } }.getOrNull()
                    c.durationSec = (media as? Playlist.Media)?.let { MediaUtil.duration(it) }
                    if (c.durationSec != null) main.post { scheduleRefresh() }
                }
            }
            is Playlist.Media -> {
                c.ready = true
                if (MediaUtil.stripQuery(c.url) in coveredStreams) {
                    synchronized(candidates) { candidates.remove(c.url) }
                    main.post { c.row?.let { foundList.removeView(it) }; scheduleRefresh() }
                } else {
                    c.streamInfo = "single quality"
                    main.post { updateLabel(c) }
                    if (pl.ended && pl.segments.isNotEmpty()) {
                        val first = if (pl.segments.all { it.byteRange != null }) null else Http(headersFor(c)).size(pl.segments.first().uri)
                        c.streamSize = MediaUtil.playlistSize(pl, first)
                        if (c.streamSize != null) main.post { updateLabel(c) }
                    }
                }
            }
        }
    }

    /** Reads a DASH manifest so its qualities can be offered, or the reason it can't be saved shown. */
    private fun classifyDash(c: Candidate) {
        val m = runCatching { Http(headersFor(c)).text(c.url).let { (x, u) -> DashParser.parse(x, u) } }
            .onFailure { DebugLog.log("DASH manifest failed: ${it.message}") }
        c.dash = m.getOrNull()
        c.problem = when {
            m.isFailure -> "Couldn't read this stream: ${m.exceptionOrNull()?.message}"
            c.dash?.live == true -> "This is a live stream, which can't be saved."
            c.dash?.protectedOnly == true -> "This video is copy-protected (DRM), so it can't be saved."
            c.dash?.videos.isNullOrEmpty() && c.dash?.audios.isNullOrEmpty() -> "No video found in this stream."
            else -> null
        }
        c.ready = true
        main.post { updateLabel(c) }
    }

    /** Reads the start of a file to learn its resolution and whether it holds video, sound, or both. */
    private fun probe(c: Candidate): Mp4Probe.Tracks? {
        c.tracks?.let { return it }
        val head = runCatching { Http(headersFor(c)).headWithSize(c.url, 128 * 1024) }
            .onFailure { DebugLog.log("Probe failed ${DebugLog.clean(c.url)}: ${it.message}") }.getOrNull()
        val t = head?.let { h -> runCatching { Mp4Probe.tracks(h.bytes) }.getOrNull() }
        c.size = head?.size
        c.tracks = t
        c.ready = true
        return t
    }

    private fun describe(c: Candidate): String {
        if (c.kind == Kind.HLS) {
            val size = c.streamSize?.let { (n, est) -> ", " + (if (est) "~" else "") + MediaUtil.sizeText(n) }.orEmpty() +
                Ui.length(c.durationSec)?.let { ", $it" }.orEmpty()
            return c.streamInfo?.let { "Stream, $it$size" } ?: "Stream (HLS)"
        }
        if (c.kind == Kind.DASH) return "Stream (DASH)" + Ui.length(c.dash?.durationSec)?.let { ", $it" }.orEmpty()
        val t = c.tracks
        val size = c.size?.let { ", " + MediaUtil.sizeText(it) }.orEmpty() + Ui.length(t?.durationSec)?.let { ", $it" }.orEmpty()
        return when {
            t == null || !t.known -> "Video file$size"
            t.audioOnly -> "Sound only$size"
            else -> {
                val q = if (t.height > 0) "${t.height}p, " else ""
                q + (if (t.videoOnly) "picture only (sound gets added)" else "picture and sound") + size
            }
        }
    }

    private fun updateLabel(c: Candidate) {
        val uri = Uri.parse(c.url)
        c.label?.text = "${describe(c)}\n${uri.host}${(uri.path ?: "").takeLast(32)}"
        scheduleRefresh()
    }

    /** Streams first, then files from highest to lowest resolution; sound-only files last. */
    private fun sorted(): List<Candidate> = synchronized(candidates) { candidates.values.toList() }.sortedWith(
        compareBy<Candidate> { if (it.isStream) 0 else 1 }
            .thenBy { if (it.tracks?.audioOnly == true) 1 else 0 }
            .thenByDescending { it.tracks?.height ?: 0 }
            .thenByDescending { if (it.tracks?.audio == true) 1 else 0 },
    )

    private fun sortRows(list: List<Candidate>) {
        val rows = list.mapNotNull { it.row }
        if (rows == (0 until foundList.childCount).map { foundList.getChildAt(it) }) return
        foundList.removeAllViews()
        rows.forEach { foundList.addView(it) }
    }

    /** A row in "All files found": every address the page used, for when the main choice isn't the right one. */
    private fun addCandidateRow(c: Candidate) {
        main.removeCallbacks(noVideoTimeout)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(4))
        }
        val label = TextView(this).apply {
            textSize = 13f
            setTextColor(getColor(R.color.text_dim))
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sound = Button(this, null, 0, R.style.Btn_Text).apply {
            text = "Sound"
            contentDescription = "Save only the sound of this file"
        }
        val btn = Button(this, null, 0, R.style.Btn_Text).apply {
            text = "Save"
            setTextColor(getColor(R.color.text))
        }
        sound.setOnClickListener { beginDownload(c, btn, sound, audioOnly = true) }
        btn.setOnClickListener { beginDownload(c, btn, sound, audioOnly = false) }
        row.addView(label)
        row.addView(sound)
        row.addView(btn)
        c.label = label
        c.row = row
        updateLabel(c)
    }

    private fun updateAllFoundLabel() {
        val n = synchronized(candidates) { candidates.size }
        allFound.visibility = if (n > 1 && !saving) View.VISIBLE else View.GONE
        allFound.text = if (foundList.visibility == View.VISIBLE) "Hide the files found" else "All files found on this page ($n)"
    }

    /* ----------------------------- choices -------------------------------- */

    private fun scheduleRefresh() {
        main.removeCallbacks(refreshTask)
        main.postDelayed(refreshTask, 150)
    }

    /** Picks the video (or the post's photos) to offer and lays out the choices. */
    private fun refresh() {
        val list = sorted()
        sortRows(list)
        updateAllFoundLabel()
        DebugLog.lastFound = list.map { "${describe(it).substringBefore(" (")} ${DebugLog.clean(it.url)}" }
        if ((list.isEmpty() && photos.isEmpty()) || saving) return
        main.removeCallbacks(noVideoTimeout)
        line.visibility = View.GONE
        readPageInfo()

        val built = ArrayList<Choice>()
        var waitText: String? = null
        if (list.isNotEmpty()) {
            val primary = list.firstOrNull { it.tracks?.audioOnly != true } ?: list.first()
            when {
                !primary.ready -> waitText = "Reading the available qualities"
                primary.problem != null -> waitText = primary.problem
                else -> built += buildChoices(primary, list)
            }
        }
        if (photos.isNotEmpty()) {
            val n = photos.size
            askPhotoSizes()
            val sizes = photos.map { photoSizes[it] }
            val total = if (sizes.all { it != null }) sizes.sumOf { it!! } else null
            built += Choice(if (n == 1) "Photo" else "$n photos", 0, false, photo = true, size = total) { d -> savePhotos(d) }
        }
        if (built.isEmpty()) {
            setStatus(waitText ?: "Reading the available qualities")
            if (waitText != null && list.isNotEmpty() && list.first().problem != null) choicesScroll.visibility = View.GONE
            save.isEnabled = false
            return
        }
        if (built.map { it.label to it.detailText } != choiceList.map { it.label to it.detailText }) {
            val keep = choiceList.getOrNull(picked)?.label?.takeUnless { it.endsWith("photos") }
            choiceList = built
            val video = built.filter { !it.sound && !it.photo }
            picked = built.indexOfFirst { it.label == keep }.takeIf { it >= 0 }
                ?: if (video.isEmpty() && photos.isNotEmpty()) built.indexOfFirst { it.photo } // a photo post: its music isn't the point
                else (Prefs.pick(video.map { it.height }) ?: 0).coerceAtMost(built.lastIndex)
            drawChoices()
        }
        status.visibility = View.GONE
        save.isEnabled = choiceList.isNotEmpty()
    }

    private fun buildChoices(c: Candidate, all: List<Candidate>): List<Choice> {
        val out = ArrayList<Choice>()
        when (c.kind) {
            Kind.HLS -> {
                val pl = c.master
                if (pl == null) {
                    val (size, est) = c.streamSize ?: (null to false)
                    out += Choice("Original", 0, false, size = size, estimate = est, lengthSec = c.durationSec) { d -> enqueueHls(c, null, null, false, d) }
                    out += Choice("Sound only", 0, true, lengthSec = c.durationSec) { d -> enqueueHls(c, null, null, true, d) }
                } else {
                    // Some sites give each quality its own playlist: offer the qualities of all of them.
                    val group = listOf(c) + all.filter {
                        it !== c && it.kind == Kind.HLS && it.master != null &&
                            MediaUtil.sameVideoStreams(c.url, c.durationSec, it.url, it.durationSec)
                    }
                    val vs = group.flatMap { g -> g.master!!.variants.map { v -> Triple(g, g.master!!, v) } }
                        .sortedWith(compareByDescending<Triple<Candidate, Playlist.Master, Variant>> { it.third.pixels }.thenByDescending { it.third.bandwidth })
                    Ui.firstOfEachHeight(vs.map { it.third.height }).forEach { i ->
                        val (g, gpl, v) = vs[i]
                        val length = g.durationSec ?: c.durationSec
                        val size = length?.let { MediaUtil.sizeFromBitrate(v.bandwidth, it) }
                        out += Choice(Ui.quality(v.height), v.height, false, size = size, estimate = true, lengthSec = length) { d -> enqueueHls(g, gpl, v, false, d) }
                    }
                    // The smallest stream carries the same sound.
                    val (sg, spl, sv) = vs.last()
                    out += Choice("Sound only", 0, true, lengthSec = sg.durationSec ?: c.durationSec) { d -> enqueueHls(sg, spl, sv, true, d) }
                }
            }
            Kind.DASH -> {
                val m = c.dash ?: return out
                Ui.firstOfEachHeight(m.videos.map { it.height }).forEach { i ->
                    val v = m.videos[i]
                    out += Choice(Ui.quality(v.height), v.height, false, size = m.sizeOf(v), estimate = true, lengthSec = m.durationSec) { d -> enqueueDash(c, m, v, false, d) }
                }
                if (m.audios.isNotEmpty()) out += Choice("Sound only", 0, true, size = m.sizeOf(null), estimate = true, lengthSec = m.durationSec) { d -> enqueueDash(c, m, null, true, d) }
            }
            Kind.FILE -> {
                val videos = all.filter { it.kind == Kind.FILE && it.tracks?.audioOnly != true }
                Ui.firstOfEachHeight(videos.map { it.tracks?.height ?: 0 }).forEach { i ->
                    val v = videos[i]
                    val h = v.tracks?.height ?: 0
                    // A picture-only file is saved with its sound file, so both count.
                    val partner = if (v.tracks?.videoOnly == true) knownAudioPartner(v, all) else null
                    val size = if (partner == null) v.size else v.size?.let { a -> partner.size?.let { a + it } }
                    out += Choice(Ui.quality(h), h, false, size = size, lengthSec = v.tracks?.durationSec) { d -> downloadFile(v, headersFor(v), false, d) }
                }
                val hasSound = all.any { it.kind == Kind.FILE && it.tracks?.audioOnly == true } || c.tracks?.videoOnly != true
                // Only a separate sound file has a known size; sound cut out of a video file is smaller than the file.
                val soundFile = if (c.tracks?.audioOnly == true) c else if (c.tracks?.videoOnly == true) knownAudioPartner(c, all) else null
                if (hasSound) out += Choice("Sound only", 0, true, size = soundFile?.size, lengthSec = (soundFile ?: c).tracks?.durationSec) { d -> downloadFile(c, headersFor(c), true, d) }
            }
        }
        return out
    }

    /** The sound file that goes with [video], among files already probed (no network: this runs on the main thread). */
    private fun knownAudioPartner(video: Candidate, all: List<Candidate>): Candidate? {
        val service = Uri.parse(video.url).host?.let { MediaUtil.serviceOf(it) }
        return all.firstOrNull {
            it !== video && it.kind == Kind.FILE && it.tracks?.audioOnly == true &&
                Uri.parse(it.url).host?.let { h -> MediaUtil.serviceOf(h) } == service
        }
    }

    /** Asks each photo's server for its size once; the choice shows the total when all have answered. */
    private fun askPhotoSizes() {
        val todo = photos.filter { photoSizeAsked.add(it) }
        if (todo.isEmpty()) return
        io.execute {
            for (url in todo) {
                val h = mapOf("User-Agent" to userAgent, "Referer" to pageUrl) +
                    (CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { mapOf("Cookie" to it) } ?: emptyMap())
                Http(h).size(url)?.let { photoSizes[url] = it }
            }
            main.post { scheduleRefresh() }
        }
    }

    private fun drawChoices() {
        choices.removeAllViews()
        choices.isBaselineAligned = false
        // One option needs no picker: the button says what it saves.
        choicesScroll.visibility = if (choiceList.size > 1) View.VISIBLE else View.GONE
        choiceList.forEachIndexed { i, ch ->
            choices.addView(TextView(this).apply {
                val on = i == picked
                val head = if (on) "✓ ${ch.label}" else ch.label
                val size = ch.detailText
                text = if (size == null) head else android.text.SpannableStringBuilder(head).apply {
                    append("\n")
                    val from = length
                    append(size)
                    setSpan(android.text.style.RelativeSizeSpan(0.8f), from, length, 0)
                }
                isSelected = on
                gravity = Gravity.CENTER
                minHeight = dp(44)
                minWidth = dp(64)
                setPadding(dp(14), if (size == null) 0 else dp(6), dp(14), if (size == null) 0 else dp(6))
                textSize = 15f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(getColorStateList(R.color.chip_text))
                setBackgroundResource(R.drawable.chip)
                stateListAnimator = android.animation.AnimatorInflater.loadStateListAnimator(context, R.animator.press)
                isClickable = true
                isFocusable = true
                contentDescription = ch.label + (size?.let { ", $it" } ?: "") + if (on) ", selected" else ""
                setOnClickListener { picked = i; drawChoices() }
                // Same height for every chip, whether or not it has a size line.
                layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.MATCH_PARENT)
                    .apply { marginEnd = dp(8) }
            })
        }
        val sound = choiceList.getOrNull(picked)?.sound == true
        val label = choiceList.getOrNull(picked)?.label.orEmpty()
        val photo = choiceList.getOrNull(picked)?.photo == true
        val size = choiceList.getOrNull(picked)?.sizeText?.let { " · $it" }.orEmpty()
        save.text = when {
            photo -> if (photos.size == 1) "Save photo" else "Save ${photos.size} photos"
            sound -> "Save sound"
            Regex("""\d+p""").matches(label) -> "Save $label video"
            else -> "Save video"
        } + size
    }

    private fun saveSelected() {
        val ch = choiceList.getOrNull(picked) ?: return
        if (saving) return
        saving = true
        save.isEnabled = false
        setStatus("Starting the download")
        ch.run {
            saving = false
            save.isEnabled = true
            updateAllFoundLabel()
        }
    }

    /* ---------------------------- download -------------------------------- */

    private fun headersFor(c: Candidate): Map<String, String> {
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = userAgent
        h["Referer"] = pageUrl
        h.putAll(c.headers)
        CookieManager.getInstance().getCookie(c.url)?.let { if (it.isNotBlank()) h["Cookie"] = it }
        return h
    }

    private fun titleFor(): String = Prefs.fileName(MediaUtil.cleanTitle(pageTitle, linkCode()), linkCode())

    private fun spec(url: String, headers: Map<String, String>, audioUrl: String? = null, audioOnly: Boolean = false,
                     dashVideo: String? = null, dashAudio: String? = null, subs: List<SubSpec> = emptyList()) =
        JobSpec(url, audioUrl, titleFor(), pageUrl, headers, audioOnly, dashVideo, dashAudio,
            if (Prefs.subtitles) subs else emptyList(), thumb = posterUrl)

    private fun enqueueHls(c: Candidate, pl: Playlist.Master?, v: Variant?, audioOnly: Boolean, done: () -> Unit) {
        val headers = headersFor(c)
        if (pl == null || v == null) { enqueue(spec(c.url, headers, audioOnly = audioOnly)); return }
        val subs = pl.subtitles().map { SubSpec(it.uri!!, it.language ?: it.name, hls = true) }
        val audio = pl.audioFor(v)?.uri
        if (audioOnly) enqueue(spec(v.uri, headers, audioUrl = audio, audioOnly = true))
        else enqueue(spec(v.uri, headers, audioUrl = audio, subs = subs))
    }

    private fun enqueueDash(c: Candidate, m: DashManifest, v: DashRep?, audioOnly: Boolean, done: () -> Unit) {
        val headers = headersFor(c)
        if (audioOnly || v == null) {
            val a = m.audios.firstOrNull() ?: run { setStatus("This stream has no separate sound track."); done(); return }
            enqueue(spec(c.url, headers, audioOnly = true, dashAudio = a.id))
            return
        }
        val subs = m.texts.mapNotNull { t -> t.parts.singleOrNull()?.let { SubSpec(it.url, t.lang, hls = false) } }
        enqueue(spec(c.url, headers, dashVideo = v.id, dashAudio = m.audioFor(v)?.id, subs = subs))
    }

    /** From the "All files found" list: the same paths as before, asking for quality when needed. */
    private fun beginDownload(c: Candidate, btn: Button, sound: Button, audioOnly: Boolean) {
        val headers = headersFor(c)
        btn.isEnabled = false
        sound.isEnabled = false
        val done = { btn.isEnabled = true; sound.isEnabled = true }
        when (c.kind) {
            Kind.FILE -> downloadFile(c, headers, audioOnly, done)
            Kind.HLS -> downloadHls(c, headers, audioOnly, done)
            Kind.DASH -> downloadDash(c, headers, audioOnly, done)
        }
    }

    private fun downloadFile(c: Candidate, headers: Map<String, String>, audioOnly: Boolean, done: () -> Unit) {
        setStatus("Checking the file")
        io.execute {
            val t = probe(c)
            // Instagram-style players keep the picture and the sound in two files: find the sound.
            val audio = if (t?.videoOnly == true) findAudioPartner(c) else null
            main.post {
                when {
                    audioOnly && t?.videoOnly == true && audio == null -> {
                        setStatus("This file has no sound. Let the video play with sound for a few seconds, then try again.")
                        done()
                    }
                    audioOnly && audio != null -> enqueue(spec(audio.url, headers, audioOnly = true))
                    audioOnly -> enqueue(spec(c.url, headers, audioOnly = true))
                    t?.audioOnly == true -> {
                        setStatus("That file is only the sound. Pick one with a picture, or save it as sound.")
                        done()
                    }
                    t?.videoOnly == true && audio == null -> {
                        done()
                        status.visibility = View.GONE
                        AlertDialog.Builder(this)
                            .setTitle("No sound found yet")
                            .setMessage("This file has the picture only. Tap Show page, let the video play with sound for a few seconds, then save again so the sound track can be found.\n\nSave without sound anyway?")
                            .setPositiveButton("Save without sound") { _, _ -> enqueue(spec(c.url, headers)) }
                            .setNegativeButton("Wait", null)
                            .show()
                    }
                    else -> enqueue(spec(c.url, headers, audioUrl = audio?.url))
                }
            }
        }
    }

    private fun downloadHls(c: Candidate, headers: Map<String, String>, audioOnly: Boolean, done: () -> Unit) {
        setStatus("Checking available qualities")
        io.execute {
            val result = runCatching {
                val (text, finalUrl) = Http(headers).text(c.url)
                HlsParser.parse(text, finalUrl)
            }.onFailure { DebugLog.log("HLS playlist failed: ${it.message}") }
            main.post {
                done()
                val pl = result.getOrNull()
                if (pl !is Playlist.Master || pl.variants.isEmpty()) {
                    // Media playlist, or we could not read it here: let the service handle it.
                    enqueue(spec(c.url, headers, audioOnly = audioOnly))
                    return@post
                }
                val variants = pl.variants.sortedWith(compareByDescending<Variant> { it.pixels }.thenByDescending { it.bandwidth })
                val auto = Prefs.pick(variants.map { it.height }, forSound = audioOnly)
                if (auto != null) enqueueHls(c, pl, variants[auto], audioOnly, done)
                else chooseQuality(variants.mapIndexed { i, v -> if (i == 0) "${v.label()}  (best)" else v.label() }) {
                    enqueueHls(c, pl, variants[it], audioOnly, done)
                }
            }
        }
    }

    private fun downloadDash(c: Candidate, headers: Map<String, String>, audioOnly: Boolean, done: () -> Unit) {
        setStatus("Checking available qualities")
        io.execute {
            if (c.dash == null && c.problem == null) classifyDash(c)
            main.post {
                done()
                val m = c.dash
                when {
                    c.problem != null -> setStatus(c.problem!!)
                    m == null -> setStatus("Couldn't read this stream.")
                    audioOnly -> enqueueDash(c, m, null, true, done)
                    else -> {
                        val videos = m.videos
                        val auto = Prefs.pick(videos.map { it.height })
                        if (auto != null) enqueueDash(c, m, videos[auto], false, done)
                        else chooseQuality(videos.mapIndexed { i, v -> if (i == 0) "${v.label()}  (best)" else v.label() }) {
                            enqueueDash(c, m, videos[it], false, done)
                        }
                    }
                }
            }
        }
    }

    private fun findAudioPartner(video: Candidate): Candidate? {
        val others = synchronized(candidates) { candidates.values.filter { it !== video && it.kind == Kind.FILE } }
        val videoService = Uri.parse(video.url).host?.let { MediaUtil.serviceOf(it) }
        return others
            .filter { Uri.parse(it.url).host?.let { h -> MediaUtil.serviceOf(h) } == videoService }
            .firstOrNull { probe(it)?.audioOnly == true }
    }

    private fun chooseQuality(labels: List<String>, onPick: (Int) -> Unit) {
        AlertDialog.Builder(this)
            .setTitle("Choose quality")
            .setItems(labels.toTypedArray()) { _, which -> onPick(which) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun enqueue(spec: JobSpec) {
        val captionReady = caption != null || handoff || !MediaUtil.hasCaptions(Uri.parse(pageUrl).host.orEmpty())
        if (captionReady) { startJob(spec.copy(caption = caption)); return }
        // Not read yet (saved very quickly): read the post's caption now.
        web.evaluateJavascript(CAPTION_JS) { json ->
            val raw = runCatching { org.json.JSONArray("[$json]").optString(0) }.getOrNull()
            // Kept even if .txt saving is off: the saved list can still show it. X keeps the text in the title too.
            caption = MediaUtil.cleanCaption(raw) ?: MediaUtil.captionFromTitle(pageTitle)
            DebugLog.log("Caption: ${caption?.length ?: 0} chars")
            startJob(spec.copy(caption = caption))
        }
    }

    /** Each picture becomes its own saved item, numbered in post order. The caption goes with the first. */
    private fun savePhotos(done: () -> Unit) {
        val list = photos.toList()
        if (list.isEmpty()) { done(); return }
        val base = titleFor()
        withCaption { cap ->
            list.forEachIndexed { i, url ->
                val h = LinkedHashMap<String, String>()
                h["User-Agent"] = userAgent
                h["Referer"] = pageUrl
                CookieManager.getInstance().getCookie(url)?.let { if (it.isNotBlank()) h["Cookie"] = it }
                val name = if (list.size == 1) base else "$base (${i + 1} of ${list.size})"
                DownloadService.enqueue(this, JobSpec(url, null, name, pageUrl, h, caption = if (i == 0) cap else null, thumb = url, photo = true))
            }
            toast(if (list.size == 1) "Saving the photo to Download/VidGrab" else "Saving ${list.size} photos to Download/VidGrab")
            finish()
        }
    }

    /** Runs [then] with the post's caption, reading it first if it hasn't been read yet. */
    private fun withCaption(then: (String?) -> Unit) {
        val ready = caption != null || handoff || !MediaUtil.hasCaptions(Uri.parse(pageUrl).host.orEmpty())
        if (ready) { then(caption); return }
        web.evaluateJavascript(CAPTION_JS) { json ->
            val raw = runCatching { org.json.JSONArray("[$json]").optString(0) }.getOrNull()
            caption = MediaUtil.cleanCaption(raw) ?: MediaUtil.captionFromTitle(pageTitle)
            then(caption)
        }
    }

    private fun startJob(spec: JobSpec) {
        DownloadService.enqueue(this, spec)
        toast(if (spec.audioOnly) "Saving the sound to Download/VidGrab" else "Saving to Download/VidGrab")
        web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
        finish()
    }

    /* ----------------------------- helpers -------------------------------- */

    private fun askPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        if (Build.VERSION.SDK_INT < 29 && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
            needed += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (needed.isNotEmpty()) requestPermissions(needed.toTypedArray(), 1)
    }

    private fun setStatus(s: String) {
        status.text = s
        status.visibility = View.VISIBLE
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        /** A link passed from the app's own paste box. */
        const val EXTRA_URL = "app.vidgrab.URL"
        /** Videos the in-app browser already caught, with the page's title, caption and cover (JSON). */
        const val EXTRA_HANDOFF = "app.vidgrab.HANDOFF"

        /** The post's cover image: the player's poster, else the page's share image. */
        internal val POSTER_JS = """
            (function(){
              function m(s){ try { var e = document.querySelector(s); return e ? (e.getAttribute('content') || '').trim() : ''; } catch(x) { return ''; } }
              try { var v = document.querySelector('video[poster]'); if (v && v.poster) return v.poster; } catch(x) {}
              return m('meta[property="og:image"]') || m('meta[name="twitter:image"]') || m('meta[property="og:image:url"]') || '';
            })();
        """.trimIndent()

        /** Reports media URLs the page's player uses: XHR/fetch, <video> sources, JW Player config. */
        internal val SNIFF_JS = """
            (function(){
              if (window.__vidgrab) return; window.__vidgrab = 1;
              // Ad blocking: hide this site's ad boxes, and switch off WebSockets where the site sends its ads over them.
              try {
                if (window.VidGrab && VidGrab.hideCss) {
                  var css = VidGrab.hideCss(location.hostname);
                  if (css) {
                    var st = document.createElement('style'); st.textContent = css;
                    (document.head || document.documentElement).appendChild(st);
                  }
                }
                if (window.VidGrab && VidGrab.noSockets && VidGrab.noSockets(location.hostname)) {
                  var Off = function(){
                    var me = this; me.readyState = 3;
                    setTimeout(function(){
                      try { if (me.onerror) me.onerror(new Event('error')); if (me.onclose) me.onclose(new Event('close')); } catch(e) {}
                    }, 0);
                  };
                  Off.prototype.send = Off.prototype.close = Off.prototype.addEventListener = Off.prototype.removeEventListener = function(){};
                  Off.CONNECTING = 0; Off.OPEN = 1; Off.CLOSING = 2; Off.CLOSED = 3;
                  window.WebSocket = Off;
                }
              } catch(e) {}
              // Each address is reported once per page, so long thumbnail pages don't flood the app every scan.
              var seen = {}, seenAt = location.href;
              function rep(u){
                try {
                  if (!u) return; u = String(u);
                  if (u.indexOf('blob:') === 0 || u.indexOf('data:') === 0) return;
                  var a = document.createElement('a'); a.href = u; u = a.href;
                  if (seenAt !== location.href) { seen = {}; seenAt = location.href; }
                  if (seen[u]) return; seen[u] = 1;
                  if (/^https?:/i.test(u) && window.VidGrab) VidGrab.found(u, location.href);
                } catch(e) {}
              }
              var media = /(\.m3u8)|(\.mpd(\?|#|$))|(\.(mp4|webm|mkv|mov|m4v)(\?|#|$))/i;
              function check(u){ try { if (u && media.test(String(u))) rep(u); } catch(e) {} }
              try {
                var oo = XMLHttpRequest.prototype.open;
                XMLHttpRequest.prototype.open = function(m, u){ check(u); return oo.apply(this, arguments); };
              } catch(e) {}
              try {
                if (window.fetch) {
                  var of = window.fetch;
                  window.fetch = function(i){ check(typeof i === 'string' ? i : (i && i.url)); return of.apply(this, arguments); };
                }
              } catch(e) {}
              var ticks = 0;
              function scan(full){
                try {
                  var vs = document.querySelectorAll('video, video source');
                  for (var i = 0; i < vs.length; i++) rep(vs[i].currentSrc || vs[i].src);
                } catch(e) {}
                try {
                  if (typeof jwplayer === 'function') {
                    var p = jwplayer(); var it = p && p.getPlaylistItem && p.getPlaylistItem();
                    if (it) { rep(it.file); (it.sources || []).forEach(function(s){ rep(s.file); }); }
                  }
                } catch(e) {}
                // Reading the whole page is slow on long pages: often at first, then every 9 seconds.
                ticks++;
                if (full !== true && ticks > 8 && ticks % 6 !== 0) return;
                try {
                  var html = document.documentElement.innerHTML;
                  var re = /https?:\\?\/\\?\/[^"'\s<>]+?\.(m3u8|mp4)[^"'\s<>]*/gi, m;
                  while ((m = re.exec(html)) !== null) rep(m[0].replace(/\\\//g, '/').replace(/\\u0026/gi, '&').replace(/&amp;/g, '&'));
                } catch(e) {}
                // Players that list every quality in a flashvars object (Pornhub) only load one of them.
                try {
                  for (var k in window) {
                    if (k.indexOf('flashvars') !== 0) continue;
                    var md = window[k] && window[k].mediaDefinitions;
                    if (md && md.forEach) md.forEach(function(d){ if (d && d.videoUrl && /m3u8/i.test(d.videoUrl)) rep(d.videoUrl); });
                  }
                } catch(e) {}
              }
              setInterval(scan, 1500);
              document.addEventListener('DOMContentLoaded', function(){ scan(true); });
              window.addEventListener('load', function(){ scan(true); });
              // Android's WebView keeps only so many video players alive for the whole app, and a thumbnail
              // page can make one per hover preview. Free them as soon as they're gone, or previews and
              // players on later pages silently stop working.
              function release(v){
                try {
                  if (v.isConnected) return;
                  v.pause(); v.removeAttribute('src');
                  var ss = v.querySelectorAll('source'); for (var i = 0; i < ss.length; i++) ss[i].removeAttribute('src');
                  v.load();
                } catch(e) {}
              }
              function later(v){ setTimeout(function(){ release(v); }, 3000); } // a video that is only being moved comes back first
              try {
                new MutationObserver(function(ms){
                  for (var i = 0; i < ms.length; i++) {
                    var rn = ms[i].removedNodes;
                    for (var j = 0; j < rn.length; j++) {
                      var n = rn[j];
                      if (n.nodeType !== 1) continue;
                      if (n.tagName === 'VIDEO') later(n);
                      else if (n.getElementsByTagName) { var vs = n.getElementsByTagName('video'); for (var k = 0; k < vs.length; k++) later(vs[k]); }
                    }
                  }
                }).observe(document, { childList: true, subtree: true });
              } catch(e) {}
              window.addEventListener('pagehide', function(ev){
                if (ev.persisted) return; // kept for Back: leave it as it is
                try {
                  var vs = document.getElementsByTagName('video');
                  for (var i = vs.length - 1; i >= 0; i--) { var v = vs[i]; v.pause(); v.removeAttribute('src'); v.load(); }
                } catch(e) {}
              });
              // Video errors go to Settings > Debug info, so a site that won't play can be diagnosed.
              var logged = 0;
              document.addEventListener('error', function(ev){
                try {
                  var t = ev.target;
                  if (!t || (t.tagName !== 'VIDEO' && t.tagName !== 'SOURCE') || logged > 20 || !window.VidGrab || !VidGrab.log) return;
                  var v = t.tagName === 'SOURCE' ? t.parentNode : t;
                  var er = v && v.error;
                  logged++;
                  var src = String(t.currentSrc || t.src || '');
                  VidGrab.log('video error ' + (er ? er.code + ' ' + (er.message || '') : '') + ' ' + src.split('?')[0].slice(0, 120));
                  if (VidGrab.check && src) VidGrab.check(src);
                } catch(e) {}
              }, true);
              // The first two videos that do play, to compare with the ones that fail.
              var played = 0;
              document.addEventListener('playing', function(ev){
                try {
                  var t = ev.target;
                  if (!t || t.tagName !== 'VIDEO' || played >= 2 || !window.VidGrab || !VidGrab.playing) return;
                  var src = String(t.currentSrc || t.src || '');
                  if (!/^https?:/.test(src)) return;
                  played++;
                  VidGrab.playing(src);
                } catch(e) {}
              }, true);
              // Also nudge players inside iframes, where the page-level script can't reach.
              window.addEventListener('load', function(){
                if (window.top === window) return;
                function play(){ try { var v = document.querySelector('video'); if (v) { v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function(){}); } } catch(e) {} }
                setTimeout(play, 1500); setTimeout(play, 4000);
              });
            })();
        """.trimIndent()

        /** The post's caption: TikTok/Instagram page elements first, then the usual meta tags. */
        internal val CAPTION_JS = """
            (function(){
              function t(s){ try { var e = document.querySelector(s); return e ? (e.innerText || '').trim() : ''; } catch(x) { return ''; } }
              function m(s){ try { var e = document.querySelector(s); return e ? (e.getAttribute('content') || '').trim() : ''; } catch(x) { return ''; } }
              try {
                var sp = document.querySelector('shreddit-post');
                if (sp) { var pt = sp.getAttribute('post-title') || ''; var body = t('shreddit-post [slot="text-body"]'); if (pt || body) return (pt + (body ? '\n\n' + body : '')).trim(); }
              } catch(x) {}
              // TikTok: the full caption from the page's embedded data (the text on screen is cut short).
              var id = (location.pathname.match(/\/video\/(\d+)/) || [])[1];
              try {
                var u = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
                if (u) {
                  var it = JSON.parse(u.textContent).__DEFAULT_SCOPE__['webapp.video-detail'].itemInfo.itemStruct;
                  if (it && it.desc && (!id || it.id == id)) return it.desc;
                }
              } catch(x) {}
              try {
                var g = document.getElementById('SIGI_STATE');
                if (g && id) { var im = JSON.parse(g.textContent).ItemModule || {}; if (im[id] && im[id].desc) return im[id].desc; }
              } catch(x) {}
              return t('[data-e2e="browse-video-desc"]') || t('[data-e2e="video-desc"]') || t('article [data-testid="tweetText"]') ||
                     m('meta[property="og:description"]') || m('meta[name="twitter:description"]') || m('meta[name="description"]') || '';
            })();
        """.trimIndent()

        /**
         * The pictures of a photo post, full size, as a JSON array. TikTok from its page data; Instagram,
         * Threads, X and Reddit from the post's images (large ones only, so avatars and icons are skipped).
         */
        internal val PHOTOS_JS = """
            (function(){
              var out = [], seen = {};
              function add(u){ if (u && /^https?:/.test(u) && !seen[u]) { seen[u] = 1; out.push(u); } }
              function big(img){ return (img.naturalWidth || img.width || 0) >= 300; }
              function best(img){
                var ss = img.getAttribute('srcset'), b = null, w = 0;
                if (ss) ss.split(',').forEach(function(p){ var a = p.trim().split(/\s+/); var n = parseInt(a[1]) || 0; if (a[0] && n >= w) { w = n; b = a[0]; } });
                return b || img.currentSrc || img.src;
              }
              var host = location.hostname;
              try {
                if (/tiktok\.com$/.test(host)) {
                  var id = (location.pathname.match(/\/(?:photo|video)\/(\d+)/) || [])[1];
                  var u = document.getElementById('__UNIVERSAL_DATA_FOR_REHYDRATION__');
                  if (u) {
                    var it = JSON.parse(u.textContent).__DEFAULT_SCOPE__['webapp.video-detail'].itemInfo.itemStruct;
                    if (it && it.imagePost && (!id || it.id == id)) it.imagePost.images.forEach(function(im){
                      var l = im.imageURL && im.imageURL.urlList; if (l && l.length) add(l[0]);
                    });
                  }
                } else if (/instagram\.com$/.test(host)) {
                  var art = document.querySelector('article') || document.querySelector('main');
                  if (art) art.querySelectorAll('img').forEach(function(img){
                    if ((img.alt || '').toLowerCase().indexOf('profile picture') >= 0 || !big(img)) return;
                    add(best(img));
                  });
                } else if (/threads\.(com|net)$/.test(host)) {
                  document.querySelectorAll('img').forEach(function(img){
                    if ((img.alt || '').toLowerCase().indexOf('profile picture') >= 0 || !big(img)) return;
                    if (/cdninstagram|fbcdn/.test(img.src)) add(best(img));
                  });
                } else if (/(^|\.)(x|twitter)\.com$/.test(host)) {
                  var tw = document.querySelector('article');
                  if (tw) tw.querySelectorAll('img[src*="pbs.twimg.com/media"]').forEach(function(img){
                    add(img.src.replace(/([?&]name=)\w+/, '${'$'}1orig'));
                  });
                } else if (/reddit\.com$/.test(host)) {
                  var post = document.querySelector('shreddit-post') || document;
                  post.querySelectorAll('img').forEach(function(img){
                    var s = best(img);
                    if (!big(img) || !/i\.redd\.it|preview\.redd\.it/.test(s)) return;
                    var m = s.match(/preview\.redd\.it\/([a-z0-9]+\.(?:jpg|jpeg|png|webp|gif))/i);
                    add(m ? 'https://i.redd.it/' + m[1] : s);
                  });
                }
              } catch (e) {}
              return JSON.stringify(out);
            })();
        """.trimIndent()

        /** Taps a carousel's Next button, if it has one, so the next picture loads. Returns whether it moved. */
        private val NEXT_PHOTO_JS = """
            (function(){
              var b = document.querySelector('article button[aria-label="Next"]') || document.querySelector('button[aria-label="Next"]');
              if (b && !b.disabled) { b.click(); return true; }
              return false;
            })();
        """.trimIndent()

        /** Tries to start playback so the player requests the stream. */
        private val PLAY_JS = """
            (function(){
              try { document.querySelectorAll('video').forEach(function(v){ v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function(){}); }); } catch(e) {}
              try { if (typeof jwplayer === 'function') { jwplayer().setMute(true); jwplayer().play(); } } catch(e) {}
              ['.jw-display-icon-display', '.jw-icon-display', '.vjs-big-play-button', '.plyr__control--overlaid',
               '.play-button', '.btn-play', '#play', '.fp-play', 'button[aria-label="Play"]',
               '.mgp_bigPlay', '.mgp_playIcon'].forEach(function(s){
                try { var e = document.querySelector(s); if (e) e.click(); } catch(err) {}
              });
            })();
        """.trimIndent()
    }
}
