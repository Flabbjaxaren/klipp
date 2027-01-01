package se.gendut.klipp

import android.opengl.GLES20
import androidx.media3.common.GlTextureInfo
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.DefaultGlObjectsProvider
import androidx.media3.effect.GlShaderProgram
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
import se.gendut.klipp.engine.FrameProbe
import java.io.File
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** [K75MediaGlShadow]'s GPU, which also has errors: a call named in [failing] leaves one, and floats are read only if [floats]. */
@Implements(GLES20::class)
class K90MonitorGlShadow {
    companion object {
        var floats = true
        var failing = ""
        private var error = GLES20.GL_NO_ERROR

        fun reset() { floats = true; failing = ""; error = GLES20.GL_NO_ERROR }
        fun byteAt(i: Int) = (i % 251).toByte()
        private fun called(name: String) { if (name == failing) error = GLES20.GL_INVALID_OPERATION }

        @JvmStatic @Implementation fun glGetError(): Int = error.also { error = GLES20.GL_NO_ERROR }
        @JvmStatic @Implementation fun glDrawArrays(mode: Int, first: Int, count: Int) = called("draw")
        @JvmStatic @Implementation fun glDeleteProgram(program: Int) = called("delete")
        @JvmStatic @Implementation fun glReadPixels(x: Int, y: Int, w: Int, h: Int, format: Int, type: Int, out: Buffer?) {
            if (type == GLES20.GL_FLOAT && !floats) { error = GLES20.GL_INVALID_OPERATION; return }
            val b = out as ByteBuffer
            for (i in 0 until w * h * (if (type == GLES20.GL_FLOAT) 16 else 4)) b.put(i, byteAt(i))
        }

        @JvmStatic @Implementation fun glCreateShader(type: Int): Int = 1
        @JvmStatic @Implementation fun glCreateProgram(): Int = 1
        @JvmStatic @Implementation fun glGetShaderiv(shader: Int, what: Int, out: IntArray, at: Int) { out[at] = 1 }
        @JvmStatic @Implementation fun glGetProgramiv(program: Int, what: Int, out: IntArray, at: Int) {
            out[at] = if (what == GLES20.GL_ACTIVE_ATTRIBUTE_MAX_LENGTH || what == GLES20.GL_ACTIVE_UNIFORM_MAX_LENGTH) 32 else 1
        }
        @JvmStatic @Implementation fun glGetActiveAttrib(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray?, to: Int, name: ByteArray, no: Int) {
            "aFramePosition".toByteArray().copyInto(name, no)
        }
        @JvmStatic @Implementation fun glGetActiveUniform(program: Int, index: Int, size: Int, a: IntArray?, ao: Int, b: IntArray?, bo: Int, type: IntArray, to: Int, name: ByteArray, no: Int) {
            type[to] = GLES20.GL_SAMPLER_2D
            "uTexSampler".toByteArray().copyInto(name, no)
        }
    }
}

