package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.MediaProbe
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Each refresh right after an import started its own probe of the same new files: the reads overlapped and each one
 * opened the file again. A file whose read failed once was never read again while the app ran.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class MediaProbeInFlightTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()

    @Before fun clean() = MediaProbe.clearForTest()
    @After fun restore() = MediaProbe.clearForTest()

    @Test fun concurrentProbesOfOneFileReadItOnce() {
        val u = Uri.parse("file:///probe/inflight-x.mp4")
        val reads = AtomicInteger()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        MediaProbe.reader = { _, _ ->
            reads.incrementAndGet()
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            MediaProbe.Info(5.0, 0.0, 25.0)
        }
        val results = arrayOfNulls<MediaProbe.Info>(2)
        val first = Thread { results[0] = MediaProbe.probe(ctx, u) }.apply { start() }
        assertTrue(entered.await(5, TimeUnit.SECONDS))
        // the second asks while the first is reading
        val second = Thread { results[1] = MediaProbe.probe(ctx, u) }.apply { start() }
        Thread.sleep(200)
        release.countDown()
        first.join(5000); second.join(5000)
        assertEquals("the file was read once", 1, reads.get())
        assertEquals(MediaProbe.Info(5.0, 0.0, 25.0), results[0])
        assertEquals(results[0], results[1])
    }

    @Test fun aFailedReadIsTriedAgainWhenTheFileIsLinkedAnew() {
        val u = Uri.parse("file:///probe/inflight-y.mp4")
        val reads = AtomicInteger()
        MediaProbe.reader = { _, _ -> if (reads.incrementAndGet() == 1) null else MediaProbe.Info(3.0, 0.0, 30.0) }
        assertNull(MediaProbe.probe(ctx, u))
        // right after a failure it is not read again on every refresh
        assertNull(MediaProbe.probe(ctx, u))
        assertEquals(1, reads.get())
        MediaProbe.forget(u)
        assertNotNull(MediaProbe.probe(ctx, u))
        assertEquals(2, reads.get())
    }

    @Test fun aFailedReadIsTriedAgainAfterAWhile() {
        val u = Uri.parse("file:///probe/inflight-z.mp4")
        val reads = AtomicInteger()
        MediaProbe.reader = { _, _ -> if (reads.incrementAndGet() == 1) null else MediaProbe.Info(3.0, 0.0, 30.0) }
        assertNull(MediaProbe.probe(ctx, u))
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(31))
        assertNotNull(MediaProbe.probe(ctx, u))
        assertEquals(2, reads.get())
    }

    @Test fun aSecondRefreshDuringAProbeAddsNothing() {
        val a = Uri.parse("file:///probe/inflight-a.mp4")
        val b = Uri.parse("file:///probe/inflight-b.mp4")
        val inFlight = HashSet<String>()
        val noProxy: (Uri) -> Uri = { it }
        assertEquals(listOf("A" to a), MediaProbe.todo(listOf("A" to a), inFlight, noProxy))
        // the next refresh before the probe of a has ended: only the new file b
        assertEquals(listOf("B" to b), MediaProbe.todo(listOf("A" to a, "B" to b), inFlight, noProxy))
        // the probe of a ended without a result (inFlight released): a is asked for again
        inFlight.remove(a.toString())
        assertEquals(listOf("A" to a), MediaProbe.todo(listOf("A" to a), inFlight, noProxy))
        // probed, with its proxy: nothing left
        inFlight.clear()
        val proxy = Uri.parse("file:///probe/inflight-a.proxy.mp4")
        MediaProbe.put(a, MediaProbe.Info(5.0, 0.0, 25.0))
        assertEquals(listOf("A" to a), MediaProbe.todo(listOf("A" to a), inFlight) { proxy })
        inFlight.clear()
        MediaProbe.put(proxy, MediaProbe.Info(5.0, 0.0, 25.0))
        assertEquals(emptyList<Pair<String, Uri>>(), MediaProbe.todo(listOf("A" to a), inFlight) { proxy })
    }
}
