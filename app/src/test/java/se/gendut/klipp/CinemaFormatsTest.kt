package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class CinemaFormatsTest {
    private fun size(l: List<Preset>, r: String) = l.first { it.key == "cine$r" }.let { it.w to it.h }

    @Test fun theFormatsAreCutFromTheClipsOwnPicture() {
        // a MotionCam open gate: the whole sensor's width for the wide ones
        val open = cinemaPresets(4096, 3072, fromSource = true)
        assertEquals(4096 to 1712, size(open, "2.39"))
        assertEquals(4096 to 2864, size(open, "1.43"))
        assertEquals(9, open.size)
        assertTrue(open.first { it.key == "cine2.39" }.label.startsWith("Bio 2.39"))
    }

    @Test fun fromTheFrameTheTallerOnesKeepTheHeight() {
        val hd = cinemaPresets(1920, 1080)
        assertEquals(1792 to 1080, size(hd, "1.66"))
        assertEquals(1920 to 800, size(hd, "2.39"))
        // a project already wide doesn't shrink the taller ones (taken as 16:9)
        assertEquals(1792 to 1080, size(cinemaPresets(1920, 800), "1.66"))
        for (p in hd) assertTrue("${p.key} even", p.w % 2 == 0 && p.h % 2 == 0)
    }
}
