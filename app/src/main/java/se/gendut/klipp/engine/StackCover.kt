package se.gendut.klipp.engine

/**
 * What the preview actually has to play (test 589): a picture completely covered by an opaque clip above it is never
 * seen, so it is left out of the video – its sound plays on (sound is built apart from these layers). Where one picture
 * alone is left, it is played by the main player (the bottom layer), whatever track it is on: one decoder, one clock, one
 * scrub – no layer player to keep in step. Layer players remain only where pictures really are mixed: an upper clip
 * with transparency, a blend mode, a key, mask or crop, a turn, a size or place that leaves the frame partly open, a
 * transition, or keyframes that change any of that.
 *
 * Before, every track's clip was decoded and followed the playhead all the time – four 4K files for one visible picture –
 * and a paused stop had to agree between all their players (the picture from before a scrub came back for 2 s when
 * an upper layer's player missed its frame, measured on the vivo).
 *
 * The export is not planned through here: it composes every layer as before (the picture is the same – what is left out
 * is never seen).
 */
object StackCover {
    private const val EPS = 1e-6

    /** What is known of an item's picture: its display size (rotation applied) and whether it may be transparent. */
    data class Picture(val width: Int, val height: Int, val mayHaveAlpha: Boolean = false)

    /**
     * Does [seg] cover the whole [w]×[h] frame, opaque, for all of its length? Not when anything about it can let the
     * picture below through at some moment: a transition or ramp, keyframes other than sound level, transparency, a
     * blend mode, a key/mask/crop or stabilization ([grade] – stabilizing moves the picture and opens its edges), a turn,
     * or a size and place leaving part of the frame open. An unknown picture never covers (what is below is kept).
     */
    fun covers(seg: Seg, w: Int, h: Int, picture: Picture?, grade: ClipGrade?): Boolean {
        if (picture == null || picture.mayHaveAlpha || picture.width <= 0 || picture.height <= 0) return false
        if (seg.dur <= EPS || seg.hasFx || seg.ramp != null) return false
        // a pre-rendered piece: the whole frame, as composed
        val c = seg.clip ?: return seg.src is SegSrc.Media && picture.width == w && picture.height == h
        if (c.text != null) return false
        // a freeze frame: its picture is made in the background, and until it is there playback leaves the segment out
        // (CompositionBuilder) – covering, the clip under it would be gone too: black
        if (seg.src is SegSrc.Still) return false
        if (!Occlusion.stable(seg, seg.start, Math.nextDown(seg.end))) return false
        if (seg.alpha(seg.start) < 1f) return false
        return coversAt(c.at(seg.start), w, h, picture, grade)
    }

    /**
     * Where [seg] covers the whole frame, opaque, for only part of its length (a fade in or out, a zoom that comes to rest):
     * its still stretches – between the keyframes and fades that change the picture – each judged as [covers] judges a
     * whole segment. Such a clip keeps its own player throughout (a change of player in the middle would show); only
     * what is under it is left out meanwhile. So the stretch is taken in at both ends ([IN_S], [OUT_S]): the picture
     * below plays on a moment after it is covered and is running again before it is seen. Shorter ones than [LEAST_S]
     * are left alone (a player stopped and started for nothing).
     */
    internal fun partly(seg: Seg, w: Int, h: Int, picture: Picture?, grade: ClipGrade?): List<ClosedFloatingPointRange<Double>> {
        val c = seg.clip ?: return emptyList()
        if (seg.dur <= EPS || seg.hasFx || seg.src is SegSrc.Still || c.text != null) return emptyList()
        val keys = c.kf.filter { (k, v) -> k != KfKeys.LEVEL && v.size > 1 }
        val ramp = seg.ramp
        if (keys.isEmpty() && ramp == null) return emptyList()
        val at = (keys.values.flatten().map { it.t } + listOfNotNull(ramp?.t0, ramp?.t1))
            .filter { it > seg.start + EPS && it < seg.end - EPS } + listOf(seg.start, seg.end)
        val edges = at.distinct().sorted()
        val still = ArrayList<ClosedFloatingPointRange<Double>>()
        for (k in 0 until edges.size - 1) {
            val a = edges[k]; val b = edges[k + 1]
            if (b - a <= EPS) continue
            val mid = (a + b) / 2
            // (between two keys: only when they hold the very same values – whatever the curve, it is then a line)
            val moves = keys.values.any { v ->
                mid > v.first().t && mid < v.last().t && v.segmentAt(mid).let { i -> i < 0 || v[i].v != v[i + 1].v }
            }
            if (moves || ramp != null && (ramp.at(a) < 1f || ramp.at(b) < 1f || ramp.at(mid) < 1f)) continue
            if (coversAt(c.at(mid), w, h, picture, grade)) still += a..b
        }
        return merge(still).map { it.start + IN_S..it.endInclusive - OUT_S }.filter { it.endInclusive - it.start >= LEAST_S }
    }

