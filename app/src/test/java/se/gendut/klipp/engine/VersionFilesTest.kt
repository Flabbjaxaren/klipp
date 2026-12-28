package se.gendut.klipp.engine

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** The alpha.14 review's B02: a kept version is listed only whole – its project file with its side file. */
class VersionFilesTest {
    private val root = Files.createTempDirectory("versions").toFile()
    private val dir = File(root, "versions/p1")
    private val pf = File(root, "p1.fcproj").apply { writeText("project ".repeat(200)) }
    private val mf = File(root, "p1.media.json").apply { writeText("""{"meta":{"clips":3}}""") }
    private val realCopy = VersionFiles.copy

    @After fun tearDown() { VersionFiles.copy = realCopy; root.deleteRecursively() }

    @Test fun aVersionIsAWholePair() {
        assertTrue(VersionFiles.keep(dir, pf, mf, 1_000_000, 600_000, 20))
        assertEquals(listOf(1_000_000L), VersionFiles.stamps(dir))
        assertEquals(pf.readText(), File(dir, "1000000.fcproj").readText())
        assertEquals(mf.readText(), File(dir, "1000000.media.json").readText())
        assertTrue(dir.listFiles()!!.none { it.name.endsWith(".part") })
        // (not again within the interval)
        assertFalse(VersionFiles.keep(dir, pf, mf, 1_100_000, 600_000, 20))
    }

    /** A copy that fails partway (the disk full) leaves nothing listed and nothing behind. */
    @Test fun aFailedCopyLeavesNoVersion() {
        for (failOn in listOf("media.json", "fcproj")) {
            dir.deleteRecursively()
            VersionFiles.copy = { from, to ->
                if (to.name.contains(failOn)) { to.writeText("half"); throw java.io.IOException("No space left on device") }
                from.copyTo(to, overwrite = true)
            }
            try { VersionFiles.keep(dir, pf, mf, 2_000_000, 600_000, 20); fail("it threw") } catch (e: java.io.IOException) {}
            assertEquals("failing on $failOn", emptyList<Long>(), VersionFiles.stamps(dir))
            assertTrue("failing on $failOn: ${dir.list()?.toList()}", dir.listFiles().orEmpty().isEmpty())
        }
    }

    /** What a death left (a project file alone, a side alone, part files) isn't listed, and the next keep clears it. */
    @Test fun whatADeathLeftIsNotListed() {
        dir.mkdirs()
        File(dir, "5.fcproj").writeText("x")                 // the old order's death: the project file without its side
        File(dir, "6.media.json").writeText("{}")            // the new order's: the side without its project file
        File(dir, "7.fcproj.part").writeText("x")
        assertEquals(emptyList<Long>(), VersionFiles.stamps(dir))
        assertTrue(VersionFiles.keep(dir, pf, mf, 3_000_000, 600_000, 20))
        assertEquals(listOf(3_000_000L), VersionFiles.stamps(dir))
        assertFalse(File(dir, "6.media.json").exists()); assertFalse(File(dir, "7.fcproj.part").exists())
    }

    /** Versions made while the phone's clock was ahead stopped all new ones until it had caught up; they also go first. */
    @Test fun aClockSetBackDoesntStopNewVersions() {
        for (i in 7..9) assertTrue(VersionFiles.keep(dir, pf, mf, i * 1_000_000L, 600_000, 3))
        assertTrue("the clock put right", VersionFiles.keep(dir, pf, mf, 2_000_000, 600_000, 3))
        assertEquals(setOf(2_000_000L, 8_000_000L, 9_000_000L), VersionFiles.stamps(dir).toSet())
        assertFalse("still not again within the interval", VersionFiles.keep(dir, pf, mf, 2_100_000, 600_000, 3))
        assertTrue(VersionFiles.keep(dir, pf, mf, 3_000_000, 600_000, 3))
        assertEquals(setOf(2_000_000L, 3_000_000L, 9_000_000L), VersionFiles.stamps(dir).toSet())
    }

    /** Older versions go only once the new one is published – a failed keep prunes nothing. */
    @Test fun pruningAfterPublishing() {
        for (i in 1..3) VersionFiles.keep(dir, pf, mf, i * 1_000_000L, 600_000, 3)
        assertEquals(setOf(1_000_000L, 2_000_000L, 3_000_000L), VersionFiles.stamps(dir).toSet())
        VersionFiles.copy = { _, _ -> throw java.io.IOException("full") }
        runCatching { VersionFiles.keep(dir, pf, mf, 4_000_000, 600_000, 3) }
        assertEquals(3, VersionFiles.stamps(dir).size)
        VersionFiles.copy = realCopy
        VersionFiles.keep(dir, pf, mf, 5_000_000, 600_000, 3)
        assertEquals(setOf(2_000_000L, 3_000_000L, 5_000_000L), VersionFiles.stamps(dir).toSet())
    }
}
