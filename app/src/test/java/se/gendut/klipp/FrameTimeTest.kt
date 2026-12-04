package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import se.gendut.klipp.engine.FrameTime
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.secToTicks

/** Timeline edges land on exactly the same tick as the neighbor's edge, despite Float seconds in the app. */
class FrameTimeTest {
    @Test fun floatEdgeLandsExactlyOnNeighbour() {
        for (fps in listOf(25.0, 30.0, 24.0, 50.0, 60.0, 30000.0 / 1001, 24000.0 / 1001, 60000.0 / 1001)) {
            val (n, d) = FrameTime.rate(fps)
            for (frame in listOf(1L, 1263L, 2126L, 10_000L, 54_321L)) {
                // the neighbor's edge in the engine: exact frame boundary
                val exact = frame * (TICKS_PER_SECOND * d / n)
                // the app's Float value for the same edge (as the timeline holds it)
                val f = (exact.toDouble() / TICKS_PER_SECOND).toFloat()
                assertEquals("fps $fps frame $frame", exact, FrameTime.ticks(f.toDouble(), fps))
            }
        }
        // this is what the bug looked like before: Float rounding put an edge ~1 µs off (an overlap that became a tiny piece)
        val exact = 2126L * TICKS_PER_SECOND / 25
        assertNotEquals(exact, secToTicks((exact.toDouble() / TICKS_PER_SECOND).toFloat().toDouble()))
    }

    @Test fun roundsToNearestFrame() {
        assertEquals(TICKS_PER_SECOND / 25 * 3, FrameTime.ticks(0.13, 25.0))
        assertEquals(0L, FrameTime.ticks(0.01, 25.0))
    }

    /** F31: a source mark stays on the file's own frame – a 60 fps clip in a 25 fps project keeps every one of its frames. */
    @Test fun sourceMarksStayOnTheFilesOwnFrames() {
        val tps = se.gendut.klipp.engine.TICKS_PER_SECOND
        for (k in 0..240) {
            val t = se.gendut.klipp.engine.FrameTime.markTicks(k / 60.0, 60.0, 25.0)
            assertEquals("frame $k", k * tps / 60, t)
        }
        // a sound file (no frames of its own): the project's
        assertEquals(se.gendut.klipp.engine.FrameTime.ticks(0.04, 25.0), se.gendut.klipp.engine.FrameTime.markTicks(0.04, null, 25.0))
    }

    /** F36: Open in Source gives the clip back whole – Out is its last frame of the file's own length. */
    @Test fun openInSourceGivesTheClipBackWhole() {
        // a 2 s clip of a 60 fps file in a 25 fps project: the engine's end is Out + 1/60
        val (inT, outT) = se.gendut.klipp.engine.FrameTime.copyMarks(1.0, 2.0, 1.0, 60.0, 25.0)
        assertEquals(1.0, inT, 1e-9)
        assertEquals(3.0, outT + 1.0 / 60, 1e-9)
        // the project's own rate when the file has none (sound)
        assertEquals(3.0, se.gendut.klipp.engine.FrameTime.copyMarks(1.0, 2.0, 1.0, null, 25.0).second + 0.04, 1e-9)
    }
}
