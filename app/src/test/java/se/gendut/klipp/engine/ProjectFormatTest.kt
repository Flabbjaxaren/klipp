package se.gendut.klipp.engine

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.nio.file.Files

/** The side file's version mark, and the originals kept of a project in an older format. */
@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class ProjectFormatTest {
    private val root = Files.createTempDirectory("format").toFile()
    private val dir = File(root, "versions/p1")
    private val pf = File(root, "p1.fcproj").apply { writeText("old project") }
    private val mf = File(root, "p1.media.json").apply { writeText("""{"meta":{"name":"a"}}""") }

    @After fun tearDown() { root.deleteRecursively() }

    private fun status(json: String) = ProjectFormat.status(JSONObject(json))

    private fun originals(end: String) = dir.listFiles().orEmpty().filter { it.name.startsWith("original-v15-") && it.name.endsWith(end) }

    @Test fun noMarkOrThisReaderOpens() {
        assertEquals(ProjectFormat.Status.OK, status("{}"))
        assertEquals(ProjectFormat.Status.OK, status("""{"minReader":1}"""))
    }

    @Test fun aHigherMarkIsNewer() {
        assertEquals(ProjectFormat.Status.NEWER, status("""{"minReader":2}"""))
        assertEquals(ProjectFormat.Status.NEWER, status("""{"minReader":5000000000}"""))
    }

    @Test fun anythingElseIsInvalid() {
        for (v in listOf("0", "-1", "1.5", "\"1\"", "\"2\"", "true", "null", "{}", "[]"))
            assertEquals(v, ProjectFormat.Status.INVALID, status("""{"minReader":$v}"""))
    }

    /** A save never writes over a newer project: neither file is touched, no .prev is made. */
    @Test fun aSaveLeavesANewerProjectAlone() {
        for (mark in listOf("2", "\"x\"")) {
            val side = """{"minReader":$mark}"""
            mf.writeText(side)
            assertEquals(ProjectPair.Prepared.FAILED, ProjectPair.beforeSave(pf, mf))
            assertEquals(side, mf.readText())
            assertEquals("old project", pf.readText())
            assertFalse(ProjectPair.prevOf(pf).exists())
        }
    }

    @Test fun aNewerBackupOfADamagedSideFileStopsTheSaveToo() {
        mf.writeText("{cut")
        SideFile.bakOf(mf).writeText("""{"minReader":2}""")
        assertEquals(ProjectPair.Prepared.FAILED, ProjectPair.beforeSave(pf, mf))
        mf.delete()
        assertEquals(ProjectPair.Prepared.FAILED, ProjectPair.beforeSave(pf, mf))
        pf.delete()
        assertEquals(ProjectPair.Prepared.FAILED, ProjectPair.beforeSave(pf, mf))
    }

    /** A copy's side file keeps the mark. */
    @Test fun aCopyKeepsTheMark() {
        val c = ProjectPair.forCopy(pf, JSONObject("""{"minReader":1}"""))
        assertEquals(1, c.side.getInt("minReader"))
    }

    @Test fun bothOriginalsAreKeptOnceAndStayOutOfTheVersions() {
        MigrationOriginal.keep(dir, pf, mf, 15)
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals("old project", originals(".fcproj").single().readText())
        assertEquals(mf.readText(), originals(".media.json").single().readText())
        assertTrue(VersionFiles.stamps(dir).isEmpty())
        // (pruning and clearing up after a cut-short version leave them)
        assertTrue(VersionFiles.keep(dir, pf, mf, 1_000_000, 0, 1))
        assertTrue(VersionFiles.keep(dir, pf, mf, 2_000_000, 0, 1))
        assertEquals(1, originals(".fcproj").size)
        assertEquals(1, originals(".media.json").size)
        // (a later migration of other content is kept beside the first)
        pf.writeText("another old project")
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals(2, originals(".fcproj").size)
    }

    @Test fun theBackupIsKeptWhenTheSideFileIsDamaged() {
        mf.writeText("{cut")
        SideFile.bakOf(mf).writeText("""{"meta":{"name":"bak"}}""")
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals("""{"meta":{"name":"bak"}}""", originals(".media.json").single().readText())
    }

    /** Stopped between the two copies: it throws, and the next opening completes the pair. */
    @Test fun anInterruptedCopyIsDoneAgain() {
        val failing = object : PairIo by DiskPairIo {
            override fun copy(from: File, to: File) {
                if (to.name.endsWith(".fcproj")) throw IOException("full")
                DiskPairIo.copy(from, to)
            }
        }
        try { MigrationOriginal.keep(dir, pf, mf, 15, failing); fail() } catch (e: IOException) { }
        assertTrue(originals(".fcproj").isEmpty())
        assertEquals("old project", pf.readText())
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals(1, originals(".fcproj").size)
        assertEquals(1, originals(".media.json").size)
    }

    @Test fun changedDuringCopyIsNeverPublished() {
        val changed = object : PairIo by DiskPairIo {
            override fun copy(from: File, to: File) {
                if (from == pf) from.writeText("other")
                DiskPairIo.copy(from, to)
            }
        }
        org.junit.Assert.assertThrows(IOException::class.java) { MigrationOriginal.keep(dir, pf, mf, 15, changed) }
        assertTrue(originals(".fcproj").isEmpty())
        pf.writeText("old project")
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals("old project", originals(".fcproj").single().readText())
    }

    @Test fun damagedOriginalCannotBeMistakenForACompletePair() {
        MigrationOriginal.keep(dir, pf, mf, 15)
        val damaged = originals(".media.json").single()
        damaged.writeText("truncated")
        org.junit.Assert.assertThrows(IOException::class.java) { MigrationOriginal.keep(dir, pf, mf, 15) }
        mf.writeText("{}")
        MigrationOriginal.keep(dir, pf, mf, 15)
        assertEquals("truncated", damaged.readText())
        assertEquals(2, originals(".fcproj").size)
    }

    @Test fun onlyOriginalStillUsesTheMedia() {
        val uri = "file:///footage.mp4"
        mf.writeText("""{"media":[{"item":1,"uri":"$uri"}]}""")
        MigrationOriginal.keep(dir, pf, mf, 15)
        mf.writeText("{}")
        assertTrue(MediaRefs.collect(root).mayUse(uri))
    }
}
