package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A slider whose live value is fed back as its value (color mode: the node is shown live while dragging) must
 * still save on release – otherwise the change looks applied but is never saved or exported.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w400dp-h800dp-xxhdpi")
class PropSliderCommitTest {
    @get:Rule val rule = createComposeRule()

    @Test fun commitsWhenLiveValueFeedsBack() {
        var value by mutableStateOf(1f)
        val commits = mutableListOf<Float>()
        rule.setContent {
            KlippTheme {
                PropSlider("Mättnad", value, 0f, 2f, 1f, { "%.2f".format(it) }, "sat", onLive = { value = it }) { commits += it; value = it }
            }
        }
        rule.onNodeWithTag("prop:sat").performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.5f - 0.045f * i), height / 2f))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, commits.size)
        assertTrue("${commits[0]}", commits[0] < 0.2f)
    }

    /** No snapping to the default: a small change next to it stays; a double tap goes back exactly. */
    @Test fun smallChangesNearTheDefaultStay() {
        var value by mutableStateOf(1f)
        val commits = mutableListOf<Float>()
        rule.setContent {
            KlippTheme {
                PropSlider("Mättnad", value, 0f, 2f, 1f, { "%.2f".format(it) }, "sat", onLive = { value = it }) { commits += it; value = it }
            }
        }
        // from the middle (the default) out past the touch slop, then back to just right of it – inside what used to snap
        rule.onNodeWithTag("prop:sat").performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..6) moveTo(Offset(width * (0.5f + 0.01f * i), height / 2f))
            moveTo(Offset(width * 0.51f, height / 2f))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, commits.size)
        assertEquals(1.02f, commits[0], 0.002f)
        rule.onNodeWithTag("prop:sat").performTouchInput { doubleClick(Offset(width * 0.2f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(1f, commits.last(), 0f)
    }

    /** Title size: the slider reaches the picture's height (at most the engine's 2000), and its lower half is the small sizes (curve 2). */
    @Test fun titleSizeReachesThePictureHeight() {
        assertEquals(1080f, titleSizeMax(1080), 0f)
        assertEquals(2000f, titleSizeMax(2160), 0f) // the engine's top
        assertEquals(400f, titleSizeMax(360), 0f)
        var value by mutableStateOf(194f)
        val commits = mutableListOf<Float>()
        rule.setContent {
            KlippTheme {
                PropSlider("Storlek", value, 8f, titleSizeMax(2160), 194f, { "%.0f px".format(it) }, "size", curve = 2f) { commits += it; value = it }
            }
        }
        // the middle of the track is a quarter of the range, the right end the whole picture height
        rule.onNodeWithTag("prop:size").performTouchInput {
            down(Offset(width * 0.3f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.3f + 0.02f * i), height / 2f))
            up()
        }
        rule.waitForIdle()
        assertEquals(8f + 0.25f * (2000f - 8f), commits.last(), 15f)
        rule.onNodeWithTag("prop:size").performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.5f + 0.06f * i), height / 2f))
            up()
        }
        rule.waitForIdle()
        assertEquals(2000f, commits.last(), 0.5f)
    }

    /** The system takes the gesture mid-drag (ACTION_CANCEL): nothing is saved and the live value is called off. */
    @Test fun aDragTheSystemCancelsIsNotSaved() {
        var value by mutableStateOf(1f)
        val commits = mutableListOf<Float>()
        var cancels = 0
        rule.setContent {
            KlippTheme {
                PropSlider("Mättnad", value, 0f, 2f, 1f, { "%.2f".format(it) }, "sat", onLive = { value = it }, onCancel = { cancels++ }) { commits += it; value = it }
            }
        }
        rule.onNodeWithTag("prop:sat").performTouchInput {
            down(Offset(width * 0.5f, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (0.5f - 0.045f * i), height / 2f))
            cancel()
        }
        rule.waitForIdle()
        assertEquals("saved", 0, commits.size)
        assertEquals(1, cancels)
    }
}
