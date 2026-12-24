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
import org.json.JSONObject
import se.gendut.klipp.R
import se.gendut.klipp.Str
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The clip as a layer on top of others: green screen ([key]), mask ([mask]) and blend mode ([blend]). The key and the mask
 * produce transparency in the clip's own image (after the grade, before fitting to the sequence – the mask follows the
 * clip's motion; with keyframes also the object in the frame); the layer below shows through. Saved with the clip's grade
 * (undoable, carried along on split).
 */
data class LayerFx(
    val key: ChromaKey? = null,
    val mask: LayerMask? = null,
    val blend: BlendMode = BlendMode.NORMAL,
    /** The crop: a rectangle with keyframes like the mask, its edges softened inward by the feather. */
    val crop: LayerMask? = null,
) {
    val isNone get() = key == null && mask == null && crop == null && blend == BlendMode.NORMAL
    /** The key, the mask or the crop (a separate shader pass). */
    val hasAlpha get() = key != null || mask != null || crop != null

    fun toJson(): JSONObject = JSONObject().apply {
        key?.let { put("key", it.toJson()) }
        mask?.let { put("mask", it.toJson()) }
        crop?.let { put("crop", it.toJson()) }
        if (blend != BlendMode.NORMAL) put("blend", blend.name)
    }

    /**
     * Opacity (0..1) and the color after spill suppression for a pixel (color 0..1, position 0..1 with y down,
     * aspect ratio [aspect]) – same math as the shader ([LayerFxEffect]).
     */
    fun apply(rgb: FloatArray, x: Float, y: Float, aspect: Float, src: Double? = null): Float {
        var a = 1f
        key?.let { k -> a *= k.apply(rgb) }
        mask?.let { m -> a *= m.at(src).coverage(x, y, aspect) }
        crop?.let { m -> a *= m.at(src).cropDrawn(aspect).coverage(x, y, aspect) }
        return a
    }

    companion object {
        fun fromJson(o: JSONObject?): LayerFx? {
            if (o == null) return null
            val l = LayerFx(
                ChromaKey.fromJson(o.optJSONObject("key")), LayerMask.fromJson(o.optJSONObject("mask")),
                BlendMode.entries.firstOrNull { it.name == o.optString("blend") } ?: BlendMode.NORMAL,
                LayerMask.fromJson(o.optJSONObject("crop")),
            )
            return l.takeUnless { it.isNone }
        }
    }
}

/**
 * Chroma key (green/blue screen or any other color): pixels near [color] in the chroma plane (Cb/Cr, independent of
 * luminance) become transparent. [tolerance] = how near (0..1, relative to the key color's saturation), [softness] = soft
 * transition, [spill] = how much of the screen's color is removed from edges (green cast in hair and skin). A [neutral]
 * color (white, gray, black) has no hue to go by: there the distance is the one in RGB, brightness included, and no spill.
 */
data class ChromaKey(val color: Int = GREEN, val tolerance: Float = 0.35f, val softness: Float = 0.15f, val spill: Float = 0.6f) {
    private val kr get() = ((color shr 16) and 255) / 255f
    private val kg get() = ((color shr 8) and 255) / 255f
    private val kb get() = (color and 255) / 255f
    /** The key color's strongest channel (0 red, 1 green, 2 blue) – the one spill is removed from. */
    val dominant: Int get() = if (kg >= kr && kg >= kb) 1 else if (kb >= kr) 2 else 0
    /** Too little color to have a hue (under the chroma the key's direction is worked out from). */
    val neutral: Boolean = cbcr(kr, kg, kb).let { (b, r) -> b * b + r * r < MIN_CHROMA2 }
    /**
     * What spill is removed from: 0–2 the [dominant] channel; 3–5 the two strong channels of a mixed color (yellow, cyan,
     * magenta – taking one of them only did nothing), the number less 3 being the weak one; -1 none ([neutral]).
     */
    val spillFrom: Int = if (neutral) -1 else {
        val hi = maxOf(kr, kg, kb); val lo = minOf(kr, kg, kb); val mid = kr + kg + kb - hi - lo
        if (mid - lo > hi - mid + 1e-4f) 3 + (if (kr == lo) 0 else if (kg == lo) 1 else 2) else dominant
    }
    /** [color] is this ready-made screen color (its alpha doesn't count). */
    fun isColor(c: Int) = (color xor c) and 0xFFFFFF == 0

