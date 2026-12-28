package se.gendut.klipp

import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import androidx.media3.common.util.GlUtil
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FilmGl
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Spektra
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/**
 * The film's exact output, for comparing two builds on the same device: every case logs a SHA-256 of the raw float bits
 * (tag FilmPrecision). The hashes depend on the GPU and its driver, so none is written here. What the test itself
 * requires is that a reused program gives the same bits for the same picture and time, whatever it drew in between.
 */
@RunWith(AndroidJUnit4::class)
class FilmPrecisionTest {
    /** [peak]: the brightest input value; above 1 the picture also gets slightly negative values. */
    private class Case(val name: String, val w: Int, val h: Int, val film: Film, val refShort: Int = 0,
                       val wide: Boolean = false, val curve: Int = 1, val mix: Float = 1f, val peak: Float = 1f)

    /** 960 pixels across this format are as large on the film as 3840 across 35 mm: a 4K frame's kernels and grain. */
    private val format4k = 35f * 960 / 3840

    private val cases = listOf(
        Case("default 4K ref", 960, 540, Film(), refShort = 2160),
        Case("all effects 4K pixels", 960, 540, Film(format = format4k, grainClouds = 1f, diffusion = "black_pro_mist",
            enlargerDiffusion = "glimmerglass", boostEv = 1f, scanBlur = 0.8f), wide = true, peak = 4f),
        Case("wide", 321, 181, Film(format = format4k), wide = true, peak = 4f),
        Case("HDR base", 321, 181, Film(), wide = true, curve = 2, peak = 1.94f),
        Case("HDR print, mix", 321, 181, Film(), wide = true, curve = 3, mix = 0.6f),
        Case("log print", 321, 181, Film(input = OpenDrt.Input.SLOG3.key), wide = true, curve = 4),
        Case("effects only", 321, 181, Film(effectsOnly = true, enlargerDiffusion = "pro_mist"), wide = true, peak = 2f),
        Case("SDR over 1", 181, 321, Film(halation = 3f, scatter = 2f, halationSize = 2f), peak = 1.2f),
        Case("slide", 181, 321, Film(film = "fujifilm_velvia_100", print = null, grainLayers = false)),
        // smaller than the largest blur: its taps mirror more than once
        Case("tiny", 17, 7, Film(format = format4k, enlargerDiffusion = "cinebloom"), wide = true, peak = 4f),
        Case("one column", 1, 9, Film(), refShort = 2160),
    )

    @Before fun init() {
        Spektra.init(InstrumentationRegistry.getInstrumentation().targetContext)
        GlHarness(16, 16).use { assertTrue("the device renders to float textures", FilmGl.floatTargets()) }
    }

    /** Gradients, skin and foliage with hard edges between them, fine lines, saturated lights and near-black. */
    private fun picture(w: Int, h: Int, peak: Float) = FloatArray(w * h * 3).also { a ->
        fun set(i: Int, r: Float, g: Float, b: Float) { a[i] = r; a[i + 1] = g; a[i + 2] = b }
        for (y in 0 until h) for (x in 0 until w) {
            val i = (y * w + x) * 3
            val u = (x + 0.5f) / w; val v = (y + 0.5f) / h
            when {
                v < 0.25f -> set(i, u * peak, u * peak, u * peak)
                v < 0.5f -> when ((u * 6).toInt()) {
                    0 -> set(i, 0.78f, 0.58f, 0.48f)
                    1 -> set(i, 0.24f, 0.38f, 0.16f)
                    2 -> set(i, peak, 0.05f, 0.02f)
                    3 -> set(i, 0.03f, 0.10f, peak)
                    4 -> set(i, 0.01f, 0.012f, 0.015f)
                    else -> if (peak > 1f) set(i, -0.03f, 0.5f, 0.9f) else set(i, 0f, 0.5f, 0.9f)
                }
                v < 0.75f -> if (x % 4 < 2) set(i, 0.85f, 0.82f, 0.75f) else set(i, 0.12f, 0.14f, 0.2f)
                else -> set(i, 0.2f + 0.5f * u, 0.45f, 0.7f - 0.5f * u)
            }
            // a point light at full strength, for the halation and the diffusion filters
            if (kotlin.math.abs(u - 0.7f) < 0.02f && kotlin.math.abs(v - 0.85f) < 0.03f) set(i, peak, peak, 0.9f * peak)
        }
    }

