package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import org.json.JSONArray
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.*

/** A GPU that knows the uniforms of the fragment shader it was given and remembers what each picture was drawn with. */
@Implements(GLES20::class)
class K90LayersGl {
    companion object {
        var version = "OpenGL ES 3.2"
        var fragment = ""
        var error = 0
        val values = HashMap<String, List<Float>>()
        private var uniforms = emptyList<Pair<String, String>>()
        private fun put(at: Int, v: List<Float>) { uniforms.getOrNull(at)?.let { values[it.second] = v } }

        @JvmStatic @Implementation fun glGetString(what: Int): String = version
        @JvmStatic @Implementation fun glGetError(): Int = error.also { error = 0 }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = 1
        @JvmStatic @Implementation fun glCreateProgram(): Int = 1
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) {
            if ("uKeyOn" !in source) return
            fragment = source
            uniforms = Regex("uniform (?:\\w+p )?(\\w+) (\\w+);").findAll(source).map { it.groupValues[1] to it.groupValues[2] }.toList()
        }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = 1 }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) { GLES20.GL_ACTIVE_UNIFORMS -> uniforms.size; GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 32; else -> 1 }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) {
            "aFramePosition".toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            type[to] = when (uniforms[index].first) { "float" -> GLES20.GL_FLOAT; "vec2" -> GLES20.GL_FLOAT_VEC2; "vec3" -> GLES20.GL_FLOAT_VEC3; else -> GLES20.GL_SAMPLER_2D }
            uniforms[index].second.toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int = uniforms.indexOfFirst { it.second == name }
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = put(l, listOf(x))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, n: Int, v: FloatArray, at: Int) = put(l, listOf(v[at]))
        @JvmStatic @Implementation fun glUniform2fv(l: Int, n: Int, v: FloatArray, at: Int) = put(l, v.slice(at until at + 2))
        @JvmStatic @Implementation fun glUniform3fv(l: Int, n: Int, v: FloatArray, at: Int) = put(l, v.slice(at until at + 3))
    }
}

