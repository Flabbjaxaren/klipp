package se.gendut.klipp

import android.content.Context
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ControllerClose
import se.gendut.klipp.engine.SaveFaults
import se.gendut.klipp.engine.SaveOutcome
import java.util.concurrent.TimeUnit

/** ProjectController's saves, openings and switches: what is on disk and on the screen after each, also when one fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class ProjectCoverageStorageTest {
    @get:Rule val film = ProjectCoverageFixture()

    private val V1 = ProjectCoverageFilm.V1
    private val current: String? get() = film.context.getSharedPreferences("klipp", Context.MODE_PRIVATE).getString("current", null)
    private fun moveForest(to: Float) = film.run { move(film.ui(101), to, V1, false) }

    // ---------------------------------------------------------------- saving

    @Test fun aNewProjectIsThereAfterARestartWithItsNameSettingsAndExtras() {
        film.controller.extraSave = { JSONObject().put("grade", 7) }
        film.run { newProject("Semester", 1080, 1920, 30.0, 44_100, true) }
        val id = film.controller.currentId
        assertEquals(listOf(Str.t(R.string.projectcontroller_new_project, "Semester")), film.messages.toList())
        assertEquals(id, current)

        film.restart()
        var extra: JSONObject? = null
        film.controller.onExtraRestore = { extra = it }
        film.run { restore() }

        assertEquals(id, film.controller.currentId)
        assertEquals("Semester", film.controller.currentName)
        assertEquals(7, extra?.getInt("grade"))
        assertEquals(listOf(1080, 1920, 44_100), listOf(film.seq.width, film.seq.height, film.seq.sampleRate))
        assertTrue("mono", film.seq.mono)
        assertEquals(30.0, film.controller.snapshot.fps, 0.0)
        assertFalse(film.controller.restoring)
        assertEquals(listOf(Str.t(R.string.projectcontroller_restored)), film.messages.toList())
    }

    @Test fun anUnnamedEmptyProjectMakesNoFile() {
        film.run { newProject() }
        assertEquals(SaveOutcome.SKIPPED, film.call { save() })
        assertEquals(emptyList<String>(), film.dir.list().orEmpty().filter { it.endsWith(".fcproj") })
    }

    @Test fun aProjectOpensWhereThePlayheadWasLeft() {
        film.openFilm()
        film.state.playhead = 3.2f
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        film.restart()
        film.run { restore() }
        assertEquals(3.2f, film.state.playhead, 1e-4f)
        assertFalse("opening isn't something to undo", film.controller.snapshot.canUndo)
    }

    @Test fun anEditIsSavedAfterAPause() {
        film.openFilm()
        moveForest(3f)
        film.advance(1199)
        assertEquals(2.0, film.savedStart("film", 101)!!, 0.0)
        film.advance(1)
        assertEquals(3.0, film.savedStart("film", 101)!!, 0.0)
        assertNull(film.controller.saveProblem)
    }

    @Test fun editsWithoutAPauseAreSavedAfterFiveSeconds() {
        film.openFilm()
        for (i in 1..5) {
            moveForest(2f + i)
            if (i < 5) film.advance(1000)
        }
        film.advance(999)
        assertEquals("never a pause of 1.2 s", 2.0, film.savedStart("film", 101)!!, 0.0)
        film.advance(1)
        assertEquals(7.0, film.savedStart("film", 101)!!, 0.0)
    }

    @Test fun aFailedSaveLeavesTheFileAloneAndCanBeTriedAgain() {
        film.openFilm()
        val before = film.project("film").readBytes()
        moveForest(3f)
        SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
        assertEquals(SaveOutcome.FAILED, film.call { save() })
        assertArrayEquals(before, film.project("film").readBytes())
        assertNotNull(film.controller.saveProblem)
        assertEquals(listOf(film.controller.saveProblem), film.messages.toList())
        assertEquals("the work is still there", 3.0, film.clip(101).start, 0.0)

        film.run { retrySave() }
        assertNull(film.controller.saveProblem)
        assertEquals(3.0, film.savedStart("film", 101)!!, 0.0)
    }

    @Test fun aSaveCutBetweenItsTwoFilesOpensAsTheLastWholeOne() {
        film.openFilm()
        moveForest(3f)
        film.call { save() }
        moveForest(4f)
        SaveFaults.arm(SaveFaults.At.SIDE_FILE)
        assertEquals(SaveOutcome.FAILED, film.call { save() })
        assertEquals("the newer project file was written", 4.0, film.savedStart("film", 101)!!, 0.0)

        film.restart()
        film.run { restore() }
        assertEquals("the project file the side file belongs to", 3.0, film.clip(101).start, 0.0)
        assertEquals(listOf(Str.t(R.string.projectcontroller_restored) + " (" + Str.t(R.string.projectcontroller_pair_previous) + ")"), film.messages.toList())
        assertEquals("the newer one is kept", 1, film.dir.list().orEmpty().count { it.startsWith("film.fcproj.unpaired-") })
    }

    @Test fun anUnreadableEngineKeepsTheTimelineAndNeverSavesOverTheProject() {
        film.openFilm()
        val before = film.project("film").readBytes()
        film.engine.snapshotError = "out of memory"
        moveForest(3f)
        assertEquals("what was shown stays", listOf(100L, 101L, 110L, 111L), film.state.clips.map { it.id }.sorted())
        assertTrue(Str.t(R.string.projectcontroller_read_project_failed, "out of memory") in film.messages)
        assertEquals(SaveOutcome.FAILED, film.call { save() })
        assertArrayEquals(before, film.project("film").readBytes())

        film.engine.snapshotError = null
        assertEquals(SaveOutcome.SAVED, film.call { save() })
        assertEquals("the edit made meanwhile", 3.0, film.savedStart("film", 101)!!, 0.0)
        assertEquals(3f, film.ui(101).start, 0f)
    }

    @Test fun closingMakesTheSaveThatWasWaiting() {
        film.openFilm()
        moveForest(3f)
        assertEquals(2.0, film.savedStart("film", 101)!!, 0.0)
        film.close {
            val job = checkNotNull(ControllerClose.pending)
            val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
            while (!job.isCompleted) {
                check(System.nanoTime() < limit) { "the close never finished" }
                shadowOf(Looper.getMainLooper()).idle()
                Thread.yield()
            }
        }
        assertEquals(3.0, film.savedStart("film", 101)!!, 0.0)
        assertEquals("the engine is released", 0, ProjectCoverageEngines.alive)
    }

    // ---------------------------------------------------------------- switching

    @Test fun switchingSavesTheOneLeftAndMixesNothing() {
        film.write("other", "Annat") { it.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("clips").getJSONObject(1).put("start", 6.0) }
        film.openFilm()
        moveForest(3f)
        film.state.selected = 101
        val epoch = film.controller.projectEpoch
        var left = 0
        film.controller.onProjectLeaving = { left++ }

        film.run { openProject("other") }
        assertEquals("Annat", film.controller.currentName)
        assertEquals(6.0, film.clip(101).start, 0.0)
        assertNull("the same number is another clip here", film.state.selected)
        assertTrue(film.controller.projectEpoch > epoch)
        assertEquals(1, left)
        assertEquals(0, film.controller.switching)
        assertEquals("the edit went to the project it was made in", 3.0, film.savedStart("film", 101)!!, 0.0)
        assertEquals(6.0, film.savedStart("other", 101)!!, 0.0)

        film.run { openProject("film") }
        assertEquals(3.0, film.clip(101).start, 0.0)
    }

    @Test fun aProjectThatCantBeSavedIsNotLeft() {
        film.write("other")
        film.openFilm()
        moveForest(3f)
        for (leave in listOf<() -> Unit>({ film.run { openProject("other") } }, { film.run { newProject("Ny") } })) {
            film.messages.clear()
            SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
            leave()
            assertEquals("film", film.controller.currentId)
            assertEquals(3.0, film.clip(101).start, 0.0)
            assertTrue("its undo history too", film.controller.snapshot.canUndo)
            assertEquals(Str.t(R.string.projectcontroller_switch_stopped), film.messages.last())
            assertEquals(0, film.controller.switching)
        }
        assertEquals(setOf("film", "other"), film.controller.listProjects().map { it.id }.toSet())
    }

    @Test fun aDamagedProjectGoesBackToTheOneThatWasOpen() {
        film.write("broken")
        film.project("broken").writeText("not a project")
        film.openFilm()
        moveForest(3f)
        film.run { openProject("broken") }
        assertEquals("film", film.controller.currentId)
        assertEquals("film", current)
        assertEquals("Filmen", film.controller.currentName)
        assertEquals(3.0, film.clip(101).start, 0.0)
        assertEquals(Str.t(R.string.projectcontroller_open_failed, ProjectCoverageFilm.DAMAGED), film.messages.last())

        moveForest(4f)
        film.advance(1200)
        assertEquals("not a project", film.project("broken").readText())
        assertEquals("saved as before", 4.0, film.savedStart("film", 101)!!, 0.0)
    }

    @Test fun aProjectThatIsGoneIsSaidAndNothingChanges() {
        film.openFilm()
        val epoch = film.controller.projectEpoch
        film.run { openProject("gone") }
        assertEquals("film", film.controller.currentId)
        assertEquals(epoch, film.controller.projectEpoch)
        assertEquals(listOf(Str.t(R.string.projectcontroller_project_missing)), film.messages.toList())
    }

    // ---------------------------------------------------------------- starting

    @Test fun aDamagedLastProjectIsNeverWrittenOver() {
        film.openFilm()
        film.project("film").writeText("not a project")
        film.restart()
        film.run { restore() }
        assertNotEquals("film", film.controller.currentId)
        assertNull(film.controller.snapshot.sequence)
        assertEquals("the next start tries it again", "film", current)
        assertTrue(film.messages.single().startsWith(Str.t(R.string.projectcontroller_open_failed, ProjectCoverageFilm.DAMAGED)))
        film.run { requestSave() }
        film.advance(5000)
        assertEquals("not a project", film.project("film").readText())

        film.run { newProject("Ny") }
        assertEquals("work goes on in a project of its own", film.controller.currentId, current)
        assertEquals("not a project", film.project("film").readText())
    }

    @Test fun nothingIsSavedWhenNotEvenAnEmptyProjectCanBeMade() {
        film.openFilm()
        film.project("film").writeText("not a project")
        film.restart()
        film.engine.refuse("file.newProject", "no memory")
        film.run { restore() }
        val said = Str.t(R.string.projectcontroller_restore_last_failed, ProjectCoverageFilm.DAMAGED)
        assertEquals(said, film.controller.saveProblem)
        assertEquals(listOf(said), film.messages.toList())
        film.run { requestSave(); saveNow() }
        film.advance(5000)
        assertEquals(SaveOutcome.SKIPPED, film.call { save() })
        assertEquals(emptyList<JSONObject>(), film.engine.calls("file.save"))
        assertEquals("not a project", film.project("film").readText())
    }

    @Test fun aDamagedSideFileIsReadFromItsBackup() {
        film.openFilm()
        film.run { renameProject("film", "Nytt namn") }
        film.call { save() }
        film.side("film").writeText("{\"media\":")
        film.restart()
        film.run { restore() }
        assertEquals("Nytt namn", film.controller.currentName)
        assertEquals(2.0, film.clip(101).start, 0.0)
        assertEquals(listOf(Str.t(R.string.projectcontroller_restored) + " (" + Str.t(R.string.projectcontroller_side_backup_used) + ")"), film.messages.toList())
    }

    @Test fun aMissingFileKeepsItsLinkThroughASave() {
        val uri = "file:///projectcoverage/missing.mov"
        film.write("film", media = JSONArray().put(JSONObject().put("item", 1).put("uri", uri)))
        film.run { openProject("film") }
        assertEquals(Str.p(R.plurals.projectcontroller_restored_missing, 1, 1), film.messages.last())
        assertEquals(1, film.controller.missingCount)
        assertNull(film.controller.uriOf(1))
        assertEquals("both its clips use the one file", listOf("beach.mp4"), film.controller.missingInUse())

        moveForest(3f)
        film.call { save() }
        val links = JSONObject(film.side("film").readText()).getJSONArray("media")
        assertEquals(1, links.length())
        assertEquals(uri, links.getJSONObject(0).getString("uri"))
    }

    // ---------------------------------------------------------------- copies and versions

    @Test fun aCopyHasTheNewestEditsAndLivesItsOwnLife() {
        film.openFilm()
        moveForest(3f)
        film.run { duplicateProject("film") }
        val copy = film.controller.listProjects().single { it.id != "film" }
        assertEquals(Str.t(R.string.projectcontroller_copy_name, "Filmen"), copy.name)
        assertEquals(4, copy.clips)
        moveForest(4f)
        film.call { save() }
        film.run { openProject(copy.id) }
        assertEquals(3.0, film.clip(101).start, 0.0)
    }

    @Test fun aFailedCopyLeavesNothingBehind() {
        film.openFilm()
        film.call { save() }
        val before = film.dir.list().orEmpty().toSet()
        SaveFaults.arm(SaveFaults.At.NEW_PROJECT_FILE)
        film.run { duplicateProject("film") }
        assertEquals(before, film.dir.list().orEmpty().toSet())
        assertEquals(1, film.messages.size)

        film.messages.clear()
        SaveFaults.arm(SaveFaults.At.PROJECT_FILE)
        film.run { duplicateProject("film") }
        assertEquals("the open project's newest work isn't on disk", before, film.dir.list().orEmpty().toSet())
        assertEquals(Str.t(R.string.projectcontroller_copy_save_failed), film.messages.last())
    }

    @Test fun anEarlierVersionComesBackBesideTheProject() {
        film.openFilm()
        moveForest(3f)
        film.call { save() }
        val version = film.controller.versions("film").single()
        assertEquals(4, version.clips)
        assertEquals(6.0, version.duration, 1e-6)
        moveForest(4f)
        film.call { save() }

        film.run { restoreVersion("film", version.stamp) }
        val back = film.controller.listProjects().single { it.id != "film" }
        assertEquals(Str.t(R.string.projectcontroller_version_restored, back.name), film.messages.last())
        assertEquals(3.0, film.savedStart(back.id, 101)!!, 0.0)
        assertEquals("the project itself is left", 4.0, film.savedStart("film", 101)!!, 0.0)
    }

    @Test fun onlyAClosedProjectIsDeletedAndRenamedOnDisk() {
        film.write("other", "Annat")
        film.openFilm()
        film.run { deleteProject("film") }
        assertEquals(listOf(Str.t(R.string.projectcontroller_open_another_first)), film.messages.toList())
        assertTrue(film.project("film").exists())

        film.run { renameProject("other", "Bröllop") }
        assertEquals("Bröllop", film.controller.listProjects().single { it.id == "other" }.name)
        assertEquals("Filmen", film.controller.currentName)

        film.run { deleteProject("other") }
        assertEquals(emptyList<String>(), film.dir.list().orEmpty().filter { it.startsWith("other") })
        assertTrue(film.project("film").exists())
        film.messages.clear()
        film.run { renameProject("other", "Igen") }
        assertFalse("no side file without a project", film.side("other").exists())
        assertEquals(1, film.messages.size)
    }
}
