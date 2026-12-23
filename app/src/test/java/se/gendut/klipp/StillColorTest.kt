package se.gendut.klipp

import android.graphics.Bitmap
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ScrubFrames
import kotlin.math.pow
import kotlin.math.roundToInt

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class StillColorTest {
    /** A room in warm colours, [shift] pixels along; [f] what is done to each pixel. */
    private fun room(w: Int, shift: Int = 0, f: (Triple<Int, Int, Int>) -> Triple<Int, Int, Int> = { it }): Bitmap {
        val h = w * 9 / 16
        val colors = listOf(Triple(150, 112, 100), Triple(170, 80, 84), Triple(96, 84, 70), Triple(200, 180, 170))
        return Bitmap.createBitmap(IntArray(w * h) { i ->
            val (r, g, b) = f(colors[((i % w + shift) * 8 / w) % 4]); (255 shl 24) or (r shl 16) or (g shl 8) or b
        }, w, h, Bitmap.Config.ARGB_8888)
    }
    /** BT.2020 taken for the values' own primaries and converted to BT.709, as the grabber did. */
    private fun wide(p: Triple<Int, Int, Int>): Triple<Int, Int, Int> {
        val (r, g, b) = listOf(p.first, p.second, p.third).map { (it / 255.0).pow(2.2) }
        fun c(v: Double) = (v.coerceIn(0.0, 1.0).pow(1 / 2.2) * 255).roundToInt()
        return Triple(c(1.6605 * r - 0.5876 * g - 0.0729 * b), c(-0.1246 * r + 1.1329 * g - 0.0083 * b), c(-0.0182 * r - 0.1006 * g + 1.1188 * b))
    }

    @Test fun aConvertedPictureIsToldFromAMovedOne() {
        val quick = room(640)
        assertTrue("another size", StillColor.alike(room(1920), quick))
        assertTrue("moved a little", StillColor.alike(room(1920, 40), quick))
        assertTrue("brighter", StillColor.alike(room(1920) { Triple(it.first + 6, it.second + 6, it.third + 6) }, quick))
        assertFalse(StillColor.alike(room(1920, 0, ::wide), quick))
    }

    @Test fun scrubFramesReadBt2020WithItsOwnMatrix() {
        fun of(std: Int) = ScrubFrames.Yuv.of(MediaFormat().apply { setInteger(MediaFormat.KEY_COLOR_STANDARD, std); setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_FULL) })
        assertEquals(1.4746f, of(MediaFormat.COLOR_STANDARD_BT2020).rv, 1e-4f)
        assertEquals(1.8814f, of(MediaFormat.COLOR_STANDARD_BT2020).bu, 1e-4f)
        assertEquals(1.5748f, of(MediaFormat.COLOR_STANDARD_BT709).rv, 1e-4f)
        assertEquals(1.402f, of(MediaFormat.COLOR_STANDARD_BT601_PAL).rv, 1e-4f)
    }
}
