package se.gendut.klipp.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoCompositorSettings
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.StaticOverlaySettings

/*
 * How the program image is built (0.8):
 *
 *  - Image layers = video tracks with real video clips (V3 → V2 → V1, top first), plus a separate layer for
 *    cross dissolves above the track they belong to. Media3's multi-layer compositor is used only when there
 *    is more than one layer; otherwise everything goes through the ordinary simple path.
 *  - Titles and captions are placed on top of the whole image as an overlay effect on the composition, so they
 *    also work on the simple path.
 *  - Everything time-dependent is "fail-open": if the timestamps cannot be interpreted the image still shows
 *    instead of going black.
 */

/** The image layers, top first (Media3's compositor draws index 0 last, i.e. on top, and lets it drive the time). */
data class LayerPlan(
    val width: Int,
    val height: Int,
    val total: Double,
    val layers: List<Layer>,
    /** Titles and captions as overlays (drawn on top of everything). */
    val overlays: List<OverlayItem> = emptyList(),
    /** Fades to/from black for V1 when the simple path is used. */
    val blackFades: List<Ramp> = emptyList(),
    /**
     * Where the plan starts on the timeline (a part of it, see [LayerPlanner.slice]: composition time 0 = [origin], the
     * times in the segments are the timeline's). [total] = where it ends.
     */
    val origin: Double = 0.0,
    /** Pre-rendered parts ([RenderCache]): there the image already has its fades (BlackFade skips them). */
    val rendered: List<ClosedFloatingPointRange<Double>> = emptyList(),
    /** Test builds' prototype: what the plan was made under ([TimeMap.decide]; off = the code paths of before). */
    val timeMap: TimeMap.Decision = TimeMap.Decision.OFF,
) {
    /** The composition's length (s). */
    val length get() = total - origin
    /** The multi-layer compositor is only needed when images actually stack on each other. */
    val needsCompositor: Boolean get() = layers.size > 1
}

/** One layer = one Media3 sequence. */
data class Layer(val name: String, val segs: List<Seg>) {
    internal companion object {
        /** Half a µs: times are whole µs, segment edges doubles. */
        const val EDGE = 5e-7
    }

    /**
     * Binary search for the segment visible at [t] seconds. The edges to the µs ([EDGE]): a segment's end is start + dur
     * in floating point (1.36 + 2.0 = 3.3600000000000003), and a frame on the slot at its end (an upper layer's frames go
     * on every slot in the export) counted as inside – the layer showed one slot too long.
     */
    fun at(t: Double): Seg? {
        var lo = 0; var hi = segs.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val s = segs[mid]
            when {
                t < s.start - EDGE -> hi = mid - 1
                t >= s.end - EDGE -> lo = mid + 1
                else -> return s
            }
        }
        return null
    }
}

sealed interface SegSrc {
    val item: Long
    /** A piece of a media file: source time and speed. */
    data class Media(override val item: Long, val srcIn: Double, val speed: Double) : SegSrc
    /** Freeze frame: the frame at source time [sec] for the whole segment, chosen as [pick] says ([HoldPick]). */
    data class Still(override val item: Long, val sec: Double, val pick: HoldPick = HoldPick.From) : SegSrc
}

/** The piece of clip [c] starting [offset] s after the clip's start (negative: before, for a transition). */
fun srcOf(c: ClipSnap, offset: Double = 0.0): SegSrc =
    c.hold?.let { SegSrc.Still(c.item, it) } ?: SegSrc.Media(c.item, (c.sourceIn + offset * c.speed).coerceAtLeast(0.0), c.speed)

sealed interface Overlay {
    data class Title(val t: TextSnap) : Overlay
    /** [word]: the index of the word being spoken (among the text's words), -1 = none marked. */
    /** [shift]: moved up (−) or down, a fraction of the frame's height, clear of another track's caption (CaptionStack). */
    data class Caption(val text: String, val style: CaptionStyle = CaptionStyle(), val word: Int = -1, val shift: Float = 0f) : Overlay
}

/** Linear opacity ramp (transition): from [a0] at [t0] to [a1] at [t1]. */
data class Ramp(val t0: Double, val t1: Double, val a0: Float, val a1: Float) {
    fun at(t: Double): Float {
        if (t1 <= t0) return a1
        val k = ((t - t0) / (t1 - t0)).coerceIn(0.0, 1.0).toFloat()
        return a0 + (a1 - a0) * k
    }
    fun covers(t: Double) = t >= t0 && t < t1

    companion object {
        /**
         * The fades to black of a layer played alone (BlackFade, over the whole picture): each segment's fade within its
         * own times only. A clip's fade taken whole darkened whatever plays in its place: under a full-frame clip moved
         * down beside it (StackCover) a fade 0–4 s on V1 with V2 over 1–3 s darkened V2 too.
         */
        fun ofSegs(segs: List<Seg>): List<Ramp> = segs.mapNotNull { s ->
            val r = s.ramp ?: return@mapNotNull null
            val a = maxOf(r.t0, s.start)
            val b = minOf(r.t1, s.end)
            if (b - a <= 1e-9) null else if (a == r.t0 && b == r.t1) r else Ramp(a, b, r.at(a), r.at(b))
        }.distinct()
    }
}

/**
 * A segment in a layer. [fx] = the transition's role for the whole segment (the overlap layer's segments, the freeze
 * frames); [windows] = transitions that only apply within their own times (t0–t1) – the clips in the track are not split
 * at the transition's edges, since every new segment makes the player restart in the file (decode from the nearest
 * keyframe), which hitched at every transition.
 */
