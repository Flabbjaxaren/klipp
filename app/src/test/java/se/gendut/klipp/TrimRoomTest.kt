package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.outEdgeRoom

/**
 * How far the controller lets a clip's end trim reach (source seconds): to the file's end for a clip that plays forward,
 * back to the file's start for a reversed one, and – for a freeze frame, which shows its one frame however long it is –
 * no file limit at all (reversed, its source in: the engine moves that back as its end goes out).
 */
class TrimRoomTest {
    @Test fun aFreezeFramesEndHasNoFileLimit() {
        // a 2 s freeze 1 s before the end of a 10 s file: held time + length passes the end
        var probed = false
        assertNull(outEdgeRoom(reverse = false, hold = true, sourceIn = 9.0, duration = 2.0, speed = 1.0) { probed = true; 10.0 })
        // (the file isn't asked for its length)
        assertEquals(false, probed)
        assertNull(outEdgeRoom(reverse = false, hold = true, sourceIn = 5.0, duration = 2.0, speed = 2.0) { 10.0 })
        assertEquals(9.0, outEdgeRoom(reverse = true, hold = true, sourceIn = 9.0, duration = 2.0, speed = 1.0) { 10.0 }!!, 1e-9)
    }

    @Test fun clipsThatPlayKeepTheirFilesLimits() {
        assertEquals(10.0 - (3.0 + 4.0 * 1.5), outEdgeRoom(reverse = false, hold = false, sourceIn = 3.0, duration = 4.0, speed = 1.5) { 10.0 }!!, 1e-9)
        assertEquals(3.0, outEdgeRoom(reverse = true, hold = false, sourceIn = 3.0, duration = 4.0, speed = 1.5) { 10.0 }!!, 1e-9)
        // the file's length not known: no limit
        assertNull(outEdgeRoom(reverse = false, hold = false, sourceIn = 3.0, duration = 4.0, speed = 1.0) { null })
    }
}
