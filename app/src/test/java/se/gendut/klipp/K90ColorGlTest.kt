package se.gendut.klipp

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import org.robolectric.util.ReflectionHelpers
import org.robolectric.util.ReflectionHelpers.ClassParameter
import se.gendut.klipp.engine.CubeLut
import se.gendut.klipp.engine.Curve
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.HslCurve
import se.gendut.klipp.engine.HslCurves
import se.gendut.klipp.engine.HslKind
import se.gendut.klipp.engine.LiveGrades
import se.gendut.klipp.engine.MotionBlur
import se.gendut.klipp.engine.MotionBlurEffect
import se.gendut.klipp.engine.NodeKeyLink
import se.gendut.klipp.engine.Occlusion
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.StabMatrix
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import java.nio.Buffer
import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.sqrt

/** A GPU in memory: the uniforms are the ones the shaders' own source declares, and everything made and let go is noted. */
internal object K90ColorGl {
    class Draw(val u: Map<String, List<Float>>, val fbo: Int, val viewport: List<Int>)
    class Upload(val tex: Int, val w: Int, val h: Int)
    class Uniform(val name: String, val type: Int)

    private var ids = 100
    fun id() = ++ids
    val sources = HashMap<Int, String>()
    val programs = HashMap<Int, MutableList<Uniform>>()
    val values = HashMap<Pair<Int, Int>, List<Float>>()
    val draws = ArrayList<Draw>()
    val uploads = ArrayList<Upload>()
    val textures = HashSet<Int>()
    val framebuffers = HashSet<Int>()
    val livePrograms = HashSet<Int>()
    var program = 0
    var texture = 0
    var fbo = 0
    var viewport = listOf(0, 0, 0, 0)
    var context = 1L
    var compiles = true
    /** The upload (from 1) after which the GPU is out of memory; 0 = never. */
    var failsAtUpload = 0
    var failsAtDraw = false
    var error = 0

    fun reset() {
        for (m in listOf(sources, programs, values)) m.clear()
        for (c in listOf(draws, uploads, textures, framebuffers, livePrograms)) c.clear()
        program = 0; texture = 0; fbo = 5; viewport = listOf(1, 2, 30, 40)
        context = 1L; compiles = true; failsAtUpload = 0; failsAtDraw = false; error = 0
    }

    private val declared = Regex("""^\s*uniform\s+(?:(?:lowp|mediump|highp)\s+)?(\w+)\s+(\w+)\s*;""", RegexOption.MULTILINE)
    fun attach(program: Int, shader: Int) {
        val list = programs.getOrPut(program) { ArrayList() }
        for (m in declared.findAll(sources[shader].orEmpty())) {
            val (type, name) = m.destructured
            if (list.any { it.name == name }) continue
            list += Uniform(name, when (type) {
                "sampler2D" -> GLES20.GL_SAMPLER_2D
                "float" -> GLES20.GL_FLOAT
                "int" -> GLES20.GL_INT
                "vec2" -> GLES20.GL_FLOAT_VEC2
                "vec3" -> GLES20.GL_FLOAT_VEC3
                "vec4" -> GLES20.GL_FLOAT_VEC4
                "mat3" -> GLES20.GL_FLOAT_MAT3
                else -> throw AssertionError("a uniform of type $type")
            })
        }
    }

    fun put(location: Int, v: List<Float>) { values[program to location] = v }
    fun put(location: Int, v: FloatArray, at: Int, n: Int) = put(location, v.slice(at until at + n))
}

@Implements(EGL14::class)
class K90ColorEglShadow {
    companion object {
        @JvmStatic @Implementation fun eglGetCurrentContext(): EGLContext =
            ReflectionHelpers.callConstructor(EGLContext::class.java, ClassParameter.from(Long::class.javaPrimitiveType, K90ColorGl.context))
    }
}

