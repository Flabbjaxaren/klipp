package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.LayerMask

/** F122/F123: the crop's formats and Fill work in the clip's own picture, fitted inside the project's frame. */
class CropFormatTest {
    private val e = 1e-4f

    @Test fun aFormatIsTheShapeOnScreenInTheClipsOwnPicture() {
        // 1:1 on a 4:3 picture: 0.75 of its width, all its height – 3 × 3 (the project's 16:9 played no part)
        val (w, h) = cropFormat(1f, 4f / 3f)
        assertEquals(0.75f, w, e); assertEquals(1f, h, e)
        assertEquals(1f, (w * 4f) / (h * 3f), e)
        // 9:16 on a 16:9 picture, and 16:9 on a 9:16 one
        cropFormat(9f / 16f, 16f / 9f).let { (w2, h2) -> assertEquals(9f / 16f, (w2 * 16f) / (h2 * 9f), e); assertEquals(1f, h2, e) }
        cropFormat(16f / 9f, 9f / 16f).let { (w2, h2) -> assertEquals(1f, w2, e); assertEquals(16f / 9f, (w2 * 9f) / (h2 * 16f), e) }
    }

    @Test fun fillScalesTheFittedPictureNotTheFrame() {
        val whole = LayerMask(w = 1f, h = 1f, feather = 0f)
        // a portrait clip (9:16) in a 1920×1080 project is 607.5 px wide: Fill takes it to the frame's width
        val (x, y, k) = cropFill(whole, 1920, 1080, 9f / 16f)
        assertEquals(1920f / 607.5f, k, e)
        assertEquals(960f, x, e); assertEquals(540f, y, e)
        // a picture that fills the frame: as before (the crop's own fractions)
        val c = LayerMask(cx = 0.25f, cy = 0.5f, w = 0.5f, h = 1f, feather = 0f)
        val (x2, y2, k2) = cropFill(c, 1920, 1080, null)
        assertEquals(2f, k2, e)
        assertEquals(1920 * (0.5f + 0.25f * 2f), x2, e); assertEquals(540f, y2, e)
        // an off-center crop in a fitted picture is moved by the picture's size: its center lands on the frame's
        val (x3, y3, k3) = cropFill(c.copy(w = 0.5f, h = 0.5f), 1920, 1080, 9f / 16f)
        val fw = 607.5f
        assertEquals(960f, x3 + (0.25f - 0.5f) * fw * k3, e)
        assertEquals(540f, y3, e)
    }
}
