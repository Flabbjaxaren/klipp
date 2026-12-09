package se.gendut.klipp.engine

import android.graphics.Bitmap
import android.graphics.ColorSpace
import java.io.InputStream

/**
 * A freeze frame's picture ([HoldImage]) as the players get it: an RGBA_F16 bitmap in extended sRGB holding the chain's
 * code values as they are (below 0 and above 1 too). Media3 uploads it as it is (GLUtils: a GL_RGBA16F texture) and its
 * image shader passes the values on untouched (sRGB input, the default working space) into the chain's floating-point
 * textures – where the moving clip's frames have the same values. Nothing here converts to 8 bits.
 */
object HoldBitmaps {
    /** [bytes] as the bitmap the chain uploads; null if they aren't a freeze frame's picture (any other image). */
    fun read(bytes: ByteArray, length: Int = bytes.size, factor: Int = 1): Bitmap? =
        HoldImage.decode(bytes, length, factor)?.let(::toBitmap)

    /** [read] from a stream (a file, never held whole). */
    fun read(input: InputStream, factor: Int = 1): Bitmap? = HoldImage.decode(input, factor)?.let(::toBitmap)

    /** The decoded values in a bitmap (they are copied: the halves' buffer can go). */
    fun toBitmap(h: HoldImage.Halves): Bitmap {
        val b = Bitmap.createBitmap(h.width, h.height, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB))
        h.data.rewind()
        b.copyPixelsFromBuffer(h.data)
        lastRange = runCatching { h.range() }.getOrNull()
        return b
    }

    /** The values' range of the latest picture read (diagnostics: the super-whites and sub-blacks reached the player). */
    @Volatile var lastRange: Pair<Float, Float>? = null
        private set

    /**
     * The preview's downscale while reading: the largest power of two that keeps the short side at least [target]
     * (the preview's, 0 = full resolution) – the chain brings it to the preview's size anyway, and a 4K picture in half
     * floats is 64 MB.
     */
    fun factorFor(w: Int, h: Int, target: Int): Int {
        if (target <= 0) return 1
        var f = 1
        while (minOf(w, h) / (f * 2) >= target) f *= 2
        return f
    }
}
