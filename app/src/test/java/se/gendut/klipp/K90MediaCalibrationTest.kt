package se.gendut.klipp

import android.graphics.Bitmap
import android.opengl.*
import android.os.*
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.*
import androidx.media3.transformer.DefaultEncoderFactory
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.*
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.*
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.*
import java.io.File
import java.nio.*
import java.time.Duration
import kotlin.math.pow

/** A GPU that keeps its textures' pictures: a pass copies unit 0 into its target (flipped or squeezed when its shader says so). */
object K90MediaGpu {
    class Picture(val w: Int, val h: Int, val px: IntArray) { fun flipped() = Picture(w, h, IntArray(px.size) { px[(h - 1 - it / w) * w + it % w] }) }
    class Draw(val source: String, val uniforms: Map<String, List<Float>>)
    /** [error]: what the next glGetError says. */
    var version = ""; var compiles = true; var links = true; var error = 0
    var last = 0; var current = 0; var unit = 0; var fbo = 0; var made = 0; var contexts = 0
    val shaders = HashMap<Int, String>(); val programs = HashMap<Int, String>(); val uniforms = HashMap<String, List<Float>>()
    val pictures = HashMap<Int, Picture>(); val fbos = HashMap<Int, Int>(); val bound = HashMap<Int, Int>()
    val textures = HashSet<Int>(); val names = ArrayList<String>(); val draws = ArrayList<Draw>(); val uploads = ArrayList<Bitmap.Config?>()
    fun reset() {
        version = "OpenGL ES 3.2"; compiles = true; links = true; error = 0; current = 0; unit = 0; fbo = 0; made = 0; contexts = 0
        shaders.clear(); programs.clear(); uniforms.clear(); pictures.clear(); fbos.clear(); bound.clear(); textures.clear(); names.clear(); draws.clear(); uploads.clear()
    }
    fun id() = ++last
    fun texture(p: Picture): Int = id().also { textures += it; pictures[it] = p }
    fun declared(program: Int, what: String) = Regex("(?m)^\\s*$what\\s+(\\w+)\\s+(\\w+)\\s*;").findAll(programs.getValue(program)).map { it.groupValues[1] to it.groupValues[2] }.toList()
    fun rgb(c: Int) = FloatArray(3) { ((c shr (16 - 8 * it)) and 255) / 255f }
    fun argb(v: FloatArray) = v.fold(255) { a, x -> (a shl 8) or Math.round(x.coerceIn(0f, 1f) * 255) }
    fun pixels(b: Bitmap) = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
}
private val g = K90MediaGpu
private inline fun <reified T : Any> egl(n: Int): T = ReflectionHelpers.callConstructor(T::class.java, ReflectionHelpers.ClassParameter.from(Long::class.javaPrimitiveType, n.toLong()))
@Implements(GLUtils::class)
class K90MediaGlUtilsShadow {
    companion object {
        @JvmStatic @Implementation fun texSubImage2D(target: Int, level: Int, x: Int, y: Int, b: Bitmap) { g.uploads += b.config; g.pictures[g.bound.getValue(g.unit)] = K90MediaGpu.Picture(b.width, b.height, g.pixels(b)) }
    }
}
@Implements(GLES20::class)
class K90MediaGlShadow {
    companion object {
        private val types = mapOf("sampler2D" to GLES20.GL_SAMPLER_2D, "float" to GLES20.GL_FLOAT, "vec2" to GLES20.GL_FLOAT_VEC2, "vec3" to GLES20.GL_FLOAT_VEC3,
            "vec4" to GLES20.GL_FLOAT_VEC4, "mat3" to GLES20.GL_FLOAT_MAT3, "mat4" to GLES20.GL_FLOAT_MAT4)
        @JvmStatic @Implementation fun glGetError(): Int = g.error.also { g.error = 0 }
        @JvmStatic @Implementation fun glGetString(name: Int): String = g.version
        @JvmStatic @Implementation fun glGetIntegerv(what: Int, out: IntArray, at: Int) {
            out[at] = when (what) { GLES20.GL_FRAMEBUFFER_BINDING -> g.fbo; GLES20.GL_MAX_TEXTURE_SIZE -> 16384; GLES30.GL_MAX_DRAW_BUFFERS -> 4; else -> 0 }
        }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = g.id()
        @JvmStatic @Implementation fun glShaderSource(shader: Int, text: String) { g.shaders[shader] = text }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = if (g.compiles) 1 else 0 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(shader: Int): String = "line 1: no"
        @JvmStatic @Implementation fun glCreateProgram(): Int = g.id().also { g.programs[it] = ""; g.made++ }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) { g.programs[program] = g.programs[program] + "\n" + g.shaders[shader] }
        @JvmStatic @Implementation fun glGetProgramInfoLog(program: Int): String = "too many"
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            fun count(what: String) = g.declared(program, what).size
            out[at] = when (what) { GLES20.GL_LINK_STATUS -> if (g.links) 1 else 0; GLES20.GL_ACTIVE_ATTRIBUTES -> count("attribute"); GLES20.GL_ACTIVE_UNIFORMS -> count("uniform"); else -> 64 }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(p: Int, i: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) { g.declared(p, "attribute")[i].second.toByteArray().copyInto(name, no) }
        @JvmStatic @Implementation fun glGetActiveUniform(p: Int, i: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            g.declared(p, "uniform")[i].let { (t, n) -> type[to] = types.getValue(t); n.toByteArray().copyInto(name, no) }
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int { if (name !in g.names) g.names += name; return g.names.indexOf(name) }
        @JvmStatic @Implementation fun glUniform1fv(l: Int, n: Int, v: FloatArray, at: Int) { g.uniforms[g.names[l]] = v.take(n) }
        @JvmStatic @Implementation fun glUniformMatrix4fv(l: Int, n: Int, transposed: Boolean, v: FloatArray, at: Int) { g.uniforms[g.names[l]] = v.take(16) }
        @JvmStatic @Implementation fun glUseProgram(program: Int) { g.current = program }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { g.programs.remove(program) }
        @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { for (i in at until at + n) { out[i] = g.id(); g.textures += out[i] } }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) { for (i in at until at + n) { g.textures.remove(ids[i]); g.pictures.remove(ids[i]) } }
        @JvmStatic @Implementation fun glActiveTexture(unit: Int) { g.unit = unit - GLES20.GL_TEXTURE0 }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { g.bound[g.unit] = id }
        @JvmStatic @Implementation fun glGenFramebuffers(n: Int, out: IntArray, at: Int) { for (i in at until at + n) { out[i] = g.id(); g.fbos[out[i]] = 0 } }
        @JvmStatic @Implementation fun glDeleteFramebuffers(n: Int, ids: IntArray, at: Int) { for (i in at until at + n) g.fbos.remove(ids[i]) }
        @JvmStatic @Implementation fun glBindFramebuffer(target: Int, id: Int) { g.fbo = id }
        @JvmStatic @Implementation fun glCheckFramebufferStatus(target: Int): Int = GLES20.GL_FRAMEBUFFER_COMPLETE
        @JvmStatic @Implementation fun glFramebufferTexture2D(target: Int, place: Int, kind: Int, id: Int, level: Int) { if (place == GLES20.GL_COLOR_ATTACHMENT0) g.fbos[g.fbo] = id }
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            val text = g.programs.getValue(g.current)
            g.draws += K90MediaGpu.Draw(text, HashMap(g.uniforms))
            val p = g.pictures[g.bound[0]] ?: return; val into = g.fbos[g.fbo] ?: return
            g.pictures[into] = when {
                "0.5 - aPos.y" in text -> p.flipped()
                "(c.rgb + 0.25) / 1.5" in text -> K90MediaGpu.Picture(p.w, p.h, IntArray(p.px.size) { i -> g.argb(g.rgb(p.px[i]).let { c -> FloatArray(3) { (c[it] + 0.25f) / 1.5f } }) })
                else -> p
            }
        }
        @JvmStatic @Implementation fun glReadPixels(x: Int, y: Int, w: Int, h: Int, format: Int, type: Int, out: Buffer?) {
            val p = g.pictures.getValue(g.fbos.getValue(g.fbo))
            // GlStill copies directly into a native bitmap. DecodeCalibration reads RGBA bytes.
            if (g.contexts > 0) {
                val bitmap = Bitmap.createBitmap(p.px, y * p.w + x, p.w, w, h, Bitmap.Config.ARGB_8888)
                try { bitmap.copyPixelsToBuffer((out as ByteBuffer).duplicate()) } finally { bitmap.recycle() }
                return
            }
            for (i in 0 until w * h) for (k in 0..3) (out as ByteBuffer).put(i * 4 + k, (p.px[(y + i / w) * p.w + x + i % w] shr (if (k == 3) 24 else 16 - 8 * k)).toByte())
        }
    }
}
@Implements(EGL14::class)
class K90MediaEglShadow {
    companion object {
        @JvmStatic @Implementation fun eglGetDisplay(id: Int): EGLDisplay = egl(1)
        @JvmStatic @Implementation fun eglInitialize(d: EGLDisplay?, a: IntArray?, ao: Int, b: IntArray?, bo: Int): Boolean = true
        @JvmStatic @Implementation fun eglGetError(): Int = EGL14.EGL_SUCCESS
        @JvmStatic @Implementation fun eglQueryString(d: EGLDisplay?, name: Int): String = ""
        @JvmStatic @Implementation fun eglChooseConfig(d: EGLDisplay?, a: IntArray?, ao: Int, out: Array<EGLConfig?>?, at: Int, size: Int, n: IntArray?, no: Int): Boolean { out!![at] = egl(1); return true }
        @JvmStatic @Implementation fun eglCreateContext(d: EGLDisplay?, c: EGLConfig?, share: EGLContext?, a: IntArray?, ao: Int): EGLContext { g.contexts++; return egl(1) }
        @JvmStatic @Implementation fun eglGetCurrentContext(): EGLContext = egl(g.contexts)
        @JvmStatic @Implementation fun eglCreatePbufferSurface(d: EGLDisplay?, c: EGLConfig?, a: IntArray?, ao: Int): EGLSurface = egl(1)
        @JvmStatic @Implementation fun eglMakeCurrent(d: EGLDisplay?, draw: EGLSurface?, read: EGLSurface?, c: EGLContext?): Boolean = true
        @JvmStatic @Implementation fun eglDestroyContext(d: EGLDisplay?, c: EGLContext?): Boolean { g.contexts--; return true }
    }
}

