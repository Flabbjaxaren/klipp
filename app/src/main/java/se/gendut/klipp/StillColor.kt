package se.gendut.klipp

import android.graphics.Bitmap
import kotlin.math.abs

/**
 * Whether two stills of (nearly) the same moment have the same colours. Android's frame grabber converts some files'
 * colours on its own (BT.2020 material to BT.709, on some phones), which playback doesn't: during a scrub its picture came in
 * for a third of a second with the reds half as strong again (a ProRes file from a phone, on the vivo). The app's own scrub
 * frames read the file as playback does, so they are the measure.
 */
internal object StillColor {
    /** So far apart (8-bit steps of mean Cb and Cr together) and it is another conversion, not a sixth of a second's motion. */
    private const val LIMIT = 4f
    private const val W = 32
    private const val H = 18

    fun alike(a: Bitmap, b: Bitmap): Boolean {
        val (ub, ur) = chroma(a)
        val (vb, vr) = chroma(b)
        return abs(ub - vb) + abs(ur - vr) <= LIMIT
    }

    /** Test builds: a picture as from a grabber that converts the colours (half as strong again). */
    fun stronger(b: Bitmap): Bitmap = Bitmap.createBitmap(b.width, b.height, Bitmap.Config.ARGB_8888).also { out ->
        val m = android.graphics.ColorMatrix().apply { setSaturation(1.5f) }
        android.graphics.Canvas(out).drawBitmap(b, 0f, 0f, android.graphics.Paint().apply { colorFilter = android.graphics.ColorMatrixColorFilter(m) })
    }

    /** The picture's mean Cb and Cr (BT.709, full range). */
    private fun chroma(bmp: Bitmap): Pair<Float, Float> {
        val small = Bitmap.createScaledBitmap(bmp, W, H, true)
        val px = IntArray(W * H)
        small.getPixels(px, 0, W, 0, 0, W, H)
        if (small !== bmp) small.recycle()
        var cb = 0f; var cr = 0f
        for (p in px) {
            val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            cb += (b - y) / 1.8556f; cr += (r - y) / 1.5748f
        }
        return cb / px.size to cr / px.size
    }
}
