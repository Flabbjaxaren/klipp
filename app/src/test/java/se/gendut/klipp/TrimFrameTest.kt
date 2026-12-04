package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The trim monitor's frames: the frame a clip shows at a timeline time, as the engine reads its source (forward from
 * the source in, reversed back from the source out, at the clip's speed, a freeze frame's one frame), and the middle of
 * that frame for the nearest-frame lookup.
 */
class TrimFrameTest {
    private fun clip(start: Float, length: Float, srcIn: Float, speed: Float = 1f, reverse: Boolean = false, hold: Boolean = false, holdAt: Float? = null) =
        Clip(1, "c", ClipKind.VIDEO, 2, start, length, srcIn, 100f, 0, item = 7, speed = speed, reverse = reverse, hold = hold, holdAt = holdAt)

    private fun near(want: Double, got: Double) = assertEquals(want, got, 1e-4)

    @Test fun aForwardClipReadsOnFromItsSourceIn() {
        val c = clip(start = 10f, length = 5f, srcIn = 2f)
        near(2.0, c.frameAt(10f).sec)
        near(4.0, c.frameAt(12f).sec)
        assertFalse(c.frameAt(12f).ending)
        // at twice the speed: twice as far into the source
        near(6.0, clip(10f, 5f, 2f, speed = 2f).frameAt(12f).sec)
    }

    @Test fun aReversedClipReadsBackFromItsSourceOut() {
        val c = clip(start = 10f, length = 5f, srcIn = 2f, reverse = true)
        // its first picture is the frame that ends at the source out (2 + 5), its last the one ending a frame after the in
        val first = c.frameAt(10f)
        near(7.0, first.sec)
        assertTrue(first.ending)
        near(2.04, c.frameAt(15f - 0.04f).sec)
        // reversed at twice the speed
        near(12.0 - 4.0, clip(10f, 5f, 2f, speed = 2f, reverse = true).frameAt(12f).sec)
    }

    @Test fun aFreezeFrameShowsItsOneFrame() {
        near(3.5, clip(10f, 2f, srcIn = 3f, hold = true, holdAt = 3.5f).frameAt(11.5f).sec)
        // (the frame not known: its source in)
        near(3.0, clip(10f, 2f, srcIn = 3f, hold = true).frameAt(11.5f).sec)
    }

    /** A trim keeps the material where it lies: after the engine's trim the frame at a timeline time is the one before. */
    @Test fun theFrameAtANewEdgeIsTheFrameTheTrimmedClipShows() {
        val sp = 1.5f
        for (rev in listOf(false, true)) {
            val c = clip(start = 10f, length = 4f, srcIn = 3f, speed = sp, reverse = rev)
            // the start trimmed 0.5 s in (the engine: forward moves the source in; reversed keeps it, the out comes in)
            val a = 0.5f
            val inTrimmed = c.copy(start = c.start + a, length = c.length - a, srcIn = if (rev) c.srcIn else c.srcIn + a * sp)
            near(inTrimmed.frameAt(inTrimmed.start).sec, c.frameAt(c.start + a).sec)
            // the end pulled out 0.5 s (reversed: the in moves back, the out stays)
            val d = 0.5f
            val outTrimmed = c.copy(length = c.length + d, srcIn = if (rev) c.srcIn - d * sp else c.srcIn)
            near(outTrimmed.frameAt(outTrimmed.end - 0.04f).sec, c.frameAt(c.end + d - 0.04f).sec)
        }
    }

    /** How far an edge may be pulled out: the material beyond it – a reversed clip reads its from the other end. */
    @Test fun anEdgeGoesAsFarAsItsMaterial() {
        // 20 s file, source 3–9 s used (4 s at 1.5×): 3 s before it, 11 s after it
        val fwd = Clip(1, "c", ClipKind.VIDEO, 2, 10f, 4f, 3f, 20f, 0, speed = 1.5f)
        assertEquals(2f, fwd.roomBefore(), 1e-4f)
        assertEquals(11f / 1.5f, fwd.roomAfter(), 1e-4f)
        val rev = fwd.copy(reverse = true)
        assertEquals(11f / 1.5f, rev.roomBefore(), 1e-4f)
        assertEquals(2f, rev.roomAfter(), 1e-4f)
        // a freeze frame's start needs no material
        assertEquals(Float.MAX_VALUE, fwd.copy(hold = true).roomBefore())
    }

    /**
     * A freeze frame's end needs no material either: it shows its one frame however long it is, and the engine sets it
     * no file limit (only the next clip and the shortest length). Its held time plus its length at the clip's speed may
     * well pass the file's end – a 2 s freeze 1 s before the end of a 10 s file could not be lengthened at all.
     */
    @Test fun aFreezeFramesEndNeedsNoMaterial() {
        val hold = Clip(1, "c", ClipKind.VIDEO, 2, 10f, 2f, 9f, 10f, 0, hold = true, holdAt = 9f)
        assertEquals(Float.MAX_VALUE, hold.roomAfter())
        // in the middle of the file, from a clip at twice the speed (5 + 2 × 2 = 9 of 10 s: 0.5 s before)
        assertEquals(Float.MAX_VALUE, hold.copy(srcIn = 5f, holdAt = 5f, speed = 2f).roomAfter())
        // the file's length not known (the snapshot's fallback: the clip's own source range)
        assertEquals(Float.MAX_VALUE, hold.copy(srcLen = 11f).roomAfter())
        // reversed, the engine moves its source in back as its end goes out and lets a roll take no more than that
        assertEquals(9f, hold.copy(reverse = true).roomAfter(), 1e-4f)
        assertEquals(4.5f, hold.copy(reverse = true, speed = 2f).roomAfter(), 1e-4f)
        // clips that play keep their file's limits
        assertEquals(0f, hold.copy(hold = false, holdAt = null).roomAfter(), 1e-4f)
        assertEquals(9f, hold.copy(hold = false, holdAt = null, reverse = true).roomAfter(), 1e-4f)
    }

    @Test fun theLookupIsAskedForTheTimeOfTheFrameMeant() {
        // 60 fps: the frame that holds 1.0 s is frame 60 – also for a time a hair below 1.0 that rounding left there
        near(60.0 / 60, sourceFrameTime(1.0, ending = false, fps = 60.0))
        near(60.0 / 60, sourceFrameTime(0.99999, ending = false, fps = 60.0))
        // a time inside a frame: that frame's own time
        near(60.0 / 60, sourceFrameTime(1.01, ending = false, fps = 60.0))
        // the frame that ends at 1.0 s: frame 59
        near(59.0 / 60, sourceFrameTime(1.0, ending = true, fps = 60.0))
        // 25 fps
        near(50.0 / 25, sourceFrameTime(2.04, ending = true, fps = 25.0))
        near(51.0 / 25, sourceFrameTime(2.04, ending = false, fps = 25.0))
        // never before the first frame; the rate not known: as asked
        near(0.0, sourceFrameTime(0.0, ending = true, fps = 30.0))
        near(1.25, sourceFrameTime(1.25, ending = false, fps = null))
    }
}