    /** Coverage (1 = kept, 0 = removed) for [rgb]; spill is removed from [rgb] in place. */
    fun apply(rgb: FloatArray): Float {
        if (neutral) {
            val r = rgb[0].coerceIn(0f, 1f) - kr; val g = rgb[1].coerceIn(0f, 1f) - kg; val b = rgb[2].coerceIn(0f, 1f) - kb
            return smoothstep(tolerance, tolerance + softness + 1e-4f, sqrt(r * r + g * g + b * b))
        }
        val (pb, pr) = cbcr(rgb[0], rgb[1], rgb[2])
        val (kcb, kcr) = cbcr(kr, kg, kb)
        // along the key color's direction (1 = equally saturated, shadowed screen less) and the angle to it (other hue) –
        // the angle, not the distance: a more or less saturated screen of the same hue is still the screen
        val kk = max(kcb * kcb + kcr * kcr, MIN_CHROMA2)
        val along = (pb * kcb + pr * kcr) / kk
        val perp = sqrt((pb - along * kcb) * (pb - along * kcb) + (pr - along * kcr) * (pr - along * kcr)) / sqrt(kk)
        val d = perp / max(along, 0.2f) + max(0f, SHADOW - along)
        val m = smoothstep(tolerance, tolerance + softness + 1e-4f, d)
        if (spillFrom > 2) {
            val low = spillFrom - 3; val a = (low + 1) % 3; val b = (low + 2) % 3
            val over = max(min(rgb[a], rgb[b]) - rgb[low], 0f) * spill
            rgb[a] -= over; rgb[b] -= over
            return m
        }
        val i = spillFrom
        val lim = when (i) { 0 -> max(rgb[1], rgb[2]); 1 -> max(rgb[0], rgb[2]); else -> max(rgb[0], rgb[1]) }
        rgb[i] = rgb[i] + (min(rgb[i], lim) - rgb[i]) * spill
        return m
    }

    fun toJson(): JSONObject = JSONObject().put("color", color).put("tol", tolerance.toDouble()).put("soft", softness.toDouble()).put("spill", spill.toDouble())

    companion object {
        /** This weak along the key color's direction still counts as the screen (shadows, uneven lighting). */
        const val SHADOW = 0.6f
        /** The least chroma, squared, a key color needs for its hue to be used. */
        const val MIN_CHROMA2 = 0.0025f
        /** Default colors for green and blue screen. */
        const val GREEN = 0xFF00B140.toInt()
        const val BLUE = 0xFF0047BB.toInt()
        fun fromJson(o: JSONObject?): ChromaKey? = o?.let {
            val d = ChromaKey()
            ChromaKey(it.optInt("color", d.color), it.optDouble("tol", d.tolerance.toDouble()).toFloat(),
                it.optDouble("soft", d.softness.toDouble()).toFloat(), it.optDouble("spill", d.spill.toDouble()).toFloat())
        }
        /** The Rec. 709 chroma plane. */
        fun cbcr(r: Float, g: Float, b: Float): Pair<Float, Float> =
            (-0.1146f * r - 0.3854f * g + 0.5f * b) to (0.5f * r - 0.4542f * g - 0.0458f * b)
    }
}

/**
 * Layer mask: a rectangle or ellipse (center [cx], [cy] and size [w] × [h], fractions of the frame, y down) with
 * soft edge [feather] (fraction of the frame height). [invert] = everything except the shape shows. [keys] = keyframes
 * for position and size (in the clip's source time – they follow when the clip is trimmed, moved or split); without
 * them [cx]…[h] apply.
 */
