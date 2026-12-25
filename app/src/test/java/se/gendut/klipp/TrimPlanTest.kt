package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameTime
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.TrimPlan
import se.gendut.klipp.engine.secToTicks
import kotlin.random.Random

/** A trim's edge and distance: on a whole frame, and never beyond what the file holds. */
class TrimPlanTest {
    private fun clip(start: Double = 10.0, duration: Double = 4.0, sourceIn: Double = 3.0, speed: Double = 1.0, reverse: Boolean = false, hold: Double? = null) =
        ClipSnap(1, 7, "a", start, duration, sourceIn, speed, null, reverse = reverse, hold = hold)

    private fun start(c: ClipSnap?, by: Float, fileLength: Double? = 20.0) = TrimPlan.of(c, by, 0.0, 25.0) { fileLength }
    private fun end(c: ClipSnap?, by: Double, fileLength: Double? = 20.0) = TrimPlan.of(c, 0f, by, 25.0) { fileLength }
    private fun frames(n: Int) = n * TICKS_PER_SECOND / 25

    @Test fun theDraggedEdgeIsTheOneThatMoves() {
        assertTrue(start(clip(), 1f).startEdge)
        assertFalse(end(clip(), 1.0).startEdge)
    }

    @Test fun anEdgeLandsOnTheNearestWholeFrame() {
        assertEquals(frames(3), start(clip(), 0.13f).delta)
        assertEquals(-frames(3), start(clip(), -0.13f).delta)
        assertEquals(frames(3), end(clip(), 0.13).delta)
        assertEquals(-frames(3), end(clip(), -0.13).delta)
    }

    @Test fun aClipBetweenTwoFramesEndsUpOnAFrame() {
        val c = clip(start = 10.01)
        assertEquals(FrameTime.ticks(11.0, 25.0), secToTicks(c.start) + start(c, 1f).delta)
    }

    @Test fun theStartStopsAtTheFilesStart() {
        assertEquals(-secToTicks(3.0), start(clip(sourceIn = 3.0), -5f).delta)
        // twice the speed: 3 s of file last 1.5 s on the timeline
        assertEquals(-secToTicks(1.5), start(clip(sourceIn = 3.0, speed = 2.0), -5f).delta)
    }

    @Test fun theEndStopsAtTheFilesEnd() {
        assertEquals(secToTicks(1.0), end(clip(sourceIn = 3.0, duration = 4.0), 5.0, fileLength = 8.0).delta)
        assertEquals(secToTicks(2.0), end(clip(sourceIn = 3.0, duration = 4.0, speed = 0.5), 5.0, fileLength = 6.0).delta)
    }

    @Test fun aReversedClipHasItsLimitsTheOtherWayRound() {
        val c = clip(sourceIn = 3.0, duration = 4.0, reverse = true)
        assertEquals(-secToTicks(1.0), start(c, -5f, fileLength = 8.0).delta)
        assertEquals(secToTicks(3.0), end(c, 5.0, fileLength = 8.0).delta)
    }

    @Test fun aFreezeFrameHasNoFileToRunOutOf() {
        val c = clip(sourceIn = 3.0, hold = 3.0)
        assertEquals(-secToTicks(5.0), start(c, -5f, fileLength = 4.0).delta)
        assertEquals(secToTicks(5.0), end(c, 5.0, fileLength = 4.0).delta)
    }

    @Test fun aFileOfUnknownLengthSetsNoLimit() {
        assertEquals(secToTicks(5.0), end(clip(), 5.0, fileLength = null).delta)
        assertEquals(-secToTicks(5.0), start(clip(reverse = true), -5f, fileLength = null).delta)
    }

    @Test fun aClipPastItsFilesEndIsNotCutByADragThatLengthensIt() {
        val c = clip(sourceIn = 3.0, duration = 4.0)
        assertEquals(0L, end(c, 1.0, fileLength = 6.0).delta)
        assertEquals(-frames(5), end(c, -0.2, fileLength = 6.0).delta)
    }

    @Test fun aClipTheEngineDoesNotKnowMovesByWholeFrames() {
        assertEquals(-frames(3), start(null, -0.13f).delta)
        assertEquals(frames(3), end(null, 0.13).delta)
    }

    @Test fun noTrimEverReadsOutsideTheFile() {
        val r = Random(29)
        val rates = listOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0, 100.0)
        repeat(20_000) {
            val fps = rates.random(r)
            val file = r.nextDouble(1.0, 600.0)
            val speed = r.nextDouble(0.1, 8.0)
            val used = r.nextDouble(0.1, file)
            val c = clip(start = r.nextDouble(0.0, 3600.0), duration = used / speed, sourceIn = r.nextDouble(0.0, file - used + 1e-9), speed = speed, reverse = r.nextBoolean())
            val atStart = r.nextBoolean()
            val by = r.nextDouble(-c.duration, c.duration * 2)
            val plan = if (atStart) TrimPlan.of(c, -by.toFloat(), 0.0, fps) { file } else TrimPlan.of(c, 0f, by, fps) { file }
            val longer = (if (plan.startEdge) -plan.delta else plan.delta).toDouble() / TICKS_PER_SECOND * speed
            val before = if (plan.startEdge != c.reverse) longer else 0.0
            val after = longer - before
            val what = "$c, $plan at $fps fps, file $file s"
            assertTrue("before the file's start: $what", c.sourceIn - before > -1e-6)
            assertTrue("after the file's end: $what", c.sourceIn + used + after < file + 1e-6)
        }
    }
}
