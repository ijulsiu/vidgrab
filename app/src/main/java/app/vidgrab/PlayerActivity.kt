package app.vidgrab

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Environment
import android.provider.MediaStore
import android.text.Html
import android.text.format.DateUtils
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.MediaController
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * Plays saved videos (and shows saved photos) in VidGrab, newest first like the library, with the caption
 * underneath. Swipe up for the next item, down for the previous one.
 */
class PlayerActivity : Activity() {

    private lateinit var video: VideoView
    private lateinit var still: ImageView
    private lateinit var spinner: ProgressBar
    private lateinit var playError: TextView
    private lateinit var position: TextView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var captionView: TextView
    private lateinit var captionScroll: ScrollView
    private lateinit var copyCaption: Button
    private lateinit var stage: View
    private lateinit var controller: MediaController
    private lateinit var cc: Button
    private lateinit var subtitleView: TextView
    private lateinit var timingBar: View
    private lateinit var offsetLabel: TextView
    private lateinit var errorBox: View
    private lateinit var convertButton: Button
    private lateinit var playerPrefs: SharedPreferences
    private lateinit var gestureLabel: TextView
    private lateinit var startOver: Button
    /** The video item on screen has loaded, so its position and length can be read. */
    private var prepared = false

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var items: List<DownloadStore.Entry> = emptyList()
    private var index = 0
    private var resumeAt = 0

    /** A subtitle file that can be shown over the current video. */
    private class Track(val label: String, val uri: String)
    private var tracks: List<Track> = emptyList()
    private var cues: List<Subtitles.Cue> = emptyList()
    private var activeTrack: String? = null
    private var subOffset = 0L
    private var shownCue: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        DownloadStore.init(this)
        setContentView(R.layout.activity_player)
        video = findViewById(R.id.video)
        still = findViewById(R.id.still)
        spinner = findViewById(R.id.spinner)
        playError = findViewById(R.id.play_error)
        position = findViewById(R.id.position)
        title = findViewById(R.id.title)
        meta = findViewById(R.id.meta)
        captionView = findViewById(R.id.caption)
        captionScroll = findViewById(R.id.caption_scroll)
        copyCaption = findViewById(R.id.copy_caption)
        stage = findViewById(R.id.stage)
        cc = findViewById(R.id.cc)
        subtitleView = findViewById(R.id.subtitle)
        timingBar = findViewById(R.id.sub_timing)
        offsetLabel = findViewById(R.id.sub_offset)
        errorBox = findViewById(R.id.play_error_box)
        convertButton = findViewById(R.id.convert)
        playerPrefs = getSharedPreferences("player", Context.MODE_PRIVATE)
        gestureLabel = findViewById(R.id.gesture_label)
        startOver = findViewById(R.id.start_over)
        Watch.init(this)

        items = playable()
        val id = intent.getLongExtra(EXTRA_ID, 0)
        index = items.indexOfFirst { it.id == id }.coerceAtLeast(0)
        if (items.isEmpty()) { finish(); return }
        savedInstanceState?.let { index = it.getInt("index", index).coerceIn(0, items.lastIndex); resumeAt = it.getInt("at") }

        controller = MediaController(this)
        controller.setAnchorView(stage)
        video.setMediaController(controller)
        video.setOnPreparedListener { mp ->
            spinner.visibility = View.GONE
            mp.isLooping = true
            prepared = true
            if (resumeAt > 0) { video.seekTo(resumeAt); resumeAt = 0 }
            else offerResume(mp.duration.toLong())
            video.start()
            main.removeCallbacks(watchTick)
            main.postDelayed(watchTick, 1000)
        }
        video.setOnErrorListener { _, _, _ ->
            spinner.visibility = View.GONE
            playError.text = "This file can't be played here. Converting it to MP4 usually fixes that, or try Open in app."
            findViewById<View>(R.id.play_fix).visibility = View.VISIBLE
            errorBox.visibility = View.VISIBLE
            true
        }
        startOver.setOnClickListener {
            video.seekTo(0)
            startOver.visibility = View.GONE
            items.getOrNull(index)?.let { Watch.save(it.id, 0, video.duration.toLong()) }
        }
        findViewById<Button>(R.id.play_fix).setOnClickListener { ConvertDialog.show(this, items[index]) }
        convertButton.setOnClickListener { ConvertDialog.show(this, items[index]) }
        cc.setOnClickListener { subtitleMenu() }
        findViewById<Button>(R.id.sub_earlier).setOnClickListener { nudge(-500) }
        findViewById<Button>(R.id.sub_later).setOnClickListener { nudge(500) }
        findViewById<Button>(R.id.sub_done).setOnClickListener { timingBar.visibility = View.GONE }

