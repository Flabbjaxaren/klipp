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
}
