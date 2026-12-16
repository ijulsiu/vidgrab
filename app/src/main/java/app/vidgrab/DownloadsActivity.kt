package app.vidgrab

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/** Past and current downloads, with Open / Share / Retry / Cancel / Delete. */
class DownloadsActivity : Activity() {

    private lateinit var list: LinearLayout
    private val listener: () -> Unit = { render() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        val header = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(this).apply {
            text = "Downloads"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(Button(this).apply {
            text = "Clear finished"
            setOnClickListener {
                AlertDialog.Builder(this@DownloadsActivity)
                    .setMessage("Remove finished downloads from this list? Saved videos stay on your phone.")
                    .setPositiveButton("Clear") { _, _ -> DownloadStore.clearFinished() }
                    .setNegativeButton("Cancel", null).show()
            }
        })
        root.addView(header)
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(ScrollView(this).apply { addView(list) }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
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

    private fun render() {
        list.removeAllViews()
        val entries = DownloadStore.all()
        if (entries.isEmpty()) {
            list.addView(TextView(this).apply {
                text = "Nothing yet. Videos you download appear here."
                setTextColor(0xFFA1A1AA.toInt())
                setPadding(0, dp(24), 0, 0)
            })
            return
        }
        entries.forEach { list.addView(card(it)) }
    }

    private fun card(e: DownloadStore.Entry): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.card)
            setPadding(dp(14), dp(12), dp(14), dp(8))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(10) }
        }
        val icon = when (e.status) {
            DownloadStore.DONE -> "✅"
            DownloadStore.FAILED -> "❌"
            DownloadStore.CANCELLED -> "⏹"
            DownloadStore.WAITING -> "⏸"
            else -> "⬇️"
        }
        card.addView(TextView(this).apply {
            text = "$icon ${e.savedName ?: e.spec.title}${if (e.spec.audioOnly) "  ♪" else ""}"
            textSize = 15f
            setTextColor(0xFFFFFFFF.toInt())
        })
        val sub = buildString {
            append(e.detail.ifEmpty { e.status })
            append(" · ")
            append(DateUtils.getRelativeTimeSpanString(e.created))
            Uri.parse(e.spec.pageUrl).host?.let { append(" · ").append(it.removePrefix("www.")) }
        }
        card.addView(TextView(this).apply {
            text = sub
            textSize = 12f
            setTextColor(0xFFA1A1AA.toInt())
        })
        if (e.status == DownloadStore.RUNNING) {
            card.addView(ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                isIndeterminate = e.percent < 0
                max = 100
                progress = e.percent.coerceAtLeast(0)
            })
        }
        val buttons = LinearLayout(this).apply { gravity = Gravity.END }
        fun button(label: String, action: () -> Unit) = buttons.addView(Button(this, null, android.R.attr.borderlessButtonStyle).apply {
            text = label
            textSize = 13f
            setOnClickListener { action() }
        })
        val uri = e.savedUri?.takeIf { it.isNotEmpty() }?.let { Uri.parse(it) }
        when {
            e.active -> button("Cancel") { DownloadService.cancel(this, e.id) }
            e.status == DownloadStore.DONE && uri != null -> {
                button("Open") { open(uri) }
                if (!e.spec.caption.isNullOrBlank()) button("Caption") { showCaption(e.spec.caption) }
                button("Share") { share(uri, e.spec.caption) }
                button("Delete") { delete(e, uri) }
            }
            else -> {
                button("Retry") { DownloadService.start(this, e.id) }
                button("Remove") { DownloadStore.remove(e.id) }
            }
        }
        card.addView(buttons)
        return card
    }

    private fun open(uri: Uri) {
        val type = contentResolver.getType(uri) ?: "video/*"
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
        }.onFailure { toast("No app can open this file, or it was deleted") }
    }

    private fun showCaption(caption: String) {
        val text = TextView(this).apply {
            this.text = caption
            setTextIsSelectable(true)
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        AlertDialog.Builder(this)
            .setTitle("Caption")
            .setView(ScrollView(this).apply { addView(text) })
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(android.content.ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Caption", caption))
                toast("Caption copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun share(uri: Uri, caption: String?) {
        val type = contentResolver.getType(uri) ?: "video/*"
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!caption.isNullOrBlank()) send.putExtra(Intent.EXTRA_TEXT, caption)
        startActivity(Intent.createChooser(send, "Share video"))
    }

    private fun delete(e: DownloadStore.Entry, uri: Uri) {
        AlertDialog.Builder(this)
            .setTitle("Delete this video?")
            .setMessage("“${e.savedName}” will be deleted from your phone.")
            .setPositiveButton("Delete") { _, _ ->
                val ok = runCatching { contentResolver.delete(uri, null, null) > 0 }.getOrDefault(false)
                DownloadStore.remove(e.id)
                toast(if (ok) "Deleted" else "Removed from the list. Delete the file in your gallery if it's still there.")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
