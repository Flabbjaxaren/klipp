package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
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
import se.gendut.klipp.engine.Headroom
import se.gendut.klipp.engine.SdrHlg
import java.util.Locale

/** What the GPU of these tests was given. Its programs have the attributes and uniforms their own source declares. */
object K90BrightGl {
    class Draw(val source: String, val texture: Int, val uniforms: Map<String, List<Float>>)

    val draws = ArrayList<Draw>()
    val deleted = ArrayList<Int>()
    var compiles = true
    /** The next draw or delete leaves this GL error behind. */
    var errorAtDraw = 0
    var errorAtDelete = 0

    internal var error = 0
    internal var texture = 0
    internal var program = 0
    internal val shaders = ArrayList<String>()
    internal val programs = ArrayList<StringBuilder>()
    internal val values = HashMap<String, List<Float>>()

    fun reset() {
        draws.clear(); deleted.clear(); shaders.clear(); programs.clear(); values.clear()
        compiles = true; errorAtDraw = 0; errorAtDelete = 0; error = 0; texture = 0; program = 0
    }

    private val uniform = Regex("""uniform\s+(?:(?:lowp|mediump|highp)\s+)?(\w+)\s+(\w+)\s*;""")
    private val attribute = Regex("""attribute\s+(?:(?:lowp|mediump|highp)\s+)?\w+\s+(\w+)\s*;""")
    /** Name to GLSL type. */
    internal fun uniforms(p: Int) = uniform.findAll(programs[p - 1]).map { it.groupValues[2] to it.groupValues[1] }.toList()
    internal fun attributes(p: Int) = attribute.findAll(programs[p - 1]).map { it.groupValues[1] }.toList()
}

@Implements(GLES20::class)
class K90BrightGlShadow {
    companion object {
        private fun put(location: Int, v: List<Float>) { K90BrightGl.values[K90BrightGl.uniforms(K90BrightGl.program)[location].first] = v }
        private fun name(text: String, out: ByteArray, at: Int) { text.toByteArray().copyInto(out, at) }

        @JvmStatic @Implementation fun glGetError(): Int = K90BrightGl.error.also { K90BrightGl.error = 0 }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int { K90BrightGl.shaders += ""; return K90BrightGl.shaders.size }
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) { K90BrightGl.shaders[shader - 1] = source }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (K90BrightGl.compiles) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "0:7: syntax error"
        @JvmStatic @Implementation fun glCreateProgram(): Int { K90BrightGl.programs += StringBuilder(); return K90BrightGl.programs.size }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) { K90BrightGl.programs[program - 1].append(K90BrightGl.shaders[shader - 1]).append('\n') }
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = ""
        @JvmStatic @Implementation fun glUseProgram(program: Int) { K90BrightGl.program = program }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) {
                GLES20.GL_ACTIVE_ATTRIBUTES -> K90BrightGl.attributes(program).size
                GLES20.GL_ACTIVE_UNIFORMS -> K90BrightGl.uniforms(program).size
                GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 64
                else -> 1
            }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) =
            name(K90BrightGl.attributes(program)[index], name, no)
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val (n, t) = K90BrightGl.uniforms(program)[index]
            type[to] = when (t) { "sampler2D" -> GLES20.GL_SAMPLER_2D; "float" -> GLES20.GL_FLOAT; "mat4" -> GLES20.GL_FLOAT_MAT4; else -> error("a uniform of type $t") }
            name(n, name, no)
        }
        @JvmStatic @Implementation fun glGetAttribLocation(program: Int, name: String): Int = K90BrightGl.attributes(program).indexOf(name)
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = K90BrightGl.uniforms(program).indexOfFirst { it.first == name }
        @JvmStatic @Implementation fun glBindTexture(target: Int, texture: Int) { K90BrightGl.texture = texture }
        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = put(l, listOf(x.toFloat()))
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = put(l, listOf(x))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, count: Int, v: FloatArray, at: Int) = put(l, v.slice(at until at + count))
        @JvmStatic @Implementation fun glUniformMatrix4fv(l: Int, count: Int, transpose: Boolean, v: FloatArray, at: Int) = put(l, v.slice(at until at + 16 * count))
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            K90BrightGl.draws += K90BrightGl.Draw(K90BrightGl.programs[K90BrightGl.program - 1].toString(), K90BrightGl.texture, HashMap(K90BrightGl.values))
            K90BrightGl.error = K90BrightGl.errorAtDraw
        }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { K90BrightGl.deleted += program; K90BrightGl.error = K90BrightGl.errorAtDelete }
    }
}

