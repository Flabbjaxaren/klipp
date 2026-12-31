package se.gendut.klipp

import android.opengl.GLES20
import android.util.Half
import androidx.media3.common.VideoFrameProcessingException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.Affine
import se.gendut.klipp.engine.FlowBlurField
import se.gendut.klipp.engine.FlowBlurProgram
import se.gendut.klipp.engine.MotionFlow
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.WindowTrack
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.nio.Buffer
import java.nio.ShortBuffer
import java.util.zip.DataFormatException
import java.util.zip.DeflaterOutputStream

/** What a GPU was told: its programs (with the uniforms their shaders declare), its half float textures and its draws. */
object K90MotionGl {
    class Program(val id: Int) {
        val sources = ArrayList<String>()
        val uniforms = HashMap<String, List<Float>>()
        val declared get() = Regex("uniform\\s+(\\w+)\\s+(\\w+);").findAll(sources.joinToString("\n")).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val attributes get() = Regex("(?m)^(?:attribute|in)\\s+vec4\\s+(\\w+);").findAll(sources.first()).map { it.groupValues[1] }.toList()
    }
    /** A texture as last filled: RGBA half floats, its first row first. */
    class Texture(val w: Int, val h: Int, private val halves: ShortArray) {
        fun at(x: Int, y: Int, c: Int) = Half.toFloat(halves[(y * w + x) * 4 + c])
    }
    class Draw(val program: Program, val uniforms: Map<String, List<Float>>, private val units: Map<Int, Int>) {
        fun value(name: String): Float = uniforms.getValue(name).single()
        /** The texture the sampler [name] reads. */
        fun sampled(name: String): Int = units.getValue(value(name).toInt())
    }

    val programs = ArrayList<Program>()
    val draws = ArrayList<Draw>()
    val textures = HashMap<Int, Texture>()
    val deletedPrograms = ArrayList<Int>()
    val deletedTextures = ArrayList<Int>()
    /** The answers of the coming glGetError calls. */
    val errors = ArrayDeque<Int>()
    /** Runs while a program is linked. */
    var linking: () -> Unit = {}

    internal val shaders = ArrayList<String>()
    internal val locations = ArrayList<Pair<Int, String>>()
    internal val units = HashMap<Int, Int>()
    internal var unit = 0
    internal var current = 0
    internal var lastTexture = 100

    fun reset() {
        programs.clear(); draws.clear(); textures.clear(); deletedPrograms.clear(); deletedTextures.clear(); errors.clear()
        shaders.clear(); locations.clear(); units.clear()
        unit = 0; current = 0; lastTexture = 100; linking = {}
    }
}