data class Seg(
    val start: Double, val dur: Double, val src: SegSrc, val clip: ClipSnap?, val ramp: Ramp? = null, val fx: SegFx? = null,
    val windows: List<SegFx> = emptyList(),
    /**
     * The segment begins at a cut, not at its clip's own start (a live clip moved into a pre-rendered piece's last slot,
     * RenderCache.liveAfterChunks): its first frame isn't pinned to its first slot (SourceSampler).
     */
    val cut: Boolean = false,
    /**
     * The upper picture of a cross dissolve with nothing on the tracks below: its empty parts (the bars beside a portrait
     * clip) are black, not see-through ([FlattenBlack]). Seen through, the clip under it stood there at full strength
     * while the rest was dissolved: a dissolve between a portrait and a landscape clip jumped in brightness half way,
     * where the two change places (the trial's film editor, preview and export).
     */
    val flat: Boolean = false,
) {
    val end get() = start + dur
    /** The transition's geometry at timeline time [t] (null = no transition). */
    fun geomAt(t: Double): Geom? = windows.firstOrNull { t >= it.t0 - 1e-6 && t <= it.t1 + 1e-6 }?.at(t) ?: fx?.at(t)
    val hasFx get() = fx != null || windows.isNotEmpty()
    fun alpha(t: Double): Float = ((clip?.at(t)?.opacity ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f) * (ramp?.at(t) ?: 1f)

    /**
     * The second in the file shown at timeline time [t] – the one mapping the preview's layers and the export share
     * (a freeze frame shows its frame throughout; outside the segment: null).
     */
    fun sourceAt(t: Double): Double? = when (val s = src) {
        is SegSrc.Still -> s.sec
        // (the same bounds as Layer.at: a segment found there always has a source time)
        is SegSrc.Media -> if (t < start || t >= end) null else s.srcIn + (t - start) * s.speed
    }
}

/**
 * A title or caption on the timeline. [shownFrom]–[shownTo] = when it is drawn: wider than the clip when it dissolves
 * into the next title (the outgoing one lasts to the transition's end, the incoming one begins at its start).
 */
data class OverlayItem(
    val start: Double, val end: Double, val overlay: Overlay, val clip: ClipSnap? = null, val fadeIn: Ramp? = null, val fadeOut: Ramp? = null,
    val shownFrom: Double = start, val shownTo: Double = end,
    /** What the title follows, when it is not the open project's (an export's own, see ProjectSide). */
    val follow: TitleFollow.Data? = null,
) {
    companion object {
        /** How far before a frame's time a time still means that frame (s): far less than a frame at any rate. */
        const val MARGIN = 5e-4
    }

    /** Drawn at [t]? [margin]: the preview's Float playhead, or a time in whole microseconds, lands a hair before a frame's time. */
    fun shows(t: Double, margin: Double = 0.0) = t >= shownFrom - margin && t < shownTo - margin
    fun alpha(t: Double): Float {
        var a = ((clip?.at(t)?.opacity ?: 100.0) / 100.0).toFloat().coerceIn(0f, 1f)
        fadeIn?.let { if (t < it.t1) a *= it.at(t) }
        fadeOut?.let { if (t >= it.t0) a *= it.at(t) }
        return a
    }
}

/** Whether [seg] is drawn on black ([Seg.flat]) – not one that is blended with what lies below in another way. */
internal fun flattens(seg: Seg, blendOf: (Long) -> BlendMode): Boolean =
    seg.flat && (seg.clip?.let { blendOf(it.id) } ?: BlendMode.NORMAL) == BlendMode.NORMAL

object LayerPlanner {
    private const val EPS = 1e-6

    /** A picture of a cross dissolve in the layer above its track: it comes or goes with a ramp over the other clip. */
    private fun isDissolve(s: Seg) = s.ramp != null && !s.hasFx

    /** How many plans have been made (tests: playback's update plans each thing once, see PlaybackPlans). */
    @androidx.annotation.VisibleForTesting
    internal val planCalls = java.util.concurrent.atomic.AtomicInteger()

    /**
     * @param transitions draw the transitions between two clips (export, pre-render). Playback passes false: there a
     * transition is a plain cut until its pre-rendered file is ready ([RenderCache.playPlan]) – the preview never composes a
     * transition live from several players (they drifted apart with heavy files: the transition showed twice, and a
     * freeze frame's mirrored continuation was seen). Fades to and from black stay: one player draws them alone.
     */
    fun plan(s: Snapshot, transitions: Boolean = true,
             /** The transitions' motion blur (from, to → amount): the open project's unless given (see ProjectSide). */
             blur: (Long?, Long?) -> Float = TransitionLooks::blurOf,
             /**
              * The items' original files, for the test builds' prototype's decision (TimeMap.decide: its freeze frames'
              * readiness); null: a timeline with a freeze frame is then not in its scope.
              */
             uriOf: ((Long) -> android.net.Uri?)? = null,
             mediaDur: (Long) -> Double?): LayerPlan? {
        planCalls.incrementAndGet()
        val sp = s.playable()
        val q = sp.sequence ?: return null
        val layers = ArrayList<Layer>()
        val overlays = ArrayList<OverlayItem>()
        // tracks top to bottom (… V3, V2, V1): all of them – the preview keeps its live players to the overlaps it can carry (RenderCache.liveLanes)
        for (t in q.video.reversed()) {
            if (!t.enabled) continue // hidden track (eye off)
            val clips = t.clips.sortedBy { it.start }
            val byId = clips.associateBy { it.id }
            val base = ArrayList<Seg>()
            val over = ArrayList<Seg>()
            for (c in clips) {
                val fadeIn = t.transitions.firstOrNull { it.to == c.id && it.from == null }
                val fadeOut = t.transitions.firstOrNull { it.from == c.id && it.to == null }
                if (c.text != null) {
                    overlays += titleItem(c, t, byId, fadeIn, fadeOut)
                    continue
                }
                val src = srcOf(c)
                if (fadeIn == null && fadeOut == null) {
                    base += Seg(c.start, c.duration, src, c)
                    continue
                }
                // dip to white: a color tint (fx) instead of opacity toward black
                // (the cinema fade – DIP_BLACK as a fade – goes the same way, as an fx)
                // (and so do the moves on one edge: whip, push, zoom … – with their direction and motion blur)
                fun fxFade(x: TransitionSnap) = TransitionType.of(x.effect) != TransitionType.CROSS
                fun fadeFx(x: TransitionSnap, incoming: Boolean) = TransitionType.of(x.effect).let { type ->
                    SegFx(type, incoming, false, x.start, x.end, if (incoming) x.start else x.end, type.directional && x.reverse,
                        if (type.blurs) blur(x.from, x.to) else 1f, fade = true)
                }
                val whiteIn = fadeIn?.takeIf { fxFade(it) }
                val whiteOut = fadeOut?.takeIf { fxFade(it) }
                // split the clip into segments so that each has at most one ramp
                var cur = c.start
                val cuts = sortedSetOf(c.start, c.end)
                fadeIn?.let { cuts += it.end.coerceIn(c.start, c.end) }
                fadeOut?.let { cuts += it.start.coerceIn(c.start, c.end) }
                for (edge in cuts.drop(1)) {
                    if (edge - cur > EPS) {
                        val inFade = fadeIn != null && cur < fadeIn.end - EPS
                        val outFade = !inFade && fadeOut != null && cur >= fadeOut.start - EPS
                        val ramp = when {
                            inFade && whiteIn == null -> Ramp(fadeIn.start, fadeIn.end, 0f, 1f)
                            outFade && whiteOut == null -> Ramp(fadeOut.start, fadeOut.end, 1f, 0f)
                            else -> null
                        }
                        val fx = when {
                            inFade && whiteIn != null -> fadeFx(whiteIn, true)
                            outFade && whiteOut != null -> fadeFx(whiteOut, false)
                            else -> null
                        }
                        base += Seg(cur, edge - cur, shift(src, cur - c.start), c, ramp, fx)
                    }
                    cur = edge
                }
            }
            // cross dissolve: the incoming clip's start before the clip and the outgoing clip's end after,
            // in a separate layer above the track with opacity following the transition
            for (x in if (transitions) t.transitions.sortedBy { it.start } else emptyList()) {
                val from = x.from?.let { byId[it] }?.takeIf { it.text == null } ?: continue
                val to = x.to?.let { byId[it] }?.takeIf { it.text == null } ?: continue
                val cut = to.start
                if (x.duration <= EPS) continue
                val type = TransitionType.of(x.effect)
                fun fx(incoming: Boolean, isOver: Boolean) = if (type == TransitionType.CROSS) null else SegFx(type, incoming, isOver, x.start, x.end, cut, x.reverse, blur(x.from, x.to))
                val showOver = fx(true, true)?.visible ?: true
                fun ramp(incoming: Boolean) = if (type != TransitionType.CROSS) null else if (incoming) Ramp(x.start, x.end, 0f, 1f) else Ramp(x.start, x.end, 1f, 0f)
                // a freeze frame lies in the track for the whole transition and the moving clip above: Media3's compositor
                // gets an image in an upper layer with the content of a later frame (two ahead) – in the track it is correct
                val stillBelow = when {
                    !showOver -> null
                    from.hold != null && to.hold == null -> from
                    to.hold != null && from.hold == null -> to
                    else -> null
                }
                if (stillBelow != null) {
                    val incomingTop = stillBelow === from
                    val moving = if (incomingTop) to else from
                    val offset = if (incomingTop) -(cut - x.start) else from.duration - (cut - x.start)
                    over += handleSegs(moving, x.start, x.end - x.start, offset, mediaDur, ramp(incomingTop), fx(incomingTop, true))
                }
                // the padding where a file runs out (freeze frames): in the track, and the track's own clip above right there –
                // a still in an upper layer makes Media3's compositor compute the image position two frames off (see above)
                val swaps = ArrayList<Seg>()
                if (stillBelow == null) {
                    // the incoming clip's start before the edit point and the outgoing clip's end after: the material
                    // outside the clip in the file; where the file runs out (the clip starts at the file's start or ends at
                    // its end) a freeze frame of the first or last frame respectively for the rest, as in other editing programs
                    val handles = ArrayList<Seg>()
                    if (showOver && cut - x.start > EPS) {
                        handles += handleSegs(to, x.start, cut - x.start, -(cut - x.start), mediaDur, ramp(true), fx(true, true))
                    }
                    if (showOver && x.end - cut > EPS) {
                        handles += handleSegs(from, cut, x.end - cut, from.duration, mediaDur, ramp(false), fx(false, true))
                    }
                    for (h in handles) {
                        if (h.src !is SegSrc.Still || h.clip?.hold != null) { over += h; continue }
                        swaps += h
                        // above: the track's own clip (before the edit point the outgoing one, after it the incoming one) with its role
                        val own = if (h.start < cut - EPS) from else to
                        val ownIn = own === to
                        over += Seg(h.start, h.dur, srcOf(own, h.start - own.start), own, ramp(ownIn), fx(ownIn, true))
                    }
                }
                // the track's own segments during the transition (push, slide, zoom, dip through a color): a time window with
                // its role on the segment, which is not split. Only where another image takes the clip's place (the freeze
                // frame for the whole transition, the padding where a file runs out) is the segment split – there it is a
                // different file anyway
                if (type != TransitionType.CROSS || stillBelow != null || swaps.isNotEmpty()) {
                    // (from, to, image that replaces the clip there)
                    val repl = ArrayList<Triple<Double, Double, Seg>>()
                    if (stillBelow != null) repl += Triple(x.start, x.end, Seg(x.start, x.duration, srcOf(stillBelow), stillBelow))
                    for (w in swaps) repl += Triple(w.start, w.end, w)
                    val pieces = ArrayList<Seg>()
                    for (sg in base) {
                        val incoming = when (sg.clip?.id) { from.id -> false; to.id -> true; else -> null }
                        val inWin = incoming != null && sg.end > x.start + EPS && sg.start < x.end - EPS
                        if (!inWin) { pieces += sg; continue }
                        val win = fx(incoming, false)
                        val e = sortedSetOf(sg.start, sg.end)
                        for ((r0, r1, _) in repl) { e += r0.coerceIn(sg.start, sg.end); e += r1.coerceIn(sg.start, sg.end) }
                        val edges = e.toList()
                        for (k in 0 until edges.size - 1) {
                            val a = edges[k]; val b = edges[k + 1]
                            if (b - a <= EPS) continue
                            val r = repl.firstOrNull { a >= it.first - EPS && b <= it.second + EPS }?.third
                            pieces += if (r != null) Seg(a, b - a, r.src, r.clip, null, fx(r.clip?.id == to.id, false))
                            else Seg(a, b - a, shift(sg.src, a - sg.start), sg.clip, sg.ramp, sg.fx, sg.windows + listOfNotNull(win))
                        }
                    }
                    base.clear(); base += pieces
                }
            }
            if (over.isNotEmpty()) layers += Layer("${t.name} transitions", nonOverlapping(over.sortedBy { it.start }))
            if (base.isNotEmpty()) layers += Layer(t.name, base)
        }
        // captions of several tracks at the same time and place: stacked, not on each other
        val shifts = CaptionStack.shifts(q.captions, q.captionTracks, q.width, q.height)
        for (c in q.captions.sortedBy { it.start }) {
            val style = q.captionTracks.firstOrNull { it.id == c.track }?.style ?: CaptionStyle()
            if (c.duration <= EPS || c.text.isBlank()) continue
            val sh = shifts[c.id] ?: 0f
            if (style.wordColor == null) overlays += OverlayItem(c.start, c.end, Overlay.Caption(c.text, style, shift = sh))
            else for (s in CaptionWords.steps(c.text, c.start, c.end, q.wordsFor(c), style.wordCount)) {
                if (s.end - s.start > EPS) overlays += OverlayItem(s.start, s.end, Overlay.Caption(s.text, style, s.word, sh))
            }
        }
        if (layers.isEmpty() && overlays.isEmpty()) return null
        // (test builds' prototype, off by default: the plan's decision – every path that plans the snapshot gets the same)
        val timeMap = TimeMap.decide(sp, layers.size, uriOf)
        // the freeze-frame clips' frames: chosen as playback shows them where the clip moved through (HoldPicks – the same
        // function the freeze frames' list uses, FrameHolds.holdsOf); with the prototype, on Media3's own speed
        val picks = HashMap<Long, HoldPick>()
        for (t in q.video) for (c in t.clips) if (c.hold != null) picks[c.id] = HoldPicks.forClip(s.fps, t.clips, c, timeMap.prototype)
        val picked = if (picks.isEmpty()) layers else layers.map { l ->
            l.copy(segs = l.segs.map { sg ->
                val st = sg.src as? SegSrc.Still
                val pick = sg.clip?.takeIf { st != null && it.hold != null }?.let { picks[it.id] }
                if (st != null && pick != null) sg.copy(src = st.copy(pick = pick)) else sg
            })
        }
        val flattened = picked.mapIndexed { i, l ->
            // (a "transitions" layer lies right above its track: what counts is under that)
            if (!l.name.endsWith(" transitions") || l.segs.none { isDissolve(it) }) l else l.copy(segs = l.segs.map { sg ->
                if (isDissolve(sg) && picked.drop(i + 2).none { b -> b.segs.any { it.start < sg.end - EPS && it.end > sg.start + EPS } }) sg.copy(flat = true) else sg })
        }
        // simple path: fades to black are done as an effect on the whole image
        val fades = if (picked.size == 1) picked[0].segs.mapNotNull { it.ramp }.distinct() else emptyList()
        return LayerPlan(q.width.coerceAtLeast(2), q.height.coerceAtLeast(2), q.duration, flattened, overlays.sortedBy { it.start }, fades, timeMap = timeMap)
    }

    /**
     * Title [c] with its fades: to/from nothing a fade, and between two titles a dissolve – the outgoing title is drawn on
     * to the transition's end fading out, the incoming one from its start fading in (a dip: out to the edit point, then in).
     */
    internal fun titleItem(c: ClipSnap, t: TrackSnap, byId: Map<Long, ClipSnap>, fadeIn: TransitionSnap?, fadeOut: TransitionSnap?): OverlayItem {
        fun title(id: Long?) = id?.let { byId[it] }?.takeIf { it.text != null }
        val xin = t.transitions.firstOrNull { it.to == c.id && title(it.from) != null && it.duration > EPS }
        val xout = t.transitions.firstOrNull { it.from == c.id && title(it.to) != null && it.duration > EPS }
        fun dip(x: TransitionSnap) = TransitionType.of(x.effect).let { it == TransitionType.DIP_BLACK || it == TransitionType.DIP_WHITE }
        val inRamp = fadeIn?.let { Ramp(it.start, it.end, 0f, 1f) }
            ?: xin?.let { x -> if (dip(x)) Ramp(c.start, x.end, 0f, 1f) else Ramp(x.start, x.end, 0f, 1f) }
        val outRamp = fadeOut?.let { Ramp(it.start, it.end, 1f, 0f) }
            ?: xout?.let { x -> if (dip(x)) Ramp(x.start, c.end, 1f, 0f) else Ramp(x.start, x.end, 1f, 0f) }
        val from = xin?.takeIf { !dip(it) }?.start?.coerceAtMost(c.start) ?: c.start
        val to = xout?.takeIf { !dip(it) }?.end?.coerceAtLeast(c.end) ?: c.end
        return OverlayItem(c.start, c.end, Overlay.Title(c.text!!), c, inRamp, outRamp, from, to)
    }

    /**
     * The plan's part [a]–[b] (timeline seconds): the segments cut at the edges, without titles and captions (the app draws
     * them during playback). The times are still the timeline's; the composition starts at [a] ([LayerPlan.origin]).
     */
    fun slice(plan: LayerPlan, a: Double, b: Double): LayerPlan {
        val layers = plan.layers.mapNotNull { l ->
            val segs = l.segs.mapNotNull { sg ->
                val s0 = maxOf(sg.start, a); val s1 = minOf(sg.end, b)
                if (s1 - s0 <= EPS) null else sg.copy(start = s0, dur = s1 - s0, src = shift(sg.src, s0 - sg.start))
            }
            if (segs.isEmpty()) null else l.copy(segs = segs)
        }
        val fades = if (layers.size == 1) layers[0].segs.mapNotNull { it.ramp }.distinct() else emptyList()
        return plan.copy(layers = layers, overlays = emptyList(), blackFades = fades, origin = a, total = b, rendered = emptyList())
    }

    /**
     * Clip [c] during a transition outside its own edges: the segment [start]–[start]+[len] on the timeline, starting
     * [offset] s after the clip's start (negative = before). Real frames as far as the file reaches ([mediaDur]); before the
     * file's start the first frame holds still and after its end the last one (a freeze frame). A freeze frame in the
     * timeline: the whole segment.
     */
    internal fun handleSegs(c: ClipSnap, start: Double, len: Double, offset: Double, mediaDur: (Long) -> Double?, ramp: Ramp?, fx: SegFx?): List<Seg> {
        if (len <= EPS) return emptyList()
        if (c.hold != null) return listOf(Seg(start, len, SegSrc.Still(c.item, c.hold), c, ramp, fx))
        val sp = kotlin.math.abs(c.speed).takeIf { it > 1e-9 } ?: 1.0
        val s0 = c.sourceIn + offset * sp
        val s1 = s0 + len * sp
        val md = mediaDur(c.item)?.takeIf { it > 0 }
        val a = s0.coerceAtLeast(0.0)
        val b = if (md != null) s1.coerceAtMost(md) else s1
        val out = ArrayList<Seg>()
        // before the file's start: the first frame
        val tA = start + (a - s0) / sp
        if (tA - start > EPS) out += Seg(start, (tA - start).coerceAtMost(len), SegSrc.Still(c.item, 0.0, HoldPick.From), c, ramp, fx)
        if (b - a > EPS) out += Seg(tA, (b - a) / sp, SegSrc.Media(c.item, a, c.speed), c, ramp, fx)
        // after the file's end: the last frame (just before the end – there is no frame there)
        if (md != null && s1 > md + EPS) {
            val tB = maxOf(start + (md - s0) / sp, start)
            if (start + len - tB > EPS) out += Seg(tB, start + len - tB, SegSrc.Still(c.item, (md - LAST_FRAME).coerceAtLeast(0.0), HoldPick.Last), c, ramp, fx)
        }
        return out
    }

    /** How far before the file's end the last frame is taken (nearest frame, see FrameHolds). */
    private const val LAST_FRAME = 0.001

    /** The freeze frames the plan needs (freeze frames and the transitions' padding where the file runs out): (media item, source time). */
    fun stillsOf(plan: LayerPlan?): List<Pair<Long, Double>> = stillSrcsOf(plan).map { it.item to it.sec }.distinct()

    /** [stillsOf] with how each frame is chosen. */
    fun stillSrcsOf(plan: LayerPlan?): List<SegSrc.Still> =
        plan?.layers.orEmpty().flatMap { l -> l.segs.mapNotNull { it.src as? SegSrc.Still } }.distinct()

    private fun shift(src: SegSrc, by: Double): SegSrc = when (src) {
        is SegSrc.Media -> src.copy(srcIn = src.srcIn + by * src.speed)
        is SegSrc.Still -> src
    }

    /** A sequence cannot overlap: shorten a segment that runs into the next. */
    private fun nonOverlapping(segs: List<Seg>): List<Seg> {
        val out = ArrayList<Seg>()
        for (s in segs) {
            val prevEnd = out.lastOrNull()?.end ?: 0.0
            if (s.start < prevEnd - EPS) {
                val cut = prevEnd - s.start
                if (s.dur - cut > EPS) out += s.copy(start = prevEnd, dur = s.dur - cut, src = shift(s.src, cut))
            } else out += s
        }
        return out
    }
}

/**
 * Interprets frame timestamps as composition time in seconds. Media3 sends composition time, but an offset
 * can occur (e.g. 10^12 µs). During playback and on every seek the time base gets the player's position
 * ([hintUs]); of the possible interpretations the one closest to it is chosen – an offset once chosen is never
 * used blindly (an earlier miscalibration could otherwise give effects that always landed at the wrong time,
 * e.g. a tracked window beside the object). If no interpretation fits, the offset is calibrated against the
 * player's position. Without a position (the export) the timestamp applies directly. If the time cannot be
 * interpreted the answer is null and the caller shows the image without time-dependent effects.
 */
class TimeBase(private val total: Double, private val shift: Double = 0.0) {
    @Volatile var hintUs: Long = -1
    @Volatile private var offsetUs: Long? = null
    /** The latest interpretation (for the diagnostics view): timestamp → seconds, and the player's position then. */
    @Volatile var last: Triple<Long, Double, Long>? = null
        private set

    /** Timeline time for a frame: composition time + [shift] (a part of the timeline does not start at 0). */
    fun seconds(presentationTimeUs: Long): Double? = interpret(presentationTimeUs)?.also { last = Triple(presentationTimeUs, it, hintUs) }?.plus(shift)

    private fun interpret(pts: Long): Double? {
        fun ok(us: Long) = us / 1e6 in -0.5..(total + 1.0)
        val h = hintUs
        val off = offsetUs
        if (h >= 0) {
            // the interpretations: the previous offset, none, 10^12 – the one closest to the player's position
            var best = Long.MIN_VALUE
            var bestD = Long.MAX_VALUE
            for (c in longArrayOf(if (off != null) pts - off else pts, pts, pts - BIG)) {
                if (!ok(c)) continue
                val d = kotlin.math.abs(c - h)
                if (d < bestD) { bestD = d; best = c }
            }
            if (best != Long.MIN_VALUE && bestD <= TOLERANCE_US) {
                offsetUs = pts - best
                return best / 1e6
            }
            // no interpretation matches the player's position: calibrate against it
            offsetUs = pts - h
            return h / 1e6
        }
        if (off != null && ok(pts - off)) return (pts - off) / 1e6
        if (ok(pts)) return pts / 1e6
        if (ok(pts - BIG)) { offsetUs = BIG; return (pts - BIG) / 1e6 }
        return null
    }

    companion object {
        private const val BIG = 1_000_000_000_000L
        /** Frames are processed a bit ahead of display; more deviation than this is a different time base. */
        const val TOLERANCE_US = 1_500_000L
    }
}

/**
 * Where an overlay lands: the point (ovX, ovY) in the overlay's own image (NDC) is placed at (bgX, bgY) in
 * the program image, scaled and rotated around that point. Used by both Media3 and the preview.
 */
data class Placement(val ovX: Float, val ovY: Float, val bgX: Float, val bgY: Float, val scale: Float, val rotation: Float, val alpha: Float)

/** Title/caption at time t → placement (the title template's animation + the engine's motion + fades). */
fun placementOf(item: OverlayItem, t: Double, w: Int, h: Int): Placement {
    val c = item.clip?.at(t)
    val a = item.alpha(t)
    val mx = if (c?.x != null) (c.x / w * 2 - 1).toFloat() else 0f
    val my = if (c?.y != null) (1 - c.y / h * 2).toFloat() else 0f
    val k = ((c?.scale ?: 100.0) / 100.0).toFloat()
    val rot = (c?.rotation ?: 0.0).toFloat()
    val title = item.overlay as? Overlay.Title ?: return Placement(0f, 0f, 0f, 0f, 1f, 0f, a)
    // outside the clip (a dissolve's overhang): the pose of its first/last moment
    val dur = item.end - item.start
    val tl = (t - item.start).coerceIn(0.0, (dur - 1e-4).coerceAtLeast(0.0))
    // (a roll scrolls by its text's height, not its picture's: a few lines' picture is a whole frame high, and scrolling
    // that out left the last quarter of the clip empty)
    val pose = TitleMotion.pose(title.t.look, tl, dur, w, h, TitleArt.rollTextHeight(title.t, w, h))
    // follows a tracked object: the displacement since the title's start (fraction of the image, y down → NDC)
    val f = item.clip?.let { TitleFollow.offset(it.id, item.start, t, w, h, item.follow ?: TitleFollow.now) }
    val fx = (f?.get(0) ?: 0f) * 2f
    val fy = -(f?.get(1) ?: 0f) * 2f
    val base = Placement(pose.anchorX, pose.anchorY, pose.anchorX + pose.dx + mx + fx, pose.anchorY + pose.dy + my + fy, pose.scale * k, -rot, a * pose.alpha)
    val ks = f?.getOrNull(2) ?: 1f
    val th = f?.getOrNull(3) ?: 0f
    if (f == null || (kotlin.math.abs(ks - 1f) < 1e-5f && kotlin.math.abs(th) < 1e-6f)) return base
    // grows and turns with the object around the text's own point (where it lands now), not the template's anchor
    return base.around(textPoint(title.t, w, h), ks, th, w, h)
}

/**
 * A pinned title at [t]: its image at the resolution the quad needs and the perspective from that image's pixels to
 * the frame's ([w]×[h]). Null = not pinned (the usual [placementOf] applies).
 */
fun pinArtOf(item: OverlayItem, t: Double, w: Int, h: Int): Pair<Bitmap, android.graphics.Matrix>? {
    val title = item.overlay as? Overlay.Title ?: return null
    val id = item.clip?.id ?: return null
    // the quad in the sequence's own pixels (the clip's motion is in them), as fractions – the same whatever size it is drawn at
    val q = TitleFollow.pinQuad(id, t, item.follow ?: TitleFollow.now) ?: return null
    val art = PinArt.of(title.t, w, h, q)
    return art.bitmap to CornerPins.matrix(art.box, q, w, h)
}

/** A point of the overlay's own [w]×[h] image (pixels) → where this placement puts it in the frame (pixels), as drawPlaced/Media3 do. */
fun Placement.mapPx(x: Float, y: Float, w: Int, h: Int): FloatArray {
    val ox = (ovX + 1f) / 2f * w; val oy = (1f - ovY) / 2f * h
    val bx = (bgX + 1f) / 2f * w; val by = (1f - bgY) / 2f * h
    val a = Math.toRadians(-rotation.toDouble())
    val vx = (x - ox) * scale; val vy = (y - oy) * scale
    return floatArrayOf(bx + (vx * kotlin.math.cos(a) - vy * kotlin.math.sin(a)).toFloat(), by + (vx * kotlin.math.sin(a) + vy * kotlin.math.cos(a)).toFloat())
}

/**
 * The corners of a title's text box in the frame at [t] (fractions: top left, top right, bottom right, bottom left) –
 * through its pin when it has one, otherwise its placement (motion, entrance, following).
 */
fun titleBoxQuad(c: ClipSnap, t: Double, w: Int, h: Int): FloatArray? {
    val text = c.text ?: return null
    val item = OverlayItem(c.start, c.end, Overlay.Title(text), c)
    TitleFollow.pinQuad(c.id, t, w, h)?.let { return it }
    val b = TitleBounds.of(text, w, h)
    val pl = placementOf(item, t, w, h)
    val pts = listOf(b.left to b.top, b.right to b.top, b.right to b.bottom, b.left to b.bottom).map { (x, y) -> pl.mapPx(x, y, w, h) }
    return FloatArray(8) { i -> pts[i / 2][i % 2] / if (i % 2 == 0) w else h }
}

/** Where a title's text sits in its own image (NDC): a free title at its position, the templates at their anchor. */
fun textPoint(t: TextSnap, w: Int, h: Int): Pair<Float, Float> = when (t.look.template) {
    TitleTemplate.FREE -> (((t.x ?: (w / 2.0)) / w * 2 - 1).toFloat()) to ((1 - (t.y ?: (h / 2.0)) / h * 2).toFloat())
    else -> TitleMotion.anchorOf(t.look.template, w, h)
}

/**
 * This placement, then scaled [k] times and turned [th] radians (clockwise on screen) around the point where the
 * overlay's point [p] (NDC in its own image) lands. Worked in pixels so the turn is round on a wide frame.
 */
fun Placement.around(p: Pair<Float, Float>, k: Float, th: Float, w: Int, h: Int): Placement {
    fun px(x: Float) = (x + 1f) / 2f * w
    fun py(y: Float) = (1f - y) / 2f * h
    // the overlay point p in the frame: anchor + scale·turn(p − anchor); Placement.rotation is counterclockwise
    val a = Math.toRadians(-rotation.toDouble())
    val vx = (px(p.first) - px(ovX)) * scale; val vy = (py(p.second) - py(ovY)) * scale
    val qx = px(bgX) + (vx * kotlin.math.cos(a) - vy * kotlin.math.sin(a)).toFloat()
    val qy = py(bgY) + (vx * kotlin.math.sin(a) + vy * kotlin.math.cos(a)).toFloat()
    // the anchor's landing point turned and scaled around q
    val dx = px(bgX) - qx; val dy = py(bgY) - qy
    val c = kotlin.math.cos(th.toDouble()); val sn = kotlin.math.sin(th.toDouble())
    val nx = qx + k * (dx * c - dy * sn).toFloat()
    val ny = qy + k * (dx * sn + dy * c).toFloat()
    return copy(bgX = nx / w * 2f - 1f, bgY = 1f - ny / h * 2f, scale = scale * k, rotation = rotation - Math.toDegrees(th.toDouble()).toFloat())
}

/**
 * A title following a tracked window: the clip below and the node with the window; [scale] / [rotate] = the title
 * also grows and turns with the object.
 */
data class Follow(val clip: Long, val node: Int, val scale: Boolean = false, val rotate: Boolean = false) {
    fun encode() = "$clip:$node" + if (scale || rotate) ":" + (if (scale) "s" else "") + (if (rotate) "r" else "") else ""
    companion object {
        fun parse(s: String): Follow? {
            val p = s.split(':')
            if (p.size !in 2..3) return null
            val c = p[0].toLongOrNull() ?: return null
            val n = p[1].toIntOrNull() ?: return null
            val o = p.getOrNull(2).orEmpty()
            return Follow(c, n, 's' in o, 'r' in o)
        }
    }
}

/**
 * Titles that follow tracked windows (playback, the preview and the export read from here – like
 * LiveGrades). Published by the app when grades, the timeline or the links change.
 */
object TitleFollow {
    /**
     * What the follows are read from, as one unchanging set – a publish makes a new one. Playback and the preview read
     * the latest ([now]); an export keeps the set of the moment it was ordered: it reads it for every frame, and with
     * another project opened meanwhile the latest set is that project's clips and windows.
     */
    class Data(
        internal val follows: Map<Long, Follow> = emptyMap(), internal val grades: Map<Long, ClipGrade> = emptyMap(),
        internal val clips: Map<Long, ClipSnap> = emptyMap(), val width: Int = 1920, val height: Int = 1080,
        internal val pins: Map<Long, CornerPin> = emptyMap(),
        /** The clips' pictures' shapes (width / height, by clip): one of another shape than the frame is fitted inside it. */
        internal val aspects: Map<Long, Float> = emptyMap(),
    )

    @Volatile var now = Data()
        private set
    /** The sequence's size (pixels) as last published. */
    val width get() = now.width
    val height get() = now.height
    /** Increments on every publish (the title layer is redrawn). */
    var revision by androidx.compose.runtime.mutableIntStateOf(0)
        private set

    fun publish(follows: Map<Long, Follow>, grades: Map<Long, ClipGrade>, snapshot: Snapshot?, pins: Map<Long, CornerPin> = emptyMap()) {
        val q = snapshot?.sequence?.takeIf { it.width > 0 && it.height > 0 }
        val shapes = snapshot?.media.orEmpty().filter { it.width > 0 && it.height > 0 }.associate { it.id to it.width.toFloat() / it.height }
        val aspects = HashMap<Long, Float>()
        for (c in snapshot?.sequence?.video.orEmpty().flatMap { it.clips }) if (c.text == null) shapes[c.item]?.let { aspects[c.id] = it }
        now = Data(HashMap(follows), HashMap(grades), snapshot?.playable()?.sequence?.video.orEmpty().flatMap { it.clips }.associateBy { it.id },
            q?.width ?: now.width, q?.height ?: now.height, HashMap(pins), aspects)
        revision++
    }

    /** Title [title]'s corner pin at timeline [t]: its quad (fractions of the frame), or null when it has none. */
    fun pinQuad(title: Long, t: Double, w: Int, h: Int, d: Data = now): FloatArray? {
        val p = d.pins[title] ?: return null
        return CornerPins.quadAt(p, t, w, h, { id, x -> pieceAt(id, x, d) }, { d.grades[it] })
    }

    fun hasPin(title: Long, d: Data = now) = d.pins.containsKey(title)

    /** The shape of clip [clip]'s picture (width / height); null = not known (it is then taken to fill the frame). */
    fun aspectOf(clip: Long, d: Data = now): Float? = d.aspects[clip]

    /** [pinQuad] in the sequence's own size. */
    fun pinQuad(title: Long, t: Double, d: Data = now): FloatArray? = pinQuad(title, t, d.width, d.height, d)

    /** A point drawn on the finished picture at [t] → the clip's own picture (before its motion and stabilization). */
    fun pointToClip(clip: Long, t: Double, fx: Float, fy: Float): FloatArray? {
        val d = now
        val c0 = d.clips[clip] ?: return null
        val aspect = aspectOf(clip, d)
        val (pw, ph) = fitIn(aspect, d.width, d.height)
        val p = c0.at(t).fromFrame(fx, fy, d.width, d.height, aspect)
        val st = d.grades[clip]?.stab?.transform(c0.sourceAt(t), pw, ph)
        return st?.let { unstab(it, p[0], p[1], pw, ph) } ?: p
    }

    /**
     * A box drawn on the finished picture at timeline [t] (center and half sides, fractions of the frame) → the same
     * box in clip [clip]'s own picture, before its position/scale/rotation (what the tracker sees). Null = unknown clip.
     */
    fun toClip(clip: Long, t: Double, cx: Float, cy: Float, rx: Float, ry: Float): FloatArray? {
        val d = now
        val c0 = d.clips[clip] ?: return null
        val c = c0.at(t)
        // (the picture as it is fitted in the frame: a portrait clip in a landscape project is a strip in the middle – taken
        // for the whole frame, the tracker was sent to another place in the picture than the box was drawn around)
        val aspect = aspectOf(clip, d)
        val (pw, ph) = fitIn(aspect, d.width, d.height)
        val p = c.fromFrame(cx, cy, d.width, d.height, aspect)
        // a stabilized clip: back through the stabilization too (the tracker sees the shaky original)
        val st = d.grades[clip]?.stab?.transform(c0.sourceAt(t), pw, ph)
        val q = st?.let { unstab(it, p[0], p[1], pw, ph) } ?: p
        val k = (c.scale / 100.0).toFloat().coerceAtLeast(1e-3f) * (st?.let { scaleOf(it) } ?: 1f)
        return floatArrayOf(q[0], q[1], rx * d.width / pw / k, ry * d.height / ph / k)
    }

    /**
     * The displacement (dx, dy, fraction of the image) for title [title] at timeline [t] since the title's start
     * [start], then the scale factor and the turn (radians, clockwise) since then (1 and 0 unless the title follows those).
     */
    fun offset(title: Long, start: Double, t: Double, w: Int, h: Int, d: Data = now): FloatArray? {
        val f = d.follows[title] ?: return null
        return offsetOf(f, d.clips[f.clip] ?: return null, d.grades[f.clip] ?: return null, start, t, w, h, aspectOf(f.clip, d)) { x -> pieceAt(f.clip, x, d) }
    }

    /**
     * Clip [id] at timeline [t], or – when [t] lies outside it – the piece of the same stretch of the file there: after a
     * split the tracking (made on the whole clip) carries on into the new pieces. Null = unknown clip.
     */
    fun pieceAt(id: Long, t: Double, d: Data = now): ClipSnap? {
        val c = d.clips[id] ?: return null
        return continuation(c, t, d.clips.values)
    }

    /** Pure (testable): [c], or the clip in [all] that continues it uninterrupted in the file and covers [t]. */
    fun continuation(c: ClipSnap, t: Double, all: Collection<ClipSnap>): ClipSnap {
        if (t >= c.start - 1e-6 && t <= c.end + 1e-6) return c
        if (c.hold != null || c.reverse) return c
        // the file's time at the timeline's zero for this clip; a piece of the same split has the same
        val zero = c.sourceIn - c.start * kotlin.math.abs(c.speed)
        return all.firstOrNull { o ->
            o.id != c.id && o.item == c.item && o.hold == null && !o.reverse && kotlin.math.abs(o.speed - c.speed) < 1e-9 &&
                t >= o.start - 1e-6 && t <= o.end + 1e-6 && kotlin.math.abs(o.sourceIn - o.start * kotlin.math.abs(o.speed) - zero) < 1e-3
        } ?: c
    }

    /**
     * Pure computation (testable): where the object is in the finished [w]×[h] picture at [t] compared with the
     * title's start [start] – the tracked window's center in the clip's own picture, then through the clip's position,
     * scale and rotation (with keyframes) at each time, so a zoom or move made in the app is followed too. Scale and
     * turn include both the object's and the clip's. [aspect]: the shape of the clip's picture, fitted inside the frame
     * (null: it fills it) – on a portrait clip the title went three times as far across a landscape frame as the object.
     */
    fun offsetOf(f: Follow, c: ClipSnap, g: ClipGrade, start: Double, t: Double, w: Int, h: Int, aspect: Float? = null, pieceAt: (Double) -> ClipSnap? = { c }): FloatArray? {
        val win = g.nodes.firstOrNull { it.id == f.node }?.win ?: return null
        val track = win.track ?: return null
        // (each time from the piece of the clip it falls in – the same as [c] unless the clip was split)
        fun at(x: Double) = pieceAt(x) ?: c
        fun src(x: Double) = at(x).sourceAt(x)
        val a = track.at(src(start)); val b = track.at(src(t))
        val ca = at(start).at(start); val cb = at(t).at(t)
        // a stabilized clip: the object as it shows after the stabilization (the track is in the shaky original)
        val (pw, ph) = fitIn(aspect, w, h)
        val sa = g.stab?.transform(src(start), pw, ph); val sb = g.stab?.transform(src(t), pw, ph)
        val ua = floatArrayOf(win.cx + a[0], win.cy + a[1]).let { u -> sa?.let { stab(it, u[0], u[1], pw, ph) } ?: u }
        val ub = floatArrayOf(win.cx + b[0], win.cy + b[1]).let { u -> sb?.let { stab(it, u[0], u[1], pw, ph) } ?: u }
        val pa = ca.toFrame(ua[0], ua[1], w, h, aspect); val pb = cb.toFrame(ub[0], ub[1], w, h, aspect)
        val stabK = if (sa != null && sb != null) scaleOf(sb) / scaleOf(sa) else 1f
        val stabR = if (sa != null && sb != null) turnOf(sb) - turnOf(sa) else 0f
        val ks = if (f.scale && a[2] > 1e-4f && ca.scale > 1e-3) (b[2] / a[2]) * (cb.scale / ca.scale).toFloat() * stabK else 1f
        val th = if (f.rotate) (b[3] - a[3]) + Math.toRadians(cb.rotation - ca.rotation).toFloat() + stabR else 0f
        return floatArrayOf(pb[0] - pa[0], pb[1] - pa[1], ks, th)
    }
}

/**
 * The placement of a title drawn as [r] ([TitleArt.drawRegion]) instead of a frame-size picture: the same point of the
 * text lands on the same spot at the same size (the anchor in the region's own picture; the region's resolution undone).
 */
fun Placement.inArt(r: TitleArt.Region): Placement {
    if (r.isFrame) return this
    val ax = (ovX + 1f) / 2f
    val ay = (1f - ovY) / 2f
    return copy(ovX = (ax - r.left) / (r.right - r.left) * 2f - 1f, ovY = 1f - (ay - r.top) / (r.bottom - r.top) * 2f, scale = scale / r.k)
}

/**
 * The overlay's settings as Media3 reads them. Its own StaticOverlaySettings refuses an anchor outside −1..1 ("Video frame
 * processing error": a lower third bouncing in on a vertical frame), but its matrix takes any: nothing is moved or cut here.
 */
@OptIn(UnstableApi::class)
class PlacedSettings(private val p: Placement) : OverlaySettings {
    private val bg = android.util.Pair(p.bgX, p.bgY)
    private val ov = android.util.Pair(p.ovX, p.ovY)
    private val k = p.scale.coerceAtLeast(0.001f).let { android.util.Pair(it, it) }
    override fun getAlphaScale() = p.alpha.coerceIn(0f, 1f)
    override fun getBackgroundFrameAnchor() = bg
    override fun getOverlayFrameAnchor() = ov
    override fun getScale() = k
    override fun getRotationDegrees() = p.rotation
}

/**
 * The placement for Media3. A [Placement] is turned around its anchor ([Placement.rotation], counterclockwise), as the
 * preview draws it; Media3 turns the overlay around its own middle and then moves it by its anchor (OverlayMatrixProvider)
 * – so the anchor is turned here (a rotated lower third came out of the export somewhere else than in the preview).
 * [aspect]: the frame's width / height; [picW], [picH]: the overlay's size in frames (a title drawn past the frame, a
 * credits roll's tall picture).
 */
@OptIn(UnstableApi::class)
fun Placement.toSettings(aspect: Float, picW: Float = 1f, picH: Float = 1f): OverlaySettings {
    if (rotation == 0f || (ovX == 0f && ovY == 0f)) return PlacedSettings(this)
    val th = Math.toRadians(rotation.toDouble())
    val c = kotlin.math.cos(th).toFloat()
    val s = kotlin.math.sin(th).toFloat()
    val px = ovX * picW * aspect
    val py = ovY * picH
    return PlacedSettings(copy(ovX = (px * c - py * s) / (picW * aspect), ovY = (px * s + py * c) / picH))
}

@OptIn(UnstableApi::class)
fun motionSettings(c: ClipSnap?, alpha: Float, w: Int, h: Int): OverlaySettings {
    if (c == null || !c.hasMotion(w, h)) return StaticOverlaySettings.Builder().setAlphaScale(alpha.coerceIn(0f, 1f)).build()
    val px = c.x ?: (w / 2.0)
    val py = c.y ?: (h / 2.0)
    return Placement(0f, 0f, (px / w * 2 - 1).toFloat(), (1 - py / h * 2).toFloat(), (c.scale / 100.0).toFloat(), (-c.rotation).toFloat(), alpha)
        .toSettings(if (h > 0) w.toFloat() / h else 1f)
}

/**
 * Compositor settings per layer and frame: opacity (incl. transitions), position, scale, rotation.
 * The bottom layer is never fully hidden, so the image cannot go fully black from a time error.
 */
@OptIn(UnstableApi::class)
class LayerCompositor(
    private val plan: LayerPlan,
    /** The clip's blend mode (Klipp's BlendMode, see LayerFx); NORMAL = ordinary transparency. */
    private val blendOf: (Long) -> BlendMode = { BlendMode.NORMAL },
    /** Output image size (pre-render: the preview's); 0 = the timeline's. Motion is computed in timeline pixels. */
    private val outW: Int = 0, private val outH: Int = 0,
) : VideoCompositorSettings {
    val time = TimeBase(plan.length, plan.origin)
    private val hidden = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    /** For the diagnostics view: latest call per layer (raw time, interpreted time, opacity, count). */
    val stats = Array(plan.layers.size) { LongArray(4) }
    @Volatile var outputSizeCalls = 0

    override fun getOutputSize(inputSizes: MutableList<Size>): Size {
        outputSizeCalls++
        return if (outW > 0 && outH > 0) Size(outW, outH) else Size(plan.width, plan.height)
    }

    override fun getOverlaySettings(inputId: Int, presentationTimeUs: Long): OverlaySettings {
        val layer = plan.layers.getOrNull(inputId) ?: return hidden
        val bottom = inputId == plan.layers.lastIndex
        val t = time.seconds(presentationTimeUs)
        val seg = t?.let { layer.at(it) }
        val out = when {
            t == null || seg == null -> if (bottom) StaticOverlaySettings.Builder().build() else hidden
            // (its place and opacity are in the picture already, on black – see Seg.flat)
            flattens(seg, blendOf) -> StaticOverlaySettings.Builder().setAlphaScale((seg.ramp?.at(t) ?: 1f).coerceIn(0f, 1f)).build()
            else -> motionSettings(seg.clip?.at(t), seg.alpha(t), plan.width, plan.height).let { o ->
                val mode = seg.clip?.let { blendOf(it.id) } ?: BlendMode.NORMAL
                if (mode == BlendMode.NORMAL || bottom) o else BlendOverlay(o, mode.ordinal)
            }
        }
        stats.getOrNull(inputId)?.let { st ->
            st[0] = presentationTimeUs
            st[1] = t?.let { (it * 1000).toLong() } ?: -1
            st[2] = (out.alphaScale * 100).toLong()
            st[3]++
        }
        return out
    }

    fun describe(): String = buildString {
        append("compositor: output size ${outputSizeCalls}×\n")
        plan.layers.forEachIndexed { i, l ->
            val st = stats[i]
            append("  $i ${l.name}: ${st[3]} frames, raw ${st[0] / 1000} ms → ${if (st[1] < 0) "?" else "${st[1]} ms"}, opacity ${st[2]} %\n")
        }
    }
}

/**
 * A layer's settings with blend mode (the compositor then blends in a shader, see KlippBlend). Every getter is passed
 * on by hand: OverlaySettings' methods are Java default methods, which Kotlin's `by` delegation doesn't forward – a
 * layer with a blend mode lost its position, scale, rotation and opacity in the export and the pre-render (a logo
 * placed small in a corner came out full size in the middle).
 */
@OptIn(UnstableApi::class)
internal class BlendOverlay(private val base: OverlaySettings, private val mode: Int) : OverlaySettings, androidx.media3.effect.KlippBlend.Settings {
    override fun getBlendMode(): Int = mode
    override fun getAlphaScale(): Float = base.alphaScale
    override fun getBackgroundFrameAnchor(): android.util.Pair<Float, Float> = base.backgroundFrameAnchor
    override fun getOverlayFrameAnchor(): android.util.Pair<Float, Float> = base.overlayFrameAnchor
    override fun getScale(): android.util.Pair<Float, Float> = base.scale
    override fun getRotationDegrees(): Float = base.rotationDegrees
    override fun getHdrLuminanceMultiplier(): Float = base.hdrLuminanceMultiplier
}

/**
 * Titles that show at the same time (a dissolve between two, titles on different tracks) in separate lanes – an
 * overlay draws one item at a time. Each title goes in the first lane that is free when it begins; lanes keep start order.
 */
fun overlayLanes(items: List<OverlayItem>): List<List<OverlayItem>> {
    val lanes = ArrayList<ArrayList<OverlayItem>>()
    for (it in items.sortedBy { it.shownFrom }) {
        (lanes.firstOrNull { l -> l.last().shownTo <= it.shownFrom + 1e-9 } ?: ArrayList<OverlayItem>().also { lanes += it }).add(it)
    }
    return lanes
}

/** Titles and captions as an overlay on the whole image; the images are drawn when needed and cached. */
@OptIn(UnstableApi::class)
class TimedOverlay(
    allItems: List<OverlayItem>,
    captions: Boolean,
    private val w: Int,
    private val h: Int,
    val time: TimeBase,
    /** The HLG export – the images' SDR colours as HLG ([SdrHlg]). */
    private val hlg: Boolean = false,
    /** An export that keeps HDR: where the images' SDR white goes in the HDR signal ([HdrKeep.white]). */
    private val hdrWhite: Float = HdrKeep.HLG_WHITE,
) : BitmapOverlay(), androidx.media3.effect.KlippSdrOverlay {
    // (HDR video only – Media3 draws the SDR images with it there, see KlippSdrOverlay)
    override fun sdrToHdrMatrix(): FloatArray = HdrKeep.matrix(hdrWhite)

    private val empty: Bitmap by lazy { Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.TRANSPARENT) } }
    private val cache = object : LinkedHashMap<Overlay, Bitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Overlay, Bitmap>?) = size > 6
    }
    private val hidden = StaticOverlaySettings.Builder().setAlphaScale(0f).build()
    private val items = allItems.filter { (it.overlay is Overlay.Caption) == captions }

    // (a frame's time comes in whole microseconds, often a hair before the frame: without the margin the first frame after a
    // caption still had its last word, and a title could begin a frame late – the preview has had the same margin)
    fun at(t: Double): OverlayItem? = items.lastOrNull { it.shows(t, OverlayItem.MARGIN) }

    /** A pinned title drawn in perspective into a frame-size image (redrawn per frame, reused). */
    private var warped: Bitmap? = null
    private val warpPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG or android.graphics.Paint.ANTI_ALIAS_FLAG)
    /** HLG: the last pinned title's art (PinArt's, shared with the preview – not changed) and its HLG copy. */
    private var hlgArt: Pair<Bitmap, Bitmap>? = null

    override fun getBitmap(presentationTimeUs: Long): Bitmap {
        val t = time.seconds(presentationTimeUs) ?: return empty
        val item = at(t) ?: return empty
        val pin = pinArtOf(item, t, w, h) ?: return cache.getOrPut(item.overlay) { OverlayRenderer.draw(item.overlay, w, h).let { if (hlg) SdrHlg.bitmap(it) else it } }
        val out = warped?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { warped = it }
        out.eraseColor(Color.TRANSPARENT)
        // HLG: the title's own art converted once (a copy), not the whole frame every frame
        val art = if (!hlg) pin.first else hlgArt?.takeIf { it.first === pin.first }?.second
            ?: SdrHlg.bitmap(pin.first.copy(Bitmap.Config.ARGB_8888, true)).also { hlgArt = pin.first to it }
        android.graphics.Canvas(out).drawBitmap(art, pin.second, warpPaint)
        return out
    }

    override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
        val t = time.seconds(presentationTimeUs) ?: return hidden
        val item = at(t) ?: return hidden
        val pl = placementOf(item, t, w, h)
        // pinned: the image is already in place – only the opacity (fades, the entrance's fade)
        if (item.clip?.id?.let { TitleFollow.hasPin(it, item.follow ?: TitleFollow.now) } == true) return StaticOverlaySettings.Builder().setAlphaScale(pl.alpha.coerceIn(0f, 1f)).build()
        val title = item.overlay as? Overlay.Title
        val aspect = if (h > 0) w.toFloat() / h else 1f
        if (title == null) return pl.toSettings(aspect)
        val r = TitleArt.region(title.t, w, h)
        val (pw, ph) = TitleArt.sizeOf(title.t, r, w, h)
        return pl.inArt(r).toSettings(aspect, pw, ph)
    }
}

