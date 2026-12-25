package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FrameTime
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

    private val rates = listOf(24, 25, 30, 60)

    /** Frame [k]'s time as a media file gives it: whole microseconds, rounded down. */
    private fun pts(k: Int, fps: Int) = (k * 1_000_000L / fps) / 1e6

    /** The clip centre (px) that puts a face at [f] in the middle of a 1080 × 1920 frame. */
    private fun centreFor(f: Double) = 540 + 1080 * (1920 / 607.5) * (0.5 - f)

    @Test fun aSteadyPanKeepsItsSpeedThroughBothEnds() {
        for (fps in rates) for (frames in listOf(2, 3, 5, 2 * fps)) for (reverse in listOf(false, true)) {
            val end = pts(frames - 1, fps)
            fun face(t: Double) = 0.3 + 0.4 * t / end
            val c = (0 until frames).map { val t = pts(it, fps); Triple(t, face(t).toFloat(), 0.5f) }
            val map = { s: Double -> if (reverse) 10.0 - s else 10.0 + s }
            val keys = Reframe.plan(c, wide, 1080, 1920, map)!!.keys
            val name = "$fps fps, $frames frames, reverse $reverse"
            assertEquals(name, if (reverse) 10.0 - end else 10.0, keys.first().first, 1e-9)
            assertEquals(name, if (reverse) 10.0 else 10.0 + end, keys.last().first, 1e-9)
            assertEquals(name, centreFor(if (reverse) 0.7 else 0.3), keys.first().second, 0.1)
            assertEquals(name, centreFor(if (reverse) 0.3 else 0.7), keys.last().second, 0.1)
            assertEquals(name, 2, keys.size)
        }
    }

    @Test fun veryShortPathsAreStable() {
        // one frame, the same time twice, and two times a microsecond apart
        assertEquals(1, Reframe.plan(listOf(Triple(5.0, 0.4f, 0.5f)), wide, 1080, 1920, { it })!!.keys.size)
        assertEquals(1, Reframe.plan(listOf(Triple(5.0, 0.4f, 0.5f), Triple(5.0, 0.4f, 0.5f)), wide, 1080, 1920, { it })!!.keys.size)
        val keys = Reframe.plan(listOf(Triple(5.0, 0.4f, 0.5f), Triple(5.000001, 0.5f, 0.5f)), wide, 1080, 1920, { it })!!.keys
        assertEquals(2, keys.size)
        assertEquals(centreFor(0.4), keys.first().second, 0.1)
        assertEquals(centreFor(0.5), keys.last().second, 0.1)
    }

    @Test fun aJitteryStillFaceStaysPut() {
        for (fps in rates) {
            val c = (0 until 2 * fps).map { Triple(pts(it, fps), if (it % 2 == 0) 0.504f else 0.496f, 0.5f) }
            // the jitter is ±13.7 px in the picture
            for (k in Reframe.plan(c, wide, 1080, 1920, { it })!!.keys) assertEquals("$fps fps", 540.0, k.second, 4.0)
        }
    }

    @Test fun nothingIsMadeUpAfterTheFaceIsLost() {
        // found for the first second only: the path ends there, with the last place it was seen
        val c = (0..30).map { Triple(it / 30.0, 0.3f + 0.2f * it / 30, 0.5f) }
        val last = Reframe.plan(c, wide, 1080, 1920, { it })!!.keys.last()
        assertEquals(1.0, last.first, 1e-9)
        assertEquals(centreFor(0.5), last.second, 0.1)
    }

    @Test fun smoothingKeepsALineAndIsTheSameBothWays() {
        for (n in 0..80) {
            val line = DoubleArray(n) { 3.0 + 2.0 * it }
            Reframe.gauss(line, 10.5).forEachIndexed { i, x -> assertEquals("n $n at $i", line[i], x, 1e-7) }
            val v = DoubleArray(n) { kotlin.math.sin(it * 0.7) + 0.01 * it * it }
            val there = Reframe.gauss(v, 10.5)
            val back = Reframe.gauss(v.reversedArray(), 10.5).reversedArray()
            for (i in 0 until n) assertEquals("n $n at $i", there[i], back[i], 1e-7)
        }
    }

    @Test fun smoothingAwayFromTheEndsIsThePlainGaussian() {
        val v = DoubleArray(101) { kotlin.math.sin(it * 0.3) + if (it % 7 == 0) 0.5 else 0.0 }
        val got = Reframe.gauss(v, 10.5)
        for (i in 31..69) {
            var a = 0.0; var s = 0.0
            for (d in -31..31) { val g = kotlin.math.exp(-d * d / (2 * 10.5 * 10.5)); a += g * v[i + d]; s += g }
            assertEquals("at $i", a / s, got[i], 1e-9)
        }
    }

    @Test fun aStopNearTheEndIsNotOvershot() {
        for (still in listOf(1, 5, 15, 30)) {
            // moving from 0 to 1, then still
            val v = DoubleArray(51 + still) { minOf(it, 50) / 50.0 }
            val got = Reframe.gauss(v, 10.5)
            assertTrue("still $still", got.all { it in -1e-9..1.0 + 1e-9 })
            assertEquals("still $still", 1.0, got.last(), 0.01)
            // with noise on it: never outside what was measured
            val noisy = DoubleArray(v.size) { v[it] + 0.02 * kotlin.math.sin(it * 12.9898) }
            val lo = noisy.minOrNull()!!; val hi = noisy.maxOrNull()!!
            assertTrue("noisy, still $still", Reframe.gauss(noisy, 10.5).all { it in lo - 1e-9..hi + 1e-9 })
        }
    }

    @Test fun theFrameAtTheEndIsTheNextClips() {
        for (fps in rates + 240) for (n in 1..200) {
            val hi = n.toDouble() / fps
            // stamped in microseconds, rounded down, to the nearest or up
            for (off in listOf(-1e-6, 0.0, 1e-6)) assertTrue("$fps fps, frame $n", !Reframe.inClip(hi + off, hi))
            assertTrue("$fps fps, frame $n", !Reframe.inClip(pts(n, fps), hi))
            assertTrue("$fps fps, frame ${n - 1}", Reframe.inClip(pts(n - 1, fps), hi))
        }
    }

    @Test fun theLastVisibleFrameIsAnalysedAndTheRegularOnesStay() {
        val every = 1.0 / 12
        for (fps in rates) for (n in listOf(1, 2, 3, 49, 50, 51)) {
            val hi = n.toDouble() / fps
            // the frame at hi and one after it are offered too
            val all = (0..n + 1).map { pts(it, fps) }
            val sampler = Reframe.Sampler(hi, every)
            val extra = mutableListOf<Double>()
            val got = all.filter { t -> sampler.take(t).also { if (it && sampler.extra) extra += t } }
            assertEquals("$fps fps, $n frames", pts(n - 1, fps), got.last(), 0.0)
            var last = Double.NEGATIVE_INFINITY
            val regular = all.take(n).filter { t -> (t - last >= every - 1e-3).also { if (it) last = t } }
            assertTrue("$fps fps, $n frames", got.containsAll(regular))
            assertEquals("$fps fps, $n frames", got - regular.toSet(), extra)
            assertEquals("$fps fps, $n frames", regular.filter { it < hi - every }, got.filter { it < hi - every })
        }
    }

    /** What forEachTick gives for keys at [times], numbered 1, 2, … in x (and negated in y), with whole seconds as ticks. */
    private fun ticked(vararg times: Double): List<Pair<Long, Int>> {
        val got = mutableListOf<Pair<Long, Int>>()
        Reframe.Plan(100.0, times.mapIndexed { i, t -> Triple(t, i + 1.0, -(i + 1.0)) }).forEachTick({ it.toLong() }) { ticks, x, y ->
            assertEquals(-x, y, 0.0)
            got += ticks to x.toInt()
        }
        return got
    }

    @Test fun anInnerCollisionKeepsTheFirstKeyAndTheLastOneTheLast() {
        // both in the same path, three keys on each shared tick
        assertEquals(listOf(0L to 1, 1L to 2, 2L to 5, 3L to 8), ticked(0.0, 1.0, 1.3, 1.6, 2.0, 3.0, 3.3, 3.6))
        // only an inner one (on the first tick too), and only a last one
        assertEquals(listOf(0L to 1, 1L to 3, 2L to 5), ticked(0.0, 0.5, 1.0, 1.5, 2.0))
        assertEquals(listOf(0L to 1, 1L to 2, 2L to 4), ticked(0.0, 1.0, 2.0, 2.5))
    }

    @Test fun keysWithoutCollisionsAreAllKeptAndASingleTickGetsTheLast() {
        assertEquals(listOf(0L to 1, 1L to 2, 2L to 3), ticked(0.0, 1.0, 2.0))
        assertEquals(listOf(5L to 3), ticked(5.0, 5.2, 5.4))
        assertEquals(listOf(5L to 1), ticked(5.0))
        assertEquals(emptyList<Pair<Long, Int>>(), ticked())
    }

    /**
     * Keys as (time, position on the axis that moves) for a face at (seconds, fraction) along that axis: x for a
     * landscape clip in a portrait sequence, y ([tall]) for a portrait clip in a landscape one. [centreFor] fits both.
     */
    private fun path(
        c: List<Pair<Double, Double>>, tall: Boolean = false, reverse: Boolean = false, anchorEnds: Boolean = true, tolerance: Double = 2.0,
    ): List<Pair<Double, Double>> {
        val map = { s: Double -> if (reverse) 10.0 - s else 10.0 + s }
        val centers = c.map { (t, f) -> if (tall) Triple(t, 0.5f, f.toFloat()) else Triple(t, f.toFloat(), 0.5f) }
        val plan = if (tall) Reframe.plan(centers, 9f / 16, 1920, 1080, map, tolerance = tolerance, anchorEnds = anchorEnds)
            else Reframe.plan(centers, wide, 1080, 1920, map, tolerance = tolerance, anchorEnds = anchorEnds)
        return plan!!.keys.map { it.first to if (tall) it.third else it.second }
    }

    /** The position at [t], on the straight lines between the keys. */
    private fun at(keys: List<Pair<Double, Double>>, t: Double): Double {
        val b = keys.indexOfFirst { it.first >= t }
        if (b < 0) return keys.last().second
        if (b == 0) return keys.first().second
        val (t0, p0) = keys[b - 1]; val (t1, p1) = keys[b]
        return p0 + (p1 - p0) * (t - t0) / (t1 - t0)
    }

    /** A face speeding up from 0.25 to 0.75 in two seconds, measured twelve times a second. */
    private val curve = (0..24).map { it / 12.0 to 0.25 + 0.5 * (it / 24.0) * (it / 24.0) }

    /** A face moving evenly from 0.3 to 0.5 in two seconds. */
    private val line = (0..24).map { it / 12.0 to 0.3 + 0.2 * it / 24 }

    @Test fun anAnchoredCurveMeetsTheFaceAtBothEnds() {
        for (tall in listOf(false, true)) for (reverse in listOf(false, true)) {
            val name = "tall $tall, reverse $reverse"
            val keys = path(curve, tall, reverse)
            assertEquals(name, if (reverse) 8.0 else 10.0, keys.first().first, 1e-9)
            assertEquals(name, if (reverse) 10.0 else 12.0, keys.last().first, 1e-9)
            assertEquals(name, centreFor(if (reverse) 0.75 else 0.25), keys.first().second, 0.1)
            assertEquals(name, centreFor(if (reverse) 0.25 else 0.75), keys.last().second, 0.1)
            // one way all along: nothing overshoots and comes back
            for ((a, b) in keys.zipWithNext()) assertTrue(name, if (reverse) b.second > a.second - 0.5 else b.second < a.second + 0.5)
            // without it the smoothing misses the fast end
            val plain = path(curve, tall, reverse, anchorEnds = false)
            val fast = if (reverse) plain.first() else plain.last()
            assertTrue(name, kotlin.math.abs(fast.second - centreFor(0.75)) > 5)
        }
    }

    @Test fun anchoringGivesNoTwitchUpToTheLastFrame() {
        // (every point of the path, not only the simplified keys)
        val keys = path(curve, tolerance = 0.0)
        val p = (90..120).map { at(keys, 10 + it / 60.0) }
        val steps = p.zipWithNext { a, b -> b - a }
        for ((i, d) in steps.zipWithNext { a, b -> b - a }.withIndex()) assertEquals("step $i", 0.0, d, 2.0)
    }

    @Test fun anAnchoredSteadyPanIsStillTwoKeys() {
        for (tall in listOf(false, true)) for (reverse in listOf(false, true)) {
            val keys = path(line, tall, reverse)
            assertEquals(2, keys.size)
            assertEquals(centreFor(if (reverse) 0.5 else 0.3), keys.first().second, 0.1)
            assertEquals(centreFor(if (reverse) 0.3 else 0.5), keys.last().second, 0.1)
        }
    }

    @Test fun anAnchoredShortPathMeetsBothEndsWithoutOvershoot() {
        for (frames in 2..8) for (reverse in listOf(false, true)) {
            val c = (0 until frames).map { val u = it / (frames - 1.0); it / 30.0 to 0.3 + 0.2 * u * u }
            val keys = path(c, reverse = reverse)
            val name = "$frames frames, reverse $reverse"
            assertEquals(name, centreFor(if (reverse) 0.5 else 0.3), keys.first().second, 0.1)
            assertEquals(name, centreFor(if (reverse) 0.3 else 0.5), keys.last().second, 0.1)
            for ((a, b) in keys.zipWithNext()) assertTrue(name, if (reverse) b.second > a.second - 0.5 else b.second < a.second + 0.5)
        }
        assertEquals(1, path(listOf(5.0 to 0.4)).size)
    }

    @Test fun anAnchoredStillFaceStaysPut() {
        val still = path((0..24).map { it / 12.0 to 0.5 })
        assertEquals(2, still.size)
        for (k in still) assertEquals(540.0, k.second, 0.1)
        for (fps in rates) {
            // jitter: never further out than it was measured (13.7 px), and calm between the ends
            val keys = path((0 until 2 * fps).map { pts(it, fps) to if (it % 2 == 0) 0.504 else 0.496 })
            for (k in keys) assertEquals("$fps fps", 540.0, k.second, 14.0)
            for (i in 24..90) assertEquals("$fps fps at $i", 540.0, at(keys, 10 + i / 60.0), 4.0)
        }
    }

    @Test fun aStrayHitAtAnEndCountsAsNotFound() {
        for (c in listOf(line, curve)) for (tall in listOf(false, true)) for (reverse in listOf(false, true)) {
            val name = "tall $tall, reverse $reverse"
            val wrongEnd = c.dropLast(1) + (c.last().first to if (c === line) 0.8 else 0.2)
            assertEquals(name, path(c.dropLast(1), tall, reverse), path(wrongEnd, tall, reverse))
            val wrongStart = listOf(c.first().first to 0.8) + c.drop(1)
            assertEquals(name, path(c.drop(1), tall, reverse), path(wrongStart, tall, reverse))
        }
    }

    @Test fun aRealMoveAtTheEndIsKept() {
        // two hits that agree, a smaller step, a sudden stop after a fast pan, and a new place after a long gap
        val twoHits = line.dropLast(2) + line.takeLast(2).map { it.first to 0.8 }
        val smallStep = line.dropLast(1) + (2.0 to 0.6)
        val stop = (0..5).map { it / 12.0 to 0.2 + 0.1 * minOf(it, 4) }
        val afterGap = line.take(13) + (2.0 to 0.7)
        for (c in listOf(twoHits, smallStep, stop, afterGap)) {
            val last = path(c).last()
            assertEquals(10 + c.last().first, last.first, 1e-9)
            assertEquals(centreFor(c.last().second), last.second, 0.1)
        }
    }

    @Test fun anAnchoredPathStillShowsNoEdge() {
        val dw = 1920 * wide.toDouble()
        val keys = path((0..24).map { it / 12.0 to 0.5 - 0.48 * it / 24 })
        assertEquals(dw / 2, keys.last().second, 0.5)
        assertTrue(keys.all { it.second in 1080 - dw / 2 - 1e-6..dw / 2 + 1e-6 })
    }

    @Test fun withoutAnchoringThePathIsTheSmoothedOneAsBefore() {
        // (person following plans without it: neither moved ends nor dropped hits)
        val v = DoubleArray(121) { 0.25 + 0.5 * (it / 120.0) * (it / 120.0) }
        v[120] = 0.3
        val centers = v.mapIndexed { i, f -> Triple(i / 60.0, f.toFloat(), 0.5f) }
        val keys = Reframe.plan(centers, wide, 1080, 1920, { it })!!.keys
        val smooth = Reframe.gauss(v, 0.35 / (2.0 / 120))
        assertEquals(2.0, keys.last().first, 1e-9)
        assertEquals(centreFor(smooth.first()), keys.first().second, 0.5)
        assertEquals(centreFor(smooth.last()), keys.last().second, 0.5)
        assertEquals(keys, Reframe.plan(centers, wide, 1080, 1920, { it }, anchorEnds = false)!!.keys)
    }

    @Test fun faceKeysLandOnProjectFramesBeforeSimplification() {
        val samples = curve.map { (t, x) -> Triple(t, x.toFloat(), 0.5f) }
        for (fps in listOf(24.0, 25.0, 29.97, 30.0, 59.94, 60.0)) for (speed in listOf(0.5, 1.0, 2.0)) {
            for (reverse in listOf(false, true)) {
                val map = { s: Double -> 10.007 + (if (reverse) 2.0 - s else s) / speed }
                val keys = Reframe.plan(samples, wide, 1080, 1920, map, anchorEnds = true, projectFps = fps)!!.keys
                val (num, den) = FrameTime.rate(fps)
                val frames = keys.map { it.first * num / den }
                frames.forEach { assertEquals(Math.round(it).toDouble(), it, 1e-8) }
                assertTrue(frames.zipWithNext().all { (a, b) -> b > a })
                for (i in listOf(0, keys.lastIndex)) {
                    val sourceStart = (i == 0) != reverse
                    val t = map(if (sourceStart) 0.0 else 2.0)
                    assertEquals(FrameTime.ticks(t, fps), FrameTime.ticks(keys[i].first, fps))
                    assertEquals(centreFor(if (sourceStart) 0.25 else 0.75), keys[i].second, 0.1)
                }
            }
        }
    }

    @Test fun aFaceOnJustOneProjectFrameKeepsItsLastPosition() {
        val samples = listOf(Triple(0.0, 0.4f, 0.5f), Triple(0.01, 0.6f, 0.5f))
        val key = Reframe.plan(samples, wide, 1080, 1920, { it }, anchorEnds = true, projectFps = 25.0)!!.keys.single()
        assertEquals(0.0, key.first, 0.0)
        assertEquals(centreFor(0.6), key.second, 0.1)
    }

    @Test fun nothingToFollow() = assertNull(Reframe.plan(emptyList(), wide, 1080, 1920, { it }))
}
