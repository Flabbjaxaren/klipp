package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs

/** What a composed view paints, for tests of drawn curves, outlines and handles (natively drawn: GraphicsMode NATIVE). */
internal object K75PropsPaint {
    fun of(view: View): Bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888).also { view.draw(Canvas(it)) }

    /** [color] is painted within [r] px of ([x], [y]). */
    fun Bitmap.shows(color: Color, x: Float, y: Float, r: Int = 4): Boolean {
        val want = color.toArgb()
        for (py in (y.toInt() - r).coerceAtLeast(0)..(y.toInt() + r).coerceAtMost(height - 1))
            for (px in (x.toInt() - r).coerceAtLeast(0)..(x.toInt() + r).coerceAtMost(width - 1)) {
                val got = getPixel(px, py)
                if (listOf(16, 8, 0).all { abs((got shr it and 255) - (want shr it and 255)) <= 14 }) return true
            }
        return false
    }
}