/** Fade to/from black for the simple path (multiplies RGB). Outside the ramps: no change. */
@OptIn(UnstableApi::class)
class BlackFade(private val ramps: List<Ramp>, val time: TimeBase, private val skip: List<ClosedFloatingPointRange<Double>> = emptyList()) : androidx.media3.effect.RgbMatrix {
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        val t = time.seconds(presentationTimeUs)
        // pre-rendered: the fade is already in the image
        val k = if (t == null || skip.any { t in it }) 1f else ramps.firstOrNull { it.covers(t) }?.at(t) ?: 1f
        return floatArrayOf(k, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, 1f)
    }
}

/** Motion for a clip on the simple path: the same conversion as the compositor, as a matrix in NDC. */
@OptIn(UnstableApi::class)
class MotionMatrix(private val c: ClipSnap, private val w: Int, private val h: Int, private val time: TimeBase? = null) : androidx.media3.effect.MatrixTransformation {
    override fun getMatrix(presentationTimeUs: Long): android.graphics.Matrix {
        // with keyframes: the value at the frame's time (unknown time → the clip's base value)
        val t = if (c.animatedMotion) time?.seconds(presentationTimeUs) else null
        return matrixOf(if (t != null) c.at(t) else c, w, h)
    }

    companion object {
        fun matrixOf(c: ClipSnap, w: Int, h: Int): android.graphics.Matrix {
            val hw = w / 2f
            val hh = h / 2f
            val k = (c.scale / 100.0).toFloat()
            val dx = ((c.x ?: (w / 2.0)) - w / 2.0).toFloat()
            val dy = -((c.y ?: (h / 2.0)) - h / 2.0).toFloat() // NDC has y up
            return android.graphics.Matrix().apply {
                setScale(hw, hh) // NDC → pixels (around the center)
                postScale(k, k)
                postRotate((-c.rotation).toFloat()) // clockwise on screen
                postTranslate(dx, dy)
                postScale(1f / hw, 1f / hh) // back to NDC
            }
        }
    }
}

