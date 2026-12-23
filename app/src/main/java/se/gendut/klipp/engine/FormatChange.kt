package se.gendut.klipp.engine

/**
 * Clip positions when the sequence's frame size changes. The engine keeps a clip's position in sequence pixels and
 * writes the frame's center there when a clip is placed, so a clip placed in 1920×1080 sits at (960, 540) – in a
 * 1080×1920 frame that is 420 px right of and 420 px above the center, and a portrait clip that filled the new frame
 * ended up half outside it. Each position is moved to the same place relative to the frame (the center stays the
 * center); scale is left alone, since 100 % already means "fitted to the frame" whatever its shape.
 */
object FormatChange {
    /**
     * The scale a clip counts as resting at when the frame changes, if it follows the frame at all: 100 % (fitted) or
     * 100 % × [fillRatio] (filling) – of its first scale keyframe, or of its smallest one. null = a size set by hand,
     * left alone. The smallest too, since a zoom out begins large and comes to rest fitted (115 → 100 %): judged by its
     * first keyframe alone it was a size set by hand, and unlike a zoom in it kept its bars in a wider format.
     * [keys]: the clip's scale keyframes in time order (empty: [scale] is its one value).
     */
    fun refitBase(keys: List<Double>, scale: Double, fillRatio: Double): Double? {
        fun follows(v: Double) = kotlin.math.abs(v - 100.0) < 0.5 || kotlin.math.abs(v - 100.0 * fillRatio) < 0.5
        return listOfNotNull(keys.firstOrNull() ?: scale, keys.minOrNull()).firstOrNull { follows(it) }
    }

    /** A clip's new scale: [static] when it has no scale keyframes, else its [keys] (by media time) rewritten. */
    data class ScaleWrite(val clip: Long, val static: Double, val keys: List<Pair<Long, Double>> = emptyList())

    /**
     * The scales a refit writes ([ProjectController]'s refitClips): for a new frame [w1]×[h1] (from [w0]×[h0]) each
     * clip that was fitted or filling ([refitBase]) fills ([fill]) or fits the new frame, every scale keyframe by the
     * same factor. [sizes]: the clips' pictures by item, read beforehand (off the main thread); a title or a clip
     * whose size is unknown is left alone, as is one already at its new scale.
     */
    fun refitWrites(clips: List<ClipSnap>, sizes: Map<Long, Pair<Int, Int>?>, w0: Int, h0: Int, w1: Int, h1: Int, fill: Boolean): List<ScaleWrite> {
        fun fillRatio(item: Long, w: Int, h: Int): Double? {
            val sz = sizes[item] ?: return null
            val fx = w.toDouble() / sz.first; val fy = h.toDouble() / sz.second
            return maxOf(fx, fy) / minOf(fx, fy)
        }
        val out = mutableListOf<ScaleWrite>()
        for (c in clips) {
            if (c.text != null) continue
            // a scale that moves (a zoom preset, keyframes): its first keyframe says whether the clip was fitted or filling,
            // and every keyframe is scaled by the same factor – the movement stays, the picture fills (or fits) the new
            // frame (they were left as they were, so a zoomed clip showed bars at the sides of a wider format)
            val keys = c.kf[KfKeys.SCALE].orEmpty()
            val r0 = fillRatio(c.item, w0, h0) ?: continue
            // (the keyframe the clip rests at: its first, or for a zoom out its smallest – see refitBase)
            val base = refitBase(keys.mapNotNull { it.v.firstOrNull() }, c.scale, r0) ?: continue
            val r1 = fillRatio(c.item, w1, h1) ?: continue
            val ns = if (fill) 100.0 * r1 else 100.0
            if (kotlin.math.abs(ns - base) <= 0.01) continue
            out += ScaleWrite(c.id, ns, keys.map { k -> k.mt to (k.v.firstOrNull() ?: base) * ns / base })
        }
        return out
    }

    /** Text has its own anchor in frame pixels. Like titleSize, the type follows the shorter side. */
    fun title(t: TextSnap, seq: SequenceSnap, w: Int, h: Int): TextSnap {
        val scale = minOf(w, h).toDouble() / minOf(seq.width, seq.height)
        return t.copy(x = t.x?.times(w)?.div(seq.width), y = t.y?.times(h)?.div(seq.height),
            size = (t.size * scale).coerceIn(1.0, se.gendut.klipp.TITLE_SIZE_ENGINE_MAX.toDouble()))
    }

    /** A static position to write, or the keyframes ([KfKeys.POSITION], by media time) to rewrite. */
    data class Move(val clip: Long, val x: Double, val y: Double, val keys: List<Pair<Long, List<Double>>> = emptyList())

    fun moves(seq: SequenceSnap, w: Int, h: Int): List<Move> {
        if (seq.width <= 0 || seq.height <= 0 || (seq.width == w && seq.height == h)) return emptyList()
        val kx = w.toDouble() / seq.width
        val ky = h.toDouble() / seq.height
        return seq.video.flatMap { it.clips }.mapNotNull { c ->
            val keys = c.kf[KfKeys.POSITION].orEmpty()
            if (keys.isNotEmpty()) {
                Move(c.id, (c.x ?: seq.width / 2.0) * kx, (c.y ?: seq.height / 2.0) * ky,
                    keys.filter { it.v.size >= 2 }.map { k -> k.mt to listOf(k.v[0] * kx, k.v[1] * ky) })
            } else if (c.x != null || c.y != null) {
                Move(c.id, (c.x ?: seq.width / 2.0) * kx, (c.y ?: seq.height / 2.0) * ky)
            } else null
        }
    }
}