data class LayerMask(
    val shape: Int = RECT, val cx: Float = 0.5f, val cy: Float = 0.5f, val w: Float = 0.6f, val h: Float = 0.6f,
    val feather: Float = 0.03f, val invert: Boolean = false,
    val keys: List<MaskKey> = emptyList(),
) {
    /** Position and size are animated (keyframes, e.g. from tracking). */
    val animated get() = keys.isNotEmpty()

    /**
     * The mask at source time [src] (seconds in the clip's file), without keyframes: between two keyframes per the
     * first one's interpolation, before the first and after the last their values. Without keyframes (or time) as is.
     */
    fun at(src: Double?): LayerMask {
        if (keys.isEmpty()) return this
        if (src == null) return copy(keys = emptyList())
        val k = keys
        if (src <= k.first().t) return k.first().let { copy(cx = it.cx, cy = it.cy, w = it.w, h = it.h, keys = emptyList()) }
        if (src >= k.last().t) return k.last().let { copy(cx = it.cx, cy = it.cy, w = it.w, h = it.h, keys = emptyList()) }
        // binary search: tracking yields hundreds of keyframes and this runs for every frame
        var lo = 0; var hi = k.size - 1
        while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (k[m].t <= src) lo = m else hi = m }
        val a = k[lo]; val b = k[hi]
        val u0 = ((src - a.t) / (b.t - a.t).coerceAtLeast(1e-9)).toFloat().coerceIn(0f, 1f)
        val u = when (a.interp) { MaskKey.HOLD -> 0f; MaskKey.SMOOTH -> u0 * u0 * (3f - 2f * u0); else -> u0 }
        fun l(x: Float, y: Float) = x + (y - x) * u
        return copy(cx = l(a.cx, b.cx), cy = l(a.cy, b.cy), w = l(a.w, b.w), h = l(a.h, b.h), keys = emptyList())
    }

    /**
     * The mask for a frame: [imageSrc] is the source time of the picture shown (a held frame's own), [slotSrc] the source
     * time at the slot's timeline time. Between two tracked keyframes (and before the first or after the last when it is
     * tracked) the mask follows the picture – [imageSrc]; manual keyframes are animation – [slotSrc], so a manually
     * animated mask moves on every slot of a constant-frame-rate export also while the source frame is held. Either
     * missing: the other.
     */
    fun atFor(imageSrc: Double?, slotSrc: Double?): LayerMask {
        if (keys.isEmpty()) return this
        val probe = slotSrc ?: imageSrc ?: return at(null)
        val k = keys
        val tracked = when {
            probe <= k.first().t -> k.first().tracked
            probe >= k.last().t -> k.last().tracked
            else -> { var lo = 0; var hi = k.size - 1
                while (hi - lo > 1) { val m = (lo + hi) ushr 1; if (k[m].t <= probe) lo = m else hi = m }
                k[lo].tracked && k[hi].tracked }
        }
        return at(if (tracked) imageSrc ?: slotSrc else slotSrc ?: imageSrc)
    }

    /** The keyframe at source time [src] (within [tol] seconds), or null. */
    fun keyAt(src: Double, tol: Double): MaskKey? = keys.minByOrNull { abs(it.t - src) }?.takeIf { abs(it.t - src) <= tol }

    /**
     * Position and size [v] at source time [src]: an animated mask gets a keyframe there (an existing one within [tol]
     * seconds is changed), otherwise the static values change.
     */
    fun withValues(v: LayerMask, src: Double?, tol: Double): LayerMask {
        if (!animated || src == null) return copy(cx = v.cx, cy = v.cy, w = v.w, h = v.h)
        val old = keyAt(src, tol)
        val nk = MaskKey(old?.t ?: src, v.cx, v.cy, v.w, v.h, old?.interp ?: MaskKey.LINEAR)
        return copy(keys = (keys.filter { it !== old } + nk).sortedBy { it.t })
    }

    /** Animation on (one keyframe with the values at [src]) or off (the static values become those at [src]). */
    fun toggleAnimation(src: Double): LayerMask =
        if (animated) at(src) else copy(keys = listOf(MaskKey(src, cx, cy, w, h)))

    /** Adds a keyframe at [src] (with the values there) or removes one (within [tol]); with no keyframes left the mask becomes static there. */
    fun toggleKey(src: Double, tol: Double): LayerMask {
        val old = keyAt(src, tol)
        if (old == null) return at(src).let { cur -> copy(keys = (keys + MaskKey(src, cur.cx, cur.cy, cur.w, cur.h)).sortedBy { it.t }) }
        val rest = keys.filter { it !== old }
        return if (rest.isEmpty()) at(src) else copy(keys = rest)
    }

    /** Keyframe [k] moved to source time [to] (another one already there is replaced). */
    fun moveKey(k: MaskKey, to: Double, tol: Double): LayerMask =
        copy(keys = (keys.filter { it != k && abs(it.t - to) > tol } + k.copy(t = to)).sortedBy { it.t })

    /** The interpolation after keyframe [k]. */
    fun setInterp(k: MaskKey, interp: Int): LayerMask = copy(keys = keys.map { if (it == k) it.copy(interp = interp) else it })

    /** Keyframes in the source range [lo]–[hi] replaced with [fresh] (a track); those outside remain. */
    fun replaceKeys(lo: Double, hi: Double, fresh: List<MaskKey>): LayerMask {
        val eps = 1e-6
        return copy(keys = (keys.filter { it.t < lo - eps || it.t > hi + eps } + fresh).sortedBy { it.t })
    }

    /**
     * This rectangle as a crop to draw with [coverage]: the feather lies inside the cropped edges (nothing shows beyond
     * them), and an edge left at the frame's stays hard.
     */
    fun cropDrawn(aspect: Float): LayerMask {
        // cropped away entirely: nothing shows (put far outside the picture – the smallest size drawn is a hairline)
        if (w < 1e-4f || h < 1e-4f) return copy(cx = -10f, cy = -10f, w = 1e-3f, h = 1e-3f, keys = emptyList())
        val f = feather * 0.5f
        val l = cx - w * 0.5f; val r = cx + w * 0.5f; val t = cy - h * 0.5f; val b = cy + h * 0.5f
        val nl = if (l <= 0.001f) -1f else l + f / aspect
        val nr = if (r >= 0.999f) 2f else r - f / aspect
        val nt = if (t <= 0.001f) -1f else t + f
        val nb = if (b >= 0.999f) 2f else b - f
        return copy(cx = (nl + nr) * 0.5f, cy = (nt + nb) * 0.5f, w = max(nr - nl, 1e-3f), h = max(nb - nt, 1e-3f), keys = emptyList())
    }

    /**
     * The feather's soft band as two shapes, the same distances as [coverage]: inside the first the mask is whole,
     * outside the second nothing shows ([aspect] = frame width / height). Without keyframes (animated: call on [at]).
     */
    fun featherBounds(aspect: Float): Pair<LayerMask, LayerMask> {
        val f = feather * 0.5f
        fun grow(d: Float): LayerMask = if (shape == RECT) {
            copy(w = max(w + 2f * d / aspect, 1e-4f), h = max(h + 2f * d, 1e-4f), keys = emptyList())
        } else {
            val k = max(1f + d / max(min(w * 0.5f * aspect, h * 0.5f), 1e-4f), 1e-3f)
            copy(w = w * k, h = h * k, keys = emptyList())
        }
        return grow(-f) to grow(f)
    }

    /** How much of the point (x, y) is visible (0..1). Animated: call on [at]. */
    fun coverage(x: Float, y: Float, aspect: Float): Float {
        val dist = if (shape == RECT) {
            // distance to the edge (in frame heights), negative inside
            val ex = (abs(x - cx) - w * 0.5f) * aspect
            val ey = abs(y - cy) - h * 0.5f
            sqrt(max(ex, 0f) * max(ex, 0f) + max(ey, 0f) * max(ey, 0f)) + min(max(ex, ey), 0f)
        } else {
            val dx = (x - cx) / max(w * 0.5f, 1e-4f)
            val dy = (y - cy) / max(h * 0.5f, 1e-4f)
            (sqrt(dx * dx + dy * dy) - 1f) * min(w * 0.5f * aspect, h * 0.5f)
        }
        val f = max(feather * 0.5f, 1e-4f)
        val inside = 1f - smoothstep(-f, f, dist)
        return if (invert) 1f - inside else inside
    }

    fun toJson(): JSONObject = JSONObject().put("shape", shape).put("cx", cx.toDouble()).put("cy", cy.toDouble()).put("w", w.toDouble()).put("h", h.toDouble())
        .put("feather", feather.toDouble()).put("invert", invert)
        .apply { if (keys.isNotEmpty()) put("keys", org.json.JSONArray().also { a -> keys.forEach { a.put(it.toJson()) } }) }

    companion object {
        const val RECT = 0
        const val ELLIPSE = 1
        fun fromJson(o: JSONObject?): LayerMask? = o?.let {
            val d = LayerMask()
            val ka = it.optJSONArray("keys")
            val keys = if (ka == null) emptyList() else (0 until ka.length()).mapNotNull { i -> MaskKey.fromJson(ka.optJSONArray(i)) }.sortedBy { k -> k.t }
            LayerMask(it.optInt("shape", d.shape), it.optDouble("cx", 0.5).toFloat(), it.optDouble("cy", 0.5).toFloat(), it.optDouble("w", 0.6).toFloat(),
                it.optDouble("h", 0.6).toFloat(), it.optDouble("feather", d.feather.toDouble()).toFloat(), it.optBoolean("invert", false), keys)
        }
    }
}

