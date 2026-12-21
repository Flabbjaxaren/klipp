package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Placement
import se.gendut.klipp.engine.toSettings

/**
 * An overlay placed beyond the frame's edge (a title bouncing in, a clip sliding in) must not fail the export: Media3's
 * overlay settings throw for an anchor outside −1..1 (found on the phone: "Video frame processing error").
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlacementRangeTest {
    @Test fun anAnchorOutsideTheFrameIsPassedOnAsItIs() {
        val s = Placement(-0.8f, -0.7f, -1.35f, -0.7f, 1f, 0f, 1f).toSettings(9 / 16f)
        assertEquals(-1.35f, s.backgroundFrameAnchor.first, 0f)
        assertEquals(-0.8f, s.overlayFrameAnchor.first, 0f)
        // a clip slid out to the right, and one with no size
        assertEquals(1.5f, se.gendut.klipp.engine.Placement(0f, 0f, 1.5f, 0f, 0f, 30f, 2f).toSettings(1f).backgroundFrameAnchor.first, 0f)
    }
}
