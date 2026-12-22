package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.BufferingWatch.Action.*

class BufferingWatchTest {
    /** Polls every 50 ms from [from] (exclusive) until something is done: when and what. */
    private fun BufferingWatch.until(from: Long, pos: Long, ready: Boolean = false, limit: Long = 20_000, buffered: (Long) -> Long = { 0 }): Pair<Long, BufferingWatch.Action> {
        var t = from
        while (t < from + limit) {
            t += 50
            val a = poll(t, pos, ready, !ready, ready, buffered(t))
            if (a != WAIT) return t to a
        }
        return t to WAIT
    }
    /** Plays on for [ms] from [from] at [pos]. */
    private fun BufferingWatch.play(from: Long, pos: Long, ms: Long) {
        for (d in 0..ms step 50) assertEquals(WAIT, poll(from + d, pos + d, true, false, true))
    }

    @Test fun aStallGetsASeekThenARebuildThenAStop() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        val (t1, a1) = w.until(3000, 3000)
        assertEquals(NUDGE, a1); assertEquals(3350, t1)
        val (t2, a2) = w.until(t1, 3040)
        assertEquals(REBUILD, a2); assertEquals(1600, t2 - t1)
        val (t3, a3) = w.until(t2, 3040)
        assertEquals(STOP, a3); assertEquals(5050, t3 - t2)
    }

    /** Stalling again at once after each seek must not step through the project. */
    @Test fun onlyStablePlaybackGivesTheSeekBack() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        assertEquals(NUDGE, w.until(3000, 3000).second)
        w.play(4000, 3040, 1500)
        assertEquals(REBUILD, w.until(5500, 4540).second)
        w.play(8000, 4540, 2500)
        assertEquals(NUDGE, w.until(10_500, 7040).second)
    }

    /** The composition player never says it loads: the buffered position growing does. */
    @Test fun slowLoadingIsNotAStall() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        assertEquals(WAIT, w.until(3000, 3000, limit = 5000) { it / 200 }.second)
        // and once nothing comes any more, it is one
        assertEquals(NUDGE, w.until(8000, 3000) { 40 }.second)
    }

    /** 4K with 8 s between keyframes: the decoder works its way there for seconds – not a stall; standing still, or for ever, is. */
    @Test fun aDecoderAtWorkIsNotAStall() {
        fun BufferingWatch.run(from: Long, until: Long, work: (Long) -> Long): Pair<Long, BufferingWatch.Action> {
            var t = from
            while (t < until) { t += 50; val a = poll(t, 3000, false, true, false, 0, 0, work(t)); if (a != WAIT) return t to a }
            return t to WAIT
        }
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        assertEquals(WAIT, w.run(3000, 8000) { it / 50 }.second)
        assertEquals(NUDGE, w.run(8000, 12_000) { 160 }.second)
        val u = BufferingWatch()
        u.play(0, 0, 3000)
        val (t, a) = u.run(3000, 30_000) { it / 50 }
        assertEquals(NUDGE, a); assertTrue("$t", t in 13_000L..14_000L)
    }

    /** After a seek the decoder starts from the keyframe before: more time before it counts as stuck. */
    @Test fun aSeekWhilePlayingGetsTime() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        val (t, a) = w.until(3000, 20_000)
        assertEquals(NUDGE, a); assertEquals(4600, t)
    }

    /** Ready, "playing" and standing still: a seek on never helped there. */
    @Test fun aReadyPlayerStandingStillIsRebuilt() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        val (t, a) = w.until(3000, 3000, ready = true)
        assertEquals(REBUILD, a); assertEquals(6050, t)
        assertEquals(STOP, w.until(t, 3000).second)
    }

    @Test fun waitingForTheMixOrSuppressedIsNotAStall() {
        val w = BufferingWatch()
        repeat(100) { assertEquals(WAIT, w.poll(100L * it, 4267, false, false)) }
        repeat(30) { assertEquals(WAIT, w.poll(20_000 + it * 400L, 4267, false, it % 2 == 0)) }
    }

    @Test fun oneTickAfterARebuildIsNotARecovery() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        val (t, _) = w.until(3000, 3000, ready = true)
        assertEquals(WAIT, w.poll(t + 100, 3100, true, false, true))
        assertEquals(STOP, w.until(t + 100, 3100, ready = true).second)
    }

    /** At the timeline's end there is no room for the seek: the rebuild made instead is the one there is. */
    @Test fun aRebuildInPlaceOfTheSeekIsTheOnlyOne() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        val (t, a) = w.until(3000, 3000)
        assertEquals(NUDGE, a); w.rebuilt()
        assertEquals(STOP, w.until(t, 3000).second)
    }

    /** A short seek ahead looks like playing on by its position: it is counted. */
    @Test fun aShortSeekGetsTimeToo() {
        val w = BufferingWatch()
        w.play(0, 0, 3000)
        var t = 3000L
        while (w.poll(t, 3400, false, true, seeks = 1) == WAIT) t += 50
        assertEquals(4550, t)
    }

    @Test fun theSeekOnNeverLandsRightBeforeAnEdge() {
        val edges = doubleArrayOf(2.0, 4.0)
        assertEquals(1.54, CutSeek.stallTarget(1.5, 0.04, edges), 1e-9)
        assertEquals(2.0, CutSeek.stallTarget(1.85, 0.04, edges), 1e-9)
        assertEquals(2.01, CutSeek.stallTarget(1.97, 0.04, edges), 1e-9)
        assertEquals(2.04, CutSeek.stallTarget(2.0, 0.04, edges), 1e-9)
    }
}