    /** The picture below plays this much on under one that covers it only for a while ([partly]) … */
    internal const val IN_S = 0.1
    /** … and is taken up again this long before it can be seen (its decoder has started by then). */
    internal const val OUT_S = 0.5
    private const val LEAST_S = 1.0

    /**
     * Does clip [at] (its values at one moment, see ClipSnap.at) cover the whole [w]×[h] frame, opaque, at that moment?
     * The same rule as [covers] for one moment – the preview's stills (a transition over it is the caller's to rule out).
     */
    fun coversAt(at: ClipSnap, w: Int, h: Int, picture: Picture?, grade: ClipGrade?): Boolean {
        if (picture == null || picture.mayHaveAlpha || picture.width <= 0 || picture.height <= 0) return false
        if (at.text != null || at.hold != null || grade?.stab != null) return false
        val fx = grade?.layer
        if (fx != null && (fx.blend != BlendMode.NORMAL || fx.hasAlpha)) return false
        // exactly opaque and upright (the overlay's tolerances are for a mark that lapses; this leaves a picture out)
        if (at.opacity < 100.0 || at.rotation != 0.0) return false
        return Occlusion.box(w.toDouble(), h.toDouble(), picture.width.toDouble(), picture.height.toDouble(),
            at.scale / 100.0, (at.x ?: w / 2.0) - w / 2.0, (at.y ?: h / 2.0) - h / 2.0, 0.0)
            .contains(Occlusion.Box(0.0, 0.0, w.toDouble(), h.toDouble()), tol = 0.0)
    }

    /**
     * May [seg] be played by the main player instead of its own layer player – nothing below it to mix with? Its own
     * effects then draw over black, as a bottom clip's do (motion, keys, masks). Not a blend mode (multiply over black is
     * black; over a layer's empty frame it was the clip), transparency (as the cuts' joining before it), a transition's
     * pairing, or a pre-rendered piece (already the bottom's).
     */
    fun liftable(seg: Seg, grade: ClipGrade?, isChunk: (Long) -> Boolean): Boolean {
        val c = seg.clip
        if (c?.text != null || seg.hasFx || seg.ramp != null || c?.hasOpacity == true || isChunk(seg.src.item)) return false
        val blend = grade?.layer?.blend
        return blend == null || blend == BlendMode.NORMAL
    }

