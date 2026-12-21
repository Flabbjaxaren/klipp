package se.gendut.klipp

import java.io.File
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.HdrOutputCheck

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HdrOutputCheckTest {
    private fun source(name: String) = listOf("src", "app/src").map {
        File("$it/androidTest/assets/signals/$name.mp4")
    }.first { it.isFile }

    @Test fun requiresTheRequestedSignal() {
        for (pq in listOf(false, true)) {
            val file = source(if (pq) "pq" else "hlg")
            HdrOutputCheck.verify(file, pq, false)
            assertThrows(Exception::class.java) { HdrOutputCheck.verify(file, !pq, false) }
            assertThrows(Exception::class.java) { HdrOutputCheck.verify(file, pq, true) }
        }
        assertThrows(Exception::class.java) { HdrOutputCheck.verify(source("sdr-ramp"), false, false) }
    }

    @Test fun rejectMislabeledAndTruncatedFiles() {
        val file = File.createTempFile("hdr-check", ".mp4")
        try {
            val bytes = source("hlg").readBytes()
            val pos = String(bytes, Charsets.ISO_8859_1).indexOf("colrnclx")
            assertTrue(pos >= 0)
            bytes[pos+11] = 16
            file.writeBytes(bytes)
            for (pq in listOf(false, true)) assertThrows(Exception::class.java) { HdrOutputCheck.verify(file, pq, false) }
            file.writeBytes(bytes.copyOf(16))
            assertThrows(Exception::class.java) { HdrOutputCheck.verify(file, false, false) }
        } finally { file.delete() }
    }
}
