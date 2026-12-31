package se.gendut.klipp

import android.content.Context
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Robolectric
import android.graphics.Bitmap
import android.net.Uri
import android.os.Looper
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.KlippHlgPass
import androidx.media3.effect.KlippPrecision
import androidx.media3.transformer.Composition
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.GradeNodeEffect
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.SdrHlg
import se.gendut.klipp.engine.StopGate
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Duration
import java.util.concurrent.atomic.AtomicInteger

private val gate get() = ReflectionHelpers.getStaticField<StopGate>(VideoStill::class.java, "gate")

private fun openGate() = VideoStill.attemptsForTest().forEach { gate.stopped(it.id) }

/** The read history outlives individual jobs. Look up this attempt even after a later read. */
private fun reportedAttempt(id: Int): JSONObject {
    val old = McpBridge.activity
    try {
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
        val method = K75BridgeCalls.function("filmTest", JSONObject::class.java)
        val reply = method.invoke(McpBridge, k75Json("op" to "holds")) as JSONArray
        val list = JSONObject(reply.getJSONObject(0).getString("text")).getJSONArray("attempts")
        return (0 until list.length()).map { list.getJSONObject(it) }.single { it.getInt("id") == id }
    } finally {
        McpBridge.activity = old
    }
}

/** The colour page's still: its values as a bitmap, the chain each kind of file is read through, and the way past a slow stop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaTransformerShadow::class, K75MediaGlShadow::class])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90PhotoVideoStillTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("file:///media/k90.mp4")

    @Before fun setUp() = K75MediaPlatform.reset()

    @After fun tearDown() {
        VideoStill.holdStartForTest = 0; VideoStill.holdStartReads.set(0)
        VideoStill.holdStopForTest = 0; VideoStill.holdStopReads.set(0)
        gate.stopped(OTHER); openGate()
        K75MediaPlatform.reset()
        File(ctx.cacheDir, "videostill").deleteRecursively()
    }

    private fun effects(t: K75MediaTransformerShadow) = t.composition.sequences[0].editedMediaItems[0].effects.videoEffects
    private fun reader(t: K75MediaTransformerShadow) =
        (effects(t).first { it.javaClass.name.contains("VideoStill") } as GlEffect).toGlShaderProgram(ctx, false) as BaseGlShaderProgram
    private fun drawOne(t: K75MediaTransformerShadow) { reader(t).apply { configure(8, 4); drawFrame(7, 1000) } }
    private fun frame(u: Uri = uri) = K75MediaPlatform.offMain { VideoStill.grabFrame(ctx, u, 1.5, 4, 10_000) }

    /** The bitmap's own half floats, as the GPU gets them. */
    private fun halves(b: Bitmap): (Int, Int, Int) -> Float {
        val px = ByteBuffer.allocateDirect(b.byteCount).order(ByteOrder.nativeOrder())
        b.copyPixelsToBuffer(px)
        return { x, y, c -> HoldImage.fromHalf(px.getShort(y * b.rowBytes + x * 8 + c * 2)) }
    }

    // ---------------------------------------------------------------- the still

    @Test fun onlyAnSdrFileOnAPhoneThatCarriesItsValuesIsReadSo() {
        val yuv = KlippPrecision.sdrYuv; val float = KlippPrecision.highPrecision
        val hdr = Uri.parse("file:///media/k90-hdr.mp4")
        try {
            Perf.hdrForTest(uri, false); Perf.hdrForTest(hdr, true)
            KlippPrecision.sdrYuv = true; KlippPrecision.highPrecision = true
            assertTrue(VideoStill.usable(ctx, uri))
            assertFalse(VideoStill.usable(ctx, hdr))
            KlippPrecision.sdrYuv = false
            assertFalse(VideoStill.usable(ctx, uri))
            KlippPrecision.sdrYuv = true; KlippPrecision.highPrecision = false
            assertFalse(VideoStill.usable(ctx, uri))
        } finally {
            KlippPrecision.sdrYuv = yuv; KlippPrecision.highPrecision = float
            Perf.hdrForTest(uri, null); Perf.hdrForTest(hdr, null)
        }
    }

    @Test fun theStillKeepsWhatIsOverWhite() {
        K75MediaPlatform.readBytes += listOf(0xE0.toByte(), 0x20.toByte())
        K75MediaPlatform.onTransform = ::drawOne
        val b = K75MediaPlatform.offMain { VideoStill.grab(ctx, uri, 1.5, 4) }!!
        assertEquals(4 to 2, b.width to b.height)
        assertEquals(Bitmap.Config.RGBA_F16, b.config)
        val at = halves(b)
        val over = HoldImage.asTexture(-1.5f + 0xE020 / 65535f * 4f)
        assertTrue("$over", over > 1.9f)
        for (c in 0..2) assertEquals(over, at(3, 1, c), 0.002f)
        assertEquals("opaque", 1f, at(3, 1, 3), 0f)
        K75MediaPlatform.onTransform = { it.fail("no decoder") }
        assertNull(K75MediaPlatform.offMain { VideoStill.grab(ctx, uri, 1.5, 4) })
    }

    @Test fun theBitmapsFirstRowIsTheFramesTop() {
        val w = 2; val h = 3
        val hi = ByteBuffer.allocate(w * h * 4); val lo = ByteBuffer.allocate(w * h * 4)
        // (OpenGL's rows from the bottom; each value its own, from under black to over white)
        fun code(x: Int, y: Int, c: Int) = 12_000 + (y * w + x) * 7_000 + c * 1_500
        for (y in 0 until h) for (x in 0 until w) for (c in 0..3) {
            val i = ((h - 1 - y) * w + x) * 4 + c
            hi.put(i, (code(x, y, c) shr 8).toByte()); lo.put(i, code(x, y, c).toByte())
        }
        val at = halves(VideoStill.toBitmap(hi, lo, w, h))
        val f = VideoStill.Frame(w, h, hi, lo)
        for (y in 0 until h) for (x in 0 until w) for (c in 0..2) {
            assertEquals("$x,$y,$c", -1.5f + code(x, y, c) / 65535f * 4f, at(x, y, c), 0.0015f)
            assertEquals(code(x, y, c), f.sample(x, y, c))
        }
        assertTrue(at(0, 0, 0) < 0f && at(1, 2, 2) > 1f)
        assertEquals(-1L, f.ptsUs)
    }

    // ---------------------------------------------------------------- the chain

    @Test fun eachKindOfFileIsReadThroughItsOwnChain() {
        fun chain(u: Uri = uri, hlg: Boolean = false, video: Boolean = false, mode: Int = Composition.HDR_MODE_KEEP_HDR): K75MediaTransformerShadow {
            K75MediaPlatform.transforms.clear()
            // (the clip ends without a frame: no still, and no waiting for one)
            K75MediaPlatform.onTransform = { it.complete() }
            assertNull(K75MediaPlatform.offMain { VideoStill.grabFrame(ctx, u, 1.5, 4, 10_000, mode, hlg, 1_480_001L, video) })
            val a = VideoStill.attemptsForTest().last()
            assertTrue(!a.timedOut && a.cancelOk && !a.configured)
            assertEquals(1_480_001L, a.fromUs)
            return K75MediaPlatform.transforms.single()
        }
        fun pass(t: K75MediaTransformerShadow) = effects(t).filterIsInstance<KlippHlgPass>().singleOrNull()
        val plain = chain()
        assertNull(pass(plain))
        assertEquals(1_480_001L, plain.composition.sequences[0].editedMediaItems[0].mediaItem.clippingConfiguration.startPositionUs)
        assertTrue("an SDR clip in an HLG film", pass(chain(hlg = true))!!.sdrToHlg is GradeNodeEffect)
        assertSame("the video's own expansion goes first", SdrHlg.Video, pass(chain(hlg = true, video = true))!!.sdrToHlg)
        assertEquals(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, chain(mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL).composition.hdrMode)
        val proxy = effects(chain(Uri.parse("file:///media/k90.h.mp4")))
        assertEquals("a proxy's headroom is brought back", effects(plain).size + 1, proxy.size)
        assertTrue("before it is read", proxy.indexOfFirst { it.javaClass.name.contains("VideoStill") } == 1)
        chain(Uri.parse("content://still"))
        assertEquals("an address without a name", "", VideoStill.attemptsForTest().last().name)
    }

    @Test fun aFrameBeforeTheChainIsSetUpIsNotTaken() {
        K75MediaPlatform.readBytes += listOf<Byte>(1, 2)
        K75MediaPlatform.onTransform = { t ->
            reader(t).apply { drawFrame(7, 0); configure(8, 4); configure(4, 8); drawFrame(7, 40_000) }
        }
        val f = frame()!!
        assertEquals("the size it has now", 2 to 4, f.width to f.height)
        assertEquals(1_539_000L, f.ptsUs)
        assertEquals(2, VideoStill.attemptsForTest().last().drawn.get())
        assertEquals("read once, in two halves", 2, K75MediaPlatform.reads.get())
    }

    // ---------------------------------------------------------------- the jobs

    @Test fun aStopThatComesBeforeTheStartSendsTheReadBackToTheGate() {
        K75MediaPlatform.onTransform = ::drawOne
        VideoStill.holdStartForTest = 500; VideoStill.holdStartReads.set(1)
        val earlier = VideoStill.attemptsForTest().lastOrNull()?.id ?: -1
        val f = K75MediaPlatform.begin { VideoStill.grabFrame(ctx, uri, 1.5, 4, 20_000) }
        fun mine() = VideoStill.attemptsForTest().lastOrNull()?.takeIf { it.id != earlier }
        K75MediaPlatform.until("the read is let through") { (mine()?.startHeldMs ?: 0L) == 500L }
        gate.stopping(OTHER)
        K75MediaPlatform.until("its start finds the stop") {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            mine()!!.startBlocked == 1
        }
        assertTrue("nothing is started beside it", K75MediaPlatform.transforms.isEmpty())
        assertTrue(mine()!!.blockedBy!!.contains("read $OTHER"))
        assertFalse(f.isDone)
        gate.stopped(OTHER)
        assertNotNull("then it is read after all", K75MediaPlatform.end(f))
        assertEquals(2, mine()!!.startRounds)
        assertEquals(1, K75MediaPlatform.transforms.size)
        val report = reportedAttempt(mine()!!.id)
        assertEquals("k90.mp4", report.getString("name"))
        assertEquals(2, report.getInt("start_rounds"))
        assertEquals(1, report.getInt("start_blocked"))
        assertTrue(report.getString("blocked_by").contains("read $OTHER"))
        assertTrue(report.has("refused") && report.isNull("refused"))
        assertTrue(report.has("stop_error") && report.isNull("stop_error"))
        assertFalse(report.getBoolean("timed_out"))
        assertFalse(report.getBoolean("temp_left"))
    }

    /** (Waits the five seconds a read gives its stop.) */
    @Test fun aStopThatComesTooLateCostsTheFrameAndThenOpensTheWay() {
        K75MediaPlatform.onTransform = ::drawOne
        val reopened = AtomicInteger()
        VideoStill.onReopened { reopened.incrementAndGet() }
        VideoStill.holdStopForTest = 60_000; VideoStill.holdStopReads.set(1)
        val e = assertThrows(StopGate.Unstopped::class.java) { frame() }
        assertTrue(e.message, e.message!!.contains("not stopped within"))
        val a = VideoStill.attemptsForTest().last()
        assertTrue(a.unconfirmed && !a.cancelOk)
        assertEquals(60_000L, a.stopHeldMs)
        assertTrue(VideoStill.stopUnconfirmed() && VideoStill.gateState().contains("read ${a.id}"))
        assertEquals("its file is still there", 1, VideoStill.tempFilesForTest(ctx))
        assertEquals(0, reopened.get())
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(2))
        assertTrue(a.cancelOk && K75MediaPlatform.transforms.single().cancelled)
        assertEquals("", VideoStill.gateState())
        assertEquals(1, reopened.get())
        assertEquals(0, VideoStill.tempFilesForTest(ctx))
        assertNotNull("only one read's stop was late", frame())
        assertEquals(1, reopened.get())
    }

    @Test fun aFileThatCannotBeDeletedHoldsTheReadsBack() {
        K75MediaPlatform.onTransform = { t ->
            // (a folder with something in it, in the file's place: delete() refuses it)
            t.path.delete(); t.path.mkdirs(); File(t.path, "x").writeText("x")
            drawOne(t)
        }
        val e = assertThrows(StopGate.Unstopped::class.java) { frame() }
        assertTrue(e.message, e.message!!.contains("its file is left"))
        val a = VideoStill.attemptsForTest().last()
        assertTrue(a.tempLeft && a.cancelOk && a.unconfirmed)
        assertTrue(VideoStill.stopUnconfirmed())
    }

    @Test fun onlyTheLatestReadsAreRemembered() {
        K75MediaPlatform.onTransform = { throw IllegalStateException("start failed") }
        K75MediaPlatform.offMain { repeat(70) { assertNull(VideoStill.grabFrame(ctx, uri, 1.0, 4)) } }
        val ids = VideoStill.attemptsForTest().map { it.id }
        assertEquals(64, ids.size)
        assertEquals((ids.last() - 63..ids.last()).toList(), ids)
        assertEquals(0, VideoStill.tempFilesForTest(ctx))
        File(ctx.cacheDir, "videostill").deleteRecursively()
        assertEquals("no folder, no files", 0, VideoStill.tempFilesForTest(ctx))
    }

    private companion object { const val OTHER = -7 }
}