/**
 * A point in the clip's own picture ([u], [v]: fractions, y down) → where it lands in the [w]×[h] frame (fractions)
 * with the clip's position, scale and rotation (clockwise), as [MotionMatrix] places it. [aspect]: the shape of
 * the clip's picture, fitted inside the frame ([fitIn]); null = it fills the frame.
 */
fun ClipSnap.toFrame(u: Float, v: Float, w: Int, h: Int, aspect: Float? = null): FloatArray {
    val k = (scale / 100.0).toFloat()
    val a = Math.toRadians(rotation)
    val (fw, fh) = fitIn(aspect, w, h)
    val px = (u - 0.5f) * fw; val py = (v - 0.5f) * fh
    val rx = (px * kotlin.math.cos(a) - py * kotlin.math.sin(a)).toFloat()
    val ry = (px * kotlin.math.sin(a) + py * kotlin.math.cos(a)).toFloat()
    return floatArrayOf(((x ?: (w / 2.0)).toFloat() + k * rx) / w, ((y ?: (h / 2.0)).toFloat() + k * ry) / h)
}

/** A point in the clip's picture (fractions) through the stabilization [t] (pixels around the center, y down). */
fun stab(t: Affine, u: Float, v: Float, w: Float, h: Float): FloatArray {
    val q = t.map((u - 0.5f) * w, (v - 0.5f) * h)
    return floatArrayOf(q[0] / w + 0.5f, q[1] / h + 0.5f)
}
fun stab(t: Affine, u: Float, v: Float, w: Int, h: Int): FloatArray = stab(t, u, v, w.toFloat(), h.toFloat())

