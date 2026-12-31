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
 * with its events, the request and composition taken when a frame is reported, and the clocks passed in (ScrubHandoff
 * is pure).
 */
class ScrubHandoffTest {
    private val frame = 33_333L // 30 fps
    private val pickWait = 6_500L
    private val a = 2_000_000L // 2.0 s
    private val b = 5_000_000L // 5.0 s
    private val now = 1_000_000_000L // a nanoTime

    private fun ScrubHandoff.seekPaused(target: Long, gen: Int, at: Long = 0L, comp: Int = 1): Int =
        begin(target, frame, paused = true, nowMs = at, pickWaitMs = pickWait, composition = comp).also { pickStarted(gen, target, at, comp) }

    /**
     * A frame reported now (release at once) for the request and composition current now – and its picture finished by
     * the chain at once (what that alone decides: the tests at the end).
     */
    private fun ScrubHandoff.shown(t: Long, req: Int = request, comp: Int = 1, releaseNs: Long = now) =
        released(req, comp, t, releaseNs, now).also { drawn(req, comp, t, releaseNs, now) }

    /** Seek A, then seek B – A's late pick result and A's frame don't end B's wait (B still choosing). */
    @Test fun aLateFrameOfAnEarlierSeekDoesNotEndTheWait() {
        val h = ScrubHandoff()
        val ra = h.seekPaused(a, gen = 1)
        val rb = h.seekPaused(b, gen = 2, at = 10)
        assertTrue(rb != ra)
        h.pickFound(1, a, 20)
        assertEquals(Phase.PICKING, h.phase)
        assertFalse(h.shown(a, req = ra))
        assertFalse(h.shown(a))
        assertEquals(Phase.PICKING, h.phase)
        h.pickFound(2, b, 30)
        assertEquals(Phase.FOUND, h.phase)
        assertTrue(h.shown(b))
        assertEquals(rb, h.view.request)
        assertEquals(Phase.CONFIRMED, h.phase)
        // plain seeks: A's frame lies outside B's slot
        val c = ScrubHandoff()
        c.begin(a, frame, paused = false, nowMs = 0, pickWaitMs = pickWait)
        c.begin(b, frame, paused = false, nowMs = 5, pickWaitMs = pickWait)
        assertFalse(c.shown(a))
        assertEquals(Phase.SEEKING, c.phase)
    }

    /**
     * Review 3: B has reached FOUND – a frame of older work (A's time) reported for B's request, or a report taken while A
     * was current and delivered after B's FOUND, never confirms B; nor does any frame but the one B's pick found.
     */
    @Test fun afterFoundOnlyTheFoundFrameOfThisRequestConfirms() {
        val h = ScrubHandoff()
        val ra = h.seekPaused(a, gen = 1)
        // a report taken while A was current (queued on the main thread)…
        val queuedForA = Triple(ra, 1, b)
        val rb = h.seekPaused(b, gen = 2, at = 10)
        h.pickFound(2, b, 20)
        assertEquals(Phase.FOUND, h.phase)
        // older work's frame, reported under B: not B's found frame
        assertFalse(h.shown(a, req = rb))
        // …delivered after B's FOUND, even at B's time: not this request's
        assertFalse(h.released(queuedForA.first, queuedForA.second, queuedForA.third, now, now))
        // the next slot's frame, under B: not the one found
        assertFalse(h.shown(b + frame, req = rb))
        assertEquals(Phase.FOUND, h.phase)
        assertTrue(h.shown(b, req = rb))
    }