@Implements(GLES20::class)
class K90ColorGlShadow {
    companion object {
        private val gl get() = K90ColorGl
        private fun name(text: String, out: ByteArray, at: Int) { text.toByteArray().copyInto(out, at) }

        @JvmStatic @Implementation fun glGetError(): Int = gl.error.also { gl.error = 0 }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = gl.id()
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) { gl.sources[shader] = source }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (gl.compiles) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "line 1: no"
        @JvmStatic @Implementation fun glCreateProgram(): Int = gl.id().also { gl.livePrograms += it }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) = gl.attach(program, shader)
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { gl.livePrograms -= program }
        @JvmStatic @Implementation fun glUseProgram(program: Int) { gl.program = program }
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = ""
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) {
                GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 32
                GLES20.GL_ACTIVE_UNIFORMS -> gl.programs[program]?.size ?: 0
                else -> 1
            }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) =
            name("aFramePosition", name, no)
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val u = gl.programs.getValue(program)[index]
            type[to] = u.type
            name(u.name, name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = gl.programs.getValue(program).indexOfFirst { it.name == name }

        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = gl.put(l, listOf(x.toFloat()))
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = gl.put(l, listOf(x))
        @JvmStatic @Implementation fun glUniform1iv(l: Int, n: Int, v: IntArray, at: Int) = gl.put(l, listOf(v[at].toFloat()))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, n: Int, v: FloatArray, at: Int) = gl.put(l, v, at, 1)
        @JvmStatic @Implementation fun glUniform2fv(l: Int, n: Int, v: FloatArray, at: Int) = gl.put(l, v, at, 2)
        @JvmStatic @Implementation fun glUniform3fv(l: Int, n: Int, v: FloatArray, at: Int) = gl.put(l, v, at, 3)
        @JvmStatic @Implementation fun glUniform4fv(l: Int, n: Int, v: FloatArray, at: Int) = gl.put(l, v, at, 4)
        @JvmStatic @Implementation fun glUniformMatrix3fv(l: Int, n: Int, turned: Boolean, v: FloatArray, at: Int) = gl.put(l, v, at, 9)

        @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = gl.id().also { gl.textures += it } }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) { for (i in 0 until n) gl.textures -= ids[at + i] }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { gl.texture = id }
        @JvmStatic @Implementation fun glTexImage2D(target: Int, level: Int, internal: Int, w: Int, h: Int, border: Int, format: Int, type: Int, pixels: Buffer?) {
            gl.uploads += K90ColorGl.Upload(gl.texture, w, h)
            if (gl.uploads.size == gl.failsAtUpload) gl.error = GLES20.GL_OUT_OF_MEMORY
        }
        @JvmStatic @Implementation fun glGenFramebuffers(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = gl.id().also { gl.framebuffers += it } }
        @JvmStatic @Implementation fun glDeleteFramebuffers(n: Int, ids: IntArray, at: Int) { for (i in 0 until n) gl.framebuffers -= ids[at + i] }
        @JvmStatic @Implementation fun glBindFramebuffer(target: Int, id: Int) { gl.fbo = id }
        @JvmStatic @Implementation fun glCheckFramebufferStatus(target: Int): Int = GLES20.GL_FRAMEBUFFER_COMPLETE
        @JvmStatic @Implementation fun glViewport(x: Int, y: Int, w: Int, h: Int) { gl.viewport = listOf(x, y, w, h) }
        @JvmStatic @Implementation fun glGetIntegerv(what: Int, out: IntArray, at: Int) {
            when (what) {
                GLES20.GL_VIEWPORT -> gl.viewport.forEachIndexed { i, v -> out[at + i] = v }
                GLES20.GL_FRAMEBUFFER_BINDING -> out[at] = gl.fbo
                else -> out[at] = 4096
            }
        }
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            val u = gl.programs.getValue(gl.program).mapIndexedNotNull { i, it -> gl.values[gl.program to i]?.let { v -> it.name to v } }.toMap()
            gl.draws += K90ColorGl.Draw(u, gl.fbo, gl.viewport)
            if (gl.failsAtDraw) gl.error = GLES20.GL_INVALID_OPERATION
        }
    }
}

