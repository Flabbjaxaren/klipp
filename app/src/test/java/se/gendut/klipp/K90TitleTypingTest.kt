package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Title typing sessions: a refused save never undoes someone else's step and never loses the session's own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K90TitleTypingTest {
    @get:Rule val film = ProjectCoverageFixture()

    private var id = 0L
    private val original = "Hej"

    @Before fun open() {
        film.openFilm()
        id = film.makeTitle(original)
        film.messages.clear()
    }

    private fun text(): String = film.clip(id).text!!.text
    private fun name(): String? = film.clip(id).name
    private fun save(t: String, session: Any?) = film.run { setTitle(id, text = t, session = session) }
    private fun undo() = film.run { undo() }
    private fun redo() = film.run { redo() }

    @Test fun sameSessionDoesNotJoinAcrossProjects() {
        val s = Any()
        film.write("andra", "Andra")
        save("A", s)
        film.run { openProject("andra") }
        id = film.makeTitle("Andra")
        save("X", null)
        save("Y", s)
        undo()
        assertEquals("X", text())
        film.run { openProject("film") }
        assertEquals("A", film.seq.video.flatMap { it.clips }.single { it.text != null }.text!!.text)
    }

    @Test fun firstWriteRefusedCanRetry() {
        val s = Any()
        val base = film.steps
        film.engine.refuse("graphics.setText", "locked")
        save("A", s)
        assertEquals(original, text())
        assertEquals(base, film.steps)
        film.engine.accept()
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals(original, text())
    }

    // The controller has a current snapshot when the save starts. Only the read AFTER it fails.
    @Test fun failedReadAfterSavingNeverClaimsAnOlderStep() {
        save("X", null)
        val session = Any()
        film.engine.snapshotError = "gone"
        try { save("A", session) } finally { film.engine.snapshotError = null }
        film.call { refresh() }
        assertEquals("A", text())
        undo()
        assertEquals("X", text())
        save("AB", session)
        undo()
        assertEquals("X", text())
    }

    // Joining must work in place: the engine must not need redo to preserve A.
    @Test fun refusedTextWithRedoAlsoRefusedKeepsSessionStep() {
        val s = Any()
        save("A", s)
        film.engine.refuse("graphics.setText", "locked")
        film.engine.refuse("edit.redo", "no redo")
        save("AB", s)
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        assertTrue(film.engine.calls("edit.redo").isEmpty())
        assertEquals(film.engine.calls("klipp.beginGroup").size, film.engine.calls("klipp.endGroup").size)
        assertEquals("A", text())
        assertEquals(1, film.messages.size)
        film.engine.accept()
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun successfulCaptionBetweenSavesStaysIndependent() {
        val s = Any()
        save("A", s)
        film.run { setCaptionText(401, "Kvar", null) }
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals("A", text())
        assertEquals("Kvar", film.caption(401).text)
    }

    @Test fun userUndoBetweenSavesEndsTheGroup() {
        val s = Any()
        save("A", s)
        undo()
        save("B", s)
        assertEquals("B", text())
        undo()
        assertEquals(original, text())
    }

    @Test fun refusedTextAloneKeepsSessionAsOneStep() {
        val s = Any()
        save("A", s)
        film.engine.refuse("graphics.setText", "locked")
        save("AB", s)
        assertEquals("A", text())
        assertEquals(1, film.messages.size)
        film.engine.accept()
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun refusedFirstBeginGroupChangesNothing() {
        film.engine.refuse("klipp.beginGroup", "busy")
        save("A", Any())
        assertEquals(original, text())
        assertEquals(1, film.messages.size)
        assertTrue(film.engine.calls("graphics.setText").isEmpty())
        film.engine.accept()
        save("A", Any())
        assertEquals("A", text())
    }

    @Test fun refusedLaterBeginGroupKeepsEarlierStep() {
        val s = Any()
        save("A", s)
        film.engine.refuse("klipp.beginGroup", "busy")
        save("AB", s)
        assertEquals("A", text())
        assertEquals(1, film.messages.size)
        film.engine.accept()
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun staleSnapshotCannotUndoAnInterveningCaptionEdit() {
        val s = Any()
        save("A", s)
        film.engine.snapshotError = "gone"
        try { film.run { setCaptionText(401, "Också kvar", null) } }
        finally { film.engine.snapshotError = null }
        save("AB", s)
        assertEquals("AB", text())
        assertEquals("Också kvar", film.caption(401).text)
        undo()
        assertEquals("A", text())
        assertEquals("Också kvar", film.caption(401).text)
    }

    @Test fun refusedUndoWhenReturningToOriginalKeepsTheDraftForRetry() {
        val s = Any()
        val base = film.steps
        save("A", s)
        film.engine.refuse("edit.undo", "no undo")
        film.run { stageTitle(s, id, snapshotEpoch, original); flushTitle(s) }
        assertEquals("A", text())
        assertTrue(film.messages.isNotEmpty())
        film.engine.accept()
        film.run { flushTitle(s) }
        assertEquals(original, text())
        assertEquals(base, film.steps)
    }

    @Test fun persistentReadFailureDoesNotWriteOrUndo() {
        val s = Any()
        save("A", s)
        val writes = film.engine.calls("graphics.setText").size
        film.engine.snapshotError = "gone"
        try {
            film.call { refresh() }
            save("AB", s)
        } finally { film.engine.snapshotError = null }
        assertEquals(writes, film.engine.calls("graphics.setText").size)
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        film.call { refresh() }
        assertEquals("A", text())
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals(original, text())
    }

    @Test fun returningToOriginalLeavesOriginalText() {
        val base = film.steps
        val s = Any()
        save("A", s)
        save("AB", s)
        save(original, s)
        assertEquals(base, film.steps)
        assertEquals(1, film.engine.calls("edit.undo").size)
        assertTrue(film.engine.calls("edit.redo").isEmpty())
        assertEquals(original, text())
        assertTrue(film.messages.isEmpty())
    }

    @Test fun sameTextTwiceMakesOneStep() {
        val s = Any()
        save("A", s)
        save("A", s)
        assertEquals(1, film.engine.calls("graphics.setText").size)
        undo()
        assertEquals(original, text())
    }

    @Test fun nameFollowsTextAndUndoRestoresIt() {
        val before = name()
        save("Rubrik\nandra raden", Any())
        assertEquals("Rubrik", name())
        undo()
        assertEquals(before, name())
        assertEquals(original, text())
    }

    @Test fun refusedRenameIsSecondaryAndShowsMessage() {
        val s = Any()
        val before = name()
        film.engine.refuse("clip.rename", "no rename")
        save("A", s)
        assertEquals("A", text())
        assertEquals(before, name())
        assertTrue(film.messages.single().contains("no rename"))
        film.engine.accept()
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun undoRedoRoundTripAcrossSession() {
        val s = Any()
        save("A", s)
        save("AB", s)
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        assertTrue(film.engine.calls("edit.redo").isEmpty())
        assertEquals(Str.t(R.string.projectcontroller_undo_title_text), film.engine.labels.last())
        undo()
        assertEquals(original, text())
        redo()
        assertEquals("AB", text())
    }

    @Test fun refusedFlushStopsSwitchAndNewThenRetries() {
        film.write("andra", "Andra")
        film.run { stageTitle(Any(), id, snapshotEpoch, "Ny text") }
        film.engine.refuse("graphics.setText", "locked")
        film.run { openProject("andra") }
        assertEquals("film", film.controller.currentId)
        film.run { newProject("Nytt") }
        assertEquals("film", film.controller.currentId)
        assertEquals(original, text())

        film.engine.accept()
        film.run { openProject("andra") }
        assertEquals("andra", film.controller.currentId)
        film.run { openProject("film") }
        assertEquals("Ny text", text())
    }

    @Test fun flushWithLostSnapshotDoesNotSwitchOrDropDraft() {
        film.write("andra", "Andra")
        film.run { stageTitle(Any(), id, snapshotEpoch, "Ny text") }
        film.engine.snapshotError = "gone"
        try {
            film.run { setCaptionText(401, "Också kvar", null) }
            film.run { openProject("andra") }
            assertEquals("film", film.controller.currentId)
            assertTrue(film.engine.calls("graphics.setText").isEmpty())
            assertTrue(film.engine.calls("edit.undo").isEmpty())
        } finally { film.engine.snapshotError = null }
        film.run { openProject("andra") }
        assertEquals("andra", film.controller.currentId)
        film.run { openProject("film") }
        assertEquals("Ny text", text())
    }
}
