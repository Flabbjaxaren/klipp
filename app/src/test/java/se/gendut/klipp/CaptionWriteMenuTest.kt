package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteractionsProvider
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasAnySibling
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What Write says or offers between its keys and the ruler, each by its tag or its text: empty when there is only air. */
internal fun SemanticsNodeInteractionsProvider.underWritesKeys(): List<String> {
    val from = onNodeWithTag("captionSetStart").fetchSemanticsNode().boundsInRoot.bottom
    val to = onNodeWithTag("placementStrip").fetchSemanticsNode().boundsInRoot.top
    return onAllNodes((hasClickAction() or SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)) and hasAnyAncestor(hasTestTag("captionInspector")), useUnmergedTree = true)
        .fetchSemanticsNodes().filter { it.boundsInRoot.bottom > from + 1f && it.boundsInRoot.top < to - 1f }
        .map { n -> n.config.getOrNull(SemanticsProperties.TestTag) ?: n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text } ?: "a button" }
}

/** Write's menu – of the caption shown and of one held in the timeline – its heights, and its tip. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionWriteMenuTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val fps = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps; Help.shown = null }

    private val a = UiCaption(1, 1f, 3f, "Hej på dig", track = 10)
    private val b = UiCaption(2, 3f, 5f, "Vi ses igen", track = 10)
    private val c = UiCaption(3, 8f, 9f, "Slut", track = 10)
    private val other = UiCaption(4, 0f, 1f, "Another track", track = 11)

    /** Does to the captions what the engine does; [refuse]: nothing. */
    private class Backend(val st: EditorState) : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(10, "Tal", 3, true), CaptionTrackUi(11, "Engelska", 1, true)) }) {
        val log = ArrayList<String>()
        val swapReplies = ArrayList<(Boolean) -> Unit>()

        override fun swapCaptionTexts(a: UiCaption, b: UiCaption, done: (Boolean) -> Unit) {
            log += "swap ${a.id} ${b.id}"
            swapReplies += done
        }
        var refuse = false
        var delay = false
        val waiting = ArrayList<() -> Unit>()
        override fun afterCaptionEdits(done: () -> Unit) {
            if (delay) waiting += done else done()
        }
        override fun splitCaption(id: Long, at: Float) { log += "split $id" }
        override fun mergeCaptions(id: Long, next: Long) {
            log += "merge $id $next"
            if (refuse) return
            val n = st.captions.first { it.id == next }
            st.captions = st.captions.filter { it.id != next }.map { if (it.id == id) captionMerged(it, n) else it }
        }
        override fun deleteCaption(id: Long) { log += "delete $id"; st.captions = st.captions.filter { it.id != id } }
        override fun renameCaptionTrack(track: Long, name: String) { log += "rename $track $name" }
        override fun duplicateCaption(id: Long) { log += "duplicate $id" }
    }

    private fun state() = EditorState().apply { captions = listOf(other, a, b, c); playhead = 0f; props = Backend(this) }
    private val EditorState.log get() = (props as Backend).log

    private fun panel(st: EditorState, height: Int = 600, bar: Int = 0): EditorState {
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalBarSpace provides bar.dp) {
            Box(Modifier.fillMaxWidth().height(height.dp).background(K.Bg)) { if (st.captionWriteShown) CaptionInspector(st) }
        } } }
        rule.waitForIdle()
        return st
    }
    private fun ui(block: () -> Unit) { rule.runOnUiThread(block); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    /** A row of a menu, which can be longer than the screen. */
    private fun choose(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }

    // ---------------------------------------------------------------- the steps

    @Test fun theCaptionBeforeIsTheNearestOnItsOwnTrack() {
        val all = listOf(c, other, b, a)
        assertNull(captionBefore(a, all))
        assertEquals(a, captionBefore(b, all))
        assertEquals(b, captionBefore(c, all))
    }

    @Test fun aHoldOpensTheMenuAndMovesNothing() {
        val st = state()
        openCaptionWrite(st, 1, keyboard = false)
        val at = st.playhead
        holdCaption(st, 3)
        assertEquals(3L, st.captionWrite.menu)
        assertEquals(1L, st.selectedCaption)
        assertEquals(at, st.playhead, 0f)
        // not for a caption that is gone, nor over a text or a line that isn't saved
        st.captionWrite.menu = null
        holdCaption(st, 77)
        assertNull(st.captionWrite.menu)
        st.captionWrite.unfinished = 1
        holdCaption(st, 3)
        assertNull(st.captionWrite.menu)
        st.captionWrite.unfinished = null
        startCaptionDraft(st, CaptionSlot(6f, 1f, null), 10)
        holdCaption(st, 3)
        assertNull(st.captionWrite.menu)
    }

    @Test fun joiningTheShownCaptionWithTheOneBeforeShowsTheJoinedOneAndKeepsThePlayhead() {
        val st = state()
        openCaptionWrite(st, 2, keyboard = false)
        st.playhead = 4f
        mergeInWrite(st, st.props!!, a, b)
        assertEquals(1L, st.selectedCaption)
        assertTrue(st.captionWriteShown)
        assertEquals(4f, st.playhead, 0f)
        assertEquals("Hej på dig\nVi ses igen", st.captions.first { it.id == 1L }.text)
    }

    @Test fun aRefusedJoinGoesBackToTheCaptionThatWasShown() {
        val st = state()
        (st.props as Backend).refuse = true
        openCaptionWrite(st, 2, keyboard = false)
        st.playhead = 4f
        mergeInWrite(st, st.props!!, a, b)
        assertEquals(2L, st.selectedCaption)
        assertEquals(4f, st.playhead, 0f)
    }

    @Test fun deletingAnotherCaptionLeavesTheShownOne() {
        val st = state()
        openCaptionWrite(st, 1, keyboard = false)
        deleteInWrite(st, st.props!!, c)
        assertEquals(1L, st.selectedCaption)
        deleteInWrite(st, st.props!!, a)
        assertNull(st.selectedCaption)
        assertTrue("Write stays on the gap", st.captionWriteShown && st.captionWrite.empty)
        assertEquals(listOf("delete 3", "delete 1"), st.log)
    }

    // ---------------------------------------------------------------- the menu

    /** The rows are about the caption held, not the one shown nor the one at the playhead. */
    @Test fun theHeldCaptionsMenuIsAboutThatCaption() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false); playhead = 2f })
        ui { holdCaption(st, 2) }
        rule.onNodeWithTag("captionHoldText").assertTextEquals("Vi ses igen")
        // the playhead stands in the first: this one can't be split there
        rule.onNodeWithTag("captionMenuSplit").assertIsNotEnabled()
        ui { st.playhead = 4f }
        rule.onNodeWithTag("captionMenuSplit").assertIsEnabled()
        choose("captionMenuSplit")
        assertEquals(listOf("split 2"), st.log)
        assertNull(st.captionWrite.menu)
        assertEquals("the one shown stays", 1L, st.selectedCaption)
    }

    @Test fun duplicateIsThereOnlyWithRoomRightAfter() {
        val st = panel(state().apply { openCaptionWrite(this, 3, keyboard = false) })
        ui { holdCaption(st, 1) }
        rule.onNodeWithTag("captionDuplicate").assertIsNotEnabled()
        ui { st.captionWrite.menu = null }
        ui { holdCaption(st, 2) }
        choose("captionDuplicate")
        assertEquals(listOf("duplicate 2"), st.log)
    }

    @Test fun theFirstHasNoneBeforeItAndTheLastNoneAfter() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) })
        tap("captionWriteMore")
        rule.onNodeWithTag("captionMergePrevious").assertIsNotEnabled()
        rule.onNodeWithTag("captionMerge").assertIsEnabled()
        ui { showCaptionInWrite(st, c) }
        rule.onNodeWithTag("captionMerge").assertIsNotEnabled()
        choose("captionMergePrevious")
        assertEquals(listOf("merge 2 3"), st.log)
        assertEquals(2L, st.selectedCaption)
    }

    @Test fun editInTheMenuTakesTheKeyboardToTheHeldCaption() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) })
        ui { holdCaption(st, 3) }
        choose("captionMenuEdit")
        assertEquals(3L, st.selectedCaption)
        rule.onNodeWithTag("captionText").assertTextEquals("Slut")
        rule.onNodeWithTag("captionText").assertIsFocused()
    }

    @Test fun aCaptionThatGoesAwayTakesItsMenuWithIt() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) })
        ui { holdCaption(st, 3) }
        ui { st.captions = st.captions.filter { it.id != 3L } }
        rule.onNodeWithTag("captionHoldMenu").assertDoesNotExist()
        assertNull(st.captionWrite.menu)
    }

    @Test fun inAGapTheMenuHasTheHelp() {
        val st = panel(state().apply { playhead = 6f; showGapInWrite(this) })
        tap("captionWriteMore")
        rule.onNodeWithTag("captionWriteDelete").assertDoesNotExist()
        tap("captionWriteHelp")
        assertEquals(Str.t(R.string.caption_write_help), Help.shown!!.first)
        // held there, a caption still has its whole menu
        ui { Help.shown = null; holdCaption(st, 3) }
        choose("captionWriteDelete")
        assertEquals(listOf("delete 3"), st.log)
        assertTrue(st.captionWriteShown)
    }

    // ---------------------------------------------------------------- the tip

    @Test fun theTipIsReadOnce() {
        AppPrefs.resetTips(rule.activity)
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) })
        rule.onNodeWithTag("captionWriteTip").assertIsDisplayed()
        tap("captionWriteTipDone")
        rule.onNodeWithTag("captionWriteTip").assertDoesNotExist()
        assertTrue(AppPrefs.tipSeen(rule.activity, WRITE_TIP))
        ui { showGapInWrite(st) }
        ui { showCaptionInWrite(st, c) }
        rule.onNodeWithTag("captionWriteTip").assertDoesNotExist()
    }

    // ---------------------------------------------------------------- the heights

    @Test fun theLeastPanelHoldsItAllAndTheSoundsRowComesWithRoomToSpare() {
        val least = writeSizes(WRITE_PANEL_MIN + 84f, 84f, head = WRITE_HEAD, track = WRITE_TRACK)
        assertEquals(WriteSizes(WRITE_STRIP + WRITE_AIR + 84f, WRITE_TEXT_MIN, WRITE_AIR + 84f), least)
        val more = writeSizes(WRITE_PANEL_MIN + WRITE_SOUND + 84f, 84f, head = WRITE_HEAD, track = WRITE_TRACK)
        assertEquals(WriteSizes(WRITE_STRIP + WRITE_SOUND + WRITE_AIR + 84f, WRITE_TEXT_MIN, WRITE_AIR + 84f), more)
        assertEquals("no bar, no air over it", 0f, writeSizes(WRITE_PANEL_MIN, 0f, head = WRITE_HEAD, track = WRITE_TRACK).ground, 0f)
        // over the keyboard: the same rows, or the TXT lane alone
        assertEquals(WRITE_STRIP + WRITE_SOUND, typedRows(388f, more), 0f)
        assertEquals(WRITE_STRIP, typedRows(387f, more), 0f)
        assertEquals("no row it hasn't got without the keyboard", WRITE_STRIP, typedRows(500f, least), 0f)
        // the low panel: the same air, or what there is room for
        assertEquals(94f, compactSizes(349f + 84f, 84f, WRITE_TRACK).ground, 0f)
        assertEquals(88f, compactSizes(268f + 84f, 84f, 0f).ground, 0f)
        assertEquals(84f, compactSizes(250f + 84f, 84f, 0f).ground, 0f)
        assertEquals(45f, compactSizes(309f, 0f, 0f).ground, 0f)
    }

    /** A low panel: the text's room first, and what the timeline lacks comes last as it is scrolled. */
    @Test fun whatTheTimelineLacksRoomForIsScrolledUp() {
        assertEquals("all of it", 88, stripSeen(panel = 212, head = 52, body = 72, strip = 88))
        assertEquals(16, stripSeen(panel = 140, head = 52, body = 72, strip = 88))
        assertEquals("none", 0, stripSeen(panel = 100, head = 52, body = 72, strip = 88))
        // 60 px of text to scroll, then 72 of the timeline
        assertEquals(listOf(0, 0, 1, 72, 72), listOf(0, 60, 61, 132, 200).map { stripLift(it, max = 132, hidden = 72) })
        assertEquals("nothing is hidden", 0, stripLift(60, max = 60, hidden = 0))
        assertEquals("nothing is scrolled", 0, stripLift(0, max = 40, hidden = 72))
    }

    /** At the least height nothing scrolls, and the timeline stands still from a caption to a gap. */
    @Test fun nothingScrollsAndTheTimelineStaysPut() {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false); playhead = 2f }, height = (WRITE_PANEL_MIN + 84).toInt(), bar = 84)
        fun top(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot.top
        fun scrolls() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyDescendant(hasTestTag("captionSetStart")))
            .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()
        val strip = top("placementStrip")
        val keys = top("captionSetStart")
        assertEquals(0f, scrolls(), 0f)
        val dp = rule.density.density
        val key = rule.onNodeWithTag("captionSetStart").fetchSemanticsNode().boundsInRoot.height / dp
        assertTrue("low, with room for a finger: $key", key >= 47.6f && key <= 50f)
        val lane = rule.onNodeWithTag("captionLaneHead").fetchSemanticsNode().boundsInRoot
        assertEquals("the lane keeps its height", 60f, lane.height / dp, 0.5f)
        assertEquals("air between the lane and undo", WRITE_AIR, WRITE_PANEL_MIN - lane.bottom / dp, 1f)
        // what is said under the keys comes and goes as it plays: no height changes
        for (at in listOf(0.5f, 1f, 2f, 3f, 4f, 6f, 8.5f)) {
            ui { st.playhead = at }
            assertEquals("at $at", 0f, scrolls(), 0f)
            assertEquals("at $at", strip, top("placementStrip"), 0f)
            assertEquals("at $at", keys, top("captionSetStart"), 0f)
        }
        ui { st.playhead = 6f; showGapInWrite(st) }
        rule.onNodeWithTag("captionAddHere").assertIsDisplayed()
        assertEquals(0f, scrolls(), 0f)
        assertEquals(strip, top("placementStrip"), 0f)
        assertEquals(keys, top("captionSetStart"), 0f)
    }

    private fun box(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
    private fun scrollRange() = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyDescendant(hasTestTag("captionSetStart")))
        .fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue()

    /** What is seen, measured: text 8 keys 64 ruler (the line under the keys, empty here), in a panel [room] high over the bar. */
    private fun checkGaps(room: Int, simple: Boolean = false) {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = panel(state().apply { this.simple = simple; openCaptionWrite(this, 1, keyboard = false); playhead = 3.5f }, height = room + 84, bar = 84)
        val dp = rule.density.density
        val text = box("captionTextBox")
        val key = box("captionSetStart")
        val ruler = box("placementStrip").top
        assertEquals("text to keys", 8f, (key.top - text.bottom) / dp, 0.4f)
        assertEquals("the keys", 48f, key.height / dp, 0.4f)
        // the playhead in another caption: only air
        assertEquals("keys to ruler", 64f, (ruler - key.bottom) / dp, 0.4f)
        assertEquals(emptyList<String>(), rule.underWritesKeys())
        assertEquals("the ruler is right over the lane", 28f, (box("captionLaneHead").top - ruler) / dp, 0.4f)
        assertEquals("nothing scrolls", 0f, scrollRange(), 0f)
        // in the open one, and in the gap after them, where a reason is said: everything stays where it was
        for (at in listOf(2f, 6f)) {
            ui { st.playhead = at }
            assertEquals("at $at", if (at == 6f) listOf("captionEdgeWhy") else emptyList(), rule.underWritesKeys())
            assertEquals("at $at", text, box("captionTextBox"))
            assertEquals("at $at", key, box("captionSetStart"))
            assertEquals("at $at", ruler, box("placementStrip").top, 0f)
            assertEquals("at $at", 1L, st.selectedCaption)
        }
        // in a gap too
        ui { st.playhead = 6f; showGapInWrite(st) }
        assertEquals(8f, (box("captionSetStart").top - box("captionAddHere").bottom) / dp, 0.4f)
        assertEquals(key, box("captionSetStart"))
        assertEquals(ruler, box("placementStrip").top, 0f)
    }

    @Test fun theGapsAreExactInTheLeastPanel() = checkGaps(WRITE_PANEL_MIN.toInt())
    @Test fun theGapsAreExactInATallPanel() = checkGaps(560)
    @Test fun theGapsAreExactInSimpleMode() = checkGaps(writePanelMin(simple = true).toInt(), simple = true)
    @Config(qualifiers = "sv-w360dp-h760dp-xxhdpi")
    @Test fun theGapsAreExactOnANarrowScreen() = checkGaps(WRITE_PANEL_MIN.toInt())

    /**
     * 440 dpi (2.75 px to a dp), where 6 + 2 dp are 23 px and 8 dp 22: the gaps are the same whole pixels, whatever the
     * panel's height, and nothing scrolls – with the playhead in another caption, in the open one, and in a gap.
     */
    private fun checkPixels(simple: Boolean) {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val density = rule.density
        assertEquals(2.75f, density.density, 0f)
        fun px(dp: Float) = with(density) { dp.dp.roundToPx() }
        val least = px(writePanelMin(simple) + 84f)
        val height = androidx.compose.runtime.mutableStateOf(least)
        val st = state().apply { this.simple = simple; openCaptionWrite(this, 1, keyboard = false); playhead = 3.5f }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalBarSpace provides 84.dp) {
            Box(Modifier.fillMaxWidth().height(with(density) { height.value.toDp() }).background(K.Bg)) { CaptionInspector(st) }
        } } }
        rule.waitForIdle()
        // the least height and the pixels over it, then where the sound's row comes and a tall panel
        for (h in (least..least + 4) + px(writePanelMin(simple) + WRITE_SOUND + 84f) + px(644f)) {
            ui { height.value = h; st.playhead = 3.5f; showCaptionInWrite(st, a); st.playhead = 3.5f }
            val text = box("captionTextBox")
            val key = box("captionSetStart")
            val ruler = box("placementStrip").top
            assertEquals("$h: text to keys", 22f, key.top - text.bottom, 0f)
            assertEquals("$h: the keys", 132f, key.height, 0f)
            // 22 under the keys, and the line's 154
            assertEquals("$h: keys to ruler", 176f, ruler - key.bottom, 0f)
            assertEquals("$h: only air", emptyList<String>(), rule.underWritesKeys())
            assertEquals("$h: nothing scrolls", 0f, scrollRange(), 0f)
            assertTrue("$h: the text gives a few pixels at most: ${text.height}", text.height >= px(WRITE_TEXT_MIN) - 4)
            ui { st.playhead = 2f }
            assertEquals("$h: in the open one", text, box("captionTextBox"))
            assertEquals("$h: in the open one", key, box("captionSetStart"))
            assertEquals("$h: in the open one", ruler, box("placementStrip").top, 0f)
            assertEquals("$h: in the open one", 0f, scrollRange(), 0f)
            ui { st.playhead = 6f; showGapInWrite(st) }
            assertEquals("$h: gap to keys", 22f, box("captionSetStart").top - box("captionAddHere").bottom, 0f)
            assertEquals("$h: in a gap", key, box("captionSetStart"))
            assertEquals("$h: in a gap", ruler, box("placementStrip").top, 0f)
            assertEquals("$h: in a gap", 0f, scrollRange(), 0f)
        }
    }

    @Config(qualifiers = "sv-w411dp-h891dp-440dpi")
    @Test fun theGapsAreWholePixelsAt440Dpi() = checkPixels(simple = false)
    @Config(qualifiers = "sv-w411dp-h891dp-440dpi")
    @Test fun theGapsAreWholePixelsAt440DpiInSimpleMode() = checkPixels(simple = true)

    /** The text gets exactly what the rounded parts leave, a few pixels under its least height rather than a scroll. */
    @Test fun theTextTakesTheRoundingAt440Dpi() {
        val density = androidx.compose.ui.unit.Density(2.75f)
        fun text(px: Int) = with(density) {
            writeSizes(px.toDp().value, 84f, head = WRITE_HEAD, track = WRITE_TRACK, density = this).text.dp.roundToPx()
        }
        // 1282 - 501 (strip) - 149 (head) - 121 (track) - 34 - 5 - 132 - 22 - 154
        assertEquals(164, text(1282))
        assertEquals(166, text(1284))
        // too low for that: the least height, and the panel scrolls
        assertEquals(161, text(1200))
        assertEquals(5, with(density) { writeKeysTop().roundToPx() })
        assertEquals(2, with(androidx.compose.ui.unit.Density(1f)) { writeKeysTop().roundToPx() })
    }

    /**
     * The timeline scrolled with the finger, from the open caption into the next: the open one stays marked with its text, and
     * nothing moves or comes instead. A tap on another block opens that one, in the same layout.
     */
    private fun checkScrollAndTap(height: Int, bar: Int, simple: Boolean = false) {
        AppPrefs.setTipSeen(rule.activity, WRITE_TIP)
        val st = panel(state().apply { this.simple = simple; writeMagnet = false; openCaptionWrite(this, 1, keyboard = false); playhead = 2f }, height, bar)
        val parts = listOf("captionTextBox", "captionSetStart", "captionWriteSplit", "captionSetEnd", "placementStrip", "captionLaneHead")
        val before = parts.map { box(it) }
        fun check(what: String, id: Long, text: String) {
            assertEquals("$what: the marked caption", id, st.selectedCaption)
            assertTrue("$what: Write stays", st.captionWriteShown)
            rule.onNodeWithTag("captionText").assertTextEquals(text)
            assertEquals("$what: nothing moves", before, parts.map { box(it) })
        }
        fun checkAir(what: String) = assertEquals("$what: only air", emptyList<String>(), rule.underWritesKeys())
        val line = box("timeline")
        val lane = box("captionLaneHead")
        fun at(sec: Float, y: Float) = Offset(sec * st.timelineZoom.floatValue - st.timelineScroll.floatValue, y - line.top)
        val ruler = (box("placementStrip").top + lane.top) / 2
        fun touch(block: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag("timeline").performTouchInput(block); rule.waitForIdle() }
        fun tapOn(sec: Float) {
            rule.mainClock.advanceTimeBy(1000)
            touch { advanceEventTime(1000); down(at(sec, lane.center.y)); advanceEventTime(30); up() }
        }
        check("before", 1, "Hej på dig")
        touch { down(at(2f, ruler)) }
        for (i in 1..8) {
            touch { moveTo(at(2f + i * 0.25f, ruler)) }
            check("scrolled $i", 1, "Hej på dig")
            checkAir("scrolled $i")
        }
        touch { up() }
        val there = st.playhead
        assertTrue("the playhead stands in the next one: $there", there > b.start && there < b.end)
        check("let go", 1, "Hej på dig")
        checkAir("let go")
        tapOn(4f)
        check("tapped", 2, "Vi ses igen")
        checkAir("tapped")
        assertEquals("the playhead stays in it", there, st.playhead, 0f)
        // (a single word: the line says why it can't be split, as before)
        tapOn(8.5f)
        check("one further on", 3, "Slut")
        assertEquals("the playhead goes into it", 8f, st.playhead, 1e-3f)
        assertEquals("nothing is edited", emptyList<String>(), st.log)
    }

    @Test fun aScrollKeepsTheCaptionAndATapOpensAnother() = checkScrollAndTap(WRITE_PANEL_MIN.toInt() + 84, bar = 84)
    @Test fun aScrollKeepsTheCaptionInSimpleMode() = checkScrollAndTap(writePanelMin(simple = true).toInt() + 84, bar = 84, simple = true)
    @Test fun aScrollKeepsTheCaptionInTheLowPanel() = checkScrollAndTap(309, bar = 0)

    @Test fun theTipHasItsRoomUnderTheKeysAndMovesNothing() {
        AppPrefs.resetTips(rule.activity)
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false); playhead = 2f }, height = WRITE_PANEL_MIN.toInt() + 84, bar = 84)
        val dp = rule.density.density
        val key = box("captionSetStart")
        val ruler = box("placementStrip").top
        val tip = box("captionWriteTip")
        assertEquals(8f, (tip.top - key.bottom) / dp, 0.4f)
        assertEquals("whole, not cut", 48f, tip.height / dp, 0.4f)
        assertEquals(8f, (ruler - tip.bottom) / dp, 0.4f)
        assertEquals(0f, scrollRange(), 0f)
        assertTrue("seen by the check for air", rule.underWritesKeys().isNotEmpty())
        // the playhead in another caption: no tip either, and it is there again back in the open one
        ui { st.playhead = 3.5f }
        assertEquals(emptyList<String>(), rule.underWritesKeys())
        assertEquals(key, box("captionSetStart"))
        assertEquals(ruler, box("placementStrip").top, 0f)
        ui { st.playhead = 2f }
        assertEquals(tip, box("captionWriteTip"))
        assertEquals(key, box("captionSetStart"))
        assertEquals(ruler, box("placementStrip").top, 0f)
    }

    /** In the advanced mode Write's magnet is the timeline's: one setting. It is as large as a finger, and works over a text being typed. */
    @Test fun theMagnetTurnsSnappingOffAndOnAlsoWhileTyping() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = true); keyboard(true) })
        rule.onNodeWithTag("captionText").assertIsFocused()
        val storyline = st.magnetic
        val magnet = rule.onNodeWithTag("write:magnet")
        magnet.assertIsDisplayed().assertIsOn()
        val size = box("write:magnet")
        assertTrue("$size", size.height >= 48 * rule.density.density - 1 && size.width >= 48 * rule.density.density - 1)
        for (on in listOf(false, true, false)) {
            tap("write:magnet")
            assertEquals(on, st.magnet)
            if (on) magnet.assertIsOn() else magnet.assertIsOff()
            rule.onNodeWithTag("captionText").assertIsFocused()
            assertTrue("Write and what is typed stay", st.captionWriteShown && st.typingInPanel)
            assertEquals("the marked track stays", 10L, st.captionTrack)
        }
        ui { st.magnet = true }
        magnet.assertIsOn()
        assertEquals("the magnetic timeline is something else", storyline, st.magnetic)
    }

    /** Simple mode's Write has the magnet too, its own: neither the simple timeline nor the advanced mode's choice follows. */
    @Test fun simpleModesMagnetIsWritesAlone() {
        val st = panel(state().apply { simple = true; openCaptionWrite(this, 1, keyboard = true); keyboard(true) })
        val magnet = rule.onNodeWithTag("write:magnet")
        magnet.assertIsDisplayed().assertIsOn()
        tap("write:magnet")
        magnet.assertIsOff()
        rule.onNodeWithTag("captionText").assertIsFocused()
        assertFalse(st.writeMagnet)
        assertTrue("the simple timeline snaps all the same", st.magnet && st.magnetic)
        ui { st.keyboard(false) }
        magnet.assertIsDisplayed().assertIsOff()
        ui { st.switchMode(false) }
        magnet.assertIsOn()
        assertTrue("the advanced choice is untouched", st.magnet)
        tap("write:magnet")
        assertFalse("there it is the timeline's", st.magnet)
        ui { st.switchMode(true); st.writeMagnet = true }
        magnet.assertIsOn()
        ui { st.switchMode(false) }
        magnet.assertIsOff()
    }

    /** The corner beside the ruler: Write has its magnet there, never the old settings icon; the other panels as they were. */
    @Test fun onlyWriteHasTheMagnetInTheCorner() {
        val st = state()
        val shown = androidx.compose.runtime.mutableStateOf(Placement(st, PanelTask.CAPTION, captionTrack = 10, flushCaption = {}))
        rule.setContent { KlippTheme { Box(Modifier.height(200.dp)) { PlacementHeaders(shown.value, 56.dp, 28.dp, 60.dp, emptyList(), null) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("placementCorner").assertDoesNotExist()
        assertEquals("the corner keeps its room", 28f, box("captionLaneHead").top / rule.density.density, 0.4f)
        for (task in listOf(PanelTask.CAPTION, PanelTask.TITLE, PanelTask.SOUND, PanelTask.VOICE)) {
            ui { shown.value = Placement(st, task) }
            rule.onNodeWithTag("placementCorner").assertExists()
            rule.onNodeWithTag("write:magnet").assertDoesNotExist()
        }
    }

    @Test fun shortWidePanelKeepsTheTrackAndKeysAboveTheRuler() {
        assertFalse(compactWrite(384f, 309f))
        assertFalse(compactWrite(384f, 309f, scale = 2f))
        assertTrue(compactWrite(360f, 349f))
        assertTrue(compactWrite(440f, 357f, simple = true))
        assertFalse(compactWrite(440f, 358f, simple = true))
        assertTrue(compactWrite(440f, 309f, scale = 1.3f))
        assertFalse(compactWrite(440f, 309f, scale = 1.31f))
        assertTrue(compactWrite(385f, 309f))
        assertTrue(compactWrite(440f, 381f))
        assertFalse(compactWrite(440f, 382f))
        assertEquals(45f, compactGround(309f), 0f)
        assertEquals(48f, compactGround(381f), 0f)
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) }, height = 309)
        rule.onNodeWithTag("capTrackPicker").assertIsDisplayed()
        val key = rule.onNodeWithTag("captionSetStart").fetchSemanticsNode().boundsInRoot
        val ruler = rule.onNodeWithTag("placementStrip").fetchSemanticsNode().boundsInRoot
        assertTrue(key.bottom <= ruler.top)
        assertTrue(key.height >= 48f * rule.density.density - 1f)
        ui { st.playhead = 3.5f }
        tap("captionWriteMore")
        // the playhead in another caption: the menu is the open one's alone, with no way to the other and no reason instead
        val rows = rule.onAllNodes(hasClickAction() and hasAnySibling(hasTestTag("captionMenuEdit"))).fetchSemanticsNodes().map { it.config.getOrNull(SemanticsProperties.TestTag) }
        assertEquals(setOf("captionMenuSplit", "captionMergePrevious", "captionMerge", "captionSwap", "captionDuplicate", "captionWriteDelete", "captionWriteHelp"), rows.toSet())
        val why = Str.t(R.string.captionui_edge_after_end)
        rule.onNodeWithText(why).assertDoesNotExist()
        assertEquals(1L, st.selectedCaption)
        // in the gap the reason is there as before
        ui { st.playhead = 6f }
        rule.onNodeWithText(why).assertExists()
    }

    @Config(qualifiers = "sv-w360dp-h760dp-xxhdpi")
    @Test fun shorterPortraitKeepsBothTheTrackAndDockWithoutScrolling() {
        val st = panel(state().apply { openCaptionWrite(this, 1, keyboard = false) }, height = 349 + 84, bar = 84)
        fun checkPanel() {
            val scroll = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and hasAnyDescendant(hasTestTag("captionSetStart")))
            assertEquals(0f, scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].maxValue(), 0f)
            rule.onNodeWithTag("capTrackPicker").assertIsDisplayed()
            rule.onNodeWithTag("captionSetStart").assertIsDisplayed()
            rule.onNodeWithTag("captionWriteTip").assertDoesNotExist()
        }
        checkPanel()
        ui { st.playhead = 6f; showGapInWrite(st) }
        checkPanel()
    }

    @Test fun renameStaysBoundToOriginalTrackAndIgnoresStaleCallbacks() {
        for (fromList in listOf(false, true)) {
            val st = state()
            val w = st.captionWrite
            w.showProject(st, "one")
            val old = CaptionRename(w.project, 11, "Engelska", fromList)
            val draft = CaptionRename(w.project, 10, "Tal", fromList)
            w.rename = draft
            val edited = androidx.compose.ui.text.input.TextFieldValue("Svensk text", androidx.compose.ui.text.TextRange(3))
            draft.field.value = edited
            st.keyboard(true)
            st.editingCaption = false
            w.showProject(st, "one")
            old.save(w, st.props as Backend, "Fel")
            assertEquals(edited, w.rename?.field?.value)
            assertEquals(fromList, w.rename?.fromList)
            assertTrue(st.log.isEmpty())
            draft.save(w, st.props as Backend, edited.text)
            draft.save(w, st.props as Backend, "Fel")
            assertEquals(listOf("rename 10 Svensk text"), st.log)
            assertNull(w.rename)
        }
    }

    @Test fun changingProjectsCancelsRenameEvenWhenTrackIdsMatch() {
        val st = state()
        st.captionWrite.showProject(st, "one")
        st.captionWrite.rename = CaptionRename("one", 10L, "draft")
        st.captionWrite.showProject(st, "two")
        assertNull(st.captionWrite.rename)
        assertTrue(st.log.isEmpty())
    }

    private enum class Change { NONE, PROJECT, BACKEND }

    private fun switchContext(st: EditorState, change: Change) {
        when (change) {
            Change.NONE -> Unit
            Change.PROJECT -> {
                st.captionWrite.showProject(st, "B")
                st.captionWrite.showProject(st, "A")
                openCaptionWrite(st, 1, keyboard = false)
            }
            Change.BACKEND -> st.props = Backend(st)
        }
    }

    private fun delayed(): Pair<EditorState, Backend> {
        val st = state()
        val backend = st.props as Backend
        backend.delay = true
        st.captionWrite.showProject(st, "A")
        return st to backend
    }

    private fun split(change: Change) {
        val (st, old) = delayed()
        openCaptionWrite(st, 1, keyboard = false)
        st.playhead = 2f
        splitInWrite(st, old, a, 2f)
        switchContext(st, change)
        st.playhead = 2f
        st.captions = listOf(other, a.copy(end = 2f), b, c)
        old.waiting.single().invoke()
        assertEquals(if (change == Change.NONE) 1.96f else 2f, st.playhead, 1e-5f)
    }

    private fun refusedMerge(change: Change) {
        val (st, old) = delayed()
        old.refuse = true
        openCaptionWrite(st, 2, keyboard = false)
        st.playhead = 4f
        mergeInWrite(st, old, a, b)
        switchContext(st, change)
        st.playhead = 4f
        old.waiting.single().invoke()
        assertEquals(if (change == Change.NONE) 2L else 1L, st.selectedCaption)
        assertEquals(4f, st.playhead, 0f)
    }

    @Test fun delayedSplitFinishes() = split(Change.NONE)
    @Test fun delayedSplitIgnoresNewVisit() = split(Change.PROJECT)
    @Test fun delayedSplitIgnoresNewBackend() = split(Change.BACKEND)
    @Test fun delayedRefusalRestoresSelection() = refusedMerge(Change.NONE)
    @Test fun delayedRefusalIgnoresNewVisit() = refusedMerge(Change.PROJECT)
    @Test fun delayedRefusalIgnoresNewBackend() = refusedMerge(Change.BACKEND)

    private fun swapReply(
        ok: Boolean,
        expected: Long,
        change: Change = Change.NONE,
        mutate: (EditorState) -> Unit = {},
    ) {
        val st = state()
        val backend = st.props as Backend
        st.captionWrite.showProject(st, "A")
        openCaptionWrite(st, 1, keyboard = false)
        panel(st)

        tap("captionWriteMore")
        choose("captionSwap")
        assertEquals(listOf("swap 1 2"), backend.log)
        assertEquals(1, backend.swapReplies.size)

        ui {
            switchContext(st, change)
            mutate(st)
        }
        val at = st.playhead
        val running = st.playing
        ui { backend.swapReplies.removeAt(0)(ok) }
        if (expected != 2L) {
            assertEquals(at, st.playhead, 0f)
            assertEquals(running, st.playing)
        }
        assertEquals(expected, st.selectedCaption)
    }

    @Test fun swapReplyMovesToTarget() = swapReply(true, 2)
    @Test fun swapRefusalStays() = swapReply(false, 1)
    @Test fun swapReplyAfterBackendChangeStays() = swapReply(true, 1, Change.BACKEND)
    @Test fun swapRefusalAfterBackendChangeStays() = swapReply(false, 1, Change.BACKEND)
    @Test fun swapReplyAfterReturnVisitStays() = swapReply(true, 1, Change.PROJECT)
    @Test fun swapRefusalAfterReturnVisitStays() = swapReply(false, 1, Change.PROJECT)

    @Test fun swapReplyKeepsOtherSelection() =
        swapReply(true, 3) { openCaptionWrite(it, 3, keyboard = false) }

    @Test fun swapReplyWithRemovedTargetStays() =
        swapReply(true, 1) { st -> st.captions = st.captions.filter { it.id != 2L } }

    @Test fun swapReplyWithMovedTargetStays() =
        swapReply(true, 1) { st ->
            st.captions = st.captions.map { if (it.id == 2L) it.copy(track = 11) else it }
        }
    @Test fun swapReplyWithRetimedTargetStays() =
        swapReply(true, 1) { st ->
            st.captions = st.captions.map { if (it.id == 2L) it.copy(end = 6f) else it }
        }

    @Test fun swapReplyKeepsNewerSeek() = swapReply(true, 1) { it.playhead = 6f }
    @Test fun swapReplyDoesNotStopPlayback() = swapReply(true, 1) { it.playing = true }
}
