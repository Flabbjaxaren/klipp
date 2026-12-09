package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.effect.KlippYuv
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.Headroom
import se.gendut.klipp.engine.HoldImage
import java.io.ByteArrayOutputStream

/**
 * A15-F23: the freeze frame's picture format on its own (plain JVM): 16 bits over −1.5..2.5 (every value the chain's read
 * gives), a header of its own, half floats as the GPU rounds them, and a box downscale for the preview.
 */
class HoldImageTest {
    private val step = (HoldImage.HI - HoldImage.LO) / 65535

    /**
     * The lowest and highest value the chain's YUV read gives ([KlippYuv]: the file's own matrix, unclamped) over every
     * code of 8- and 10-bit video, limited and full range, BT.601/709/2020 – linear, so the corners of the code cube.
     */
    private fun yuvExtremes(): Pair<Float, Float> {
        var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
        for (space in listOf(C.COLOR_SPACE_BT601, C.COLOR_SPACE_BT709, C.COLOR_SPACE_BT2020))
            for (range in listOf(C.COLOR_RANGE_LIMITED, C.COLOR_RANGE_FULL))
                for (depth in listOf(8, 10)) {
                    val (m, o) = KlippYuv.transform(space, range, depth).let { it[0] to it[1] }
                    val top = if (depth > 8) 1023 else 255
                    // the sampled value as the GPU returns it: 8-bit code / 255, 10-bit (P010) code · 64 / 65535
                    fun s(code: Int) = if (depth > 8) code * 64f / 65535f else code / 255f
                    for (y in listOf(0, top)) for (cb in listOf(0, top)) for (cr in listOf(0, top)) {
                        val v = floatArrayOf(s(y) - o[0], s(cb) - o[1], s(cr) - o[2])
                        for (r in 0 until 3) {
                            // (column-major: column k holds what Y, Cb, Cr give each of R, G, B)
                            val c = m[r] * v[0] + m[3 + r] * v[1] + m[6 + r] * v[2]
                            lo = minOf(lo, c); hi = maxOf(hi, c)
                        }
                    }
                }
        return lo to hi
    }

    /**
     * Every value the chain can hand the freeze frame's read is inside the stored range (it was −1..2: a bright saturated
     * blue – BT.709 Y 255, Cb 255 → B 2.14; BT.2020 2.17 – and the darkest one, −1.15, were cut). A file kept with
     * headroom (proxy, reversed clip) gives the same codes back ×1.16 − 0.07: inside too.
     */
    @Test fun theRangeHoldsEveryValueTheChainsYuvReadGives() {
        val (lo, hi) = yuvExtremes()
        assertEquals("the computed extremes (BT.2020, 10-bit limited range)", -1.148f, lo, 0.002f)
        assertEquals(2.168f, hi, 0.002f)
        val hLo = lo * (Headroom.HI - Headroom.LO) + Headroom.LO
        val hHi = hi * (Headroom.HI - Headroom.LO) + Headroom.LO
        for (v in listOf(lo, hi, hLo, hHi)) {
            assertTrue("$v inside ${HoldImage.LO}..${HoldImage.HI}", v >= HoldImage.LO && v <= HoldImage.HI)
            assertEquals("$v comes back", v, HoldImage.value(HoldImage.sample(v)), step / 2 + 1e-6f)
        }
        // and the step stays far below a 10-bit one (1/876)
        assertTrue(step < 1f / 876 / 10)
    }

    /** A picture stored over another range (version 3: −1..2) is read by its own header, not by today's range. */
    @Test fun aPictureStoredOverAnotherRangeIsReadByItsHeader() {
        val w = 6; val h = 2
        val oldLo = -1f; val oldHi = 2f
        val f = { x: Int, y: Int, c: Int -> -0.95f + (x * 3 + y * 7 + c) / 11f }
        val out = ByteArrayOutputStream()
        HoldImage.write(out, HoldImage.Info(w, h, HoldImage.FROM_CHAIN, lo = oldLo, hi = oldHi)) { y, dst ->
            for (x in 0 until w) for (c in 0 until 4) dst[x * 4 + c] = if (c == 3) 65535 else HoldImage.sample(f(x, y, c), oldLo, oldHi)
        }
        val d = HoldImage.decode(out.toByteArray())!!
        assertEquals(oldLo, d.info.lo, 0f); assertEquals(oldHi, d.info.hi, 0f)
        for (y in 0 until h) for (x in 0 until w) for (c in 0 until 3)
            assertEquals("$x,$y,$c", HoldImage.asTexture(f(x, y, c)), d.at(x, y, c), 1.1f / 1024)
    }
    private fun write(w: Int, h: Int, flags: Int = HoldImage.FROM_CHAIN, value: (x: Int, y: Int, c: Int) -> Float): ByteArray {
        val out = ByteArrayOutputStream()
        HoldImage.write(out, HoldImage.Info(w, h, flags)) { y, dst ->
            for (x in 0 until w) for (c in 0 until 4) dst[x * 4 + c] = if (c == 3) 65535 else HoldImage.sample(value(x, y, c))
        }
        return out.toByteArray()
    }

