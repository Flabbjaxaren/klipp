package se.gendut.klipp.engine

import android.content.Context
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import se.gendut.klipp.R
import se.gendut.klipp.Str

/**
 * Transitions between two clips (the engine's effect names, so they are saved and undone in the engine). The cross
 * dissolve and the dip to black are done with opacity as before; the others with [SegFx] – the same geometry in the
 * export (the GL effect [TransitionFxEffect]) and in the preview's upper layer (the app draws the same frames).
 */
enum class TransitionType(val effect: String, @StringRes val labelRes: Int, val directional: Boolean) {
    CROSS("cross_dissolve", R.string.transitions_cross_dissolve, false),
    WHIP("whip", R.string.transitions_whip, true),
    ROTATE("radial_blur", R.string.transitions_rotate, true),
    WHIP_VERTICAL("roll", R.string.transitions_whip_vertical, true),
    LIGHT_LEAK("light_leak", R.string.transitions_light_leak, false),
    DIP_BLACK("dip_to_black", R.string.transitions_dip_to_black, false),
    DIP_WHITE("dip_to_white", R.string.transitions_dip_to_white, false),
    PUSH("push", R.string.transitions_push, true),
    ZOOM("cross_zoom", R.string.transitions_zoom, false);

    /** User-visible name, resolved at use (follows the current locale). */
    val label: String get() = Str.t(labelRes)

    /**
     * One picture at a time: the outgoing clip's part ends at the edit point and the incoming one's begins there (no overlap
     * layer is seen) – the main player draws both, and the edit point layer may cover the switch (see Handoff).
     */
    val sequential: Boolean get() = this == DIP_BLACK || this == DIP_WHITE || this == ZOOM || this == ROTATE || this == WHIP || this == WHIP_VERTICAL || this == LIGHT_LEAK

    /** Has motion blur (the amount can be set per transition). */
    val blurs: Boolean get() = this == WHIP || this == ZOOM || this == ROTATE || this == WHIP_VERTICAL

    /** A move or a light leak. On one edge of a clip ([EDGE_MOVES]) it is that side's half of it, over the whole length. */
    val moves: Boolean get() = this != CROSS && this != DIP_BLACK && this != DIP_WHITE

    companion object {
        /** Engine effect → type (unknown ones show as a cross dissolve). */
        fun of(effect: String): TransitionType = entries.firstOrNull { it.effect == effect } ?: RETIRED[effect] ?: CROSS
        /** Types that were removed: what a saved transition of that kind shows as now. */
        private val RETIRED = mapOf("zoom_blur" to ZOOM, "spin_3d" to WHIP, "slide" to PUSH, "wipe" to PUSH, "iris_round" to CROSS)
        /** The types a fade in/out (against nothing) can have. */
        /**
         * And DIP_BLACK, which as a fade (against nothing) is the cinema fade: to black as night falls – the color goes
         * first, cooling, the darks before the highlights (see [SegFx.geom]). The engine knows only its own effects, so
         * the cinema fade is stored as "dip_to_black".
         */
        val FADES = listOf(CROSS, DIP_WHITE, DIP_BLACK)
        /** What a video clip's own start or end (against nothing) can have besides the [FADES]. Not a title's or a sound's. */
        val EDGE_MOVES = listOf(WHIP, WHIP_VERTICAL, ROTATE, ZOOM, PUSH, LIGHT_LEAK)
    }
}

/** What is visible of a frame: [kind] and the edge position [v] (0..1 of the frame width, or the radius). */
data class Mask(val kind: Int, val v: Float) {
    companion object {
        const val LEFT_OF = 1   // visible where x < v
        const val RIGHT_OF = 2  // visible where x > v
        const val CIRCLE_IN = 3 // visible inside a circle of radius v (of the frame's half diagonal)
        const val CIRCLE_OUT = 4
    }
}

/** The frame's placement during the transition: offset (fraction of width/height, + right/down), scale, mask and tint toward a color. */
data class Geom(
    val dx: Float = 0f, val dy: Float = 0f, val scale: Float = 1f, val mask: Mask? = null, val tint: Float = 0f, val tintWhite: Boolean = false,
    /** Motion blur: the length of the smear along x (fraction of the width), and toward the center (fraction of the distance to it). */
    val blurX: Float = 0f, val blurZoom: Float = 0f,
    /** The picture continues mirrored beyond its edges (nothing shows through). [soft]: and its edge facing the other clip fades over this width (fraction of the width). */
    val mirror: Boolean = false, val soft: Float = 0f,
    /** Turned around the center (radians), the smear along y (fraction of the height) and around the center (radians), and how far a light leak has burnt in (0..1). */
    val turn: Float = 0f, val blurY: Float = 0f, val blurTurn: Float = 0f, val leak: Float = 0f,
    /** How far the light leak's clouds have drifted (the transition's progress, 0..1). */
    val drift: Float = 0f,
    /** The cinema fade's look (0..1): color drained and cooled, the darks going before the highlights. */
    val film: Float = 0f,
    /**
     * The smear soft (Gaussian) instead of even (a camera's shutter): the same spread,
     * reaching √3 times as far and fading out – no hard edges or copies of the picture at the smear's ends.
     */
    val softBlur: Boolean = false,
) {
    val identity get() = dx == 0f && dy == 0f && scale == 1f && mask == null && tint == 0f && film == 0f && blurX == 0f && blurZoom == 0f && turn == 0f && blurY == 0f && blurTurn == 0f && leak == 0f
    /** Needs the expensive shader. */
    val heavy get() = mirror || blurX > 0f || blurZoom > 0f || blurY > 0f || blurTurn > 0f || leak > 0f
}

