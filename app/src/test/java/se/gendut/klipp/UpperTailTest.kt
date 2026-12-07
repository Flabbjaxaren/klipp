package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.CompositionBuilder

/**
 * An upper layer's clip plays a little past its end (hidden), for the frames a decoder holds back at a cut. A clip that
 * plays to the end of its file has nothing to play past with: its item ended at the clip's end while the layer counted
 * on from 0.2 s later, and the export lost those slots (five frames at 25 fps where a clip on V2 ended with its file).
 */
class UpperTailTest {
    @Test fun theTailIsNoLongerThanTheFileGoesOn() {
        // plenty left in the file: the whole tail
        assertEquals(0.2, CompositionBuilder.upperTail(0.2, 3.0, 25.0), 1e-9)
        // the clip ends with its file: none
        assertEquals(0.0, CompositionBuilder.upperTail(0.2, 0.0, 25.0), 1e-9)
        assertEquals(0.0, CompositionBuilder.upperTail(0.2, 0.03, 25.0), 1e-9)
        // a few frames left: those, less one (a file's length may run past its last frame)
        assertEquals(0.08, CompositionBuilder.upperTail(0.2, 0.12, 25.0), 1e-9)
        assertEquals(0.0, CompositionBuilder.upperTail(0.2, 0.04, 25.0), 1e-9)
        // the room to the layer's next clip still limits it
        assertEquals(0.08, CompositionBuilder.upperTail(0.08, 3.0, 25.0), 1e-9)
        // a file of unknown length: as before
        assertEquals(0.2, CompositionBuilder.upperTail(0.2, null, 25.0), 1e-9)
        // another frame rate
        assertEquals(2.0 / 60, CompositionBuilder.upperTail(0.2, 3.5 / 60, 60.0), 1e-9)
    }
}
