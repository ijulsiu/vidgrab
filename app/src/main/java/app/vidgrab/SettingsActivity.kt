package app.vidgrab

import android.app.Activity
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
        col.addView(TextView(this).apply {
            text = "Settings"
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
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
        col.addView(switch("Save captions", "Saves the post's text and hashtags as a .txt file next to the video. You can also copy it from the Downloads screen.", Prefs.saveCaption) { Prefs.saveCaption = it })
        col.addView(switch("Save subtitles", "When a stream has subtitles, save them as .srt files next to the video, so players pick them up.", Prefs.subtitles) { Prefs.subtitles = it })

        section(col, "About", null)
        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        col.addView(note("VidGrab $version. Everything is saved to Download/VidGrab. Only download videos you have the right to keep."))

        setContentView(ScrollView(this).apply { addView(col) })
    }

    private fun section(col: LinearLayout, title: String, hint: String?) {
        col.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, dp(22), 0, dp(4))
        })
        hint?.let { col.addView(note(it)) }
    }

    private fun note(s: String) = TextView(this).apply {
        text = s
        textSize = 13f
        setTextColor(0xFFA1A1AA.toInt())
    }

    private fun radios(options: List<Pair<String, String>>, current: String, onPick: (String) -> Unit) = RadioGroup(this).apply {
        options.forEach { (value, label) ->
            addView(RadioButton(this@SettingsActivity).apply {
                id = android.view.View.generateViewId()
                text = label
                tag = value
                isChecked = value == current
                setTextColor(0xFFE4E4E7.toInt())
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
            setTextColor(0xFFE4E4E7.toInt())
            setOnCheckedChangeListener { _: CompoundButton, v: Boolean -> onChange(v) }
        })
        addView(note(hint))
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
}
