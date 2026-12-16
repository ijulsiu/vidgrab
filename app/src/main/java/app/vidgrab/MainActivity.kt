package app.vidgrab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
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
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import java.util.concurrent.Executors

class MainActivity : Activity() {

    private lateinit var urlInput: EditText
    private lateinit var status: TextView
    private lateinit var downloadStatus: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var foundList: LinearLayout
    private lateinit var foundHeader: TextView
    private lateinit var web: WebView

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
    }

    /** Quality playlists listed by a main playlist we already show: hidden as duplicates. */
    private val coveredStreams: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())

    private val candidates = LinkedHashMap<String, Candidate>()
    private var pageUrl: String = ""
    private var pageTitle: String = ""
    /** Services the page may navigate within (the link's own, plus mirrors it redirected to). */
    private val sites = HashSet<String>()
    private var bigPlayer = false
    private var docStartScript = false
    private var userAgent = ""
    private val storeListener: () -> Unit = { showDownloadStatus(DownloadStore.latestStatus) }

    private val noVideoTimeout = Runnable {
        if (candidates.isEmpty()) {
            spinner.visibility = View.GONE
            setStatus("No video detected yet. Tap ▶ play in the player below (close any ad first) — the download button appears as soon as the video starts.")
            DebugLog.log("No video detected after 20 s")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        setContentView(R.layout.activity_main)
        urlInput = findViewById(R.id.url)
        status = findViewById(R.id.status)
        downloadStatus = findViewById(R.id.download_status)
        spinner = findViewById(R.id.spinner)
        foundList = findViewById(R.id.found_list)
        foundHeader = findViewById(R.id.found_header)
        web = findViewById(R.id.web)

        findViewById<Button>(R.id.paste).setOnClickListener { pasteFromClipboard() }
        findViewById<Button>(R.id.find).setOnClickListener { startSearch() }
        findViewById<Button>(R.id.toggle_player).setOnClickListener { togglePlayer(it as Button) }
        findViewById<Button>(R.id.open_downloads).setOnClickListener { startActivity(Intent(this, DownloadsActivity::class.java)) }
        findViewById<Button>(R.id.open_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        findViewById<Button>(R.id.debug_info).setOnClickListener { showDebugInfo() }
        downloadStatus.setOnClickListener { startActivity(Intent(this, DownloadsActivity::class.java)) }
        urlInput.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_GO) { startSearch(); true } else false
        }

        setupWebView()
        askPermissions()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        DownloadStore.addListener(storeListener)
        showDownloadStatus(DownloadStore.latestStatus)
    }

    override fun onPause() {
        DownloadStore.removeListener(storeListener)
        super.onPause()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        web.destroy()
        io.shutdownNow()
        super.onDestroy()
    }

    private fun showDownloadStatus(s: String) {
        downloadStatus.text = if (s.isEmpty()) "" else "$s\nTap to see all downloads"
        downloadStatus.visibility = if (s.isEmpty()) View.GONE else View.VISIBLE
    }

    /* ----------------------------- input ---------------------------------- */

    private fun handleIntent(intent: Intent?) {
        val text = when (intent?.action) {
            Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)
            Intent.ACTION_VIEW -> intent.dataString
            else -> null
        } ?: return
        val link = extractUrl(text) ?: return
        urlInput.setText(link)
        startSearch()
    }

    private fun pasteFromClipboard() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val link = text?.let { extractUrl(it) }
        if (link == null) {
            toast("No link in the clipboard")
        } else {
            urlInput.setText(link)
            startSearch()
        }
    }

    private fun extractUrl(text: String): String? {
        Regex("""https?://\S+""").find(text)?.let { return it.value.trimEnd('.', ',', ')', '"', '\'') }
        // Accept "vidara.so/v/abc" typed without the scheme.
        Regex("""(?:www\.)?vidara\.[a-z]+/\S+""", RegexOption.IGNORE_CASE).find(text)?.let { return "https://" + it.value }
        return null
    }

    private fun startSearch() {
        val link = extractUrl(urlInput.text.toString().trim())
        if (link == null) {
            toast("Paste a video link first")
            return
        }
        hideKeyboard()
        val host = Uri.parse(link).host?.lowercase()
        if (host == null) {
            toast("That doesn't look like a valid link")
            return
        }
        synchronized(candidates) { candidates.clear() }
        foundList.removeAllViews()
        foundHeader.visibility = View.GONE
        pageUrl = link
        pageTitle = ""
        DebugLog.log("Open ${DebugLog.clean(link)}")
        if (MediaUtil.isYouTube(host)) {
            web.stopLoading()
            spinner.visibility = View.GONE
            setStatus("YouTube isn't supported. YouTube protects its video streams, and downloading them is against its terms. To watch offline, use the Download button in the YouTube app (YouTube Premium), or YouTube Studio for your own videos.")
            return
        }
        synchronized(sites) { sites.clear(); sites += MediaUtil.serviceOf(host) }
        spinner.visibility = View.VISIBLE
        setStatus("Opening the video page…")
        web.stopLoading()
        web.loadUrl(link)
        main.removeCallbacks(noVideoTimeout)
        main.postDelayed(noVideoTimeout, 20_000)
    }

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
                val url = request.url.toString()
                if (MediaUtil.looksLikeMediaRequest(url, request.requestHeaders)) onMediaFound(url, request.requestHeaders)
                return null // never change what the page loads
            }

            override fun onPageFinished(view: WebView, url: String) {
                if (!docStartScript) view.evaluateJavascript(SNIFF_JS, null)
                view.evaluateJavascript(PLAY_JS, null)
                main.postDelayed({ web.evaluateJavascript(PLAY_JS, null) }, 2500)
                if (candidates.isEmpty()) setStatus("Page loaded, looking for the video…")
                view.title?.let { if (it.isNotBlank() && !it.startsWith("http")) pageTitle = it }
                DebugLog.log("Page loaded: ${DebugLog.clean(url)}")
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
        DebugLog.log("Found $kind ${DebugLog.clean(url)}" + if (replaced.isNotEmpty()) " (replaces ${replaced.size} in the same folder)" else "")
        main.post {
            replaced.forEach { r -> r.row?.let { foundList.removeView(it) } }
            addCandidateRow(c)
        }
        if (kind == Kind.FILE) io.execute { probe(c); main.post { updateLabel(c) } }
        if (kind == Kind.HLS) io.execute { classifyStream(c) }
    }

    /** Reads an HLS playlist: labels it, and hides the per-quality playlists a main playlist lists. */
    private fun classifyStream(c: Candidate) {
        val pl = runCatching { Http(headersFor(c)).text(c.url).let { (t, u) -> HlsParser.parse(t, u) } }
            .onFailure { DebugLog.log("Playlist check failed ${DebugLog.clean(c.url)}: ${it.message}") }.getOrNull() ?: return
        when (pl) {
            is Playlist.Master -> {
                val best = pl.best()
                c.streamInfo = if (best != null && best.height > 0) "up to ${best.height}p, ${pl.variants.size} qualities" else "${pl.variants.size} qualities"
                val covered = (pl.variants.map { it.uri } + pl.renditions.mapNotNull { it.uri }).map { MediaUtil.stripQuery(it) }
                coveredStreams += covered
                val dupes = synchronized(candidates) {
                    candidates.values.filter { it !== c && it.kind == Kind.HLS && MediaUtil.stripQuery(it.url) in covered }
                        .onEach { candidates.remove(it.url) }
                }
                main.post {
                    dupes.forEach { d -> d.row?.let { foundList.removeView(it) } }
                    updateLabel(c)
                }
            }
            is Playlist.Media -> {
                if (MediaUtil.stripQuery(c.url) in coveredStreams) {
                    synchronized(candidates) { candidates.remove(c.url) }
                    main.post { c.row?.let { foundList.removeView(it) } }
                } else {
                    c.streamInfo = "single quality"
                    main.post { updateLabel(c) }
                }
            }
        }
    }

    /** Reads the start of a file to learn its resolution and whether it holds video, sound, or both. */
    private fun probe(c: Candidate): Mp4Probe.Tracks? {
        c.tracks?.let { return it }
        val t = runCatching { Mp4Probe.tracks(Http(headersFor(c)).head(c.url, 128 * 1024)) }
            .onFailure { DebugLog.log("Probe failed ${DebugLog.clean(c.url)}: ${it.message}") }.getOrNull()
        c.tracks = t
        return t
    }

    private fun describe(c: Candidate): String {
        if (c.kind == Kind.HLS) return c.streamInfo?.let { "Stream · $it" } ?: "Stream (HLS)"
        if (c.kind == Kind.DASH) return "Stream (DASH)"
        val t = c.tracks
        return when {
            t == null || !t.known -> "Video file"
            t.audioOnly -> "Sound only"
            else -> {
                val q = if (t.height > 0) "${t.height}p · " else ""
                q + if (t.videoOnly) "video only (sound gets added)" else "video with sound"
            }
        }
    }

    private fun updateLabel(c: Candidate) {
        val uri = Uri.parse(c.url)
        c.label?.text = "${describe(c)}\n${uri.host}${(uri.path ?: "").takeLast(32)}"
        sortRows()
    }

    /** Streams first, then files from highest to lowest resolution; sound-only files last. */
    private fun sortRows() {
        val list = synchronized(candidates) { candidates.values.toList() }.filter { it.row != null }
        val sorted = list.sortedWith(
            compareBy<Candidate> { if (it.isStream) 0 else 1 }
                .thenBy { if (it.tracks?.audioOnly == true) 1 else 0 }
                .thenByDescending { it.tracks?.height ?: 0 }
                .thenByDescending { if (it.tracks?.audio == true) 1 else 0 },
        )
        if (sorted.map { it.row } == (0 until foundList.childCount).map { foundList.getChildAt(it) }) return
        foundList.removeAllViews()
        sorted.forEach { foundList.addView(it.row) }
    }

    private fun addCandidateRow(c: Candidate) {
        main.removeCallbacks(noVideoTimeout)
        spinner.visibility = View.GONE
        foundHeader.visibility = View.VISIBLE
        setStatus("Video found! Tap Download (or ♪ for just the sound). The best quality is listed first.")

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(6))
        }
        val label = TextView(this).apply {
            textSize = 13f
            setTypeface(typeface, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val sound = Button(this).apply {
            text = "♪"
            contentDescription = "Download only the sound"
            minWidth = 0
            minimumWidth = dp(48)
        }
        val btn = Button(this).apply { text = "Download" }
        sound.setOnClickListener { beginDownload(c, btn, sound, audioOnly = true) }
        btn.setOnClickListener { beginDownload(c, btn, sound, audioOnly = false) }
        row.addView(label)
        row.addView(sound)
        row.addView(btn)
        c.label = label
        c.row = row
        updateLabel(c) // also places the row in sorted order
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

    private fun titleFor(): String {
        val code = Uri.parse(pageUrl).pathSegments.lastOrNull { it.isNotBlank() } ?: "video"
        return Prefs.fileName(MediaUtil.cleanTitle(pageTitle, code), code)
    }

    private fun spec(url: String, headers: Map<String, String>, audioUrl: String? = null, audioOnly: Boolean = false,
                     dashVideo: String? = null, dashAudio: String? = null, subs: List<SubSpec> = emptyList()) =
        JobSpec(url, audioUrl, titleFor(), pageUrl, headers, audioOnly, dashVideo, dashAudio, if (Prefs.subtitles) subs else emptyList())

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
        setStatus("Checking the file…")
        io.execute {
            val t = probe(c)
            // Instagram-style players keep the picture and the sound in two files: find the sound.
            val audio = if (t?.videoOnly == true) findAudioPartner(c) else null
            main.post {
                done()
                updateLabel(c)
                when {
                    audioOnly && t?.videoOnly == true && audio == null ->
                        setStatus("This file has no sound. Let the video play with sound for a few seconds, then try again.")
                    audioOnly && audio != null -> enqueue(spec(audio.url, headers, audioOnly = true))
                    audioOnly -> enqueue(spec(c.url, headers, audioOnly = true))
                    t?.audioOnly == true -> {
                        setStatus("That item is only the sound. Pick one marked “video”, or tap ♪ to save the sound.")
                        toast("That's only the sound track")
                    }
                    t?.videoOnly == true && audio == null -> {
                        AlertDialog.Builder(this)
                            .setTitle("No sound found yet")
                            .setMessage("This file has the picture only. Let the video play with sound for a few seconds in the player, then tap Download again so the sound track can be found.\n\nDownload without sound anyway?")
                            .setPositiveButton("Download anyway") { _, _ -> enqueue(spec(c.url, headers)) }
                            .setNegativeButton("Wait", null)
                            .show()
                    }
                    else -> enqueue(spec(c.url, headers, audioUrl = audio?.url))
                }
            }
        }
    }

    private fun downloadHls(c: Candidate, headers: Map<String, String>, audioOnly: Boolean, done: () -> Unit) {
        setStatus("Checking available qualities…")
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
                val subs = pl.subtitles().map { SubSpec(it.uri!!, it.language ?: it.name, hls = true) }
                val variants = pl.variants.sortedWith(compareByDescending<Variant> { it.pixels }.thenByDescending { it.bandwidth })
                fun go(v: Variant) {
                    val audio = pl.audioFor(v)?.uri
                    if (audioOnly && audio != null) enqueue(spec(v.uri, headers, audioUrl = audio, audioOnly = true))
                    else enqueue(spec(v.uri, headers, audioUrl = audio, audioOnly = audioOnly, subs = subs))
                }
                val auto = Prefs.pick(variants.map { it.height }, forSound = audioOnly)
                if (auto != null) go(variants[auto])
                else chooseQuality(variants.mapIndexed { i, v -> if (i == 0) "${v.label()}  (best)" else v.label() }) { go(variants[it]) }
            }
        }
    }

    private fun downloadDash(c: Candidate, headers: Map<String, String>, audioOnly: Boolean, done: () -> Unit) {
        setStatus("Checking available qualities…")
        io.execute {
            val result = runCatching {
                val (xml, finalUrl) = Http(headers).text(c.url)
                DashParser.parse(xml, finalUrl)
            }.onFailure { DebugLog.log("DASH manifest failed: ${it.message}") }
            main.post {
                done()
                val m = result.getOrNull()
                when {
                    m == null -> setStatus("Couldn't read this stream: ${result.exceptionOrNull()?.message}")
                    m.live -> setStatus("This is a live stream, which can't be downloaded.")
                    m.protectedOnly -> setStatus("This video is DRM-protected, so it can't be downloaded.")
                    audioOnly -> {
                        val a = m.audios.firstOrNull()
                        if (a == null) setStatus("This stream has no separate sound track.")
                        else enqueue(spec(c.url, headers, audioOnly = true, dashAudio = a.id))
                    }
                    m.videos.isEmpty() -> setStatus("No video found in this stream.")
                    else -> {
                        val videos = m.videos
                        val subs = m.texts.mapNotNull { t -> t.parts.singleOrNull()?.let { SubSpec(it.url, t.lang, hls = false) } }
                        fun go(v: DashRep) = enqueue(spec(c.url, headers, dashVideo = v.id, dashAudio = m.audioFor(v)?.id, subs = subs))
                        val auto = Prefs.pick(videos.map { it.height })
                        if (auto != null) go(videos[auto])
                        else chooseQuality(videos.mapIndexed { i, v -> if (i == 0) "${v.label()}  (best)" else v.label() }) { go(videos[it]) }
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
        // File hosts have no captions, only their own site blurb in the meta tags: skip them.
        val host = Uri.parse(pageUrl).host?.lowercase().orEmpty()
        if (host.contains("vidara") || MediaUtil.serviceOf(host) == "doodstream") {
            startJob(spec)
            return
        }
        // Read the post's caption from the page first (main frame; most sites put it in meta tags).
        web.evaluateJavascript(CAPTION_JS) { json ->
            val raw = runCatching { org.json.JSONArray("[$json]").optString(0) }.getOrNull()
            // Kept even if .txt saving is off: Downloads can still show it. X keeps the text in the title too.
            val caption = MediaUtil.cleanCaption(raw) ?: MediaUtil.captionFromTitle(pageTitle)
            DebugLog.log("Caption: ${caption?.length ?: 0} chars")
            startJob(spec.copy(caption = caption))
        }
    }

    private fun startJob(spec: JobSpec) {
        DownloadService.enqueue(this, spec)
        val what = if (spec.audioOnly) "Sound download" else "Download"
        setStatus("$what started. You can leave the app — see progress in the notification or under Downloads.")
        toast("$what started")
        web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
    }

    private fun togglePlayer(btn: Button) {
        bigPlayer = !bigPlayer
        val h = if (bigPlayer) (resources.displayMetrics.heightPixels * 0.8).toInt() else dp(260)
        web.layoutParams = web.layoutParams.apply { height = h }
        btn.text = if (bigPlayer) "Smaller player" else "Bigger player (for logging in)"
        if (bigPlayer) web.post { (web.parent.parent as? ScrollView)?.smoothScrollTo(0, web.top) }
    }

    private fun showDebugInfo() {
        val found = synchronized(candidates) { candidates.values.toList() }.map { "${describe(it).substringBefore(" (")} ${DebugLog.clean(it.url)}" }
        val report = DebugLog.report(this, pageUrl, found)
        val copy = {
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("VidGrab debug info", report))
            toast("Copied. Paste it in your message.")
        }
        val text = TextView(this).apply {
            this.text = report
            textSize = 11f
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setPadding(dp(16), dp(8), dp(16), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Debug info")
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton("Copy") { _, _ -> copy() }
            .setNegativeButton("Close", null)
            .show()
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

    private fun setStatus(s: String) { status.text = s }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(urlInput.windowToken, 0)
        urlInput.clearFocus()
    }

    companion object {
        /** Reports media URLs the page's player uses: XHR/fetch, <video> sources, JW Player config. */
        private val SNIFF_JS = """
            (function(){
              if (window.__vidgrab) return; window.__vidgrab = 1;
              function rep(u){
                try {
                  if (!u) return; u = String(u);
                  if (u.indexOf('blob:') === 0 || u.indexOf('data:') === 0) return;
                  var a = document.createElement('a'); a.href = u; u = a.href;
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
              function scan(){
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
                try {
                  var html = document.documentElement.innerHTML;
                  var re = /https?:\\?\/\\?\/[^"'\s<>]+?\.(m3u8|mp4)[^"'\s<>]*/gi, m;
                  while ((m = re.exec(html)) !== null) rep(m[0].replace(/\\\//g, '/').replace(/\\u0026/gi, '&').replace(/&amp;/g, '&'));
                } catch(e) {}
              }
              setInterval(scan, 1500);
              document.addEventListener('DOMContentLoaded', scan);
              // Also nudge players inside iframes, where the page-level script can't reach.
              window.addEventListener('load', function(){
                if (window.top === window) return;
                function play(){ try { var v = document.querySelector('video'); if (v) { v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function(){}); } } catch(e) {} }
                setTimeout(play, 1500); setTimeout(play, 4000);
              });
            })();
        """.trimIndent()

        /** The post's caption: TikTok/Instagram page elements first, then the usual meta tags. */
        private val CAPTION_JS = """
            (function(){
              function t(s){ try { var e = document.querySelector(s); return e ? (e.innerText || '').trim() : ''; } catch(x) { return ''; } }
              function m(s){ try { var e = document.querySelector(s); return e ? (e.getAttribute('content') || '').trim() : ''; } catch(x) { return ''; } }
              try {
                var sp = document.querySelector('shreddit-post');
                if (sp) { var pt = sp.getAttribute('post-title') || ''; var body = t('shreddit-post [slot="text-body"]'); if (pt || body) return (pt + (body ? '\n\n' + body : '')).trim(); }
              } catch(x) {}
              return t('[data-e2e="browse-video-desc"]') || t('[data-e2e="video-desc"]') || t('article [data-testid="tweetText"]') ||
                     m('meta[property="og:description"]') || m('meta[name="twitter:description"]') || m('meta[name="description"]') || '';
            })();
        """.trimIndent()

        /** Tries to start playback so the player requests the stream. */
        private val PLAY_JS = """
            (function(){
              try { document.querySelectorAll('video').forEach(function(v){ v.muted = true; var p = v.play(); if (p && p.catch) p.catch(function(){}); }); } catch(e) {}
              try { if (typeof jwplayer === 'function') { jwplayer().setMute(true); jwplayer().play(); } } catch(e) {}
              ['.jw-display-icon-display', '.jw-icon-display', '.vjs-big-play-button', '.plyr__control--overlaid',
               '.play-button', '.btn-play', '#play', '.fp-play', 'button[aria-label="Play"]'].forEach(function(s){
                try { var e = document.querySelector(s); if (e) e.click(); } catch(err) {}
              });
            })();
        """.trimIndent()
    }
}