/** The headroom and HLG passes as the video chain runs them: what they give the GPU, and how a GPU error comes out. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90BrightGlShadow::class])
class K90BrightGlTest {
    private val ctx get() = RuntimeEnvironment.getApplication()

    @Before fun setUp() = K90BrightGl.reset()
    @After fun tearDown() = K90BrightGl.reset()

    private fun program(e: Any) = (e as GlEffect).toGlShaderProgram(ctx, false) as BaseGlShaderProgram

    /** Draws one frame through [e] and gives what the GPU drew. */
    private fun draw(e: Any): K90BrightGl.Draw {
        val p = program(e)
        assertEquals("the picture keeps its size", Size(64, 36), p.configure(64, 36))
        p.drawFrame(7, 40_000)
        p.release()
        return K90BrightGl.draws.last()
    }

    /** Every pass of the two files. */
    private fun passes(): Map<String, GlEffect> = mapOf(
        "headroom" to Headroom.DynamicDecode { true },
        "to SDR" to SdrHlg.Effect(toSdr = true),
        "to HLG" to SdrHlg.Effect(toSdr = false),
        "video" to SdrHlg.Video,
        "matched video" to SdrHlg.MatchedVideo(0.8f),
        "film input" to SdrHlg.FilmInput(0.8f),
    )

    // ---------------------------------------------------------------- headroom

    /** The uniform matrix (column-major 4×4) on a colour. */
    private fun K90BrightGl.Draw.colour(rgb: List<Float>): List<Float> {
        val m = uniforms.getValue("uM")
        return (0..2).map { r -> (0..2).sumOf { c -> (m[c * 4 + r] * rgb[c]).toDouble() }.toFloat() + m[12 + r] }
    }

    @Test fun whatIsStoredWithHeadroomIsBroughtBackByThePlayback() {
        val encode = draw(Headroom.encodeEffect())
        val decode = draw(Headroom.decodeEffect())
        encode.colour(listOf(Headroom.LO, Headroom.HI, Headroom.LO)).zip(listOf(0f, 1f, 0f)).forEach { (got, want) -> assertEquals("the whole range is used", want, got, 1e-5f) }
        // channels of their own: super-white, sub-black and a middle value
        for (c in listOf(listOf(1.05f, -0.04f, 0.5f), listOf(0f, 1f, 0.2f))) {
            val stored = encode.colour(c)
            assertTrue("$c stored as $stored", stored.all { it in 0f..1f })
            decode.colour(stored).zip(c).forEach { (got, want) -> assertEquals(want, got, 1e-5f) }
        }
    }

    @Test fun onlyTheFramesOfAHeadroomFileAreBroughtBack() {
        val asked = ArrayList<Long>()
        val p = program(Headroom.DynamicDecode { asked += it; it in 1_000_000L until 2_000_000L })
        assertEquals(Size(1920, 1080), p.configure(1920, 1080))
        val times = listOf(960_000L, 1_000_000L, 1_960_000L, 2_000_000L)
        times.forEachIndexed { i, t -> p.drawFrame(10 + i, t) }
        assertEquals("asked with each frame's own time", times, asked)
        assertEquals(listOf(0f, 1f, 1f, 0f), K90BrightGl.draws.map { it.uniforms.getValue("uOn").single() })
        assertEquals("each frame's own picture", listOf(10, 11, 12, 13), K90BrightGl.draws.map { it.texture })
    }

    @Test fun anErrorWhenAskingAboutAFrameNamesTheFrame() {
        val gone = IllegalStateException("the layer's plan is gone")
        val p = program(Headroom.DynamicDecode { throw gone })
        val e = assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 123_000) }
        assertEquals(123_000L, e.presentationTimeUs)
        assertSame(gone, e.cause)
        assertTrue("nothing was drawn", K90BrightGl.draws.isEmpty())
    }

    // ---------------------------------------------------------------- GPU errors, in every pass

    @Test fun aGpuErrorInADrawComesOutWithTheFramesTimeAndTheNextFrameIsDrawn() {
        for ((name, effect) in passes()) {
            K90BrightGl.reset()
            val p = program(effect)
            K90BrightGl.errorAtDraw = GLES20.GL_INVALID_OPERATION
            val e = assertThrows(name, VideoFrameProcessingException::class.java) { p.drawFrame(7, 80_000) }
            assertEquals(name, 80_000L, e.presentationTimeUs)
            assertTrue("$name: ${e.cause}", e.cause is GlUtil.GlException)
            K90BrightGl.errorAtDraw = 0
            p.drawFrame(8, 120_000)
            assertEquals(name, 8, K90BrightGl.draws.last().texture)
        }
    }

    @Test fun aProgramIsDeletedOnReleaseAndAnErrorThereIsReported() {
        for ((name, effect) in passes()) {
            K90BrightGl.reset()
            program(effect).release()
            assertEquals(name, listOf(1), K90BrightGl.deleted)
            val p = program(effect)
            K90BrightGl.errorAtDelete = GLES20.GL_INVALID_VALUE
            val e = assertThrows(name, VideoFrameProcessingException::class.java) { p.release() }
            assertTrue("$name: ${e.cause}", e.cause is GlUtil.GlException)
            assertEquals(name, listOf(1, 2), K90BrightGl.deleted)
        }
    }

    @Test fun aShaderThePhoneRefusesIsAnErrorWithItsLog() {
        K90BrightGl.compiles = false
        for ((name, effect) in passes()) {
            val e = assertThrows(name, GlUtil.GlException::class.java) { program(effect) }
            assertTrue("$name: ${e.message}", e.message!!.contains("0:7: syntax error"))
        }
    }

    // ---------------------------------------------------------------- HLG

    /** The one matrix written into the shader. */
    private fun matrix(source: String): List<Double> =
        Regex("""mat3\(([^)]*)\)""").findAll(source).single().groupValues[1].split(",").map { it.trim().toDouble() }

    @Test fun theTwoWaysUseEachOthersMatrixAlsoOnASwedishPhone() {
        val was = Locale.getDefault()
        val there: List<Double>
        val back: List<Double>
        try {
            Locale.setDefault(Locale.forLanguageTag("sv-SE")) // (a decimal comma would give the shader 18 numbers)
            there = matrix(draw(SdrHlg.Effect(toSdr = false)).source)
            back = matrix(draw(SdrHlg.Effect(toSdr = true)).source)
        } finally {
            Locale.setDefault(was)
        }
        assertEquals(listOf(9, 9), listOf(there.size, back.size))
        for (r in 0..2) for (c in 0..2)
            assertEquals("row $r column $c", if (r == c) 1.0 else 0.0, (0..2).sumOf { there[it * 3 + r] * back[c * 3 + it] }, 1e-5)
        // column-major: green's share of BT.2020's red is the fourth number
        assertEquals(0.3293, there[3], 1e-6)
    }

    @Test fun sdrVideoIsExpandedAndGraphicsKeepTheirReferenceWhite() {
        val video = draw(SdrHlg.Video).source
        val graphics = draw(SdrHlg.Effect(toSdr = false)).source
        assertTrue(video.contains("= videoHdr(c.rgb);") && video.contains("vec3 videoHdr("))
        assertFalse("graphics by BT.2408", graphics.contains("videoHdr"))
        assertTrue(graphics.contains("* W;"))
    }

    @Test fun aMatchedExposureIsAppliedBeforeTheHlgCurveAndNotAtAllWhenItIsNeutral() {
        val plain = draw(SdrHlg.Video).source
        assertEquals("power 1 changes nothing", plain, draw(SdrHlg.MatchedVideo(1f)).source)
        val matched = draw(SdrHlg.MatchedVideo(0.8f)).source
        val gain = matched.indexOf("0.8 - 1.0")
        assertTrue(gain > matched.indexOf("= videoHdr(c.rgb);"))
        val again = matched.indexOf("yd = dot(d, L);", gain)
        assertTrue("the light is measured again after the gain", again > gain && matched.indexOf("vec3 s = yd > 0.0") > again)
        assertFalse(plain.contains("float gain"))
    }

    @Test fun aFilmsInputGetsItsExposureInSdrLight() {
        val film = draw(SdrHlg.FilmInput(1.25f)).source
        assertTrue(film.contains("1.25 - 1.0"))
        assertTrue("measured with BT.709's weights", film.contains("vec3(0.2126, 0.7152, 0.0722)"))
        assertFalse("the film gets SDR code values, no HLG", film.contains("oetf") || film.contains("videoHdr"))
        assertTrue(film.indexOf("vec3(2.4)") < film.indexOf("1.25 - 1.0") && film.indexOf("1.25 - 1.0") < film.indexOf("vec3(1.0 / 2.4)"))
    }
}
