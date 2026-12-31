package se.gendut.klipp

import android.opengl.EGL14
import android.opengl.EGLContext
import android.opengl.GLES20
import android.opengl.GLES30
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FilmEffect
import se.gendut.klipp.engine.FilmFx
import se.gendut.klipp.engine.FilmGl
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LiveGrades
import se.gendut.klipp.engine.NodeKeyLink
import se.gendut.klipp.engine.Occlusion
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Spektra
import se.gendut.klipp.engine.VideoHdr
import java.io.File
import java.nio.Buffer

/** OpenGL ES 3's rules without pixels: what is alive, what each draw reads and writes, and an even picture's value through the blurs. */
object K90FilmGpu {
    class Draw(val pass: String, val fbo: Int, val view: List<Int>, val values: Map<String, FloatArray>, val tex: Map<String, Int>, val even: Map<String, Float>) {
        fun f(name: String) = values.getValue(name)[0]
    }
    class Program(val source: String) {
        val types = Regex("""uniform\s+(?:(?:lowp|mediump|highp)\s+)?(\w+)\s+(\w+)(?:\[\d+])?\s*;""").findAll(source).associate { it.groupValues[2] to it.groupValues[1] }
        val names = types.keys.toList()
        val values = HashMap<String, FloatArray>()
        val pass = PASSES.first { it.second in source }.first
    }
    private val PASSES = listOf("node" to "uWideGrade", "final" to "uSharpDetail", "colorOnly" to "uPass", "expose" to "uInSize", "boost" to "uBoostEv", "print" to "uPrintOff",
        "develop2" to "uChroma", "develop1" to "uPositive", "blurVSum" to "uH3", "blurH4" to "o3 = vec4(s3", "level" to "uE0", "blurVHalf" to "s00", "blur" to "uDetail",
        "half" to "vec4(0.25 * s, 1.0)", "maxHalf" to "vec4(max(a, b), 1.0)", "copy" to "uIn")

    var version: String? = null; var status = 0; var links = true; var drawBuffers = 4; var queryResult = 0
    var refuses: (String) -> Boolean = { false }
    /** A draw of this pass gives a GL error. */
    var failing: String? = null
    var error = 0; var next = 0; var fbo = 0; var view = listOf(0, 0, 0, 0); var unit = 0; var current = 0
    val alive = HashMap<String, MutableSet<Int>>()
    val sources = HashMap<Int, String>(); val linked = HashMap<Int, String>(); val programs = HashMap<Int, Program>()
    val bound = HashMap<Pair<Int, Int>, Int>(); val attached = HashMap<Int, HashMap<Int, Int>>(); val even = HashMap<Int, Float>()
    val draws = ArrayList<Draw>()
    /** Passes that read the image they write, and uniforms set that the shader doesn't have. */
    val faults = ArrayList<String>()

