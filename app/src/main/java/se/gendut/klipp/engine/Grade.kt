package se.gendut.klipp.engine

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.math.sin

/*
 * Node-based color grading: each clip has a chain of (serial) nodes. A node has the wheels
 * Lift/Gamma/Gain/Offset (see [GradeNode.primaries]), contrast with pivot, color temperature/tint, saturation, hue, curves (Y + R/G/B)
 * and a mix (how much of the node is applied). The same math exists twice: on the CPU
 * (preview, scopes and the tests) and as a GLSL shader (playback and export).
 */

/** A color wheel: the puck position (x, y in the unit circle) and the master control (luminance, −1..1). */
data class Wheel(val x: Float = 0f, val y: Float = 0f, val master: Float = 0f) {
    val isNeutral get() = x == 0f && y == 0f && master == 0f

    /** The puck's color direction as an RGB offset summing to 0 (angle = hue, distance = strength). */
    fun rgb(): FloatArray {
        val m = min(1f, hypot(x, y))
        if (m < 1e-6f) return floatArrayOf(0f, 0f, 0f)
        val th = atan2(y, x)
        val k = m * 2f / 3f
        return floatArrayOf(k * cos(th), k * cos(th - 2 * PI.toFloat() / 3), k * cos(th + 2 * PI.toFloat() / 3))
    }

    fun toJson(): JSONArray = JSONArray().put(x.toDouble()).put(y.toDouble()).put(master.toDouble())

    companion object {
        fun fromJson(a: JSONArray?): Wheel = if (a == null || a.length() < 3) Wheel() else Wheel(a.optDouble(0).toFloat(), a.optDouble(1).toFloat(), a.optDouble(2).toFloat())
        /** The wheel's color at an angle (to draw the wheel so it matches [rgb]). */
        fun hueColor(th: Float): FloatArray = floatArrayOf(
            0.5f + 0.5f * cos(th), 0.5f + 0.5f * cos(th - 2 * PI.toFloat() / 3), 0.5f + 0.5f * cos(th + 2 * PI.toFloat() / 3),
        )
    }
}

/** A curve: points (x, y) in 0..1, sorted by x. Two points (0,0)-(1,1) = straight. */
data class Curve(val points: List<Pair<Float, Float>> = IDENTITY) {
    val isIdentity get() = points == IDENTITY

    /** Smooth monotone curve through the points (Fritsch–Carlson), as 256 values. */
    fun table(): FloatArray {
        val p = points.sortedBy { it.first }
        val n = p.size
        val out = FloatArray(256)
        if (n < 2) { for (i in 0 until 256) out[i] = i / 255f; return out }
        val xs = FloatArray(n) { p[it].first }
        val ys = FloatArray(n) { p[it].second }
        val d = FloatArray(n - 1) { (ys[it + 1] - ys[it]) / max(1e-6f, xs[it + 1] - xs[it]) }
        val m = FloatArray(n)
        m[0] = d[0]; m[n - 1] = d[n - 2]
        for (i in 1 until n - 1) m[i] = if (d[i - 1] * d[i] <= 0f) 0f else (d[i - 1] + d[i]) / 2f
        for (i in 0 until n - 1) {
            if (d[i] == 0f) { m[i] = 0f; m[i + 1] = 0f; continue }
            val a = m[i] / d[i]; val b = m[i + 1] / d[i]
            val s = a * a + b * b
            if (s > 9f) { val t = 3f / kotlin.math.sqrt(s); m[i] = t * a * d[i]; m[i + 1] = t * b * d[i] }
        }
        for (k in 0 until 256) {
            val x = k / 255f
            val v = when {
                x <= xs[0] -> ys[0]
                x >= xs[n - 1] -> ys[n - 1]
                else -> {
                    var i = 0
                    while (i < n - 2 && x > xs[i + 1]) i++
                    val h = xs[i + 1] - xs[i]
                    // points with the same x: no division by zero (0/0 = NaN throughout the table)
                    val t = if (h > 1e-6f) (x - xs[i]) / h else 0f
                    val t2 = t * t; val t3 = t2 * t
                    (2 * t3 - 3 * t2 + 1) * ys[i] + (t3 - 2 * t2 + t) * h * m[i] + (-2 * t3 + 3 * t2) * ys[i + 1] + (t3 - t2) * h * m[i + 1]
                }
            }
            out[k] = if (v.isNaN()) x else v.coerceIn(0f, 1f)
        }
        return out
    }

    fun toJson(): JSONArray = JSONArray().also { a -> points.forEach { a.put(JSONArray().put(it.first.toDouble()).put(it.second.toDouble())) } }

    companion object {
        val IDENTITY = listOf(0f to 0f, 1f to 1f)
        fun fromJson(a: JSONArray?): Curve =
            if (a == null || a.length() < 2) Curve() else Curve((0 until a.length()).map { a.getJSONArray(it).let { p -> p.optDouble(0).toFloat() to p.optDouble(1).toFloat() } }.sortedBy { it.first })
    }
}

/**
 * HSL qualifier: selects pixels of the node's input by hue, saturation and luminance.
 * Hue and width in degrees (width 360 = all hues), the rest 0..1. [soft] softens all edges.
 */
data class Qualifier(
    val on: Boolean = false,
    val hue: Float = 0f,
    val hueWidth: Float = 360f,
    val satLo: Float = 0f,
    val satHi: Float = 1f,
    val lumLo: Float = 0f,
    val lumHi: Float = 1f,
    val soft: Float = 0.1f,
    val invert: Boolean = false,
) {
    fun toJson(): JSONObject = JSONObject().put("on", on).put("h", hue.toDouble()).put("hw", hueWidth.toDouble())
        .put("sl", satLo.toDouble()).put("sh", satHi.toDouble()).put("ll", lumLo.toDouble()).put("lh", lumHi.toDouble())
        .put("soft", soft.toDouble()).put("inv", invert)

    companion object {
        fun fromJson(o: JSONObject?): Qualifier = if (o == null) Qualifier() else Qualifier(
            o.optBoolean("on"), o.optDouble("h", 0.0).toFloat(), o.optDouble("hw", 360.0).toFloat(),
            o.optDouble("sl", 0.0).toFloat(), o.optDouble("sh", 1.0).toFloat(), o.optDouble("ll", 0.0).toFloat(), o.optDouble("lh", 1.0).toFloat(),
            o.optDouble("soft", 0.1).toFloat(), o.optBoolean("inv"),
        )

        /** Qualifier around a picked color (the eyedropper): hue ±18°, saturation and luminance ±0.25. */
        fun around(r: Float, g: Float, b: Float): Qualifier {
            val (h, sat, l) = hsl(r, g, b)
            return Qualifier(true, h * 360f, 36f, (sat - 0.25f).coerceAtLeast(0f), (sat + 0.25f).coerceAtMost(1f), (l - 0.25f).coerceAtLeast(0f), (l + 0.25f).coerceAtMost(1f), 0.08f)
        }

        /**
         * Hue (0..1), saturation and lightness (HSL) of the color as the ranges can name it: within 0..1. The nodes don't
         * clamp, so highlights lifted by an earlier node come in above 1 – beyond a range that ends at 1, and with a
         * saturation without meaning (even a range over everything left them out). Same as the shaders' keyOf.
         */
        fun hsl(r0: Float, g0: Float, b0: Float): Triple<Float, Float, Float> {
            val r = r0.coerceIn(0f, 1f); val g = g0.coerceIn(0f, 1f); val b = b0.coerceIn(0f, 1f)
            val mx = max(r, max(g, b)); val mn = min(r, min(g, b))
            val l = (mx + mn) * 0.5f
            val d = mx - mn
            if (d <= 1e-5f) return Triple(0f, 0f, l)
            val s = if (l > 0.5f) d / (2f - mx - mn) else d / (mx + mn)
            var h = when (mx) {
                r -> (g - b) / d + (if (g < b) 6f else 0f)
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            }
            h /= 6f
            return Triple(h, s, l)
        }
    }
}

/** Window (a power window): circle or rectangle, in image coordinates 0..1 (y down). */
data class Window(
    /** 0 = off, 1 = circle, 2 = rectangle */
    val shape: Int = 0,
    val cx: Float = 0.5f,
    val cy: Float = 0.5f,
    val rx: Float = 0.3f,
    val ry: Float = 0.3f,
    val soft: Float = 0.3f,
    val invert: Boolean = false,
    /** Tracking: the window follows an object (offset/scale per frame in source time). */
    val track: WindowTrack? = null,
    /** Rotation in degrees, clockwise on screen (the tracking rotation is added). */
    val angle: Float = 0f,
) {
    val on get() = shape != 0

    /** The window at source time [src] (seconds in the clip's file); unchanged without tracking (or time). */
    fun at(src: Double?): Window {
        val t = track ?: return this
        if (src == null) return copy(track = null)
        val m = t.at(src)
        return copy(cx = cx + m[0], cy = cy + m[1], rx = rx * m[2], ry = ry * m[2], angle = angle + Math.toDegrees(m[3].toDouble()).toFloat(), track = null)
    }

    fun toJson(): JSONObject = JSONObject().put("shape", shape).put("cx", cx.toDouble()).put("cy", cy.toDouble())
        .put("rx", rx.toDouble()).put("ry", ry.toDouble()).put("soft", soft.toDouble()).put("inv", invert)
        .apply { track?.let { put("track", it.toJson()) }; if (angle != 0f) put("ang", angle.toDouble()) }

    companion object {
        fun fromJson(o: JSONObject?): Window = if (o == null) Window() else Window(
            o.optInt("shape"), o.optDouble("cx", 0.5).toFloat(), o.optDouble("cy", 0.5).toFloat(),
            o.optDouble("rx", 0.3).toFloat(), o.optDouble("ry", 0.3).toFloat(), o.optDouble("soft", 0.3).toFloat(), o.optBoolean("inv"),
            WindowTrack.fromJson(o.optJSONObject("track")), o.optDouble("ang", 0.0).toFloat(),
        )
    }
}

/**
 * A tracked window's motion: for each frame (source time [t0] + i·[dt]) the window center's offset
 * (fraction of the image width/height) and scale, relative to the reference frame where the window was placed.
 * [q] = how confident the tracking was (0..1). [smooth] = smoothing (0 = raw data, 1 = very smooth), computed when needed.
 */
class WindowTrack(
    val t0: Double, val dt: Double,
    val dx: FloatArray, val dy: FloatArray, val s: FloatArray, val q: FloatArray,
    val smooth: Float = 0.3f,
    /** Rotation in radians (clockwise), relative to the reference frame. */
    val r: FloatArray = FloatArray(dx.size),
) {
    val size get() = dx.size
    val end get() = t0 + dt * (size - 1).coerceAtLeast(0)
    /** Frames where tracking was uncertain (object occluded, out of frame …). */
    val weak get() = q.count { it < 0.3f }

    private val smoothed: Array<FloatArray> by lazy {
        val sigma = smooth * smooth * 8f // frames; quadratic so the low values become fine steps
        arrayOf(gauss(dx, sigma), gauss(dy, sigma), gauss(s, sigma), gauss(r, sigma))
    }

    /** [dx, dy, scale, rotation] at source time [src] (linear between frames, holds the end values outside). */
    fun at(src: Double): FloatArray {
        if (size == 0) return floatArrayOf(0f, 0f, 1f, 0f)
        val (x, y, k, rr) = smoothed
        val f = ((src - t0) / dt).coerceIn(0.0, (size - 1).toDouble())
        val i = f.toInt().coerceAtMost(size - 1)
        val j = (i + 1).coerceAtMost(size - 1)
        val a = (f - i).toFloat()
        return floatArrayOf(x[i] + (x[j] - x[i]) * a, y[i] + (y[j] - y[i]) * a, k[i] + (k[j] - k[i]) * a, rr[i] + (rr[j] - rr[i]) * a)
    }

    fun withSmooth(v: Float) = WindowTrack(t0, dt, dx, dy, s, q, v.coerceIn(0f, 1f), r)

    /** Index of the frame nearest source time [src]. */
    fun indexAt(src: Double): Int = ((src - t0) / dt).roundToLong().toInt().coerceIn(0, (size - 1).coerceAtLeast(0))

    /**
     * Manual correction: the offset [ddx], [ddy] (fraction of the image) is applied from source time [src] onward,
     * with a short ramp backward so the window doesn't jump.
     */
    fun shiftFrom(src: Double, ddx: Float, ddy: Float, ramp: Int = 4): WindowTrack {
        if (size == 0) return this
        val i0 = indexAt(src)
        val nx = dx.copyOf(); val ny = dy.copyOf()
        for (i in 0 until size) {
            val w = when {
                i >= i0 -> 1f
                i >= i0 - ramp -> (i - (i0 - ramp - 1)).toFloat() / (ramp + 1)
                else -> 0f
            }
            nx[i] += ddx * w; ny[i] += ddy * w
        }
        return WindowTrack(t0, dt, nx, ny, s, q, smooth, r)
    }

    /**
     * Replaces everything from [other]'s start onward with [other] (continue tracking from here). [other] is relative
     * to the same reference as this track (its first value is aligned with this track's value there).
     */
    fun replaceFrom(other: WindowTrack): WindowTrack {
        if (size == 0) return other
        if (other.size == 0) return this
        // frames before the new tracking's start are kept (by time, not index: [other] may start after this
        // track's end, and its frame interval may differ slightly – so it is resampled onto this grid)
        var keep = 0
        while (keep < size && t0 + keep * dt < other.t0 - 1e-9) keep++
        val gridStart = if (keep > 0) t0 + keep * dt else other.t0
        val base = if (keep > 0) at(other.t0) else floatArrayOf(0f, 0f, 1f, 0f)
        val o0 = other.at(other.t0)
        val m = (kotlin.math.ceil((other.end - gridStart) / dt - 1e-6).toInt() + 1).coerceAtLeast(1)
        val n = keep + m
        val nx = FloatArray(n); val ny = FloatArray(n); val ns = FloatArray(n); val nq = FloatArray(n); val nr = FloatArray(n)
        for (i in 0 until keep) { nx[i] = dx[i]; ny[i] = dy[i]; ns[i] = s[i]; nq[i] = q[i]; nr[i] = r[i] }
        for (k in 0 until m) {
            // [other]'s raw values at the grid time (before its start: its first; after its end: its last)
            val f = ((gridStart + k * dt - other.t0) / other.dt).coerceIn(0.0, (other.size - 1).toDouble())
            val a = f.toInt().coerceAtMost(other.size - 1); val b = (a + 1).coerceAtMost(other.size - 1); val u = (f - a).toFloat()
            fun lerp(arr: FloatArray) = arr[a] + (arr[b] - arr[a]) * u
            val i = keep + k
            nx[i] = lerp(other.dx) - o0[0] + base[0]
            ny[i] = lerp(other.dy) - o0[1] + base[1]
            ns[i] = lerp(other.s) / o0[2].coerceAtLeast(1e-4f) * base[2]
            nq[i] = if (u < 0.5f) other.q[a] else other.q[b]
            nr[i] = lerp(other.r) - o0[3] + base[3]
        }
        return WindowTrack(if (keep > 0) t0 else gridStart, dt, nx, ny, ns, nq, smooth, nr)
    }

    fun toJson(): JSONObject = JSONObject().put("t0", t0).put("dt", dt).put("sm", smooth.toDouble())
        .put("x", arr(dx)).put("y", arr(dy)).put("s", arr(s)).put("q", arr(q)).put("r", arr(r))

    override fun equals(other: Any?) = other is WindowTrack && t0 == other.t0 && dt == other.dt && smooth == other.smooth &&
        dx.contentEquals(other.dx) && dy.contentEquals(other.dy) && s.contentEquals(other.s) && q.contentEquals(other.q) && r.contentEquals(other.r)

    override fun hashCode() = listOf<Any>(t0, dt, smooth, dx.contentHashCode(), dy.contentHashCode(), s.contentHashCode(), r.contentHashCode()).hashCode()

    companion object {
        /** No path: a stabilization or blur whose file was replaced keeps its settings on it until analysed again. */
        val EMPTY = WindowTrack(0.0, 1.0 / 30, FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0))

        private fun arr(a: FloatArray) = JSONArray().also { j -> a.forEach { j.put(Math.round(it * 100000.0) / 100000.0) } }
        private fun floats(a: JSONArray?) = FloatArray(a?.length() ?: 0) { a!!.optDouble(it, 0.0).toFloat() }

        fun fromJson(o: JSONObject?): WindowTrack? {
            if (o == null) return null
            val dx = floats(o.optJSONArray("x")); val dy = floats(o.optJSONArray("y")); val s = floats(o.optJSONArray("s"))
            if (dx.isEmpty() || dy.size != dx.size || s.size != dx.size) return null
            val q = floats(o.optJSONArray("q")).takeIf { it.size == dx.size } ?: FloatArray(dx.size) { 1f }
            val r = floats(o.optJSONArray("r")).takeIf { it.size == dx.size } ?: FloatArray(dx.size)
            val dt = o.optDouble("dt", 0.0)
            if (dt <= 0.0) return null
            return WindowTrack(o.optDouble("t0", 0.0), dt, dx, dy, s, q, o.optDouble("sm", 0.3).toFloat(), r)
        }

        /**
         * Gaussian smoothing without phase shift. The ends are point-reflected (2·end value − mirrored value), so a
         * steady motion continues straight all the way out – plain mirroring bends it toward the ends.
         */
        fun gauss(v: FloatArray, sigma: Float): FloatArray {
            if (sigma < 0.3f || v.size < 3) return v
            val r = (sigma * 3).toInt().coerceAtLeast(1)
            val w = FloatArray(2 * r + 1) { val d = (it - r).toFloat(); kotlin.math.exp(-d * d / (2 * sigma * sigma)) }
            val n = v.size
            // a straight line fitted under the Gaussian: the same as the plain Gaussian mid-clip, and at the ends it follows
            // the trend without being pinned to the first frame (which left the clip's start uncorrected)
            return FloatArray(n) { i ->
                var s0 = 0f; var s1 = 0f; var s2 = 0f; var y0 = 0f; var y1 = 0f
                for (j in maxOf(0, i - r)..minOf(n - 1, i + r)) {
                    val d = (j - i).toFloat(); val g = w[j - i + r]
                    s0 += g; s1 += g * d; s2 += g * d * d; y0 += g * v[j]; y1 += g * d * v[j]
                }
                val det = s0 * s2 - s1 * s1
                if (det > 1e-6f) (s2 * y0 - s1 * y1) / det else y0 / s0
            }
        }
    }
}

