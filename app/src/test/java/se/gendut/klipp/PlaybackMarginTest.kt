package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.PlaybackMargin
import se.gendut.klipp.engine.PlaybackMargin.Frame

/** Which chunks the live preview didn't keep up with: two late frames or one dropped, in the timeline's time. */
class PlaybackMarginTest {
    private val chunks = listOf(Triple(0.0, 1.6, "a"), Triple(1.6, 3.2, "b"), Triple(3.2, 4.8, "c"))

    @Test fun shortContinuousUpperShotIncludesAdjacentPieceOnly() {
        val parts = chunks.map { (a,b,key) -> RenderCache.Chunk(a,b,key,true) }
        fun expand(vararg segs: Seg) = PlaybackMargin.withLayerNeighbors(parts, setOf("a"), listOf(Layer("v2", segs.toList())))
        val whole = Seg(0.0, 4.8, SegSrc.Media(1,0.0,1.0), null)
        assertEquals(setOf("a","b"), expand(whole))
        assertEquals(setOf("a"), expand(whole.copy(dur=1.6), whole.copy(start=1.6,dur=3.2)))
        assertEquals(setOf("a"), expand())
        assertEquals(setOf("a","b","c"), PlaybackMargin.withLayerNeighbors(parts, setOf("b"), listOf(Layer("v2", listOf(whole)))))
    }

    @Test fun layerObservationsStayAtAbsoluteTimelinePositions() {
        val gap = Frame(1700000, dropped = false, timeline = true)
        assertEquals(emptySet<String>(), PlaybackMargin.lateIn(chunks, listOf(gap), 1600000))
        assertEquals(setOf("b"), PlaybackMargin.lateIn(chunks, listOf(gap, Frame(150000, false)), 1600000))
        assertEquals(setOf("b"), PlaybackMargin.lateIn(chunks, listOf(gap, gap.copy(ptsUs = 1800000)), 1600000))
    }

    @Test fun onlyKnownSkippedReleasesCountAcrossTheRingBoundary() {
        val ring = longArrayOf(800, 900, 600, 700)
        fun missed(prev: Long, now: Long) = skippedRelease(ring, 10, prev, now)
        assertEquals(true, missed(600, 800))
        assertEquals(false, missed(700, 800))
        assertEquals(false, missed(500, 900))
        assertEquals(false, missed(0, 900))
        assertEquals(false, missed(800, 600))
        assertEquals(false, missed(800, 1000))
        assertEquals(false, skippedRelease(longArrayOf(10, 10, 9000), 3, 10, 9000))
        assertEquals(false, skippedRelease(longArrayOf(10, 9000, 8000), 3, 10, 8000))
    }

    @Test fun twoLateFramesOrOneDroppedMakeAChunkSlow() {
        val late = listOf(Frame(1_700_000, false), Frame(1_740_000, false), Frame(3_300_000, false), Frame(4_000_000, true))
        assertEquals(setOf("b", "c"), PlaybackMargin.lateIn(chunks, late, 0L))
    }

    @Test fun aSingleLateFrameIsNotEnough() {
        assertEquals(emptySet<String>(), PlaybackMargin.lateIn(chunks, listOf(Frame(500_000, false)), 0L))
    }

    @Test fun framesAreInTheCompositionsTimeFromItsOrigin() {
        // a composition starting at 1.6 s on the timeline: its 0.1 s is the timeline's 1.7 s
        val late = listOf(Frame(100_000, false), Frame(140_000, false))
        assertEquals(setOf("b"), PlaybackMargin.lateIn(chunks, late, 1_600_000L))
    }
}