    fun reset() {
        version = "OpenGL ES 3.2"; status = GLES20.GL_FRAMEBUFFER_COMPLETE; links = true; drawBuffers = 4; queryResult = 0; refuses = { false }; failing = null
        error = 0; next = 0; fbo = 0; unit = 0; current = 0
        for (m in listOf(alive, sources, linked, programs, bound, attached, even)) m.clear()
        draws.clear(); faults.clear()
    }
    fun make(kind: String): Int = (++next).also { alive.getOrPut(kind) { HashSet() } += it }
    fun drop(kind: String, ids: IntArray) { for (i in ids) if (i != 0 && alive[kind]?.remove(i) != true) faults += "$kind $i deleted twice" }
    fun left() = alive.filterValues { it.isNotEmpty() }
    fun set(l: Int, v: FloatArray) {
        if (l < 0) return
        if (l shr 8 != current) error = GLES20.GL_INVALID_OPERATION
        programs.getValue(l shr 8).let { it.values[it.names[l and 255]] = v }
    }
    fun draw() {
        val p = programs.getValue(current)
        val samplers = p.types.filterValues { it.startsWith("sampler") }
        fun at(n: String) = p.values[n]?.get(0)?.toInt() ?: 0
        // two kinds of sampler on one unit: the draw is refused
        if (p.pass == failing || samplers.entries.groupBy({ at(it.key) }, { it.value }).values.any { it.distinct().size > 1 }) error = GLES20.GL_INVALID_OPERATION
        val tex = samplers.mapValues { (n, t) -> bound[at(n) to if (t == "sampler3D") GLES30.GL_TEXTURE_3D else GLES20.GL_TEXTURE_2D] ?: 0 }
        val out = attached[fbo].orEmpty()
        if (tex.values.any { it in out.values }) faults += "${p.pass} reads what it writes"
        draws += Draw(p.pass, fbo, view, HashMap(p.values), tex, tex.mapValues { even[it.value] ?: 0f })
        fun v(n: String) = even[tex[n]] ?: 0f
        fun w(n: String) = p.values[n]?.get(0) ?: 0f
        fun k(n: String, r: String) = p.values.getValue(n).take(2 * at(r) + 1).sum()
        fun put(x: Float, i: Int = 0) { out[i]?.let { even[it] = x } }
        val up = if (w("uUseUp") == 1f) v("uUp") else 0f
        when (p.pass) {
            "expose" -> put(0.5f)
            "blur" -> { val b = k("uK", "uR") * v("uSrc"); val s = if (w("uDetail") == 1f) v("uSrc") - b else b; put(if (w("uUseAcc") == 1f) v("uAcc") + w("uW") * s else s) }
            "blurVHalf" -> put(k("uK", "uR") * v("uSrc"))
            "half", "maxHalf" -> put(v("uSrc"))
            "level" -> put(up + (0 until at("uN")).map { w("uW$it") * v("uE$it") }.sum())
            "blurH4" -> for (i in 0..3) put(k("uK$i", "uR") * v("uSrc"), i)
            "blurVSum" -> put(up + w("uW0") * v("uSrc") + (0 until at("uN")).map { w("uWe$it") * k("uK$it", "uR$it") * v("uH$it") }.sum())
            else -> put(0.25f)
        }
    }
}

