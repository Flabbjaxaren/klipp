package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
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
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.DevelopSound
import se.gendut.klipp.engine.Mcraw
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.McrawConvert.SoundLoss
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.RawJobs
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/** The RAW take MotionCam's decoder reads in these tests. */
object K75MediaRawTake {
    const val W = 64
    const val H = 48
    const val T0 = 5_000_000_000L
    @Volatile var opens = true
    /** Every sample's value. */
    @Volatile var value = 94
    @Volatile var times = listOf<Long>()
    @Volatile var container = JSONObject()
    @Volatile var firstFrame = JSONObject()
    @Volatile var frameAt: ((Int) -> String)? = null
    @Volatile var frame = JSONObject()
    @Volatile var info: String? = null
    @Volatile var unreadable = setOf<Int>()
    @Volatile var emptyRows = 0
    @Volatile var sound = ShortArray(0)
    @Volatile var soundStart = T0
    @Volatile var rate = 0
    val open = AtomicInteger()
    val opened = AtomicInteger()
    /** The handles closed, in order (the develop's own is 1, the first opened). */
    val closed = CopyOnWriteArrayList<Long>()
    /** Run by the thread that reads the sound, as it reads. */
    @Volatile var onSoundRead: () -> Unit = {}
    /** Told of each handle closed. */
    @Volatile var onClosed: (Long) -> Unit = {}

    fun reset() {
        closed.clear(); onSoundRead = {}; onClosed = {}
        opens = true; value = 94
        times = List(5) { T0 + it * 40_000_000L }
        container = JSONObject().put("blackLevel", JSONArray(listOf(64, 64, 64, 64))).put("whiteLevel", 1023).put("sensorArrangment", "rggb").put("sensorOrientation", 90)
        firstFrame = JSONObject().put("width", W).put("height", H).put("orientation", 2)
        frameAt = null
        frame = JSONObject()
        info = null; unreadable = emptySet(); emptyRows = 0; sound = ShortArray(0); soundStart = T0; rate = 0
        open.set(0); opened.set(0)
    }

    fun json(): String = info ?: JSONObject().put("container", container).put("frames", JSONArray(times)).put("firstFrame", firstFrame)
        .put("audioRate", rate).put("audioChannels", if (rate > 0) 2 else 0).toString()
}

@Implements(value = Mcraw::class, isInAndroidSdk = false)
class K75MediaMcrawShadow {
    @Implementation fun getAvailable(): Boolean = true

    companion object {
        private val take = K75MediaRawTake
        @JvmStatic @Implementation fun nativeOpen(fd: Int): Long = if (!take.opens) 0L else { take.open.incrementAndGet(); take.opened.incrementAndGet().toLong() }
        @JvmStatic @Implementation fun nativeClose(h: Long) { take.closed += h; take.open.decrementAndGet(); take.onClosed(h) }
        @JvmStatic @Implementation fun nativeInfo(h: Long): String = take.json()
        @JvmStatic @Implementation fun nativeDecodeTo(h: Long, index: Int, out: ByteBuffer): String? {
            if (index in take.unreadable) return null
            val s = out.duplicate().apply { clear() }.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            while (s.hasRemaining()) s.put(take.value.toShort())
            return take.frameAt?.invoke(index) ?: take.frame.toString()
        }
        @JvmStatic @Implementation fun nativeEmptyBottomRows(h: Long, limit: Int): Int = take.emptyRows
        @JvmStatic @Implementation fun nativeLoadAudio(h: Long): Long { take.onSoundRead(); return take.sound.size.toLong() }
        @JvmStatic @Implementation fun nativeAudioStart(h: Long): Long = take.soundStart
        @JvmStatic @Implementation fun nativeAudioCopy(h: Long, out: ShortArray) { take.sound.copyInto(out) }
        @JvmStatic @Implementation fun nativeAudioBlocks(h: Long): LongArray? = null
    }
}

