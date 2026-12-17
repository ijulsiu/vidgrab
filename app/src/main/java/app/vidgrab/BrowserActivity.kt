package app.vidgrab

import android.animation.AnimatorInflater
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.text.TextUtils
import android.view.Gravity
import android.view.Menu
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * A plain browser with tabs, history, ad blocking and optional Private DNS. While you browse it notes the
 * video addresses each page plays, and Save hands them to the same panel a shared link opens.
 */
class BrowserActivity : Activity() {

    private lateinit var address: EditText
    private lateinit var tabsButton: View
    private lateinit var tabCount: TextView
    private lateinit var more: Button
    private lateinit var reload: Button
    private lateinit var star: Button
    private lateinit var percent: TextView
    private lateinit var pageError: View
    private lateinit var line: ProgressBar
    private lateinit var container: FrameLayout
    private lateinit var start: View
    private lateinit var recent: LinearLayout
    private lateinit var saveBar: View
    private lateinit var save: Button
    private lateinit var tabsPanel: View
    private lateinit var tabsList: LinearLayout
    private lateinit var fullscreen: FrameLayout

    private val main = Handler(Looper.getMainLooper())

    /** One open tab. Its web view is made the first time the tab shows a page. */
    private inner class Tab(var url: String, var title: String) {
        var web: WebView? = null
        /** Video addresses seen on the current page, newest last, with the headers the player sent. */
        val found = LinkedHashMap<String, Map<String, String>>()
        /** The site of the page loading now, readable off the main thread (ad blocking lets a site's own requests through). */
        @Volatile var pageHost: String? = null
        /** Ads refused on the current page, for Debug info. */
        val blocked = java.util.concurrent.atomic.AtomicInteger()
        var loading = false
        var progress = 0
        var docStartScript = false
        /** Asks sites for their desktop pages. */
        var desktop = false
        /** Why the page failed to load, shown instead of a blank page; null when it loaded. */
        var error: String? = null
        /** Set while the tab's page hasn't been opened yet (restored, or opened behind). */
        var pending: String? = null
        /** The user agent this tab's web view sends, readable off the main thread. */
        @Volatile var agent = ""
        /** Counts page loads, so a late report from an earlier page can be told apart. */
        @Volatile var loadId = 0
        /** Failing videos already checked on this page. */
        val checked: MutableSet<String> = java.util.Collections.synchronizedSet(HashSet())
    }

    private val tabs = ArrayList<Tab>()
    private var current = 0
    private val tab get() = tabs[current]
    private var dnsReady = false
    private var customView: View? = null
    private var customCallback: WebChromeClient.CustomViewCallback? = null
    private lateinit var findBar: View
    private lateinit var findText: EditText
    private lateinit var findCount: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        HistoryStore.init(this)
        Bookmarks.init(this)
        setContentView(R.layout.activity_browser)
        AdBlock.load(this)
        if (Prefs.addressBottom) moveBarToBottom()
        address = findViewById(R.id.address)
        tabsButton = findViewById(R.id.tabs_button)
        tabCount = findViewById(R.id.tab_count)
        more = findViewById(R.id.more)
        reload = findViewById(R.id.reload)
        star = findViewById(R.id.star)
        percent = findViewById(R.id.percent)
        pageError = findViewById(R.id.page_error)
        line = findViewById(R.id.line)
        container = findViewById(R.id.web_container)
        start = findViewById(R.id.start)
        recent = findViewById(R.id.recent)
        saveBar = findViewById(R.id.save_bar)
        save = findViewById(R.id.save)
        tabsPanel = findViewById(R.id.tabs_panel)
        tabsList = findViewById(R.id.tabs_list)
        fullscreen = findViewById(R.id.fullscreen)
        findBar = findViewById(R.id.find_bar)
        findText = findViewById(R.id.find_text)
        findCount = findViewById(R.id.find_count)
        setUpFind()