/** The color check of the phone's own encoding: what it reads, what it keeps for each outcome, and that it always ends. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K75MediaTransformerShadow::class, K90MediaGlShadow::class])
class K90MediaCalibrationTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val avc = "video/avc"; private val cal = DecodeCalibration
    private val transforms = K75MediaPlatform.transforms
    private var done = 0
    private val mixed = { c: FloatArray -> floatArrayOf(0.9f * c[0] + 0.08f * c[1] + 0.02f * c[2], 0.05f * c[0] + 0.93f * c[1] + 0.02f * c[2], 0.03f * c[0] + 0.07f * c[1] + 0.9f * c[2]) }
    private val good = { t: K75MediaTransformerShadow -> t.play(image()); t.complete() }
    @Before fun setUp() { K75MediaPlatform.reset(); g.reset(); KlippPrecision.sdrYuv = false; cal.init(ctx); cal.decodingChanged() }
    @After fun tearDown() = setUp()
    /** The test image as a texture (its bottom row first), its colors changed by [change]. */
    private fun image(change: (FloatArray) -> FloatArray = { it }): Int {
        val px = g.pixels(cal.patchBitmap()); val made = HashMap<Int, Int>()
        return g.texture(K90MediaGpu.Picture(cal.W, cal.H, IntArray(px.size) { i -> made.getOrPut(px[i]) { g.argb(change(g.rgb(px[i]))) } }).flipped())
    }
    private fun program(e: GlEffect, w: Int = cal.W, h: Int = cal.H) = (e.toGlShaderProgram(ctx, false) as BaseGlShaderProgram).apply { configure(w, h) }
    /** The transform's frames go through its reading effect. */
    private fun K75MediaTransformerShadow.play(vararg frames: Int) = program(composition.sequences[0].editedMediaItems[0].effects.videoEffects.single() as GlEffect)
        .let { p -> frames.forEachIndexed { i, t -> p.drawFrame(t, i * 33_333L) }; p.release() }
    private fun begin(mime: String = avc, ten: Boolean = false) = cal.check(ctx, mime, ten, DefaultEncoderFactory.Builder(ctx).build()) { done++ }
    private fun outcome(mime: String = avc, ten: Boolean = false, encode: (K75MediaTransformerShadow) -> Unit, decode: (K75MediaTransformerShadow) -> Unit = {}): String {
        transforms.clear(); done = 0
        K75MediaPlatform.onTransform = { if (transforms.size == 1) encode(it) else decode(it) }
        begin(mime, ten)
        K75MediaPlatform.until("the check has ended") { done > 0 }
        assertTrue("told once, no files left", done == 1 && File(ctx.cacheDir, "decodecal").list().isNullOrEmpty())
        return cal.describe()
    }
    @Test fun aMixUpIsMeasuredOnTheFourthFrameKeptAndLoadedAgain() {
        val junk = image { floatArrayOf(1f, 0f, 1f) }
        // (a chain built twice reads twice: the first reading counts)
        val said = outcome(encode = { it.play(image()); it.play(junk); it.complete() }, decode = { it.play(junk, junk, junk, image(mixed), junk); it.play(junk, junk, junk, junk); it.complete() })
        assertTrue(said, said.startsWith("color check: avc corrected (deviation "))
        val m = cal.correction(avc, false)!!
        for (c in cal.PATCHES) { val d = mixed(c); for (k in 0..2) assertEquals(c[k], m[k * 4] * d[0] + m[k * 4 + 1] * d[1] + m[k * 4 + 2] * d[2] + m[k * 4 + 3], 2f / 255) }
        assertNull("another format has its own check", cal.correction(avc, true))
        cal.decodingChanged()
        KlippPrecision.sdrYuv = true
        assertFalse("our own decoding is checked apart from the driver's", cal.isChecked(ctx, avc, false))
        KlippPrecision.sdrYuv = false
        assertArrayEquals("saved for the next start", m, cal.correction(avc, false)!!, 0f)
        assertEquals("color check: avc corrected (saved)\n", cal.describe())
        begin()
        assertEquals("checked already: told at once, nothing encoded", 2 to 2, done to transforms.size)
        val prefs = ctx.getSharedPreferences("decodecal", 0)
        prefs.edit().putString(prefs.all.keys.single(), "1,x,2").commit()
        cal.decodingChanged()
        assertNull("a damaged value corrects nothing", cal.correction(avc, false))
    }
    @Test fun aTrueDecodeAndAnErrorNoMatrixExplainsAreKeptAsNoCorrection() {
        val hevc = outcome("video/hevc", true, good, { val i = image(); it.play(i, i, i, i); it.complete() })
        assertEquals("color check: hevc 10-bit no correction needed (deviation 0.0 code values)\n", hevc)
        val curve = outcome(encode = good, decode = { val i = image { c -> FloatArray(3) { k -> c[k].pow(1.3f) } }; it.play(i, i, i, i); it.complete() })
        assertTrue(curve, curve.contains("avc deviation of ") && curve.contains("that a matrix doesn't explain"))
        cal.decodingChanged()
        assertNull(cal.correction(avc, false))
        assertEquals("remembered", "color check: avc no correction needed\n", cal.describe())
    }
    @Test fun everyFailureEndsTheCheckWithoutACorrectionAndIsTriedAgainNextTime() {
        fun failed(words: String, encode: (K75MediaTransformerShadow) -> Unit, decode: (K75MediaTransformerShadow) -> Unit = {}) {
            val said = outcome(encode = encode, decode = decode)
            assertTrue(said, said.contains(words) && said.contains("no correction"))
            cal.decodingChanged()
            assertFalse("not saved: $words", cal.isChecked(ctx, avc, false))
        }
        failed("could not start (busy)", { error("busy") })
        failed("encoding failed (", { it.fail("no encoder") })
        failed("the test image was not read", { it.complete() })
        failed("could not read back (gone)", good, { error("gone") })
        failed("decoding failed (", good, { it.fail("no decoder") })
        failed("reading back produced no image", good, { val i = image(); it.play(i, i, i); it.complete() })
        File(ctx.cacheDir, "decodecal").apply { deleteRecursively() }.writeText("in the way")
        failed("could not create the test image", good)
        assertTrue(transforms.isEmpty())
    }
    @Test fun aCheckThatHangsIsGivenUpAndItsLateAnswerIsNobodys() {
        begin()
        val main = shadowOf(Looper.getMainLooper())
        main.idleFor(Duration.ofSeconds(29)); assertEquals(0, done)
        main.idleFor(Duration.ofSeconds(2))
        val stamp = cal.stamp; transforms.single().complete(); main.idle()
        assertEquals(1 to stamp, done to cal.stamp)
        assertTrue(cal.describe(), cal.describe().contains("took too long"))
    }
    @Test fun theReadingIsInThePatchesOrderAndLeavesThePictureAlone() {
        for (wide in listOf(false, true)) {
            var got = emptyList<FloatArray>()
            val p = program(DecodeCalibration.ProbeEffect(wide = wide) { got = it })
            val input = image(); val out = g.texture(K90MediaGpu.Picture(1, 1, IntArray(1)))
            g.fbo = g.id(); g.fbos[g.fbo] = out
            p.drawFrame(input, 0)
            for ((i, c) in cal.PATCHES.withIndex()) assertArrayEquals("patch $i, wide $wide", c, got[i], 2f / 255)
            assertArrayEquals("drawn on, unchanged, where it was to go", g.pictures.getValue(input).px, g.pictures.getValue(out).px)
            p.release()
            assertEquals("only the target is left", 1 to 0, g.fbos.size to g.programs.size)
            g.fbos.clear()
        }
        for (w in listOf(0, 4)) program(DecodeCalibration.ProbeEffect { fail("a picture without a size is read") }, w, 0).drawFrame(1, 0)
    }
    @Test fun theCorrectionIsHandedOverByColumnsAndAGpuErrorCarriesItsFrame() {
        val correction = DecodeCalibration.CorrectionEffect(FloatArray(12) { it + 1f })
        program(correction).drawFrame(1, 0)
        assertEquals(listOf(1f, 5f, 9f, 0f, 2f, 6f, 10f, 0f, 3f, 7f, 11f, 0f, 4f, 8f, 12f, 1f), g.draws.last().uniforms["uM"])
        for (e in listOf(correction, DecodeCalibration.ProbeEffect {})) {
            val p = program(e); val i = image()
            g.error = GLES20.GL_INVALID_OPERATION
            assertEquals(77L, assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(i, 77) }.presentationTimeUs)
            g.error = GLES20.GL_INVALID_OPERATION
            assertThrows(VideoFrameProcessingException::class.java) { p.release() }
        }
    }
    @Test fun tooFewOrOnlyGrayColorsGiveNoMatrixAndAHalfHelpfulOneIsRefused() {
        val truth = cal.PATCHES.toList()
        val few = cal.fit(truth.take(7).map(mixed), truth)
        assertTrue(few.matrix == null && few.before > 0.01 && few.after == few.before)
        assertNull("one line of colors fits many matrices", cal.fit(List(16) { i -> FloatArray(3) { i / 16f } }, truth).matrix)
        // one patch two codes off: within what a fit may leave, but the matrix takes less than half of it away
        val one = cal.fit(truth.mapIndexed { i, c -> if (i == 1) floatArrayOf(c[0] + 2f / 255, c[1], c[2]) else c }, truth)
        assertTrue(one.matrix == null && one.before > 1.5 / 255 && one.after > one.before / 2 && one.after < 2.5 / 255)
    }
}

