package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The sound effects' graphs: a drag the system takes away (ACTION_CANCEL) is undone – nothing saved, every value heard
 * during it called off to its saved one. And the sound library's preview stops when the app is out of sight.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class SoundGestureCancelTest {
    @get:Rule val rule = createComposeRule()

    private val live = HashMap<String, Double>()
    private val cancels = HashMap<String, Double>()
    private val commits = ArrayList<Map<String, Double>>()

    private fun eq() {
        val params = mapOf("mid_freq" to 1000.0, "mid_gain" to 0.0, "mid_on" to 1.0, "mid_q" to 2.0)
        rule.setContent { KlippTheme { Column(Modifier.fillMaxSize()) {
            EqGraph("parametric_eq", params, { k, v -> live[k] = v }, { commits += it }) { k, v -> cancels[k] = v }
        } } }
        rule.waitForIdle()
    }

    private fun dragBand(end: androidx.compose.ui.test.TouchInjectionScope.() -> Unit) {
        rule.onNodeWithTag("eqCanvas").performTouchInput {
            val g = EqGeom(width.toFloat(), height.toFloat())
            val at = Offset(g.x(1000.0), g.y(0.0))
            down(at)
            for (i in 1..6) moveTo(Offset(at.x, at.y - height * 0.04f * i))
            end()
        }
        rule.waitForIdle()
    }

    @Test fun aCancelledBandDragIsNotSaved() {
        eq()
        dragBand { cancel() }
        assertTrue("heard meanwhile: $live", (live["mid_gain"] ?: 0.0) > 1.0)
        assertEquals("nothing saved", emptyList<Map<String, Double>>(), commits)
        assertEquals("called off to the saved level", 0.0, cancels["mid_gain"]!!, 1e-9)
        assertEquals("and frequency", 1000.0, cancels["mid_freq"]!!, 1e-9)
        // (the handle is back at 0 dB: it is grabbed there again, and a real release is saved)
        cancels.clear()
        dragBand { up() }
        assertEquals(1, commits.size)
        assertTrue(commits[0].getValue("mid_gain") > 1.0)
        assertTrue("nothing called off: $cancels", cancels.isEmpty())
    }

    @Test fun aCancelledWidthDragGoesBack() {
        eq()
        rule.onNodeWithTag("prop:eqQ_mid").performTouchInput {
            down(Offset(width * 0.2f, height / 2f))
            for (i in 1..6) moveTo(Offset(width * (0.2f + 0.1f * i), height / 2f))
            cancel()
        }
        rule.waitForIdle()
        assertTrue("heard meanwhile: $live", (live["mid_q"] ?: 0.0) > 3.0)
        assertEquals("nothing saved", emptyList<Map<String, Double>>(), commits)
        assertEquals("called off to the saved width", 2.0, cancels["mid_q"]!!, 1e-6)
    }

    @Test fun aCancelledThresholdDragIsNotSaved() {
        rule.setContent { KlippTheme { Column(Modifier.fillMaxSize()) {
            CompGraph("dynamics_rack", emptyMap(), { k, v -> live[k] = v }, { commits += it }) { k, v -> cancels[k] = v }
        } } }
        rule.waitForIdle()
        fun dragKnee(end: androidx.compose.ui.test.TouchInjectionScope.() -> Unit) {
            rule.onNodeWithTag("compCanvas").performTouchInput {
                val g = CompGeom(width.toFloat(), height.toFloat())
                val at = Offset(g.x(-20.0), g.y(-20.0))
                down(at)
                for (i in 1..6) moveTo(Offset(at.x - width * 0.04f * i, at.y))
                end()
            }
            rule.waitForIdle()
        }
        dragKnee { cancel() }
        assertTrue("heard meanwhile: $live", (live["comp_threshold"] ?: 0.0) < -25.0)
        assertEquals("nothing saved", emptyList<Map<String, Double>>(), commits)
        assertEquals("called off to the saved threshold", -20.0, cancels["comp_threshold"]!!, 1e-9)
        // (the knee is back: grabbed there again, and a real release is saved)
        dragKnee { up() }
        assertEquals(1, commits.size)
    }

    @Test fun thePreviewStopsWhenTheAppIsHidden() {
        val owner = object : LifecycleOwner {
            val registry = LifecycleRegistry(this)
            override val lifecycle: Lifecycle get() = registry
        }
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.RESUMED }
        var stops = 0
        rule.setContent { CompositionLocalProvider(LocalLifecycleOwner provides owner) { StopWhenHidden { stops++ } } }
        rule.waitForIdle()
        assertEquals("in view: it plays", 0, stops)
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.STARTED }
        rule.waitForIdle()
        assertEquals("a dialog over it: it plays on", 0, stops)
        rule.runOnUiThread { owner.registry.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        assertEquals("out of sight: stopped", 1, stops)
    }
}