    private fun sha(a: FloatArray): String {
        val b = ByteBuffer.allocate(a.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (v in a) b.putInt(v.toRawBits())
        return MessageDigest.getInstance("SHA-256").digest(b.array()).joinToString("") { "%02x".format(it) }
    }

    /** Draws [p] at another size (into a target of that size, result unused), so its images are made anew. */
    private fun drawAt(p: FilmGl.Program, w: Int, h: Int, input: Int) {
        p.configure(w, h)
        val out = GlUtil.createTexture(w, h, true)
        val fbo = GlUtil.createFboForTexture(out)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, w, h)
        p.drawFrame(input, 80_000)
        GlUtil.checkGlError()
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, intArrayOf(fbo), 0)
        GLES20.glDeleteTextures(1, intArrayOf(out), 0)
    }

    private fun run(c: Case, gl: GlHarness, fused: Boolean) {
        val label = "${c.name} ${c.w}x${c.h} ${if (fused) "fused" else "split"}"
        FilmGl.fusedBlur = fused
        val image = picture(c.w, c.h, c.peak)
        val input = gl.upload(image)
        val other = gl.upload(FloatArray(image.size) { image[image.size - 1 - it] })
        val p = FilmGl.Program(c.film, null, false, refShort = c.refShort, fixedMix = c.mix, wide = c.wide, curve = c.curve)
        try {
            p.configure(c.w, c.h)
            val first = gl.drawFloat(p, input, 40_000)
            assertFalse("$label: fell back to color only", p.usingColorOnly)
            Log.i("FilmPrecision", "$label ${sha(first)}")
            assertTrue("$label: a value is not finite", first.all { it.isFinite() })

            val between = gl.drawFloat(p, other, 120_000)
            assertFalse("$label: another picture gave the same result", first.contentEquals(between))
            assertTrue("$label: differs after another picture", first.contentEquals(gl.drawFloat(p, input, 40_000)))

            // a smaller size with other padding; the input is read only within it
            drawAt(p, (c.w / 2).coerceAtLeast(1), (c.h / 2).coerceAtLeast(1), input)
            p.configure(c.w, c.h)
            assertTrue("$label: differs after another size", first.contentEquals(gl.drawFloat(p, input, 40_000)))
            assertFalse("$label: fell back to color only later", p.usingColorOnly)

            // the grain is really there: another time gives another picture
            if (c.w * c.h > 1000) assertFalse("$label: no grain", first.contentEquals(gl.drawFloat(p, input, 80_000)))
        } finally {
            p.release()
            GLES20.glDeleteTextures(2, intArrayOf(input, other), 0)
        }
    }

    @Test fun sameBitsForTheSameFrame() {
        val start = SystemClock.elapsedRealtime()
        val before = FilmGl.fusedBlur
        try {
            for ((i, c) in cases.withIndex()) GlHarness(c.w, c.h).use { gl ->
                if (i == 0) Log.i("FilmPrecision", "GPU ${GLES20.glGetString(GLES20.GL_RENDERER)}, ${GLES20.glGetString(GLES20.GL_VERSION)}")
                for (fused in listOf(true, false)) run(c, gl, fused)
            }
        } finally { FilmGl.fusedBlur = before }
        Log.i("FilmPrecision", "took ${SystemClock.elapsedRealtime() - start} ms")
    }

    /** One control's levels in rising order; the first is the picture without it. */
    private class Sweep(val name: String, vararg val levels: Pair<String, Film>)

    /**
     * [clean] = the stock without grain, halation, scatter, diffusion, glare and sharpening, so each control is alone.
     * The highest levels are the largest a project can hold ([Film.fromJson]).
     */
    private fun sweeps(clean: Film): List<Sweep> {
        fun grain(amount: Float, size: Float = 1f) = clean.copy(grain = true, grainAmount = amount, grainSize = size)
        fun optics(f: Film, halation: Float, scatter: Float, strength: Float) =
            f.copy(halation = halation, scatter = scatter, diffusion = "black_pro_mist", diffusionStrength = strength)
        return listOf(
            Sweep("grainAmount", "0" to grain(0f), "0.5" to grain(0.5f), "1" to grain(1f), "10" to grain(10f)),
            // (no zero of its own: compared with the amount at 0, which has the same grain blur)
            Sweep("grainSize", "amount 0" to grain(0f), "0.1" to grain(1f, 0.1f), "1" to grain(1f), "10" to grain(1f, 10f)),
            Sweep("halation", "0" to clean, "0.5" to clean.copy(halation = 0.5f), "1" to clean.copy(halation = 1f),
                "30" to clean.copy(halation = Film.HALATION_MAX)),
            Sweep("scatter", "0" to clean, "0.5" to clean.copy(scatter = 0.5f), "1" to clean.copy(scatter = 1f), "3" to clean.copy(scatter = 3f)),
        ) + listOf("glimmerglass", "black_pro_mist", "pro_mist", "cinebloom").map { key ->
            fun diffusion(strength: Float) = clean.copy(diffusion = key, diffusionStrength = strength)
            Sweep(key, "off" to clean, "0.125" to diffusion(0.125f), "0.5" to diffusion(0.5f), "2" to diffusion(2f))
        } + listOf(
            Sweep("optics", "off" to clean, "low" to optics(clean, 0.5f, 0.5f, 0.125f), "normal" to optics(clean, 1f, 1f, 0.5f),
                "max" to optics(clean, Film.HALATION_MAX, 3f, 2f)),
            Sweep("optics+grain", "off" to clean, "low" to optics(grain(0.5f, 0.1f), 0.5f, 0.5f, 0.125f),
                "normal" to optics(grain(1f), 1f, 1f, 0.5f), "max" to optics(grain(10f, 10f), Film.HALATION_MAX, 3f, 2f)),
            Sweep("defaults", "off" to clean, "on" to Film(film = clean.film, print = clean.print, format = clean.format)),
        )
    }

    private fun difference(a: FloatArray, b: FloatArray) = a.indices.sumOf { kotlin.math.abs(a[it] - b[it]).toDouble() } / a.size

    /**
     * Every strength at two times, for comparing two builds: a hash per picture (tag FilmSweep). Each level must move
     * the picture further from the one without the effect, and only grain may change with the time.
     */
    @Test fun strengthSweep() {
        val w = 320; val h = 180
        val times = listOf(40_000L, 80_000L)
        val before = FilmGl.fusedBlur
        try {
            FilmGl.fusedBlur = true
            GlHarness(w, h).use { gl ->
                Log.i("FilmSweep", "GPU ${GLES20.glGetString(GLES20.GL_RENDERER)}, ${GLES20.glGetString(GLES20.GL_VERSION)}")
                val input = gl.upload(picture(w, h, 1f))

                fun draw(label: String, film: Film): List<FloatArray> {
                    val p = FilmGl.Program(film, null, false)
                    try {
                        p.configure(w, h)
                        return times.map { t ->
                            val a = gl.drawFloat(p, input, t)
                            Log.i("FilmSweep", "$label ${t / 1000}ms ${sha(a)}")
                            assertFalse("$label: fell back to color only", p.usingColorOnly)
                            assertTrue("$label: a value is not finite", a.all { it.isFinite() })
                            a
                        }
                    } finally { p.release() }
                }

                for ((stock, paper) in listOf("kodak_portra_400" to "kodak_portra_endura", "fujifilm_velvia_100" to null)) {
                    // 2.92 mm across 320 pixels: a pixel is as large on the film as in 4K on 35 mm
                    val clean = Film(film = stock, print = paper, format = 2.92f, grain = false, halation = 0f, scatter = 0f,
                        sharpen = 0f, glare = false)
                    for (s in sweeps(clean)) {
                        var none: FloatArray? = null
                        var last = 0.0
                        for ((level, film) in s.levels) {
                            val label = "$stock ${s.name} $level"
                            val (a, b) = draw(label, film)
                            if (film.grain && film.grainAmount > 0f) assertFalse("$label: the grain stands still", a.contentEquals(b))
                            else assertTrue("$label: changes with the time without grain", a.contentEquals(b))
                            val ref = none
                            if (ref == null) none = a else {
                                val d = difference(ref, a)
                                assertTrue("$label: no stronger than the level below ($d, $last)", d > last)
                                last = d
                            }
                        }
                    }
                    // switched off, the grain's own settings mean nothing
                    val off = draw("$stock grain off", clean)
                    val set = draw("$stock grain off, amount and size 10", clean.copy(grainAmount = 10f, grainSize = 10f))
                    for (i in times.indices) assertTrue("$stock: grain that is off changes the picture", off[i].contentEquals(set[i]))
                }
                GLES20.glDeleteTextures(1, intArrayOf(input), 0)
            }
        } finally { FilmGl.fusedBlur = before }
    }
}
