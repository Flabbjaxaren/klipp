package se.gendut.klipp

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin

/**
 * The soft stop at the frame's edge while a picture is dragged on the monitor: a picture that covers the frame along
 * one of its own axes (scaled up, or Fill on a cinema format) stops where its edge meets the frame's, so no black shows
 * on that side – with a tick. Dragged on past a little slack it lets go and follows the finger again (it can be moved
 * out on purpose). The axes are the picture's own, so a turned picture stops where its turned edge would show the
 * frame's corner. An axis where the picture doesn't cover the frame moves freely.
 */
object EdgeStop {
    /** Where the picture's center may go (as an offset from the frame's center along the picture's own axes), or null where it doesn't cover the frame. */
    data class Limits(val u: Float?, val v: Float?)

    /**
     * [pw]×[ph] the picture's own size (as shown), fitted inside the [w]×[h] frame at 100 % and scaled by [scale] %,
     * turned [rotation] degrees (clockwise).
     */
    fun limits(pw: Int, ph: Int, scale: Float, rotation: Float, w: Float, h: Float): Limits {
        val fit = min(w / pw, h / ph) * scale / 100f
        val a = Math.toRadians(rotation.toDouble())
        val c = abs(cos(a)).toFloat(); val s = abs(sin(a)).toFloat()
        // how far the frame reaches along the picture's axes from its center
        val eu = w / 2 * c + h / 2 * s
        val ev = w / 2 * s + h / 2 * c
        fun lim(half: Float, e: Float) = (half - e).let { if (it >= -0.5f) it.coerceAtLeast(0f) else null }
        return Limits(lim(pw * fit / 2, eu), lim(ph * fit / 2, ev))
    }

    data class Held(val x: Float, val y: Float, val held: Boolean)

    /**
     * The position shown for the finger's [rawX], [rawY] (sequence pixels): held at the edge while it is less than [slack]
     * beyond it, then following the finger, that much behind (no jump).
     */
    fun hold(rawX: Float, rawY: Float, rotation: Float, w: Float, h: Float, l: Limits, slack: Float): Held {
        if (l.u == null && l.v == null) return Held(rawX, rawY, false)
        val a = Math.toRadians(rotation.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val dx = rawX - w / 2; val dy = rawY - h / 2
        var du = dx * c + dy * s
        var dv = -dx * s + dy * c
        var held = false
        fun stop(d: Float, lim: Float?): Float {
            if (lim == null) return d
            val over = abs(d) - lim
            return when {
                over <= 0f -> d
                over <= slack -> { held = true; sign(d) * lim }
                else -> sign(d) * (lim + over - slack)
            }
        }
        du = stop(du, l.u); dv = stop(dv, l.v)
        return Held(w / 2 + du * c - dv * s, h / 2 + du * s + dv * c, held)
    }

    /**
     * Where the finger "is" when a drag begins with the picture at [x], [y]: the raw position [hold] shows as that one.
     * A picture already out past an edge (placed there before) starts beyond the slack, so it follows the finger from
     * the first pixel – with the picture's own position as the start it jumped back the slack's length when touched.
     */
    fun start(x: Float, y: Float, rotation: Float, w: Float, h: Float, l: Limits, slack: Float): Pair<Float, Float> {
        if (l.u == null && l.v == null) return x to y
        val a = Math.toRadians(rotation.toDouble())
        val c = cos(a).toFloat(); val s = sin(a).toFloat()
        val dx = x - w / 2; val dy = y - h / 2
        fun raw(d: Float, lim: Float?): Float = if (lim == null || abs(d) <= lim + 0.5f) d else sign(d) * (abs(d) + slack)
        val du = raw(dx * c + dy * s, l.u)
        val dv = raw(-dx * s + dy * c, l.v)
        return (w / 2 + du * c - dv * s) to (h / 2 + du * s + dv * c)
    }
}
