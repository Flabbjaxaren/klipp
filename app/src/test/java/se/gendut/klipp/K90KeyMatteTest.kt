package se.gendut.klipp

import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import android.graphics.Bitmap
import android.opengl.GLES20
import android.view.View
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlUtil
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.FlattenBlack
import se.gendut.klipp.engine.Matte
import se.gendut.klipp.engine.MatteEffect
import se.gendut.klipp.engine.ProjectMatte
import se.gendut.klipp.engine.TimeBase

/** A GPU that knows a program's attributes and uniforms from its GLSL, keeps what each draw had, and fails on request. */
@Implements(GLES20::class)
class K90KeyGlShadow {
    /** One draw: the texture bound and the uniforms by name. */
    class Draw(val texture: Int, val uniforms: Map<String, FloatArray>)

    companion object {
        val draws = ArrayList<Draw>()
        val deleted = ArrayList<Int>()
        var compiles = true
        /** The GL error the next draw, and the next deletion of a program, leaves behind. */
        var drawError = 0
        var deleteError = 0
        private var error = 0
        private var ids = 0
        private var texture = 0
        private val sources = HashMap<Int, String>()
        private val programs = HashMap<Int, String>()
        private val values = HashMap<String, FloatArray>()
        private var used = 0

        fun reset() {
            draws.clear(); deleted.clear(); sources.clear(); programs.clear(); values.clear()
            compiles = true; drawError = 0; deleteError = 0; error = 0; ids = 0; texture = 0; used = 0
        }

        private fun names(program: Int, kind: String) =
            Regex("\\b$kind (\\w+) (\\w+);").findAll(programs[program].orEmpty()).map { it.groupValues[1] to it.groupValues[2] }.toList()
        private fun put(name: String, out: ByteArray, at: Int) { name.toByteArray().copyInto(out, at) }

        @JvmStatic @Implementation fun glGetError(): Int = error.also { error = 0 }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = ++ids
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) { sources[shader] = source }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (compiles) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "0:1: no"
        @JvmStatic @Implementation fun glCreateProgram(): Int = ++ids
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) { programs[program] = programs[program].orEmpty() + sources[shader] }
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = ""
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) {
                GLES20.GL_ACTIVE_ATTRIBUTES -> names(program, "attribute").size
                GLES20.GL_ACTIVE_UNIFORMS -> names(program, "uniform").size
                GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 32
                else -> 1
            }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) =
            put(names(program, "attribute")[index].second, name, no)
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val (kind, called) = names(program, "uniform")[index]
            type[to] = when (kind) { "sampler2D" -> GLES20.GL_SAMPLER_2D; "vec2" -> GLES20.GL_FLOAT_VEC2; else -> error("a uniform of type $kind") }
            put(called, name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = names(program, "uniform").indexOfFirst { it.second == name }
        @JvmStatic @Implementation fun glUseProgram(program: Int) { used = program }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { texture = id }
        @JvmStatic @Implementation fun glUniform1i(at: Int, x: Int) { values[names(used, "uniform")[at].second] = floatArrayOf(x.toFloat()) }
        @JvmStatic @Implementation fun glUniform2fv(at: Int, count: Int, v: FloatArray, from: Int) { values[names(used, "uniform")[at].second] = v.copyOfRange(from, from + 2) }
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            draws += Draw(texture, HashMap(values))
            error = drawError; drawError = 0
        }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { deleted += program; error = deleteError; deleteError = 0 }
    }
}