        address.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { go(address.text.toString()); true } else false }
        address.setOnFocusChangeListener { _, has -> if (!has) showAddress() else if (tab.url.isNotEmpty()) address.setText(tab.url) }
        tabsButton.setOnClickListener { showTabs(true) }
        more.setOnClickListener { showMenu() }
        reload.setOnClickListener { reloadOrStop() }
        star.setOnClickListener { toggleBookmark() }
        findViewById<View>(R.id.home).setOnClickListener { goHome() }
        star.setOnLongClickListener {
            if (Bookmarks.has(tab.url)) HistoryActivity.renameBookmark(this, tab.url) { fillBookmarks() } else toggleBookmark()
            true
        }
        findViewById<Button>(R.id.page_error_retry).setOnClickListener { reloadOrStop() }
        save.setOnClickListener { handOff() }
        findViewById<Button>(R.id.new_tab).setOnClickListener { showTabs(false); newTab(null) }
        findViewById<Button>(R.id.tabs_done).setOnClickListener { showTabs(false) }
        findViewById<View>(R.id.recent_all).setOnClickListener { openHistory() }
        findViewById<View>(R.id.bookmarks_all).setOnClickListener { openBookmarks() }
        addShortcuts()
        CookieManager.getInstance().setAcceptCookie(true)

        restoreTabs()
        val first = intent.getStringExtra(EXTRA_URL)
        // Opened with a link or a search: give it its own tab, unless the front tab is still blank.
        if (first != null && (tab.url.isNotEmpty() || tab.pending != null)) { tabs += Tab("", ""); current = tabs.lastIndex }
        showTab()
        // Pages wait until Private DNS (if on) is in effect, so none slips out over the network's DNS.
        PrivateDns.apply(this) {
            if (isDestroyed) return@apply
            dnsReady = true
            if (first != null) go(first) else { loadPending(tab); if (tab.url.isEmpty()) address.requestFocus() }
        }
    }

    override fun onPause() {
        tabs.forEach { it.web?.onPause() }
        saveTabs()
        CookieManager.getInstance().flush() // keep site logins even if Android closes the app
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        tab.web?.onResume()
        if (start.visibility == View.VISIBLE) fillRecent()
        updateStar()
    }

    override fun onDestroy() {
        main.removeCallbacksAndMessages(null)
        tabs.forEach { it.web?.destroy() }
        super.onDestroy()
    }

    @Deprecated("Back moves through the pages first, like any browser.")
    override fun onBackPressed() {
        val web = tab.web
        when {
            customView != null -> exitFullscreen()
            tabsPanel.visibility == View.VISIBLE -> showTabs(false)
            findBar.visibility == View.VISIBLE -> closeFind()
            web != null && container.visibility == View.VISIBLE && web.canGoBack() -> {
                tab.error = null
                showError(tab)
                web.goBack()
            }
            else -> @Suppress("DEPRECATION") super.onBackPressed()
        }
    }

    @Deprecated("Plain Activity result handling.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION") super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_HISTORY && resultCode == RESULT_OK) data?.getStringExtra(HistoryActivity.EXTRA_URL)?.let { go(it) }
    }

    private fun openHistory() {
        @Suppress("DEPRECATION") startActivityForResult(Intent(this, HistoryActivity::class.java), REQ_HISTORY)
    }

    private fun openBookmarks() {
        @Suppress("DEPRECATION") startActivityForResult(
            Intent(this, HistoryActivity::class.java).putExtra(HistoryActivity.EXTRA_MODE, HistoryActivity.MODE_BOOKMARKS), REQ_HISTORY)
    }

    /** Back to the saved videos screen. Open tabs are saved and come back next time you Browse. */
    private fun goHome() {
        startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun toggleBookmark() {
        val t = tab
        if (t.url.isEmpty()) return
        if (Bookmarks.has(t.url)) { Bookmarks.remove(t.url); toast("Bookmark removed") }
        else { Bookmarks.add(t.url, t.web?.title?.takeIf { !it.startsWith("http") } ?: t.title); toast("Bookmarked. Hold ★ to rename it.") }
        updateStar()
    }

    private fun updateStar() {
        val page = tab.url.startsWith("http")
        star.visibility = if (page) View.VISIBLE else View.GONE
        val on = page && Bookmarks.has(tab.url)
        star.text = if (on) "★" else "☆"
        star.setTextColor(getColor(if (on) R.color.line_red else R.color.text))
        star.contentDescription = if (on) "Bookmarked. Tap to remove, hold to rename" else "Bookmark this page"
    }

    /* ------------------------------- tabs ---------------------------------- */

    private fun restoreTabs() {
        val o = runCatching { JSONObject(Prefs.tabs) }.getOrNull()
        val arr = o?.optJSONArray("tabs")
        if (arr != null) for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = t.optString("u")
            tabs += Tab("", t.optString("t")).apply { desktop = t.optBoolean("d"); if (u.startsWith("http")) { url = u; pending = u } }
        }
        if (tabs.isEmpty()) tabs += Tab("", "")
        current = (o?.optInt("cur") ?: 0).coerceIn(0, tabs.lastIndex)
    }

    private fun saveTabs() {
        val arr = JSONArray()
        tabs.forEach { arr.put(JSONObject().put("u", it.url).put("t", it.title).put("d", it.desktop)) }
        Prefs.tabs = JSONObject().put("cur", current).put("tabs", arr).toString()
    }

    /** A new tab in front: blank, or opening [url]. */
    private fun newTab(url: String?) {
        tab.web?.onPause()
        tabs += Tab("", "")
        current = tabs.lastIndex
        showTab()
        if (url != null) go(url) else address.requestFocus()
    }

    /** "Open in new tab" from a link: opens behind and loads when you switch to it. */
    private fun openBehind(url: String) {
        tabs += Tab(url, Uri.parse(url).host?.removePrefix("www.").orEmpty()).apply { pending = url }
        updateTabCount()
        toast("Opened in a new tab")
    }

    private fun switchTo(i: Int) {
        if (i == current) return
        tab.web?.onPause()
        current = i
        showTab()
        loadPending(tab)
        tab.web?.onResume()
    }

    private fun closeTab(i: Int) {
        val t = tabs.removeAt(i)
        t.web?.let { container.removeView(it); it.destroy() }
        if (tabs.isEmpty()) tabs += Tab("", "")
        if (current > i || current > tabs.lastIndex) current--
        current = current.coerceIn(0, tabs.lastIndex)
        showTab()
        loadPending(tab)
        saveTabs()
    }

    /** Puts the front tab's page (or the start page) on screen and the address, bars and counts in step. */
    private fun showTab() {
        val t = tab
        if (::findBar.isInitialized) closeFind()
        for (k in 0 until container.childCount) {
            val v = container.getChildAt(k)
            v.visibility = if (v === t.web) View.VISIBLE else View.GONE
        }
        val blank = t.web == null && t.pending == null
        container.visibility = if (blank) View.GONE else View.VISIBLE
        start.visibility = if (blank) View.VISIBLE else View.GONE
        if (blank) fillRecent()
        if (!address.hasFocus()) showAddress()
        reload.visibility = if (blank) View.GONE else View.VISIBLE
        updateStar()
        showError(t)
        setLoading(t.loading)
        showProgress(t.progress)
        updateTabCount()
        updateSaveBar()
    }

    private fun loadPending(t: Tab) {
        val u = t.pending ?: return
        if (!dnsReady) return
        t.pending = null
        t.error = null
        // Show progress from the tap, not from when the page starts answering, so a slow site never looks frozen.
        t.loading = true
        t.progress = 5
        if (t === tab) { setLoading(true); showProgress(5); showError(t) }
        webFor(t).loadUrl(u)
    }

    private fun updateTabCount() {
        val n = tabs.size
        tabCount.text = if (n > 99) "99+" else n.toString()
        tabsButton.contentDescription = if (n == 1) "Tabs, 1 open" else "Tabs, $n open"
    }

    private fun showTabs(show: Boolean) {
        if (show) {
            fillTabs()
            tabsPanel.visibility = View.VISIBLE
            tabsPanel.alpha = 0f
            tabsPanel.animate().alpha(1f).setDuration(150).start()
            tabsList.getChildAt(current)?.requestFocus()
        } else {
            tabsPanel.visibility = View.GONE
        }
    }

    private fun fillTabs() {
        tabsList.removeAllViews()
        findViewById<TextView>(R.id.tabs_title).text = if (tabs.size == 1) "1 tab" else "${tabs.size} tabs"
        tabs.forEachIndexed { i, t ->
            val host = Uri.parse(t.url).host?.removePrefix("www.").orEmpty()
            val title = t.web?.title?.takeIf { it.isNotBlank() && !it.startsWith("http") } ?: t.title.ifBlank { host.ifBlank { "New tab" } }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(64)
                setPadding(dp(12), dp(8), dp(4), dp(8))
                isClickable = true
                isFocusable = true
                isSelected = i == current
                setBackgroundResource(R.drawable.tab_row)
                contentDescription = if (i == current) "$title, current tab" else title
                setOnClickListener { showTabs(false); switchTo(i) }
            }
            row.addView(monogram(host.ifBlank { "+" }), LinearLayout.LayoutParams(dp(40), dp(40)))
            row.addView(twoLines(title, listOf(host.ifBlank { "Start page" }, if (i == current) "Current" else "").filter { it.isNotEmpty() }.joinToString(" · ")),
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this, null, 0, R.style.Btn_Text).apply {
                text = "✕"
                textSize = 16f
                contentDescription = "Close $title"
                setOnClickListener { closeTab(i); fillTabs() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            tabsList.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                setMargins(dp(16), dp(4), dp(16), dp(4))
            })
        }
    }

    /* ------------------------------- menu ---------------------------------- */

    private fun showMenu() {
        val page = tab.url.isNotEmpty()
        val m = PopupMenu(this, more)
        m.menu.add(Menu.NONE, 10, 0, "VidGrab home")
        m.menu.add(Menu.NONE, 1, 1, "New tab")
        if (page) {
            m.menu.add(Menu.NONE, 2, 2, if (tab.loading) "Stop loading" else "Reload")
            m.menu.add(Menu.NONE, 3, 3, "Copy link")
            m.menu.add(Menu.NONE, 4, 4, "Share link")
            m.menu.add(Menu.NONE, 7, 5, if (Bookmarks.has(tab.url)) "Remove bookmark" else "Add bookmark")
            m.menu.add(Menu.NONE, 12, 5, "Find in page")
            m.menu.add(Menu.NONE, 8, 6, "Desktop site").apply { isCheckable = true; isChecked = tab.desktop }
        }
        m.menu.add(Menu.NONE, 9, 7, "Bookmarks")
        m.menu.add(Menu.NONE, 5, 7, "History")
        m.menu.add(Menu.NONE, 6, 8, "Private DNS: ${PrivateDns.label()}")
        m.menu.add(Menu.NONE, 11, 9, "Clear cached pages")
        m.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> newTab(null)
                2 -> reloadOrStop()
                3 -> copy(tab.url)
                4 -> startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, tab.url), "Share link"))
                5 -> openHistory()
                7 -> toggleBookmark()
                10 -> goHome()
                11 -> clearCachedPages()
                12 -> openFind()
                9 -> openBookmarks()
                8 -> setDesktop(tab, !tab.desktop)
                6 -> PrivateDns.choose(this) {
                    toast("Private DNS: ${PrivateDns.label()}")
                    tab.web?.reload()
                }
            }
            true
        }
        m.show()
    }

    /** Expired-address handling per page: the step reached (1 cache cleared, 2 site data cleared) and the load it was taken on. */
    private val staleStep = HashMap<String, Pair<Int, Int>>()
    /** Sites seen sending expired addresses even after both steps: reloading them can't help, so it isn't tried again. */
    private val sitesSendStale = HashSet<String>()

    /**
     * The page's videos are refused because their addresses expired before the page was shown, so they came from
     * a copy saved on the phone. First clears WebView's saved pages and reloads; if a later load still has them,
     * clears what the site stored itself (local storage, databases, offline copies) and reloads. Cookies stay, so
     * logins do. Each step is taken once per page.
     */
    private fun refreshStale(t: Tab, load: Int) {
        val web = t.web ?: return
        if (load != t.loadId) return // from a page that's already gone
        val page = DebugLog.clean(t.url)
        val site = Uri.parse(t.url).host.orEmpty()
        if (site in sitesSendStale) return
        val key = "${System.identityHashCode(t)} $page"
        val (step, at) = staleStep[key] ?: (0 to -1)
        if (step > 0 && load <= at) return // the reload asked for hasn't reported yet
        when (step) {
            0 -> {
                staleStep[key] = 1 to load
                DebugLog.log("Expired video addresses on $page: cleared cached pages and reloaded")
                web.clearCache(true)
                web.reload()
                if (t === tab) toast("Reloading: this page was an out-of-date copy")
            }
            1 -> {
                staleStep[key] = 2 to load
                clearSiteData(web, t.url) {
                    DebugLog.log("Still expired after a fresh load of $page: cleared what $site stored on the phone (cookies kept) and reloaded")
                    web.loadUrl(t.url)
                }
                if (t === tab) toast("Reloading: clearing this site's saved data (you stay logged in)")
            }
            else -> {
                sitesSendStale += site
                DebugLog.log("Still expired video addresses after clearing cached pages and $site's saved data: the site itself sent them, so $site isn't reloaded for this again")
            }
        }
    }

    /**
     * Clears what [url]'s site stored through the page (local storage, databases, offline copies, service workers),
     * logging first how much was there and how much of it holds video addresses. Cookies stay, so logins do.
     */
    private fun clearSiteData(web: WebView, url: String, then: () -> Unit) {
        val u = Uri.parse(url)
        val origin = "${u.scheme}://${u.host}"
        web.evaluateJavascript(SITE_DATA_JS) { json ->
            val found = runCatching { JSONArray("[$json]").optString(0) }.getOrNull().orEmpty()
            DebugLog.log("Saved by ${u.host} before clearing: ${found.ifEmpty { "couldn't be read" }}")
            WebStorage.getInstance().deleteOrigin(origin)
            main.postDelayed(then, 500)
        }
    }

    /** Menu > Clear cached pages: WebView's saved pages, and what the open site stored itself. Logins, history and bookmarks stay. */
    private fun clearCachedPages() {
        val web = tab.web
        web?.clearCache(true)
        staleStep.clear()
        sitesSendStale.clear()
        if (web == null || !tab.url.startsWith("http")) { toast("Cached pages cleared"); return }
        clearSiteData(web, tab.url) {
            DebugLog.log("Cached pages and ${Uri.parse(tab.url).host}'s saved data cleared from the menu")
            web.reload()
        }
        toast("Cached pages and this site's saved data cleared. You stay logged in.")
    }

    private fun copy(url: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Link", url))
        toast("Link copied")
    }

    /** Long-pressing a link: open it in a new tab or copy it. With [image], a picture inside the link: save it too. */
    private fun linkMenu(url: String?, image: String? = null) {
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (url != null) {
            items += "Open in new tab" to { openBehind(url) }
            items += "Copy link" to { copy(url) }
        }
        if (image != null) {
            items += "Save image" to { saveImage(image) }
            items += "Copy image address" to { copy(image) }
        }
        if (items.isEmpty()) return
        AlertDialog.Builder(this)
            .setTitle(url ?: image)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .show()
    }

    /** Long-press > Save image: saved to Download/VidGrab like a photo post, with the page's cookies so signed-in pictures work. */
    private fun saveImage(url: String) {
        val page = tab.url
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = tab.agent.ifEmpty { tab.web?.settings?.userAgentString.orEmpty() }
        if (page.startsWith("http")) h["Referer"] = page
        CookieManager.getInstance().getCookie(url)?.let { if (it.isNotBlank()) h["Cookie"] = it }
        val title = tab.web?.title?.takeIf { it.isNotBlank() && !it.startsWith("http") }
            ?: Uri.parse(url).lastPathSegment?.substringBeforeLast('.')?.takeIf { it.isNotBlank() }
            ?: "Image"
        DownloadService.enqueue(this, JobSpec(url, null, title, page.ifEmpty { url }, h.filterValues { it.isNotEmpty() }, thumb = url, photo = true))
        DebugLog.log("Saving an image from ${DebugLog.clean(page)}")
        toast("Saving the image to Download/VidGrab")
    }

    /* ---------------------------- find in page ----------------------------- */

    private fun setUpFind() {
        findText.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { find(s?.toString().orEmpty()) }
        })
        findText.setOnEditorActionListener { _, id, _ ->
            if (id == EditorInfo.IME_ACTION_SEARCH) { tab.web?.findNext(true); true } else false
        }
        findText.setOnKeyListener { _, code, ev ->
            if (ev.action != android.view.KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (code) {
                android.view.KeyEvent.KEYCODE_ESCAPE -> { closeFind(); true }
                android.view.KeyEvent.KEYCODE_ENTER -> { tab.web?.findNext(!ev.isShiftPressed); true }
                else -> false
            }
        }
        findViewById<View>(R.id.find_prev).setOnClickListener { tab.web?.findNext(false) }
        findViewById<View>(R.id.find_next).setOnClickListener { tab.web?.findNext(true) }
        findViewById<View>(R.id.find_close).setOnClickListener { closeFind() }
    }

    private fun openFind() {
        val web = tab.web ?: return
        web.setFindListener { active, count, done -> if (done) showFindCount(active, count) }
        findBar.visibility = View.VISIBLE
        findText.requestFocus()
        findText.selectAll()
        getSystemService(InputMethodManager::class.java).showSoftInput(findText, 0)
        find(findText.text.toString())
    }

    private fun find(text: String) {
        val web = tab.web ?: return
        if (text.isEmpty()) { web.clearMatches(); findCount.text = ""; return }
        web.findAllAsync(text)
    }

    /** "3 of 12", or "No matches"; the count is read out by TalkBack too. */
    private fun showFindCount(active: Int, count: Int) {
        if (findBar.visibility != View.VISIBLE) return
        findCount.text = when {
            findText.text.isEmpty() -> ""
            count == 0 -> "No matches"
            else -> "${active + 1} of $count"
        }
    }

    private fun closeFind() {
        if (findBar.visibility != View.VISIBLE) return
        findBar.visibility = View.GONE
        tabs.forEach { it.web?.clearMatches(); it.web?.setFindListener(null) }
        findCount.text = ""
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(findText.windowToken, 0)
    }

    /* ----------------------------- start page ------------------------------ */

    private fun addShortcuts() {
        val list = findViewById<LinearLayout>(R.id.shortcuts)
        SHORTCUTS.chunked(2).forEach { pair ->
            val row = LinearLayout(this)
            pair.forEach { (name, url) ->
                val host = Uri.parse(url).host!!.removePrefix("www.").removePrefix("m.")
                row.addView(siteTile(name, host) { go(url) }, LinearLayout.LayoutParams(0, dp(64), 1f).apply { setMargins(0, dp(4), dp(8), dp(4)) })
            }
            if (pair.size == 1) row.addView(View(this), LinearLayout.LayoutParams(0, 0, 1f))
            list.addView(row)
        }
    }

    /** A site button: monogram, name, and the address it opens. */
    private fun siteTile(name: String, host: String, onTap: () -> Unit): View {
        val tile = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), 0, dp(10), 0)
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.btn_plain)
            contentDescription = "Open $name"
            stateListAnimator = AnimatorInflater.loadStateListAnimator(context, R.animator.press)
            setOnClickListener { onTap() }
        }
        tile.addView(monogram(name), LinearLayout.LayoutParams(dp(36), dp(36)))
        tile.addView(twoLines(name, host, medium = true), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        return tile
    }

    /** A site's first letter in a box: tells sites apart at a glance without fetching their icons. */
    private fun monogram(of: String) = TextView(this).apply {
        text = Ui.monogram(of)
        gravity = Gravity.CENTER
        textSize = 17f
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
        setTextColor(getColor(R.color.text))
        setBackgroundResource(R.drawable.monogram)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun twoLines(top: String, bottom: String, medium: Boolean = false) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), 0, dp(8), 0)
        addView(TextView(context).apply {
            text = top
            textSize = 15f
            if (medium) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text))
        })
        addView(TextView(context).apply {
            text = bottom
            textSize = 12f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text_dim))
        })
    }

    /** The start page's bookmarks, each with a button to remove it. */
    private fun fillBookmarks() {
        val list = findViewById<LinearLayout>(R.id.bookmarks)
        list.removeAllViews()
        val marks = Bookmarks.all()
        findViewById<View>(R.id.bookmarks_title).visibility = if (marks.isEmpty()) View.GONE else View.VISIBLE
        marks.take(5).forEach { v ->
            val host = Uri.parse(v.url).host?.removePrefix("www.") ?: v.url
            val name = v.title.ifBlank { host }
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(0, dp(6), 0, dp(6))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.btn_text)
                contentDescription = "$name, $host"
                setOnClickListener { go(v.url) }
            }
            row.addView(monogram(host), LinearLayout.LayoutParams(dp(36), dp(36)))
            row.addView(twoLines(name, host), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            row.addView(Button(this, null, 0, R.style.Btn_Text).apply {
                text = "✕"
                textSize = 16f
                contentDescription = "Remove bookmark $name"
                setOnClickListener { Bookmarks.remove(v.url); fillBookmarks() }
            }, LinearLayout.LayoutParams(dp(48), dp(48)))
            list.addView(row)
        }
    }

    /** The start page's "Recent" list: the last few different pages from history. */
    private fun fillRecent() {
        fillBookmarks()
        recent.removeAllViews()
        val seen = HashSet<String>()
        val visits = HistoryStore.search("").filter { seen.add(it.url) }.take(5)
        val vis = if (visits.isEmpty()) View.GONE else View.VISIBLE
        findViewById<View>(R.id.recent_header).visibility = vis
        visits.forEach { v ->
            val host = Uri.parse(v.url).host?.removePrefix("www.") ?: v.url
            val row = LinearLayout(this).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(56)
                setPadding(0, dp(6), dp(4), dp(6))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.btn_text)
                contentDescription = "${v.title.ifBlank { host }}, $host"
                setOnClickListener { go(v.url) }
            }
            row.addView(monogram(host), LinearLayout.LayoutParams(dp(36), dp(36)))
            row.addView(twoLines(v.title.ifBlank { host }, host), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            recent.addView(row)
        }
    }

    /* ----------------------------- address -------------------------------- */

    /** Switches a tab between the mobile and desktop versions of sites, then reloads it. */
    private fun setDesktop(t: Tab, on: Boolean) {
        t.desktop = on
        val web = t.web ?: return
        applyAgent(t, web)
        web.settings.loadWithOverviewMode = true
        web.settings.useWideViewPort = true
        web.reload()
        toast(if (on) "Asking for the desktop site" else "Back to the mobile site")
    }

    private var mobileAgent = ""

    private fun applyAgent(t: Tab, web: WebView) {
        if (mobileAgent.isEmpty()) mobileAgent = web.settings.userAgentString
        web.settings.userAgentString = if (t.desktop) desktopAgent(mobileAgent) else mobileAgent
        t.agent = web.settings.userAgentString
    }

    /** Moves the address bar and its progress line below the page (Settings > Address bar at the bottom). */
    private fun moveBarToBottom() {
        val bar = findViewById<View>(R.id.toolbar)
        val progress = findViewById<View>(R.id.line)
        val parent = bar.parent as ViewGroup
        parent.removeView(progress)
        parent.removeView(bar)
        parent.addView(progress)
        parent.addView(bar)
    }

    /** A web address opens as is; anything else is searched for. Opens in the front tab. */
    private fun go(input: String) {
        val url = addressFor(input) ?: return
        val t = tab
        t.url = url
        t.pending = url
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(address.windowToken, 0)
        address.clearFocus()
        loadPending(t)
        showTab()
    }

    /** Shows just the site while browsing; the full address while editing. */
    private fun showAddress() {
        val url = tab.url
        if (url.isEmpty()) { address.text = null; address.contentDescription = null; updateStar(); return }
        address.setText(Uri.parse(url).host?.removePrefix("www.") ?: url)
        address.contentDescription = "Address: $url"
        updateStar()
    }

    /* ---------------------------- web view -------------------------------- */

    private fun webFor(t: Tab): WebView {
        t.web?.let { return it }
        val web = WebView(this)
        t.web = web
        setupWebView(t, web)
        web.visibility = if (t === tab) View.VISIBLE else View.GONE
        container.addView(web, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
        return web
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(t: Tab, web: WebView) {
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
        // Let pages start videos themselves, like Chrome does: hover previews on video sites call play() without a tap,
        // and WebView otherwise refuses until you've tapped that page. Ad networks (the usual noisy autoplay) are blocked.
        s.mediaPlaybackRequiresUserGesture = false
        // Same identity as the share panel, so sites see one browser and logins carry over.
        s.userAgentString = s.userAgentString.replace("; wv", "").replace(Regex("""Version/\S+ """), "")
        applyAgent(t, web)
        CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

        web.addJavascriptInterface(Bridge(t), "VidGrab")
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(web, FindActivity.SNIFF_JS, setOf("*"))
            t.docStartScript = true
        }

        web.setOnLongClickListener {
            val hit = web.hitTestResult
            when (hit.type) {
                WebView.HitTestResult.SRC_ANCHOR_TYPE -> {
                    val link = hit.extra?.takeIf { it.startsWith("http") }
                    link?.let { linkMenu(it) }
                    link != null
                }
                WebView.HitTestResult.SRC_IMAGE_ANCHOR_TYPE -> {
                    // An image inside a link: ask the page for the link's own address and the picture's.
                    val msg = Handler(Looper.getMainLooper()) { m: Message ->
                        val link = m.data.getString("url")?.takeIf { it.startsWith("http") }
                        val img = (m.data.getString("src") ?: hit.extra)?.takeIf { it.startsWith("http") }
                        linkMenu(link, img)
                        true
                    }.obtainMessage()
                    web.requestFocusNodeHref(msg)
                    true
                }
                WebView.HitTestResult.IMAGE_TYPE -> {
                    val img = hit.extra?.takeIf { it.startsWith("http") }
                    img?.let { linkMenu(null, it) }
                    img != null
                }
                else -> false
            }
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.scheme != "http" && url.scheme != "https") return true // intent://, market:// ad links
                if (Prefs.blockAds && AdBlock.blocks(url.toString(), Uri.parse(t.url).host)) {
                    DebugLog.log("Browser blocked a jump to ${url.host}")
                    return true
                }
                if (request.isForMainFrame && t.error != null) { t.error = null; if (t === tab) showError(t) }
                return false
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                val url = request.url.toString()
                if (request.isForMainFrame) t.pageHost = request.url.host
                if (Prefs.blockAds && AdBlock.blocks(url, t.pageHost)) { t.blocked.incrementAndGet(); return AdBlock.empty() }
                if (MediaUtil.looksLikeMediaRequest(url, request.requestHeaders)) onMedia(t, url, request.requestHeaders)
                return null
            }

            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                DebugLog.log("Browse page: ${DebugLog.clean(url)} (Private DNS: ${PrivateDns.label()}, ad blocking ${if (Prefs.blockAds) "on" else "off"})")
                t.loading = true
                t.checked.clear()
                t.pageHost = Uri.parse(url).host
                t.blocked.set(0)
                t.loadId++
                if (t === tab) setLoading(true)
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: android.webkit.WebResourceError) {
                if (!request.isForMainFrame) return
                t.error = errorText(error.errorCode, error.description?.toString().orEmpty(), request.url.host.orEmpty())
                if (t === tab) showError(t)
            }

            override fun onPageFinished(view: WebView, url: String) {
                // Write cookies now, so a login you just finished survives the app being closed.
                CookieManager.getInstance().flush()
                t.loading = false
                if (t === tab) setLoading(false)
                if (!t.docStartScript) view.evaluateJavascript(FindActivity.SNIFF_JS, null)
                if (Prefs.blockAds) {
                    val host = Uri.parse(url).host
                    val hiding = AdBlock.hideCss(host).lines().count { it.isNotBlank() }
                    DebugLog.log("Ad blocking on ${host.orEmpty()}: ${t.blocked.get()} requests blocked, $hiding hiding rules" +
                        if (AdBlock.noSockets(host)) ", WebSockets off" else "")
                }
            }

            override fun doUpdateVisitedHistory(view: WebView, url: String, isReload: Boolean) {
                // A new address (also in apps like TikTok that change it without reloading): a new page's videos.
                if (url != t.url) {
                    t.url = url
                    synchronized(t.found) { t.found.clear() }
                    if (t === tab) updateSaveBar()
                }
                HistoryStore.add(url, view.title?.takeIf { !it.startsWith("http") }.orEmpty())
                if (t === tab && !address.hasFocus()) showAddress()
            }
        }
        web.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) {
                t.progress = maxOf(newProgress, 5)
                if (t === tab) showProgress(t.progress)
            }

            /** The browser's own media messages, such as "too many players", go to Settings > Debug info. */
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                val text = m.message().orEmpty()
                val media = Regex("WebMediaPlayer|MediaSource|video|play\\(\\)|autoplay|decode", RegexOption.IGNORE_CASE).containsMatchIn(text)
                if (media && m.messageLevel() != android.webkit.ConsoleMessage.MessageLevel.LOG && logCount.incrementAndGet() <= 60) {
                    DebugLog.log("Browse console ${m.messageLevel().name.lowercase()}: ${DebugLog.clean(text).take(200)}")
                }
                return false
            }

            override fun onReceivedTitle(view: WebView, title: String?) {
                if (title.isNullOrBlank()) return
                t.title = title
                view.url?.let { HistoryStore.setTitle(it, title) }
            }

            override fun onShowCustomView(view: View, callback: CustomViewCallback) {
                customView?.let { callback.onCustomViewHidden(); return }
                customView = view
                customCallback = callback
                fullscreen.addView(view, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
                fullscreen.visibility = View.VISIBLE
                setSystemBars(false)
                updateSaveBar()
            }

            override fun onHideCustomView() = exitFullscreen()
        }
        // A link straight to a video file: offer it in the panel. Other files go to an app that opens them.
        web.setDownloadListener { url, _, _, mime, _ ->
            if (mime.startsWith("video/") || mime.startsWith("audio/") || MediaUtil.looksLikeMedia(url)) {
                onMedia(t, url, mapOf("Referer" to t.url))
                handOff(onlyUrl = MediaUtil.wholeFileUrl(url))
            } else {
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
                    .onFailure { toast("No app on this phone opens this kind of file") }
            }
        }
    }

    private val logCount = java.util.concurrent.atomic.AtomicInteger()

    private inner class Bridge(private val t: Tab) {
        /** Asked by the page script as each page starts: CSS hiding that site's ad boxes. */
        @JavascriptInterface
        fun hideCss(host: String?): String = if (Prefs.blockAds) AdBlock.hideCss(host) else ""

        /** Asked by the page script as each page starts: whether that site's WebSockets carry its ads. */
        @JavascriptInterface
        fun noSockets(host: String?): Boolean = Prefs.blockAds && AdBlock.noSockets(host)

        @JavascriptInterface
        fun found(url: String?, frameUrl: String?) {
            if (url == null || !(url.startsWith("http://") || url.startsWith("https://"))) return
            if (MediaUtil.isSegment(url)) return
            onMedia(t, url, frameUrl?.takeIf { it.startsWith("http") }?.let { mapOf("Referer" to it) } ?: emptyMap())
        }

        /** Video errors reported by the page (see SNIFF_JS), for Settings > Debug info. */
        @JavascriptInterface
        fun log(msg: String?) {
            if (msg.isNullOrBlank() || logCount.incrementAndGet() > 60) return
            DebugLog.log("Browse: ${msg.take(200)}")
        }

        /**
         * A video on the page failed: fetch its first byte the way the page would, and log what the server
         * sent back, so Debug info shows whether the file was refused or WebView couldn't play it.
         */
        @JavascriptInterface
        fun check(url: String?) {
            if (url == null || !url.startsWith("https://") && !url.startsWith("http://")) return
            // Ads are blocked on purpose; checking them would only say they load fine without the blocker.
            if (Prefs.blockAds && AdBlock.blocks(url, t.pageHost)) return
            if (t.checked.size >= 4 || !t.checked.add(MediaUtil.stripQuery(url))) return
            val page = Uri.parse(t.url)
            val headers = LinkedHashMap<String, String>()
            if (t.agent.isNotEmpty()) headers["User-Agent"] = t.agent
            // What WebView sends for a video from another site: only the page's origin.
            if (page.scheme != null && page.host != null) headers["Referer"] = "${page.scheme}://${page.host}/"
            headers["Accept-Encoding"] = "identity"
            CookieManager.getInstance().getCookie(url)?.takeIf { it.isNotBlank() }?.let { headers["Cookie"] = it }
            val load = t.loadId
            Thread {
                val now = System.currentTimeMillis() / 1000
                val token = MediaUtil.tokenInfo(url, now)?.let { "; token $it" }.orEmpty()
                val result = PrivateDns.check(url, headers)
                DebugLog.log("Video check ${DebugLog.clean(url).take(110)}: $result$token")
                // Refused because the page handed out an address that had already expired: the page is an old copy.
                val refused = Regex("""^HTTP (\d{3})""").find(result)?.groupValues?.get(1)?.toInt()?.let { it in 400..499 } == true
                if (refused && MediaUtil.tokenExpired(url, now) == true) main.post { refreshStale(t, load) }
            }.start()
        }

        /** The first videos that do play on a page, to compare with ones that fail (see SNIFF_JS). */
        @JavascriptInterface
        fun playing(url: String?) {
            if (url == null || !url.startsWith("http") || logCount.incrementAndGet() > 60) return
            val token = MediaUtil.tokenInfo(url, System.currentTimeMillis() / 1000)?.let { "; token $it" }.orEmpty()
            DebugLog.log("Video playing ${DebugLog.clean(url).take(110)}$token")
        }
    }

    private fun onMedia(t: Tab, raw: String, headers: Map<String, String>?) {
        val host = Uri.parse(t.url).host?.lowercase() ?: return
        if (MediaUtil.isYouTube(host)) return // not supported: see the share panel's message
        val url = MediaUtil.wholeFileUrl(raw)
        val keep = HashMap<String, String>()
        headers?.forEach { (k, v) ->
            if (k.equals("Referer", true) || k.equals("Origin", true) || k.equals("User-Agent", true)) keep[k] = v
        }
        val added = synchronized(t.found) { if (t.found.containsKey(url)) false else { t.found[url] = keep; true } }
        if (added) main.post { if (t === tab) updateSaveBar() }
    }

    /** The Save bar slides up when the page plays a video, so the new action gets noticed without a pop-up. */
    private fun updateSaveBar() {
        val any = synchronized(tab.found) { tab.found.isNotEmpty() }
        val show = any && customView == null && container.visibility == View.VISIBLE && pageError.visibility != View.VISIBLE
        if (show == (saveBar.visibility == View.VISIBLE)) return
        saveBar.animate().cancel()
        saveBar.translationY = 0f
        if (show) {
            saveBar.visibility = View.VISIBLE
            saveBar.translationY = dp(72).toFloat()
            saveBar.animate().translationY(0f).setDuration(200).start()
        } else {
            saveBar.visibility = View.GONE
        }
    }

    private fun setLoading(on: Boolean) {
        line.visibility = if (on) View.VISIBLE else View.INVISIBLE
        percent.visibility = if (on) View.VISIBLE else View.GONE
        // While loading the button stops; otherwise it reloads.
        reload.text = if (on) "✕" else "↻"
        reload.contentDescription = if (on) "Stop loading" else "Reload page"
    }

    private fun showProgress(p: Int) {
        line.setProgress(p, true)
        percent.text = "$p%"
    }

    private fun reloadOrStop() {
        val t = tab
        val web = t.web
        when {
            web == null -> loadPending(t)
            t.loading -> { web.stopLoading(); t.loading = false; setLoading(false) }
            else -> {
                t.error = null
                showError(t)
                t.loading = true
                setLoading(true)
                showProgress(5)
                // After a failed first load there's nothing to reload: open the address again.
                if (web.url.isNullOrEmpty() || web.url == "about:blank") web.loadUrl(t.url) else web.reload()
            }
        }
    }

    private fun showError(t: Tab) {
        val msg = t.error
        pageError.visibility = if (msg != null && container.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        if (msg != null) findViewById<TextView>(R.id.page_error_text).text = msg
        updateSaveBar()
    }

    /** A plain reason for a page that didn't load. */
    private fun errorText(code: Int, description: String, host: String): String {
        val dns = PrivateDns.endpoint() != null
        val site = host.removePrefix("www.").ifEmpty { "the site" }
        return when {
            dns && (description.contains("TUNNEL") || description.contains("PROXY")) ->
                "Private DNS (${PrivateDns.label()}) couldn't reach $site. Check your connection, or try another provider in the ⋮ menu."
            code == WebViewClient.ERROR_HOST_LOOKUP -> "Couldn't find $site. Check the address and your internet connection."
            code == WebViewClient.ERROR_TIMEOUT -> "$site took too long to answer."
            code == WebViewClient.ERROR_CONNECT -> "Couldn't connect to $site. The site may be down, or your network may block it."
            code == WebViewClient.ERROR_FAILED_SSL_HANDSHAKE -> "$site's secure connection failed, so VidGrab didn't open it."
            else -> "Couldn't open $site. ${description.removePrefix("net::")}".trim()
        }
    }

    /* ------------------------------ save ---------------------------------- */

    /**
     * Opens the quality panel with what this page played. When one video on screen is playing from a plain
     * address, only that one is passed, so a feed's other videos don't get mixed in.
     */
    private fun handOff(onlyUrl: String? = null) {
        val t = tab
        val web = t.web ?: return
        val page = t.url
        val title = web.title.orEmpty()
        web.evaluateJavascript(ON_SCREEN_JS) { srcJson ->
            val src = onlyUrl ?: runCatching { JSONArray("[$srcJson]").optString(0) }.getOrNull()
                ?.takeIf { it.startsWith("http") }?.let { MediaUtil.wholeFileUrl(it) }
            web.evaluateJavascript(FindActivity.CAPTION_JS) { capJson ->
                val caption = runCatching { JSONArray("[$capJson]").optString(0) }.getOrNull().orEmpty()
                web.evaluateJavascript(FindActivity.POSTER_JS) { posterJson ->
                    val poster = runCatching { JSONArray("[$posterJson]").optString(0) }.getOrNull().orEmpty()
                    val all = synchronized(t.found) { t.found.toList() }
                    val pick = when {
                        src == null -> all
                        else -> {
                            val mine = all.filter { it.first == src }.ifEmpty { listOf(src to mapOf("Referer" to page)) }
                            // The other qualities' playlists, for sites that give each quality its own (the panel groups them).
                            val more = if (!MediaUtil.isHls(src)) emptyList()
                                else all.filter { it.first != src && MediaUtil.isHls(it.first) && MediaUtil.sameVideoStreams(src, null, it.first, null) }
                            mine + more
                        }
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
        private const val REQ_HISTORY = 7
        private const val SEARCH = "https://duckduckgo.com/?q="

        /** A desktop Chrome identity with the same Chrome version as the phone's. */
        /**
         * Counts what the page's site keeps on the phone (only counts and whether a service worker serves the page,
         * never the values), then drops its offline copies and service workers. WebStorage clears the rest.
         */
        private const val SITE_DATA_JS = """
            (function(){
              var out = [];
              try { out.push('service worker ' + (navigator.serviceWorker && navigator.serviceWorker.controller ? 'yes' : 'no')); } catch(e) {}
              try {
                var n = localStorage.length, v = 0;
                for (var i = 0; i < n; i++) {
                  var x = localStorage.getItem(localStorage.key(i)) || '';
                  if (/validto=|hdnea=|[?&](expires|exp|token)=|\.(mp4|m3u8)/i.test(x)) v++;
                }
                out.push('local storage ' + n + ' entries, ' + v + ' with video addresses');
              } catch(e) { out.push('local storage unreadable'); }
              try { if (navigator.serviceWorker) navigator.serviceWorker.getRegistrations().then(function(rs){ rs.forEach(function(r){ r.unregister(); }); }); } catch(e) {}
              try { if (window.caches) caches.keys().then(function(ks){ ks.forEach(function(k){ caches.delete(k); }); }); } catch(e) {}
              return out.join(', ');
            })()
        """

        fun desktopAgent(mobile: String): String {
            val chrome = Regex("""Chrome/([\d.]+)""").find(mobile)?.groupValues?.get(1) ?: "131.0.0.0"
            return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chrome Safari/537.36"
        }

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