/**
 * A piece of a clip during a transition: [incoming] = the incoming clip (otherwise the outgoing one), [over] = the piece
 * lies in the overlap layer above the track (otherwise in the track). [t0]–[t1] = the transition, [cut] = the edit point.
 */
data class SegFx(
    val type: TransitionType, val incoming: Boolean, val over: Boolean, val t0: Double, val t1: Double, val cut: Double, val reverse: Boolean,
    /** The motion blur, times the default ([TransitionLooks]). */
    val blur: Float = 1f,
    /** A fade in or out (against nothing), not between two clips: DIP_BLACK is then the cinema fade. */
    val fade: Boolean = false,
) {
    /**
     * A move on one edge of a clip, with nothing on its other side: the clip arrives from the edit point at [t0], or leaves
     * toward the one at [t1]. Drawn before the clip's own motion everywhere (CompositionBuilder, UpperLayers): the picture
     * moves within the clip's own frame, wherever that is placed.
     */
    val edgeMove: Boolean get() = fade && type.moves

    fun progress(t: Double): Float = if (t1 <= t0) 1f else ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0).toFloat()

    /** How the piece is drawn at timeline time [t]. */
    fun at(t: Double): Geom = move(t).let { g -> (blur * BASE_BLUR).let { m -> g.copy(blurX = g.blurX * m, blurY = g.blurY * m, blurZoom = g.blurZoom * m, blurTurn = g.blurTurn * m) } }

    private fun move(t: Double): Geom {
        val p = progress(t)
        val sign = if (reverse) -1f else 1f
        // through the edit point (dips through a color, zoom): 0 at the edges, 1 at the edit point
        // (a move on one edge: all of it on that side – the edit point is exactly at its start or its end)
        val pc = if (edgeMove) (if (incoming) 0f else 1f) else if (t1 > t0) ((cut - t0) / (t1 - t0)).toFloat().coerceIn(0.001f, 0.999f) else 0.5f
        val k = if (edgeMove) (if (incoming) 1f - p else p) else (if (t < cut) (p / pc) else ((1f - p) / (1f - pc))).coerceIn(0f, 1f)
        // the cinema fade (a fade in or out, never between clips): eased, the color leaving first
        if (fade && type == TransitionType.DIP_BLACK) {
            val q = if (incoming) 1f - p else p
            return Geom(tint = q * q * (3f - 2f * q), film = (q * 1.6f).coerceAtMost(1f))
        }
        return when (type) {
            TransitionType.CROSS -> Geom()
            // into the color slowly, ever faster, black at the edit point; out of it at once and then a long soft tail (the
            // overlap layer is not visible)
            TransitionType.DIP_BLACK, TransitionType.DIP_WHITE -> Geom(
                tint = if (incoming) 1f - bezier(after(p, pc), 0.08f, 0.19f, 0.41f, 0.98f).first else bezier(before(p, pc), 0.62f, 0.04f, 0.92f, 0.63f).first,
                tintWhite = type == TransitionType.DIP_WHITE,
            )
            // push: the incoming clip comes from the right (reversed: left) and pushes out the outgoing one
            // (on one edge the whole way, from or to outside the frame: what is below – or black – shows where the picture isn't)
            TransitionType.PUSH -> (if (edgeMove) arrive(p, pc) else thrown(p, pc)).let { (e, _) -> if (incoming) Geom(dx = sign * (1f - e)) else Geom(dx = -sign * e) }
            // zoom: one single move inward, through the edit point. The outgoing clip grows from its normal size, the incoming
            // one carries on from smaller than the frame (its picture mirrored around it) up to its normal size, both smeared as
            // a camera with a 360° shutter would see the move
            TransitionType.ZOOM -> arrive(p, pc).let { (u, v) ->
                val logSpeed = if (incoming) ZOOM_IN * SETTLE_SPEED * v / (t1 - cut).toFloat() else ZOOM_OUT * GATHER_SPEED * v / (cut - t0).toFloat()
                zoomed(u, (logSpeed * SHUTTER_S).coerceAtMost(MAX_ZOOM_BLUR), 1f)
            }
            // whip (see WhipCurve): one picture at a time, a cut in the middle of the move. The outgoing
            // clip slides off from rest, ever faster, a fifth of the width by the edit point; the incoming one arrives four
            // tenths of the width off and lands almost at once, then settles. Both continue mirrored beyond their edges and
            // are smeared along the move, most just after the edit point
            TransitionType.WHIP -> {
                // (on one edge its part fills the whole length: the curve gets the times of the whip that part belongs to. The
                // outgoing one in the curve's own times, so that a very short one too starts without smear)
                val (shift, blur) = when {
                    !edgeMove -> if (incoming) WhipCurve.incomingAt(t, t0, t1, cut) else WhipCurve.outgoingAt(t, t0, t1, cut)
                    incoming -> WhipCurve.incomingAt(t, t1 - (t1 - t0) * WhipCurve.TOTAL_S / WhipCurve.IN_S, t1, t0)
                    else -> WhipCurve.outgoingAt(WhipCurve.OUT_S * p, 0.0, WhipCurve.TOTAL_S, WhipCurve.OUT_S)
                }
                Geom(dx = sign * shift, blurX = blur, mirror = true, softBlur = true)
            }
            // rotate: no zoom, only the turn – the outgoing clip spins ever faster a third of the way round, the incoming one
            // takes over a quarter turn behind and settles level (the picture mirrored around the frame), smeared as by a 300°
            // shutter. Reversed: counterclockwise. (On one edge it brakes to a standstill; between two clips a trace of speed is left)
            TransitionType.ROTATE -> {
                val (turn, speed) = if (incoming) bezier(after(p, pc), 0.2f, 0.5f, 0.31f, if (edgeMove) 1f else 0.98f).let { (u, d) -> ROTATE_IN * (u - 1f) to ROTATE_IN * d / (t1 - cut).toFloat() }
                    else gather(before(p, pc)).let { (u, v) -> ROTATE_OUT * u to ROTATE_OUT * GATHER_SPEED * v / (cut - t0).toFloat() }
                Geom(turn = sign * turn, blurTurn = (speed * SHUTTER_S * 320f / 360f).coerceAtMost(MAX_TURN_BLUR), mirror = true)
            }
            // straight down through the edit point: the picture continues mirrored, so nothing else has to be seen at once
            TransitionType.WHIP_VERTICAL -> arrive(p, pc).let { (u, v) -> Geom(dy = sign * (if (incoming) 1f - u else -u), blurY = PAN_BLUR * v, mirror = true) }
            // burns in toward the edit point, where the picture changes behind the light, and fades away
            TransitionType.LIGHT_LEAK -> Geom(leak = k * k * (3f - 2f * k), drift = p)
        }
    }

    /**
     * The move's progress [0] (the outgoing clip reaches 1 at the edit point, the incoming one starts from 0 and comes to rest
     * at 1) and its speed [1] (1 at the edit point, 0 at rest): it gathers speed from rest into the edit point, leaves it at
     * full speed and brakes at once, settling softly for a long while. The soft feel is in that tail.
     */
    private fun arrive(p: Float, pc: Float): Pair<Float, Float> = if (incoming) settle(after(p, pc)) else gather(before(p, pc))

    /** How far into the part before the edit point, and after it (0..1). */
    private fun before(p: Float, pc: Float) = (p / pc).coerceIn(0f, 1f)
    private fun after(p: Float, pc: Float) = ((p - pc) / (1f - pc)).coerceIn(0f, 1f)

    /** The push and the whip: one move from 0 to 1 that is [THROWN] far at the edit point, with [arrive]'s speeds on either side. */
    private fun thrown(p: Float, pc: Float): Pair<Float, Float> =
        if (p < pc) gather(p / pc).let { (u, v) -> THROWN * u to v }
        else settle(((p - pc) / (1f - pc)).coerceIn(0f, 1f)).let { (u, v) -> THROWN + (1f - THROWN) * u to v }

    /** The zoom: one move inward through the edit point (the incoming clip carries on from smaller than the frame, mirrored around it). */
    private fun zoomed(u: Float, speed: Float, blur: Float) =
        Geom(scale = kotlin.math.exp(if (incoming) ZOOM_IN * (u - 1f) else ZOOM_OUT * u), blurZoom = blur * speed, mirror = true)

    /** Whether the piece is visible at all (for the dips through a color and the zoom the overlap layer is hidden: they cut at the edit point). */
    val visible get() = !(over && type.sequential)

    companion object {
        /** The zoom as logarithms: the outgoing clip grows to ×2.53 at the edit point, the incoming one starts there from ×0.64. */
        const val ZOOM_OUT = 0.93f
        const val ZOOM_IN = 0.45f
        /** Exposure time of the zoom's motion blur: a 360° shutter at 25 fps. */
        const val SHUTTER_S = 1f / 25f
        /** The version of the moves above, in the render cache's keys: raise it when a transition's look changes. */
        const val LOOK = 11
        /** How far the push and the whip have come at the edit point: about where the speeds on either side meet. */
        const val THROWN = 0.68f
        /** The most smear (the zoom's in log scale, the turn's in radians) – short transitions move very fast. */
        const val MAX_ZOOM_BLUR = 1.3f
        const val MAX_TURN_BLUR = 1.2f
        /** Rotate: the outgoing clip's turn at the edit point (114°) and how far behind the incoming one starts (94°). */
        const val ROTATE_OUT = 1.99f
        const val ROTATE_IN = 1.64f
        private const val GATHER = 1.15f
        private val GATHER_E = kotlin.math.exp(GATHER)
        /** [gather]'s speed at the edit point and [settle]'s right after it, in move per part (for the zoom's true speed). */
        val GATHER_SPEED = GATHER * (GATHER_E - 1f) / (GATHER_E - 1f - GATHER)
        val SETTLE_SPEED = SETTLE_Y1 / SETTLE_X1
        private const val SETTLE_X1 = 0.11f
        private const val SETTLE_Y1 = 0.72f

        /** Up to the edit point, x = 0..1 of the part: from rest, ever faster (speed 1 at the end). */
        fun gather(x: Float): Pair<Float, Float> {
            val e = kotlin.math.exp(GATHER * x)
            return (e - 1f - GATHER * x) / (GATHER_E - 1f - GATHER) to (e - 1f) / (GATHER_E - 1f)
        }

        /**
         * After it: the ease cubic-bezier(0.11, 0.72, 0, 1) – leaving at full speed (1), half the way gone in a twentieth of the
         * part, then a long soft landing.
         */
        fun settle(x: Float): Pair<Float, Float> = bezier(x, SETTLE_X1, SETTLE_Y1, 0f, 1f).let { (u, d) -> u to (d / SETTLE_SPEED).coerceIn(0f, 1f) }

        /** The ease cubic-bezier([x1], [y1], [x2], [y2]) at [x] (0..1): the value and its slope. */
        fun bezier(x: Float, x1: Float, y1: Float, x2: Float, y2: Float): Pair<Float, Float> {
            if (x <= 0f) return 0f to (if (x1 > 0f) y1 / x1 else 0f)
            if (x >= 1f) return 1f to (if (x2 < 1f) (1f - y2) / (1f - x2) else 0f)
            // the curve's parameter s where its x is [x] (x rises monotonically with s)
            var lo = 0f; var hi = 1f
            repeat(24) { val s = (lo + hi) * 0.5f; if (bez(s, x1, x2) < x) lo = s else hi = s }
            val s = (lo + hi) * 0.5f
            val dx = bezD(s, x1, x2); val dy = bezD(s, y1, y2)
            return bez(s, y1, y2) to (if (dx > 1e-6f) dy / dx else 0f)
        }

        /** One coordinate of a cubic from 0 to 1 with inner points [a] and [b], and its derivative. */
        private fun bez(s: Float, a: Float, b: Float): Float { val r = 1f - s; return 3f * r * r * s * a + 3f * r * s * s * b + s * s * s }
        private fun bezD(s: Float, a: Float, b: Float): Float { val r = 1f - s; return 3f * r * r * a + 6f * r * s * (b - a) + 3f * s * s * (1f - b) }
        const val PAN_BLUR = 0.85f
        /** The motion blur at 100 %: half as much again as the moves' own (they looked too sharp at the default). */
        const val BASE_BLUR = 1.5f
    }
}