/** The inverse of [stab]. */
fun unstab(t: Affine, u: Float, v: Float, w: Float, h: Float): FloatArray = stab(t.inverse(), u, v, w, h)

/** The stabilization's scale and turn (radians, clockwise on screen) in a frame. */
fun scaleOf(t: Affine): Float = kotlin.math.hypot(t.a, t.c)
fun turnOf(t: Affine): Float = kotlin.math.atan2(t.c, t.a)

/** The inverse of [toFrame]: a point in the frame → the clip's own picture. */
fun ClipSnap.fromFrame(fx: Float, fy: Float, w: Int, h: Int, aspect: Float? = null): FloatArray {
    val k = (scale / 100.0).toFloat().coerceAtLeast(1e-3f)
    val a = Math.toRadians(-rotation)
    val qx = (fx * w - (x ?: (w / 2.0)).toFloat()) / k; val qy = (fy * h - (y ?: (h / 2.0)).toFloat()) / k
    val px = (qx * kotlin.math.cos(a) - qy * kotlin.math.sin(a)).toFloat()
    val py = (qx * kotlin.math.sin(a) + qy * kotlin.math.cos(a)).toFloat()
    val (fw, fh) = fitIn(aspect, w, h)
    return floatArrayOf(px / fw + 0.5f, py / fh + 0.5f)
}

