package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.json.JSONObject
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

/** Write at its edges: what is refused and why it is said, gaps without room, and what closes or blocks it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90CaptionWriteTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val w get() = f.state.captionWrite
    private var height by mutableStateOf<Int?>(null)
    private var textScale by mutableStateOf(1f)

    /** The film with Write as the editor has it; captions 400 (0–1 s) and 401 (2–3 s). */
    private fun write(tipRead: Boolean = true, open: () -> Unit) {
        if (tipRead) AppPrefs.setTipSeen(f.context, WRITE_TIP)
        open()
        rule.setContent {
            KlippTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, textScale)) {
                    CaptionWriteKeeper(f.state, f.controller.currentId)
                    Box((height?.let { Modifier.fillMaxWidth().height(it.dp) } ?: Modifier.fillMaxSize()).background(K.Bg)) {
                        if (f.state.captionWriteShown) CaptionInspector(f.state)
                    }
                }
            }
        }
        ui.settle()
    }
    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    // ---------------------------------------------------------------- what closes it, and what takes its place

    @Test fun anImportToTheTrackShownTakesThePlaceOfTheText() {
        f.openFilm()
        write { openCaptionWrite(f.state, 400, keyboard = false) }
        ui.change { w.importing = 41L }
        assertTrue("another track's import is not Write's", ui.has("captionInspector"))
        ui.change { w.importing = 40L }
        assertFalse(ui.has("captionInspector") || ui.has("captionText"))
        ui.change { w.importing = null }
        rule.onNodeWithTag("captionText").assertTextEquals("Hello there friend")
    }

    @Test fun aClipSelectedInAGapClosesWrite() {
        f.openFilm()
        f.state.playhead = 1.5f
        write { showGapInWrite(f.state) }
        assertTrue(ui.has("captionAddHere"))
        ui.change { f.state.selected = f.state.clips.first().id }
        assertFalse(f.state.captionWriteShown || w.open)
        assertFalse(ui.has("captionInspector"))
        assertEquals("the clip stays selected", f.state.clips.first().id, f.state.selected)
    }

    // ---------------------------------------------------------------- the reasons under the keys

    @Test fun whyAnEdgeCannotBeSetIsSaid() {
        f.openFilm()
        write { openCaptionWrite(f.state, 401, keyboard = false) }
        assertFalse("at its own start nothing is wrong", ui.has("captionEdgeWhy"))
        ui.change { f.state.playhead = 1.5f }
        rule.onNodeWithTag("captionEdgeWhy").assertTextEquals(Str.t(R.string.captionui_edge_before_start))
        rule.onNodeWithTag("captionSetEnd").assertIsNotEnabled()
        rule.onNodeWithTag("captionSetStart").assertIsEnabled()
        ui.change { f.state.playhead = 3.5f }
        rule.onNodeWithTag("captionEdgeWhy").assertTextEquals(Str.t(R.string.captionui_edge_after_end))
        rule.onNodeWithTag("captionSetStart").assertIsNotEnabled()
        ui.change { f.state.playhead = 0.5f }
        assertFalse("in another caption nothing is said", ui.has("captionEdgeWhy"))
        ui.change { f.state.playhead = 2.5f }
        assertFalse(ui.has("captionEdgeWhy"))
        f.run { setCaptionText(401, "Hamnen") }
        ui.settle()
        rule.onNodeWithTag("captionEdgeWhy").assertTextEquals(Str.t(R.string.capgesture_split_word))
        rule.onNodeWithTag("captionWriteSplit").assertIsNotEnabled()
    }

    @Test fun theTipIsReadOnce() {
        f.openFilm()
        write(tipRead = false) { openCaptionWrite(f.state, 400, keyboard = false) }
        assertTrue(ui.has("captionWriteTip"))
        ui.press("captionWriteTipDone")
        assertFalse(ui.has("captionWriteTip"))
        assertTrue(AppPrefs.tipSeen(f.context, WRITE_TIP))
    }

    // ---------------------------------------------------------------- gaps

    @Test fun tooShortAGapAsksForBeforeOrAfter() {
        f.openFilm()
        f.state.playhead = 1.5f
        write { showGapInWrite(f.state) }
        rule.onNodeWithTag("captionGapHint").assertTextEquals(Str.t(R.string.caption_write_gap_hint))
        ui.change { f.state.playhead = 1.8f }
        rule.onNodeWithTag("captionGapHint").assertTextEquals(Str.t(R.string.titleui_caps_write_no_room))
        rule.onNodeWithTag("captionAddHere").assertTextEquals("+ " + Str.t(R.string.caption_write_add_near))
        ui.press("captionAddHere")
        ui.press("captionPlaceBefore")
        val slot = checkNotNull(w.draft)
        assertEquals("the whole gap", 1f to 2f, slot.start to slot.end)
        assertEquals("nothing in the project yet", 2, f.state.captions.size)
    }

    /** A caption passed in playback isn't opened, and no line can be written in it; it is opened when the playback stops. */
    @Test fun aCaptionPassedInPlaybackIsNotOpened() {
        f.openFilm()
        f.state.playhead = 1.5f
        write { showGapInWrite(f.state) }
        val inside = Str.t(R.string.titleui_caps_write_inside)
        ui.change { f.state.playing = true; f.state.playhead = 2.5f }
        rule.onNodeWithTag("captionAddHere").assertIsNotEnabled()
        rule.onNodeWithTag("captionGapHint").assertTextEquals(inside)
        // (low, the reason stands in the box itself)
        ui.change { height = 180 }
        assertFalse(ui.has("captionGapHint"))
        rule.onNodeWithTag("captionAddHere").assertTextEquals(inside)
        assertNull(f.state.selectedCaption)
        ui.change { height = null; f.state.playing = false }
        assertEquals(401L, f.state.selectedCaption)
        rule.onNodeWithTag("captionText").assertTextEquals("Second line")
    }

    @Test fun aPlaceThatIsNotThereCannotBeChosen() {
        val picked = ArrayList<CaptionSlot>()
        val here = CaptionSlot(1f, 0f, CaptionSlotProblem.NO_ROOM)
        var places by mutableStateOf(CaptionPlaces(here))
        ui.show { Column { PlaceChoices(places) { picked += it } } }
        for (side in listOf("captionPlaceBefore", "captionPlaceAfter")) {
            rule.onNodeWithTag(side).assertIsNotEnabled()
            node("$side:info").assertTextEquals(Str.t(R.string.caption_write_no_room_there))
        }
        val before = CaptionSlot(0f, 1f, null)
        ui.change { places = CaptionPlaces(here, before = before) }
        rule.onNodeWithTag("captionPlaceAfter").assertIsNotEnabled()
        ui.press("captionPlaceBefore")
        assertEquals(listOf(before), picked)
    }

    // ---------------------------------------------------------------- the track and the menu

    @Test fun simpleModeOnlySaysWhichOfSeveralTracksItIs() {
        f.write("tva", "Två") { c ->
            c.getJSONObject("sequence").getJSONArray("captionTracks").put(JSONObject().put("id", 41L).put("name", "Engelska").put("enabled", true))
        }
        f.run { openProject("tva") }
        f.state.simple = true
        write { openCaptionWrite(f.state, 400, keyboard = false) }
        rule.onNodeWithTag("captionWriteTrackName").assertTextEquals("Captions")
        ui.change { f.state.simple = false }
        assertFalse(ui.has("captionWriteTrackName"))
        f.run { deleteCaptionTracks(listOf(41L)) }
        ui.change { f.state.simple = true }
        assertFalse("one track needs no name", ui.has("captionWriteTrackName"))
    }

    /** The menu of a caption held in the timeline is about that one: Write goes on showing its own. */
    @Test fun theMenuOfAHeldCaptionSaysWhatCannotBeDone() {
        f.openFilm()
        f.run { setCaptionText(401, "Hamnen") }
        write { openCaptionWrite(f.state, 400, keyboard = false) }
        ui.change { w.menu = 401L }
        node("captionHoldText").assertTextEquals("Hamnen")
        rule.onNodeWithTag("captionMenuSplit").assertIsNotEnabled()
        node("captionMenuSplit:info").assertTextEquals(Str.t(R.string.capgesture_split_word))
        rule.onNodeWithTag("captionMerge").assertIsNotEnabled()
        node("captionMergeInfo").assertTextEquals(Str.t(R.string.capmerge_none))
        rule.onNodeWithTag("captionMergePrevious").assertIsEnabled()
        assertFalse("nothing after it to swap with", ui.has("captionSwap"))
        ui.press("captionWriteDelete")
        assertEquals(listOf(400L), f.state.captions.map { it.id })
        assertNull(w.menu)
        assertEquals("the one shown stays", 400L, f.state.selectedCaption)
        rule.onNodeWithTag("captionText").assertTextEquals("Hello there friend")
        // held, and gone before the menu shows: no menu is left waiting
        ui.change { w.menu = 401L }
        assertNull(w.menu)
        assertFalse(ui.has("captionHoldMenu"))
    }

    @Test fun withLargeTextDoneIsACheckMarkThatSaysDone() {
        f.openFilm()
        write { openCaptionWrite(f.state, 400, keyboard = true); f.state.keyboard(true) }
        val done = Str.t(R.string.properties_done)
        rule.onNodeWithTag("captionDone").assertTextEquals(done)
        ui.change { textScale = 1.5f }
        rule.onNodeWithTag("captionDone").assertContentDescriptionEquals(done)
    }

    // ---------------------------------------------------------------- leaving a text that is typed

    private val notices = ArrayList<String>()
    private fun editor() = EditorState(emptyList()).apply {
        captions = listOf(UiCaption(1, 0f, 1f, "Två ord"), UiCaption(2, 1f, 2f, "Andra"))
        onNotice = { notices += it }
        openCaptionWrite(this, 1, keyboard = true)
        keyboard(true)
    }
    private fun said() = notices.toList().also { notices.clear() }

    @Test fun aTextIsLeftOnlyWhenTheProjectHasIt() {
        val s = editor()
        val left = ArrayList<Long>()
        val typing = CaptionTyping()
        fun leave(text: String?, from: Long = 1L) {
            typing.current = { text }
            leaveTypedCaption(s, FakeProps(), typing, from) { left += it.id }
        }
        leave("Två ord", from = 2L)
        leave(null)
        assertEquals("another caption, or no text: nothing at all", emptyList<String>(), said())
        leave("  ")
        assertEquals(listOf(Str.t(R.string.caption_write_blank)), said())
        assertNull(s.captionWrite.switchRequest)
        leave("Osparat")
        assertEquals(listOf(Str.t(R.string.caption_write_finish)), said())
        assertEquals(emptyList<Long>(), left)
        s.playing = true
        leave("Två ord ")
        assertEquals("a space at the end is nothing to save", listOf(1L), left)
        assertFalse(s.playing)
        assertEquals(emptyList<String>(), said())
    }

    @Test fun aTextIsCutBetweenTwoWordsOnly() {
        val s = editor()
        val cuts = ArrayList<Int>()
        val backend = object : PropsBackend by FakeProps() {
            override fun splitAtCaptionCaret(expected: UiCaption, gap: Int, done: (Long?) -> Unit) { cuts += gap; done(null) }
        }
        val typing = CaptionTyping().apply { current = { "Två ord" } }
        fun cut(cursor: TextFieldValue?) = splitAtCursor(s, backend, typing, 1L, cursor)
        val wrong = listOf(
            null, TextFieldValue("Två ord", TextRange(1)), TextFieldValue("Två ord", TextRange(0)), TextFieldValue("Två ord", TextRange(7)),
            TextFieldValue("Två ord", TextRange(0, 3)), TextFieldValue("Tre ord", TextRange(3)),
        )
        for (c in wrong) {
            cut(c)
            assertEquals("$c", listOf(Str.t(R.string.caption_caret_invalid)), said())
        }
        typing.busy = true
        cut(TextFieldValue("Två ord", TextRange(3)))
        typing.busy = false
        assertEquals("busy: nothing is said or done", emptyList<String>() to emptyList<Int>(), said() to cuts.toList())
        cut(TextFieldValue("Två ord", TextRange(4)))
        assertEquals(listOf(1), cuts)
        assertFalse("refused by the engine: it can be tried again", typing.busy)
        assertEquals(1L, s.selectedCaption)
    }

    @Test fun aTapOnTheCaptionAlreadyTypedCallsOffTheSwitch() {
        val s = editor()
        s.captionWrite.switchRequest = Any()
        switchTypedCaption(s, FakeProps(), CaptionTyping().apply { current = { "Två ord" } }, 1L, 1L)
        assertNull(s.captionWrite.switchRequest)
        assertEquals(1L, s.selectedCaption)
    }
}
