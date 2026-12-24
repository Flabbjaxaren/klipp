package se.gendut.klipp

import androidx.media3.effect.BaseGlShaderProgram
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerFxEffect

/**
 * The chroma key's shader (playback and export) against [ChromaKey.apply] (paused pictures): the ready-made colors, one of
 * each kind of spill, and the neutral ones. Drawn over black, so the opacity counts in the values compared.
 */
@RunWith(AndroidJUnit4::class)
class ChromaGpuTest {
    @Test fun theShaderKeysAnyColorAsTheCpuDoes() {
        // every mix of nine levels per channel
        val w = 27; val h = 27
        val image = FloatArray(w * h * 3).also { a -> for (i in 0 until w * h) { a[i * 3] = i / 81 / 8f; a[i * 3 + 1] = i / 9 % 9 / 8f; a[i * 3 + 2] = i % 9 / 8f } }
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        GlHarness(w, h).use { gl ->
            val input = gl.upload(image)
            for (c in listOf(0x00B140, 0x0047BB, 0xE01020, 0xFFD400, 0x00C8C8, 0xFF00FF, 0xFFFFFF, 0x808080, 0x000000)) {
                val key = ChromaKey(c or (0xFF shl 24))
                val p = LayerFxEffect(LayerFx(key), null, LayerFxEffect.KEY, LayerFxEffect.FLATTEN).toGlShaderProgram(ctx, false) as BaseGlShaderProgram
                p.configure(w, h)
                val out = gl.drawFloat(p, input)
                p.release()
                val px = FloatArray(3)
                for (i in 0 until w * h) {
                    for (k in 0..2) px[k] = image[i * 3 + k]
                    val a = key.apply(px)
                    for (k in 0..2) assertEquals("%06x pixel $i channel $k".format(c), px[k] * a, out[i * 3 + k], 0.01f)
                }
            }
        }
    }

    /**
     * Each pixel is read as it is, nothing of its neighbors: hard edges everywhere, in sizes where the coordinates don't come
     * out even (a filtered read mixed in 1/256 of the next pixel there, and the key's opacity was 0.017 off).
     */
    @Test fun thePictureIsReadPixelByPixel() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        for ((w, h) in listOf(27 to 27, 33 to 19, 639 to 361)) {
            val image = FloatArray(w * h * 3) { i -> val p = i / 3; if ((p % w + p / w + i % 3) % 2 == 0) 0f else 1f }
            GlHarness(w, h).use { gl ->
                // (no mask: the pass only copies)
                val p = LayerFxEffect(LayerFx(ChromaKey()), null, LayerFxEffect.MASK, LayerFxEffect.STRAIGHT).toGlShaderProgram(ctx, false) as BaseGlShaderProgram
                p.configure(w, h)
                val out = gl.drawFloat(p, gl.upload(image))
                p.release()
                for (i in image.indices) assertEquals("$w x $h pixel ${i / 3} channel ${i % 3}", image[i], out[i], 1e-6f)
            }
        }
    }
}
