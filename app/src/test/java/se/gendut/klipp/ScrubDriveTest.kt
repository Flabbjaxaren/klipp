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
        assertTrue("as near: the player's is the sharper", ScrubDrive.reveals(true, 97, 100, 97, same))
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

    /** The vivo: the finger on 136, the still already 138, the player's 134 – shown, the picture stepped back. */
    @Test fun thePictureNeverStepsBackAgainstTheFinger() {
        val same = { _: Long, _: Long -> true }
        assertFalse(ScrubDrive.reveals(true, 134, 136, 138, same, onward = 1))
        assertFalse("not even on the place", ScrubDrive.reveals(true, 136, 136, 138, same, onward = 1))
        assertTrue("the same picture", ScrubDrive.reveals(true, 134, 136, 134, same, onward = 1))
        assertTrue(ScrubDrive.reveals(true, 138, 139, 138, same, onward = 1))
        assertFalse("the other way", ScrubDrive.reveals(true, 138, 136, 134, same, onward = -1))
        assertTrue(ScrubDrive.reveals(true, 134, 136, 138, same, onward = -1))
        assertTrue("at rest the place's own picture", ScrubDrive.reveals(true, 136, 136, 138, same))
        val cut = { a: Long, b: Long -> (a < 138) == (b < 138) }
        assertTrue("the still is of the next clip", ScrubDrive.reveals(true, 134, 136, 138, cut, onward = 1))
    }

    /** What the monitor shows after the switch back: ms since it, slot, whether it is the player's. */
    private class Seen(val ms: Long, val slot: Long, val player: Boolean)

    /**
     * Fast, then 1 s/s; from the switch to the player on the stills follow the finger, one every [step] slots, the nearest.
     * The player's first picture is drawn [first] ms after the switch (null: never), [late] ms behind the finger from then on.
     */
    private fun back(fps: Double, step: Int, dir: Int, phase: Int, first: Long?, late: Int): List<Seen> {
        val d = ScrubDrive(fps, "auto")
        val places = ArrayList<Double>()
        var pos = 10.0 + phase / fps
        var since = -1L
        var uncovered = false
        var held = false
        var still = 0L
        val out = ArrayList<Seen>()
        for (ms in 0L..800L step 10) {
            pos += dir * 0.01 * if (ms <= 200) 3.0 else 1.0
            places += pos
            val target = Math.round(pos * fps)
            val drawn = Math.round(places[maxOf(0, places.size - 1 - late / 10)] * fps)
            val mode = d.sample(ms, pos, drawn, true)
            if (since < 0 && ms > 200 && mode == PLAYER) since = ms
            if (since < 0) continue
            assertEquals(PLAYER, mode)
            if (!held) still = Math.round(target.toDouble() / step) * step
            val seen = drawn.takeIf { first != null && ms - since >= first }
            if (!uncovered) uncovered = ScrubDrive.reveals(seen != null, seen, target, still, { _, _ -> true }, d.onward)
            held = !uncovered && d.holds(ms, seen, still)
            out += Seen(ms - since, if (uncovered) drawn else still, uncovered)
        }
        return out
    }

    /** The longest time one picture stood. */
    private fun gap(all: List<Seen>): Long {
        var at = all.first().ms
        var most = 0L
        for ((a, b) in all.zipWithNext()) if (a.slot != b.slot) { most = maxOf(most, b.ms - at); at = b.ms }
        return most
    }

    private fun everyWayBack(first: Long?, check: (String, Int, List<Seen>) -> Unit) {
        for ((fps, step) in listOf(25.0 to 4, 60.0 to 10)) for (dir in listOf(1, -1)) for (phase in 0 until step) for (late in listOf(50, 70, 90))
            check("$fps fps, way $dir, phase $phase, first $first, $late ms late", dir, back(fps, step, dir, phase, first, late))
    }

    /** As far behind the finger as the stills are ahead of it, the player still takes over soon and without a step back. */
    @Test fun thePlayerComesBackSoonAndNeverAgainstTheFinger() {
        for (first in 0L..160L step 10) everyWayBack(first) { what, dir, all ->
            for ((a, b) in all.zipWithNext()) assertTrue("$what: ${a.slot} to ${b.slot} at ${b.ms} ms", (b.slot - a.slot) * dir >= 0)
            val shown = all.firstOrNull { it.player }?.ms
            // (at most until the player has reached the still ahead of the finger)
            assertTrue("$what: shown at $shown ms", shown != null && shown <= first + 200)
            assertTrue("$what: ${gap(all)} ms", gap(all) <= 230)
        }
    }

    /** Held only once the player has drawn, only while it is behind the still on the finger's way, and only so long. */
    @Test fun aStillIsHeldOnlyForAPlayerThatDraws() {
        for (dir in listOf(1, -1)) {
            val d = ScrubDrive(25.0, "auto")
            var ms = 0L
            var pos = 10.0
            fun go(speed: Double) { ms += 10; pos += dir * 0.01 * speed; d.sample(ms, pos, Math.round(pos * 25), true) }
            repeat(20) { go(3.0) }
            assertFalse("the stills' turn", d.holds(ms, 100, 100L + dir * 2))
            while (d.mode == STILL) go(1.0)
            repeat(10) { go(1.0); assertFalse("nothing drawn", d.holds(ms, null, 100L + dir * 2)) }
            val from = ms
            assertTrue(d.holds(ms, 100, 100L + dir * 2))
            assertFalse("caught up", d.holds(ms, 100, 100))
            assertFalse("past it", d.holds(ms, 100, 100L - dir))
            while (ms < from + ScrubDrive.HOLD_MS - 10) { go(1.0); assertTrue(d.holds(ms, 100, 100L + dir * 2)) }
            go(1.0)
            assertFalse("not for ever", d.holds(ms, 100, 100L + dir * 2))
        }
    }

    /** The vivo at 60 fps: no picture of the player's before the next split. The stills go on as if it had never been tried. */
    @Test fun thePictureNeverStandsForAPlayerThatDoesNotCome() {
        everyWayBack(null) { what, _, all ->
            assertTrue(what, all.none { it.player })
            assertTrue("$what: ${gap(all)} ms", gap(all) <= 180)
        }
    }

    /** The way is known from the switch on, turns with the finger, and is given up at rest and after [ScrubDrive.ONWARD_MS]. */
    @Test fun theWayFollowsTheFinger() {
        for (dir in listOf(1, -1)) for (then in listOf(1, -1, 0)) {
            val d = ScrubDrive(25.0, "auto")
            var pos = 10.0
            var since = -1L
            for (ms in 0L..1000L step 10) {
                pos += dir * 0.01 * if (ms <= 200) 3 else if (since < 0 || ms - since < 30) 1 else then
                val mode = d.sample(ms, pos, Math.round(pos * 25), true)
                if (since < 0 && ms > 200 && mode == PLAYER) since = ms
                if (since < 0) continue
                val after = ms - since
                if (after == 0L) assertEquals(dir, d.onward)
                if (after in 100L until ScrubDrive.ONWARD_MS) assertEquals("$dir $then $after ms", dir * then, d.onward)
                if (after >= ScrubDrive.ONWARD_MS) assertEquals(0, d.onward)
            }
            assertTrue(since > 0)
        }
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

    /** One slot every 40 ms at 25 fps, as on the vivo: the stills before the seek that stood still, then the player again. */
    @Test fun theStillsTakeOverBeforeASplitAndHandBackAfterIt() {
        for (dir in listOf(1, -1)) {
            val splits = setOf(68L, 69L)
            val d = ScrubDrive(25.0, "auto")
            val from = if (dir > 0) 2.4 else 3.1
            val modes = HashMap<Long, ScrubDrive.Mode>()
            val asked = ArrayList<Long>()
            for (ms in 0L..600L step 8) {
                val pos = from + dir * ms / 1000.0
                val slot = Math.round(pos * 25)
                modes[slot] = d.sample(ms, pos, slot, true, beforeSplit = slot in splits)
                if (d.issue(ms, slot, asked.lastOrNull(), false, true)) asked += slot
            }
            assertEquals(PLAYER, modes[if (dir > 0) 67L else 70L])
            for (slot in splits) assertEquals(STILL, modes[slot])
            assertTrue("$asked", asked.none { it in splits })
            assertEquals("the player again after it", PLAYER, d.mode)
            assertEquals("slow", d.reason)
        }
    }

    /** 60 fps over 25 fps material: no seek is sent among the six slots before the split at 168, from either side. */
    @Test fun noSeekIsSentBeforeASplitAt60() {
        val splits = (162L..167L).toSet()
        for (dir in listOf(1, -1)) {
            val d = ScrubDrive(60.0, "auto")
            val asked = ArrayList<Long>()
            for (ms in 0L..500L step 8) {
                val pos = (if (dir > 0) 2.5 else 3.0) + dir * ms / 1000.0
                val slot = Math.round(pos * 60)
                d.sample(ms, pos, slot, true, beforeSplit = slot in splits)
                if (d.issue(ms, slot, asked.lastOrNull(), false, true)) asked += slot
            }
            assertTrue("$asked", asked.none { it in splits })
            assertTrue("both sides: $asked", asked.any { it < 162 } && asked.any { it > 167 })
            assertEquals(PLAYER, d.mode)
        }
    }

    /** The way back after a split may take its time (the vivo: 460 ms); counted, two of them turned the player off for good. */
    @Test fun theWayBackAfterASplitIsNotThePlayersRate() {
        fun run(split: Boolean): Pair<Boolean, String> {
            val meter = ScrubDrive.Meter()
            var reason = ""
            repeat(3) {
                val d = ScrubDrive(60.0, "auto", meter)
                for (ms in 0L..800L step 10) {
                    val pos = 2.6 + ms / 1000.0
                    val slot = Math.round(pos * 60)
                    d.sample(ms, pos, if (split) minOf(slot, 161L) else 156L, true, beforeSplit = split && slot in 162L..167L)
                }
                reason = d.reason
            }
            return meter.limited to reason
        }
        assertEquals("the stills again, but only for now", false to "lag", run(split = true))
        assertTrue("without a split it counts", run(split = false).first)
    }

    @Test fun aSplitChangesNothingForAForcedModeOrARestingFinger() {
        fun run(policy: String, speed: Double): Pair<Set<ScrubDrive.Mode>, String> {
            val d = ScrubDrive(25.0, policy)
            val modes = HashSet<ScrubDrive.Mode>()
            for (ms in 0L..300L step 10) {
                val pos = 2.70 + speed * ms / 1000
                modes += d.sample(ms, pos, Math.round(pos * 25), true, beforeSplit = true)
            }
            return modes to d.reason
        }
        assertEquals(setOf(PLAYER) to "start", run("on", 0.3))
        assertEquals(setOf(STILL) to "off", run("off", 0.3))
        assertEquals(setOf(PLAYER) to "start", run("auto", 0.05))
        assertEquals("split", run("auto", 0.3).second)
    }

    /** Stopped on such a frame the finger gets the player's sharp picture, as elsewhere. */
    @Test fun aFingerThatStopsBeforeASplitGetsThePlayer() {
        val d = ScrubDrive(25.0, "auto")
        for (ms in 0L..100L step 10) d.sample(ms, 2.65 + ms * 0.0007, 67, true, beforeSplit = ms >= 70)
        assertEquals(STILL, d.mode)
        for (ms in 110L..400L step 10) d.sample(ms, 2.72, 67, true, beforeSplit = true)
        assertEquals(PLAYER, d.mode)
    }

    private fun swap(ms: Long) =
        ScrubSwap(listOf<(Long) -> Boolean>({ it == 1L }, { it == 2L }, { it == 3L }), ms)

    @Test fun lastDistinctSurfaceReleasesTheWaitingLayer() {
        val gate = swap(60_000)
        val worker = java.util.concurrent.FutureTask<Unit> { gate.beforeSwap(1) }
        val thread = Thread(worker).apply { isDaemon = true; start() }
        try {
            val end = System.nanoTime() + 5_000_000_000
            while (thread.state != Thread.State.TIMED_WAITING) {
                check(thread.isAlive && System.nanoTime() < end)
                Thread.yield()
            }
            gate.beforeSwap(0)
            gate.beforeSwap(1)
            assertTrue(gate.arrive(2))
            assertFalse(worker.isDone)
            gate.beforeSwap(3)
            worker.get(5, java.util.concurrent.TimeUnit.SECONDS)
        } finally {
            gate.cancel()
            thread.join(5_000)
        }
    }

    @Test fun aMissedFrameFreesEveryOtherSurface() {
        val gate = swap(0)
        gate.beforeSwap(1)
        assertFalse(gate.arrive(2))
        assertFalse(gate.arrive(3))
    }

    @Test fun anInterruptedLayerKeepsItsInterruptAndReleasesTheOthers() {
        val gate = swap(60_000)
        try {
            Thread.currentThread().interrupt()
            gate.beforeSwap(1)
            assertTrue(Thread.currentThread().isInterrupted)
            assertFalse(gate.arrive(2))
        } finally { Thread.interrupted() }
    }
}
