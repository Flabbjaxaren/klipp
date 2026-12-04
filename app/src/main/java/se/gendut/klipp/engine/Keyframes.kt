package se.gendut.klipp.engine

/**
 * Keyframes from the engine. [mt] = media time in ticks (exact, for engine commands), [t] = timeline time in
 * seconds, [v] = value(s) (position: x, y), [interp] = the engine's interpolation for the segment after the keyframe,
 * [inInf]/[outInf] = the influence (0..1) of the incoming/outgoing ease handles.
 */
data class Kf(
    val mt: Long, val t: Double, val v: List<Double>, val interp: String = "Linear",
    val inInf: Double = DEFAULT_INFLUENCE, val outInf: Double = DEFAULT_INFLUENCE,
)

/** The engine's default influence (and Easy ease's): a third of the segment. */
const val DEFAULT_INFLUENCE = 1.0 / 3.0

/** The keyframe menu's interpolations. */
object KfEase {
    const val LINEAR = "linear"
    /** Bezier with a third of the segment's influence on both sides (an easy ease, as in other editing programs). */
    const val EASY = "easy"
    const val IN = "in"
    const val OUT = "out"
    const val HOLD = "hold"

    /** Which menu entry a keyframe's interpolation shows as. */
    fun of(interp: String): String = when (interp) {
        "Hold" -> HOLD
        "EaseIn" -> IN
        "EaseOut" -> OUT
        "Bezier", "AutoBezier", "ContinuousBezier" -> EASY
        else -> LINEAR
    }

    /**
     * The menu entry [ease] as the timeline shows it on a [reversed] clip, and back (the swap is its own inverse). The
     * engine's ease in and out are in media time, which a reversed clip plays backwards: a keyframe that eases in (in
     * media time) leaves eased along the timeline, so the menu offers it as ease out and stores ease out as ease in.
     */
    fun timeline(ease: String, reversed: Boolean): String = if (!reversed) ease else when (ease) {
        IN -> OUT
        OUT -> IN
        else -> ease
    }
}

object KfKeys {
    const val POSITION = "position"
    const val SCALE = "scale"
    const val ROTATION = "rotation"
    const val OPACITY = "opacity"
    const val LEVEL = "level"

    /** Key → (effect, parameter) in the engine. */
    fun engine(key: String): Pair<String, String> = when (key) {
        POSITION -> "motion" to "position"
        SCALE -> "motion" to "scale"
        ROTATION -> "motion" to "rotation"
        OPACITY -> "opacity" to "opacity"
        else -> "volume" to "level"
    }
}

/** The segment after a keyframe with [interp] leaves it eased (flat handle). */
fun easesOut(interp: String): Boolean = interp == "Bezier" || interp == "AutoBezier" || interp == "ContinuousBezier" || interp == "EaseOut"

/** The segment from a keyframe with [aInterp] lands eased in the next one (with [bInterp]). */
fun easesIn(aInterp: String, bInterp: String): Boolean =
    bInterp == "Bezier" || bInterp == "AutoBezier" || bInterp == "ContinuousBezier" || bInterp == "EaseIn" ||
        aInterp == "Bezier" || aInterp == "ContinuousBezier"

/**
 * The interpolation a keyframe needs so that its [out] (else in) side eases, when its handle is dragged in the graph;
 * null = the side already eases. [prevInterp] = the previous keyframe's (an incoming ease can also come from there).
 * Both sides = Bezier (Easy ease).
 */
fun handleEase(prevInterp: String?, interp: String, out: Boolean): String? = when {
    out && easesOut(interp) -> null
    !out && easesIn(prevInterp ?: "Linear", interp) -> null
    out -> if (interp == "EaseIn") "Bezier" else "EaseOut"
    else -> if (interp == "EaseOut") "Bezier" else "EaseIn"
}

/**
 * The curve for the segment from [a] to [b] (0..1 → 0..1), exactly as the engine evaluates it (keyframe.rs `ease`):
 * a 1D cubic Bezier in normalized (time, value) space; eased ends have flat handles as long as their influence.
 */
fun ease(a: Kf, b: Kf, u: Double): Double = ease(a.interp, a.outInf, b.interp, b.inInf, u)

