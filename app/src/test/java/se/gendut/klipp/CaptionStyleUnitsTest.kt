package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.OverlayRenderer

/** The parts under the caption style's low sheet: the lines the stepper goes through, the drag in the picture, the pinned sheet. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class CaptionStyleUnitsTest {
    @get:Rule val rule = createComposeRule()

    private val lines = CaptionLines.of(listOf(
        UiCaption(3, 6f, 8f, "tre", track = 10), UiCaption(1, 0.5f, 2f, "ett", track = 10), UiCaption(2, 2f, 4f, "två", track = 10), UiCaption(9, 1f, 3f, "annat spår", track = 11),
    ), 10)

    @Test fun theLinesOfATrackInOrder() {
        assertEquals(listOf(1L, 2L, 3L), lines.map { it.id })
        // the line that shows: from its start up to its end – a line that starts where another ends takes over there
        assertEquals(-1, CaptionLines.at(lines, 0.2f))
        assertEquals(0, CaptionLines.at(lines, 0.5f))
        assertEquals(0, CaptionLines.at(lines, 1.99f))
        assertEquals(1, CaptionLines.at(lines, 2f))
        assertEquals(-1, CaptionLines.at(lines, 4f))
        assertEquals(-1, CaptionLines.at(lines, 5f))
        assertEquals(2, CaptionLines.at(lines, 7.9f))
        assertEquals(-1, CaptionLines.at(lines, 8f))
    }

    @Test fun nextAndPreviousFromALineAndFromBetweenLines() {
        assertEquals(0, CaptionLines.next(lines, 0f))
        assertEquals(1, CaptionLines.next(lines, 0.5f))
        assertEquals(2, CaptionLines.next(lines, 2f))
        assertEquals(2, CaptionLines.next(lines, 5f))
        assertEquals(-1, CaptionLines.next(lines, 6f))
        assertEquals(-1, CaptionLines.prev(lines, 0.2f))
        assertEquals(-1, CaptionLines.prev(lines, 1f))
        assertEquals(0, CaptionLines.prev(lines, 2f))
        assertEquals(1, CaptionLines.prev(lines, 5f))
        assertEquals(1, CaptionLines.prev(lines, 7f))
        assertEquals(2, CaptionLines.prev(lines, 9f))
        // "play the line": the one at the playhead, else the next, else the last
        assertEquals(1L, CaptionLines.toPlay(lines, 0f)!!.id)
        assertEquals(2L, CaptionLines.toPlay(lines, 3f)!!.id)
        assertEquals(3L, CaptionLines.toPlay(lines, 5f)!!.id)
        assertEquals(3L, CaptionLines.toPlay(lines, 20f)!!.id)
        assertNull(CaptionLines.toPlay(emptyList(), 1f))
    }

    @Test fun aCaptionMovedInThePictureSetsWhatTheSlidersSet() {
        // at the bottom: down = a smaller distance from the edge, up = a larger one, within the slider's reach
        val bottom = CaptionStyle(anchor = "bottom", margin = 0.08f)
        assertEquals(0.03f, CaptionDrag.moved(bottom, 0.05f).margin, 1e-5f)
        assertEquals(0.28f, CaptionDrag.moved(bottom, -0.2f).margin, 1e-5f)
        assertEquals(0f, CaptionDrag.moved(bottom, 0.5f).margin, 0f)
        assertEquals(0.45f, CaptionDrag.moved(bottom, -0.9f).margin, 0f)
        assertNull("still placed from the bottom", CaptionDrag.moved(bottom, -0.9f).centerY)
        // at the top the other way
        val top = CaptionStyle(anchor = "top", margin = 0.08f)
        assertEquals(0.18f, CaptionDrag.moved(top, 0.1f).margin, 1e-5f)
        assertEquals(0f, CaptionDrag.moved(top, -0.3f).margin, 0f)
        // placed by its center: the center
        val under = CaptionStyle(anchor = "middle", centerY = 0.6f)
        assertEquals(0.7f, CaptionDrag.moved(under, 0.1f).centerY!!, 1e-5f)
        // (within what the height slider reaches)
        assertEquals(0.9f, CaptionDrag.moved(under, 0.9f).centerY!!, 0f)
        assertEquals(0.3f, CaptionDrag.moved(under, -0.9f).centerY!!, 0f)
        // a center outside that (a fit to a safe area can put it there) isn't pulled in by a touch: it only goes inwards
        val high = CaptionStyle(anchor = "middle", centerY = 0.2f)
        assertEquals(0.2f, CaptionDrag.moved(high, -0.1f).centerY!!, 0f)
        assertEquals(0.25f, CaptionDrag.moved(high, 0.05f).centerY!!, 1e-5f)
        assertEquals(0.3f, CaptionDrag.moved(CaptionStyle(anchor = "middle"), -0.4f).centerY!!, 0f)
        // in the middle: a center of its own from then on
        assertEquals(0.4f, CaptionDrag.moved(CaptionStyle(anchor = "middle"), -0.1f).centerY!!, 1e-5f)
        // what is set: only what changed, as the sliders name it
        assertEquals(mapOf<String, Any>("margin" to CaptionDrag.moved(bottom, -0.2f).margin.toDouble()), CaptionDrag.values(bottom, CaptionDrag.moved(bottom, -0.2f)))
        assertEquals(mapOf<String, Any>("centerY" to 0.7f), CaptionDrag.values(under, under.copy(centerY = 0.7f)))
        assertEquals(emptyMap<String, Any>(), CaptionDrag.values(bottom, CaptionDrag.moved(bottom, 0f)))
        assertEquals(mapOf<String, Any>("wrapWidth" to 0.5f), CaptionDrag.values(bottom, bottom.copy(wrapWidth = 0.5f)))
        assertEquals(mapOf<String, Any>("wrapWidth" to -1f), CaptionDrag.values(bottom.copy(wrapWidth = 0.5f), bottom))
    }

    @Test fun aSideHandleSetsTheLineWidth() {
        val c = CaptionStyle(align = "center")
        // centered: twice the distance from the middle, less what the block has outside its text – from either side
        assertEquals(0.5f, CaptionDrag.wrapAt(c, 0.76f, 0.01f)!!, 1e-5f)
        assertEquals(0.5f, CaptionDrag.wrapAt(c, 0.24f, 0.01f)!!, 1e-5f)
        assertEquals("never narrower than the slider goes", 0.2f, CaptionDrag.wrapAt(c, 0.5f, 0.01f)!!, 0f)
        assertNull("at the far end: as wide as lines get", CaptionDrag.wrapAt(c, 0.99f, 0.01f))
        // from the side the lines start at
        assertEquals(0.5f, CaptionDrag.wrapAt(CaptionStyle(align = "left"), 0.56f, 0.01f)!!, 1e-5f)
        assertEquals(0.5f, CaptionDrag.wrapAt(CaptionStyle(align = "right"), 0.44f, 0.01f)!!, 1e-5f)
        assertEquals(true to true, CaptionDrag.handles(c))
        assertEquals(false to true, CaptionDrag.handles(CaptionStyle(align = "left")))
        assertEquals(true to false, CaptionDrag.handles(CaptionStyle(align = "right")))
    }

    /**
     * What a finger takes hold of: a handle at the block's end, the block everywhere else. On a short block – a word,
     * or any block in the small picture of a phone held sideways – the handles' reach covered all of it: a drag meant
     * to move the caption set its line width.
     */
    @Test fun aShortBlockCanStillBeMoved() {
        val reach = 66f
        // a wide block: its ends are the handles', the rest moves it
        val wide = androidx.compose.ui.geometry.Rect(200f, 500f, 800f, 560f)
        assertEquals(CaptionDrag.Grab.LEFT, CaptionDrag.grab(Offset(210f, 530f), wide, reach, true, true))
        assertEquals(CaptionDrag.Grab.LEFT, CaptionDrag.grab(Offset(160f, 540f), wide, reach, true, true))
        assertEquals(CaptionDrag.Grab.RIGHT, CaptionDrag.grab(Offset(790f, 530f), wide, reach, true, true))
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(500f, 530f), wide, reach, true, true))
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(280f, 530f), wide, reach, true, true))
        // (a low block is a finger high; beyond that the touch is the picture's)
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(500f, 590f), wide, reach, true, true))
        assertNull(CaptionDrag.grab(Offset(500f, 640f), wide, reach, true, true))
        assertNull(CaptionDrag.grab(Offset(100f, 530f), wide, reach, true, true))
        // a short block (90 px, as measured on the phone): its middle still moves it – both handles reached there
        val short = androidx.compose.ui.geometry.Rect(578f, 500f, 668f, 590f)
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(623f, 545f), short, reach, true, true))
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(610f, 520f), short, reach, true, true))
        assertEquals(CaptionDrag.Grab.LEFT, CaptionDrag.grab(Offset(585f, 545f), short, reach, true, true))
        assertEquals(CaptionDrag.Grab.LEFT, CaptionDrag.grab(Offset(540f, 545f), short, reach, true, true))
        assertEquals(CaptionDrag.Grab.RIGHT, CaptionDrag.grab(Offset(660f, 545f), short, reach, true, true))
        assertEquals(CaptionDrag.Grab.RIGHT, CaptionDrag.grab(Offset(700f, 545f), short, reach, true, true))
        // lines that start at the left have the one handle, at their free end: the other end moves the block
        assertEquals(CaptionDrag.Grab.MOVE, CaptionDrag.grab(Offset(210f, 530f), wide, reach, false, true))
        assertNull(CaptionDrag.grab(Offset(160f, 540f), wide, reach, false, true))
        assertEquals(CaptionDrag.Grab.RIGHT, CaptionDrag.grab(Offset(790f, 530f), wide, reach, false, true))
    }

    /** The frame in the picture is the block as drawn: it follows the style being dragged to, and the stacking of several tracks. */
    @Test fun theBlockFollowsTheMoveTheWidthAndTheStacking() {
        val st = CaptionStyle(anchor = "bottom", margin = 0.08f)
        val text = "Det här är en rad undertext som är ganska lång"
        val at = OverlayRenderer.captionBounds(text, st, 1080, 1920)!!
        val up = OverlayRenderer.captionBounds(text, CaptionDrag.moved(st, -0.1f), 1080, 1920)!!
        assertEquals("a tenth of the frame up", -192f, up.top - at.top, 1f)
        assertEquals(at.height(), up.height(), 0.5f)
        val narrow = OverlayRenderer.captionBounds(text, st.copy(wrapWidth = 0.4f), 1080, 1920)!!
        assertTrue("narrower lines, more of them: $narrow from $at", narrow.width() < at.width() && narrow.height() > at.height())
        assertTrue("inside the width set, with the plate's padding", narrow.width() <= 0.4f * 1080 + 2 * OverlayRenderer.captionPad(st, 1920) + 1f)
        val stacked = OverlayRenderer.captionBounds(text, st, 1080, 1920, shift = -0.1f)!!
        assertEquals(-192f, stacked.top - at.top, 1f)
        // what is outside the text: the plate's padding, else the outline, else nothing
        assertEquals(54f * (1920 / 1080f) * 0.3f, OverlayRenderer.captionPad(st, 1920), 0.01f)
        assertEquals(6f * (1920 / 1080f), OverlayRenderer.captionPad(st.copy(background = false, outline = 6f), 1920), 0.01f)
        assertEquals(0f, OverlayRenderer.captionPad(st.copy(background = false), 1920), 0f)
    }

    /**
     * A sheet pinned to its content's height: exactly that high, not raised by its handle or a push up, back to where it
     * rested when it is let go, and closed by a pull down.
     */
    @Test fun aPinnedSheetHasItsContentsHeight() {
        val pin = mutableStateOf<Dp?>(240.dp)
        var dismissed = 0
        var closing = 0
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.fillMaxSize().background(K.Bg).testTag("editor"))
                    DockSheet("sheet", { dismissed++ }, pinned = pin.value, onClosing = { closing++ }) { _ -> Box(Modifier.fillMaxWidth().height(100.dp).testTag("inside")) }
                }
            }
        }
        rule.waitForIdle()
        fun h() = rule.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.height / rule.density.density
        val root = rule.onNodeWithTag("editor").fetchSemanticsNode().boundsInRoot.height / rule.density.density
        assertEquals(240f, h(), 1f)
        rule.onNodeWithTag("dockHandle").performClick()
        rule.waitForIdle()
        assertEquals("the handle doesn't raise it", 240f, h(), 1f)
        rule.onNodeWithTag("inside").performTouchInput { down(center); moveBy(Offset(0f, -40f)); moveBy(Offset(0f, -200f)); up() }
        rule.waitForIdle()
        assertEquals("nor a push up", 240f, h(), 1f)
        // a small pull down: back
        rule.onNodeWithTag("inside").performTouchInput { down(center); moveBy(Offset(0f, 30f)); moveBy(Offset(0f, 20f)); advanceEventTime(400); up() }
        rule.waitForIdle()
        assertEquals(240f, h(), 1f)
        assertEquals(0, dismissed)
        // another height asked for: that one
        rule.runOnUiThread { pin.value = 300.dp }
        rule.waitForIdle()
        assertEquals(300f, h(), 1f)
        // let go: expanded, where it rested – and its handle lowers and raises it again
        rule.runOnUiThread { pin.value = null }
        rule.waitForIdle()
        assertEquals(DOCK_HIGH, h() / root, 0.02f)
        rule.onNodeWithTag("dockHandle").performClick()
        rule.waitForIdle()
        assertEquals(DOCK_LOW, h() / root, 0.02f)
        // pinned again and pulled well down: it closes
        rule.runOnUiThread { pin.value = 240.dp }
        rule.waitForIdle()
        assertEquals(240f, h(), 1f)
        assertEquals(0, closing)
        rule.onNodeWithTag("inside").performTouchInput { down(center); moveBy(Offset(0f, 60f)); moveBy(Offset(0f, 300f)); advanceEventTime(400); up() }
        rule.waitForIdle()
        assertEquals(1, closing)
        assertEquals(1, dismissed)
    }

    @Test fun whereAPinnedSheetClosesFrom() {
        // (its one height is both its states)
        assertFalse(dockCloses(0.38f, 0f, 0.38f, 0.38f))
        assertFalse(dockCloses(0.38f - 0.02f, 0f, 0.38f, 0.38f))
        assertTrue(dockCloses(0.38f - DOCK_CLOSE_PULL - 0.01f, 0f, 0.38f, 0.38f))
        assertTrue("flung down from under its height", dockCloses(0.37f, -2f, 0.38f, 0.38f))
        assertFalse("a fling up never closes", dockCloses(0.37f, 2f, 0.38f, 0.38f))
    }
}