/**
 * The size (px) a picture of [aspect] (width / height) takes in a [w]×[h] frame, fitted inside it as playback draws a
 * clip of another shape (bars beside or above it); null = it fills the frame.
 */
fun fitIn(aspect: Float?, w: Int, h: Int): Pair<Float, Float> {
    if (aspect == null || !(aspect > 0f) || w <= 0 || h <= 0) return w.toFloat() to h.toFloat()
    return if (aspect > w.toFloat() / h) w.toFloat() to w / aspect else h * aspect to h.toFloat()
}

object OverlayRenderer {
    fun draw(o: Overlay, w: Int, h: Int): Bitmap = when (o) {
        // the title draws its own image – no needless full-size image (4K: 33 MB)
        is Overlay.Title -> TitleArt.drawRegion(o.t, w, h)
        is Overlay.Caption -> Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
            bmp.eraseColor(Color.TRANSPARENT)
            drawCaption(Canvas(bmp), o.text, o.style, w, h, o.word, o.shift)
        }
    }

    /** [line] broken at spaces so that it fits [max] px. */
    private fun wrap(line: String, width: (String) -> Float, max: Float): List<String> {
        if (width(line) <= max) return listOf(line)
        val out = ArrayList<String>()
        var cur = ""
        for (word in line.trim().split(Regex("\\s+"))) {
            val next = if (cur.isEmpty()) word else "$cur $word"
            if (cur.isEmpty() || width(next) <= max) cur = next else { out += cur; cur = word }
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /**
     * A caption with the track's style (font, size, color, background box, outline, alignment, position). Lines too wide
     * for the frame wrap. [word]: the word (index in the text) drawn in the style's word color.
     */
    /** A caption's lines and where they go: the paint, the lines (wrapped), the first baseline and the line height. */
    private class CaptionLayout(val p: Paint, val lines: List<String>, val y0: Float, val lh: Float, val zoom: Float)

    private fun layoutCaption(text: String, st: CaptionStyle, w: Int, h: Int, markWords: Boolean, shift: Float = 0f): CaptionLayout? {
        val scale = h / 1080f
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = st.size.coerceIn(8f, 300f) * scale
            typeface = Fonts.typeface(st.font)
            textAlign = when (st.align) { "left" -> Paint.Align.LEFT; "right" -> Paint.Align.RIGHT; else -> Paint.Align.CENTER }
            color = st.color
        }
        val zoom = if (markWords) st.wordZoom.coerceIn(1f, 2f) else 1f
        val tokens = { line: String -> line.trim().split(Regex("\\s+")) }
        // for wrapping: room for the line's longest word enlarged, so a line breaks the same way whichever word is marked
        val width = { line: String -> if (!markWords) p.measureText(line) else tokens(line).let { t -> p.measureText(line) + (zoom - 1f) * t.maxOf { p.measureText(it) } } }
        val lines = text.split('\n').filter { it.isNotEmpty() }.flatMap { wrap(it, width, w * (st.wrapWidth ?: 0.9f)) }
        if (lines.isEmpty()) return null
        val lh = p.textSize * st.lineSpacing.coerceIn(0.8f, 3f)
        val margin = st.margin.coerceIn(0f, 0.45f) * h
        val block = lh * (lines.size - 1) + p.textSize
        // the first line's baseline according to the position
        val y = when {
            // below the middle (Klipp's placement): the block's center at that height
            st.centerY != null -> st.centerY * h - block / 2f + p.textSize
            st.anchor == "top" -> margin + p.textSize
            st.anchor == "middle" -> (h - block) / 2f + p.textSize
            else -> h - margin - lh * (lines.size - 1)
        }
        return CaptionLayout(p, lines, y + shift * h, lh, zoom)
    }

    /**
     * Where a caption is drawn in a [w]×[h] frame (px): its text with the outline and the background plate – the
     * whole block, with room for a marked word grown at its largest. Null for an empty caption.
     */
    fun captionBounds(text: String, st: CaptionStyle, w: Int, h: Int, shift: Float = 0f): RectF? {
        val lay = layoutCaption(text, st, w, h, st.wordColor != null, shift) ?: return null
        val p = lay.p
        val fm = p.fontMetrics
        val edge = if (st.outline > 0f) st.outline * (h / 1080f) else 0f
        val side = w * 0.05f
        val x = when (st.align) { "left" -> side; "right" -> w - side; else -> w / 2f }
        val pad = p.textSize * 0.3f
        val out = RectF()
        var y = lay.y0
        for (line in lay.lines) {
            val tw = p.measureText(line) + if (lay.zoom > 1f) (lay.zoom - 1f) * line.trim().split(Regex("\\s+")).maxOf { p.measureText(it) } else 0f
            val l = when (st.align) { "left" -> x; "right" -> x - tw; else -> x - tw / 2 }
            val r = if (st.background) RectF(l - pad, y - p.textSize, l + tw + pad, y + p.textSize * 0.3f)
                else RectF(l - edge, y + fm.ascent * lay.zoom - edge, l + tw + edge, y + fm.descent * lay.zoom + edge)
            if (out.isEmpty) out.set(r) else out.union(r)
            y += lay.lh
        }
        return out
    }

    /** What a caption's block has outside its text on each side, in a frame [h] px high: the plate's padding, else the outline. */
    fun captionPad(st: CaptionStyle, h: Int): Float =
        if (st.background) st.size.coerceIn(8f, 300f) * (h / 1080f) * 0.3f else if (st.outline > 0f) st.outline * (h / 1080f) else 0f

    fun drawCaption(cv: Canvas, text: String, st: CaptionStyle, w: Int, h: Int, word: Int = -1, shift: Float = 0f) {
        val scale = h / 1080f
        val markWords = st.wordColor != null && word >= 0
        val lay = layoutCaption(text, st, w, h, markWords, shift) ?: return
        val p = lay.p
        val marked = st.wordColor?.takeIf { word >= 0 }?.let { c -> Paint(p).apply { color = c; textAlign = Paint.Align.LEFT } }
        val zoom = lay.zoom
        val gap = p.measureText(" ")
        val tokens = { line: String -> line.trim().split(Regex("\\s+")) }
        val lines = lay.lines
        val lh = lay.lh
        var y = lay.y0
        val side = w * 0.05f
        val x = when (st.align) { "left" -> side; "right" -> w - side; else -> w / 2f }
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = st.backgroundColor }
        val stroke = if (st.outline > 0f) Paint(p).apply { style = Paint.Style.STROKE; strokeWidth = st.outline * scale * 2f; color = st.outlineColor; strokeJoin = Paint.Join.ROUND } else null
        var seen = 0
        for (line in lines) {
            val words = if (marked != null) tokens(line) else emptyList()
            val active = words.getOrNull(word - seen)
            val tw = p.measureText(line) + (if (active != null) (zoom - 1f) * p.measureText(active) else 0f)
            val pad = p.textSize * 0.3f
            val l = when (st.align) { "left" -> x; "right" -> x - tw; else -> x - tw / 2 }
            if (st.background) {
                cv.drawRoundRect(RectF(l - pad, y - p.textSize, l + tw + pad, y + p.textSize * 0.3f), pad, pad, bg)
            }
            if (marked == null) {
                stroke?.let { cv.drawText(line, x, y, it) }
                cv.drawText(line, x, y, p)
            } else {
                val plain = Paint(p).apply { textAlign = Paint.Align.LEFT }
                val edge = stroke?.let { Paint(it).apply { textAlign = Paint.Align.LEFT } }
                var left = l
                // the outlines first: an enlarged word's outline must not cover its neighbors
                for (pass in 0..1) {
                    left = l
                    for ((k, t) in words.withIndex()) {
                        val on = seen + k == word
                        val cell = p.measureText(t) * (if (on) zoom else 1f)
                        val fill = if (pass == 0) edge else if (on) marked else plain
                        if (fill != null) {
                            val size = fill.textSize
                            val strokeW = fill.strokeWidth
                            if (on) { fill.textSize = size * zoom; fill.strokeWidth = strokeW * zoom }
                            // grown around the middle of the letters rather than the baseline
                            cv.drawText(t, left, if (on) y + size * 0.36f * (zoom - 1f) else y, fill)
                            fill.textSize = size; fill.strokeWidth = strokeW
                        }
                        left += cell + gap
                    }
                }
                seen += words.size
            }
            y += lh
        }
    }
}

