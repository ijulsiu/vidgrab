package app.vidgrab

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.MediaController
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

    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var items: List<DownloadStore.Entry> = emptyList()
    private var index = 0
    private var resumeAt = 0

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
            if (resumeAt > 0) { video.seekTo(resumeAt); resumeAt = 0 }
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            spinner.visibility = View.GONE
            playError.text = "This file can't be played here. Try Open in app."
            playError.visibility = View.VISIBLE
            true
        }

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
        video.pause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        if (::controller.isInitialized && video.isVisible() && resumeAt > 0) { video.seekTo(resumeAt); video.start(); resumeAt = 0 }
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

    private val swipe = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (abs(vy) < abs(vx) * 1.5f || abs(vy) < 800) return false
            // Over the caption, an up/down swipe scrolls it instead.
            if (e1 != null && e1.y > stage.bottom) return false
            return if (vy < 0) step(1) else step(-1)
        }
    })

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        swipe.onTouchEvent(ev)
        return super.dispatchTouchEvent(ev)
    }

    /** Keyboard and remote: page up/down move between items too. */
    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT -> step(1)
        KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS -> step(-1)
        else -> super.onKeyDown(keyCode, event)
    }

    private fun step(by: Int): Boolean {
        val next = index + by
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
        video.stopPlayback()
        playError.visibility = View.GONE
        still.setImageDrawable(null)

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
                main.post { if (items.getOrNull(index)?.id == e.id) { if (bmp != null) still.setImageBitmap(bmp) else { playError.text = "This photo can't be opened. It may have been deleted."; playError.visibility = View.VISIBLE } } }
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
        position.text = if (items.size == 1) "" else "${index + 1} of ${items.size} · swipe up for the next"
        position.contentDescription = "${index + 1} of ${items.size}"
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
    }
}
