package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.ScrubDrive.Mode.PLAYER
import se.gendut.klipp.ScrubDrive.Mode.STILL
import se.gendut.klipp.engine.FrameGrid
import se.gendut.klipp.engine.PausedPick

class ScrubDriveTest {
    @Test fun eightSlotsAt48PerSecondAreWithinBudgetInBothDirections() {
        for (dir in listOf(-1, 1)) {
            val d = ScrubDrive(30.0, "auto")
            fun tick(ms: Long, behind: Int): ScrubDrive.Mode {
                val pos = 10.0 + dir * 1.6 * ms / 1000
                return d.sample(ms, pos, Math.round(pos * 30) - dir * behind, true)
            }
            for (ms in 0L..400L step 10) assertEquals(PLAYER, tick(ms, 8))
            assertEquals(PLAYER, tick(410, 9))
            assertEquals(PLAYER, tick(509, 9))
            assertEquals(STILL, tick(510, 9))
            assertEquals("lag", d.reason)
        }
        assertEquals(4.0, ScrubDrive.lagLimit(24.0, 0.1), 0.0)
        assertEquals(16.32, ScrubDrive.lagLimit(60.0, 1.6), 0.0001)
    }

    @Test fun partialStillNeverReplacesARecordedLayeredScene() {
        for (recorded in listOf(true, false)) {
            assertTrue(ScrubLanding.keepPrevious(false, true, recorded, true, false))
            assertTrue(ScrubLanding.keepPrevious(false, true, recorded, false, true))
            assertFalse(ScrubLanding.keepPrevious(true, true, recorded, true, false))
        }
    }

    @Test fun dragOnlyGrantsOneEligiblePictureUntilTheRealFlush() {
        val pick = PausedPick { fail("Drag must not post exact pick results") }
        pick.drag()
        pick.onFlush()
        assertEquals(PausedPick.DROP, pick.onFrame(10, null))
        assertEquals(PausedPick.SHOW, pick.onFrame(20, 20))
        pick.drag()
        assertEquals(PausedPick.HOLD, pick.onFrame(30, 30))
        pick.onFlush()
        assertEquals(PausedPick.SHOW, pick.onFrame(40, 40))
        pick.request(PausedPick.Request(1, 50, true))
        assertFalse(pick.dragging)
        assertEquals(PausedPick.HOLD, pick.onFrame(50, 50))
        pick.clear()
        assertEquals(PausedPick.SHOW, pick.onFrame(60, 60))
    }

    @Test fun textureCanBeatTheUiTickButMustFollowTheGridDecision() {
        fun ready(stamp: Long, known: Boolean) =
            PickShown.done(stamp, PickShown.baseline(stamp, 100, known), true, 0)
        assertFalse(ready(99, true))
        assertFalse(ready(101, false))
        assertTrue(ready(101, true))
    }

    @Test fun unrelatedSurfaceAndDuplicateCannotOpenTheSwapGate() {
        val gate = ScrubSwap(listOf<(Long) -> Boolean>({ it == 10L }, { it == 20L }, { it == 30L }))
        assertFalse(gate.arrive(99))
        assertTrue(gate.arrive(10))
        assertFalse(gate.arrive(10))
        assertTrue(gate.arrive(20))
        assertFalse(gate.arrive(30))
        val cancelled = ScrubSwap(listOf<(Long) -> Boolean>({ true }, { false }))
        cancelled.cancel()
        assertFalse(cancelled.arrive(1))
    }

    @Test fun slowPlayerDragGetsAQuietWindowUnlessLiftIsObservable() {
        assertEquals(160L, ScrubDrive.quietMs(player = true, finger = false))
        assertEquals(70L, ScrubDrive.quietMs(player = false, finger = false))
        for (player in listOf(false, true)) assertEquals(0L, ScrubDrive.quietMs(player, true))
    }

