package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.KlippPrecision
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.LookEffect
import se.gendut.klipp.engine.LookParams
import se.gendut.klipp.engine.PassTimes
import se.gendut.klipp.engine.TetrahedralLutEffect
import java.nio.Buffer
import java.nio.ByteBuffer

/** A GPU's bookkeeping: the uniforms the shaders really declare, what is bound and uploaded, what is alive, and errors on order. */
internal object K90LookupGpu {
    class Draw(val uniforms: Map<String, List<Float>>, val bound: Map<Int, Int>, val vertices: Int) {
        /** The texture the sampler [name] reads. */
        fun texture(name: String) = bound[uniforms.getValue(name).single().toInt()]
    }
    class Image(val width: Int, val height: Int, val bytes: ByteArray) {
        fun rgba(x: Int, y: Int) = List(4) { bytes[(y * width + x) * 4 + it].toInt() and 255 }
    }

    val sources = HashMap<Int, String>()
    var declared = listOf<Pair<String, String>>()
    val values = LinkedHashMap<String, List<Float>>()
    val bound = HashMap<Int, Int>()
    val images = HashMap<Int, Image>()
    val programs = HashSet<Int>()
    val textures = HashSet<Int>()
    val draws = ArrayList<Draw>()
    val errors = ArrayDeque<Int>()
    var unit = 0
    var ids = 0
    var compiles = true
    /** The call ("upload", "draw" or "delete") that leaves an error behind. */
    var failAt: String? = null

    fun reset() {
        sources.clear(); declared = emptyList(); values.clear(); bound.clear(); images.clear(); programs.clear(); textures.clear(); draws.clear(); errors.clear()
        unit = 0; ids = 0; compiles = true; failAt = null
    }
    fun did(call: String) { if (failAt == call) errors += GLES20.GL_OUT_OF_MEMORY }
    fun set(location: Int, v: List<Float>) { values[declared[location].first] = v }
}

@Implements(GLES20::class)
class K90LookupGlShadow {
    companion object {
        private val gpu = K90LookupGpu
        private fun array(l: Int, n: Int, v: FloatArray, at: Int) = gpu.set(l, v.slice(at until at + n))

        @JvmStatic @Implementation fun glGetError(): Int = gpu.errors.removeFirstOrNull() ?: GLES20.GL_NO_ERROR
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = ++gpu.ids
        @JvmStatic @Implementation fun glShaderSource(shader: Int, text: String) { gpu.sources[shader] = text }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (gpu.compiles) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "refused"
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = ""
        @JvmStatic @Implementation fun glCreateProgram(): Int = (++gpu.ids).also { gpu.programs += it }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) {
            gpu.declared += Regex("(?m)^uniform (\\w+) (\\w+);").findAll(gpu.sources.getValue(shader)).map { it.groupValues[2] to it.groupValues[1] }
        }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { gpu.programs -= program; gpu.did("delete") }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) { GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 64; GLES20.GL_ACTIVE_UNIFORMS -> gpu.declared.size; else -> 1 }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) {
            "aFramePosition".toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val (n, t) = gpu.declared[index]
            type[to] = when (t) { "sampler2D" -> GLES20.GL_SAMPLER_2D; "float" -> GLES20.GL_FLOAT; "vec2" -> GLES20.GL_FLOAT_VEC2; "vec3" -> GLES20.GL_FLOAT_VEC3; else -> error(t) }
            n.toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = gpu.declared.indexOfFirst { it.first == name }
        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = gpu.set(l, listOf(x.toFloat()))
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = gpu.set(l, listOf(x))
        @JvmStatic @Implementation fun glUniform2f(l: Int, x: Float, y: Float) = gpu.set(l, listOf(x, y))
        @JvmStatic @Implementation fun glUniform3f(l: Int, x: Float, y: Float, z: Float) = gpu.set(l, listOf(x, y, z))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, count: Int, v: FloatArray, at: Int) = array(l, 1, v, at)
        @JvmStatic @Implementation fun glUniform2fv(l: Int, count: Int, v: FloatArray, at: Int) = array(l, 2, v, at)
        @JvmStatic @Implementation fun glUniform3fv(l: Int, count: Int, v: FloatArray, at: Int) = array(l, 3, v, at)
        @JvmStatic @Implementation fun glActiveTexture(unit: Int) { gpu.unit = unit - GLES20.GL_TEXTURE0 }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { gpu.bound[gpu.unit] = id }
        @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = (++gpu.ids).also { gpu.textures += it } }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) { for (i in 0 until n) gpu.textures -= ids[at + i] }
        @JvmStatic @Implementation fun glTexImage2D(target: Int, level: Int, inner: Int, w: Int, h: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {
            val b = (pixels as ByteBuffer).duplicate()
            gpu.images[gpu.bound.getValue(gpu.unit)] = K90LookupGpu.Image(w, h, ByteArray(b.remaining()).also { b.get(it) })
            gpu.did("upload")
        }
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            gpu.draws += K90LookupGpu.Draw(LinkedHashMap(gpu.values), HashMap(gpu.bound), count)
            gpu.did("draw")
        }
    }
}