@Implements(GLES20::class)
class K90FilmGles20Shadow {
    companion object {
        private val g = K90FilmGpu
        private val TYPES = mapOf("float" to GLES20.GL_FLOAT, "vec2" to GLES20.GL_FLOAT_VEC2, "vec3" to GLES20.GL_FLOAT_VEC3, "vec4" to GLES20.GL_FLOAT_VEC4,
            "mat3" to GLES20.GL_FLOAT_MAT3, "int" to GLES20.GL_INT, "sampler2D" to GLES20.GL_SAMPLER_2D)
        private fun part(a: FloatArray, at: Int, n: Int) = a.copyOfRange(at, at + n)

        @JvmStatic @Implementation fun glGetString(what: Int): String? = g.version
        @JvmStatic @Implementation fun glGetError(): Int = g.error.also { g.error = 0 }
        @JvmStatic @Implementation fun glGetIntegerv(what: Int, out: IntArray, at: Int) {
            if (what == GLES20.GL_VIEWPORT) for (i in 0..3) out[at + i] = g.view[i]
            else out[at] = when (what) { GLES20.GL_FRAMEBUFFER_BINDING -> g.fbo; GLES30.GL_MAX_DRAW_BUFFERS -> g.drawBuffers; else -> 8192 }
        }
        @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = g.make("texture") }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) = g.drop("texture", ids.copyOfRange(at, at + n))
        @JvmStatic @Implementation fun glGenFramebuffers(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = g.make("framebuffer") }
        @JvmStatic @Implementation fun glDeleteFramebuffers(n: Int, ids: IntArray, at: Int) = g.drop("framebuffer", ids.copyOfRange(at, at + n))
        @JvmStatic @Implementation fun glBindFramebuffer(target: Int, id: Int) { g.fbo = id }
        @JvmStatic @Implementation fun glFramebufferTexture2D(target: Int, point: Int, kind: Int, tex: Int, level: Int) {
            g.attached.getOrPut(g.fbo) { HashMap() }.let { if (tex == 0) it.remove(point - GLES20.GL_COLOR_ATTACHMENT0) else it[point - GLES20.GL_COLOR_ATTACHMENT0] = tex }
        }
        @JvmStatic @Implementation fun glCheckFramebufferStatus(target: Int): Int = g.status
        @JvmStatic @Implementation fun glViewport(x: Int, y: Int, w: Int, h: Int) { g.view = listOf(x, y, w, h) }
        @JvmStatic @Implementation fun glActiveTexture(unit: Int) { g.unit = unit - GLES20.GL_TEXTURE0 }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { g.bound[g.unit to target] = id }
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = g.make("shader")
        @JvmStatic @Implementation fun glShaderSource(id: Int, source: String) { g.sources[id] = source }
        @JvmStatic @Implementation fun glGetShaderiv(id: Int, what: Int, out: IntArray, at: Int) { out[at] = if (g.refuses(g.sources.getValue(id))) 0 else 1 }
        @JvmStatic @Implementation fun glGetShaderInfoLog(id: Int): String = "refused"
        @JvmStatic @Implementation fun glDeleteShader(id: Int) = g.drop("shader", intArrayOf(id))
        @JvmStatic @Implementation fun glCreateProgram(): Int = g.make("program")
        @JvmStatic @Implementation fun glAttachShader(id: Int, shader: Int) { g.linked[id] = g.linked[id].orEmpty() + g.sources.getValue(shader) }
        @JvmStatic @Implementation fun glLinkProgram(id: Int) { g.programs[id] = K90FilmGpu.Program(g.linked.getValue(id)) }
        @JvmStatic @Implementation fun glGetProgramInfoLog(id: Int): String = "no link"
        @JvmStatic @Implementation fun glDeleteProgram(id: Int) = g.drop("program", intArrayOf(id))
        @JvmStatic @Implementation fun glUseProgram(id: Int) { g.current = id }
        @JvmStatic @Implementation fun glGetProgramiv(id: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) {
                GLES20.GL_LINK_STATUS -> if (g.links) 1 else 0
                GLES20.GL_ACTIVE_UNIFORMS -> g.programs.getValue(id).names.size
                GLES20.GL_ACTIVE_ATTRIBUTES -> 1
                else -> 64
            }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(id: Int, i: Int, n: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) {
            "aFramePosition".toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetActiveUniform(id: Int, i: Int, n: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val p = g.programs.getValue(id)
            type[to] = TYPES.getValue(p.types.getValue(p.names[i])); p.names[i].toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(id: Int, name: String): Int {
            val i = g.programs.getValue(id).names.indexOf(name)
            if (i < 0) g.faults += "${g.programs.getValue(id).pass} has no $name"
            return if (i < 0) -1 else (id shl 8) or i
        }
        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = g.set(l, floatArrayOf(x.toFloat()))
        @JvmStatic @Implementation fun glUniform2i(l: Int, x: Int, y: Int) = g.set(l, floatArrayOf(x.toFloat(), y.toFloat()))
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = g.set(l, floatArrayOf(x))
        @JvmStatic @Implementation fun glUniform2f(l: Int, x: Float, y: Float) = g.set(l, floatArrayOf(x, y))
        @JvmStatic @Implementation fun glUniform3f(l: Int, x: Float, y: Float, z: Float) = g.set(l, floatArrayOf(x, y, z))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, n: Int, v: FloatArray, at: Int) = g.set(l, part(v, at, n))
        @JvmStatic @Implementation fun glUniform2fv(l: Int, n: Int, v: FloatArray, at: Int) = g.set(l, part(v, at, 2 * n))
        @JvmStatic @Implementation fun glUniform3fv(l: Int, n: Int, v: FloatArray, at: Int) = g.set(l, part(v, at, 3 * n))
        @JvmStatic @Implementation fun glUniform4fv(l: Int, n: Int, v: FloatArray, at: Int) = g.set(l, part(v, at, 4 * n))
        @JvmStatic @Implementation fun glUniformMatrix3fv(l: Int, n: Int, flip: Boolean, v: FloatArray, at: Int) = g.set(l, part(v, at, 9 * n))
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) = g.draw()
    }
}

