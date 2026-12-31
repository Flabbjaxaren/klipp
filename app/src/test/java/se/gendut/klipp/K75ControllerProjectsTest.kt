package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.SaveFaults
import java.io.File

/** Changing project, copies, earlier versions, names and deletes – what is on disk afterwards, also when a step fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75ControllerProjectsTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private fun saved(id: String) = JSONObject(fx.project(id).readText()).getJSONObject(ProjectCoverageFilm.CONTENT)
    private fun savedMarkers(id: String) = saved(id).getJSONObject("sequence").optJSONArray("markers")?.length() ?: 0
    private fun ids() = fx.controller.listProjects().map { it.id }.toSet()
    private fun files() = fx.dir.walk().filter { it.isFile }.map { it.relativeTo(fx.dir).path }.toSet()
    private fun startOf(id: Int) = Str.t(id, "§").substringBefore("§")

    @Test fun anotherProjectIsOpenedOnceTheOpenOneIsSaved() {
        desk.openFilm()
        fx.write("two", "Andra")
        var left = 0
        fx.controller.onProjectLeaving = { left++ }
        fx.run { addMarker(1f); copyClips(listOf(100)) }
        assertEquals(2, fx.controller.copied.size)
        val epoch = fx.controller.projectEpoch
        fx.messages.clear()
        fx.run { openProject("two") }
        assertEquals("two", fx.controller.currentId)
        assertEquals("Andra", fx.controller.currentName)
        assertEquals("two", fx.controller.snapshotProject)
        assertEquals("the marker went to disk before the film was left", 1, savedMarkers("film"))
        assertEquals("not into the other one", 0, fx.seq.markers.size)
        assertEquals(listOf(Str.t(R.string.projectcontroller_restored)), fx.messages.toList())
        assertTrue(fx.controller.projectEpoch > epoch)
        assertEquals("what was copied is the film's", emptyList<Any>(), fx.controller.copied)
        assertNull(fx.state.clipboard)
        assertEquals(1, left)
        assertEquals("opening is nothing to undo", 0, fx.steps)
        assertEquals(0, fx.controller.switching)
        assertNull("the film's media are not this project's", fx.controller.originalUriOf(1))
    }

    /** Everything the controller keeps by clip, media or track number is the open project's own. */
    @Test fun aNewProjectGetsASessionOfItsOwn() {
        desk.openFilm()
        fx.run { copyClips(listOf(100)); showTranscriptTrack(20, shown = false) }
        val film = fx.controller.projectSession
        assertTrue(film.uris.isNotEmpty() && film.fds.isNotEmpty() && film.copied.isNotEmpty())
        assertEquals(setOf(20L), fx.controller.hiddenTranscriptTracks)
        fx.run { newProject("Ny") }
        val new = fx.controller.projectSession
        assertNotSame(film, new)
        assertEquals("its files are closed", 0, film.fds.size)
        assertTrue(new.uris.isEmpty() && new.offline.isEmpty() && new.analysedGens.isEmpty() && new.fds.isEmpty() && new.copied.isEmpty())
        assertEquals(emptySet<Long>(), fx.controller.hiddenTranscriptTracks)
    }

    @Test fun aProjectThatIsGoneOrOpenIsNotOpened() {
        desk.openFilm()
        val before = fx.seq
        fx.run { openProject("nowhere") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_project_missing)), fx.messages.toList())
        fx.messages.clear()
        fx.run { openProject("film") }
        assertEquals(emptyList<String>(), fx.messages.toList())
        assertEquals("read once", 1, fx.engine.calls("file.open").size)
        assertEquals("film", fx.controller.currentId)
        assertEquals(before, fx.seq)
    }

    @Test fun aDamagedProjectLeavesTheOneBeforeItOpen() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.project("two").writeText("half a fi")
        fx.run { openProject("two") }
        assertEquals("film", fx.controller.currentId)
        assertEquals("Filmen", fx.controller.currentName)
        assertEquals(Str.t(R.string.projectcontroller_open_failed, ProjectCoverageFilm.DAMAGED), fx.messages.last())
        assertTrue(fx.has(100))
        assertEquals(desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
        assertEquals("not written over", "half a fi", fx.project("two").readText())
        fx.run { addMarker(1f) }
        fx.call { save() }
        assertEquals("the film is saved as before", 1, savedMarkers("film"))
    }

    @Test fun neitherProjectCanBeRead() {
        desk.openFilm()
        fx.write("two", "Andra")
        val two = fx.project("two").readText()
        fx.engine.refuse("file.open", "cannot read")
        fx.run { openProject("two") }
        val made = fx.controller.currentId
        assertFalse(made in setOf("film", "two"))
        assertNull(fx.controller.snapshot.sequence)
        assertEquals(0f, fx.state.playhead)
        assertEquals(Str.t(R.string.projectcontroller_open_failed, "cannot read") + " · " + Str.t(R.string.projectcontroller_new_project, fx.controller.currentName), fx.messages.last())
        assertNull(fx.controller.saveProblem)
        assertEquals(two, fx.project("two").readText())
        assertEquals(0.0, fx.savedStart("film", 100)!!, 0.0)
        fx.engine.accept()
        fx.run { openProject("film") }
        assertTrue("it opens once it can be read", fx.has(100))
    }

    @Test fun nothingIsSavedWhileNoProjectCouldBeMade() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.engine.refuse("file.open", "cannot read")
        fx.engine.refuse("file.newProject", "engine stuck")
        fx.run { openProject("two") }
        val why = Str.t(R.string.projectcontroller_open_failed_blocked, "cannot read")
        assertEquals(why, fx.controller.saveProblem)
        assertEquals(why, fx.messages.last())
        val disk = files().associateWith { File(fx.dir, it).readText() }
        fx.run { saveNow() }
        fx.call { save() }
        fx.run { requestSave() }
        fx.advance(60_000)
        assertEquals("the files stay as they were", disk, files().associateWith { File(fx.dir, it).readText() })
        fx.engine.accept()
        fx.run { newProject("Ny", 640, 360, 25.0) }
        assertNull(fx.controller.saveProblem)
        assertTrue("saving works again", fx.project(fx.controller.currentId).exists())
    }

    @Test fun aFailedSaveKeepsTheProjectOpen() {
        desk.openFilm()
        fx.write("two", "Andra")
        for (at in listOf(SaveFaults.At.PROJECT_FILE, SaveFaults.At.SIDE_FILE)) {
            for (leave in listOf<() -> Unit>({ fx.run { openProject("two") } }, { fx.run { newProject("Ny") } })) {
                fx.run { addMarker(1f) }
                val seq = fx.seq
                SaveFaults.arm(at)
                fx.messages.clear()
                leave()
                assertEquals("film", fx.controller.currentId)
                assertEquals("$at", seq, fx.seq)
                assertEquals(Str.t(R.string.projectcontroller_switch_stopped), fx.messages.last())
                assertEquals(fx.messages.first(), fx.controller.saveProblem)
                fx.run { retrySave() }
                assertNull(fx.controller.saveProblem)
            }
        }
        assertEquals(setOf("film", "two"), ids())
        assertEquals(4, savedMarkers("film"))
    }

    @Test fun aNewProjectHasWhatWasChosenForIt() {
        desk.openFilm()
        fx.run { newProject(NewProjectSpec("Stående", 1080, 1920, 30.0, 44_100, true, ExportSettings(height = 720))) }
        val id = fx.controller.currentId
        assertNotEquals("film", id)
        assertEquals(listOf(1080, 1920, 44_100), listOf(fx.seq.width, fx.seq.height, fx.seq.sampleRate))
        assertEquals("Mono", fx.seq.mix)
        assertEquals(30.0, fx.controller.snapshot.fps, 0.0)
        assertEquals(720, ExportSettings.load(fx.context, id).height)
        assertEquals(Str.t(R.string.projectcontroller_new_project, "Stående"), fx.messages.last())
        val info = fx.controller.listProjects().first { it.id == id }
        assertEquals(listOf<Any>("Stående", 1080, 1920, 0), listOf(info.name, info.width, info.height, info.clips))
        assertEquals(setOf("film", id), ids())
    }

    @Test fun aNamelessEmptyProjectIsNotWrittenDown() {
        desk.openFilm()
        fx.run { newProject() }
        assertTrue(fx.controller.currentName.isNotBlank())
        assertNull(fx.controller.snapshot.sequence)
        assertEquals("nothing in it, nothing asked for", setOf("film"), ids())
        fx.run { newProject("Tom") }
        val named = fx.controller.currentId
        assertEquals("one asked for by name is there", setOf("film", named), ids())
        fx.run { openProject("film") }
        fx.run { openProject(named) }
        assertEquals("Tom", fx.controller.currentName)
        assertNull(fx.controller.snapshot.sequence)
    }

    @Test fun projectsAreRenamedInTheirFiles() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.run { renameProject("two", "Resan") }
        fx.run { renameProject("film", "Långfilmen") }
        assertEquals("Långfilmen", fx.controller.currentName)
        assertEquals(mapOf("two" to "Resan", "film" to "Långfilmen"), fx.controller.listProjects().associate { it.id to it.name })
        for ((id, name) in listOf("two" to "Resan", "film" to "Långfilmen"))
            assertEquals(name, JSONObject(fx.side(id).readText()).getJSONObject("meta").getString("name"))
        fx.messages.clear()
        fx.run { renameProject("gone", "X") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_rename_failed_reason, Str.t(R.string.projectcontroller_project_missing))), fx.messages.toList())
        assertFalse("no side file alone", fx.side("gone").exists())
    }

    @Test fun aCopyHoldsTheNewestWork() {
        desk.openFilm()
        ExportSettings.save(fx.context, "film", ExportSettings(height = 720))
        ExportSettings.save(fx.context, "other", ExportSettings(height = 1440))
        fx.run { addMarker(1f) }
        fx.run { duplicateProject("film") }
        val copy = (ids() - "film").single()
        assertEquals(Str.t(R.string.projectcontroller_copy_name, "Filmen"), fx.controller.listProjects().first { it.id == copy }.name)
        assertEquals("the unsaved marker too", 1, savedMarkers(copy))
        assertEquals("as the project exports, not as the last one did", 720, ExportSettings.load(fx.context, copy).height)
        assertEquals("film", fx.controller.currentId)
        fx.run { openProject(copy) }
        assertEquals(desk.uri("forest.mp4"), fx.controller.originalUriOf(2))
        fx.run { remove(100, false) }
        fx.call { save() }
        assertEquals("the original is another project", 0.0, fx.savedStart("film", 100)!!, 0.0)
        assertNull(fx.savedStart(copy, 100))
    }

    @Test fun aCopyThatFailsLeavesNothing() {
        desk.openFilm()
        fx.call { save() }
        val before = files()
        SaveFaults.arm(SaveFaults.At.NEW_PROJECT_FILE)
        fx.run { duplicateProject("film") }
        assertTrue(fx.messages.single().startsWith(startOf(R.string.projectcontroller_duplicate_failed)))
        assertEquals(before, files())
        fx.messages.clear()
        fx.run { duplicateProject("gone") }
        assertTrue(fx.messages.single().startsWith(startOf(R.string.projectcontroller_duplicate_failed)))
        fx.messages.clear()
        SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
        fx.run { duplicateProject("film") }
        assertEquals("not a copy of older work", Str.t(R.string.projectcontroller_copy_save_failed), fx.messages.last())
        assertEquals(setOf("film"), ids())
    }

    private val oldStamp = 1_600_000_000_000L

    /** A project that is not open, and one version of it: valid side files without meta. */
    private fun legacy(): File {
        desk.openFilm()
        fx.write("old", media = desk.links(1L to desk.uri("beach.mp4"), 2L to desk.uri("forest.mp4")))
        assertNotEquals("old", fx.controller.currentId)
        val side = JSONObject(fx.side("old").readText()).apply { remove("meta") }
        fx.side("old").writeText(side.toString())
        assertFalse(JSONObject(fx.side("old").readText()).has("meta"))
        val versions = File(fx.dir, "versions/old").apply { mkdirs() }
        val prior = JSONObject(fx.project("old").readText()).put("playhead", 25)
        File(versions, "$oldStamp.fcproj").writeText(prior.toString())
        File(versions, "$oldStamp.media.json").writeText(side.toString())
        val v = fx.controller.versions("old").single()
        assertEquals(oldStamp, v.stamp)
        assertEquals(0, v.clips)
        assertEquals(0.0, v.duration, 0.0)
        fx.messages.clear()
        return File(fx.dir, "old.jpg")
    }

    private fun contents() = files().associateWith { File(fx.dir, it).readBytes().toList() }

    private fun makeAndCheck(restore: Boolean, thumb: ByteArray?) {
        val before = contents()
        val known = ids()
        fx.messages.clear()
        fx.run { if (restore) restoreVersion("old", oldStamp) else duplicateProject("old") }
        val made = (ids() - known).single()
        val fallback = Str.t(R.string.projectcontroller_project_fallback_name)
        val time = java.text.SimpleDateFormat("d MMM HH:mm", java.util.Locale.getDefault())
            .format(java.util.Date(oldStamp))
        val name = if (restore) Str.t(R.string.projectcontroller_version_name, fallback, time)
            else Str.t(R.string.projectcontroller_copy_name, fallback)
        assertEquals(name, fx.controller.listProjects().first { it.id == made }.name)
        assertEquals(
            if (restore) listOf(Str.t(R.string.projectcontroller_version_restored, name)) else emptyList<String>(),
            fx.messages.toList())
        val source = if (restore) File(fx.dir, "versions/old/$oldStamp.fcproj") else fx.project("old")
        assertEquals(source.readText(), fx.project(made).readText())
        assertEquals(if (restore) 25 else 0, JSONObject(fx.project(made).readText()).getInt("playhead"))
        val side = JSONObject(File(fx.dir, "$made.media.json").readText())
        side.remove("meta")
        assertEquals(File(fx.dir, "old.media.json").readText(), side.toString())
        val after = contents()
        before.forEach { (path, bytes) -> assertEquals(path, bytes, after[path]) }
        val expected = mutableSetOf("$made.fcproj", "$made.media.json")
        if (thumb != null) {
            expected += "$made.jpg"
            assertEquals(thumb.toList(), after["$made.jpg"])
        }
        assertEquals(expected, after.keys - before.keys)
    }

    @Test fun legacyCopyAndRestoreKeepContentAndThumbnail() {
        val jpg = legacy()
        val bytes = byteArrayOf(1, 2, 3)
        jpg.writeBytes(bytes)
        makeAndCheck(false, bytes)
        makeAndCheck(true, bytes)
    }

    @Test fun anUnreadableThumbnailDoesNotLoseTheProject() {
        val jpg = legacy()
        assertTrue(jpg.mkdir())
        makeAndCheck(false, null)
        makeAndCheck(true, null)
        assertTrue(jpg.isDirectory)
    }

    @Test fun aWriteFailureAfterTheThumbnailLeavesOnlyTheSource() {
        legacy().writeBytes(byteArrayOf(1, 2, 3))
        val before = contents()
        val known = ids()
        for (restore in listOf(false, true)) {
            fx.messages.clear()
            SaveFaults.arm(SaveFaults.At.NEW_PROJECT_FILE)
            fx.run { if (restore) restoreVersion("old", oldStamp) else duplicateProject("old") }
            val message = if (restore) R.string.projectcontroller_version_failed
                else R.string.projectcontroller_duplicate_failed
            assertTrue(fx.messages.single().startsWith(startOf(message)))
            assertEquals(before, contents())
            assertEquals(known, ids())
        }
    }

    @Test fun anEarlierVersionComesBackAsItsOwnProject() {
        desk.openFilm()
        fx.call { save() }
        val v = fx.controller.versions("film").single()
        assertEquals(4, v.clips)
        assertEquals(5.0, v.duration, 1e-9)
        fx.run { remove(101, false) }
        fx.call { save() }
        assertEquals("not a version per save", 1, fx.controller.versions("film").size)
        fx.messages.clear()
        fx.run { restoreVersion("film", v.stamp) }
        val made = (ids() - "film").single()
        assertEquals(listOf(Str.t(R.string.projectcontroller_version_restored, fx.controller.listProjects().first { it.id == made }.name)), fx.messages.toList())
        assertEquals(2.0, fx.savedStart(made, 101)!!, 0.0)
        assertNull("the project itself is as it was", fx.savedStart("film", 101))
        assertFalse(fx.has(101))
    }

    @Test fun aVersionThatCantBeReadMakesNoProject() {
        desk.openFilm()
        fx.call { save() }
        val stamp = fx.controller.versions("film").single().stamp
        val before = files()
        for (s in listOf(stamp + 1, stamp)) {
            fx.messages.clear()
            if (s == stamp) SaveFaults.arm(SaveFaults.At.NEW_PROJECT_FILE)
            fx.run { restoreVersion("film", s) }
            assertTrue(fx.messages.single().startsWith(startOf(R.string.projectcontroller_version_failed)))
            assertEquals(before, files())
        }
        assertEquals(emptyList<Any>(), fx.controller.versions("gone"))
    }

    @Test fun onlyAProjectThatIsClosedIsDeleted() {
        desk.openFilm()
        fx.write("two", "Andra")
        ExportSettings.save(fx.context, "two", ExportSettings(soundOnly = true))
        File(fx.dir, "versions/two").apply { mkdirs() }.let { File(it, "5.fcproj").writeText("x"); File(it, "5.media.json").writeText("{}") }
        fx.run { deleteProject("film") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_open_another_first)), fx.messages.toList())
        fx.messages.clear()
        fx.run { deleteProject("two") }
        assertEquals(emptyList<String>(), fx.messages.toList())
        assertEquals(setOf("film"), ids())
        assertTrue("nothing of it is left", files().none { "two" in it })
        assertFalse("its export settings neither", ExportSettings.load(fx.context, "two").soundOnly)
        fx.run { deleteProject("..") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_delete_failed)), fx.messages.toList())
        assertTrue(fx.project("film").exists())
    }

    @Test fun mediaACopyLinksOutliveTheProjectTheyCameWith() {
        desk.openFilm()
        val own = File(fx.context.filesDir, "media/two/clip.mp4").apply { parentFile!!.mkdirs(); writeText("film") }
        fx.write("two", "Andra", desk.links(1L to android.net.Uri.fromFile(own)))
        fx.run { duplicateProject("two") }
        val copy = (ids() - setOf("film", "two")).single()
        fx.run { deleteProject("two") }
        assertTrue("the copy plays it", own.exists())
        fx.run { deleteProject(copy) }
        assertFalse("no project does", own.exists())
        assertEquals(setOf("film"), ids())
    }

    @Test fun theListNamesEveryProjectOnce() {
        desk.openFilm()
        fx.call { save() }
        fx.write("aktuellt", "")
        fx.write("arkiv_20260102_030405", "")
        fx.write("arkiv_old", "")
        fx.write("lost", "")
        fx.side("lost").writeText("{")
        fx.write("going", "Raderas")
        File(fx.dir, "going.deleting").writeText("")
        fx.project("film").copyTo(File(fx.dir, "film (schema v15 backup).fcproj"))
        JSONObject(fx.side("aktuellt").readText()).let { o -> o.getJSONObject("meta").put("modified", Long.MAX_VALUE / 2); fx.side("aktuellt").writeText(o.toString()) }
        val list = fx.controller.listProjects()
        assertEquals("the newest first", "aktuellt", list.first().id)
        val names = list.associate { it.id to it.name }
        assertEquals(setOf("film", "aktuellt", "arkiv_20260102_030405", "arkiv_old", "lost"), names.keys)
        assertEquals("Filmen", names["film"])
        assertEquals(Str.t(R.string.projectcontroller_my_project), names["aktuellt"])
        assertEquals(Str.t(R.string.projectcontroller_archive_name, "old"), names["arkiv_old"])
        assertNotEquals("a time, not the file's name", Str.t(R.string.projectcontroller_archive_name, "20260102_030405"), names["arkiv_20260102_030405"])
        assertEquals("lost", names["lost"])
        assertEquals(4, list.first { it.id == "film" }.clips)
    }

    @Test fun aDamagedSideFileIsReadFromItsBackupOrKept() {
        desk.openFilm()
        fx.write("two", "Andra")
        val two = fx.side("two")
        two.copyTo(File(two.path + ".bak"))
        two.writeText("{")
        fx.run { openProject("two") }
        assertEquals("Andra", fx.controller.currentName)
        assertEquals(Str.t(R.string.projectcontroller_restored) + " (" + Str.t(R.string.projectcontroller_side_backup_used) + ")", fx.messages.last())
        fx.write("three", "Tredje")
        fx.side("three").writeText("not json")
        fx.run { openProject("three") }
        assertEquals("three", fx.controller.currentId)
        assertTrue("the timeline is there all the same", fx.has(101))
        assertEquals(Str.t(R.string.projectcontroller_restored) + " (" + Str.t(R.string.projectcontroller_side_broken) + ")", fx.messages.last())
        assertTrue(fx.dir.listFiles()!!.any { it.name.startsWith("three.media.json") && ".rescued-" in it.name && it.readText() == "not json" })
    }

    /** Listed as it opens: a damaged side file's backup has the name, the length and the clips. */
    @Test fun aDamagedSideFilesProjectIsListedFromItsBackup() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.side("two").copyTo(File(fx.side("two").path + ".bak"))
        fx.side("two").writeText("{")
        assertEquals("Andra", fx.controller.listProjects().single { it.id == "two" }.name)
    }

    /** With no whole side file nothing is made of the project, and nothing is written over the damaged one. */
    @Test fun aProjectWithoutAWholeSideFileIsNeitherCopiedNorRenamed() {
        desk.openFilm()
        fx.write("two", "Andra")
        fx.side("two").writeText("{\"media\":[{\"item\":1")
        File(fx.side("two").path + ".bak").writeText("{\"me")
        val before = files()
        fx.messages.clear()
        fx.run { duplicateProject("two") }
        fx.run { renameProject("two", "Nytt") }
        val why = Str.t(R.string.projectcontroller_side_refused)
        assertEquals(listOf(Str.t(R.string.projectcontroller_duplicate_failed, why), Str.t(R.string.projectcontroller_rename_failed_reason, why)), fx.messages.toList())
        assertEquals(before, files())
        assertEquals("{\"media\":[{\"item\":1", fx.side("two").readText())
        assertEquals(setOf("film", "two"), ids())
    }

    @Test fun aVersionWithADamagedSideFileMakesNoProject() {
        desk.openFilm()
        fx.call { save() }
        val stamp = fx.controller.versions("film").single().stamp
        File(fx.dir, "versions/film/$stamp.media.json").writeText("{")
        val before = files()
        fx.messages.clear()
        fx.run { restoreVersion("film", stamp) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_version_failed, Str.t(R.string.projectcontroller_side_refused))), fx.messages.toList())
        assertEquals(before, files())
    }

    @Test fun aSaveCutOffBetweenItsFilesOpensAsBeforeIt() {
        desk.openFilm()
        fx.call { save() }
        fx.run { remove(100, false) }
        SaveFaults.arm(SaveFaults.At.SIDE_FILE)
        fx.call { save() }
        assertNull("the newer timeline is on disk", fx.savedStart("film", 100))
        fx.restart()
        desk.install()
        fx.run { restore() }
        assertEquals("film", fx.controller.currentId)
        assertTrue("the whole pair before it was opened", fx.has(100))
        assertEquals(Str.t(R.string.projectcontroller_restored) + " (" + Str.t(R.string.projectcontroller_pair_previous) + ")", fx.messages.single())
        assertTrue("the newer file is kept", fx.dir.list()!!.any { it.startsWith("film.fcproj.unpaired-") })
    }

    @Test fun theLastProjectIsThereAfterADeath() {
        desk.openFilm()
        fx.run { addMarker(1f) }
        fx.state.playhead = 1.52f
        fx.call { save() }
        fx.run { addMarker(3f) }
        fx.restart()
        desk.install()
        fx.run { restore() }
        assertEquals("film", fx.controller.currentId)
        assertEquals("what was saved", listOf(1.0), fx.seq.markers.map { it.time })
        assertEquals(1.52f, fx.state.playhead, 1e-3f)
        assertEquals(desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
        assertFalse(fx.controller.restoring)
    }

    @Test fun aLastProjectThatCantBeReadIsLeftAlone() {
        fx.run { restore() }
        assertEquals("no project yet: nothing to say", emptyList<String>(), fx.messages.toList())
        desk.openFilm()
        fx.call { save() }
        fx.project("film").writeText("broken")
        fx.project("film").copyTo(File(fx.dir, "film.fcproj.prev"), overwrite = true)
        fx.restart()
        desk.install()
        fx.run { restore() }
        assertNotEquals("film", fx.controller.currentId)
        assertTrue(fx.messages.last().startsWith(Str.t(R.string.projectcontroller_open_failed, ProjectCoverageFilm.DAMAGED)))
        assertEquals("broken", fx.project("film").readText())
        assertFalse(fx.controller.restoring)
    }

    @Test fun clipsTooShortToSeeGoAtTheOpening() {
        desk.openFilm { c -> K75ControllerDesk.clips(c, "video", 1).put(K75ControllerDesk.clip(120, 2, 1.0, 0.01)).put(K75ControllerDesk.clip(121, 2, 3.0, 0.04)) }
        assertFalse(fx.has(120))
        assertTrue("one frame is a clip", fx.has(121))
    }

    @Test fun cachesAreClearedOnlyWhenWhoseTheyAreCanBeTold() {
        desk.openFilm()
        fx.write("two", "Andra", desk.links(2L to desk.uri("forest.mp4")))
        val use = fx.call { projectCacheUse("film") }
        assertNotNull(use)
        assertEquals(0L, use!!.total)
        assertEquals("forest.mp4 is the other project's too", 1, use.shared)
        fx.run { clearProjectCaches("film") }
        assertEquals(listOf(Str.t(R.string.project_cache_nothing)), fx.messages.toList())
        fx.messages.clear()
        fx.run { clearProjectCaches("gone") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_project_missing)), fx.messages.toList())
        fx.messages.clear()
        fx.side("two").writeText("{")
        assertEquals(0, fx.call { projectCacheUse("film") }!!.shared)
    }

    @Test fun mediaInUseCountsEveryProject() {
        desk.openFilm()
        fx.write("two", "Andra", desk.links(1L to desk.uri("other.mp4")))
        val used = fx.call { mediaInUse() }
        assertTrue(used.complete)
        for (n in listOf("beach.mp4", "forest.mp4", "other.mp4")) assertTrue(n, used.mayUse(desk.uri(n).toString()))
        assertFalse(used.mayUse(desk.uri("free.mp4").toString()))
        fx.side("two").writeText("[")
        assertTrue("the damaged file can still be searched", fx.call { mediaInUse() }.complete)
    }

    @Test fun mediaTakenOutOfTheProjectAreNotSavedWithIt() {
        desk.openFilm()
        fx.run { deleteMedia(listOf(1), emptyList()) }
        fx.call { save() }
        val media = JSONObject(fx.side("film").readText()).getJSONArray("media")
        assertEquals(listOf(2L), K75ControllerDesk.objs(media).map { it.getLong("item") })
        assertEquals("kept for Undo", desk.uri("beach.mp4"), fx.controller.originalUriOf(1))
        assertEquals(JSONArray().put(100L).put(110L).toString(), fx.engine.calls("edit.clear").last().getJSONArray("clips").toString())
    }
}
