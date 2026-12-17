package app.vidgrab

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject

/** What to download. Kept with each history entry so a download can be retried. */
data class SubSpec(val url: String, val lang: String?, val hls: Boolean)

data class JobSpec(
    val url: String,
    val audioUrl: String?,
    val title: String,
    val pageUrl: String,
    val headers: Map<String, String>,
    val audioOnly: Boolean = false,
    val dashVideo: String? = null,
    val dashAudio: String? = null,
    val subs: List<SubSpec> = emptyList(),
    val caption: String? = null,
    /** The post's cover image, shown in the saved grid until the video's own frame is available. */
    val thumb: String? = null,
    /** A photo from a picture post: saved as is, shown as a still. */
    val photo: Boolean = false,
    /** Set for a conversion of an already saved file ([url] is then that file): see [ConvertOptions]. */
    val convert: String? = null,
    /** The saved item a conversion was made from. */
    val sourceId: Long = 0,
) {
    val isDash get() = dashVideo != null || dashAudio != null

    fun toJson(): JSONObject = JSONObject().apply {
        put("url", url); put("audioUrl", audioUrl); put("title", title); put("pageUrl", pageUrl)
        put("headers", JSONObject(headers as Map<*, *>))
        put("audioOnly", audioOnly); put("dashVideo", dashVideo); put("dashAudio", dashAudio); put("caption", caption); put("thumb", thumb); put("photo", photo)
        put("convert", convert); put("sourceId", sourceId)
        put("subs", JSONArray().apply { subs.forEach { put(JSONObject().put("url", it.url).put("lang", it.lang).put("hls", it.hls)) } })
    }

    companion object {
        fun fromJson(o: JSONObject): JobSpec {
            val h = o.optJSONObject("headers")
            val headers = HashMap<String, String>()
            h?.keys()?.forEach { k -> headers[k] = h.getString(k) }
            val subsArr = o.optJSONArray("subs") ?: JSONArray()
            val subs = (0 until subsArr.length()).map {
                val s = subsArr.getJSONObject(it)
                SubSpec(s.getString("url"), s.optStringOrNull("lang"), s.optBoolean("hls"))
            }
            return JobSpec(
                url = o.getString("url"), audioUrl = o.optStringOrNull("audioUrl"), title = o.optString("title", "video"),
                pageUrl = o.optString("pageUrl"), headers = headers, audioOnly = o.optBoolean("audioOnly"),
                dashVideo = o.optStringOrNull("dashVideo"), dashAudio = o.optStringOrNull("dashAudio"), subs = subs,
                caption = o.optStringOrNull("caption"), thumb = o.optStringOrNull("thumb"), photo = o.optBoolean("photo"),
                convert = o.optStringOrNull("convert"), sourceId = o.optLong("sourceId"),
            )
        }
    }
}

private fun JSONObject.optStringOrNull(k: String): String? = if (isNull(k) || !has(k)) null else optString(k)

/** Download history, kept between app launches, with live updates for the screens. */
object DownloadStore {
    const val QUEUED = "queued"
    const val WAITING = "waiting"
    const val RUNNING = "running"
    const val DONE = "done"
    const val FAILED = "failed"
    const val CANCELLED = "cancelled"
    /** Stopped on request; what was downloaded is kept, and Resume continues from there. */
    const val PAUSED = "paused"

    class Entry(
        val id: Long,
        val spec: JobSpec,
        val created: Long,
        @Volatile var status: String = QUEUED,
        @Volatile var detail: String = "",
        @Volatile var percent: Int = -1,
        @Volatile var savedUri: String? = null,
        @Volatile var savedName: String? = null,
        /** Subtitle files saved with the video: (language, content address). */
        @Volatile var subs: List<Pair<String, String>> = emptyList(),
        /** Place in the download queue: the waiting entry with the smallest value goes next. */
        @Volatile var order: Long = id,
    ) {
        val active get() = status == QUEUED || status == WAITING || status == RUNNING

        fun toJson(): JSONObject = JSONObject().apply {
            put("id", id); put("spec", spec.toJson()); put("created", created)
            put("status", status); put("detail", detail); put("percent", percent)
            put("savedUri", savedUri); put("savedName", savedName)
            put("subs", JSONArray().apply { subs.forEach { put(JSONObject().put("lang", it.first).put("uri", it.second)) } })
            put("order", order)
        }
    }

    private lateinit var sp: SharedPreferences
    private val entries = ArrayList<Entry>() // newest first
    private val main = Handler(Looper.getMainLooper())
    private val listeners = LinkedHashSet<() -> Unit>()
    @Volatile var latestStatus: String = ""
        private set

