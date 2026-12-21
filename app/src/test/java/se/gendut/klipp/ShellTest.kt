package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.swipeRight
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The shell: undo and redo stay at the bottom beside the dock, the dock follows what is selected and the page, and the
 * accent colors it all.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ShellTest {
    @get:Rule val rule = createComposeRule()
    private val dir = "build/shots"

    @After fun restore() { K.accent = Accent.LIME }

    private fun app(st: EditorState, ui: AppUi = AppUi()): AppUi {
        rule.setContent { KlippTheme { KlippApp(st, ui) } }
        rule.waitForIdle()
        return ui
    }

    private fun goTo(page: Int) {
        rule.onNodeWithTag("modeTab:$page").performClick()
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
    }

    @Test fun undoAndRedoAreAtTheBottomBesideTheDock() {
        val st = EditorState()
        app(st)
        rule.onRoot().captureRoboImage("$dir/60_skal_inget_valt.png")
        val undo = rule.onNodeWithTag("undoRedo").assertIsDisplayed().getUnclippedBoundsInRoot()
        val dock = rule.onNodeWithTag("dock").assertIsDisplayed().getUnclippedBoundsInRoot()
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        assertTrue("undo is at the bottom of the screen", root.bottom - undo.bottom < 40.dp)
        assertTrue("undo is to the left of the dock", undo.right <= dock.left)
        assertEquals("in the same row", undo.top.value, dock.top.value, 0.5f)
        // an edit can be undone from there
        val before = st.clips.size
        rule.onNodeWithTag("add:media").performClick()
        rule.waitForIdle()
        assertEquals(before + 1, st.clips.size)
        rule.onNodeWithTag("undo").performClick()
        rule.waitForIdle()
        assertEquals(before, st.clips.size)
    }

    @Test fun theDockFollowsWhatIsSelected() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; onCopyToSource = {} }
        app(st)
        rule.onNodeWithTag("addBar").assertExists()
        rule.onNodeWithTag("selectionChip").assertDoesNotExist()
        st.selected = 1L
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/61_skal_klipp_valt.png")
        rule.onNodeWithTag("addBar").assertDoesNotExist()
        // in the order they are used: delete first, then picture, then copy, then the rest
        val order = listOf("ctx:delete", "ctx:picture", "ctx:copy", "ctx:split", "ctx:speed", "ctx:more")
        for (tag in order) rule.onNodeWithTag(tag).assertIsDisplayed()
        val lefts = order.map { rule.onNodeWithTag(it).getUnclippedBoundsInRoot().left }
        assertEquals(lefts.sorted(), lefts)
        // what is selected is named above the dock, and let go of there
        rule.onNodeWithTag("selectionChip").assertIsDisplayed()
        rule.onNodeWithTag("selection:clear").performClick()
        rule.waitForIdle()
        assertNull(st.selected)
        rule.onNodeWithTag("addBar").assertExists()
        // several clips
        st.multi = setOf(1L, 2L)
        rule.waitForIdle()
        rule.onNodeWithTag("multiBar").assertExists()
        rule.onRoot().captureRoboImage("$dir/62_skal_flera_valda.png")
    }

    @Test fun moreDeletesAClipAndClosesTheGapOnTracks() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; onCopyToSource = {} }
        app(st)
        val c = st.clips.first { it.id == 1L }
        val after = st.clips.filter { it.track == c.track && it.start >= c.start + c.length - 1e-3f }.associate { it.id to it.start }
        st.selected = 1L
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:more").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:ripple").assertIsDisplayed().performClick()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
        assertNull(st.clips.firstOrNull { it.id == 1L })
        // what came after it moved up by its length
        for ((id, s0) in after) assertEquals(s0 - c.length, st.clips.first { it.id == id }.start, 0.01f)
    }

    /** The [tags] are all showing, whole inside the dock and wide enough to press, in that order from the left. */
    private fun assertTheDockHolds(tags: List<String>) {
        val dock = rule.onNodeWithTag("dock").assertIsDisplayed().getUnclippedBoundsInRoot()
        val bounds = tags.map { rule.onNodeWithTag(it).assertIsDisplayed().getUnclippedBoundsInRoot() }
        for ((tag, b) in tags.zip(bounds)) {
            assertTrue("$tag is inside the dock", b.left >= dock.left && b.right <= dock.right)
            assertTrue("$tag is wide enough to press (${b.right - b.left})", b.right - b.left >= 40.dp)
        }
        assertEquals(bounds.map { it.left }.sorted(), bounds.map { it.left })
    }

    /** On the narrowest phone the six actions of a clip still share the dock: it never scrolls, and delete comes first. */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
    @Test fun theClipDockOnANarrowPhoneHoldsAllSixActions() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; onCopyToSource = {}; selected = 1L }
        app(st)
        rule.onRoot().captureRoboImage("$dir/69_skal_klipp_valt_smal.png")
        assertTheDockHolds(listOf("ctx:delete", "ctx:picture", "ctx:copy", "ctx:split", "ctx:speed", "ctx:more"))
        // undo and redo keep their place beside it, and what is selected is named above
        val dock = rule.onNodeWithTag("dock").getUnclippedBoundsInRoot()
        val undo = rule.onNodeWithTag("undoRedo").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(undo.right <= dock.left)
        rule.onNodeWithTag("selectionChip").assertIsDisplayed()
        // the cross that lets go of the selection is pressed over 44 dp
        val cross = rule.onNodeWithTag("selection:clear").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(cross.right - cross.left >= 44.dp && cross.bottom - cross.top >= 44.dp)
    }

    /** The other docks there: a sound clip's six, a title's five and several clips' six are all inside the dock. */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
    @Test fun everyDockOnANarrowPhoneKeepsItsActionsInside() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; onCopyToSource = {}; onBeatMarkers = {} }
        app(st)
        st.selected = st.clips.first { it.kind == ClipKind.AUDIO }.id
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/73_docka_ljud_smal.png")
        assertTheDockHolds(listOf("ctx:delete", "ctx:split", "ctx:volume", "ctx:afx", "ctx:speed", "ctx:more"))
        st.selected = st.clips.first { it.kind == ClipKind.TITLE }.id
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/74_docka_titel_smal.png")
        assertTheDockHolds(listOf("ctx:delete", "ctx:editText", "ctx:split", "ctx:label", "ctx:power"))
        rule.onNodeWithTag("ctx:more").assertDoesNotExist()
        st.selected = null
        st.multi = setOf(1L, 2L)
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/75_docka_flera_smal.png")
        assertTheDockHolds(listOf("multi:delete", "multi:ripple", "multi:label", "multi:power", "syncAudio"))
    }

    /** The rows of steps there: Back stays in place while the steps scroll beside it, the current one in view. */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
    @Test fun theStepsOfTheDockOnANarrowPhone() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; onCopyToSource = {}; onSpeedRamp = { _, _ -> }; selected = 1L }
        app(st)
        rule.onNodeWithTag("ctx:speed").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/76_docka_hastighet_smal.png")
        val dock = rule.onNodeWithTag("dock").getUnclippedBoundsInRoot()
        val back = rule.onNodeWithContentDescription("Tillbaka").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(back.left >= dock.left && back.right - back.left >= 44.dp)
        // the clip's own speed shows without scrolling
        rule.onNodeWithText("100%").assertIsDisplayed()
        // ramp is the last one: reached by scrolling
        rule.onNodeWithTag("speed:ramp").performScrollTo().assertIsDisplayed()
        rule.onNodeWithContentDescription("Tillbaka").assertIsDisplayed().performClick()
        rule.waitForIdle()
        // the labels: each is pressed over 44 dp
        rule.onNodeWithTag("ctx:more").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/77_docka_mer_smal.png")
        rule.onNodeWithTag("ctx:label").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/78_docka_etikett_smal.png")
        val none = rule.onNodeWithTag("label:none").assertIsDisplayed().getUnclippedBoundsInRoot()
        assertTrue(none.right - none.left >= 44.dp && none.bottom - none.top >= 44.dp)
        rule.onNodeWithTag("label:${ClipLabel.entries.last().name}").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(ClipLabel.entries.last(), st.clips.first { it.id == 1L }.label)
    }

    /**
     * The picture's sheet there: all its tools in one row across (the last ones scrolled to), undo and redo in its head
     * while the floating bar steps aside, and its choices inside the screen.
     */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
    @Test fun thePictureSheetOnANarrowPhone() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; selected = 1L }
        app(st)
        rule.onNodeWithTag("ctx:picture").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/79_bild_smal.png")
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        val first = rule.onNodeWithTag("propTab:motion").getUnclippedBoundsInRoot()
        for (tab in listOf("crop", "blend", "key", "mask", "stab", "mblur", "fade")) {
            val b = rule.onNodeWithTag("propTab:$tab").getUnclippedBoundsInRoot()
            assertEquals("the tool $tab is in the row", first.top.value, b.top.value, 0.5f)
        }
        rule.onNodeWithTag("undoRedo").assertDoesNotExist()
        rule.onNodeWithTag("sheet:undo").assertIsDisplayed()
        rule.onNodeWithTag("sheet:redo").assertIsDisplayed()
        rule.onNodeWithTag("propMode:graph").assertIsDisplayed()
        for (tab in listOf("crop", "blend", "key", "mask", "stab", "mblur", "fade")) {
            rule.onNodeWithTag("propTab:$tab").performScrollTo().performClick()
            rule.waitForIdle()
            rule.mainClock.advanceTimeBy(600)
            rule.onNodeWithTag("propTab:$tab").assertIsSelected()
            rule.onRoot().captureRoboImage("$dir/79_bild_${tab}_smal.png")
        }
        rule.onNodeWithTag("sheet:done").assertIsDisplayed()
        assertTrue(rule.onNodeWithTag("properties").getUnclippedBoundsInRoot().right <= root.right)
    }

    /** The sound page there, and the add row: titles, captions and the voice-over are added from Edit (no text page). */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
    @Test fun theSoundPageAndTheAddRowOnANarrowPhone() {
        val st = EditorState().apply { props = FakeProps() }
        app(st)
        goTo(2)
        rule.onRoot().captureRoboImage("$dir/80_ljud_smal.png")
        assertTheDockHolds(listOf("audioTab:mixer", "audioTab:loudness"))
        goTo(0)
        rule.onRoot().captureRoboImage("$dir/81_lagg_till_smal.png")
        assertTheDockHolds(listOf("add:media", "add:sound", "add:title", "add:captions", "add:voice"))
        // three modes
        for (i in 0..2) rule.onNodeWithTag("modeTab:$i").assertIsDisplayed()
        rule.onNodeWithTag("modeTab:3").assertDoesNotExist()
    }

    /** Beside the graph (its value scale) a drag scrolls the sheet: only a drag in the graph changes a value. */
    @Test fun aDragBesideTheGraphScrollsTheSheet() {
        val fake = FakeProps().apply {
            // (every picture property animated: all of them in the graph, more than the sheet has room for)
            fun two(a: List<Double>, b: List<Double>) = listOf(UiKf(p.clipStart + 0.5f, 100L, "Linear", a), UiKf(p.clipStart + 2f, 400L, "Linear", b))
            p = p.copy(kf = mapOf("scale" to two(listOf(50.0), listOf(100.0)), "position" to two(listOf(100.0, 100.0), listOf(500.0, 300.0)),
                "rotation" to two(listOf(0.0), listOf(45.0)), "opacity" to two(listOf(100.0), listOf(20.0))))
        }
        val st = EditorState().apply { props = fake; playhead = 3f; selected = 1L }
        app(st)
        rule.onNodeWithTag("ctx:picture").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("propMode:graph").performClick(); rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:position").assertExists()
        // the picture keeps its size in Values and Graph (only the sheet's content changes)
        val inGraph = rule.onNodeWithTag("monitorArea").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("propMode:values").performClick(); rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        assertEquals(inGraph, rule.onNodeWithTag("monitorArea").fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithTag("propMode:graph").performClick(); rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        // (every property: Blend's opacity too, by its own name)
        rule.onNodeWithTag("lane:opacity").assertExists()
        fun top() = rule.onNodeWithTag("kfgraphview:position").fetchSemanticsNode().boundsInRoot.top
        val n = fake.log.size
        // dragged up, then down: the sheet's list follows (it scrolls at least one way – the other may be at its end)
        val tops = mutableListOf(top())
        for (down in listOf(false, true)) {
            // (in the black left of the value scale's numbers – the numbers themselves zoom the values)
            rule.onNodeWithTag("kfgraphscale:position").performTouchInput {
                val (a, b) = if (down) height * 0.1f to height * 0.1f + 300f else height * 0.9f to height * 0.9f - 300f
                down(Offset(10f * density, a))
                for (i in 1..20) moveTo(Offset(10f * density, a + (b - a) * i / 20f))
                up()
            }
            rule.waitForIdle()
            tops += top()
        }
        assertTrue("the sheet scrolled: $tops", tops[1] < tops[0] - 5f || tops[2] > tops[1] + 5f)
        assertEquals("no value changed: ${fake.log.drop(n)}", n, fake.log.size)
        // a tap on the open property's name closes its graph, keyframes and all; another opens it
        rule.onNodeWithTag("kfgraph:position").performScrollTo().performClick()
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:position").assertDoesNotExist()
        rule.onNodeWithTag("kfgraph:position").performClick()
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:position").assertExists()
        // a tap on another property's lane chooses it (its curve opens) and puts the playhead there
        rule.onNodeWithTag("lane:rotation").performScrollTo().performTouchInput { click(Offset(width * 0.9f, height / 2f)) }
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        rule.onNodeWithTag("kfgraphview:rotation").assertExists()
        rule.onNodeWithTag("kfgraphview:position").assertDoesNotExist()
        assertTrue("the playhead moved: ${st.playhead}", kotlin.math.abs(st.playhead - 3f) > 0.05f)
    }

    @Test fun thePictureSheetHasItsToolsInARowAndUndoInItsHead() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; selected = 1L }
        app(st)
        rule.onNodeWithTag("ctx:picture").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/63_skal_bild.png")
        rule.onNodeWithTag("properties").assertIsDisplayed()
        rule.onNodeWithTag("sheet:title").assertTextEquals("Bild")
        // the tools side by side in a row
        val a = rule.onNodeWithTag("propTab:motion").getUnclippedBoundsInRoot()
        val b = rule.onNodeWithTag("propTab:crop").getUnclippedBoundsInRoot()
        assertEquals(a.top.value, b.top.value, 0.5f)
        assertTrue(b.left >= a.right)
        // the dock and the floating undo give way to the sheet; undo and redo are in its head and do the same
        rule.onNodeWithTag("dock").assertDoesNotExist()
        rule.onNodeWithTag("undoRedo").assertDoesNotExist()
        var undone = 0; var redone = 0
        st.recordSide("test", { undone++ }, { redone++ })
        rule.waitForIdle()
        rule.onNodeWithTag("sheet:undo").performClick(); rule.waitForIdle()
        assertEquals(1, undone)
        rule.onNodeWithTag("sheet:redo").performClick(); rule.waitForIdle()
        assertEquals(1, redone)
        // Values and Graph: the graph has the tool's lanes, the values their sliders and the clip's strip
        rule.onNodeWithTag("prop:scale").assertExists()
        rule.onNodeWithTag("propMode:graph").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/63b_skal_bild_graf.png")
        rule.onNodeWithTag("prop:scale").assertDoesNotExist()
        rule.onNodeWithTag("lane:scale").assertExists()
        rule.onNodeWithTag("lane:position").assertExists()
        rule.onNodeWithTag("graph:keyBar").assertIsDisplayed()
        // a tool without curves has no graph: its values show, Graph dimmed in its place (the tabs don't move)
        val toggleAt = rule.onNodeWithTag("propMode:graph").fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("propTab:key").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("propMode:graph").assertIsNotEnabled()
        rule.onNodeWithTag("propMode:values").assertIsSelected()
        assertEquals(toggleAt, rule.onNodeWithTag("propMode:graph").fetchSemanticsNode().boundsInRoot)
        rule.onNodeWithTag("propTab:blend").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("lane:opacity").assertExists()
        rule.onNodeWithTag("propMode:values").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/64_skal_bild_blandning.png")
        rule.onNodeWithTag("sheet:done").performClick()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1000)
        assertEquals(false, st.inspecting)
        rule.onNodeWithTag("dock").assertExists()
        rule.onNodeWithTag("undoRedo").assertIsDisplayed()
    }

    /** Sideways the floating bar is under the picture, beside the sheet: undo stays there, the sheet's head has none. */
    @Config(sdk = [35], qualifiers = "sv-w800dp-h360dp-land-xxhdpi")
    @Test fun sidewaysThePictureSheetLeavesUndoUnderThePicture() {
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; selected = 1L }
        app(st)
        rule.onNodeWithTag("ctx:picture").performClick()
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(600)
        rule.onRoot().captureRoboImage("$dir/63c_skal_bild_liggande.png")
        rule.onNodeWithTag("undoRedo").assertIsDisplayed()
        rule.onNodeWithTag("sheet:undo").assertDoesNotExist()
        rule.onNodeWithTag("sheet:done").assertIsDisplayed()
        // the edit page's row of tools steps aside: the sheet goes up to the top
        rule.onNodeWithTag("appSettings").assertIsNotDisplayed()
        // the sheet lies on the right, over the timeline
        val sheet = rule.onNodeWithTag("properties").getUnclippedBoundsInRoot()
        val monitor = rule.onNodeWithTag("monitorArea").getUnclippedBoundsInRoot()
        assertTrue(sheet.left >= monitor.right)
    }

    /**
     * A portrait project's picture leaves room beside it for the transport (the clip sheet moves it there): on a 360 dp
     * phone a 9:16 picture as high as the grown monitor leaves 89 dp a side; a 4:5 one too little, so it stays put.
     */
    @Test fun theTransportFitsBesideATallPictureOnly() {
        val w = 344.dp; val h = 296.dp
        assertEquals(88.75f, sideRoom(w, h, 9f / 16f).value, 0.01f)
        assertTrue(sideRoom(w, h, 9f / 16f) >= SIDE_TRANSPORT_MIN)
        assertTrue(sideRoom(w, h, 4f / 5f) < SIDE_TRANSPORT_MIN)
        assertEquals(0f, sideRoom(w, h, 16f / 9f).value, 0f)
    }

    @Test fun aSelectedTransitionHasACardAndItsOwnDock() {
        val fake = FakeProps()
        val st = EditorState().apply {
            props = fake; playhead = 8f
            transitions = listOf(UiTransition(7L, 0, 7.5f, 8.5f, cut = 8f, effect = "whip", from = 1L, to = 2L))
            selectedTransition = 7L
        }
        app(st)
        rule.onRoot().captureRoboImage("$dir/65_skal_overgang.png")
        rule.onNodeWithTag("transitionCard").assertIsDisplayed()
        for (tag in listOf("transition:whip", "prop:transition:length", "transition:remove", "transition:done")) rule.onNodeWithTag(tag).assertExists()
        rule.onNodeWithTag("transition:done").performClick()
        rule.waitForIdle()
        assertNull(st.selectedTransition)
        rule.onNodeWithTag("addBar").assertExists()
    }

    /** The transition's motion blur dragged is one undo step back to where it was (Undo went past it to the edit before). */
    @Test fun aTransitionsBlurIsAnUndoStep() {
        se.gendut.klipp.engine.TransitionLooks.blur.clear()
        val st = EditorState().apply {
            props = FakeProps(); playhead = 8f
            transitions = listOf(UiTransition(7L, 0, 7.5f, 8.5f, cut = 8f, effect = "whip", from = 1L, to = 2L))
            selectedTransition = 7L
        }
        app(st)
        val undo0 = st.undoCount
        rule.onNodeWithTag("prop:transition:blur").performTouchInput { swipeRight(startX = centerX, endX = right - 2f) }
        rule.waitForIdle()
        val now = se.gendut.klipp.engine.TransitionLooks.blurOf(1L, 2L)
        assertTrue("dragged up: $now", now > 1.2f)
        assertEquals(undo0 + 1, st.undoCount)
        assertTrue(st.undo())
        assertEquals(1f, se.gendut.klipp.engine.TransitionLooks.blurOf(1L, 2L), 1e-4f)
        assertTrue(st.redo())
        assertEquals(now, se.gendut.klipp.engine.TransitionLooks.blurOf(1L, 2L), 1e-4f)
        se.gendut.klipp.engine.TransitionLooks.blur.clear()
    }

    /** Between two sounds: a crossfade with a length – no picture types, no direction, nothing to pre-render. */
    @Test fun aCrossfadeBetweenSoundsHasOnlyItsLength() {
        val st = EditorState().apply {
            props = FakeProps(); playhead = 8f
            transitions = listOf(UiTransition(8L, 3, 7.5f, 8.5f, cut = 8f, effect = "constant_power", from = 1L, to = 2L))
            selectedTransition = 8L
        }
        app(st)
        rule.onRoot().captureRoboImage("$dir/65_skal_overtoning_ljud.png")
        rule.onNodeWithTag("transitionCard").assertIsDisplayed()
        rule.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.app_crossfade)).assertIsDisplayed()
        for (tag in listOf("prop:transition:length", "transition:remove", "transition:done")) rule.onNodeWithTag(tag).assertExists()
        for (tag in listOf("transition:cross_dissolve", "transition:whip", "transition:reverse", "prop:transition:blur", "transition:render")) rule.onNodeWithTag(tag).assertDoesNotExist()
    }

    @Test fun theSoundAndTextPagesHaveTheirTabsInTheDock() {
        val st = EditorState().apply { props = FakeProps() }
        app(st)
        goTo(2)
        rule.onRoot().captureRoboImage("$dir/66_skal_ljud.png")
        // the tabs are in the dock only (not also in the page)
        assertEquals(1, rule.onAllNodesWithTag("audioTab:loudness").fetchSemanticsNodes().size)
        rule.onNodeWithTag("audioTab:loudness").performClick()
        rule.waitForIdle()
        assertEquals(1, st.audioTab)
        rule.onNodeWithTag("undoRedo").assertIsDisplayed()
        // the color page has its tools in the page: no dock, undo stays
        goTo(1)
        rule.onRoot().captureRoboImage("$dir/68_skal_farg.png")
        rule.onNodeWithTag("dock").assertDoesNotExist()
        rule.onNodeWithTag("undoRedo").assertIsDisplayed()
    }

    @Test fun anotherAccentColorsTheShell() {
        K.accent = Accent.BLUE
        val st = EditorState().apply { props = FakeProps(); playhead = 3f; selected = 1L }
        app(st)
        rule.onRoot().captureRoboImage("$dir/69_skal_bla.png")
        rule.onNodeWithTag("ctx:picture").performClick()
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/70_skal_bla_bild.png")
    }

    @Test fun theLoopButtonSitsInTheTransportAndTurnsLoopOnAndOff() {
        val st = EditorState()
        app(st)
        assertTrue(!st.loop)
        rule.onNodeWithTag("loop").assertIsDisplayed().performClick(); rule.waitForIdle()
        assertTrue(st.loop)
        rule.onNodeWithTag("loop").performClick(); rule.waitForIdle()
        assertTrue(!st.loop)
        // the loop and the frame steps share their room: none is squeezed (the last one was 10 dp wide on a phone)
        val widths = listOf(rule.onNodeWithTag("loop"), rule.onNodeWithContentDescription("Föregående bildruta"), rule.onNodeWithContentDescription("Nästa bildruta"))
            .map { it.getUnclippedBoundsInRoot().let { b -> (b.right - b.left).value } }
        assertTrue("$widths", widths.all { it >= 28f } && widths.max() - widths.min() < 2f)
    }
}