data class GradeNode(
    val id: Int,
    val label: String = "",
    val enabled: Boolean = true,
    val lift: Wheel = Wheel(),
    val gamma: Wheel = Wheel(),
    val gain: Wheel = Wheel(),
    val offset: Wheel = Wheel(),
    val contrast: Float = 1f,
    val pivot: Float = 0.435f,
    val sat: Float = 1f,
    val hue: Float = 0f,
    val temp: Float = 0f,
    val tint: Float = 0f,
    val curveY: Curve = Curve(),
    val curveR: Curve = Curve(),
    val curveG: Curve = Curve(),
    val curveB: Curve = Curve(),
    /** Hue vs Hue/Sat/Lum, Lum vs Sat, Sat vs Sat, Sat vs Lum. */
    val hsl: HslCurves = HslCurves(),
    val mix: Float = 1f,
    /** LUT in the node (name in [LutStore]) – applied after the node's other adjustments. */
    val lut: String? = null,
    val lutMix: Float = 1f,
    val qual: Qualifier = Qualifier(),
    val win: Window = Window(),
    /** Blur (0..1, radius up to 4 % of the image width) – e.g. a face in a tracked window. */
    val blur: Float = 0f,
    /** Pixelation (0..1, blocks up to 6 % of the image width). */
    val pixelate: Float = 0f,
    /** OpenDRT (display rendering transform from log to display) after the node's LUT – baked together with it. */
    val drt: Drt? = null,
    /** Film (spektrafilm: negative, print, scan) last in the node – baked together with the LUT and OpenDRT. */
    val film: Film? = null,
    /**
     * Node cache: the image up to and including this node is pre-rendered (full resolution, 10-bit when the phone
     * supports it) and playback reads it instead of computing the nodes – see [NodeCache].
     */
    val cache: Boolean = false,
    /** Noise reduction (0..1): an edge-keeping filter over the 5 × 5 neighbors ([Denoise]) before the node's color. */
    val denoise: Float = 0f,
    /**
     * Film density (0..1): subtractive saturation – colors get richer the way dye does, by losing light, never gaining
     * it (see [density]). Gray and each pixel's strongest channel stay.
     */
    val density: Float = 0f,
    /** The log wheels: offsets that act on one tonal zone each, split at [logLow] and [logHigh]. */
    val logShadow: Wheel = Wheel(),
    val logMid: Wheel = Wheel(),
    val logHi: Wheel = Wheel(),
    val logLow: Float = 0.333f,
    val logHigh: Float = 0.55f,
    /** The film as it was when it was turned off – it comes back when turned on again (not drawn). */
    val filmOff: Film? = null,
    /** Only in the HLG export, after an ungraded clip: its SDR picture as HLG ([SdrHlg]). */
    val sdrToHlg: Boolean = false,
) {
    val hasLog get() = !(logShadow.isNeutral && logMid.isNeutral && logHi.isNeutral)
    val hasCurves get() = !(curveY.isIdentity && curveR.isIdentity && curveG.isIdentity && curveB.isIdentity)
    val hasHsl get() = !hsl.isNeutral
    val hasLut get() = lut != null && lutMix > 0.0001f
    /** The node affects only part of the image (qualifier and/or window). */
    val hasKey get() = qual.on || win.on
    val hasBlur get() = blur > 0.0001f || pixelate > 0.0001f || denoise > 0.0001f
    val isNeutral get() = !enabled || mix <= 0.0001f || (lift.isNeutral && gamma.isNeutral && gain.isNeutral && offset.isNeutral &&
        contrast == 1f && sat == 1f && density == 0f && hue == 0f && temp == 0f && tint == 0f && !hasCurves && !hasLog && !hasHsl && !hasLut && !hasBlur && drt == null && film == null && !sdrToHlg)

    /** Uniform values (shared by the CPU path and the shader). */
    class Params(
        val lift: FloatArray, val gammaExp: FloatArray, val gain: FloatArray, val offset: FloatArray,
        val contrast: Float, val pivot: Float, val wb: FloatArray, val sat: Float, val hueMat: FloatArray, val mix: Float,
        val curves: Array<FloatArray>?,
        val lut: CubeLut? = null, val lutMix: Float = 1f,
        val qual: Qualifier? = null, val win: Window? = null,
        /** Blur radius and pixel block side, as a fraction of the image width (0 = off). */
        val blur: Float = 0f, val pixel: Float = 0f,
        /** The film (spektrafilm) after the node, on the whole image ([FilmEffect] / [FilmFx]). */
        val film: Film? = null,
        /** The HSL curves' tables ([HslCurves.tables]), null = none. */
        val hsl: Array<FloatArray>? = null,
        /**
         * The luminance side of the wheels (black, slope, gamma exponent – the master values only): the RGB result keeps
         * its color but takes this luminance (see [primaries]). null = RGB only.
         */
        val ySide: FloatArray? = null,
        /** Noise reduction 0..1 (see [Denoise]); with blur or pixelation it is left out (they smooth more). */
        val denoise: Float = 0f,
        /** Film density 0..1 (see [density]). */
        val density: Float = 0f,
    ) {
        /** The node reads its neighbors (blur, pixelation, noise reduction): it needs a finished image to read from. */
        val neighbors get() = blur > 0f || pixel > 0f || denoise > 0f
    }

    /** Computed values and the [LutStore.generation] they were computed under. */
    private class Memo(val stamp: Int, val p: Params)

    /**
     * The uniform values – computed once per node (curve tables, LUT, OpenDRT baking) and reused: every edit is a new
     * node. Declared in the body, so they are not part of equals/hashCode/copy. The node's own fields are not all they
     * read, though: a LUT is read from [LutStore] by name, and importing another file under that name (or deleting it)
     * changes what the name holds. So a node with a LUT keeps its values only as long as the store's generation is the
     * one they were computed under – otherwise a clip nobody touched, or a node brought back by undo, went on showing
     * and exporting the old table, and the render caches (keyed on the new contents) were filled with it. A node
     * without a LUT reads nothing there and is never computed again.
     */
    @Volatile private var sdrMemo: Memo? = null

    /** The same values for an HLG export: OpenDRT baked with its Rec.2100 HLG encoding (see [ClipGrade.hlgReady]). */
    @Volatile private var hlgMemo: Memo? = null

    private fun memo(hlg: Boolean): Params {
        // the stamp is read before computing: values computed while a LUT was imported keep the older stamp and are
        // computed again on the next call, never kept as if they had the new table
        val stamp = if (hasLut) LutStore.generation else 0
        (if (hlg) hlgMemo else sdrMemo)?.let { if (it.stamp == stamp) return it.p }
        // two threads at once may both compute (as the lazy values did before): either result is right
        val p = computeParams(hlg)
        val m = Memo(stamp, p)
        if (hlg) hlgMemo = m else sdrMemo = m
        return p
    }

    fun params(): Params = memo(false)

    /** [params], or with [hlg] (and OpenDRT in the node) the values for an HLG export. */
    fun params(hlg: Boolean): Params = memo(hlg && drt != null)

    private fun computeParams(hlg: Boolean = false): Params {
        val l = lift.rgb(); val g = gamma.rgb(); val gn = gain.rgb(); val o = offset.rgb()
        // the wheels as lift/gain/gamma values (master: all channels alike, puck: the color), then the primaries
        // (see [primaries]): lift and gain as one linear step, offset, gamma last
        val liftC = FloatArray(3); val gainC = FloatArray(3); val gammaExp = FloatArray(3)
        for (i in 0..2) {
            val (a, b, e) = primaries(l[i] * 0.25f + lift.master * 0.5f, (1f + gn[i] * 0.5f + gain.master).coerceAtLeast(0f), g[i] * 0.5f + gamma.master)
            liftC[i] = a; gainC[i] = b; gammaExp[i] = e
        }
        val offC = FloatArray(3) { o[it] * 0.2f + offset.master * 0.25f }
        val ySide = primaries(lift.master * 0.5f, (1f + gain.master).coerceAtLeast(0f), gamma.master).let { (a, b, e) -> floatArrayOf(a, b, e) }
        val wb = floatArrayOf(1f + 0.18f * temp, 1f - 0.12f * tint, 1f - 0.18f * temp)
        // hue rotation around the gray axis
        val a = hue * PI.toFloat() / 180f
        val c = cos(a); val s = sin(a)
        val k = 1f / 3f; val sq = kotlin.math.sqrt(k)
        val hm = floatArrayOf(
            c + (1 - c) * k, k * (1 - c) - sq * s, k * (1 - c) + sq * s,
            k * (1 - c) + sq * s, c + k * (1 - c), k * (1 - c) - sq * s,
            k * (1 - c) - sq * s, k * (1 - c) + sq * s, c + k * (1 - c),
        )
        val curves = if (hasCurves || hasLog) {
            val y = curveY.table(); val r = curveR.table(); val gg = curveG.table(); val b = curveB.table()
            val sh = logShadow.rgb(); val md = logMid.rgb(); val hi = logHi.rgb()
            fun amount(w: Wheel, c: FloatArray, i: Int) = c[i] * 0.25f + w.master * 0.5f
            // the log wheels first, then the curves: both are tables per channel
            fun comp(ch: FloatArray, c: Int): FloatArray {
                val lg = if (hasLog) logCurve(amount(logShadow, sh, c), amount(logMid, md, c), amount(logHi, hi, c), logLow, logHigh) else null
                return FloatArray(CURVE_N) { i -> sampleExt(ch, sampleExt(y, lg?.get(i) ?: curveX(i))) }
            }
            arrayOf(comp(r, 0), comp(gg, 1), comp(b, 2))
        } else null
        val base = if (hasLut) lut?.let { runCatching { LutStore.get(it) }.getOrNull() } else null
        // with OpenDRT: the node's LUT (with its mix) and the transform in one single LUT, fully on
        val l2 = if (sdrToHlg) SdrHlg.lut else drt?.let { d -> runCatching { OpenDrt.composite(base, lutMix, d, hlg) }.getOrNull() } ?: base
        val l2Mix = if (sdrToHlg) 1f else if (drt != null && l2 !== base) 1f else lutMix.coerceIn(0f, 1f)
        // the film is applied after the node on the whole image (grain, halation and diffusion need the neighbors – it
        // doesn't fit in the node's LUT). The tables are prepared here (FilmEditor computes the parameters on a background thread).
        val f = film?.takeIf { fl -> runCatching { FilmFx.warm(fl) }.onFailure { se.gendut.klipp.CrashReport.note("spektrafilm: ${it.message}") }.isSuccess }
        return Params(liftC, gammaExp, gainC, offC, contrast, pivot, wb, sat, hm, mix.coerceIn(0f, 1f), curves,
            l2, l2Mix, qual.takeIf { it.on }, win.takeIf { it.on },
            blur.coerceIn(0f, 1f) * 0.04f, pixelate.coerceIn(0f, 1f) * 0.06f, f, hsl.tables(), ySide, denoise.coerceIn(0f, 1f), density.coerceIn(0f, 1f))
    }

    fun toJson(): JSONObject = JSONObject().put("id", id).put("label", label).put("on", enabled)
        .put("lift", lift.toJson()).put("gamma", gamma.toJson()).put("gain", gain.toJson()).put("offset", offset.toJson())
        .put("contrast", contrast.toDouble()).put("pivot", pivot.toDouble()).put("sat", sat.toDouble()).put("hue", hue.toDouble())
        .put("temp", temp.toDouble()).put("tint", tint.toDouble()).put("mix", mix.toDouble())
        .put("cY", curveY.toJson()).put("cR", curveR.toJson()).put("cG", curveG.toJson()).put("cB", curveB.toJson())
        .apply { if (hasHsl) put("hsl", hsl.toJson()) }
        .apply { if (hasLog) { put("logS", logShadow.toJson()); put("logM", logMid.toJson()); put("logH", logHi.toJson()) }; if (logLow != 0.333f) put("logL", logLow.toDouble()); if (logHigh != 0.55f) put("logR", logHigh.toDouble()) }
        .put("lut", lut ?: JSONObject.NULL).put("lutMix", lutMix.toDouble()).put("qual", qual.toJson()).put("win", win.toJson())
        .apply { if (blur > 0f) put("blur", blur.toDouble()); if (pixelate > 0f) put("pix", pixelate.toDouble()); drt?.let { put("drt", it.toJson()) }; film?.let { put("film", it.toJson()) }; filmOff?.let { put("filmOff", it.toJson()) }; if (cache) put("cache", true); if (denoise > 0f) put("dn", denoise.toDouble()); if (density > 0f) put("den", density.toDouble()) }

    companion object {
        fun fromJson(o: JSONObject) = GradeNode(
            o.optInt("id"), o.optString("label"), o.optBoolean("on", true),
            Wheel.fromJson(o.optJSONArray("lift")), Wheel.fromJson(o.optJSONArray("gamma")), Wheel.fromJson(o.optJSONArray("gain")), Wheel.fromJson(o.optJSONArray("offset")),
            o.optDouble("contrast", 1.0).toFloat(), o.optDouble("pivot", 0.435).toFloat(), o.optDouble("sat", 1.0).toFloat(), o.optDouble("hue", 0.0).toFloat(),
            o.optDouble("temp", 0.0).toFloat(), o.optDouble("tint", 0.0).toFloat(),
            Curve.fromJson(o.optJSONArray("cY")), Curve.fromJson(o.optJSONArray("cR")), Curve.fromJson(o.optJSONArray("cG")), Curve.fromJson(o.optJSONArray("cB")),
            HslCurves.fromJson(o.optJSONObject("hsl")),
            o.optDouble("mix", 1.0).toFloat(),
            if (o.isNull("lut")) null else o.optString("lut").ifBlank { null }, o.optDouble("lutMix", 1.0).toFloat(),
            Qualifier.fromJson(o.optJSONObject("qual")), Window.fromJson(o.optJSONObject("win")),
            o.optDouble("blur", 0.0).toFloat(), o.optDouble("pix", 0.0).toFloat(),
            Drt.fromJson(o.optJSONObject("drt")),
            Film.fromJson(o.optJSONObject("film")),
            o.optBoolean("cache", false),
            o.optDouble("dn", 0.0).toFloat(),
            o.optDouble("den", 0.0).toFloat(),
            Wheel.fromJson(o.optJSONArray("logS")), Wheel.fromJson(o.optJSONArray("logM")), Wheel.fromJson(o.optJSONArray("logH")),
            o.optDouble("logL", 0.333).toFloat(), o.optDouble("logR", 0.55).toFloat(),
            Film.fromJson(o.optJSONObject("filmOff")),
        )

        /**
         * The log wheels on one channel, as a [CURVE_N]-entry table over code values [CURVE_LO]..[CURVE_HI] (at
         * [curveX]; values below black and above white are kept, each zone continuing straight beyond them).
         * Each wheel works on its own tonal zone, split at [low] and [top]:
         * - shadow: a lift of the zone below [low]. Lowered, black goes to `shadow`; raised, black goes to `shadow·low`
         *   (the slope there becomes 1 − shadow).
         * - mid: a gamma of the zone between [low] and [top] (exponent ((1 − mid)/(1 + mid))^1.25), so its ends stay put.
         *   At ±1 the zone collapses onto one of its ends.
         * - high: a gain of the zone above [top]. Raised, white goes to 1 + high; lowered, the slope there becomes 1 + high.
         * The zones' changes add up, and the sum is averaged over ±[LOG_SOFT] around each value. That makes the
         * transitions soft, and the curve never folds back: tones keep their order at any setting.
         */
        fun logCurve(shadow: Float, mid: Float, high: Float, low: Float, top: Float): FloatArray {
            // the grid reaches past the table on both sides by more than the averaging window
            val x0 = CURVE_LO - 0.25; val dx = 1.5 / 3072; val n = ((CURVE_HI + 0.25 - x0) / dx).roundToInt() + 1
            val ks = (if (shadow >= 0f) shadow else shadow / low).toDouble()
            val kh = (if (high >= 0f) high / (1f - top) else high).toDouble()
            val m = mid.coerceIn(-0.995f, 0.995f).toDouble()
            val g = ((1 - m) / (1 + m)).pow(LOG_MID_POW)
            val lo = low.toDouble(); val hi = top.toDouble()
            fun d(x: Double): Double = when {
                x < lo -> ks * (lo - x)
                x > hi -> kh * (x - hi)
                else -> lo + (hi - lo) * ((x - lo) / (hi - lo)).pow(g) - x
            }
            // the running integral of the change, so the average over a window is a difference
            val c = DoubleArray(n)
            var prev = d(x0)
            for (i in 1 until n) { val cur = d(x0 + i * dx); c[i] = c[i - 1] + (prev + cur) / 2 * dx; prev = cur }
            fun at(x: Double): Double { val p = ((x - x0) / dx).coerceIn(0.0, n - 1.0); val i = p.toInt().coerceAtMost(n - 2); return c[i] + (c[i + 1] - c[i]) * (p - i) }
            val w = LOG_SOFT.toDouble()
            return FloatArray(CURVE_N) { i -> val x = curveX(i).toDouble(); (x + (at(x + w) - at(x - w)) / (2 * w)).toFloat() }
        }

        /** The log wheels on one value (see [logCurve]). */
        fun logTone(x: Float, shadow: Float, mid: Float, high: Float, low: Float, top: Float): Float =
            curveSample(logCurve(shadow, mid, high, low, top), x)

        /** Half the width of the log wheels' transitions (code values). */
        const val LOG_SOFT = 0.063f
        /** The power on the mid wheel's gamma ratio. */
        private const val LOG_MID_POW = 1.25

        /**
         * The primaries, per channel: lift and gain are one linear step, y = gain·(lift + x·(1 − lift)) / (1 + lift·(gain − 1))
         * – gain scales, lift raises the blacks, and the white end is normalized when both are used; then offset is added;
         * then gamma, x^(1/(1 + gamma)) above 0 and x^(1 − gamma) below. Returns the linear step's (black, slope) and the
         * gamma exponent; the shaders do `pow(max(black + slope·x + offset, 0), exponent)` (without the clamp when the
         * exponent is 1).
         *
         * Per channel with the wheels' colors, and once more on the pixel's Rec. 709 luma with the master values alone
         * (the offset's luma added): the channels keep their color differences and take that luminance. So the master
         * wheels move brightness the same on every color, and the color pucks shift color without changing brightness.
         */
        fun primaries(lift: Float, gain: Float, gamma: Float): Triple<Float, Float, Float> {
            // (the denominator can reach 0 with strongly lowered lift and raised gain – kept away from it)
            val d = max(1f + lift * (gain - 1f), 0.05f)
            val e = if (gamma >= 0f) 1f / (1f + gamma) else 1f - gamma
            return Triple(gain * lift / d, gain * (1f - lift) / d, e)
        }

        /** Below this strongest channel film density fades out (it would turn the chroma noise of the blacks into color). */
        const val DENSITY_DARK_LO = 0.02f
        const val DENSITY_DARK_HI = 0.1f

        /**
         * Film density [d] (0..1) on a pixel (0..1): subtractive saturation. In density terms (−log of the value) each
         * channel gets d times its distance from the pixel's least dense channel added – dye, which only takes light
         * away: `c·(c/max)^d`. Gray and the strongest channel stay, the others darken the more they differ from it, so
         * colors get deeper and darker, never brighter. It depends on the channels' ratios only (the same on every
         * exposure); it fades out in the blacks.
         */
        fun density(rgb: FloatArray, d: Float) {
            val m = max(rgb[0], max(rgb[1], rgb[2]))
            if (d <= 0f || m <= 1e-6f) return
            val e = d * smooth(DENSITY_DARK_LO, DENSITY_DARK_HI, m)
            if (e <= 0f) return
            for (i in 0..2) { val c = max(rgb[i], 0f); rgb[i] = c * (c / m).pow(e) }
        }

        private fun smooth(e0: Float, e1: Float, x: Float): Float {
            val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
            return t * t * (3f - 2f * t)
        }

        private fun band(v: Float, lo: Float, hi: Float, soft: Float): Float {
            val s = max(soft, 0.001f)
            return smooth(lo - s, lo, v) * (1f - smooth(hi, hi + s, v))
        }

        /** The key (0..1): how much of the node applies to a pixel with input [r],[g],[b] at position [x],[y] (0..1, y down). */
        fun key(p: Params, r: Float, g: Float, b: Float, x: Float, y: Float, aspect: Float = 16f / 9f): Float {
            var k = 1f
            p.qual?.let { q ->
                val (h, s, l) = Qualifier.hsl(r, g, b)
                val half = q.hueWidth / 720f
                val kh = if (half >= 0.5f) 1f else {
                    val c = q.hue / 360f
                    val dh = kotlin.math.abs(((h - c + 0.5f) - kotlin.math.floor(h - c + 0.5f)) - 0.5f)
                    1f - smooth(half, half + max(q.soft, 0.001f), dh)
                }
                var kq = kh * band(s, q.satLo, q.satHi, q.soft) * band(l, q.lumLo, q.lumHi, q.soft)
                if (q.invert) kq = 1f - kq
                k *= kq
            }
            p.win?.let { w ->
                // rotated window: the point is rotated back around the center (in pixels, hence the aspect ratio)
                var ex = (x - w.cx) * aspect; var ey = y - w.cy
                if (w.angle != 0f) {
                    val a = Math.toRadians(w.angle.toDouble()); val c = cos(a).toFloat(); val sn = sin(a).toFloat()
                    val rx = ex * c + ey * sn; val ry = -ex * sn + ey * c
                    ex = rx; ey = ry
                }
                val dx = ex / aspect / max(w.rx, 1e-4f); val dy = ey / max(w.ry, 1e-4f)
                val d = if (w.shape == 2) max(kotlin.math.abs(dx), kotlin.math.abs(dy)) else kotlin.math.sqrt(dx * dx + dy * dy)
                val s = max(w.soft * 0.5f, 0.001f)
                var kw = 1f - smooth(1f - s, 1f + s, d)
                if (w.invert) kw = 1f - kw
                k *= kw
            }
            return k
        }

        /**
         * White balance with the eyedropper: temperature and tint for the node so that the color [rgb] (the node's input)
         * becomes neutral (gray) after the node. The node's other values stay; window/qualifier are ignored (the color
         * applies where you tapped). Two-stage search over the full control range – robust however the node is otherwise set.
         */
        fun whiteBalance(n: GradeNode, rgb: FloatArray): Pair<Float, Float> {
            val base = n.copy(enabled = true, mix = 1f, qual = Qualifier(), win = Window())
            fun err(t: Float, u: Float): Float {
                val c = rgb.copyOf()
                apply(base.copy(temp = t, tint = u).params(), c)
                val l = (c[0] + c[1] + c[2]) / 3f
                if (l < 1e-4f) return 1e9f
                val dr = (c[0] - l) / l; val dg = (c[1] - l) / l; val db = (c[2] - l) / l
                return dr * dr + dg * dg + db * db
            }
            var bt = 0f; var bu = 0f; var be = Float.MAX_VALUE
            for (i in -20..20) for (j in -20..20) {
                val t = i / 20f; val u = j / 20f
                val e = err(t, u)
                if (e < be) { be = e; bt = t; bu = u }
            }
            var step = 0.05f
            repeat(4) {
                val ct = bt; val cu = bu
                for (i in -5..5) for (j in -5..5) {
                    val t = (ct + i * step / 5f).coerceIn(-1f, 1f); val u = (cu + j * step / 5f).coerceIn(-1f, 1f)
                    val e = err(t, u)
                    if (e < be) { be = e; bt = t; bu = u }
                }
                step /= 5f
            }
            return bt to bu
        }

        /**
         * The composite curve tables ([Params.curves]: log wheels, then the curves): [CURVE_N] values per channel over
         * code values [CURVE_LO]..[CURVE_HI], so a camera's super-whites and sub-blacks and a lift above white go
         * through; beyond that the end segments continue straight.
         */
        const val CURVE_N = 512
        const val CURVE_LO = -0.5f
        const val CURVE_HI = 1.5f
        /** On the GPU each value is stored as its difference from the straight line, 24 bits over ±[CURVE_RANGE]. */
        const val CURVE_RANGE = 8f
        private const val CURVE_STEPS = 16777215.0

        /**
         * The shaders' decoding of a table texel's bytes `t` (0..255 each) into the difference from the straight line.
         * Written so that no intermediate value is large: some GPUs (the vivo's, in AGSL) work such an expression out
         * in half precision, where the plain `t.r * 65536.0 + …` overflowed (largest half 65504) and the picture went black.
         * The high byte relative to its middle keeps the usual small differences precise there too.
         */
        // ((r·65536 + g·256 + b) · 16/16777215 − 8 rearranged; the constants are checked in LogWheelsTest)
        const val CURVE_DECODE = "((t.r - 128.0) * 0.06250000372529052 + t.g * 0.0002441406395519161 + t.b * 9.536743732496722e-7 + 4.768371866248344e-7)"

        /** The same for the HSL curves' 16-bit texels (high, low byte) → 0..1. */
        const val HSL_DECODE = "(t.r * 0.003906309605554284 + t.g * 1.5259021896696422e-5)"

        /** The code value of a composite table's entry [i]. */
        fun curveX(i: Int): Float = CURVE_LO + i * (CURVE_HI - CURVE_LO) / (CURVE_N - 1)

        /** A composite table ([CURVE_N] entries) at any [x]: linear between the entries, straight on beyond the ends. */
        fun curveSample(t: FloatArray, x: Float): Float {
            val p = (x - CURVE_LO) / (CURVE_HI - CURVE_LO) * (CURVE_N - 1)
            val i = kotlin.math.floor(p).toInt().coerceIn(0, CURVE_N - 2)
            val d0 = t[i] - curveX(i); val d1 = t[i + 1] - curveX(i + 1)
            return x + d0 + (d1 - d0) * (p - i)
        }

        /** A channel's composite table value for the GPU's texture: the difference from the straight line as 24 bits (no table: the identity). */
        fun curve24(c: Array<FloatArray>?, ch: Int, i: Int): Int {
            val d = c?.get(ch)?.get(i)?.let { it - curveX(i) } ?: 0f
            return ((d.coerceIn(-CURVE_RANGE, CURVE_RANGE) + CURVE_RANGE) * (CURVE_STEPS / (2 * CURVE_RANGE)) + 0.5).toInt()
        }

        /** A 256-entry curve over 0..1 ([Curve.table]) at any [x]: outside 0..1 its end segments continue straight. */
        fun sampleExt(t: FloatArray, x: Float): Float = when {
            x < 0f -> t[0] + x * (t[1] - t[0]) * 255f
            x > 1f -> t[255] + (x - 1f) * (t[255] - t[254]) * 255f
            else -> sample(t, x)
        }

        fun sample(t: FloatArray, x: Float): Float {
            val p = x.coerceIn(0f, 1f) * 255f
            val i = p.toInt().coerceAtMost(254)
            val f = p - i
            return t[i] + (t[i + 1] - t[i]) * f
        }

        /**
         * One node on one pixel (values 0..1, gamma-encoded as in Media3's SDR chain). [x], [y] = the pixel's position
         * (0..1, y down) for windows. Returns the key (for "show key").
         */
        fun apply(p: Params, rgb: FloatArray, x: Float = 0.5f, y: Float = 0.5f, aspect: Float = 16f / 9f, colorIn: FloatArray? = null): Float {
            val inR = rgb[0]; val inG = rgb[1]; val inB = rgb[2]
            // with blur/pixelation: the color is computed on the blurred image, the key and mix on the original
            if (colorIn != null) { rgb[0] = colorIn[0]; rgb[1] = colorIn[1]; rgb[2] = colorIn[2] }
            val yIn = 0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2]
            for (i in 0..2) {
                val c = p.lift[i] + p.gain[i] * rgb[i] + p.offset[i]
                rgb[i] = if (p.gammaExp[i] == 1f) c else max(c, 0f).pow(p.gammaExp[i])
            }
            p.ySide?.let { ys ->
                var yv = ys[0] + ys[1] * yIn + 0.2126f * p.offset[0] + 0.7152f * p.offset[1] + 0.0722f * p.offset[2]
                if (ys[2] != 1f) yv = max(yv, 0f).pow(ys[2])
                val d = yv - (0.2126f * rgb[0] + 0.7152f * rgb[1] + 0.0722f * rgb[2])
                for (i in 0..2) rgb[i] += d
            }
            for (i in 0..2) rgb[i] = ((rgb[i] - p.pivot) * p.contrast + p.pivot) * p.wb[i]
            val r = rgb[0]; val g = rgb[1]; val b = rgb[2]
            val hr = p.hueMat[0] * r + p.hueMat[1] * g + p.hueMat[2] * b
            val hg = p.hueMat[3] * r + p.hueMat[4] * g + p.hueMat[5] * b
            val hb = p.hueMat[6] * r + p.hueMat[7] * g + p.hueMat[8] * b
            val luma = 0.2126f * hr + 0.7152f * hg + 0.0722f * hb
            // not clamped: values below black and above white reach the curves
            rgb[0] = luma + (hr - luma) * p.sat
            rgb[1] = luma + (hg - luma) * p.sat
            rgb[2] = luma + (hb - luma) * p.sat
            density(rgb, p.density)
            p.curves?.let { cv -> for (i in 0..2) rgb[i] = curveSample(cv[i], rgb[i]) }
            p.hsl?.let { t -> HslCurves.apply(t, rgb); for (i in 0..2) rgb[i] = rgb[i].coerceIn(0f, 1f) }
            p.lut?.let { l ->
                val o = l.applyTetrahedral(rgb[0], rgb[1], rgb[2])
                for (i in 0..2) rgb[i] = (rgb[i] + (o[i].coerceIn(0f, 1f) - rgb[i]) * p.lutMix)
            }
            val k = if (p.qual != null || p.win != null) key(p, inR, inG, inB, x, y, aspect) else 1f
            val m = p.mix * k
            rgb[0] = inR + (rgb[0] - inR) * m
            rgb[1] = inG + (rgb[1] - inG) * m
            rgb[2] = inB + (rgb[2] - inB) * m
            return k
        }
    }
}

