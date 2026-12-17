package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.TiffDecoder
import java.io.File

/**
 * Klipp's own TIFF reader (the phone's picture decoder reads none, so a .tif failed in playback and export). The files in
 * test/resources/tiff were made with ffmpeg and libtiff's tiffcp (compressions, predictors, tiles, planes, byte orders,
 * BigTIFF), and by a small writer for what those can't make (floats with the floating-point predictor, half floats, CMYK,
 * premultiplied transparency, Orientation). The pixels are compared with ffmpeg's reading of the same file (the .rgba
 * files) or with the writer's own values.
 */
class TiffDecoderTest {
    private val dir = File("src/test/resources/tiff")

    private class Pic(val w: Int, val h: Int, val px: IntArray, val info: TiffDecoder.Info)

    private fun decode(name: String, maxSide: Int = 10_000): Pic {
        val src = TiffDecoder.Bytes(File(dir, name).readBytes())
        val info = TiffDecoder.info(src)
        val rows = ArrayList<IntArray>()
        TiffDecoder.decode(src, maxSide) { y, argb ->
            assertEquals("rows in order", rows.size, y)
            rows += argb.copyOf()
        }
        val w = rows.first().size
        return Pic(w, rows.size, rows.flatMap { it.asList() }.toIntArray(), info)
    }

    /** Reference RGBA bytes → ARGB. */
    private fun ref(name: String): IntArray {
        val b = File(dir, name).readBytes()
        return IntArray(b.size / 4) { i ->
            ((b[4 * i + 3].toInt() and 0xFF) shl 24) or ((b[4 * i].toInt() and 0xFF) shl 16) or ((b[4 * i + 1].toInt() and 0xFF) shl 8) or (b[4 * i + 2].toInt() and 0xFF)
        }
    }

    private fun same(file: String, expected: IntArray, tolerance: Int = 0, w: Int = 37, h: Int = 23) {
        val p = decode(file)
        assertEquals("$file width", w, p.w)
        assertEquals("$file height", h, p.h)
        for (i in expected.indices) for (shift in intArrayOf(24, 16, 8, 0)) {
            val a = (p.px[i] ushr shift) and 0xFF
            val e = (expected[i] ushr shift) and 0xFF
            if (kotlin.math.abs(a - e) > tolerance) fail("$file pixel ${i % w},${i / w} channel $shift: $a, expected $e")
        }
    }

    @Test fun uncompressedRgb() = same("rgb8_none.tif", ref("src_rgb.rgba"))
    @Test fun lzw() = same("rgb8_lzw.tif", ref("rgb8_lzw.rgba"))
    @Test fun lzwWithPredictor() = same("rgb8_lzw_pred.tif", ref("src_rgb.rgba"))
    @Test fun deflateTilesWithPredictor() = same("rgb8_zip_tiled.tif", ref("src_rgb.rgba"))
    @Test fun packBitsInPlanes() = same("rgb8_packbits_planar.tif", ref("src_rgb.rgba"))
    @Test fun oneStrip() = same("rgb8_onestrip.tif", ref("src_rgb.rgba"))
    @Test fun transparency() = same("rgba8_deflate.tif", ref("src_rgba.rgba"))
    @Test fun bigTiff() = same("rgba8_bigtiff.tif", ref("src_rgba.rgba"))
    @Test fun grey() = same("gray8_packbits.tif", ref("gray8_packbits.rgba"))
    @Test fun grey16() = same("gray16_none.tif", ref("gray16_none.rgba"), tolerance = 1)
    @Test fun oneBit() = same("mono1_none.tif", ref("mono1_none.rgba"))
    @Test fun palette() = same("pal8_lzw.tif", ref("pal8_lzw.rgba"))
    @Test fun rgb16() = same("rgb16_deflate.tif", ref("rgb16_deflate.rgba"), tolerance = 1)
    @Test fun rgb16BigEndianWithPredictor() = same("rgb16_be_lzw_pred.tif", ref("rgb16_deflate.rgba"), tolerance = 1)
    @Test fun lzwCodesUpToTwelveBits() = same("noise_lzw.tif", ref("noise_lzw.rgba"), w = 120, h = 80)
    @Test fun floatPredictorBigEndian() = same("f32_pred3_be.tif", ref("f32_pred3_be.rgba"), w = 9, h = 5)
    @Test fun floatPredictorLittleEndian() = same("f32_pred3_le.tif", ref("f32_pred3_le.rgba"), w = 9, h = 5)
    @Test fun halfFloats() = same("f16_gray.tif", ref("f16_gray.rgba"), w = 9, h = 5)
    @Test fun cmyk() = same("cmyk8.tif", ref("cmyk8.rgba"), w = 9, h = 5)
    @Test fun premultiplied() = same("rgba_assoc.tif", ref("rgba_assoc.rgba"), w = 9, h = 5)

