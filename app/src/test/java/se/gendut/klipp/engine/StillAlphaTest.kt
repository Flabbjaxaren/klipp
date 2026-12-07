package se.gendut.klipp.engine

import android.graphics.Bitmap
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F110: a picture with real transparency in any format is kept as PNG; one with an unused alpha channel isn't. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class StillAlphaTest {
    @Test fun aPixelThatIsntOpaqueIsTransparency() {
        val opaque = Bitmap.createBitmap(64, 32, Bitmap.Config.ARGB_8888).apply { eraseColor(0xFF336699.toInt()) }
        assertFalse(Stills.hasTransparentPixel(opaque))
        val clear = opaque.copy(Bitmap.Config.ARGB_8888, true).apply { setPixel(63, 31, 0x80336699.toInt()) }
        assertTrue(Stills.hasTransparentPixel(clear))
    }
}
