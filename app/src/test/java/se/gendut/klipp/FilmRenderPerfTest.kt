package se.gendut.klipp

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FilmFx
import se.gendut.klipp.engine.FilmGl
import se.gendut.klipp.engine.Spektra
import java.io.File

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FilmRenderPerfTest {
    companion object {
        @BeforeClass @JvmStatic fun data() { Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() } }
    }

    private val els = FilmFx.Pyramid.ELS
    private val full = els.indices.filter { els[it].k == 0 }

    private fun noise(n: Int, seed: Long) = java.util.Random(seed).let { r -> FloatArray(n) { r.nextFloat() * if (it % 17 == 0) 60f else 1f } }

    /** One line blurred as the shaders do: mirrored only where the kernel reaches outside. */
    private fun line(v: FloatArray, k: FloatArray, fast: Boolean): FloatArray {
        val r = k.size / 2; val n = v.size
        return FloatArray(n) { a ->
            var s = 0f
            if (fast && a >= r && a + r < n) for (t in k.indices) s += k[t] * v[a + t - r]
            else for (t in k.indices) s += k[t] * v[FilmFx.Pyramid.reflect(a + t - r, n)]
            s
        }
    }

    @Test fun skippingTheMirrorInsideThePictureGivesTheSameBits() {
        for (k in full.map { FilmFx.Pyramid.TAPS[it] } + listOf(FilmFx.smallTaps(0.65), FilmFx.smallTaps(3.5))) for (n in listOf(1, 2, 5, 23, 24, 200)) {
            val v = noise(n, 28)
            assertArrayEquals("${k.size} taps, $n pixels", line(v, k, false).map { it.toRawBits() }.toIntArray(), line(v, k, true).map { it.toRawBits() }.toIntArray())
        }
    }

    @Test fun packedSublayersHoldTheSameValues() {
        val n = FilmFx.LAYER_N
        for (f in listOf(Film(), Film(grainLayers = false), Film(film = "fujifilm_velvia_100", print = null))) {
            val t = FilmFx.setup(f).layerTab
            val p = FilmGl.packLayers(t)
            assertEquals(t.size, p.size)
            for (c in 0..2) for (l in 0..2) for (i in 0 until n)
                assertEquals("${f.film} color $c layer $l at $i", t[(c * 3 + l) * n + i].toRawBits(), p[(c * n + i) * 3 + l].toRawBits())
        }
    }
}
