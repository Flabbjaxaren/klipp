package se.gendut.klipp

import android.media.MediaCodec
import android.net.Uri
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioRenders
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.ExportJobs.Phase
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Snapshot
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * The export's preparation (reversed clips, rendered sound effects) gives way to a cancel at once, even while the
 * background job it waits behind is still working; and a decoder that stops answering ends the decode instead of
 * holding the jobs' thread for good.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportPrepareCancelTest {
    private val c = RuntimeEnvironment.getApplication()
    private val media = Uri.parse("file:///nowhere/clip.mp4")
    /** Holds a jobs' thread busy until released (a long reverse or noise reduction in the background). */
    private val busy = CountDownLatch(1)
    private lateinit var realStart: (android.content.Context, Long, String) -> Unit

    @Before fun setUp() {
        Str.init(c)
        realStart = ExportJobs.startService
        ExportJobs.startService = { _, _, _ -> }
        ExportJobs.watching = true
        ExportGuard.notice = null
    }

    @After fun tearDown() {
        busy.countDown()
        ExportJobs.cancel(ExportJobs.Reason.USER)
        ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.startService = realStart
        ExportJobs.watching = false
        ExportGuard.end(c)
        Reversals.clearForTest()
        AudioRenders.clearForTest()
    }

    private fun snap(edit: (JSONObject) -> Unit = {}): Snapshot {
        val o = JSONObject(javaClass.classLoader!!.getResource("snapshot_fx.json")!!.readText())
        edit(o)
        return Snapshot.parse(o)
    }
    private fun clip(o: JSONObject, kind: String, i: Int) = o.getJSONObject("sequence").getJSONArray(kind).getJSONObject(0).getJSONArray("clips").getJSONObject(i)
    private val reversed get() = snap { o -> clip(o, "video", 1).put("reverse", true) }
    private val denoised get() = snap { o ->
        clip(o, "audio", 1).put("afx", JSONArray().put(JSONObject().put("i", 0).put("id", "denoise").put("on", true).put("p", JSONObject().put("amount", 40.0))))
    }

    /** Starts [wait] in a coroutine, cancels it and says whether it ended within a second. */
    private fun endsSoonAfterCancel(wait: suspend () -> Unit): Boolean {
        val job = CoroutineScope(Dispatchers.Default).launch { wait() }
        Thread.sleep(100)
        assertFalse("still waiting for the busy thread", job.isCompleted)
        job.cancel()
        return runBlocking { withTimeoutOrNull(1000) { job.join() } } != null
    }

    @Test fun cancellingReleasesTheReversalsWaitWhileItsThreadIsBusy() {
        Reversals.runOnWorkerForTest { busy.await() }
        assertTrue("the cancelled wait still blocked behind the reverse job", endsSoonAfterCancel { Reversals.await(c, reversed) { media } })
    }

    @Test fun cancellingReleasesTheRenderedEffectsWaitWhileItsThreadIsBusy() {
        AudioRenders.runOnWorkerForTest { busy.await() }
        assertTrue("the cancelled wait still blocked behind the effects job", endsSoonAfterCancel { AudioRenders.await(c, denoised) { media } })
    }

    @Test fun aTimelineWithoutReversedClipsDoesNotWaitForTheReversalsThread() {
        Reversals.runOnWorkerForTest { busy.await() }
        val job = CoroutineScope(Dispatchers.Default).launch { Reversals.await(c, snap()) { media } }
        val ended = runBlocking { withTimeoutOrNull(500) { job.join() } }
        job.cancel()
        assertNotNull("an export without reversed clips waited for a reverse job", ended)
    }

    @Test fun theUsersCancelEndsAnExportWaitingForAReverseAtOnce() {
        Reversals.runOnWorkerForTest { busy.await() }
        assertTrue(ExportJobs.start(c, "Bakåt") { ctx, _ -> Reversals.await(ctx, reversed) { media }; Result.success(media) })
        assertTrue(ExportJobs.run(c, ExportJobs.status!!.id, CoroutineScope(Dispatchers.Unconfined)) {})
        Thread.sleep(100)
        assertEquals(Phase.RUNNING, ExportJobs.status?.phase)
        ExportJobs.cancel(ExportJobs.Reason.USER)
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        while (ExportJobs.status?.phase == Phase.RUNNING && System.nanoTime() < until) Thread.sleep(10)
        val s = ExportJobs.status
        assertEquals("the export still ran after Cancel", Phase.CANCELLED, s?.phase)
        assertEquals(ExportJobs.Reason.USER, s?.reason)
        ExportJobs.ack(s!!.id)
        assertTrue("a new export could not start", ExportJobs.start(c, "Nästa") { _, _ -> Result.success(media) })
    }

    /** A decoder that took the end of the input and then never gives anything back (as some vendor decoders do). */
    private class SilentDecoder : Reversals.PcmDecoder {
        var outputAsks = 0
        override fun dequeueInputBuffer(timeoutUs: Long) = 0
        override fun inputBuffer(index: Int): ByteBuffer = ByteBuffer.allocate(16)
        override fun queueInputBuffer(index: Int, size: Int, timeUs: Long, flags: Int) {}
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            // (the test's own way out: a decode that never gives up would spin here for good)
            if (++outputAsks > 1000) throw AssertionError("the decode never gave up on a silent decoder")
            return MediaCodec.INFO_TRY_AGAIN_LATER
        }
        override fun outputFormat() = Triple(48_000, 2, false)
        override fun outputBuffer(index: Int): ByteBuffer = error("no output")
        override fun releaseOutputBuffer(index: Int) {}
    }

    /** An empty source: the decoder is told the end at once. */
    private object NoSamples : Reversals.PcmSource {
        override fun readSampleData(buf: ByteBuffer) = -1
        override val sampleTime = -1L
        override fun advance() {}
    }

    @Test fun aDecoderThatNeverEndsStopsTheDecodeWithAnError() {
        val dec = SilentDecoder()
        // a clock that moves a second each time it is read
        var t = 0L
        val now = { t += 1_000_000_000L; t }
        try {
            Reversals.drainPcm(dec, NoSamples, 0, 1_000_000, 48_000, 2, ByteArrayOutputStream(), now, Reversals.STALL_NS)
            fail("the decode ended without an error")
        } catch (e: IllegalStateException) {
            assertTrue(e.message, e.message!!.contains("stalled"))
        }
        assertTrue("it gave up long before the test's limit", dec.outputAsks in 10..20)
    }
}
