package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

/** The keyframe graph's value scale: moved, zoomed and grown to show a dragged point. */
class GraphRangeTest {
    @Test fun panMovesBothEnds() {
        assertEquals(60.0 to 110.0, panRange(50.0 to 100.0, 10.0))
    }

    @Test fun zoomIsAroundTheMiddleWithinLimits() {
        assertEquals(25.0 to 125.0, zoomRange(50.0 to 100.0, 2.0))
        assertEquals(62.5 to 87.5, zoomRange(50.0 to 100.0, 0.5))
        // never into nothing, never endless
        val tiny = zoomRange(99.0 to 101.0, 1e-9)
        assertEquals(0.02, tiny.second - tiny.first, 1e-9)
        val huge = zoomRange(0.0 to 1.0, 1e12)
        assertEquals(1e6, huge.second - huge.first, 1e-3)
    }

    @Test fun aDraggedPointPastAnEndGrowsTheScale() {
        val r = 50.0 to 100.0
        assertSame(r, rangeShowing(r, 75.0))
        assertEquals(50.0 to 152.0, rangeShowing(r, 150.0))
        assertEquals(-2.0 to 100.0, rangeShowing(r, 0.0))
    }
}
