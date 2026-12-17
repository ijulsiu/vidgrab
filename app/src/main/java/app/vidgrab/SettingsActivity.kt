package app.vidgrab

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.widget.Button
import android.widget.Toast
import android.graphics.Typeface
import android.os.Bundle
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView

class SettingsActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        col.addView(TextView(this, null, 0, R.style.Title_Big).apply {
            text = "Settings"
            setPadding(dp(4), 0, 0, 0)
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })

        section(col, "Video quality", "Used when a stream offers several qualities.")
        col.addView(radios(
            listOf(Prefs.Q_ASK to "Ask me every time", Prefs.Q_BEST to "Best available",
                Prefs.Q_720 to "Up to 720p (saves space and data)", Prefs.Q_SMALLEST to "Smallest file"),
            Prefs.quality,
        ) { Prefs.quality = it })

        section(col, "File names", null)
        col.addView(radios(
            listOf(Prefs.N_TITLE to "Video title", Prefs.N_TITLE_DATE to "Video title + date", Prefs.N_CODE to "Code from the link"),
            Prefs.naming,
        ) { Prefs.naming = it })

        section(col, "Downloads", null)
        col.addView(switch("Only download on Wi-Fi", "Downloads wait until you're on Wi-Fi instead of using mobile data.", Prefs.wifiOnly) { Prefs.wifiOnly = it })
        col.addView(switch("Save captions", "Saves the post's text and hashtags as a .txt file next to the video. You can also copy it from a saved video's options.", Prefs.saveCaption) { Prefs.saveCaption = it })
        col.addView(switch("Block ads", "In Browse and while VidGrab looks for a video: stops ad servers and pop-unders, and hides sites' ad boxes, using the EasyList and EasyList Adult lists. Pop-up windows are always blocked.", Prefs.blockAds) { Prefs.blockAds = it })
        col.addView(switch("Save subtitles", "When a stream has subtitles, save them as .srt files next to the video, so players pick them up.", Prefs.subtitles) { Prefs.subtitles = it })

        section(col, "Browse", null)
        col.addView(switch("Address bar at the bottom", "Easier to reach with one hand. Takes effect the next time you open Browse.", Prefs.addressBottom) { Prefs.addressBottom = it })
        col.addView(switch("Offer copied links", "When you open VidGrab with a link on the clipboard, a card offers to save it.", Prefs.offerClipboard) { Prefs.offerClipboard = it })

        section(col, "Private DNS", "Looks up sites over encrypted DNS in Browse and in the share panel, instead of the network's DNS. Downloads still use the phone's DNS. Android's own Private DNS setting, if you use it, covers the whole phone.")
        val dnsButton = Button(this, null, 0, R.style.Btn_Plain)
        dnsButton.text = "Private DNS: ${PrivateDns.label()}"
        dnsButton.setOnClickListener { PrivateDns.choose(this) { dnsButton.text = "Private DNS: ${PrivateDns.label()}" } }
        col.addView(dnsButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) })

        section(col, "When a site doesn't work", "Shows what VidGrab saw on the last page you opened: addresses without their access codes, no cookies or passwords. Copy it into a message when you report a problem.")
        col.addView(Button(this, null, 0, R.style.Btn_Plain).apply {
            text = "Show debug info"
            setOnClickListener { showDebugInfo() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        })

        col.addView(Button(this, null, 0, R.style.Btn_Plain).apply {
            text = "Crash reports"
            setOnClickListener { CrashLog.show(this@SettingsActivity) }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        })

        section(col, "About", null)
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        col.addView(note("VidGrab $version. Everything is saved to Download/VidGrab. Only download videos you have the right to keep."))
        col.addView(Button(this, null, 0, R.style.Btn_Plain).apply {
            text = "Check for updates"
            setOnClickListener {
                text = "Checking…"
                Updater.check(this@SettingsActivity, force = true, found = { r ->
                    text = "Check for updates"
                    if (r == null) toast("You have the latest version")
                    else android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("VidGrab ${r.version} is out")
                        .setMessage(r.notes.ifBlank { "A newer version is ready." })
                        .setPositiveButton("Update") { _, _ -> Updater.download(this@SettingsActivity, r) }
                        .setNegativeButton("Later", null).show()
                }, failed = {
                    text = "Check for updates"
                    toast("Couldn't reach GitHub to check. Try again later.")
                })
            }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(8) }
        })

        // Leaves room for the status and navigation bars (Android 15 draws apps edge to edge).
        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(col) })
    }

    private fun showDebugInfo() {
        val report = DebugLog.report(this)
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
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("VidGrab debug info", report))
                Toast.makeText(this, "Copied. Paste it in your message.", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun section(col: LinearLayout, title: String, hint: String?) {
        col.addView(TextView(this, null, 0, R.style.Title_Section).apply {
            text = title
            setPadding(0, dp(24), 0, dp(4))
            if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
        })
        hint?.let { col.addView(note(it)) }
    }

    private fun note(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(getColor(R.color.text_dim))
    }

    private fun radios(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) = RadioGroup(this).apply {
        options.forEach { (value, label) ->
            addView(RadioButton(this@SettingsActivity).apply {
                id = android.view.View.generateViewId()
                text = label
                tag = value
                isChecked = value == current
                setTextColor(getColor(R.color.text))
            })
        }
        setOnCheckedChangeListener { g, checkedId -> (g.findViewById<RadioButton>(checkedId)?.tag as? String)?.let(onPick) }
    }

    @Suppress("UseSwitchCompatOrMaterialCode")
    private fun switch(label: String, hint: String, value: Boolean, onChange: (Boolean) -> Unit) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(0, dp(8), 0, dp(8))
        addView(Switch(this@SettingsActivity).apply {
            text = label
            isChecked = value
            setTextColor(getColor(R.color.text))
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> onChange(v) }
        })
        addView(note(hint))
    }

    private fun toast(s: String) = android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_LONG).show()
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
