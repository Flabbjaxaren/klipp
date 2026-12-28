package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.FilmFx
import se.gendut.klipp.engine.FilmGl

/**
 * The film's blur-and-halve pass reads each texel once instead of twice. The arithmetic of both orders is mirrored here
 * in 32-bit floats and must agree bit for bit; the GPU's own picture is covered by the instrumented film tests.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class FilmGlPerfTest {
    private fun reflect(i: Int, n: Int): Int { val m = Math.floorMod(i, 2 * n); return if (m >= n) 2 * n - 1 - m else m }

    private class Image(val w: Int, val h: Int) {
        val v = java.util.Random(28).let { r -> FloatArray(w * h) { r.nextFloat() * if (it % 17 == 0) 60f else 1f } }
        var reads = 0
    }

    private fun Image.at(x: Int, y: Int): Float { reads++; return v[reflect(y, h) * w + reflect(x, w)] }

    private fun separate(m: Image, x: Int, y: Int, k: FloatArray): Float {
        val r = k.size / 2
        fun blur(px: Int, py: Int): Float { var s = 0f; for (t in k.indices) s += k[t] * m.at(px, py + t - r); return s }
        return 0.25f * (blur(x, y) + blur(x + 1, y) + blur(x, y + 1) + blur(x + 1, y + 1))
    }

    private fun shared(m: Image, x: Int, y: Int, k: FloatArray): Float {
        val r = k.size / 2
        var s00 = 0f; var s10 = 0f; var s01 = 0f; var s11 = 0f
        var a = m.at(x, y - r); var b = m.at(x + 1, y - r)
        for (t in k.indices) {
            val an = m.at(x, y + t + 1 - r); val bn = m.at(x + 1, y + t + 1 - r)
            s00 += k[t] * a; s10 += k[t] * b; s01 += k[t] * an; s11 += k[t] * bn
            a = an; b = bn
        }
        return 0.25f * (s00 + s10 + s01 + s11)
    }

    @Test fun sharedReadsGiveTheSameBits() {
        val els = FilmFx.Pyramid.ELS
        val parent = els.filter { it.decimate && els[it.parent].k == 0 }.map { it.parent }.distinct().single()
        val k = FilmFx.Pyramid.TAPS[parent]
        assertEquals(13, k.size)
        // small and odd sizes too: the mirrored edges, also when the kernel is wider than the image
        for ((w, h) in listOf(64 to 32, 17 to 9, 4 to 4, 3 to 1)) {
            val old = Image(w, h); val new = Image(w, h)
            val pts = (0 until (h + 1) / 2).flatMap { y -> (0 until (w + 1) / 2).map { x -> x * 2 to y * 2 } }
            assertArrayEquals("$w×$h", IntArray(pts.size) { separate(old, pts[it].first, pts[it].second, k).toRawBits() },
                IntArray(pts.size) { shared(new, pts[it].first, pts[it].second, k).toRawBits() })
            assertEquals(52 * pts.size, old.reads)
            assertEquals(28 * pts.size, new.reads)
        }
    }

    @Test fun theShaderReadsTwoTexelsPerTap() {
        val loop = FilmGl.BLUR_V_HALF.substringAfter("for (int t").substringBefore("a = an")
        assertEquals(2, Regex("""\bat\(""").findAll(loop).count())
    }
}