@Implements(GLES30::class)
class K90FilmGles30Shadow {
    companion object {
        @JvmStatic @Implementation fun glUniform1ui(l: Int, x: Int) = K90FilmGpu.set(l, floatArrayOf(x.toFloat()))
        @JvmStatic @Implementation fun glGenQueries(n: Int, out: IntArray, at: Int) { out[at] = K90FilmGpu.make("query") }
        @JvmStatic @Implementation fun glDeleteQueries(n: Int, ids: IntArray, at: Int) = K90FilmGpu.drop("query", ids)
        @JvmStatic @Implementation fun glGetQueryObjectuiv(id: Int, what: Int, out: IntArray, at: Int) { out[at] = K90FilmGpu.queryResult }
        @JvmStatic @Implementation fun glTexImage3D(t: Int, l: Int, f: Int, w: Int, h: Int, d: Int, b: Int, fmt: Int, type: Int, px: Buffer?) =
            assertEquals("the table fills its texture", w * h * d * 4, px!!.remaining())
    }
}

@Implements(EGL14::class)
class K90FilmEglShadow {
    companion object {
        @JvmStatic @Implementation fun eglGetCurrentContext(): EGLContext =
            ReflectionHelpers.callConstructor(EGLContext::class.java, ClassParameter.from(Long::class.javaPrimitiveType, 1L))
    }
}

