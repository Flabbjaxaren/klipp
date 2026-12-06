package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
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
 * F68 step 6 A: a gesture that set a live value must end it – saved (let go with a change) or called off (let go where
 * it began, or the control left the screen mid-drag). A drag left open stays an override in the continuous mix.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class LiveGestureTest {
    @get:Rule val rule = createComposeRule()

    /** A slider dragged away and back to where it began, then let go: nothing is saved, the drag is called off. */
    @Test fun aSliderLetGoWhereItBeganCallsTheDragOff() {
        val live = ArrayList<Float>(); var cancels = 0; val commits = ArrayList<Float>()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            PropSlider("Level", 0f, -1f, 1f, 0f, { "%.2f".format(it) }, "t", onLive = { live += it }, lane = false,
                onCancel = { cancels++ }) { commits += it }
        } } }
        rule.waitForIdle()
        rule.onNodeWithTag("prop:t").performTouchInput {
            down(center)
            for (i in 1..6) moveTo(Offset(center.x + width * 0.05f * i, center.y))
            for (i in 5 downTo 0) moveTo(Offset(center.x + width * 0.05f * i, center.y))
            up()
        }
        rule.waitForIdle()
        assertTrue("it was dragged live: $live", live.any { it > 0.1f })
        assertEquals("nothing saved", emptyList<Float>(), commits)
        assertEquals("the drag called off", 1, cancels)
    }

    /** A slider dragged and let go elsewhere: saved, not called off. */
    @Test fun aSliderLetGoElsewhereSavesIt() {
        var cancels = 0; val commits = ArrayList<Float>()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            PropSlider("Level", 0f, -1f, 1f, 0f, { "%.2f".format(it) }, "t", lane = false, onCancel = { cancels++ }) { commits += it }
        } } }
        rule.waitForIdle()
        rule.onNodeWithTag("prop:t").performTouchInput {
            down(center)
            for (i in 1..6) moveTo(Offset(center.x + width * 0.05f * i, center.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, commits.size)
        assertEquals(0, cancels)
    }

    /** The EQ graph leaves the screen mid-drag of a band: the drag ends (saved or called off) – it never stays open. */
    @Test fun anEqGraphLeavingMidDragEndsTheDrag() {
        val params = mapOf("mid_freq" to 1000.0, "mid_gain" to 0.0, "mid_on" to 1.0, "mid_q" to 1.0)
        val live = HashMap<String, Double>(); val cancels = HashMap<String, Double>(); var commits = 0
        var shown by mutableStateOf(true)
        rule.setContent { KlippTheme { Column(Modifier.fillMaxSize()) {
            if (shown) EqGraph("parametric_eq", params, { k, v -> live[k] = v }, { commits++ }) { k, v -> cancels[k] = v }
        } } }
        rule.waitForIdle()
        dragMidBand()
        assertTrue("dragged live: $live", (live["mid_gain"] ?: 0.0) > 1.0)
        shown = false
        rule.waitForIdle()
        assertTrue("ended: commits $commits, called off $cancels", commits == 1 || cancels.isNotEmpty())
    }

    /**
     * The gesture itself is stopped mid-drag (its input restarted – the graph shows another effect): no release comes,
     * so the dragged values are called off to their saved values. (Before: neither saved nor called off – the drag stayed.)
     */
    @Test fun anEqGraphGestureStoppedMidDragCallsItsValuesOff() {
        val params = mapOf("mid_freq" to 1000.0, "mid_gain" to 0.0, "mid_on" to 1.0, "mid_q" to 1.0)
        val live = HashMap<String, Double>(); val cancels = HashMap<String, Double>(); var commits = 0
        var fx by mutableStateOf("parametric_eq")
        rule.setContent { KlippTheme { Column(Modifier.fillMaxSize()) {
            EqGraph(fx, params, { k, v -> live[k] = v }, { commits++ }) { k, v -> cancels[k] = v }
        } } }
        rule.waitForIdle()
        dragMidBand()
        assertTrue("dragged live: $live", (live["mid_gain"] ?: 0.0) > 1.0)
        fx = "parametric_eq "             // (its input keyed on the effect: restarted)
        rule.waitForIdle()
        assertEquals("nothing saved", 0, commits)
        assertEquals("called off to the saved values", 0.0, cancels["mid_gain"]!!, 1e-9)
        assertEquals(1000.0, cancels["mid_freq"]!!, 1e-9)
    }

    private fun dragMidBand() {
        rule.onNodeWithTag("eqCanvas").performTouchInput {
            val g = EqGeom(width.toFloat(), height.toFloat())
            val at = Offset(g.x(1000.0), g.y(0.0))
            down(at)
            for (i in 1..6) moveTo(Offset(at.x, at.y - height * 0.04f * i))
        }
        rule.waitForIdle()
    }
}