@Implements(GLES20::class)
class K90MotionGlShadow {
    companion object {
        private val gl = K90MotionGl
        private fun program(id: Int) = gl.programs[id - 1]
        private fun put(location: Int, v: List<Float>) { val (p, name) = gl.locations[location]; program(p).uniforms[name] = v }
        private fun fill(w: Int, h: Int, b: Buffer?) {
            val d = (b as? ShortBuffer)?.duplicate() ?: return
            gl.textures[gl.units.getValue(gl.unit)] = K90MotionGl.Texture(w, h, ShortArray(d.remaining()).also { d.get(it) })
        }

        @JvmStatic @Implementation fun glGetError(): Int = gl.errors.removeFirstOrNull() ?: GLES20.GL_NO_ERROR
        @JvmStatic @Implementation fun glCreateShader(type: Int): Int { gl.shaders += ""; return gl.shaders.size }
        @JvmStatic @Implementation fun glShaderSource(shader: Int, source: String) { gl.shaders[shader - 1] = source }
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = GLES20.GL_TRUE }
        @JvmStatic @Implementation fun glCreateProgram(): Int { gl.programs += K90MotionGl.Program(gl.programs.size + 1); return gl.programs.size }
        @JvmStatic @Implementation fun glAttachShader(program: Int, shader: Int) { program(program).sources += gl.shaders[shader - 1] }
        @JvmStatic @Implementation fun glLinkProgram(program: Int) = gl.linking()
        @JvmStatic @Implementation fun glUseProgram(program: Int) { gl.current = program }
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) { gl.deletedPrograms += program }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = when (what) {
                GLES20.GL_ACTIVE_UNIFORMS -> program(program).declared.size
                GLES20.GL_ACTIVE_ATTRIBUTES -> program(program).attributes.size
                GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH, GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH -> 64
                else -> GLES20.GL_TRUE
            }
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) {
            program(program).attributes[index].toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            val (kind, called) = program(program).declared[index]
            type[to] = when (kind) { "sampler2D" -> GLES20.GL_SAMPLER_2D; "vec2" -> GLES20.GL_FLOAT_VEC2; "float" -> GLES20.GL_FLOAT; else -> error("a $kind uniform") }
            called.toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetUniformLocation(program: Int, name: String): Int {
            val key = program to name
            if (key !in gl.locations) gl.locations += key
            return gl.locations.indexOf(key)
        }
        @JvmStatic @Implementation fun glUniform1i(l: Int, x: Int) = put(l, listOf(x.toFloat()))
        @JvmStatic @Implementation fun glUniform1f(l: Int, x: Float) = put(l, listOf(x))
        @JvmStatic @Implementation fun glUniform2f(l: Int, x: Float, y: Float) = put(l, listOf(x, y))
        @JvmStatic @Implementation fun glUniform1fv(l: Int, count: Int, v: FloatArray, at: Int) = put(l, v.slice(at until at + count))
        @JvmStatic @Implementation fun glUniform2fv(l: Int, count: Int, v: FloatArray, at: Int) = put(l, v.slice(at until at + 2 * count))
        @JvmStatic @Implementation fun glActiveTexture(unit: Int) { gl.unit = unit - GLES20.GL_TEXTURE0 }
        @JvmStatic @Implementation fun glGenTextures(n: Int, out: IntArray, at: Int) { for (i in 0 until n) out[at + i] = ++gl.lastTexture }
        @JvmStatic @Implementation fun glDeleteTextures(n: Int, ids: IntArray, at: Int) { gl.deletedTextures += ids.slice(at until at + n) }
        @JvmStatic @Implementation fun glBindTexture(target: Int, id: Int) { gl.units[gl.unit] = id }
        @JvmStatic @Implementation fun glTexImage2D(target: Int, level: Int, kept: Int, w: Int, h: Int, border: Int, format: Int, type: Int, b: Buffer?) = fill(w, h, b)
        @JvmStatic @Implementation fun glTexSubImage2D(target: Int, level: Int, x: Int, y: Int, w: Int, h: Int, format: Int, type: Int, b: Buffer?) = fill(w, h, b)
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) {
            val p = program(gl.current)
            gl.draws += K90MotionGl.Draw(p, HashMap(p.uniforms), HashMap(gl.units))
        }
    }
}

