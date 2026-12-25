package se.gendut.klipp.engine

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Auto reframe (pure, testable): a clip whose shape differs from the sequence's – a landscape clip in a portrait
 * sequence – is zoomed until it fills the frame, and moved so the face stays in the middle as it moves, like a camera
 * operator panning. The face's path (from face following) is smoothed (a calm pan, not every twitch), held inside the
 * picture (the frame never shows an edge), and written as few position keyframes as keep it within 2 px.
 */
object Reframe {
    /** Scale (%) and the position keyframes: (timeline seconds, x, y in sequence pixels). */
    class Plan(val scale: Double, val keys: List<Triple<Double, Double, Double>>) {
        /**
         * Calls [action] (tick, x, y) once per tick, in time order; [ticksOf] rounds timeline seconds to ticks and must
         * not fall. Of keys on the same tick the first is kept, but on the last tick the last one, so the path ends
         * where it was planned to. Inline: nothing is allocated for it, and [action] may suspend where the caller may.
         */
        inline fun forEachTick(ticksOf: (Double) -> Long, action: (Long, Double, Double) -> Unit) {
            if (keys.isEmpty()) return
            val end = keys.size - 1
            val endTicks = ticksOf(keys[end].first)
            var last = Long.MIN_VALUE
            for (i in 0..end) {
                val key = keys[i]
                val ticks = if (i == end) endTicks else ticksOf(key.first)
                if (i < end && (ticks == last || ticks == endTicks)) continue
                last = ticks
                action(ticks, key.second, key.third)
            }
        }
    }

    /**
     * Points per second of the path as it is smoothed: as many as a 60 fps clip has frames. At half of that every
     * other frame was skipped, and jitter from frame to frame turned into a slow drift.
     */
    private const val RATE = 60.0

    /**
     * [centers]: the face's centre per frame (source seconds, x, y as fractions of the clip's picture), only frames
     * where it was found. [aspect]: the clip's picture (width / height). [toTimeline]: source → timeline seconds –
     * falling for a reversed clip, so the keys are put in timeline order before they are simplified.
     * [anchorEnds]: the smoothed path starts and ends exactly where the face was first and last measured (see [anchor]),
     * and a stray hit at either end counts as not found (see [withoutStrayEnds]). Off: the smoothed path as it is.
     * Null when there is nothing to follow.
     */
    fun plan(
        centers: List<Triple<Double, Float, Float>>, aspect: Float, w: Int, h: Int, toTimeline: (Double) -> Double,
        sigma: Double = 0.35, tolerance: Double = 2.0, anchorEnds: Boolean = false, projectFps: Double? = null,
    ): Plan? {
        if (centers.isEmpty() || aspect <= 0f || w <= 0 || h <= 0) return null
        val sorted = centers.sortedBy { it.first }
        val c = if (anchorEnds) withoutStrayEnds(sorted) else sorted
        // the clip as shown at 100 % (fitted inside the frame), and the zoom that makes it cover the frame
        val fa = w.toDouble() / h
        val (fitW, fitH) = if (aspect > fa) w.toDouble() to w / aspect.toDouble() else h * aspect.toDouble() to h.toDouble()
        val k = max(w / fitW, h / fitH)
        val dw = fitW * k; val dh = fitH * k
        // an even time grid, the face interpolated over frames where it wasn't found
        // (both ends are on the grid, however short the path is: the step is stretched to fit, at most 1 / RATE)
        val t0 = c.first().first; val t1 = c.last().first
        val span = t1 - t0
        val n = if (span <= 1e-9) 1 else max(2, ceil(span * RATE - 1e-6).toInt() + 1)
        val step = if (n > 1) span / (n - 1) else 1 / RATE
        fun time(i: Int) = if (i == n - 1 && n > 1) t1 else t0 + i * step
        val fx = DoubleArray(n); val fy = DoubleArray(n)
        var j = 0
        for (i in 0 until n) {
            val t = time(i)
            while (j < c.size - 2 && c[j + 1].first < t) j++
            val a = c[j]; val b = c[min(j + 1, c.size - 1)]
            val u = if (b.first - a.first > 1e-9) ((t - a.first) / (b.first - a.first)).coerceIn(0.0, 1.0) else 0.0
            fx[i] = a.second + (b.second - a.second) * u
            fy[i] = a.third + (b.third - a.third) * u
        }
        var sx = gauss(fx, sigma / step); var sy = gauss(fy, sigma / step)
        if (anchorEnds) { sx = anchor(fx, sx, step); sy = anchor(fy, sy, step) }
        // the clip's centre that puts the face in the middle, held so no edge shows
        // (when the clip fills an axis exactly, the two limits are the same point – rounding must not swap them)
        fun hold(v: Double, a: Double, b: Double) = v.coerceIn(min(a, b), max(a, b))
        fun cx(f: Double) = hold(w / 2.0 + dw * (0.5 - f), w - dw / 2, dw / 2)
        fun cy(f: Double) = hold(h / 2.0 + dh * (0.5 - f), h - dh / 2, dh / 2)
        val pts = (0 until n).map { i -> Triple(toTimeline(time(i)), cx(sx[i]), cy(sy[i])) }.sortedBy { it.first }
        val path = if (anchorEnds && projectFps != null) onFrames(pts, projectFps) else pts
        return Plan(100.0 * k, simplify(path, tolerance))
    }

