package app.vidgrab

import android.app.Activity
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Checks the project's GitHub Releases for a newer VidGrab, downloads its APK and hands it to Android's
 * installer. The release workflow publishes one release per version pushed to main.
 */
object Updater {
    /** Where releases are published. */
    const val REPO = "ijulsiu/vidgrab"
    private const val EVERY_MS = 12 * 60 * 60 * 1000L

    class Release(val version: String, val apkUrl: String, val notes: String)

    // Made on first use, so the pure parts below can be unit tested without Android.
    private val io by lazy { Executors.newSingleThreadExecutor() }
    private val main by lazy { Handler(Looper.getMainLooper()) }

    fun installedVersion(ctx: Context): String =
        runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull().orEmpty()

    /** "3.10" is newer than "3.9": compares the numbers, not the text. */
    fun isNewer(candidate: String, current: String): Boolean {
        val a = candidate.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val b = current.trimStart('v', 'V').split('.').map { it.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /** Reads GitHub's "latest release" answer: the version and its APK. */
    fun parse(json: String): Release? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val tag = o.optString("tag_name").ifEmpty { return null }
        val assets = o.optJSONArray("assets") ?: return null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("name").endsWith(".apk")) {
                return Release(tag.trimStart('v', 'V'), a.optString("browser_download_url"), o.optString("body").trim())
            }
        }
        return null
    }

    /**
     * Calls [found] on the main thread with a newer release, if there is one. Without [force] it asks GitHub at
     * most every 12 hours. [failed] runs when GitHub couldn't be asked (only useful when the user asked).
     */
    fun check(ctx: Context, force: Boolean, found: (Release?) -> Unit, failed: () -> Unit = {}) {
        val sp = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)
        if (!force && System.currentTimeMillis() - sp.getLong("update_checked", 0) < EVERY_MS) return
        val current = installedVersion(ctx)
        io.execute {
            val body = runCatching {
                val c = URL("https://api.github.com/repos/$REPO/releases/latest").openConnection() as HttpURLConnection
                c.connectTimeout = 10_000
                c.readTimeout = 10_000
                c.setRequestProperty("Accept", "application/vnd.github+json")
                c.setRequestProperty("User-Agent", "VidGrab-update-check")
                try { if (c.responseCode == 200) c.inputStream.bufferedReader().readText() else null } finally { c.disconnect() }
            }.getOrNull()
            if (body == null) { DebugLog.log("Update check: no answer from GitHub"); main.post(failed); return@execute }
            sp.edit().putLong("update_checked", System.currentTimeMillis()).apply()
            val r = parse(body)?.takeIf { isNewer(it.version, current) }
            DebugLog.log("Update check: installed $current, latest ${parse(body)?.version ?: "?"}")
            main.post { found(r) }
        }
    }

    /** Downloads the APK with Android's download manager (progress in the notification bar), then opens the installer. */
    fun download(act: Activity, r: Release) {
        val dm = act.getSystemService(DownloadManager::class.java)
        val req = DownloadManager.Request(Uri.parse(r.apkUrl))
            .setTitle("VidGrab ${r.version}")
            .setDescription("Update")
            .setMimeType(APK)
            .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE)
            .setDestinationInExternalFilesDir(act, Environment.DIRECTORY_DOWNLOADS, "VidGrab-${r.version}.apk")
        val id = dm.enqueue(req)
        Toast.makeText(act, "Downloading VidGrab ${r.version}", Toast.LENGTH_SHORT).show()
        val app = act.applicationContext
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                if (i.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1) != id) return
                runCatching { app.unregisterReceiver(this) }
                val uri = dm.getUriForDownloadedFile(id)
                if (uri == null) { Toast.makeText(app, "The update didn't download. Try again later.", Toast.LENGTH_LONG).show(); return }
                install(app, uri)
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        // The download manager is another app, so this receiver has to accept broadcasts from outside.
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") app.registerReceiver(receiver, filter)
    }

    private fun install(ctx: Context, uri: Uri) {
        if (Build.VERSION.SDK_INT >= 26 && !ctx.packageManager.canRequestPackageInstalls()) {
            // Android asks once whether VidGrab may install apps. After allowing it, tap Update again.
            Toast.makeText(ctx, "Allow VidGrab to install updates, then tap Update again", Toast.LENGTH_LONG).show()
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${ctx.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return
        }
        ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, APK)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private const val APK = "application/vnd.android.package-archive"
}