/** The two passes that paint black in the export: what the shader is given, and that GPU errors are told as Media3's. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90KeyGlShadow::class])
class K90KeyGlTest {
    @Before fun fresh() = K90KeyGlShadow.reset()
    @After fun clean() = K90KeyGlShadow.reset()

    private fun program(e: GlEffect, hdr: Boolean = false) = e.toGlShaderProgram(RuntimeEnvironment.getApplication(), hdr) as BaseGlShaderProgram
    private fun size(w: Int, h: Int) = androidx.media3.common.util.Size(w, h)
    private fun matte(m: Matte = Matte(4f)) = MatteEffect(m, TimeBase(total = 10.0, shift = 3.0))

    @Test fun theMatteFollowsTheFramesShapeAndTheTimelinesTime() {
        val p = program(matte(Matte(4f, Matte.OPEN, at = 3.0, dur = 2.0)), hdr = true)
        assertEquals("the frame keeps its size", size(1920, 960), p.configure(1920, 960))
        p.drawFrame(7, 1_000_000)
        val d = K90KeyGlShadow.draws.single()
        assertEquals(7, d.texture)
        assertArrayEquals("half open a second into the reveal (the part starts at 3 s)", floatArrayOf(1f, 0.75f), d.uniforms.getValue("uKeep"), 1e-5f)
        p.drawFrame(7, 2_000_000)
        assertArrayEquals("open", floatArrayOf(1f, 1f), K90KeyGlShadow.draws.last().uniforms.getValue("uKeep"), 1e-5f)
        p.drawFrame(7, 50_000_000)
        assertArrayEquals("a time that can't be read: the bars, never an open frame", floatArrayOf(1f, 0.5f), K90KeyGlShadow.draws.last().uniforms.getValue("uKeep"), 1e-5f)
    }

    @Test fun aFrameWithoutASizeKeepsTheLastShape() {
        val p = program(matte(Matte(1f)))
        fun keep(): FloatArray { p.drawFrame(1, 0); return K90KeyGlShadow.draws.last().uniforms.getValue("uKeep") }
        for ((w, h) in listOf(0 to 0, 1920 to 0)) {
            p.configure(w, h)
            assertArrayEquals("$w x $h: 16:9 until it is known", floatArrayOf(9f / 16f, 1f), keep(), 1e-5f)
        }
        p.configure(1000, 500)
        assertArrayEquals(floatArrayOf(0.5f, 1f), keep(), 1e-5f)
    }

    @Test fun thePictureIsFlattenedInOneDrawAtItsOwnSize() {
        val p = program(FlattenBlack())
        assertEquals(size(640, 360), p.configure(640, 360))
        p.drawFrame(9, 40_000)
        val d = K90KeyGlShadow.draws.single()
        assertEquals(9, d.texture); assertEquals(setOf("uTex"), d.uniforms.keys)
        p.release()
        assertEquals("its program goes with it, once", 1, K90KeyGlShadow.deleted.size)
    }

    @Test fun gpuErrorsNameTheFrameAndLeaveNothingBehind() {
        for (e in listOf(matte(), FlattenBlack())) {
            K90KeyGlShadow.reset()
            val p = program(e)
            p.configure(1920, 1080)
            K90KeyGlShadow.drawError = GLES20.GL_INVALID_OPERATION
            val drawn = assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(3, 120_000) }
            assertEquals(120_000L, drawn.presentationTimeUs)
            assertTrue("${drawn.cause}", drawn.cause is GlUtil.GlException)
            p.drawFrame(3, 160_000)
            assertEquals("the next frame is drawn", 2, K90KeyGlShadow.draws.size)
            K90KeyGlShadow.deleteError = GLES20.GL_INVALID_VALUE
            assertTrue(assertThrows(VideoFrameProcessingException::class.java) { p.release() }.cause is GlUtil.GlException)
        }
    }

    @Test fun aShaderThePhoneRefusesIsAVideoError() {
        K90KeyGlShadow.compiles = false
        val e = assertThrows(VideoFrameProcessingException::class.java) { program(FlattenBlack()) }
        assertTrue("${e.cause?.message}", e.cause!!.message!!.contains("0:1: no"))
    }
}

/** The matte as saved, as drawn over the preview, and as chosen in the project's settings. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90KeyMatteTest {
    @get:Rule val rule = createComposeRule()

    private var had: Matte? = null
    private var fps = 25.0
    @Before fun keep() { had = ProjectMatte.value; fps = projectFps; projectFps = 25.0 }
    @After fun back() { ProjectMatte.value = had; projectFps = fps }

    @Test fun damagedProjectsGiveAUsableMatteOrNone() {
        fun read(vararg v: Pair<String, Any>) = Matte.fromJson(JSONObject().apply { v.forEach { put(it.first, it.second) } })
        for (bad in listOf<Any>("NaN", 0.29, 5.1, -2.0)) assertNull("$bad", read("aspect" to bad))
        assertEquals("unreadable times: the defaults", Matte(2f, Matte.NONE, 0.0, 2.0), read("aspect" to 2.0, "at" to "NaN", "dur" to "NaN"))
        assertEquals(Matte(2f, Matte.CLOSE, 4.0, 30.0), read("aspect" to 2.0, "reveal" to 9, "at" to 4.0, "dur" to 999))
        assertEquals(Matte(2f, Matte.NONE, 0.0, 0.1), read("aspect" to 2.0, "reveal" to -1, "dur" to -5))
        val open = Matte(4f, Matte.OPEN, at = 1.0, dur = 0.0)
        assertEquals("no time known: the bars stay", 0.5f, open.keep(null, 2f).second, 1e-5f)
        assertEquals("no length: open at once, without dividing by zero", 1f, open.keep(1.05, 2f).second, 1e-5f)
        ProjectMatte.value = null
        assertEquals(JSONObject.NULL, ProjectMatte.toJson())
        ProjectMatte.value = open
        assertEquals(open.copy(dur = 0.1), Matte.fromJson(ProjectMatte.toJson() as JSONObject))
        assertEquals(listOf("1.85", "2", "2.2", "2.39", "2.76"), ProjectMatte.ASPECTS.map(ProjectMatte::label))
    }

    /** Which of the points are black after [m] is drawn on a white 200 × 100 frame said to be [size]. */
    private fun black(m: Matte?, t: Double, size: Size, vararg points: Pair<Int, Int>): List<Boolean> {
        val b = Bitmap.createBitmap(200, 100, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.WHITE) }
        CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(b.asImageBitmap()), size) { drawMatte(m, t) }
        return points.map { (x, y) -> b.getPixel(x, y) == android.graphics.Color.BLACK }
    }

    @Test fun theBarsLieAtTheEdgesTheShapeLeaves() {
        val frame = Size(200f, 100f)
        val across = arrayOf(100 to 10, 100 to 50, 100 to 90, 10 to 50, 190 to 50)
        assertEquals("wider: above and below", listOf(true, false, true, false, false), black(Matte(4f), 0.0, frame, *across))
        assertEquals("narrower: at the sides", listOf(false, false, false, true, true), black(Matte(1f), 0.0, frame, *across))
        val none = List(5) { false }
        assertEquals("the frame's own shape", none, black(Matte(2f), 0.0, frame, *across))
        assertEquals("opened", none, black(Matte(4f, Matte.OPEN, at = 1.0), 9.0, frame, *across))
        assertEquals(none, black(null, 0.0, frame, *across))
        for (empty in listOf(Size(0f, 100f), Size(200f, 0f))) assertEquals("$empty isn't laid out yet", none, black(Matte(4f), 0.0, empty, *across))
    }

    @Test fun theOverlayFollowsThePlayheadAndGoesWithTheMatte() {
        lateinit var view: View
        val state = EditorState(emptyList()).apply { playhead = 2f; pictureAt = null }
        ProjectMatte.value = Matte(4f, Matte.OPEN, at = 2.0, dur = 2.0)
        rule.setContent { view = LocalView.current; Box(Modifier.size(300.dp, 150.dp).background(Color.White).then(androidx.compose.ui.Modifier.testTag("matteBackground"))) { MatteOverlay(state) } }
        fun dark(x: Float, y: Float) = rule.onNodeWithTag("matteBackground").captureToImage().asAndroidBitmap().shows(Color.Black, x, y, 1)
        assertTrue(dark(450f, 50f)); assertTrue(dark(450f, 400f)); assertFalse(dark(450f, 225f))
        rule.runOnIdle { state.playhead = 5f }
        assertTrue("the old frame still has its matte", dark(450f, 50f))
        rule.runOnIdle { state.pictureAt = null }
        assertFalse("open after the reveal", dark(450f, 50f))
        rule.runOnIdle { ProjectMatte.value = Matte(1f) }
        assertTrue("another shape at once", dark(50f, 225f))
        rule.runOnIdle { ProjectMatte.value = null }
        rule.onNodeWithTag("matteOverlay").assertDoesNotExist()
    }

    @Test fun theSettingsBuildTheMatteStepByStep() {
        var draft by mutableStateOf<Matte?>(null)
        var playhead by mutableFloatStateOf(4f)
        rule.setContent { KlippTheme { MatteSection(draft, playhead) { draft = it } } }
        fun tap(tag: String): Matte? { rule.onNodeWithTag("matte:$tag").performClick(); rule.waitForIdle(); return draft }
        rule.onNodeWithTag("matte:open").assertDoesNotExist()
        assertEquals(Matte(2.39f), tap("2.39"))
        rule.onNodeWithTag("matte:dur3.0").assertDoesNotExist()
        assertEquals(Matte(2.39f, Matte.OPEN, 4.0, 2.0), tap("open"))
        assertEquals(3.0, tap("dur3.0")!!.dur, 0.0)
        rule.onNodeWithText("Från 00:00:04:00, under 3 s").assertExists()
        rule.runOnIdle { playhead = 6f }
        assertEquals("a moved playhead alone moves nothing", 4.0, rule.runOnIdle { draft }!!.at, 0.0)
        assertEquals("another shape keeps the reveal", Matte(1.85f, Matte.OPEN, 4.0, 3.0), tap("1.85"))
        assertEquals("the other way, from the playhead now", Matte(1.85f, Matte.CLOSE, 6.0, 3.0), tap("close"))
        rule.onNodeWithText("Från 00:00:06:00, under 3 s").assertExists()
        assertEquals(Matte.NONE, tap("none")!!.reveal)
        rule.onNodeWithTag("matte:dur3.0").assertDoesNotExist()
        assertNull(tap("off"))
        rule.onNodeWithTag("matte:none").assertDoesNotExist()
    }
}