/**
 * The whip's move: the outgoing and the incoming clip's shift, mirrored edges and smear over a base length of 0.5 s with
 * the cut after 0.133 s. Each [Cubic] is a Bézier segment's control points in (seconds, value), positions as a shift of
 * the picture's centre in frame widths, the smear as a soft blur's spread in pixels of a 1920 wide frame (see
 * [SMEAR_PER_PX]).
 *
 * The base length is stretched with the transition's length ([TOTAL_S] = ×1) and laid
 * around the edit point – the outgoing move ends there, the incoming one starts there – and pressed into the part before
 * or after the edit point when that part is shorter (an aligned or short transition).
 */
object WhipCurve {
    /** One keyframe pair: a cubic Bézier from ([t0], [v0]) to ([t3], [v3]) with control points 1 and 2. */
    class Cubic(private val t0: Double, private val v0: Double, private val t1: Double, private val v1: Double,
                private val t2: Double, private val v2: Double, private val t3: Double, private val v3: Double) {
        /** The value at time [t] (held before the first keyframe and after the second; the times rise along the curve). */
        fun at(t: Double): Double {
            if (t <= t0) return v0
            if (t >= t3) return v3
            var lo = 0.0; var hi = 1.0
            repeat(40) { val m = (lo + hi) / 2; if (b(m, t0, t1, t2, t3) < t) lo = m else hi = m }
            return b((lo + hi) / 2, v0, v1, v2, v3)
        }
        private fun b(s: Double, a: Double, c1: Double, c2: Double, d: Double): Double { val r = 1 - s; return r * r * r * a + 3 * r * r * s * c1 + 3 * r * s * s * c2 + s * s * s * d }
    }

