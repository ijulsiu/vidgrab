package app.vidgrab

import android.content.Intent
import org.robolectric.RuntimeEnvironment
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Opens each screen for real, so a screen that crashes on start fails the build instead of reaching a phone. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ScreenSmokeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    private fun savedVideo(): Long {
        DownloadStore.init(ctx)
        val e = DownloadStore.add(JobSpec("https://example.test/v.mp4", null, "Falafel", "https://www.tiktok.com/@a/video/1", emptyMap(),
            caption = "Soak the chickpeas overnight"))
        DownloadStore.update(e.id, DownloadStore.DONE, "Saved", 100, savedUri = "content://media/external/video/media/1", savedName = "Falafel.mp4")
        return e.id
    }

    @Test fun playerOpensAVideo() {
        val id = savedVideo()
        val intent = Intent(ctx, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_ID, id)
        val a = Robolectric.buildActivity(PlayerActivity::class.java, intent).setup().get()
        assertFalse(a.isFinishing)
        // Swiping uses the gesture detector that used to crash the screen on start.
        val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 100f, 100f, 0)
        a.dispatchTouchEvent(down)
    }

    @Test fun libraryOpens() {
        savedVideo()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        assertFalse(a.isFinishing)
    }

    @Test fun librarySelectsAndRemovesSeveral() {
        DownloadStore.init(ctx)
        DownloadStore.all().forEach { DownloadStore.remove(it.id) }
        val ids = (1..3).map { n ->
            val e = DownloadStore.add(JobSpec("https://example.test/$n.mp4", null, "Clip $n", "https://www.tiktok.com/@a/video/$n", emptyMap()))
            DownloadStore.update(e.id, DownloadStore.DONE, "Saved", 100, savedUri = "content://media/external/video/media/$n", savedName = "Clip $n.mp4")
            e.id
        }
        // Still downloading: can't be chosen.
        DownloadStore.add(JobSpec("https://example.test/4.mp4", null, "Clip 4", "https://www.tiktok.com/@a/video/4", emptyMap()))

        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val root = a.window.decorView
        fun layout() {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            root.measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(4000, android.view.View.MeasureSpec.EXACTLY),
            )
            root.layout(0, 0, 1080, 4000)
        }
        fun tiles(): Map<String, android.view.View> {
            val out = LinkedHashMap<String, android.view.View>()
            fun walk(v: android.view.View) {
                if (v.id == R.id.frame && v.isShown) {
                    val name = v.findViewById<android.widget.TextView>(R.id.name).text.toString()
                    out[name] = v
                }
                if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
            walk(root)
            return out
        }
        fun title() = a.findViewById<android.widget.TextView>(R.id.saved_title).text.toString()
        layout()
        assertTrue(tiles().keys.toString(), tiles().keys.containsAll(listOf("Clip 1.mp4", "Clip 2.mp4", "Clip 3.mp4", "Clip 4")))

        tiles().getValue("Clip 1.mp4").performLongClick()
        layout()
        org.junit.Assert.assertEquals("1 selected", title())
        assertTrue(a.findViewById<android.view.View>(R.id.select_bar).isShown)
        tiles().getValue("Clip 2.mp4").performClick()
        tiles().getValue("Clip 4").performClick() // downloading: stays out
        layout()
        org.junit.Assert.assertEquals("2 selected", title())
        assertTrue(tiles().getValue("Clip 2.mp4").isActivated)

        a.findViewById<android.view.View>(R.id.select).performClick() // Select all
        layout()
        org.junit.Assert.assertEquals("3 selected", title())
        tiles().getValue("Clip 3.mp4").performClick()
        layout()
        org.junit.Assert.assertEquals("2 selected", title())

        a.findViewById<android.view.View>(R.id.sel_remove).performClick()
        layout()
        val left = DownloadStore.all().map { it.spec.title }
        org.junit.Assert.assertEquals(listOf("Clip 3", "Clip 4").sorted(), left.sorted())
        assertFalse(a.findViewById<android.view.View>(R.id.select_bar).isShown)
        assertTrue(title().startsWith("Saved"))
        assertFalse(ids.isEmpty())
    }

    @Test fun backLeavesSelection() {
        savedVideo()
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        a.findViewById<android.view.View>(R.id.select).performClick()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue(a.findViewById<android.view.View>(R.id.select_bar).visibility == android.view.View.VISIBLE)
        @Suppress("DEPRECATION") a.onBackPressed()
        assertTrue(a.findViewById<android.view.View>(R.id.select_bar).visibility == android.view.View.GONE)
        assertFalse(a.isFinishing)
    }

    @Test fun settingsOpens() {
        assertFalse(Robolectric.buildActivity(SettingsActivity::class.java).setup().get().isFinishing)
    }

    @Test fun historyAndBookmarksOpen() {
        assertFalse(Robolectric.buildActivity(HistoryActivity::class.java).setup().get().isFinishing)
        val bm = Intent(ctx, HistoryActivity::class.java).putExtra(HistoryActivity.EXTRA_MODE, HistoryActivity.MODE_BOOKMARKS)
        assertFalse(Robolectric.buildActivity(HistoryActivity::class.java, bm).setup().get().isFinishing)
    }

    @Test fun browserFindBarOpensAndCloses() {
        val intent = Intent(ctx, BrowserActivity::class.java).putExtra(BrowserActivity.EXTRA_URL, "https://example.test/page")
        val a = Robolectric.buildActivity(BrowserActivity::class.java, intent).setup().get()
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertFalse(a.isFinishing)
        val bar = a.findViewById<android.view.View>(R.id.find_bar)
        assertTrue(bar.visibility == android.view.View.GONE)
        BrowserActivity::class.java.getDeclaredMethod("openFind").apply { isAccessible = true }.invoke(a)
        assertTrue(bar.visibility == android.view.View.VISIBLE)
        a.findViewById<android.widget.EditText>(R.id.find_text).setText("chickpeas")
        a.findViewById<android.view.View>(R.id.find_next).performClick()
        @Suppress("DEPRECATION") a.onBackPressed()
        assertTrue(bar.visibility == android.view.View.GONE)
        assertFalse(a.isFinishing)
    }

    @Test fun crashReportIsKeptAndCleared() {
        CrashLog.record(ctx, "main", IllegalStateException("test crash"))
        val text = CrashLog.text(ctx)
        assertTrue(text!!.contains("IllegalStateException: test crash"))
        assertTrue(CrashLog.unseen(ctx))
        CrashLog.clear(ctx)
        assertTrue(CrashLog.text(ctx) == null)
    }
}
