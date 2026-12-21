package se.gendut.klipp

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The program surface's own size: the largest the picture can be shown on the screen, at most the sequence's. */
class ProgramBufferTest {
    @Test fun aPortraitProjectOnAPhoneIsItsOwnSize() {
        // 1080×2376 window: a 1080×1920 picture fits upright at full size
        assertEquals(IntSize(1080, 1920), programBufferSize(1080, 1920, 1080, 2376))
        // the same sideways (the window turned): the same size
        assertEquals(IntSize(1080, 1920), programBufferSize(1080, 1920, 2376, 1080))
    }

    @Test fun aLargerProjectIsFittedToTheScreen() {
        // 4K landscape on a 1260×2772 phone: full screen sideways is 2240×1260
        assertEquals(IntSize(2240, 1260), programBufferSize(3840, 2160, 1260, 2772))
        // 4K portrait: upright
        assertEquals(IntSize(1260, 2240), programBufferSize(2160, 3840, 1260, 2772))
    }

    @Test fun sizesAreEvenAndUnknownIsNull() {
        val s = programBufferSize(1001, 1001, 1080, 2376)!!
        assertEquals(0, s.width % 2); assertEquals(0, s.height % 2)
        assertNull(programBufferSize(0, 1080, 1080, 2376))
        assertNull(programBufferSize(1920, 1080, 0, 0))
    }

    @Test fun smallMonitorFitsVisiblePixelsInBothOrientations() {
        assertEquals(IntSize(270, 480), monitorBufferSize(IntSize(1080, 1920), IntSize(216, 384), false))
        assertEquals(IntSize(840, 474), monitorBufferSize(IntSize(1920, 1080), IntSize(768, 432), false))
        assertEquals(IntSize(270, 480), monitorBufferSize(IntSize(1080, 1920), IntSize(215, 383), false))
    }

    @Test fun zoomAndFullscreenKeepResolutionAndUnknownSizesAreSafe() {
        val full = IntSize(1080, 1920)
        assertEquals(full, monitorBufferSize(full, IntSize(216, 384), true))
        assertEquals(full, monitorBufferSize(full, IntSize(1260, 2240), false))
        assertEquals(full, monitorBufferSize(full, IntSize.Zero, false))
        assertNull(monitorBufferSize(null, full, false))
    }

    @Test fun fullscreenDoesNotShrinkToThePreRotationViewport() {
        for ((width, height) in listOf(1920 to 1080, 3840 to 2160, 1080 to 1920)) {
            val full = programBufferSize(width, height, 1260, 2772)!!
            val narrow = if (width > height) IntSize(1260, 709) else IntSize(709, 1260)
            for (viewport in listOf(IntSize.Zero, narrow, full)) {
                assertEquals(full, monitorBufferSize(full, viewport, texture = false, fullscreen = true))
            }
            // (the editor's: the step that covers the monitor, at most a sixteenth more)
            val b = monitorBufferSize(full, narrow, texture = false)!!
            org.junit.Assert.assertTrue("$b for $narrow", b.width >= narrow.width && b.height >= narrow.height && b.width <= narrow.width + full.width / 16 + 2)
        }
    }

    @Test fun theSizeStandsWhilePlayingAndDoesNotFlickerAroundAStep() {
        val full = IntSize(1920, 1080)
        fun view(w: Int) = IntSize(w, w * 9 / 16)
        val m = MonitorSizes()
        fun pick(w: Int, playing: Boolean = false, max: IntSize = full, texture: Boolean = false, fullscreen: Boolean = false) = m.pick(max, view(w), texture, fullscreen, playing)!!.width
        // not measured yet: the full size, and playback doesn't hold on to it
        assertEquals(1920, m.pick(full, IntSize.Zero, false, false, true)!!.width)
        assertEquals(1080, pick(1032, playing = true))
        // larger and smaller while playing: as it is; paused, what the monitor needs
        assertEquals(1080, pick(1900, playing = true)); assertEquals(1080, pick(500, playing = true))
        assertEquals(1920, pick(1900)); assertEquals(1080, pick(1032))
        // a little under the step below: stands; clearly smaller: follows; larger: at once, never softer than the monitor
        assertEquals(1080, pick(950)); assertEquals(960, pick(860)); assertEquals(1080, pick(970))
        // another format, a zoom, full screen: never the held size
        assertEquals(1080, m.pick(IntSize(1080, 1920), IntSize(1080, 1920), false, false, true)!!.width)
        assertEquals(1920, pick(1032, playing = true, texture = true)); assertEquals(1920, pick(1032, playing = true, fullscreen = true))
    }
}