/**
 * A mask keyframe: source time [t] (seconds in the clip's file), position and size, interpolation to the next.
 * [tracked]: made by tracking (MaskTrack) – it follows the picture, so between two such keyframes the mask is taken at the
 * shown frame's own source time; a manual keyframe is animation, taken at the slot's time (see LayerMask.atFor).
 */
data class MaskKey(val t: Double, val cx: Float, val cy: Float, val w: Float, val h: Float, val interp: Int = LINEAR, val tracked: Boolean = false) {
    fun toJson(): org.json.JSONArray = org.json.JSONArray().put(r(t, 1e6)).put(r(cx.toDouble(), 1e5)).put(r(cy.toDouble(), 1e5))
        .put(r(w.toDouble(), 1e5)).put(r(h.toDouble(), 1e5)).put(interp).apply { if (tracked) put(1) }

    companion object {
        const val LINEAR = 0
        /** Ease in and out. */
        const val SMOOTH = 1
        /** Holds until the next keyframe. */
        const val HOLD = 2
        private fun r(v: Double, k: Double) = Math.round(v * k) / k
        fun fromJson(a: org.json.JSONArray?): MaskKey? {
            if (a == null || a.length() < 5) return null
            val t = a.optDouble(0, Double.NaN)
            if (!t.isFinite()) return null
            // (no 7th element – projects from before build 102, or a manual keyframe: manual)
            return MaskKey(t, a.optDouble(1, 0.5).toFloat(), a.optDouble(2, 0.5).toFloat(), a.optDouble(3, 0.6).toFloat(), a.optDouble(4, 0.6).toFloat(),
                a.optInt(5, LINEAR).coerceIn(LINEAR, HOLD), a.optInt(6, 0) == 1)
        }

        /**
         * A track ([track], relative to mask [base] at the reference frame) as keyframes in [lo]–[hi]: only as many as
         * needed so the mask between them (linear) never deviates more than [tol] (fraction of the frame) from the track
         * (Ramer–Douglas–Peucker over the frames, in position and size together). The tracked rotation is not used.
         */
        fun fromTrack(track: WindowTrack, base: LayerMask, lo: Double, hi: Double, tol: Float = 0.0015f): List<MaskKey> {
            if (track.size == 0) return emptyList()
            val a = maxOf(lo, track.t0); val b = minOf(hi, track.end)
            val n = if (b <= a) 1 else (Math.round((b - a) / track.dt).toInt() + 1).coerceAtLeast(2)
            val dense = List(n) { i ->
                val t = if (n == 1) a else a + (b - a) * i / (n - 1)
                val m = track.at(t)
                MaskKey(t, base.cx + m[0], base.cy + m[1], base.w * m[2], base.h * m[2], tracked = true)
            }
            if (dense.size <= 2) return dense
            val keep = BooleanArray(dense.size).also { it[0] = true; it[it.size - 1] = true }
            val stack = ArrayDeque<Pair<Int, Int>>().apply { add(0 to dense.size - 1) }
            while (stack.isNotEmpty()) {
                val (i, j) = stack.removeLast()
                if (j - i < 2) continue
                val p = dense[i]; val q = dense[j]
                var worst = -1; var dmax = 0f
                for (k in i + 1 until j) {
                    val u = ((dense[k].t - p.t) / (q.t - p.t)).toFloat()
                    val e = maxOf(
                        abs(p.cx + (q.cx - p.cx) * u - dense[k].cx), abs(p.cy + (q.cy - p.cy) * u - dense[k].cy),
                        abs(p.w + (q.w - p.w) * u - dense[k].w), abs(p.h + (q.h - p.h) * u - dense[k].h),
                    )
                    if (e > dmax) { dmax = e; worst = k }
                }
                if (dmax > tol && worst > 0) { keep[worst] = true; stack.add(i to worst); stack.add(worst to j) }
            }
            return dense.filterIndexed { i, _ -> keep[i] }
        }
    }
}

