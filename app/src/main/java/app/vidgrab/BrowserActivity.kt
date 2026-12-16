package app.vidgrab

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * A plain browser with ad blocking. While you browse it notes the video addresses each page plays,
 * and Save hands them to the same panel a shared link opens.
 */
class BrowserActivity : Activity() {

    private lateinit var address: EditText
    private lateinit var reload: Button
    private lateinit var line: ProgressBar
    private lateinit var web: WebView
    private lateinit var start: View
    private lateinit var saveBar: View
    private lateinit var save: Button
    private lateinit var fullscreen: FrameLayout

    private val main = Handler(Looper.getMainLooper())
    /** Video addresses seen on the current page, newest last, with the headers the player sent. */
    private val found = LinkedHashMap<String, Map<String, String>>()
    private var pageUrl = ""
    private var loading = false
    private var docStartScript = false
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        setContentView(R.layout.activity_browser)
        address = findViewById(R.id.address)
        reload = findViewById(R.id.reload)
        line = findViewById(R.id.line)
        web = findViewById(R.id.web)
        start = findViewById(R.id.start)
        saveBar = findViewById(R.id.save_bar)
        save = findViewById(R.id.save)
        fullscreen = findViewById(R.id.fullscreen)

        address.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { go(address.text.toString()); true } else false }
        address.setOnFocusChangeListener { _, has -> if (!has) showAddress() else if (pageUrl.isNotEmpty()) address.setText(pageUrl) }
        reload.setOnClickListener { if (loading) web.stopLoading() else web.reload() }
        save.setOnClickListener { handOff() }
        addShortcuts()
        setupWebView()

        val first = intent.getStringExtra(EXTRA_URL)
        if (first != null) go(first) else address.requestFocus()
    }

    override fun onPause() { web.onPause(); super.onPause() }
    override fun onResume() { super.onResume(); web.onResume() }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Back moves through the pages first, like any browser.")
    override fun onBackPressed() {
        when {
            customView != null -> exitFullscreen()
            web.visibility == View.VISIBLE && web.canGoBack() -> web.goBack()
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    /* ----------------------------- address -------------------------------- */

    private fun addShortcuts() {
        val list = findViewById<LinearLayout>(R.id.shortcuts)
        SHORTCUTS.chunked(2).forEach { pair ->
            val row = LinearLayout(this)
            pair.forEach { (name, url) ->
                row.addView(Button(this, null, 0, R.style.Btn_Plain).apply {
                    text = name
                    contentDescription = "Open $name"
                    setOnClickListener { go(url) }
                    layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply { setMargins(0, dp(4), dp(8), dp(4)) }
                })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            list.addView(row)
        }
    }

    /** A web address opens as is; anything else is searched for. */
    private fun go(input: String) {
        val url = addressFor(input) ?: return
        start.visibility = View.GONE
        web.visibility = View.VISIBLE
        reload.visibility = View.VISIBLE
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        address.clearFocus()
        web.loadUrl(url)
    }

    /** Shows just the site while browsing; the full address while editing. */
    private fun showAddress() {
        if (pageUrl.isEmpty()) return
        val host = Uri.parse(pageUrl).host?.removePrefix("www.") ?: pageUrl
        address.setText(host)
        address.contentDescription = "Address: $pageUrl"
    }

    /* ---------------------------- web view -------------------------------- */

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val s = web.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.loadWithOverviewMode = true
        s.useWideViewPort = true
        s.builtInZoomControls = true
        s.displayZoomControls = false
        // Links that ask for a new window open here instead: no pop-up windows.
        s.setSupportMultipleWindows(false)
        s.javaScriptCanOpenWindowsAutomatically = false
        // Same identity as the share panel, so sites see one browser and logins carry over.
        s.userAgentString = s.userAgentString.replace("; wv", "").replace(Regex("""Version/\S+ """), "")
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(Bridge(), "VidGrab")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, FindActivity.SNIFF_JS, setOf("*"))
            docStartScript = true
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme != "http" && url.scheme != "https") return true // intent://, market:// ad links
                if (Prefs.blockAds && AdBlock.isAd(url.host)) {
                    DebugLog.log("Browser blocked a jump to ${url.host}")
                    return true
                }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                if (Prefs.blockAds && AdBlock.isAd(request.url.host)) return AdBlock.empty()
                val url = request.url.toString()
                if (MediaUtil.looksLikeMediaRequest(url, request.requestHeaders)) onMedia(url, request.requestHeaders)
                return null
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                setLoading(true)
            }

            override fun onPageFinished(view: WebView, url: String) {
                setLoading(false)
                if (!docStartScript) view.evaluateJavascript(FindActivity.SNIFF_JS, null)
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // A new address (also in apps like TikTok that change it without reloading): a new page's videos.
                if (url != pageUrl) {
                    pageUrl = url
                    synchronized(found) { found.clear() }
                    updateSaveBar()
                }
                if (!address.hasFocus()) showAddress()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                line.setProgress(newProgress, true)
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView?.let { callback.onCustomViewHidden(); return }
                customView = view
                customCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                fullscreen.visibility = View.VISIBLE
                setSystemBars(false)
            }

            override fun onHideCustomView() = exitFullscreen()
        }
        // A link straight to a video file: offer it in the panel. Other files go to an app that opens them.
        web.setDownloadListener { url, _, _, mime, _ ->
            if (mime.startsWith("video/") || mime.startsWith("audio/") || MediaUtil.looksLikeMedia(url)) {
                onMedia(url, mapOf("Referer" to pageUrl))
                handOff(onlyUrl = MediaUtil.wholeFileUrl(url))
            } else {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { toast("No app on this phone opens this kind of file") }
            }
        }
    }

    private inner class Bridge {
        @JavascriptInterface
        fun found(url: String?, frameUrl: String?) {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return
            if (MediaUtil.isSegment(url)) return
            onMedia(url, frameUrl?.takeIf { it.startsWith("http") }?.let { mapOf("Referer" to it) } ?: emptyMap())
        }
    }

    private fun onMedia(raw: String, headers: Map<String, String>?) {
        val host = Uri.parse(pageUrl).host?.lowercase() ?: return
        if (MediaUtil.isYouTube(host)) return // not supported: see the share panel's message
        val url = MediaUtil.wholeFileUrl(raw)
        val keep = HashMap<String, String>()
        headers?.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("Origin", true) || k.equals("User-Agent", true)) keep[k] = v
        }
        val added = synchronized(found) { if (found.containsKey(url)) false else { found[url] = keep; true } }
        if (added) main.post { updateSaveBar() }
    }

    private fun updateSaveBar() {
        val any = synchronized(found) { found.isNotEmpty() }
        saveBar.visibility = if (any && customView == null) View.VISIBLE else View.GONE
    }

    private fun setLoading(on: Boolean) {
        loading = on
        reload.text = if (on) "Stop" else "Reload"
        line.visibility = if (on) View.VISIBLE else View.INVISIBLE
    }

    /* ------------------------------ save ---------------------------------- */

    /**
     * Opens the quality panel with what this page played. When one video on screen is playing from a plain
     * address, only that one is passed, so a feed's other videos don't get mixed in.
     */
    private fun handOff(onlyUrl: String? = null) {
        val page = pageUrl
        val title = web.title.orEmpty()
        web.evaluateJavascript(ON_SCREEN_JS) { srcJson ->
            val src = onlyUrl ?: runCatching { JSONArray("[$srcJson]").optString(0) }.getOrNull()
                ?.takeIf { it.startsWith("http") }?.let { MediaUtil.wholeFileUrl(it) }
            web.evaluateJavascript(FindActivity.CAPTION_JS) { capJson ->
                val caption = runCatching { JSONArray("[$capJson]").optString(0) }.getOrNull().orEmpty()
                web.evaluateJavascript(FindActivity.POSTER_JS) { posterJson ->
                    val poster = runCatching { JSONArray("[$posterJson]").optString(0) }.getOrNull().orEmpty()
                    val all = synchronized(found) { found.toList() }
                    val pick = when {
                        src == null -> all
                        else -> all.filter { it.first == src }.ifEmpty { listOf(src to mapOf("Referer" to page)) }
                    }
                    val items = JSONArray()
                    pick.forEach { (u, h) -> items.put(JSONObject().put("url", u).put("headers", JSONObject(h as Map<*, *>))) }
                    val json = JSONObject().put("page", page).put("title", title).put("caption", caption)
                        .put("poster", poster).put("items", items)
                    web.evaluateJavascript("document.querySelectorAll('video').forEach(function(v){v.pause()})", null)
                    startActivity(Intent(this, FindActivity::class.java).putExtra(FindActivity.EXTRA_HANDOFF, json.toString()))
                }
            }
        }
    }

    /* ---------------------------- fullscreen ------------------------------- */

    private fun exitFullscreen() {
        val v = customView ?: return
        fullscreen.removeView(v)
        fullscreen.visibility = View.GONE
        customView = null
        customCallback?.onCustomViewHidden()
        customCallback = null
        setSystemBars(true)
        updateSaveBar()
    }

    private fun setSystemBars(show: Boolean) {
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            val c = window.insetsController ?: return
            if (show) c.show(WindowInsets.Type.systemBars())
            else {
                c.hide(WindowInsets.Type.systemBars())
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = if (show) 0 else
                (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_URL = "app.vidgrab.BROWSE_URL"
        private const val SEARCH = "https://duckduckgo.com/?q="

        /** What the address box opens: a web address as typed (https added), anything else as a search. */
        fun addressFor(input: String): String? {
            val text = input.trim()
            if (text.isEmpty()) return null
            return when {
                text.startsWith("http://", true) || text.startsWith("https://", true) -> text
                !text.contains(' ') && Regex("""^[\w.-]+\.[a-z]{2,}(:\d+)?(/.*)?$""", RegexOption.IGNORE_CASE).matches(text) -> "https://$text"
                else -> SEARCH + URLEncoder.encode(text, "UTF-8")
            }
        }

        /** Sites VidGrab handles, as plain starting points. */
        private val SHORTCUTS = listOf(
            "TikTok" to "https://www.tiktok.com",
            "Instagram" to "https://www.instagram.com",
            "X" to "https://x.com",
            "Reddit" to "https://www.reddit.com",
            "Facebook" to "https://m.facebook.com",
            "Threads" to "https://www.threads.com",
        )

        /** The address of the video taking up the most of the screen (playing ones count double). */
        private val ON_SCREEN_JS = """
            (function(){
              try {
                var vs = document.querySelectorAll('video'), best = null, area = 0;
                for (var i = 0; i < vs.length; i++) {
                  var r = vs[i].getBoundingClientRect();
                  var w = Math.max(0, Math.min(r.right, innerWidth) - Math.max(r.left, 0));
                  var h = Math.max(0, Math.min(r.bottom, innerHeight) - Math.max(r.top, 0));
                  var a = w * h * (vs[i].paused ? 1 : 2);
                  if (a > area) { area = a; best = vs[i]; }
                }
                return best ? (best.currentSrc || best.src || '') : '';
              } catch (e) { return ''; }
            })();
        """.trimIndent()
    }
}
