package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.Occlusion
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CutSeek
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Ramp
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc

/** When an upper layer hides the picture below (its film is then skipped in the preview), and how long a mark lasts. */
class OcclusionTest {
    private val source = SegSrc.Media(1, 0.0, 1.0)
    private val clip = ClipSnap(1, 1, "test", 0.0, 4.0, 0.0, 1.0, null)
    private val seg = Seg(0.0, 4.0, source, clip)

    @Test fun neverSkipFilmAcrossAnAnimatedRevealOrFade() {
        val keys = listOf(Kf(0, 1.1, listOf(100.0)), Kf(1, 1.2, listOf(20.0)), Kf(2, 1.3, listOf(100.0)))
        for (key in listOf(KfKeys.SCALE, KfKeys.OPACITY, KfKeys.POSITION, KfKeys.ROTATION)) {
            val moving = seg.copy(clip = clip.copy(kf = mapOf(key to keys)))
            assertFalse(Occlusion.stable(moving, 1.0, 1.5))
            assertTrue(Occlusion.stable(moving, 1.4, 1.9))
        }
        assertFalse(Occlusion.stable(seg.copy(ramp = Ramp(1.1, 1.3, 0f, 1f)), 1.0, 1.5))
        assertFalse(Occlusion.stable(seg, -0.1, 0.4))
        assertFalse(Occlusion.stable(seg, 3.5, 4.0))
        assertTrue(Occlusion.stable(seg, 1.0, 1.5))
    }

    @Test fun fullCoverCanHideOnlyTheUniqueLowerTail() {
        val layer = se.gendut.klipp.engine.Layer("V1", listOf(seg))
        val single = Occlusion.repeatedIds(listOf(layer))
        val repeated = Occlusion.repeatedIds(listOf(layer, layer.copy(name = "V2")))
        assertTrue(Occlusion.stableBelow(seg, 3.8, 4.3, true, single))
        assertFalse(Occlusion.stableBelow(seg, 3.8, 4.3, false, single))
        assertFalse(Occlusion.stableBelow(seg, 3.8, 4.3, true, repeated))
        assertFalse(Occlusion.stableBelow(seg, 4.0, 4.3, true, single))
        assertFalse(Occlusion.stableBelow(seg.copy(ramp = Ramp(3.9, 4.0, 1f, 0f)), 3.8, 4.3, true, single))
        assertFalse(Occlusion.stable(seg, 3.8, 4.3))
    }

    @Test fun directStartOnlyAtTheUntrimmedOrigin() {
        assertTrue(CutSeek.directOrigin(0.0, seg))
        assertFalse(CutSeek.directOrigin(1.0 / 60, seg))
        assertFalse(CutSeek.directOrigin(0.0, seg.copy(cut = true)))
        assertFalse(CutSeek.directOrigin(0.0, seg.copy(src = SegSrc.Media(1, 2.0, 1.0))))
        assertFalse(CutSeek.directOrigin(0.0, seg.copy(src = SegSrc.Media(1, 0.0, 0.5))))
    }

    private fun covers(vw: Double = 3840.0, vh: Double = 2160.0, scale: Double = 1.0, dx: Double = 0.0, dy: Double = 0.0, rot: Double = 0.0,
                       alpha: Float = 1f, plain: Boolean = true, noAlpha: Boolean = true, geom: Boolean = true) =
        Occlusion.covers(1920.0, 1080.0, vw, vh, scale, dx, dy, rot, alpha, plain, noAlpha, geom)

    @Test fun fullFrameOpaqueCovers() {
        assertTrue(covers())
        assertTrue("zoomed in and moved a little: still covers", covers(scale = 1.2, dx = 50.0, dy = -30.0))
    }

    @Test fun anythingSeeThroughDoesNot() {
        assertFalse("smaller (picture in picture)", covers(scale = 0.8))
        assertFalse("moved off the edge", covers(dx = 10.0))
        assertFalse("rotated", covers(rot = 3.0))
        assertFalse("fading", covers(alpha = 0.98f))
        assertFalse("blend mode", covers(plain = false))
        assertFalse("key or mask", covers(noAlpha = false))
        assertFalse("transition geometry", covers(geom = false))
        assertFalse("other shape: letterboxed (2.39:1 in 16:9)", covers(vw = 2592.0, vh = 1080.0))
        assertFalse("unknown size", covers(vw = 0.0))
    }

    /** Two 2.4:1 clips in a 16:9 sequence: the upper one hides the lower one (both letterboxed the same). */
    @Test fun sameShapeLayerHidesTheClipBelow() {
        val cover = Occlusion.box(3840.0, 2160.0, 2592.0, 1080.0, 1.0, 0.0, 0.0, 0.0)
        assertTrue(cover.contains(Occlusion.box(3840.0, 2160.0, 6240.0, 2600.0, 1.0, 0.0, 0.0, 0.0)))
        assertFalse("16:9 below sticks out above and below", cover.contains(Occlusion.box(3840.0, 2160.0, 3840.0, 2160.0, 1.0, 0.0, 0.0, 0.0)))
        assertFalse("below moved up", cover.contains(Occlusion.box(3840.0, 2160.0, 2592.0, 1080.0, 1.0, 0.0, -40.0, 0.0)))
        assertFalse("below rotated", cover.contains(Occlusion.box(3840.0, 2160.0, 2592.0, 1080.0, 1.0, 0.0, 0.0, 5.0)))
        assertTrue("below smaller (picture in picture under it)", cover.contains(Occlusion.box(3840.0, 2160.0, 2592.0, 1080.0, 0.5, 300.0, 100.0, 10.0)))
    }

    @Test fun markLapsesUnlessRefreshed() {
        Occlusion.clear()
        Occlusion.hide(7L, nowMs = 1000L)
        assertTrue(Occlusion.hidden(7L, nowMs = 1000L + Occlusion.HOLD_MS - 1))
        assertFalse(Occlusion.hidden(7L, nowMs = 1000L + Occlusion.HOLD_MS))
        assertFalse(Occlusion.hidden(8L, nowMs = 1000L))
    }

    @Test fun mainFramesCount() {
        val before = Occlusion.mainFrames(42L)
        repeat(3) { Occlusion.sawMain(42L) }
        assertEquals(before + 3, Occlusion.mainFrames(42L))
    }

    /** The edit point layer's mark: only the main player's chain, lifted at once, and the graded frames counted after. */
    @Test fun mainOnlyMark() {
        Occlusion.hideMain(7L, nowMs = 1000L)
        assertTrue(Occlusion.hiddenMain(7L, nowMs = 1100L))
        assertFalse("other chains of the clip keep their film", Occlusion.hidden(7L, nowMs = 1100L))
        assertFalse("lapses", Occlusion.hiddenMain(7L, nowMs = 1000L + Occlusion.HOLD_MS))
        Occlusion.hideMain(7L, nowMs = 2000L)
        Occlusion.showMain(7L)
        assertFalse(Occlusion.hiddenMain(7L, nowMs = 2001L))
        val before = Occlusion.filmedFrames(7L)
        repeat(2) { Occlusion.filmed(7L) }
        assertEquals(before + 2, Occlusion.filmedFrames(7L))
    }
}
