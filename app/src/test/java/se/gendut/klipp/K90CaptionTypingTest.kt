package se.gendut.klipp

import org.junit.Before
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Caption typing sessions: a refused save never undoes someone else's step and never loses the session's own. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K90CaptionTypingTest {
    @get:Rule val film = ProjectCoverageFixture()

    private val cap = 400L
    private val original = "Hello there friend"

    @Before fun open() { film.openFilm() }

    private fun text(): String = film.seq.captions.first { it.id == cap }.text
    private fun save(t: String, session: Any?) = film.run { setCaptionText(cap, t, session) }
    private fun undo() = film.run { undo() }
    private fun refuseText(t: String) =
        film.engine.refuse("captions.setText", "refused") { it.getString("text") == t }

    @Test fun sameSessionIsOneUndoStep() {
        val s = Any(); val base = film.steps
        save("a", s); save("ab", s)
        assertEquals(base + 1, film.steps)
        assertEquals("ab", text())
        undo()
        assertEquals(original, text())
    }

    @Test fun refusedFirstSaveRetryDoesNotUndoOthersStep() {
        val s = Any()
        save("X", null)
        val base = film.steps
        refuseText("Y")
        save("Y", s)
        film.engine.accept()
        save("Y", s)
        assertEquals("Y", text())
        assertEquals(base + 1, film.steps)
        undo()
        assertEquals("X", text())
    }

    @Test fun refusedSecondSaveKeepsFirstChange() {
        val s = Any()
        save("A", s)
        val base = film.steps
        refuseText("AB")
        save("AB", s)
        assertEquals("A", text())
        assertEquals(base, film.steps)
        assertTrue(film.messages.isNotEmpty())
        film.engine.accept()
        save("AB", s)
        assertEquals("AB", text())
        assertEquals(base, film.steps)
        undo()
        assertEquals(original, text())
    }

    @Test fun otherSessionStartsItsOwnStep() {
        save("A", Any()); save("B", Any())
        assertEquals("B", text())
        undo()
        assertEquals("A", text())
    }

    @Test fun editBetweenSavesIsNotUndone() {
        val s = Any()
        save("A", s)
        save("Z", null)
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals("Z", text())
    }

    @Test fun repeatedRefusalsLeaveNoTraces() {
        val s = Any()
        save("X", null)
        val steps = film.steps
        val labels = film.engine.labels
        film.engine.refuse("captions.setText", "refused")
        repeat(3) { save("Y", s) }
        assertEquals("X", text())
        assertEquals(steps, film.steps)
        assertEquals(labels, film.engine.labels)
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        film.engine.accept()
        save("Y", s)
        assertEquals(steps + 1, film.steps)
    }

    @Test fun userUndoBetweenSavesMakesSessionStepStale() {
        val s = Any(); val base = film.steps
        save("A", s)
        undo()
        save("AB", s)
        assertEquals("AB", text())
        assertEquals(base + 1, film.steps)
        undo()
        assertEquals(original, text())
    }

    @Test fun refusalDoesNotNeedRedoForRecovery() {
        val s = Any()
        save("A", s)
        refuseText("AB")
        film.engine.refuse("edit.redo", "no redo")
        save("AB", s)
        assertEquals("A", text())
        assertEquals(1, film.messages.size)
        assertTrue(film.engine.calls("edit.redo").isEmpty())
        film.engine.accept()
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun staleSnapshotCannotUndoAnInterveningEdit() {
        val s = Any()
        save("A", s)
        film.engine.snapshotError = "gone"
        try { film.run { setCaptionText(401, "Också kvar", null) } }
        finally { film.engine.snapshotError = null }
        save("AB", s)
        assertEquals("Också kvar", film.caption(401).text)
        undo()
        assertEquals("A", text())
        assertEquals("Också kvar", film.caption(401).text)
    }

    @Test fun readFailureAfterTheSaveDoesNotClaimThePreviousStep() {
        val s = Any()
        save("X", null)
        film.engine.snapshotError = "gone"
        try { save("A", s) } finally { film.engine.snapshotError = null }
        film.run { undo() }
        assertEquals("X", text())
        save("AB", s)
        undo()
        assertEquals("X", text())
    }

    @Test fun sameTextTwiceDoesNotReplaceHistory() {
        val s = Any()
        save("A", s)
        val steps = film.controller.snapshot.undoIds
        save("A", s)
        assertEquals(steps, film.controller.snapshot.undoIds)
        save("AB", s)
        undo()
        assertEquals(original, text())
    }

    @Test fun returningToOriginalClearsTheTypingStep() {
        val base = film.steps
        val s = Any()
        save("A", s)
        save("AB", s)
        save(original, s)
        assertEquals(original, text())
        assertEquals(base, film.steps)
    }

    @Test fun hiddenCaptionWithSameTextIsNotWrittenAgain() {
        film.run { setCaptionTrackVisible(40, false) }
        val base = film.steps
        save(original, Any())
        assertTrue(film.engine.calls("captions.setText").isEmpty())
        assertEquals(base, film.steps)
    }

    @Test fun refusedJoinPreservesFirstSave() {
        val s = Any()
        save("A", s)
        film.engine.refuse("klipp.beginGroup", "refused")
        save("AB", s)
        assertEquals("A", text())
        assertEquals(1, film.messages.size)
        assertTrue(film.engine.calls("edit.redo").isEmpty())
        film.engine.accept()
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals(original, text())
    }

    @Test fun persistentReadFailureBlocksJoiningUntilWeCanCheckTheHistory() {
        val s = Any()
        save("A", s)
        val writes = film.engine.calls("captions.setText").size
        film.engine.snapshotError = "gone"
        try {
            film.call { refresh() }
            save("AB", s)
        } finally { film.engine.snapshotError = null }
        assertEquals(writes, film.engine.calls("captions.setText").size)
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        film.call { refresh() }
        assertEquals("A", text())
        save("AB", s)
        assertEquals("AB", text())
        undo()
        assertEquals(original, text())
    }

    @Test fun hiddenCaptionCanReturnToTheOriginalWithoutAnotherStep() {
        film.run { setCaptionTrackVisible(40, false) }
        val s = Any()
        val base = film.steps
        save("A", s)
        assertEquals("A", film.seq.hiddenCaptions.single { it.id == cap }.text)
        save(original, s)
        assertEquals(original, film.seq.hiddenCaptions.single { it.id == cap }.text)
        assertEquals(base, film.steps)
    }

    @Test fun failedReadCannotUndoWhileTypingOriginal() {
        val s = Any()
        save("A", s)
        film.engine.snapshotError = "gone"
        try {
            film.call { refresh() }
            save(original, s)
        } finally { film.engine.snapshotError = null }
        assertTrue(film.engine.calls("edit.undo").isEmpty())
        film.call { refresh() }
        assertEquals("A", text())
        save(original, s)
        assertEquals(original, text())
        assertEquals(0, film.steps)
    }

    @Test fun refusedReturnToOriginalCanBeRetried() {
        val s = Any()
        save("A", s)
        film.engine.refuse("edit.undo", "no undo")
        save(original, s)
        assertEquals(1, film.messages.size)
        assertEquals("A", text())
        assertEquals(1, film.steps)
        film.engine.accept()
        save(original, s)
        assertEquals(original, text())
        assertEquals(0, film.steps)
    }
}
