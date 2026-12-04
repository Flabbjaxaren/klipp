package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** A cut leaves at least a frame on each side, in the project's own frames – not 40 ms. */
class CutPointTest {
    private val was = projectFps
    @After fun back() { projectFps = was }

    private fun clip(start: Float, length: Float) = Clip(1, "c", ClipKind.VIDEO, 2, start, length, 0f, 100f, 0)

    @Test fun oneFrameFromAnEdgeIsACutAtSixtyFramesASecond() {
        projectFps = 60.0
        val c = clip(start = 1f, length = 2f)
        // one and two frames in from each edge: cuts
        assertEquals(1f + 1f / 60, cutPoint(c, 1f + 1f / 60)!!, 1e-5f)
        assertEquals(1f + 2f / 60, cutPoint(c, 1f + 2f / 60)!!, 1e-5f)
        assertEquals(3f - 1f / 60, cutPoint(c, 3f - 1f / 60)!!, 1e-5f)
        // on the edges, or off the clip: none
        assertNull(cutPoint(c, 1f))
        assertNull(cutPoint(c, 3f))
        assertNull(cutPoint(c, 5f))
    }

    @Test fun oneFrameFromAnEdgeIsACutAtTwentyFiveToo() {
        projectFps = 25.0
        val c = clip(start = 0f, length = 1f)
        assertEquals(0.04f, cutPoint(c, 0.04f)!!, 1e-5f)
        assertEquals(0.96f, cutPoint(c, 0.96f)!!, 1e-5f)
        // a time between frames lands on the nearest one, as the engine cuts
        assertEquals(0.52f, cutPoint(c, 0.515f)!!, 1e-5f)
        assertNull(cutPoint(c, 0.015f))
    }

    @Test fun theRazorAcrossTracksFollowsTheSameRule() {
        projectFps = 60.0
        val a = clip(start = 1f, length = 2f)
        val b = clip(start = 1f + 1f / 60, length = 2f).copy(id = 2, track = 3)
        // at a's first frame boundary: a is cut, b starts there – nothing to cut of it
        assertEquals(listOf(1L), TimelineTools.razorCuts(listOf(a, b), 1f + 1f / 60, 0..5).map { it.id })
    }
}