/**
 * The node's, the key's and the motion blur's GL passes: what each frame is drawn with, what is sent to the GPU again,
 * and that everything made there is let go. (What the shaders make of it needs a GPU and isn't seen here.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90ColorGlShadow::class, K90ColorEglShadow::class])
class K90ColorGlTest {
    private val gl = K90ColorGl
    private val ctx = RuntimeEnvironment.getApplication()

    @Before fun setUp() = gl.reset()

    private fun open(e: GlEffect, w: Int = 8, h: Int = 4) = (e.toGlShaderProgram(ctx, false) as BaseGlShaderProgram).apply { configure(w, h) }
    private fun last(name: String) = gl.draws.last().u.getValue(name)
    private fun assertUniform(name: String, vararg want: Float, draw: K90ColorGl.Draw = gl.draws.last()) =
        want.toList().zip(draw.u.getValue(name).also { assertEquals(name, want.size, it.size) }).forEach { (a, b) -> assertEquals(name, a, b, 1e-4f) }

    private val sat = GradeNode(1, sat = 1.2f)

    // ------------------------------------------------------------------ the node's pass

    @Test fun aTrackedWindowIsDrawnWhereItIsInEachFrame() {
        val track = WindowTrack(1.0, 0.5, floatArrayOf(0f, 0.2f), floatArrayOf(0f, -0.1f), floatArrayOf(1f, 2f), floatArrayOf(1f, 1f), 0f, floatArrayOf(0f, (PI / 2).toFloat()))
        val n = sat.copy(win = Window(shape = 2, cx = 0.3f, cy = 0.5f, rx = 0.1f, ry = 0.2f, soft = 0.4f, invert = true, track = track))
        val p = open(GradeNodeEffect(n.params(), clock = { us -> if (us < 0) null else 1.0 + us / 1e6 }))
        p.drawFrame(7, 250_000)
        assertUniform("uUseWin", 1f)
        assertUniform("uWin", 0.4f, 0.45f, 0.15f, 0.3f)
        assertUniform("uWinOpt", 2f, 0.4f, 1f)
        assertUniform("uWinRot", sqrt(0.5f), sqrt(0.5f))
        // a frame outside the clip has no source time: the window as it was placed
        p.drawFrame(7, -1)
        assertUniform("uWin", 0.3f, 0.5f, 0.1f, 0.2f)
        assertUniform("uWinRot", 1f, 0f)
        p.release()
        val untimed = open(GradeNodeEffect(n.params()))
        untimed.drawFrame(7, 250_000)
        assertUniform("uWin", 0.3f, 0.5f, 0.1f, 0.2f)
        untimed.release()
    }

    @Test fun aSizeNotKnownYetKeepsTheOneBefore() {
        val p = open(GradeNodeEffect(sat.params()))
        for (size in listOf(8 to 4, 0 to 0, 16 to 0)) {
            p.configure(size.first, size.second)
            p.drawFrame(7, 0)
            assertUniform("uAspect", 2f)
            assertUniform("uTexel", 1f / 8, 1f / 4)
        }
        assertUniform("uUseWin", 0f)
        assertUniform("uUseQual", 0f)
        p.release()
    }

    /** While a control is dragged the values come every frame; a table is sent to the GPU only when it is another. */
    @Test fun liveValuesSendOnlyTheTablesThatChanged() {
        val clip = 900_001L
        val p = open(GradeNodeEffect(sat.params(), live = clip to 1))
        assertEquals(3, gl.uploads.size)
        val (curves, lut, hsl) = gl.uploads.map { it.tex }
        fun sent(n: GradeNode): List<Triple<Int, Int, Int>> {
            LiveGrades.put(clip, n)
            gl.uploads.clear()
            p.drawFrame(7, 0)
            assertUniform("uSat", n.sat)
            return gl.uploads.map { Triple(it.tex, it.w, it.h) }
        }
        val curved = GradeNode(1, sat = 0.9f, curveY = Curve(listOf(0f to 0.1f, 1f to 1f)))
        assertEquals(listOf(Triple(curves, GradeNode.CURVE_N, 3)), sent(curved))
        assertUniform("uUseCurves", 1f)
        assertEquals("the same curve, other saturation", emptyList<Any>(), sent(curved.copy(sat = 0.5f)))

        val hued = curved.copy(hsl = HslCurves().with(HslKind.HUE_SAT, HslCurve(listOf(0.5f to 0.7f))))
        assertEquals(listOf(Triple(hsl, HslCurve.TABLE, 6)), sent(hued))
        assertUniform("uUseHsl", 1f)
        assertEquals(emptyList<Any>(), sent(hued.copy(sat = 0.4f)))

        val tabled = hued.copy(sdrToHlg = true)
        val table = tabled.params().lut!!
        assertEquals(listOf(Triple(lut, table.texWidth, table.texHeight)), sent(tabled))
        assertUniform("uUseLut", 1f)
        assertUniform("uLutSize", table.size.toFloat())
        assertUniform("uLutTex", table.texWidth.toFloat(), table.texHeight.toFloat())

        // all of it taken off again
        val none = CubeLut.identity(2)
        assertEquals(setOf(Triple(curves, GradeNode.CURVE_N, 3), Triple(hsl, HslCurve.TABLE, 6), Triple(lut, none.texWidth, none.texHeight)), sent(sat).toSet())
        for (u in listOf("uUseCurves", "uUseHsl", "uUseLut")) assertUniform(u, 0f)
        assertUniform("uLutSize", 2f)
        p.release()
        assertTrue(gl.textures.isEmpty())
    }

    @Test fun onlyTheMainPlayersFramesAreCounted() {
        val clip = 900_002L
        val before = Occlusion.mainFrames(clip)
        val layer = open(GradeNodeEffect(sat.params(), live = clip to 1))
        layer.drawFrame(7, 0)
        assertEquals(before, Occlusion.mainFrames(clip))
        val main = open(GradeNodeEffect(sat.params(), live = clip to 1, main = true))
        main.drawFrame(7, 0); main.drawFrame(7, 40_000)
        assertEquals(before + 2, Occlusion.mainFrames(clip))
        layer.release(); main.release()
    }

    @Test fun theWideRangeAndTheFilmsStandInReachTheShader() {
        val plain = open(GradeNodeEffect(sat.params()))
        plain.drawFrame(7, 0)
        assertUniform("uWideGrade", 0f)
        assertFalse("the usual shader knows no film", "uWideFilm" in gl.draws.last().u)
        plain.release()
        val film = open(GradeNodeEffect(sat.params(), wideGrade = true, filmFallback = 3))
        film.drawFrame(7, 0)
        assertUniform("uWideGrade", 1f)
        assertUniform("uWideFilm", 3f)
        film.release()
    }

    // ------------------------------------------------------------------ the key for the film's pass

    @Test fun theKeyIsDrawnBesideThePictureAndTheTargetPutBack() {
        val link = NodeKeyLink(keyed = true)
        val p = open(GradeNodeEffect(sat.copy(win = Window(shape = 1)).params(), link = link))
        assertNull("nothing drawn yet", link.key())
        p.drawFrame(7, 0)
        val (picture, key) = gl.draws
        assertUniform("uKeyOut", 0f, draw = picture)
        assertEquals(5, picture.fbo)
        assertUniform("uKeyOut", 1f, draw = key)
        assertTrue(key.fbo in gl.framebuffers)
        assertEquals(listOf(0, 0, 8, 4), key.viewport)
        assertEquals("the picture's own target again", 5, gl.fbo)
        assertEquals(listOf(1, 2, 30, 40), gl.viewport)
        val first = link.key()!!

        p.drawFrame(7, 40_000)
        assertEquals("the same size: the same texture", first, link.key())
        p.configure(16, 8)
        p.drawFrame(7, 80_000)
        assertNotEquals(first, link.key())
        assertFalse("the old one is let go", first in gl.textures)
        assertEquals(1, gl.framebuffers.size)

        // another player's context never sees it
        gl.context = 2
        assertNull(link.key())
        link.clear(); link.release()
        gl.context = 1
        assertNotNull(link.key())

        p.release()
        assertNull(link.key())
        assertTrue(gl.textures.isEmpty() && gl.framebuffers.isEmpty() && gl.livePrograms.isEmpty())
    }

    @Test fun withoutAWindowOrQualifierTheFilmAppliesEverywhere() {
        val clip = 900_003L
        val link = NodeKeyLink(keyed = true)
        val p = open(GradeNodeEffect(sat.copy(qual = Qualifier(on = true, hue = 120f, invert = true)).params(), live = clip to 1, link = link))
        p.drawFrame(7, 0)
        assertUniform("uUseQual", 1f)
        assertUniform("uQualInv", 1f)
        assertNotNull(link.key())
        LiveGrades.put(clip, sat)
        gl.draws.clear()
        p.drawFrame(7, 40_000)
        assertEquals("no key pass", 1, gl.draws.size)
        assertNull("last frame's key isn't used", link.key())
        p.release()
        assertTrue(gl.textures.isEmpty() && gl.framebuffers.isEmpty())
    }

    // ------------------------------------------------------------------ failures

    @Test fun aPassThatCannotStartLeavesNothingBehind() {
        gl.failsAtUpload = 3
        assertThrows(VideoFrameProcessingException::class.java) { open(GradeNodeEffect(sat.params())) }
        assertEquals(3, gl.uploads.size)
        assertTrue("textures left: ${gl.textures}", gl.textures.isEmpty())
        assertTrue("programs left: ${gl.livePrograms}", gl.livePrograms.isEmpty())
        gl.reset()
        gl.compiles = false
        assertThrows(VideoFrameProcessingException::class.java) { open(GradeNodeEffect(sat.params())) }
        assertTrue(gl.textures.isEmpty())
    }

    @Test fun anErrorWhileDrawingTellsWhichFrame() {
        val path = WindowTrack(0.0, 0.1, FloatArray(3), FloatArray(3), FloatArray(3) { 1f }, FloatArray(3) { 1f }, 0f)
        for (e in listOf(GradeNodeEffect(sat.params()), MotionBlurEffect(MotionBlur(path), null) { 0.1 })) {
            val p = open(e)
            gl.failsAtDraw = true
            assertEquals(40_000L, assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 40_000) }.presentationTimeUs)
            gl.failsAtDraw = false
            p.drawFrame(7, 80_000)
            p.release()
        }
        assertTrue(gl.livePrograms.isEmpty())
    }

    // ------------------------------------------------------------------ motion blur and stabilization

    /** A camera moving right and down at an even pace. */
    private val pan = WindowTrack(0.0, 0.1, floatArrayOf(0f, 0.1f, 0.2f), floatArrayOf(0f, 0.05f, 0.1f), FloatArray(3) { 1f }, FloatArray(3) { 1f }, 0f)
    private val clock = { us: Long -> if (us < 0) null else us / 1e6 }

    @Test fun theSmearIsTheCamerasMovementDuringTheShutter() {
        // (a flow whose file is gone: the camera's movement is used instead)
        val p = open(MotionBlurEffect(MotionBlur(pan, 180f, "k90-no-such-flow"), null, clock))
        p.drawFrame(7, 100_000)
        assertUniform("uBlur", 0.05f, -0.025f) // (texture coordinates have y up)
        p.drawFrame(7, -1)
        assertUniform("uBlur", 0f, 0f)
        p.release()
        // twice as long would be 0.11 of the picture: cut to the longest, in the same direction
        val long = open(MotionBlurEffect(MotionBlur(pan, 360f), null, clock), 0, 0)
        long.drawFrame(7, 100_000)
        val (x, y) = last("uBlur")
        assertEquals(MotionBlur.MAX, hypot(x, y), 1e-4f)
        assertEquals(-0.5f, y / x, 1e-3f)
        long.release()
        // a tripod takes all of the movement out: nothing is left to smear
        val still = open(MotionBlurEffect(MotionBlur(pan, 360f), Stabilization(pan, 1f, 1, 1.5f), clock))
        still.drawFrame(7, 100_000)
        assertUniform("uBlur", 0f, 0f)
        still.release()
        assertTrue(gl.livePrograms.isEmpty())
    }

    @Test fun theTripodMovesEachFrameToThePathsMiddle() {
        val stab = Stabilization(pan, 1f, 1, 1.5f)
        val m = StabMatrix(stab, clock)
        m.configure(1000, 500)
        assertEquals(0, m.configure(0, 0).width) // (not known yet: the size before is kept)
        assertTrue("no source time: the frame as it is", m.getMatrix(-1).isIdentity)
        val v = FloatArray(9)
        m.getMatrix(0).getValues(v)
        val z = stab.zoom(2f)
        assertTrue("zoom $z", z > 1.15f && z < 1.3f)
        assertEquals(z, v[0], 1e-3f)
        assertEquals("a tenth of the width to the right", 0.2f * z, v[2], 1e-3f)
        assertEquals("and a twentieth of the height down", -0.1f * z, v[5], 1e-3f)
        m.getMatrix(100_000).getValues(v)
        assertEquals("the middle frame stays", 0f, v[2], 1e-3f)
    }
}
