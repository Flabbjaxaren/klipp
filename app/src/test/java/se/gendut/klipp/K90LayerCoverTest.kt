package se.gendut.klipp

import androidx.media3.common.VideoSize
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90LayerCoverTest {
    private val upper = Class.forName("se.gendut.klipp.UpperLayersKt")

    private fun call(name: String, vararg args: Any?): Any? =
        upper.declaredMethods.single { it.name == name }.apply { isAccessible = true }.invoke(null, *args)

    private val base = LayerPlan(1920, 1080, 20.0, emptyList())
    private val w = base.width
    private val h = base.height
    private val full = VideoSize(w, h)

    private fun media(start: Double = 10.0, srcIn: Double = 5.0, speed: Double = 1.0, dur: Double = 2.0) =
        Seg(start, dur, SegSrc.Media(1L, srcIn, speed), null)

    private fun preroll(sg: Seg, prev: Seg? = null, other: Seg? = null, top: Seg? = null): Long {
        val segs = listOfNotNull(prev, sg)
        val plan = LayerPlan(1920, 1080, 20.0, listOf(
            Layer("other", listOfNotNull(other)),
            Layer("last", listOfNotNull(top)),
        ))
        return call("handoffPreroll", segs, segs.lastIndex, plan) as Long
    }

    private fun clip(x: Double? = null, scale: Double = 100.0, rotation: Double = 0.0, opacity: Double = 100.0) =
        ClipSnap(id = 7L, item = 1L, name = "c", start = 2.0, duration = 2.0, sourceIn = 0.0,
            speed = 1.0, link = null, x = x, scale = scale, rotation = rotation, opacity = opacity)

    private fun seg(clip: ClipSnap? = clip(), fx: SegFx? = null) =
        Seg(2.0, 2.0, SegSrc.Media(1L, 0.0, 1.0), clip, fx = fx)

    private fun assertBox(box: Any?, x0: Double, y0: Double, x1: Double, y1: Double) {
        assertNotNull(box)
        val b = box as Occlusion.Box
        assertEquals(x0, b.l, 0.001)
        assertEquals(y0, b.t, 0.001)
        assertEquals(x1, b.r, 0.001)
        assertEquals(y1, b.b, 0.001)
    }

    private fun cover(sg: Seg, size: VideoSize = full, grade: ClipGrade? = null): Any? {
        val gradeOf: (Long) -> ClipGrade? = { grade }
        return call("coverBox", sg, 2.5, base, size, gradeOf)
    }

    private fun box(sg: Seg) = call("clipBox", sg, 2.5, base, Pair(w, h))

    @Test fun prerollInGapFollowsSpeed() {
        assertEquals(250L, preroll(media()))
        assertEquals(500L, preroll(media(speed = 2.0)))
        assertEquals(125L, preroll(media(speed = 0.5)))
    }

    @Test fun prerollLimitedBySourceAndTimelineStart() {
        assertEquals(100L, preroll(media(srcIn = 0.1)))
        assertEquals(100L, preroll(media(start = 0.1)))
        assertEquals(0L, preroll(media(srcIn = 0.0)))
    }

    @Test fun noPrerollForStillOrNonPositiveSpeed() {
        assertEquals(0L, preroll(Seg(10.0, 2.0, SegSrc.Still(1L, 5.0), null)))
        assertEquals(0L, preroll(media(speed = 0.0)))
        assertEquals(0L, preroll(media(speed = -1.0)))
    }

    @Test fun occupiedLayersBlockPreroll() {
        assertEquals(0L, preroll(media(), other = media(start = 9.0, dur = 0.9)))
        assertEquals(0L, preroll(media(), other = media(start = 10.0)))
        assertEquals(250L, preroll(media(), other = media(start = 9.0, dur = 0.75)))
        assertEquals(250L, preroll(media(), other = media(start = 10.05)))
        assertEquals(250L, preroll(media(), top = media(start = 9.0)))
    }

    @Test fun previousSegmentLimitsPreroll() {
        assertEquals(0L, preroll(media(), prev = media(start = 8.0)))
        assertEquals(137L, preroll(media(), prev = media(start = 8.0, dur = 1.8125)))
        assertEquals(250L, preroll(media(), prev = media(start = 7.0)))
    }

    @Test fun opaqueFullFrameCovers() {
        assertEquals(cover(seg()), cover(seg(null)))
        assertEquals(cover(seg()), box(seg(null)))
        assertEquals(cover(seg()), cover(seg(), grade = ClipGrade(layer = LayerFx())))
        assertBox(cover(seg()), 0.0, 0.0, w.toDouble(), h.toDouble())
        assertBox(cover(seg(), grade = ClipGrade()), 0.0, 0.0, w.toDouble(), h.toDouble())
    }

    @Test fun unknownSizeCoversNothing() {
        assertNull(cover(seg(), VideoSize.UNKNOWN))
        assertNull(cover(seg(), VideoSize(0, h)))
        assertNull(cover(seg(), VideoSize(w, 0)))
    }

    @Test fun portraitLeavesSidesVisible() {
        val narrow = VideoSize(w / 4, h)
        val half = (w / 4) / 2.0
        assertBox(cover(seg(), narrow), w / 2.0 - half, 0.0, w / 2.0 + half, h.toDouble())
    }

    @Test fun transparencyAndEffectsCoverNothing() {
        assertNull(cover(seg().copy(ramp = Ramp(2.0, 4.0, 0f, 1f))))
        assertNull(cover(seg(clip(rotation = 10.0))))
        assertNull(cover(seg(clip(opacity = 50.0))))
        assertNull(cover(seg(), grade = ClipGrade(layer = LayerFx(mask = LayerMask()))))
        assertNull(cover(seg(), grade = ClipGrade(layer = LayerFx(blend = BlendMode.MULTIPLY))))
    }

    @Test fun positionAndScaleMoveBox() {
        val moved = seg(clip(x = w.toDouble()))
        assertBox(cover(moved), w / 2.0, 0.0, w * 1.5, h.toDouble())
        assertBox(box(moved), w / 2.0, 0.0, w * 1.5, h.toDouble())
        assertBox(box(seg(clip(scale = 50.0))), w * 0.25, h * 0.25, w * 0.75, h * 0.75)
    }

    @Test fun rotationGivesBoundingBox() {
        assertBox(box(seg(clip(rotation = 90.0))),
            (w - h) / 2.0, (h - w) / 2.0, (w + h) / 2.0, (h + w) / 2.0)
    }

    @Test fun pushDisablesBoxes() {
        val pushed = seg(fx = SegFx(TransitionType.PUSH, true, false, 2.0, 4.0, 3.0, false))
        assertNull(cover(pushed))
        assertNull(box(pushed))
    }
}
