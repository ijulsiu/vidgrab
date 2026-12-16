package app.vidgrab

import android.content.Context
import android.os.Build
import android.webkit.WebView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A short in-memory log the user can copy and send when a site doesn't work. No cookies, no tokens. */
object DebugLog {
    private val lines = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    /** The last page searched and what was found there, for the report in Settings. */
    @Volatile var lastPage: String = ""
    @Volatile var lastFound: List<String> = emptyList()

    /** Drops query strings: they often carry access tokens. */
    fun clean(url: String?): String = url?.substringBefore('?')?.substringBefore('#')?.take(160) ?: "-"

    @Synchronized
    fun log(msg: String) {
        lines.addLast("${fmt.format(Date())} $msg")
        while (lines.size > 200) lines.removeFirst()
    }

    @Synchronized
    private fun recent(n: Int) = lines.toList().takeLast(n)

    fun report(ctx: Context, pageUrl: String = lastPage, found: List<String> = lastFound): String = buildString {
        val pi = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0) }.getOrNull()
        val webView = if (Build.VERSION.SDK_INT >= 26) WebView.getCurrentWebViewPackage()?.let { "${it.packageName} ${it.versionName}" } else null
        appendLine("VidGrab ${pi?.versionName ?: "?"} debug info")
        appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
        appendLine("WebView: ${webView ?: "unknown"}")
        appendLine("Page: ${clean(pageUrl)}")
        appendLine("Found (${found.size}):")
        found.forEach { appendLine("  $it") }
        val failed = DownloadStore.all().filter { it.status == DownloadStore.FAILED }.take(5)
        if (failed.isNotEmpty()) {
            appendLine("Recent failed downloads:")
            failed.forEach { appendLine("  ${it.spec.title.take(40)}: ${it.detail}  [${clean(it.spec.url)}]") }
        }
        appendLine("Log:")
        recent(80).forEach { appendLine("  $it") }
    }
}