/** How the layer blends with the one below (as in other editing programs). Stored by name; [label] is the display name. */
enum class BlendMode(@androidx.annotation.StringRes private val labelRes: Int) {
    NORMAL(R.string.layerfx_blend_normal), MULTIPLY(R.string.layerfx_blend_multiply), SCREEN(R.string.layerfx_blend_screen),
    OVERLAY(R.string.layerfx_blend_overlay), SOFT_LIGHT(R.string.layerfx_blend_soft_light), ADD(R.string.layerfx_blend_add),
    DARKEN(R.string.layerfx_blend_darken), LIGHTEN(R.string.layerfx_blend_lighten), DIFFERENCE(R.string.layerfx_blend_difference);

    val label: String get() = Str.t(labelRes)

    /** Blend of color [s] (the layer) with [d] (below), without opacity – same as the compositor's shader. */
    fun mix(s: Float, d: Float): Float = when (this) {
        NORMAL -> s
        MULTIPLY -> s * d
        SCREEN -> s + d - s * d
        OVERLAY -> if (d < 0.5f) 2f * s * d else 1f - 2f * (1f - s) * (1f - d)
        SOFT_LIGHT -> if (s < 0.5f) d - (1f - 2f * s) * d * (1f - d) else d + (2f * s - 1f) * ((if (d < 0.25f) ((16f * d - 12f) * d + 4f) * d else sqrt(d)) - d)
        ADD -> min(s + d, 1f)
        DARKEN -> min(s, d)
        LIGHTEN -> max(s, d)
        DIFFERENCE -> abs(s - d)
    }
}

private fun smoothstep(e0: Float, e1: Float, x: Float): Float {
    val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
    return t * t * (3f - 2f * t)
}

