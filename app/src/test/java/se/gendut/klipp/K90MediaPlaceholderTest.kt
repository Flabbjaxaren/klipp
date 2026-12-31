package se.gendut.klipp

import android.media.Image
import android.media.K75MediaImage
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCrypto
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowMediaCodecList
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.Placeholder
import java.io.File
import java.nio.ByteBuffer

/** The phone's encoders as a placeholder uses them: what they were given stays readable. */
object K90MediaEncoders {
    val made = ArrayList<K90MediaEncoderShadow>()
    /** The kind ("video/", "audio/") that refuses its format, or that never states its output's. */
    var refuses: String? = null
    var formatless: String? = null
    fun reset() { made.clear(); refuses = null; formatless = null }
}

@Implements(MediaCodec::class)
class K90MediaEncoderShadow {
    private class Out(val size: Int, val ptsUs: Long, val flags: Int)
    private var type = ""
    lateinit var format: MediaFormat
        private set
    var picture: K75MediaImage? = null
        private set
    var sent = 0
        private set
    var released = false
        private set
    /** Asked for input, it is busy twice first. */
    private var busy = 2
    private var says = ArrayDeque<Int>()
    private val outs = ArrayDeque<Out>()
    private val input = ByteBuffer.allocateDirect(8192)

    private fun make(name: String) { type = name; K90MediaEncoders.made += this }
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean) = make(name)
    @Implementation fun __constructor__(name: String, isType: Boolean, encoder: Boolean, pid: Int, uid: Int) = make(name)
    @Implementation fun getName(): String = type
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
        if (K90MediaEncoders.refuses?.let { type.startsWith(it) } == true) throw IllegalArgumentException("not this format")
        this.format = format!!
    }
    @Implementation fun start() {
        says += MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED
        if (K90MediaEncoders.formatless?.let { type.startsWith(it) } != true) says += MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
        outs += Out(5, 0, MediaCodec.BUFFER_FLAG_CODEC_CONFIG)
    }
    @Implementation fun stop() {}
    @Implementation fun release() { released = true }
    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int = if (busy-- > 0) MediaCodec.INFO_TRY_AGAIN_LATER else 0
    @Implementation fun getInputBuffer(index: Int): ByteBuffer? = input
    @Implementation fun getInputImage(index: Int): Image? {
        val f = format.getInteger(MediaFormat.KEY_COLOR_FORMAT)
        return K75MediaImage(f, format.getInteger(MediaFormat.KEY_WIDTH), format.getInteger(MediaFormat.KEY_HEIGHT), if (f == K75MediaPlatform.P010) 2 else 1).also { picture = it }
    }
    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) {
        val end = flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        sent += size
        outs += Out(if (end) 0 else 100, presentationTimeUs, if (end) flags else MediaCodec.BUFFER_FLAG_KEY_FRAME)
    }
    private var now = 0
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        says.removeFirstOrNull()?.let { return it }
        val o = outs.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
        info.set(0, o.size, o.ptsUs, o.flags); now = o.size
        return 0
    }
    @Implementation fun getOutputBuffer(index: Int): ByteBuffer? = ByteBuffer.allocate(now)
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) {}
    @Implementation fun getOutputFormat(): MediaFormat = format
}

/** [K75MediaRawTake] with a preview: its left half red, its right half blue. */
@Implements(value = Mcraw::class, isInAndroidSdk = false)
class K90MediaMcrawShadow {
    @Implementation fun getAvailable(): Boolean = true

    companion object {
        var decodes = true
        /** How many times the file can be opened before it is gone. */
        var opens = Int.MAX_VALUE
        private val take = K75MediaRawTake
        @JvmStatic @Implementation fun nativeOpen(fd: Int): Long = if (opens-- <= 0) 0L else { take.open.incrementAndGet(); 1L }
        @JvmStatic @Implementation fun nativeClose(h: Long) { take.open.decrementAndGet() }
        @JvmStatic @Implementation fun nativeInfo(h: Long): String = take.json()
        @JvmStatic @Implementation fun nativeDecode(h: Long, index: Int): Long = if (decodes) 0L else -1L
        @JvmStatic @Implementation fun nativeEmptyBottomRows(h: Long, limit: Int): Int = take.emptyRows
        @JvmStatic @Implementation fun nativePreview(h: Long, out: IntArray, w: Int, h2: Int): Boolean {
            for (i in out.indices) out[i] = if (i % w < w / 2) 0xFFFF0000.toInt() else 0xFF0000FF.toInt()
            return true
        }
    }
}