/** The LUT's and the look's GPU passes: what they upload, set and draw with, and what they leave behind when the GPU fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90LookupGlShadow::class])
class K90LookupGpuTest {
    private val gpu = K90LookupGpu
    private val restore = KlippPrecision.restoreTextureUnit

    /** 3³ over a domain of its own, every entry another color. */
    private val lut = CubeLut("prov", 3, FloatArray(81) { (it * 37 % 256) / 255f }, floatArrayOf(-1f, -0.5f, 0f), floatArrayOf(2f, 1.5f, 1f))

    @Before fun setUp() { gpu.reset(); PassTimes.enabled = false; PassTimes.resetCounts() }
    @After fun tearDown() { gpu.reset(); PassTimes.enabled = false; PassTimes.resetCounts(); KlippPrecision.restoreTextureUnit = restore }

    private fun pass(e: GlEffect, hdr: Boolean = false) = e.toGlShaderProgram(RuntimeEnvironment.getApplication(), hdr) as BaseGlShaderProgram
    private fun allDeclaredAreSet() = assertEquals(gpu.declared.map { it.first }.toSet(), gpu.draws.last().uniforms.keys)

    /** The uploaded table read where the shader reads it: tile b, red across, green down. */
    private fun assertUploaded(want: CubeLut, id: Int?) {
        val img = gpu.images.getValue(id!!)
        assertEquals(want.texWidth to want.texHeight, img.width to img.height)
        val px = FloatArray(3)
        for (b in 0 until want.size) for (g in 0 until want.size) for (r in 0 until want.size) {
            want.at(r, g, b, px)
            assertEquals("$r $g $b", px.map { Math.round(it * 255f) } + 255, img.rgba(b % want.tilesPerRow * want.size + r, b / want.tilesPerRow * want.size + g))
        }
    }

    @Test fun theLutPassDrawsWithItsTableAndDomain() {
        for (hdr in listOf(false, true)) {
            gpu.reset()
            val p = pass(TetrahedralLutEffect(lut, 0.25f), hdr)
            assertEquals("the picture keeps its size", 1920 to 1080, p.configure(1920, 1080).let { it.width to it.height })
            p.drawFrame(777, 40_000)
            val d = gpu.draws.single()
            allDeclaredAreSet()
            assertEquals(4, d.vertices)
            assertEquals(777, d.texture("uTexSampler"))
            assertUploaded(lut, d.texture("uLut"))
            assertEquals(listOf(3f), d.uniforms["uSize"]); assertEquals(listOf(2f), d.uniforms["uTilesPerRow"])
            assertEquals(listOf(6f, 6f), d.uniforms["uTexSize"])
            assertEquals(lut.domainMin.toList(), d.uniforms["uDomainMin"]); assertEquals(lut.domainMax.toList(), d.uniforms["uDomainMax"])
            assertEquals(listOf(0.25f), d.uniforms["uMix"])
            p.release()
            assertTrue("nothing is left on the GPU", gpu.programs.isEmpty() && gpu.textures.isEmpty())
        }
    }

    @Test fun theLookPassDrawsEverythingAtOnce() {
        val look = Look(exposure = 0.5f, contrast = 0.3f, temp = 0.2f, tint = 0.1f, sat = -0.4f, lut = lut, lutMix = 0.8f)
        val p = pass(LookEffect(look))
        assertEquals(640 to 360, p.configure(640, 360).let { it.width to it.height })
        p.drawFrame(777, 0)
        val d = gpu.draws.single(); val want = LookParams.of(look)
        allDeclaredAreSet()
        assertEquals(777, d.texture("uTexSampler")); assertUploaded(lut, d.texture("uLut"))
        assertEquals(want.scale.toList(), d.uniforms["uScale"])
        assertEquals(listOf(want.contrastFactor), d.uniforms["uContrastFactor"]); assertEquals(listOf(want.satShift), d.uniforms["uSatShift"])
        assertEquals(listOf(1f), d.uniforms["uUseLut"]); assertEquals(listOf(0.8f), d.uniforms["uMix"])
        assertEquals(lut.domainMin.toList(), d.uniforms["uDomainMin"]); assertEquals(lut.domainMax.toList(), d.uniforms["uDomainMax"])
        assertEquals("the next pass finds unit 0 active", 0, gpu.unit)
        KlippPrecision.restoreTextureUnit = false
        p.drawFrame(778, 40_000)
        assertEquals("only the switch puts it back", 1, gpu.unit)
        p.release()
        assertTrue(gpu.programs.isEmpty() && gpu.textures.isEmpty())
    }

    /** No LUT, or one with no strength: the shader is told so, and its sampler still has a whole (neutral) table. */
    @Test fun aLookWithoutALutLeavesItOut() {
        for (look in listOf(Look(exposure = 1f), Look(exposure = 1f, lut = lut, lutMix = 0.004f))) {
            gpu.reset()
            pass(LookEffect(look)).drawFrame(777, 0)
            val d = gpu.draws.single()
            assertEquals(listOf(0f), d.uniforms["uUseLut"])
            assertEquals(listOf(2f), d.uniforms["uSize"])
            assertUploaded(CubeLut.identity(2), d.texture("uLut"))
            assertEquals(listOf(2f, 2f, 2f), d.uniforms["uScale"])
        }
    }

    private fun effects() = listOf<GlEffect>(TetrahedralLutEffect(lut, 1f), LookEffect(Look(lut = lut)))

    @Test fun aPassThatCannotBeMadeLeavesNothingBehind() {
        for (e in effects()) {
            gpu.reset(); gpu.failAt = "upload"
            assertThrows(VideoFrameProcessingException::class.java) { pass(e) }
            assertTrue("no room for the table", gpu.programs.isEmpty() && gpu.textures.isEmpty())
            gpu.reset(); gpu.compiles = false
            assertThrows(VideoFrameProcessingException::class.java) { pass(e) }
            assertTrue("no table for shaders that don't compile", gpu.textures.isEmpty() && gpu.images.isEmpty())
        }
    }

    @Test fun aFailedDrawSaysWhichFrame() {
        for (e in effects()) {
            gpu.reset()
            val p = pass(e)
            gpu.failAt = "draw"
            assertEquals(40_000L, assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(777, 40_000) }.presentationTimeUs)
            gpu.failAt = null
            p.drawFrame(777, 80_000)
            assertEquals("the next frame is drawn", 2, gpu.draws.size)
            gpu.failAt = "delete"
            assertThrows(VideoFrameProcessingException::class.java) { p.release() }
        }
    }

    /** With the stages timed (diagnostics) a frame is drawn as before, and counted also when it fails. */
    @Test fun timedPassesAreCounted() {
        PassTimes.enabled = true
        for (e in effects()) {
            val p = pass(e)
            p.drawFrame(777, 0)
            gpu.failAt = "draw"
            assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(777, 40_000) }
            gpu.reset()
        }
        assertEquals(mapOf("lut" to 2L, "look" to 2L), PassTimes.counts())
    }
}
