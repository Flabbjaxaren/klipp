package se.gendut.klipp

import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.media3.effect.KlippPrecision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Headroom
import se.gendut.klipp.engine.SdrHlg

/** Still pictures' values: headroom brought back, SDR graphics as HLG, and the comparison of two stills' colours. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K90BrightPictureTest {
    private val stored = Uri.parse("file:///proxies/a.h.mp4")

    /** An immutable picture, as a decoder gives it. */
    private fun picture(w: Int, h: Int, colour: (Int) -> Int) = Bitmap.createBitmap(IntArray(w * h, colour), w, h, Bitmap.Config.ARGB_8888)
    private fun plain(r: Int, g: Int, b: Int, w: Int = 64, h: Int = 36) = picture(w, h) { Color.rgb(r, g, b) }
    private fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }.toList()
    private fun parts(c: Int) = listOf(Color.alpha(c), Color.red(c), Color.green(c), Color.blue(c))
    private fun near(what: String, want: List<Int>, got: Int, by: Int = 1) =
        parts(got).zip(want).forEach { (g, w) -> assertEquals("$what: ${parts(got)}", w.toDouble(), g.toDouble(), by.toDouble()) }

    // ---------------------------------------------------------------- headroom

    @Test fun onlyAFileNamedForItHasHeadroom() {
        for (u in listOf(null, Uri.EMPTY, Uri.parse("mailto:a.h.mp4"), Uri.parse("file:///proxies/a.mp4"), Uri.parse("file:///a.h.mp4/b.mov"))) {
            assertFalse("$u", Headroom.isHeadroom(u))
            assertNull("$u", Headroom.decodeFor(u))
        }
        assertTrue(Headroom.isHeadroom(stored))
        assertNotNull(Headroom.decodeFor(stored))
    }

    @Test fun headroomNeedsBothTheUnclampedSamplingAndFloatingPoint() {
        val yuv = KlippPrecision.sdrYuv; val float = KlippPrecision.highPrecision
        try {
            for (a in listOf(false, true)) for (b in listOf(false, true)) {
                KlippPrecision.sdrYuv = a; KlippPrecision.highPrecision = b
                assertEquals("unclamped $a, float $b", a && b, Headroom.active)
            }
        } finally {
            KlippPrecision.sdrYuv = yuv; KlippPrecision.highPrecision = float
        }
    }

    @Test fun aStillFromAHeadroomFileGetsItsValuesBack() {
        val s = Headroom.HI - Headroom.LO
        fun code(v: Float) = Math.round((v - Headroom.LO) / s * 255)
        // black, white, a middle grey, a colour, and what the file keeps beyond white and black
        val shown = listOf(listOf(0f, 0f, 0f), listOf(1f, 1f, 1f), listOf(0.5f, 0.5f, 0.5f), listOf(0.8f, 0.4f, 0.1f), listOf(1.09f, -0.07f, 0.5f))
        val src = picture(shown.size, 2) { i -> shown[i % shown.size].let { (r, g, b) -> Color.rgb(code(r), code(g), code(b)) } }
        val before = pixels(src)
        val out = Headroom.fix(stored, src)!!
        assertNotSame(src, out)
        assertEquals(src.width to src.height, out.width to out.height)
        for (y in 0..1) shown.forEachIndexed { x, c ->
            near("$c", listOf(255) + c.map { Math.round(it.coerceIn(0f, 1f) * 255) }, out.getPixel(x, y), by = 2)
        }
        assertFalse("the caller's picture is left to it", src.isRecycled)
        assertEquals(before, pixels(src))
    }

    @Test fun otherStillsAreLeftAsTheyAre() {
        val b = plain(10, 200, 30)
        assertSame(b, Headroom.fix(Uri.parse("file:///media/a.mp4"), b))
        assertSame(b, Headroom.fix(null, b))
        assertNull("no frame was read", Headroom.fix(stored, null))
    }

    // ---------------------------------------------------------------- SDR as HLG

    private fun hlg(r: Float, g: Float, b: Float) = floatArrayOf(r, g, b).also { SdrHlg.apply(it) }

    @Test fun graphicsEndAtSdrWhiteAndVideoValuesGoOnPastIt() {
        val white = hlg(1f, 1f, 1f)
        val over = hlg(1.3f, 2f, 1f); val under = hlg(-0.5f, 0f, -1f)
        for (k in 0..2) { assertEquals(white[k], over[k], 0f); assertEquals(0f, under[k], 0f) }
        // the same picture inside 0..1
        for (c in listOf(floatArrayOf(0.2f, 0.6f, 0.9f), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 0f, 0f))) {
            val clamped = c.copyOf().also { SdrHlg.apply(it) }; val wide = c.copyOf().also(SdrHlg::wide)
            for (k in 0..2) assertEquals(clamped[k], wide[k], 1e-5f)
        }
        // above white: brighter, and back again
        val bright = floatArrayOf(1.4f, 1.2f, 1.1f)
        val signal = bright.copyOf().also(SdrHlg::wide)
        assertTrue(signal.all { it > 0.75f && it <= 1f })
        val back = signal.copyOf().also(SdrHlg::toSdr)
        for (k in 0..2) assertEquals(bright[k], back[k], 1e-3f)
        // no light at all: black, no NaN from a power of zero or less
        for (f in listOf<(FloatArray) -> Unit>(SdrHlg::wide, SdrHlg::toSdr)) {
            val dark = floatArrayOf(-0.2f, -0.2f, -0.2f).also(f)
            for (k in 0..2) assertEquals(0f, dark[k], 0f)
        }
    }

    @Test fun theTableHoldsTheSameConversionWithRedRunningFastest() {
        val lut = SdrHlg.lut
        val n = lut.size
        for ((r, g, b) in listOf(Triple(n - 1, 0, 0), Triple(0, n - 1, 0), Triple(0, 0, n - 1), Triple(5, 17, 28), Triple(n - 1, n - 1, n - 1))) {
            val want = hlg(r / (n - 1f), g / (n - 1f), b / (n - 1f))
            val at = ((b * n + g) * n + r) * 3
            for (k in 0..2) assertEquals("$r $g $b channel $k", want[k], lut.data[at + k], 1e-6f)
        }
        assertTrue(lut.data.all { it in 0f..1f })
        val greys = (0 until n).map { lut.data[((it * n + it) * n + it) * 3] }
        assertTrue("greys rise", greys.zipWithNext().all { (a, b) -> b > a })
    }

    @Test fun aTitlesPictureIsConvertedAndItsEdgesKeepTheirTransparency() {
        val white = Color.WHITE; val red = Color.rgb(230, 40, 20)
        val src = picture(4, 2) { listOf(white, Color.argb(128, 255, 255, 255), 0, Color.BLACK, red, red, white, 0)[it] }
        val before = pixels(src)
        val out = SdrHlg.bitmap(src)
        assertNotSame("a picture that can't be written gets a copy", src, out)
        assertEquals(before, pixels(src))
        fun codes(c: Int) = hlg(Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f).map { Math.round(it * 255) }
        val got = pixels(out)
        near("white at 75 %", listOf(255, 191, 191, 191), got[0], by = 0)
        near("half transparent white", listOf(128, 191, 191, 191), got[1], by = 2)
        assertEquals("nothing there", listOf(0, 0), listOf(got[2], got[7]))
        near("black", listOf(255, 0, 0, 0), got[3], by = 0)
        for (i in 4..5) near("red", listOf(255) + codes(red), got[i], by = 0)
        assertEquals(got[0], got[6])
    }

    @Test fun aWritablePictureIsConvertedInPlace() {
        val src = Bitmap.createBitmap(3, 2, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.WHITE) }
        assertSame(src, SdrHlg.bitmap(src))
        pixels(src).forEach { near("white", listOf(255, 191, 191, 191), it, by = 0) }
    }

    // ---------------------------------------------------------------- two stills' colours

    @Test fun coloursApartInBothDirectionsAddUp() {
        val grey = plain(120, 120, 120)
        fun alike(b: Bitmap): Boolean {
            val there = StillColor.alike(grey, b)
            assertEquals("the same asked the other way", there, StillColor.alike(b, grey))
            return there
        }
        // Cb and Cr together: 3.3, 4.4
        assertTrue(alike(plain(120, 120, 126)))
        assertFalse(alike(plain(120, 120, 128)))
        // 2.3 + 2.7: neither alone is too far
        assertFalse(alike(plain(126, 120, 126)))
        // bluer and less red: they don't take each other out
        assertFalse(alike(plain(114, 120, 126)))
        // another brightness is no other conversion
        assertTrue(alike(plain(30, 30, 30)))
    }

    @Test fun aPictureOfTheMeasuresOwnSizeIsComparedAndLeftUsable() {
        // (Android gives the picture itself back when nothing is to be scaled)
        val own = plain(150, 112, 100, 32, 18)
        assertTrue(StillColor.alike(own, plain(150, 112, 100, 640, 360)))
        assertFalse(own.isRecycled)
        assertEquals(Color.rgb(150, 112, 100), own.getPixel(31, 17))
        val writable = own.copy(Bitmap.Config.ARGB_8888, true)
        assertTrue(StillColor.alike(writable, own))
        assertFalse(writable.isRecycled)
    }

    @Test fun strongerColoursAreToldFromTheOriginalButGreysAreNot() {
        val warm = plain(150, 112, 100)
        val strong = StillColor.stronger(warm)
        assertEquals(64 to 36, strong.width to strong.height)
        // half as far again from its own grey (0.213, 0.715, 0.072)
        near("warm", listOf(255, 165, 108, 90), strong.getPixel(20, 20), by = 2)
        assertEquals(Color.rgb(150, 112, 100), warm.getPixel(20, 20))
        assertFalse(StillColor.alike(warm, strong))
        val grey = plain(90, 90, 90)
        near("grey", listOf(255, 90, 90, 90), StillColor.stronger(grey).getPixel(0, 0))
        assertTrue(StillColor.alike(grey, StillColor.stronger(grey)))
    }
}
