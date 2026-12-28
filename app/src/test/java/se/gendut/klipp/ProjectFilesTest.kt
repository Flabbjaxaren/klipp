package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectPair
import se.gendut.klipp.engine.ProjectPair.Settled
import se.gendut.klipp.engine.ProjectPair.Prepared
import se.gendut.klipp.engine.DiskPairIo
import se.gendut.klipp.engine.PairIo
import se.gendut.klipp.engine.SaveSteps
import se.gendut.klipp.engine.ProjectSwitch
import se.gendut.klipp.engine.ProjectCopy
import se.gendut.klipp.engine.Backups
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

    /** A side file that is there but can't be read is no damaged one: the open stops, the backup is not taken instead. */
    @Test fun anUnreadableSideFileIsNotTakenForADamagedOne() {
        val f = File(tmp.root, "p3.media.json")
        se.gendut.klipp.engine.SideFile.bakOf(f).writeText(JSONObject().put("media", "older").toString())
        f.writeText(JSONObject().put("media", "newest").toString())
        assertTrue(f.setReadable(false))
        try {
            assertThrows(java.io.IOException::class.java) { se.gendut.klipp.engine.SideFile.read(f) }
            assertFalse(se.gendut.klipp.engine.SideFile.whole(f))
        } finally { f.setReadable(true) }
        assertEquals("newest", se.gendut.klipp.engine.SideFile.read(f).first.getString("media"))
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

    /** The same damaged file read again makes no more copies of it; one damaged in another way is kept too. */
    @Test fun aDamagedFileIsKeptForRescueOnce() {
        val f = File(tmp.root, "p3.media.json")
        f.writeText("{broken main"); se.gendut.klipp.engine.SideFile.bakOf(f).writeText("{broken bak")
        val first = se.gendut.klipp.engine.SideFile.rescue(f, 42)
        assertEquals(first.map { it.name }, se.gendut.klipp.engine.SideFile.rescue(f, 43).map { it.name })
        assertEquals(2, tmp.root.list()!!.count { ".rescued-" in it })
        f.writeText("{broken anew")
        assertEquals(listOf("{broken anew", "{broken bak"), se.gendut.klipp.engine.SideFile.rescue(f, 44).map { it.readText() })
        assertEquals(3, tmp.root.list()!!.count { ".rescued-" in it })
    }

    /** Another damaged file kept at the same time – of the same length too – is never written over. */
    @Test fun aRescueCopyIsNeverWrittenOver() {
        val f = File(tmp.root, "p3.media.json")
        f.writeText("{broken one"); se.gendut.klipp.engine.SideFile.bakOf(f).writeText("{broken bak")
        val first = se.gendut.klipp.engine.SideFile.rescue(f, 42)
        f.writeText("{broken two")
        val second = se.gendut.klipp.engine.SideFile.rescue(f, 42)
        assertEquals(listOf("{broken one", "{broken bak"), first.map { it.readText() })
        assertEquals(listOf("{broken two", "{broken bak"), second.map { it.readText() })
        // (a name whose links still count, see MediaRefs.isSideFile)
        assertEquals("p3.media.json.rescued-43", second.first().name)
        // both are found again, and no further copy is made
        assertEquals(second.map { it.name }, se.gendut.klipp.engine.SideFile.rescue(f, 42).map { it.name })
        f.writeText("{broken one")
        assertEquals(first.map { it.name }, se.gendut.klipp.engine.SideFile.rescue(f, 42).map { it.name })
        assertEquals(3, tmp.root.list()!!.count { ".rescued-" in it })
    }

    /** What an interrupted copy left isn't taken for a kept one: its name isn't one whose links count. */
    @Test fun anInterruptedRescueCopyIsNotTakenForAKeptOne() {
        val f = File(tmp.root, "p3.media.json").apply { writeText("{broken") }
        File(f.path + ".rescued-41.tmp").writeText("{broken")
        assertEquals(listOf("p3.media.json.rescued-42"), se.gendut.klipp.engine.SideFile.rescue(f, 42).map { it.name })
    }

    /** A copy that fails leaves no temporary file: on a full storage it kept the last of the room. */
    @Test fun aFailedCopyLeavesNoTemporaryFile() {
        val from = File(tmp.root, "p4.fcproj").apply { writeText("timeline") }
        // (a folder with something in it can't be replaced: the copy fails at its last step)
        val to = File(tmp.root, "p4.fcproj.prev").apply { mkdirs(); File(this, "x").writeText("x") }
        assertThrows(java.io.IOException::class.java) { DiskPairIo.copy(from, to) }
        assertFalse(File(to.path + ".tmp").exists())
        assertEquals("timeline", from.readText())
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

    // ---- F46: a save never writes over the project file when what it replaces couldn't be kept ----

    /** The disk, with chosen operations failing as a full or failing storage would make them. */
    private class FailingIo(var copyFails: Boolean = false, var hashFails: Boolean = false, var readFails: Boolean = false, var writeFails: Boolean = false) : PairIo {
        override fun writeText(f: File, text: String) = if (writeFails) throw java.io.IOException("no space left") else DiskPairIo.writeText(f, text)
        override fun readText(f: File): String = if (readFails) throw java.io.IOException("read refused") else DiskPairIo.readText(f)
        override fun hash(f: File): String = if (hashFails) throw java.io.IOException("read refused") else DiskPairIo.hash(f)
        override fun copy(from: File, to: File) = if (copyFails) throw java.io.IOException("no space left") else DiskPairIo.copy(from, to)
        override fun readBytes(f: File): ByteArray = if (readFails) throw java.io.IOException("read refused") else DiskPairIo.readBytes(f)
    }

    private var engineSaves = 0
    private var sideSaves = 0

    /** One save through the save's own steps (as the controller runs them), with [io] under the pair's step. */
    private fun saveVia(io: PairIo, timeline: String, links: String) = kotlinx.coroutines.runBlocking {
        SaveSteps.run(
            keepPrevious = { ProjectPair.beforeSave(pf, mf, io) },
            writeProject = { engineSaves++; pf.writeText(timeline); Result.success(Unit) },
            writeSide = { sideSaves++; mf.writeText(ProjectPair.stamp(JSONObject().put("media", links), pf).toString()) },
        )
    }

    /** A whole pair A (its project file and stamped side file) and the generation before it in .prev. */
    private fun pairAWithPrevious() {
        setUpFiles()
        save("timeline 0", "links 0")
        save("timeline A", "links A")
        assertEquals("timeline 0", ProjectPair.prevOf(pf).readText())
    }

    private fun bytes() = Triple(pf.readText(), mf.readText(), ProjectPair.prevOf(pf).readText())

    /** F46: the earlier pair can't be kept – the engine's save is never called, the save fails, A stays as it was. */
    @Test fun aSaveStopsWhenThePreviousCantBeKept() {
        pairAWithPrevious()
        val a = bytes()
        val io = FailingIo(copyFails = true)
        // several in a row (each autosave tries again)
        repeat(3) { n ->
            val r = saveVia(io, "timeline B", "links B")
            assertEquals("try $n", SaveOutcome.FAILED, r.outcome)
            assertEquals(SaveSteps.Stop.PREVIOUS, r.stop)
            assertEquals("the engine's save is not called", 0, engineSaves)
            assertEquals(0, sideSaves)
            assertEquals("pair A and its .prev untouched", a, bytes())
            // and leaving the project – opening another, a new one – is stopped by that save (F01)
            assertFalse(ProjectSwitch.mayLeave(r.outcome))
        }
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 1))
        // storage back: the save goes through, A becomes the earlier pair
        io.copyFails = false
        val r = saveVia(io, "timeline B", "links B")
        assertEquals(SaveOutcome.SAVED, r.outcome)
        assertEquals("timeline A", ProjectPair.prevOf(pf).readText())
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 1))
    }

    /** F46: a project file that can't be hashed is not taken as "not the side file's" – that wrote over it, nothing kept. */
    @Test fun aHashErrorStopsTheSave() {
        pairAWithPrevious()
        val a = bytes()
        assertEquals(Prepared.FAILED, ProjectPair.beforeSave(pf, mf, FailingIo(hashFails = true)))
        val r = saveVia(FailingIo(hashFails = true), "timeline B", "links B")
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertEquals(0, engineSaves)
        assertEquals(a, bytes())
    }

    /** F46: a side file that can't be read is not taken as one without a stamp (a newer unpaired file would replace .prev). */
    @Test fun anUnreadableSideFileStopsTheSave() {
        setUpFiles()
        save("timeline 1", "links 1")
        save("timeline 2", "links 2", sideWritten = false)
        // .prev holds the last whole pair's file (timeline 1): copying timeline 2 over it would lose that pair
        val before = bytes()
        assertEquals(Prepared.FAILED, ProjectPair.beforeSave(pf, mf, FailingIo(readFails = true)))
        assertEquals(before, bytes())
        // read normally: the earlier pair's file stays where it is
        assertEquals(Prepared.PREVIOUS_STAYS, ProjectPair.beforeSave(pf, mf))
        assertEquals("timeline 1", ProjectPair.prevOf(pf).readText())
    }

    /** What stays as before: a first save, older projects without a stamp, a damaged side file, a save that went through. */
    @Test fun legitimateCasesStillSave() {
        setUpFiles()
        assertEquals("a first save: nothing to keep", Prepared.NOTHING, ProjectPair.beforeSave(pf, mf))
        pf.writeText("old timeline"); mf.writeText(JSONObject().put("media", "old").toString())
        // unstamped (older Klipp): it is stamped first, so a project file that can't be hashed stops the save (F49)
        assertEquals("unstamped, not hashable", Prepared.FAILED, ProjectPair.beforeSave(pf, mf, FailingIo(hashFails = true)))
        assertEquals("unstamped (older Klipp)", Prepared.KEPT, ProjectPair.beforeSave(pf, mf))
        mf.writeText("{ not json")
        assertEquals("a damaged side file: as unstamped", Prepared.KEPT, ProjectPair.beforeSave(pf, mf))
        val r = saveVia(DiskPairIo, "timeline 2", "links 2")
        assertEquals(SaveOutcome.SAVED, r.outcome)
        assertEquals(1, engineSaves); assertEquals(1, sideSaves)
    }

    /** The side file's write failing after the project file: FAILED, and the earlier pair is what opens. */
    @Test fun aFailedSideFileLeavesTheEarlierPair() {
        pairAWithPrevious()
        val r = kotlinx.coroutines.runBlocking {
            SaveSteps.run(
                keepPrevious = { ProjectPair.beforeSave(pf, mf) },
                writeProject = { engineSaves++; pf.writeText("timeline B"); Result.success(Unit) },
                writeSide = { throw java.io.IOException("no space left") },
            )
        }
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertEquals(SaveSteps.Stop.SIDE_FILE, r.stop)
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 3))
        assertEquals("timeline A", pf.readText())
    }

    /** F46: an opening whose check or putting back fails says so – never opened as a file from elsewhere (UNMATCHED). */
    @Test fun aFailedCheckOrPutBackIsNotAnUnmatchedFile() {
        setUpFiles()
        save("timeline 1", "links 1")
        val side = JSONObject(mf.readText())
        assertEquals(Settled.FAILED, ProjectPair.settle(pf, side, 1, FailingIo(hashFails = true)))
        save("timeline 2", "links 2", sideWritten = false)
        // the copy back fails: FAILED, and the project file is as it was (nothing half written)
        assertEquals(Settled.FAILED, ProjectPair.settle(pf, side, 2, FailingIo(copyFails = true)))
        assertEquals("timeline 2", pf.readText())
        // read normally: put back
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, side, 2))
        // a package's project (its files written together, stamp and all) opens paired; one from elsewhere unmatched
        val pkg = File(tmp.root, "pkg.fcproj").apply { writeText("package timeline") }
        assertEquals(Settled.PAIRED, ProjectPair.settle(pkg, ProjectPair.stamp(JSONObject(), pkg), 1))
        assertEquals(Settled.UNMATCHED, ProjectPair.settle(pkg, JSONObject().put(ProjectPair.KEY, JSONObject().put("fcproj", "f00d")), 1))
    }

    /**
     * Review 3 (F02): the new project file can't be hashed for the side file's stamp – the save fails before the side
     * file is written (it was written without a stamp, and a later half save then opened unchecked); the earlier pair
     * is what opens.
     */
    @Test fun aStampThatCantBeMadeFailsTheSave() {
        pairAWithPrevious()
        val sideBefore = mf.readText()
        val r = kotlinx.coroutines.runBlocking {
            SaveSteps.run(
                keepPrevious = { ProjectPair.beforeSave(pf, mf) },
                writeProject = { engineSaves++; pf.writeText("timeline B"); Result.success(Unit) },
                writeSide = { mf.writeText(ProjectPair.stamp(JSONObject().put("media", "links B"), pf, FailingIo(hashFails = true)).toString()) },
            )
        }
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertEquals(SaveSteps.Stop.SIDE_FILE, r.stop)
        assertEquals("the side file isn't written", sideBefore, mf.readText())
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 4))
        assertEquals("timeline A", pf.readText())
    }

    // ---- F48: a duplicate, a package export or a backup copies one generation of the project, never a half save ----

    /** A copy's files written in a fresh folder (no .prev beside them), as a duplicate or an imported package has them. */
    private fun materialise(c: ProjectPair.PairCopy): Pair<File, JSONObject> {
        val dir = tmp.newFolder()
        val f = File(dir, "copy.fcproj").apply { writeBytes(c.project) }
        return f to JSONObject(c.side.toString())
    }

    /** F48: the open project's save stopped between the two files – its copy is the last whole pair, not the mix. */
    @Test fun aCopyOfAHalfSavedProjectIsTheLastWholePair() {
        setUpFiles()
        save("timeline A", "links A")
        save("timeline B", "links B", sideWritten = false)
        val side = JSONObject(mf.readText())
        // what the copies took until now – the project file on disk with the side file – is a mixed pair
        assertFalse(ProjectPair.stampOf(side) == ProjectPair.sha256(pf.readBytes()))
        val c = ProjectPair.forCopy(pf, side)
        assertEquals("the last whole pair's timeline", "timeline A", String(c.project))
        assertEquals("links A", c.side.getString("media"))
        assertEquals(ProjectPair.stampOf(c.side), ProjectPair.sha256(c.project))
        assertEquals(Settled.PREVIOUS, c.how)
        // and the copy (no .prev beside it) opens as that pair, not as a project file from elsewhere
        val (f, s2) = materialise(c)
        assertEquals(Settled.PAIRED, ProjectPair.settle(f, s2, 1))
        // the project itself is untouched by the copy (it heals when opened)
        assertEquals("timeline B", pf.readText())
        // a backup's fingerprint is of what it holds
        assertEquals(Backups.fingerprint(f, s2), Backups.fingerprint(c.project, c.side))
    }

    /** F48: a whole pair copies as it is on disk – the same bytes as before, and the same backup fingerprint as its files. */
    @Test fun aWholePairCopiesAsItIs() {
        setUpFiles()
        save("timeline 1", "links 1")
        save("timeline 2", "links 2")
        val side = JSONObject(mf.readText())
        val c = ProjectPair.forCopy(pf, side)
        assertEquals(Settled.PAIRED, c.how)
        assertTrue(pf.readBytes().contentEquals(c.project))
        assertEquals("backup status reads the files: still current", Backups.fingerprint(pf, side), Backups.fingerprint(c.project, c.side))
        assertEquals(Settled.PAIRED, materialise(c).let { (f, s2) -> ProjectPair.settle(f, s2, 1) })
    }

    /** F48: older projects without a stamp, and a project file from elsewhere, copy as they are (as they open). */
    @Test fun unstampedAndUnmatchedCopyAsTheyAre() {
        setUpFiles()
        pf.writeText("old timeline"); mf.writeText(JSONObject().put("media", "old").toString())
        ProjectPair.forCopy(pf, JSONObject(mf.readText())).let {
            assertEquals(Settled.NOT_STAMPED, it.how); assertEquals("old timeline", String(it.project))
        }
        // a stamp that matches neither the project file nor a .prev
        ProjectPair.prevOf(pf).writeText("older timeline")
        ProjectPair.forCopy(pf, JSONObject().put(ProjectPair.KEY, JSONObject().put("fcproj", "f00d"))).let {
            assertEquals(Settled.UNMATCHED, it.how); assertEquals("old timeline", String(it.project))
        }
    }

    /** F48: a project file that can't be read is an error, never an empty or older copy. */
    @Test fun anUnreadableProjectFileStopsTheCopy() {
        setUpFiles()
        save("timeline 1", "links 1")
        val e = runCatching { ProjectPair.forCopy(pf, JSONObject(mf.readText()), FailingIo(readFails = true)) }.exceptionOrNull()
        assertTrue("$e", e is java.io.IOException)
    }

    /** F48: a failed save of the open project stops the copy – its newest work is in memory only. */
    @Test fun aFailedSaveStopsTheCopy() {
        assertFalse(ProjectCopy.mayCopy(SaveOutcome.FAILED))
        assertTrue(ProjectCopy.mayCopy(SaveOutcome.SAVED))
        // nothing to save (an empty project, or one held back): copied as it is on disk, as before
        assertTrue(ProjectCopy.mayCopy(SaveOutcome.SKIPPED))
    }

    // ---- F49: an older project's first save after the stamp came – stopped halfway, it opens as the older pair ----

    /** A pair saved by a Klipp before the stamp: the project file A and its side file without one. */
    private fun legacyPairA() {
        setUpFiles()
        pf.writeText("timeline A")
        mf.writeText(JSONObject().put("media", "links A").put("extra", JSONObject().put("grade", "A's")).toString())
    }

    /** One save whose engine write lands and whose side file then fails (a full storage), as SaveSteps runs it. */
    private fun halfSave(timeline: String, io: PairIo = DiskPairIo): Pair<SaveSteps.Result, Prepared?> {
        var prepared: Prepared? = null
        val r = kotlinx.coroutines.runBlocking {
            SaveSteps.run(
                keepPrevious = { ProjectPair.beforeSave(pf, mf, io).also { prepared = it } },
                writeProject = { engineSaves++; pf.writeText(timeline); Result.success(Unit) },
                writeSide = { throw java.io.IOException("no space left") },
            )
        }
        return r to prepared
    }

    /** F49: the side file fails after the new timeline – the project opens as the older pair, never B with A's links. */
    @Test fun aLegacyPairInterruptedOpensAsTheLegacyPair() {
        legacyPairA()
        val (r, _) = halfSave("timeline B")
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertEquals(SaveSteps.Stop.SIDE_FILE, r.stop)
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 5))
        assertEquals("timeline A", pf.readText())
        assertEquals("the newer file is kept", "timeline B", ProjectPair.rescueOf(pf, 5).readText())
        val side = JSONObject(mf.readText())
        assertEquals("links A", side.getString("media"))
        assertEquals("the rest of the side file as it was", "A's", side.getJSONObject("extra").getString("grade"))
    }

    /** F49: the app stopped between the two files (no error, the side file never came) – the same: A opens. */
    @Test fun aLegacyPairStoppedHalfwayOpensAsTheLegacyPair() {
        legacyPairA()
        save("timeline B", "links B", sideWritten = false)
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 6))
        assertEquals("timeline A", pf.readText())
        // the next autosave from there is an ordinary one: A is the earlier pair
        save("timeline C", "links C")
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 6))
        assertEquals("timeline A", ProjectPair.prevOf(pf).readText())
    }

    /** F49: two failing saves in a row – the unpaired B never replaces A in .prev. */
    @Test fun twoFailedSavesFromALegacyPairKeepTheLegacyPair() {
        legacyPairA()
        assertEquals(Prepared.KEPT, halfSave("timeline B").second)
        assertEquals(Prepared.PREVIOUS_STAYS, halfSave("timeline C").second)
        assertEquals("timeline A", ProjectPair.prevOf(pf).readText())
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(pf, JSONObject(mf.readText()), 7))
        assertEquals("timeline A", pf.readText())
    }

    /** F49: an older project untouched still opens as it is; its first save going through opens paired. */
    @Test fun aLegacyPairStillOpensAndSaves() {
        legacyPairA()
        assertEquals(Settled.NOT_STAMPED, ProjectPair.settle(pf, JSONObject(mf.readText()), 8))
        assertEquals("timeline A", pf.readText())
        val r = saveVia(DiskPairIo, "timeline B", "links B")
        assertEquals(SaveOutcome.SAVED, r.outcome)
        assertEquals(Settled.PAIRED, ProjectPair.settle(pf, JSONObject(mf.readText()), 8))
        assertEquals("links B", JSONObject(mf.readText()).getString("media"))
        assertEquals("timeline A", ProjectPair.prevOf(pf).readText())
    }

    /** F49: the older side file can't be stamped (a full storage) – the save stops before the engine writes anything. */
    @Test fun aLegacyPairThatCantBeStampedStopsTheSave() {
        legacyPairA()
        val side = mf.readText()
        val r = saveVia(FailingIo(writeFails = true), "timeline B", "links B")
        assertEquals(SaveOutcome.FAILED, r.outcome)
        assertEquals(SaveSteps.Stop.PREVIOUS, r.stop)
        assertEquals("the engine's save is not called", 0, engineSaves)
        assertEquals("timeline A", pf.readText())
        assertEquals(side, mf.readText())
        assertFalse(ProjectPair.prevOf(pf).exists())
        // a damaged or absent side file has nothing to stamp: kept as before
        mf.writeText("{ not json")
        assertEquals(Prepared.KEPT, ProjectPair.beforeSave(pf, mf, FailingIo(writeFails = true)))
        mf.delete()
        assertEquals(Prepared.KEPT, ProjectPair.beforeSave(pf, mf, FailingIo(writeFails = true)))
    }

    /**
     * F75: a package imported with a font renamed (a different font of the same name was here) – the side file is
     * stamped for the project file as written, so the first save keeps the imported pair, and a save stopped between
     * the two files opens as that pair again.
     */
    @Test fun anImportWithRenamedFontsKeepsItsPairForTheNextSave() {
        setUpFiles()
        val timeline = JSONObject().put("project", JSONObject().put("items", org.json.JSONArray().put(JSONObject().put("font", "Acme")))).toString()
        save(timeline, "links A")
        // the package's files: one generation, the side file stamped for the packed project file
        val c = ProjectPair.forCopy(pf, JSONObject(mf.readText()))
        assertEquals(Settled.PAIRED, c.how)
        val renamed = se.gendut.klipp.engine.ProjectResources.renameFonts(c.project, mapOf("Acme" to "Acme 2"))
        assertFalse("the import changes the project file's bytes", renamed.contentEquals(c.project))
        val dir = tmp.newFolder()
        val ipf = File(dir, "p2.fcproj")
        val imf = File(dir, "p2.media.json")
        ProjectPair.writeImported(ipf, imf, renamed, JSONObject(c.side.toString()), { f, t -> DiskPairIo.writeText(f, t) })
        assertTrue(ipf.readBytes().contentEquals(renamed))
        assertEquals("the imported pair is a whole pair", Settled.PAIRED, ProjectPair.settle(ipf, JSONObject(imf.readText()), 1))
        // the next save stops between the two files: the imported pair is kept and opens again
        assertEquals(Prepared.KEPT, ProjectPair.beforeSave(ipf, imf))
        ipf.writeText("timeline B")
        assertEquals(Settled.PREVIOUS, ProjectPair.settle(ipf, JSONObject(imf.readText()), 2))
        assertTrue("the imported timeline is back", ipf.readBytes().contentEquals(renamed))
        assertEquals("links A", JSONObject(imf.readText()).getString("media"))
        assertFalse(File(dir, "p2.fcproj.tmp").exists())
    }

    /** F75: a package from before the stamp is stamped on import for the project file written. */
    @Test fun anUnstampedPackageIsStampedOnImport() {
        val dir = tmp.newFolder()
        val ipf = File(dir, "p3.fcproj")
        val imf = File(dir, "p3.media.json")
        ProjectPair.writeImported(ipf, imf, "old timeline".toByteArray(), JSONObject().put("media", "old"), { f, t -> DiskPairIo.writeText(f, t) })
        assertEquals(Settled.PAIRED, ProjectPair.settle(ipf, JSONObject(imf.readText()), 1))
        assertEquals("old", JSONObject(imf.readText()).getString("media"))
    }

    /**
     * An import's project file – what lists a project – is written last: it came first, so an import was listed (and,
     * the app dying between the two, left) without its side file, its media links gone.
     */
    @Test fun anImportsSideFileIsThereBeforeItsProjectFile() {
        val dir = tmp.newFolder()
        val ipf = File(dir, "p4.fcproj")
        val imf = File(dir, "p4.media.json")
        var projectFileThen: Boolean? = null
        ProjectPair.writeImported(ipf, imf, "timeline".toByteArray(), JSONObject().put("media", "links"), { f, t ->
            projectFileThen = ipf.exists()
            DiskPairIo.writeText(f, t)
        })
        assertEquals("the project file was there before its side file", false, projectFileThen)
        assertEquals(Settled.PAIRED, ProjectPair.settle(ipf, JSONObject(imf.readText()), 1))
        // the app dying between the two: a side file alone, nothing listed
        val dead = File(dir, "p5.fcproj")
        runCatching { ProjectPair.writeImported(dead, File(dir, "p5.media.json"), "t".toByteArray(), JSONObject(), { f, t -> DiskPairIo.writeText(f, t); throw java.io.IOException("died") }) }
        assertFalse(dead.exists())
    }
}
