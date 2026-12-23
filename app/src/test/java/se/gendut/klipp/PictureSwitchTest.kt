package se.gendut.klipp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.*

class PictureSwitchTest {
    private fun layer(id: Long) = Layer("V$id", listOf(Seg(1.0, 2.0, SegSrc.Media(7, 0.0, 1.0),
        ClipSnap(id, 7, "clip", 1.0, 2.0, 0.0, 1.0, null))))
    private val flat = LayerPlan(640, 360, 4.0, listOf(layer(10)))
    private val stack = flat.copy(layers = (10L downTo 1L).map { layer(it) })

    @Test fun eitherDirectionEvenWhenClipsShareOneFile() {
        assertTrue(PictureSwitch.needed(flat, stack, 1.0, false))
        assertTrue(PictureSwitch.needed(stack, flat, 2.0, false))
        assertFalse(PictureSwitch.needed(stack, stack, 2.0, false))
        assertFalse(PictureSwitch.needed(flat, stack, 3.0, false))
        assertFalse(PictureSwitch.needed(null, stack, 2.0, true))
        assertTrue(PictureSwitch.needed(stack, stack, 2.0, true))
    }

    @Test fun anotherBlendKeepsTheTexture() {
        val blend = LayerFx(blend = BlendMode.DIFFERENCE)
        assertTrue(PictureSwitch.routeChanged(null, blend))
        assertTrue(PictureSwitch.routeChanged(blend, LayerFx()))
        assertFalse(PictureSwitch.routeChanged(blend, LayerFx(blend = BlendMode.SCREEN)))
        assertTrue(PictureSwitch.needed(stack, stack, 2.0, false) { it == 8L })
        assertFalse(PictureSwitch.needed(stack, stack, 3.0, false) { it == 8L })
    }

    @Test fun maskEdgesButNotSliderMoves() {
        val mask = LayerFx(mask = LayerMask())
        assertTrue(PictureSwitch.routeChanged(null, mask))
        assertTrue(PictureSwitch.routeChanged(mask, null))
        assertFalse(PictureSwitch.routeChanged(mask, LayerFx(mask = LayerMask(w = 0.3f))))
    }

    @Test fun titleMovesWithTheWholePicture() {
        val title = Overlay.Title(TextSnap("A", 32.0, null, null))
        val item = OverlayItem(1.0, 3.0, title, flat.layers.single().segs.single().clip)
        val titled = flat.copy(layers = listOf(layer(1)), overlays = listOf(item))
        assertTrue(PictureSwitch.needed(flat, titled, 2.0, false))
        assertTrue(PictureSwitch.needed(titled, flat, 2.0, false))
    }

    @Test fun allLayersMustStayReadyTogether() {
        val gate = PictureSwitch.Gate()
        repeat(2) { assertFalse(gate.done(30, false, true, true)) }
        assertFalse(gate.done(70, false, true, false))
        assertFalse(gate.done(90, false, false, true))
        repeat(2) { assertFalse(gate.done(120, false, true, true)) }
        assertTrue(gate.done(150, false, true, true))
    }

    @Test fun leaveOnScrubOrTimeout() {
        val gate = PictureSwitch.Gate()
        assertFalse(gate.done(1499, false, false, false))
        assertTrue(gate.done(1500, false, false, false))
        assertTrue(PictureSwitch.Gate().done(0, true, false, false))
    }
}
