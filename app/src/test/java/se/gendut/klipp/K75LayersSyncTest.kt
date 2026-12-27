package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.common.Format
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot

/** What the layers' sync goes by: the frames released, the places in an item and the measured drift. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75LayersSyncTest {
    private val format = Format.Builder().build()
    private fun ReleasedFrames.out(pts: Long, at: Long) = onVideoFrameAboutToBeRendered(pts, at, format, null)
    private fun clip(id: Long, start: Double = 0.0, opacity: Double = 100.0) = ClipSnap(id, 1, "c$id", start, 2.0, 1.0, 1.0, null, opacity = opacity)

    @After fun forget() = SyncStats.reset()

    @Test fun theFrameOnTheSurfaceIsFoundByItsReleaseTime() {
        val r = ReleasedFrames()
        assertNull(r.latest()); assertNull(r.stepUs()); assertNull(r.ptsAt(0))
        r.out(0, 1_000)
        assertNull("one frame tells no rate", r.stepUs())
        r.out(40_000, 2_000)
        assertEquals(0L, r.ptsAt(1_000))
        assertEquals(40_000L, r.ptsAt(2_000))
        assertNull(r.ptsAt(1_500))
        assertEquals(40_000L, r.stepUs())
        // dropped by the player: no time to be shown at, so not a frame out
        r.out(80_000, C.TIME_UNSET)
        assertEquals(40_000L to 2_000L, r.latest())
        // two for the same refresh: the surface holds the later one
        r.out(80_000, 2_000)
        assertEquals(80_000L, r.ptsAt(2_000))
        r.clear()
        assertNull(r.latest()); assertNull(r.ptsAt(2_000))
    }

    @Test fun onlyTheLastSixteenFramesAreKnown() {
        val r = ReleasedFrames()
        for (k in 1L..20L) r.out(k * 40_000, k * 100)
        assertNull(r.ptsAt(400))
        assertEquals(200_000L, r.ptsAt(500))
        assertEquals(800_000L to 2_000L, r.latest())
        assertEquals("the newest shown by then", 480_000L to 1_200L, r.latest(byNs = 1_250))
        assertNull("all of them later", r.latest(byNs = 499))
    }

    @Test fun aJumpInTheFileIsNoFrameRate() {
        val r = ReleasedFrames()
        r.out(1_000_000, 1); r.out(40_000, 2)
        assertNull("backwards", r.stepUs())
        r.out(240_000, 3)
        assertEquals("the longest taken for a frame", 200_000L, r.stepUs())
        r.out(440_001, 4)
        assertNull(r.stepUs())
    }

    @Test fun aFrameIsSkippedOnlyBetweenTwoThatWereSeen() {
        val r = ReleasedFrames()
        for (k in 1L..4L) r.out(k, k * 100)
        assertTrue(r.skippedBetween(100, 300))
        assertFalse("neighbours", r.skippedBetween(200, 300))
        assertFalse("the same", r.skippedBetween(300, 300))
        assertFalse("one never released", r.skippedBetween(150, 400))
        assertFalse("nothing seen before", r.skippedBetween(0, 300))
    }

    @Test fun aWholeMillisecondIsReadAsTheFrameItWasRoundedFrom() {
        assertEquals(181 / 30.0, LayerSync.timelineSec(6033, 30.0), 0.0)
        assertEquals("between frames: the time itself", 6.040, LayerSync.timelineSec(6040, 30.0), 0.0)
        assertEquals(1.04, LayerSync.timelineSec(1040, 25.0), 0.0)
    }

    @Test fun aFreezeFramesItemHasOnePlace() {
        val still = Seg(2.0, 3.0, SegSrc.Still(1, 4.0), null)
        for (t in listOf(1.0, 2.0, 4.5)) {
            assertEquals(0L, LayerSync.targetMs(t, still, 250))
            assertEquals(0L, LayerSync.pausedMs(t, still, 250))
        }
        assertEquals(0L, LayerSync.frameMs(3_000_000, still, 250))
        assertEquals(0L, layerLeadMs(still))
        assertEquals("the item begins at the frame held", 4_000L, clipStartMs(still, 0))
    }

    @Test fun anItemNeverBeginsBeforeItsFile() {
        fun at(srcIn: Double) = Seg(5.0, 1.0, SegSrc.Media(1, srcIn, 1.0), null)
        assertEquals(750L, clipStartMs(at(1.0), 250))
        assertEquals(0L, clipStartMs(at(0.1), 250))
    }

    @Test fun aPictureIsKeptOnlyForTheSameClipFromTheSamePlace() {
        fun seg(c: ClipSnap, srcIn: Double = 1.0, item: Long = 1, dur: Double = 2.0) = Seg(c.start, dur, SegSrc.Media(item, srcIn, 1.0), c)
        val a = seg(clip(1)); val b = seg(clip(2, 2.0))
        val old = listOf(a, b)
        fun kept(new: List<Seg>, pre: List<Long> = List(new.size) { 1L }) = LayerKeep.index(old, listOf(1, 1), 1, new, pre)
        assertEquals(1, kept(old))
        assertEquals("the clip before it is gone", 0, kept(listOf(b)))
        assertEquals("it ends elsewhere", 1, kept(listOf(a, seg(clip(2, 2.0), dur = 1.0))))
        assertNull("another pre-roll", kept(old, listOf(1, 0)))
        assertNull("from another place in the file", kept(listOf(a, seg(clip(2, 2.0), srcIn = 1.5))))
        assertNull("another file", kept(listOf(a, seg(clip(2, 2.0), item = 9))))
        assertNull("moved", kept(listOf(a, seg(clip(2, 2.5)))))
        assertNull("changed", kept(listOf(a, seg(clip(2, 2.0, opacity = 50.0)))))
        assertNull("nothing was on the surface", LayerKeep.index(old, listOf(1, 1), -1, old, listOf(1, 1)))
    }

    @Test fun theDriftIsKeptWithItsWorstAndTheWaitsBetweenFrames() {
        val l = SyncStats.forLayer("V2")
        l.record(10); l.record(-30); l.record(20)
        assertEquals(20L, l.drift)
        assertEquals("the largest either way, with its sign", -30L, l.maxDrift)
        assertEquals("V2: drift 20 ms (avg ±20, max -30), corrections 0\n", SyncStats.describe())
        l.visible(ts = 5, now = 1_000)
        l.frame(5, 1_100)
        assertEquals("the same frame still", 0L, l.frames)
        l.frame(6, 1_140); l.frame(7, 1_180)
        assertEquals(2L, l.frames)
        assertEquals("from when the layer was seen", 140L, l.maxGap)
        // playback starts again: counted from there, the drift's history kept
        SyncStats.start()
        assertEquals(0L, l.frames); assertEquals(0L, l.maxGap)
        assertEquals(3L, l.samples)
        assertNull("a run this short says nothing", SyncStats.summary())
        assertFalse(SyncStats.fellBehind(25.0))
    }

    @Test fun theLastFrameLiesAFrameBeforeTheEnd() {
        fun film(end: Double, fps: Double = 25.0) = Snapshot(0.0, fps, false, false, emptyList(), SequenceSnap(1280, 720, end, emptyList(), emptyList()))
        assertEquals(4.96, lastFrameAt(film(5.0))!!, 1e-9)
        assertEquals("shorter than a frame", 0.0, lastFrameAt(film(0.02))!!, 0.0)
        assertNull("an empty timeline", lastFrameAt(film(0.0)))
        assertNull("no timeline", lastFrameAt(Snapshot.EMPTY))
    }
}