    /** The base length, its outgoing part (up to the cut) and its incoming one (the cut to the landing). */
    const val TOTAL_S = 0.5
    const val OUT_S = 0.138
    const val IN_S = 0.362
    private const val WIDTH_PX = 1920.0
    /**
     * The smear values are a soft (Gaussian-like) blur's spread, not its length: a box smear as wide as √12 × that has the
     * same spread (taking the spread as the length gave a third of the intended motion blur).
     */
    private val SMEAR_PER_PX = kotlin.math.sqrt(12.0) / WIDTH_PX

    // outgoing: from rest to −0.68 over 0.205 s, of which the part to the cut is used; incoming: from +0.48 (a frame before
    // the cut) to 0
    private val OUT = Cubic(0.0, 0.0, 0.168, -0.02, 0.187, -0.56, 0.205, -0.68)
    private val IN = Cubic(-0.016, 0.48, 0.077, 0.045, 0.058, 0.0, IN_S, 0.0)
    // smear (px): rising to 74 at 0.17 s on the outgoing clip (of which the part to the cut is used); 106 at the
    // cut on the incoming one, gone after a third of a second
    private val BLUR_OUT = Cubic(0.0, 0.0, 0.095, -1.2, 0.15, 66.0, 0.17, 74.0)
    private val BLUR_IN = Cubic(0.0, 106.0, 0.06, 21.0, 0.044, -0.7, 0.33, 0.0)

