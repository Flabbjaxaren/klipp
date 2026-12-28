package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The smallest phone the app is made for (320×640 dp) with the text at 2×, as reproduced on an AVD: the timecode in the
 * ordinary transport row and the tips over the timeline were cut. Both shrink to the room now, no smaller on the screen
 * than at the ordinary text size, and a tip that doesn't fit even so is scrolled in its card.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w320dp-h640dp-xxhdpi", fontScale = 2.0f)
class CompactLargeTextTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun layout(m: SemanticsMatcher): TextLayoutResult {
        val node = rule.onNode(m, useUnmergedTree = true).fetchSemanticsNode()
        val out = ArrayList<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!(out)
        return out.first()
    }

    private fun whole(what: String, m: SemanticsMatcher) {
        val l = layout(m)
        assertFalse("$what: cut sideways (${l.layoutInput.style.fontSize})", l.didOverflowWidth)
        assertFalse("$what: cut (${l.layoutInput.style.fontSize})", l.hasVisualOverflow)
    }

    /** The playhead's time and the length in the ordinary row (not Write): whole, as in Write's. */
    @Test fun theTimecodeInTheOrdinaryRowIsWholeWithDoubleText() {
        val st = EditorState().apply { captions = listOf(UiCaption(1, 0f, 10.5f, "Rad")); playhead = 0f }
        assertFalse("the ordinary row, not Write", st.captionWriteShown)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Transport(st) } } }
        rule.waitForIdle()
        assertEquals("the text setting reaches the test", 2f, rule.density.fontScale, 0.01f)
        whole("the playhead", hasText(formatTc(st.playhead)))
        whole("the length", hasText(formatTc(st.projectEnd), substring = true))
        // and the time is inside the screen
        val screen = rule.onNodeWithTag("transportPlay").getUnclippedBoundsInRoot()
        val tc = rule.onNodeWithTag("timecode").getUnclippedBoundsInRoot()
        assertTrue("the timecode right of play", tc.left >= screen.right)
        assertTrue("and inside the screen", tc.right <= 320.dp)
    }

    /** The least sizes: as large on the screen as at 1× with larger text, the caller's own at 1× and below. */
    @Test fun theLeastSizesAreTheOrdinaryOnesOnTheScreen() {
        val large = Density(3f, fontScale = 2f)
        assertEquals(4.25f, timecodeFloor(8.5f, large).value, 0.001f)
        assertEquals(6.5f, tipFloor(large).value, 0.001f)
        for (scale in listOf(1f, 0.85f)) {
            val d = Density(3f, fontScale = scale)
            assertEquals(8.5f, timecodeFloor(8.5f, d).value, 0f)
            assertEquals(TIP_SIZE, tipFloor(d).value, 0f)
        }
    }

    /**
     * Every tip, in a card over a timeline as low as on the AVD (about 130 dp): no line cut, the words no smaller than at
     * the ordinary text size, and the card inside its room.
     */
    @Test fun everyTipIsWholeOverALowTimeline() {
        AppPrefs.resetTips(rule.activity)
        rule.setContent { KlippTheme {
            Box(Modifier.fillMaxWidth().height(130.dp).background(K.Bg).testTag("room")) {
                TipCard(true, Modifier.align(Alignment.BottomCenter).padding(start = 12.dp, end = 12.dp), cutReady = true)
            }
        } }
        rule.waitForIdle()
        val least = tipFloor(rule.density).value
        val next = rule.activity.getString(R.string.tip_next)
        val shown = listOf(TRANSITION_TIP) + TIPS
        val scrolled = ArrayList<String>()
        for ((i, tip) in shown.withIndex()) {
            val key = tip.first
            rule.onNodeWithTag("tip:$key").assertExists()
            val l = layout(SemanticsMatcher.expectValue(androidx.compose.ui.semantics.SemanticsProperties.TestTag, "tipText"))
            assertFalse("$key: a line cut (${l.layoutInput.style.fontSize})", l.hasVisualOverflow)
            assertTrue("$key: no smaller than at 1× (${l.layoutInput.style.fontSize})", l.layoutInput.style.fontSize.value >= least - 0.01f)
            val room = rule.onNodeWithTag("room").getUnclippedBoundsInRoot()
            val card = rule.onNodeWithTag("tip:$key").getUnclippedBoundsInRoot()
            assertTrue("$key: the card inside its room ($card in $room)", card.top >= room.top - 1.dp && card.bottom <= room.bottom + 1.dp)
            // higher than the card's room (the card less its air, 6 dp over and under): all of it can be scrolled to
            val text = rule.onNodeWithTag("tipText", useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertTrue("$key: from its first line ($text in $card)", text.top >= card.top + 6.dp - 1.dp)
            if (text.bottom - text.top > card.bottom - card.top - 12.dp + 1.dp) {
                scrolled += key
                rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollBy) and hasAnyDescendant(hasTestTag("tipText")), useUnmergedTree = true)
                    .performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, 5000f) }
                rule.waitForIdle()
                val end = rule.onNodeWithTag("tipText", useUnmergedTree = true).getUnclippedBoundsInRoot().bottom
                assertTrue("$key: its last line is reached ($end in $card)", end <= card.bottom - 6.dp + 1.dp)
            }
            if (i < shown.lastIndex) { rule.onNodeWithText(next).performClick(); rule.waitForIdle() }
        }
        // (the longest tip doesn't fit even at the least size: without this the scroll could go untested)
        assertTrue("the longest tip is scrolled: $scrolled", "picture" in scrolled)
    }
}
