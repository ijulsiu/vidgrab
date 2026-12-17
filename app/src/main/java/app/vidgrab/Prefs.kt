package app.vidgrab

import android.content.Context
import android.content.SharedPreferences
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** User settings. */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        if (!::sp.isInitialized) sp = ctx.applicationContext.getSharedPreferences("settings", Context.MODE_PRIVATE)
    }

    const val Q_ASK = "ask"
    const val Q_BEST = "best"
    const val Q_720 = "720"
    const val Q_SMALLEST = "smallest"

    const val N_TITLE = "title"
    const val N_TITLE_DATE = "title_date"
    const val N_CODE = "code"

    /**
     * Sites the browser visits as a plain Android WebView (the identity other downloader apps send) instead of as
     * Chrome, because they sent out-of-date pages to Chrome. Added and removed automatically; see BrowserActivity.
     */
    var plainAgentSites: Set<String>
        get() = sp.getStringSet("plain_agent_sites", emptySet())?.toSet() ?: emptySet()
        set(v) = sp.edit().putStringSet("plain_agent_sites", v).apply()

    var quality: String
        get() = sp.getString("quality", Q_ASK) ?: Q_ASK
        set(v) = sp.edit().putString("quality", v).apply()

    var wifiOnly: Boolean
        get() = sp.getBoolean("wifi_only", false)
        set(v) = sp.edit().putBoolean("wifi_only", v).apply()

    var subtitles: Boolean
        get() = sp.getBoolean("subtitles", true)
        set(v) = sp.edit().putBoolean("subtitles", v).apply()

    var saveCaption: Boolean
        get() = sp.getBoolean("save_caption", true)
        set(v) = sp.edit().putBoolean("save_caption", v).apply()

    var blockAds: Boolean
        get() = sp.getBoolean("block_ads", true)
        set(v) = sp.edit().putBoolean("block_ads", v).apply()

    /** Private DNS for the app's web views: "off", a provider id, or "custom" with [dnsCustom]. */
    var dns: String
        get() = sp.getString("dns", "off") ?: "off"
        set(v) = sp.edit().putString("dns", v).apply()

    var dnsCustom: String
        get() = sp.getString("dns_custom", "") ?: ""
        set(v) = sp.edit().putString("dns_custom", v).apply()

    /** Open browser tabs (JSON) and which one is in front. */
    var tabs: String
        get() = sp.getString("tabs", "") ?: ""
        set(v) = sp.edit().putString("tabs", v).apply()

    /** Browse's address bar at the bottom of the screen, for one-handed use. */
    var addressBottom: Boolean
        get() = sp.getBoolean("address_bottom", false)
        set(v) = sp.edit().putBoolean("address_bottom", v).apply()

    /** Offer a link copied in another app when VidGrab opens. */
    var offerClipboard: Boolean
        get() = sp.getBoolean("offer_clipboard", true)
        set(v) = sp.edit().putBoolean("offer_clipboard", v).apply()

    /** When the last copied link was offered (clipboard timestamp), so the same one isn't offered twice. */
    var clipboardSeen: Long
        get() = sp.getLong("clipboard_seen", 0)
        set(v) = sp.edit().putLong("clipboard_seen", v).apply()

    var naming: String
        get() = sp.getString("naming", N_TITLE) ?: N_TITLE
        set(v) = sp.edit().putString("naming", v).apply()

    /**
     * Picks an option per the quality setting. [heights] are sorted best first.
     * Returns null when the user wants to be asked.
     */
    fun pick(heights: List<Int>, forSound: Boolean = false): Int? {
        if (heights.isEmpty()) return null
        if (forSound) return heights.lastIndex // sound only: the smallest stream carries the same sound
        return when (quality) {
            Q_BEST -> 0
            Q_SMALLEST -> heights.lastIndex
            Q_720 -> heights.indexOfFirst { it in 1..720 }.takeIf { it >= 0 } ?: heights.lastIndex
            else -> if (heights.size == 1) 0 else null
        }
    }

    fun fileName(title: String, linkCode: String): String = when (naming) {
        N_CODE -> linkCode
        N_TITLE_DATE -> "$title ${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())}"
        else -> title
    }
}