    @Test fun fastInEitherDirectionThenSlowForAWhile() {
        for (dir in listOf(1, -1)) {
            val drive = ScrubDrive(30.0, "auto")
            fun sample(ms: Long, x: Double) = drive.sample(ms, 10 + dir * x, Math.round((10 + dir * x) * 30), true)
            assertEquals(PLAYER, sample(0, 0.0))
            assertEquals(PLAYER, sample(50, .20))
            assertEquals(STILL, sample(60, .24))
            assertEquals(STILL, sample(120, .33))
            // (slow from 180 ms on: 120 ms of it, seen by five frames)
            assertEquals(STILL, sample(180, .36))
            for (k in 1..5) assertEquals(STILL, sample(180L + k * 20, .36 + k * .005))
            assertEquals(STILL, sample(299, .39))
            assertEquals(PLAYER, sample(300, .391))
        }
    }

    @Test fun lagMustPersistAndOnlyOneRetryWhileStalled() {
        val drive = ScrubDrive(30.0, "auto")
        fun tick(t: Long, lag: Long) = drive.sample(t, 1.0, 30 - lag, true)
        // (its first 350 ms are for getting going)
        assertEquals(PLAYER, tick(0, 5))
        assertEquals(PLAYER, tick(349, 5))
        assertEquals(PLAYER, tick(360, 5))
        assertEquals(PLAYER, tick(400, 4))
        assertEquals(PLAYER, tick(410, 5))
        assertEquals(PLAYER, tick(509, 5))
        assertEquals(STILL, tick(510, 5))
        for (t in 530L..630L step 20) assertEquals(STILL, tick(t, 5))
        assertEquals(PLAYER, tick(650, 5))
        // still behind after as long again: stills for good
        for (t in 660L..1200L step 10) tick(t, 5)
        assertEquals(STILL, tick(1210, 5))
        assertEquals(STILL, tick(2000, 5))
    }

    @Test fun countOnlyWholeScenesAndRequireDemand() {
        fun run(interval: Int, speed: Double): ScrubDrive {
            val d = ScrubDrive(30.0, "auto")
            for (i in 0..75) {
                val pos = i * .01 * speed
                d.sample(i * 10L, pos, Math.round(pos * 30), i % interval == 0)
            }
            return d
        }
        assertFalse(run(10, 1.5).limited)
        assertFalse(run(20, 1.0).limited)
        assertFalse(run(30, .1).limited)
        val slow = run(30, 1.0)
        assertTrue(slow.limited)
        assertEquals(STILL, slow.mode)
        val meter = ScrubDrive.Meter()
        repeat(5) { k -> meter.record(150, 4, if (k < 2) 1 else 0) }
        assertEquals(STILL, ScrubDrive(30.0, "auto", meter).mode)
        assertEquals(STILL, ScrubDrive(30.0, "off").mode)
        assertEquals(PLAYER, ScrubDrive(30.0, "on", meter).sample(0, 1.0, 0, false))
    }

    @Test fun lockstepTimeoutNeverRevealsAnIncompleteScene() {
        val d = ScrubDrive(30.0, "auto")
        assertTrue(d.issue(0, 1, null, true, false))
        assertFalse(d.issue(149, 2, 1, true, false))
        assertTrue(d.issue(150, 3, 1, true, false))
        assertTrue(d.issue(151, 4, 3, true, true))
        assertFalse(d.issue(152, 4, 4, false, true))
        assertTrue(d.issue(153, 5, 4, false, false))
    }

    @Test fun movingTextureCannotConfirmTheExactLanding() {
        val receipt = LayerLanding()
        receipt.seek(10)
        receipt.plain(0, 9, drag = true)
        assertFalse(receipt.shown(0, 9, 10, drag = true))
        assertTrue(receipt.shown(0, 9, 11, drag = true))
        assertFalse(receipt.shown(0, 9, 11))
        receipt.picked(0, 9)
        assertTrue(receipt.shown(0, 9, 11))
    }

    @Test fun firstEligibleTimeExcludesThePreviousHalfSlot() {
        val g = FrameGrid(25.0)
        assertEquals(0L, g.dragStartUs(0))
        assertEquals(20_001L, g.dragStartUs(1))
        assertEquals(1L, g.slotOf(g.dragStartUs(1) + FrameGrid.LEAD_US))
        assertEquals(0L, g.slotOf(g.dragStartUs(1) - 1 + FrameGrid.LEAD_US))
    }