/**
 * A RAW develop from its file to the finished clip: what is drawn and written, and how it ends when the file, the
 * encoder, the sound or the storage doesn't hold. Nothing may stay open or lie half-made after any of them.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaMcrawShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class, K75MediaEglShadow::class,
    K75MediaEglExtShadow::class, K75MediaGlShadow::class])
class K75MediaMcrawConvertTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaRawTake
    private val hevc = "k75.hevc"
    private val aac = "audio/mp4a-latm"
    private lateinit var dir: File
    private lateinit var src: Uri
    private lateinit var out: File
    private val progress = CopyOnWriteArrayList<Float>()

    @Before fun setUp() {
        K75MediaPlatform.reset(); take.reset(); RawJobs.resetForTest()
        dir = File(ctx.cacheDir, "k75-mcraw").apply { deleteRecursively(); mkdirs() }
        src = Uri.fromFile(File(ctx.cacheDir, "take.mcraw").apply { writeText("raw") })
        out = File(dir, "take.mp4")
    }

    @After fun tearDown() { RawJobs.resetForTest(); K75MediaPlatform.reset(); dir.deleteRecursively() }

    private fun develop(ei: Int = 800, log: String = OpenDrt.Input.SLOG3.key, draft: Boolean = false, high: Boolean = false, to: File = out) =
        McrawConvert.convert(ctx, src, to, ei, log, draft, high) { progress += it }

    private fun sound(frames: Int, start: Long) { take.rate = 48_000; take.sound = ShortArray(frames * 2) { 7 }; take.soundStart = start }

    /** Everything the develop opened is let go, whatever became of it. */
    private fun nothingOpen() {
        assertEquals("open RAW handles", 0, take.open.get())
        assertEquals("RAW handles closed once each", take.closed.distinct(), take.closed.toList())
        assertEquals("open EGL surfaces", 0, K75MediaPlatform.openSurfaces.get())
        assertEquals("open EGL contexts", 0, K75MediaPlatform.openContexts.get())
        assertEquals("open EGL displays", 0, K75MediaPlatform.openDisplays.get())
        assertTrue("codecs left", K75MediaPlatform.codecs.all { it.released })
        assertTrue("muxers left", K75MediaPlatform.muxers.all { it.released })
    }

    private fun soon(what: () -> Boolean): Boolean {
        val until = System.nanoTime() + 10_000_000_000L
        while (!what() && System.nanoTime() < until) Thread.sleep(5)
        return what()
    }

    private fun failed(r: McrawConvert.Result, words: String, unreadable: Boolean) {
        assertNull(r.uri)
        assertTrue("${r.summary}\n${r.log}", r.summary.contains(words))
        assertEquals(r.log, unreadable, r.unreadable)
        assertFalse(r.codecStuck)
        assertEquals("files left", emptyList<String>(), dir.list()!!.toList())
        nothingOpen()
    }

    @Test fun aTakeBecomesAClipWithItsPicturesSoundAndRotation() {
        K75MediaPlatform.addHevc(hevc)
        take.firstFrame.put("orientation", 0)
        take.frame.put("asShotNeutral", JSONArray(listOf(0.5, 1.0, 0.8)))
            .put("lensShadingMap", JSONArray(List(4) { JSONArray(List(12) { 1.5 }) })).put("lensShadingMapWidth", 4).put("lensShadingMapHeight", 3)
            .put("lensShadingMapOrigin", JSONArray(listOf(8, 6))).put("lensShadingMapSpan", JSONArray(listOf(80, 60)))
        sound(4800, take.T0 + 20_000_000L)
        val r = develop()
        assertEquals(r.log, Uri.fromFile(out), r.uri)
        assertNull(r.soundLost)
        assertTrue(r.summary, r.summary.contains("5 frames") && r.summary.contains("with sound") && r.summary.contains("EI 800"))
        val m = K75MediaMovie.of(out)
        assertEquals(90, m.rotation)
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L, 160_000L), m.times("video"))
        assertEquals("the last picture has its length", 200_000L, m.endOf("video"))
        // 4800 samples in buffers of 2048, from 20 ms on: where the recording's own clock puts them
        assertEquals(listOf(20_000L, 62_666L, 105_333L), m.times("audio"))
        assertEquals(4800L * 4, K75MediaPlatform.codecs.first { it.name == aac }.inputBytes)
        val d = K75MediaPlatform.draws
        assertEquals(5, d.size)
        assertEquals(listOf(2f, 1f, 1.25f), d[0].getValue("wb"))
        assertEquals(listOf(64f, 64f, 64f, 64f), d[0].getValue("black"))
        assertEquals(listOf(1023f), d[0].getValue("white"))
        assertEquals(listOf(1f), d[0].getValue("clipAt"))
        assertEquals(listOf(4f, 3f), d[0].getValue("grid"))
        assertEquals(listOf(8f, 6f), d[0].getValue("shadeOrigin"))
        assertEquals(listOf(80f, 60f), d[0].getValue("shadeSpan"))
        assertEquals(listOf(0f, 1f, 1f, 2f), d[0].getValue("colorAt"))
        assertEquals(listOf(0f), d[0].getValue("useCurve"))
        assertEquals(1f, progress.last(), 0f)
        assertEquals(listOf("take.mp4"), dir.list()!!.toList())
        nothingOpen()
    }

    @Test fun aQuickDevelopIsHalfSizeWithoutThePaddingAndMeasuresItsExposure() {
        K75MediaPlatform.addHevc(hevc)
        take.container.put("sensorArrangment", "gbrg")
        take.emptyRows = 16
        take.frame.put("dynamicBlackLevel", JSONArray(listOf(60, 61, 62, 63))).put("dynamicWhiteLevel", 1000)
            .put("lensShadingMap", JSONArray(List(4) { JSONArray(List(8) { 1.0 }) }))
        // the sound began 10 ms before the picture: those samples are left out
        sound(4800, take.T0 - 10_000_000L)
        // a green site 1/32 up from its black: EI 800
        take.value = 60 + 940 / 32
        val r = develop(ei = 0, log = OpenDrt.Input.FLOG2.key, draft = true)
        assertNotNull(r.log, r.uri)
        assertTrue(r.summary, r.summary.contains("EI 800"))
        val m = K75MediaMovie.of(out)
        assertEquals(32 to 16, m.tracks[m.track("video")].let { it.width to it.height })
        assertEquals(0L, m.times("audio").first())
        assertEquals((4800L - 480) * 4, K75MediaPlatform.codecs.first { it.name == aac }.inputBytes)
        val d = K75MediaPlatform.draws.first()
        assertEquals(listOf(64f, 32f), d.getValue("size"))
        assertEquals(listOf(64f, 48f), d.getValue("full"))
        assertEquals(listOf(1f), d.getValue("draft"))
        assertEquals(listOf(1f), d.getValue("useCurve"))
        assertEquals(listOf(60f, 61f, 62f, 63f), d.getValue("black"))
        assertEquals(listOf(1000f), d.getValue("white"))
        assertEquals(listOf(1f, 1f, 1f), d.getValue("wb"))
        assertEquals("a map of 8 points without its shape: the shape nearest the picture's", listOf(4f, 2f), d.getValue("grid"))
        assertEquals(listOf(1f, 2f, 0f, 1f), d.getValue("colorAt"))
        nothingOpen()
    }

    @Test fun aClockThatStandsStillOrGoesBackStillGivesEveryPictureItsTime() {
        K75MediaPlatform.addHevc(hevc)
        take.times = listOf(0L, 40L, 40L, 30L, 160L).map { take.T0 + it * 1_000_000L }
        val r = develop(high = true)
        assertNotNull(r.log, r.uri)
        val t = K75MediaMovie.of(out).times("video")
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L, 160_000L), t)
        assertTrue(r.log, r.log.contains("2 did not move on"))
        assertTrue(r.summary, r.summary.contains("the source has none"))
        // (High asks for more than Standard's floor of 20 Mbit/s)
        assertTrue(K75MediaPlatform.codecs.single().format.getInteger(android.media.MediaFormat.KEY_BIT_RATE) >= 20_000_000)
    }

    @Test fun aFewUnreadableFramesAreSaidAndManyAreNoDevelop() {
        K75MediaPlatform.addHevc(hevc)
        take.times = List(20) { take.T0 + it * 40_000_000L }
        take.unreadable = setOf(3)
        val ok = develop()
        assertNotNull(ok.log, ok.uri)
        assertTrue(ok.summary, ok.summary.contains("1 unreadable frame left out"))
        assertEquals(List(20) { it * 40_000L } - 120_000L, K75MediaMovie.of(out).times("video"))
        assertTrue(out.delete())
        take.unreadable = setOf(3, 4, 5)
        failed(develop(), "3 of 20 frames couldn't be read", unreadable = true)
        take.unreadable = (0 until 20).toSet()
        failed(develop(), "20 of 20 frames couldn't be read", unreadable = true)
    }

    @Test fun aFileThatIsNoRawVideoIsTheFilesFaultAndAMissingEncoderIsNot() {
        val other = McrawConvert.convert(ctx, Uri.fromFile(File(ctx.cacheDir, "film.mp4")), out, 800) {}
        assertTrue(other.unreadable && other.summary.startsWith("Not a RAW video"))
        take.opens = false
        failed(develop(), "Could not open it as RAW video", unreadable = true)
        assertNull(McrawConvert.autoEi(ctx, src))
        take.opens = true
        take.info = "{\"container\": {}}"
        failed(develop(), "Conversion failed", unreadable = true)
        assertNull("no exposure from a file without frames", McrawConvert.autoEi(ctx, src))
        take.info = null
        failed(develop(), "No HEVC 10-bit encoder", unreadable = false)
        assertTrue(K75MediaPlatform.codecs.isEmpty())
    }

    @Test fun aFullPhoneIsSaidBeforeAnythingIsMade() {
        K75MediaPlatform.addHevc(hevc)
        val full = object : File(dir.path) { override fun getUsableSpace() = 1_000_000L }
        val to = object : File(out.path) { override fun getParentFile(): File = full }
        val r = develop(to = to)
        assertTrue(r.summary, r.summary.contains("för lite plats"))
        failed(r, "Conversion failed", unreadable = false)
        assertTrue(K75MediaPlatform.codecs.isEmpty() && K75MediaPlatform.muxers.isEmpty())
    }

    @Test fun anEncoderOrGpuThatFailsLeavesNothingBehind() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        val b = K75MediaPlatform.behaviour(hevc)
        b.failAtSample = 2
        b.outputError = K75MediaPlatform.codecError("the codec died")
        failed(develop(), "the codec died", unreadable = false)
        b.outputError = null
        // a picture that never comes out: no clip shorter than its take goes in unnoticed
        b.loses = 1; b.noEnd = true
        failed(develop(), "the encoder stopped after 4 of 5 frames", unreadable = false)
        b.loses = -1; b.noEnd = false
        b.configureError = IllegalArgumentException("not this size")
        failed(develop(), "not this size", unreadable = false)
        b.configureError = null
        K75MediaPlatform.shadersCompile = false
        failed(develop(), "shader: line 1: no", unreadable = false)
        K75MediaPlatform.shadersCompile = true
        assertNotNull("and the next develop is made", develop().uri)
        nothingOpen()
    }

    /**
     * A develop that fails while its sound is still being read ends after the sound has let its handle go. The read is held
     * until the develop waits for the sound – or, if it doesn't, until it has closed its own source and gone on without it.
     */
    @Test fun aDevelopThatFailsWhileItsSoundIsReadWaitsForTheSoundToLetGo() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.behaviour(hevc).configureError = IllegalArgumentException("not this size")
        val read = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        take.onSoundRead = { read.countDown(); letGo.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        take.onClosed = { if (it == 1L) letGo.countDown() }
        // (each step of the develop asks the clock: the one DevelopSound takes is its wait for the sound)
        RawJobs.now = {
            if (Throwable().stackTrace.any { it.className == DevelopSound::class.java.name }) letGo.countDown()
            System.nanoTime() / 1_000_000
        }
        val r = develop()
        assertEquals("the sound was being read", 0L, read.count)
        failed(r, "not this size", unreadable = false)
        assertEquals("the develop's own source goes last", 1L, take.closed.last())
    }

    /** An interrupt while the develop waits for its threads doesn't cut the wait short: all is let go, and its own error stands. */
    @Test fun anInterruptWhileTheDevelopWaitsForItsSoundLeavesNothingOpen() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.behaviour(hevc).configureError = IllegalArgumentException("not this size")
        val interrupted = CountDownLatch(1)
        take.onSoundRead = {
            // (the develop's only waits with a limit here are those for its readers and its sound)
            val develop = Thread.getAllStackTraces().keys.first { it.name.startsWith("raw-develop-") }
            if (soon { develop.state == Thread.State.TIMED_WAITING }) { develop.interrupt(); interrupted.countDown() }
            Thread.sleep(300)
        }
        val r = develop()
        assertEquals("the develop was interrupted", 0L, interrupted.count)
        failed(r, "not this size", unreadable = false)
        assertEquals("the develop's own source goes last", 1L, take.closed.last())
    }

    /**
     * A sound that doesn't end within its wait: the develop ends without it and says so. It counts as stuck after its grace,
     * and lets its own handle go when its read returns.
     */
    @Test fun aSoundStillReadingAfterItsWaitIsLeftWithItsHandleUntilTheReadReturns() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.behaviour(hevc).configureError = IllegalArgumentException("not this size")
        RawJobs.graceMs = 50
        val letGo = CountDownLatch(1)
        take.onSoundRead = { letGo.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val r = develop()
            assertNull(r.uri)
            assertTrue(r.summary, r.summary.contains("not this size"))
            assertTrue(r.log, r.log.contains("sound: still running after its stop"))
            assertFalse(r.codecStuck)
            assertEquals("only the sound's own handle is open", 1, take.open.get())
            assertTrue("the develop's own source is closed", 1L in take.closed)
            assertTrue("counted as stuck after its grace", soon { RawJobs.stuckThreads == 1 })
        } finally {
            letGo.countDown()
        }
        assertTrue("no longer counted", soon { RawJobs.stuckThreads == 0 })
        assertEquals("files left", emptyList<String>(), dir.list()!!.toList())
        nothingOpen()
    }

    /** The output file can't be made: neither the sound nor a reader has been started – only the develop's own source was opened. */
    @Test fun anOutputFileThatCantBeMadeStartsNothing() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        // (a place under a file, on a phone with room)
        val to = object : File(File(ctx.cacheDir, "take.mcraw"), "take.mp4") { override fun getParentFile(): File = dir }
        failed(develop(to = to), "Conversion failed", unreadable = false)
        assertEquals("sources opened", 1, take.opened.get())
        assertTrue(K75MediaPlatform.codecs.isEmpty() && K75MediaPlatform.muxers.isEmpty())
    }

    @Test fun anEncoderThatForgetsToSayItsEndHasStillGivenEveryPicture() {
        K75MediaPlatform.addHevc(hevc)
        K75MediaPlatform.behaviour(hevc).noEnd = true
        val r = develop()
        assertNotNull(r.log, r.uri)
        assertTrue(r.log, r.log.contains("all 5 frames out, no end flag"))
        assertEquals(5, K75MediaMovie.of(out).times("video").size)
    }

    @Test fun aClipWithoutItsSoundSaysWhy() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.behaviour(aac).configureError = IllegalStateException("no sound codec free")
        val lost = develop()
        assertNotNull(lost.log, lost.uri)
        assertEquals(SoundLoss(SoundLoss.FAILED, "no sound codec free"), lost.soundLost)
        assertTrue(lost.summary, lost.summary.contains("WITHOUT the source's sound (no sound codec free)"))
        assertEquals(-1, K75MediaMovie.of(out).track("audio"))
        nothingOpen()
        // the file promises sound but holds none: not a loss
        K75MediaPlatform.behaviour(aac).configureError = null
        take.sound = ShortArray(0)
        val none = develop()
        assertNull(none.soundLost)
        assertTrue(none.summary, none.summary.contains("the source has none"))
        // sound seconds away from the picture: the clocks don't match, it starts with the picture
        sound(4800, take.T0 + 9_000_000_000L)
        assertNotNull(develop().uri)
        assertEquals(0L, K75MediaMovie.of(out).times("audio").first())
    }

    @Test fun twoDevelopsStuckInTheCodecRefuseAThirdAndPublishNothingWhenTheyComeBack() {
        K75MediaPlatform.addHevc(hevc)
        RawJobs.tickMs = 10; RawJobs.callMs = 700
        val back = CountDownLatch(2)
        RawJobs.note = { if (it.contains("returned after")) back.countDown() }
        val hang = CountDownLatch(1)
        K75MediaPlatform.behaviour(hevc).stopLatch = hang
        try {
            repeat(2) {
                val r = develop(to = File(dir, "stuck$it.mp4"))
                assertNull(r.uri)
                assertTrue(r.summary, r.codecStuck && r.log.contains("video encoder: stop()"))
                assertFalse("not the file's fault", r.unreadable)
                assertEquals(it + 1, RawJobs.stuckJobs)
            }
            val made = K75MediaPlatform.codecs.size
            val refused = develop()
            assertTrue(refused.codecStuck && refused.uri == null)
            assertEquals(Str.t(R.string.mcraw_stuck_refused), refused.summary)
            assertEquals("the third opened nothing", made, K75MediaPlatform.codecs.size)
            assertTrue("nothing is let go under a call that hangs", K75MediaPlatform.codecs.none { it.released })
        } finally {
            hang.countDown()
        }
        assertTrue(back.await(20, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(0, RawJobs.stuckThreads)
        nothingOpen()
        assertEquals("files of develops given up on", emptyList<String>(), dir.list()!!.toList())
        assertNotNull("the way is open again", develop().uri)
    }

    @Test fun aGlSetUpThatFailsIsLetGoAndTheNextDevelopWorks() {
        K75MediaPlatform.addHevc(hevc)
        listOf(
            K75MediaPlatform.Fault.CHOOSE_FALSE to "no 10-bit EGL config",
            K75MediaPlatform.Fault.CHOOSE_EMPTY to "no 10-bit EGL config",
            K75MediaPlatform.Fault.MAKE_CURRENT to "eglMakeCurrent failed",
            K75MediaPlatform.Fault.LINK to "link:",
        ).forEach { (fault, words) ->
            K75MediaPlatform.fault = fault
            failed(develop(), words, unreadable = false)

            K75MediaPlatform.fault = K75MediaPlatform.Fault.NONE
            val next = develop()
            assertNotNull("after $fault: ${next.log}", next.uri)
            nothingOpen()
            assertTrue(out.delete())
        }
    }

    @Test fun soundWithoutARateOrChannelsIsLeftOut() {
        for ((rate, channels) in listOf(0 to 2, 48_000 to 0)) {
            assertNull(McrawConvert.soundFor(se.gendut.klipp.engine.McrawLib, ctx, src, rate, channels, take.T0))
        }
        nothingOpen()
    }

    private fun <T> withMuxerFault(at: (String) -> Boolean, block: () -> T): T {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.muxerFault = { if (at(it)) throw IllegalStateException("muxer broke") }
        return try { block() } finally { K75MediaPlatform.muxerFault = {} }
    }

    @Test fun refusedSoundTrackIsReported() = withMuxerFault({ it.startsWith("add:audio/") }) {
        val r = develop()
        assertNotNull(r.log, r.uri)
        assertNotNull(r.log, r.soundLost)
        assertTrue(r.summary, r.summary.contains("WITHOUT the source's sound"))
        assertTrue(r.log, r.log.contains("its track couldn't be added"))
        assertEquals(-1, K75MediaMovie.of(out).track("audio"))
        nothingOpen()
    }

    @Test fun failingStopFailsAndCleansUp() = withMuxerFault({ it == "stop" }) {
        val r = develop()
        assertNull(r.log, r.uri)
        assertTrue(r.log, (r.log + r.summary).contains("muxer broke"))
        assertFalse(out.exists())
        nothingOpen()
    }

    @Test fun failingVideoEndIsLogged() = withMuxerFault({ it == "eos" }) {
        val r = develop()
        assertNotNull(r.log, r.uri)
        assertTrue(r.log, r.log.contains("the video's end couldn't be written"))
        assertNull(r.soundLost)
        nothingOpen()
    }

    @Test fun failingSoundWriteFailsAndCleansUp() = withMuxerFault({ it == "write:1" }) {
        val r = develop()
        assertNull(r.log, r.uri)
        assertTrue(r.log, (r.log + r.summary).contains("muxer broke"))
        assertFalse(out.exists())
        nothingOpen()
    }

    private fun refused(words: String, loses: Int = -1, endAt: Int = -1, partialAt: Int = -1, noEnd: Boolean = false) {
        K75MediaPlatform.addHevc(hevc)
        val b = K75MediaPlatform.behaviour(hevc)
        b.loses = loses; b.endAt = endAt; b.partialAt = partialAt; b.noEnd = noEnd
        out.writeText("old")
        val r = develop()
        assertNull(r.log, r.uri)
        assertTrue(r.log, r.summary.contains(words))
        assertEquals("old", out.readText())
        assertEquals(listOf(out.name), dir.list()!!.toList())
        nothingOpen()
    }

    @Test fun lostMiddle() = refused("4 of 5 frames", loses = 1)
    @Test fun lostLast() = refused("4 of 5 frames", loses = 4)
    @Test fun lostWithoutEnd() = refused("4 of 5 frames", loses = 1, noEnd = true)
    @Test fun earlyEnd() = refused("stream early", endAt = 1)
    @Test fun endBeforeSignal() = refused("stream early", endAt = 4)
    @Test fun partial() = refused("partial frame", partialAt = 2)
    @Test fun partialWithoutEnd() = refused("partial frame", partialAt = 2, noEnd = true)

    @Test fun emptyEosWithoutBuffer() {
        K75MediaPlatform.addHevc(hevc)
        K75MediaPlatform.behaviour(hevc).nullEos = true
        val r = develop()
        assertNotNull(r.log, r.uri)
        assertEquals(5, K75MediaMovie.of(out).times("video").size)
        nothingOpen()
    }

    @Test fun pictureWithoutBufferStops() {
        K75MediaPlatform.addHevc(hevc)
        K75MediaPlatform.behaviour(hevc).noOutput = true
        out.writeText("old")
        val r = develop()
        assertNull(r.log, r.uri)
        assertTrue(r.summary, r.summary.contains("no buffer for a picture"))
        assertEquals("old", out.readText())
        nothingOpen()
    }

    @Test fun tinyAacInputLosesSound() {
        K75MediaPlatform.addHevc(hevc)
        sound(4800, take.T0)
        K75MediaPlatform.behaviour(aac).inputCapacity = 3
        val r = develop()
        assertNotNull(r.log, r.uri)
        assertEquals(SoundLoss(SoundLoss.FAILED, "AAC input holds no sample frame"), r.soundLost)
        assertTrue(K75MediaMovie.of(out).times("audio").isEmpty())
        nothingOpen()
    }

    @Test fun dynamicBlackPerPicture() {
        K75MediaPlatform.addHevc(hevc)
        fun levels(i: Int) = List(4) { 40f + 8 * i + it }
        fun json(a: List<Float>) = JSONArray(a.map { it.toDouble() })

        fun run() = K75MediaPlatform.draws.size.let { before ->
            val r = develop(ei = 0)
            assertNotNull(r.log, r.uri)
            nothingOpen()
            K75MediaPlatform.draws.drop(before).also { assertEquals(5, it.size) }
        }

        take.frameAt = null
        take.container.put("blackLevel", json(levels(2)))
        val reference = McrawConvert.autoEi(ctx, src)
        assertNotNull(reference)

        take.container.put("blackLevel", json(levels(4)))
        val control = McrawConvert.autoEi(ctx, src)
        assertTrue("control: EI must depend on black", control != null && control != reference)

        take.frameAt = { i ->
            JSONObject(take.frame.toString()).put("dynamicBlackLevel", json(levels(i))).toString()
        }
        for (empty in listOf(false, true)) {
            if (empty) take.container.put("blackLevel", JSONArray())
            else take.container.remove("blackLevel")
            val d = run()
            assertEquals(List(5) { levels(it) }, d.map { it.getValue("black") })
            assertEquals(reference, McrawConvert.autoEi(ctx, src))
            nothingOpen()
        }
    }
}
