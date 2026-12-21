package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.BufferingWatch.Action.*

class BufferingWatchTest {
    @Test fun startupStallAtZeroGetsOneRebuildEvenIfTheNewPlayerSeeks() {
        val watch = BufferingWatch()
        assertEquals(WAIT, watch.poll(0, 0, false, true))
        assertEquals(WAIT, watch.poll(50, 0, false, true))
        assertEquals(WAIT, watch.poll(549, 0, false, true))
        assertEquals(REBUILD, watch.poll(550, 0, false, true))
        assertEquals(WAIT, watch.poll(650, 1, false, false))
        assertEquals(WAIT, watch.poll(700, 0, false, true))
        assertEquals(WAIT, watch.poll(750, 0, false, true))
        assertEquals(WAIT, watch.poll(5749, 0, false, true))
        assertEquals(STOP, watch.poll(5750, 0, false, true))
    }

    @Test fun loadingAndWaitingForMixDoNotCount() {
        val watch = BufferingWatch()
        repeat(30) {
            assertEquals(WAIT, watch.poll(it * 400L, 4267, false, it % 2 == 0))
        }
    }

    @Test fun playbackProgressGivesANewStallItsOwnRetry() {
        val watch = BufferingWatch()
        for (start in listOf(0L, 5000L)) {
            if (start > 0) for (ms in 1000L..4900L step 100L)
                assertEquals(WAIT, watch.poll(ms, ms, true, false))
            assertEquals(WAIT, watch.poll(start, start, true, false))
            assertEquals(WAIT, watch.poll(start + 50, start, false, true))
            assertEquals(REBUILD, watch.poll(start + 550, start, false, true))
        }
    }

    @Test fun readyUsesWallTimeAndSharesTheRetryWithBuffering() {
        for (tick in listOf(8L, 16L, 100L)) {
            val w = BufferingWatch()
            w.poll(0, 40, true, false, true)
            for (ms in 1L until 3001L step tick)
                assertEquals(WAIT, w.poll(ms, 40, true, false, true))
            assertEquals(REBUILD, w.poll(3001, 40, true, false, true))
            assertEquals(WAIT, w.poll(3100, 40, false, true))
            assertEquals(STOP, w.poll(8100, 40, false, true))
        }
    }

    @Test fun movingAndSuppressedPlayersDoNotRestart() {
        val w = BufferingWatch()
        repeat(100) {
            assertEquals(WAIT, w.poll(100L * it, 100L * it, true, false, true))
            assertEquals(WAIT, w.poll(100L * it + 1, 100L * it, false, false))
        }
    }

    @Test fun oneTickAfterRebuildIsNotARecovery() {
        val w = BufferingWatch()
        w.poll(0, 0, false, true)
        w.poll(100, 0, false, true)
        assertEquals(REBUILD, w.poll(600, 0, false, true))
        w.poll(700, 100, true, false, true)
        w.poll(800, 100, true, false, true)
        assertEquals(WAIT, w.poll(3900, 100, true, false, true))
        assertEquals(STOP, w.poll(5800, 100, true, false, true))
    }
}
