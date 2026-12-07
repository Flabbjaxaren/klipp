package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Reframe

class ReframeTest {
    private val wide = 16f / 9

    @Test fun landscapeInPortraitFillsTheFrame() {
        val p = Reframe.plan(listOf(Triple(0.0, 0.5f, 0.5f), Triple(2.0, 0.5f, 0.5f)), wide, 1080, 1920, { it })!!
        // 1080 wide at 100 % → 607.5 high; filling 1920 takes 316 %
        assertEquals(1920 / 607.5 * 100, p.scale, 0.01)
        // a face in the middle: the clip stays centred, and a still face needs only two keyframes
        assertEquals(2, p.keys.size)
        assertTrue(p.keys.all { kotlin.math.abs(it.second - 540) < 0.5 && kotlin.math.abs(it.third - 960) < 0.5 })
    }

    @Test fun theFaceIsPannedToTheMiddleButNoEdgeShows() {
        val dw = 1080 * (1920 / 607.5)
        val p = Reframe.plan(listOf(Triple(0.0, 0.8f, 0.5f), Triple(3.0, 0.8f, 0.5f)), wide, 1080, 1920, { it }, sigma = 0.0)!!
        assertEquals(540 + dw * (0.5 - 0.8), p.keys.first().second, 0.5)
        // a face at the far left: the clip's left edge stays at the frame's edge
        val q = Reframe.plan(listOf(Triple(0.0, 0.02f, 0.5f), Triple(3.0, 0.02f, 0.5f)), wide, 1080, 1920, { it }, sigma = 0.0)!!
        assertEquals(dw / 2, q.keys.first().second, 0.5)
    }

    @Test fun aSteadyPanNeedsFewKeyframesAndFollowsTheTimeline() {
        val c = (0..90).map { Triple(10.0 + it / 30.0, 0.3f + 0.4f * it / 90, 0.5f) }
        val p = Reframe.plan(c, wide, 1080, 1920, { 100 + (it - 10.0) }, sigma = 0.0)!!
        assertTrue("${p.keys.size} keyframes", p.keys.size <= 3)
        assertEquals(100.0, p.keys.first().first, 1e-6)
        assertEquals(103.0, p.keys.last().first, 0.05)
    }

    @Test fun aFaceOffCentreVerticallyKeepsTheFilledAxisStill() {
        // the clip fills the height exactly: y can't move (the limits meet – rounding must not throw)
        val p = Reframe.plan(listOf(Triple(0.0, 0.5f, 0.2f), Triple(1.0, 0.5f, 0.3f)), wide, 1080, 1920, { it })!!
        assertTrue(p.keys.all { kotlin.math.abs(it.third - 960) < 1e-6 })
    }

    @Test fun aReversedMappingGivesFewKeysInTimelineOrder() {
        // a reversed clip maps source time to falling timeline time: the keys still come in timeline order,
        // and a steady pan still needs only a few of them
        val c = (0..120).map { Triple(it / 30.0, 0.2f + 0.6f * it / 120, 0.5f) }
        val p = Reframe.plan(c, wide, 1080, 1920, { 14.0 - it }, sigma = 0.0)!!
        assertTrue("${p.keys.size} keyframes", p.keys.size <= 3)
        assertTrue(p.keys.zipWithNext().all { (a, b) -> a.first < b.first })
        assertEquals(10.0, p.keys.first().first, 1e-6)
        assertEquals(14.0, p.keys.last().first, 1e-6)
    }

    /** The engine's media time for a key set at timeline [t] (moving_source_time_at, in seconds without ticks). */
    private fun mediaTimeOf(c: ClipSnap, t: Double): Double {
        val sp = kotlin.math.abs(c.speed)
        val rel = (t - c.start) * sp
        return if (c.reverse) c.sourceIn + c.duration * sp - rel else c.sourceIn + rel
    }

    @Test fun aReversedClipsKeysLandOnTheFramesTheyWereMeasuredOn() {
        for (speed in listOf(0.5, 1.0, 2.0)) for (reverse in listOf(false, true)) {
            // a trimmed clip (source from 2 s) placed at 10 s on the timeline
            val c = ClipSnap(1, 1, "", start = 10.0, duration = 4.0, sourceIn = 2.0, speed = speed, link = null, reverse = reverse)
            val lo = c.sourceIn; val hi = lo + c.duration * speed
            // a face walking from the left (source start) to the right (source end)
            val centers = (0..60).map { val s = lo + (hi - lo) * it / 60; Triple(s, (0.2 + 0.6 * it / 60).toFloat(), 0.5f) }
            val p = Reframe.plan(centers, wide, 1080, 1920, c::keyTimeAt, sigma = 0.0)!!
            assertTrue(p.keys.zipWithNext().all { (a, b) -> a.first < b.first })
            // every key, read back as the engine stores it, sits at the source time whose face it frames
            val dw = 1080 * (1920 / 607.5)
            for ((t, x, _) in p.keys) {
                val s = mediaTimeOf(c, t)
                val face = 0.2 + 0.6 * (s - lo) / (hi - lo)
                assertEquals("speed $speed reverse $reverse at $t", 540 + dw * (0.5 - face), x, 1.0)
            }
            // the clip's first frame: the source end (face on the right) when reversed, the start when not
            val first = p.keys.first()
            assertEquals(10.0, first.first, 1e-6)
            assertEquals(reverse, first.second < 540)
            // keyTimeAt inverts sourceAt
            for (s in listOf(lo, (lo + hi) / 2, hi)) assertEquals(s, c.sourceAt(c.keyTimeAt(s)), 1e-9)
        }
    }

    @Test fun nothingToFollow() = assertNull(Reframe.plan(emptyList(), wide, 1080, 1920, { it }))
}