    /**
     * Pick keys on the project grid before simplifying. Rounding just the times of the simplified keys changes the
     * speed of short pans. Spread the rounding of the first and last times over the whole path, keeping both values.
     * [p] is evenly sampled in source time and already in timeline order (including reverse and constant speed).
     */
    private fun onFrames(p: List<Triple<Double, Double, Double>>, fps: Double): List<Triple<Double, Double, Double>> {
        val (num, den) = FrameTime.rate(fps)
        fun frame(t: Double) = Math.round(t * num / den)
        val start = frame(p.first().first)
        val span = frame(p.last().first) - start
        if (span == 0L) return listOf(Triple(start.toDouble() * den / num, p.last().second, p.last().third))
        // Slow motion may have many more output frames than samples. Never expand the list.
        val count = min(span, p.lastIndex.toLong()).toInt()
        return List(count + 1) { i ->
            val offset = Math.round(i.toDouble() * span / count)
            val index = offset.toDouble() * p.lastIndex / span
            val left = index.toInt().coerceAtMost(p.lastIndex - 1)
            val u = index - left
            val a = p[left]; val b = p[left + 1]
            Triple((start + offset).toDouble() * den / num,
                a.second + (b.second - a.second) * u, a.third + (b.third - a.third) * u)
        }
    }

    /** Seconds over which the correction at an end fades out (at most half the path, so the two never overlap). */
    private const val ANCHOR = 0.35

    /**
     * The [smooth] path moved to meet [measured] at its first and last point. Each end's difference fades out inwards
     * as a smoothstep: it is level at both of its ends, so the speed doesn't jump at the last frame or where the
     * correction stops. Held within the measured values, so it gives no overshoot. [step]: seconds per point.
     */
    private fun anchor(measured: DoubleArray, smooth: DoubleArray, step: Double): DoubleArray {
        val end = smooth.size - 1
        if (end < 1) return smooth
        val reach = min(ANCHOR, end * step / 2)
        fun fade(points: Int): Double { val u = min(1.0, points * step / reach); return 1 - u * u * (3 - 2 * u) }
        val atStart = measured[0] - smooth[0]; val atEnd = measured[end] - smooth[end]
        var lo = measured[0]; var hi = measured[0]
        for (m in measured) { lo = min(lo, m); hi = max(hi, m) }
        return DoubleArray(end + 1) { i -> (smooth[i] + atStart * fade(i) + atEnd * fade(end - i)).coerceIn(lo, hi) }
    }

    /** [c] (in time order) without its first and its last hit, where that one is a [stray]. */
    private fun withoutStrayEnds(c: List<Triple<Double, Float, Float>>): List<Triple<Double, Float, Float>> {
        val a = if (stray(c.first(), c.subList(1, min(6, c.size)))) c.subList(1, c.size) else c
        return if (stray(a.last(), a.subList(max(0, a.lastIndex - 5), a.lastIndex).asReversed())) a.subList(0, a.lastIndex) else a
    }

    /**
     * Whether [hit], at an end of the path, is clearly something else than the face followed: far, on either axis, both
     * from the hit beside it (so a sudden stop is kept) and from the line through the hits [near] it, nearest first (so
     * a fast pan is kept). Far: 12 % of the picture, more when those hits are scattered or the time to them is long.
     */
    private fun stray(hit: Triple<Double, Float, Float>, near: List<Triple<Double, Float, Float>>): Boolean {
        if (near.size < 3) return false
        val gap = abs(hit.first - near[0].first)
        fun off(value: (Triple<Double, Float, Float>) -> Float): Boolean {
            val mt = near.sumOf { it.first } / near.size
            val mv = near.sumOf { value(it).toDouble() } / near.size
            val tt = near.sumOf { (it.first - mt) * (it.first - mt) }
            val slope = if (tt > 1e-9) near.sumOf { (it.first - mt) * (value(it) - mv) } / tt else 0.0
            fun fromLine(p: Triple<Double, Float, Float>) = abs(value(p) - (mv + slope * (p.first - mt)))
            val scatter = near.maxOf { fromLine(it) }
            val far = min(fromLine(hit), abs(value(hit) - value(near[0])).toDouble())
            return far > max(0.12, 4 * scatter) + 0.5 * gap
        }
        return off { it.second } || off { it.third }
    }