/** A Transformer whose job doesn't stop as it should. */
@Implements(value = Transformer::class, isInAndroidSdk = false)
class K90PhotoStuckTransformerShadow {
    @Implementation fun start(composition: Composition, path: String) {}
    @Implementation fun cancel() { onCancel() }
    @Implementation fun getProgress(holder: ProgressHolder): Int = progress()

    companion object {
        @Volatile var onCancel: () -> Unit = {}
        @Volatile var progress: () -> Int = { Transformer.PROGRESS_STATE_NOT_STARTED }
    }
}

/** A cancel that returned is not enough: the job must be gone, or its frame is refused. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90PhotoStuckTransformerShadow::class, K75MediaGlShadow::class])
class K90PhotoStuckJobTest {
    private val uri = Uri.parse("file:///media/k90-stuck.mp4")

    @After fun tearDown() {
        openGate()
        K90PhotoStuckTransformerShadow.onCancel = {}
        K90PhotoStuckTransformerShadow.progress = { Transformer.PROGRESS_STATE_NOT_STARTED }
    }

    private fun refused(): Pair<String, VideoStill.Attempt> {
        val e = assertThrows(StopGate.Unstopped::class.java) { grab() }
        val a = VideoStill.attemptsForTest().last()
        assertTrue(a.startedMs >= 0)
        assertTrue(a.timedOut && a.unconfirmed && !a.tempLeft)
        assertTrue(VideoStill.gateState().contains("read ${a.id} not stopped"))
        openGate()
        return e.message!! to a
    }

    private fun grab() = K75MediaPlatform.offMain { VideoStill.grabFrame(RuntimeEnvironment.getApplication(), uri, 1.0, 4, 1000) }

    @Test fun aJobThatRunsOnAfterItsCancelIsNotTakenForStopped() {
        K90PhotoStuckTransformerShadow.progress = { Transformer.PROGRESS_STATE_AVAILABLE }
        val (why, a) = refused()
        assertTrue(why, why.contains("still running after cancel"))
        assertTrue(a.cancelOk)
        assertEquals(Transformer.PROGRESS_STATE_AVAILABLE, a.progressAfter)
    }

    @Test fun aJobThatCannotBeAskedIsNotTakenForStoppedEither() {
        K90PhotoStuckTransformerShadow.progress = { throw IllegalStateException("released") }
        val (why, a) = refused()
        assertTrue(why, why.contains("progress state -1"))
        assertEquals(-1, a.progressState)
    }

    @Test fun aCancelThatThrowsSaysWhyAndTheNextReadIsFree() {
        K90PhotoStuckTransformerShadow.onCancel = { throw IllegalStateException("the codec is gone") }
        val (why, a) = refused()
        assertTrue(why, why.contains("cancel: IllegalStateException: the codec is gone"))
        assertFalse(a.cancelOk)
        K90PhotoStuckTransformerShadow.onCancel = {}
        assertNull("too slow, but stopped", grab())
        assertFalse(VideoStill.stopUnconfirmed())
        val report = reportedAttempt(a.id)
        assertEquals("k90-stuck.mp4", report.getString("name"))
        assertTrue(report.getString("stop_error").contains("the codec is gone"))
        assertTrue(report.getBoolean("timed_out"))
        assertTrue(report.getBoolean("unconfirmed"))
        assertFalse(report.getBoolean("cancel_ok"))
        assertFalse(report.getBoolean("temp_left"))
        assertTrue(report.has("blocked_by") && report.isNull("blocked_by"))
    }
}
