package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode

/**
 * Hold to compare on the color page: a finger held still on the picture shows it without its grade until it lets go;
 * a tap, a scrub or a pinch doesn't, and nothing is saved.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class HoldToCompareTest {
    @get:Rule val rule = createComposeRule()
    private val holds = ArrayList<Boolean>()

    private fun monitor(st: EditorState) {
        rule.setContent {
            val haptics = rememberHaptics()
            Box(Modifier.size(400.dp, 225.dp).testTag("monitor")
                .monitorTouch(st, enabled = true, haptics = haptics, onTier = {}, onDoubleTap = {}, within = { 0f..10f }, onHold = { holds += it }))
        }
    }

    @Test fun aFingerHeldStillShowsTheOriginalUntilItLetsGo() {
        monitor(EditorState())
        rule.onNodeWithTag("monitor").performTouchInput { down(center); advanceEventTime(900); moveBy(Offset(2f, 0f)); advanceEventTime(300); up() }
        rule.waitForIdle()
        assertEquals(listOf(true, false), holds)
    }

    @Test fun aTapAScrubAndAPinchDont() {
        val st = EditorState()
        monitor(st)
        rule.onNodeWithTag("monitor").performTouchInput { down(center); advanceEventTime(100); up() }
        rule.onNodeWithTag("monitor").performTouchInput { down(center); for (i in 1..10) { advanceEventTime(30); moveBy(Offset(20f, 0f)) }; up() }
        rule.onNodeWithTag("monitor").performTouchInput { down(0, center); advanceEventTime(100); down(1, center + Offset(50f, 0f)); advanceEventTime(900); up(1); up(0) }
        rule.waitForIdle()
        assertEquals(emptyList<Boolean>(), holds)
    }

    @Test fun theGradeIsBackAndNothingIsSaved() {
        val gs = GradeState()
        val graded = ClipGrade(nodes = listOf(GradeNode(1, sat = 0.2f)))
        gs.set(7, graded, record = false)
        gs.holdOriginal(7)
        assertEquals(7L, gs.holding)
        assertEquals(1f, gs.live!!.second.nodes.single().sat, 0f)
        assertEquals(graded, gs.of(7))
        assertEquals("the panels keep the grade", graded, gs.shown(7))
        assertEquals("the picture shows the original", 1f, gs.pictureGrade(7)!!.nodes.single().sat, 0f)
        gs.releaseOriginal()
        assertNull(gs.holding); assertNull(gs.live)
        assertEquals(graded, gs.of(7))
    }
}