fun ease(aInterp: String, aOut: Double, bInterp: String, bIn: Double, u: Double): Double {
    if (aInterp == "Hold") return 0.0
    val out = easesOut(aInterp)
    val inn = easesIn(aInterp, bInterp)
    if (!out && !inn) return u
    val x1 = if (out) aOut.coerceIn(0.01, 1.0) else 1.0 / 3.0
    val y1 = if (out) 0.0 else 1.0 / 3.0
    val x2 = if (inn) 1.0 - bIn.coerceIn(0.01, 1.0) else 2.0 / 3.0
    val y2 = if (inn) 1.0 else 2.0 / 3.0
    return cubicBezierYForX(x1, y1, x2, y2, u)
}

/** CSS-style cubic-bezier(x1, y1, x2, y2): y at [x] (Newton, bisection as fallback) – the engine's solver. */
fun cubicBezierYForX(x1: Double, y1: Double, x2: Double, y2: Double, x: Double): Double {
    fun bx(s: Double) = 3 * (1 - s) * (1 - s) * s * x1 + 3 * (1 - s) * s * s * x2 + s * s * s
    fun by(s: Double) = 3 * (1 - s) * (1 - s) * s * y1 + 3 * (1 - s) * s * s * y2 + s * s * s
    fun dbx(s: Double) = 3 * (1 - s) * (1 - s) * x1 + 6 * (1 - s) * s * (x2 - x1) + 3 * s * s * (1 - x2)
    var s = x
    for (n in 0 until 8) {
        val d = dbx(s)
        if (kotlin.math.abs(d) < 1e-9) break
        val ns = s - (bx(s) - x) / d
        if (ns !in 0.0..1.0) break
        s = ns
    }
    if (kotlin.math.abs(bx(s) - x) > 1e-7) {
        var lo = 0.0; var hi = 1.0
        for (n in 0 until 60) {
            s = (lo + hi) / 2
            if (bx(s) < x) lo = s else hi = s
        }
    }
    return by(s)
}

/**
 * The value (component [i]) at timeline time [t] over keyframes sorted by timeline time; before the first / after the
 * last keyframe: its value. [reversed] = the clip plays its media backwards ([ClipSnap.reverse]).
 */
fun List<Kf>.valueAt(t: Double, i: Int = 0, reversed: Boolean = false): Double? {
    if (isEmpty()) return null
    if (t <= first().t) return first().v.getOrNull(i)
    if (t >= last().t) return last().v.getOrNull(i)
    val k = segmentAt(t)
    if (k < 0) return last().v.getOrNull(i)
    val a = this[k]; val b = this[k + 1]
    val va = a.v.getOrNull(i) ?: return null
    val vb = b.v.getOrNull(i) ?: return va
    val p = if (b.t > a.t) (t - a.t) / (b.t - a.t) else 1.0
    return segmentValue(va, vb, p, reversed, a.interp, a.inInf, a.outInf, b.interp, b.inInf, b.outInf)
}

/**
 * Both components (x, y) of a two-value key such as position at timeline time [t], each exactly as [valueAt] gives
 * it (null where [valueAt] gives null), with one segment search and one ease for both. Null without keys.
 */
fun List<Kf>.xyAt(t: Double, reversed: Boolean = false): Pair<Double?, Double?>? {
    if (isEmpty()) return null
    if (t <= first().t) return first().v.let { it.getOrNull(0) to it.getOrNull(1) }
    if (t >= last().t) return last().v.let { it.getOrNull(0) to it.getOrNull(1) }
    val k = segmentAt(t)
    if (k < 0) return last().v.let { it.getOrNull(0) to it.getOrNull(1) }
    val a = this[k]; val b = this[k + 1]
    val p = if (b.t > a.t) (t - a.t) / (b.t - a.t) else 1.0
    // the curve depends only on the two keys and p, so x and y share it; solved only if a component is interpolated
    val e = if (a.v.isNotEmpty() && b.v.isNotEmpty()) segmentEase(p, reversed, a.interp, a.inInf, a.outInf, b.interp, b.inInf, b.outInf) else 0.0
    fun component(i: Int): Double? {
        val va = a.v.getOrNull(i) ?: return null
        val vb = b.v.getOrNull(i) ?: return va
        return segmentMix(va, vb, p, reversed, e)
    }
    return component(0) to component(1)
}

