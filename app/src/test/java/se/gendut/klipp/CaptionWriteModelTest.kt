package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Where a new caption can go, and Write's steps: opened, saved, left – with the way back, and never a line lost on the way. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionWriteModelTest {
    private val a = UiCaption(1, 1f, 2f, "Ett", track = 10)
    private val b = UiCaption(2, 5f, 6f, "Två", track = 10)

    /** Adds to the state what the engine would. */
    private class Backend(val st: EditorState, val fake: FakeProps) : PropsBackend by fake {
        var refuse = false
        /** Answers held back until [answer]. */
        var hold = false
        private val held = ArrayList<() -> Unit>()
        private var next = 100L
        fun answer() { held.toList().also { held.clear() }.forEach { it() } }
        override fun saveWrittenCaption(slot: CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) {
            if (refuse) { done(null, null); return }
            fun place(id: Long) = addCaption(slot.start, text, id, slot.length) { done(it, id) }
            if (track == null) newCaptionTrack(newTrackName, ::place) else place(track)
        }
        override fun addCaption(at: Float, text: String?, track: Long?, seconds: Float?, onAdded: (Long) -> Unit) {
            fake.log += "add $at $text $track"
            if (refuse) return
            val id = next++
            val make = {
                st.captions = (st.captions + UiCaption(id, at, at + seconds!!, text!!, track = track!!)).sortedBy { it.start }
                onAdded(id)
            }
            if (hold) held += make else make()
        }
    }

    private val notices = ArrayList<String>()
    private val sheets = ArrayList<AddAction>()

    private fun editor(vararg captions: UiCaption, tracks: List<CaptionTrackUi> = listOf(CaptionTrackUi(10, "Tal", 2, true))): Backend {
        val st = EditorState(emptyList()).apply { this.captions = captions.toList(); playhead = 0f; onNotice = { notices += it }; onAddAction = { sheets += it } }
        return Backend(st, FakeProps().apply { this.tracks = tracks }).also { st.props = it }
    }

    // ---------------------------------------------------------------- places

    @Test fun onlyASuccessfulSplitStillBeingEditedMovesThePicture() {
        val st = editor(a, b).st
        openCaptionWrite(st, a.id, keyboard = false)
        val at = snapFrame(1.5f)
        st.playhead = at
        finishCaptionSplit(st, a, at)
        assertEquals(at, st.playhead, 0f)
        st.captions = listOf(a.copy(end = at), b)
        st.playhead = b.start
        finishCaptionSplit(st, a, at)
        assertEquals(b.start, st.playhead, 0f)
        st.playhead = at
        st.selectedCaption = b.id
        finishCaptionSplit(st, a, at)
        assertEquals(at, st.playhead, 0f)
        st.selectedCaption = a.id
        finishCaptionSplit(st, a, at)
        assertEquals(snapFrame(at - FRAME), st.playhead, 1e-4f)
        assertEquals(a.start, captionPictureAt(at, a.start, a.start + FRAME), 1e-4f)
    }

    @Test fun aFreePlaceIsTheOneAtThePlayhead() {
        val p = captionPlaces(listOf(a, b), 10, 2.5f, 2f)
        assertTrue(p.here.ok)
        assertEquals(2.5f, p.here.start, 1e-4f)
        assertEquals(4.5f, p.here.end, 1e-4f)
        assertNull(p.before); assertNull(p.after)
    }

    @Test fun onACaptionTheFreePlacesAreRightBeforeAndAfter() {
        val p = captionPlaces(listOf(a, b), 10, 5.5f, 2f)
        assertEquals(CaptionSlotProblem.INSIDE_CAPTION, p.here.problem)
        assertEquals(3f, p.before!!.start, 1e-4f)
        assertEquals(5f, p.before!!.end, 1e-4f)
        assertEquals(6f, p.after!!.start, 1e-4f)
        // less room than a caption is long: all of it
        val q = captionPlaces(listOf(a, b), 10, 1.5f, 2f)
        assertEquals(0f, q.before!!.start, 1e-4f)
        assertEquals(1f, q.before!!.length, 1e-4f)
    }

    @Test fun lessThanTheShortestCaptionIsNoPlace() {
        val c = UiCaption(3, 2.2f, 5f, "Mellan", track = 10)
        val p = captionPlaces(listOf(a, c, b), 10, 3f, 2f)
        assertNull("0.2 s before it", p.before)
        assertNull("the next one follows on", p.after)
        // in the small gap: said as no room, and the places on the other side of what is in the way
        assertEquals(CaptionSlotProblem.NO_ROOM, captionPlaces(listOf(a, c, b), 10, 2.1f, 2f).here.problem)
        // exactly the shortest is enough
        assertTrue(captionPlaces(listOf(a, c.copy(start = 2.3f)), 10, 2f, 2f).here.ok)
    }

    @Test fun anotherTracksCaptionsAreNotInTheWayButHiddenOnesOnTheTrackAre() {
        assertTrue(captionPlaces(listOf(a.copy(track = 11)), 10, 1.5f, 2f).here.ok)
        assertFalse(captionPlaces(listOf(a.copy(hidden = true)), 10, 1.5f, 2f).here.ok)
    }

    @Test fun thereIsAlwaysANearestPlace() {
        val full = listOf(UiCaption(1, 0f, 2f, "a", track = 10), UiCaption(2, 2f, 4f, "b", track = 10), UiCaption(3, 4f, 6f, "c", track = 10))
        assertEquals(6f, captionPlaceNear(full, 10, 2.5f, 2f).start, 1e-4f)
    }

    // ---------------------------------------------------------------- opening

    @Test fun openingACaptionPutsThePlayheadInItAndAsksForTheKeyboardOnlyWhenTold() {
        val st = editor(a, b).st
        assertTrue(openCaptionWrite(st, 2, keyboard = false))
        assertEquals(2L, st.selectedCaption)
        assertTrue(st.captionWriteShown)
        assertEquals(5f, st.playhead, 0f)
        assertNull(st.captionWrite.keyboard)
        st.playhead = 1.5f
        assertTrue(openCaptionWrite(st, 1, keyboard = true))
        assertEquals("inside it already: it stays", 1.5f, st.playhead, 0f)
        assertEquals(1L, st.captionWrite.keyboard)
        assertNull("the text isn't selected as a placeholder is", st.freshCaption)
        assertFalse("a caption that is gone", openCaptionWrite(st, 77, keyboard = true))
        assertEquals(1L, st.selectedCaption)
    }

    @Test fun aLineNotSavedIsInTheWayAndIsShown() {
        val st = editor(a, b).st
        st.playhead = 3f
        st.captionDraft = "Inte sparad"
        assertFalse(openCaptionWrite(st, 2, keyboard = true))
        assertEquals("Inte sparad", st.captionDraft)
        assertTrue(st.captionWriteShown)
        assertEquals(3f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals(listOf(Str.t(R.string.caption_write_unsaved_first)), notices)
    }

    @Test fun theWayBackIsKeptWhenAnotherCaptionIsOpenedInWrite() {
        val st = editor(a, b).st
        openCaptionWrite(st, 1, keyboard = false, from = CaptionsPart.EXISTING)
        openCaptionWrite(st, 2, keyboard = true)
        assertEquals(CaptionsPart.EXISTING, st.captionWrite.back)
        closeCaptionWrite(st)
        assertFalse(st.editingCaption)
        assertEquals(listOf(AddAction.CAPTIONS), sheets)
        assertEquals(CaptionsPart.EXISTING, st.captionWrite.openSheet())
        assertNull("once", st.captionWrite.openSheet())
        // from the timeline: no sheet
        openCaptionWrite(st, 1, keyboard = false)
        closeCaptionWrite(st)
        assertEquals(1, sheets.size)
        assertEquals("still selected", 1L, st.selectedCaption)
    }

    @Test fun doneGoesToTheTimelineAndABlockedDoneKeepsTheWayBack() {
        val st = editor(a, b).st
        val w = st.captionWrite
        openCaptionWrite(st, 1, keyboard = false, from = CaptionsPart.EXISTING)
        fun blocked(what: String) {
            closeCaptionWrite(st, toTimeline = true)
            assertTrue("$what: still open", st.captionWriteShown && w.open)
            assertEquals("$what: the way back is kept", CaptionsPart.EXISTING, w.back)
        }
        w.unfinished = 1L
        blocked("a text not saved")
        w.unfinished = null
        w.saving = true
        blocked("a line on its way")
        w.saving = false
        startCaptionDraft(st, CaptionSlot(3f, 1f, null), 10L)
        st.captionDraft = "Ny rad"
        blocked("a new line")
        assertTrue("asked first", w.asking)
        assertEquals("Ny rad", st.captionDraft)
        cancelCaptionDraft(st)
        assertEquals(1L, st.selectedCaption)

        closeCaptionWrite(st, toTimeline = true)
        assertFalse(st.captionWriteShown || w.open)
        assertTrue("down to the timeline", w.lowered)
        assertNull(w.back)
        assertNull("no part waits for the sheet", w.returning)
        assertTrue("the sheet isn't opened: $sheets", sheets.isEmpty())
        assertEquals("still selected", 1L, st.selectedCaption)
    }

    @Test fun theSearchIsKeptForTheWayBackOnly() {
        val w = editor(a).st.captionWrite
        w.find.open = true; w.find.query = "hej"
        w.returning = CaptionsPart.EXISTING
        val scroll = w.scroll(CaptionsPart.EXISTING)
        w.openSheet()
        assertEquals("hej", w.find.query)
        assertTrue(scroll === w.scroll(CaptionsPart.EXISTING))
        w.openSheet()
        assertEquals("", w.find.query)
        assertFalse(scroll === w.scroll(CaptionsPart.EXISTING))
    }

    // ---------------------------------------------------------------- a new line

    @Test fun plusOnACaptionAsksWhereAndOtherwiseBegins() {
        val st = editor(a, b).st
        openCaptionWrite(st, 1, keyboard = false)
        captionPlus(st)
        assertTrue(st.captionWrite.choosing)
        assertNull(st.captionWrite.draft)
        st.playhead = 3f
        captionPlus(st)
        assertFalse(st.captionWrite.choosing)
        assertEquals(3f, st.captionWrite.draft!!.start, 1e-4f)
        // cancelled: back on the caption it was begun from, nothing in the project
        st.captionDraft = "Ångrat"
        cancelCaptionDraft(st)
        assertEquals("", st.captionDraft)
        assertEquals(1L, st.selectedCaption)
        assertEquals(2, st.captions.size)
    }

    @Test fun plusSavesAndGoesOnInTheNextGap() {
        val be = editor(a, b)
        val st = be.st
        st.playhead = 2f
        captionPlus(st)
        st.captionDraft = " Första "
        finishCaptionDraft(st, next = true)
        assertEquals("add 2.0 Första 10", be.fake.log.last())
        assertEquals("", st.captionDraft)
        assertEquals(4f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals("shortened to the next caption", 1f, st.captionWrite.draft!!.length, 1e-4f)
        st.captionDraft = "Andra"
        finishCaptionDraft(st, next = true)
        // the next caption starts right there: the new line goes after it, and nothing is moved or said
        assertEquals("add 4.0 Andra 10", be.fake.log.last())
        assertEquals(6f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals(6f, st.playhead, 1e-4f)
        assertEquals(b, st.captions.last())
        assertEquals(emptyList<String>(), notices)
        // × goes back to the one saved last
        cancelCaptionDraft(st)
        assertEquals("Andra", st.captions.first { it.id == st.selectedCaption }.text)
    }

    @Test fun anEmptyLineIsNeverSaved() {
        val be = editor(a)
        be.st.playhead = 3f
        captionPlus(be.st)
        be.st.captionDraft = "  \n"
        finishCaptionDraft(be.st, next = false)
        assertTrue(be.fake.log.isEmpty())
        assertTrue(be.st.captionWrite.draft != null)
    }

    @Test fun theFirstTrackIsMadeWhenTheTextIsSaved() {
        val be = editor(tracks = emptyList())
        captionPlus(be.st)
        assertTrue("nothing made by opening", be.fake.log.isEmpty())
        be.st.captionDraft = "Hej"
        finishCaptionDraft(be.st, next = false)
        assertEquals(listOf("newtrack Undertexter 1", "add 0.0 Hej 50"), be.fake.log)
        assertEquals(50L, be.st.captionTrack)
        assertEquals("Hej", be.st.captions.single().text)
        assertEquals(be.st.captions.single().id, be.st.selectedCaption)
    }

    @Test fun whenTheChosenTrackDisappearsRetryUsesTheRemainingTrack() {
        val be = editor(a)
        be.st.playhead = 3f
        captionPlus(be.st)
        be.st.captionDraft = "Kvar"
        be.fake.tracks = listOf(CaptionTrackUi(20, "Nytt", 0, true))
        be.refuse = true
        finishCaptionDraft(be.st, next = false)
        assertEquals("Kvar", be.st.captionDraft)
        assertEquals(20L, be.st.captionWrite.track)
        be.refuse = false
        finishCaptionDraft(be.st, next = false)
        assertEquals(20L, be.st.captions.single { it.text == "Kvar" }.track)
    }

    @Test fun aRefusalKeepsTheText() {
        val be = editor(a)
        be.refuse = true
        be.st.playhead = 3f
        captionPlus(be.st)
        be.st.captionDraft = "Kvar"
        finishCaptionDraft(be.st, next = false)
        assertEquals("Kvar", be.st.captionDraft)
        assertTrue(be.st.captionWrite.draft != null)
        assertFalse(be.st.captionWrite.saving)
        be.refuse = false
        finishCaptionDraft(be.st, next = false)
        assertEquals("", be.st.captionDraft)
        assertEquals(1, be.fake.log.size)
    }

    @Test fun savingAcrossProjectsDoesNotRestoreADuplicate() {
        val be = editor(a)
        val st = be.st
        val w = st.captionWrite
        w.showProject(st, "A")
        st.playhead = 3f
        captionPlus(st)
        st.captionDraft = "Sparas"
        be.hold = true
        finishCaptionDraft(st, false)
        captionWriteBack(st)
        cancelCaptionDraft(st)
        assertTrue(w.saving && w.open)
        finishCaptionDraft(st, false)
        w.showProject(st, "B")
        st.captionDraft = "Annat"
        be.answer()
        assertEquals("Annat", st.captionDraft)
        w.showProject(st, "A")
        assertEquals("", st.captionDraft)
        assertEquals(1, be.fake.log.size)
    }

    @Test fun aPlaceTakenMeanwhileIsMovedAndSaidNotOverwritten() {
        val be = editor()
        val st = be.st
        captionPlus(st)
        st.captionDraft = "Ny"
        st.captions = listOf(UiCaption(5, 0f, 1f, "Hann före", track = 10))
        finishCaptionDraft(st, next = false)
        assertTrue(be.fake.log.isEmpty())
        assertEquals(1f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals("Ny", st.captionDraft)
        assertEquals(listOf(Str.t(R.string.caption_write_place_taken)), notices)
    }

    @Test fun aLineSavedAfterWriteWasLeftDoesNotOpenItAgain() {
        val be = editor(a)
        val st = be.st
        be.hold = true
        st.playhead = 3f
        captionPlus(st)
        st.captionDraft = "Sen"
        finishCaptionDraft(st, next = false)
        st.captionWrite.open = false; st.editingCaption = false
        be.answer()
        assertEquals(2, st.captions.size)
        assertEquals("", st.captionDraft)
        assertFalse(st.editingCaption)
    }

    // ---------------------------------------------------------------- leaving

    @Test fun backNeverLosesALine() {
        val st = editor(a, b).st
        st.playhead = 3f
        captionPlus(st)
        st.captionDraft = "Skrivet"
        captionWriteBack(st)
        assertTrue("asked first", st.captionWrite.asking)
        assertTrue(st.captionWriteShown)
        assertEquals("Skrivet", st.captionDraft)
        // an empty one just goes: first the line, then Write
        st.captionWrite.asking = false
        st.captionDraft = ""
        captionWriteBack(st)
        assertNull(st.captionWrite.draft)
        assertTrue(st.captionWriteShown)
        captionWriteBack(st)
        assertFalse(st.captionWriteShown)
    }

    @Test fun aLineNotSavedStaysWithItsProject() {
        val st = editor(a).st
        val w = st.captionWrite
        assertFalse(w.showProject(st, "ett"))
        st.playhead = 3f
        captionPlus(st)
        st.captionDraft = "I projekt ett"
        assertFalse("the same project read anew", w.showProject(st, "ett"))
        assertTrue(w.showProject(st, "två"))
        assertEquals("", st.captionDraft)
        assertNull(w.draft)
        assertTrue(w.showProject(st, "ett"))
        assertEquals("I projekt ett", st.captionDraft)
    }
}