/** The color page's still through playback's own passes: right way up, reused while dragging, freed when idle, off after an error. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90MediaGlShadow::class, K90MediaGlUtilsShadow::class, K90MediaEglShadow::class])
class K90MediaStillTest {
    private val lazies = listOf("thread", "handler").map { ReflectionHelpers.getStaticField<Any>(GlStill::class.java, "$it\$delegate") }
    private val before = lazies.map { ReflectionHelpers.getField<Any?>(it, "_value") }
    private val tables = Spektra.open
    private val noDisplay = EGL14.EGL_NO_DISPLAY
    private val noContext = EGL14.EGL_NO_CONTEXT
    private val noSurface = EGL14.EGL_NO_SURFACE
    private val oldApp = ReflectionHelpers.getStaticField<Any?>(GlStill::class.java, "app")
    private val oldProbe = ReflectionHelpers.getStaticField<Any?>(FilmGl::class.java, "probed")
    private val oldBroken = GlStill.broken
    private val thread = HandlerThread("k90-still")
    private val clean get() = g.textures.isEmpty() && g.fbos.isEmpty() && g.contexts == 0
    /** (the still's thread is made once per process and ends with the test that made it: each test has its own) */
    @Before fun setUp() {
        thread.start(); lazies.zip(listOf(thread, Handler(thread.looper))) { l, v -> ReflectionHelpers.setField(l, "_value", v) }
        EGL14.EGL_NO_DISPLAY = egl(0); EGL14.EGL_NO_CONTEXT = egl(0); EGL14.EGL_NO_SURFACE = egl(0)
        Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        fresh()
    }
    @After fun tearDown() {
        try { idle() } finally {
            thread.quitSafely()
            thread.join(5000)
            g.reset()
            ReflectionHelpers.setStaticField(GlStill::class.java, "app", oldApp)
            ReflectionHelpers.setStaticField(GlStill::class.java, "broken", oldBroken)
            ReflectionHelpers.setStaticField(FilmGl::class.java, "probed", oldProbe)
            lazies.zip(before) { l, v -> ReflectionHelpers.setField(l, "_value", v) }
            EGL14.EGL_NO_DISPLAY = noDisplay
            EGL14.EGL_NO_CONTEXT = noContext
            EGL14.EGL_NO_SURFACE = noSurface
            Spektra.open = tables
            assertFalse(thread.isAlive)
        }
    }
    /** A process that hasn't tried its GPU. */
    private fun fresh() {
        g.reset(); GlStill.init(RuntimeEnvironment.getApplication())
        ReflectionHelpers.setStaticField(GlStill::class.java, "broken", null); ReflectionHelpers.setStaticField(FilmGl::class.java, "probed", null)
    }
    private fun idle() = shadowOf(thread.looper).idleFor(Duration.ofSeconds(31))
    private fun bitmap(w: Int = 3, h: Int = 2, config: Bitmap.Config = Bitmap.Config.ARGB_8888) = Bitmap.createBitmap(w, h, config).apply {
        val colors = listOf(0xFFFF0000, 0xFF00FF00, 0xFF0000FF, 0xFFFFFFFF, 0xFF000000).map { it.toInt() }
        setPixels(IntArray(w * h) { colors[it % 5] }, 0, w, 0, 0, w, h)
    }
    private fun contrast(c: Float) = ClipGrade(listOf(GradeNode(1, contrast = c)))
    /** The passes here change nothing, so the still must come back as it was; returns the passes drawn. */
    private fun still(b: Bitmap = bitmap(), grade: ClipGrade = contrast(1.2f), look: Look = Look.NONE, ref: Int = 0): List<K90MediaGpu.Draw> {
        g.draws.clear()
        val out = GlStill.apply(b, grade, look, ref, 40_000)
        assertNotNull("${GlStill.broken}", out)
        assertArrayEquals(g.pixels(b), g.pixels(out!!))
        return g.draws.toList()
    }
    @Test fun aStillIsUprightItsProgramsStayWhileAValueMovesAndAllIsFreedWhenIdle() {
        val passes = still()
        assertEquals("turned, graded, turned back", 3 to listOf(1.2f), passes.size to passes[1].uniforms["uContrast"])
        val made = g.made
        assertEquals("the new value", listOf(1.5f), still(grade = contrast(1.5f))[1].uniforms["uContrast"])
        still(bitmap(4, 3))
        assertEquals("nothing built again for a value or a size", made, g.made)
        assertEquals("a look is a pass more, and the old chain is let go", 4 to 3, still(look = Look(sat = 0.3f)).size to g.programs.size)
        idle(); assertTrue(clean && g.programs.isEmpty())
        still(); assertEquals(1, g.contexts)
    }
    @Test fun aHalfFloatStillKeepsItsPrecisionAndAPackedOneIsWidened() {
        for (c in listOf(Bitmap.Config.RGBA_F16, Bitmap.Config.ARGB_8888, Bitmap.Config.RGBA_1010102)) still(bitmap(config = c))
        assertEquals(listOf(Bitmap.Config.RGBA_F16, Bitmap.Config.ARGB_8888, Bitmap.Config.RGBA_F16), g.uploads)
    }
    @Test @Config(sdk = [30]) fun anOlderPhoneMakesTheSameStill() { still() }
    @Test fun anErrorTurnsThePathOffWithItsReasonAndFreesTheImages() {
        val faults = mapOf<String, () -> Unit>("shader: line 1: no" to { g.compiles = false }, "program: too many" to { g.links = false }, "no float render targets" to { g.version = "OpenGL ES 2.0" })
        for ((words, fault) in faults) {
            fresh(); fault()
            assertNull(GlStill.apply(bitmap(), ClipGrade(), Look.NONE))
            assertEquals(words, GlStill.broken)
            assertTrue(words, clean)
            val made = g.made
            assertNull(GlStill.apply(bitmap(), ClipGrade(), Look.NONE))
            assertEquals("not tried again", made, g.made)
        }
        fresh(); ReflectionHelpers.setStaticField(GlStill::class.java, "app", null)
        assertNull("before the app is up", GlStill.apply(bitmap(), ClipGrade(), Look.NONE) ?: GlStill.broken)
    }
    @Test fun aFilmRunsItsWholeChainAndIsBuiltAgainForAnotherOriginalSize() {
        val node = GradeNode(1, film = Film()); val film = ClipGrade(listOf(GradeNode(2), node))
        assertTrue(GlStill.wants(film))
        for (other in listOf(null, contrast(1.2f), ClipGrade(listOf(node.copy(enabled = false))))) assertFalse(GlStill.wants(other))
        // (its tables are made beforehand: the still waits ten seconds at most)
        for (ref in listOf(1080, 2160)) FilmFx.setup(Film()).forImage(3, 2, ref)
        val passes = still(grade = film, ref = 1080)
        assertTrue("grain and all, not the colors alone", passes.any { "uGrainAmount" in it.source } && passes.none { "uPass;" in it.source })
        val made = g.made
        still(grade = film, ref = 1080); assertEquals(made, g.made)
        still(grade = film, ref = 2160); assertTrue(g.made > made)
    }
}
