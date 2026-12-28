package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HslKind
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Window

/**
 * A drag on the color page that the system takes away (the notification shade pulled down, a call): nothing saved, no
 * undo step, and nothing left live – what stayed live was shown in the picture and went along into the next change.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorCancelledDragTest {
    @get:Rule val rule = createComposeRule()

    private val gs = GradeState()
    private val st = EditorState().apply { playhead = 2f; selected = null }
    private val clips = listOf(ColorClip(1, "Intervju", 0f, 8f, null, 0.0, 0))
    private var steps = 0

    private fun give(n: GradeNode) = gs.set(1, ClipGrade(listOf(n)), record = false)
    private fun node() = gs.of(1).nodes.single()

    private fun page(tool: Int, part: Int = 0) {
        gs.editor = tool
        gs.parts[tool] = part
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { ColorPage(st, gs, clips) { Text("tidslinje") } } } }
        rule.waitForIdle()
    }

    private fun tool(tag: String) = rule.onNodeWithTag(tag).performScrollTo()

    /** From [a] to [b] (shares of the control), then let go – or [cancel]led by the system. */
    private fun SemanticsNodeInteraction.drag(a: Pair<Float, Float>, b: Pair<Float, Float>, cancel: Boolean) {
        performTouchInput {
            down(Offset(width * a.first, height * a.second))
            for (i in 1..8) moveTo(Offset(width * (a.first + (b.first - a.first) * i / 8), height * (a.second + (b.second - a.second) * i / 8)))
        }
        rule.waitForIdle()
        assertNotNull("shown while the finger is down", gs.live)
        performTouchInput { if (cancel) cancel() else up() }
        rule.waitForIdle()
    }

    private fun assertUntouched(n: GradeNode) {
        assertNull("nothing left in the picture", gs.live)
        assertEquals("nothing saved", n, node())
        assertEquals("no undo step", 0, steps)
    }

    @Test fun aSliderGoesBackAndTheNextChangeLeavesItAlone() {
        val saved = GradeNode(1, sat = 1.2f)
        give(saved)
        page(2, part = 1)
        tool("prop:sat").drag(0.2f to 0.5f, 0.9f to 0.5f, cancel = true)
        assertUntouched(saved)
        tool("prop:hue").drag(0.5f to 0.5f, 0.75f to 0.5f, cancel = false)
        assertEquals("only the hue", 1.2f, node().sat, 0f)
        assertEquals(90f, node().hue, 2f)
        assertEquals(1, steps)
    }

    /** The range's luminance lies in the dock, outside the tool. */
    @Test fun aSliderInTheDockGoesBack() {
        val saved = GradeNode(1, gamma = Wheel(master = 0.1f))
        give(saved)
        gs.editor = 0
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { ColorScreen(st, gs, clips) } }
        rule.waitForIdle()
        rule.onNodeWithTag("prop:master").drag(0.3f to 0.5f, 0.9f to 0.5f, cancel = true)
        assertUntouched(saved)
    }

    @Test fun aWheelGoesBack() {
        val saved = GradeNode(1, gamma = Wheel(master = 0.2f))
        give(saved)
        page(0)
        tool("wheel:Gamma").drag(0.5f to 0.5f, 0.8f to 0.5f, cancel = true)
        assertUntouched(saved)
    }

    @Test fun aCurveLosesThePointTheFingerHadAdded() {
        val saved = GradeNode(1, sat = 1.2f)
        give(saved)
        page(1)
        tool("curve").drag(0.5f to 0.5f, 0.5f to 0.2f, cancel = true)
        assertUntouched(saved)
        // the next one is added to the curve as it was
        tool("curve").drag(0.25f to 0.75f, 0.25f to 0.6f, cancel = false)
        assertEquals(3, node().curveY.points.size)
        assertEquals(0.4f, node().curveY.points[1].second, 0.01f)
    }

    @Test fun aHueCurveGoesBack() {
        val saved = GradeNode(1, sat = 1.2f)
        give(saved)
        page(1, part = 1 + HslKind.HUE_SAT.ordinal)
        tool("hslCurve").drag(0.4f to 0.5f, 0.4f to 0.2f, cancel = true)
        assertUntouched(saved)
    }

    @Test fun theQualifiersRangesGoBack() {
        val saved = GradeNode(1, sat = 1.2f, qual = Qualifier(on = true, hue = 120f, hueWidth = 100f, lumLo = 0.2f, lumHi = 0.6f))
        give(saved)
        page(4)
        tool("range:qLum").drag(0.4f to 0.5f, 0.7f to 0.5f, cancel = true)
        assertUntouched(saved)
        tool("range:qHueRange").drag(120f / 360f to 0.5f, 220f / 360f to 0.5f, cancel = true)
        assertUntouched(saved)
    }

    /** The window's handle (its right edge) and the window itself, on the picture. */
    @Test fun aWindowOnThePictureGoesBack() {
        val saved = GradeNode(1, sat = 1.2f, win = Window(shape = 2))
        give(saved)
        gs.windowEdit = 1L to 1
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { Box(Modifier.size(320.dp, 180.dp)) { GradeOverlay(gs, srcOf = { null }) } } }
        rule.waitForIdle()
        val overlay = rule.onNodeWithTag("windowOverlay")
        overlay.drag(0.8f to 0.5f, 0.95f to 0.5f, cancel = true)
        assertUntouched(saved)
        overlay.drag(0.5f to 0.5f, 0.7f to 0.6f, cancel = true)
        assertUntouched(saved)
    }

    /**
     * A grade copied in one project and pasted in another, onto the clip that happens to have the same number: the color
     * comes, and the clip keeps what is its own (it got the other project's mask in place of it).
     */
    @Test fun aCopiedGradeIsAnotherClipsInAnotherProject() {
        val theirs = se.gendut.klipp.engine.LayerFx(mask = se.gendut.klipp.engine.LayerMask(cx = 0.2f))
        val own = se.gendut.klipp.engine.LayerFx(mask = se.gendut.klipp.engine.LayerMask(cx = 0.7f))
        gs.set(5, ClipGrade(listOf(GradeNode(1, sat = 1.6f)), layer = theirs), record = false)
        gs.copyGrade(5)
        gs.load(org.json.JSONObject().put("5", ClipGrade(listOf(GradeNode(1, sat = 0.8f)), layer = own).toJson()))
        assertNotNull("the copy is still there to paste", gs.clipboard)
        gs.pasteGrade(5)
        assertEquals(1.6f, gs.of(5).nodes.single().sat, 0f)
        assertEquals(0.7f, gs.of(5).layer!!.mask!!.cx, 1e-6f)
    }
}
