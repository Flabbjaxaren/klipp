package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.common.Format
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.FrameGrid
import se.gendut.klipp.engine.MainFrames
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc

/** The upper layers' bookkeeping: which frame is on the view, how far a layer drifts, where its clip begins. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackCoverageLayersTest {
    private val format = Format.Builder().build()
    private fun ReleasedFrames.out(ptsUs: Long, atNs: Long) = onVideoFrameAboutToBeRendered(ptsUs, atNs, format, null)

    @After fun forget() { SyncStats.reset() }

    @Test fun theFrameOnTheViewIsFoundByItsReleaseTime() {
        val r = ReleasedFrames()
        assertNull(r.latest())
        assertNull(r.stepUs())
        r.out(0L, 1_000L)
        r.out(40_000L, 2_000L)
        r.out(80_000L, 3_000L)
        // dropped, never shown
        r.out(120_000L, C.TIME_UNSET)
        assertEquals(80_000L to 3_000L, r.latest())
        assertEquals("the next is not up yet", 40_000L to 2_000L, r.latest(2_999L))
        assertNull(r.latest(999L))
        assertEquals(40_000L, r.stepUs())
        assertEquals(40_000L, r.ptsAt(2_000L))
        assertNull(r.ptsAt(2_500L))
        assertNull("a view without a frame yet", r.ptsAt(0L))
        // two frames for the same refresh: the view holds the later one
        r.out(120_000L, 3_000L)
        assertEquals(120_000L, r.ptsAt(3_000L))
        r.clear()
        assertNull(r.latest())
        assertNull(r.ptsAt(2_000L))
    }

    @Test fun aSeekIsNoFrameStepAndOldFramesAreForgotten() {
        val r = ReleasedFrames()
        r.out(5_000_000L, 1_000L)
        r.out(1_000_000L, 2_000L)
        assertNull("backwards", r.stepUs())
        r.out(3_000_000L, 3_000L)
        assertNull("far ahead", r.stepUs())
        for (k in 1..16) r.out(k * 20_000L, 10_000L + k)
        assertEquals(20_000L, r.stepUs())
        assertNull("only the last sixteen are kept", r.ptsAt(3_000L))
        assertEquals(20_000L, r.ptsAt(10_001L))
        assertNull(r.latest(10_000L))
    }

    @Test fun driftIsAveragedByItsSizeAndKeepsItsWorst() {
        val l = SyncStats.forLayer("V2")
        assertSame(l, SyncStats.forLayer("V2"))
        l.record(10)
        l.record(-30)
        l.record(20)
        l.seeks++
        assertEquals(20L, l.drift)
        assertEquals(-30L, l.maxDrift)
        assertTrue(SyncStats.describe().contains("V2: drift 20 ms (avg ±20, max -30), corrections 1\n"))
        SyncStats.reset()
        assertNotSame(l, SyncStats.forLayer("V2"))
    }

    @Test fun waitsAreCountedFromWhenTheLayerIsSeen() {
        val l = SyncStats.forLayer("V3")
        l.visible(ts = 100, now = 1_000)
        l.frame(100, 1_016)
        assertEquals("the same frame again", 0L, l.frames)
        l.frame(140, 1_055)
        l.frame(180, 1_075)
        assertEquals(2L, l.frames)
        assertEquals(55L, l.maxGap)
        SyncStats.start()
        assertEquals(0L, l.frames)
        assertEquals(0L, l.maxGap)
        // a run this short says nothing
        assertNull(SyncStats.summary())
        assertFalse(SyncStats.fellBehind(25.0))
    }

    @Test fun everyBlendModeIsDrawnAsItself() {
        assertNull(composeBlend(BlendMode.NORMAL))
        val drawn = BlendMode.entries.filter { it != BlendMode.NORMAL }.map { composeBlend(it) }
        assertTrue(drawn.none { it == null })
        assertEquals("no two alike", drawn.size, drawn.toSet().size)
        assertEquals(androidx.compose.ui.graphics.BlendMode.Plus, composeBlend(BlendMode.ADD))
        assertEquals(androidx.compose.ui.graphics.BlendMode.Difference, composeBlend(BlendMode.DIFFERENCE))
    }

    @Test fun aLayersPrerollNeverBeginsBeforeTheFile() {
        fun seg(src: SegSrc) = Seg(4.0, 1.0, src, null)
        assertEquals(1_500L, clipStartMs(seg(SegSrc.Media(1, 2.0, 1.0)), 500L))
        assertEquals(0L, clipStartMs(seg(SegSrc.Media(1, 0.2, 1.0)), 500L))
        assertEquals(1_250L, clipStartMs(seg(SegSrc.Still(1, 1.25)), 0L))
    }

    /** The clip's lead is a source time: at double speed half of it passes on the timeline. */
    @Test fun theFilmsTimeIncludesTheLeadAtTheClipsSpeed() {
        val origin = MainFrames.originUs
        val time = MainFrames.clipTime
        try {
            MainFrames.clipTime = null
            MainFrames.originUs = 0L
            assertEquals(2_000_000L + FrameGrid.LEAD_US, MainFrames.filmUs(2.0, sourceIn = 1.0, speed = 1.0))
            assertEquals(2_000_000L + FrameGrid.LEAD_US / 2, MainFrames.filmUs(2.0, sourceIn = 1.0, speed = -2.0))
            assertEquals("no room before the file's start", 2_000_000L, MainFrames.filmUs(2.0, sourceIn = 0.0, speed = 1.0))
            MainFrames.originUs = 500_000L
            assertEquals(1_500_000L, MainFrames.filmUs(2.0, sourceIn = 0.0, speed = 1.0))
        } finally {
            MainFrames.originUs = origin
            MainFrames.clipTime = time
        }
    }
}
