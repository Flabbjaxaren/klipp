package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performTouchInput

/** What the ColorCoverage tests share: a finger along a bar, and a frame in the still cache. */

/**
 * A finger put down well away from [to] and drawn along the bar to that share of its width, then lifted. In two moves:
 * the range bars take the gesture with the first one and follow the finger from the next.
 */
internal fun SemanticsNodeInteraction.dragAlong(to: Float, from: Float = if (to < 0.5f) 0.95f else 0.05f) {
    performTouchInput {
        down(Offset(width * from, height / 2f))
        moveTo(Offset(width * (from + to) / 2f, height / 2f))
        moveTo(Offset(width * to, height / 2f))
        up()
    }
}

/**
 * [b] as the frame of [uri] at [sec], as the video chain would have left it in the still cache: what reads a frame to
 * grade (the droppers, gallery stills, compare) then needs no decoder.
 */
internal fun seedGradeFrame(uri: Uri, sec: Double, b: Bitmap) {
    val put = Frames::class.java.getDeclaredMethod("put", String::class.java, ImageBitmap::class.java)
    put.isAccessible = true
    put.invoke(Frames, Frames.key(uri, sec, true) + "d", b.asImageBitmap())
}

/** A 64 × 36 picture: a warm gray on the left half, a green on the right. */
internal fun twoColorFrame(): Bitmap {
    val w = 64; val h = 36
    val px = IntArray(w * h) { i -> if (i % w < w / 2) WARM else GREEN }
    return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
}

internal val WARM = android.graphics.Color.rgb(150, 128, 110)
internal val GREEN = android.graphics.Color.rgb(60, 160, 90)