/**
 * The index k of the segment from key k to key k + 1 that holds [t] (`this[k].t <= t < this[k + 1].t`), for a [t]
 * strictly inside the keys' times; -1 if none does. Binary search over the keys, sorted by time as every source hands
 * them over (a NaN time sorts last): the keys at or before [t] are then a prefix, and the segment is the prefix's last
 * key – the same one the first-match scan found. Should the found segment not hold [t] (keys out of order), the scan
 * decides, so a list in any order still gets an answer.
 */
internal fun List<Kf>.segmentAt(t: Double): Int {
    var lo = 0; var hi = size - 2
    while (lo < hi) {
        val mid = (lo + hi + 1) ushr 1
        if (this[mid].t <= t) lo = mid else hi = mid - 1
    }
    if (lo >= 0 && t >= this[lo].t && t < this[lo + 1].t) return lo
    for (k in 0 until size - 1) if (t >= this[k].t && t < this[k + 1].t) return k
    return -1
}

/**
 * The value at [p] (0..1 along the timeline) of the segment from the timeline-left keyframe (value [va], interpolation
 * [aInterp], influences [aIn]/[aOut]) to the timeline-right one ([vb], [bInterp], [bIn]/[bOut]), as the engine
 * evaluates it. The engine keeps keyframes in media time and a segment starts at its media-earlier keyframe: that one's
 * hold and outgoing ease, the other's incoming ease (keyframe.rs `value_at`). On a [reversed] clip the media runs
 * backwards along the timeline, so the media-earlier keyframe is the RIGHT one: a hold there keeps the right value over
 * the segment, and the curve runs from it at 1 − p (speed is constant within a clip). The bridge only mirrors the
 * keyframes' times; their interpolations and influences stay on the same keyframes, so the roles turn here.
 */
fun segmentValue(
    va: Double, vb: Double, p: Double, reversed: Boolean,
    aInterp: String, aIn: Double, aOut: Double, bInterp: String, bIn: Double, bOut: Double,
): Double {
    if (reversed && p <= 0.0) return va
    return segmentMix(va, vb, p, reversed, segmentEase(p, reversed, aInterp, aIn, aOut, bInterp, bIn, bOut))
}

/** The curve of [segmentValue] at [p] (0..1 along the timeline): it depends on the keys alone, not on their values. */
private fun segmentEase(
    p: Double, reversed: Boolean, aInterp: String, aIn: Double, aOut: Double, bInterp: String, bIn: Double, bOut: Double,
): Double = if (!reversed) ease(aInterp, aOut, bInterp, bIn, p) else ease(bInterp, bOut, aInterp, aIn, 1 - p)

/** [segmentValue] from its curve [e] ([segmentEase]). */
private fun segmentMix(va: Double, vb: Double, p: Double, reversed: Boolean, e: Double): Double {
    if (!reversed) return va + (vb - va) * e
    // exactly on the left keyframe: its value (the engine's exact match), not the right one's hold
    if (p <= 0.0) return va
    return vb + (va - vb) * e
}

/**
 * The clip's properties at timeline time [t] (keyframes evaluated, a reversed clip's backwards – also while it plays its
 * reversed file, [ClipSnap.keysReversed]). Without keyframes: unchanged.
 */
fun ClipSnap.at(t: Double): ClipSnap {
    if (kf.isEmpty()) return this
    val p = kf[KfKeys.POSITION]?.xyAt(t, keysReversed)
    return copy(
        x = p?.first ?: x,
        y = p?.second ?: y,
        scale = kf[KfKeys.SCALE]?.valueAt(t, reversed = keysReversed) ?: scale,
        rotation = kf[KfKeys.ROTATION]?.valueAt(t, reversed = keysReversed) ?: rotation,
        opacity = kf[KfKeys.OPACITY]?.valueAt(t, reversed = keysReversed) ?: opacity,
        levelDb = kf[KfKeys.LEVEL]?.valueAt(t, reversed = keysReversed) ?: levelDb,
    )
}

/**
 * Media time (ticks) for a timeline time within the clip, as the engine evaluates effects there (its
 * `moving_source_time_at`): reversed clips count down from the source out point; a freeze frame keeps moving.
 */
fun ClipSnap.mediaTicksAt(t: Double): Long {
    val sp = kotlin.math.abs(speed)
    val rel = secToTicks((t.coerceIn(start, end) - start) * sp)
    return if (reverse) secToTicks(sourceIn) + secToTicks(duration * sp) - rel - 1 else secToTicks(sourceIn) + rel
}
