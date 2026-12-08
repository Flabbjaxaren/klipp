package se.gendut.klipp.engine

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files

/** The alpha.14 review's B14: part files a speech run left behind go; a run's still being written stays. */
class SpeechFileTempTest {
    @Test fun leftPartFilesAreSwept() {
        val dir = Files.createTempDirectory("speech").toFile()
        val now = System.currentTimeMillis()
        val old = java.io.File(dir, "abc.123.tmp").apply { writeText("x"); setLastModified(now - 60 * 60_000L) }
        val fresh = java.io.File(dir, "def.456.tmp").apply { writeText("x"); setLastModified(now - 1000) }
        val done = java.io.File(dir, "abc.wav").apply { writeText("x"); setLastModified(now - 60 * 60_000L) }
        SpeechFile.sweepTemps(dir, now)
        assertFalse(old.exists())
        assertTrue("a run still going keeps its part", fresh.exists())
        assertTrue("a finished speech file stays", done.exists())
        dir.deleteRecursively()
    }
}