    @Test fun headers() {
        val o = decode("orient6.tif")
        assertEquals(6, o.info.orientation)
        assertFalse(o.info.alpha)
        assertTrue(decode("rgba8_deflate.tif").info.alpha)
        assertEquals(1, decode("rgb8_none.tif").info.orientation)
    }

    @Test fun sniffAndDng() {
        assertTrue(TiffDecoder.sniff(File(dir, "rgb8_none.tif").readBytes()))
        assertTrue(TiffDecoder.sniff(File(dir, "rgb16_be_lzw_pred.tif").readBytes()))
        assertTrue(TiffDecoder.sniff(File(dir, "rgba8_bigtiff.tif").readBytes()))
        assertFalse(TiffDecoder.sniff("\u0089PNG\r\n".toByteArray(Charsets.ISO_8859_1)))
        assertFalse(TiffDecoder.isDng(TiffDecoder.Bytes(File(dir, "rgb8_none.tif").readBytes())))
    }

    /** Brought down on the long side, as the other pictures are; a flat colour stays that colour, transparency averages. */
    @Test fun broughtDown() {
        val p = decode("rgb8_none.tif", maxSide = 10)
        assertEquals(10, p.w)
        assertEquals(6, p.h) // 23 × 10/37 = 6.2
        val big = decode("noise_lzw.tif", maxSide = 60)
        assertEquals(60, big.w)
        assertEquals(40, big.h)
        // the blue channel is the column (X): a 2-to-1 average of columns 2x and 2x+1
        val ref = ref("noise_lzw.rgba")
        for (x in 0 until 60) {
            val e = (((ref[2 * x] and 0xFF) + (ref[2 * x + 1] and 0xFF)) + 1) / 2
            assertTrue("column $x: ${big.px[x] and 0xFF} vs $e", kotlin.math.abs((big.px[x] and 0xFF) - e) <= 1)
        }
        // transparency: the alpha ramp averages, and colour isn't darkened by clear pixels
        val a = decode("rgba8_deflate.tif", maxSide = 18)
        assertEquals(18, a.w)
        assertTrue((a.px[0] ushr 24) < 20)
        assertTrue((a.px[17] ushr 24) > 230)
    }

    @Test fun refusesWhatItCantRead() {
        // JPEG compression: said so, not a crash
        val b = File(dir, "rgb8_none.tif").readBytes()
        val jpeg = b.copyOf()
        // find the Compression tag (259, SHORT) in the little-endian directory and set it to 7
        val ifd = (b[4].toInt() and 0xFF) or ((b[5].toInt() and 0xFF) shl 8) or ((b[6].toInt() and 0xFF) shl 16) or ((b[7].toInt() and 0xFF) shl 24)
        val n = (b[ifd].toInt() and 0xFF) or ((b[ifd + 1].toInt() and 0xFF) shl 8)
        var patched = false
        for (i in 0 until n) {
            val e = ifd + 2 + 12 * i
            if ((b[e].toInt() and 0xFF) == 3 && (b[e + 1].toInt() and 0xFF) == 1) { jpeg[e + 8] = 7; jpeg[e + 9] = 0; patched = true }
        }
        assertTrue(patched)
        try {
            TiffDecoder.decode(TiffDecoder.Bytes(jpeg), 4096) { _, _ -> }
            fail("JPEG-compressed TIFF decoded")
        } catch (e: TiffDecoder.Unsupported) {
            assertEquals("JPEG compression", e.what)
        }
        try {
            TiffDecoder.decode(TiffDecoder.Bytes(ByteArray(64)), 4096) { _, _ -> }
            fail("not a TIFF decoded")
        } catch (_: TiffDecoder.Unsupported) {
        }
    }
}
