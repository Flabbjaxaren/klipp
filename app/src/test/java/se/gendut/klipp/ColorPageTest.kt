package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorPageTest {
    @get:Rule val rule = createComposeRule()
    private val dir = "build/shots"
    private val clips = listOf(
        ColorClip(1, "A003_intervju", 0f, 8f, null, 0.0, 2),
        ColorClip(2, "B-roll_hamn", 8f, 13f, null, 0.0, 2),
    )

    private fun setUp(): Pair<EditorState, GradeState> {
        val st = EditorState().apply { playhead = 2f; selected = null }
        val gs = GradeState()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { ColorPage(st, gs, clips) { Text("tidslinje") } } } }
        rule.waitForIdle()
        return st to gs
    }

    /** The Timeline tab (the look with LUT) inside color mode – crashed with nested scrolling in 0.13. */
    @Test fun timelineTabShowsLookAndLutImport() {
        val st = EditorState().apply { playhead = 2f; selected = null }
        val gs = GradeState()
        var imported = 0
        rule.setContent {
            KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { ColorPage(st, gs, clips) { ColorPanel(ColorGrade(), { imported++ }, scroll = false) } } }
        }
        rule.waitForIdle()
        // the timeline's look is behind the grid button at the end of the node row
        rule.onNodeWithTag("colorMore").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("colorTab:timeline").performClick()
        rule.waitForIdle()
        rule.onNodeWithText("+ Importera .cube").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, imported)
        rule.onRoot().captureRoboImage("$dir/36_farg_tidslinje.png")
    }

    /** A LUT in a node on just one clip, qualifier and window via the tabs – and that they are cleared when the page is left. */
    @Test fun nodeLutQualifierWindowTabs() {
        val (_, gs) = setUp()
        rule.onNodeWithTag("editor:LUT").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("nodeLut:${se.gendut.klipp.engine.LutStore.TEAL_ORANGE}").performScrollTo().performClick()
        // the LUT is read on a background thread before it is put into the node (never on the main thread)
        rule.waitUntil(5000) { gs.of(1).nodes[0].lut == se.gendut.klipp.engine.LutStore.TEAL_ORANGE }
        rule.waitForIdle()
        assertEquals(se.gendut.klipp.engine.LutStore.TEAL_ORANGE, gs.of(1).nodes[0].lut)
        assertEquals("only clip 1 got the LUT", null, gs.grades[2L])
        rule.onRoot().captureRoboImage("$dir/37_farg_nodlut.png")
        rule.onNodeWithTag("editor:Kvalificerare").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("qual:on").performScrollTo().performClick()
        rule.waitForIdle()
        assertTrue(gs.of(1).nodes[0].qual.on)
        assertEquals("the LUT is still there", se.gendut.klipp.engine.LutStore.TEAL_ORANGE, gs.of(1).nodes[0].lut)
        rule.onNodeWithTag("qual:key").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1L to 1, gs.showKey)
        rule.onRoot().captureRoboImage("$dir/38_farg_kvalificerare.png")
        rule.onNodeWithTag("editor:Fönster").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("win:1").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, gs.of(1).nodes[0].win.shape)
        assertEquals("the window can be dragged in the frame", 1L to 1, gs.windowEdit)
        assertTrue("the qualifier is still there", gs.of(1).nodes[0].qual.on)
        rule.onRoot().captureRoboImage("$dir/39_farg_fonster.png")
        rule.onNodeWithTag("editor:Hjul").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("window editing off outside the tab", null, gs.windowEdit)
        rule.onNodeWithTag("colorMore").performClick()
        rule.waitForIdle()
        assertEquals(null, gs.windowEdit)
    }

    @Test fun wheelDragIsLiveThenCommitted() {
        val (_, gs) = setUp()
        rule.onRoot().captureRoboImage("$dir/32_farg.png")
        // one large wheel: the range beside it chooses whose
        rule.onNodeWithTag("range:Gain").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("wheel:Gain").performScrollTo().performTouchInput {
            down(center)
            for (i in 1..10) moveTo(Offset(center.x + width * 0.04f * i, center.y))
        }
        rule.waitForIdle()
        assertNotNull("live while dragging", gs.live)
        rule.onNodeWithTag("wheel:Gain").performTouchInput { up() }
        rule.waitForIdle()
        val g = gs.grades[1L]!!
        assertTrue("puck to the right = red gain", g.nodes[0].gain.rgb()[0] > 0.2f)
        rule.onRoot().captureRoboImage("$dir/33_farg_gain.png")
    }

    /** No snapping to the center: a tiny nudge of the puck stays; a double tap resets it. */
    @Test fun wheelNudgeNearCenterStays() {
        val (_, gs) = setUp()
        rule.onNodeWithTag("range:Gain").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("wheel:Gain").performScrollTo().performTouchInput {
            down(center)
            for (i in 1..6) moveTo(Offset(center.x + width * 0.003f * i, center.y))
            up()
        }
        rule.waitForIdle()
        val w = gs.grades[1L]!!.nodes[0].gain
        assertTrue("a small push stays (${w.x})", w.x > 0.005f && w.x < 0.035f)
        rule.onNodeWithTag("wheel:Gain").performTouchInput { doubleClick(center) }
        rule.waitForIdle()
        // back to neutral (a neutral grade may be dropped altogether)
        val r = gs.grades[1L]?.nodes?.get(0)?.gain
        assertTrue("reset ($r)", r == null || r.x == 0f && r.y == 0f)
    }

    @Test fun nodesCurvesCopyPaste() {
        val (st, gs) = setUp()
        rule.onNodeWithTag("addNode").performClick()
        rule.waitForIdle()
        assertEquals(2, gs.of(1).nodes.size)
        rule.onNodeWithTag("editor:Kurvor").performClick()
        rule.waitForIdle()
        // press in the middle of the curve box, drag up = brighter midtones
        rule.onNodeWithTag("curve").performScrollTo().performTouchInput {
            down(center)
            for (i in 1..10) moveTo(Offset(center.x, center.y - height * 0.015f * i))
            up()
        }
        rule.waitForIdle()
        val node = gs.of(1).nodes.last()
        assertTrue("the curve got a point", node.curveY.points.size == 3)
        assertTrue(node.curveY.table()[128] > 0.6f)
        rule.onRoot().captureRoboImage("$dir/34_kurvor.png")
        rule.onNodeWithTag("node:1").performScrollTo().performClick()
        // copy the grade under the wheels, and paste it on the next clip: the button offers it there once
        rule.onNodeWithTag("editor:Hjul").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("wheels:copy").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(gs.of(1), gs.clipboard)
        rule.onNodeWithTag("colorClip:2").performClick()
        rule.waitForIdle()
        assertEquals(2L, st.selected)
        rule.onNodeWithContentDescription("Klistra in grade").assertExists()
        rule.onNodeWithTag("wheels:copy").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("the other clip got both nodes", 2, gs.of(2).nodes.size)
        assertTrue(gs.of(2).nodes.last().curveY.table()[128] > 0.6f)
        rule.onNodeWithContentDescription("Kopiera grade").assertExists()
        rule.onRoot().captureRoboImage("$dir/35_farg_klistrat.png")
    }

    /**
     * A node's menu adds a new node before it or after it: neutral (the picture as it was), in that place in the chain,
     * selected at once, one undo step – and the nodes are numbered by their place.
     */
    @Test fun aNodeIsAddedBeforeOrAfterAnother() {
        val (_, gs) = setUp()
        // two nodes: 1 with a setting of its own, 2 after it
        gs.set(1, gs.of(1).let { g -> g.copy(nodes = listOf(g.nodes[0].copy(sat = 1.4f), se.gendut.klipp.engine.GradeNode(2, "Look"))) })
        rule.waitForIdle()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        rule.onNodeWithTag("node:2").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("nodeAddBefore").performClick()
        rule.waitForIdle()
        val ids = gs.of(1).nodes.map { it.id }
        assertEquals(listOf(1, 3, 2), ids)
        assertTrue("the new node is neutral", gs.of(1).nodes[1].isNeutral)
        assertEquals("the others are as they were", 1.4f, gs.of(1).nodes[0].sat, 0f)
        assertEquals("Look", gs.of(1).nodes[2].label)
        assertEquals("one undo step", 1, steps)
        // numbered by place: the new one is 2, "Look" is 3 now
        rule.onNodeWithTag("node:3", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("node:2").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithText("Nod 3 · Look").assertExists()
        rule.onNodeWithTag("nodeAddAfter").performClick()
        rule.waitForIdle()
        assertEquals(listOf(1, 3, 2, 4), gs.of(1).nodes.map { it.id })
    }
}