    /**
     * Gaussian smoothing, [sigma] in samples. Where the window is cut off by an end, a weighted line is fitted instead
     * of taking the mean: the mean lags behind there, so a steady pan slowed down and stopped short at the clip's ends.
     * The line is held within the values it was fitted to, so a stop or a twitch near an end gives no overshoot.
     */
    fun gauss(v: DoubleArray, sigma: Double): DoubleArray {
        if (sigma < 0.5 || v.size < 2) return v.copyOf()
        // (no wider than the data: a very short path has a huge sigma in samples)
        val r = min((sigma * 3).toInt(), v.size - 1)
        val w = DoubleArray(2 * r + 1) { val d = (it - r).toDouble(); exp(-d * d / (2 * sigma * sigma)) }
        return DoubleArray(v.size) { i ->
            // weighted moments of the distance d from i (s0, s1, s2) and of the values (a0, a1)
            var s0 = 0.0; var s1 = 0.0; var s2 = 0.0; var a0 = 0.0; var a1 = 0.0
            var lo = Double.POSITIVE_INFINITY; var hi = Double.NEGATIVE_INFINITY
            for (x in max(0, i - r)..min(v.size - 1, i + r)) {
                val d = (x - i).toDouble(); val g = w[x - i + r]
                s0 += g; s1 += g * d; s2 += g * d * d
                a0 += g * v[x]; a1 += g * d * v[x]
                lo = min(lo, v[x]); hi = max(hi, v[x])
            }
            val whole = i - r >= 0 && i + r < v.size
            val det = s0 * s2 - s1 * s1
            if (whole || det <= 1e-12 * s0 * s2) a0 / s0 else ((s2 * a0 - s1 * a1) / det).coerceIn(lo, hi)
        }
    }

    /**
     * Whether a frame at source time [t] is the clip's own: the frame at its end [hi] is the next clip's first. Frame
     * times are whole microseconds, so that frame can be stamped just before [hi]; the margin takes a few roundings
     * and is far below the length of a frame.
     */
    fun inClip(t: Double, hi: Double): Boolean = t < hi - 1e-5

    /**
     * Picks the frames to analyse of a clip ending at source time [hi]: one per [every] seconds, and also each of those
     * in the last [every] seconds, so the last visible one is always among them. The extra ones don't move the regular
     * ones. Ask once per frame, in time order.
     */
    class Sampler(private val hi: Double, private val every: Double) {
        private var last = Double.NEGATIVE_INFINITY

        /** Whether the latest call to [take] accepted an extra frame (for [PersonFollow.Frame.extra]). */
        var extra = false
            private set

        fun take(t: Double): Boolean {
            extra = false
            if (!inClip(t, hi)) return false
            if (t - last >= every - 1e-3) { last = t; return true }
            extra = t >= hi - every
            return extra
        }
    }

    /** Ramer–Douglas–Peucker over (t, x, y): the fewest points whose straight lines stay within [tol] px of the path. */
    fun simplify(p: List<Triple<Double, Double, Double>>, tol: Double): List<Triple<Double, Double, Double>> {
        if (p.size <= 2) return p
        val keep = BooleanArray(p.size); keep[0] = true; keep[p.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>().apply { add(0 to p.size - 1) }
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            var worst = -1.0; var at = -1
            for (i in a + 1 until b) {
                val u = (p[i].first - p[a].first) / (p[b].first - p[a].first).coerceAtLeast(1e-9)
                val ex = p[a].second + (p[b].second - p[a].second) * u
                val ey = p[a].third + (p[b].third - p[a].third) * u
                val d = max(abs(p[i].second - ex), abs(p[i].third - ey))
                if (d > worst) { worst = d; at = i }
            }
            if (worst > tol && at > 0) { keep[at] = true; stack.add(a to at); stack.add(at to b) }
        }
        return p.filterIndexed { i, _ -> keep[i] }
    }
}