/** The flow files, the blur vectors made from them and what the blur's shader is given for each frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90MotionGlShadow::class])
class K90MotionFlowTest {
    @get:Rule val tmp = TemporaryFolder()
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val gl = K90MotionGl
    private val fps = projectFps

    @Before fun clean() { gl.reset(); projectFps = 25.0 }
    @After fun cleanAgain() { gl.reset(); projectFps = fps; MotionFlow.dir(ctx).deleteRecursively() }

    /** nativeFlowFrame's answer for a [w]×[h] grid. */
    private fun grid(w: Int, h: Int, f: (Int, Int) -> Pair<Float, Float>) = FloatArray(2 + w * h * 2).also { v ->
        v[0] = w.toFloat(); v[1] = h.toFloat()
        for (j in 0 until h) for (i in 0 until w) { val (x, y) = f(i, j); v[2 + (j * w + i) * 2] = x; v[3 + (j * w + i) * 2] = y }
    }

    private fun flow(times: List<Double>, rotation: Int = 0, g: (Int) -> FloatArray): MotionFlow.Field {
        val f = tmp.newFile()
        val w = MotionFlow.Writer(f, rotation)
        times.forEachIndexed { k, t -> w.add(t, g(k), 128, 128) }
        assertEquals(times.size, w.frames)
        assertTrue(w.close())
        return MotionFlow.Field(f)
    }

    private fun packed(vararg shorts: Int) = ByteArrayOutputStream().also { o ->
        DeflaterOutputStream(o).use { d -> for (s in shorts) { d.write(s and 255); d.write(s shr 8 and 255) } }
    }.toByteArray()

    /** A flow file written by hand, right or wrong. */
    private fun raw(f: File, blobs: List<ByteArray>, magic: Int = 0x4B464C57, version: Int = 1, gw: Int = 2, gh: Int = 1, n: Int = blobs.size, claimed: Int = 0): File {
        f.parentFile!!.mkdirs()
        DataOutputStream(f.outputStream()).use { d ->
            for (v in listOf(magic, version, gw, gh, n)) d.writeInt(v)
            blobs.forEachIndexed { i, b -> d.writeDouble(i * 0.04); d.writeInt(b.size + claimed) }
            blobs.forEach(d::write)
        }
        return f
    }

    // ---------------------------------------------------------------- the files

    @Test fun picturesStoredUpsideDownOrTurnedLeftAreTurnedUpright() {
        // one marked cell in the buffer's top left corner, moving right 4 and down 8 of 128 px
        val corner = grid(3, 2) { i, j -> if (i == 0 && j == 0) 4f to 8f else 0f to 0f }
        flow(listOf(0.0), 180) { corner }.use { f ->
            assertEquals(3 to 2, f.gw to f.gh)
            val v = f.frame(0)
            assertEquals("bottom right, moving left", -4f / 128, v[5 * 2], 0f)
            assertEquals("and up", -8f / 128, v[5 * 2 + 1], 0f)
            assertEquals(2, v.count { it != 0f })
        }
        flow(listOf(0.0), 270) { corner }.use { f ->
            assertEquals(2 to 3, f.gw to f.gh)
            val v = f.frame(0)
            assertEquals("bottom left, what went down goes right", 8f / 128, v[4 * 2], 0f)
            assertEquals("what went right goes up", -4f / 128, v[4 * 2 + 1], 0f)
            assertEquals(2, v.count { it != 0f })
        }
    }

    @Test fun answersThatHoldNoWholeGridAreLeftOut() {
        val out = File(tmp.root, "deep/er/a.kflw")
        val bad = listOf(floatArrayOf(), floatArrayOf(2f), floatArrayOf(0f, 2f), floatArrayOf(2f, -1f), floatArrayOf(2f, 2f, 1f, 1f))
        val none = MotionFlow.Writer(out, 0)
        for (g in bad) none.add(0.0, g, 128, 128)
        assertEquals(0, none.frames)
        assertFalse("nothing to write", none.close())
        assertFalse(out.parentFile!!.exists())

        val w = MotionFlow.Writer(out, 0)
        w.add(0.0, grid(2, 1) { _, _ -> 1e6f to -1e6f }, 128, 128)
        w.add(0.1, grid(3, 1) { _, _ -> 1f to 1f }, 128, 128)
        w.add(0.2, grid(2, 2) { _, _ -> 1f to 1f }, 128, 128)
        assertEquals("only the first frame's grid", 1, w.frames)
        assertTrue(w.close())
        assertFalse(File(out.path + ".tmp").exists())
        MotionFlow.Field(out).use { f ->
            assertArrayEquals("kept at the widest value, never wrapped round", floatArrayOf(32767f / 8192, -32767f / 8192, 32767f / 8192, -32767f / 8192), f.frame(0), 0f)
            assertEquals("one frame: a usual frame time", 1.0 / 30, f.dt, 0.0)
        }
    }

    @Test fun theNearestFrameAndTheFrameTimeOfAnUnevenFile() {
        flow(listOf(0.0, 0.1, 0.3)) { grid(1, 1) { _, _ -> 1f to 0f } }.use { f ->
            assertEquals(listOf(0, 0, 0, 1, 1, 2, 2, 2), listOf(-5.0, 0.0, 0.04, 0.1, 0.15, 0.25, 0.3, 9.0).map(f::nearest))
            assertEquals(0.2, f.dt, 1e-9)
        }
        flow(listOf(1.0, 1.0, 1.0)) { grid(1, 1) { _, _ -> 1f to 0f } }.use { assertEquals("never zero", 1e-3, it.dt, 0.0) }
    }

    @Test fun onlyTheFramesLastReadAreKept() {
        flow(List(6) { it * 0.04 }) { k -> grid(1, 1) { _, _ -> k.toFloat() to 0f } }.use { f ->
            val first = f.frame(0)
            assertSame(first, f.frame(0))
            for (k in 1..5) assertEquals(k / 128f, f.frame(k)[0], 0f)
            val last = f.frame(5)
            assertSame(last, f.frame(5))
            val again = f.frame(0)
            assertNotSame("read from the file again", first, again)
            assertArrayEquals(first, again, 0f)
        }
    }

    @Test fun aFileThatIsNoFlowFileIsNotOpened() {
        val blob = listOf(packed(64, 0, 64, 0))
        fun opens(id: String, write: (File) -> Unit): Boolean {
            write(MotionFlow.file(ctx, id).apply { parentFile!!.mkdirs() })
            return MotionFlow.open(ctx, id)?.use { true } ?: false
        }
        assertNull(MotionFlow.open(ctx, "missing"))
        assertTrue(opens("right") { raw(it, blob) })
        assertFalse(opens("short") { it.writeText("KF") })
        assertFalse(opens("magic") { raw(it, blob, magic = 7) })
        assertFalse(opens("version") { raw(it, blob, version = 2) })
        for ((w, h) in listOf(0 to 1, 5000 to 1, 1 to 0, 1 to 5000)) assertFalse("$w × $h", opens("grid") { raw(it, blob, gw = w, gh = h) })
        for (n in listOf(0, -1, 2_000_000)) assertFalse("$n frames", opens("count") { raw(it, blob, n = n) })
        assertFalse("its list of frames cut short", opens("list") { raw(it, blob, n = 500) })
        val ids = List(50) { MotionFlow.newId() }
        assertEquals(50, ids.toSet().size)
        assertTrue(ids.all { Regex("[0-9a-f]{20}").matches(it) })
    }

    @Test fun aDamagedFrameIsAnErrorAndAShortOneStandsStillWhereItEnds() {
        val f = raw(File(tmp.root, "d.kflw"), listOf(packed(64, -128), ByteArray(12) { -1 }))
        MotionFlow.Field(f).use {
            assertArrayEquals(floatArrayOf(64f / 8192, -128f / 8192, 0f, 0f), it.frame(0), 0f)
            assertThrows(DataFormatException::class.java) { it.frame(1) }
        }
        MotionFlow.Field(raw(File(tmp.root, "e.kflw"), listOf(packed(64, 0, 64, 0)), claimed = 100)).use {
            assertThrows(EOFException::class.java) { it.frame(0) }
        }
    }

    @Test fun theSweepLeavesWhatIsNotItsOwnAndWhatIsNamed() {
        val projects = tmp.newFolder("projects")
        assertEquals("no flow folder at all", 0, MotionFlow.sweep(ctx, projects, before = 5000))
        val dir = MotionFlow.dir(ctx).apply { mkdirs() }
        val notes = File(dir, "notes.txt").apply { writeText("x"); setLastModified(1000) }
        val folder = File(dir, "folder.kflw").apply { mkdirs(); setLastModified(1000) }
        val used = MotionFlow.file(ctx, "used").apply { writeText("x"); setLastModified(1000) }
        File(projects, "a.media.json").writeText("{\"flow\":\"used\"}")
        assertEquals(0, MotionFlow.sweep(ctx, projects, before = 5000))
        assertTrue(notes.exists() && folder.exists() && used.exists())
        File(projects, "a.media.json").writeText("{}")
        assertEquals(1, MotionFlow.sweep(ctx, projects, before = 5000))
        assertTrue(notes.exists() && folder.exists() && !used.exists())
    }

    // ---------------------------------------------------------------- the vectors

    @Test fun valuesThatAreNoNumbersMoveNothing() {
        val bad = floatArrayOf(Float.NaN, 0.01f, 0.01f, Float.NaN, Float.POSITIVE_INFINITY, 0f, 0.01f, 0.02f)
        val o = FlowBlurField.compute(bad, 4, 1, 100f, 100f, null, null, 1f)
        for (k in 0..2) assertEquals("cell $k", 0f to 0f, o.cells[k * 4] to o.cells[k * 4 + 1])
        assertEquals(1f, o.cells[12], 1e-5f)
        assertEquals(2f, o.cells[13], 1e-5f)
        assertTrue(o.longest.isFinite() && o.tiles.all { it.isFinite() })
    }

    @Test fun aCorrectionKnownForOneFrameOnlyIsNotUsed() {
        val v = FloatArray(8) { if (it % 2 == 0) 0.01f else 0f }
        val moved = Affine(1f, 0f, 0f, 1f, 30f, 0f)
        val plain = FlowBlurField.compute(v, 2, 2, 1000f, 500f, null, null, 1f)
        assertArrayEquals(plain.cells, FlowBlurField.compute(v, 2, 2, 1000f, 500f, moved, null, 1f).cells, 0f)
        assertArrayEquals(plain.cells, FlowBlurField.compute(v, 2, 2, 1000f, 500f, null, moved, 1f).cells, 0f)
        assertEquals("both: what the picture moves on the screen", 20f, FlowBlurField.compute(v, 2, 2, 1000f, 500f, Affine.ID, moved.copy(tx = 10f), 1f).longest, 1e-2f)
    }

    // ---------------------------------------------------------------- the shader's frames

    private val times = List(5) { it * 0.04 }
    /** The upper half moves 1/128 of the width a frame, the lower twice that; all of it 1/128 of the height down. */
    private fun halves() = flow(times) { grid(2, 2) { _, j -> (j + 1f) to 1f } }

    @Test fun aFramesVectorsReachTheShaderBottomRowFirst() {
        val p = FlowBlurProgram(halves(), 180f, null, { it / 1e6 }, false)
        assertEquals(1024, p.configure(1024, 512).width)
        p.drawFrame(7, 40_000)
        val d = gl.draws.single()
        assertEquals(1f, d.value("uOn"), 0f)
        assertEquals(listOf(1024f, 512f), d.uniforms["uRes"])
        assertEquals(7, d.sampled("uTexSampler"))
        // 180° at the footage's own rate: half of each frame's motion
        val cells = gl.textures.getValue(d.sampled("uVel"))
        assertEquals(2 to 2, cells.w to cells.h)
        assertEquals("the lower half, 8 px", 1f / 128, cells.at(0, 0, 0), 1e-5f)
        assertEquals("the upper half, 4 px", 1f / 256, cells.at(0, 1, 0), 1e-5f)
        assertEquals("down is −y in the texture", -1f / 256, cells.at(1, 1, 1), 1e-5f)
        assertEquals(0f, cells.at(0, 0, 2), 1e-2f)
        assertEquals("4 px off the main motion: nearer", -4f, cells.at(0, 1, 2), 1e-2f)
        val tiles = gl.textures.getValue(d.sampled("uMax"))
        for (y in 0..1) for (x in 0..1) assertEquals("the longest streak around", 1f / 128, tiles.at(x, y, 0), 1e-5f)
        assertEquals(0f, tiles.at(0, 0, 2), 0f)
    }

    @Test fun theStreakFollowsTheClipsSpeedAlsoAtItsEnds() {
        fun streak(us: Long, clock: (Long) -> Double?): Float {
            FlowBlurProgram(halves(), 180f, null, clock, false).apply { configure(1024, 512); drawFrame(7, us) }
            return gl.draws.last().let { gl.textures.getValue(it.sampled("uVel")).at(0, 1, 0) } * 1024
        }
        assertEquals("twice as fast", 8f, streak(40_000) { it / 5e5 }, 2e-2f)
        assertEquals("backward", 4f, streak(40_000) { 0.16 - it / 1e6 }, 2e-2f)
        assertEquals("the last frame: the speed before it", 8f, streak(40_000) { t -> if (t <= 40_000) t / 5e5 else null }, 2e-2f)
        assertEquals("a frame alone: normal speed", 4f, streak(40_000) { t -> if (t == 40_000L) 0.04 else null }, 2e-2f)
    }

    @Test fun framesWithoutATimeOrMotionAreCopied() {
        val p = FlowBlurProgram(halves(), 180f, null, { t -> if (t < 0) null else t / 1e6 }, false)
        p.configure(0, 0)
        p.drawFrame(7, -1)
        assertEquals("the usual size until one is known", listOf(1920f, 1080f), gl.draws[0].uniforms["uRes"])
        assertEquals(0f, gl.draws[0].value("uOn"), 0f)
        assertTrue("nothing uploaded", gl.textures.isEmpty())
        p.configure(1024, 512)
        p.drawFrame(7, 40_000); p.drawFrame(8, 80_000); p.drawFrame(9, -1)
        assertEquals(listOf(0f, 1f, 1f, 0f), gl.draws.map { it.value("uOn") })
        assertEquals(listOf(7, 7, 8, 9), gl.draws.map { it.sampled("uTexSampler") })
        // a few pixels wide, the same motion is less than a pixel
        p.configure(32, 16); p.drawFrame(7, 40_000)
        assertEquals(0f, gl.draws.last().value("uOn"), 0f)
    }

    @Test fun aShakeTheStabilizationTakesAwayIsNotBlurred() {
        val pan = { flow(times) { grid(2, 2) { _, _ -> 1f to 0f } } }
        val path = WindowTrack(0.0, 0.04, FloatArray(5) { it / 128f }, FloatArray(5), FloatArray(5) { 1f }, FloatArray(5) { 1f })
        for (stab in listOf(null, Stabilization(path, mode = 1, maxZoom = 1.5f))) {
            FlowBlurProgram(pan(), 180f, stab, { it / 1e6 }, false).apply { configure(1024, 512); drawFrame(7, 40_000) }
        }
        assertEquals(listOf(1f, 0f), gl.draws.map { it.value("uOn") })
        assertEquals(0f, gl.draws[1].let { gl.textures.getValue(it.sampled("uVel")).at(0, 0, 0) } * 1024, 0.05f)
    }

    @Test fun aFrameThatCantBeReadOrDrawnSaysWhichOne() {
        val damaged = MotionFlow.Field(raw(File(tmp.root, "x.kflw"), listOf(ByteArray(12) { -1 })))
        val p = FlowBlurProgram(damaged, 180f, null, { it / 1e6 }, false)
        val e = assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 1234) }
        assertEquals(1234L, e.presentationTimeUs)
        assertTrue(e.cause is DataFormatException)
        assertTrue(gl.draws.isEmpty())
        val q = FlowBlurProgram(halves(), 180f, null, { it / 1e6 }, false)
        gl.errors += GLES20.GL_INVALID_OPERATION
        assertEquals(80_000L, assertThrows(VideoFrameProcessingException::class.java) { q.drawFrame(7, 80_000) }.presentationTimeUs)
        q.drawFrame(7, 80_000)
        assertEquals("the next one is drawn", 1, gl.draws.size)
    }

    @Test fun releasedItLeavesNothingBehind() {
        val f = halves()
        val p = FlowBlurProgram(f, 180f, null, { it / 1e6 }, false)
        p.drawFrame(7, 40_000)
        val d = gl.draws.single()
        p.release()
        assertEquals(setOf(d.sampled("uVel"), d.sampled("uMax")), gl.deletedTextures.toSet())
        assertEquals(listOf(d.program.id), gl.deletedPrograms)
        assertThrows("the flow file is closed", IOException::class.java) { f.frame(0) }

        val q = FlowBlurProgram(halves(), 180f, null, { it / 1e6 }, false)
        gl.errors += GLES20.GL_INVALID_VALUE
        assertNotNull(assertThrows(VideoFrameProcessingException::class.java) { q.release() }.cause)
    }
}
