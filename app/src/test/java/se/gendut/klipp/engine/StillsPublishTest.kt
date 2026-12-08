package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.nio.file.Files

/** The alpha.14 review's B15: a picture's write that fails partway leaves no file in the project's media folder. */
class StillsPublishTest {
    @Test fun aFailedWriteLeavesNothing() {
        val dir = Files.createTempDirectory("media").toFile()
        val out = java.io.File(dir, "pic.jpg")
        try {
            Stills.publish(out) { o -> o.write(ByteArray(4096)); throw java.io.IOException("No space left on device") }
            fail("it threw")
        } catch (e: java.io.IOException) {}
        assertEquals("nothing left: ${dir.list()?.toList()}", 0, dir.list()!!.size)
        Stills.publish(out) { o -> o.write(byteArrayOf(1, 2, 3)) }
        assertTrue(out.exists()); assertEquals(3L, out.length())
        assertFalse(java.io.File(dir, "pic.jpg.part").exists())
        dir.deleteRecursively()
    }
}