    /** The drag begins with the touch slop's leap: ten slots at once, the player's first picture still on its way. */
    @Test fun theFirstPictureIsWaitedFor() {
        val d = ScrubDrive(30.0, "auto")
        for (ms in 0L..300L step 10) assertEquals(PLAYER, d.sample(ms, 5.0 + ms * 1.0 / 1000, 140, true))
        for (ms in 310L..460L step 10) d.sample(ms, 5.3, 140, true)
        assertEquals(STILL, d.mode)
    }

    /** 90 ms without a single finger event or frame in the middle of a fast drag is no slow finger. */
    @Test fun aGapInTheEventsIsNoSlowFinger() {
        val d = ScrubDrive(30.0, "auto")
        var ms = 0L
        while (ms <= 300) { d.sample(ms, ms * 3.0 / 1000, Math.round(ms * .09), true); ms += 10 }
        assertEquals(STILL, d.mode)
        val stood = 300 * 3.0 / 1000
        assertEquals(STILL, d.sample(395, stood, 27, true))
        assertEquals(STILL, d.sample(440, stood, 27, true))
        ms = 450
        while (ms <= 700) { assertEquals(STILL, d.sample(ms, ms * 3.0 / 1000, 27, true)); ms += 10 }
    }

    /** The player takes over from the still as soon as it is the nearer of the two, not only on the very place. */
    @Test fun theNearerPictureShows() {
        val same = { _: Long, _: Long -> true }
        assertTrue(ScrubDrive.reveals(true, 94, 100, 80, same))
        assertFalse(ScrubDrive.reveals(true, 94, 100, 97, same))
        assertFalse(ScrubDrive.reveals(false, 94, 100, 80, same))
        assertFalse(ScrubDrive.reveals(true, 94, 100, null, same))
        assertTrue(ScrubDrive.reveals(true, 99, 100, null, same))
        assertFalse("nothing drawn yet", ScrubDrive.reveals(true, null, 100, 80, same))
    }

    /** The magnet holds the finger on a cut (slot 100), the still right there: only the new clip's own picture takes over. */
    @Test fun theClipBeforeNeverFlashesAtACut() {
        val same = { a: Long, b: Long -> (a < 100) == (b < 100) }
        assertFalse("one slot before is another clip", ScrubDrive.reveals(true, 99, 100, 100, same))
        assertFalse(ScrubDrive.reveals(true, 99, 101, 105, same))
        assertFalse("no nearer than the still", ScrubDrive.reveals(true, 101, 100, 100, same))
        assertTrue(ScrubDrive.reveals(true, 100, 100, 100, same))
        assertTrue("the still is the wrong clip's", ScrubDrive.reveals(true, 105, 100, 99, same))
    }

    @Test fun aPictureCountsWhenItIsDrawnNotWhenItIsReleased() {
        val f = se.gendut.klipp.engine.DrawnFrames()
        assertNull(f.latest(100))
        f.add(1000, 50); f.add(2000, 90)
        assertEquals(1000L, f.latest(89)); assertEquals(2000L, f.latest(90))
        repeat(20) { f.add(it.toLong(), 200L + it) }
        assertEquals(19L, f.latest(1000)); assertNull(f.latest(100))
        f.clear(); assertNull(f.latest(1000))
    }

    /** Dragged into another clip with the player well behind: the stills at once; behind within a clip is waited out. */
    @Test fun theWrongClipIsNotWaitedOut() {
        val d = ScrubDrive(30.0, "auto")
        assertEquals(PLAYER, d.sample(0, 10.0, 300, true))
        assertEquals(PLAYER, d.sample(10, 9.9, 300, true, otherScene = true))
        assertEquals(PLAYER, d.sample(20, 9.8, 294, true, otherScene = false))
        assertEquals(STILL, d.sample(30, 9.8, 300, true, otherScene = true))
        assertEquals("cut", d.reason)
        assertEquals(PLAYER, ScrubDrive(30.0, "on").sample(0, 9.0, 300, true, otherScene = true))
    }
}
