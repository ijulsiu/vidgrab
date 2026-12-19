package app.vidgrab

import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

/** A site that gives each quality its own playlist (Pornhub) gets all its qualities offered, not just one. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QualityGroupTest {
    private lateinit var server: ServerSocket
    private lateinit var base: String

    private fun master(w: Int, h: Int, bw: Int) = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=$bw,RESOLUTION=${w}x$h\nindex.m3u8\n"
    private val media = "#EXTM3U\n#EXT-X-TARGETDURATION:10\n#EXTINF:10.0,\nseg1.ts\n#EXTINF:10.0,\nseg2.ts\n#EXT-X-ENDLIST\n"

    @Before
    fun start() {
        server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        base = "http://127.0.0.1:${server.localPort}/hls/videos/202311/441234"
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val sock = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) {
                    runCatching {
                        sock.use { s ->
                            val r = s.getInputStream().bufferedReader()
                            val path = r.readLine().split(' ')[1].substringBefore('?')
                            generateSequence { r.readLine() }.takeWhile { it.isNotEmpty() }.toList()
                            val text = when {
                                path.endsWith("1080P_4000K_441234.mp4/master.m3u8") -> master(1920, 1080, 4_000_000)
                                path.endsWith("480P_2000K_441234.mp4/master.m3u8") -> master(854, 480, 2_000_000)
                                path.endsWith("index.m3u8") -> media
                                else -> null
                            }
                            val body = (text ?: "").toByteArray()
                            val head = if (text != null) "HTTP/1.0 200 OK\r\nContent-Type: application/vnd.apple.mpegurl" else "HTTP/1.0 404 Not Found"
                            s.getOutputStream().apply { write("$head\r\nContent-Length: ${body.size}\r\n\r\n".toByteArray()); write(body); flush() }
                        }
                    }
                }
            }
        }
    }

    @After
    fun stop() = server.close()

    @Test
    fun separatePlaylistsOfOneVideoBecomeOneQualityRow() {
        val ctx = RuntimeEnvironment.getApplication()
        val items = JSONArray()
        listOf("1080P_4000K", "480P_2000K").forEach {
            items.put(JSONObject().put("url", "$base/${it}_441234.mp4/master.m3u8?validto=9999999999").put("headers", JSONObject()))
        }
        val json = JSONObject().put("page", "https://www.pornhub.com/view_video.php?viewkey=abc").put("title", "A video")
            .put("caption", "").put("poster", "").put("items", items)
        val intent = Intent(ctx, FindActivity::class.java).putExtra(FindActivity.EXTRA_HANDOFF, json.toString())
        val a = Robolectric.buildActivity(FindActivity::class.java, intent).setup().get()

        val field = FindActivity::class.java.getDeclaredField("choiceList").apply { isAccessible = true }
        fun labels(): List<String> = (field.get(a) as List<*>).map { c ->
            c!!.javaClass.getDeclaredField("label").apply { isAccessible = true }.get(c) as String
        }
        fun details(): List<String?> = (field.get(a) as List<*>).map { c ->
            c!!.javaClass.getMethod("getDetailText").invoke(c) as String?
        }
        val until = System.currentTimeMillis() + 10_000
        while (System.currentTimeMillis() < until && (labels().size < 3 || details().any { it?.endsWith("0:20") != true })) {
            Thread.sleep(50)
            ShadowLooper.idleMainLooper(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        assertEquals(listOf(Ui.quality(1080), Ui.quality(480), "Sound only"), labels())
        // Each quality shows its size and the video's length (two 10 s pieces); sound only shows the length.
        assertEquals(listOf("~9.5 MB · 0:20", "~4.8 MB · 0:20", "0:20"), details())
    }
}