        findViewById<Button>(R.id.back).setOnClickListener { finish() }
        findViewById<Button>(R.id.open_with).setOnClickListener { openWith() }
        findViewById<Button>(R.id.share).setOnClickListener { share() }
        copyCaption.setOnClickListener {
            val c = items[index].spec.caption ?: return@setOnClickListener
            getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Caption", c))
            if (Build.VERSION.SDK_INT < 33) Toast.makeText(this, "Caption copied", Toast.LENGTH_SHORT).show()
        }
        show(0)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("index", index)
        outState.putInt("at", video.currentPosition)
    }

    override fun onPause() {
        resumeAt = video.currentPosition
        rememberPosition()
        video.pause()
        main.removeCallbacks(subtitleTick)
        main.removeCallbacks(watchTick)
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized && video.isVisible() && resumeAt > 0) { video.seekTo(resumeAt); video.start(); resumeAt = 0 }
        if (prepared) { main.removeCallbacks(watchTick); main.postDelayed(watchTick, 1000) }
        if (cues.isNotEmpty()) { main.removeCallbacks(subtitleTick); main.post(subtitleTick) }
    }

    override fun onDestroy() {
        io.shutdownNow()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun View.isVisible() = visibility == View.VISIBLE

    /** Saved items that still have a file, in library order. */
    private fun playable() = DownloadStore.all().filter { it.status == DownloadStore.DONE && !it.savedUri.isNullOrEmpty() }

    /* --------------------------- moving through ---------------------------- */

    // Lazy: a GestureDetector reads the screen's settings, which exist only once the activity is attached.
    private val swipe by lazy { GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (abs(vy) < abs(vx) * 1.5f || abs(vy) < 800) return false
            // Over the caption, an up/down swipe scrolls it instead.
            if (e1 != null && e1.y > stage.bottom) return false
            // The sides of a video are for brightness and volume; next and previous are swiped in the middle.
            if (zone != 0 && videoShown()) return false
            return if (vy < 0) step(1) else step(-1)
        }

        /** Double-tap: left side back 10 seconds, right side ahead 10, middle pauses or plays. */
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (!videoShown() || !prepared) return false
            val r = stageRect()
            if (!r.contains(e.rawX.toInt(), e.rawY.toInt())) return false
            val fx = (e.rawX - r.left) / r.width()
            when {
                fx < 0.4f -> skip(-10_000)
                fx > 0.6f -> skip(10_000)
                else -> if (video.isPlaying) { video.pause(); label("Paused") } else { video.start(); label("Playing") }
            }
            return true
        }
    }) }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (sideGesture(ev)) return true
        swipe.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    /* ------------------------------- gestures ------------------------------ */

    /** Where the current touch began on the video: -1 left side (brightness), 1 right side (volume), 0 elsewhere. */
    private var zone = 0
    private var adjusting = false
    private var downY = 0f
    private var downX = 0f
    private var startLevel = 0f
    private val slop by lazy { android.view.ViewConfiguration.get(this).scaledTouchSlop }

    private fun videoShown() = items.getOrNull(index)?.spec?.photo == false && video.isVisible()

    private fun stageRect() = android.graphics.Rect().also { stage.getGlobalVisibleRect(it) }

    /** Up and down drags on the left third set the brightness, on the right third the volume. */
    private fun sideGesture(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                adjusting = false
                downX = ev.rawX
                downY = ev.rawY
                val r = stageRect()
                zone = if (!videoShown() || !r.contains(ev.rawX.toInt(), ev.rawY.toInt()) || r.width() == 0) 0 else {
                    val fx = (ev.rawX - r.left) / r.width()
                    if (fx < 0.35f) -1 else if (fx > 0.65f) 1 else 0
                }
                return false
            }
            MotionEvent.ACTION_MOVE -> {
                if (zone == 0) return false
                if (!adjusting) {
                    val dy = ev.rawY - downY
                    if (abs(dy) < slop * 2 || abs(dy) < abs(ev.rawX - downX) * 1.5f) return false
                    adjusting = true
                    downY = ev.rawY
                    startLevel = if (zone < 0) brightness() else volume()
                    // Let the video and the swipe detector know this touch is ours now.
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    swipe.onTouchEvent(cancel)
                    super.dispatchTouchEvent(cancel)
                    cancel.recycle()
                }
                val h = stageRect().height().coerceAtLeast(1)
                val level = (startLevel - (ev.rawY - downY) / h).coerceIn(0f, 1f)
                if (zone < 0) setBrightness(level) else setVolume(level)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (!adjusting) return false
                adjusting = false
                hideLabelSoon()
                return true
            }
        }
        return adjusting
    }

    private fun brightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0) return b
        return runCatching { android.provider.Settings.System.getInt(contentResolver, android.provider.Settings.System.SCREEN_BRIGHTNESS) / 255f }
            .getOrDefault(0.5f)
    }

    private fun setBrightness(v: Float) {
        window.attributes = window.attributes.apply { screenBrightness = v.coerceAtLeast(0.01f) }
        label("Brightness ${Math.round(v * 100)}%", keep = true)
    }

    private val audio by lazy { getSystemService(android.media.AudioManager::class.java) }

    private fun volume(): Float {
        val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / max
    }

    private fun setVolume(v: Float) {
        val max = audio.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
        val step = Math.round(v * max)
        if (step != audio.getStreamVolume(android.media.AudioManager.STREAM_MUSIC)) {
            audio.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, step, 0)
        }
        label(if (step == 0) "Muted" else "Volume ${Math.round(step * 100f / max.coerceAtLeast(1))}%", keep = true)
    }

    /** Running total while double-taps keep coming, so three taps read "+30 s". */
    private var skipTotal = 0L
    private var lastSkip = 0L

    private fun skip(by: Long) {
        val now = android.os.SystemClock.uptimeMillis()
        skipTotal = if (now - lastSkip < 1200 && (skipTotal > 0) == (by > 0)) skipTotal + by else by
        lastSkip = now
        val dur = video.duration.toLong()
        val to = (video.currentPosition + by).coerceIn(0, if (dur > 1000) dur - 500 else Long.MAX_VALUE)
        video.seekTo(to.toInt())
        label((if (skipTotal > 0) "+" else "−") + "${abs(skipTotal) / 1000} s")
    }

    private val hideLabel = Runnable { gestureLabel.visibility = View.GONE }

    /** Shows [text] in the middle of the video; it fades after a moment unless [keep] (a drag still going on). */
    private fun label(text: String, keep: Boolean = false) {
        gestureLabel.text = text
        gestureLabel.visibility = View.VISIBLE
        main.removeCallbacks(hideLabel)
        if (!keep) main.postDelayed(hideLabel, 800)
    }

    private fun hideLabelSoon() {
        main.removeCallbacks(hideLabel)
        main.postDelayed(hideLabel, 600)
    }

    /* ------------------------------ resuming ------------------------------- */

    /** Saves where the current video is, so it opens there next time; marks it watched near the end. */
    private fun rememberPosition() {
        val e = items.getOrNull(index) ?: return
        if (!prepared || e.spec.photo) return
        val dur = video.duration.toLong()
        if (dur > 0) Watch.save(e.id, video.currentPosition.toLong(), dur)
    }

    /** Every second while playing: counts a video as watched once 90% of it has played (they loop). */
    private val watchTick = object : Runnable {
        override fun run() {
            val e = items.getOrNull(index) ?: return
            if (!prepared || e.spec.photo) return
            val dur = video.duration.toLong()
            if (dur > 0 && video.currentPosition >= dur * 9 / 10 && !Watch.get(e.id).watched) Watch.save(e.id, video.currentPosition.toLong(), dur)
            main.postDelayed(this, 1000)
        }
    }

    /** Opens a long video where you stopped last time, with a way back to the start. */
    private fun offerResume(duration: Long) {
        val e = items.getOrNull(index) ?: return
        val saved = Watch.get(e.id)
        if (saved.watched || saved.position < Watch.MIN_RESUME || duration < Watch.MIN_LENGTH || saved.position >= duration) return
        video.seekTo(saved.position.toInt())
        startOver.text = "Resumed at ${Ui.duration(saved.position)} · Start over"
        startOver.visibility = View.VISIBLE
        main.removeCallbacks(hideStartOver)
        main.postDelayed(hideStartOver, 6000)
    }

    private val hideStartOver = Runnable { startOver.visibility = View.GONE }

    /** Keyboard and remote: page up/down move between items too. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> step(1)
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> step(-1)
        KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { if (videoShown() && prepared) skip(10_000); true }
        KeyEvent.KEYCODE_MEDIA_REWIND -> { if (videoShown() && prepared) skip(-10_000); true }
        else -> super.onKeyDown(keyCode, event)
    }

    private fun step(by: Int): Boolean {
        val next = index + by
        if (next in items.indices) rememberPosition()
        if (next !in items.indices) {
            Toast.makeText(this, if (by > 0) "That's the last one" else "That's the newest one", Toast.LENGTH_SHORT).show()
            return true
        }
        index = next
        show(by)
        return true
    }

    /** Shows item [index]. The stage slides in from the side you swiped toward, so you can tell which way you went. */
    private fun show(direction: Int) {
        val e = items[index]
        val uri = Uri.parse(e.savedUri)
        controller.hide()
        main.removeCallbacks(watchTick)
        main.removeCallbacks(hideStartOver)
        startOver.visibility = View.GONE
        gestureLabel.visibility = View.GONE
        prepared = false
        video.stopPlayback()
        errorBox.visibility = View.GONE
        still.setImageDrawable(null)
        clearSubtitles()
        timingBar.visibility = View.GONE
        cc.visibility = View.GONE
        convertButton.visibility = if (e.spec.photo) View.GONE else View.VISIBLE

        if (direction != 0) {
            stage.translationY = direction * stage.height * 0.15f
            stage.alpha = 0.4f
            stage.animate().translationY(0f).alpha(1f).setDuration(160).start()
        }

        if (e.spec.photo) {
            video.visibility = View.GONE
            spinner.visibility = View.GONE
            io.execute {
                val bmp = runCatching {
                    contentResolver.openInputStream(uri)?.use { android.graphics.BitmapFactory.decodeStream(it) }
                }.getOrNull()
                main.post {
                    if (items.getOrNull(index)?.id == e.id) {
                        if (bmp != null) still.setImageBitmap(bmp)
                        else {
                            playError.text = "This photo can't be opened. It may have been deleted."
                            findViewById<View>(R.id.play_fix).visibility = View.GONE
                            errorBox.visibility = View.VISIBLE
                        }
                    }
                }
            }
        } else {
            video.visibility = View.VISIBLE
            spinner.visibility = View.VISIBLE
            // Sound-only files show their cover behind the controls.
            if (e.spec.audioOnly) io.execute {
                val bmp = Thumbs.load(this, e)
                main.post { if (items.getOrNull(index)?.id == e.id && bmp != null) still.setImageBitmap(bmp) }
            }
            video.setVideoURI(uri)
            video.requestFocus()
            if (!e.spec.audioOnly) findTracks(e)
        }

        val name = e.savedName ?: e.spec.title
        title.text = name
        meta.text = listOf(Ui.siteName(e.spec.pageUrl), DateUtils.getRelativeTimeSpanString(e.created).toString())
            .filter { it.isNotEmpty() }.joinToString(" · ")
        val cap = e.spec.caption
        captionView.text = cap.orEmpty()
        captionScroll.visibility = if (cap.isNullOrBlank()) View.GONE else View.VISIBLE
        captionScroll.scrollTo(0, 0)
        copyCaption.visibility = if (cap.isNullOrBlank()) View.GONE else View.VISIBLE
        // Keep a long caption from taking over the screen.
        captionScroll.layoutParams = captionScroll.layoutParams.apply {
            height = if ((cap?.length ?: 0) > 280) (resources.displayMetrics.heightPixels * 0.22f).toInt() else android.view.ViewGroup.LayoutParams.WRAP_CONTENT
        }
        position.text = if (items.size == 1) "" else "${index + 1} of ${items.size} · swipe up in the middle for the next"
        position.contentDescription = "${index + 1} of ${items.size}"
    }

    /* ------------------------------ subtitles ------------------------------ */

    /** Shows the cue for the current playback position, about ten times a second. */
    private val subtitleTick = object : Runnable {
        override fun run() {
            if (cues.isEmpty()) return
            val text = Subtitles.at(cues, video.currentPosition - subOffset)
            if (text != shownCue) {
                shownCue = text
                if (text == null) subtitleView.visibility = View.GONE
                else {
                    subtitleView.text = Html.fromHtml(Subtitles.html(text), Html.FROM_HTML_MODE_LEGACY)
                    subtitleView.visibility = View.VISIBLE
                }
            }
            main.postDelayed(this, 100)
        }
    }

    private fun clearSubtitles() {
        main.removeCallbacks(subtitleTick)
        cues = emptyList()
        tracks = emptyList()
        activeTrack = null
        shownCue = null
        subtitleView.visibility = View.GONE
        cc.setTextColor(getColor(R.color.text_dim))
        cc.contentDescription = "Subtitles, off"
    }

    /** Subtitles saved with the video, ones found next to it in Download/VidGrab, and a file you picked. */
    private fun findTracks(e: DownloadStore.Entry) {
        io.execute {
            val found = LinkedHashMap<String, Track>()
            e.subs.forEach { (lang, uri) -> found[uri] = Track(langName(lang), uri) }
            if (found.isEmpty()) besideVideo(e).forEach { found.putIfAbsent(it.uri, it) }
            playerPrefs.getString("pick_${e.id}", null)?.let { found.putIfAbsent(it, Track(pickedName(it), it)) }
            val list = found.values.toList()
            main.post {
                if (items.getOrNull(index)?.id != e.id) return@post
                tracks = list
                cc.visibility = View.VISIBLE
                subOffset = playerPrefs.getLong("offset_${e.id}", 0)
                val chosen = playerPrefs.getString("sub_${e.id}", null)
                val start = when {
                    chosen == "off" -> null
                    chosen != null && list.any { it.uri == chosen } -> chosen
                    else -> preferred(list)?.uri
                }
                if (start != null) load(e.id, start, announce = false)
            }
        }
    }

    /** Older saves didn't record their subtitles: look for "<name>.<lang>.srt" beside the video. */
    private fun besideVideo(e: DownloadStore.Entry): List<Track> = runCatching {
        val base = (e.savedName ?: return emptyList()).substringBeforeLast('.')
        val out = ArrayList<Track>()
        if (Build.VERSION.SDK_INT >= 29) {
            val coll = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            contentResolver.query(
                coll, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf("$base.%.srt", "%VidGrab%"), null,
            )?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1)
                    if (!name.startsWith("$base.")) continue
                    out += Track(langName(name.removePrefix("$base.").removeSuffix(".srt")), ContentUris.withAppendedId(coll, c.getLong(0)).toString())
                }
            }
        } else {
            @Suppress("DEPRECATION")
            val dir = java.io.File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "VidGrab")
            dir.listFiles { f -> f.name.startsWith("$base.") && f.name.endsWith(".srt") }?.forEach { f ->
                out += Track(langName(f.name.removePrefix("$base.").removeSuffix(".srt")), Uri.fromFile(f).toString())
            }
        }
        out
    }.getOrDefault(emptyList())

    /** "en" -> "English"; anything else is shown as it is. */
    private fun langName(code: String): String {
        val c = code.trim()
        if (c.length in 2..3 && c.all { it.isLetter() }) {
            val name = java.util.Locale(c).getDisplayLanguage(java.util.Locale.getDefault())
            if (name.isNotBlank() && !name.equals(c, true)) return name
        }
        return c.ifEmpty { "Subtitles" }
    }

    private fun pickedName(uri: String): String = runCatching {
        contentResolver.query(Uri.parse(uri), arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
    }.getOrNull() ?: "Your subtitle file"

    /** The phone's language if there's a track in it, otherwise the first track. */
    private fun preferred(list: List<Track>): Track? {
        val lang = java.util.Locale.getDefault()
        return list.firstOrNull { it.label.equals(lang.getDisplayLanguage(lang), true) || it.label.equals(lang.displayLanguage, true) }
            ?: list.firstOrNull()
    }

    private fun load(id: Long, uri: String, announce: Boolean) {
        io.execute {
            val parsed = runCatching {
                val bytes = contentResolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() } ?: ByteArray(0)
                Subtitles.parse(Subtitles.decode(bytes)).sortedBy { it.start }
            }.getOrDefault(emptyList())
            main.post {
                if (items.getOrNull(index)?.id != id) return@post
                if (parsed.isEmpty()) {
                    if (announce) Toast.makeText(this, "No subtitles found in that file. Pick an .srt or .vtt file.", Toast.LENGTH_LONG).show()
                    return@post
                }
                cues = parsed
                activeTrack = uri
                shownCue = null
                cc.setTextColor(getColor(R.color.line_red))
                cc.contentDescription = "Subtitles, on"
                main.removeCallbacks(subtitleTick)
                main.post(subtitleTick)
                if (announce) Toast.makeText(this, "Subtitles on", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun subtitleOff() {
        main.removeCallbacks(subtitleTick)
        cues = emptyList()
        activeTrack = null
        shownCue = null
        subtitleView.visibility = View.GONE
        timingBar.visibility = View.GONE
        cc.setTextColor(getColor(R.color.text_dim))
        cc.contentDescription = "Subtitles, off"
    }

    private fun subtitleMenu() {
        val id = items[index].id
        val menu = PopupMenu(this, cc)
        menu.menu.add(1, 0, 0, "Off")
        tracks.forEachIndexed { i, t -> menu.menu.add(1, i + 1, i + 1, t.label) }
        menu.menu.setGroupCheckable(1, true, true)
        menu.menu.findItem(0).isChecked = activeTrack == null
        tracks.forEachIndexed { i, t -> if (t.uri == activeTrack) menu.menu.findItem(i + 1).isChecked = true }
        menu.menu.add(2, 100, 100, "Load subtitle file…")
        if (activeTrack != null) menu.menu.add(2, 101, 101, "Adjust timing")
        menu.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                0 -> { subtitleOff(); playerPrefs.edit().putString("sub_$id", "off").apply() }
                100 -> pickFile()
                101 -> { showOffset(); timingBar.visibility = View.VISIBLE }
                else -> tracks.getOrNull(item.itemId - 1)?.let { t ->
                    playerPrefs.edit().putString("sub_$id", t.uri).apply()
                    load(id, t.uri, announce = true)
                }
            }
            true
        }
        menu.show()
    }

    private fun pickFile() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/x-subrip", "text/vtt", "text/plain", "application/octet-stream", "text/*"))
        runCatching { startActivityForResult(i, REQ_SUBTITLE) }
            .onFailure { Toast.makeText(this, "No file picker is available on this phone", Toast.LENGTH_LONG).show() }
    }

    @Deprecated("Activity result API needs AndroidX; this app uses the framework Activity.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_SUBTITLE || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val id = items.getOrNull(index)?.id ?: return
        val s = uri.toString()
        playerPrefs.edit().putString("pick_$id", s).putString("sub_$id", s).apply()
        if (tracks.none { it.uri == s }) tracks = tracks + Track(pickedName(s), s)
        load(id, s, announce = true)
    }

    private fun nudge(by: Long) {
        subOffset += by
        playerPrefs.edit().putLong("offset_${items[index].id}", subOffset).apply()
        shownCue = null
        showOffset()
    }

    private fun showOffset() {
        offsetLabel.text = if (subOffset == 0L) "0 s" else String.format(java.util.Locale.US, "%+.1f s", subOffset / 1000.0)
    }

    /* ------------------------------ actions -------------------------------- */

    private fun openWith() {
        val uri = Uri.parse(items[index].savedUri)
        val type = contentResolver.getType(uri) ?: if (items[index].spec.photo) "image/*" else "video/*"
        runCatching { startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, type).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)) }
            .onFailure { Toast.makeText(this, "No app can open this file, or it was deleted", Toast.LENGTH_LONG).show() }
    }

    private fun share() {
        val e = items[index]
        val uri = Uri.parse(e.savedUri)
        val type = contentResolver.getType(uri) ?: if (e.spec.photo) "image/*" else "video/*"
        val send = Intent(Intent.ACTION_SEND).setType(type).putExtra(Intent.EXTRA_STREAM, uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (!e.spec.caption.isNullOrBlank()) send.putExtra(Intent.EXTRA_TEXT, e.spec.caption)
        startActivity(Intent.createChooser(send, "Share"))
    }

    companion object {
        const val EXTRA_ID = "app.vidgrab.PLAY_ID"
        private const val REQ_SUBTITLE = 3
    }
}