    @Test fun halfFloatsAreRoundedAsTheGpuStoresThem() {
        for (v in listOf(0f, 1f, -1f, 0.5f, 2f, 1.09f, -0.068f, 65504f, 6.1035156e-5f, 5.9604645e-8f)) {
            val back = HoldImage.fromHalf(HoldImage.toHalf(v))
            assertEquals("$v", v, back, Math.ulp(v) * 8192f)
        }
        assertEquals(0x3c00, HoldImage.toHalf(1f).toInt() and 0xffff)
        assertEquals(0xbc00, HoldImage.toHalf(-1f).toInt() and 0xffff)
        assertEquals(0x7bff, HoldImage.toHalf(65504f).toInt() and 0xffff)
        assertEquals(0x7c00, HoldImage.toHalf(1e6f).toInt() and 0xffff)
        // round to nearest even: 1 + 2^-11 lies halfway between 1 and the next half – it stays 1
        assertEquals(0x3c00, HoldImage.toHalf(1f + 1f / 2048).toInt() and 0xffff)
        assertEquals(0x3c01, HoldImage.toHalf(1f + 3f / 4096).toInt() and 0xffff)
        // every half float comes back as itself
        for (b in 0 until 0x7c00 step 7) {
            val h = b.toShort()
            assertEquals(b, HoldImage.toHalf(HoldImage.fromHalf(h)).toInt() and 0xffff)
        }
    }

    @Test fun valuesOutsideBlackAndWhiteKeepSixteenBitSteps() {
        for (v in listOf(-1.4f, -1.148f, -1f, -0.787f, -0.07f, 0f, 0.0011415f, 0.5f, 1f, 1.09f, 1.787f, 2f, 2.168f, 2.45f)) {
            assertEquals("$v", v, HoldImage.value(HoldImage.sample(v)), step / 2 + 1e-6f)
        }
        // beyond the range: its ends (not wrapped)
        assertEquals(0, HoldImage.sample(-3f))
        assertEquals(65535, HoldImage.sample(5f))
        assertEquals(HoldImage.LO, HoldImage.value(0), 0f)
        assertEquals(HoldImage.HI, HoldImage.value(65535), 0f)
    }

    @Test fun aPictureComesBackWithItsHeaderAndValues() {
        val w = 37; val h = 11
        val f = { x: Int, y: Int, c: Int -> -0.9f + (x * 4 + y * 0.37f + c) / 60f }
        val bytes = write(w, h, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED) { x, y, c -> f(x, y, c) }
        val info = HoldImage.info(bytes)
        assertNotNull(info)
        assertEquals(w, info!!.width)
        assertTrue(info.has(HoldImage.TONE_MAPPED))
        val d = HoldImage.decode(bytes)!!
        assertEquals(w, d.width); assertEquals(h, d.height)
        for (y in 0 until h) for (x in 0 until w) {
            for (c in 0 until 3) assertEquals("$x,$y,$c", HoldImage.asTexture(f(x, y, c)), d.at(x, y, c), 1.1f / 1024)
            assertEquals(1f, d.at(x, y, 3), 0f)
        }
        val (lo, hi) = d.range()
        assertTrue(lo < 0f && hi > 1f)
    }

    @Test fun otherPicturesAreNotTakenForFreezeFrames() {
        // an ordinary 8-bit PNG's start, and random bytes
        val png8 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13, 0x49, 0x48, 0x44, 0x52, 0, 0, 0, 4, 0, 0, 0, 4, 8, 6, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0)
        assertNull(HoldImage.info(png8))
        assertNull(HoldImage.decode(ByteArray(100) { it.toByte() }))
    }

    @Test fun thePreviewsDownscaleAveragesWholeBlocks() {
        val w = 5; val h = 3
        val bytes = write(w, h) { x, y, _ -> (x + y * w).toFloat() / 16f }
        val d = HoldImage.decode(bytes, factor = 2)!!
        assertEquals(3, d.width); assertEquals(2, d.height)
        // the first block: pixels 0, 1, 5, 6 → 3/16
        assertEquals(3f / 16, d.at(0, 0, 0), 1e-3f)
        // the right edge's block is one pixel wide: 4, 9 → 6.5/16
        assertEquals(6.5f / 16, d.at(2, 0, 1), 1e-3f)
        // the bottom row's: 10, 11 → 10.5/16
        assertEquals(10.5f / 16, d.at(0, 1, 2), 1e-3f)
    }

    @Test fun aCutOffPictureIsAnErrorNotAPartPicture() {
        val bytes = write(16, 16) { _, _, _ -> 0.5f }
        val cut = bytes.copyOf(bytes.size - 40)
        assertTrue(runCatching { HoldImage.decode(cut) }.isFailure)
    }
}
