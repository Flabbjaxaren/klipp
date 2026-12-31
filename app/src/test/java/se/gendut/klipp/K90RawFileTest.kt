package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.Rraw
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** What the native .rraw reader finds in the file of these tests: 4 × 2 samples a frame. */
object K90RawFile {
    const val T0 = 5_000_000_000L
    @Volatile var openError: Throwable? = null
    @Volatile var blocksError: Throwable? = null
    @Volatile var opens = true
    @Volatile var header = "{}"
    @Volatile var frames: LongArray? = null
    @Volatile var metas: DoubleArray? = null
    @Volatile var maps: List<Pair<Long, FloatArray?>>? = null
    @Volatile var decode: () -> String? = { null }
    @Volatile var sound: () -> ShortArray? = { null }
    @Volatile var blocks: LongArray? = null
    @Volatile var opened = 0
    @Volatile var closed = 0

    /** Black is 64 and white 1088: a quarter of full in the first site, and in the second site of the second block. */
    val samples = shortArrayOf(320, 64, 64, 320, 64, 64, 64, 64)
    fun write(out: ByteBuffer) { out.duplicate().order(ByteOrder.nativeOrder()).asShortBuffer().let { it.put(samples, 0, minOf(8, it.remaining())) } }

    fun times(vararg ms: Long, w: Long = 4) = ms.flatMap { listOf(T0 + it * 1_000_000, w, 2L) }.toLongArray()
    fun meta(ms: Long, black: List<Double> = List(4) { 64.0 }, neutral: List<Double> = List(3) { 1.0 }) =
        (listOf(T0 + ms * 1e6) + black + 1088.0 + neutral + 400.0).toDoubleArray()

    fun reset() {
        openError = null; blocksError = null
        opens = true; header = "{}"; frames = times(0, 40, 80, 120, 160); metas = null; maps = null
        decode = { null }; sound = { null }; blocks = null; opened = 0; closed = 0
    }
}

@Implements(value = Rraw::class, isInAndroidSdk = false)
class K90RawFileShadow {
    @Implementation fun getAvailable(): Boolean = true
    companion object {
        private val f = K90RawFile
        @JvmStatic @Implementation fun nativeOpen(fd: Int): Long {
            f.openError?.let { throw it }
            return if (f.opens) (++f.opened).toLong() else 0L
        }
        @JvmStatic @Implementation fun nativeClose(h: Long) { f.closed++ }
        @JvmStatic @Implementation fun nativeHeader(h: Long): String = f.header
        @JvmStatic @Implementation fun nativeFrames(h: Long): LongArray? = f.frames
        @JvmStatic @Implementation fun nativeMetas(h: Long): DoubleArray? = f.metas
        @JvmStatic @Implementation fun nativeDecodeTo(h: Long, index: Int, out: ByteBuffer): String? { f.write(out); return f.decode() }
        @JvmStatic @Implementation fun nativeAudio(h: Long, t0: LongArray): ShortArray? = f.sound().also { t0[0] = f.T0 }
        @JvmStatic @Implementation fun nativeAudioBlocks(h: Long): LongArray? {
            f.blocksError?.let { throw it }
            return f.blocks
        }
        @JvmStatic @Implementation fun nativeShadingTimes(h: Long): LongArray? = f.maps?.map { it.first }?.toLongArray()
        @JvmStatic @Implementation fun nativeShadingMap(h: Long, index: Int): FloatArray? = f.maps!![index].second
    }
}

internal fun JSONArray.k90(): List<Double> = List(length()) { getDouble(it) }

