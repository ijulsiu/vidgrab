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
import android.widget.GridView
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
    private lateinit var grid: GridView
    private lateinit var empty: View
    private lateinit var clear: Button
    private val adapter = SavedAdapter()
    private val io = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        setContentView(R.layout.activity_main)
        url = findViewById(R.id.url)
        find = findViewById(R.id.find)
        grid = findViewById(R.id.grid)
        empty = findViewById(R.id.empty)
        clear = findViewById(R.id.clear)
        grid.adapter = adapter

        findViewById<Button>(R.id.open_browser).setOnClickListener { startActivity(Intent(this, BrowserActivity::class.java)) }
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
        askPermissions()
    }

    override fun onResume() {
        super.onResume()
        DownloadStore.addListener(listener)
        render()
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
        clear.visibility = if (adapter.items.any { !it.active }) View.VISIBLE else View.GONE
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
        if (e.status == DownloadStore.DONE && uri != null) openFile(uri) else options(e)
    }

    private fun options(e: DownloadStore.Entry) {
        val uri = savedUri(e)
        val items = ArrayList<Pair<String, () -> Unit>>()
        when {
            e.active -> items += "Cancel download" to { DownloadService.cancel(this, e.id) }
            e.status == DownloadStore.DONE && uri != null -> {
                items += "Open" to { openFile(uri) }
                items += "Share" to { share(uri, e.spec.caption) }
                if (!e.spec.caption.isNullOrBlank()) items += "Caption" to { showCaption(e.spec.caption) }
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

    private fun savedUri(e: DownloadStore.Entry) = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }

    private fun openFile(uri: Uri) {
        val type = contentResolver.getType(uri) ?: "video/*"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { toast("No app can open this file, or it was deleted") }
    }

    private fun share(uri: Uri, caption: String?) {
        val type = contentResolver.getType(uri) ?: "video/*"
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!caption.isNullOrBlank()) send.putExtra(Intent.EXTRA_TEXT, caption)
        startActivity(Intent.createChooser(send, "Share video"))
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
        DownloadStore.remove(e.id)
    }

    /* -------------------------------- grid --------------------------------- */

    private class Holder(v: View) {
        val frame: View = v.findViewById(R.id.frame)
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val kind: TextView = v.findViewById(R.id.kind)
        val duration: TextView = v.findViewById(R.id.duration)
        val line: ProgressBar = v.findViewById(R.id.line)
        val name: TextView = v.findViewById(R.id.name)
        val meta: TextView = v.findViewById(R.id.meta)
        val more: Button = v.findViewById(R.id.more)
        var id = 0L
    }

    private inner class SavedAdapter : BaseAdapter() {
        var items: List<DownloadStore.Entry> = emptyList()
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = items[position].id
        override fun hasStableIds() = true

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_saved, parent, false).also { it.tag = Holder(it) }
            bind(v.tag as Holder, items[position])
            return v
        }
    }

    private fun bind(h: Holder, e: DownloadStore.Entry) {
        val same = h.id == e.id
        h.id = e.id
        val title = e.savedName ?: e.spec.title
        h.name.text = title
        val site = Ui.siteName(e.spec.pageUrl)
        h.meta.text = when (e.status) {
            DownloadStore.DONE -> listOf(site, DateUtils.getRelativeTimeSpanString(e.created).toString()).filter { it.isNotEmpty() }.joinToString(" · ")
            DownloadStore.FAILED -> "Didn't finish. Tap to try again."
            DownloadStore.CANCELLED -> "Cancelled"
            DownloadStore.QUEUED -> "Waiting to start"
            else -> e.detail.ifEmpty { "Starting" }
        }
        h.frame.contentDescription = when {
            e.status == DownloadStore.DONE -> "Play $title"
            else -> "$title, ${h.meta.text}"
        }
        h.more.contentDescription = "Options for $title"
        h.frame.setOnClickListener { tap(e) }
        h.more.setOnClickListener { options(e) }

        // The red line: fills while the video downloads.
        if (e.status == DownloadStore.RUNNING || e.status == DownloadStore.QUEUED || e.status == DownloadStore.WAITING) {
            h.line.visibility = View.VISIBLE
            h.line.isIndeterminate = e.status != DownloadStore.RUNNING || e.percent < 0
            if (!h.line.isIndeterminate) h.line.setProgress(e.percent, same)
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
        if (e.status == DownloadStore.DONE) loadDuration(h, e)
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
                if (ms != null && h.id == e.id) {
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
        fun extractUrl(text: String): String? {
            Regex("""https?://\S+""").find(text)?.let { return it.value.trimEnd('.', ',', ')', '"', '\'') }
            // Accept "vidara.so/v/abc" typed without the scheme.
            Regex("""(?:www\.)?vidara\.[a-z]+/\S+""", RegexOption.IGNORE_CASE).find(text)?.let { return "https://" + it.value }
            return null
        }
    }
}