/** The film's GPU passes in playback and export: their order, what they are given, their fallbacks and what they leave behind. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90FilmGles20Shadow::class, K90FilmGles30Shadow::class, K90FilmEglShadow::class])
class K90FilmGlTest {
    private val gpu = K90FilmGpu
    private val input = 1_000_000
    /** The colors and nothing else. */
    private val plain = Film(halation = 0f, scatter = 0f, couplers = 0f, sharpen = 0f, grain = false, glare = false)
    /** A small format: the blurs reach many pixels, into the pyramid's coarse levels. */
    private val rich = Film(format = 2f, diffusion = "cinebloom", diffusionStrength = 1f)
    private val effects = plain.copy(effectsOnly = true)

    private fun forgetProbe() = ReflectionHelpers.setStaticField(FilmGl::class.java, "probed", null)

    @Before fun setUp() { Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }; gpu.reset(); forgetProbe(); Occlusion.clear() }

    @After fun tearDown() {
        FilmGl.profile = null; FilmGl.fusedBlur = true; Occlusion.clear(); forgetProbe()
        assertEquals(emptyList<String>(), gpu.faults)
    }

    private fun frame(p: BaseGlShaderProgram, us: Long = 0L, w: Int = 64, h: Int = 48): List<K90FilmGpu.Draw> {
        p.configure(w, h)
        gpu.draws.clear(); gpu.fbo = 77; gpu.view = listOf(5, 6, w, h)
        p.drawFrame(input, us)
        val last = gpu.draws.last()
        assertEquals("the picture goes where the caller wanted it", 77 to listOf(5, 6, w, h), last.fbo to last.view)
        return gpu.draws.toList()
    }
    private fun List<K90FilmGpu.Draw>.of(pass: String) = single { it.pass == pass }
    private fun closed(p: BaseGlShaderProgram) { p.release(); assertEquals("nothing left on the GPU", emptyMap<String, Any>(), gpu.left()) }

    @Test fun aPhoneWithoutFloatImagesIsFoundOnceAndLeavesNothing() {
        fun probe(set: () -> Unit): Boolean { gpu.reset(); forgetProbe(); set(); return FilmGl.floatTargets() }
        for (set in listOf({ gpu.version = null }, { gpu.version = "OpenGL ES 2.0" }, { gpu.status = 0 }, { gpu.error = GLES20.GL_OUT_OF_MEMORY })) {
            assertFalse(probe(set))
            assertTrue(FilmGl.knownColorOnlyFallback)
            gpu.reset()
            assertFalse("asked once", FilmGl.floatTargets())
        }
        assertTrue(probe {})
        assertFalse(FilmGl.knownColorOnlyFallback)
        assertEquals(emptyMap<String, Any>(), gpu.left())
    }

    @Test fun theFilmRunsInItsOrderAndReusesItsImages() {
        val p = FilmGl.Program(rich, null, false)
        val a = frame(p, 40_000, 160, 96)
        assertEquals(listOf("expose", "develop1", "develop2", "print", "final"), a.map { it.pass }.filter { it in setOf("expose", "develop1", "develop2", "print", "final") })
        assertFalse(p.usingColorOnly)
        val (mu, sigma) = FilmFx.glareLn(FilmFx.setup(rich))!!
        assertEquals(listOf(mu.toFloat(), sigma.toFloat()), a.of("print").values.getValue("uGlareLn").toList())
        assertEquals(listOf(1f, 0f, 0.7f), listOf("uSharp", "uSharpDetail", "uAmount").map { a.of("final").f(it) })
        val made = gpu.next
        fun seed(us: Long) = frame(p, us, 160, 96).of("develop2").f("uSeed")
        assertEquals("the same frame has the same grain", a.of("develop2").f("uSeed"), seed(40_000), 0f)
        assertNotEquals(seed(40_000), seed(80_000))
        assertEquals("no new images from frame to frame", made, gpu.next)
        p.configure(96, 64)
        assertEquals("another size: the old images are gone", 1, gpu.alive.getValue("framebuffer").size)
        closed(p)
    }

    @Test fun bothPyramidsKeepAnEvenPicturesLight() {
        var fusedPasses = 0
        for (film in listOf(rich, rich.copy(diffusion = null))) {
            val fr = FilmFx.setup(film).forImage(160, 96)
            val els = FilmFx.Pyramid.ELS
            /** The images the fused order needs at full resolution, against what it has ([room]). */
            fun fuses(f: FilmFx.Fit, room: Int): Boolean {
                val used = (0 until f.count).filter { e -> (0..2).any { f.w[it][e + 1] != 0f } }
                val full = used.filter { els[it].k == 0 } + if (used.any { els[it].k > 0 }) listOf(els.first { it.k == 1 }.parent) else emptyList()
                return !f.isIdentity && full.distinct().size <= room
            }
            for ((fused, buffers) in listOf(true to 4, true to 1, false to 4)) {
                FilmGl.fusedBlur = fused; gpu.drawBuffers = buffers
                val p = FilmGl.Program(film, null, false)
                val d = frame(p, 0, 160, 96)
                val want = if (!fused) 0 else listOf(fr.camera to 4, fr.couplers!! to 3).count { (f, room) -> fuses(f, minOf(room, buffers)) }
                assertEquals("fused $fused, $buffers buffers", want, d.count { it.pass == "blurVSum" })
                fusedPasses += want
                assertEquals("the camera's blurs", 0.5f * fr.camera.w[0].sum(), d.of("develop1").even.getValue("uRaw"), 1e-4f)
                assertEquals("the couplers' diffusion", 0.25f * fr.couplers!!.w[0].sum(), d.of("develop2").even.getValue("uCorr"), 1e-4f)
                closed(p)
            }
        }
        assertTrue("the fused order was tried", fusedPasses > 0)
    }

    @Test fun theBoostAveragesTo128AndThenTakesTheLargest() {
        val p = FilmGl.Program(plain.copy(boostEv = 2f, boostRange = 3f), null, false)
        val d = frame(p, 0, 300, 200)
        val down = d.drop(1).takeWhile { it.pass != "boost" }
        assertEquals(listOf("half", "half") + List(7) { "maxHalf" }, down.map { it.pass })
        assertEquals(listOf(150 to 100, 75 to 50, 38 to 25, 19 to 13, 10 to 7, 5 to 4, 3 to 2, 2 to 1, 1 to 1), down.map { it.view[2] to it.view[3] })
        assertEquals(listOf(2f, 4f, 1f), listOf("uBoostEv", "uProtectEv", "uRange").map { d.of("boost").f(it) })
        // nothing else was asked for
        assertEquals(listOf("boost", "develop2", "print", "final"), d.drop(1 + down.size).map { it.pass })
        assertEquals(listOf(0f, 0f), listOf("uCouplers", "uGrain").map { d.of("develop2").f(it) })
        assertEquals(0f, d.of("print").f("uGlare"), 0f)
        closed(p)
    }

    @Test fun slidesTheEnlargerAndSmallPreviewsTakeTheirOwnSteps() {
        val slide = FilmGl.Program(Film(film = "fujifilm_velvia_100", print = null, scanBlur = 1f), null, false)
        val s = frame(slide)
        assertEquals(1f, s.of("develop1").f("uPositive"), 0f)
        assertEquals("scanned, not printed", listOf(0f, 0f, 0f), listOf("uPrinting", "uMode", "uGlare").map { s.of("print").f(it) })
        assertEquals("blurred by the scanner, then sharpened", listOf("blur", "blur", "blur", "final"), s.map { it.pass }.takeLast(4))
        closed(slide)
        val printed = FilmGl.Program(rich.copy(diffusion = null, enlargerDiffusion = "black_pro_mist"), null, false, refShort = 96)
        val d = frame(printed)
        assertEquals("the paper's exposure is written, blurred and then printed", listOf(2f, 1f), d.filter { it.pass == "print" }.map { it.f("uMode") })
        assertTrue(d.indexOfLast { it.pass == "print" } - d.indexOfFirst { it.pass == "print" } > 1)
        assertEquals("smaller than the export: the mask is kept as detail", 1f, d.of("final").f("uSharpDetail"), 0f)
        assertEquals(1, d.count { it.pass == "blur" && it.f("uDetail") == 1f })
        closed(printed)
    }

    @Test fun onlyTheEffectsDivideOutTheFilmsColors() {
        val p = FilmGl.Program(effects, null, false)
        val d = frame(p).of("final")
        val s = FilmFx.setup(effects)
        assertEquals(listOf(1f, Spektra.composite(null, 0f, effects).size.toFloat(), FilmFx.ENCODE_N.toFloat(), s.linMax), listOf("uKeep", "uLutN", "uEncodeN", "uLinMax").map { d.f(it) })
        assertNotEquals(d.tex["uEncode"], d.tex["uDecode"])
        val made = gpu.next
        assertEquals("the tables stay", d.tex, frame(p).of("final").tex)
        assertEquals(made, gpu.next)
        closed(p)
    }

    @Test fun everySourceGetsItsOwnRange() {
        val log = OpenDrt.Input.APPLE
        val cases = listOf(FilmEffect(plain) to 0f, FilmEffect(plain, wide = true) to 1f, FilmEffect(plain, wide = true, filmSource = VideoHdr.Kind.HLG) to 2f,
            FilmEffect(effects, wide = true, filmSource = VideoHdr.Kind.PQ) to 1f, FilmEffect(plain, wide = true, expandPrint = true) to 3f,
            FilmEffect(plain.copy(input = log.key), wide = true, expandPrint = true) to 4f)
        for ((effect, range) in cases) {
            val p = effect.toGlShaderProgram(RuntimeEnvironment.getApplication(), false) as FilmGl.Program
            val d = frame(p)
            assertEquals(listOf(range, range), listOf(d.of("expose"), d.of("final")).map { it.f("uWideFilm") })
            assertEquals(if (range == 4f) log.gamut.slice(3..5) else null, d.of("final").values["uSceneY"]?.toList())
            closed(p)
        }
    }

    @Test fun playbackFollowsTheSlidersAndSkipsACoveredClip() {
        val clip = 90_001L
        fun put(f: Film, mix: Float) = LiveGrades.put(clip, GradeNode(2, film = f, mix = mix))
        put(plain, 0.4f)
        val main = FilmGl.Program(plain, clip to 2, false, main = true)
        val layer = FilmGl.Program(plain, clip to 2, false)
        assertEquals(0.4f, frame(main).of("final").f("uMix"), 0f)
        put(plain.copy(ev = 1f), 0.8f)
        val d = frame(main)
        assertEquals(2f to 0.8f, d.of("expose").f("uEv") to d.of("final").f("uMix"))
        assertEquals(2L, Occlusion.filmedFrames(clip))
        val skipped = Occlusion.skipped
        Occlusion.hideMain(clip)
        assertEquals(listOf("copy"), frame(main).map { it.pass })
        assertTrue("only the main player's is covered", frame(layer).size > 1)
        Occlusion.showMain(clip); Occlusion.hide(clip)
        for (p in listOf(main, layer)) assertEquals(input, frame(p).single().tex["uIn"])
        assertEquals(skipped + 3 to 2L, Occlusion.skipped to Occlusion.filmedFrames(clip))
        gpu.failing = "copy"
        assertEquals(7L, assertThrows(VideoFrameProcessingException::class.java) { main.drawFrame(input, 7) }.presentationTimeUs)
        gpu.failing = null; Occlusion.clear()
        assertTrue(frame(main).size > 1)
        layer.release(); closed(main)
    }

    @Test fun aFilmThatFailsWhilePlayingKeepsItsColorsWithinTheKey() {
        val link = NodeKeyLink(true).apply { target(64, 48) }
        val p = FilmGl.Program(plain, null, false, fixedMix = 0.5f, link = link)
        frame(p).of("final").let { assertEquals(1f to link.key(), it.f("uUseKey") to it.tex["uKey"]) }
        val before = FilmGl.colorOnly.get()
        gpu.failing = "final"
        val c = frame(p).last()
        assertEquals("colorOnly", c.pass)
        assertEquals(listOf(0.5f, 1f, 0f), listOf("uMix", "uUseKey", "uPass").map { c.f(it) })
        assertEquals(link.key(), c.tex["uKey"])
        assertTrue(p.usingColorOnly)
        assertEquals("told to the export", before + 1, FilmGl.colorOnly.get())
        assertEquals("the film's images are freed (its own framebuffer and the key's stay)", 2, gpu.alive.getValue("framebuffer").size)
        link.clear()
        val made = gpu.next
        assertEquals(listOf(0f), frame(p).map { it.f("uUseKey") })
        assertEquals("the baked colors stay", made, gpu.next)
        gpu.failing = "colorOnly"
        assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(input, 9) }
        link.release(); closed(p)
        // playback says nothing: the export makes its own film
        gpu.failing = "final"
        val live = FilmGl.Program(plain, 90_002L to 1, false)
        assertEquals("colorOnly", frame(live).last().pass)
        assertEquals(before + 1, FilmGl.colorOnly.get())
        closed(live)
    }

    /**
     * A mask taken away left its sampler on the unit the next table took: the draw failed and the film lost its effects for
     * good. Told by what is drawn alone; how the samplers are bound is the next two tests' business.
     */
    @Test fun aMaskTakenAwayLeavesTheWholeFilm() {
        for (film in listOf(plain, effects)) {
            val link = NodeKeyLink(true)
            val p = FilmGl.Program(film, null, false, link = link)
            val told = FilmGl.colorOnly.get()
            // (from a frame with the mask: that is what leaves the sampler behind)
            for ((i, masked) in listOf(true, false, true).withIndex()) {
                if (masked) link.target(64, 48) else link.clear()
                val d = frame(p)
                val what = "frame $i, ${if (masked) "with" else "without"} the mask, effects only ${film.effectsOnly}"
                assertFalse("$what: fell back to the colors alone", p.usingColorOnly)
                assertEquals("$what: the film's own last pass", "final", d.last().pass)
                assertEquals("$what: where it applies", if (masked) 1f else 0f, d.last().f("uUseKey"), 0f)
            }
            assertEquals("no fallback told to the export", told, FilmGl.colorOnly.get())
            link.release(); closed(p)
        }
    }

    /** The key's sampler has a unit of its own in every frame, with a mask or without. */
    @Test fun aMaskCanComeAndGoInTheSameProgram() {
        for (film in listOf(plain, effects)) {
            val link = NodeKeyLink(true)
            val p = FilmGl.Program(film, null, false, link = link)
            val colors = FilmGl.ColorProgram(film, null, false, 1f, link, false, 1)
            // (the first frame has none: nothing was bound before it)
            for ((i, masked) in listOf(false, true, false, false, true, false).withIndex()) {
                if (masked) link.target(64, 48) else link.clear()
                for (d in listOf(frame(p).last(), frame(colors).single())) {
                    val what = "frame $i, ${d.pass}, effects only ${film.effectsOnly}"
                    assertEquals(what, if (masked) 1f to link.key() else 0f to input, d.f("uUseKey") to d.tex["uKey"])
                    ownUnits(what, d)
                }
                assertFalse("frame $i: the whole film", p.usingColorOnly)
            }
            colors.release(); link.release(); closed(p)
        }
    }

    @Test fun everyPassGivesEverySamplerItsOwnUnit() {
        val p = FilmGl.Program(rich.copy(enlargerDiffusion = "glimmerglass", scanBlur = 1f, boostEv = 1f), null, false)
        for (fused in listOf(true, false)) {
            FilmGl.fusedBlur = fused
            for (d in frame(p, 0, 160, 96)) ownUnits(d.pass, d)
        }
        assertFalse(p.usingColorOnly)
        closed(p)
    }

    private fun ownUnits(what: String, d: K90FilmGpu.Draw) {
        val units = d.tex.keys.associateWith { d.values[it]?.get(0) }
        assertTrue("$what: every sampler is set: $units", units.values.none { it == null })
        assertEquals("$what: a unit each: $units", units.size, units.values.distinct().size)
    }

    @Test fun aPhoneThatRefusesTheShadersFallsBackStepByStep() {
        val ctx = RuntimeEnvironment.getApplication()
        val before = FilmGl.colorOnly.get()
        gpu.refuses = { "uBoostEv" in it }
        assertTrue(FilmEffect(plain).toGlShaderProgram(ctx, false) is FilmGl.ColorProgram)
        assertTrue(FilmEffect(plain, 90_003L to 1).toGlShaderProgram(ctx, false) is FilmGl.ColorProgram)
        assertEquals("only what is exported counts", before + 1, FilmGl.colorOnly.get())
        // not one of the film's own shaders: the colors in a plain node, or nothing where it would color too much
        gpu.refuses = { "in vec4 aPos" in it }
        for ((effect, lut) in listOf(FilmEffect(plain, mix = 0.6f) to 1f, FilmEffect(effects) to 0f, FilmEffect(plain, link = NodeKeyLink(true)) to 0f)) {
            val d = frame(effect.toGlShaderProgram(ctx, false) as BaseGlShaderProgram).single()
            assertEquals("node" to lut, d.pass to d.f("uUseLut"))
            assertEquals(if (lut == 1f) 0.6f else 1f, d.f("uMix"), 0f)
        }
    }

    @Test fun theColorsAloneFollowTheFilmAndCleanUp() {
        val live = 90_004L to 3
        val p = FilmGl.ColorProgram(plain, live, false, 0.3f, null, true, 2)
        val a = frame(p).single()
        assertEquals(listOf(2f, 0f, 0.3f, 0f), listOf("uWideFilm", "uPass", "uMix", "uUseKey").map { a.f(it) })
        LiveGrades.put(live.first, GradeNode(live.second, film = effects, mix = 0.9f))
        val b = frame(p).single()
        assertEquals(1f to 0.9f, b.f("uPass") to b.f("uMix"))
        assertEquals("the old table is replaced", setOf(b.tex["uLut"]), gpu.alive["texture"])
        gpu.failing = "colorOnly"
        assertEquals(11L, assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(input, 11) }.presentationTimeUs)
        closed(p)
        // a film without tables, a program that doesn't link: refused, and nothing is left
        assertThrows(Exception::class.java) { FilmGl.ColorProgram(Film(film = "no such stock"), null, false, 1f, null, false, 1) }
        gpu.links = false
        val e = assertThrows(IllegalStateException::class.java) { FilmGl.ColorProgram(plain, null, false, 1f, null, false, 1) }
        assertEquals("film: link: no link", e.message)
        assertEquals(emptyMap<String, Any>(), gpu.left())
    }

    @Test fun theBenchmarkTimesEveryStageWithoutASign() {
        val times = ArrayList<Pair<String, Double>>()
        val p = FilmGl.Program(rich.copy(enlargerDiffusion = "glimmerglass", scanBlur = 1f, boostEv = 1f), null, false)
        FilmGl.profile = { stage, ms -> times += stage to ms }
        gpu.queryResult = -1
        frame(p, 0, 160, 96)
        val main = listOf("expose", "boost", "camera", "develop1", "couplers", "develop", "grainBlur", "enlarger", "print", "scanBlur", "sharpenH", "final")
        assertEquals(main, times.map { it.first }.filter { ':' !in it })
        for ((stage, ms) in times) assertEquals(stage, 4294.967295, ms, 1e-9)
        closed(p)
    }
}

/** In Robolectric the platform error formatter may require the absent GL10 interface. */
@Implements(android.opengl.GLU::class)
class K90FilmGluShadow {
    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun gluErrorString(error: Int): String = "GL error $error"
    }
}