    /**
     * The outgoing clip at timeline time [t] of a transition [t0]–[t1] with its edit point at [cut]: its shift and smear. The
     * move is stretched with a longer transition but never pressed below its base length (the part before the edit point
     * permitting); the smear follows the edit point at the same scale – in a short whip it keeps its own duration, so more
     * than two frames are smeared (a 0.32 s whip at 25 fps: six instead of three).
     */
    fun outgoingAt(t: Double, t0: Double, t1: Double, cut: Double): Pair<Float, Float> {
        val sc = maxOf(scale(t0, t1), 1.0)
        val shift = OUT.at(outTime(t, t0, t1, cut)).toFloat()
        val sb = (OUT_S - (cut - t) / sc).coerceIn(0.0, OUT_S)
        return shift to (BLUR_OUT.at(sb).coerceAtLeast(0.0) * SMEAR_PER_PX).toFloat()
    }

    /**
     * The incoming clip at [t]: the move pressed into the part after the edit point when that is shorter, the smear at its
     * own pace (never pressed) and faded out by the transition's end.
     */
    fun incomingAt(t: Double, t0: Double, t1: Double, cut: Double): Pair<Float, Float> {
        val sc = maxOf(scale(t0, t1), 1.0)
        val shift = IN.at(inTime(t, t0, t1, cut)).toFloat()
        val part = (t1 - cut).coerceAtLeast(1e-6)
        val u = (t - cut).coerceIn(0.0, part)
        val fade = 1.0 - (u / part).let { it * it * it }
        return shift to (BLUR_IN.at(u / sc).coerceAtLeast(0.0) * fade * SMEAR_PER_PX).toFloat()
    }

    /** The base move's time for the outgoing clip at timeline time [t] of a transition [t0]–[t1] with its edit point at [cut]. */
    fun outTime(t: Double, t0: Double, t1: Double, cut: Double): Double {
        val len = minOf(cut - t0, OUT_S * maxOf(scale(t0, t1), 1.0)).coerceAtLeast(1e-6)
        return OUT_S * ((t - (cut - len)) / len).coerceIn(0.0, 1.0)
    }

    /** The base move's time after the cut for the incoming clip at [t]. */
    fun inTime(t: Double, t0: Double, t1: Double, cut: Double): Double {
        val len = minOf(t1 - cut, IN_S * scale(t0, t1)).coerceAtLeast(1e-6)
        return IN_S * ((t - cut) / len).coerceIn(0.0, 1.0)
    }

    private fun scale(t0: Double, t1: Double) = ((t1 - t0) / TOTAL_S).coerceAtLeast(1e-6)
}

/**
 * The transition's motion, mask and tint on a piece (after fitting to the sequence frame, in its coordinates) – see
 * [Seg.geomAt]: the whole piece or only within the transitions' window.
 * Outside the frame and outside the mask it becomes transparent – the compositor then shows the layer below.
 */