    /** The same place after a rebuild: frames of the composition before never count for the pick started for the new one. */
    @Test fun aRebuildsOldFramesDoNotCount() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 1, comp = 1)
        // a rebuild: a new composition, the place chosen again
        h.pickStarted(2, a, 100, composition = 2)
        h.pickFound(1, a, 110)
        assertEquals("the pick before's result", Phase.PICKING, h.phase)
        h.pickFound(2, a, 120)
        assertFalse("the old composition's frame", h.shown(a, comp = 1))
        assertTrue(h.shown(a, comp = 2))
    }

    /** A held frame: the pick's frame for the slot lies before it (the export shows the earlier frame there) – that is the receipt. */
    @Test fun aFoundFrameBeforeTheSlotIsTheReceipt() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 5)
        val held = a - 41_708 // a 24 fps frame held into a 30 fps slot
        h.pickFound(5, held, 10)
        assertFalse("the slot's time is not the found frame's", h.shown(a))
        assertTrue(h.shown(held))
    }

    /** The found frame reported before the pick's result reached the main thread: matched when the result comes. */
    @Test fun aFrameReportedBeforeThePicksResultCounts() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 3)
        assertFalse(h.shown(a - 5 * frame))
        assertFalse(h.released(h.request, 1, a, now + 20_000_000, now))
        assertFalse(h.drawn(h.request, 1, a, now + 20_000_000, now + 3_000_000))
        assertEquals(Phase.PICKING, h.phase)
        h.pickFound(3, a, 50)
        assertEquals(Phase.CONFIRMED, h.phase)
        assertEquals(now + 20_000_000 + ScrubHandoff.MARGIN_NS, h.view.dropAtNs)
    }

    /** Review 3: the still goes from the frame's release time on, not from when the report was handled. */
    @Test fun theStillGoesAfterTheReleaseTime() {
        val ahead = 100_000_000L
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 1)
        h.pickFound(1, a, 10)
        assertTrue(h.shown(a, releaseNs = now + ahead))
        assertEquals("a release 100 ms ahead: the still waits for it", now + ahead + ScrubHandoff.MARGIN_NS, h.view.dropAtNs)
        // not known (a redrawn frame), out of reason, or already past: from the report on
        assertEquals(now + ScrubHandoff.MARGIN_NS, ScrubHandoff.dropAt(ScrubHandoff.TIME_UNSET, now))
        assertEquals(now + ScrubHandoff.MARGIN_NS, ScrubHandoff.dropAt(now + 5_000_000_000L, now))
        assertEquals(now + ScrubHandoff.MARGIN_NS, ScrubHandoff.dropAt(now - 50_000_000L, now))
        assertEquals(now + ScrubHandoff.MARGIN_NS, ScrubHandoff.dropAt(0L, now))
    }

    /** READY with no frame for the seek is no receipt – at the deadline the request is unconfirmed, not confirmed. */
    @Test fun readyIsNoReceipt() {
        val h = ScrubHandoff()
        h.begin(a, frame, paused = false, nowMs = 0, pickWaitMs = pickWait)
        h.ready()
        assertEquals(Phase.SEEKING, h.phase)
        assertFalse(h.tick(ScrubHandoff.SEEK_MS - 1))
        assertTrue(h.tick(ScrubHandoff.SEEK_MS))
        assertEquals(Phase.UNCONFIRMED, h.phase)
    }

    /** The pick with the request's generation finds its frame, then that frame is handed to the screen. */
    @Test fun aPickWithTheRightGenerationConfirms() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 7)
        assertFalse(h.shown(a + frame))
        h.pickFound(7, a + 1_000, 100)
        assertEquals("found in the chain is not on the screen yet", Phase.FOUND, h.phase)
        assertTrue(h.listening)
        assertTrue(h.shown(a + 1_000))
        assertEquals(Phase.CONFIRMED, h.phase)
        assertNull(h.deadline())
    }

    /** The pick gives up and seeks plainly; the fallback's frame comes later and confirms – only the slot's own frame. */
    @Test fun aFallbackFrameThatComesLaterConfirms() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 3)
        h.pickFailed(3, 2_000)
        assertEquals(Phase.SEEKING, h.phase)
        assertEquals(2_000 + ScrubHandoff.SEEK_MS, h.deadline())
        assertFalse("another place's frame", h.shown(a - 5 * frame))
        // a plain seek's first frame at or after its position can be the next slot's: not this place's picture (measured
        // on the OnePlus at an edit point: the next clip's second frame)
        assertFalse("the next slot's frame", h.shown(a + frame))
        assertEquals(Phase.SEEKING, h.phase)
        assertTrue("the slot's own frame (a millisecond's read-ahead)", h.shown(a + 1_000))
        assertEquals(Phase.CONFIRMED, h.phase)
    }

    /** The fallback times out without a frame: unconfirmed (the still stays); a frame that still comes confirms. */
    @Test fun aFallbackThatTimesOutIsUnconfirmed() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 4)
        h.pickFailed(4, 1_000)
        assertTrue(h.tick(1_000 + ScrubHandoff.SEEK_MS))
        assertEquals(Phase.UNCONFIRMED, h.phase)
        assertEquals(Action.SEEK_AGAIN, Policy.next(h.phase, soughtAgain = false))
        assertEquals("never a loop: after the second seek the still stays", Action.KEEP_STILL, Policy.next(h.phase, soughtAgain = true))
        assertFalse(h.shown(b))
        assertTrue("late, but this seek's frame", h.shown(a))
        assertEquals(Action.DROP_STILL, Policy.next(h.phase, soughtAgain = true))
    }

    /** A new seek ends the wait in progress (its id moves on) – the old wait can tell and stops. */
    @Test fun aNewSeekEndsTheWaitInProgress() {
        val h = ScrubHandoff()
        val ra = h.seekPaused(a, gen = 1)
        h.pickFound(1, a, 5)
        val rb = h.seekPaused(b, gen = 2, at = 6)
        assertTrue(h.view.request != ra)
        assertEquals(rb, h.view.request)
        assertEquals(Phase.PICKING, h.view.phase)
        // a seek elsewhere that isn't the scrub's (its pick at another place) calls the request off
        h.pickStarted(3, a, 10)
        assertEquals(Phase.CANCELLED, h.phase)
    }

    /** Play, another project or the view closing while it waits: called off, nothing waits or confirms after. */
    @Test fun playProjectSwitchOrClosingLeaveNothingWaiting() {
        for (phaseBefore in listOf("picking", "found", "seeking", "unconfirmed")) {
            val h = ScrubHandoff()
            h.seekPaused(a, gen = 1)
            when (phaseBefore) {
                "found" -> h.pickFound(1, a, 1)
                "seeking" -> h.pickFailed(1, 1)
                "unconfirmed" -> h.tick(pickWait)
            }
            h.cancel()
            assertEquals(phaseBefore, Phase.CANCELLED, h.phase)
            assertFalse(h.listening)
            assertNull(h.deadline())
            assertFalse(h.shown(a))
            assertFalse(h.tick(Long.MAX_VALUE))
            assertEquals(Action.END, Policy.next(h.phase, soughtAgain = false))
        }
    }

    /** The player choosing the same place again (rebuilds) restarts the wait – a bounded number of times. */
    @Test fun repicksOfThePlaceAreBounded() {
        val h = ScrubHandoff()
        h.seekPaused(a, gen = 1)
        var t = 0L
        repeat(ScrubHandoff.MAX_REPICKS) { i ->
            t += 1_000
            h.pickStarted(10 + i, a, t)
            assertEquals(t + pickWait, h.deadline())
        }
        val last = h.deadline()
        h.pickStarted(99, a, t + 1_000)
        assertEquals("no longer moved", last, h.deadline())
        // the older pick's result no longer counts
        h.pickFound(12, a, t + 1_100)
        assertEquals(Phase.PICKING, h.phase)
        h.pickFound(99, a, t + 1_200)
        assertEquals(Phase.FOUND, h.phase)
    }

    /**
     * Another clip chosen on the color page (the vivo, 2026-12-13): the frame was handed to the screen in time, but the
     * GPU finished its picture – a film, the clip's programs just built – 60–120 ms later, and the still had gone by the
     * release time: the clip before showed meanwhile. The receipt alone confirms nothing; the still goes after the chain
     * reported the picture finished.
     */
    @Test fun theStillStaysUntilTheFramesPictureIsFinished() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, gen = 1)
        h.pickFound(1, a, 10)
        assertTrue("the receipt", h.released(r, 1, a, now, now, nowMs = 20))
        assertEquals("handed to the screen, not drawn yet: the still stays", Phase.RELEASED, h.phase)
        assertFalse(h.phase.final)
        assertTrue(h.awaitsDrawn)
        assertNull(Policy.next(h.phase, soughtAgain = false).takeIf { it == Action.DROP_STILL })
        val done = now + 90_000_000L
        assertTrue(h.drawn(r, 1, a, now, done))
        assertEquals(Phase.CONFIRMED, h.phase)
        assertEquals("after the picture was finished, not after the release time", done + ScrubHandoff.MARGIN_NS, h.view.dropAtNs)
        assertFalse(h.awaitsDrawn)
    }

    /** Only the receipt's own frame: another time, another player's chain (its own release time), an earlier request's. */
    @Test fun onlyTheReceiptsOwnFrameFinishedConfirms() {
        val h = ScrubHandoff()
        val old = h.seekPaused(b, gen = 1)
        val r = h.seekPaused(a, gen = 2, at = 5)
        h.pickFound(2, a, 10)
        assertTrue(h.released(r, 1, a, now, now, nowMs = 20))
        assertFalse("the frame before, drawn again", h.drawn(r, 1, a - 5 * frame, now, now + 1))
        assertFalse("an upper layer's chain: the same time, its own release time", h.drawn(r, 1, a, now + 7_000_000, now + 1))
        assertFalse("reported under the request before", h.drawn(old, 1, a, now, now + 1))
        assertFalse("another composition's", h.drawn(r, 2, a, now, now + 1))
        assertEquals(Phase.RELEASED, h.phase)
        // (a frame shown at once has no release time of its own on the chain's side: its time decides)
        assertTrue(h.drawn(r, 1, a, -1L, now + 2))
        assertEquals(Phase.CONFIRMED, h.phase)
    }

    /** The chain reports the picture before the receipt is handled (or before the pick's result makes one): it counts. */
    @Test fun aPictureFinishedBeforeItsReceiptCounts() {
        val h = ScrubHandoff()
        h.begin(a, frame, paused = false, nowMs = 0, pickWaitMs = pickWait, composition = 1)
        val done = now + 40_000_000L
        assertFalse(h.drawn(h.request, 1, a, now, done))
        assertEquals(Phase.SEEKING, h.phase)
        assertTrue(h.released(h.request, 1, a, now, now, nowMs = 60))
        assertEquals(Phase.CONFIRMED, h.phase)
        assertEquals(done + ScrubHandoff.MARGIN_NS, h.view.dropAtNs)
    }

    /** A chain that never reports its frames: the still goes by the release time once [ScrubHandoff.DRAWN_MS] has passed – it never hangs. */
    @Test fun aReceiptWithNoPictureReportedConfirmsAtTheDeadline() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, gen = 1)
        h.pickFound(1, a, 10)
        assertTrue(h.released(r, 1, a, now, now, nowMs = 20))
        assertEquals(20 + ScrubHandoff.DRAWN_MS, h.deadline())
        assertFalse(h.tick(20 + ScrubHandoff.DRAWN_MS - 1))
        assertEquals(Phase.RELEASED, h.phase)
        assertFalse("not unconfirmed: the frame is this place's", h.tick(20 + ScrubHandoff.DRAWN_MS))
        assertEquals(Phase.CONFIRMED, h.phase)
        assertEquals(now + ScrubHandoff.MARGIN_NS, h.view.dropAtNs)
        assertEquals(Action.DROP_STILL, Policy.next(h.phase, soughtAgain = false))
    }

    /** Waiting for the picture, the place's frame chosen again (a repaint, a rebuild): the wait is for the new frame. */
    @Test fun aNewPickWhileThePictureIsAwaitedStartsTheWaitAgain() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, gen = 1)
        h.pickFound(1, a, 10)
        assertTrue(h.released(r, 1, a, now, now, nowMs = 20))
        h.pickStarted(2, a, 30, 1)
        assertEquals(Phase.PICKING, h.phase)
        assertFalse("the frame before the new pick", h.drawn(r, 1, a, now, now + 1))
        h.pickFound(2, a, 40)
        assertEquals(Phase.FOUND, h.phase)
        // play, another project: nothing waits
        h.cancel()
        assertEquals(Phase.CANCELLED, h.phase)
        assertFalse(h.awaitsDrawn)
    }

    @Test fun aReceiptFromBeforeACutCannotRevealTheOutgoingPicture() {
        for (fallback in listOf(false, true)) {
            val h = ScrubHandoff()
            val req = h.begin(a, frame, true, 0, pickWait, 1, firstSlot = true)
            h.pickStarted(1, a, 0, 1)
            assertFalse(h.shown(a - 2))
            if (fallback) h.pickFailed(1, 1) else h.pickFound(1, a, 1)
            assertFalse(h.shown(a - 1))
            assertTrue(h.released(req, 1, a, now, now))
            assertEquals(Phase.RELEASED, h.phase)
            assertFalse(h.drawn(req, 1, a - 1, now, now))
            assertTrue(h.drawn(req, 1, a, now, now))
            assertEquals(Phase.CONFIRMED, h.phase)
        }
    }

    @Test fun lateRepickNeedsNewGenerationAndComposition() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, 1)
        assertTrue(h.tick(100_000))
        h.pickStarted(2, a, 100_001, 2)
        h.pickFound(1, a, 100_002)
        assertFalse(h.released(r, 1, a, now, now))
        assertFalse(h.released(r, 2, a, now, now))
        assertEquals(Phase.UNCONFIRMED, h.phase)
        h.pickFound(2, a, 100_003)
        assertEquals(Phase.RELEASED, h.phase)
    }

    @Test fun lateFallbackIgnoresSubsequentPickResult() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, 1)
        h.tick(100_000)
        h.pickFailed(1, 100_001)
        h.pickFound(1, b, 100_002)
        assertFalse(h.released(r, 1, b, now, now))
        assertTrue(h.released(r, 1, a, now, now))
    }

    @Test fun fourthLaterReleaseEvictsMatch() {
        for (later in 3..4) {
            val h = ScrubHandoff()
            val r = h.seekPaused(a, 1)
            h.released(r, 1, a, now, now)
            repeat(later) { h.released(r, 1, b + it * frame, now, now) }
            h.pickFound(1, a, 1)
            assertEquals(if (later == 3) Phase.RELEASED else Phase.FOUND, h.phase)
        }
    }

    @Test fun fourthLaterDrawEvictsMatch() {
        for (later in 3..4) {
            val h = ScrubHandoff()
            val r = h.seekPaused(a, 1)
            h.pickFound(1, a, 1)
            h.drawn(r, 1, a, now, now)
            repeat(later) { h.drawn(r, 1, b + it * frame, now, now) }
            assertTrue(h.released(r, 1, a, now, now))
            assertEquals(if (later == 3) Phase.CONFIRMED else Phase.RELEASED, h.phase)
        }
    }

    @Test fun unknownPresentTimeStillRequiresMatchingFrame() {
        for (present in listOf(0L, -1L)) {
            val h = ScrubHandoff()
            val r = h.seekPaused(a, 1)
            h.pickFound(1, a, 1)
            h.released(r, 1, a, now, now)
            assertFalse(h.drawn(r, 1, b, present, now))
            assertTrue(h.drawn(r, 1, a, present, now))
            assertFalse(h.drawn(r, 1, a, present, now))
        }
    }

    @Test fun cancelledTimeoutStaysCancelled() {
        val h = ScrubHandoff()
        val r = h.seekPaused(a, 1)
        assertTrue(h.tick(100_000))
        assertFalse(h.tick(100_001))
        h.cancel(); h.cancel()
        h.pickStarted(2, a, 100_002)
        h.pickFound(2, a, 100_003)
        assertFalse(h.released(r, 1, a, now, now))
        assertFalse(h.tick(200_000))
        assertEquals(Phase.CANCELLED, h.phase)
    }

    @Test fun fallbackWaitsForItsOwnDrawEvenWhenThePickHadTheSameTime() {
        for (late in listOf(false, true)) {
            val h = ScrubHandoff()
            val r = h.seekPaused(a, 1)
            if (late) assertTrue(h.tick(pickWait))
            assertFalse(h.drawn(r, 1, a, 0, now))
            h.pickFailed(1, pickWait + 1)
            assertTrue(h.released(r, 1, a, now + 100, now + 50))
            assertEquals(Phase.RELEASED, h.phase)
            assertTrue(h.drawn(r, 1, a, now + 100, now + 200))
            assertEquals(Phase.CONFIRMED, h.phase)
        }
    }

    @Test fun onlyAnActivePickCanStartAFallback() {
        for (found in listOf(false, true)) for (late in listOf(false, true)) {
            val h = ScrubHandoff()
            val r = h.seekPaused(a, 13)
            if (found) h.pickFound(13, a, 1)
            if (late) assertTrue(h.tick(checkNotNull(h.deadline())))
            assertFalse(h.pickFailed(12, 10_000))
            assertTrue(h.pickFailed(13, 10_001))
            assertFalse(h.drawn(r, 1, a, 0, now))
            assertFalse(h.pickFailed(13, 10_002))
            assertTrue(h.released(r, 1, a, now, now))
            assertEquals(Phase.CONFIRMED, h.phase)
            assertFalse(h.pickFailed(13, 10_003))
        }
    }
}
