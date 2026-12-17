package app.vidgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

class WatchRulesTest {
    private val min = 60_000L

    @Test
    fun resumesLongVideosFromWhereYouStopped() {
        val p = Watch.decide(3 * min, 20 * min, false)
        assertEquals(3 * min, p.position)
        assertFalse(p.watched)
        assertEquals("17 min left", p.left())
        assertEquals(0.15f, p.fraction, 0.001f)
    }

    @Test
    fun nearTheEndCountsAsWatched() {
        val p = Watch.decide(18 * min + 30_000, 20 * min, false)
        assertTrue(p.watched)
        assertEquals(0L, p.position)
        assertNull(p.left())
        assertEquals(1f, p.fraction, 0f)
        assertTrue(Watch.decide(20 * min - 8_000, 20 * min, false).watched) // last 10 seconds
    }

    @Test
    fun shortStopsAndShortClipsStartOver() {
        assertEquals(0L, Watch.decide(3_000, 20 * min, false).position)
        assertEquals(0L, Watch.decide(20_000, 45_000, false).position) // a 45-second clip
        assertTrue(Watch.decide(41_000, 45_000, false).watched)
        assertTrue(Watch.decide(1_000, 20 * min, wasWatched = true).watched) // watching again keeps the mark
    }

    @Test
    fun longTimesLeftReadWell() {
        assertEquals("1 h 30 min left", Watch.Progress(30 * min, 120 * min, false).left())
        assertEquals("1 min left", Watch.Progress(119 * min + 50_000, 120 * min, false).left())
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class QueueTest {
    @Test
    fun queueRunsInOrderAndCanBeReordered() {
        DownloadStore.init(RuntimeEnvironment.getApplication())
        DownloadStore.all().forEach { DownloadStore.remove(it.id) }
        val a = DownloadStore.add(JobSpec("https://h.test/a.mp4", null, "A", "", emptyMap()))
        val b = DownloadStore.add(JobSpec("https://h.test/b.mp4", null, "B", "", emptyMap()))
        val c = DownloadStore.add(JobSpec("https://h.test/c.mp4", null, "C", "", emptyMap()))
        listOf(a, b, c).forEach { DownloadStore.requeue(it.id) }
        assertEquals(listOf("A", "B", "C"), DownloadStore.queue().map { it.spec.title })
        assertEquals(a.id, DownloadStore.nextQueued()?.id)

        assertTrue(DownloadStore.move(c.id, up = true))
        assertEquals(listOf("A", "C", "B"), DownloadStore.queue().map { it.spec.title })
        assertFalse(DownloadStore.move(a.id, up = true)) // already first
        assertEquals(2, DownloadStore.queuePosition(c.id))

        // Paused leaves the line, and comes back at the end; clearing finished ones keeps it.
        DownloadStore.update(a.id, DownloadStore.PAUSED, "Paused at 40%. Tap to resume.", 40)
        assertEquals(listOf("C", "B"), DownloadStore.queue().map { it.spec.title })
        DownloadStore.clearFinished()
        assertTrue(DownloadStore.get(a.id) != null)
        DownloadStore.requeue(a.id)
        assertEquals(listOf("C", "B", "A"), DownloadStore.queue().map { it.spec.title })
        assertEquals(0, DownloadStore.queuePosition(-1))
    }
}
