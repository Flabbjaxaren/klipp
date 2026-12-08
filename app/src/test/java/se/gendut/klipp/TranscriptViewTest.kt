package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The sequence's transcript is the edit page's other view: a switch in the timeline's row (also on a narrow phone),
 * the same playhead and selection, a header that says which transcript it is, and back to the timeline.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class TranscriptViewTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }

    @Test fun theSwitchKeepsThePlayheadAndSelectionAndBackReturns() {
        val st = EditorState().apply { playhead = 7.5f; selected = 2L }
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    EditorBack(st, of = { st.backState(false, false, false, 0, false) }) {}
                    EditPage(st, Tool.SELECT, {}, Toaster(), transcript = { m -> Box(m.testTag("fakeTranscript")) })
                }
            }
        }
        rule.waitForIdle()
        // on a narrow phone every button of the row is there, inside the screen
        val row = rule.onRoot().getUnclippedBoundsInRoot()
        for (tag in listOf("tool:menu", "view:transcript", "mode:magnet", "mode:link", "marker:add", "modes:menu", "appSettings")) {
            val b = rule.onNodeWithTag(tag).assertIsDisplayed().getUnclippedBoundsInRoot()
            assertTrue("$tag inside", b.left >= row.left && b.right <= row.right)
        }
        rule.onNodeWithTag("view:transcript").performClick()
        rule.waitForIdle()
        assertEquals(EditView.TRANSCRIPT, st.editView)
        rule.onNodeWithTag("fakeTranscript").assertExists()
        rule.onNodeWithText("Transkription · sekvens").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("timeline").fetchSemanticsNodes().size)
        // the playhead and the selection stay
        assertEquals(7.5f, st.playhead, 0f)
        assertEquals(2L, st.selected)
        // back: to the timeline first (the selection still there), then the selection
        back()
        assertEquals(EditView.TIMELINE, st.editView)
        assertEquals(2L, st.selected)
        assertFalse(rule.activity.isFinishing)
        // and the button in the header goes back too
        rule.onNodeWithTag("view:transcript").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("view:timeline").performClick()
        rule.waitForIdle()
        assertEquals(EditView.TIMELINE, st.editView)
    }

    /** The transcript ends above the dock (the floating bar): none of its buttons lie under it. */
    @Test fun theTranscriptEndsAboveTheDock() {
        val st = EditorState().apply { editView = EditView.TRANSCRIPT }
        rule.setContent {
            KlippTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides 84.dp) {
                    Box(Modifier.fillMaxSize().background(K.Bg)) { EditPage(st, Tool.SELECT, {}, Toaster(), transcript = { m -> Box(m.testTag("fakeTranscript")) }) }
                }
            }
        }
        rule.waitForIdle()
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        val t = rule.onNodeWithTag("fakeTranscript").getUnclippedBoundsInRoot()
        assertTrue("ends ${t.bottom} above the bar (${root.bottom} - 84)", t.bottom <= root.bottom - 84.dp + 0.5.dp)
    }

    @Test fun theCutIsSaidBeforeItIsMade() {
        val cut = TranscriptCut(3.0f, 4.52f, listOf("V1", "A1"), 2, true, listOf("V2"), 1)
        rule.setContent { KlippTheme { Column(Modifier.background(K.Bg)) { TranscriptCutInfo(cut) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("tx:cut:range").assertIsDisplayed()
        rule.onNodeWithText("Klipps ur V1, A1: 2 klipp").assertIsDisplayed()
        rule.onNodeWithText("Det som kommer efter flyttas 1,5 s tidigare på de spåren.", substring = false).assertExists()
        rule.onNodeWithText("Ändras inte: V2", substring = true).assertIsDisplayed()
        rule.onNodeWithText("1 undertext ligger i området – dess text ändras inte.").assertIsDisplayed()
    }

    // ---- the words view: room for the text with the monitor open (a phone held upright showed one line of it) ----

    private val text = run {
        val words = (0 until 90).map { k -> se.gendut.klipp.engine.ProjectController.TxWord(k, "ord$k", k * 0.4, k * 0.4 + 0.35) }
        se.gendut.klipp.engine.ProjectController.TxText(words, listOf(0..29, 30..59, 60..89))
    }

    /** The words view in [heightDp] (what is left under the monitor), with the selection kept as the real view keeps it. */
    private fun host(st: EditorState, heightDp: Int, first: Int? = null, last: Int? = null) {
        rule.setContent {
            KlippTheme {
                var anchor by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(first) }
                var end by androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(last) }
                val sel = anchor?.let { a -> val b = end ?: a; minOf(a, b)..maxOf(a, b) }
                Column(Modifier.fillMaxSize().background(K.Bg)) {
                    TranscriptWords(text, st, sel,
                        onWord = { k -> if (anchor == null) anchor = k else end = k }, onDeselect = { anchor = null; end = null },
                        onDelete = {}, onPauses = {}, onFillers = {}, onRedo = {},
                        Modifier.height(heightDp.dp))
                }
            }
        }
        rule.waitForIdle()
    }

    /** The lines of words wholly inside the text area. */
    private fun linesShown(): Int {
        val area = rule.onNodeWithTag("tx:words").getUnclippedBoundsInRoot()
        val m = androidx.compose.ui.test.SemanticsMatcher("a word") { val tag = it.config.getOrElseNullable(androidx.compose.ui.semantics.SemanticsProperties.TestTag) { null }; tag != null && tag.startsWith("tx:w") && tag != "tx:words" }
        return rule.onAllNodes(m).fetchSemanticsNodes().map { it.boundsInRoot }
            .filter { with(rule.density) { it.top >= area.top.toPx() - 0.5f && it.bottom <= area.bottom.toPx() + 0.5f } }
            .map { it.top.toInt() / 4 }.distinct().size
    }

    private fun inView(k: Int): Boolean {
        val area = rule.onNodeWithTag("tx:words").getUnclippedBoundsInRoot()
        val n = rule.onAllNodesWithTag("tx:w$k").fetchSemanticsNodes().firstOrNull() ?: return false
        return with(rule.density) { n.boundsInRoot.top >= area.top.toPx() - 0.5f && n.boundsInRoot.bottom <= area.bottom.toPx() + 0.5f }
    }

    @Test fun withTheMonitorOpenSeveralLinesOfTextShowEvenWithASelection() {
        // 220 dp: what a phone held upright leaves for the text under an open monitor
        host(EditorState().apply { playhead = 0f }, 220)
        val free = linesShown()
        assertTrue("$free lines without a selection", free >= 5)
        // two words tapped: the words between are selected
        rule.onNodeWithTag("tx:w3").performClick(); rule.onNodeWithTag("tx:w6").performClick(); rule.waitForIdle()
        val withSel = linesShown()
        assertTrue("$withSel lines with a selection", withSel >= 4)
        // the selection is one line: what goes and where; all of it when tapped
        rule.onNodeWithTag("tx:sel:summary").assertIsDisplayed()
        assertEquals(0, rule.onAllNodesWithTag("tx:cut").fetchSemanticsNodes().size)
        rule.onNodeWithTag("tx:sel:summary").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("tx:cut").assertExists()
    }

    @Test fun theTextFollowsTheSpokenWordUntilScrolledByHand() {
        val st = EditorState().apply { playhead = 0f }
        host(st, 220)
        assertTrue(inView(0)); assertFalse(inView(80))
        // playing on: word 80 is said – the text is there
        rule.runOnUiThread { st.playhead = 80 * 0.4f + 0.1f }; rule.waitForIdle()
        assertTrue("word 80 in view", inView(80))
        // and back to the start
        rule.runOnUiThread { st.playhead = 5 * 0.4f + 0.1f }; rule.waitForIdle()
        assertTrue("word 5 in view", inView(5))
        // scrolled by hand: the text stays where it was put
        rule.onNodeWithTag("tx:words").performTouchInput { swipeUp() }; rule.waitForIdle()
        rule.runOnUiThread { st.playhead = 6 * 0.4f + 0.1f }; rule.waitForIdle()
        assertFalse("not pulled back while read by hand", inView(6))
        // a word tapped: following again
        val shown = (0 until 90).first { inView(it) }
        rule.onNodeWithTag("tx:w$shown").performClick(); rule.waitForIdle()
        rule.runOnUiThread { st.playhead = 2 * 0.4f + 0.1f }; rule.waitForIdle()
        assertTrue("word 2 in view again", inView(2))
    }

    @Test fun theHintGoesOnceAWordIsTappedAndTheBulbBringsItBack() {
        host(EditorState().apply { playhead = 0f }, 300)
        rule.onNodeWithTag("tx:hint").assertIsDisplayed()
        rule.onNodeWithTag("tx:w2").performClick(); rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag("tx:hint").fetchSemanticsNodes().size)
        // (the tap selected the word: the selection's line stands in for the tools until it is let go)
        rule.onNodeWithTag("tx:deselect").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("tx:help").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("tx:hint").assertIsDisplayed()
        // the tools are one row: the removals are in a menu that says what they do
        rule.onNodeWithTag("tx:remove").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("tx:pauses").assertIsDisplayed()
        rule.onNodeWithText("Pauser (tystnader inom en tagning)", substring = true).assertIsDisplayed()
    }
}