/** What the key and the mask are drawn with, and the math they share with the preview. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90LayersGl::class])
class K90LayersGlTest {
    private val key = ChromaKey(0xFF336699.toInt(), 0.2f, 0.1f, 0.5f)

    @Before fun freshGpu() { K90LayersGl.version = "OpenGL ES 3.2"; K90LayersGl.error = 0; K90LayersGl.values.clear() }

    private fun program(e: LayerFxEffect, hdr: Boolean = false) = e.toGlShaderProgram(RuntimeEnvironment.getApplication(), hdr) as BaseGlShaderProgram
    private fun draw(e: LayerFxEffect, hdr: Boolean = false, w: Int = 640, h: Int = 360) {
        program(e, hdr).apply { configure(w, h); drawFrame(7, 1234L) }
    }
    private fun shown(name: String, vararg v: Float) = assertArrayEquals(name, v, K90LayersGl.values.getValue(name).toFloatArray(), 1e-4f)

    @Test fun eachPassDrawsOnlyItsOwnPart() {
        val fx = LayerFx(key = key, mask = LayerMask(LayerMask.ELLIPSE, 0.4f, 0.3f, 0.2f, 0.1f, 0.05f, invert = true))
        draw(LayerFxEffect(fx, null, LayerFxEffect.KEY, LayerFxEffect.STRAIGHT), w = 360, h = 640)
        shown("uKeyOn", 1f); shown("uKey", 0.2f, 0.4f, 0.6f); shown("uTol", 0.2f); shown("uSoft", 0.1f); shown("uSpill", 0.5f)
        shown("uDom", 2f); shown("uMaskOn", 0f); shown("uCropOn", 0f); shown("uAspect", 0.5625f); shown("uOut", 0f)
        draw(LayerFxEffect(fx, null, LayerFxEffect.MASK, LayerFxEffect.PREMULTIPLIED), w = 0, h = 0)
        shown("uKeyOn", 0f); shown("uDom", 1f); shown("uMaskOn", 1f); shown("uShape", 1f); shown("uInvert", 1f)
        shown("uC", 0.4f, 0.3f); shown("uSize", 0.2f, 0.1f); shown("uFeather", 0.05f); shown("uOut", 2f)
        shown("uAspect", 16f / 9f) // (no size known: the shape before it)
    }

    @Test fun aTrackedMaskFollowsThePictureAndAnAnimatedOneTheSlot() {
        fun mask(tracked: Boolean) = LayerMask(keys = listOf(MaskKey(1.0, 0.2f, 0.2f, 0.3f, 0.3f, tracked = tracked), MaskKey(3.0, 0.6f, 0.6f, 0.5f, 0.5f, tracked = tracked)))
        fun place(m: LayerMask, image: ((Long) -> Double?)?, slot: ((Long) -> Double?)?) =
            draw(LayerFxEffect(LayerFx(mask = m, crop = m.copy(feather = 0f)), null, LayerFxEffect.MASK, LayerFxEffect.FLATTEN, image, slot))
        place(mask(false), { 1.5 }, { 2.0 })
        shown("uC", 0.4f, 0.4f); shown("uSize", 0.4f, 0.4f); shown("uCropC", 0.4f, 0.4f); shown("uCropSize", 0.4f, 0.4f)
        place(mask(true), { 1.5 }, { 2.0 })
        shown("uC", 0.3f, 0.3f); shown("uCropC", 0.3f, 0.3f)
        place(mask(false), { 1.5 }, null)
        shown("uC", 0.3f, 0.3f)
        place(mask(true), null, null)
        shown("uC", 0.2f, 0.2f); shown("uCropSize", 0.3f, 0.3f)
        place(mask(true), { null }, { null })
        shown("uC", 0.2f, 0.2f)
    }

    @Test fun aLayerCroppedAwayIsPutOutsideThePictureAlsoFromTheLiveValues() {
        val clip = 9_000_001L
        LiveGrades.publish(mapOf(clip to ClipGrade(layer = LayerFx(crop = LayerMask(h = 0f)))))
        draw(LayerFxEffect(LayerFx(key = key), clip, LayerFxEffect.MASK, LayerFxEffect.STRAIGHT))
        shown("uMaskOn", 0f); shown("uCropOn", 1f); shown("uCropC", -10f, -10f); shown("uCropSize", 1e-3f, 1e-3f)
    }

    @Test fun theKeyIsDecodedOnceWhetherTheChainIsHdrOrCarriesTheHlgSignal() {
        val e = LayerFxEffect(LayerFx(key = key), null, LayerFxEffect.KEY, LayerFxEffect.STRAIGHT, hdrWhite = 0.5f)
        draw(e); shown("uHdrWhite", 0f); shown("uHlg", 0f)
        draw(e, hdr = true); shown("uHdrWhite", 0.5f); shown("uHlg", 0f)
        val signal = e.forHlgSignal() as LayerFxEffect
        draw(signal); shown("uHdrWhite", HdrKeep.HLG_WHITE); shown("uHlg", 1f)
        draw(signal, hdr = true); shown("uHlg", 0f)
        val mask = LayerFxEffect(LayerFx(mask = LayerMask()), null, LayerFxEffect.MASK, LayerFxEffect.STRAIGHT)
        assertSame("a mask only shapes", mask, mask.forHlgSignal())
    }

    @Test fun aGpuErrorNamesItsFrameAndAnOldGpuGetsItsOwnShader() {
        val e = LayerFxEffect(LayerFx(key = key), null, LayerFxEffect.KEY, LayerFxEffect.STRAIGHT)
        val p = program(e)
        assertTrue(K90LayersGl.fragment.startsWith("#version 300 es"))
        K90LayersGl.error = GLES20.GL_INVALID_OPERATION
        assertEquals(1234L, assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 1234L) }.presentationTimeUs)
        p.drawFrame(7, 2000L)
        K90LayersGl.error = GLES20.GL_INVALID_OPERATION
        assertThrows(VideoFrameProcessingException::class.java) { p.release() }
        K90LayersGl.version = "OpenGL ES 2.0"
        draw(e)
        assertFalse("#version 300" in K90LayersGl.fragment)
        shown("uKeyOn", 1f)
    }

    @Test fun blendModesOnBothSidesOfTheirThresholds() {
        fun mix(b: BlendMode, s: Float, d: Float, want: Float) = assertEquals("$b $s over $d", want, b.mix(s, d), 1e-5f)
        mix(BlendMode.NORMAL, 0.3f, 0.8f, 0.3f)
        mix(BlendMode.OVERLAY, 0.25f, 0.75f, 0.625f)
        mix(BlendMode.SOFT_LIGHT, 0.25f, 0.5f, 0.375f)
        mix(BlendMode.SOFT_LIGHT, 1f, 0.0625f, 0.2070313f)
        mix(BlendMode.SOFT_LIGHT, 1f, 0.64f, 0.8f)
        mix(BlendMode.DARKEN, 0.3f, 0.8f, 0.3f)
        mix(BlendMode.LIGHTEN, 0.3f, 0.8f, 0.8f)
    }

    @Test fun maskKeysFromBadFilesAndShortTracks() {
        assertNull(LayerFx.fromJson(null))
        assertNull(MaskKey.fromJson(null))
        assertNull(MaskKey.fromJson(JSONArray("[1,0.5,0.5,0.6]")))
        assertNull(MaskKey.fromJson(JSONArray("[\"x\",0.5,0.5,0.6,0.6]")))
        assertEquals("an unknown interpolation", MaskKey.HOLD, MaskKey.fromJson(JSONArray("[1,0.5,0.5,0.6,0.6,9]"))!!.interp)
        fun track(vararg dx: Float) = WindowTrack(1.0, 0.5, dx, FloatArray(dx.size), FloatArray(dx.size) { 1f }, FloatArray(dx.size) { 1f }, smooth = 0f)
        val base = LayerMask(cx = 0.4f)
        assertTrue(MaskKey.fromTrack(track(), base, 0.0, 9.0).isEmpty())
        assertEquals("the range ends where the track begins", listOf(1.0), MaskKey.fromTrack(track(0f, 0.1f), base, 0.0, 1.0).map { it.t })
        assertEquals(listOf(1.0, 1.5), MaskKey.fromTrack(track(0f, 0.1f), base, 0.0, 9.0).map { it.t })
        val bent = MaskKey.fromTrack(track(0f, 0.1f, 0.2f, 0.2f, 0.2f), base, 0.0, 9.0)
        assertEquals("only the bend is kept between the ends", listOf(1.0, 2.0, 3.0), bent.map { it.t })
        assertEquals(0.6f, bent[1].cx, 1e-5f)
        val still = LayerMask(cx = 0.1f)
        assertSame(still, still.atFor(1.0, 2.0))
        assertEquals("no time at all: the values without keys", 0.4f, base.copy(keys = bent).atFor(null, null).cx, 1e-6f)
        val moved = base.copy(keys = bent).withValues(LayerMask(cx = 0.9f), 2.01, 0.02)
        assertEquals("the key there is changed, none added", listOf(1.0, 2.0, 3.0), moved.keys.map { it.t })
        assertEquals(0.9f, moved.keys[1].cx, 0f)
    }
}