    /**
     * In an upper layer: each piece that begins mid-clip ([Seg.cut] – [flatten] made it, or a pre-rendered piece ended there,
     * see RenderCache.substituteReady) begins inside the slot before, its in point along with it – the same point as [RenderCache.pinAfter], with the layer's gap before it
     * (never into the piece before it, never before the file's start).
     */
    private fun pinReturns(segs: List<Seg>, fps: Double, fpsOf: (Long) -> Double): MutableList<Seg> {
        val out = segs.toMutableList()
        if (fps <= 0.0) return out
        val g = FrameGrid(fps)
        for (i in out.indices) {
            val s = out[i]
            if (!s.cut) continue
            val src = s.src as? SegSrc.Media ?: continue
            if (src.speed <= 1e-6) continue
            val k = g.slotAtOrAfter(Math.round(s.start * 1e6) - FrameGrid.LEAD_US)
            val held = RenderCache.heldStart(s, k, g, fpsOf(s.src.item))
            val from = held ?: ((g.timeOf(k - 1) + FrameGrid.LEAD_US + g.tolUs + 2) / 1e6)
            val shift = s.start - from
            val prevEnd = out.getOrNull(i - 1)?.end ?: Double.NEGATIVE_INFINITY
            if (shift <= 1e-6 || from < prevEnd + 1e-6 || src.srcIn - shift * src.speed < -1e-9) continue
            out[i] = s.copy(start = from, dur = s.dur + shift, cut = held == null, src = src.copy(srcIn = src.srcIn - shift * src.speed))
        }
        return out
    }

    /** [plan]'s layers and segments in short (a rebuild key: which player plays which piece of which file). */
    fun shape(plan: LayerPlan?): String = plan?.layers?.joinToString("|") { l ->
        l.segs.joinToString(",") { s -> "${s.src.item}@${Math.round(s.start * 1e6)}+${Math.round(s.dur * 1e6)}" }
    } ?: "-"

    /** The piece of [seg] from [a] to [b] (timeline seconds, inside it): its source moved along; mid-clip = a cut. */
    internal fun piece(seg: Seg, a: Double, b: Double): Seg {
        if (a <= seg.start + EPS && b >= seg.end - EPS) return seg
        val src = when (val s = seg.src) {
            is SegSrc.Media -> s.copy(srcIn = s.srcIn + (a - seg.start) * s.speed)
            is SegSrc.Still -> s
        }
        return seg.copy(start = a, dur = b - a, src = src, cut = seg.cut || a > seg.start + EPS)
    }

    /** [seg] without the times in [gaps] (sorted, merged): its pieces outside them. */
    internal fun without(seg: Seg, gaps: List<ClosedFloatingPointRange<Double>>): List<Seg> {
        val out = ArrayList<Seg>()
        var from = seg.start
        for (g in gaps) {
            if (g.endInclusive <= from + EPS) continue
            if (g.start >= seg.end - EPS) break
            if (g.start > from + EPS) out += piece(seg, from, g.start)
            from = maxOf(from, g.endInclusive)
            if (from >= seg.end - EPS) break
        }
        if (from < seg.end - EPS) out += piece(seg, from, seg.end)
        return out
    }

    /** Times as sorted, merged ranges. */
    internal fun merge(r: List<ClosedFloatingPointRange<Double>>): List<ClosedFloatingPointRange<Double>> {
        val out = ArrayList<ClosedFloatingPointRange<Double>>()
        for (x in r.sortedBy { it.start }) {
            val last = out.lastOrNull()
            if (last != null && x.start <= last.endInclusive + EPS) out[out.size - 1] = last.start..maxOf(last.endInclusive, x.endInclusive)
            else out += x
        }
        return out
    }

