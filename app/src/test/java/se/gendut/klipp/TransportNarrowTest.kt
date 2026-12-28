package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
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
 * The transport row in less than 320 dp: a 640×320 dp phone on its side has it under the picture, about 288 dp wide, and
 * the time was cut there. The time is whole now, the edit buttons keep their size and play gives way only in very little
 * room; from 320 dp the row is as it was.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w640dp-h320dp-xhdpi")
class TransportNarrowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private var rowW by mutableStateOf(288.dp)
    private val st = EditorState().apply { captions = listOf(UiCaption(1, 0f, 10.5f, "Rad")); playhead = 0f }

    private fun show() = rule.setContent { KlippTheme { Box(Modifier.width(rowW)) { Transport(st) } } }
    private fun at(w: Dp) { rule.runOnIdle { rowW = w }; rule.waitForIdle() }

    private fun tag(t: String): DpRect = rule.onNodeWithTag(t).getUnclippedBoundsInRoot()
    private fun button(id: Int): DpRect = rule.onNodeWithContentDescription(rule.activity.getString(id)).getUnclippedBoundsInRoot()
    private fun near(what: String, want: Dp, got: Dp) = assertEquals(what, want.value, got.value, 1.01f)

    private fun whole(w: Dp, text: String) {
        val out = ArrayList<TextLayoutResult>()
        rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()
            .config[SemanticsActions.GetTextLayoutResult].action!!(out)
        assertFalse("$w: \"$text\" is cut (${out.first().layoutInput.style.fontSize})", out.first().hasVisualOverflow)
    }

    private fun narrowRow() {
        show()
        for (w in listOf(319.dp, 304.dp, 288.dp, 272.dp, 256.dp)) {
            at(w)
            whole(w, formatTc(st.playhead))
            whole(w, rule.activity.getString(R.string.design_of_total, formatTc(st.projectEnd)))
            val steps = listOf(tag("loop"), button(R.string.app_prev_frame), button(R.string.app_next_frame))
            val row = steps + listOf(button(R.string.design_prev_edit), tag("transportPlay"), button(R.string.app_next_edit), tag("timecode"))
            // one row, in order, nothing over anything else and all of it inside
            row.zipWithNext { a, b -> assertTrue("$w: $a before $b", a.right <= b.left + 0.6.dp) }
            for (b in row) near("$w: on the same line", 28.dp, (b.top + b.bottom) / 2)
            assertTrue("$w: inside to the left", row.first().left >= 3.5.dp)
            assertTrue("$w: inside to the right", row.last().right <= w - 3.5.dp)
            // the edits keep their size, play its own down to 288 dp, and the steps are an even share as before
            for (b in listOf(row[3], row[5])) { near("$w: edit", 44.dp, b.width); near("$w: edit", 44.dp, b.height) }
            near("$w: play", if (w >= 288.dp) 64.dp else 64.dp - (288.dp - w) / 2, row[4].width)
            near("$w: play", 48.dp, row[4].height)
            for (b in steps) near("$w: step", (w - 176.dp) / 6, b.width)
        }
    }

    @Test fun theTimeIsWholeInANarrowRow() = narrowRow()

    @Test @Config(fontScale = 2f) fun theTimeIsWholeInANarrowRowWithDoubleText() {
        assertEquals("the text setting reaches the test", 2f, rule.activity.resources.configuration.fontScale, 0.01f)
        narrowRow()
    }

    /** From 320 dp: 8 dp outside, play 64 dp in the middle, 4 dp to the edits, and the rest shared evenly. */
    @Test fun theRowIsAsItWasFrom320() {
        show()
        for (w in listOf(320.dp, 360.dp, 411.dp, 600.dp)) {
            at(w)
            val play = tag("transportPlay")
            near("$w: play", 64.dp, play.width)
            near("$w: in the middle", w / 2, (play.left + play.right) / 2)
            near("$w: previous edit", play.left - 4.dp, button(R.string.design_prev_edit).right)
            near("$w: next edit", play.right + 4.dp, button(R.string.app_next_edit).left)
            near("$w: loop", 8.dp, tag("loop").left)
            near("$w: a step", minOf(44.dp, (w - 176.dp) / 6), tag("loop").width)
            near("$w: the time", w - 8.dp, tag("timecode").right)
            whole(w, formatTc(st.playhead))
        }
    }
}
