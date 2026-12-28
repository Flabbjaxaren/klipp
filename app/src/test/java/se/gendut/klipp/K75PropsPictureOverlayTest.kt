package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey
import kotlin.math.cos
import kotlin.math.sin

/**
 * Fingers on the picture over a real project: cropping, shaping a mask, placing a clip and drawing a box. The picture is
 * 960×540 px (320×180 dp), the film 1280×720; clip 100 lies at 0–2 s and reads its file from 1 s.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75PropsPictureOverlayTest {
    @get:Rule(order = 0) val film = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()

    private val gs = GradeState()
    private val saved = ArrayList<Pair<() -> Unit, () -> Unit>>()

    private fun open() {
        film.openFilm()
        film.state.props = film.controller
        gs.clipInfo = { id -> colorClipsOf(film.controller).firstOrNull { it.id == id } }
        gs.history = { _, undo, redo -> saved += undo to redo }
    }

    private fun show(overlay: @Composable () -> Unit) {
        rule.setContent { KlippTheme { Box(Modifier.size(320.dp, 180.dp)) { overlay() } } }
        rule.waitForIdle()
    }

    /** One finger from [a] to [b], both fractions of the picture. */
    private fun drag(tag: String, a: Pair<Float, Float>, b: Pair<Float, Float>, lift: Boolean = true) {
        rule.onNodeWithTag(tag).performTouchInput {
            down(Offset(width * a.first, height * a.second))
            for (i in 1..5) moveTo(Offset(width * (a.first + (b.first - a.first) * i / 5), height * (a.second + (b.second - a.second) * i / 5)))
            if (lift) up()
        }
        rule.waitForIdle()
    }

    private fun give(crop: LayerMask? = null, mask: LayerMask? = null) = rule.runOnIdle {
        gs.set(100, ClipGrade().copy(layer = LayerFx(mask = mask, crop = crop)), record = false)
        gs.dropLive()
    }

    private fun crop() = gs.of(100).layer?.crop
    private fun mask() = gs.of(100).layer!!.mask!!

    /** Left, top, right, bottom. */
    private fun assertBox(l: Float, t: Float, r: Float, b: Float, m: LayerMask, eps: Float = 0.004f) {
        val got = listOf(m.cx - m.w / 2, m.cy - m.h / 2, m.cx + m.w / 2, m.cy + m.h / 2)
        listOf(l, t, r, b).zip(got).forEach { (e, g) -> assertEquals("${listOf(l, t, r, b)} / $got", e, g, eps) }
    }

    private fun openCrop() {
        open()
        film.state.cropEdit = 100
        show { CropOverlay(film.state, gs) }
    }

    private fun openMask() {
        open()
        film.state.maskEdit = 100
        show { MaskOverlay(film.state, gs) }
    }

    // ---------------------------------------------------------------- crop

    @Test fun croppingAnEdgeMovingTheCropAndUndoingIt() {
        openCrop()
        drag("cropOverlay", 0.002f to 0.5f, 0.25f to 0.5f)
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
        // inside: the crop moves, and only as far as the picture reaches
        drag("cropOverlay", 0.625f to 0.5f, 0.525f to 0.8f)
        assertBox(0.15f, 0f, 0.9f, 1f, crop()!!)
        drag("cropOverlay", 0.525f to 0.5f, 0.95f to 0.5f)
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
        assertEquals("one step per drag", 3, saved.size)
        rule.runOnIdle { saved[2].first(); saved[1].first() }
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
        rule.runOnIdle { saved[0].first() }
        assertNull(crop())
        rule.runOnIdle { saved[0].second() }
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
    }

    @Test fun aCornerTakesBothItsEdgesAndStopsAtTheOnesAcross() {
        openCrop()
        give(crop = LayerMask(w = 0.6f, h = 0.6f, feather = 0f))
        drag("cropOverlay", 0.8f to 0.8f, 0.9f to 0.95f)
        assertBox(0.2f, 0.2f, 0.9f, 0.95f, crop()!!)
        drag("cropOverlay", 0.9f to 0.95f, 0.01f to 0.01f)
        assertBox(0.2f, 0.2f, 0.2f, 0.2f, crop()!!)
    }

    @Test fun theWholePictureAgainIsNoCropAtAll() {
        openCrop()
        give(crop = LayerMask(cx = 0.6f, w = 0.8f, h = 1f, feather = 0f))
        drag("cropOverlay", 0.2f to 0.5f, 0f to 0.5f)
        assertNull("nothing left on the layer", gs.of(100).layer)
        // a soft edge is still something
        give(crop = LayerMask(cx = 0.6f, w = 0.8f, h = 1f, feather = 0.2f))
        drag("cropOverlay", 0.2f to 0.5f, 0f to 0.5f)
        assertBox(0f, 0f, 1f, 1f, crop()!!)
    }

    @Test fun aTouchBesideTheCropLeavesItAlone() {
        openCrop()
        val c = LayerMask(w = 0.2f, h = 0.2f, feather = 0f)
        give(crop = c)
        drag("cropOverlay", 0.05f to 0.05f, 0.5f to 0.5f)
        assertEquals(c, crop())
        assertTrue(saved.isEmpty())
        assertNull(gs.live)
    }

    @Test fun theHandlesLieOnATurnedAndShrunkClip() {
        openCrop()
        film.run { setProps(100, scale = 50f, rotation = 90f) }
        rule.waitForIdle()
        // a quarter turn clockwise: the picture's left edge is up, 40 px down in the film's 720
        drag("cropOverlay", 0.5f to 40f / 720f, 0.5f to 200f / 720f)
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
    }

    @Test fun anAnimatedCropGetsAKeyframeAtThePlayhead() {
        openCrop()
        give(crop = LayerMask(w = 0.6f, h = 0.6f, feather = 0f, keys = listOf(MaskKey(1.0, 0.5f, 0.5f, 0.6f, 0.6f), MaskKey(2.0, 0.5f, 0.5f, 0.6f, 0.6f, MaskKey.HOLD))))
        rule.runOnIdle { film.state.playhead = 0.5f }
        drag("cropOverlay", 0.5f to 0.5f, 0.6f to 0.5f)
        assertEquals(listOf(1.0, 1.5, 2.0), crop()!!.keys.map { it.t })
        assertEquals(listOf(0.5f, 0.6f, 0.5f), crop()!!.keys.map { Math.round(it.cx * 100) / 100f })
        // at a key: that one changes and keeps its interpolation
        rule.runOnIdle { film.state.playhead = 1f }
        drag("cropOverlay", 0.5f to 0.5f, 0.4f to 0.5f)
        assertEquals(3, crop()!!.keys.size)
        assertEquals(MaskKey.HOLD, crop()!!.keys.last().interp)
        assertEquals(0.4f, crop()!!.keys.last().cx, 0.005f)
    }

    @Test fun aCropIsSavedWhenTheFingerLiftsAndStaysWhenThePanelCloses() {
        openCrop()
        drag("cropOverlay", 0.002f to 0.5f, 0.25f to 0.5f, lift = false)
        assertNotNull("seen while dragging", gs.live)
        assertNull("not saved while the finger is down", crop())
        assertTrue(saved.isEmpty())
        rule.onNodeWithTag("cropOverlay").performTouchInput { up() }
        rule.waitForIdle()
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
        assertEquals(1, saved.size)
        rule.runOnIdle { film.state.cropEdit = null }
        rule.onNodeWithTag("cropOverlay").assertDoesNotExist()
        // a clip that is gone has nothing to crop either
        rule.runOnIdle { film.state.cropEdit = 999 }
        rule.onNodeWithTag("cropOverlay").assertDoesNotExist()
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
        assertEquals("closing saves nothing more", 1, saved.size)
    }

    /** The system takes the finger (a swipe from the edge, a call): nothing is saved and the saved crop shows. */
    @Test fun aCropTheSystemCancelsIsNotSaved() {
        openCrop()
        drag("cropOverlay", 0.002f to 0.5f, 0.25f to 0.5f, lift = false)
        assertNotNull("seen while dragging", gs.live)
        rule.onNodeWithTag("cropOverlay").performTouchInput { cancel() }
        rule.waitForIdle()
        assertNull(crop())
        assertTrue(saved.isEmpty())
        assertNull(gs.live)
        // the next drag is as any other
        drag("cropOverlay", 0.002f to 0.5f, 0.25f to 0.5f)
        assertBox(0.25f, 0f, 1f, 1f, crop()!!)
    }

    /** The handles go away under the finger (another tool, another clip): the picture isn't left with the unsaved crop. */
    @Test fun aCropWhoseHandlesGoAwayMidDragLeavesNothingLive() {
        openCrop()
        drag("cropOverlay", 0.002f to 0.5f, 0.25f to 0.5f, lift = false)
        assertNotNull(gs.live)
        rule.runOnIdle { film.state.cropEdit = null }
        rule.waitForIdle()
        assertNull(gs.live)
        assertNull(crop())
        assertTrue(saved.isEmpty())
    }

    // ---------------------------------------------------------------- mask

    @Test fun aMaskTheSystemCancelsIsNotSaved() {
        openMask()
        val m = LayerMask(w = 0.4f, h = 0.4f)
        give(mask = m)
        drag("maskOverlay", 0.5f to 0.5f, 0.7f to 0.6f, lift = false)
        assertNotNull("seen while dragging", gs.live)
        rule.onNodeWithTag("maskOverlay").performTouchInput { cancel() }
        rule.waitForIdle()
        assertEquals(m, mask())
        assertTrue(saved.isEmpty())
        assertNull(gs.live)
    }

    @Test fun shapingAMaskWithItsHandles() {
        openMask()
        give(mask = LayerMask(w = 0.4f, h = 0.4f, feather = 0.1f, invert = true))
        drag("maskOverlay", 0.7f to 0.7f, 0.8f to 0.9f)
        assertBox(0.3f, 0.3f, 0.8f, 0.9f, mask())
        assertTrue("the rest of it as it was", mask().invert && mask().feather == 0.1f)
        drag("maskOverlay", 0.3f to 0.6f, 0.97f to 0.6f)
        assertBox(0.78f, 0.3f, 0.8f, 0.9f, mask())
        assertEquals(2, saved.size)
    }

    @Test fun tapsAndTouchesOutsideDoNotChangeTheMask() {
        openMask()
        // no mask yet: nothing to take hold of
        drag("maskOverlay", 0.5f to 0.5f, 0.7f to 0.7f)
        assertNull(gs.of(100).layer)
        val m = LayerMask(w = 0.4f, h = 0.4f)
        give(mask = m)
        rule.onNodeWithTag("maskOverlay").performTouchInput { click(center) }
        drag("maskOverlay", 0.05f to 0.05f, 0.5f to 0.5f)
        assertEquals(m, mask())
        assertTrue(saved.isEmpty())
    }

    @Test fun anEllipseIsOnlyHeldInsideItsCurve() {
        openMask()
        val corner = 0.22f to 0.2f
        give(mask = LayerMask(LayerMask.ELLIPSE, w = 0.8f, h = 0.8f))
        drag("maskOverlay", corner, 0.32f to 0.2f)
        assertEquals("beside the curve", 0.5f, mask().cx, 0f)
        drag("maskOverlay", 0.4f to 0.5f, 0.5f to 0.5f)
        assertEquals(0.6f, mask().cx, 0.004f)
        give(mask = LayerMask(LayerMask.RECT, w = 0.8f, h = 0.8f))
        drag("maskOverlay", corner, 0.32f to 0.2f)
        assertEquals("the rectangle reaches there", 0.6f, mask().cx, 0.004f)
    }

    @Test fun aSmallMaskIsMovedByItsMiddle() {
        openMask()
        give(mask = LayerMask(w = 0.1f, h = 0.1f))
        drag("maskOverlay", 0.51f to 0.5f, 0.71f to 0.3f)
        assertBox(0.65f, 0.25f, 0.75f, 0.35f, mask())
    }

    @Test fun aTrackedMaskIsCorrectedAtThePlayheadOnly() {
        openMask()
        val keys = listOf(MaskKey(1.0, 0.3f, 0.5f, 0.4f, 0.4f, tracked = true), MaskKey(3.0, 0.7f, 0.5f, 0.4f, 0.4f, tracked = true))
        give(mask = LayerMask(keys = keys))
        rule.runOnIdle { film.state.playhead = 1f }
        drag("maskOverlay", 0.5f to 0.5f, 0.5f to 0.6f)
        assertEquals(keys, mask().keys.filter { it.tracked })
        val k = mask().keys.single { !it.tracked }
        assertEquals(2.0, k.t, 1e-6)
        assertEquals(0.5f, k.cx, 0.004f); assertEquals(0.6f, k.cy, 0.004f)
    }

    // ---------------------------------------------------------------- the clip itself

    private fun openMotion(id: Long = 100) {
        open()
        film.state.selected = id
        show { MotionOverlay(film.state) }
    }

    @Test fun movingAClipIsOneUndo() {
        openMotion()
        drag("motion", 0.5f to 0.5f, 0.6f to 0.25f)
        film.run {}
        assertEquals(768.0, film.clip(100).x!!, 1.0)
        assertEquals(180.0, film.clip(100).y!!, 1.0)
        assertEquals(1, film.steps)
        film.run { undo() }
        assertFalse(film.clip(100).hasMotion(1280, 720))
    }

    @Test fun twoFingersTurnAndGrowAnAnimatedClipAtThePlayhead() {
        openMotion()
        film.run { toggleAnimation(100, KfKeys.SCALE, 0f) }
        rule.runOnIdle { film.state.playhead = 1f }
        val had = film.steps
        rule.onNodeWithTag("motion").performTouchInput {
            fun at(turn: Float, r: Float) = Math.toRadians(turn.toDouble()).let { Offset((cos(it) * r).toFloat(), (sin(it) * r).toFloat()) }
            down(0, center - at(0f, 80f)); down(1, center + at(0f, 80f))
            for (i in 1..9) {
                updatePointerTo(0, center - at(5f * i, 80f + 80f * i / 9)); updatePointerTo(1, center + at(5f * i, 80f + 80f * i / 9))
                move()
            }
            up(0); up(1)
        }
        rule.waitForIdle()
        film.run {}
        assertEquals("turned and grown in one step", had + 1, film.steps)
        val scale = film.clip(100).kf[KfKeys.SCALE]!!
        assertEquals(listOf(100.0, 200.0), scale.map { Math.round(it.v[0]).toDouble() })
        assertEquals(1.0, scale[1].t, 1e-4)
        assertEquals(45.0, film.clip(100).rotation, 0.5)
    }

    @Test fun aTapMovesNothingADragIsSavedAtTheLiftAndASoundHasNoFrame() {
        openMotion()
        rule.onNodeWithTag("motion").performTouchInput { click(center) }
        rule.waitForIdle()
        film.run {}
        assertEquals("a tap", 0, film.steps)
        assertNull(film.clip(100).x)
        drag("motion", 0.5f to 0.5f, 0.6f to 0.25f, lift = false)
        film.run {}
        assertEquals("not saved while the finger is down", 0, film.steps)
        assertNull(film.clip(100).x)
        rule.onNodeWithTag("motion").performTouchInput { up() }
        rule.waitForIdle()
        film.run {}
        assertEquals(1, film.steps)
        assertEquals(768.0, film.clip(100).x!!, 1.0)
        // a sound has no picture to move, and neither has nothing at all
        rule.runOnIdle { film.state.selected = 110 }
        rule.onNodeWithTag("motion").assertDoesNotExist()
        rule.runOnIdle { film.state.selected = null }
        rule.onNodeWithTag("motion").assertDoesNotExist()
        film.run {}
        assertEquals("the selection changes nothing", 1, film.steps)
        assertEquals(768.0, film.clip(100).x!!, 1.0)
    }

    /** Called off by the system: the clip lies where it did, and the next drag starts from there. */
    @Test fun aMoveTheSystemCancelsIsNotSavedAndTheNextStartsWhereTheClipIs() {
        openMotion()
        drag("motion", 0.5f to 0.5f, 0.7f to 0.3f, lift = false)
        assertNotNull("seen while dragging", film.state.live)
        rule.onNodeWithTag("motion").performTouchInput { cancel() }
        rule.waitForIdle()
        film.run {}
        assertEquals(0, film.steps)
        assertNull(film.clip(100).x)
        assertNull(film.state.live)
        drag("motion", 0.5f to 0.5f, 0.6f to 0.25f)
        film.run {}
        assertEquals(768.0, film.clip(100).x!!, 1.0)
        assertEquals(180.0, film.clip(100).y!!, 1.0)
        assertEquals(1, film.steps)
    }

    /** Larger than two fingers can make it (a crop's Fill, a typed value): moved with one finger it keeps its size. */
    @Test fun movingAVeryLargeClipKeepsItsSize() {
        openMotion()
        film.run { setProps(100, scale = 1500f) }
        rule.waitForIdle()
        drag("motion", 0.5f to 0.5f, 0.6f to 0.5f)
        film.run {}
        assertNotNull("it moved", film.clip(100).x)
        assertEquals(1500.0, film.clip(100).scale, 0.5)
    }

    // ---------------------------------------------------------------- a box

    @Test fun aBoxBackwardsATinyOneAndCancel() {
        val st = EditorState(emptyList())
        val got = ArrayList<List<Float>>()
        fun ask() { st.boxPick = { cx, cy, rx, ry -> got += listOf(cx, cy, rx, ry) } }
        ask()
        show { BoxPickOverlay(st) }
        drag("boxPick", 0.8f to 0.9f, 0.4f to 0.5f)
        listOf(0.6f, 0.7f, 0.2f, 0.2f).zip(got.single()).forEach { (e, g) -> assertEquals(e, g, 0.004f) }
        rule.onNodeWithTag("boxPick").assertDoesNotExist()
        rule.runOnIdle { ask() }
        // wide but only a few pixels high: a box around where the finger went down
        drag("boxPick", 0.3f to 0.6f, 0.7f to 0.61f)
        assertEquals(0.3f, got[1][0], 0.004f); assertEquals(0.08f, got[1][3], 1e-4f)
        rule.runOnIdle { ask() }
        rule.onNodeWithTag("boxPick:cancel").performClick()
        rule.waitForIdle()
        assertNull(st.boxPick)
        assertEquals("no box from a cancelled one", 2, got.size)
    }
    private fun cancelled(tag: String, a: Pair<Float, Float>, b: Pair<Float, Float>) {
        drag(tag, a, b, lift = false)
        rule.onNodeWithTag(tag).performTouchInput { cancel() }
        rule.waitForIdle()
    }

    @Test fun aCropCalledOffGoesBack() {
        openCrop()
        val c = LayerMask(w = 0.6f, h = 0.6f, feather = 0f)
        give(crop = c)
        cancelled("cropOverlay", 0.8f to 0.8f, 0.9f to 0.95f)
        assertEquals(c, crop())
        assertNull("nothing left in the picture", gs.live)
        assertTrue("no undo step", saved.isEmpty())
    }

    @Test fun aMaskCalledOffGoesBack() {
        openMask()
        val m = LayerMask(w = 0.4f, h = 0.4f)
        give(mask = m)
        cancelled("maskOverlay", 0.7f to 0.7f, 0.8f to 0.9f)
        assertEquals(m, mask())
        assertNull(gs.live)
        assertTrue(saved.isEmpty())
    }

    @Test fun aMoveCalledOffLeavesTheClipWhereItWas() {
        openMotion()
        cancelled("motion", 0.5f to 0.5f, 0.6f to 0.25f)
        film.run {}
        assertEquals("nothing saved", 0, film.steps)
        assertNull(film.clip(100).x)
        assertNull("nothing left in the picture", film.state.live)
        // the next move starts from the clip's own place
        drag("motion", 0.5f to 0.5f, 0.6f to 0.5f)
        film.run {}
        assertEquals(768.0, film.clip(100).x!!, 1.0)
        assertEquals(360.0, film.clip(100).y!!, 1.0)
    }

    // ---------------------------------------------------------------- a box

    @Test fun aBoxCalledOffIsNoBox() {
        val st = EditorState(emptyList())
        var got = 0
        st.boxPick = { _, _, _, _ -> got++ }
        show { BoxPickOverlay(st) }
        cancelled("boxPick", 0.2f to 0.2f, 0.6f to 0.6f)
        assertEquals(0, got)
        assertNotNull("still asking", st.boxPick)
        drag("boxPick", 0.2f to 0.2f, 0.6f to 0.6f)
        assertEquals(1, got)
    }

}
