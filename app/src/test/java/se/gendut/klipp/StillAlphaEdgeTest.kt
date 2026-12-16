package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The paused preview's still with its layer's transparency (crop, mask, key): the transparency is drawn over the whole
 * layer, its edge going on past the picture. Drawn only over the picture, a picture lying between pixels kept part of
 * its soft edge pixels where it was cropped away entirely – a faint line along the edge.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class StillAlphaEdgeTest {
    /** A white picture drawn between pixels (its top and bottom edges half covering a row), kept where [a] keeps it. */
    private fun draw(a: Int): Bitmap {
        val out = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888)
        val cv = Canvas(out)
        val pic = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        val alpha = Bitmap.createBitmap(20, 10, Bitmap.Config.ARGB_8888).apply { eraseColor(a shl 24) }.asImageBitmap()
        cv.translate(20f, 20.5f)
        cv.saveLayer(-11f, -6f, 11f, 6f, null)
        cv.drawBitmap(pic, null, RectF(-10f, -5f, 10f, 5f), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        cv.drawRect(-11f, -6f, 11f, 6f, LayerAlpha.paint(alpha, IntOffset(-10, -5), IntSize(20, 10)))
        cv.restore()
        return out
    }

    @Test fun cutAwayEntirelyNothingIsLeftAtTheEdges() {
        val b = draw(0)
        for (y in 0 until 40) for (x in 0 until 40) assertEquals("($x, $y)", 0, android.graphics.Color.alpha(b.getPixel(x, y)))
    }

    @Test fun keptItsOwnEdgeStaysAsDrawn() {
        val b = draw(255)
        // inside whole, the edge rows (half covered) kept as drawn – not cut, not grown
        assertEquals(255, android.graphics.Color.alpha(b.getPixel(20, 20)))
        val edge = android.graphics.Color.alpha(b.getPixel(20, 15))
        assertTrue("edge $edge", edge in 1..254 || edge == 255)
        assertEquals(0, android.graphics.Color.alpha(b.getPixel(20, 10)))
    }
}
