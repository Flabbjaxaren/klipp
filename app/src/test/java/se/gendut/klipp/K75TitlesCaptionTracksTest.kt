package se.gendut.klipp

import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The captions sheet's overview and its Write part over the real controller: tracks, search and replace, new lines. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TitlesCaptionTracksTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private var edits = 0
    private val parts = ArrayList<CaptionsPart>()
    private val styles = ArrayList<Long>()

    private fun list() = ui.show { CaptionsExisting(f.state, f.controller, { parts += it }, { edits++ }) { styles += it } }

    private fun line(id: Long, start: Double, text: String, track: Long, seconds: Double = 1.0) =
        JSONObject().put("id", id).put("start", start).put("duration", seconds).put("text", text).put("track", track)

    /** The film with a second caption track, 41 "Engelska", with one line. */
    private fun openTwo(change: (JSONObject) -> Unit = {}) {
        f.write("tva", "Två") { c ->
            val q = c.getJSONObject("sequence")
            q.getJSONArray("captionTracks").put(JSONObject().put("id", 41L).put("name", "Engelska").put("enabled", true))
            q.getJSONArray("captions").put(line(402, 0.0, "Another line", 41))
            change(q)
        }
        f.run { openProject("tva") }
        f.messages.clear()
    }
    private fun texts() = (f.seq.captions + f.seq.hiddenCaptions).associate { it.id to it.text }
    private val tracks get() = f.controller.captionTracks

    // ---------------------------------------------------------------- tracks

    @Test fun aNewTrackIsChosenAndRemovedWhenEmpty() {
        f.openFilm()
        list()
        assertFalse(ui.has("capRemoveEmpty"))
        ui.tap("capTrackNew")
        val made = tracks.last()
        assertEquals(2, tracks.size)
        assertEquals(made.id, f.state.captionTrack)
        assertEquals(Str.t(R.string.captiontracks_new_name, 2), made.name)
        assertTrue(ui.has("capTrackEmpty"))
        ui.tap("capRemoveEmpty")
        assertEquals(listOf(40L), tracks.map { it.id })
        assertEquals("the track left is the one edited", 40L, captionEditTrack(f.state, tracks))
        f.run { undo() }
        assertEquals(listOf(40L, made.id), tracks.map { it.id })
    }

    @Test fun theEyeHidesOneTrackAndTheChipAll() {
        openTwo()
        list()
        ui.tap("capTrackEye:41")
        assertEquals(mapOf(40L to true, 41L to false), tracks.associate { it.id to it.enabled })
        assertEquals("the lines are still there, hidden", listOf(402L), f.seq.hiddenCaptions.map { it.id })
        assertEquals("the edited track stays", 40L, f.state.captionTrack)
        ui.tap("capAllVisible")
        assertTrue(tracks.none { it.enabled })
        assertFalse(f.controller.captionsVisible)
        ui.tap("capAllVisible")
        assertTrue(tracks.all { it.enabled })
    }

    @Test fun choosingATrackOpensItsLinesAndTheChosenOneFolds() {
        openTwo()
        list()
        assertTrue(ui.has("caption:row:400") && !ui.has("caption:row:402"))
        ui.tap("capTrack:41")
        assertEquals(41L, f.state.captionTrack)
        assertTrue(ui.has("caption:row:402") && !ui.has("caption:row:400"))
        ui.tap("capStyle")
        assertEquals(listOf(41L), styles)
        ui.tap("capTrack:41")
        assertFalse(ui.has("caption:row:402"))
        ui.tap("capTrack:41")
        assertTrue(ui.has("caption:row:402"))
    }

    @Test fun aTrackIsDeletedAfterTheQuestion() {
        openTwo()
        list()
        ui.tap("capTrackMore:40")
        ui.press("capTrackDelete")
        assertTrue(ui.has("capTrackDeleteBody"))
        ui.press("capTrackDeleteCancel")
        assertEquals(2, tracks.size)
        val steps = f.steps
        ui.tap("capTrackMore:40")
        ui.press("capTrackDelete")
        ui.press("capTrackDeleteConfirm")
        assertEquals(listOf(41L), tracks.map { it.id })
        assertEquals(mapOf(402L to "Another line"), texts())
        assertEquals(41L, f.state.captionTrack)
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        assertEquals(setOf(400L, 401L, 402L), texts().keys)
    }

    @Test fun aTrackThatChangedOrIsLockedIsNotDeleted() {
        openTwo { q -> q.getJSONArray("captionTracks").getJSONObject(1).put("locked", true) }
        val changed = Str.t(R.string.capfind_changed)
        f.refused(changed) { deleteCaptionTrack(40, "Captions", 1) }
        f.refused(changed) { deleteCaptionTrack(40, "Another name", 2) }
        f.refused(changed) { deleteCaptionTrack(77, "Captions", 0) }
        f.refused(changed) { deleteCaptionTracks(listOf(40)) }
        f.refused(Str.t(R.string.projectcontroller_track_locked)) { deleteCaptionTrack(41, "Engelska", 1) }
    }

    @Test fun renamingKeepsTheTracksOwnSettings() {
        f.openFilm()
        f.run { setCaptionStyle(40, mapOf("wordColor" to "#ffd400ff", "wordCount" to 2)) }
        list()
        ui.tap("capTrackMore:40")
        assertTrue(ui.has("capTrackRename"))
        f.run { renameCaptionTrack(40, "   ") }
        assertEquals("a blank name isn't saved", "Captions", tracks.single().name)
        f.run { renameCaptionTrack(40, "  Svenska ") }
        assertEquals("Svenska", tracks.single().name)
        assertEquals(2, f.styleOf().wordCount)
        assertNotNull(f.styleOf().wordColor)
    }

    @Test fun theTracksAreManagedFromThePicker() {
        openTwo()
        ui.show { CaptionTrackPicker(f.state, f.controller, f.controller.captionTracks, captionEditTrack(f.state, f.controller.captionTracks)) }
        ui.tap("capTrackPicker")
        ui.press("capTrack:41")
        assertEquals(41L, f.state.captionTrack)
        assertTrue(ui.has("capTrackRename"))
        f.run { renameCaptionTrack(41, "English") }
        ui.settle()
        assertEquals("English", tracks.last().name)
        ui.tap("capTrackPicker")
        ui.press("capTrackManage")
        assertTrue(ui.has("capTracksDialog"))
        ui.press("capTrackEye:40")
        assertFalse(tracks.first().enabled)
        ui.press("capTrackNew")
        assertEquals(3, tracks.size)
        assertEquals(tracks.last().id, f.state.captionTrack)
        ui.press("capTracksDone")
        assertFalse(ui.has("capTracksDialog"))
    }

    @Test fun simpleModeShowsTheVisibleTrackOnly() {
        openTwo { q -> q.getJSONArray("captionTracks").getJSONObject(0).put("enabled", false) }
        f.state.simple = true
        f.state.captionTrack = 40
        list()
        assertTrue(ui.has("capOtherTracks"))
        assertFalse("no choice of track", ui.has("capTrackNew") || ui.has("capTrack:40"))
        assertTrue("the shown one's lines", ui.has("caption:row:402"))
        assertFalse(ui.has("caption:row:400"))
        ui.tap("capFind")
        ui.type("capFind:query", "line")
        ui.settle()
        assertFalse("no search over all tracks", ui.has("capFind:allTracks"))
    }

    @Test fun aLineOpensInWriteFromItsStart() {
        f.openFilm()
        f.state.playhead = 2.6f
        list()
        ui.tap("caption:row:401")
        assertEquals(401L, f.state.selectedCaption)
        assertTrue(f.state.captionWriteShown)
        assertEquals(2f, f.state.playhead, 1e-4f)
        assertEquals(CaptionsPart.EXISTING, f.state.captionWrite.back)
        assertEquals(1, edits)
    }

    @Test fun aLongTrackComesInPages() {
        val extra = 5
        f.write("lang", "Lång") { c ->
            val all = c.getJSONObject("sequence").getJSONArray("captions")
            for (i in 0 until CAPTION_PAGE + extra - 2) all.put(line(2000L + i, 10.0 + i, "Rad $i", 40))
            c.put("nextId", 9000L)
        }
        f.run { openProject("lang") }
        val last = 2000L + CAPTION_PAGE + extra - 3
        list()
        assertFalse(ui.has("caption:row:$last"))
        ui.tap("capShowMore")
        assertTrue(ui.has("caption:row:$last"))
        assertFalse("all of them show", ui.has("capShowMore"))
        assertEquals(40L, f.state.captionWrite.listTrack)
    }

    // ---------------------------------------------------------------- search and replace

    @Test fun replacingOneAndThenAllOverTheTracks() {
        openTwo()
        list()
        ui.tap("capFind")
        ui.type("capFind:query", "line"); ui.settle()
        ui.type("capFind:with", "rad"); ui.settle()
        assertTrue(ui.has("caption:row:401") && !ui.has("caption:row:402"))
        ui.tap("capFind:allTracks")
        assertTrue(ui.has("caption:row:402"))
        val steps = f.steps
        ui.tap("capFind:all")
        assertEquals(mapOf(400L to "Hello there friend", 401L to "Second rad", 402L to "Another rad"), texts())
        assertEquals("one step for all of them", steps + 1, f.steps)
        f.run { undo() }
        ui.settle()
        assertEquals("Second line", texts()[401])
        ui.tap("capFind:next")
        val at = checkNotNull(f.state.selectedCaption)
        assertEquals("the playhead is on the line", f.caption(at).start, f.state.playhead, 1e-4f)
        ui.tap("capFind:one")
        assertEquals("only the one it stood on", 1, texts().values.count { it.endsWith("rad") })
        assertTrue(texts().getValue(at).endsWith("rad"))
    }

    @Test fun caseWholeWordsAndNothingFound() {
        f.openFilm()
        list()
        ui.tap("capFind")
        assertFalse("nothing asked for yet", ui.has("capFind:count"))
        ui.type("capFind:query", "SECOND"); ui.settle()
        assertTrue(ui.has("capFind:line"))
        ui.tap("capFind:case")
        assertFalse(ui.has("capFind:line"))
        rule.onNodeWithTag("capFind:next").assertIsNotEnabled()
        ui.tap("capFind:case")
        ui.type("capFind:query", "Sec"); ui.settle()
        assertTrue(ui.has("capFind:line"))
        ui.tap("capFind:words")
        assertFalse("part of a word", ui.has("capFind:line"))
        ui.tap("capFind:close")
        assertFalse(f.state.captionWrite.find.open)
        assertTrue("the whole list again", ui.has("caption:row:400"))
    }

    @Test fun aLineThatWouldBeEmptyIsLeftAlone() {
        f.openFilm()
        list()
        ui.tap("capFind")
        ui.type("capFind:query", "Second line"); ui.settle()
        assertTrue(ui.has("capFind:blank"))
        rule.onNodeWithTag("capFind:all").assertIsNotEnabled()
        rule.onNodeWithTag("capFind:one").assertIsNotEnabled()
        assertEquals("Second line", texts()[401])
    }

    @Test fun aRefusedReplaceLeavesTheTextsAndCanBeTriedAgain() {
        openTwo()
        f.state.captionWrite.find.allTracks = true
        list()
        ui.tap("capFind")
        ui.type("capFind:query", "line"); ui.settle()
        ui.type("capFind:with", "rad"); ui.settle()
        val before = texts()
        f.engine.refuse("captions.setText", "no") { it.getLong("caption") == 402L }
        ui.tap("capFind:all")
        assertEquals("all or nothing", before, texts())
        assertFalse(f.state.captionWrite.find.busy)
        assertEquals(1, f.messages.size)
        f.engine.accept()
        ui.tap("capFind:all")
        assertEquals(2, texts().values.count { it.endsWith("rad") })
    }

    // ---------------------------------------------------------------- the Write part of the sheet

    @Test fun writtenLinesFollowOnAndFindTheFreePlaces() {
        f.openFilm()
        f.state.playhead = 1f
        ui.show { CaptionsWrite(f.state, f.controller); CaptionWriteButton(f.state, f.controller) }
        rule.onNodeWithTag("captionWriteAdd").assertIsNotEnabled()
        ui.type("captionWriteText", "Mellan"); ui.settle()
        ui.tap("captionWriteAdd")
        val a = f.state.captions.single { it.text == "Mellan" }
        assertEquals("shortened to where the next begins", 1f to 2f, a.start to a.end)
        assertEquals("the next line follows on", 2f, f.state.playhead, 1e-4f)
        assertEquals("", f.state.captionDraft)
        ui.type("captionWriteText", "Efter"); ui.settle()
        rule.onNodeWithTag("captionWriteAdd").assertIsNotEnabled()
        rule.onNodeWithTag("captionPlaceBefore").assertIsNotEnabled()
        ui.tap("captionPlaceAfter")
        assertEquals(3f, f.state.captions.single { it.text == "Efter" }.start, 1e-4f)
    }

    @Test fun theFirstLineMakesATrackAndARefusalKeepsTheText() {
        f.write("tom", "Tom") { c -> c.getJSONObject("sequence").let { it.remove("captionTracks"); it.remove("captions") } }
        f.run { openProject("tom") }
        f.messages.clear()
        f.engine.refuse("captions.add", "no")
        ui.show { CaptionsWrite(f.state, f.controller); CaptionWriteButton(f.state, f.controller) }
        ui.type("captionWriteText", "Första"); ui.settle()
        ui.tap("captionWriteAdd")
        assertEquals("Första", f.state.captionDraft)
        assertTrue("the track made for it is gone too", tracks.isEmpty())
        assertFalse(f.state.captionWrite.saving)
        assertEquals(1, f.messages.size)
        f.engine.accept()
        ui.tap("captionWriteAdd")
        assertEquals(1, tracks.single().count)
        assertEquals("Första", f.state.captions.single().text)
        f.run { undo() }
        assertTrue("the line and its track are one step", tracks.isEmpty())
    }

    @Test fun theSheetsPartsAndWhereItStarts() {
        f.openFilm()
        assertEquals(CaptionsPart.EXISTING, firstCaptionsPart(f.state))
        ui.show { CaptionsTab(f.state, f.controller) { edits++ } }
        assertTrue(ui.has("caption:row:400"))
        ui.tap("capsPart:write")
        assertTrue(ui.has("captionWriteText") && ui.has("captionWriteAdd"))
        ui.tap("capsPart:style")
        assertTrue(ui.has("capTab:styles") && !ui.has("captionWriteAdd"))
        ui.tap("capsPart:existing")
        ui.tap("capStyle")
        assertTrue("the style's row goes to the style", ui.has("capTab:styles"))
        f.run { deleteCaptions(listOf(400L, 401L)) }
        assertEquals(CaptionsPart.SPEECH, firstCaptionsPart(f.state))
    }

    @Test fun theTrackThatIsEdited() {
        val a = CaptionTrackUi(1, "a", 0, true); val b = CaptionTrackUi(2, "b", 3, false); val c = CaptionTrackUi(3, "c", 1, true)
        assertNull(captionShownTrack(emptyList(), 1))
        assertEquals("the chosen one, hidden too", 2L, captionShownTrack(listOf(a, b, c), 2))
        assertEquals("else a shown one with lines", 3L, captionShownTrack(listOf(a, b, c), 9))
        assertEquals("else a shown one", 1L, captionShownTrack(listOf(b, a), null))
        assertEquals("else the first", 2L, captionShownTrack(listOf(b), null))
        assertEquals("Text 3", newCaptionTrackName(listOf(a, b.copy(name = "Text 4"))) { "Text $it" })
        assertEquals("a name that is taken is passed over", "Text 4", newCaptionTrackName(listOf(a, b.copy(name = "Text 3"))) { "Text $it" })
    }

    private val sheetToast = Toaster()
    private fun listWithToast() = ui.show {
        androidx.compose.runtime.CompositionLocalProvider(LocalToaster provides sheetToast) {
            CaptionsExisting(f.state, f.controller, { parts += it }, { edits++ }) { styles += it }
        }
    }

    private fun refuseSecond() {
        f.engine.refuse("captions.setTrack", "no") { it.getLong("track") == 41L }
    }

    private fun emptyLocked() = openTwo { q ->
        q.getJSONArray("captionTracks").put(JSONObject().put("id", 42L).put("name", "Tom").put("enabled", true).put("locked", true))
    }
    private val removedOne get() = Str.p(R.plurals.captiontracks_removed, 1, 1)

    @Test fun removingEmptyConfirmsOnceViaOnMessageNeverOptimistically() {
        f.openFilm(); listWithToast()
        ui.tap("capTrackNew"); f.messages.clear()
        ui.tap("capRemoveEmpty")
        assertEquals(listOf(removedOne), f.messages.toList())
        assertTrue("the sheet itself says nothing", sheetToast.message == null)
        assertEquals(listOf(40L), tracks.map { it.id })
    }

    @Test fun aLockedEmptyTrackIsRefusedWithoutAnySuccessMessage() {
        emptyLocked(); listWithToast()
        val had = f.controller.snapshot.undoIds
        ui.tap("capRemoveEmpty")
        assertEquals(listOf(Str.t(R.string.projectcontroller_track_locked)), f.messages.toList())
        assertTrue(sheetToast.message == null)
        assertTrue(tracks.any { it.id == 42L })
        assertEquals(had, f.controller.snapshot.undoIds)
    }

    @Test fun aTrackThatIsNotEmptyIsNeverDeletedOrConfirmed() {
        openTwo(); listWithToast()
        f.run { deleteCaptionTracks(listOf(41L)) }
        assertEquals(listOf(Str.t(R.string.capfind_changed)), f.messages.toList())
        assertTrue(sheetToast.message == null && tracks.any { it.id == 41L })
    }

    @Test fun hidingAllTracksIsOneUndoStepAndRedoable() {
        openTwo()
        f.oneStep { setCaptionsVisible(false) }
        assertTrue(tracks.none { it.enabled })
        f.oneStep { setCaptionsVisible(true) }
        assertTrue(tracks.all { it.enabled })
        assertTrue(f.messages.isEmpty())
    }

    @Test fun settingTheValueAlreadyThereWritesNothing() {
        openTwo()
        val had = f.steps
        f.run { setCaptionsVisible(true) }
        assertEquals(had, f.steps)
        assertTrue(f.engine.calls("captions.setTrack").isEmpty())
        assertTrue(tracks.all { it.enabled } && f.messages.isEmpty())
    }

    @Test fun aMixedStateOnlyWritesTheOddTrackAndUndoRestoresTheMix() {
        openTwo { q -> q.getJSONArray("captionTracks").getJSONObject(1).put("enabled", false) }
        val mixed = tracks.associate { it.id to it.enabled }
        f.oneStep { setCaptionsVisible(true) }
        assertTrue(tracks.all { it.enabled })
        assertEquals(listOf(41L), f.engine.calls("captions.setTrack").map { it.getLong("track") })
        f.run { undo() }
        assertEquals(mixed, tracks.associate { it.id to it.enabled })
    }

    @Test fun aRefusedGroupWriteRollsBackAndSaysNothingGood() {
        openTwo(); refuseSecond()
        f.refused("no") { setCaptionsVisible(false) }
        assertTrue(tracks.all { it.enabled })
    }

    @Test fun theChipNeverToastsAndKeepsTheEditedTrackWhenRefused() {
        openTwo(); f.state.captionTrack = 41L; refuseSecond(); listWithToast()
        ui.tap("capAllVisible")
        assertTrue(sheetToast.message == null)
        assertEquals("the edited track is untouched by a refusal", 41L, f.state.captionTrack)
        assertTrue(tracks.all { it.enabled })
    }

    @Test fun theSingleEyeStaysItsOwnStepAndLeavesTheOtherTrack() {
        openTwo(); listWithToast()
        val had = f.steps
        ui.tap("capTrackEye:41")
        assertEquals(had + 1, f.steps)
        assertEquals(mapOf(40L to true, 41L to false), tracks.associate { it.id to it.enabled })
        assertTrue(sheetToast.message == null)
    }

    @Test fun allTracksWaitForRecoveryAfterReadFailure() {
        openTwo()
        f.engine.snapshotError = "lost"
        try {
            f.call { refresh() }
            f.run { setCaptionsVisible(false) }
        } finally { f.engine.snapshotError = null }
        f.call { refresh() }
        assertTrue(tracks.all { it.enabled })
        assertTrue(f.engine.calls("captions.setTrack").isEmpty())
        f.oneStep { setCaptionsVisible(false) }
        assertTrue(tracks.none { it.enabled })
    }

    @Test fun unconfirmedRemovalDoesNotAnnounceSuccess() {
        f.openFilm()
        var made = -1L
        f.run { newCaptionTrack("Tom") { made = it } }
        f.engine.refuse("captions.deleteTrack", "") { f.engine.snapshotError = "lost"; false }
        try { f.run { deleteCaptionTracks(listOf(made)) } }
        finally { f.engine.snapshotError = null; f.engine.accept() }
        assertTrue(f.messages.isNotEmpty())
        assertFalse(removedOne in f.messages)
        f.call { refresh() }
        assertTrue(tracks.none { it.id == made })
    }
}
