package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ScrubHandoff
import se.gendut.klipp.engine.ScrubHandoff.Phase
import se.gendut.klipp.engine.ScrubHandoff.Policy
import se.gendut.klipp.engine.ScrubHandoff.Policy.Action

/**
 * F26: the scrub's still goes only once this seek's frame was handed to the screen – driven here as the player would,
 * with its events and the clock passed in (ScrubHandoff is pure).
 */
class ScrubHandoffTest {
    private val frame = 33_333L // 30 fps
    private val pickWait = 6_500L
    private val a = 2_000_000L // 2.0 s
    private val b = 5_000_000L // 5.0 s

    private fun ScrubHandoff.seekPaused(target: Long, gen: Int, now: Long = 0L): Int =
        begin(target, frame, paused = true, nowMs = now, pickWaitMs = pickWait).also { pickStarted(gen, target, now) }

    /** 1: seek A, then seek B – A's late pick result and A's frame don't end B's wait. */
    @Test fun aLateFrameOfAnEarlierSeekDoesNotEndTheWait() {
        val h = ScrubHandoff()
        val ra = h.seekPaused(a, gen = 1)
        val rb = h.seekPaused(b, gen = 2, now = 10)
        assertTrue(rb != ra)
        h.pickFound(1, 20)
        assertEquals(Phase.PICKING, h.phase)
        assertFalse(h.released(a))
        assertFalse(h.renderedFirst())
        assertEquals(Phase.PICKING, h.phase)
        // B's own
        h.pickFound(2, 30)
        assertEquals(Phase.FOUND, h.phase)
        assertTrue(h.released(b))
        assertEquals(ScrubHandoff.View(rb, Phase.CONFIRMED), h.view)
        // and with plain seeks: A's frame lies outside B's place
        val c = ScrubHandoff()
        c.begin(a, frame, paused = false, nowMs = 0, pickWaitMs = pickWait)
        c.begin(b, frame, paused = false, nowMs = 5, pickWaitMs = pickWait)
        assertFalse(c.released(a))
        assertEquals(Phase.SEEKING, c.phase)
    }

    /** 2: READY with no frame for the seek is no receipt – at the deadline the request is unconfirmed, not confirmed. */
    @Test fun readyIsNoReceipt() {
        val h = ScrubHandoff()
        h.begin(a, frame, paused = false, nowMs = 0, pickWaitMs = pickWait)
        h.ready()
        assertEquals(Phase.SEEKING, h.phase)
        assertFalse(h.tick(ScrubHandoff.SEEK_MS - 1))
        assertTrue(h.tick(ScrubHandoff.SEEK_MS))
        assertEquals(Phase.UNCONFIRMED, h.phase)
    }

    /** 3: the pick with the request's generation finds its frame, then the frame is handed to the screen. */
    @Test fun aPickWithTheRightGenerationConfirms() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, gen = 7)
        // nothing released before the pick has its frame counts (frames before the seek's flush)
        assertFalse(h.released(a))
        h.pickFound(7, 100)
        assertEquals("found in the chain is not on the screen yet", Phase.FOUND, h.phase)
        assertTrue(h.listening)
        assertTrue(h.released(a + 1_000))
        assertEquals(ScrubHandoff.View(r, Phase.CONFIRMED), h.view)
        assertNull(h.deadline())
        // the renderer's first frame after the found one counts the same
        val g = ScrubHandoff()
        g.seekPaused(a, gen = 8)
        g.pickFound(8, 1)
        assertTrue(g.renderedFirst())
    }

    /** 4: the pick gives up and seeks plainly; the fallback's frame comes later and confirms (only one at the place). */
    @Test fun aFallbackFrameThatComesLaterConfirms() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 3)
        h.pickFailed(3, 2_000)
        assertEquals(Phase.SEEKING, h.phase)
        assertEquals(2_000 + ScrubHandoff.SEEK_MS, h.deadline())
        assertFalse("the first frame after the seek isn't proof (renderer)", h.renderedFirst())
        assertFalse("another place's frame", h.released(a - 5 * frame))
        // a plain seek's first frame at or after its position can be the next slot's: not this place's picture (measured
        // on the OnePlus at an edit point: the next clip's second frame)
        assertFalse("the next slot's frame", h.released(a + frame))
        assertEquals(Phase.SEEKING, h.phase)
        assertTrue("the slot's own frame (a millisecond's read-ahead)", h.released(a + 1_000))
        assertEquals(Phase.CONFIRMED, h.phase)
    }

    /** 5: the fallback times out without a frame: unconfirmed (the still stays); a frame that still comes confirms. */
    @Test fun aFallbackThatTimesOutIsUnconfirmed() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 4)
        h.pickFailed(4, 1_000)
        assertTrue(h.tick(1_000 + ScrubHandoff.SEEK_MS))
        assertEquals(Phase.UNCONFIRMED, h.phase)
        assertEquals(Action.SEEK_AGAIN, Policy.next(h.phase, soughtAgain = false))
        assertEquals("never a loop: after the second seek the still stays", Action.KEEP_STILL, Policy.next(h.phase, soughtAgain = true))
        assertFalse(h.released(b))
        assertTrue("late, but this seek's frame", h.released(a))
        assertEquals(Action.DROP_STILL, Policy.next(h.phase, soughtAgain = true))
    }

    /** 6: a new seek ends the wait in progress (its id moves on) – the old wait can tell and stops. */
    @Test fun aNewSeekEndsTheWaitInProgress() {
        val h = ScrubHandoff()
        val ra = h.seekPaused(a, gen = 1)
        h.pickFound(1, 5)
        val rb = h.seekPaused(b, gen = 2, now = 6)
        assertTrue(h.view.request != ra)
        assertEquals(ScrubHandoff.View(rb, Phase.PICKING), h.view)
        // a seek elsewhere that isn't the scrub's (its pick at another place) calls the request off
        h.pickStarted(3, a, 10)
        assertEquals(Phase.CANCELLED, h.phase)
    }

    /** 7: play, another project or the view closing while it waits: called off, nothing waits or confirms after. */
    @Test fun playProjectSwitchOrClosingLeaveNothingWaiting() {
        for (phaseBefore in listOf("picking", "found", "seeking", "unconfirmed")) {
            val h = ScrubHandoff()
            h.seekPaused(a, gen = 1)
            when (phaseBefore) {
                "found" -> h.pickFound(1, 1)
                "seeking" -> h.pickFailed(1, 1)
                "unconfirmed" -> h.tick(pickWait)
            }
            h.cancel()
            assertEquals(phaseBefore, Phase.CANCELLED, h.phase)
            assertFalse(h.listening)
            assertNull(h.deadline())
            assertFalse(h.released(a))
            assertFalse(h.renderedFirst())
            assertFalse(h.tick(Long.MAX_VALUE))
            assertEquals(Action.END, Policy.next(h.phase, soughtAgain = false))
        }
    }

    /** The player choosing the same place again (rebuilds) restarts the wait – a bounded number of times. */
    @Test fun repicksOfThePlaceAreBounded() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 1)
        var now = 0L
        repeat(ScrubHandoff.MAX_REPICKS) { i ->
            now += 1_000
            h.pickStarted(10 + i, a, now)
            assertEquals(now + pickWait, h.deadline())
        }
        val last = h.deadline()
        h.pickStarted(99, a, now + 1_000)
        assertEquals("no longer moved", last, h.deadline())
        // the older pick's result no longer counts
        h.pickFound(12, now + 1_100)
        assertEquals(Phase.PICKING, h.phase)
        h.pickFound(99, now + 1_200)
        assertEquals(Phase.FOUND, h.phase)
    }
}
