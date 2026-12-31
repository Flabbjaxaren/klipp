package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Two-finger tap = undo inside the Add sheets too, as on the edit page. The sheets are part of
 * the editor (docked sheets), so the editor's own finger taps reach them.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class SheetFingerTapsTest {
    @get:Rule val rule = createComposeRule()

    private val leftPoint = Offset(-120f, 0f)
    private val rightPoint = Offset(120f, 0f)

    private fun tap(tag: String, fingers: Int) = rule.onNodeWithTag(tag).performTouchInput {
        for (i in 0 until fingers) down(i, center + Offset(i * 120f - 120f, 0f))
        advanceEventTime(60)
        for (i in 0 until fingers) up(i)
    }

    /** Editor with one split made (so there is something to undo) and the given sheet open. */
    private fun openSheet(button: String): EditorState {
        val state = EditorState().apply { props = FakeProps() }  // the Title sheet needs a backend for its properties
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        val before = state.clips.size
        state.split(2L, 10f)  // B-roll (8–13 s) split in two
        rule.waitForIdle()
        assertEquals("the split made a clip", before + 1, state.clips.size)
        state.selected = null
        rule.waitForIdle()
        rule.onNodeWithTag(button).performClick()
        rule.waitForIdle()
        return state
    }

    private fun gesture(block: TouchInjectionScope.() -> Unit) {
        rule.onNodeWithTag("titleSheet").performTouchInput(block)
        rule.waitForIdle()
    }

    private fun TouchInjectionScope.twoDown() { down(0, center + leftPoint); down(1, center + rightPoint) }
    private fun TouchInjectionScope.bothUp() { up(0); up(1) }
    private fun TouchInjectionScope.step(id: Int, base: Offset, d: Offset) {
        updatePointerTo(id, center + base + d)
        move(4L)
    }

    @Test fun twoFingersUndoInsideTheTitleSheet() = inSheet("add:title", "titleSheet")

    @Test fun twoFingersUndoInsideTheCaptionsSheet() = inSheet("add:captions", "captionsSheet")

    private fun inSheet(button: String, sheet: String) {
        val state = openSheet(button)
        val n = state.clips.size
        tap(sheet, 2)
        rule.waitForIdle()
        assertEquals("undone inside the sheet", n - 1, state.clips.size)
        tap(sheet, 3)
        rule.waitForIdle()
        assertEquals("three fingers do nothing", n - 1, state.clips.size)
        rule.onNodeWithTag(sheet).assertExists()
    }

    @Test fun smallDriftBeforeSecondFingerStillUndoes() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            down(0, center + leftPoint)
            step(0, leftPoint, Offset(5f, 0f))
            down(1, center + rightPoint)
            bothUp()
        }
        assertEquals(n - 1, state.clips.size)
    }

    @Test fun twoPixelsInOneStepStillUndoes() = quickStep(2f, true)
    @Test fun threePixelsInOneStepIsNotATap() = quickStep(3f, false)

    private fun quickStep(dx: Float, undo: Boolean) {
        val state = openSheet("add:title")
        val n = state.clips.size
        gesture {
            twoDown()
            step(0, leftPoint, Offset(dx, 0f))
            bothUp()
        }
        assertEquals(if (undo) n - 1 else n, state.clips.size)
    }

    @Test fun jitterWithinToleranceStillUndoes() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            twoDown()
            step(0, leftPoint, Offset(0.5f, 0f))
            step(1, rightPoint, Offset(0f, 0.5f))   // 1.0 px combined
            bothUp()
        }
        assertEquals(n - 1, state.clips.size)
    }

    @Test fun longPressIsNoTap() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture { twoDown(); advanceEventTime(400); bothUp() }
        assertEquals(n, state.clips.size)
    }

    @Test fun cancelIsNoTap() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture { twoDown(); advanceEventTime(60); cancel() }
        assertEquals(n, state.clips.size)
    }

    @Test fun slowPinchInTinyStepsIsNoTap() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            twoDown()
            for (i in 1..50) {
                updatePointerTo(0, center + leftPoint + Offset(-0.7f * i, 0f))
                updatePointerTo(1, center + rightPoint + Offset(0.7f * i, 0f))
                move(4L)
            }
            bothUp()
        }
        assertEquals(n, state.clips.size)
    }

    @Test fun movementThatReturnsIsRemembered() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            twoDown()
            for (i in 1..24) step(0, leftPoint, Offset(1.5f * i, 0f))
            for (i in 23 downTo 0) step(0, leftPoint, Offset(1.5f * i, 0f))
            bothUp()
        }
        assertEquals(n, state.clips.size)
    }

    @Test fun aNewFingerAfterOneLiftedIsAThirdFinger() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            twoDown()
            advanceEventTime(30)
            up(0)
            down(2, center + Offset(0f, 80f))
            advanceEventTime(30)
            up(1); up(2)
        }
        assertEquals(n, state.clips.size)
    }

    @Test fun dragBeforeTheSecondFingerLandsIsNoTap() {
        val state = openSheet("add:title"); val n = state.clips.size
        gesture {
            down(0, center + leftPoint)
            for (i in 1..8) step(0, leftPoint, Offset(5f * i, 0f))
            down(1, center + rightPoint)
            advanceEventTime(30)
            bothUp()
        }
        assertEquals(n, state.clips.size)
    }
}
