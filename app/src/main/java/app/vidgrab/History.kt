package app.vidgrab

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Date

/** One page opened in Browse. */
class Visit(val url: String, var title: String, var time: Long)

/** The history list's rules, kept apart from storage so they can be tested. Newest first. */
class HistoryList(private val cap: Int = 1000) {
    val items = ArrayList<Visit>()

    /** Reopening the page you're already on (or a reload) refreshes it instead of adding a copy. */
    fun add(url: String, title: String, time: Long) {
        if (!url.startsWith("http")) return
        val top = items.firstOrNull()
        if (top != null && top.url == url) {
            top.time = time
            if (title.isNotBlank()) top.title = title
            return
        }
        items.add(0, Visit(url, title, time))
        while (items.size > cap) items.removeAt(items.lastIndex)
    }

    /** Titles arrive after the address: fill in the most recent visit to that page. */
    fun setTitle(url: String, title: String) {
        if (title.isBlank() || title.startsWith("http")) return
        items.take(5).firstOrNull { it.url == url }?.title = title
    }

    fun search(q: String): List<Visit> {
        val s = q.trim().lowercase()
        if (s.isEmpty()) return items.toList()
        return items.filter { it.title.lowercase().contains(s) || it.url.lowercase().contains(s) }
    }
}

object HistoryStore {
    private lateinit var sp: SharedPreferences
    private val list = HistoryList()
    private val main = Handler(Looper.getMainLooper())
    private val saveTask = Runnable { save() }

    @Synchronized
    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("history", Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(sp.getString("visits", "[]")) }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            list.items += Visit(o.optString("u"), o.optString("t"), o.optLong("d"))
        }
    }

    @Synchronized fun add(url: String, title: String) { list.add(url, title, System.currentTimeMillis()); later() }
    @Synchronized fun setTitle(url: String, title: String) { list.setTitle(url, title); later() }
    @Synchronized fun search(q: String): List<Visit> = list.search(q)
    @Synchronized fun remove(v: Visit) { list.items.remove(v); later() }
    @Synchronized fun clear() { list.items.clear(); later() }

    private fun later() {
        main.removeCallbacks(saveTask)
        main.postDelayed(saveTask, 1500)
    }

    @Synchronized
    private fun save() {
        val arr = JSONArray()
        list.items.forEach { arr.put(JSONObject().put("u", it.url).put("t", it.title).put("d", it.time)) }
        sp.edit().putString("visits", arr.toString()).apply()
    }
}

/** Pages you bookmarked in Browse, newest first. */
object Bookmarks {
    private lateinit var sp: SharedPreferences
    private val list = ArrayList<Visit>()

    @Synchronized
    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("bookmarks", Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(sp.getString("items", "[]")) }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { list += Visit(it.optString("u"), it.optString("t"), it.optLong("d")) }
    }

    @Synchronized fun all(): List<Visit> = list.toList()
    @Synchronized fun has(url: String) = list.any { it.url == url }

    @Synchronized
    fun add(url: String, title: String) {
        if (has(url) || !url.startsWith("http")) return
        list.add(0, Visit(url, title, System.currentTimeMillis()))
        save()
    }

    @Synchronized fun remove(url: String) { list.removeAll { it.url == url }; save() }

    @Synchronized
    fun rename(url: String, title: String) {
        val i = list.indexOfFirst { it.url == url }
        if (i < 0) return
        list[i].title = title.trim()
        save()
    }

    @Synchronized
    fun search(q: String): List<Visit> {
        val t = q.trim()
        return if (t.isEmpty()) list.toList() else list.filter { it.title.contains(t, true) || it.url.contains(t, true) }
    }

    @Synchronized fun get(url: String): Visit? = list.firstOrNull { it.url == url }

    private fun save() {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("u", it.url).put("t", it.title).put("d", it.time)) }
        sp.edit().putString("items", arr.toString()).apply()
    }
}

/**
 * Pages opened in Browse, newest first, grouped by day. Tapping one opens it in the current tab.
 * With [EXTRA_MODE] = [MODE_BOOKMARKS] it lists bookmarks instead, where a long press renames one.
 */
class HistoryActivity : Activity() {

    private val bookmarks by lazy { intent.getStringExtra(EXTRA_MODE) == MODE_BOOKMARKS }