    @Synchronized
    fun init(ctx: Context) {
        if (::sp.isInitialized) return
        sp = ctx.applicationContext.getSharedPreferences("downloads", Context.MODE_PRIVATE)
        val arr = runCatching { JSONArray(sp.getString("entries", "[]")) }.getOrDefault(JSONArray())
        for (i in 0 until arr.length()) {
            runCatching {
                val o = arr.getJSONObject(i)
                val e = Entry(
                    o.getLong("id"), JobSpec.fromJson(o.getJSONObject("spec")), o.getLong("created"),
                    o.getString("status"), o.optString("detail"), o.optInt("percent", -1),
                    o.optStringOrNull("savedUri"), o.optStringOrNull("savedName"),
                )
                e.order = o.optLong("order", e.id)
                o.optJSONArray("subs")?.let { a ->
                    e.subs = (0 until a.length()).map { a.getJSONObject(it).let { s -> s.optString("lang") to s.getString("uri") } }
                }
                // The app was closed mid-download: those can be retried.
                if (e.active) { e.status = FAILED; e.detail = "Interrupted. Tap Retry." }
                entries += e
            }
        }
    }

    @Synchronized fun all(): List<Entry> = entries.toList()
    @Synchronized fun get(id: Long): Entry? = entries.firstOrNull { it.id == id }

    fun add(spec: JobSpec): Entry {
        val e = Entry(System.currentTimeMillis() * 10 + (Math.random() * 10).toInt(), spec, System.currentTimeMillis())
        synchronized(this) {
            entries.add(0, e)
            while (entries.size > 100) entries.removeAt(entries.lastIndex)
        }
        persist(); notifyChanged()
        return e
    }

    /** Progress-only changes are not written to disk; status changes are. */
    fun update(id: Long, status: String? = null, detail: String? = null, percent: Int? = null, savedUri: String? = null, savedName: String? = null, subs: List<Pair<String, String>>? = null) {
        val e = get(id) ?: return
        status?.let { e.status = it }
        detail?.let { e.detail = it }
        percent?.let { e.percent = it }
        savedUri?.let { e.savedUri = it }
        savedName?.let { e.savedName = it }
        subs?.let { e.subs = it }
        latestStatus = when (e.status) {
            RUNNING, WAITING -> "${if (e.spec.convert != null) "Converting" else "Downloading"} “${e.spec.title}”: ${e.detail}"
            DONE -> "✅ Saved “${e.savedName}”"
            FAILED -> "❌ “${e.spec.title}” failed: ${e.detail}"
            CANCELLED -> "Download cancelled."
            PAUSED -> "Paused “${e.spec.title}”"
            else -> latestStatus
        }
        if (status != null || savedUri != null || subs != null) persist()
        notifyChanged()
    }

    fun remove(id: Long) {
        synchronized(this) { entries.removeAll { it.id == id } }
        persist(); notifyChanged()
    }

    /* -------------------------------- queue -------------------------------- */

    /** Waiting entries, next first. */
    @Synchronized fun queue(): List<Entry> = entries.filter { it.status == QUEUED }.sortedBy { it.order }

    /** The entry to download next, or null when nothing is waiting. */
    fun nextQueued(): Entry? = queue().firstOrNull()

    /** 1 for the next one in line, 2 for the one after, ...; 0 when [id] isn't waiting. */
    fun queuePosition(id: Long): Int = queue().indexOfFirst { it.id == id } + 1

    /** Puts [id] at the back of the line, waiting. */
    fun requeue(id: Long) {
        val e = get(id) ?: return
        synchronized(this) { e.order = (entries.maxOfOrNull { it.order } ?: 0) + 1 }
        update(id, QUEUED, "Waiting in line", -1)
    }

    /** Swaps [id] with the waiting entry before it ([up]) or after it. Returns false at either end. */
    fun move(id: Long, up: Boolean): Boolean {
        val q = queue()
        val i = q.indexOfFirst { it.id == id }
        val j = if (up) i - 1 else i + 1
        if (i < 0 || j !in q.indices) return false
        synchronized(this) { val t = q[i].order; q[i].order = q[j].order; q[j].order = t }
        persist(); notifyChanged()
        return true
    }

    fun clearFinished() {
        // Paused downloads aren't finished: they stay.
        synchronized(this) { entries.removeAll { !it.active && it.status != PAUSED } }
        persist(); notifyChanged()
    }

    private fun persist() {
        val arr = JSONArray()
        all().forEach { arr.put(it.toJson()) }
        sp.edit().putString("entries", arr.toString()).apply()
    }

    fun addListener(l: () -> Unit) = synchronized(listeners) { listeners += l }
    fun removeListener(l: () -> Unit) = synchronized(listeners) { listeners -= l }

    private fun notifyChanged() {
        main.post { synchronized(listeners) { listeners.toList() }.forEach { it() } }
    }
}
