package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.StopGate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 523 (review of 522): the video chain's reads and their jobs' stops. A read whose stop is pending or not confirmed holds
 * every new read back – at most the wait, then refused (the export gets an error, never an endless wait); a failed stop
 * (cancel threw) is never confirmed; a stop confirmed late lets the reads go on again.
 */
class StopGateTest {
    private fun refused(g: StopGate, id: Int, waitMs: Long): Boolean = try { g.enter(id, waitMs); false } catch (e: StopGate.Unstopped) { true }

    @Test fun aClearGateLetsReadsThrough() {
        val g = StopGate()
        g.enter(1, 0)
        g.enter(2, 0)
        assertFalse(g.closed())
    }

    @Test fun aReadWaitsForTheStopBeforeItAndStartsOnlyAfterIt() {
        val g = StopGate()
        g.stopping(1)
        val stoppedAt = AtomicLong(-1)
        val enteredAt = AtomicLong(-1)
        val entered = CountDownLatch(1)
        Thread { g.enter(2, 5_000); enteredAt.set(System.nanoTime()); entered.countDown() }.start()
        // still held while the stop is pending
        assertFalse(entered.await(200, TimeUnit.MILLISECONDS))
        stoppedAt.set(System.nanoTime())
        g.stopped(1)
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        assertTrue("the next read began after the stop was confirmed", enteredAt.get() >= stoppedAt.get())
    }

    @Test fun aStopNotConfirmedRefusesWithinTheWaitAndALateConfirmationReopens() {
        val g = StopGate()
        val reopened = AtomicInteger()
        g.onReopened { reopened.incrementAndGet() }
        g.stopping(1)
        // the read gave up waiting for its stop: still unconfirmed
        assertTrue(g.late(1, "not stopped within 5000 ms"))
        val t0 = System.nanoTime()
        assertTrue("refused", refused(g, 2, 150))
        val waited = (System.nanoTime() - t0) / 1_000_000
        assertTrue("waited the limit, not forever ($waited ms)", waited in 140..2_000)
        assertTrue(g.describe().contains("not stopped within"))
        assertEquals(0, reopened.get())
        // the stop comes late and is done: reads go on, the listeners are told once
        g.stopped(1)
        assertFalse(g.closed())
        assertEquals(1, reopened.get())
        g.enter(3, 0)
    }

    @Test fun aFailedCancelNeverReleases() {
        val g = StopGate()
        val reopened = AtomicInteger()
        g.onReopened { reopened.incrementAndGet() }
        g.stopping(1)
        g.failed(1, "cancel: IllegalStateException")
        assertTrue(refused(g, 2, 50))
        // another read's stop confirmed: the failed one still holds
        g.stopping(3)
        g.stopped(3)
        assertTrue(g.closed())
        assertTrue(refused(g, 4, 50))
        assertEquals(0, reopened.get())
        assertTrue(g.describe().contains("not stopped: cancel"))
    }

    @Test fun aStopConfirmedJustBeforeTheReadGaveUpHoldsNothing() {
        val g = StopGate()
        g.stopping(1)
        g.stopped(1)
        // the read's wait ran out as the stop came: nothing to hold, no frame lost for it
        assertFalse(g.late(1, "not stopped within 5000 ms"))
        assertFalse(g.closed())
        g.enter(2, 0)
    }

    @Test fun aRefusedReadStartsNothingAndTheGateStaysAsItWas() {
        val g = StopGate()
        g.stopping(1)
        g.late(1, "not stopped within 5000 ms")
        val before = g.describe()
        assertTrue(refused(g, 2, 10))
        assertEquals("the refused read left no mark", before, g.describe())
        try { g.enter(3, 10); fail() } catch (e: StopGate.Unstopped) { assertTrue(e.message!!.contains("read 1")) }
    }

    /**
     * Review of 523: a read let through ([StopGate.enter]) whose job is started later, on another thread (the main thread,
     * as [se.gendut.klipp.engine.VideoStill.grabFrame] does). [read] is that read: it passes the gate, posts its start to
     * [main] and waits for the start's decision; the start starts a "job" ([jobs]) only through [StopGate.startIfClear].
     * Returns the read's rounds at the gate; throws [StopGate.Unstopped] when refused.
     */
    private fun read(g: StopGate, id: Int, main: java.util.concurrent.ExecutorService, jobs: AtomicInteger, waitMs: Long,
                     passed: CountDownLatch? = null, hold: CountDownLatch? = null): Int {
        var rounds = 0
        g.admit(id, waitMs) {
            rounds++
            passed?.countDown()
            val decided = CountDownLatch(1)
            var began = false
            main.execute {
                if (rounds == 1) hold?.await(5, TimeUnit.SECONDS)
                began = g.startIfClear(id) { jobs.incrementAndGet() }
                decided.countDown()
            }
            assertTrue(decided.await(5, TimeUnit.SECONDS))
            began
        }
        return rounds
    }

