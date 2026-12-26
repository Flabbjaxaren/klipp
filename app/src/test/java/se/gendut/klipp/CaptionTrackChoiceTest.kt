package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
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

/** One caption track is edited at a time, the same one in Write, the overview, the style, Auto and the file. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionTrackChoiceTest {
    @get:Rule val rule = createComposeRule()

    private val a = UiCaption(1, 1f, 3f, "Svenska", track = 10)
    private val b = UiCaption(2, 1f, 3f, "English", track = 11, hidden = true)
    private val notices = ArrayList<String>()
    private val fake = FakeProps().apply {
        tracks = listOf(CaptionTrackUi(10, "Svenska", 1, true), CaptionTrackUi(11, "Engelska", 1, false), CaptionTrackUi(12, "Nytt", 0, true))
    }
    private fun state() = EditorState(emptyList()).apply {
        props = fake; captions = listOf(a, b); playhead = 0f; onNotice = { notices += it }
    }
    private fun show(content: @androidx.compose.runtime.Composable () -> Unit) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { content() } } }
        rule.waitForIdle()
    }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }

    // ---------------------------------------------------------------- which track

    @Test fun theChosenTrackElseTheFirstShownWithLinesElseShownElseTheFirst() {
        val hidden = CaptionTrackUi(1, "Dolt", 5, false)
        val empty = CaptionTrackUi(2, "Tomt", 0, true)
        val lines = CaptionTrackUi(3, "Rader", 4, true)
        assertEquals("chosen, though hidden", 1L, captionShownTrack(listOf(hidden, empty, lines), 1))
        assertEquals("chosen, though empty", 2L, captionShownTrack(listOf(hidden, empty, lines), 2))
        assertEquals(3L, captionShownTrack(listOf(hidden, empty, lines), null))
        assertEquals("a chosen one that is gone", 3L, captionShownTrack(listOf(hidden, empty, lines), 99))
        assertEquals(2L, captionShownTrack(listOf(hidden, empty), null))
        assertEquals(1L, captionShownTrack(listOf(hidden), null))
        assertNull(captionShownTrack(emptyList(), null))
    }

    @Test fun openingACaptionChoosesItsTrack() {
        val st = state()
        openCaptionWrite(st, 2, keyboard = false)
        assertEquals(11L, captionEditTrack(st, fake.tracks))
        closeCaptionWrite(st)
        assertEquals("and it stays chosen", 11L, captionEditTrack(st, fake.tracks))
    }

    @Test fun anotherProjectForgetsTheChoiceButTheFirstOpeningDoesNot() {
        val st = state()
        st.captionTrack = 11
        st.captionWrite.showProject(st, "ett")
        assertEquals(11L, st.captionTrack)
        st.captionWrite.showProject(st, "ett")
        assertEquals(11L, st.captionTrack)
        st.captionWrite.showProject(st, "två")
        assertNull(st.captionTrack)
    }

    @Test fun aTrackMadeForAnotherProjectIsNotChosen() {
        val st = state()
        var made: ((Long) -> Unit)? = null
        val late = object : PropsBackend by fake { override fun newCaptionTrack(name: String, onMade: (Long) -> Unit) { made = onMade } }
        st.captionWrite.showProject(st, "ett")
        makeCaptionTrack(st, late, "Ny")
        st.captionWrite.showProject(st, "två")
        made!!(50)
        assertNull(st.captionTrack)
    }

    // ---------------------------------------------------------------- Write follows

    @Test fun writeShowsTheChosenTracksCaptionOrItsGapAndKeepsTheWayBack() {
        val st = state()
        openCaptionWrite(st, 1, keyboard = false, from = CaptionsPart.EXISTING)
        selectCaptionTrack(st, 11)
        assertEquals(2L, st.selectedCaption)
        selectCaptionTrack(st, 12)
        assertNull(st.selectedCaption)
        assertTrue(st.captionWriteShown && st.captionWrite.empty)
        assertEquals(12L, captionWriteTrack(st))
        assertEquals(1f, st.playhead, 0f)
        assertEquals(CaptionsPart.EXISTING, st.captionWrite.back)
    }

    @Test fun aNewLineGoesAlongWithItsTextToTheNearestFreePlace() {
        val st = state()
        st.captionTrack = 12
        st.playhead = 1f
        captionPlus(st)
        st.captionDraft = "Osparad"
        selectCaptionTrack(st, 10)
        assertEquals("Osparad", st.captionDraft)
        assertEquals(10L, st.captionWrite.track)
        assertEquals("after the caption in the way", 3f, st.captionWrite.draft!!.start, 1e-4f)
        assertEquals(3f, st.playhead, 1e-4f)
        assertEquals(listOf(Str.t(R.string.captiontracks_line_moved)), notices)
        assertEquals("no caption moved", listOf(a, b), st.captions)
        cancelCaptionDraft(st)
        assertEquals("Cancel stays on the chosen track", 10L, captionWriteTrack(st))
    }

    @Test fun theTrackStaysWhileALineIsSavedOrTextIsNot() {
        val st = state()
        openCaptionWrite(st, 1, keyboard = false)
        st.captionWrite.unfinished = 1
        selectCaptionTrack(st, 12)
        assertEquals(1L, st.selectedCaption)
        assertEquals(10L, st.captionTrack)
        assertEquals(listOf(Str.t(R.string.caption_write_finish)), notices)
        st.captionWrite.unfinished = null
        st.captionWrite.saving = true
        selectCaptionTrack(st, 12)
        assertEquals(10L, st.captionTrack)
    }

    // ---------------------------------------------------------------- the menus

    @Test fun writeHasTheTrackMenuOnACaptionAndInAGapAndMarksHiddenTracks() {
        val st = state().apply { openCaptionWrite(this, 1, keyboard = false) }
        show { CaptionInspector(st) }
        rule.onNodeWithTag("capTrackPicker").assertIsDisplayed()
        tap("capTrackPicker")
        rule.onNodeWithText("Engelska · 1 rad · Dolt").assertExists()
        tap("capTrack:11")
        rule.onNodeWithTag("captionText").assertTextEquals("English")
        tap("capTrackPicker")
        tap("capTrack:12")
        rule.onNodeWithTag("captionAddHere").assertIsDisplayed()
        rule.onNodeWithTag("capTrackPicker").assertIsDisplayed()
        assertTrue("choosing shows or hides nothing", fake.log.none { it.startsWith("trackvisible") || it.startsWith("visible") })
    }

    @Test fun simpleModeHasNoTrackMenuInWrite() {
        val st = state().apply { simple = true; openCaptionWrite(this, 1, keyboard = false) }
        show { CaptionInspector(st) }
        rule.onNodeWithTag("capTrackPicker").assertDoesNotExist()
        rule.onNodeWithTag("captionText").assertExists()
    }

    @Test fun theFileTabSavesTheChosenTrack() {
        val st = state()
        show { Column { CaptionsFile(st, fake) {} } }
        tap("capTrackPicker")
        tap("capTrack:11")
        assertEquals(11L, st.captionTrack)
    }

    // ---------------------------------------------------------------- Auto

    @Test fun autoFillsTheChosenTrackAndAsksOnlyWhenItHasLines() {
        val st = state()
        st.captionTrack = 12
        assertEquals(12L, autoCaptionTarget(st, fake.tracks))
        assertNull("empty: nothing to ask", AutoReplace.of(st, fake.tracks, 12))
        st.captionTrack = 11
        val asked = AutoReplace.of(st, fake.tracks, autoCaptionTarget(st, fake.tracks))!!
        assertEquals("Engelska", asked.name)
        assertEquals(listOf(b), asked.lines)
        assertNull("no track: a new one", autoCaptionTarget(st, emptyList()))
    }

    @Test fun simpleModeNeverFillsAHiddenTrack() {
        val st = state().apply { simple = true }
        assertEquals(10L, autoCaptionTarget(st, fake.tracks))
        assertNull(autoCaptionTarget(st, fake.tracks.filter { !it.enabled }))
    }

    @Test fun replaceHoldsOnlyForWhatWasAskedAbout() {
        val st = state()
        val asked = AutoReplace.of(st, fake.tracks, 10)!!
        var again: AutoReplace? = asked
        // another track chosen while it is asked: the answer is still about the one asked about
        st.captionTrack = 11
        assertTrue(autoReplaceStands(st, fake.tracks, asked) { again = it })
        assertTrue(notices.isEmpty())
        // a line changed: asked again, about the lines as they are now
        st.captions = listOf(a.copy(text = "Ändrad"), b)
        assertFalse(autoReplaceStands(st, fake.tracks, asked) { again = it })
        assertEquals("Ändrad", again!!.lines.single().text)
        assertTrue(autoReplaceStands(st, fake.tracks, again!!) { again = it })
        // the track gone: nothing to ask about
        assertFalse(autoReplaceStands(st, fake.tracks.drop(1), again!!) { again = it })
        assertNull(again)
        assertEquals(2, notices.size)
    }

    @Test fun replaceNeverHoldsInAnotherProject() {
        val st = state()
        st.captionWrite.showProject(st, "ett")
        val asked = AutoReplace.of(st, fake.tracks, 10)
        assertNotNull(asked)
        st.captionWrite.showProject(st, "två")
        var again: AutoReplace? = asked
        assertFalse(autoReplaceStands(st, fake.tracks, asked!!) { again = it })
        assertNull(again)
    }

    @Test fun theQuestionNamesTheTrackAndSimpleModeCanTakeANewOne() {
        val asked = AutoReplace(null, 10, "Svenska", 3, emptyList())
        val pressed = ArrayList<String>()
        show { AutoReplaceDialog(asked, { pressed += "cancel" }, { pressed += "new" }) { pressed += "replace" } }
        rule.onNodeWithText(Str.t(R.string.titleui_replace_auto_body, 3, "Svenska")).assertExists()
        tap("asr:newTrack")
        tap("asr:replace")
        assertEquals(listOf("new", "replace"), pressed)
    }
}