/** The stand-in for a RAW take under development: its size, length, frame times, picture and silence, and every way it can't be made. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// Give this native singleton its own Robolectric sandbox. Its shadow lives as long as the class loader.
@Config(sdk = [35], instrumentedPackages = ["se.gendut.klipp.engine.Mcraw"], shadows = [K90MediaMcrawShadow::class, K90MediaEncoderShadow::class, K75MediaMuxerShadow::class])
class K90MediaPlaceholderTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaRawTake
    private lateinit var src: Uri

    @Before fun setUp() {
        K75MediaPlatform.reset(); K90MediaEncoders.reset(); take.reset()
        K90MediaMcrawShadow.decodes = true; K90MediaMcrawShadow.opens = Int.MAX_VALUE
        K75MediaPlatform.addHevc("k90.hevc")
        src = Uri.fromFile(File(ctx.cacheDir, "take.mcraw").apply { writeText("raw") })
        McrawStore.dir(ctx).listFiles()!!.forEach { it.delete() }
    }

    @After fun tearDown() { K75MediaPlatform.reset(); K90MediaEncoders.reset(); take.reset() }

    private fun make(name: String = "take.mcraw", draft: Boolean = false) = Placeholder.make(ctx, src, name, draft)
    private fun movie(u: Uri?) = K75MediaMovie.of(File(u!!.path!!))
    private fun encoder(kind: String) = K90MediaEncoders.made.last { it.getName().startsWith(kind) }
    private fun channels(n: Int) { take.info = null; take.info = JSONObject(take.json()).put("audioChannels", n).toString() }

    /** The 8 (upper) bits of a sample of the picture the encoder got. */
    private fun sample(plane: Int, x: Int, y: Int): Int {
        val img = encoder("video/").picture!!
        val p = img.planes[plane]
        return p.buffer.get(y * p.rowStride + x * p.pixelStride + if (img.format == K75MediaPlatform.P010) 1 else 0).toInt() and 255
    }

    private fun yuv(x: Int, y: Int) = listOf(sample(0, x, y), sample(1, x / 2, y / 2), sample(2, x / 2, y / 2))

    private fun nothingOpen() {
        assertEquals("open RAW handles", 0, take.open.get())
        assertTrue("encoders left", K90MediaEncoders.made.all { it.released })
        assertTrue("muxers left", K75MediaPlatform.muxers.all { it.released })
    }

    @Test fun aTakeStandsInWithItsSizeFrameTimesPictureSilenceAndTurn() {
        take.firstFrame.put("orientation", 0)
        take.rate = 48_000
        val u = make("My take (1).mcraw")
        assertTrue(Placeholder.isPlaceholder(u))
        assertFalse(Placeholder.isDraft(u))
        assertEquals("My_take__1_", Placeholder.clipName(u!!))
        val m = movie(u)
        assertEquals(90, m.rotation)
        assertEquals(64 to 48, m.tracks[m.track("video")].let { it.width to it.height })
        assertEquals("a picture on every frame time of the take", List(5) { it * 40_000L }, m.times("video"))
        assertTrue(m.samples.filter { it.track == m.track("video") }.all { it.size == 100 && it.flags == MediaCodec.BUFFER_FLAG_KEY_FRAME })
        // 0.2 s of 48 kHz stereo in AAC frames of 1024 samples; the encoder's settings aren't a sample
        assertEquals(List(10) { it * 1024L * 1_000_000 / 48_000 }, m.times("audio"))
        assertEquals(9600.0, encoder("audio/").sent / 4.0, 1.0)
        val f = encoder("video/").format
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, f.getInteger(MediaFormat.KEY_PROFILE))
        assertEquals(MediaFormat.COLOR_TRANSFER_SDR_VIDEO, f.getInteger(MediaFormat.KEY_COLOR_TRANSFER))
        assertEquals("red in limited range", listOf(82, 90, 240), yuv(0, 0))
        assertEquals(listOf(82, 90, 240), yuv(31, 47))
        assertEquals("blue", listOf(41, 240, 110), yuv(32, 0))
        assertEquals(listOf(41, 240, 110), yuv(63, 47))
        nothingOpen()
    }

    @Test @Config(sdk = [30]) fun anOlderPhoneGetsAnEightBitPictureAndAQuickOneIsHalfSize() {
        val u = make(draft = true)
        assertTrue(Placeholder.isDraft(u))
        val m = movie(u)
        assertEquals("not turned", 0, m.rotation)
        assertEquals("no sound in the take", -1, m.track("audio"))
        assertEquals(32 to 24, m.tracks.single().let { it.width to it.height })
        assertEquals("the draft has the take's length too", List(5) { it * 40_000L }, m.times("video"))
        val f = encoder("video/").format
        assertEquals(K75MediaPlatform.YUV8, f.getInteger(MediaFormat.KEY_COLOR_FORMAT))
        assertFalse(f.containsKey(MediaFormat.KEY_PROFILE))
        assertEquals(listOf(82, 90, 240), yuv(15, 23))
        assertEquals(listOf(41, 240, 110), yuv(16, 23))
        nothingOpen()
    }

    @Test fun aTakeWithoutAPreviewIsDarkGrayAndItsSoundHasAtMostTwoChannels() {
        K90MediaMcrawShadow.decodes = false
        take.rate = 48_000
        channels(6)
        assertNotNull(make())
        assertEquals(listOf(37, 128, 128), yuv(10, 10))
        assertEquals(2, encoder("audio/").format.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        channels(1)
        assertNotNull(make())
        assertEquals(9600.0, encoder("audio/").sent / 2.0, 1.0)
        channels(0)
        assertEquals("a rate without channels is no sound", -1, movie(make()).track("audio"))
        nothingOpen()
    }

    @Test fun aTakeThatCannotStandInMakesNoFile() {
        assertNull("not a RAW video", Placeholder.make(ctx, Uri.fromFile(File(ctx.cacheDir, "film.mp4")), "film.mp4", false))
        K90MediaMcrawShadow.opens = 0
        assertNull("can't be opened", make())
        K90MediaMcrawShadow.opens = 1
        assertNull("gone after its preview was read", make())
        K90MediaMcrawShadow.opens = Int.MAX_VALUE
        take.times = listOf(take.T0)
        assertNull("one frame has no length", make())
        take.reset()
        take.firstFrame.remove("height")
        assertNull("no height", make())
        take.firstFrame.remove("width")
        assertNull("no size", make())
        take.reset()
        ShadowMediaCodecList.reset()
        assertNull("no 10-bit encoder", make())
        assertTrue(K90MediaEncoders.made.isEmpty() && K75MediaPlatform.muxers.isEmpty())
        assertEquals(emptyList<String>(), McrawStore.dir(ctx).list()!!.toList())
        nothingOpen()
    }

    @Test fun anEncoderThatFailsIsLetGoAndNoFileIsBegun() {
        take.rate = 48_000
        for (kind in listOf("video/", "audio/")) {
            K90MediaEncoders.refuses = kind
            assertNull("$kind refused", make())
            K90MediaEncoders.refuses = null
            K90MediaEncoders.formatless = kind
            assertNull("$kind without a format", make())
            K90MediaEncoders.formatless = null
        }
        assertTrue(K75MediaPlatform.muxers.isEmpty())
        nothingOpen()
        assertNotNull("the next one is made", make())
    }

    @Test fun onlyAFileWithItsMarkAtTheEndIsAPlaceholder() {
        assertFalse(Placeholder.isPlaceholder(null) || Placeholder.isDraft(null))
        assertFalse("another app's file", Placeholder.isPlaceholder(Uri.parse("content://x/take_placeholder_f1.mp4")))
        val noPath = Uri.parse("file:take_placeholder_f1.mp4")
        assertFalse(Placeholder.isPlaceholder(noPath))
        assertNull(Placeholder.clipName(noPath))
        assertNull("no name before the mark", Placeholder.clipName(Uri.parse("file:///m/_placeholder_f1.mp4")))
    }
}