    @Test fun aStopBetweenAReadsPassageAndItsStartStartsNoJob() {
        val g = StopGate()
        val main = java.util.concurrent.Executors.newSingleThreadExecutor()
        val jobs = AtomicInteger()
        val passed = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val outcome = java.util.concurrent.atomic.AtomicReference<Any>()
        // B passes the gate while it is clear; its start is held between the passage and the job's start
        val b = Thread { outcome.set(runCatching { read(g, 2, main, jobs, 300, passed, hold) }.let { it.getOrNull() ?: it.exceptionOrNull() }) }
        b.start()
        assertTrue(passed.await(2, TimeUnit.SECONDS))
        // A's wait ends: its stop is pending, then not confirmed in time
        g.stopping(1)
        assertTrue(g.late(1, "not stopped within 5000 ms"))
        // B's start goes on: no new job beside A's unconfirmed one – B goes back to the gate and is refused
        hold.countDown()
        b.join(5_000)
        assertEquals("no job was started", 0, jobs.get())
        val e = outcome.get()
        assertTrue("B refused, was $e", e is StopGate.Unstopped)
        assertTrue((e as StopGate.Unstopped).message!!.contains("read 1"))
        // A's stop is confirmed late: reads start again
        g.stopped(1)
        assertEquals(1, read(g, 3, main, jobs, 300))
        assertEquals(1, jobs.get())
        main.shutdown()
    }

    @Test fun aReadSentBackByAStopStartsOnceTheStopIsConfirmed() {
        val g = StopGate()
        val main = java.util.concurrent.Executors.newSingleThreadExecutor()
        val jobs = AtomicInteger()
        val passed = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val rounds = AtomicInteger(-1)
        val b = Thread { rounds.set(read(g, 2, main, jobs, 5_000, passed, hold)) }
        b.start()
        assertTrue(passed.await(2, TimeUnit.SECONDS))
        g.stopping(1)
        hold.countDown()
        // B's start found A's stop pending: nothing started, B waits at the gate
        Thread.sleep(200)
        assertEquals(0, jobs.get())
        assertTrue(b.isAlive)
        g.stopped(1)
        b.join(5_000)
        assertEquals("started in its second round, after the stop", 2, rounds.get())
        assertEquals(1, jobs.get())
        main.shutdown()
    }

    @Test fun aStopMarkedWhileAJobStartsWaitsUntilTheStartIsDone() {
        val g = StopGate()
        val inStart = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val order = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val starter = Thread {
            g.startIfClear(2) { inStart.countDown(); finish.await(5, TimeUnit.SECONDS); order += "job started" }
        }
        starter.start()
        assertTrue(inStart.await(2, TimeUnit.SECONDS))
        // A's stop is marked while B's job is being started: it lands after the start, never between decision and start
        val stopper = Thread { g.stopping(1); order += "stop marked" }
        stopper.start()
        Thread.sleep(150)
        assertTrue("the stop waited for the start", order.isEmpty())
        finish.countDown()
        starter.join(2_000); stopper.join(2_000)
        assertEquals(listOf("job started", "stop marked"), order.toList())
        // and a start after the mark starts nothing
        assertFalse(g.startIfClear(3) { order += "second job" })
        assertEquals(2, order.size)
    }

    @Test fun aReadSentBackEveryRoundIsRefusedAfterTheRounds() {
        val g = StopGate()
        var rounds = 0
        try {
            g.admit(2, 1_000) {
                rounds++
                // a stop comes (and is confirmed right after) between each passage and the start
                g.stopping(10 + rounds)
                val began = g.startIfClear(2) { fail("no job beside a pending stop") }
                g.stopped(10 + rounds)
                began
            }
            fail("refused")
        } catch (e: StopGate.Unstopped) {
            assertTrue(e.message!!.contains("${StopGate.START_ROUNDS} times"))
        }
        assertEquals(StopGate.START_ROUNDS, rounds)
        assertFalse(g.closed())
    }
}
