package app.vidgrab

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Starts crash recording before any screen or service runs. */
class VidGrabApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}

/**
 * When VidGrab crashes, the error and the app's recent log are written to a private file. Next time the app opens
 * it offers to save the report to Download/VidGrab or share it. Nothing is sent anywhere by itself.
 */
object CrashLog {
    private const val FILE = "crash-report.txt"
    private const val MAX_CHARS = 120_000

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { record(app, thread.name, error) }
            previous?.uncaughtException(thread, error)
        }
    }

    /** The newest crash first; older ones are kept below it until the file gets long. */
    fun record(ctx: Context, thread: String, error: Throwable) {
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        val log = runCatching { DebugLog.report(ctx) }.getOrElse { "(debug info unavailable: ${it.javaClass.simpleName})" }
        val entry = buildString {
            appendLine("=== VidGrab crash $time (thread $thread) ===")
            appendLine(header(ctx))
            appendLine(error.stackTraceToString().take(40_000))
            appendLine("--- Recent log ---")
            appendLine(log)
            appendLine()
        }
        val f = file(ctx)
        val old = if (f.exists()) f.readText() else ""
        f.writeText((entry + old).take(MAX_CHARS))
        ctx.getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putBoolean("unseen", true).commit()
    }

    private fun header(ctx: Context): String {
        val v = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        return "VidGrab $v, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}"
    }

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    fun text(ctx: Context): String? = file(ctx).takeIf { it.exists() && it.length() > 0 }?.readText()

    fun clear(ctx: Context) {
        file(ctx).delete()
        markSeen(ctx)
    }

    fun unseen(ctx: Context) = ctx.getSharedPreferences("crash", Context.MODE_PRIVATE).getBoolean("unseen", false) && text(ctx) != null

    fun markSeen(ctx: Context) = ctx.getSharedPreferences("crash", Context.MODE_PRIVATE).edit().putBoolean("unseen", false).apply()

    /** Writes the report to Download/VidGrab as a .txt you can attach to a message. */
    fun saveToDownloads(a: Activity) {
        val report = text(a) ?: return toast(a, "No crash report to save")
        Thread {
            val result = runCatching {
                val stamp = SimpleDateFormat("yyyy-MM-dd HH-mm", Locale.US).format(Date())
                val f = PendingFile.create(a, "VidGrab crash report $stamp", "txt", "text/plain")
                f.openStream().use { it.write(report.toByteArray()) }
                f.commit()
                f.displayName
            }
            a.runOnUiThread {
                result.onSuccess { toast(a, "Saved to Download/VidGrab as $it") }
                    .onFailure { toast(a, "Couldn't save the report: ${it.message}") }
            }
        }.start()
    }

    fun share(a: Activity) {
        val report = text(a) ?: return toast(a, "No crash report to share")
        a.startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "VidGrab crash report")
                .putExtra(Intent.EXTRA_TEXT, report),
            "Send crash report",
        ))
    }

    /** Offered once after a crash, when the app opens again. */
    fun offer(a: Activity) {
        if (!unseen(a)) return
        markSeen(a)
        AlertDialog.Builder(a)
            .setTitle("VidGrab closed unexpectedly")
            .setMessage("A crash report was saved. Send it so the problem can be fixed. It has the error and VidGrab's recent log: page addresses without their query part, no logins or passwords. You can find it later in Settings > Crash reports.")
            .setPositiveButton("Save to Downloads") { _, _ -> saveToDownloads(a) }
            .setNeutralButton("Share") { _, _ -> share(a) }
            .setNegativeButton("Not now", null)
            .show()
    }

    /** Settings > Crash reports. */
    fun show(a: Activity) {
        val report = text(a) ?: return toast(a, "No crashes recorded. If VidGrab closes unexpectedly, the report shows up here.")
        val d = a.resources.displayMetrics.density
        val view = TextView(a).apply {
            text = report
            textSize = 11f
            setTextIsSelectable(true)
            typeface = Typeface.MONOSPACE
            setPadding((16 * d).toInt(), (8 * d).toInt(), (16 * d).toInt(), (8 * d).toInt())
        }
        AlertDialog.Builder(a)
            .setTitle("Crash reports")
            .setView(ScrollView(a).apply { addView(view) })
            .setPositiveButton("Save to Downloads") { _, _ -> saveToDownloads(a) }
            .setNeutralButton("Share") { _, _ -> share(a) }
            .setNegativeButton("Delete") { _, _ -> clear(a); toast(a, "Crash reports deleted") }
            .show()
    }

    private fun toast(a: Activity, s: String) = Toast.makeText(a, s, Toast.LENGTH_LONG).show()
}
