package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.Downmix
import java.io.File

/**
 * A stream of more than two channels played whole is folded down to stereo – a film's 5.1 (its dialogue is in the
 * centre): before, only the first two channels played, and Media3's mix refused six channels on the old path.
 */
class DownmixTest {
    private val h = 0.70710677f

    @Test fun fivePointOneFoldsTheCentreAndSurroundsInAndLeavesTheLfeOut() {
        // FL FR FC LFE BL BR
        val m = Downmix.matrix(6)
        assertArrayEquals(floatArrayOf(1f, 0f, 0f, 1f, h, h, 0f, 0f, h, 0f, 0f, h), m, 1e-6f)
    }

    @Test fun otherLayouts() {
        assertEquals(1f to 1f, Downmix.gains(1, 0))
        assertEquals(1f to 0f, Downmix.gains(2, 0)); assertEquals(0f to 1f, Downmix.gains(2, 1))
        assertEquals(h to h, Downmix.gains(3, 2))                        // FL FR FC
        assertEquals(h to 0f, Downmix.gains(4, 2)); assertEquals(0f to h, Downmix.gains(4, 3))   // quad
        assertEquals(h to h, Downmix.gains(5, 2)); assertEquals(h to 0f, Downmix.gains(5, 3)); assertEquals(0f to h, Downmix.gains(5, 4))
        assertEquals(0.5f to 0.5f, Downmix.gains(7, 4))                  // 6.1's back centre
        for (c in 4..7) assertEquals("7.1 ch $c", if (c % 2 == 0) h to 0f else 0f to h, Downmix.gains(8, c))
        assertEquals(0f to 0f, Downmix.gains(8, 3))
    }

    @Test fun theDialogueInTheCentreIsHeardOnBothSides() {
        // two frames of 5.1: only the centre speaks
        val src = floatArrayOf(0f, 0f, 0.5f, 0.9f, 0f, 0f, /**/ 0.2f, -0.2f, 0f, 0f, 0.1f, 0.1f)
        val out = Downmix.toStereo(src, 6, 0, 2)
        assertArrayEquals(floatArrayOf(0.5f * h, 0.5f * h, 0.2f + 0.1f * h, -0.2f + 0.1f * h), out, 1e-6f)
        // from a frame on
        assertArrayEquals(floatArrayOf(0.2f + 0.1f * h, -0.2f + 0.1f * h), Downmix.toStereo(src, 6, 1, 1), 1e-6f)
    }

    /**
     * The alpha.15 review's F14: the rendered effects' raw input (32-bit float) is folded down without clipping – a 5.1's
     * correlated channels pass full scale (a row of 1 + 0.71 + 0.71), and a later volume takes them down undistorted.
     * It was 16 bits and clamped.
     */
    @Test fun rawFloatIsFoldedDownWithoutClipping() {
        val f = File.createTempFile("downmix", ".raw")
        fun frame(vararg v: Float) = v.flatMap { x -> java.nio.ByteBuffer.allocate(4).order(java.nio.ByteOrder.LITTLE_ENDIAN).putFloat(x).array().toList() }
        // frame 1: the centre alone; frame 2: FL, FC and BL loud together
        f.writeBytes((frame(0f, 0f, 0.3f, 0.9f, 0f, 0f) + frame(0.5f, 0f, 0.5f, 0f, 0.5f, 0f)).toByteArray())
        Downmix.rawToStereo(f, 6)
        val b = java.nio.ByteBuffer.wrap(f.readBytes()).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(2 * 2 * 4, b.remaining())
        assertEquals(0.3f * h, b.getFloat(0), 1e-6f); assertEquals(0.3f * h, b.getFloat(4), 1e-6f)
        assertEquals("past full scale, kept", 0.5f + 0.5f * h + 0.5f * h, b.getFloat(8), 1e-6f)
        assertEquals(0.5f * h, b.getFloat(12), 1e-6f)
        f.delete()
    }
}
