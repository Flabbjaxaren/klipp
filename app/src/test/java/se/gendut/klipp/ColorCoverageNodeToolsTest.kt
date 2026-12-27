package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.TrackCloud
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import se.gendut.klipp.engine.WindowTracker

/** What the LUT, display transform, qualifier and window tools do to the node when their controls are used. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorCoverageNodeToolsTest {
    @get:Rule val rule = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()
    private val gs = GradeState()
    private var node by mutableStateOf(GradeNode(1))
    private var part by mutableStateOf(0)
    private val live = mutableListOf<GradeNode>()
    private val saved = mutableListOf<GradeNode>()
    private val clip = ColorClip(1, "Intervju", 0f, 8f, null, 0.0, 0)

    @Before fun start() = TrackService.leave()
    @After fun end() = TrackService.leave()

    /** A tool whose saved changes come back as its node, as on the color page. */
    private fun show(n: GradeNode, tool: @Composable (onLive: (GradeNode) -> Unit, onCommit: (GradeNode) -> Unit) -> Unit) {
        node = n
        rule.setContent {
            KlippTheme { Column(Modifier.verticalScroll(rememberScrollState())) { tool({ live += it }, { saved += it; node = it }) } }
        }
        rule.waitForIdle()
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun slide(tag: String, to: Float) { rule.onNodeWithTag("prop:$tag").performScrollTo().dragAlong(to); rule.waitForIdle() }
    private fun gone(vararg tags: String) { for (t in tags) rule.onNodeWithTag(t).assertDoesNotExist() }

    // ------------------------------------------------------------------ LUT and display transform

    private fun lut(n: GradeNode, log: OpenDrt.Input? = null, ignored: Boolean = false) =
        show(n) { l, c -> NodeLutEditor(node, l, c, onImport = null, logHint = log, drtIgnored = ignored, part = part, setPart = { part = it }) }

    /** The LUT and the transform are made in the background before they land. */
    private fun settled(what: String, done: () -> Boolean) {
        rule.waitUntil(15_000) { done() }
        rule.waitForIdle()
        assertTrue(what, done())
    }

    @Test fun theDisplayTransformIsBuiltFromTheCamerasCurve() {
        part = 1
        lut(GradeNode(1, contrast = 1.1f), log = OpenDrt.Input.VLOG)
        gone("drtLook:0", "prop:drtGrey")
        tap("drt:on"); settled("on") { node.drt != null }
        assertEquals(SimpleGrade.drtFor(OpenDrt.Input.VLOG.key), node.drt)
        assertEquals(OpenDrt.Input.VLOG.key, node.drt!!.input)
        var want = node.drt!!
        fun step(next: Drt, act: () -> Unit) { act(); settled("$next") { node.drt == next }; want = next }
        step(want.copy(look = 1)) { tap("drtLook:1") }
        step(want.copy(tonescale = 1)) { tap("drtTs:1") }
        // the limit belongs to a creative white: there only once one is chosen
        if (want.cwp == 0) gone("prop:drtCwpLm")
        step(want.copy(cwp = 1)) { tap("drtCwp:1") }
        slide("drtCwpLm", 0.75f); settled("white limit") { kotlin.math.abs(node.drt!!.cwpLimit - 0.75f) < 0.01f }
        slide("drtGrey", 0.5f); settled("middle gray") { kotlin.math.abs(node.drt!!.grey - 14f) < 0.1f }
        // another input than the camera's: the camera's is offered again
        gone("logHint:use")
        want = node.drt!!
        step(want.copy(input = OpenDrt.Input.DLOG.key)) { tap("drtIn:${OpenDrt.Input.DLOG.key}") }
        step(want.copy(input = OpenDrt.Input.VLOG.key)) { tap("logHint:use") }
        tap("drt:off"); settled("off") { node.drt == null }
        assertEquals("the node's own settings stay", 1.1f, node.contrast, 0f)
    }

    @Test fun resetTakesBackOnlyTheOpenPart() {
        lut(GradeNode(1, lut = LutStore.TEAL_ORANGE, lutMix = 0.4f, drt = Drt()), ignored = true)
        tap("lut:reset"); settled("the LUT is gone") { node.lut == null }
        assertEquals(1f, node.lutMix, 0f)
        assertEquals("the transform stays", Drt(), node.drt)
        gone("prop:nodeLutMix")
        part = 1
        rule.waitForIdle()
        rule.onNodeWithTag("drt:ignored").assertExists() // (a whole film renders the picture before it: said)
        tap("lut:reset"); settled("the transform is gone") { node.drt == null }
        gone("drt:ignored")
        assertEquals(2, saved.size)
    }

    /** With the transform the LUT is baked into it: its strength lands when the finger lifts, not for every step. */
    @Test fun theLutsStrengthIsLiveOnlyWithoutTheTransform() {
        lut(GradeNode(1, lut = LutStore.BLEACH))
        slide("nodeLutMix", 0.25f); settled("strength") { saved.size == 1 }
        assertEquals(0.25f, node.lutMix, 0.01f)
        assertEquals(0.25f, live.last().lutMix, 0.01f)
        live.clear()
        node = node.copy(drt = Drt())
        rule.waitForIdle()
        slide("nodeLutMix", 0.75f); settled("strength with the transform") { saved.size == 2 }
        assertEquals(0.75f, node.lutMix, 0.01f)
        assertTrue("nothing live", live.isEmpty())
    }

    // ------------------------------------------------------------------ qualifier

    private var picks = 0
    private fun qualifier(q: Qualifier) = show(GradeNode(1, qual = q)) { l, c -> QualifierEditor(1L, node, gs, l, c) { picks++ } }

    @Test fun theQualifiersSwitches() {
        qualifier(Qualifier())
        gone("range:qHueRange", "prop:qSoft")
        tap("qual:reset")
        assertTrue("nothing to reset: no undo step", saved.isEmpty())
        // inverting says what is meant: it is on too
        tap("qual:inv")
        assertEquals(Qualifier(on = true, invert = true), node.qual)
        tap("qual:key"); assertEquals(1L to 1, gs.showKey)
        assertEquals("showing the key changes nothing in the node", 1, saved.size)
        tap("qual:key"); assertNull(gs.showKey)
        tap("qual:on"); assertEquals(Qualifier(on = false, invert = true), node.qual)
        tap("qual:pick"); assertEquals(1, picks)
        tap("qual:reset"); assertEquals(Qualifier(), node.qual)
    }

    @Test fun theQualifiersRanges() {
        qualifier(Qualifier(on = true, hue = 120f, hueWidth = 100f, lumLo = 0.2f, lumHi = 0.6f))
        // the hue window by its middle, then by its right edge: both edges go out
        rule.onNodeWithTag("range:qHueRange").performScrollTo().dragAlong(to = 180f / 360f, from = 120f / 360f); rule.waitForIdle()
        assertEquals(180f, node.qual.hue, 1f)
        assertEquals("moved, not widened", 100f, node.qual.hueWidth, 0.1f)
        rule.onNodeWithTag("range:qHueRange").dragAlong(to = 250f / 360f, from = 230f / 360f); rule.waitForIdle()
        assertEquals(180f, node.qual.hue, 1f)
        assertEquals(140f, node.qual.hueWidth, 1.5f)
        // an edge of the saturation, the whole luma range
        rule.onNodeWithTag("range:qSat").performScrollTo().dragAlong(to = 0.5f, from = 0.98f); rule.waitForIdle()
        assertEquals(0f, node.qual.satLo, 0f)
        assertEquals(0.5f, node.qual.satHi, 0.01f)
        rule.onNodeWithTag("range:qLum").performScrollTo().dragAlong(to = 0.6f, from = 0.4f); rule.waitForIdle()
        assertEquals(0.4f, node.qual.lumLo, 0.01f)
        assertEquals(0.8f, node.qual.lumHi, 0.01f)
        slide("qSoft", 0.5f)
        assertEquals(0.25f, node.qual.soft, 0.005f)
        assertEquals("one undo step each", 5, saved.size)
        assertEquals("the picture followed the finger", node.qual, live.last().qual)
    }

    /** The whole range pushed against the end stops there with its width. */
    @Test fun aRangeKeepsItsWidthAtTheEnd() {
        qualifier(Qualifier(on = true, lumLo = 0.3f, lumHi = 0.7f))
        rule.onNodeWithTag("range:qLum").performScrollTo().dragAlong(to = 1f, from = 0.5f); rule.waitForIdle()
        assertEquals(0.6f, node.qual.lumLo, 0.01f)
        assertEquals(1f, node.qual.lumHi, 0.001f)
    }

    @Test fun aTapOutsideMovesTheNearerEdgeOrTheHue() {
        qualifier(Qualifier(on = true, hue = 120f, hueWidth = 60f, satLo = 0.3f, satHi = 0.6f))
        rule.onNodeWithTag("range:qSat").performScrollTo().performTouchInput { click(Offset(width * 0.9f, height / 2f)) }; rule.waitForIdle()
        assertEquals(0.3f, node.qual.satLo, 0f)
        assertEquals(0.9f, node.qual.satHi, 0.01f)
        rule.onNodeWithTag("range:qHueRange").performScrollTo().performTouchInput { click(Offset(width * 300f / 360f, height / 2f)) }; rule.waitForIdle()
        assertEquals(300f, node.qual.hue, 1f)
        assertEquals(60f, node.qual.hueWidth, 0.1f)
    }

    @Test fun aTapWithAllHuesPicksOne() {
        qualifier(Qualifier(on = true))
        rule.onNodeWithTag("range:qHueRange").performScrollTo().performTouchInput { click(Offset(width / 3f, height / 2f)) }; rule.waitForIdle()
        assertEquals(120f, node.qual.hue, 1f)
        assertEquals(40f, node.qual.hueWidth, 0f)
    }

    // ------------------------------------------------------------------ window

    private val still = WindowTrack(0.0, 0.1, FloatArray(11), FloatArray(11), FloatArray(11) { 1f }, FloatArray(11) { 1f })
    private fun window(n: GradeNode, at: Int = 0, c: ColorClip? = clip) {
        part = at
        show(n) { l, s -> WindowEditor(1L, node, gs, l, s, colorClip = c, part = part, setPart = { part = it }) }
    }

    @Test fun theWindowsShapeAndPlace() {
        window(GradeNode(1))
        gone("win:inv", "prop:wSoft", "win:track")
        tap("win:2"); assertEquals(Window(shape = 2), node.win)
        tap("win:inv"); assertTrue(node.win.invert)
        tap("win:key"); assertEquals(1L to 1, gs.showKey)
        slide("wSoft", 0.75f); assertEquals(0.75f, node.win.soft, 0.01f)
        slide("wAngle", 0.75f); assertEquals(90f, node.win.angle, 1f)
        gone("prop:wX")
        tap("win:posSize")
        slide("wX", 0.25f); assertEquals(0.25f, node.win.cx, 0.01f)
        slide("wY", 0.8f); assertEquals(0.8f, node.win.cy, 0.01f)
        slide("wRx", 0.5f); assertEquals(0.505f, node.win.rx, 0.01f)
        slide("wRy", 0.1f); assertEquals(0.109f, node.win.ry, 0.01f)
        assertEquals("shown while dragging", node.win, live.last().win)
        // switched off, the place is kept for when it is switched on again
        tap("win:0")
        assertFalse(node.win.on)
        assertEquals(0.25f, node.win.cx, 0.01f)
        gone("prop:wSoft", "win:posSize")
    }

    @Test fun theVignetteKeepsAGainAlreadySet() {
        window(GradeNode(1))
        tap("win:vignette")
        assertEquals(Window(shape = 1, rx = 0.6f, ry = 0.6f, soft = 1f, invert = true), node.win)
        assertEquals("darker outside", -0.4f, node.gain.master, 0f)
        val own = vignette(GradeNode(1, gain = Wheel(0.1f, 0f, 0.2f)))
        assertEquals(Wheel(0.1f, 0f, 0.2f), own.gain)
        assertTrue(own.win.invert)
    }

    /** Blur and pixelation are one effect: changing the kind keeps how strong it is. */
    @Test fun theWindowsEffectKeepsItsStrength() {
        window(GradeNode(1, win = Window(shape = 1)), at = 1)
        tap("wfx:1"); assertEquals(0.5f to 0f, node.blur to node.pixelate)
        slide("wBlur", 0.8f); assertEquals(0.802f, node.blur, 0.01f)
        val strength = node.blur
        tap("wfx:2"); assertEquals(0f to strength, node.blur to node.pixelate)
        gone("prop:wBlur")
        slide("wPix", 0.2f); assertEquals(0.208f, node.pixelate, 0.01f)
        assertEquals(node.pixelate, live.last().pixelate, 0f)
        tap("wfx:0"); assertEquals(0f to 0f, node.blur to node.pixelate)
    }

    @Test fun aWindowThatIsOffHasNoEffectOrTracking() {
        window(GradeNode(1), at = 1)
        gone("wfx:0", "win:track")
        part = 2
        rule.waitForIdle()
        gone("trackSize:0", "prop:wSmooth", "win:track")
    }

    @Test fun trackingIsSmoothedCorrectedAndRemoved() {
        TrackService.clouds[1L to 1] = TrackCloud(listOf(WindowTracker.Sample(0.0, 0f, 0f, 1f, 1f, floatArrayOf(0.5f, 0.5f))))
        window(GradeNode(1, win = Window(shape = 1, cx = 0.3f, track = still)), at = 2)
        slide("wSmooth", 0.8f)
        assertEquals(0.8f, node.win.track!!.smooth, 0.01f)
        assertTrue("the tracked path itself is untouched", node.win.track!!.dx.contentEquals(still.dx))
        tap("win:correct"); assertTrue(gs.correctTrack)
        tap("win:trackClear")
        assertNull(node.win.track)
        assertEquals("the window stays where it was put", 0.3f, node.win.cx, 0f)
        assertFalse(gs.correctTrack)
        assertTrue("and its points go", TrackService.clouds.isEmpty())
        gone("prop:wSmooth", "win:trackClear")
    }

    @Test fun resetTakesTheShapeItsEffectAndItsTracking() {
        TrackService.clouds[1L to 1] = TrackCloud(emptyList())
        gs.correctTrack = true
        window(GradeNode(1, sat = 1.3f, win = Window(shape = 2, track = still), blur = 0.4f))
        tap("win:reset")
        assertEquals("only the window", GradeNode(1, sat = 1.3f), node)
        assertFalse(gs.correctTrack)
        assertTrue(TrackService.clouds.isEmpty())
        tap("win:reset")
        assertEquals("nothing left to reset: no second step", 1, saved.size)
    }

    /** A clip whose file is gone can't be tracked: said, and nothing starts. */
    @Test fun trackingWithoutAFileSaysSo() {
        gs.correctTrack = true
        window(GradeNode(1, win = Window(shape = 1, track = still)), at = 2)
        tap("win:continue")
        assertFalse(gs.correctTrack)
        rule.onNodeWithTag("win:trackMsg").assertTextEquals(app.getString(R.string.colortools_clip_file_missing))
        TrackService.message = null
        rule.waitForIdle()
        gone("win:trackMsg")
        tap("win:track")
        rule.onNodeWithTag("win:trackMsg").assertExists()
        assertNull(TrackService.target)
        assertTrue(saved.isEmpty())
    }

    @Test fun trackingNeedsANodeWithAWindow() {
        val there = clip.copy(uri = Uri.parse("file:///color-coverage/none.mp4"))
        gs.set(1, ClipGrade(listOf(GradeNode(1, sat = 1.2f))))
        TrackService.start(app, gs, there, nodeId = 9, playhead = 1f)
        assertNull("a node that is gone", TrackService.target)
        TrackService.start(app, gs, there, nodeId = 1, playhead = 1f)
        assertNull("a node without a window", TrackService.target)
        TrackService.start(app, gs, there.copy(id = 2), nodeId = 1, playhead = 1f)
        assertNull("an ungraded clip", TrackService.target)
        assertNull(TrackService.message)
        assertNull(TrackService.progress)
    }
}
