package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.CaptionTimes.Cap

/** Captions after a ripple edit: in step with what follows the clip, whatever hung over its new edge (frames, 25 a second). */
class CaptionTimesTest {
    private fun after(all: List<Cap>, a: Long, e0: Long, e1: Long, how: Ripple): Map<Long, Pair<Long, Long>> {
        val (want, cut) = CaptionTimes.ripple(all, a, e0, e1, how)
        val fit = CaptionTimes.fit(all, want, cut)!!
        return all.filter { it.id !in fit.gone }.associate { it.id to (fit.times[it.id] ?: (it.start to it.end)) }
    }

    @Test fun aCaptionOverTheNewEndEndsWhereTheNextBegins() {
        // A 0–125 trimmed to 75; its caption runs to 100, B's began at 125
        val m = after(listOf(Cap(1, 1, 50, 100), Cap(2, 1, 125, 150)), 0, 125, 75, Ripple.END)
        assertEquals(mapOf(1L to (50L to 75L), 2L to (75L to 100L)), m)
    }

    @Test fun aCaptionOverThePartCutAwayGivesWay() {
        val all = listOf(Cap(1, 1, 10, 40), Cap(2, 1, 80, 95), Cap(3, 1, 125, 175))
        assertEquals(mapOf(1L to (10L to 40L), 3L to (75L to 125L)), after(all, 0, 125, 75, Ripple.END))
        // with room for it, it stays
        assertEquals(80L to 95L, after(all.dropLast(1) + Cap(3, 1, 150, 175), 0, 125, 75, Ripple.END)[2L])
    }

    @Test fun aTrimmedStartTakesTheClipsCaptionsAlong() {
        val m = after(listOf(Cap(1, 1, 0, 20), Cap(2, 1, 40, 60), Cap(3, 1, 60, 90), Cap(4, 1, 100, 120)), 0, 100, 50, Ripple.START)
        // (2 began before the cut and is still being said: the rest of it)
        assertEquals(0L to 10L, m[2L]); assertEquals(10L to 40L, m[3L]); assertEquals(50L to 70L, m[4L])
        assertNull(m[1L])
    }

    @Test fun atAnotherSpeedNoCaptionIsLost() {
        val all = listOf(Cap(1, 1, 0, 40), Cap(2, 1, 50, 100), Cap(3, 1, 100, 140))
        assertEquals(mapOf(1L to (0L to 20L), 2L to (25L to 50L), 3L to (50L to 90L)), after(all, 0, 100, 50, Ripple.SPEED))
        // slower: they go along after it
        assertEquals(200L to 240L, after(all, 0, 100, 200, Ripple.SPEED)[3L])
    }

    @Test fun twoOnOneFrameIsSaidAndOtherTracksAreLeft() {
        val all = listOf(Cap(1, 1, 10, 20), Cap(2, 1, 40, 60), Cap(3, 2, 10, 12), Cap(4, 2, 10, 14))
        assertNull(CaptionTimes.fit(all, mapOf(2L to (10L to 30L))))
        val f = CaptionTimes.fit(all, mapOf(2L to (30L to 50L)))!!
        assertEquals(mapOf(2L to (30L to 50L)), f.times); assertTrue(f.gone.isEmpty())
    }
}
