package se.gendut.klipp

import androidx.compose.ui.unit.IntSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The program surface's own size: full (the largest the picture can be shown on the screen, at most the sequence's), and the editor's. */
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

    // ---------------------------------------------------------------- the editor's, by the format alone

    @Test fun theEditorsSurfaceHasThePixelsOf720pInTheFormatsShape() {
        assertEquals(IntSize(1280, 720), editorBufferSize(1920, 1080))
        assertEquals(IntSize(1280, 720), editorBufferSize(3840, 2160))
        assertEquals(IntSize(720, 1280), editorBufferSize(1080, 1920))
        assertEquals(IntSize(960, 960), editorBufferSize(1080, 1080))
        for ((w, h) in listOf(1920 to 1080, 1080 to 1350, 4096 to 1716, 1001 to 1003, 7680 to 4320)) {
            val b = editorBufferSize(w, h)!!
            assertEquals("$b", 0, b.width % 2 + b.height % 2)
            // (rounded to whole pixels: a row more at the most)
            assertTrue("$b", b.width * b.height <= 1280 * 720 + maxOf(b.width, b.height))
            assertEquals("$b", w.toDouble() / h, b.width.toDouble() / b.height, 0.01)
        }
    }

    @Test fun aSmallFormatIsNotMadeLargerAndAnUnknownOneIsNull() {
        assertEquals(IntSize(1280, 720), editorBufferSize(1280, 720))
        assertEquals(IntSize(640, 360), editorBufferSize(640, 360))
        assertNull(editorBufferSize(0, 1080))
        assertNull(editorBufferSize(1920, 0))
    }

    // ---------------------------------------------------------------- a layer's, in the picture

    @Test fun aLayersTextureIsItsPictureFittedInTheWholeOne() {
        assertEquals(IntSize(1280, 720), fittedIn(IntSize(1280, 720), 3840f, 2160f))
        assertEquals(IntSize(405, 720), fittedIn(IntSize(1280, 720), 1080f, 1920f))
        assertEquals(IntSize(720, 405), fittedIn(IntSize(720, 1280), 1920f, 1080f))
        assertEquals("never nothing", 1, fittedIn(IntSize(720, 1280), 10000f, 1f).height)
    }
}
