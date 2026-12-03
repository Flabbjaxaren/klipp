package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A docked sheet opens expanded, its handle lowers it to a smaller state (what lies above it is usable), and a release settles on one of the two. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class DockSheetTest {
    @get:Rule val rule = createComposeRule()

    @Test fun itOpensExpandedAndTheHandleLowersIt() {
        var behind = 0
        var dismissed = 0
        rule.setContent {
            KlippTheme {
                // (as in the app: the sheet lies over the editor, beside it in the tree)
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).clickable { behind++ }.testTag("editor"))
                    DockSheet("sheet", { dismissed++ }) { _ -> Box(Modifier.fillMaxWidth().height(100.dp).testTag("inside")) }
                }
            }
        }
        rule.waitForIdle()
        val root = rule.onNodeWithTag("editor").fetchSemanticsNode().boundsInRoot.height
        val high = rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height
        assertEquals("opens expanded", DOCK_HIGH, high / root, 0.02f)
        // the top bar above it still takes taps; a tap on the sheet doesn't reach the editor
        rule.onNodeWithTag("editor").performTouchInput { click(Offset(width / 2f, height * 0.05f)) }
        rule.onNodeWithTag("inside").performClick()
        rule.waitForIdle()
        assertEquals(1, behind)
        // the handle lowers it to the smaller state: then the picture's height is the editor's again
        rule.onNodeWithTag("dockHandle").performClick()
        rule.waitForIdle()
        val low = rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height
        assertEquals("the smaller state", DOCK_LOW, low / root, 0.02f)
        rule.onNodeWithTag("editor").performTouchInput { click(Offset(width / 2f, height * 0.3f)) }
        rule.waitForIdle()
        assertEquals(2, behind)
        // and raises it again
        rule.onNodeWithTag("dockHandle").performClick()
        rule.waitForIdle()
        assertEquals(DOCK_HIGH, rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height / root, 0.02f)
        assertEquals(0, dismissed)
    }

    /** A part whose changes show in the picture (the captions' style): the sheet leaves the picture in view for it. */
    @Test fun theContentCanAskForTheSmallerState() {
        val lowState = androidx.compose.runtime.mutableStateOf(false)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).testTag("editor"))
                    DockSheet("sheet", {}, low = lowState.value) { _ -> Box(Modifier.fillMaxWidth().height(100.dp).testTag("inside")) }
                }
            }
        }
        rule.waitForIdle()
        val root = rule.onNodeWithTag("editor").fetchSemanticsNode().boundsInRoot.height
        fun frac() = rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height / root
        assertEquals(DOCK_HIGH, frac(), 0.02f)
        // the part is chosen: lowered; another part: up again
        lowState.value = true; rule.waitForIdle()
        assertEquals(DOCK_LOW, frac(), 0.02f)
        lowState.value = false; rule.waitForIdle()
        assertEquals(DOCK_HIGH, frac(), 0.02f)
        // raised by hand while the part is shown: it stays up, and stays as it is when the part is left
        lowState.value = true; rule.waitForIdle()
        rule.onNodeWithTag("dockHandle").performClick(); rule.waitForIdle()
        assertEquals(DOCK_HIGH, frac(), 0.02f)
        lowState.value = false; rule.waitForIdle()
        assertEquals(DOCK_HIGH, frac(), 0.02f)
        // lowered by hand: the part coming and going leaves it there
        rule.onNodeWithTag("dockHandle").performClick(); rule.waitForIdle()
        lowState.value = true; rule.waitForIdle(); lowState.value = false; rule.waitForIdle()
        assertEquals(DOCK_LOW, frac(), 0.02f)
    }

    @Test fun aReleaseSettlesOnOneOfTheTwoStates() {
        assertEquals(DOCK_HIGH, dockRestingPlace(0.8f, 0f), 0f)
        assertEquals(DOCK_LOW, dockRestingPlace(0.6f, 0f), 0f)
        // a quick pull down from high up goes all the way, a push up from low down too
        assertEquals(DOCK_LOW, dockRestingPlace(0.85f, -2f), 0f)
        assertEquals(DOCK_HIGH, dockRestingPlace(0.5f, 2f), 0f)
        // past a state (the resisted overshoot): back to it
        assertEquals(DOCK_LOW, dockRestingPlace(0.41f, 0f), 0f)
        assertEquals(DOCK_HIGH, dockRestingPlace(0.92f, 0f), 0f)
    }

    @Test fun pulledDownPastItsSmallerStateItCloses() {
        // just under the smaller state: back to it; further: it closes
        assertFalse(dockCloses(DOCK_LOW - 0.02f, 0f))
        assertTrue(dockCloses(DOCK_LOW - DOCK_CLOSE_PULL - 0.01f, 0f))
        // a fling down from the lower half closes it, from high up it only lowers it
        assertTrue(dockCloses(DOCK_LOW + 0.05f, -2f))
        assertFalse(dockCloses(DOCK_HIGH - 0.02f, -2f))
        assertFalse(dockCloses(DOCK_LOW, 0f))
    }

    @Test fun aLongPullDownClosesItWithoutDone() {
        var dismissed = 0
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).testTag("editor"))
                    DockSheet("sheet", { dismissed++ }) { _ -> Box(Modifier.fillMaxWidth().height(100.dp).testTag("inside")) }
                }
            }
        }
        rule.waitForIdle()
        // from the sheet's top, slowly down to near the bottom of the screen
        rule.onNodeWithTag("sheet").performTouchInput {
            val from = Offset(width / 2f, 40f)
            down(from)
            for (i in 1..30) moveTo(Offset(from.x, from.y + height * 0.85f * i / 30))
            up()
        }
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals(1, dismissed)
    }

    /**
     * The content's own scrolling – a field kept in view as the keyboard comes and goes – doesn't move the sheet: it did,
     * and the sheet then stayed laid out for moving (its add button under the screen's edge after the next lowering).
     */
    @Test fun theContentsOwnScrollingDoesNotMoveTheSheet() {
        val ask = androidx.compose.foundation.relocation.BringIntoViewRequester()
        val scope = arrayOfNulls<kotlinx.coroutines.CoroutineScope>(1)
        rule.setContent {
            KlippTheme {
                scope[0] = androidx.compose.runtime.rememberCoroutineScope()
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).testTag("editor"))
                    DockSheet("sheet", {}) { _ ->
                        androidx.compose.foundation.layout.Column(Modifier.weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                            Box(Modifier.fillMaxWidth().height(60.dp).bringIntoViewRequester(ask))
                            Box(Modifier.fillMaxWidth().height(2000.dp))
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val root = rule.onNodeWithTag("editor").fetchSemanticsNode().boundsInRoot.height
        // asked to show a part above the content's top: the content is at its top already, the rest is left over
        rule.runOnIdle { scope[0]!!.launch { ask.bringIntoView(androidx.compose.ui.geometry.Rect(0f, -400f, 10f, -300f)) } }
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals("still expanded", DOCK_HIGH, rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height / root, 0.02f)
        // and lowered by its handle it is laid out at the smaller height (not the tall one, shifted)
        rule.onNodeWithTag("dockHandle").performClick()
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals("the smaller state", DOCK_LOW, rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height / root, 0.02f)
    }

    /** The sheet's top from the finger's release until it is gone, a frame at a time: it only goes down. */
    private fun topsAfterAPullDown(tag: String): List<Float> {
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag(tag).performTouchInput {
            val from = Offset(width / 2f, 40f)
            down(from)
            for (i in 1..30) moveTo(Offset(from.x, from.y + height * 0.85f * i / 30))
            up()
        }
        val tops = mutableListOf<Float>()
        for (i in 0 until 150) {
            rule.mainClock.advanceTimeByFrame()
            val n = rule.onAllNodes(androidx.compose.ui.test.hasTestTag(tag)).fetchSemanticsNodes()
            if (n.isEmpty()) break
            tops += n[0].boundsInRoot.top
        }
        return tops
    }

    /**
     * Pulled down, a panel goes away once: it slid away, was put back for its host's own slide away and went again. The
     * whole panel moves, its ground too (only its content did, and the empty ground went after).
     */
    @Test fun aPanelPulledDownGoesAwayOnce() {
        val shown = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    androidx.compose.animation.AnimatedVisibility(
                        shown.value, Modifier.fillMaxSize(),
                        exit = androidx.compose.animation.slideOutVertically(androidx.compose.animation.core.spring(1f, 500f)) { it },
                    ) {
                        Box(Modifier.fillMaxSize().pullDownToClose { shown.value = false }.background(K.Surface).testTag("panel")) {
                            Box(Modifier.fillMaxWidth().height(100.dp))
                        }
                    }
                }
            }
        }
        rule.waitForIdle()
        val tops = topsAfterAPullDown("panel")
        assertFalse(shown.value)
        assertTrue("it went: $tops", tops.size > 3)
        for (i in 1 until tops.size) assertTrue("frame $i went back up: $tops", tops[i] >= tops[i - 1] - 1f)
    }

    @Test fun aDockedSheetPulledDownGoesAwayOnce() {
        var dismissed = 0
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).testTag("editor"))
                    DockSheet("sheet", { dismissed++ }) { _ -> Box(Modifier.fillMaxWidth().height(100.dp)) }
                }
            }
        }
        rule.waitForIdle()
        val tops = topsAfterAPullDown("sheet")
        for (i in 1 until tops.size) assertTrue("frame $i went back up: $tops", tops[i] >= tops[i - 1] - 1f)
        rule.mainClock.advanceTimeBy(2000)
        assertEquals(1, dismissed)
    }

    /** Let go past the line, the panel's host is told at once – its dimming goes with the slide, not a moment after it. */
    @Test fun aPanelPulledDownTellsItsHostAsTheFingerLetsGo() {
        val shown = androidx.compose.runtime.mutableStateOf(true)
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    if (shown.value) Box(Modifier.fillMaxSize().pullDownToClose { shown.value = false }.background(K.Surface).testTag("panel"))
                }
            }
        }
        rule.waitForIdle()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("panel").performTouchInput {
            val from = Offset(width / 2f, 40f)
            down(from)
            for (i in 1..30) moveTo(Offset(from.x, from.y + height * 0.6f * i / 30))
            up()
        }
        repeat(4) { rule.mainClock.advanceTimeByFrame() }
        assertFalse("closed within a few frames of the release", shown.value)
    }

    /** The short sheet (the voice-over) closes when pulled down too – not while [canClose] keeps it (a recording). */
    @Test fun aShortSheetPulledDownClosesUnlessItIsKept() {
        var dismissed = 0
        var keep = true
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    DockSheet("sheet", { dismissed++ }, canClose = { !keep }, tall = false) { _ -> Box(Modifier.fillMaxWidth().height(200.dp)) }
                }
            }
        }
        rule.waitForIdle()
        fun pull() = rule.onNodeWithTag("sheet").performTouchInput {
            val from = Offset(width / 2f, 20f)
            down(from)
            for (i in 1..20) moveTo(Offset(from.x, from.y + height * 0.8f * i / 20))
            up()
        }
        pull()
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals("kept (recording)", 0, dismissed)
        keep = false
        pull()
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals(1, dismissed)
    }
}