/** Keyframed opacity on the simple path (against black): RGB × opacity at the frame's time. */
@OptIn(UnstableApi::class)
class KeyframedOpacity(private val c: ClipSnap, private val time: TimeBase) : androidx.media3.effect.RgbMatrix {
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        val t = time.seconds(presentationTimeUs)
        val k = ((if (t != null) c.at(t) else c).opacity / 100.0).toFloat().coerceIn(0f, 1f)
        return floatArrayOf(k, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, k, 0f, 0f, 0f, 0f, 1f)
    }
}

/**
 * Fonts for titles and captions: the phone's built-in families and custom ones (.ttf/.otf) imported into
 * the app. The names are saved in the project; unknown names become Inter/sans.
 */
object Fonts {
    /**
     * Display name → Android family. "Inter" is the engine default (FilmCraft) – here the phone's sans. The names are
     * saved in projects (CaptionStyle.font / title fonts), so they stay unchanged (Swedish).
     */
    val builtIn = linkedMapOf(
        "Inter" to "sans-serif", "Sans fet" to "sans-serif-black", "Smal" to "sans-serif-condensed", "Lätt" to "sans-serif-light",
        "Serif" to "serif", "Mono" to "monospace", "Handskrift" to "cursive", "Avslappnad" to "casual",
    )

    /**
     * A font family that comes with the app (assets/fonts, see fonts.json): [variable] = one file with a weight axis
     * (bold = weight 700), otherwise separate files per style; [styles] = the files there are (regular, bold, italic,
     * boldItalic). A style without a file is synthesized by Android (slanted / thickened). [axes]: the other axes of a
     * variable file, fixed (fonts.json "axes", e.g. Merriweather's "'opsz' 72, 'wdth' 100") – the files are the
     * publishers' originals, unmodified (OFL reserved font names), so a look is chosen here instead of in the file.
     */
    class Bundled(val name: String, val dir: String, val variable: Boolean, val styles: Set<String>, val axes: String = "")

    /** The app's font families by name (empty until [init]). */
    var bundled: Map<String, Bundled> = emptyMap()
        private set
    private var assets: android.content.res.AssetManager? = null
    private var dir: java.io.File? = null
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Typeface>()
    /** Imported fonts (names). */
    val custom = androidx.compose.runtime.mutableStateListOf<String>()

    /** All font names in picker order: the phone's, the app's, the imported ones. */
    val all: List<String> get() = builtIn.keys.toList() + bundled.keys + custom

    fun init(context: android.content.Context) {
        if (dir != null) return
        assets = context.assets
        bundled = runCatching {
            val a = org.json.JSONArray(context.assets.open("fonts/fonts.json").bufferedReader().use { it.readText() })
            (0 until a.length()).map { i -> a.getJSONObject(i) }.associate { o ->
                val st = o.getJSONArray("styles").let { s -> (0 until s.length()).map { s.getString(it) }.toSet() }
                // a bundled name the phone's list already has (Inter) gets its own name, so saved projects keep their look
                val n = o.getString("name").let { if (it in builtIn) "$it Display" else it }
                n to Bundled(n, o.getString("dir"), o.getBoolean("variable"), st, o.optString("axes"))
            }
        }.getOrDefault(emptyMap())
        dir = java.io.File(context.filesDir, "fonts").apply { mkdirs() }
        // an import the process died in the middle of (see [install]): its file never became a font
        dir?.listFiles { f -> f.name.startsWith(IMPORT_PREFIX) && f.name.endsWith(".tmp") }?.forEach { it.delete() }
        custom.clear()
        dir?.listFiles { f -> f.extension.lowercase() in setOf("ttf", "otf") }?.sortedBy { it.name.lowercase() }?.forEach { custom += it.nameWithoutExtension }
    }

    fun typeface(name: String): Typeface = typeface(name, bold = false, italic = false)

    /** The font [name] in the style asked for: real bold/italic where the family has it, synthesized otherwise. */
    fun typeface(name: String, bold: Boolean, italic: Boolean): Typeface = cache.getOrPut("$name|$bold|$italic") {
        val style = styleOf(bold, italic)
        builtIn[name]?.let { fam ->
            return@getOrPut if (fam == "sans-serif-black") Typeface.create("sans-serif", styleOf(true, italic))
                else phoneFace(fam, bold, italic) ?: Typeface.create(fam, style)
        }
        bundled[name]?.let { b -> bundledFace(b, bold, italic)?.let { return@getOrPut it } }
        val f = dir?.let { d -> listOf("ttf", "otf").map { java.io.File(d, "$name.$it") }.firstOrNull { it.isFile } }
        val base = f?.let { runCatching { Typeface.createFromFile(it) }.getOrNull() } ?: Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        if (style == Typeface.NORMAL) base else Typeface.create(base, style)
    }

    /**
     * The files of the phone's families that aren't its sans, by the names Android ships them under: [file] matches the
     * file's name, and [axis] is the axis value that tells the family apart where it shares its file with another one
     * (the condensed family is the sans file at width 75).
     */
    internal class PhoneFiles(val file: Regex, val axis: Pair<String, Float>? = null)

