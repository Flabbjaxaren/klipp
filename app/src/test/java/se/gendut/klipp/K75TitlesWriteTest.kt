package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Write over the real controller: a caption's text and times, its menu, new lines, and lines not saved. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TitlesWriteTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val notices = ArrayList<String>()
    private val w get() = f.state.captionWrite

    private fun write(begin: () -> Unit) {
        f.openFilm()
        f.state.onNotice = { notices += it }
        AppPrefs.setTipSeen(f.context, WRITE_TIP)
        rule.setContent {
            KlippTheme {
                CaptionWriteKeeper(f.state, f.controller.currentId)
                Box(Modifier.fillMaxSize().background(K.Bg)) { if (f.state.captionWriteShown) CaptionInspector(f.state) }
            }
        }
        ui.settle()
        ui.change(begin)
    }
    private fun open(id: Long) = write { assertTrue(openCaptionWrite(f.state, id, keyboard = false)) }
    private fun at(t: Float) = ui.change { f.state.playhead = t }
    private fun menu(tag: String) { ui.press("captionWriteMore"); ui.press(tag) }
    private fun words(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }
    private val lines get() = f.state.captions.sortedBy { it.start }

    // ---------------------------------------------------------------- a caption

    @Test fun theTextIsSavedAsOneStepHoweverManyPauses() {
        open(400)
        val steps = f.steps
        ui.type("captionText", "Hej där"); ui.pause()
        assertEquals("Hej där", f.caption(400).text)
        ui.type("captionText", "Hej där vännen"); ui.pause()
        assertEquals("Hej där vännen", f.caption(400).text)
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        assertEquals("Hello there friend", f.caption(400).text)
    }

    @Test fun anEmptyTextIsNotSaved() {
        open(400)
        val steps = f.steps
        ui.type("captionText", "  "); ui.pause()
        assertTrue(ui.has("captionBlank"))
        assertEquals("Hello there friend", f.caption(400).text)
        assertEquals(steps, f.steps)
    }

    @Test fun cancelPutsTheTextBack() {
        open(400)
        ui.type("captionText", "Något annat")
        ui.press("captionCancel")
        ui.pause()
        assertEquals("Hello there friend", f.caption(400).text)
    }

    @Test fun aSplitSharesTheWordsAndIsOneStep() {
        open(400)
        at(0.52f)
        val steps = f.steps
        ui.press("captionWriteSplit")
        val (a, b) = lines.take(2)
        assertEquals(400L, a.id)
        assertEquals(0.52f, a.end, 1e-3f)
        assertEquals(0.52f, b.start, 1e-3f)
        assertEquals(1f, b.end, 1e-3f)
        assertTrue(a.text.isNotBlank() && b.text.isNotBlank())
        assertEquals(words("Hello there friend"), words(a.text) + words(b.text))
        assertEquals(steps + 1, f.steps)
        f.run { undo() }
        assertEquals("Hello there friend", f.caption(400).text)
        assertEquals(2, lines.size)
    }

    @Test fun aRefusedSplitLeavesTheCaptionWhole() {
        open(400)
        at(0.52f)
        val before = f.seq
        f.engine.refuse("captions.setText", "no")
        ui.press("captionWriteSplit")
        assertEquals(before, f.seq)
        assertEquals(1, f.messages.size)
    }

    @Test fun theEdgesGoToThePlayheadButNotPastEachOther() {
        open(401)
        rule.onNodeWithTag("captionSetStart").assertIsNotEnabled()
        at(2.4f)
        ui.press("captionSetStart")
        assertEquals(2.4f, f.caption(401).start, 1e-3f)
        at(3.6f)
        rule.onNodeWithTag("captionSetStart").assertIsNotEnabled()
        rule.onNodeWithTag("captionWriteSplit").assertIsNotEnabled()
        ui.press("captionSetEnd")
        assertEquals(3.6f, f.caption(401).end, 1e-3f)
        at(0.5f)
        rule.onNodeWithTag("captionSetStart").assertIsNotEnabled()
        assertEquals("the other caption was never touched", 1f, f.caption(400).end, 1e-4f)
    }

    // ---------------------------------------------------------------- its menu

    @Test fun mergingWithTheNextAndWithThePrevious() {
        open(400)
        menu("captionMerge")
        assertEquals("Hello there friend\nSecond line", lines.single().text)
        assertEquals(3f, lines.single().end, 1e-4f)
        f.run { undo() }
        ui.settle()
        ui.change { openCaptionWrite(f.state, 401, keyboard = false) }
        menu("captionMergePrevious")
        assertEquals("the joined one is the first's", 400L, lines.single().id)
        assertEquals(400L, f.state.selectedCaption)
        assertTrue(f.state.captionWriteShown)
    }

    @Test fun aRefusedMergeGoesBackToTheCaptionThatWasShown() {
        open(401)
        f.engine.refuse("captions.merge", "captions must be next to each other")
        menu("captionMergePrevious")
        assertEquals(401L, f.state.selectedCaption)
        assertEquals(listOf(Str.t(R.string.capfind_changed)), f.messages.toList())
        assertEquals(2, lines.size)
    }

    @Test fun swappingMovesTheTextsAndNotTheTimes() {
        open(400)
        menu("captionSwap")
        assertEquals(listOf("Second line", "Hello there friend"), lines.map { it.text })
        assertEquals(listOf(0f, 2f), lines.map { it.start })
        assertEquals("Write follows the text", 401L, f.state.selectedCaption)
    }

    @Test fun aCopyGoesRightAfterAndOnlyWhereThereIsRoom() {
        open(400)
        menu("captionDuplicate")
        assertEquals(listOf("Hello there friend", "Hello there friend", "Second line"), lines.map { it.text })
        assertEquals(1f, lines[1].start, 1e-3f)
        ui.press("captionWriteMore")
        rule.onNodeWithTag("captionDuplicate").assertIsNotEnabled()
    }

    @Test fun deletingLeavesWriteOnTheGap() {
        open(401)
        menu("captionWriteDelete")
        assertEquals(listOf(400L), lines.map { it.id })
        assertTrue(f.state.captionWriteShown && w.empty)
        assertTrue(ui.has("captionAddHere"))
        assertNull("nothing is on its way any more", w.removing)
    }

    // ---------------------------------------------------------------- new lines

    @Test fun aNewLineInTheGapIsSavedAndShown() {
        write { f.state.playhead = 1f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        assertTrue(ui.has("captionDraftHint"))
        rule.onNodeWithTag("captionDone").assertIsNotEnabled()
        ui.type("captionDraftText", "Mitt emellan"); ui.settle()
        assertEquals("nothing in the project before Done", 2, lines.size)
        ui.press("captionDone")
        val c = lines[1]
        assertEquals("Mitt emellan", c.text)
        assertEquals(1f to 2f, c.start to c.end)
        assertEquals(c.id, f.state.selectedCaption)
        assertEquals("", f.state.captionDraft)
    }

    @Test fun plusGoesOnAndCancelComesBack() {
        write { f.state.playhead = 3f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Tredje"); ui.settle()
        ui.press("captionNewAfter")
        val third = lines.last()
        assertEquals("Tredje", third.text)
        assertEquals(third.end, checkNotNull(w.draft).start, 1e-3f)
        ui.press("captionCancel")
        assertNull(w.draft)
        assertEquals("back on the line it followed", third.id, f.state.selectedCaption)
        assertEquals(3, lines.size)
    }

    @Test fun plusInACaptionAsksBeforeOrAfter() {
        open(400)
        at(0.5f)
        ui.press("captionWritePlus")
        assertTrue(w.choosing)
        rule.onNodeWithTag("captionPlaceBefore").assertIsNotEnabled()
        ui.press("captionPlaceAfter")
        assertEquals(1f, checkNotNull(w.draft).start, 1e-3f)
        assertEquals(1f, f.state.playhead, 1e-3f)
        assertFalse(w.choosing)
    }

    @Test fun aRefusedLineKeepsItsText() {
        write { f.state.playhead = 3f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Envis"); ui.settle()
        f.engine.refuse("captions.add", "a caption already covers that time")
        ui.press("captionDone")
        assertEquals("Envis", f.state.captionDraft)
        assertFalse(w.saving)
        assertEquals(2, lines.size)
        assertEquals(listOf(Str.t(R.string.projectcontroller_caption_exists)), f.messages.toList())
        f.engine.accept()
        ui.press("captionDone")
        assertEquals("Envis", lines.last().text)
    }

    @Test fun aPlaceTakenMeanwhileMovesTheLine() {
        write { f.state.playhead = 3f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Sen"); ui.settle()
        f.run { addCaption(3f, "Hann före", 40L, 2f) {} }
        ui.settle()
        ui.press("captionDone")
        assertEquals(listOf(Str.t(R.string.caption_write_place_taken)), notices)
        assertEquals(5f, checkNotNull(w.draft).start, 1e-3f)
        ui.press("captionDone")
        assertEquals(listOf("Hann före", "Sen"), lines.takeLast(2).map { it.text })
    }

    @Test fun thePlayheadIntoACaptionShowsIt() {
        write { f.state.playhead = 1.5f; showGapInWrite(f.state) }
        assertTrue(ui.has("captionAddHere"))
        at(2.2f)
        assertEquals(401L, f.state.selectedCaption)
        assertTrue(ui.has("captionText"))
    }

    // ---------------------------------------------------------------- leaving

    @Test fun leavingWithALineNotSavedIsAskedAbout() {
        write { f.state.playhead = 1f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Osparad"); ui.settle()
        ui.change { captionWriteBack(f.state) }
        ui.press("captionUnsavedStay")
        assertTrue(f.state.captionWriteShown)
        assertEquals("Osparad", f.state.captionDraft)
        ui.change { closeCaptionWrite(f.state) }
        ui.press("captionUnsavedSave")
        assertEquals("Osparad", lines[1].text)
        assertFalse(f.state.captionWriteShown)
    }

    @Test fun throwingTheLineAwayClosesWrite() {
        write { f.state.playhead = 1f; showGapInWrite(f.state) }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Bort"); ui.settle()
        ui.change { closeCaptionWrite(f.state) }
        ui.press("captionUnsavedDiscard")
        assertFalse(f.state.captionWriteShown)
        assertEquals("", f.state.captionDraft)
        assertEquals(2, lines.size)
    }

    @Test fun backInAnEmptyLineGoesBackToTheCaption() {
        open(401)
        at(3f)
        ui.press("captionWritePlus")
        assertTrue(w.draft != null)
        ui.change { captionWriteBack(f.state) }
        assertEquals(401L, f.state.selectedCaption)
        ui.press("sheet:done")
        assertFalse(f.state.captionWriteShown || w.open)
    }

    @Test fun aLineWaitsInTheProjectItWasWrittenIn() {
        write { f.state.playhead = 1f; showGapInWrite(f.state) }
        f.write("andra", "Andra")
        ui.press("captionAddHere")
        ui.type("captionDraftText", "Filmens rad"); ui.settle()
        f.run { openProject("andra") }
        ui.settle()
        assertEquals("andra", f.controller.currentId)
        assertEquals("", f.state.captionDraft)
        assertFalse(f.state.captionWriteShown)
        f.run { openProject("film") }
        ui.settle()
        assertEquals("Filmens rad", f.state.captionDraft)
        assertEquals("it was never saved", 2, lines.size)
        // another caption can't be opened over it: the line shows first, and why is said
        ui.change { assertFalse(openCaptionWrite(f.state, 400, keyboard = false)) }
        assertTrue(w.draft != null)
        assertEquals(listOf(Str.t(R.string.caption_write_unsaved_first)), notices)
    }

    @Test fun anUndoneCaptionLeavesWriteOnTheGap() {
        open(400)
        var id = 0L
        f.run { addCaption(3f, "Tillfällig", 40L, 1f) { id = it } }
        ui.change { openCaptionWrite(f.state, id, keyboard = false) }
        assertEquals(id, f.state.selectedCaption)
        f.run { undo() }
        ui.settle()
        assertEquals(2, lines.size)
        assertTrue(f.state.captionWriteShown && w.empty)
    }

    @Test fun anotherTrackTakesTheLineAlong() {
        write { f.state.playhead = 3f; showGapInWrite(f.state) }
        var other = 0L
        f.run { newCaptionTrack("Engelska") { other = it } }
        ui.press("captionAddHere")
        ui.type("captionDraftText", "In English"); ui.settle()
        ui.change { selectCaptionTrack(f.state, other) }
        assertEquals(other, w.track)
        assertEquals("the track isn't deleted under it", false, captionTrackDeletable(f.state))
        ui.press("captionDone")
        assertEquals(other, f.state.captions.single { it.text == "In English" }.track)
        assertEquals(other, f.state.captionTrack)
    }
}
