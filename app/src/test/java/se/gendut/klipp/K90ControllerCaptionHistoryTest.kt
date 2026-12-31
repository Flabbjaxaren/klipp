package se.gendut.klipp

import kotlinx.coroutines.CancellationException
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionWordTimes
import se.gendut.klipp.engine.ProjectController

/** Caption operations across the controller, the engine's undo history and the project's word timing side file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90ControllerCaptionHistoryTest {
    @get:Rule val film = ProjectCoverageFixture()
    private val changed get() = Str.t(R.string.capfind_changed)
    private fun snap(id: Long) = (film.seq.captions + film.seq.hiddenCaptions).single { it.id == id }
    private fun times(id: Long) = film.seq.captionWords.starts(snap(id))?.map { Math.round(it * 1000) }
    private val first = listOf(0L, 300L, 600L)

    private fun openTimed(locked: Boolean = false) {
        film.write("film") {
            it.getJSONObject("sequence").getJSONArray("captionTracks").getJSONObject(0).put("locked", locked)
        }
        fun entry(id: Long, line: String, at: String) = JSONObject().put("caption", id)
            .put("track", 40).put("duration", 1.0).put("line", line).put("at", at)
        val file = film.side("film")
        val side = JSONObject(file.readText()).put(CaptionWordTimes.KEY, JSONArray()
            .put(entry(400, "Hello there friend", "0,300,600"))
            .put(entry(401, "Second line", "0,500")))
        file.writeText(side.toString())
        film.run { openProject("film") }
        assertEquals(first, times(400))
        assertEquals(listOf(2000L, 2500L), times(401))
        film.messages.clear()
    }

    private fun copyId() = film.state.captions.single { it.id != 400L && it.id != 401L }.id

    @Test fun hiddenCopyKeepsRelativeStartsThroughUndoRedoAndRestart() {
        openTimed()
        film.oneStep { setCaptionTrackVisible(40, false) }
        val before = film.steps
        film.run { duplicateCaption(400) }
        val copy = copyId()
        assertTrue(film.caption(copy).hidden)
        assertEquals(before + 1, film.steps)
        val shifted = first.map { it + 1000L }
        assertEquals(shifted, times(copy))
        film.run { assertTrue(film.state.undo()) }
        assertEquals(listOf(400L, 401L), film.seq.hiddenCaptions.map { it.id }.sorted())
        assertEquals(first, times(400))
        film.run { assertTrue(film.state.redo()) }
        assertEquals(shifted, times(copy))
        assertEquals(se.gendut.klipp.engine.SaveOutcome.SAVED, film.call { save() })
        film.restart()
        film.run { restore() }
        assertEquals("film", film.controller.currentId)
        assertEquals(first, times(400))
        assertEquals(shifted, times(copy))
        assertTrue(film.caption(copy).hidden)
    }

    @Test fun trimmingBothEdgesKeepsAbsoluteWordPositionsEvenOutsideTheVisibleLine() {
        openTimed()
        film.run { setCaptionTrackVisible(40, false) }
        film.run { trimCaption(400, true, 0.2f) }
        assertEquals(0.2, snap(400).start, 1e-6)
        assertEquals(first, times(400))
        film.run { trimCaption(400, false, -0.48f) }
        assertEquals(0.52, snap(400).end, 1e-6)
        assertEquals(first, times(400))
        repeat(2) { film.run { assertTrue(film.state.undo()) } }
        assertEquals(0.0, snap(400).start, 0.0)
        assertEquals(1.0, snap(400).end, 0.0)
        assertEquals(first, times(400))
        repeat(2) { film.run { assertTrue(film.state.redo()) } }
        assertEquals(0.52, snap(400).end, 1e-6)
        assertEquals(first, times(400))
    }

    @Test fun splitMergeAndUndoPreserveEachSpokenWord() {
        openTimed()
        film.run { splitCaption(400, 0.48f) }
        val right = copyId()
        fun checkParts() {
            assertEquals(first, listOf(400L, right).flatMap { id ->
                val at = checkNotNull(times(id))
                assertEquals(snap(id).text.trim().split(" ").size, at.size)
                at
            })
        }
        checkParts()
        film.run { mergeCaptions(400, right) }
        assertEquals(first, times(400))
        film.run { assertTrue(film.state.undo()) }
        checkParts()
        film.run { assertTrue(film.state.redo()) }
        assertEquals(first, times(400))
    }

    @Test fun queuedTextChangeRefusesDuplicate() {
        openTimed()
        val steps = film.steps
        film.run {
            setCaptionText(400, "Changed", Any())
            duplicateCaption(400)
        }
        assertEquals("Changed", film.caption(400).text)
        assertEquals(2, film.state.captions.size)
        assertEquals(steps + 1, film.steps)
        assertEquals(listOf(changed), film.messages.toList())
        assertNull(times(400))
        film.run { assertTrue(film.state.undo()) }
        assertEquals(first, times(400))
    }

    @Test fun missingOrLockedSourceCannotMakeACopy() {
        openTimed(locked = true)
        val before = film.seq
        film.run { duplicateCaption(999) }
        assertEquals(before, film.seq)
        assertTrue(film.messages.isEmpty())
        film.refused(changed) { duplicateCaption(400) }
        film.refused(Str.t(R.string.projectcontroller_track_locked)) { deleteCaptionTrack(40, "Captions", 2) }
        assertTrue(film.engine.calls("captions.add").isEmpty())
    }

    @Test fun duplicateFailureNeverMovesWordTimesOrCreatesAnUndoStep() {
        openTimed()
        film.engine.refuse("captions.add", "already covers this time")
        film.refused(Str.t(R.string.projectcontroller_caption_exists)) { duplicateCaption(400) }
        assertEquals(first, times(400))
    }

    @Test fun staleCaretOrInvalidGapCannotSplitAnotherLine() {
        film.openFilm()
        val c = film.caption(400)
        fun denied(expected: UiCaption, gap: Int, reason: String) {
            val replies = mutableListOf<Long?>()
            film.refused(reason) { splitAtCaptionCaret(expected, gap) { replies += it } }
            assertEquals(listOf<Long?>(null), replies)
        }
        for (old in listOf(c.copy(id = 999), c.copy(track = 41), c.copy(text = "Old"),
            c.copy(start = 0.04f), c.copy(end = 1.04f))) denied(old, 1, changed)
        denied(c, 0, Str.t(R.string.caption_caret_invalid))
        assertTrue(film.engine.calls("captions.split").isEmpty())
    }

    @Test fun invalidWriteRepliesOnceWithoutLeavingANewTrack() {
        film.openFilm()
        val slot = CaptionSlot(4f, 1f, null)
        for ((target, text) in listOf(slot to "  ", slot.copy(problem = CaptionSlotProblem.INSIDE_CAPTION) to "Hej")) {
            val replies = mutableListOf<Pair<Long?, Long?>>()
            film.refused(changed) { saveWrittenCaption(target, text, null, "Test") { c, t -> replies += c to t } }
            assertEquals(listOf(null to null), replies)
        }
        assertTrue(film.engine.calls("captions.newTrack").isEmpty())
    }

    private fun newTrack(name: String): Long {
        var made: Long? = null
        film.run { newCaptionTrack(name) { made = it } }
        return checkNotNull(made)
    }

    @Test fun removingSelectedEmptyTracksRestoresSelectionWithUndoAndRedo() {
        film.openFilm()
        val a = newTrack("A")
        val b = newTrack("B")
        val c = newTrack("C")
        film.state.simple = false
        film.state.captionTrack = b
        val before = film.steps
        film.run { deleteCaptionTracks(listOf(a, b, a)) }
        assertEquals(before + 1, film.steps)
        assertEquals(listOf(40L, c), film.controller.captionTracks.map { it.id })
        assertEquals(c, film.state.captionTrack)
        film.run { assertTrue(film.state.undo()) }
        assertEquals(listOf(40L, a, b, c), film.controller.captionTracks.map { it.id })
        assertEquals(b, film.state.captionTrack)
        film.run { assertTrue(film.state.redo()) }
        assertEquals(c, film.state.captionTrack)
    }

    @Test fun secondDeletionFailureRestoresBothEmptyTracksAndTheirSelection() {
        film.openFilm()
        val a = newTrack("A")
        val b = newTrack("B")
        film.state.captionTrack = a
        film.engine.refuse("captions.deleteTrack", "no") { it.getLong("track") == b }
        film.refused("no") { deleteCaptionTracks(listOf(a, b)) }
        assertEquals(listOf(a, b), film.engine.calls("captions.deleteTrack").map { it.getLong("track") })
        assertEquals(a, film.state.captionTrack)
    }

    @Test fun missingTrackFallsBackToFirstVisibleButExplicitHiddenTrackIsKept() {
        film.openFilm()
        val visible = newTrack("A")
        film.run { setCaptionTrackVisible(40, false) }
        for (track in listOf(null, 999L, 40L)) {
            var id: Long? = null
            film.oneStep { addCaption(3f + film.state.captions.size, "Ny", track, 1f) { id = it } }
            val added = film.caption(checkNotNull(id))
            assertEquals(if (track == 40L) 40L else visible, added.track)
            assertEquals(track == 40L, added.hidden)
        }
    }

    @Test fun oneFailedReadAfterDuplicateDoesNotLoseWordTiming() {
        openTimed()
        film.engine.snapshotFailures = 1
        film.run { duplicateCaption(400) }
        assertEquals(0, film.engine.snapshotFailures)
        assertEquals(first, times(400))
        assertEquals(1, film.engine.calls("captions.add").size)
        assertEquals(first.map { it + 1000L }, times(copyId()))
    }

    @Test fun oneFailedReadAfterTrimDoesNotLoseWordTiming() {
        openTimed()
        film.engine.snapshotFailures = 1
        film.run { trimCaption(400, true, 0.2f) }
        assertEquals(0, film.engine.snapshotFailures)
        assertEquals(0.2, snap(400).start, 1e-6)
        assertEquals(1, film.engine.calls("captions.trim").size)
        assertEquals(first, times(400))
    }

    @Test fun repeatedReadFailureDoesNotLoopOrKeepMarkersForTheWrongDuration() {
        openTimed()
        var reads = 0
        film.engine.beforeSnapshot = { reads++ }
        film.engine.snapshotFailures = 2
        film.run { trimCaption(400, true, 0.2f) }
        film.engine.beforeSnapshot = null
        assertEquals("two attempts and the normal refresh", 3, reads)
        assertEquals(1, film.engine.calls("captions.trim").size)
        assertEquals(0.2, snap(400).start, 1e-6)
        assertNull(times(400))
        assertEquals(listOf(2000L, 2500L), times(401))
        film.run { assertTrue(film.state.undo()) }
        assertEquals(first, times(400))
    }

    private fun cancelledRead(command: String, edit: ProjectController.() -> Unit, checkEdit: () -> Unit) {
        openTimed()
        val before = film.steps
        var reads = 0
        film.engine.beforeSnapshot = {
            if (film.engine.calls(command).isNotEmpty() && ++reads == 1) throw CancellationException("read cancelled")
        }
        film.run(edit)
        film.engine.beforeSnapshot = null
        assertEquals("cancelled read then refresh", 2, reads)
        assertEquals(1, film.engine.calls(command).size)
        assertEquals(before + 1, film.steps)
        checkEdit()
        film.run { assertTrue(film.state.undo()) }
        assertEquals(before, film.steps)
        assertEquals(first, times(400))
    }

    @Test fun cancelledReadAfterTrim() = cancelledRead("captions.trim", { trimCaption(400, true, 0.2f) }) {
        assertEquals(0.2f, film.caption(400).start, 1e-6f)
    }

    @Test fun cancelledReadAfterCopy() = cancelledRead("captions.add", { duplicateCaption(400) }) {
        assertEquals("Hello there friend", film.caption(copyId()).text)
    }

    @Test fun cancelledReadAfterMerge() = cancelledRead("captions.merge", { mergeCaptions(400, 401) }) {
        assertEquals("Hello there friend\nSecond line", film.state.captions.single().text)
    }

    @Test fun cancelledReadAfterSplit() = cancelledRead("captions.split", { splitCaption(400, 0.48f) }) {
        assertEquals(0.48f, film.caption(copyId()).start, 1e-6f)
    }

    @Test fun cancelledReadAfterCaretSplit() {
        var callbacks = 0
        cancelledRead("captions.split", { splitAtCaptionCaret(film.caption(400), 1) { callbacks++ } }) {
            assertEquals(1, callbacks)
            assertEquals("there friend", film.caption(copyId()).text)
        }
    }

    @Test fun failedRefreshAfterCancelledCopyRecoversOnTheNextReadWithoutAnotherEdit() {
        openTimed()
        var reads = 0
        film.engine.beforeSnapshot = {
            if (++reads == 1) throw CancellationException("cancelled")
        }
        film.engine.snapshotFailures = 1
        film.run { duplicateCaption(400) }
        film.engine.beforeSnapshot = null
        assertEquals(2, reads)
        assertEquals(2, film.state.captions.size)
        film.call { refresh() }
        assertEquals(3, film.state.captions.size)
        assertEquals(1, film.engine.calls("captions.add").size)
    }

    @Test fun repeatedReadFailureDoesNotRepeatTheCopy() {
        openTimed()
        film.engine.snapshotFailures = 2
        film.run { duplicateCaption(400) }
        assertEquals(1, film.engine.calls("captions.add").size)
        assertEquals(first, times(400))
        assertNull(times(copyId()))
    }
}