/**
 * A clip's grade: the nodes in order (serial). Log footage is converted with OpenDRT
 * as an effect in a node (wherever the user puts it), not automatically first in the chain.
 */
data class ClipGrade(
    val nodes: List<GradeNode> = listOf(GradeNode(1, "Primär")), val stab: Stabilization? = null,
    /** The clip as a layer: green screen, mask, blend mode (after the grade; see [LayerFx]). */
    val layer: LayerFx? = null,
    /** Motion blur from the camera's movement (after the stabilization; see [MotionBlur]). */
    val mblur: MotionBlur? = null,
) {
    /** Needs the frames' source time (tracked windows, stabilization, motion blur, the mask's keyframes). */
    val needsClock get() = hasTrack || stab != null || mblur != null || layer?.mask?.animated == true || layer?.crop?.animated == true
    /** The whole chain that is computed (the nodes in order). */
    val chain: List<GradeNode> get() = afterFilm(nodes)
    val isNeutral get() = chain.all { it.isNeutral } && stab == null && mblur == null
    val hasTrack get() = nodes.any { it.win.track != null }

    /**
     * The grade for another clip: the stabilization and the tracks belong to this clip's file (its camera and
     * objects, in its source time) and are not carried over – the windows stay where they are. [keepStab] = the recipient's own.
     */
    /**
     * The clip's file was replaced by other content (the same address, other bytes – F08): what was analysed in the old
     * file goes – the stabilization's and the motion blur's paths, their flow, the windows' tracking – and what the person
     * set stays: the stabilization's strength, mode and zoom and the blur's shutter (kept with an empty path that does
     * nothing until the clip is analysed again – the cards say so), the windows themselves, the layer.
     * [stale] gets the analyses that went, so an Undo that hands them back can be turned away ([GradeState]).
     */
    fun forReplacedSource(stale: MutableSet<Any>? = null): ClipGrade {
        stab?.path?.let { stale?.add(it) }
        mblur?.path?.let { stale?.add(it) }
        for (n in nodes) n.win.track?.let { stale?.add(it) }
        layer?.mask?.keys?.takeIf { k -> k.any { it.tracked } }?.let { stale?.add(it) }
        return copy(
            layer = layer.withoutTrackedMask(),
            stab = stab?.let { Stabilization(WindowTrack.EMPTY, it.strength, it.mode, it.maxZoom) },
            mblur = mblur?.let { MotionBlur(WindowTrack.EMPTY, it.shutter, null) },
            nodes = nodes.map { n -> if (n.win.track == null) n else n.copy(win = n.win.copy(track = null)) },
        )
    }

    /** The mask's keyframes that followed something in the old file, gone; the person's own and the mask itself stay. */
    private fun LayerFx?.withoutTrackedMask(): LayerFx? {
        val m = this?.mask ?: return this
        return if (m.keys.none { it.tracked }) this else copy(mask = m.copy(keys = m.keys.filter { !it.tracked }))
    }

    /** What of this grade was analysed in the clip's file (compared by identity, see [forReplacedSource]). */
    fun analyses(): List<Any> = buildList {
        stab?.path?.takeIf { it.size > 0 }?.let { add(it) }
        mblur?.path?.takeIf { it.size > 0 }?.let { add(it) }
        for (n in nodes) n.win.track?.let { add(it) }
        layer?.mask?.keys?.takeIf { k -> k.any { it.tracked } }?.let { add(it) }
    }

    /** [forReplacedSource] for what of this grade is in [stale] (an Undo or Redo handing back the old file's analyses). */
    fun withoutStale(stale: Set<Any>): ClipGrade {
        if (stale.isEmpty()) return this
        val s = stab?.takeIf { it.path in stale }
        val m = mblur?.takeIf { it.path in stale }
        val w = nodes.any { it.win.track?.let { t -> t in stale } == true }
        val k = layer?.mask?.keys?.let { it.isNotEmpty() && it in stale } == true
        if (s == null && m == null && !w && !k) return this
        return copy(
            layer = if (k) layer.withoutTrackedMask() else layer,
            stab = if (s != null) Stabilization(WindowTrack.EMPTY, s.strength, s.mode, s.maxZoom) else stab,
            mblur = if (m != null) MotionBlur(WindowTrack.EMPTY, m.shutter, null) else mblur,
            nodes = nodes.map { n -> if (n.win.track?.let { it in stale } == true) n.copy(win = n.win.copy(track = null)) else n },
        )
    }

    fun forOtherClip(keepStab: Stabilization?, keepLayer: LayerFx? = null, keepBlur: MotionBlur? = null): ClipGrade =
        copy(stab = keepStab, layer = keepLayer, mblur = keepBlur, nodes = nodes.map { n -> if (n.win.track == null) n else n.copy(win = n.win.copy(track = null)) })

    /**
     * Color › Reset: what the color page owns – the nodes (wheels, curves, adjustments, LUTs, qualifiers, windows with
     * their tracking, film) – back to one fresh primary node. What Edit › Picture owns stays as it is, keyframes and all:
     * the layer (keying, mask, blend, crop), the stabilization and the motion blur.
     */
    fun colorReset(): ClipGrade = ClipGrade(stab = stab, layer = layer, mblur = mblur)

    /** The grade at source time [src]: tracked windows moved there (stills, scopes, the CPU path). */
    fun at(src: Double?): ClipGrade = if (!hasTrack) this else copy(nodes = nodes.map { n -> if (n.win.track == null) n else n.copy(win = n.win.at(src)) })

    fun toJson(): JSONObject = JSONObject().put("nodes", JSONArray().also { a -> nodes.forEach { a.put(it.toJson()) } })
        .apply { stab?.let { put("stab", it.toJson()) }; layer?.let { put("layer", it.toJson()) }; mblur?.let { put("mblur", it.toJson()) } }

    /**
     * The whole chain on a bitmap (preview and scopes). With [keyOf] = a node id, that node's key is shown
     * in grayscale instead (a highlight view): white = the node applies, black = it doesn't.
     *
     * [filmRef]: the short side of the clip's original, when [src] is a smaller picture of it (a card, a scope, a
     * still) – a film's sizes in pixels are the export's ([FilmFx.Frame]), and taken in a small picture's own pixels
     * the sharpening's halo came out as many times wider as the picture is smaller, and the grain weaker. 0 = [src] is
     * the picture itself.
     */
    fun applyTo(src: android.graphics.Bitmap, keyOf: Int? = null, filmRef: Int = 0, filmUs: Long = 0L): android.graphics.Bitmap {
        val w = src.width; val h = src.height
        val px = IntArray(w * h)
        src.getPixels(px, 0, w, 0, 0, w, h)
        // the node whose key is shown is computed even if it doesn't color anything yet
        val active = chain.filter { (!it.isNeutral) || (keyOf != null && it.id == keyOf && it.enabled) }
        val ps = active.map { it.params() }
        val keyIdx = if (keyOf == null) -1 else active.indexOfFirst { it.id == keyOf }
        if (ps.isNotEmpty()) {
            val aspect = w.toFloat() / h
            // the whole image as floats, node by node (blur/pixelation needs the neighbors)
            var img = FloatArray(w * h * 3)
            for (i in px.indices) { val c = px[i]; img[i * 3] = ((c shr 16) and 255) / 255f; img[i * 3 + 1] = ((c shr 8) and 255) / 255f; img[i * 3 + 2] = (c and 255) / 255f }
            val rgb = FloatArray(3)
            val ci = FloatArray(3)
            for ((j, p) in ps.withIndex()) {
                val blurred = when {
                    j == keyIdx || !p.neighbors -> null
                    p.blur > 0f || p.pixel > 0f -> Blur.apply(img, w, h, p.blur * w, p.pixel * w)
                    else -> Denoise.apply(img, w, h, p.denoise)
                }
                // a node with film: its key per pixel, so the film applies only inside the window/qualifier
                val keys = if (p.film != null && j != keyIdx && (p.qual != null || p.win != null)) FloatArray(w * h) else null
                for (i in 0 until w * h) {
                    rgb[0] = img[i * 3]; rgb[1] = img[i * 3 + 1]; rgb[2] = img[i * 3 + 2]
                    val x = ((i % w) + 0.5f) / w; val y = ((i / w) + 0.5f) / h
                    if (j == keyIdx) {
                        val k = GradeNode.key(p, rgb[0], rgb[1], rgb[2], x, y, aspect)
                        img[i * 3] = k; img[i * 3 + 1] = k; img[i * 3 + 2] = k
                        continue
                    }
                    if (blurred != null) { ci[0] = blurred[i * 3]; ci[1] = blurred[i * 3 + 1]; ci[2] = blurred[i * 3 + 2] }
                    val k = GradeNode.apply(p, rgb, x, y, aspect, if (blurred != null) ci else null)
                    if (keys != null) keys[i] = k
                    img[i * 3] = rgb[0]; img[i * 3 + 1] = rgb[1]; img[i * 3 + 2] = rgb[2]
                }
                if (j == keyIdx) break
                // the film after the node, on the whole image (stills: the same grain every time)
                // (blended with the node's output by the node's mix × key, as the GPU's last film pass does)
                p.film?.let { f ->
                    val before = img
                    val filmed = FilmFx.applyEncoded(FilmFx.setup(f), img, w, h, filmUs, filmRef)
                    img = if (p.mix >= 0.9999f && keys == null) filmed
                        else FloatArray(filmed.size) { i -> before[i] + (filmed[i] - before[i]) * p.mix * (keys?.get(i / 3) ?: 1f) }
                }
            }
            for (i in px.indices) {
                px[i] = (px[i] and -0x1000000) or ((img[i * 3].coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 16) or
                    ((img[i * 3 + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt() shl 8) or (img[i * 3 + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            }
        }
        val out = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
        out.setPixels(px, 0, w, 0, 0, w, h)
        return out
    }

    /**
     * Media3 effects: one shader pass per active node. With [clip], the passes read the node's current values from
     * [LiveGrades] every frame (playback) – otherwise the values are fixed (export).
     */
    /** [main]: the main player's chain – its first effect counts the clip's frames (see [Occlusion.sawMain]). */
    fun effects(clip: Long? = null, main: Boolean = false,
                /** The short side of the clip's original (the film's sizes in pixels follow it, see [FilmFx.Frame]); 0 = unknown. */
                filmRef: Int = 0,
                /**
                 * The export in HLG: the last active node's OpenDRT renders Rec.2100 HLG (see [hlgReady]). Only that one –
                 * an OpenDRT earlier in the chain renders its SDR display picture as in the preview, and the nodes after
                 * it read that; given HLG it handed them HLG code values in BT.2020 instead (review of 518).
                 */
                hlg: Boolean = false,
                wideGrade: Boolean = false,
                filmSource: VideoHdr.Kind? = null,
                expandPrint: Boolean = false,
                clock: ((Long) -> Double?)? = null): List<androidx.media3.common.Effect> {
        val active = chain.filter { !it.isNeutral }
        // Match preview once. Later prints receive the previous print, not camera light.
        val firstPrint = if (expandPrint || (wideGrade && filmSource != null)) active.indexOfFirst { it.film?.effectsOnly == false } else -1
        return active.flatMapIndexed<GradeNode, androidx.media3.common.Effect> { i, n ->
            val extendedInput = wideGrade || (expandPrint && firstPrint >= 0 && i > firstPrint)
            val expandHere = expandPrint && i == firstPrint
            val p = n.params(hlg && i == active.lastIndex)
            val key = clip?.let { c -> c to n.id }
            // a node with film: its key (window, qualifier) is handed to the film pass, which applies only there
            val link = if (p.film != null) NodeKeyLink(keyed = p.win != null || p.qual != null) else null
            listOf(GradeNodeEffect(p, key, clock, main = main && i == 0, link, extendedInput)) + listOfNotNull(p.film?.let {
                FilmEffect(it, key, main, filmRef, p.mix, link, extendedInput || expandHere,
                    if (i == firstPrint) filmSource else null, expandPrint = expandHere)
            })
        } +
            // stabilization last (the windows are in the source image's coordinates)
            listOfNotNull(stab?.takeIf { clock != null }?.let { StabMatrix(it, clock!!) }) +
            listOfNotNull(mblur?.takeIf { clock != null }?.let { MotionBlurEffect(it, stab, clock!!) })
    }

    /** The node cache point: the last enabled node with cache on (−1 = none). */
    val cachePoint: Int get() = nodes.indexOfLast { it.cache && it.enabled }

    /** Playback effects when the image up to and including node [point] comes from the node cache: the remaining nodes and the stabilization. */
    fun effectsAfter(point: Int, clip: Long?, clock: ((Long) -> Double?)?, main: Boolean = false, filmRef: Int = 0): List<androidx.media3.common.Effect> =
        copy(nodes = afterFilm(nodes).drop(point + 1).ifEmpty { listOf(GradeNode(Int.MIN_VALUE)) }).effects(clip, main, filmRef, clock = clock)

    /**
     * Can be exported in HLG: the last node that colors has OpenDRT over the whole image (no qualifier or window, full
     * mix, no film after it). The nodes before it work on the log footage, so only the display encoding changes – the
     * preview stays SDR and the HLG export renders the same grade at 1000 nits peak.
     */
    val hlgReady: Boolean get() {
        val last = chain.lastOrNull { !it.isNeutral } ?: return false
        return last.drt != null && last.film == null && !last.hasKey && last.mix >= 0.999f
    }

    companion object {
        /**
         * An OpenDRT in the same node as a whole film (not "Effects only") or in a node after it is left out. The film
         * already renders the picture for the display (negative, print and scan); OpenDRT after it read that picture as
         * log footage and rendered it a second time (crushed blacks, clipped saturated color, and an HLG export stretched
         * to 1000 nits). In the film's own node the OpenDRT comes first and the film then read a display picture as the
         * log it is set to. With the film as the last rendering, the clip isn't [hlgReady]: an HLG export converts its
         * picture from SDR (see SdrHlg), as for an ungraded clip.
         *
         * Only a film over the whole picture counts: a film limited by a window or a qualifier leaves the rest of the
         * picture log, which the OpenDRT after it still has to render.
         */
        fun afterFilm(ns: List<GradeNode>): List<GradeNode> {
            var film = false
            return ns.map { n ->
                val whole = rendersFilm(n)
                // the same node too: its OpenDRT comes before its film
                val m = if ((film || whole) && n.drt != null) n.copy(drt = null) else n
                if (whole) film = true  // "Effects only" keeps the image's own colors
                m
            }
        }

        /** The node's film renders the whole picture for the display (see [afterFilm]). */
        fun rendersFilm(n: GradeNode): Boolean = n.film?.effectsOnly == false && n.enabled && n.mix > 0.0001f && !n.hasKey

        /** The node [id]'s OpenDRT is left out in [g] (a whole film renders the picture before it, see [afterFilm]). */
        fun drtIgnored(g: ClipGrade, id: Int): Boolean {
            val n = g.nodes.firstOrNull { it.id == id } ?: return false
            return n.drt != null && afterFilm(g.nodes).firstOrNull { it.id == id }?.drt == null
        }

        /** Older projects may have "input" (removed log conversion) – it is ignored. */
        fun fromJson(o: JSONObject?): ClipGrade {
            val stab = Stabilization.fromJson(o?.optJSONObject("stab"))
            val layer = LayerFx.fromJson(o?.optJSONObject("layer"))
            val mblur = MotionBlur.fromJson(o?.optJSONObject("mblur"))
            val a = o?.optJSONArray("nodes") ?: return ClipGrade(stab = stab, layer = layer, mblur = mblur)
            val n = (0 until a.length()).map { GradeNode.fromJson(a.getJSONObject(it)) }
            return if (n.isEmpty()) ClipGrade(stab = stab, layer = layer, mblur = mblur) else ClipGrade(n, stab, layer, mblur)
        }
    }
}

/** An affine map in pixels (y down): x' = a·x + b·y + tx, y' = c·x + d·y + ty. */
data class Affine(val a: Float, val b: Float, val c: Float, val d: Float, val tx: Float, val ty: Float) {
    fun map(x: Float, y: Float) = floatArrayOf(a * x + b * y + tx, c * x + d * y + ty)
    fun inverse(): Affine {
        val det = a * d - b * c
        val ia = d / det; val ib = -b / det; val ic = -c / det; val id = a / det
        return Affine(ia, ib, ic, id, -(ia * tx + ib * ty), -(ic * tx + id * ty))
    }
    companion object { val ID = Affine(1f, 0f, 0f, 1f, 0f, 0f) }
}

/**
 * Stabilization: the camera path ([path], the whole image's motion frame by frame, see [WindowTracker.cameraPath]) and a
 * smooth path the image is moved, rotated and scaled to. The image is zoomed ([zoom]) so no edges show.
 *
 * [mode] 0 = smooth camera ([strength] 0..1 = how smooth), 1 = tripod (the camera stands
 * still, "Camera Lock"). The zoom is limited by [maxZoom]; if it isn't enough for the desired path, the path is pulled
 * toward the real one where needed – softly, by alternately smoothing and projecting into the allowed region
 * (the same principle as the "crop window" in Grundmann et al., Auto-Directed Video Stabilization with Robust L1
 * Optimal Camera Paths, CVPR 2011) – so the edges never show and no jerks appear.
 */
class Stabilization(val path: WindowTrack, val strength: Float = 0.6f, val mode: Int = 0, val maxZoom: Float = 1.2f) {
    private val sigma get() = 3f + strength.coerceIn(0f, 1f) * 57f // frames

    /** The solved path for an aspect ratio: [x, y] in pixels (image 1000 high), log scale, rotation – and the zoom. */
    private class Solved(val sx: FloatArray, val sy: FloatArray, val sl: FloatArray, val sr: FloatArray, val zoom: Float)

    private val solvedCache = HashMap<Int, Solved>()
    // the key rounded (not truncated) to three decimals: the video's and the preview's aspect ratios often differ
    // only in the fourth decimal – same solution (the margin in the coverage check covers that difference)
    private fun solved(aspect: Float): Solved = synchronized(solvedCache) { solvedCache.getOrPut(Math.round(aspect * 1000f)) { solve(aspect) } }

    /** The correction for one frame: the content (raw path) → the smooth path, around the image center. */
    private fun corr(px: Float, py: Float, pl: Float, pr: Float, sx: Float, sy: Float, sl: Float, sr: Float): Affine {
        val k = kotlin.math.exp(sl - pl)
        val th = sr - pr
        val co = kotlin.math.cos(th) * k; val si = kotlin.math.sin(th) * k
        return Affine(co, -si, si, co, sx - (co * px - si * py), sy - (si * px + co * py))
    }

    /** Does the zoomed, corrected image cover the whole frame (corners inside the source image)? */
    private fun covers(c: Affine, z: Float, hw: Float, hh: Float): Boolean {
        val inv = Affine(c.a * z, c.b * z, c.c * z, c.d * z, c.tx * z, c.ty * z).inverse()
        for (i in 0..3) {
            val p = inv.map(if (i and 1 == 0) -hw else hw, if (i < 2) -hh else hh)
            if (kotlin.math.abs(p[0]) > hw + 0.5f || kotlin.math.abs(p[1]) > hh + 0.5f) return false
        }
        return true
    }

    private fun solve(aspect: Float): Solved {
        val n = path.size
        val w = 1000f * aspect; val h = 1000f
        val hw = w / 2; val hh = h / 2
        if (n == 0) return Solved(FloatArray(0), FloatArray(0), FloatArray(0), FloatArray(0), 1f)
        val px = FloatArray(n) { path.dx[it] * w }
        val py = FloatArray(n) { path.dy[it] * h }
        val pl = FloatArray(n) { kotlin.math.ln(path.s[it].coerceAtLeast(1e-3f)) }
        val pr = path.r.copyOf()
        // desired path
        fun target(v: FloatArray): FloatArray = if (mode == 1) tripodTarget(v) else WindowTrack.gauss(v, sigma)
        var sx = target(px); var sy = target(py); var sl = target(pl); var sr = target(pr)
        fun fits(i: Int, z: Float) = covers(corr(px[i], py[i], pl[i], pr[i], sx[i], sy[i], sl[i], sr[i]), z, hw, hh)
        // smallest zoom that suffices for the desired path
        fun allFit(z: Float): Boolean { for (i in 0 until n) if (!fits(i, z)) return false; return true }
        val zMax = maxZoom.coerceIn(1f, 2f)
        var z: Float
        if (allFit(1f)) z = 1f
        else if (allFit(zMax)) {
            var lo = 1f; var hi = zMax
            repeat(14) { val m = (lo + hi) / 2; if (allFit(m)) hi = m else lo = m }
            z = hi
        } else {
            z = zMax
            // alternately project into the allowed region (per frame: as much of the correction as fits) and smooth;
            // a pure projection last so the edges are guaranteed not to show
            val smoothSigma = if (mode == 1) 6f + 30f * strength.coerceIn(0f, 1f) else (sigma / 3f).coerceAtLeast(2f)
            repeat(25) { iter ->
                for (i in 0 until n) {
                    if (fits(i, z)) continue
                    var lo = 0f; var hi = 1f
                    val ox = sx[i]; val oy = sy[i]; val ol = sl[i]; val orr = sr[i]
                    repeat(12) {
                        val m = (lo + hi) / 2
                        val c = corr(px[i], py[i], pl[i], pr[i], px[i] + (ox - px[i]) * m, py[i] + (oy - py[i]) * m, pl[i] + (ol - pl[i]) * m, pr[i] + (orr - pr[i]) * m)
                        if (covers(c, z, hw, hh)) lo = m else hi = m
                    }
                    sx[i] = px[i] + (ox - px[i]) * lo; sy[i] = py[i] + (oy - py[i]) * lo
                    sl[i] = pl[i] + (ol - pl[i]) * lo; sr[i] = pr[i] + (orr - pr[i]) * lo
                }
                if (iter < 24) { sx = WindowTrack.gauss(sx, smoothSigma); sy = WindowTrack.gauss(sy, smoothSigma); sl = WindowTrack.gauss(sl, smoothSigma); sr = WindowTrack.gauss(sr, smoothSigma) }
            }
        }
        return Solved(sx, sy, sl, sr, z)
    }

    private fun lerp(a: FloatArray, f: Double): Float {
        val n = a.size
        if (n == 0) return 0f
        val i = f.toInt().coerceIn(0, n - 1); val j = (i + 1).coerceAtMost(n - 1); val k = (f - i).toFloat()
        return a[i] + (a[j] - a[i]) * k
    }

    /** The correction (without zoom) at source time [src] for an image [w]×[h], around the image center. */
    fun correction(src: Double, w: Float, h: Float): Affine {
        val n = path.size
        if (n == 0) return Affine.ID
        val sv = solved(w / h)
        val f = ((src - path.t0) / path.dt).coerceIn(0.0, (n - 1).toDouble())
        // the solution is in an image 1000 high – scale to the image's pixels
        val u = h / 1000f
        val px = lerp(path.dx, f) * w; val py = lerp(path.dy, f) * h
        val pl = kotlin.math.ln(lerp(path.s, f).coerceAtLeast(1e-3f)); val pr = lerp(path.r, f)
        return corr(px, py, pl, pr, lerp(sv.sx, f) * u, lerp(sv.sy, f) * u, lerp(sv.sl, f), lerp(sv.sr, f))
    }

    /** Correction with zoom at [src]. */
    fun transform(src: Double, w: Float, h: Float): Affine {
        val z = zoom(w / h)
        val c = correction(src, w, h)
        return Affine(c.a * z, c.b * z, c.c * z, c.d * z, c.tx * z, c.ty * z)
    }

    /** The camera's path after the correction at [src]: [x, y] as fractions of the image, zoom included. */
    fun smoothAt(src: Double, aspect: Float): FloatArray {
        val n = path.size
        if (n == 0) return floatArrayOf(0f, 0f)
        val sv = solved(aspect)
        val f = ((src - path.t0) / path.dt).coerceIn(0.0, (n - 1).toDouble())
        return floatArrayOf(lerp(sv.sx, f) / (1000f * aspect) * sv.zoom, lerp(sv.sy, f) / 1000f * sv.zoom)
    }

    /** The zoom that keeps the edges out of frame (at most [maxZoom]). */
    fun zoom(aspect: Float): Float = solved(aspect).zoom

    fun withStrength(v: Float) = Stabilization(path, v.coerceIn(0f, 1f), mode, maxZoom)
    fun withMode(m: Int) = Stabilization(path, strength, m.coerceIn(0, 1), maxZoom)
    fun withMaxZoom(z: Float) = Stabilization(path, strength, mode, z.coerceIn(1f, 1.5f))

    fun toJson(): JSONObject = JSONObject().put("path", path.toJson()).put("str", strength.toDouble()).put("mode", mode).put("zmax", maxZoom.toDouble())
        .apply { if (needsAnalysis) put("again", true) }

    /** The file was replaced since the analysis (F08): the settings are kept, the path is empty – analyse again. */
    val needsAnalysis get() = path.size == 0

    override fun equals(other: Any?) = other is Stabilization && other.path == path && other.strength == strength && other.mode == mode && other.maxZoom == maxZoom
    override fun hashCode() = ((path.hashCode() * 31 + strength.hashCode()) * 31 + mode) * 31 + maxZoom.hashCode()

    companion object {
        /**
         * Tripod: every frame aims at the path's mean. The mean is summed once (in Double, in index order, rounded to
         * Float once) and copied into every frame – summing it again per frame made a tripod solve quadratic in the
         * path's length, seconds for a long 60 fps range.
         */
        internal fun tripodTarget(v: FloatArray): FloatArray { val m = v.average().toFloat(); return FloatArray(v.size) { m } }

        fun fromJson(o: JSONObject?): Stabilization? {
            val p = WindowTrack.fromJson(o?.optJSONObject("path")) ?: (if (o?.optBoolean("again") == true) WindowTrack.EMPTY else return null)
            return Stabilization(p, o!!.optDouble("str", 0.6).toFloat(), o.optInt("mode", 0).coerceIn(0, 1), o.optDouble("zmax", 1.3).toFloat().coerceIn(1f, 1.5f))
        }
    }
}

/** Stabilization as a Media3 effect: the frame's source time → the correction (in NDC, y up). */
@OptIn(UnstableApi::class)
class StabMatrix(private val stab: Stabilization, private val clock: (Long) -> Double?) : androidx.media3.effect.MatrixTransformation {
    @Volatile private var w = 1920f
    @Volatile private var h = 1080f

    override fun configure(inputWidth: Int, inputHeight: Int): androidx.media3.common.util.Size {
        if (inputWidth > 0 && inputHeight > 0) { w = inputWidth.toFloat(); h = inputHeight.toFloat() }
        return androidx.media3.common.util.Size(inputWidth, inputHeight)
    }

    override fun getMatrix(presentationTimeUs: Long): android.graphics.Matrix {
        val src = clock(presentationTimeUs) ?: return android.graphics.Matrix()
        val t = stab.transform(src, w, h)
        val hw = w / 2; val hh = h / 2
        // the correction is in pixels (y down, around the center); NDC has y up (b, c, ty flip sign)
        // and different scales in x and y – hence via pixels, so the rotation comes out right
        val toPx = android.graphics.Matrix().apply { setScale(hw, hh) }
        val fromPx = android.graphics.Matrix().apply { setScale(1f / hw, 1f / hh) }
        val r = android.graphics.Matrix()
        r.setValues(floatArrayOf(t.a, -t.b, t.tx, -t.c, t.d, -t.ty, 0f, 0f, 1f))
        return android.graphics.Matrix(toPx).apply { postConcat(r); postConcat(fromPx) }
    }
}

/**
 * Motion blur as from a slower shutter: phone footage is exposed for a fraction of the frame, so a pan stays sharp and
 * stutters. Each part of the picture is smeared along its own movement for [shutter] degrees of the frame (180° = half
 * the frame's time): [flow] names the clip's dense motion (see [MotionFlow]), and [MotionBlurEffect] blurs every pixel
 * along it – the camera's movement, what moves in the picture, zoom and turns alike. With stabilization, only the
 * movement left after it counts.
 *
 * Without the flow (a blur made before it, or a project brought from another phone) the whole frame is smeared along
 * the camera's movement ([path], see [WindowTracker.cameraPath]) in one direction.
 */
class MotionBlur(val path: WindowTrack, val shutter: Float = 180f, val flow: String? = null) {
    /** The smear at source time [src] for an image of [aspect]: [x, y] as fractions of the image, y down. */
    fun at(src: Double, stab: Stabilization?, aspect: Float): FloatArray {
        val a: FloatArray; val b: FloatArray
        if (stab != null) { a = stab.smoothAt(src - path.dt, aspect); b = stab.smoothAt(src + path.dt, aspect) }
        else { a = path.at(src - path.dt); b = path.at(src + path.dt) }
        val k = shutter / 360f / 2f
        val x = (b[0] - a[0]) * k; val y = (b[1] - a[1]) * k
        val len = kotlin.math.hypot(x, y)
        val cut = if (len > MAX) MAX / len else 1f
        return floatArrayOf(x * cut, y * cut)
    }

    fun withShutter(v: Float) = MotionBlur(path, v.coerceIn(MIN_SHUTTER, MAX_SHUTTER), flow)
    fun toJson(): JSONObject = JSONObject().put("path", path.toJson()).put("shutter", shutter.toDouble()).apply { flow?.let { put("flow", it) }; if (needsAnalysis) put("again", true) }

    /** The file was replaced since the analysis (F08): the shutter is kept, the path is empty – analyse again. */
    val needsAnalysis get() = path.size == 0 && flow == null
    override fun equals(other: Any?) = other is MotionBlur && other.path == path && other.shutter == shutter && other.flow == flow
    override fun hashCode() = (path.hashCode() * 31 + shutter.hashCode()) * 31 + (flow?.hashCode() ?: 0)

    companion object {
        const val MIN_SHUTTER = 45f
        const val MAX_SHUTTER = 360f
        /** The longest smear (fraction of the image): a whip pan would otherwise wash the picture out and show the samples. */
        const val MAX = 0.08f
        fun fromJson(o: JSONObject?): MotionBlur? {
            val p = WindowTrack.fromJson(o?.optJSONObject("path")) ?: (if (o?.optBoolean("again") == true) WindowTrack.EMPTY else return null)
            return MotionBlur(p, o!!.optDouble("shutter", 180.0).toFloat().coerceIn(MIN_SHUTTER, MAX_SHUTTER), o.optString("flow").takeIf { it.isNotEmpty() })
        }
    }
}

/** [MotionBlur] as a Media3 effect: [clock] = the frame's source time. */
@OptIn(UnstableApi::class)
class MotionBlurEffect(private val blur: MotionBlur, private val stab: Stabilization?, private val clock: (Long) -> Double?) : androidx.media3.effect.GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): androidx.media3.effect.GlShaderProgram =
        blur.flow?.let { MotionFlow.open(context, it) }?.let { FlowBlurProgram(it, blur.shutter, stab, clock, useHdr) } ?: Program(blur, stab, clock, useHdr)

    private class Program(private val blur: MotionBlur, private val stab: Stabilization?, private val clock: (Long) -> Double?, useHdr: Boolean) : androidx.media3.effect.BaseGlShaderProgram(useHdr, 1) {
        private val program = androidx.media3.common.util.GlProgram(TetraShaders.VERTEX, FRAGMENT).apply {
            setBufferAttribute("aFramePosition", androidx.media3.common.util.GlUtil.getNormalizedCoordinateBounds(), androidx.media3.common.util.GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        private var aspect = 16f / 9f

        override fun configure(inputWidth: Int, inputHeight: Int): androidx.media3.common.util.Size {
            if (inputWidth > 0 && inputHeight > 0) aspect = inputWidth.toFloat() / inputHeight
            return androidx.media3.common.util.Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val v = clock(presentationTimeUs)?.let { blur.at(it, stab, aspect) } ?: floatArrayOf(0f, 0f)
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                // texture coordinates have y up
                program.setFloatsUniform("uBlur", floatArrayOf(v[0], -v[1]))
                program.bindAttributesAndUniforms()
                android.opengl.GLES20.glDrawArrays(android.opengl.GLES20.GL_TRIANGLE_STRIP, 0, 4)
                androidx.media3.common.util.GlUtil.checkGlError()
            } catch (e: Exception) {
                throw androidx.media3.common.VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try { program.delete() } catch (e: Exception) { throw androidx.media3.common.VideoFrameProcessingException(e) }
        }
    }

    private companion object {
        const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uBlur;
varying vec2 vTexSamplingCoord;
void main() {
  vec4 sum = vec4(0.0);
  for (int i = 0; i < 16; i++) {
    float f = float(i) / 15.0 - 0.5;
    sum += texture2D(uTexSampler, clamp(vTexSamplingCoord + uBlur * f, 0.0, 1.0));
  }
  gl_FragColor = sum / 16.0;
}
"""
    }
}

/**
 * Noise reduction: each pixel becomes the mean of its 5 × 5 neighbors weighted by distance (σ 1.5 px) and by how
 * alike their color is (σ grows with [strength] from 0.012 to 0.112 in code values) – flat areas smooth out, edges
 * stay. The same weights as the shaders (GradeShaders, AgslShaders); edges read the nearest pixel.
 */
object Denoise {
    const val R = 2
    fun sigma(strength: Float) = 0.012f + 0.1f * strength.coerceIn(0f, 1f)

    fun apply(img: FloatArray, w: Int, h: Int, strength: Float): FloatArray {
        val out = FloatArray(img.size)
        val sr = sigma(strength)
        val inv = 1f / (2f * sr * sr)
        val sp = FloatArray((2 * R + 1) * (2 * R + 1)) { k -> val dx = k % (2 * R + 1) - R; val dy = k / (2 * R + 1) - R; kotlin.math.exp(-(dx * dx + dy * dy) / 4.5f) }
        for (y in 0 until h) for (x in 0 until w) {
            val i0 = (y * w + x) * 3
            val r0 = img[i0]; val g0 = img[i0 + 1]; val b0 = img[i0 + 2]
            var ar = 0f; var ag = 0f; var ab = 0f; var ws = 0f
            var k = 0
            for (dy in -R..R) for (dx in -R..R) {
                val i = ((y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)) * 3
                val r = img[i]; val g = img[i + 1]; val b = img[i + 2]
                val d = (r - r0) * (r - r0) + (g - g0) * (g - g0) + (b - b0) * (b - b0)
                val wt = sp[k++] * kotlin.math.exp(-d * inv)
                ar += r * wt; ag += g * wt; ab += b * wt; ws += wt
            }
            out[i0] = ar / ws; out[i0 + 1] = ag / ws; out[i0 + 2] = ab / ws
        }
        return out
    }
}

/** Blur and pixelation on the CPU (stills, scopes): three box blurs ≈ Gaussian, block mean for pixelation. */
object Blur {
    fun apply(img: FloatArray, w: Int, h: Int, radiusPx: Float, pixelPx: Float): FloatArray {
        var a = img
        if (pixelPx >= 1f) a = pixelate(a, w, h, pixelPx.toInt().coerceAtLeast(2))
        if (radiusPx >= 0.5f) {
            // three boxes of radius r give roughly a Gaussian with sigma ≈ r; the disc radius ≈ 2 sigma
            val r = (radiusPx / 2f).toInt().coerceAtLeast(1)
            repeat(3) { a = box(a, w, h, r, true); a = box(a, w, h, r, false) }
        }
        return if (a === img) img.copyOf() else a
    }

    private fun box(src: FloatArray, w: Int, h: Int, r: Int, horizontal: Boolean): FloatArray {
        val out = FloatArray(src.size)
        val n = if (horizontal) w else h
        val lines = if (horizontal) h else w
        val acc = FloatArray(3)
        for (l in 0 until lines) {
            fun idx(k: Int) = (if (horizontal) l * w + k.coerceIn(0, n - 1) else k.coerceIn(0, n - 1) * w + l) * 3
            acc.fill(0f)
            for (k in -r..r) { val i = idx(k); acc[0] += src[i]; acc[1] += src[i + 1]; acc[2] += src[i + 2] }
            val inv = 1f / (2 * r + 1)
            for (k in 0 until n) {
                val o = idx(k)
                out[o] = acc[0] * inv; out[o + 1] = acc[1] * inv; out[o + 2] = acc[2] * inv
                val add = idx(k + r + 1); val sub = idx(k - r)
                acc[0] += src[add] - src[sub]; acc[1] += src[add + 1] - src[sub + 1]; acc[2] += src[add + 2] - src[sub + 2]
            }
        }
        return out
    }

    private fun pixelate(src: FloatArray, w: Int, h: Int, b: Int): FloatArray {
        val out = FloatArray(src.size)
        var by = 0
        while (by < h) {
            var bx = 0
            while (bx < w) {
                val x1 = minOf(w, bx + b); val y1 = minOf(h, by + b)
                var r = 0f; var g = 0f; var bl = 0f; var n = 0
                for (y in by until y1) for (x in bx until x1) { val i = (y * w + x) * 3; r += src[i]; g += src[i + 1]; bl += src[i + 2]; n++ }
                r /= n; g /= n; bl /= n
                for (y in by until y1) for (x in bx until x1) { val i = (y * w + x) * 3; out[i] = r; out[i + 1] = g; out[i + 2] = bl }
                bx += b
            }
            by += b
        }
        return out
    }
}

object GradeShaders {
    // Only the film startup fallback needs the film curve in a grade program.
    fun filmFallback() = fragment(true)
    const val VERTEX = TetraShaders.VERTEX
    val FRAGMENT = fragment(false)

    private fun fragment(filmFallback: Boolean) = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uCurves;
uniform sampler2D uHsl;
uniform float uUseHsl;
uniform float uWideGrade;
${if (filmFallback) FilmGl.FILM_RANGE else ""}
uniform sampler2D uLut;
uniform vec3 uLift;
uniform vec3 uGammaExp;
uniform vec3 uGain;
uniform vec3 uOffset;
uniform vec3 uYSide;
uniform float uUseY;
uniform float uContrast;
uniform float uPivot;
uniform vec3 uWb;
uniform float uSat;
uniform float uDensity;
uniform mat3 uHue;
uniform float uMix;
// 1: write the node's key (window × qualifier) instead of the color – handed to the node's film pass (NodeKeyLink)
uniform float uKeyOut;
uniform float uUseCurves;
uniform float uUseLut;
uniform float uLutSize;
uniform float uLutTiles;
uniform vec2 uLutTex;
uniform vec3 uLutMin;
uniform vec3 uLutMax;
uniform float uLutMix;
uniform float uUseQual;
uniform vec3 uQualHue;
uniform vec3 uQualSat;
uniform vec3 uQualLum;
uniform float uQualInv;
uniform float uUseWin;
uniform vec4 uWin;
uniform vec3 uWinOpt;
uniform vec2 uWinRot;
uniform float uAspect;
uniform float uBlur;
// noise reduction (Denoise): strength 0..1 and the size of a pixel in texture coordinates
uniform float uDenoise;
uniform vec2 uTexel;
uniform float uPixel;
varying vec2 vTexSamplingCoord;

vec3 fetchLut(vec3 i) {
  // (half a tile in: a division that should come out whole may land just under it – the Galaxy S22 Ultra's GPU read the
  // wrong tile at every row's first, and any LUT or OpenDRT looked like a negative)
  float ty = floor((i.b + 0.5) / uLutTiles);
  float tx = i.b - ty * uLutTiles;
  vec2 uv = vec2((tx * uLutSize + i.r + 0.5) / uLutTex.x, (ty * uLutSize + i.g + 0.5) / uLutTex.y);
  return texture2D(uLut, uv).rgb;
}

vec3 lut3(vec3 rgb) {
  vec3 p = clamp((rgb - uLutMin) / (uLutMax - uLutMin), 0.0, 1.0) * (uLutSize - 1.0);
  vec3 b = min(floor(p), vec3(uLutSize - 2.0));
  vec3 f = p - b;
  vec3 c000 = fetchLut(b);
  vec3 c111 = fetchLut(b + vec3(1.0));
  vec3 res;
  if (f.r >= f.g) {
    if (f.g >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.g - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    } else if (f.r >= f.b) {
      res = (1.0 - f.r) * c000 + (f.r - f.b) * fetchLut(b + vec3(1.0, 0.0, 0.0)) + (f.b - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    } else {
      res = (1.0 - f.b) * c000 + (f.b - f.r) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.r - f.g) * fetchLut(b + vec3(1.0, 0.0, 1.0)) + f.g * c111;
    }
  } else {
    if (f.b >= f.g) {
      res = (1.0 - f.b) * c000 + (f.b - f.g) * fetchLut(b + vec3(0.0, 0.0, 1.0)) + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else if (f.b >= f.r) {
      res = (1.0 - f.g) * c000 + (f.g - f.b) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.b - f.r) * fetchLut(b + vec3(0.0, 1.0, 1.0)) + f.r * c111;
    } else {
      res = (1.0 - f.g) * c000 + (f.g - f.r) * fetchLut(b + vec3(0.0, 1.0, 0.0)) + (f.r - f.b) * fetchLut(b + vec3(1.0, 1.0, 0.0)) + f.b * c111;
    }
  }
  return res;
}

vec3 toHsl(vec3 c) {
  float mx = max(c.r, max(c.g, c.b));
  float mn = min(c.r, min(c.g, c.b));
  float l = (mx + mn) * 0.5;
  float d = mx - mn;
  float s = 0.0;
  float h = 0.0;
  if (d > 0.00001) {
    s = l > 0.5 ? d / (2.0 - mx - mn) : d / (mx + mn);
    if (mx == c.r) {
      h = (c.g - c.b) / d + (c.g < c.b ? 6.0 : 0.0);
    } else if (mx == c.g) {
      h = (c.b - c.r) / d + 2.0;
    } else {
      h = (c.r - c.g) / d + 4.0;
    }
    h = h / 6.0;
  }
  return vec3(h, s, l);
}

float band(float v, float lo, float hi, float soft) {
  float s = max(soft, 0.001);
  return smoothstep(lo - s, lo, v) * (1.0 - smoothstep(hi, hi + s, v));
}

float keyOf(vec3 inRgb) {
  float k = 1.0;
  if (uUseQual > 0.5) {
    vec3 hsl = toHsl(clamp(inRgb, 0.0, 1.0));
    float kh = 1.0;
    if (uQualHue.y < 0.5) {
      float dh = abs(fract(hsl.x - uQualHue.x + 0.5) - 0.5);
      kh = 1.0 - smoothstep(uQualHue.y, uQualHue.y + max(uQualHue.z, 0.001), dh);
    }
    float kq = kh * band(hsl.y, uQualSat.x, uQualSat.y, uQualSat.z) * band(hsl.z, uQualLum.x, uQualLum.y, uQualLum.z);
    if (uQualInv > 0.5) kq = 1.0 - kq;
    k = k * kq;
  }
  if (uUseWin > 0.5) {
    vec2 p = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
    vec2 e = p - uWin.xy;
    e.x *= uAspect;
    e = vec2(e.x * uWinRot.x + e.y * uWinRot.y, -e.x * uWinRot.y + e.y * uWinRot.x);
    e.x /= uAspect;
    vec2 d2 = e / max(uWin.zw, vec2(0.0001));
    float d = uWinOpt.x > 1.5 ? max(abs(d2.x), abs(d2.y)) : length(d2);
    float s = max(uWinOpt.y * 0.5, 0.001);
    float kw = 1.0 - smoothstep(1.0 - s, 1.0 + s, d);
    if (uWinOpt.z > 0.5) kw = 1.0 - kw;
    k = k * kw;
  }
  return k;
}

vec3 colorIn(vec4 src) {
  vec2 uv = vTexSamplingCoord;
  vec3 cin = src.rgb;
  if (uPixel > 0.0) {
    vec2 cell = vec2(uPixel, uPixel * uAspect);
    // the grid from the image's top edge (texture y runs bottom-up) – the same blocks as the preview and the CPU path
    vec2 q = vec2(uv.x, 1.0 - uv.y);
    q = (floor(q / cell) + 0.5) * cell;
    uv = vec2(q.x, 1.0 - q.y);
    cin = texture2D(uTexSampler, uv).rgb;
  }
  if (uBlur > 0.0) {
    // disc of 32 points at the golden angle (even coverage), slightly heavier in the center
    vec3 acc = vec3(0.0);
    float ws = 0.0;
    for (int i = 0; i < 32; i++) {
      float fi = float(i);
      float rr = sqrt((fi + 0.5) / 32.0);
      float a = fi * 2.39996323;
      vec2 o = vec2(cos(a), sin(a)) * rr * uBlur;
      o.y *= uAspect;
      float wgt = 1.0 - 0.5 * rr;
      acc += texture2D(uTexSampler, uv + o).rgb * wgt;
      ws += wgt;
    }
    cin = acc / ws;
  }
  if (uDenoise > 0.0 && uBlur <= 0.0 && uPixel <= 0.0) {
    // edge-keeping: neighbors weighted by distance and by how alike their color is (as Denoise on the CPU)
    float sr = 0.012 + 0.1 * uDenoise;
    float inv = 1.0 / (2.0 * sr * sr);
    vec3 acc = vec3(0.0);
    float ws = 0.0;
    for (int dy = -2; dy <= 2; dy++) {
      for (int dx = -2; dx <= 2; dx++) {
        vec2 o = vec2(float(dx), float(dy));
        vec3 c = texture2D(uTexSampler, clamp(uv + o * uTexel, 0.5 * uTexel, 1.0 - 0.5 * uTexel)).rgb;
        vec3 d = c - cin;
        float wgt = exp(-dot(o, o) / 4.5) * exp(-dot(d, d) * inv);
        acc += c * wgt;
        ws += wgt;
      }
    }
    cin = acc / ws;
  }
  return cin;
}

// a channel's curve (log wheels and curves; see GradeNode.CURVE_N): a row of the table holds each value's difference
// from the straight line (24 bits in red, green, blue) over x ${GradeNode.CURVE_LO}..${GradeNode.CURVE_HI}; linear
// between the entries, straight on beyond the ends
float curveTexel(float i, float row) {
  vec3 t = floor(texture2D(uCurves, vec2((i + 0.5) / ${GradeNode.CURVE_N}.0, (row + 0.5) / 3.0)).rgb * 255.0 + 0.5);
  return ${GradeNode.CURVE_DECODE};
}
float curveAt(float row, float x) {
  float p = (x - (${GradeNode.CURVE_LO})) * ${(GradeNode.CURVE_N - 1) / (GradeNode.CURVE_HI - GradeNode.CURVE_LO)};
  float i = clamp(floor(p), 0.0, ${GradeNode.CURVE_N - 2}.0);
  return x + mix(curveTexel(i, row), curveTexel(i + 1.0, row), p - i);
}

// an HSL curve (a row of the table: 16 bits as high, low byte) at x 0..1, linearly interpolated
float hslTexel(float i, float row) {
  vec2 t = floor(texture2D(uHsl, vec2((i + 0.5) / 512.0, (row + 0.5) / 6.0)).rg * 255.0 + 0.5);
  return ${GradeNode.HSL_DECODE};
}
float hslAt(float row, float x) {
  float p = clamp(x, 0.0, 1.0) * 511.0;
  float i = min(floor(p), 510.0);
  return mix(hslTexel(i, row), hslTexel(i + 1.0, row), p - i);
}

// the HSL curves (see HslCurves.apply): hue and saturation in the plane across the gray axis, luma Rec. 709
vec3 hslCurves(vec3 c) {
  float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
  vec3 dm = c - vec3((c.r + c.g + c.b) / 3.0);
  float a1 = (dm.r - dm.g) / 1.4142135;
  float a2 = (dm.r + dm.g - 2.0 * dm.b) / 2.4494898;
  float sat = length(vec2(a1, a2)) * 1.2247449;
  float hue = 0.0;
  if (sat > 1e-6) hue = fract((atan(a2, a1) - 0.5235988) / 6.2831853 + 1.0);
  // the hue curves fade out towards gray, where the hue is mostly noise (see HslCurves.apply)
  float w = sat * sat / (sat * sat + 0.0009);
  float turn = (0.5 - hslAt(0.0, hue)) * 6.2831853 * w;
  float gain = 2.0 * mix(0.5, hslAt(1.0, hue), w) * 4.0 * hslAt(3.0, y) * hslAt(4.0, sat);
  float lum = (2.0 * hslAt(2.0, hue) - 1.0) * w + (2.0 * hslAt(5.0, sat) - 1.0);
  vec3 d = c - vec3(y);
  if (turn != 0.0) {
    float co = cos(turn); float si = sin(turn); float k = 0.57735027;
    float kd = (d.r + d.g + d.b) * k;
    vec3 kx = k * vec3(d.b - d.g, d.r - d.b, d.g - d.r);
    d = d * co + kx * si + vec3(k * kd * (1.0 - co));
    d -= vec3(dot(d, vec3(0.2126, 0.7152, 0.0722)));
  }
  // Only table coordinates need bounding. Retain signed, extended RGB for the next node.
  vec3 adjusted = vec3(y + lum * y) + d * gain;
  return uWideGrade > 0.5 ? adjusted : clamp(adjusted, 0.0, 1.0);
}

void main() {
  vec4 src = texture2D(uTexSampler, vTexSamplingCoord);
  vec3 cin = colorIn(src);
  vec3 c = uLift + uGain * cin + uOffset;
  // gamma (not where the exponent is 1: there the values below 0 stay until the luminance is set)
  c = mix(pow(max(c, vec3(0.0)), uGammaExp), c, step(abs(uGammaExp - vec3(1.0)), vec3(1e-6)));
  if (uUseY > 0.5) {
    vec3 w = vec3(0.2126, 0.7152, 0.0722);
    float yv = uYSide.x + uYSide.y * dot(cin, w) + dot(uOffset, w);
    if (abs(uYSide.z - 1.0) > 1e-6) yv = pow(max(yv, 0.0), uYSide.z);
    c += vec3(yv - dot(c, w));
  }
  c = (c - vec3(uPivot)) * uContrast + vec3(uPivot);
  c = c * uWb;
  c = uHue * c;
  float y = dot(c, vec3(0.2126, 0.7152, 0.0722));
  // not clamped: values below black and above white reach the curves
  c = vec3(y) + (c - vec3(y)) * uSat;
  // film density (see GradeNode.density)
  if (uDensity > 0.0) {
    float m = max(c.r, max(c.g, c.b));
    float e = uDensity * smoothstep(${GradeNode.DENSITY_DARK_LO}, ${GradeNode.DENSITY_DARK_HI}, m);
    if (m > 1e-6 && e > 0.0) { vec3 cp = max(c, vec3(0.0)); c = cp * pow(cp / m, vec3(e)); }
  }
  if (uUseCurves > 0.5) {
    c = vec3(curveAt(0.0, c.r), curveAt(1.0, c.g), curveAt(2.0, c.b));
  }
  if (uUseHsl > 0.5) c = hslCurves(c);
  if (uUseLut > 0.5) {
    // A creative SDR LUT has no samples above white. Evaluate its look on a
    // common RGB scale, then restore that scale and any out-of-gamut undershoot.
    // Within [0,1] the lookup is unchanged. An identity cube remains neutral.
    if (uWideGrade > 0.5) {
${if (filmFallback) """
      vec3 mapped = clamp(lut3(filmBase(c)), 0.0, 1.0);
      c = mix(c, filmResult(c, mapped), uLutMix);
""" else """
      float peak = max(1.0, max(c.r, max(c.g, c.b)));
      vec3 base = max(c, vec3(0.0)) / peak;
      vec3 mapped = clamp(lut3(base), 0.0, 1.0);
      c += (mapped - base) * (peak * uLutMix);
"""}
    } else {
      c = mix(c, clamp(lut3(c), 0.0, 1.0), uLutMix);
    }
  }
  float k = keyOf(src.rgb);
  gl_FragColor = uKeyOut > 0.5 ? vec4(k, k, k, 1.0) : vec4(mix(${if (filmFallback) "filmDry(src.rgb, uMix * k)" else "src.rgb"}, c, uMix * k), src.a);
}
"""
}

/**
 * The grades' current values for playback, per (clip, node). The shader passes read from here every frame,
 * so a changed value needs no player rebuild – just a new frame. (Rebuilding the whole composition
 * on every slider release cost hundreds of MB each time and made everything lag.)
 */
object LiveGrades {
    private val map = java.util.concurrent.ConcurrentHashMap<Pair<Long, Int>, GradeNode.Params>()

    private val layers = java.util.concurrent.ConcurrentHashMap<Long, LayerFx>()

    fun get(key: Pair<Long, Int>): GradeNode.Params? = map[key]
    /** The clip's key and mask right now (the controls take effect immediately). */
    fun layer(clip: Long): LayerFx? = layers[clip]

    /** One node's values right now, before they are committed (the film panel while a slider is dragged). */
    fun put(clip: Long, n: GradeNode) { if (!n.isNeutral) map[clip to n.id] = n.params() }

    fun publish(grades: Map<Long, ClipGrade>) {
        for ((clip, g) in grades) {
            for (n in g.chain) if (!n.isNeutral) map[clip to n.id] = n.params()
            g.layer?.let { layers[clip] = it }
        }
    }

    /** Which nodes have a shader pass – if this changes, the player must be rebuilt. */
    fun structure(grades: Map<Long, ClipGrade>): Map<Long, List<Int>> = grades.mapValues { (_, g) -> structureOf(g) }.filterValues { it.isNotEmpty() }

    /**
     * [structure] written out in full, for the player's rebuild key – not its hashCode: a map's hash is the sum of
     * key xor value per entry, and clip 32 with node 1 hashes to 0 (32L ^ listOf(1)'s 32), the same as no grade at all,
     * so grading that clip (or taking its grade off) never rebuilt the player and the picture didn't change.
     */
    fun structureKey(grades: Map<Long, ClipGrade>): String = structure(grades).toSortedMap().toString()

    /**
     * A clip's structure: the nodes with a shader pass and the stabilization (fixed in the pass). Tracking doesn't change
     * it – playback always gives the passes the frame's source time, so a newly tracked window follows without a rebuild.
     */
    fun structureOf(g: ClipGrade): List<Int> =
        // (the film's mode too: the fallback when the GPU can't run the film is fixed when built – colors or nothing)
        g.chain.filter { !it.isNeutral }.flatMap { n -> n.film?.let { f -> listOf(n.id, FILM_KEY, if (f.effectsOnly) 1 else 0) } ?: listOf(n.id) } +
            (g.stab?.let { listOf(STAB_KEY, it.hashCode()) } ?: emptyList()) +
            (g.mblur?.let { listOf(BLUR_KEY, it.hashCode()) } ?: emptyList()) +
            // key/mask (values live) and the blend mode (a compositor setting); the key has a pass of its own: green screen
            // put on a clip with a mask already was never drawn
            (g.layer?.let { l -> listOf(LAYER_KEY, if (l.hasAlpha) 1 else 0, if (l.key != null) 1 else 0, l.blend.ordinal, if (l.mask?.animated == true || l.crop?.animated == true) 1 else 0) } ?: emptyList())

    private const val STAB_KEY = -2
    private const val BLUR_KEY = -5
    private const val LAYER_KEY = -4
    /** A node with film has one more pass (the film reads its settings from [get] – only on/off changes the structure). */
    private const val FILM_KEY = -3
}

/**
 * A node's key (window × qualifier, 0..1) handed from its color pass ([GradeNodeEffect]) to its film pass ([FilmEffect]):
 * the film is a separate effect after the node, and the qualifier needs the node's input, which the film pass doesn't
 * have. The color pass draws the key into a texture here every frame; the film pass right after it (same chain, same
 * GL thread) blends by mix × key. Per GL context – two players never share textures. No key this frame: null.
 */
class NodeKeyLink(/** The node has a window or a qualifier as the chain is made. */ val keyed: Boolean = false) {
    private class Target(val tex: Int, val fbo: Int, val w: Int, val h: Int) { var valid = false }
    private val byContext = java.util.concurrent.ConcurrentHashMap<Long, Target>()
    private fun ctx(): Long = android.opengl.EGL14.eglGetCurrentContext().nativeHandle

    /** The framebuffer to draw this frame's key into ([w]×[h], made or remade as needed). */
    fun target(w: Int, h: Int): Int {
        val c = ctx()
        var t = byContext[c]
        if (t == null || t.w != w || t.h != h) {
            t?.let { free(it) }
            val tex = GlUtil.createTexture(w, h, false)
            t = Target(tex, GlUtil.createFboForTexture(tex), w, h)
            byContext[c] = t
        }
        t.valid = true
        return t.fbo
    }

    /** No window or qualifier this frame: the film applies everywhere. */
    fun clear() { byContext[ctx()]?.valid = false }

    /** This frame's key texture on the current context, or null (no key: everywhere). */
    fun key(): Int? = byContext[ctx()]?.takeIf { it.valid }?.tex

    fun release() { byContext.remove(ctx())?.let { free(it) } }

    private fun free(t: Target) {
        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(t.fbo), 0); GLES20.glDeleteTextures(1, intArrayOf(t.tex), 0) }
    }
}

/** A node as a Media3 effect (one shader pass). [live] = (clip, node) whose values are read from [LiveGrades]. */
@OptIn(UnstableApi::class)
class GradeNodeEffect(
    val p: GradeNode.Params,
    val live: Pair<Long, Int>? = null,
    /** Frame time → source time (seconds in the clip's file), for tracked windows. */
    val clock: ((Long) -> Double?)? = null,
    /** In the main player's chain (counts the clip's frames for [Occlusion]). */
    val main: Boolean = false,
    /** The node has film: its key is drawn here for the film pass (see [NodeKeyLink]). */
    val link: NodeKeyLink? = null,
    val wideGrade: Boolean = false,
    private val filmFallback: Int = 0,
) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(p, live, clock, useHdr, main, link, wideGrade, filmFallback)

    private class Program(private val initial: GradeNode.Params, private val live: Pair<Long, Int>?, private val clock: ((Long) -> Double?)?, useHdr: Boolean, private val main: Boolean = false,
                          private val link: NodeKeyLink? = null, wideGrade: Boolean, filmFallback: Int) : BaseGlShaderProgram(useHdr, 1) {
        private val program: GlProgram
        private val curveTex: Int
        private val lutTex: Int
        private val hslTex: Int
        private var p = initial
        /** Without a LUT: a small identity LUT so the sampler always has a valid texture. */
        private var lut: CubeLut = p.lut ?: CubeLut.identity(2)
        // what is in the textures (reloaded only when the curves/LUT have changed)
        private var curvesUp: Array<FloatArray>? = p.curves
        private var lutUp: CubeLut? = p.lut
        private var hslUp: Array<FloatArray>? = p.hsl
        /** The uniforms that follow from [p] and [lut] alone – made again only when either has changed (see [NodeUniforms]). */
        private var u = NodeUniforms.of(p, lut)
        /** The window's uniforms: reused arrays, rewritten every frame (a tracked window moves). */
        private val winU = WindowUniforms()

        init {
            var pg: GlProgram? = null
            val ids = IntArray(1)
            val ids2 = IntArray(1)
            val ids3 = IntArray(1)
            try {
                val source = if (filmFallback > 1) GradeShaders.filmFallback() else GradeShaders.FRAGMENT
                pg = GlProgram(GradeShaders.VERTEX, source)
                if (filmFallback > 1) pg.setIntUniform("uWideFilm", filmFallback)
                pg.setFloatUniform("uWideGrade", if (wideGrade) 1f else 0f)
                program = pg
                program.setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                GLES20.glGenTextures(1, ids, 0)
                curveTex = ids[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, curveTex)
                // exact texels: the shader interpolates the 24-bit values itself
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, GradeNode.CURVE_N, 3, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, curveBytes(p.curves))
                GLES20.glGenTextures(1, ids2, 0)
                lutTex = ids2[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.texWidth, lut.texHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lut.textureBytes())
                // the HSL curves: exact texels (the shader interpolates the 16-bit values itself)
                GLES20.glGenTextures(1, ids3, 0)
                hslTex = ids3[0]
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hslTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, HslCurve.TABLE, 6, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, HslCurves.textureBytes(p.hsl))
                GlUtil.checkGlError()
            } catch (e: Exception) {
                // release whatever was created (otherwise GPU memory leaks every time an effect fails to start)
                runCatching { pg?.delete() }
                runCatching { GLES20.glDeleteTextures(1, ids, 0); GLES20.glDeleteTextures(1, ids2, 0); GLES20.glDeleteTextures(1, ids3, 0) }
                throw VideoFrameProcessingException(e)
            }
        }

        private var aspect = 16f / 9f
        private var texW = 1920; private var texH = 1080
        /** One texel as a uniform – changes only with the input size, so it is set here and not every frame. */
        private val texel = floatArrayOf(1f / texW, 1f / texH)

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (inputWidth > 0 && inputHeight > 0) { aspect = inputWidth.toFloat() / inputHeight; texW = inputWidth; texH = inputHeight }
            texel[0] = 1f / texW; texel[1] = 1f / texH
            PassTimes.noteSize(inputWidth, inputHeight)
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) = PassTimes.measure("node") { drawTimed(inputTexId, presentationTimeUs) }

        private fun drawTimed(inputTexId: Int, presentationTimeUs: Long) {
            if (main) live?.let { Occlusion.sawMain(it.first) }
            try {
                live?.let { LiveGrades.get(it) }?.let { cur -> if (cur !== p) adopt(cur) }
                // after adopt: new values or a new LUT give new uniforms, the same ones keep theirs
                u = u.forFrame(p, lut)
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setSamplerTexIdUniform("uCurves", curveTex, 1)
                program.setFloatsUniform("uLift", p.lift)
                program.setFloatsUniform("uGammaExp", p.gammaExp)
                program.setFloatsUniform("uGain", p.gain)
                program.setFloatsUniform("uOffset", p.offset)
                program.setFloatsUniform("uYSide", u.ySide)
                program.setFloatUniform("uUseY", if (p.ySide != null) 1f else 0f)
                program.setFloatUniform("uContrast", p.contrast)
                program.setFloatUniform("uPivot", p.pivot)
                program.setFloatsUniform("uWb", p.wb)
                program.setFloatUniform("uSat", p.sat)
                program.setFloatUniform("uDensity", p.density)
                program.setFloatsUniform("uHue", u.hue)
                program.setFloatUniform("uMix", p.mix)
                program.setFloatUniform("uUseCurves", if (p.curves != null) 1f else 0f)
                program.setSamplerTexIdUniform("uHsl", hslTex, 3)
                program.setFloatUniform("uUseHsl", if (p.hsl != null) 1f else 0f)
                program.setSamplerTexIdUniform("uLut", lutTex, 2)
                program.setFloatUniform("uUseLut", if (p.lut != null) 1f else 0f)
                program.setFloatUniform("uLutSize", lut.size.toFloat())
                program.setFloatUniform("uLutTiles", lut.tilesPerRow.toFloat())
                program.setFloatsUniform("uLutTex", u.lutTex)
                program.setFloatsUniform("uLutMin", lut.domainMin)
                program.setFloatsUniform("uLutMax", lut.domainMax)
                program.setFloatUniform("uLutMix", p.lutMix)
                val q = p.qual
                program.setFloatUniform("uUseQual", if (q != null) 1f else 0f)
                program.setFloatsUniform("uQualHue", u.qualHue)
                program.setFloatsUniform("uQualSat", u.qualSat)
                program.setFloatsUniform("uQualLum", u.qualLum)
                program.setFloatUniform("uQualInv", if (q?.invert == true) 1f else 0f)
                // tracked window: the position at this frame's source time
                val w = p.win?.let { win -> if (win.track != null) win.at(clock?.invoke(presentationTimeUs)) else win }
                program.setFloatUniform("uUseWin", if (w != null) 1f else 0f)
                winU.fill(w)
                program.setFloatsUniform("uWin", winU.win)
                program.setFloatsUniform("uWinOpt", winU.opt)
                program.setFloatsUniform("uWinRot", winU.rot)
                program.setFloatUniform("uAspect", aspect)
                program.setFloatUniform("uBlur", p.blur)
                program.setFloatUniform("uDenoise", p.denoise)
                program.setFloatsUniform("uTexel", texel)
                program.setFloatUniform("uPixel", p.pixel)
                program.setFloatUniform("uKeyOut", 0f)
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
                // the node has film and a window or qualifier: the key once more, into the film pass's texture
                if (link != null) {
                    if (p.qual != null || w != null) {
                        val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                        val vp = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, vp, 0)
                        val fbo = link.target(texW, texH)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
                        GLES20.glViewport(0, 0, texW, texH)
                        program.setFloatUniform("uKeyOut", 1f)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
                        GlUtil.checkGlError()
                    } else link.clear()
                }
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        /** New values from [LiveGrades]: the textures are reloaded only if the curves or LUT have changed. */
        private fun adopt(cur: GradeNode.Params) {
            p = cur
            if (cur.curves !== curvesUp && !(cur.curves contentDeepEquals curvesUp)) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, curveTex)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, GradeNode.CURVE_N, 3, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, curveBytes(cur.curves))
            }
            curvesUp = cur.curves
            if (cur.hsl !== hslUp && !(cur.hsl contentDeepEquals hslUp)) {
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, hslTex)
                GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, HslCurve.TABLE, 6, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, HslCurves.textureBytes(cur.hsl))
            }
            hslUp = cur.hsl
            if (cur.lut !== lutUp) {
                lut = cur.lut ?: CubeLut.identity(2)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, lut.texWidth, lut.texHeight, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, lut.textureBytes())
                lutUp = cur.lut
            }
        }

        override fun release() {
            super.release()
            try {
                program.delete()
                GLES20.glDeleteTextures(3, intArrayOf(curveTex, lutTex, hslTex), 0)
                link?.release()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e)
            }
        }
    }

    companion object {
        fun transpose3(m: FloatArray) = floatArrayOf(m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8])

        /**
         * The channels' composite curves (log wheels and curves) as a [GradeNode.CURVE_N]×3 RGBA texture: a row per
         * channel, each value's difference from the straight line as 24 bits in red (high), green and blue (low) – 8
         * bits turned into steps once a later node (film, OpenDRT) spreads the tones.
         */
        fun curveBytes(c: Array<FloatArray>?): ByteBuffer {
            val b = ByteBuffer.allocateDirect(GradeNode.CURVE_N * 3 * 4).order(ByteOrder.nativeOrder())
            for (ch in 0..2) for (i in 0 until GradeNode.CURVE_N) {
                val v = GradeNode.curve24(c, ch, i)
                b.put((v shr 16).toByte()); b.put((v shr 8 and 255).toByte()); b.put((v and 255).toByte()); b.put(255.toByte())
            }
            b.flip()
            return b
        }
    }
}