    private lateinit var listView: ListView
    private lateinit var empty: TextView
    private lateinit var search: EditText
    private val adapter = Adapter()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        HistoryStore.init(this)
        Bookmarks.init(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(12), dp(8), 0)
        }
        header.addView(TextView(this, null, 0, R.style.Title_Big).apply {
            text = if (bookmarks) "Bookmarks" else "History"
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        if (!bookmarks) header.addView(Button(this, null, 0, R.style.Btn_Text).apply {
            text = "Clear history"
            setOnClickListener {
                AlertDialog.Builder(this@HistoryActivity)
                    .setMessage("Clear all browsing history? Logins and saved videos aren't affected.")
                    .setPositiveButton("Clear") { _, _ -> HistoryStore.clear(); refresh() }
                    .setNegativeButton("Cancel", null).show()
            }
        })
        root.addView(header)
        search = EditText(this).apply {
            hint = if (bookmarks) "Search bookmarks" else "Search history"
            setSingleLine()
            textSize = 15f
            setTextColor(getColor(R.color.text))
            setHintTextColor(getColor(R.color.text_dim))
            setBackgroundResource(R.drawable.field)
            setPadding(dp(14), 0, dp(14), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun afterTextChanged(s: Editable?) = refresh()
            })
        }
        root.addView(search, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(44)).apply { setMargins(dp(16), dp(8), dp(16), dp(8)) })
        empty = TextView(this).apply {
            textSize = 15f
            setTextColor(getColor(R.color.text_dim))
            setPadding(dp(20), dp(24), dp(20), 0)
        }
        root.addView(empty)
        listView = ListView(this).apply {
            divider = null
            adapter = this@HistoryActivity.adapter
            clipToPadding = false
            setPadding(0, 0, 0, dp(24))
        }
        root.addView(listView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
        refresh()
    }

    private fun refresh() {
        val q = search.text.toString()
        adapter.rows = if (bookmarks) Bookmarks.search(q) else rowsFor(HistoryStore.search(q))
        adapter.notifyDataSetChanged()
        val none = adapter.rows.isEmpty()
        empty.visibility = if (none) View.VISIBLE else View.GONE
        empty.text = when {
            bookmarks && q.isBlank() -> "No bookmarks yet. Tap ☆ in the address bar to bookmark the page you're on."
            bookmarks -> "No bookmark matches \"$q\"."
            q.isBlank() -> "No history yet. Pages you open in Browse appear here."
            else -> "Nothing in your history matches \"$q\"."
        }
    }

    /** Day headings ("Today", "Yesterday", a date) between the visits. */
    private fun rowsFor(visits: List<Visit>): List<Any> {
        val out = ArrayList<Any>()
        var day = ""
        visits.forEach { v ->
            val d = dayLabel(v.time)
            if (d != day) { out += d; day = d }
            out += v
        }
        return out
    }

    private fun dayLabel(t: Long): String {
        val c = Calendar.getInstance().apply { timeInMillis = t }
        val today = Calendar.getInstance()
        val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
        fun same(a: Calendar, b: Calendar) = a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return when {
            same(c, today) -> "Today"
            same(c, yesterday) -> "Yesterday"
            else -> DateUtils.formatDateTime(this, t, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_WEEKDAY)
        }
    }

    private fun open(v: Visit) {
        setResult(RESULT_OK, Intent().putExtra(EXTRA_URL, v.url))
        finish()
    }

    private inner class Adapter : BaseAdapter() {
        var rows: List<Any> = emptyList()
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is String) 0 else 1
        override fun isEnabled(position: Int) = false // rows handle their own taps

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            if (row is String) {
                val tv = (convertView as? TextView) ?: TextView(this@HistoryActivity, null, 0, R.style.Title_Section).apply {
                    textSize = 16f
                    if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
                    setPadding(dp(20), dp(16), dp(20), dp(6))
                    isFocusable = false
                }
                tv.text = row
                return tv
            }
            val v = row as Visit
            val holder = (convertView as? LinearLayout) ?: visitRow()
            val texts = holder.getChildAt(0) as LinearLayout
            val title = texts.getChildAt(0) as TextView
            val meta = texts.getChildAt(1) as TextView
            val remove = holder.getChildAt(1) as Button
            val host = Uri.parse(v.url).host?.removePrefix("www.") ?: v.url
            title.text = v.title.ifBlank { host }
            meta.text = if (bookmarks) host else "$host · ${DateFormat.getTimeFormat(this@HistoryActivity).format(Date(v.time))}"
            holder.contentDescription = "${title.text}, $host"
            holder.setOnClickListener { open(v) }
            if (bookmarks) {
                holder.setOnLongClickListener { rename(v); true }
                remove.contentDescription = "Remove bookmark ${title.text}"
                remove.setOnClickListener {
                    Bookmarks.remove(v.url); refresh()
                    Toast.makeText(this@HistoryActivity, "Bookmark removed", Toast.LENGTH_SHORT).show()
                }
            } else {
                holder.setOnLongClickListener(null)
                remove.contentDescription = "Remove ${title.text} from history"
                remove.setOnClickListener { HistoryStore.remove(v); refresh() }
            }
            return holder
        }
    }

    private fun visitRow(): LinearLayout {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(56)
            setPadding(dp(20), dp(6), dp(4), dp(6))
            isClickable = true
            isFocusable = true
            setBackgroundResource(R.drawable.btn_text)
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(TextView(this).apply {
            textSize = 15f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text))
        })
        texts.addView(TextView(this).apply {
            textSize = 12f
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setTextColor(getColor(R.color.text_dim))
        })
        row.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Button(this, null, 0, R.style.Btn_Text).apply { text = "✕"; textSize = 16f }, LinearLayout.LayoutParams(dp(48), dp(48)))
        return row
    }

    private fun rename(v: Visit) = renameBookmark(this, v.url) { refresh() }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        const val EXTRA_URL = "app.vidgrab.HISTORY_URL"
        const val EXTRA_MODE = "app.vidgrab.HISTORY_MODE"
        const val MODE_BOOKMARKS = "bookmarks"

        /** Asks for a new name for a bookmark. */
        fun renameBookmark(a: Activity, url: String, done: () -> Unit) {
            val v = Bookmarks.get(url) ?: return
            val d = a.resources.displayMetrics.density
            val field = EditText(a).apply {
                setText(v.title)
                setSelection(text.length)
                setSingleLine()
                hint = "Name"
                setTextColor(a.getColor(R.color.text))
                setHintTextColor(a.getColor(R.color.text_dim))
            }
            val box = android.widget.FrameLayout(a).apply { setPadding((20 * d).toInt(), (8 * d).toInt(), (20 * d).toInt(), 0); addView(field) }
            AlertDialog.Builder(a)
                .setTitle("Rename bookmark")
                .setView(box)
                .setPositiveButton("Save") { _, _ -> Bookmarks.rename(url, field.text.toString()); done() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }
}
