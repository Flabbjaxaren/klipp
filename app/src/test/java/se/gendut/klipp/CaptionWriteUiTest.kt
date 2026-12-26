package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import com.github.takahirom.roborazzi.captureRoboImage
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

/** Write as it is used: from the timeline, from a line that was searched for, in a gap, with a new line – and out of it again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionWriteUiTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val a = UiCaption(1, 0.5f, 2f, "Hej och välkommen", track = 10)
    private val b = UiCaption(2, 5f, 7f, "I dag ska vi", track = 10)

    /** Does to the captions what the engine does. */
    private class Backend(val st: EditorState, val fake: FakeProps) : PropsBackend by fake {
        private var next = 100L
        override fun saveWrittenCaption(slot: CaptionSlot, text: String, track: Long?, newTrackName: String, done: (Long?, Long?) -> Unit) {
            addCaption(slot.start, text, track, slot.length) { done(it, track) }
        }
        override fun addCaption(at: Float, text: String?, track: Long?, seconds: Float?, onAdded: (Long) -> Unit) {
            val id = next++
            st.captions = (st.captions + UiCaption(id, at, at + seconds!!, text!!, track = track!!)).sortedBy { it.start }
            onAdded(id)
        }
        var refuse = false
        override fun setCaptionText(id: Long, text: String, session: Any?) {
            if (refuse) return
            fake.setCaptionText(id, text, session)
            st.captions = st.captions.map { if (it.id == id) it.copy(text = text) else it }
        }
        override fun splitCaption(id: Long, at: Float) { fake.log += "split $id" }
    }

    private fun state(vararg captions: UiCaption) = EditorState().apply {
        this.captions = captions.toList(); playhead = 0f
        props = Backend(this, FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", captions.size, true)) })
    }
    private fun fake(st: EditorState) = (st.props as Backend).fake

    private fun app(st: EditorState): EditorState {
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        return st
    }
    private fun panel(st: EditorState): EditorState {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { if (st.captionWriteShown) CaptionInspector(st) } } }
        rule.waitForIdle()
        return st
    }
    private fun ui(block: () -> Unit) { rule.runOnUiThread(block); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }
    private fun gone(tag: String) = rule.onNodeWithTag(tag).assertDoesNotExist()

    /** The line searched for opens in Write; Done – and the system back – come back to the search as it was. */
    @Test fun aLineFoundInTheProjectComesBackToItsSearch() {
        val st = app(state(a, b))
        ui { st.onAddAction!!(AddAction.CAPTIONS) }
        rule.onNodeWithTag("capFind").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("capFind:query").performTextReplacement("dag")
        rule.waitForIdle()
        gone("caption:row:1")
        for (leave in listOf({ tap("sheet:done") }, { back() })) {
            rule.onNodeWithTag("caption:row:2").performScrollTo().performClick()
            rule.waitForIdle()
            gone("captionsSheet")
            rule.onNodeWithTag("captionText").assertTextEquals("I dag ska vi")
            leave()
            gone("captionText")
            rule.onNodeWithTag("captionsSheet").assertIsDisplayed()
            rule.onNodeWithTag("caption:row:2").assertExists()
            gone("caption:row:1")
        }
        // closed and opened anew: nothing searched
        tap("sheet:done")
        ui { st.onAddAction!!(AddAction.CAPTIONS) }
        rule.onNodeWithTag("caption:row:1").assertExists()
    }

    @Test fun theWriteTabIsWriteOverTheTimeline() {
        val st = app(state(a, b))
        ui { st.playhead = 3f; st.onAddAction!!(AddAction.CAPTIONS) }
        tap("capsPart:write")
        gone("captionsSheet")
        rule.onNodeWithTag("captionAddHere").assertIsDisplayed()
        rule.onNodeWithTag("captionSetStart").assertIsNotEnabled()
        rule.onNodeWithTag("captionWriteSplit").assertIsNotEnabled()
        // (in a gap the menu has the help only)
        rule.onNodeWithTag("captionWriteMore").assertIsEnabled()
        rule.onRoot().captureRoboImage("build/shots/skriv_mellanrum.png")
        // the playhead into a caption: that one shows
        ui { st.playhead = 5.5f }
        rule.onNodeWithTag("captionText").assertTextEquals("I dag ska vi")
        rule.onRoot().captureRoboImage("build/shots/skriv_undertext.png")
        tap("sheet:done")
        rule.onNodeWithTag("captionsSheet").assertIsDisplayed()
    }

    @Test fun aNewLineIsWrittenSavedAndShown() {
        val st = app(state(a, b))
        ui { st.playhead = 3f; showGapInWrite(st) }
        tap("captionAddHere")
        rule.onNodeWithTag("captionDraftText").assertIsFocused()
        rule.onNodeWithTag("captionDone").assertIsNotEnabled()
        gone("captionNext") // the next caption starts at the end of this slot
        rule.onNodeWithTag("captionDraftText").performTextInput("Hamnen")
        rule.waitForIdle()
        assertEquals("nothing in the project yet", 2, st.captions.size)
        rule.onRoot().captureRoboImage("build/shots/skriv_ny.png")
        tap("captionDone")
        assertEquals(3, st.captions.size)
        assertTrue("Write stays", st.captionWriteShown)
        rule.onNodeWithTag("captionText").assertTextEquals("Hamnen")
        rule.onNodeWithTag("sheet:done").assertIsDisplayed()
    }

    @Test fun nextKeepsTheFieldAndTheKeyboard() {
        val st = panel(state(a).apply { playhead = 3f; captionPlus(this) })
        rule.onNodeWithTag("captionDraftText").performTextInput("Ett")
        tap("captionNext")
        rule.onNodeWithTag("captionDraftText").assertIsFocused()
        rule.onNodeWithTag("captionDraftText").performTextInput("Två")
        tap("captionNext")
        assertEquals(listOf("Hej och välkommen", "Ett", "Två"), st.captions.map { it.text })
        assertEquals("", st.captionDraft)
        tap("captionCancel")
        assertEquals("back on the one saved last", "Två", st.captions.first { it.id == st.selectedCaption }.text)
    }

    @Test fun onACaptionPlusOffersBeforeAndAfter() {
        val st = panel(state(a, b).apply { playhead = 5.5f; openCaptionWrite(this, 2, keyboard = false) })
        tap("captionWritePlus")
        rule.onNodeWithTag("captionPlaceBefore").assertIsEnabled()
        tap("captionPlaceAfter")
        assertEquals(7f, st.captionWrite.draft!!.start, 1e-3f)
        assertEquals("no neighbour moved", listOf(a, b), st.captions)
        rule.onNodeWithTag("captionDraftText").assertIsFocused()
    }

    /** Back with a line not saved asks; each answer does what it says. */
    @Test fun backAsksAboutALineNotSaved() {
        val st = app(state(a, b))
        ui { st.playhead = 3f; captionPlus(st) }
        rule.onNodeWithTag("captionDraftText").performTextInput("Osparad")
        rule.waitForIdle()
        back()
        tap("captionUnsavedStay")
        assertEquals("Osparad", st.captionDraft)
        assertTrue(st.captionWriteShown)
        back()
        tap("captionUnsavedDiscard")
        assertEquals("", st.captionDraft)
        assertFalse(st.captionWriteShown)
        assertEquals(2, st.captions.size)
        ui { captionPlus(st) }
        rule.onNodeWithTag("captionDraftText").performTextInput("Sparad")
        rule.waitForIdle()
        back()
        tap("captionUnsavedSave")
        assertTrue(st.captions.any { it.text == "Sparad" })
        assertFalse(st.captionWriteShown)
    }

    /** The making of the first caption undone while Write shows it: Write stays, on the gap. */
    @Test fun undoingTheCaptionLeavesWriteOnTheGap() {
        val st = app(state(a))
        ui { openCaptionWrite(st, 1, keyboard = false, from = CaptionsPart.EXISTING) }
        // (what the project's refresh does when the shown caption is gone)
        ui { st.captions = emptyList(); st.selectedCaption = null; st.editingCaption = false }
        assertTrue(st.captionWriteShown)
        rule.onNodeWithTag("captionAddHere").assertIsDisplayed()
        assertEquals("the way back is kept", CaptionsPart.EXISTING, st.captionWrite.back)
    }

    @Test fun aClipSelectedClosesWrite() {
        val st = app(state(a))
        ui { openCaptionWrite(st, 1, keyboard = false) }
        ui { st.selected = 2L }
        assertFalse(st.captionWriteShown)
        assertNull(st.selectedCaption)
    }

    /** Opened with the keyboard, the text is there with the cursor after it – not selected, to be typed over. */
    @Test fun theKeyboardGoesOnWhereTheTextEnds() {
        val st = panel(state(a).apply { openCaptionWrite(this, 1, keyboard = true) })
        rule.onNodeWithTag("captionText").assertIsFocused()
        rule.onNodeWithTag("captionText").performTextInput("!")
        rule.waitForIdle()
        rule.onNodeWithTag("captionText").assertTextEquals("Hej och välkommen!")
        assertNull("asked for once", st.captionWrite.keyboard)
    }

    /** With the keyboard up: Cancel puts the text back, also what a pause already saved – in the same undo step. */
    @Test fun cancelPutsTheTextBack() {
        val st = panel(state(a).apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true) })
        rule.onNodeWithTag("captionText").performTextReplacement("Något annat")
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals("Något annat", st.captions.single().text)
        rule.onNodeWithTag("captionText").performTextReplacement("Något helt annat")
        tap("captionCancel")
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals("Hej och välkommen", st.captions.single().text)
        rule.onNodeWithTag("captionText").assertTextEquals("Hej och välkommen")
        assertEquals("one session", 1, fake(st).textSessions.distinct().size)
    }

    @Test fun cancelAfterASplitMustNeverRestoreTheWholeCaption() {
        val st = panel(state(a).apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true); playhead = 1f })
        rule.onNodeWithTag("captionText").performTextReplacement("Första andra")
        tap("captionWriteSplit")
        assertEquals("split 1", fake(st).log.last())
        ui { st.captions = listOf(a.copy(end = 1f, text = "Första"), b.copy(start = 1f, end = 2f, text = "andra")) }
        tap("captionText")
        rule.onNodeWithTag("captionText").performTextReplacement("Ändring")
        rule.mainClock.advanceTimeBy(1000)
        tap("captionCancel")
        assertEquals(listOf("Första", "andra"), st.captions.map { it.text })
    }

    @Test fun refusedTextBlocksTheSplitAndDoneRetriesIt() {
        val st = panel(state(a).apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true); playhead = 1f })
        val backend = st.props as Backend
        backend.refuse = true
        rule.onNodeWithTag("captionText").performTextReplacement("Spara detta")
        tap("captionWriteSplit")
        ui { st.keyboard(false) }
        assertTrue(fake(st).log.isEmpty())
        rule.onNodeWithTag("captionText").assertTextEquals("Spara detta")
        assertFalse(st.captionWrite.canPullDown(st.captionDraft))
        ui { captionWriteBack(st) }
        assertTrue(st.captionWriteShown)
        backend.refuse = false
        tap("captionDone")
        assertEquals("Spara detta", st.captions.single().text)
        assertTrue(st.captionWriteShown)
    }

    @Test fun splitSavesWhatIsTypedFirstAndIsOnlyThereInsideTheCaption() {
        val st = panel(state(a).apply { openCaptionWrite(this, 1, keyboard = false) })
        rule.onNodeWithTag("captionWriteSplit").assertIsNotEnabled()
        ui { st.playhead = 1f }
        rule.onNodeWithTag("captionText").performTextReplacement("Hej då")
        tap("captionWriteSplit")
        assertEquals(listOf("captiontext 1 Hej då", "split 1"), fake(st).log)
    }

    /** The panel is as high whatever the playhead stands on. */
    @Test fun thePanelsHeightStaysAsThePlayheadMoves() {
        val st = app(state(a, b))
        ui { st.playhead = 3f; showGapInWrite(st) }
        fun box() = rule.onNodeWithTag("captionInspector").fetchSemanticsNode().boundsInRoot
        val gap = box()
        ui { st.playhead = 5f }
        rule.onNodeWithTag("captionText").assertExists()
        assertEquals(gap, box())
        ui { st.playhead = 6f }
        assertEquals(gap, box())
    }
}