    /**
     * [plan] as the preview plays it: covered pictures left out, pictures alone moved to the bottom layer (the main
     * player), upper layers left with nothing dropped. [pictureOf]: an item's shape (null = not known yet); [gradeOf]: a
     * clip's grade (its key/mask/crop/blend, stabilization). A plan where nothing is covered or alone comes back as it is.
     */
    fun flatten(plan: LayerPlan, fps: Double, pictureOf: (Long) -> Picture?, gradeOf: (Long) -> ClipGrade?,
                isChunk: (Long) -> Boolean = { false },
                /** Leave out what is covered only for a while too ([partly])? Not where upper layers may wait unseen. */
                partial: Boolean = true,
                /** An item's frame rate, 0 = not known (see [RenderCache.heldStart]). */
                fpsOf: (Long) -> Double = { 0.0 }): LayerPlan {
        // (one layer: nothing to flatten, but its first frames after a pre-rendered piece are still pinned below)
        if (plan.layers.isEmpty()) return plan
        val w = plan.width; val h = plan.height
        fun gradeOf(s: Seg) = s.clip?.let { gradeOf(it.id) }
        // top first: each layer without what the layers above cover
        val kept = ArrayList<MutableList<Seg>>()
        var covered = emptyList<ClosedFloatingPointRange<Double>>()
        // the pieces that cover: once nothing under them is left they always go down – kept up (an opacity keyframe channel
        // at 100 %, which liftable refuses) the bottom layer would be left empty and the main player without video
        val coverers = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Seg, Boolean>())
        var some = false
        for (layer in plan.layers) {
            val segs = ArrayList<Seg>()
            for (s in layer.segs) segs += if (covered.isEmpty()) listOf(s) else without(s, covered)
            kept += segs
            val mine = segs.filter { s -> covers(s, w, h, pictureOf(s.src.item), gradeOf(s)) }
            coverers.addAll(mine)
            val whiles = if (!partial) emptyList() else segs.filter { it !in coverers }.flatMap { s -> partly(s, w, h, pictureOf(s.src.item), gradeOf(s)) }
            some = some || whiles.isNotEmpty()
            if (mine.isNotEmpty() || whiles.isNotEmpty()) covered = merge(covered + mine.map { it.start..it.end } + whiles)
        }
        // bottom up: an upper piece with nothing under it (in every layer below) goes down to the bottom layer
        val bottom = kept.last()
        val below = ArrayList<ClosedFloatingPointRange<Double>>()
        below += bottom.map { it.start..it.end }
        for (i in kept.size - 2 downTo 0) {
            val segs = kept[i]
            val stay = ArrayList<Seg>()
            val belowNow = merge(below)
            for (s in segs) {
                val free = belowNow.none { r -> r.start < s.end - EPS && r.endInclusive > s.start + EPS }
                if (free && (s in coverers || liftable(s, gradeOf(s), isChunk))) bottom += s else stay += s
            }
            kept[i] = stay
            below += segs.map { it.start..it.end }
        }
        // (the main player with nothing at all to play, its only picture seen never: the clock is its – what is covered for a
        // while is kept then)
        if (bottom.isEmpty() && some) return flatten(plan, fps, pictureOf, gradeOf, isChunk, partial = false, fpsOf = fpsOf)
        bottom.sortBy { it.start }
        val upper = plan.layers.indices.toList().dropLast(1).filter { kept[it].isNotEmpty() }
        // the bottom's first frames, decided here once the bottom is known: a clip taken up again mid-way where a picture
        // ends (a pre-rendered piece, or the clip that covered it) shows the export's frame for that slot (see pinAfter).
        // After a piece only once the layers are flattened: pinned before, the clip under a covering one was pinned
        // there and the covering one, moved down after the piece, was not
        val original = plan.layers.flatMap { it.segs }.let { l -> java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Seg, Boolean>()).also { it.addAll(l) } }
        val base = RenderCache.pinAfter(bottom, fps, { fpsOf(it.src.item) }) { piece, next ->
            (isChunk(piece.src.item) && !isChunk(next.src.item)) || (next !in original && next.cut)
        }
        // an upper layer taken up again mid-clip (it was covered, or a pre-rendered piece ended): begun inside the slot before,
        // as the bottom's are – with a gap before it, nothing to shorten. Its first slot's source frame can lie before the
        // slot (a 24 fps picture in picture on 25 fps: 10 ms); begun at the slot, the item never held it and the layer
        // came back a frame late
        for (i in upper) kept[i] = pinReturns(kept[i], fps, fpsOf)
        val changed = upper.size != plan.layers.size - 1 || plan.layers.indices.any { i -> kept[i] != plan.layers[i].segs } ||
            base != plan.layers.last().segs
        if (!changed) return plan
        val layers = upper.map { plan.layers[it].copy(segs = kept[it].toList()) } + plan.layers.last().copy(segs = base)
        return plan.copy(layers = layers, blackFades = if (layers.size == 1) Ramp.ofSegs(base) else plan.blackFades)
    }
}
