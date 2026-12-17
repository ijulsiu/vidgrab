package app.vidgrab

import android.net.Uri
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FileCheckTest {
    private fun copy(bytes: ByteArray): File = Files.createTempFile("v", ".mp4").toFile().also { it.writeBytes(bytes) }
    private val tiny = javaClass.classLoader!!.getResourceAsStream("media/tiny.mp4")!!.use { it.readBytes() }

    @Test
    fun wholeFileListsItsBoxes() {
        val r = FileCheck.run(RuntimeEnvironment.getApplication(), Uri.fromFile(copy(tiny)))
        assertTrue(r, r.contains("boxes: ftyp") && r.contains("moov") && r.contains("mdat"))
        assertTrue(r, !r.contains("cut off"))
        assertTrue(r, r.contains("bytes: ${tiny.size}"))
        assertTrue(r, r.contains("track 0 (vide), avc1") && r.contains("keyframes") && r.contains("(soun), mp4a"))
        println(r)
    }

    @Test
    fun cutOffFileIsCalledCutOff() {
        val r = FileCheck.run(RuntimeEnvironment.getApplication(), Uri.fromFile(copy(tiny.copyOf(tiny.size - 500))))
        assertTrue(r, r.contains("500 bytes shorter than its boxes say: cut off"))
    }
}