/**
 * The key or the mask as a Media3 effect ([part]): the key first, on the source image (the grade doesn't change what is
 * the screen; opacity carries through the grade), the mask last. [clip] = the clip whose current values are read from
 * [LiveGrades] (playback; sliders show immediately). [clock] = the frame's source time (mask keyframes). [out]: [STRAIGHT]
 * for the compositor (export), [FLATTEN] when there's no layer below (bottom layer, a single image: transparent becomes
 * black – otherwise the green screen would show when opacity is dropped), [PREMULTIPLIED] for the preview's TextureView
 * (Android blends that way).
 */
@OptIn(UnstableApi::class)
class LayerFxEffect(
    private val fx: LayerFx, private val clip: Long?, private val part: Int, private val out: Int,
    /** The picture's source time (a held frame's own, see FillPlanner.sourceOf). */
    private val clock: ((Long) -> Double?)? = null,
    /** The source time at the frame's slot (manual keyframes – animation – are taken there; see LayerMask.atFor). Null: [clock]. */
    private val slotClock: ((Long) -> Double?)? = null,
    /**
     * An export that keeps HDR (HdrKeep.white; 0 = SDR): the chain's image is linear BT.2020 light there, and the key is
     * decided on what that is in SDR – the key color is picked on the SDR picture and the math is made for its values
     * (on the linear light a quarter of a green screen stayed).
     */
    private val hdrWhite: Float = 0f,
    /**
     * The HLG export (an SDR chain): an HDR clip that reaches the chain as the HLG signal (KlippHlgPass) – the key
     * decodes it to linear light and decides on its SDR values as in an export that keeps HDR, then encodes it back.
     */
    private val hlgSignal: Boolean = false,
) : GlEffect, androidx.media3.effect.KlippHlgPass.Aware {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
        val hlg = hlgSignal && !useHdr
        return Program(fx, clip, part, out, clock, slotClock ?: clock, useHdr, if (useHdr || hlg) hdrWhite else 0f, hlg)
    }

    /** The key, when the clip reaches it as the HLG signal (see [hlgSignal]); the mask only shapes – the same. */
    override fun forHlgSignal(): androidx.media3.common.Effect =
        if (part == KEY) LayerFxEffect(fx, clip, part, out, clock, slotClock, HdrKeep.HLG_WHITE, hlgSignal = true) else this

    companion object {
        const val KEY = 0
        const val MASK = 1
        const val STRAIGHT = 0
        const val FLATTEN = 1
        const val PREMULTIPLIED = 2
    }

    private class Program(private val fx0: LayerFx, private val clip: Long?, private val part: Int, private val out: Int, private val clock: ((Long) -> Double?)?, private val slotClock: ((Long) -> Double?)?, useHdr: Boolean, private val hdrWhite: Float, private val hlg: Boolean = false) : BaseGlShaderProgram(useHdr || hlg, 1) {
        // (created on the GL thread with the context current, as GlProgram itself requires)
        private val es3 = GLES20.glGetString(GLES20.GL_VERSION).orEmpty().contains("OpenGL ES 3")
        private val program = GlProgram(if (es3) Shaders.VERTEX else Shaders.VERTEX_ES2, if (es3) Shaders.FRAGMENT else Shaders.FRAGMENT_ES2).apply {
            setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
        }
        private var aspect = 16f / 9f

        override fun configure(inputWidth: Int, inputHeight: Int): Size {
            if (inputWidth > 0 && inputHeight > 0) aspect = inputWidth.toFloat() / inputHeight
            return Size(inputWidth, inputHeight)
        }

        override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
            try {
                val fx = clip?.let { LiveGrades.layer(it) } ?: fx0
                program.use()
                program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                val k = fx.key?.takeIf { part == KEY }
                program.setFloatUniform("uKeyOn", if (k != null) 1f else 0f)
                val kc = k?.color ?: 0
                program.setFloatsUniform("uKey", floatArrayOf(((kc shr 16) and 255) / 255f, ((kc shr 8) and 255) / 255f, (kc and 255) / 255f))
                program.setFloatUniform("uTol", k?.tolerance ?: 0f)
                program.setFloatUniform("uSoft", k?.softness ?: 0f)
                program.setFloatUniform("uSpill", k?.spill ?: 0f)
                program.setFloatUniform("uDom", (k?.spillFrom ?: 1).toFloat())
                program.setFloatUniform("uHdrWhite", hdrWhite)
                program.setFloatUniform("uHlg", if (hlg) 1f else 0f)
                // animated: the position at the frame's source time (without a clock, the first keyframe's)
                val img = clock?.invoke(presentationTimeUs); val slot = slotClock?.invoke(presentationTimeUs)
                val m = fx.mask?.takeIf { part == MASK }?.let { if (it.animated) (if (img == null && slot == null) it.at(it.keys.first().t) else it.atFor(img, slot)) else it }
                program.setFloatUniform("uMaskOn", if (m != null) 1f else 0f)
                program.setFloatUniform("uShape", (m?.shape ?: 0).toFloat())
                program.setFloatsUniform("uC", floatArrayOf(m?.cx ?: 0.5f, m?.cy ?: 0.5f))
                program.setFloatsUniform("uSize", floatArrayOf(m?.w ?: 1f, m?.h ?: 1f))
                program.setFloatUniform("uFeather", m?.feather ?: 0f)
                program.setFloatUniform("uInvert", if (m?.invert == true) 1f else 0f)
                program.setFloatUniform("uAspect", aspect)
                val cr = fx.crop?.takeIf { part == MASK }?.let { (if (it.animated) (if (img == null && slot == null) it.at(it.keys.first().t) else it.atFor(img, slot)) else it).cropDrawn(aspect) }
                program.setFloatUniform("uCropOn", if (cr != null) 1f else 0f)
                program.setFloatsUniform("uCropC", floatArrayOf(cr?.cx ?: 0.5f, cr?.cy ?: 0.5f))
                program.setFloatsUniform("uCropSize", floatArrayOf(cr?.w ?: 1f, cr?.h ?: 1f))
                program.setFloatUniform("uCropF", cr?.feather ?: 0f)
                program.setFloatUniform("uOut", out.toFloat())
                program.bindAttributesAndUniforms()
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GlUtil.checkGlError()
            } catch (e: Exception) {
                throw VideoFrameProcessingException(e, presentationTimeUs)
            }
        }

        override fun release() {
            super.release()
            try { program.delete() } catch (e: Exception) { throw VideoFrameProcessingException(e) }
        }
    }

    private object Shaders {
        // same math as ChromaKey.apply and LayerMask.coverage (in an export that keeps HDR the key on the image's SDR values:
        // linear BT.2020 → BT.709 (BT.2087's inverse) over the reference white, sRGB's curve – the way back of the titles'
        // KlippSdrOverlay; the spill's change carried back to the linear light)
        const val VERTEX = """#version 300 es
in vec4 aFramePosition;
out vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""
        /** [VERTEX] for a context that only has OpenGL ES 2. */
        const val VERTEX_ES2 = """attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
  gl_Position = aFramePosition;
  vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""
        /** The math both versions share: only what GLSL ES 1.00 and 3.00 have in common (ASCII only, also in the comments). */
        private const val BODY = """uniform float uKeyOn;
uniform vec3 uKey;
uniform float uTol;
uniform float uSoft;
uniform float uSpill;
uniform float uDom;
uniform float uHdrWhite;
uniform float uHlg;
uniform float uCropOn;
uniform vec2 uCropC;
uniform vec2 uCropSize;
uniform float uCropF;
uniform float uMaskOn;
uniform float uShape;
uniform vec2 uC;
uniform vec2 uSize;
uniform float uFeather;
uniform float uInvert;
uniform float uAspect;
uniform float uOut;
vec2 cbcr(vec3 c) { return vec2(-0.1146 * c.r - 0.3854 * c.g + 0.5 * c.b, 0.5 * c.r - 0.4542 * c.g - 0.0458 * c.b); }
const mat3 TO709 = mat3(1.6605, -0.1246, -0.0182, -0.5876, 1.1329, -0.1006, -0.0728, -0.0083, 1.1187);
const mat3 TO2020 = mat3(0.6274, 0.0691, 0.0164, 0.3293, 0.9195, 0.0880, 0.0433, 0.0114, 0.8956);
float oetf(float x) { x = max(x, 0.0); return x <= 0.0031308 ? 12.92 * x : 1.055 * pow(x, 1.0 / 2.4) - 0.055; }
float eotf(float e) { return e <= 0.04045 ? e / 12.92 : pow((e + 0.055) / 1.055, 2.4); }
// HLG signal <-> scene light (BT.2100; as the HDR chain's linear light: SDR white at 75 % = 0.2647)
float hlgLin(float e) { e = max(e, 0.0); return e <= 0.5 ? e * e / 3.0 : (exp((e - 0.55991073) / 0.17883277) + 0.28466892) / 12.0; }
float hlgSig(float x) { x = max(x, 0.0); return x <= 1.0 / 12.0 ? sqrt(3.0 * x) : 0.17883277 * log(12.0 * x - 0.28466892) + 0.55991073; }
void main() {
  vec4 c = source();
  vec3 rgb = c.rgb;
  float a = c.a;
  if (uKeyOn > 0.5) {
    if (uHlg > 0.5) rgb = vec3(hlgLin(rgb.r), hlgLin(rgb.g), hlgLin(rgb.b));
    vec3 s = rgb;
    if (uHdrWhite > 0.0) {
      vec3 l = TO709 * rgb / uHdrWhite;
      s = vec3(oetf(l.r), oetf(l.g), oetf(l.b));
    }
    vec3 s0 = s;
    float d;
    if (uDom < -0.5) {
      // white, gray, black: no hue - the distance in RGB
      d = length(clamp(s, 0.0, 1.0) - uKey);
    } else {
      vec2 k = cbcr(uKey);
      vec2 p = cbcr(s);
      float kk = max(dot(k, k), 0.0025);
      float along = dot(p, k) / kk;
      d = length(p - along * k) / sqrt(kk) / max(along, 0.2) + max(0.0, 0.6 - along);
    }
    a *= smoothstep(uTol, uTol + uSoft + 0.0001, d);
    // the spill (ChromaKey.spillFrom): none, two strong channels (3-5: the weak one + 3), or the strongest one
    if (uDom < -0.5) { }
    else if (uDom > 4.5) s.rg -= max(min(s.r, s.g) - s.b, 0.0) * uSpill;
    else if (uDom > 3.5) s.rb -= max(min(s.r, s.b) - s.g, 0.0) * uSpill;
    else if (uDom > 2.5) s.gb -= max(min(s.g, s.b) - s.r, 0.0) * uSpill;
    else if (uDom > 1.5) s.b = mix(s.b, min(s.b, max(s.r, s.g)), uSpill);
    else if (uDom > 0.5) s.g = mix(s.g, min(s.g, max(s.r, s.b)), uSpill);
    else s.r = mix(s.r, min(s.r, max(s.g, s.b)), uSpill);
    // (not below 0: a bright screen's spill taken out of BT.709 reaches past BT.2020's edge - PQ's curve made that NaN)
    if (uHdrWhite > 0.0) rgb = max(rgb + TO2020 * (vec3(eotf(s.r), eotf(s.g), eotf(s.b)) - vec3(eotf(s0.r), eotf(s0.g), eotf(s0.b))) * uHdrWhite, 0.0);
    else rgb = s;
    if (uHlg > 0.5) rgb = vec3(hlgSig(rgb.r), hlgSig(rgb.g), hlgSig(rgb.b));
  }
  if (uCropOn > 0.5) {
    vec2 q0 = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
    vec2 e0 = vec2((abs(q0.x - uCropC.x) - uCropSize.x * 0.5) * uAspect, abs(q0.y - uCropC.y) - uCropSize.y * 0.5);
    float d0 = length(max(e0, 0.0)) + min(max(e0.x, e0.y), 0.0);
    float f0 = max(uCropF * 0.5, 0.0001);
    a *= 1.0 - smoothstep(-f0, f0, d0);
  }
  if (uMaskOn > 0.5) {
    vec2 q = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
    float dist;
    if (uShape < 0.5) {
      vec2 e = vec2((abs(q.x - uC.x) - uSize.x * 0.5) * uAspect, abs(q.y - uC.y) - uSize.y * 0.5);
      dist = length(max(e, 0.0)) + min(max(e.x, e.y), 0.0);
    } else {
      vec2 dd = (q - uC) / max(uSize * 0.5, vec2(0.0001));
      dist = (length(dd) - 1.0) * min(uSize.x * 0.5 * uAspect, uSize.y * 0.5);
    }
    float f = max(uFeather * 0.5, 0.0001);
    float inside = 1.0 - smoothstep(-f, f, dist);
    if (uInvert > 0.5) inside = 1.0 - inside;
    a *= inside;
  }
  if (uOut > 1.5) outColor = vec4(rgb * a, a);
  else if (uOut > 0.5) outColor = vec4(rgb * a, 1.0);
  else outColor = vec4(rgb, a);
}
"""
        // the picture is the same size in and out, and each pixel is read unfiltered: in sizes that aren't a power of two the
        // coordinate lands a hair beside the pixel's middle, and the linear filter's 8-bit weights then mix in 1/256 of the
        // neighbor – over a hard edge enough for the key's steep opacity to miss ChromaKey.apply by more than 0.01
        const val FRAGMENT = """#version 300 es
precision highp float;
uniform highp sampler2D uTexSampler;
in vec2 vTexSamplingCoord;
out vec4 outColor;
vec4 source() { return texelFetch(uTexSampler, ivec2(vTexSamplingCoord * vec2(textureSize(uTexSampler, 0))), 0); }
""" + BODY
        /** [FRAGMENT] for a context that only has OpenGL ES 2: no texelFetch there, so the pixel is read filtered. */
        const val FRAGMENT_ES2 = """precision highp float;
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
#define outColor gl_FragColor
vec4 source() { return texture2D(uTexSampler, vTexSamplingCoord); }
""" + BODY
    }
}
