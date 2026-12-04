package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectPair
import se.gendut.klipp.engine.ProjectPair.Settled
import se.gendut.klipp.engine.ProjectSwitch
import se.gendut.klipp.engine.SaveOutcome
import java.io.File

/** A project's files: saving, switching and opening never mix or lose a generation (see engine/ProjectFiles.kt). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ProjectFilesTest {
    @get:Rule val tmp = TemporaryFolder()

    /** F01: a failed save keeps the project open – its unsaved work is in memory only. */
    @Test fun aFailedSaveStopsTheSwitch() {
        assertFalse(ProjectSwitch.mayLeave(SaveOutcome.FAILED))
        assertTrue(ProjectSwitch.mayLeave(SaveOutcome.SAVED))
        // nothing to save (an empty or a held-back damaged project): leaving stays possible
        assertTrue(ProjectSwitch.mayLeave(SaveOutcome.SKIPPED))
    }

    private lateinit var pf: File
    private lateinit var mf: File

    /** One save as the controller makes it: the earlier pair kept, the engine's file, then the stamped side file. */
    private fun save(timeline: String, links: String, sideWritten: Boolean = true) {
        ProjectPair.beforeSave(pf, mf)
        pf.writeText(timeline)
        if (sideWritten) mf.writeText(ProjectPair.stamp(JSONObject().put("media", links), pf).toString())
    }

    private fun setUpFiles() { pf = File(tmp.root, "p1.fcproj"); mf = File(tmp.root, "p1.media.json") }

    /** F02: the app stopped between the two files – the project opens as the earlier whole pair, the newer file kept. */
    @Test fun aProjectOpensAsOneGeneration() {
        setUpFiles()
        save("timeline 1", "links 1")
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 100))
        // the engine wrote the new timeline, the side file never came
        save("timeline 2", "links 2", sideWritten = false)
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 100))
        assertEquals("timeline 1", pf.readText())
        assertEquals("the newer file is kept", "timeline 2", ProjectPair.rescueOf(pf, 100).readText())
        assertFalse("not a project the projects page lists", ProjectPair.rescueOf(pf, 100).name.endsWith(".fcproj"))
    }

    /** A save whose side file failed, then another that stops halfway: the last whole pair is still there. */
    @Test fun aRunOfHalfSavesKeepsTheLastWholePair() {
        setUpFiles()
        save("timeline 1", "links 1")
        save("timeline 2", "links 2", sideWritten = false)
        save("timeline 3", "links 3", sideWritten = false)
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 7))
        assertEquals("timeline 1", pf.readText())
    }

    /** Projects saved before the stamp, and project files written elsewhere, open as they are. */
    @Test fun unstampedAndUnmatchedOpenAsTheyAre() {
        setUpFiles()
        pf.writeText("old timeline"); mf.writeText(JSONObject().put("media", "old").toString())
        assertEquals(Settled.NOT_STAMPED, ProjectPair.settle(pf, JSONObject(mf.readText()), 1))
        assertEquals("old timeline", pf.readText())
        mf.writeText(JSONObject().put(ProjectPair.KEY, JSONObject().put("fcproj", "f00d")).toString())
        assertEquals(Settled.UNMATCHED, ProjectPair.settle(pf, JSONObject(mf.readText()), 1))
        assertEquals("old timeline", pf.readText())
    }

    /** F03: a damaged side file never becomes the backup – the good backup stays readable. */
    @Test fun aDamagedSideFileNeverReplacesAGoodBackup() {
        val f = File(tmp.root, "p2.media.json")
        val bak = se.gendut.klipp.engine.SideFile.bakOf(f)
        bak.writeText(JSONObject().put("media", "good").toString())
        f.writeText("{broken")
        assertEquals(se.gendut.klipp.engine.SideFile.Read.BACKUP, se.gendut.klipp.engine.SideFile.read(f).second)
        // the next save: the damaged file is not rotated over the backup
        se.gendut.klipp.engine.SideFile.rotate(f)
        assertEquals("good", JSONObject(bak.readText()).getString("media"))
        // a whole one is
        f.writeText(JSONObject().put("media", "newer").toString())
        se.gendut.klipp.engine.SideFile.rotate(f)
        assertEquals("newer", JSONObject(bak.readText()).getString("media"))
    }

    /** F03: both damaged – copies are kept under names no project reads before anything is written over them. */
    @Test fun bothDamagedAreKeptForRescue() {
        val f = File(tmp.root, "p3.media.json")
        f.writeText("{broken main"); se.gendut.klipp.engine.SideFile.bakOf(f).writeText("{broken bak")
        assertEquals(se.gendut.klipp.engine.SideFile.Read.BROKEN, se.gendut.klipp.engine.SideFile.read(f).second)
        val kept = se.gendut.klipp.engine.SideFile.rescue(f, 42)
        assertEquals(listOf("{broken main", "{broken bak"), kept.map { it.readText() })
        assertTrue(kept.none { it.name.endsWith(".media.json") || it.name.endsWith(".media.json.bak") })
    }

    /** F11: changes every half second still get saved – within the longest wait after the first one. */
    @Test fun anAutosaveWaitsAtMostTheLongestWait() {
        val pacing = se.gendut.klipp.engine.SavePacing
        // a change every 500 ms for a minute: each asks for a save; when does one first run?
        var firstPending = 0L
        var due = Long.MAX_VALUE
        // (from 1 s: 0 means "nothing pending", as the phone's clock never reads)
        val start = 1_000L
        var t = start
        while (t < 61_000 && t < due) {
            if (firstPending == 0L) firstPending = t
            due = t + pacing.delayMs(t, firstPending)
            t += 500
        }
        assertTrue("first save ${due - start} ms after the first change", due - start <= pacing.MAX_WAIT_MS)
        // a single change: the usual pause
        assertEquals(pacing.QUIET_MS, pacing.delayMs(10_000, 10_000))
    }
}
