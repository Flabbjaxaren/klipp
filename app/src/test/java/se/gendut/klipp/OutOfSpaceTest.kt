package se.gendut.klipp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.outOfSpace
import java.io.IOException

/** A full phone is told from other write errors, also when it is only the cause (the four-phone trial's storage test). */
class OutOfSpaceTest {
    @Test fun aFullDiskIsKnownAlsoAsTheCause() {
        assertTrue(outOfSpace(IOException("write failed: ENOSPC (No space left on device)")))
        assertTrue(outOfSpace(IllegalStateException("wrapped", IOException("No space left on device"))))
        assertFalse(outOfSpace(IOException("write failed: EIO (I/O error)")))
        assertFalse(outOfSpace(IOException()))
        assertFalse(outOfSpace(null))
    }
}
