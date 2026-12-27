package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.MotionBlur
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack

/** Fingers on the picture (compare, dropper, window) and the stabilization and motion blur cards. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorCoverageOverlayTest {
    @get:Rule val rule = createComposeRule()

    private val app = RuntimeEnvironment.getApplication()
    private val gs = GradeState()
    private var steps = 0

    @Before fun start() { TrackService.leave(); StabService.leave() }
    @After fun end() { TrackService.leave(); StabService.leave() }

    /** The overlay over a 320 × 180 dp picture, showing source time [src]. */
    private fun picture(src: Double? = null) {
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { Box(Modifier.size(320.dp, 180.dp)) { GradeOverlay(gs, srcOf = { src }) } } }
        rule.waitForIdle()
    }

    private fun window(w: Window, stab: Stabilization? = null, src: Double? = null) {
        gs.set(1, ClipGrade(listOf(GradeNode(1, sat = 1.2f), GradeNode(2, win = w)), stab = stab), record = false)
        gs.windowEdit = 1L to 2
        picture(src)
    }

    private fun win() = gs.of(1).nodes[1].win
    private val overlay get() = rule.onNodeWithTag("windowOverlay")

    /** From one place in the picture to another (shares of its width and height). */
    private fun drag(fx: Float, fy: Float, tx: Float, ty: Float) {
        overlay.performTouchInput {
            down(Offset(width * fx, height * fy))
            moveTo(Offset(width * tx, height * ty))
            up()
        }
        rule.waitForIdle()
    }

    // ------------------------------------------------------------------ compare and dropper

    @Test fun theCompareLineFollowsTheFinger() {
        gs.compareImage = twoColorFrame().asImageBitmap()
        gs.compare = Still(Still.ORIGINAL, "Intervju", 0L, ClipGrade())
        picture()
        rule.onNodeWithText(app.getString(R.string.colortools_original)).assertExists()
        val c = rule.onNodeWithTag("compare")
        c.performTouchInput { down(Offset(width * 0.25f, height / 2f)) }
        rule.waitForIdle()
        assertEquals("at once where it is touched", 0.25f, gs.wipe, 0.005f)
        c.performTouchInput { moveTo(Offset(width * 0.8f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(0.8f, gs.wipe, 0.005f)
        c.performTouchInput { moveTo(Offset(width * 1.1f, height / 2f)); up() }
        rule.waitForIdle()
        assertEquals("no further than the picture's edge", 1f, gs.wipe, 0f)
    }

    @Test fun theDropperTakesOneTap() {
        val at = mutableListOf<Pair<Float, Float>>()
        gs.pickHint = "Tryck på något vitt"
        gs.pick = { x, y -> at += x to y }
        gs.windowEdit = 1L to 1
        picture()
        rule.onNodeWithText("Tryck på något vitt").assertExists()
        overlay.assertDoesNotExist() // (the dropper has the picture to itself)
        rule.onNodeWithTag("pickOverlay").performTouchInput { down(Offset(width * 0.25f, height * 0.75f)); up() }
        rule.waitForIdle()
        assertEquals(1, at.size)
        assertEquals(0.25f, at[0].first, 0.005f)
        assertEquals(0.75f, at[0].second, 0.005f)
        assertNull("and is put away", gs.pick)
        rule.onNodeWithTag("pickOverlay").assertDoesNotExist()
    }

    // ------------------------------------------------------------------ window

    @Test fun aWindowIsMovedInThePicture() {
        window(Window(shape = 1, soft = 0.2f))
        overlay.performTouchInput { down(center); moveTo(Offset(width * 0.6f, height * 0.7f)) }
        rule.waitForIdle()
        assertEquals("nothing saved while the finger is down", 0.5f, win().cx, 0f)
        assertEquals(0.6f, gs.shown(1)!!.nodes[1].win.cx, 0.005f)
        overlay.performTouchInput { up() }
        rule.waitForIdle()
        assertEquals(0.6f, win().cx, 0.005f)
        assertEquals(0.7f, win().cy, 0.005f)
        assertEquals("only its place", Window(shape = 1, soft = 0.2f), win().copy(cx = 0.5f, cy = 0.5f))
        assertEquals("the other node is untouched", GradeNode(1, sat = 1.2f), gs.of(1).nodes[0])
        assertEquals("one undo step", 1, steps)
    }

    @Test fun theHandlesSetWidthHeightAndTurn() {
        window(Window(shape = 2))
        drag(0.8f, 0.5f, 0.9f, 0.5f) // the right edge
        assertEquals(0.4f, win().rx, 0.005f)
        assertEquals(0.3f, win().ry, 0f)
        drag(0.5f, 0.8f, 0.5f, 0.7f) // the bottom edge, up
        assertEquals(0.2f, win().ry, 0.005f)
        assertEquals("the middle stays", 0.5f to 0.5f, win().cx to win().cy)
        // the handle above it, to the right of the middle: a quarter turn
        val top = 0.5f - win().ry - WINDOW_TURN_REACH / 180f
        drag(0.5f, top, 0.8f, 0.5f)
        assertEquals(90f, win().angle, 0.5f)
        assertEquals(3, steps)
    }

    @Test fun twoFingersSizeTheWindow() {
        window(Window(shape = 1, rx = 0.15f, ry = 0.2f))
        overlay.performTouchInput {
            val d = 10.dp.toPx()
            pinch(center - Offset(d, 0f), center - Offset(2 * d, 0f), center + Offset(d, 0f), center + Offset(2 * d, 0f))
        }
        rule.waitForIdle()
        assertEquals(0.3f, win().rx, 0.01f)
        assertEquals(0.4f, win().ry, 0.01f)
        assertEquals(0.5f, win().cx, 0.01f)
        assertEquals(0f, win().angle, 0.5f)
    }

    /** A tap leaves the window, and the undo history, alone. */
    @Test fun aTapChangesNothing() {
        window(Window(shape = 1))
        overlay.performTouchInput { down(center); up() }
        rule.waitForIdle()
        assertEquals(Window(shape = 1), win())
        assertEquals(0, steps)
    }

    /** Correcting a track moves the window from this frame on; before it (beyond the short ramp) and its base stay. */
    @Test fun aCorrectionMovesTheTrackFromHere() {
        gs.correctTrack = true
        window(Window(shape = 1, track = WindowTrack(0.0, 0.1, FloatArray(11), FloatArray(11), FloatArray(11) { 1f }, FloatArray(11) { 1f }, smooth = 0f)), src = 0.5)
        drag(0.5f, 0.5f, 0.6f, 0.4f)
        val t = win().track!!
        assertEquals(0.5f, win().cx, 0f)
        assertEquals(0f, t.dx[0], 0f)
        for (i in 5..10) { assertEquals(0.1f, t.dx[i], 0.005f); assertEquals(-0.1f, t.dy[i], 0.005f) }
        for (i in 1..5) assertTrue("no jump at frame $i", t.dx[i] > t.dx[i - 1])
    }

    /** The stabilized picture is zoomed: the window moves less in the source, so it stays under the finger. */
    @Test fun aStabilizedClipsWindowStaysUnderTheFinger() {
        val n = 60
        val shake = WindowTrack(0.0, 0.04, FloatArray(n) { if (it % 2 == 0) 0.05f else -0.05f }, FloatArray(n), FloatArray(n) { 1f }, FloatArray(n) { 1f }, smooth = 0f)
        val st = Stabilization(shake, 0.6f, mode = 1, maxZoom = 1.3f)
        window(Window(shape = 1), stab = st, src = 0.0)
        val zoom = st.zoom(16f / 9f)
        assertTrue("zoomed to hide the edges ($zoom)", zoom > 1.08f)
        // the window's middle as the first frame shows it
        val shift = st.transform(0.0, 1600f, 900f).tx / 1600f
        drag(0.5f + shift, 0.5f, 0.6f + shift, 0.5f)
        assertEquals(0.5f + 0.1f / zoom, win().cx, 0.004f)
        assertEquals(0.5f, win().cy, 0.004f)
    }

    // ------------------------------------------------------------------ stabilization and motion blur

    private val path = WindowTrack(0.0, 0.04, FloatArray(20), FloatArray(20), FloatArray(20) { 1f }, FloatArray(20) { 1f }, smooth = 0f)
    private val noFile = ColorClip(1, "Intervju", 0f, 8f, null, 0.0, 0)

    private fun card(g: ClipGrade, blur: Boolean) {
        gs.set(1, g, record = false)
        rule.setContent { KlippTheme { Column(Modifier.verticalScroll(rememberScrollState())) { StabilizeCard(gs, noFile, blurOnly = blur) } } }
        rule.waitForIdle()
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun slide(tag: String, to: Float) { rule.onNodeWithTag("prop:$tag").performScrollTo().dragAlong(to); rule.waitForIdle() }

    @Test fun stabilizationIsChangedAndRemoved() {
        val color = listOf(GradeNode(1, sat = 1.3f))
        card(ClipGrade(color, stab = Stabilization(path, 0.6f, 0, 1.2f)), blur = false)
        tap("stab:mode1")
        rule.waitUntil(5000) { gs.of(1).stab?.mode == 1 }
        rule.waitForIdle()
        slide("stabStrength", 0.3f)
        rule.waitUntil(5000) { kotlin.math.abs(gs.of(1).stab!!.strength - 0.3f) < 0.01f }
        rule.waitForIdle()
        slide("stabZoom", 0.75f)
        rule.waitUntil(5000) { kotlin.math.abs(gs.of(1).stab!!.maxZoom - 1.3f) < 0.005f }
        rule.waitForIdle()
        val st = gs.of(1).stab!!
        assertEquals("the other settings and the path are kept", 1, st.mode)
        assertEquals(0.3f, st.strength, 0.01f)
        assertEquals(path, st.path)
        rule.onNodeWithTag("stab:again").assertDoesNotExist()
        tap("stab:clear")
        assertEquals("the color stays", ClipGrade(color), gs.of(1))
        rule.onNodeWithTag("prop:stabStrength").assertDoesNotExist()
    }

    /** The file was replaced: the settings are there, and the card asks for a new analysis – which needs a file. */
    @Test fun stabilizationWithoutAFileSaysSo() {
        val kept = Stabilization(WindowTrack.EMPTY, 0.4f)
        card(ClipGrade(stab = kept), blur = false)
        rule.onNodeWithTag("stab:again").assertExists()
        tap("stab:start")
        assertNull(StabService.target)
        assertNull(StabService.progress)
        rule.onNodeWithTag("stab:msg").assertTextEquals(app.getString(R.string.colortools_clip_file_missing))
        assertEquals(kept, gs.of(1).stab)
    }

    @Test fun motionBlursShutterIsSetAndTheBlurRemoved() {
        card(ClipGrade(mblur = MotionBlur(path, 180f)), blur = true)
        rule.onNodeWithTag("mblur:cameraOnly").assertExists() // (made before the blur followed the whole picture)
        rule.onNodeWithTag("stab:start").assertDoesNotExist()
        slide("mblurShutter", 0.8f)
        assertEquals(45f + 0.8f * 315f, gs.of(1).mblur!!.shutter, 2f)
        assertEquals(path, gs.of(1).mblur!!.path)
        gs.set(1, ClipGrade(mblur = MotionBlur(WindowTrack.EMPTY, 90f)), record = false)
        rule.waitForIdle()
        rule.onNodeWithTag("mblur:again").assertExists()
        rule.onNodeWithTag("mblur:cameraOnly").assertDoesNotExist()
        tap("mblur:remove")
        assertNull(gs.of(1).mblur)
        rule.onNodeWithTag("mblur:add").assertExists()
        assertNotNull(gs.of(1).nodes.single())
    }
}
