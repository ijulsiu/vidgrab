package app.vidgrab

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeedMeterTest {
    @Test
    fun measuresOverTheLastSeconds() {
        val m = SpeedMeter()
        m.add(0, 0)
        assertNull("one reading isn't a speed", m.text())
        m.add(500, 1_000_000)
        assertNull("under a second is too soon", m.text())
        m.add(2000, 4_194_304)
        assertEquals("2.0 MB/s", m.text())
        // Old readings fall out of the window: a slowdown shows within a few seconds.
        for (t in 3000L..9000L step 1000) m.add(t, 4_194_304 + (t - 2000) * 100)
        assertEquals("98 KB/s", m.text())
    }

    @Test
    fun startsOverForTheNextFile() {
        val m = SpeedMeter()
        m.add(0, 50_000_000)
        m.add(2000, 60_000_000)
        m.add(2500, 100_000) // the sound file starts
        assertNull(m.text())
        m.add(4500, 2_148_576)
        assertEquals("1000 KB/s", m.text())
    }

    @Test
    fun formats() {
        assertEquals("820 KB/s", SpeedMeter.format(820 * 1024))
        assertEquals("12.5 MB/s", SpeedMeter.format(13_107_200))
    }
}