    internal val phoneFiles: Map<String, List<PhoneFiles>> = mapOf(
        "serif" to listOf(PhoneFiles(Regex("NotoSerif-(Regular|Bold|Italic|BoldItalic)\\.[ot]tf"))),
        "monospace" to listOf(PhoneFiles(Regex("DroidSansMono\\.[ot]tf"))),
        "cursive" to listOf(PhoneFiles(Regex("DancingScript-(Regular|Bold)\\.[ot]tf"))),
        "casual" to listOf(PhoneFiles(Regex("ComingSoon(-Regular)?\\.[ot]tf"))),
        "sans-serif-condensed" to listOf(
            PhoneFiles(Regex("RobotoCondensed-(Regular|Bold|Italic|BoldItalic)\\.[ot]tf")),
            PhoneFiles(Regex("Roboto(Static)?-Regular\\.[ot]tf"), "wdth" to 75f),
        ),
    )

    /** One of the phone's font files as the system lists it. */
    internal class PhoneFont(val name: String, val weight: Int, val italic: Boolean, val axes: Map<String, Float>)

    /** The fonts in [all] that belong to the family [fam] (the first way of naming them that the phone has). */
    internal fun <T> familyFonts(fam: String, all: List<T>, of: (T) -> PhoneFont): List<T> {
        for (way in phoneFiles[fam].orEmpty()) {
            val hit = all.filter { f -> of(f).let { p -> way.file.matches(p.name) && (way.axis == null || p.axes[way.axis.first] == way.axis.second) } }
            if (hit.isNotEmpty()) return hit
        }
        return emptyList()
    }

    /** The font closest to the style asked for: the right slant before the right weight. */
    internal fun <T> closest(fonts: List<T>, bold: Boolean, italic: Boolean, of: (T) -> PhoneFont): T? =
        fonts.minByOrNull { f -> of(f).let { p -> (if (p.italic != italic) 10_000 else 0) + kotlin.math.abs(p.weight - if (bold) 700 else 400) } }

    /** Whether the phone gives its sans for the family name [fam] (measured: the same widths for a line of text). */
    private val replaced = java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    private fun replacedBySans(fam: String): Boolean = replaced.getOrPut(fam) {
        val a = Typeface.create(fam, Typeface.NORMAL)
        val b = Typeface.create("sans-serif", Typeface.NORMAL)
        if (a == b) return@getOrPut true
        val p = android.graphics.Paint().apply { textSize = 200f }
        val line = "Handgloves 0123 ilmw"
        p.typeface = a
        val wa = p.measureText(line)
        p.typeface = b
        wa == p.measureText(line)
    }

    private val systemFonts by lazy { runCatching { android.graphics.fonts.SystemFonts.getAvailableFonts().toList() }.getOrDefault(emptyList()) }

    /**
     * The phone's family [fam] from its own font files, where the phone's lookup by name doesn't give it: some phones
     * answer every family name with their system typeface, so Serif, Mono, Handwriting, Casual and Condensed all came out
     * as the same sans – in the font list, the monitor and the export. Null where the lookup works (it is then used as
     * before) or the files aren't there.
     */
    private fun phoneFace(fam: String, bold: Boolean, italic: Boolean): Typeface? = runCatching {
        if (fam !in phoneFiles || !replacedBySans(fam)) return null
        fun of(f: android.graphics.fonts.Font) = PhoneFont(
            f.file?.name.orEmpty(), f.style.weight, f.style.slant == android.graphics.fonts.FontStyle.FONT_SLANT_ITALIC,
            f.axes.orEmpty().associate { it.tag to it.styleValue },
        )
        var font = closest(familyFonts(fam, systemFonts, ::of), bold, italic, ::of) ?: return null
        // a shared variable file listed at one weight only: its bold comes from the weight axis rather than thickening
        val p = of(font)
        val file = font.file
        if (bold && p.weight < 600 && "wdth" in p.axes && file != null) runCatching {
            val axes = (p.axes + ("wght" to 700f)).entries.joinToString(", ") { "'${it.key}' ${it.value}" }
            font = android.graphics.fonts.Font.Builder(file).setTtcIndex(font.ttcIndex).setFontVariationSettings(axes)
                .setWeight(700).setSlant(font.style.slant).build()
        }
        // the styles the family lacks are synthesized by Android (slanted / thickened), as with a lookup by name
        Typeface.CustomFallbackBuilder(android.graphics.fonts.FontFamily.Builder(font).build())
            .setStyle(android.graphics.fonts.FontStyle(if (bold) 700 else 400,
                if (italic) android.graphics.fonts.FontStyle.FONT_SLANT_ITALIC else android.graphics.fonts.FontStyle.FONT_SLANT_UPRIGHT))
            .setSystemFallback("sans-serif")
            .build()
    }.getOrNull()

    private fun styleOf(bold: Boolean, italic: Boolean) = when {
        bold && italic -> Typeface.BOLD_ITALIC
        bold -> Typeface.BOLD
        italic -> Typeface.ITALIC
        else -> Typeface.NORMAL
    }

    /** A variable bundled file's settings: the weight (bold = 700) and the family's fixed axes. */
    internal fun variation(b: Bundled, bold: Boolean): String =
        listOf("'wght' ${if (bold) 700 else 400}", b.axes).filter { it.isNotBlank() }.joinToString(", ")

    private fun bundledFace(b: Bundled, bold: Boolean, italic: Boolean): Typeface? = runCatching {
        val am = assets ?: return null
        fun file(k: String) = "fonts/${b.dir}/${k.replaceFirstChar { it.uppercase() }}.ttf"
        if (b.variable) {
            val it = italic && "italic" in b.styles
            val tf = Typeface.Builder(am, file(if (it) "italic" else "regular"))
                .setFontVariationSettings(variation(b, bold)).build()
            // no italic file: slanted by Android
            if (italic && !it) Typeface.create(tf, Typeface.ITALIC) else tf
        } else {
            val want = when { bold && italic -> "boldItalic"; bold -> "bold"; italic -> "italic"; else -> "regular" }
            val have = want.takeIf { it in b.styles } ?: when {
                bold && italic && "bold" in b.styles -> "bold"
                bold && italic && "italic" in b.styles -> "italic"
                else -> "regular"
            }
            val tf = Typeface.Builder(am, file(have)).build()
            // the styles the file lacks are synthesized
            val missing = styleOf(bold && "bold" !in have.lowercase(), italic && "italic" !in have.lowercase())
            if (missing == Typeface.NORMAL) tf else Typeface.create(tf, missing)
        }
    }.getOrNull()

    /**
     * After a project's import put font files in place ([ProjectResources.install]): those names are read anew and
     * listed with the imported fonts (the list is UI state: changed on the main thread).
     */
    fun installed(names: Collection<String>) {
        if (names.isEmpty()) return
        for (n in names) cache.keys.removeAll { it.startsWith("$n|") }
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            for (n in names) if (n !in custom) custom += n
        }
    }

    /** Import a font; returns the name (throws if the file cannot be read as a font). */
    fun import(context: android.content.Context, uri: android.net.Uri, displayName: String? = null): String {
        init(context)
        // ([displayName]: the test bridge's import of a file by path, which has no display name of its own)
        val raw = displayName ?: context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null } ?: "Typsnitt.ttf"
        val ext = raw.substringAfterLast('.', "ttf").lowercase().takeIf { it == "ttf" || it == "otf" } ?: "ttf"
        val name = storedName(dir!!, raw) { context.contentResolver.openInputStream(uri) ?: error("the file cannot be read") }
        val input = context.contentResolver.openInputStream(uri) ?: error("the file cannot be read")
        input.use { install(dir!!, name, ext, it) }
        cache.keys.removeAll { it.startsWith("$name|") }
        if (name !in custom) custom += name
        return name
    }

    /**
     * The name the picked font [raw] is stored under in [dir]: cleaned as the LUT import and a package's import clean a
     * name (one kept with a space or a dot at its ends was cleaned to another name when the project's package came back,
     * and the font went in again). A long name cut short may be another font's, which titles use by that name: it stays,
     * and this one gets a name of its own ([LutStore.apart]). [open] gives the picked file from its start.
     */
    internal fun storedName(dir: java.io.File, raw: String, open: () -> java.io.InputStream): String =
        LutStore.apart(LutStore.importName(raw, "Typsnitt"), raw.substringBeforeLast('.')) { n ->
            // (both extensions: [install] removes the other one's file)
            listOf("ttf", "otf").map { java.io.File(dir, "$n.$it") }
                .any { f -> f.exists() && !open().use { LutStore.sameBytes(f, it) } }
        }

    private const val IMPORT_PREFIX = ".import-"

    /**
     * Put the font read from [input] in [dir] as `name.ext`. The bytes go to a file of their own beside it first and
     * become the font only once they have all arrived and read as a font ([isFont]): a font of the same name that is
     * already installed (and used in projects, by name) stays as it was when the file is not a font or the read fails
     * midway – it was written over before the check, and the check (Typeface.createFromFile) gives the default typeface
     * for any file that exists rather than failing, so a broken file of the same name replaced the font for good. The
     * rename within the folder replaces the old file in one step. The same name with the other extension goes after
     * it: the lookup ([typeface]) takes the .ttf first and would keep the old font.
     */
    internal fun install(dir: java.io.File, name: String, ext: String, input: java.io.InputStream,
                         isFont: (java.io.File) -> Boolean = ::readableFont): java.io.File {
        val tmp = java.io.File.createTempFile(IMPORT_PREFIX, ".tmp", dir)
        val to = java.io.File(dir, "$name.$ext")
        try {
            java.io.FileOutputStream(tmp).use { o -> input.copyTo(o, 1 shl 16); o.fd.sync() }
            if (!isFont(tmp)) error("the file is not a font")
            java.nio.file.Files.move(tmp.toPath(), to.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
        // the font is in place: a stale twin that can't go is no reason to report the import as failed
        runCatching { java.io.File(dir, "$name.${if (ext == "otf") "ttf" else "otf"}").delete() }
        return to
    }

    /**
     * Whether [f] begins as a font file does (TrueType, OpenType, PostScript in sfnt, a collection, WOFF/WOFF2) – the
     * cheap part of [readableFont], also what the JVM tests check.
     */
    internal fun fontHeader(f: java.io.File): Boolean = runCatching {
        val b = ByteArray(4)
        val n = f.inputStream().use { i -> var r = 0; while (r < 4) { val k = i.read(b, r, 4 - r); if (k < 0) break; r += k }; r }
        n == 4 && (b.contentEquals(byteArrayOf(0, 1, 0, 0)) || String(b, Charsets.ISO_8859_1) in setOf("OTTO", "true", "typ1", "ttcf", "wOFF", "wOF2"))
    }.getOrDefault(false)

    /** Whether [f] reads as a font: unlike Typeface.createFromFile, Font.Builder throws for data that isn't one. */
    internal fun readableFont(f: java.io.File): Boolean =
        fontHeader(f) && runCatching { android.graphics.fonts.Font.Builder(f).build() }.isSuccess
}