/** A .rraw as the develop reads it: its header, each frame's own levels and lens shading, its sound and its card. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90RawFileShadow::class])
class K90RawFileTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val file = K90RawFile
    private val src get() = Uri.fromFile(File(ctx.cacheDir, "take.rraw").apply { writeText("raw") })
    private val buf = ByteBuffer.allocateDirect(16)

    @Before fun setUp() = file.reset()

    private fun <T> open(block: (Long) -> T): T = Rraw.openSource(ctx, src)!!.use { block(it.h) }
    private fun info() = open { JSONObject(Rraw.info(it)) }
    private fun frame(h: Long, i: Int) = JSONObject(Rraw.decodeTo(h, i, buf)!!)

    @Test fun theHeaderGivesTheTakesLevelsColoursTurnAndSound() {
        file.header = """{"fps":24,"device":"Phone","videoMode":"open gate","rotationDegrees":270,"asShotNeutral":[0.5,1,0.6],
            "audio":{"rate":48000,"channels":2},"camera":{"cfa":2,"whiteLevel":4095,"blackLevelPattern":[256,257,258,259],
            "colorMatrix1":[1,2,3,4,5,6,7,8,9],"calibration1":[9,8,7,6,5,4,3,2,1],"forwardMatrix1":[1,2,3]}}"""
        // (a record 25 ms from the frame is another frame's: the header's white balance counts)
        file.metas = file.meta(25, neutral = listOf(0.1, 0.2, 0.3))
        val i = info()
        val c = i.getJSONObject("container")
        assertEquals(listOf(256.0, 257.0, 258.0, 259.0), c.getJSONArray("blackLevel").k90())
        assertEquals(4095.0, c.getDouble("whiteLevel"), 0.0)
        assertEquals("gbrg" to 270, c.getString("sensorArrangment") to c.getInt("sensorOrientation"))
        assertEquals(9.0, c.getJSONArray("calibrationMatrix1").getDouble(0), 0.0)
        assertEquals(9, c.getJSONArray("colorMatrix1").length())
        assertFalse("a matrix cut short is left out", c.has("forwardMatrix1"))
        assertEquals(listOf(0.5, 1.0, 0.6), i.getJSONObject("firstFrame").getJSONArray("asShotNeutral").k90())
        assertEquals(48000 to 2, i.getInt("audioRate") to i.getInt("audioChannels"))
        assertEquals(List(5) { (file.T0 + it * 40_000_000L).toDouble() }, i.getJSONArray("frames").k90())
        assertEquals("closed after use", 1, file.closed)
    }

    @Test fun aBareHeaderHasDefaultsAndTheNearestRecordsWhiteBalance() {
        val bare = info()
        val c = bare.getJSONObject("container")
        assertEquals(List(4) { 0.0 }, c.getJSONArray("blackLevel").k90())
        assertEquals(1023.0, c.getDouble("whiteLevel"), 0.0)
        assertEquals("rggb", c.getString("sensorArrangment"))
        assertEquals(List(3) { 1.0 }, bare.getJSONObject("firstFrame").getJSONArray("asShotNeutral").k90())
        assertEquals(0 to 30, bare.getInt("audioRate") to bare.getJSONObject("rraw").getInt("fps"))
        // three records, the last cut off: the one 2 ms before the frame is nearest
        file.metas = file.meta(9, neutral = listOf(0.9, 1.0, 0.9)) + file.meta(-2, neutral = listOf(0.4, 1.0, 0.7)) + file.meta(0).copyOf(6)
        assertEquals(listOf(0.4, 1.0, 0.7), info().getJSONObject("firstFrame").getJSONArray("asShotNeutral").k90())
    }

    @Test fun aFileThatCantBeOpenedIsNoSourceAndNothingStaysOpen() {
        file.opens = false
        assertNull(Rraw.openSource(ctx, src)); assertNull(Rraw.thumb(ctx, src))
        assertEquals(0, file.closed)
        file.opens = true
        for (damage in listOf({ file.frames = null }, { file.frames = LongArray(0) }, { file.header = "no header" })) {
            file.reset(); damage()
            assertNull(Rraw.openSource(ctx, src)); assertNull(Rraw.thumb(ctx, src))
            assertEquals(2 to 2, file.opened to file.closed)
        }
        val gone = Uri.fromFile(File(ctx.cacheDir, "gone.rraw"))
        assertNull(Rraw.openSource(ctx, gone)); assertNull(Rraw.thumb(ctx, gone))
        assertNull(Rraw.decodeTo(99, 0, buf))
        assertThrows(IllegalStateException::class.java) { Rraw.info(99) }
    }

    @Test fun aFramesBlackLevelsFollowTheSensorsColourOrder() {
        file.metas = file.meta(0, black = listOf(1.0, 2.0, 3.0, 4.0)) // R, Gr, Gb, B
        val orders = listOf(listOf(1, 2, 3, 4), listOf(2, 1, 4, 3), listOf(3, 4, 1, 2), listOf(4, 3, 2, 1))
        orders.forEachIndexed { cfa, order ->
            file.header = """{"camera":{"cfa":$cfa}}"""
            val m = open { frame(it, 0) }
            assertEquals("cfa $cfa", order.map { it.toDouble() }, m.getJSONArray("dynamicBlackLevel").k90())
            assertEquals(1088.0 to 400, m.getDouble("dynamicWhiteLevel") to m.getInt("iso"))
        }
    }

    @Test fun aFrameWithoutAUsableWhiteBalanceTakesTheFirstFrames() {
        val first = listOf(0.5, 1.0, 0.75)
        file.metas = file.meta(0, neutral = first) + file.meta(40, neutral = listOf(0.0, 1.0, 1.0)) + file.meta(80, neutral = listOf(1.0, 0.0, 1.0)) +
            file.meta(120, neutral = listOf(1.0, 1.0, 0.0))
        open { h ->
            for (i in 0..4) assertEquals("frame $i", first, frame(h, i).getJSONArray("asShotNeutral").k90())
            assertFalse("no record near the last frame: the header's levels", frame(h, 4).has("dynamicBlackLevel"))
        }
    }

    @Test fun aFrameThatCantBeDecodedIsNoFrame() = open { h ->
        for (fault in listOf<() -> String?>({ "bad tile" }, { error("reader") }, { throw RuntimeException() })) {
            file.decode = fault
            assertNull(Rraw.decodeTo(h, 0, buf))
        }
        file.decode = { null }
        assertEquals(List(3) { 1.0 }, frame(h, 0).getJSONArray("asShotNeutral").k90())
    }

    @Test fun eachFrameHasTheLensShadingWrittenLastBeforeIt() {
        fun map(gain: Float) = floatArrayOf(2f, 1f) + FloatArray(8) { gain }
        fun gain(m: JSONObject) = m.getJSONArray("lensShadingMap").getJSONArray(0).getDouble(1)
        file.header = """{"area":{"x":104},"camera":{"shadingMapArea":{"x":8,"y":6,"width":4080,"height":3060}}}"""
        file.metas = file.meta(82)
        file.maps = listOf(file.T0 + 10_000_000 to map(2f), file.T0 + 50_000_000 to null, file.T0 + 81_000_000 to map(3f))
        open { h ->
            assertEquals("before the first map: that one", 2.0, gain(frame(h, 0)), 0.0)
            assertEquals("an unreadable map is passed by", 2.0, gain(frame(h, 1)), 0.0)
            // (the map came after frame 2's own time, but before its record)
            val m = frame(h, 2)
            assertEquals(3.0, gain(m), 0.0)
            assertEquals(2 to 1, m.getInt("lensShadingMapWidth") to m.getInt("lensShadingMapHeight"))
            assertEquals(listOf(96.0, -6.0), m.getJSONArray("lensShadingMapOrigin").k90())
            assertEquals(listOf(4080.0, 3060.0), m.getJSONArray("lensShadingMapSpan").k90())
        }
        file.header = "{}"
        open { assertFalse("no area: the map covers the frame", frame(it, 0).let { m -> m.has("lensShadingMapOrigin") || m.has("lensShadingMapSpan") }) }
        // maps that can't be read cost the shading, not the take
        file.maps = listOf(file.T0 to floatArrayOf(9f, 9f, 1f))
        open { assertFalse(frame(it, 0).has("lensShadingMap")) }
        assertNull("an area without a height", Rraw.span(JSONObject(), JSONObject("""{"shadingMapArea":{"width":10,"height":0}}""")))
    }

    private fun gapSound(): ShortArray {
        file.header = """{"audio":{"rate":48000,"channels":2}}"""
        file.blocks = longArrayOf(file.T0, 960, file.T0 + 30_000_000, 960)
        return ShortArray(1920) { if (it < 960) 1 else 2 }.also { pcm -> file.sound = { pcm } }
    }

    @Test fun unreadableBlockTimesKeepTheSoundAsItCame() {
        val pcm = gapSound()
        file.blocksError = IllegalStateException("blocks")
        open { h ->
            val (out, start) = Rraw.audio(h)!!
            assertArrayEquals(pcm, out)
            assertEquals(file.T0, start)
        }
    }


    @Test fun closedHandleIsNotSentToTheNativeAudioReader() {
        val h = open { it }
        var called = false
        file.sound = { called = true; shortArrayOf(42) }
        assertNull(Rraw.audio(h))
        assertFalse(called)
    }

    @Test fun aReaderThrowingOnOpenIsNotASource() {
        file.openError = IllegalStateException("open")
        assertNull(Rraw.openSource(ctx, src))
        assertEquals(0, file.opened)
    }

    @Test fun droppedSoundBlocksLeaveSilence() {
        file.header = """{"audio":{"rate":48000,"channels":2}}"""
        val pcm = ShortArray(1920) { if (it < 960) 1 else 2 }
        file.sound = { pcm }
        open { h ->
            assertArrayEquals("no block times: as they come", pcm, Rraw.audio(h)!!.first)
            file.blocks = longArrayOf(file.T0, 960, file.T0 + 30_000_000, 960)
            val (out, start) = Rraw.audio(h)!!
            assertEquals(file.T0, start)
            assertEquals(listOf(1, 0, 2), listOf(5, 20, 35).map { out[it * 48 * 2].toInt() })
            assertEquals(1920 * 2, out.size)
            for (none in listOf<() -> ShortArray?>({ null }, { ShortArray(0) }, { error("unreadable") })) { file.sound = none; assertNull(Rraw.audio(h)) }
        }
    }

    @Test fun theCardShowsTheMiddleFrameWithItsOwnLevels() {
        file.header = """{"rotationDegrees":90}"""
        file.metas = file.meta(80)
        val t = Rraw.thumb(ctx, src)!!
        assertEquals(listOf(4, 2, 90), listOf(t.width, t.height, t.rotation))
        assertEquals(25.0, t.fps, 1e-6); assertEquals(0.2, t.seconds, 1e-9)
        val b = t.bitmap!!
        assertEquals(320 to 160, b.width to b.height)
        assertEquals("a quarter of full red", 0xFFFF0000.toInt(), b.getPixel(0, 0))
        assertEquals("one of the two greens", 0xFF00BA00.toInt(), b.getPixel(319, 159))
        file.header = """{"fps":48,"camera":{"cfa":3,"blackLevelPattern":[64,64,64,64],"whiteLevel":1088}}"""
        file.metas = null; file.frames = file.times(0)
        val one = Rraw.thumb(ctx, src)!!
        assertEquals("a single frame: the header's rate, no length", 48.0 to 0.0, one.fps to one.seconds)
        assertEquals("the header's levels", 0xFF0000FF.toInt(), one.bitmap!!.getPixel(0, 0))
        file.frames = file.times(0, 0) // (a clock that stands still)
        assertEquals(48.0, Rraw.thumb(ctx, src)!!.fps, 0.0)
        file.decode = { "bad tile" }
        assertNull("the card without its picture", Rraw.thumb(ctx, src)!!.bitmap)
        file.decode = { null }; file.frames = file.times(0, 40, w = 0)
        assertNull("a frame without a width", Rraw.thumb(ctx, src))
        assertEquals(file.opened, file.closed)
    }
}

/** Without its native library (another processor) a .rraw is no source – said by null, never a crash. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90RawNoLibraryTest {
    @Test fun withoutTheLibraryAFileIsNoSource() {
        val ctx = RuntimeEnvironment.getApplication()
        val u = Uri.fromFile(File(ctx.cacheDir, "take.rraw").apply { writeText("raw") })
        assertFalse(Rraw.available)
        assertNull(Rraw.openSource(ctx, u)); assertNull(Rraw.thumb(ctx, u))
    }
}