@OptIn(UnstableApi::class)
class TransitionFxEffect(private val seg: Seg, private val timeOf: (Long) -> Double?) : GlEffect {
    /** In a composition: a frame's timeline time from its timestamp via [time]. */
    constructor(seg: Seg, time: TimeBase) : this(seg, time::seconds)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(seg, timeOf, useHdr)

    private class Program(private val seg: Seg, private val timeOf: (Long) -> Double?, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
        private fun build(fragment: String) = GlProgram(TetraShaders.VERTEX, fragment).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        // the effect stays on the whole clip: outside the moments with motion blur it must cost next to nothing
        private val plain = build(FRAGMENT)
        // (built at the first frame that needs it, and before the frame's program is taken into use: building one makes it the current program)
        private var blurred: GlProgram? = null
        private var aspect = 16f / 9f

        private fun built(): GlProgram {
            val t = System.nanoTime()
            val program = build(FRAGMENT_BLUR)
            // a driver that takes long over it shows as a stall at the transition: leave a trace of it
            val ms = (System.nanoTime() - t) / 1_000_000
            if (ms >= 30) se.gendut.klipp.CrashReport.note("transition blur shader built in $ms ms")
            return program
        }

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (inputWidth > 0 && inputHeight > 0) aspect = inputWidth.toFloat() / inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                // unknown time: frame unchanged (like the other time-dependent effects – never an empty frame from a time error)
                // outside the transition's window: unchanged
                val g = timeOf(presentationTimeUs)?.let { seg.geomAt(it) } ?: Geom()
                val heavy = g.heavy
                val program = if (heavy) blurred ?: built().also { blurred = it } else plain
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                program.setFloatsUniform("uOffset", floatArrayOf(g.dx, g.dy))
                program.setFloatUniform("uScale", g.scale)
                program.setFloatUniform("uMaskKind", (g.mask?.kind ?: 0).toFloat())
                program.setFloatUniform("uMaskV", g.mask?.v ?: 0f)
                program.setFloatUniform("uAspect", aspect)
                program.setFloatUniform("uTint", g.tint)
                program.setFloatUniform("uTintWhite", if (g.tintWhite) 1f else 0f)
                program.setFloatUniform("uFilm", g.film)
                if (heavy) {
                    program.setFloatUniform("uBlurX", g.blurX)
                    program.setFloatUniform("uBlurZoom", g.blurZoom)
                    program.setFloatUniform("uMirror", if (g.mirror) 1f else 0f)
                    program.setFloatUniform("uSoft", g.soft)
                    program.setFloatUniform("uTurn", g.turn)
                    program.setFloatUniform("uBlurY", g.blurY)
                    program.setFloatUniform("uBlurTurn", g.blurTurn)
                    program.setFloatUniform("uLeak", g.leak)
                    program.setFloatUniform("uDrift", g.drift)
                    program.setFloatUniform("uBlurSoft", if (g.softBlur) 1f else 0f)
                }
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try { plain.delete(); blurred?.delete() } catch (e: Exception) { throw VideoFrameProcessingException(e) }
        }
    }

    internal companion object {
        // texture coordinates: y up (0 = bottom edge); the masks are computed with y down as in the app
        const val FRAGMENT = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uOffset;
uniform float uScale;
uniform float uMaskKind;
uniform float uMaskV;
uniform float uAspect;
uniform float uTint;
uniform float uTintWhite;
uniform float uFilm;
varying vec2 vTexSamplingCoord;
void main() {
  vec2 o = vTexSamplingCoord;
  // the frame point that lands here: offset (+x right, +y down) and scale around the center
  vec2 src = (o - vec2(0.5) - vec2(uOffset.x, -uOffset.y)) / uScale + vec2(0.5);
  vec4 c = texture2D(uTexSampler, src);
  float a = c.a;
  if (src.x < 0.0 || src.x > 1.0 || src.y < 0.0 || src.y > 1.0) a = 0.0;
  float x = o.x; float y = 1.0 - o.y;
  if (uMaskKind > 0.5 && uMaskKind < 1.5) { if (!(x < uMaskV)) a = 0.0; }
  else if (uMaskKind > 1.5 && uMaskKind < 2.5) { if (!(x > uMaskV)) a = 0.0; }
  else if (uMaskKind > 2.5 && uMaskKind < 4.5) {
    float r = uMaskV * length(vec2(0.5 * uAspect, 0.5));
    float d = length(vec2((x - 0.5) * uAspect, y - 0.5));
    bool inside = d < r;
    if (uMaskKind < 3.5) { if (!inside) a = 0.0; } else { if (inside) a = 0.0; }
  }
  vec3 rgb = mix(c.rgb, vec3(uTintWhite), uTint);
  if (uFilm > 0.0) {
    // the cinema fade: drained toward a cool grey, then each pixel dimmed by its own level (the darks first)
    float l = dot(c.rgb, vec3(0.2126, 0.7152, 0.0722));
    vec3 f = mix(c.rgb, vec3(l) * vec3(0.90, 0.97, 1.10), 0.85 * uFilm);
    rgb = f * pow(max(1.0 - uTint, 0.0), mix(2.2, 1.0, clamp(l, 0.0, 1.0)));
  }
  gl_FragColor = vec4(rgb * (a > 0.0 ? 1.0 : 0.0), a);
}
"""

        /** With motion blur and mirrored edges (whip, fast zoom). */
        const val FRAGMENT_BLUR = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uOffset;
uniform float uScale;
uniform float uMaskKind;
uniform float uMaskV;
uniform float uAspect;
uniform float uTint;
uniform float uTintWhite;
uniform float uFilm;
uniform float uBlurX;
uniform float uBlurZoom;
uniform float uMirror;
uniform float uSoft;
uniform float uTurn;
uniform float uBlurY;
uniform float uBlurTurn;
uniform float uLeak;
uniform float uDrift;
uniform float uBlurSoft;
varying vec2 vTexSamplingCoord;
vec2 turned(vec2 p, float a) {
  vec2 v = (p - vec2(0.5)) * vec2(uAspect, 1.0);
  float c = cos(a); float s = sin(a);
  return vec2(c * v.x - s * v.y, s * v.x + c * v.y) / vec2(uAspect, 1.0) + vec2(0.5);
}
vec2 tap(vec2 p) { return uMirror > 0.5 ? abs(mod(p + 1.0, 2.0) - 1.0) : clamp(p, 0.0, 1.0); }
float hash(vec2 p) { return fract(sin(dot(p, vec2(127.1, 311.7))) * 43758.5453); }
float noise(vec2 p) {
  vec2 i = floor(p); vec2 f = fract(p); f = f * f * (3.0 - 2.0 * f);
  return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), f.x), mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), f.x), f.y);
}
float clouds(vec2 p) {
  float v = 0.0; float a = 0.5;
  for (int i = 0; i < 4; i++) { v += a * noise(p); p = p * 2.03 + vec2(1.7, 9.2); a *= 0.5; }
  return v / 0.9375;
}
void main() {
  vec2 o = vTexSamplingCoord;
  // the frame point that lands here: offset (+x right, +y down) and scale around the center
  vec2 src = (o - vec2(0.5) - vec2(uOffset.x, -uOffset.y)) / uScale + vec2(0.5);
  if (uTurn != 0.0) src = turned(src, uTurn);
  vec4 c = texture2D(uTexSampler, uMirror > 0.5 ? tap(src) : src);
  float a = c.a;
  if (uMirror > 0.5) {
    // only the edge facing the other clip fades
    if (uSoft > 0.0 && uOffset.x != 0.0) a *= smoothstep(-uSoft * 0.5, uSoft * 0.5, uOffset.x < 0.0 ? 1.0 - src.x : src.x);
  } else if (src.x < 0.0 || src.x > 1.0 || src.y < 0.0 || src.y > 1.0) a = 0.0;
  float x = o.x; float y = 1.0 - o.y;
  if (uMaskKind > 0.5 && uMaskKind < 1.5) { if (!(x < uMaskV)) a = 0.0; }
  else if (uMaskKind > 1.5 && uMaskKind < 2.5) { if (!(x > uMaskV)) a = 0.0; }
  else if (uMaskKind > 2.5 && uMaskKind < 4.5) {
    float r = uMaskV * length(vec2(0.5 * uAspect, 0.5));
    float d = length(vec2((x - 0.5) * uAspect, y - 0.5));
    bool inside = d < r;
    if (uMaskKind < 3.5) { if (!inside) a = 0.0; } else { if (inside) a = 0.0; }
  }
  vec3 color = c.rgb;
  if (uBlurX > 0.0 || uBlurY > 0.0 || uBlurZoom > 0.0 || uBlurTurn > 0.0) {
    color = vec3(0.0);
    // the samples along the smear: the turn steps by a fixed rotation (no sine or cosine inside the loop)
    float a0 = -0.5 * uBlurTurn; float da = uBlurTurn / 31.0;
    vec2 r = vec2(cos(a0), sin(a0)); vec2 dr = vec2(cos(da), sin(da));
    vec2 aspect = vec2(uAspect, 1.0);
    // each pixel's taps start a little apart (interleaved gradient noise): a long smear turns into a soft streak instead
    // of 32 faint copies of the picture
    float j = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715))));
    // soft: the taps reach √3 times as far (±3 σ of a Gaussian with the even smear's spread) and are weighted by it
    float reach = uBlurSoft > 0.5 ? 1.7320508 : 1.0;
    float wsum = 0.0;
    for (int i = 0; i < 32; i++) {
      float f = (float(i) + j) / 32.0 - 0.5;
      float w = uBlurSoft > 0.5 ? exp(-18.0 * f * f) : 1.0;
      float g = f * reach;
      vec2 v = (src + vec2(uBlurX, uBlurY) * g + (src - vec2(0.5)) * uBlurZoom * g - vec2(0.5)) * aspect;
      // (a cropped, masked or keyed-away pixel still has its color here: black in the smear, as on the screen's layers)
      vec4 s = texture2D(uTexSampler, tap(vec2(r.x * v.x - r.y * v.y, r.y * v.x + r.x * v.y) / aspect + vec2(0.5)));
      color += w * (s.a > 0.0 ? s.rgb : vec3(0.0));
      wsum += w;
      r = vec2(r.x * dr.x - r.y * dr.y, r.y * dr.x + r.x * dr.y);
    }
    color /= wsum;
  }
  vec3 rgb = mix(color, vec3(uTintWhite), uTint);
  if (uFilm > 0.0) {
    float l = dot(color, vec3(0.2126, 0.7152, 0.0722));
    vec3 f = mix(color, vec3(l) * vec3(0.90, 0.97, 1.10), 0.85 * uFilm);
    rgb = f * pow(max(1.0 - uTint, 0.0), mix(2.2, 1.0, clamp(l, 0.0, 1.0)));
  }
  if (uLeak > 0.0) {
    // turbulent clouds of light drifting across, warm orange to pink with a hot yellow core
    // screen blend of a warm-to-pink glow sweeping in from the right; at the edit point almost all white
    float cloud = clouds(vec2(o.x * uAspect, o.y) * 1.75 + vec2(-1.45 * uDrift, 0.52 * uDrift));
    float glow = smoothstep(1.2 - 1.6 * uLeak, 1.2, o.x + 0.25 * (1.0 - o.y) + (cloud - 0.5) * 0.7);
    vec3 warm = mix(vec3(1.0, 0.44, 0.13), vec3(1.0, 0.36, 0.7), smoothstep(0.35, 0.75, cloud + 0.3 * o.y));
    warm = mix(warm, vec3(1.0, 0.85, 0.45), smoothstep(0.6, 0.85, cloud) * glow);
    vec3 leak = warm * glow * (0.6 + 0.8 * cloud) * uLeak * 1.4;
    rgb = vec3(1.0) - (vec3(1.0) - rgb) * (vec3(1.0) - clamp(leak, 0.0, 1.0));
    rgb = mix(rgb, vec3(1.0), uLeak * uLeak * uLeak * uLeak * 0.9);
  }
  gl_FragColor = vec4(rgb * (a > 0.0 ? 1.0 : 0.0), a);
}
"""
    }
}