/** The player's output frame, kept while the probe is armed and written to a file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90FilmGluShadow::class, K90MonitorGlShadow::class])
class K90MonitorProbeTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val dir get() = File(ctx.cacheDir, "k90-probe").apply { mkdirs() }

    @Before fun fresh() { K90MonitorGlShadow.reset(); FrameProbe.arm(); FrameProbe.armed = false }
    @After fun back() { K90MonitorGlShadow.reset(); FrameProbe.arm(); FrameProbe.armed = false }

    private fun program(w: Int, h: Int) = (FrameProbe.Effect().toGlShaderProgram(ctx, false) as BaseGlShaderProgram).also {
        val out = it.configure(w, h)
        assertEquals("the picture goes on in its own size", w to h, out.width to out.height)
    }

    /** The file [tag]: its header's width, height, kind and time, and its rows. */
    private fun read(tag: String): Pair<List<Long>, ByteArray> {
        val b = ByteBuffer.wrap(File(dir, "probe_$tag.raw").readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("KPRB", String(ByteArray(4).also { b.get(it) }))
        val head = listOf(b.getInt().toLong(), b.getInt().toLong(), b.getInt().toLong(), b.getLong())
        return head to ByteArray(b.remaining()).also { b.get(it) }
    }

    /** What the stages on both sides of [p] see: textures handed back and on, and how often a new frame is asked for. */
    private class Sides(p: BaseGlShaderProgram) {
        val back = mutableListOf<Int>(); val on = mutableListOf<Pair<Int, Long>>()
        var asked = 0; var flushed = 0
        init {
            p.setInputListener(object : GlShaderProgram.InputListener {
                override fun onReadyToAcceptInputFrame() { asked++ }
                override fun onInputFrameProcessed(inputTexture: GlTextureInfo) { back += inputTexture.texId }
                override fun onFlush() { flushed++ }
            })
            p.setOutputListener(object : GlShaderProgram.OutputListener {
                override fun onOutputFrameAvailable(outputTexture: GlTextureInfo, presentationTimeUs: Long) { on += outputTexture.texId to presentationTimeUs }
            })
        }
    }

    private fun tex(id: Int) = GlTextureInfo(id, -1, -1, 4, 2)

    /** Not armed: no shader is made and nothing is drawn (either would leave the error here), the texture itself goes on. */
    @Test fun anUnarmedProbePassesTheTextureItselfOn() {
        val p = FrameProbe.Effect().toGlShaderProgram(ctx, false) as BaseGlShaderProgram
        val s = Sides(p)
        val gl = DefaultGlObjectsProvider()
        K90MonitorGlShadow.failing = "draw"
        p.queueInputFrame(gl, tex(7), 1000)
        assertEquals(listOf(7 to 1000L), s.on)
        assertEquals("held until the next stage is done with it", emptyList<Int>(), s.back)
        assertEquals(1, s.asked)
        // (armed and read out while the frame is under way: it still goes back)
        FrameProbe.arm()
        p.releaseOutputFrame(tex(7))
        assertEquals(listOf(7), s.back)
        assertEquals(2, s.asked)
        assertNull(FrameProbe.save(dir, "under-way"))
        p.queueInputFrame(gl, tex(8), 2000)
        assertEquals(listOf(7 to 1000L, 8 to 2000L), s.on)
        K90MonitorGlShadow.failing = "delete"
        p.release() // (no shader was made: none to delete)
        assertEquals(0, FrameProbe.frames)
    }

    @Test fun aFlushAndAReleaseLoseNoTextureOfAnUnarmedProbe() {
        val p = FrameProbe.Effect().toGlShaderProgram(ctx, false) as BaseGlShaderProgram
        val s = Sides(p)
        val gl = DefaultGlObjectsProvider()
        p.queueInputFrame(gl, tex(7), 1000)
        p.flush()
        assertEquals(1, s.flushed)
        assertEquals("one new frame is asked for", 2, s.asked)
        p.releaseOutputFrame(tex(7))
        assertEquals("a frame from before the flush is nobody's", emptyList<Int>(), s.back)
        assertEquals(2, s.asked)
        // an old clip's effects are released while the last stage still holds its frame
        p.queueInputFrame(gl, tex(8), 2000)
        p.release()
        p.releaseOutputFrame(tex(8))
        assertEquals(listOf(8), s.back)
        // a frame that comes after the release goes straight back
        p.queueInputFrame(gl, tex(9), 3000)
        assertEquals(listOf(8, 9), s.back)
        assertEquals(listOf(7 to 1000L, 8 to 2000L), s.on)
    }

    @Test fun onlyAnArmedProbeKeepsAFrame() {
        val p = program(4, 2)
        p.drawFrame(7, 1000)
        assertEquals(0, FrameProbe.frames)
        assertNull(FrameProbe.save(dir, "none"))
        assertFalse(File(dir, "probe_none.raw").exists())
        FrameProbe.arm()
        p.drawFrame(7, 2000)
        p.drawFrame(7, 42_000)
        assertEquals(2, FrameProbe.frames)
        assertEquals("the last one", 42_000L, FrameProbe.save(dir, "last")!!.ptsUs)
        // saving ends the reading; what was read can be saved again
        assertFalse(FrameProbe.armed)
        p.drawFrame(7, 82_000)
        assertEquals(2, FrameProbe.frames)
        assertEquals(42_000L, FrameProbe.save(dir, "again")!!.ptsUs)
        FrameProbe.arm()
        assertNull("armed anew, the old frame is forgotten", FrameProbe.save(dir, "new"))
    }

    /** Larger than what is written at a time, and not a multiple of it. */
    @Test fun aFloatFrameIsWrittenWhole() {
        FrameProbe.arm()
        program(130, 70).drawFrame(7, 5_000_000_000L)
        val f = FrameProbe.save(dir, "float")!!
        assertTrue(f.float)
        val (head, rows) = read("float")
        assertEquals(listOf(130L, 70L, 1L, 5_000_000_000L), head)
        assertArrayEquals(ByteArray(130 * 70 * 16) { K90MonitorGlShadow.byteAt(it) }, rows)
        // (the frame itself isn't used up by writing it)
        assertSame(f, FrameProbe.save(dir, "twice"))
        assertArrayEquals(rows, read("twice").second)
    }

    @Test fun anEightBitTargetIsReadAsBytes() {
        K90MonitorGlShadow.floats = false
        FrameProbe.arm()
        program(4, 2).drawFrame(7, 40_000)
        assertEquals(1, FrameProbe.frames)
        assertFalse(FrameProbe.save(dir, "bytes")!!.float)
        val (head, rows) = read("bytes")
        assertEquals(listOf(4L, 2L, 0L, 40_000L), head)
        assertArrayEquals(ByteArray(32) { K90MonitorGlShadow.byteAt(it) }, rows)
    }

    @Test fun aFailedDrawIsToldWithItsTimeAndKeepsNoFrame() {
        val p = program(4, 2)
        FrameProbe.arm()
        K90MonitorGlShadow.failing = "draw"
        val e = assertThrows(VideoFrameProcessingException::class.java) { p.drawFrame(7, 40_000) }
        assertEquals(40_000L, e.presentationTimeUs)
        assertEquals(0, FrameProbe.frames)
        assertNull(FrameProbe.save(dir, "failed"))
    }

    @Test fun aProgramThatCannotBeDeletedIsTold() {
        program(4, 2).release()
        val p = program(4, 2)
        K90MonitorGlShadow.failing = "delete"
        assertThrows(VideoFrameProcessingException::class.java) { p.release() }
    }
}
