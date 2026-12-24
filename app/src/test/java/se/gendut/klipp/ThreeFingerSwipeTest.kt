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
 * The three-finger swipe between the modes (F0719) when the fingers don't come and go together, and the finger taps when
 * the system takes the gesture away. The window is 360 dp wide, as the OnePlus 12's. (The plain swipe: KlippUiTest.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class ThreeFingerSwipeTest {
    @get:Rule val rule = createComposeRule()

    private fun setUp(): Pair<EditorState, AppUi> {
        val state = EditorState()
        val ui = AppUi()
        rule.setContent { KlippTheme { KlippApp(state, ui) } }
        rule.waitForIdle()
        return state to ui
    }

    /** A slow swipe (too slow to count as a flick) of [across] of the width; finger 1 is lost at step [loseAt] of 60. */
    private fun slowSwipe(from: List<Float>, across: Float, loseAt: Int = -1) = rule.onRoot().performTouchInput {
        val y = height * 0.75f
        val down = from.indices.toMutableList()
        down.forEach { down(it, Offset(width * from[it], y)) }
        for (s in 1..60) {
            if (s == loseAt) { up(1); down.remove(1) }
            down.forEach { updatePointerTo(it, Offset(width * (from[it] + across * s / 60), y)) }
            move(delayMillis = 40)
        }
        down.forEach { up(it) }
    }

    @Test fun aSlowSwipeChangesModeAndBack() {
        val (_, ui) = setUp()
        slowSwipe(listOf(0.6f, 0.7f, 0.8f), -0.45f)
        rule.waitForIdle()
        assertEquals(1f, ui.page.value, 0.01f)
        slowSwipe(listOf(0.2f, 0.3f, 0.4f), 0.45f)
        rule.waitForIdle()
        assertEquals(0f, ui.page.value, 0.01f)
    }

    /** The screen loses one finger early on: the other two carry the swipe through. */
    @Test fun aFingerLostOnTheWayDoesntEndTheSwipe() {
        val (_, ui) = setUp()
        slowSwipe(listOf(0.6f, 0.7f, 0.8f), -0.45f, loseAt = 10)
        rule.waitForIdle()
        assertEquals(1f, ui.page.value, 0.01f)
    }

    /** Two more fingers landing far to the left move the fingers' middle, not the hand. */
    @Test fun moreFingersLandingIsNoSwipe() {
        val (_, ui) = setUp()
        rule.onRoot().performTouchInput {
            val y = height * 0.75f
            listOf(0.8f, 0.85f, 0.9f, 0.1f, 0.15f).forEachIndexed { i, x -> down(i, Offset(width * x, y)); advanceEventTime(30) }
            for (i in 0..4) up(i)
        }
        rule.waitForIdle()
        assertEquals(0f, ui.page.value, 0.01f)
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
