package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The finger taps anywhere in the editor: two fingers undo; three do nothing at all (many phones keep them for themselves);
 * fingers the system takes away are no tap.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class FingerTapsTest {
    @get:Rule val rule = createComposeRule()

    private fun setUp(): Pair<EditorState, AppUi> {
        val state = EditorState()
        val ui = AppUi()
        rule.setContent { KlippTheme { KlippApp(state, ui) } }
        rule.waitForIdle()
        return state to ui
    }

    /** Three fingers swiped or tapped: the page, the clips and the undo steps stay as they are. */
    @Test fun threeFingersDoNothing() {
        val (state, ui) = setUp()
        val before = state.clips.size
        rule.runOnIdle { state.split(2L, 10f); state.undo() }
        rule.waitForIdle()
        assertEquals(before, state.clips.size)
        rule.onRoot().performTouchInput {
            val y = height * 0.75f
            val xs = listOf(0.6f, 0.7f, 0.8f)
            xs.forEachIndexed { i, x -> down(i, Offset(width * x, y)) }
            for (s in 1..15) { xs.forEachIndexed { i, x -> updatePointerTo(i, Offset(width * (x - 0.45f * s / 15), y)) }; move() }
            for (i in 0..2) up(i)
        }
        rule.waitForIdle()
        assertEquals(0f, ui.page.value, 0.01f)
        rule.onNodeWithTag("timeline").performTouchInput {
            for (i in 0..2) down(i, center + Offset(i * 120f - 120f, 0f))
            advanceEventTime(60)
            for (i in 0..2) up(i)
        }
        rule.waitForIdle()
        assertEquals("not redone, not undone", before, state.clips.size)
        rule.runOnIdle { state.redo() }
        rule.waitForIdle()
        assertEquals("the undone step is still there to redo", before + 1, state.clips.size)
    }

    /** ACTION_CANCEL with two or three fingers down is no tap: nothing is undone, nothing redone. */
    @Test fun fingersTheSystemTakesAreNoTap() {
        val (state, _) = setUp()
        val before = state.clips.size
        rule.runOnIdle { state.split(2L, 10f) }
        rule.waitForIdle()
        val after = state.clips.size
        assertEquals("the split made a clip", before + 1, after)
        cancelledTap(2)
        assertEquals("not undone", after, state.clips.size)
        rule.runOnIdle { state.undo() }
        rule.waitForIdle()
        assertEquals(before, state.clips.size)
        cancelledTap(3)
        assertEquals("not redone", before, state.clips.size)
    }

    private fun cancelledTap(fingers: Int) {
        rule.onNodeWithTag("timeline").performTouchInput {
            for (i in 0 until fingers) down(i, center + Offset(i * 120f - 120f, 0f))
            advanceEventTime(60)
            cancel()
        }
        rule.waitForIdle()
    }
}
