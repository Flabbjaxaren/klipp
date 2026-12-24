package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.effect.KlippYuv
import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.Headroom
import se.gendut.klipp.engine.SdrYuvCheck

/** The YUV sampling's conversion (KlippYuv), the check's expected values and the headroom files' storage. */
class SdrYuvTest {
    /** rgb = M · (s − offset) with M column-major, as the shader does. */
    private fun apply(t: Array<FloatArray>, s: FloatArray): FloatArray {
        val m = t[0]; val o = t[1]
        val d = FloatArray(3) { s[it] - o[it] }
        return FloatArray(3) { r -> m[r] * d[0] + m[3 + r] * d[1] + m[6 + r] * d[2] }
    }

    @Test fun limitedRange709At8BitsGivesTheExactValuesBeyondWhiteAndBlack() {
        val t = KlippYuv.transform(C.COLOR_SPACE_BT709, C.COLOR_RANGE_LIMITED, 8)
        val codes = listOf(intArrayOf(16, 128, 128), intArrayOf(235, 128, 128), intArrayOf(250, 128, 128), intArrayOf(5, 128, 128), intArrayOf(81, 90, 240), intArrayOf(145, 54, 34))
        val want = SdrYuvCheck.truth(codes, 8)
        for ((i, c) in codes.withIndex()) {
            val got = apply(t, FloatArray(3) { c[it] / 255f })
            for (k in 0..2) assertEquals("patch $i channel $k", want[i][k], got[k], 1e-4f)
        }
        // white at 1, the super-white above it, the sub-black below 0 (not clamped)
        assertEquals(1f, apply(t, floatArrayOf(235 / 255f, 128 / 255f, 128 / 255f))[1], 1e-4f)
        assertEquals((250 - 16) / 219f, apply(t, floatArrayOf(250 / 255f, 128 / 255f, 128 / 255f))[1], 1e-4f)
    }

    @Test fun tenBitsAreReadAsP010() {
        val t = KlippYuv.transform(C.COLOR_SPACE_BT709, C.COLOR_RANGE_LIMITED, 10)
        // a 10-bit code as the GPU returns it: code · 64 / 65535
        fun s(code: Int) = code * 64f / 65535f
        val codes = listOf(intArrayOf(64, 512, 512), intArrayOf(940, 512, 512), intArrayOf(1000, 512, 512), intArrayOf(324, 360, 960))
        val want = SdrYuvCheck.truth(codes, 10)
        for ((i, c) in codes.withIndex()) {
            val got = apply(t, FloatArray(3) { s(c[it]) })
            for (k in 0..2) assertEquals("patch $i channel $k", want[i][k], got[k], 2e-4f)
        }
    }

    @Test fun bt2020LimitedMatchesMediasOwnHdrMatrix() {
        // Media3's BT2020_LIMITED_RANGE_YUV_TO_RGB_COLOR_TRANSFORM_MATRIX (for 10-bit P010)
        val media3 = floatArrayOf(1.1689f, 1.1689f, 1.1689f, 0f, -0.1881f, 2.1502f, 1.6853f, -0.6530f, 0f)
        val m = KlippYuv.transform(C.COLOR_SPACE_BT2020, C.COLOR_RANGE_LIMITED, 10)[0]
        for (i in 0..8) assertEquals("element $i", media3[i], m[i], 2e-4f)
    }

