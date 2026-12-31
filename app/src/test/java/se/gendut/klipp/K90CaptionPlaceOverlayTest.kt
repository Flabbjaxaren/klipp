package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.json.JSONObject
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
import se.gendut.klipp.engine.OverlayRenderer

/** The caption's frame over the picture, dragged with a finger: what the project gets, and what it never gets. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90CaptionPlaceOverlayTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }
    private val text = "Hello there friend"

    /** The film open with the playhead in the first caption, the picture 320 dp on its long side. */
    private fun open(portrait: Boolean = false, track: Long = 40L, style: Map<String, Any> = emptyMap(), change: (JSONObject) -> Unit = {}) {
        f.write("place", "Place") { c ->
            if (portrait) c.getJSONObject("sequence").put("width", 720).put("height", 1280)
            change(c)
        }
        f.run { openProject("place") }
        if (style.isNotEmpty()) f.run { setCaptionStyle(40L, style) }
        f.messages.clear()
        f.run { f.state.playhead = 0.5f }
        ui.show {
            Box((if (portrait) Modifier.size(180.dp, 320.dp) else Modifier.size(320.dp, 180.dp)).background(Color.Black)) {
                CaptionPlaceOverlay(f.controller, f.state, track)
            }
        }
    }

    /** The caption's block in the overlay's pixels (960 × 540 for 1280 × 720). */
    private fun block(): Rect {
        val b = OverlayRenderer.captionBounds(text, f.styleOf(), 1280, 720)!!
        return Rect(b.left * 0.75f, b.top * 0.75f, b.right * 0.75f, b.bottom * 0.75f)
    }

    private fun touch(block: TouchInjectionScope.() -> Unit) {
        rule.onNodeWithTag("capPlaceOverlay").performTouchInput(block)
        ui.settle()
    }

    /** What moves the block counts from where the finger has passed the slop: [by] is the distance after that. */
    private fun drag(from: Offset, by: Offset, slop: Offset = Offset(0f, if (by.y < 0) -60f else 60f)) =
        touch { down(from); moveBy(slop); moveBy(by); up() }

    /** A side handle held and let go at [x]. */
    private fun handle(left: Boolean, x: Float) {
        val b = block()
        touch {
            down(Offset(if (left) b.left else b.right, b.center.y))
            moveTo(Offset((x + (if (left) b.left else b.right)) / 2f, b.center.y))
            moveTo(Offset(x, b.center.y))
            up()
        }
    }

    private fun pad() = OverlayRenderer.captionPad(f.styleOf(), 720) / 1280f

    /** [act] leaves the style and the undo steps as they were. */
    private fun nothing(act: () -> Unit) {
        val style = f.styleOf()
        val steps = f.steps
        act()
        assertEquals(style, f.styleOf())
        assertEquals("no undo step", steps, f.steps)
    }

    @Test fun aCaptionAtTheBottomIsMovedUpInOneUndoStep() {
        open()
        val had = f.steps
        val before = f.styleOf().margin
        // (108 of 540 px: a fifth of the picture)
        drag(block().center, Offset(0f, -108f))
        assertEquals(before + 0.2f, f.styleOf().margin, 0.005f)
        assertEquals(had + 1, f.steps)
        // the frame follows: it is taken hold of where the block is now, and stops at the slider's end
        drag(block().center, Offset(0f, -330f))
        assertEquals(0.45f, f.styleOf().margin, 1e-4f)
        f.run { undo() }
        assertEquals(before + 0.2f, f.styleOf().margin, 0.005f)
    }

    @Test fun aCaptionAtTheTopFollowsTheFingerDown() {
        open(style = mapOf("placement" to "top"))
        val before = f.styleOf().margin
        drag(block().center, Offset(0f, 54f))
        assertEquals(before + 0.1f, f.styleOf().margin, 0.005f)
        assertNull(f.styleOf().centerY)
    }

    @Test fun aCaptionInTheMiddleGetsAHeightOfItsOwn() {
        open(style = mapOf("placement" to "middle"))
        assertNull(f.styleOf().centerY)
        drag(block().center, Offset(0f, 54f))
        assertEquals(0.6f, f.styleOf().centerY!!, 0.005f)
        // and from then on it is that height which is dragged
        drag(block().center, Offset(0f, -108f))
        assertEquals(0.4f, f.styleOf().centerY!!, 0.005f)
    }

    @Test fun bothHandlesOfACenteredCaptionSetHowWideALineIs() {
        open()
        handle(left = false, x = 768f)
        assertEquals("0.8 of the width: 0.3 on each side of the middle", 2 * (0.3f - pad()), f.styleOf().wrapWidth!!, 0.005f)
        handle(left = true, x = 288f)
        assertEquals(2 * (0.2f - pad()), f.styleOf().wrapWidth!!, 0.005f)
        // out at the picture's edge there is no limit any more
        handle(left = true, x = 2f)
        assertNull(f.styleOf().wrapWidth)
    }

    /** With no line width set there is none to take away at the picture's edge. */
    @Test fun aHandlePulledToTheEdgeOfAFreeLineChangesNothing() {
        open()
        nothing { handle(left = false, x = 957f) }
    }

    @Test fun aLeftAlignedCaptionHasItsHandleOnTheRight() {
        open(style = mapOf("align" to "left"))
        handle(left = false, x = 576f)
        assertEquals(0.6f - 0.05f - pad(), f.styleOf().wrapWidth!!, 0.005f)
        // the left end only moves the block: sideways that is nothing
        nothing { handle(left = true, x = block().left + 150f) }
    }

    @Test fun aRightAlignedCaptionHasItsHandleOnTheLeft() {
        open(style = mapOf("align" to "right"))
        handle(left = true, x = 384f)
        assertEquals(0.95f - 0.4f - pad(), f.styleOf().wrapWidth!!, 0.005f)
        nothing { handle(left = false, x = block().right - 150f) }
    }

    @Test fun touchesThatAreThePicturesLeaveTheCaptionAlone() {
        open()
        // (whole pixels, so that the way back is exact)
        val mid = Offset(480f, block().center.y.toInt().toFloat())
        val before = f.styleOf().margin
        nothing { drag(Offset(480f, 100f), Offset(0f, 108f)) }
        nothing { touch { down(mid); moveBy(Offset(0f, -8f)); up() } }
        // two fingers before it has moved: the picture's zoom
        nothing {
            touch {
                down(0, mid); down(1, Offset(200f, 100f))
                moveBy(0, Offset(0f, -100f)); moveBy(1, Offset(0f, 60f))
                up(0); up(1)
            }
        }
        // back where it was taken hold of
        nothing { touch { down(mid); moveBy(Offset(0f, -60f)); moveBy(Offset(0f, -90f)); moveBy(Offset(0f, 90f)); up() } }
        drag(mid, Offset(0f, -54f))
        assertEquals("one finger moves it", before + 0.1f, f.styleOf().margin, 0.005f)
    }

    @Test fun withNoCaptionUnderThePlayheadThereIsNothingToTakeHoldOf() {
        open()
        val mid = block().center
        ui.change { f.state.playhead = 1.5f }
        nothing { drag(mid, Offset(0f, -108f)) }
        ui.change { f.state.playhead = 0.5f; f.state.playing = true }
        nothing { drag(mid, Offset(0f, -108f)) }
        ui.change { f.state.playing = false }
        val before = f.styleOf().margin
        drag(mid, Offset(0f, -108f))
        assertEquals(before + 0.2f, f.styleOf().margin, 0.005f)
    }

    /** The project says no: it is said once, the frame goes back by itself and can be dragged again. */
    @Test fun aRefusedMoveGoesBack() {
        open()
        val at = block()
        val still = tint(at)
        f.engine.refuse("captions.setStyle", "no")
        nothing { drag(at.center, Offset(0f, -108f)) }
        assertEquals(1, f.messages.size)
        ui.pause(1600)
        assertEquals("the frame is drawn round the caption again", still, tint(at))
        f.engine.accept()
        val before = f.styleOf().margin
        drag(at.center, Offset(0f, -108f))
        assertEquals(before + 0.2f, f.styleOf().margin, 0.005f)
    }

    /** What is drawn at the right handle of [at]. */
    private fun tint(at: Rect) = pixels()[(at.right + 9f).toInt(), at.center.y.toInt()]
    private fun pixels() = rule.onNodeWithTag("capPlaceOverlay").captureToImage().toPixelMap()

    /** How many pixels in the upper half, beside the middle line, something is drawn on: a platform's outline and name. */
    private fun outline(): Int {
        val p = pixels()
        var n = 0
        for (y in 0 until p.height / 2) for (x in 0 until p.width / 2 - 12) if (p[x, y] != Color.Black) n++
        return n
    }

    @Test fun aPortraitPictureShowsThePlatformsAreaUnlessOneIsShownAlready() {
        open(portrait = true)
        val first = outline()
        assertTrue("$first", first > 100)
        ui.change { f.state.captionFitZone = "stories" }
        val stories = outline()
        assertTrue("$stories", stories > 100)
        ui.change { f.state.safeZone = "stories" }
        assertEquals("the picture has its own outline then", 0, outline())
    }

    @Test fun aLandscapePictureHasNoPlatformsArea() {
        open()
        assertEquals(0, outline())
    }

    /** A word at a time the frame is round the word that shows, so the line's own end is out of reach. */
    @Test fun aWordAtATimeHasTheFrameRoundThatWord() {
        open(style = mapOf("wordColor" to "#ffd400ff", "wordCount" to 1))
        val whole = block()
        // (within reach of the whole line's left handle)
        nothing { drag(Offset(whole.left - 40f, whole.center.y), Offset(0f, -108f)) }
        val before = f.styleOf().margin
        drag(whole.center, Offset(0f, -108f))
        assertEquals(before + 0.2f, f.styleOf().margin, 0.005f)
    }

    @Test fun aTrackThatIsGoneHasNoFrame() {
        open(track = 77L)
        assertFalse(ui.has("capPlaceOverlay"))
    }

    @Test fun aBlankCaptionHasNoFrame() {
        open(change = { c -> c.getJSONObject("sequence").getJSONArray("captions").getJSONObject(0).put("text", "  ") })
        nothing { drag(block().center, Offset(0f, -108f)) }
        assertTrue(ui.has("capPlaceOverlay"))
    }
}
