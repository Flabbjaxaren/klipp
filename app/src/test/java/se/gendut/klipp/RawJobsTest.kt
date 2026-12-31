package se.gendut.klipp

import android.net.Uri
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
import se.gendut.klipp.engine.McrawConvert
import se.gendut.klipp.engine.RawJobs
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong

/**
 * A15-F19, the review's point 3: a RAW develop whose ending hangs in a call that never returns (a codec's stop() or
 * release(), a muxer's, a native close). The develop gets a final state within a bound ("stuck", the call named); the
 * thread is left in the call with everything it holds – nothing is let go under it, nothing twice; the next develop
 * runs; with RawJobs.MAX_STUCK develops stuck, new ones are refused with a message, so stuck threads don't pile up.
 * A timeout is never taken for the call having stopped: should it return after all, the thread lets its things go
 * itself and publishes nothing, and only then stops counting.
 *
 * The fakes stand for what a develop holds at its end, let go in the develop's order by McrawConvert.letGo.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawJobsTest {
    /** What was called on the fakes, in order – and every call on one already let go (must stay empty). */
    private class Calls {
        val stopStartedNs = AtomicLong()
        val log = CopyOnWriteArrayList<String>()
        val afterGone = CopyOnWriteArrayList<String>()
        private val gone = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun call(name: String, op: String) {
            if (name == "encoder" && op == "stop") stopStartedNs.compareAndSet(0L, System.nanoTime())
            if (name in gone) afterGone += "$name.$op"
            log += "$name.$op"
            if (op == "release" || op == "close") gone += name
        }
    }

    /** A develop's end as McrawConvert lets it go: the encoder (stop, release), the surface, the muxer, the file, the source. */
    private fun ending(c: Calls, stop: () -> Unit = {}): List<McrawConvert.Open> = listOf(
        McrawConvert.Open("video encoder", { c.call("encoder", "stop"); stop() }, { c.call("encoder", "release") }),
        McrawConvert.Open("encoder surface", null) { c.call("surface", "release") },
        McrawConvert.Open("muxer", { c.call("muxer", "stop") }, { c.call("muxer", "release") }),
        McrawConvert.Open("output file", null) { c.call("fd", "close") },
        McrawConvert.Open("RAW source", null) { c.call("source", "close") },
    )

    private val held = CopyOnWriteArrayList<CountDownLatch>()

    @Before fun setUp() {
        RawJobs.resetForTest()
        RawJobs.stepMs = 400; RawJobs.callMs = 300; RawJobs.graceMs = 300; RawJobs.tickMs = 20
    }

    @After fun tearDown() {
        // the hanging fakes let go, the threads end
        held.forEach { it.countDown() }
        val until = System.currentTimeMillis() + 5_000
        while (RawJobs.stuckThreads > 0 && System.currentTimeMillis() < until) Thread.sleep(10)
        RawJobs.resetForTest()
    }

    private fun waitFor(ms: Long = 5_000, what: () -> Boolean): Boolean {
        val until = System.currentTimeMillis() + ms
        while (!what() && System.currentTimeMillis() < until) Thread.sleep(10)
        return what()
    }

    /** A develop whose encoder's stop() never returns (until [latch]); [published] set when it puts its result in place. */
    private fun stuckDevelop(c: Calls, latch: CountDownLatch, published: java.util.concurrent.atomic.AtomicBoolean? = null,
                             told: java.util.concurrent.atomic.AtomicBoolean? = null, name: String = "develop"): RawJobs.Ended<String> =
        RawJobs.run(name) { job ->
            // (its readers and sound: told to stop when it is given up on – a signal, nothing closed)
            job.onAbandon { told?.set(true) }
            job.step("frames")
            McrawConvert.letGo(job, ending(c) { latch.await() })
            if (job.publish()) { published?.set(true); "developed" } else "given up"
        }

    @Test(timeout = 20_000) fun aStopThatNeverReturnsEndsTheDevelopAsStuckAndLetsNothingGoUnderIt() {
        val c = Calls()
        val latch = CountDownLatch(1).also { held += it }
        val published = java.util.concurrent.atomic.AtomicBoolean(false)
        val told = java.util.concurrent.atomic.AtomicBoolean(false)
        // A watcher from another develop can log its return after leaving the stuck set.
        val name = "develop-" + System.identityHashCode(c)
        val prefix = "RAW develop $name: "
        val notes = CopyOnWriteArrayList<String>()
        val returnLogged = CountDownLatch(1)
        val noteStart = AtomicLong()
        val noteEnd = AtomicLong()
        val original = RawJobs.note
        try {
            RawJobs.note = { message ->
                if (!message.startsWith(prefix)) original(message)
                else {
                    val first = noteStart.compareAndSet(0L, System.nanoTime())
                    original(message)
                    if (first) noteEnd.set(System.nanoTime())
                    notes += message.removePrefix(prefix)
                    if ("returned after" in message) returnLogged.countDown()
                }
            }
            val ended = stuckDevelop(c, latch, published, told, name)
            // The call budget starts at stop(), after the worker starts and the fake resources are built.
            val returnedNs = System.nanoTime()
            val startNs = c.stopStartedNs.get()
            assertTrue("encoder.stop was entered", startNs != 0L)
            val took = (returnedNs - startNs) / 1_000_000L
            // a final state within its bound: the call's time and a tick or two
            assertTrue("stuck: $ended", ended is RawJobs.Ended.Stuck)
            assertEquals("video encoder: stop()", (ended as RawJobs.Ended.Stuck).what)
            val before = (noteStart.get() - startNs) / 1_000_000L
            val logging = (noteEnd.get() - noteStart.get()) / 1_000_000L
            val after = (returnedNs - noteEnd.get()) / 1_000_000L
            assertTrue("within the bound ($took ms: before log $before, logging $logging, after $after)", took < RawJobs.callMs + 1_000)
            assertTrue(notes.single().startsWith("stuck in video encoder: stop() "))
            assertTrue(notes.single().endsWith("(1 stuck)"))
            // its readers and sound told to stop
            assertTrue(told.get())
            // counted: one develop, one thread
            assertEquals(1, RawJobs.stuckJobs)
            assertEquals(1, RawJobs.stuckThreads)
            // nothing let go under the hanging stop – not the encoder, not the surface, the muxer, its file or the source
            Thread.sleep(200)
            assertEquals(listOf("encoder.stop"), c.log.toList())
            // the result as the develop gives it (McrawConvert.stuckResult): not developed, the call named, not the file's fault
            val r = McrawConvert.stuckResult(ended.what)
            assertNull(r.uri)
            assertTrue(r.codecStuck)
            assertFalse(r.unreadable)
            assertTrue(r.summary, r.summary.contains("video encoder: stop()"))

            // the stop returns after all: the thread lets go of its own things, each once and in order, and publishes nothing
            latch.countDown()
            assertTrue("late return logged", returnLogged.await(5, java.util.concurrent.TimeUnit.SECONDS))
            assertEquals(2, notes.size)
            assertTrue(notes.last().startsWith("video encoder: stop() returned after "))
            assertTrue(notes.last().endsWith("what it held is let go by its own thread"))
            assertTrue(waitFor { RawJobs.stuckThreads == 0 })
            assertEquals(listOf("encoder.stop", "encoder.release", "surface.release", "muxer.stop", "muxer.release", "fd.close", "source.close"), c.log.toList())
            assertEquals("nothing called after it was let go", emptyList<String>(), c.afterGone.toList())
            assertFalse("a develop given up on publishes nothing", published.get())
            assertEquals(0, RawJobs.stuckJobs)
        } finally {
            RawJobs.note = original
        }
    }

    @Test(timeout = 20_000) fun theBlockedCallUsesItsOwnDeadlineRatherThanTheLongerFrameBudget() {
        val oldClock = RawJobs.now
        val base = 10_000L
        val clock = AtomicLong(base)
        val release = CountDownLatch(1).also { held += it }
        val returned = CountDownLatch(1)
        val deadline = AtomicLong()
        RawJobs.now = { clock.get() }
        try {
            val result = RawJobs.run("develop") { job ->
                try {
                    job.call("encoder.stop") {
                        deadline.set(job.deadline)
                        clock.set(base + RawJobs.callMs + 1)
                        release.await()
                    }
                } finally {
                    returned.countDown()
                }
            }
            assertEquals(base + RawJobs.callMs, deadline.get())
            assertTrue(result is RawJobs.Ended.Stuck)
            assertEquals("encoder.stop", (result as RawJobs.Ended.Stuck).what)
            assertEquals(base + RawJobs.callMs + 1, RawJobs.stuckNow().single().since)
        } finally {
            release.countDown()
            try {
                assertTrue(returned.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(waitFor { RawJobs.stuckThreads == 0 })
            } finally {
                RawJobs.now = oldClock
            }
        }
    }

    @Test(timeout = 20_000) fun aStopThatThrowsStillReleasesAndTheDevelopEnds() {
        val c = Calls()
        val ended = RawJobs.run("develop") { job ->
            val errors = McrawConvert.letGo(job, ending(c) { error("stop() in the codec's error state") })
            if (job.publish()) "developed, ${errors.size} error" else "given up"
        }
        assertTrue(ended is RawJobs.Ended.Done)
        assertEquals("developed, 1 error", (ended as RawJobs.Ended.Done).value)
        assertEquals(listOf("encoder.stop", "encoder.release", "surface.release", "muxer.stop", "muxer.release", "fd.close", "source.close"), c.log.toList())
        assertEquals(0, RawJobs.stuckThreads)
    }

    @Test(timeout = 30_000) fun theNextDevelopRunsAndBeyondTheLimitNewOnesAreRefused() {
        // one stuck: the next one still runs
        assertTrue(stuckDevelop(Calls(), CountDownLatch(1).also { held += it }) is RawJobs.Ended.Stuck)
        assertNull(RawJobs.refusal())
        val next = RawJobs.run("develop") { job -> McrawConvert.letGo(job, ending(Calls())); "developed" }
        assertEquals("developed", (next as RawJobs.Ended.Done).value)
        // a second stuck one: the limit
        assertTrue(stuckDevelop(Calls(), CountDownLatch(1).also { held += it }) is RawJobs.Ended.Stuck)
        assertEquals(RawJobs.MAX_STUCK, RawJobs.stuckJobs)
        val refusal = RawJobs.refusal()
        assertNotNull(refusal)
        assertEquals("en tidigare framkallning har fastnat i telefonens kodare – starta om Klipp innan du framkallar mer RAW-video", refusal)
        // a develop asked now is refused at once – no thread started, the stuck ones don't grow
        val threadsBefore = rawThreads()
        val t0 = System.currentTimeMillis()
        val r = McrawConvert.convert(RuntimeEnvironment.getApplication(), Uri.parse("file:///raw/take.mcraw"), java.io.File("/nonexistent/x.mp4"), 800) {}
        assertTrue(System.currentTimeMillis() - t0 < 1_000)
        assertNull(r.uri)
        assertTrue(r.codecStuck)
        assertEquals(refusal, r.summary)
        assertEquals(threadsBefore, rawThreads())
        assertEquals(RawJobs.MAX_STUCK, RawJobs.stuckThreads)
        // one of them returns: develops may run again
        held.first().countDown()
        assertTrue(waitFor { RawJobs.refusal() == null })
    }

    /** The develop's threads (its own, readers and sound are named apart) alive now. */
    private fun rawThreads() = Thread.getAllStackTraces().keys.count { it.isAlive && it.name.startsWith("raw-develop-") }

    /**
     * A thread the develop started beside it (a reader in a native read, the sound in its codec's stop) that doesn't end
     * when told: after its grace it counts as stuck, until it ends – the develop's own result is not held up by it.
     */
    @Test(timeout = 20_000) fun aHelperStillInANativeCallAfterItsGraceCountsAsStuck() {
        val latch = CountDownLatch(1).also { held += it }
        val reader = Thread { latch.await() }.apply { isDaemon = true; start() }
        val ended = RawJobs.run("develop") { job -> RawJobs.linger(job, reader, "a frame reader (native read)"); "developed" }
        assertEquals("developed", (ended as RawJobs.Ended.Done).value)
        assertEquals(0, RawJobs.stuckThreads)
        assertTrue("counted after its grace", waitFor { RawJobs.stuckThreads == 1 })
        assertEquals("a frame reader (native read)", RawJobs.stuckNow().single().what)
        latch.countDown()
        assertTrue(waitFor { RawJobs.stuckThreads == 0 })
    }

    /**
     * A step (not an ending call) that never comes to its end – a swap into the encoder's surface that blocks, a native
     * read: stuck with the step's own name; a step that keeps moving (a long develop) is never stuck.
     */
    @Test(timeout = 20_000) fun aStepThatHangsIsStuckOneThatMovesOnIsNot() {
        val latch = CountDownLatch(1).also { held += it }
        val hung = RawJobs.run("develop") { job -> job.step("frame 7 of 9: drawing it into the encoder's surface (eglSwapBuffers)"); latch.await(); "late" }
        assertEquals("frame 7 of 9: drawing it into the encoder's surface (eglSwapBuffers)", (hung as RawJobs.Ended.Stuck).what)
        // longer than a step's time in all, but each step in time
        val long = RawJobs.run("develop") { job ->
            repeat(10) { k -> job.step("frame $k"); Thread.sleep(RawJobs.stepMs / 4) }
            "developed"
        }
        assertEquals("developed", (long as RawJobs.Ended.Done).value)
    }

    /** A develop's own error comes to its caller as it is (not as stuck). */
    @Test(timeout = 20_000) fun aDevelopsErrorIsThrownToItsCaller() {
        val e = runCatching { RawJobs.run<String>("develop") { error("the encoder stopped after 3 of 9 frames") } }.exceptionOrNull()
        assertTrue(e is IllegalStateException)
        assertEquals(0, RawJobs.stuckThreads)
    }
}