    /**
     * The test chart's PQ grays through the HDR sampler's steps, for a GPU returning a 10-bit code as code · [unit]. With
     * code / 1020 they are what the Galaxy S21 Ultra's monitor showed (2026-12-24); [WIDE_TO_P010] makes them neutral.
     * (512 / 1023, the other suspect, is a quarter of the way: 1–2 codes of color, not 5–7.)
     */
    @Test fun s21UltrasGraysAreTenBitSamplesOver1020() {
        fun gray(code: Int, unit: Double, scale: Double): DoubleArray {
            val y = code * unit * scale - 0.0625
            val c = 512 * unit * scale - 0.5
            fun light(signal: Double): Double {
                val t = Math.pow(signal.coerceIn(0.0, 1.0), 4096.0 / (2523 * 128))
                return 10 * Math.pow(maxOf(t - 3424 / 4096.0, 0.0) / (2413 / 128.0 - 2392 / 128.0 * t), 16384 / 2610.0)
            }
            // KlippVideoColor.videoSdr
            val v = doubleArrayOf(1.1689 * y + 1.6853 * c, 1.1689 * y - (0.1881 + 0.6530) * c, 1.1689 * y + 2.1502 * c)
                .map { Math.pow(light(it).coerceIn(0.0, 1.0), 1 / 2.4) }
            val luma = 0.2627 * v[0] + 0.6780 * v[1] + 0.0593 * v[2]
            val rh = 1 + 32 * Math.pow(0.1, 1 / 2.4); val rs = 1 + 32 * Math.pow(0.01, 1 / 2.4)
            val p = Math.log(1 + (rh - 1) * luma) / Math.log(rh)
            val k = if (p <= 0.7399) 1.0770 * p else if (p < 0.9909) (-1.1510 * p + 2.7811) * p - 0.6302 else 0.5 * p + 0.5
            val l = (Math.pow(rs, k) - 1) / (rs - 1)
            val d = v.map { (it - luma) * l / (1.1 * luma) }
            val e = d.map { Math.pow((l - maxOf(0.1 * d[0] / 1.4746, 0.0) + it).coerceIn(0.0, 1.0), 2.4) }
            return doubleArrayOf(
                1.660491 * e[0] - 0.587641 * e[1] - 0.072850 * e[2],
                -0.124550 * e[0] + 1.132900 * e[1] - 0.008350 * e[2],
                -0.018151 * e[0] - 0.100579 * e[1] + 1.118730 * e[2],
            ).map { 255 * Math.pow(it.coerceIn(0.0, 1.0), 1 / 2.4) }.toDoubleArray()
        }
        // Y codes for 100, 203, 400, 600 and 800 cd/m² (tools/hdr_signal.py), and the phone's R, G, B
        val shown = mapOf(509 to listOf(141, 137, 141), 573 to listOf(180, 175, 180), 636 to listOf(218, 212, 217),
            674 to listOf(239, 232, 238), 701 to listOf(252, 245, 251))
        for ((code, want) in shown) {
            val wide = gray(code, 1 / 1020.0, 1.0)
            for (c in 0..2) assertEquals("Y $code channel $c", want[c].toDouble(), wide[c], 1.5)
            val fixed = gray(code, 1 / 1020.0, KlippYuv.WIDE_TO_P010.toDouble())
            assertEquals("Y $code neutral", 0.0, fixed.max() - fixed.min(), 0.1)
            val p010 = gray(code, 64 / 65535.0, 1.0)
            for (c in 0..2) assertEquals("Y $code as P010", p010[c], fixed[c], 0.1)
        }
    }

    /** The check's own reading (8 bits over -0.25..1.25) tells the two scales apart, also where a chain cuts at 0 and 1. */
    @Test fun theTenBitScaleIsToldFromThePatches() {
        fun read(p: List<FloatArray>, cut: Boolean = false, off: Float = 0f) = p.map { c ->
            FloatArray(3) { i ->
                val v = (if (cut) c[i].coerceIn(0f, 1f) else c[i]) + off
                Math.round((v + 0.25f) / 1.5f * 255) / 255f * 1.5f - 0.25f
            }
        }
        for (cut in listOf(false, true)) for (wide in listOf(false, true))
            assertEquals("wide $wide, cut $cut", wide, SdrYuvCheck.readsWide(read(SdrYuvCheck.tenBitPatches(wide), cut)))
        // another error, or no picture: no answer
        assertEquals(null, SdrYuvCheck.readsWide(read(SdrYuvCheck.tenBitPatches(false), off = 0.05f)))
        assertEquals(null, SdrYuvCheck.readsWide(emptyList()))
    }

    @Test fun onlyTenBitHdrSamplesAreRescaled() {
        fun hdr(bits: Int) = androidx.media3.common.ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020)
            .setColorTransfer(C.COLOR_TRANSFER_ST2084).setLumaBitdepth(bits).setChromaBitdepth(bits).build()
        val was = androidx.media3.effect.KlippPrecision.wideTenBitYuv
        try {
            androidx.media3.effect.KlippPrecision.wideTenBitYuv = false
            assertEquals(1f, KlippYuv.hdrSampleScale(hdr(10)), 0f)
            androidx.media3.effect.KlippPrecision.wideTenBitYuv = true
            assertEquals(255f / 256f, KlippYuv.hdrSampleScale(hdr(10)), 0f)
            assertEquals(1f, KlippYuv.hdrSampleScale(hdr(8)), 0f)
        } finally {
            androidx.media3.effect.KlippPrecision.wideTenBitYuv = was
        }
    }

    @Test fun fullRangeMapsTheWholeCodeRange() {
        val t = KlippYuv.transform(C.COLOR_SPACE_BT709, C.COLOR_RANGE_FULL, 8)
        assertEquals(0f, apply(t, floatArrayOf(0f, 128 / 255f, 128 / 255f))[1], 1e-5f)
        assertEquals(1f, apply(t, floatArrayOf(1f, 128 / 255f, 128 / 255f))[1], 1e-5f)
    }

    @Test fun headroomStorageKeepsLimitedVideosWholeRangeAndComesBack() {
        val s = Headroom.HI - Headroom.LO
        for (v in listOf(Headroom.LO, -0.05f, 0f, 0.5f, 1f, 1.068f, Headroom.HI)) {
            val stored = (v - Headroom.LO) / s
            assert(stored in -1e-6f..1f + 1e-6f) { "$v stored as $stored" }
            assertEquals(v, stored * s + Headroom.LO, 1e-6f)
        }
        // 8-bit codes 1 and 254 (the extremes limited-range video can hold) fit
        assert((1 - 16) / 219f >= Headroom.LO && (254 - 16) / 219f <= Headroom.HI)
        assert(Headroom.isHeadroom(android.net.Uri.EMPTY).not())
    }
}