/**
 * What the engine does not keep about a transition: its motion blur (× the default), by "from>to" clip ids – saved with the
 * project. A move on one edge has [NONE] for the side with nothing on it ("0>7" into clip 7, "7>0" out of it).
 */
object TransitionLooks {
    val blur = androidx.compose.runtime.mutableStateMapOf<String, Float>()
    const val MAX_BLUR = 3f

    /** No clip on that side (the engine's ids begin at 1). */
    private const val NONE = 0L
    private fun keyOf(from: Long?, to: Long?): String? = if (from == null && to == null) null else RenderCache.pairKey(from ?: NONE, to ?: NONE)

    fun blurOf(from: Long?, to: Long?): Float = keyOf(from, to)?.let { blur[it] } ?: 1f

    /** [blurOf] as the amounts are now, kept (an export's – see ProjectSide). */
    fun frozen(): (Long?, Long?) -> Float {
        val now = HashMap(blur)
        return { from, to -> keyOf(from, to)?.let { now[it] } ?: 1f }
    }

    fun setBlur(from: Long?, to: Long?, v: Float) {
        val k = keyOf(from, to) ?: return
        val c = v.coerceIn(0f, MAX_BLUR)
        if (kotlin.math.abs(c - 1f) < 0.02f) blur.remove(k) else blur[k] = c
    }

    /**
     * Clip [old] was cut and [fresh] are the pieces after the cut: the transition out of the clip now starts from its
     * last piece, and keeps its amount (the amounts are kept per pair of clips – the piece's new id had none).
     */
    fun handOn(old: Long, fresh: List<Long>) {
        val out = blur.filterKeys { it.startsWith("$old>") }
        for ((k, v) in out) k.substringAfter('>').toLongOrNull()?.let { to -> for (f in fresh) blur[RenderCache.pairKey(f, to)] = v }
    }

    fun toJson() = org.json.JSONObject().apply { for ((k, v) in blur) put(k, v.toDouble()) }

    fun load(o: org.json.JSONObject?) {
        blur.clear()
        o?.keys()?.forEach { k -> o.optDouble(k, 1.0).takeIf { !it.isNaN() }?.let { blur[k] = it.toFloat().coerceIn(0f, MAX_BLUR) } }
    }
}
