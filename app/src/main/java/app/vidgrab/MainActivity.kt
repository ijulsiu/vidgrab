package app.vidgrab

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

/** The saved videos, newest first, with a box to paste a link. Sharing a post to VidGrab skips this screen. */
class MainActivity : Activity() {

    private lateinit var url: EditText
    private lateinit var find: Button
    private lateinit var grid: ListView
    private lateinit var empty: View
    private lateinit var clear: Button
    private val adapter = SavedAdapter()
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { render() }

    /** Choosing videos for Delete / Remove from list / Share: on while [selecting]. */
    private var selecting = false
    private val selected = LinkedHashSet<Long>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        Watch.init(this)
        setContentView(R.layout.activity_main)
        url = findViewById(R.id.url)
        find = findViewById(R.id.find)
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        clear = findViewById(R.id.clear)
        grid.adapter = adapter
        grid.itemsCanFocus = true // each row holds tiles that take focus themselves

        findViewById<Button>(R.id.open_browser).setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
        findViewById<Button>(R.id.empty_browse).setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
        findViewById<Button>(R.id.open_settings).setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        find.setOnClickListener { if (url.text.isBlank()) paste() else open(url.text.toString()) }
        url.setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_GO) { open(url.text.toString()); true } else false }
        // One button: "Paste" while the box is empty, "Find" once there's a link in it.
        url.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { find.text = if (s.isNullOrBlank()) "Paste" else "Find" }
        })
        clear.setOnClickListener {
            AlertDialog.Builder(this)
                .setMessage("Remove finished and failed items from this list? Saved videos stay on your phone.")
                .setPositiveButton("Clear list") { _, _ ->
                    DownloadStore.all().filter { !it.active }.forEach { Thumbs.forget(this, it.id) }
                    DownloadStore.clearFinished()
                }
                .setNegativeButton("Cancel", null).show()
        }
        findViewById<Button>(R.id.select).setOnClickListener {
            if (selecting) selectAll() else startSelecting(null)
        }
        findViewById<Button>(R.id.select_done).setOnClickListener { stopSelecting() }
        findViewById<Button>(R.id.sel_delete).setOnClickListener { deleteSelected() }
        findViewById<Button>(R.id.sel_remove).setOnClickListener { removeSelected() }
        findViewById<Button>(R.id.sel_share).setOnClickListener { shareSelected() }
        findViewById<Button>(R.id.sel_more).setOnClickListener { moreForSelected() }
        findViewById<Button>(R.id.clip_dismiss).setOnClickListener { hideClip() }
        findViewById<Button>(R.id.clip_save).setOnClickListener { clipLink?.let { open(it) }; hideClip() }
        askPermissions()
        if (savedInstanceState == null) shortcut(intent)
    }

    /* ----------------------------- copied link ----------------------------- */

    private var clipLink: String? = null

    // Android only lets an app read the clipboard while it has focus.
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus) return
        if (pasteOnFocus) { pasteOnFocus = false; hideClip(); paste() } else checkClipboard()
    }

    /* ---------------------------- icon shortcuts ---------------------------- */

    private var pasteOnFocus = false

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shortcut(intent)
    }

    /** Long-press the app icon: Paste link, Browse, Play latest (res/xml/shortcuts.xml). */
    private fun shortcut(intent: Intent?) {
        when (intent?.action) {
            ACTION_PASTE -> pasteOnFocus = true // the clipboard can be read once the window has focus
            ACTION_BROWSE -> startActivity(Intent(this, BrowserActivity::class.java))
            ACTION_PLAY -> {
                val latest = DownloadStore.all().firstOrNull { it.status == DownloadStore.DONE && !it.savedUri.isNullOrEmpty() }
                if (latest != null) play(latest) else toast("Nothing saved yet. Paste a link to save your first video.")
            }
            else -> return
        }
        intent.action = Intent.ACTION_MAIN
    }

    /**
     * Offers a link copied in another app. Reads the clipboard only when it holds something new (by its
     * timestamp), so Android's "pasted from your clipboard" notice doesn't show every time you come back.
     */
    private fun checkClipboard() {
        if (!Prefs.offerClipboard) return
        val cm = getSystemService(ClipboardManager::class.java)
        val desc = cm.primaryClipDescription ?: return
        if (!desc.hasMimeType("text/*")) return
        val stamp = if (Build.VERSION.SDK_INT >= 26) desc.timestamp else 0L
        if (stamp != 0L && stamp <= Prefs.clipboardSeen) return
        val text = runCatching { cm.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString() }.getOrNull() ?: return
        val link = extractUrl(text) ?: return
        if (stamp != 0L) Prefs.clipboardSeen = stamp else if (link == clipLink) return
        if (DownloadStore.all().any { it.spec.pageUrl == link }) return // already saved
        clipLink = link
        findViewById<TextView>(R.id.clip_link).text = link.substringAfter("://").removePrefix("www.")
        findViewById<View>(R.id.clip_card).visibility = View.VISIBLE
    }

    private fun showUpdate(r: Updater.Release) {
        findViewById<TextView>(R.id.update_text).text = "VidGrab ${r.version} is out"
        findViewById<Button>(R.id.update_notes).apply {
            visibility = if (r.notes.isBlank()) View.GONE else View.VISIBLE
            setOnClickListener { showText("What's new in ${r.version}", r.notes) }
        }
        findViewById<Button>(R.id.update_go).setOnClickListener { Updater.download(this, r) }
        findViewById<View>(R.id.update_card).visibility = View.VISIBLE
    }

    private fun hideClip() {
        findViewById<View>(R.id.clip_card).visibility = View.GONE
    }

    override fun onResume() {
        super.onResume()
        DownloadStore.addListener(listener)
        render()
        Updater.check(this, force = false, found = { r -> r?.let { showUpdate(it) } })
        CrashLog.offer(this)
    }

    override fun onPause() {
        DownloadStore.removeListener(listener)
        super.onPause()
    }

    override fun onDestroy() {
        io.shutdownNow()
        super.onDestroy()
    }

    private fun render() {
        adapter.items = DownloadStore.all()
        adapter.notifyDataSetChanged()
        val none = adapter.items.isEmpty()
        empty.visibility = if (none) View.VISIBLE else View.GONE
        grid.visibility = if (none) View.GONE else View.VISIBLE
        findViewById<View>(R.id.list_header).visibility = if (none) View.GONE else View.VISIBLE
        // Chosen videos that are gone (deleted elsewhere) or started downloading again drop out.
        val pickable = adapter.items.filter { canSelect(it) }.map { it.id }.toSet()
        selected.retainAll(pickable)
        if (selecting && pickable.isEmpty()) selecting = false
        updateSelectionBar()
    }

    /** Header and bottom bar: "Saved 12" with Select and Clear list, or "3 selected" with Select all and Done. */
    private fun updateSelectionBar() {
        val title = findViewById<TextView>(R.id.saved_title)
        val select = findViewById<Button>(R.id.select)
        val pickable = adapter.items.count { canSelect(it) }
        if (selecting) {
            title.text = if (selected.isEmpty()) "Choose videos" else "${selected.size} selected"
            select.text = "Select all"
            select.visibility = if (selected.size < pickable) View.VISIBLE else View.GONE
            clear.visibility = View.GONE
        } else {
            // "Saved 12": the count dimmer than the word.
            val n = adapter.items.size.toString()
            title.text = android.text.SpannableString("Saved  $n").apply {
                setSpan(android.text.style.ForegroundColorSpan(getColor(R.color.text_dim)), length - n.length, length, 0)
            }
            select.text = "Select"
            select.visibility = if (pickable > 0) View.VISIBLE else View.GONE
            clear.visibility = if (adapter.items.any { !it.active }) View.VISIBLE else View.GONE
        }
        findViewById<View>(R.id.select_done).visibility = if (selecting) View.VISIBLE else View.GONE
        val bar = findViewById<View>(R.id.select_bar)
        bar.visibility = if (selecting) View.VISIBLE else View.GONE
        val chosen = chosenEntries()
        findViewById<Button>(R.id.sel_delete).isEnabled = chosen.isNotEmpty()
        findViewById<Button>(R.id.sel_remove).isEnabled = chosen.isNotEmpty()
        findViewById<Button>(R.id.sel_share).isEnabled = chosen.any { it.status == DownloadStore.DONE && savedUri(it) != null }
        findViewById<Button>(R.id.sel_more).isEnabled = chosen.any { it.status == DownloadStore.DONE && !it.spec.photo }
        // Room under the last row so the bar doesn't cover it.
        grid.setPadding(grid.paddingLeft, grid.paddingTop, grid.paddingRight, dp(if (selecting) 88 else 24))
    }

    /* ------------------------------ selection ------------------------------ */

    /** Downloads still running or waiting keep their own Pause and Cancel. */
    private fun canSelect(e: DownloadStore.Entry) = !e.active

    private fun chosenEntries(): List<DownloadStore.Entry> = adapter.items.filter { it.id in selected }

    private fun startSelecting(first: DownloadStore.Entry?) {
        selecting = true
        if (first != null && canSelect(first)) selected += first.id
        adapter.notifyDataSetChanged()
        updateSelectionBar()
    }

    private fun stopSelecting() {
        selecting = false
        selected.clear()
        adapter.notifyDataSetChanged()
        updateSelectionBar()
    }

    private fun toggle(e: DownloadStore.Entry) {
        if (!canSelect(e)) {
            toast("Downloads in progress can't be selected. Pause or cancel them first.")
            return
        }
        if (!selected.remove(e.id)) selected += e.id
        adapter.notifyDataSetChanged()
        updateSelectionBar()
    }

    private fun selectAll() {
        adapter.items.filter { canSelect(it) }.forEach { selected += it.id }
        adapter.notifyDataSetChanged()
        updateSelectionBar()
    }

    /** "video", "photo post" or "item", by what's chosen. */
    private fun noun(list: List<DownloadStore.Entry>, n: Int = list.size): String {
        val word = when {
            list.all { !it.spec.photo } -> "video"
            list.all { it.spec.photo } -> "photo post"
            else -> "item"
        }
        return if (n == 1) "1 $word" else "$n ${word}s"
    }

    private fun deleteSelected() {
        val chosen = chosenEntries()
        if (chosen.isEmpty()) return
        val withFile = chosen.filter { it.status == DownloadStore.DONE && savedUri(it) != null }
        val unfinished = chosen.size - withFile.size
        val msg = buildString {
            if (withFile.isNotEmpty()) append("${noun(withFile)} will be deleted from your phone.")
            if (unfinished > 0) {
                if (isNotEmpty()) append("\n\n")
                append(if (unfinished == 1) "1 unfinished download is removed from the list." else "$unfinished unfinished downloads are removed from the list.")
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Delete ${noun(chosen)}?")
            .setMessage(msg)
            .setPositiveButton("Delete") { _, _ ->
                stopSelecting()
                io.execute {
                    var failed = 0
                    for (e in withFile) {
                        val ok = runCatching { contentResolver.delete(savedUri(e)!!, null, null) > 0 }.getOrDefault(false)
                        if (!ok) failed++
                    }
                    main.post {
                        chosen.forEach { forget(it) }
                        toast(
                            if (failed == 0) "Deleted ${noun(chosen)}"
                            else "Deleted ${withFile.size - failed} of ${withFile.size}. $failed couldn't be deleted (they may be from an earlier install): delete them in your gallery."
                        )
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun removeSelected() {
        val chosen = chosenEntries()
        if (chosen.isEmpty()) return
        stopSelecting()
        chosen.forEach { forget(it) }
        toast("Removed ${noun(chosen)} from the list. Saved files stay in Download/VidGrab.")
    }

    private fun shareSelected() {
        val files = chosenEntries().filter { it.status == DownloadStore.DONE }.mapNotNull { e -> savedUri(e)?.let { forOtherApps(it) } }
        if (files.isEmpty()) return
        val types = files.map { contentResolver.getType(it) ?: "*/*" }.toSet()
        val type = types.singleOrNull() ?: if (types.all { it.startsWith("video/") }) "video/*" else "*/*"
        val send = if (files.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, files[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(files))
        }
        send.setType(type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The receiving app is allowed to read every file, not just the first.
        send.clipData = ClipData.newRawUri(null, files[0]).apply { files.drop(1).forEach { addItem(ClipData.Item(it)) } }
        startActivity(Intent.createChooser(send, if (files.size == 1) "Share video" else "Share ${files.size} files"))
    }

    private fun moreForSelected() {
        val videos = chosenEntries().filter { it.status == DownloadStore.DONE && !it.spec.photo }
        if (videos.isEmpty()) return
        val items = arrayOf("Mark as watched", "Mark as not watched")
        AlertDialog.Builder(this)
            .setTitle(noun(videos))
            .setItems(items) { _, i ->
                videos.forEach { Watch.setWatched(it.id, i == 0) }
                stopSelecting()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    @Deprecated("Back closes selection first")
    override fun onBackPressed() {
        if (selecting) stopSelecting() else @Suppress("DEPRECATION") super.onBackPressed()
    }

    /* ------------------------------ link box ------------------------------- */

    private fun paste() {
        val cm = getSystemService(ClipboardManager::class.java)
        val text = cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this)?.toString()
        val link = text?.let { extractUrl(it) }
        if (link == null) { toast("There's no link on the clipboard. Copy the post's link first."); return }
        url.setText(link)
        open(link)
    }

    private fun open(text: String) {
        val link = extractUrl(text.trim())
        getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(url.windowToken, 0)
        if (link == null) {
            // Words, not a link: search for them in the browser.
            if (text.isNotBlank()) startActivity(Intent(this, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, text.trim()))
            url.text = null
            return
        }
        startActivity(Intent(this, FindActivity::class.java).putExtra(FindActivity.EXTRA_URL, link))
        url.text = null
    }

    /* ------------------------------- actions ------------------------------- */

    private fun tap(e: DownloadStore.Entry) {
        val uri = savedUri(e)
        when {
            e.status == DownloadStore.DONE && uri != null -> play(e)
            e.status == DownloadStore.PAUSED -> DownloadService.start(this, e.id)
            else -> options(e)
        }
    }

    private fun options(e: DownloadStore.Entry) {
        val uri = savedUri(e)
        val items = ArrayList<Pair<String, () -> Unit>>()
        when {
            e.active -> {
                if (e.status == DownloadStore.QUEUED) {
                    val q = DownloadStore.queue()
                    val at = q.indexOfFirst { it.id == e.id }
                    if (at > 0) items += "Move up in the queue" to { DownloadStore.move(e.id, up = true) }
                    if (at in 0 until q.lastIndex) items += "Move down in the queue" to { DownloadStore.move(e.id, up = false) }
                }
                if (e.spec.convert == null) items += "Pause" to { DownloadService.pause(this, e.id) }
                items += (if (e.spec.convert != null) "Cancel conversion" else "Cancel download") to { DownloadService.cancel(this, e.id) }
            }
            e.status == DownloadStore.PAUSED -> {
                items += "Resume" to { DownloadService.start(this, e.id) }
                items += "Remove from list" to { forget(e) }
            }
            e.status == DownloadStore.DONE && uri != null -> {
                items += (if (e.spec.photo) "View" else "Play") to { play(e) }
                items += "Open in another app" to { openFile(uri) }
                items += "Share" to { share(uri, e.spec.caption) }
                if (!e.spec.photo) items += "Convert" to { ConvertDialog.show(this, e) }
                if (!e.spec.photo) {
                    val seen = Watch.get(e.id).watched
                    items += (if (seen) "Mark as not watched" else "Mark as watched") to { Watch.setWatched(e.id, !seen); render() }
                }
                if (!e.spec.caption.isNullOrBlank()) {
                    items += "Copy caption" to { copyCaption(e.spec.caption) }
                    items += "Show caption" to { showCaption(e.spec.caption) }
                }
                if (FixFile.canFix(e)) items += "Fix for other players" to { fixFile(e, uri) }
                if (!e.spec.photo) items += "Check file" to { checkFile(uri) }
                items += "Delete video" to { delete(e, uri) }
                items += "Remove from list" to { forget(e) }
            }
            else -> {
                items += "Try again" to { DownloadService.start(this, e.id) }
                if (e.detail.isNotBlank()) items += "What went wrong" to { showText("What went wrong", e.detail) }
                items += "Remove from list" to { forget(e) }
            }
        }
        AlertDialog.Builder(this)
            .setTitle(e.savedName ?: e.spec.title)
            .setItems(items.map { it.first }.toTypedArray()) { _, i -> items[i].second() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun play(e: DownloadStore.Entry) {
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_ID, e.id))
    }

    private fun savedUri(e: DownloadStore.Entry) = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

    /** Other apps get the file under the phone's video library when it's there: some players only know those addresses. */
    private fun forOtherApps(uri: Uri): Uri = runCatching { FileCheck.videoUri(this, uri) }.getOrNull() ?: uri

    private fun openFile(saved: Uri) {
        val uri = forOtherApps(saved)
        val type = contentResolver.getType(uri) ?: "*/*"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { toast("No app can open this file, or it was deleted") }
    }

    /** Hold a video > Check file: what the phone's media library and Android's media reader make of it. Also goes into Debug info. */
    private fun checkFile(uri: Uri) {
        toast("Checking the file")
        Thread {
            val report = runCatching { FileCheck.run(this, uri) }.getOrElse { "File check failed: ${it.message}" }
            report.lines().filter { it.isNotBlank() }.forEach { DebugLog.log(it.trim()) }
            runOnUiThread { if (!isFinishing) showText("Check file", report.trim() + "\n\nThis is also in Settings > Debug info.", copy = true) }
        }.start()
    }

    /** Hold a video > Fix for other players: see [FixFile]. */
    private fun fixFile(e: DownloadStore.Entry, uri: Uri) {
        toast("Rebuilding the file. A long video takes about a minute.")
        Thread {
            val msg = FixFile.run(this, e, uri)
            runOnUiThread {
                if (!isFinishing) {
                    render()
                    showText("Fix for other players", msg)
                }
            }
        }.start()
    }

    private fun share(saved: Uri, caption: String?) {
        val uri = forOtherApps(saved)
        val type = contentResolver.getType(uri) ?: "video/*"
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!caption.isNullOrBlank()) send.putExtra(Intent.EXTRA_TEXT, caption)
        startActivity(Intent.createChooser(send, "Share video"))
    }

    private fun copyCaption(caption: String) {
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Caption", caption))
        if (Build.VERSION.SDK_INT < 33) toast("Caption copied") // Android 13+ shows its own notice
    }

    private fun showCaption(caption: String) {
        showText("Caption", caption, copy = true)
    }

    private fun showText(title: String, body: String, copy: Boolean = false) {
        val text = TextView(this).apply {
            this.text = body
            textSize = 15f
            setTextColor(getColor(R.color.text))
            setTextIsSelectable(true)
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        val b = AlertDialog.Builder(this).setTitle(title).setView(ScrollView(this).apply { addView(text) })
        if (copy) b.setPositiveButton("Copy") { _, _ ->
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(title, body))
            toast("Copied")
        }
        b.setNegativeButton("Close", null).show()
    }

    private fun delete(e: DownloadStore.Entry, uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Delete this video?")
            .setMessage("\"${e.savedName}\" will be deleted from your phone.")
            .setPositiveButton("Delete") { _, _ ->
                val ok = runCatching { contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                forget(e)
                toast(if (ok) "Deleted" else "Removed from the list. Delete the file in your gallery if it's still there.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun forget(e: DownloadStore.Entry) {
        Thumbs.forget(this, e.id)
        Watch.forget(e.id)
        DownloadService.discardParts(this, e.id)
        DownloadStore.remove(e.id)
    }

    /* -------------------------------- grid --------------------------------- */

    private class Holder(v: View) {
        val frame: RatioFrame = v.findViewById(R.id.frame)
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val kind: TextView = v.findViewById(R.id.kind)
        val site: TextView = v.findViewById(R.id.site)
        val duration: TextView = v.findViewById(R.id.duration)
        val line: ProgressBar = v.findViewById(R.id.line)
        val name: TextView = v.findViewById(R.id.name)
        val meta: TextView = v.findViewById(R.id.meta)
        val more: Button = v.findViewById(R.id.more)
        val check: TextView = v.findViewById(R.id.check)
        var id = 0L
    }

    /**
     * Rows: the newest video alone and wide (16:9, the likeliest one to open or share next), then two
     * per row at 4:5. One break in an otherwise even grid.
     */
    private inner class SavedAdapter : BaseAdapter() {
        var items: List<DownloadStore.Entry> = emptyList()
        override fun getCount() = if (items.isEmpty()) 0 else 1 + items.size / 2 // the rest, two per row, rounded up
        override fun getItem(position: Int) = position
        override fun getItemId(position: Int) = if (position == 0) items[0].id else items[2 * position - 1].id
        override fun hasStableIds() = false
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (position == 0) 0 else 1
        override fun isEnabled(position: Int) = false // the tiles take their own taps

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            if (position == 0) {
                // Wrapped so the spacing sits outside the tile, not inside its picture.
                val box = convertView as? FrameLayout ?: FrameLayout(parent.context).apply {
                    setPadding(0, dp(4), 0, dp(12))
                    addView(tile(this).also { (it.tag as Holder).frame.ratio = 9f / 16f })
                }
                val v = box.getChildAt(0)
                bind(v.tag as Holder, items[0], wide = true)
                return box
            }
            val row = (convertView as? LinearLayout) ?: LinearLayout(parent.context).apply {
                setPadding(0, 0, 0, dp(12))
                addView(tile(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = dp(6) })
                addView(tile(this), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = dp(6) })
            }
            for (k in 0..1) {
                val cell = row.getChildAt(k)
                val i = 2 * position - 1 + k
                if (i < items.size) { cell.visibility = View.VISIBLE; bind(cell.tag as Holder, items[i], wide = false) }
                else { cell.visibility = View.INVISIBLE; (cell.tag as Holder).id = 0 }
            }
            return row
        }

        private fun tile(parent: ViewGroup): View =
            LayoutInflater.from(parent.context).inflate(R.layout.item_tile, parent, false).also { it.tag = Holder(it) }
    }

    private fun bind(h: Holder, e: DownloadStore.Entry, wide: Boolean) {
        val same = h.id == e.id
        h.id = e.id
        val title = e.savedName ?: e.spec.title
        h.name.text = title
        h.name.textSize = if (wide) 20f else 16f
        val site = Ui.siteName(e.spec.pageUrl)
        h.site.text = site
        h.site.visibility = if (site.isEmpty()) View.GONE else View.VISIBLE
        val seen = if (e.status == DownloadStore.DONE && !e.spec.photo) Watch.get(e.id) else null
        h.meta.text = when (e.status) {
            DownloadStore.DONE -> listOfNotNull(
                DateUtils.getRelativeTimeSpanString(e.created).toString(),
                if (seen?.watched == true) "Watched" else seen?.left(),
            ).joinToString(" · ")
            DownloadStore.FAILED -> "Didn't finish. Tap to try again."
            DownloadStore.CANCELLED -> "Cancelled"
            DownloadStore.QUEUED -> DownloadStore.queuePosition(e.id).let { n ->
                if (n <= 1) "Next in line" else "Waiting, number $n in line"
            }
            DownloadStore.PAUSED -> e.detail.ifEmpty { "Paused. Tap to resume." }
            else -> e.detail.ifEmpty { "Starting" }
        }
        h.frame.contentDescription = when {
            e.status == DownloadStore.DONE -> listOf((if (e.spec.photo) "View " else "Play ") + title, site, h.meta.text).filter { it.isNotEmpty() }.joinToString(", ")
            else -> "$title, ${h.meta.text}"
        }
        h.more.contentDescription = "Options for $title"
        val chosen = e.id in selected
        h.frame.isActivated = selecting && chosen
        h.check.visibility = if (selecting && canSelect(e)) View.VISIBLE else View.GONE
        h.check.setBackgroundResource(if (chosen) R.drawable.check_on else R.drawable.check_off)
        h.check.text = if (chosen) "✓" else ""
        h.more.visibility = if (selecting) View.INVISIBLE else View.VISIBLE
        if (selecting) {
            h.frame.contentDescription = "$title, " + when {
                !canSelect(e) -> "downloading, can't be selected"
                chosen -> "selected"
                else -> "not selected"
            }
        }
        h.frame.setOnClickListener { if (selecting) toggle(e) else tap(e) }
        h.frame.setOnLongClickListener {
            if (selecting) toggle(e) else if (canSelect(e)) startSelecting(e) else options(e)
            true
        }
        h.more.setOnClickListener { options(e) }

        // The red line: fills while the video downloads.
        if (e.status == DownloadStore.RUNNING || e.status == DownloadStore.QUEUED || e.status == DownloadStore.WAITING) {
            h.line.visibility = View.VISIBLE
            h.line.isIndeterminate = e.status != DownloadStore.RUNNING || e.percent < 0
            if (!h.line.isIndeterminate) h.line.setProgress(e.percent, same)
        } else if (e.status == DownloadStore.PAUSED && e.percent >= 0) {
            // Paused: the line stays where the download stopped.
            h.line.visibility = View.VISIBLE
            h.line.isIndeterminate = false
            h.line.setProgress(e.percent, false)
        } else if (seen != null && seen.fraction > 0f) {
            // After watching: how far you got, full once watched.
            h.line.visibility = View.VISIBLE
            h.line.isIndeterminate = false
            h.line.setProgress(Math.round(seen.fraction * 100), false)
        } else {
            h.line.visibility = View.GONE
        }

        h.kind.text = if (e.spec.audioOnly) "Sound" else ""
        val cached = Thumbs.cached(e.id)
        if (cached != null) {
            h.thumb.setImageBitmap(cached)
            h.kind.visibility = View.GONE
        } else {
            if (!same) h.thumb.setImageDrawable(null)
            h.kind.visibility = if (e.spec.audioOnly) View.VISIBLE else View.GONE
            if (e.status == DownloadStore.DONE || !e.spec.thumb.isNullOrBlank()) loadThumb(h, e)
        }
        h.duration.visibility = View.GONE
        if (e.status == DownloadStore.DONE && !selecting) loadDuration(h, e)
    }

    private val loading = HashSet<Long>()

    private fun loadThumb(h: Holder, e: DownloadStore.Entry) {
        val key = e.id * 10 + if (e.status == DownloadStore.DONE) 1 else 0
        if (!loading.add(key)) return
        io.execute {
            val bmp = Thumbs.load(this, e)
            main.post {
                loading.remove(key)
                if (bmp != null && h.id == e.id) {
                    h.thumb.setImageBitmap(bmp)
                    h.kind.visibility = View.GONE
                }
            }
        }
    }

    private fun loadDuration(h: Holder, e: DownloadStore.Entry) {
        io.execute {
            val ms = Thumbs.duration(this, e)
            main.post {
                if (ms != null && h.id == e.id && !selecting) {
                    h.duration.text = Ui.duration(ms)
                    h.duration.visibility = View.VISIBLE
                }
            }
        }
    }

    /* ------------------------------- helpers ------------------------------- */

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

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val ACTION_PASTE = "app.vidgrab.PASTE_LINK"
        const val ACTION_BROWSE = "app.vidgrab.BROWSE"
        const val ACTION_PLAY = "app.vidgrab.PLAY_LATEST"

        fun extractUrl(text: String): String? {
            Regex("""https?://\S+""").find(text)?.let { return it.value.trimEnd('.', ',', ')', '"', '\'') }
            // Accept "vidara.so/v/abc" typed without the scheme.
            Regex("""(?:www\.)?vidara\.[a-z]+/\S+""", RegexOption.IGNORE_CASE).find(text)?.let { return "https://" + it.value }
            return null
        }
    }
}
