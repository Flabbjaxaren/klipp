package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the layer that covers an edit point gives the picture back to the main player, and what it does when paused before. */
class HandBackTest {
    private val clip = 7L
    private var frames = 100L
    private var filmed = 50L
    private val shown = ArrayList<Long>()
    private val hand = HandBack({ frames }, { filmed }, { shown += it })

    private fun plays(now: Long, seg: Int = 0, into: Double = 0.0, calm: Boolean = true, starting: Boolean = false) = hand.plays(seg, clip, into, now, calm, starting)

    /** The layer covers the picture and the main player has made its frames by [now]. */
    private fun coveredAndReady(now: Long) {
        plays(now - 10)
        hand.covers(clip)
        frames += HandBack.FRAMES
        plays(now)
    }

    @Test fun itStandsDownAMomentAfterTheMainPlayerHasTheClipGoing() {
        assertTrue(plays(1_000))
        frames += HandBack.FRAMES - 1
        assertTrue(plays(5_000))
        frames++
        assertTrue(plays(6_000))
        assertTrue(plays(6_000 + HandBack.SETTLE_MS - 1))
        assertFalse(plays(6_000 + HandBack.SETTLE_MS))
        // for the rest of the segment, whatever happens
        assertFalse(plays(9_000, calm = false, starting = true))
    }

    @Test fun itStaysWhileTheMainPlayerDropsFramesOrAnotherLayerStarts() {
        plays(1_000)
        frames += HandBack.FRAMES
        assertTrue(plays(2_000, calm = false))
        assertTrue(plays(3_000, starting = true))
        assertEquals("the main player isn't taken as ready", 0L, hand.readyAt)
        plays(4_000)
        assertTrue(plays(5_000, calm = false))
        assertFalse(plays(5_010))
    }

    @Test fun skippedFilmHasToRunAgainFirst() {
        coveredAndReady(2_000)
        assertEquals("the film is no longer skipped", listOf(clip), shown)
        assertTrue(plays(9_000))
        filmed += HandBack.FILMED
        assertTrue(plays(9_100))
        assertTrue(plays(9_100 + HandBack.FILMED_MS - 1))
        assertFalse(plays(9_100 + HandBack.FILMED_MS))
    }

    @Test fun startedInsideTheSegmentItIsNotUsed() {
        assertTrue(plays(1_000, seg = 0, into = HandBack.LATE_S))
        assertFalse(plays(2_000, seg = 1, into = HandBack.LATE_S + 0.01))
    }

    @Test fun theNextSegmentAndOnePlayedAgainStartOver() {
        plays(1_000)
        frames += HandBack.FRAMES
        plays(2_000)
        assertFalse(plays(3_000))
        assertTrue(plays(4_000, seg = 1))
        assertFalse(hand.down)
        hand.leave()
        assertTrue(plays(5_000, seg = 1))
        // (the frames from before don't count)
        assertTrue(plays(9_000, seg = 1))
    }

    @Test fun leavingASegmentLetsTheFilmRunAgain() {
        plays(1_000)
        hand.covers(clip)
        hand.leave()
        assertEquals(listOf(clip), shown)
    }

    @Test fun aSeekIsReplacedByStandingDownOnlyWhileFilmIsSkipped() {
        plays(1_000)
        assertFalse(hand.insteadOfSeek(1_100))
        hand.covers(clip)
        assertTrue(hand.insteadOfSeek(1_200))
        assertEquals(listOf(clip), shown)
        filmed += HandBack.FILMED
        plays(1_300)
        // it doesn't wait for a calm main player any more
        assertFalse(plays(1_300 + HandBack.FILMED_MS, calm = false))
        assertFalse(hand.insteadOfSeek(2_000))
    }

    @Test fun pausedWhileFilmIsSkippedItKeepsItsFrameUntilTheMainPlayersIsDrawn() {
        plays(1_000)
        hand.covers(clip)
        assertTrue(hand.paused(2_000))
        assertEquals(0, hand.held)
        assertEquals(listOf(clip), shown)
        assertTrue(hand.holds(2_100, playing = false))
        filmed++
        assertTrue(hand.holds(2_200, playing = false))
        assertTrue(hand.holds(2_200 + HandBack.FILMED_MS - 1, playing = false))
        assertFalse(hand.holds(2_200 + HandBack.FILMED_MS, playing = false))
        assertEquals(-1, hand.held)
        assertFalse("only once", hand.paused(3_000))
    }

    @Test fun playedOnItLetsGoAsSoonAsTheFrameIsDrawn() {
        plays(1_000)
        hand.covers(clip)
        hand.paused(2_000)
        assertTrue(hand.holds(2_100, playing = true))
        filmed++
        assertFalse(hand.holds(2_110, playing = true))
    }

    @Test fun aFrameThatNeverComesIsNotWaitedForForever() {
        plays(1_000)
        hand.covers(clip)
        hand.paused(2_000)
        assertTrue(hand.holds(2_000 + HandBack.HELD_MS - 1, playing = false))
        assertFalse(hand.holds(2_000 + HandBack.HELD_MS, playing = false))
    }

    @Test fun pausedWithNothingSkippedOrAfterStandingDownNothingIsHeld() {
        assertFalse(hand.paused(500))
        plays(1_000)
        assertFalse(hand.paused(1_100))
        coveredAndReady(2_000)
        filmed += HandBack.FILMED
        plays(2_100)
        assertFalse(plays(2_100 + HandBack.FILMED_MS))
        assertFalse(hand.paused(3_000))
    }
}