/**
 * A node pass's uniform values that follow from its [GradeNode.Params] and the LUT in its texture alone: made once
 * and kept from frame to frame instead of built again (as new arrays) every frame. Every edit hands the pass new
 * Params ([LiveGrades]) and a changed LUT is a new [CubeLut], so [forFrame] compares by identity – the same objects
 * keep these values, anything else gets new ones. The arrays are only read: Media3's GlProgram copies a uniform's
 * value when it is set, and the pass uses them on its own GL thread only.
 */
internal class NodeUniforms private constructor(private val p: GradeNode.Params, private val lut: CubeLut) {
    /** The hue rotation – GLSL matrices are column-major. */
    val hue: FloatArray = GradeNodeEffect.transpose3(p.hueMat)
    val lutTex = floatArrayOf(lut.texWidth.toFloat(), lut.texHeight.toFloat())
    val qualHue: FloatArray
    val qualSat: FloatArray
    val qualLum: FloatArray
    val ySide: FloatArray = p.ySide ?: floatArrayOf(0f, 1f, 1f)

    init {
        val q = p.qual
        qualHue = floatArrayOf((q?.hue ?: 0f) / 360f, (q?.hueWidth ?: 360f) / 720f, q?.soft ?: 0.1f)
        qualSat = floatArrayOf(q?.satLo ?: 0f, q?.satHi ?: 1f, q?.soft ?: 0.1f)
        qualLum = floatArrayOf(q?.lumLo ?: 0f, q?.lumHi ?: 1f, q?.soft ?: 0.1f)
    }

