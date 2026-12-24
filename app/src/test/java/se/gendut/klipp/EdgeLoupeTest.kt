package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The large loupe over a trimmed edge: what lies on each side of its line, where it is, and how finely a finger moves the edge. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class EdgeLoupeTest {
    @get:Rule val rule = createComposeRule()

    private fun view(c: Clip, start: Boolean, at: Float, beside: Clip? = null) =
        EdgeView(c, start, at, beside, if (start) beside?.length ?: 0f else 0f, 0f, 0f, 0f, "", "")

    @Test fun theSidesOfAnEndEdge() {
        val c = EditorState().clips.first { it.kind == ClipKind.VIDEO && it.length > 5f }
        val (l, r) = view(c, false, 3f).sides(4f)
        assertEquals(0f, l!!.from, 1e-4f); assertEquals(3f, l.len, 1e-4f)
        // nothing beside: what is cut away
        assertEquals(c.id, r!!.clip.id); assertEquals(3f, r.from, 1e-4f); assertTrue(r.dim)
        val n = c.copy(id = 99, length = 2f)
        val (_, b) = view(c, false, 3f, n).sides(4f)
        assertEquals(99L, b!!.clip.id); assertEquals(0f, b.from, 1e-4f); assertEquals(2f, b.len, 1e-4f)
    }

    @Test fun theSidesOfAStartEdge() {
        val c = EditorState().clips.first { it.kind == ClipKind.VIDEO && it.length > 5f }
        val n = c.copy(id = 99, length = 6f)
        val (l, r) = view(c, true, 1f, n).sides(4f)
        assertEquals(99L, l!!.clip.id); assertEquals(2f, l.from, 1e-4f); assertEquals(4f, l.len, 1e-4f)
        assertEquals(1f, r!!.from, 1e-4f)
        // nothing beside and nothing cut away yet, at the file's start: empty
        assertNull(view(c.copy(srcIn = 0f, reverse = false), true, 0f).sides(4f).first)
    }

    @Test fun overTheRowElseUnderIt() {
        assertEquals(40f, loupeY(150f, 200f, 100f, 10f, -50f), 0f)
        assertEquals(-50f, loupeY(60f, 110f, 100f, 10f, -50f), 0f)
        assertEquals(120f, loupeY(59f, 110f, 100f, 10f, -50f), 0f)
    }

    @Test fun slowIsFineOnlyWhenZoomedOut() {
        assertEquals(1f, FineTrim.gain(5f, 16f), 1e-4f)
        assertEquals(1f, FineTrim.gain(5f, 200f), 1e-4f)
        assertEquals(3f / LOUPE_DP_S, FineTrim.gain(5f, 3f), 1e-4f)
        assertEquals(1f, FineTrim.gain(2000f, 3f), 1e-4f)
        // the first way counts from when the finger went down: 9 dp in 450 ms is slow, in 20 ms fast
        assertEquals(9f * 3f / LOUPE_DP_S, FineTrim(3f).move(9f, 450), 1e-3f)
        assertEquals(9f, FineTrim(3f).move(9f, 20), 1e-3f)
        var last = 0f
        for (v in 0..400 step 10) FineTrim.gain(v.toFloat(), 3f).let { assertTrue(it >= last); last = it }
    }

    @Test fun trimmingShowsItAndLettingGoTakesItAway() {
        val state = EditorState()
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        val c = state.clips.first { it.id == 2L }
        val box = rule.onNodeWithTag("clip:2")
        box.performTouchInput { down(Offset(width - 5f * density, height * 0.7f)); for (i in 1..8) { moveBy(Offset(-6f * density, 0f)) } }
        rule.waitForIdle()
        rule.onNodeWithTag("edgeLoupe").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/613_lupp.png")
        box.performTouchInput { up() }
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag("edgeLoupe").fetchSemanticsNodes().size)
        assertTrue(state.clips.first { it.id == 2L }.length < c.length)
    }

    @Test fun simpleModeHasItToo() {
        val state = EditorState().apply { props = FakeProps(); playhead = 3f }
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        rule.runOnIdle { state.switchMode(true) }
        rule.waitForIdle()
        val c = state.clips.filter { it.track == state.tracks.v1Row }.maxByOrNull { it.length }
        assertNotNull(c)
        rule.runOnIdle { state.selected = c!!.id }
        rule.waitForIdle()
        val h = rule.onNodeWithTag("simpleHandle:end")
        h.performTouchInput { down(center); for (i in 1..8) moveBy(Offset(-6f * density, 0f)) }
        rule.waitForIdle()
        rule.onNodeWithTag("edgeLoupe").assertExists()
        rule.onRoot().captureRoboImage("build/shots/613_lupp_enkelt.png")
        h.performTouchInput { up() }
    }

    /** One video track, at the top of the timeline: the loupe reaches up over the tool row, whole. */
    @Test fun overTheTopTrackItIsWhole() {
        val state = EditorState()
        state.commit(state.clips.filter { it.track == state.clipsById[2L]!!.track })
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        rule.onNodeWithTag("clip:2").performTouchInput { down(Offset(width - 5f * density, height * 0.7f)); for (i in 1..8) moveBy(Offset(-3f * density, 0f)) }
        rule.waitForIdle()
        rule.onNodeWithTag("edgeLoupe").assertIsDisplayed()
        rule.onRoot().captureRoboImage("build/shots/613_lupp_overst.png")
        // a second finger (a pinch): the clip goes back and the loupe goes
        rule.onNodeWithTag("timeline").performTouchInput { down(1, Offset(width * 0.8f, height * 0.6f)); moveBy(1, Offset(4f, 0f)) }
        rule.mainClock.advanceTimeBy(1000)
        rule.waitForIdle()
        assertEquals(0, rule.onAllNodesWithTag("edgeLoupe").fetchSemanticsNodes().size)
    }

    /** The whole film in view and a slow drag: the edge moves a little – it was caught where it started and nothing was trimmed. */
    @Test fun aSlowTrimZoomedOutComesLoose() {
        val state = EditorState().apply { props = FakeProps(); playhead = 3f }
        // (a long film: about 3 dp a second)
        state.commit(state.clips + state.clips.first { it.track == state.tracks.v1Row }.copy(id = 900, start = 100f, length = 8f))
        rule.setContent { KlippTheme { KlippApp(state, AppUi()) } }
        rule.waitForIdle()
        rule.runOnIdle { state.switchMode(true) }
        rule.waitForIdle()
        if (rule.onAllNodesWithTag("simpleStrip:overview").fetchSemanticsNodes().isNotEmpty()) rule.onNodeWithTag("simpleStrip:overview").performClick()
        rule.waitForIdle()
        val c = state.clips.filter { it.track == state.tracks.v1Row }.sortedBy { it.start }.first()
        rule.runOnIdle { state.selected = c.id }
        rule.waitForIdle()
        rule.onNodeWithTag("simpleHandle:end").performTouchInput {
            down(center); for (i in 1..100) { advanceEventTime(30); moveBy(Offset(-0.25f * density, 0f)) }; up()
        }
        rule.waitForIdle()
        val cut = c.length - state.clips.first { it.id == c.id }.length
        assertTrue("trimmed a little: $cut", cut > 0.03f && cut < 1.5f)
    }

    @Test fun zoomedInItCatchesWhereItStartedAsBefore() {
        assertEquals(listOf(0f, 5f, 9f), FineTrim.points(listOf(0f, 5f, 9f), 5f, 16f))
        assertEquals(listOf(0f, 9f), FineTrim.points(listOf(0f, 5f, 9f), 5f, 4f))
    }
}
