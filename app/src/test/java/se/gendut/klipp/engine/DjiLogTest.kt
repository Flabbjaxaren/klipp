package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile

/** DJI's log curves and colours (D-Log, D-Log2) and how a DJI file names them. */
class DjiLogTest {
    private fun dlog(code: Int) = OpenDrt.oetf(code / 1023f, OpenDrt.Input.DLOG.oetf)
    private fun dlog2(x: Float) = OpenDrt.oetf(x, OpenDrt.Input.DLOG2.oetf)

    @Test
    fun dLogMeetsTheWhitePapersTable() {
        // 0 % at code 95, 18 % at 408, 90 % at 586 (10 bit)
        assertEquals(0f, dlog(95), 1e-4f)
        assertEquals(0.18f, dlog(408), 0.001f)
        assertEquals(0.90f, dlog(586), 0.002f)
    }

    @Test
    fun dLog2HasGreyAtCode312AndBlackAt64() {
        assertEquals(0.18f, dlog2(312 / 1023f), 1e-5f)
        assertEquals(0f, dlog2(64 / 1023f), 1e-6f)
        assertEquals(475f, dlog2(1f), 0.01f)
        assertEquals(-0.02113f, dlog2(0f), 1e-4f)
        // reference points (measured renders of the curve): code → linear
        assertEquals(0.0118841f, dlog2(0.0977493f), 2e-6f)
        assertEquals(0.156974f, dlog2(0.293248f), 2e-5f)
        assertEquals(4.45644f, dlog2(0.586511f), 1e-3f)
        assertEquals(212.269f, dlog2(0.928649f), 0.05f)
    }

    @Test
    fun dLog2IsSmoothWhereItsPartsMeet() {
        for (j in floatArrayOf(0.148314799066323f, 0.304985337243402f)) {
            val e = 1e-4f
            val below = dlog2(j - e); val at = dlog2(j); val above = dlog2(j + e)
            assertEquals("no step at $j", at, below, at * 0.01f)
            // the slopes on both sides agree
            val s0 = (at - below) / e; val s1 = (above - at) / e
            assertEquals("no kink at $j", s0, s1, s0 * 0.02f)
        }
    }

    @Test
    fun djiGamutsAreD65() {
        for (m in listOf(OpenDrt.M.DGAMUT_TO_XYZ, OpenDrt.M.DGAMUT2_TO_XYZ)) {
            assertEquals(0.95047f, m[0] + m[1] + m[2], 1e-4f)
            assertEquals(1f, m[3] + m[4] + m[5], 1e-4f)
            assertEquals(1.08883f, m[6] + m[7] + m[8], 1e-3f)
        }
        // D-Gamut2's red: x 0.7347, y 0.2653
        val m = OpenDrt.M.DGAMUT2_TO_XYZ
        val sum = m[0] + m[3] + m[6]
        assertEquals(0.7347f, m[0] / sum, 1e-4f)
        assertEquals(0.2653f, m[3] / sum, 1e-4f)
    }

    @Test
    fun aDjiFileNamesItsLogInItsKeys() {
        val key = "com.dji.camera.ColorGammaSxS"
        assertEquals(OpenDrt.Input.DLOG2, CameraLog.detect(emptyList(), mapOf(key to "D-Log2")))
        assertEquals(OpenDrt.Input.DLOG, CameraLog.detect(emptyList(), mapOf(key to "D-Log")))
        // D-Log M: no published curve – nothing suggested; nor for the normal picture
        assertNull(CameraLog.detect(emptyList(), mapOf(key to "D-Log M")))
        assertNull(CameraLog.detect(emptyList(), mapOf(key to "Rec.709")))
    }

    /** A real DJI clip (KLIPP_DJI_CLIP=path to an Osmo Pocket 4P D-Log2 MP4) is read as D-Log2. */
    @Test
    fun aRealDjiClipIsRecognized() {
        val path = System.getenv("KLIPP_DJI_CLIP")
        assumeTrue(path != null && File(path).isFile)
        val info = RandomAccessFile(path, "r").use { QtBoxes.of(it.channel) }!!
        assertEquals(OpenDrt.Input.DLOG2, CameraLog.detect(info.texts, info.meta))
    }
}