    /** The values for this frame's [p] and [lut]: these while both are the same objects, otherwise new ones. */
    fun forFrame(p: GradeNode.Params, lut: CubeLut): NodeUniforms = if (p === this.p && lut === this.lut) this else NodeUniforms(p, lut)

    companion object {
        fun of(p: GradeNode.Params, lut: CubeLut) = NodeUniforms(p, lut)
    }
}

/**
 * A node pass's window uniforms ([Window], or null = no window: the shader's defaults): the same three arrays every
 * frame, every element written each time so nothing of an earlier frame's (tracked) window is left.
 */
internal class WindowUniforms {
    val win = FloatArray(4)
    val opt = FloatArray(3)
    val rot = FloatArray(2)

    fun fill(w: Window?): WindowUniforms {
        win[0] = w?.cx ?: 0.5f; win[1] = w?.cy ?: 0.5f; win[2] = w?.rx ?: 0.3f; win[3] = w?.ry ?: 0.3f
        opt[0] = (w?.shape ?: 1).toFloat(); opt[1] = w?.soft ?: 0.3f; opt[2] = if (w?.invert == true) 1f else 0f
        val ang = Math.toRadians((w?.angle ?: 0f).toDouble())
        rot[0] = cos(ang).toFloat(); rot[1] = sin(ang).toFloat()
        return this
    }
}
