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

    @Test fun emptyInputsAndChunkGaps() {
        val dropped = Frame(1_600_000, true)
        assertEquals(emptySet<String>(), PlaybackMargin.lateIn(emptyList(), listOf(dropped), 0))
        assertEquals(emptySet<String>(), PlaybackMargin.lateIn(chunks, emptyList(), 0))
        // [a, b): the boundary belongs to the next chunk
        assertEquals(setOf("b"), PlaybackMargin.lateIn(chunks, listOf(dropped), 0))
        val separated = listOf(Triple(0.0, 1.0, "a"), Triple(2.0, 3.0, "b"))
        assertEquals(emptySet<String>(), PlaybackMargin.lateIn(separated, listOf(dropped), 0))
    }

    @Test fun neighborExpansionRespectsEmptyGapAndMaxChunk() {
        assertEquals(setOf("a"), PlaybackMargin.withLayerNeighbors(emptyList(), setOf("a"), emptyList()))
        val layers = listOf(Layer("v2", listOf(Seg(0.0, 8.0, SegSrc.Media(1, 0.0, 1.0), null))))
        fun expand(start: Double, end: Double, slow: Set<String> = setOf("a")) =
            PlaybackMargin.withLayerNeighbors(listOf(
                RenderCache.Chunk(0.0, 2.0, "a", true),
                RenderCache.Chunk(start, end, "b", true)
            ), slow, layers)
        assertEquals(emptySet<String>(), expand(2.0, 4.0, emptySet()))
        assertEquals(setOf("a"), expand(2.5, 4.0))
        assertEquals(setOf("a", "b"), expand(2.0, RenderCache.MAX_CHUNK))
        assertEquals(setOf("a"), expand(2.0, RenderCache.MAX_CHUNK + 0.001))
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class PlaybackMarginFrameHookTest {
    @Test fun hookFiltersFramesAcrossRuns() {
        val field = PlaybackMargin::class.java.getDeclaredField("run").apply { isAccessible = true }
        val oldRun = field.get(null)
        val oldMonitor = se.gendut.klipp.engine.FrameHook.monitor
        val oldTrace = androidx.media3.effect.KlippPrecision.frameTrace
        val textures = List(2) { android.graphics.SurfaceTexture(it) }
        val surfaces = textures.map { android.view.Surface(it) }
        fun begin(since: Long) {
            PlaybackMargin.begin()
            val run = field.get(null)!!
            run.javaClass.getDeclaredField("since").apply { isAccessible = true }.setLong(run, since)
        }
        try {
            field.set(null, null)
            se.gendut.klipp.engine.FrameHook.install()
            se.gendut.klipp.engine.FrameHook.monitor = surfaces[0]
            val hook = androidx.media3.effect.KlippPrecision.frameTrace!!
            fun frame(pts: Long, present: Long = -1, dropped: Boolean = false, output: android.view.Surface? = surfaces[0]) =
                hook.onFrame(output, 0, pts, present, dropped)

            assertEquals(emptyList<Frame>(), PlaybackMargin.end())
            begin(Long.MAX_VALUE)
            frame(1, dropped = true)
            PlaybackMargin.onLayerGap(1)
            assertEquals(emptyList<Frame>(), PlaybackMargin.end())

            begin(Long.MIN_VALUE)
            frame(1, present = Long.MAX_VALUE)
            frame(10, present = 0)
            frame(2)
            frame(3, present = Long.MAX_VALUE, dropped = true)
            frame(4, dropped = true, output = surfaces[1])
            frame(5, dropped = true, output = null)
            PlaybackMargin.onLayerGap(6)
            assertEquals(listOf(Frame(10, false), Frame(2, false), Frame(3, true), Frame(6, false, true)), PlaybackMargin.end())

            frame(7, dropped = true)
            PlaybackMargin.onLayerGap(7)
            assertEquals(emptyList<Frame>(), PlaybackMargin.end())

            begin(Long.MIN_VALUE)
            frame(8)
            begin(Long.MIN_VALUE)
            frame(9)
            assertEquals(listOf(Frame(9, false)), PlaybackMargin.end())
        } finally {
            field.set(null, oldRun)
            se.gendut.klipp.engine.FrameHook.monitor = oldMonitor
            androidx.media3.effect.KlippPrecision.frameTrace = oldTrace
            surfaces.forEach { it.release() }
            textures.forEach { it.release() }
        }
    }
}
