package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.TitleLook
import se.gendut.klipp.engine.TitleTemplate

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h640dp-mdpi")
class K90TitlePreviewTest {
    @get:Rule val rule = createComposeRule()

    private var text by mutableStateOf("HHHH")
    private var color by mutableIntStateOf(0xFF0000)
    private var replay by mutableIntStateOf(0)

    @Before fun manualClock() {
        rule.mainClock.autoAdvance = false
    }

    private fun show(playing: Boolean) {
        rule.setContent {
            TitlePreview(
                look = TitleLook(),
                text = text,
                modifier = Modifier.width(320.dp).testTag("preview"),
                color = color,
                playing = playing,
                replayKey = replay,
            )
        }
        advance(100)
    }

    private fun advance(ms: Long) = rule.mainClock.advanceTimeBy(ms)

    private fun change(block: () -> Unit) {
        rule.runOnIdle(block)
        advance(64)
        rule.waitForIdle()
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    /** Positions of clearly red (shift 16) or green (shift 8) pixels. */
    private fun mask(shift: Int = 16): List<Int> {
        val bitmap = rule.onNodeWithTag("preview").captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val shifts = intArrayOf(16, 8, 0)
        return pixels.indices.filter { i ->
            shifts.all { s ->
                val channel = (pixels[i] shr s) and 255
                if (s == shift) channel > 180 else channel < 80
            }
        }
    }

    @Test fun pausedTextIsStillAndCanChangeColor() {
        show(playing = false)
        val red = mask()
        assertTrue(red.isNotEmpty())
        advance(3_100)
        assertEquals(red, mask())

        change { color = 0x00FF00 }
        assertTrue(mask(8).isNotEmpty())
        assertTrue(mask().isEmpty())
    }

    @Test fun replayKeyRestartsDuringGap() {
        show(playing = true)
        assertTrue(mask().isNotEmpty())
        advance(3_100)
        assertTrue(mask().isEmpty())

        change { replay++ }
        assertTrue(mask().isNotEmpty())
    }

    @Test fun blankTextShowsSample() {
        text = "   "
        show(playing = false)
        val blank = mask()
        assertTrue(blank.isNotEmpty())

        change { text = sampleText(TitleTemplate.FREE) }
        assertEquals(blank, mask())

        change { text = "I" }
        assertNotEquals(blank, mask())
    }

    @Test fun stoppingDuringTheGapShowsTheEditedFrameAndResumingLoopsAgain() {
        var running by mutableStateOf(true)
        rule.setContent {
            TitlePreview(TitleLook(), text, Modifier.width(320.dp).testTag("preview"), color, playing = running)
        }
        advance(3_200)
        assertTrue(mask().isEmpty())
        change { running = false }
        val still = mask()
        assertTrue(still.isNotEmpty())
        change { text = "I"; color = 0x00FF00 }
        val edited = mask(8)
        assertTrue(edited.isNotEmpty())
        assertNotEquals(still, edited)
        assertTrue(mask().isEmpty())
        advance(3_100)
        assertEquals(edited, mask(8))
        change { running = true }
        assertEquals(edited, mask(8))
        advance(3_100)
        assertTrue(mask(8).isEmpty())
        advance(800)
        assertEquals(edited, mask(8))
    }

    private fun returnFrom(x: Int, y: Int) {
        var away by mutableStateOf(false)
        rule.setContent {
            Box(Modifier.size(320.dp, 180.dp).clipToBounds()) {
                TitlePreview(TitleLook(), text, Modifier.offset(
                    if (away) x.dp else 0.dp, if (away) y.dp else 0.dp
                ).width(320.dp).testTag("preview"), color)
            }
        }
        advance(100)
        val visible = mask()
        assertTrue(visible.isNotEmpty())
        change { away = true }
        advance(2_900)
        // The original loop would still be in the blank interval when the card returns.
        change { away = false }
        assertEquals(visible, mask())
        advance(3_100)
        assertTrue(mask().isEmpty())
        advance(800)
        assertEquals(visible, mask())
    }

    @Test fun returnsFromPageOnRight() = returnFrom(321, 0)
    @Test fun returnsFromPageOnLeft() = returnFrom(-321, 0)
    @Test fun returnsFromBelowParent() = returnFrom(0, 181)
    @Test fun returnsFromAboveParent() = returnFrom(0, -181)
}
