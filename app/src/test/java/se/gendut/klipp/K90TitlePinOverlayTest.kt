package se.gendut.klipp

import android.view.View
import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.PinTrack
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.titleBoxQuad

/** A title pinned from its panel, and its corners on the picture ([PinOverlay]). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K90TitleLoupe::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90TitlePinOverlayTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    private val gs = GradeState()
    private val quad = floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.7f, 0.7f, 0.3f, 0.7f)
    private val tracked = CornerPin(quad, PinTrack(9, 2.0, quad, emptyList()))
    private val st = EditorState(listOf(Clip(5, "T", ClipKind.TITLE, 0, 2f, 3f, 0f, 5f, 0))).apply { pinEdit = 5; playhead = 2f }
    private var shown by mutableStateOf(true)
    private var wide by mutableStateOf(400)
    private lateinit var view: View
    private var steps = 0

    @Before fun noMessages() { PinTrackService.message = null; TitleFollow.publish(emptyMap(), emptyMap(), null) }
    @After fun putBack() { PinTrackService.message = null; TitleFollow.publish(emptyMap(), emptyMap(), null) }

    private fun overlay(pin: CornerPin = tracked) {
        gs.setPin(5, pin)
        gs.history = { _, _, _ -> steps++ }
        rule.setContent {
            view = LocalView.current
            KlippTheme { Box(Modifier.background(Color.Black)) { if (shown) PinOverlay(st, gs, Modifier.size(wide.dp, 400.dp)) } }
        }
        rule.waitForIdle()
    }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    // ---------------------------------------------------------------- the panel

    private fun delayedAdd(change: (Long) -> Unit) {
        f.openFilm()
        val id = f.makeTitle()
        val ui = K75TitlesHost(rule, f)
        ui.show { f.controller.props(id)?.let { PinSection(f.state, it, gs) } }
        val click = checkNotNull(rule.onNodeWithTag("pin:add")
            .fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.OnClick].action)
        ui.change {
            f.state.playhead = 0.5f
            f.state.playing = true
            change(id)
            click()
        }
    }

    @Test fun addUsesLatestPlayhead() {
        delayedAdd {}
        assertEquals(0.5f, f.state.playhead, 0f)
        assertFalse(f.state.playing)
        assertTrue(gs.pins.containsKey(f.state.pinEdit))
    }

    @Test fun obsoleteAddDoesNotPinTheNextProject() {
        delayedAdd { gs.load(null) }
        assertTrue(gs.pins.isEmpty())
        assertNull(f.state.pinEdit)
        assertTrue(f.state.playing)
    }

    @Test fun repeatedAddKeepsNewCorners() {
        delayedAdd { gs.setPin(it, tracked) }
        assertTrue(gs.pins.values.single() === tracked)
        assertTrue(f.state.playing)
    }

    @Test fun theTextsBoxBecomesThePinAndCanBeLetGo() {
        f.openFilm()
        val id = f.makeTitle()
        val ui = K75TitlesHost(rule, f)
        ui.show { f.controller.props(id)?.let { PinSection(f.state, it, gs) } }
        rule.onNodeWithTag("pin:msg").assertTextEquals(Str.t(R.string.titlepin_hint))
        ui.change { f.state.playhead = 30f; f.state.playing = true }
        ui.tap("pin:add")
        val end = f.clip(id).end
        assertTrue("on the title's last picture: ${f.state.playhead}", f.state.playhead < end && f.state.playhead > end - 0.01)
        assertFalse(f.state.playing)
        assertArrayEquals(titleBoxQuad(f.clip(id), f.state.playhead.toDouble(), 1280, 720)!!, gs.pins[id]!!.quad, 1e-5f)
        assertEquals("its corners can be dragged at once", id, f.state.pinEdit)
        rule.onNodeWithTag("pin:msg").assertTextEquals(Str.t(R.string.titlepin_hint_edit))
        assertFalse(ui.has("pin:add"))
        ui.tap("pin:edit")
        assertNull(f.state.pinEdit)
        ui.tap("pin:edit")
        assertEquals(id, f.state.pinEdit)
        ui.tap("pin:remove")
        assertNull(gs.pins[id])
        assertNull(f.state.pinEdit)
        assertTrue(ui.has("pin:add"))
    }

    @Test fun aTitleThatIsGoneHasNoPinPanelAndOneOutsideAProjectCannotBePinned() {
        var p by mutableStateOf(ClipProps(77, "borta", false, null, null, title = "Hej"))
        K75TitlesHost(rule, f).run {
            show { PinSection(st, p, gs) }
            assertFalse(has("pin:msg"))
            change { p = p.copy(id = 5); st.pinEdit = null }
            tap("pin:add")
        }
        assertTrue("no text box is known", gs.pins.isEmpty())
        assertNull(st.pinEdit)
    }

    @Test fun aTitleShorterThanAMillisecondShowsItsPinControls() {
        st.commit(listOf(st.clips.single().copy(length = 0.0005f)))
        val props = ClipProps(5, "T", false, null, null, title = "T")
        K75TitlesHost(rule, f).show { PinSection(st, props, gs) }
        assertTrue(has("pin:add"))
    }

    @Test fun aCornerOfATitleShorterThanAMillisecondCanBeDragged() {
        st.commit(listOf(st.clips.single().copy(length = 0.0005f)))
        st.playhead = 3f
        startDrag()
        assertTrue(has("pinOverlay"))
        assertEquals(2f, st.playhead, 0f)
        finishDrag()
        assertEquals(1, steps)
        assertArrayEquals(floatArrayOf(0.1f, 0.1f), gs.pins[5]!!.quad.copyOf(2), 1e-3f)
    }

    // ---------------------------------------------------------------- the corners on the picture

    @Test fun theOverlayStandsOnTheTitlesFirstFrameUntilItIsDone() {
        st.playhead = 0f
        st.playing = true
        overlay()
        assertEquals(2f, st.playhead, 0f)
        assertFalse(st.playing)
        rule.onNodeWithTag("pin:done").performClick()
        rule.waitForIdle()
        assertNull(st.pinEdit)
        assertFalse(has("pinOverlay"))
        // (its end is the first moment without it)
        rule.runOnIdle { st.playhead = 5f; st.pinEdit = 5 }
        rule.waitForIdle()
        assertEquals(2f, st.playhead, 0f)
        rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }
        rule.waitForIdle()
        assertNull("back closes it", st.pinEdit)
        assertEquals("only looked at", tracked, gs.pins[5])
    }

    @Test fun withoutAPinOrATitleThereIsNoOverlay() {
        overlay()
        assertTrue(has("pinOverlay"))
        rule.runOnIdle { gs.setPin(5, null) }
        rule.waitForIdle()
        assertFalse(has("pinOverlay"))
        rule.runOnIdle { gs.setPin(77, tracked); st.pinEdit = 77 }
        rule.waitForIdle()
        assertFalse("a title that is gone", has("pinOverlay"))
    }

    @Test fun aTouchAwayFromTheCornersMovesNothing() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(center); moveTo(Offset(width * 0.6f, height * 0.6f)); moveTo(Offset(width * 0.7f, height * 0.7f)); up()
        }
        rule.waitForIdle()
        assertEquals(tracked, gs.pins[5])
        assertEquals(0, steps)
    }

    /** Grabbed beside the corner it keeps that distance; far outside the picture it stops half a picture away. */
    @Test fun aDraggedCornerKeepsTheGripAndStopsOutsideThePicture() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.72f, height * 0.72f))
            moveTo(Offset(width * 0.77f, height * 0.77f))
            moveTo(Offset(width * 0.82f, height * 0.87f))
            up()
        }
        rule.waitForIdle()
        assertArrayEquals(floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.8f, 0.85f, 0.3f, 0.7f), gs.pins[5]!!.quad, 1e-3f)
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f)); moveTo(Offset(-width * 1f, -height * 1f)); up()
        }
        rule.waitForIdle()
        assertArrayEquals(floatArrayOf(-0.5f, -0.5f), gs.pins[5]!!.quad.copyOf(2), 0f)
        assertEquals("a step for each drag", 2, steps)
    }

    private fun startDrag() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f)); moveTo(Offset(width * 0.2f, height * 0.2f))
        }
        rule.waitForIdle()
    }
    private fun finishDrag() {
        rule.onNodeWithTag("pinOverlay").performTouchInput { moveTo(Offset(width * 0.1f, height * 0.1f)); up() }
        rule.waitForIdle()
    }

    private fun interruptCorner(
        alreadyMoved: Boolean,
        directUp: Boolean = false,
        visible: Boolean = true,
        change: () -> Unit,
    ) {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f))
            if (alreadyMoved) moveTo(Offset(width * 0.2f, height * 0.2f))
        }
        rule.runOnIdle {
            assertEquals(if (alreadyMoved) 0.2f else 0.3f, gs.pins.getValue(5).quad[0], 1e-3f)
            assertTrue(gs.savedPins()[5] === tracked)
            change()
        }
        rule.waitForIdle()
        assertEquals(visible, has("pinOverlay"))
        // The finger can still be down when the title has left the screen.
        rule.onRoot().performTouchInput {
            if (!directUp) moveTo(Offset(width * 0.1f, 90f))
            up()
        }
        rule.waitForIdle()
        assertTrue(gs.pins[5] === tracked)
        assertTrue(gs.savedPins()[5] === tracked)
        assertNotNull(gs.pins[5]?.track)
        assertEquals(0, steps)
    }

    private fun trimTitle() = st.commit(listOf(st.clips.single().copy(length = 1f)))
    private fun moveTitle() = st.commit(listOf(st.clips.single().copy(start = 4f)))
    private fun replaceTitle() = st.commit(listOf(st.clips.single().copy(kind = ClipKind.VIDEO)))

    @Test fun trimBeforeSlopCannotStripTracking() = interruptCorner(false) { trimTitle() }
    @Test fun trimBeforeReleaseRollsBackTheCorner() = interruptCorner(true, directUp = true) { trimTitle() }
    @Test fun moveBeforeSlopUsesTheNewFirstFrame() {
        interruptCorner(false) { moveTitle() }
        assertEquals(4f, st.playhead, 0f)
    }
    @Test fun movingDuringDragKeepsTrackingAndStopsInsideTheTitle() {
        interruptCorner(true) { moveTitle() }
        assertEquals(4f, st.playhead, 0f)
    }

    @Test fun reusedIdBeforeSlopHidesTheCorners() = interruptCorner(false, visible = false) { replaceTitle() }
    @Test fun reusedIdDuringDragRestoresThePin() = interruptCorner(true, visible = false) { replaceTitle() }
    @Test fun resizeBeforeSlopCannotMoveTheOldCorner() = interruptCorner(false) { wide = 220 }
    @Test fun resizeJustBeforeUpCannotCommitOldCoordinates() = interruptCorner(true, directUp = true) { wide = 220 }

    @Test fun aFreshGestureAfterResizeUsesNewDimensions() {
        interruptCorner(true) { wide = 220 }
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f))
            moveTo(Offset(width * 0.5f, height * 0.4f))
            up()
        }
        rule.waitForIdle()
        assertEquals(1, steps)
        assertArrayEquals(floatArrayOf(0.5f, 0.4f), gs.pins.getValue(5).quad.copyOf(2), 1e-3f)
        assertNull(gs.savedPins().getValue(5).track)
    }

    @Test fun aRenamedTitleKeepsItsActiveGesture() {
        startDrag()
        rule.runOnIdle { st.commit(listOf(st.clips.single().copy(name = "Ny"))) }
        finishDrag()
        assertEquals(1, steps)
        assertEquals(0.1f, gs.pins.getValue(5).quad[0], 1e-3f)
    }

    @Test fun systemCancelRestoresTracking() {
        startDrag()
        rule.onNodeWithTag("pinOverlay").performTouchInput { cancel() }
        rule.waitForIdle()
        assertTrue(gs.pins[5] === tracked)
        assertTrue(gs.savedPins()[5] === tracked)
        assertEquals(0, steps)
    }

    @Test fun aTinyMotionKeepsTracking() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f))
            moveBy(Offset(1f, -1f))
            up()
        }
        rule.waitForIdle()
        assertTrue(gs.pins[5] === tracked)
        assertEquals(0, steps)
    }

    @Test fun aReplacementBeforeSlopKeepsItsOwnCoordinates() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput { down(Offset(width * 0.3f, height * 0.3f)) }
        val replacement = CornerPin(quad.copyOf().apply { this[0] = 0.4f })
        rule.runOnIdle { gs.setPin(5, replacement) }
        finishDrag()
        assertTrue(gs.pins[5] === replacement)
        assertTrue(gs.savedPins()[5] === replacement)
        assertEquals(1, steps)
    }

    @Test fun aForgottenPinStaysForgotten() {
        startDrag()
        rule.runOnIdle { gs.forgetFor(listOf(5L)) }
        rule.waitForIdle()
        assertNull(gs.pins[5])
        assertNull(gs.savedPins()[5])
        assertEquals(0, steps)
    }

    @Test fun aLoadedPinIsNotTouched() {
        startDrag()
        val json = GradeState().apply { setPin(5, CornerPin(quad.copyOf())) }.toJson()
        val loaded = rule.runOnIdle { gs.load(json); gs.pins[5]!! }
        finishDrag()
        assertEquals(loaded, gs.pins[5])
        assertEquals(loaded, gs.savedPins()[5])
        assertEquals(0, steps)
    }

    @Test fun anEqualReplacementIsAnotherPin() {
        startDrag()
        val next = rule.runOnIdle { gs.pins[5]!!.copy().also { gs.setPin(5, it) } }
        finishDrag()
        assertEquals(next, gs.pins[5])
        assertEquals(next, gs.savedPins()[5])
        assertEquals(1, steps)
    }

    @Test fun undoOfAPinSetMidDragRestoresThePreDragPin() {
        val undos = mutableListOf<() -> Unit>()
        startDrag()
        val original = tracked
        rule.runOnIdle { gs.history = { _, undo, _ -> undos.add(undo) } }
        val next = CornerPin(FloatArray(8) { original.quad[it] * 0.9f })
        rule.runOnIdle {
            assertTrue(original != gs.pins[5])
            gs.setPin(5, next)
        }
        finishDrag()
        assertEquals(next, gs.pins[5])
        assertEquals(next, gs.savedPins()[5])
        assertEquals(1, undos.size)
        rule.runOnIdle { undos.single()() }
        assertEquals(original, gs.pins[5])
        assertEquals(original, gs.savedPins()[5])
    }

    @Test fun closingAfterALoadKeepsTheLoadedPin() {
        startDrag()
        val json = GradeState().apply { setPin(5, CornerPin(quad.copyOf())) }.toJson()
        val loaded = rule.runOnIdle { gs.load(json); gs.pins[5]!! }
        rule.waitForIdle()
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        assertFalse(has("pinOverlay"))
        assertEquals(loaded, gs.pins[5])
        assertEquals(loaded, gs.savedPins()[5])
        assertEquals(0, steps)
    }

    @Test fun aRealUndoMidDragSurvivesCancel() {
        val undos = mutableListOf<() -> Unit>()
        val start = CornerPin(quad.copyOf())
        overlay()
        rule.runOnIdle {
            gs.history = { _, undo, _ -> undos.add(undo) }
            gs.setPin(5, start)
        }
        rule.waitForIdle()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f))
            moveTo(Offset(width * 0.2f, height * 0.2f))
        }
        rule.waitForIdle()
        assertEquals(0.2f, gs.pins[5]!!.quad[0], 1e-3f)
        rule.runOnIdle { undos.single()() }
        rule.waitForIdle()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            moveTo(Offset(width * 0.1f, height * 0.1f))
            cancel()
        }
        rule.waitForIdle()
        assertEquals(tracked, gs.pins[5])
        assertEquals(tracked, gs.savedPins()[5])
        assertEquals(1, undos.size)
    }

    @Test fun anOverlayClosedUnderTheFingerPutsTheCornerBack() {
        overlay()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f)); moveTo(Offset(width * 0.2f, height * 0.2f))
        }
        rule.waitForIdle()
        assertEquals("it follows the finger", 0.2f, gs.pins[5]!!.quad[0], 1e-3f)
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        assertEquals("with its tracking", tracked, gs.pins[5])
        assertEquals(0, steps)
    }

    /** At rest every corner has its ring; the one being dragged has none, so the picture under it is seen. */
    @Test fun theDraggedCornersRingGivesWay() {
        overlay(CornerPin(quad))
        val d = rule.density.density
        // (12 dp left of a corner: on its ring, and no edge goes there)
        fun ring(x: Float, y: Float) = K75PropsPaint.of(view).shows(Color.White, (400 * x - 12) * d, 400 * y * d)
        assertTrue(ring(0.3f, 0.3f) && ring(0.3f, 0.7f))
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f)); moveTo(Offset(width * 0.2f, height * 0.4f))
        }
        rule.waitForIdle()
        assertFalse("not where it was", ring(0.3f, 0.3f))
        assertFalse("nor where it is", ring(0.2f, 0.4f))
        assertTrue("the others keep theirs", ring(0.3f, 0.7f))
        rule.onNodeWithTag("pinOverlay").performTouchInput { up() }
        rule.waitForIdle()
        assertTrue("let go", ring(0.2f, 0.4f))
    }

    /** Beside the monitor's badge when there is room for it, else from the picture's edge. */
    @Test fun theHintUsesTheWholeWidthOfANarrowPicture() {
        overlay()
        fun left() = rule.onNodeWithText(Str.t(R.string.titlepin_overlay_hint)).getUnclippedBoundsInRoot().left.value
        val beside = left()
        rule.runOnIdle { wide = 300 }
        rule.waitForIdle()
        assertEquals(102f, beside - left(), 1f)
        assertTrue(has("pin:done"))
    }

    @Test fun theMagnifierLooksWhereTheFingerIsOnAZoomedMonitor() {
        var at: LayoutCoordinates? = null
        rule.setContent {
            if (shown) Box(Modifier.size(100.dp).graphicsLayer(scaleX = 2f, scaleY = 2f).onGloballyPositioned { at = it })
        }
        rule.waitForIdle()
        val p = Offset(10f, 20f)
        val m = magnifierSource(at, p)
        assertEquals(20f, m.x, 0.01f)
        assertEquals(40f, m.y, 0.01f)
        assertEquals("no finger down", Offset.Unspecified, magnifierSource(at, Offset.Unspecified))
        assertEquals("not laid out yet", p, magnifierSource(null, p))
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        assertEquals("gone from the screen", p, magnifierSource(at, p))
    }
}

// Robolectric has no SurfaceControl for the native magnifier window.
@org.robolectric.annotation.Implements(android.widget.Magnifier::class)
class K90TitleLoupe {
    @org.robolectric.annotation.Implementation fun dismiss() {}
    @org.robolectric.annotation.Implementation fun show(x: Float, y: Float, centerX: Float, centerY: Float) {}
    @org.robolectric.annotation.Implementation fun show(x: Float, y: Float) {}
    @org.robolectric.annotation.Implementation fun update() {}
}
