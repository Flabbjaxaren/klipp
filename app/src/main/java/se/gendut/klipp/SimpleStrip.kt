package se.gendut.klipp

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitHorizontalTouchSlopOrCancellation
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.scrollBy
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import kotlinx.coroutines.launch
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.min
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt
import se.gendut.klipp.engine.TransitionType

/*
 * Simple mode's clip strip (first stage of the beginner editor, docs/simple-mode.md): the film as one row of clips –
 * the storyline (V1) – in place of the track timeline. It is a view, not a model: the clips are the editor's, a trim is
 * the magnetic timeline's own trim ([magTrim], one engine group = one undo step), and nothing here changes what simple
 * mode can't show (connected clips, other tracks, effects follow their clips as in advanced mode).
 */

/** What the strip shows and lets change – pure, so it is tested without a screen. */
object SimpleStripModel {
    /** The shortest a trim leaves a clip (s). */
    const val MIN_LEN = 0.1f

    /** The storyline: the clips on V1, in time order. */
    fun storyline(state: EditorState): List<Clip> {
        val v1 = state.tracks.videoRow(0)
        return state.clips.filter { it.track == v1 && it.kind.track == TrackKind.VIDEO }.sortedBy { it.start }
    }

    /** What a row under the clips holds: video over the film, titles, sound and music, or the captions. */
    enum class LaneKind { OVERLAY, TEXT, SOUND, CAPTIONS }

    /**
     * A row under the clips: one track's clips ([track] its row) – or the captions ([track] −1). Every track with
     * something on it is a row of its own, in the advanced timeline's order (the highest video track first, then A1, A2
     * …), so what simple mode shows is the project's own tracks.
     */
    data class Lane(val track: Int, val kind: LaneKind, val clips: List<Clip>, val captions: List<UiCaption> = emptyList(), val newLevel: Int = 1)

    /** [Lane.track] of the row offered while a video clip is dragged: a new layer (over all the others, or over the storyline). */
    const val NEW_LAYER = -2

    /**
     * The rows under the clips, as the simpler editors show their layers: a row per track with clips on it (its video,
     * titles, or the sound that isn't a video clip's own – that is part of its clip), then the captions. Empty tracks
     * are left out (they stay in the project).
     */
    fun lanes(state: EditorState): List<Lane> {
        val v1 = state.tracks.v1Row
        val links = state.clips.filter { it.kind.track == TrackKind.VIDEO }.mapNotNull { it.link }.toSet()
        val out = ArrayList<Lane>()
        for (row in state.tracks.indices) {
            if (row == v1) continue
            val cs = state.clips.filter { it.track == row && (it.kind.track == TrackKind.VIDEO || it.link == null || it.link !in links) }
                .sortedBy { it.start }
            if (cs.isEmpty()) continue
            val kind = when {
                state.tracks[row].kind == TrackKind.AUDIO -> LaneKind.SOUND
                cs.all { it.kind == ClipKind.TITLE } -> LaneKind.TEXT
                else -> LaneKind.OVERLAY
            }
            out += Lane(row, kind, cs)
        }
        val caps = state.captions.filter { !it.hidden }.sortedBy { it.start }
        if (caps.isNotEmpty()) out += Lane(-1, LaneKind.CAPTIONS, emptyList(), caps)
        return out
    }

    /** Clips the strip doesn't show at all: not in the storyline or a row, and not a shown video clip's own sound. */
    fun others(state: EditorState): Int {
        val shown = storyline(state) + lanes(state).flatMap { it.clips }
        val ids = shown.map { it.id }.toSet()
        val links = shown.filter { it.kind.track == TrackKind.VIDEO }.mapNotNull { it.link }.toSet()
        return state.clips.count { it.id !in ids && (it.link == null || it.link !in links) }
    }

    /** Clip [c] can go on row [lane] (its own kind of track; video also into the storyline, [main]). */
    fun fits(state: EditorState, c: Clip, lane: Lane?, main: Boolean): Boolean = when {
        main -> c.kind == ClipKind.VIDEO
        lane == null || lane.kind == LaneKind.CAPTIONS -> false
        lane.track == NEW_LAYER -> c.kind.track == TrackKind.VIDEO
        else -> state.tracks.getOrNull(lane.track)?.kind == c.kind.track
    }

    /** The magnetic model's lane for a drop on [lane] ([main]: the storyline, 0). */
    fun levelOf(state: EditorState, lane: Lane?, main: Boolean): Int = when {
        main -> 0
        lane == null -> 0
        lane.track == NEW_LAYER -> lane.newLevel
        else -> state.tracks.engineIndex(lane.track)
    }

    /**
     * Music and sound moved, trimmed or added in simple mode stay where they are put in the film – they don't hang on the
     * clip under them (a tune that jumps when a clip earlier in the film is shortened is what a beginner doesn't
     * expect). Kept as the magnetic timeline's "disconnected", part of the edit: the side state before it is returned
     * (null = unchanged) for the edit to undo with its step, and to put back when the edit doesn't happen.
     */
    fun pinInTime(state: EditorState, ids: Collection<Long>): MagSide? {
        val s = state.magSide
        if (ids.isEmpty() || s.disconnected.containsAll(ids)) return null
        state.magSide = s.copy(disconnected = s.disconnected + ids)
        state.props?.requestSave()
        return s
    }

    /**
     * Moves [c] to start near [toStart] on the magnetic model's lane [level] of its kind, as one undo step: into the
     * storyline (0, at the nearest edit point – what follows makes room), out of it (what follows closes up), or to
     * another place or track as a connected clip (stacked onto a free track when that one is taken).
     */
    fun moveTo(state: EditorState, c: Clip, toStart: Float, level: Int): Boolean {
        if (moveBlock(state, c) != null) return false
        val sideBefore = if (c.kind.track == TrackKind.AUDIO) pinInTime(state, listOf(c.id)) else null
        val dragged = if (state.linkedSelection) state.withPartners(listOf(c.id)) else setOf(c.id)
        return state.magEdit(Str.t(R.string.projectcontroller_undo_move), state.carried(dragged, all = true), dragged, sideBefore) {
            it.move(c.id, toStart.coerceAtLeast(0f), level, state.keepConnected)
        }
    }

    /** The storyline's edit point nearest to [t] (where a clip dropped there goes in). */
    fun insertPoint(line: List<Clip>, t: Float): Float =
        (listOf(0f) + line.flatMap { listOf(it.start, it.end) }).minByOrNull { abs(it - t) } ?: 0f

    /** How long a title or an adjustment clip can be made at most (s): it has no file to run out of. */
    const val FREE_TAIL = 600f

    /** A clip whose trimmed-off material can be brought back (a plain video or sound clip: not reversed, not a freeze frame). */
    fun canExtend(c: Clip): Boolean =
        (c.kind == ClipKind.VIDEO || c.kind == ClipKind.AUDIO || c.kind == ClipKind.MUSIC) && !c.reverse && !c.hold && c.srcLen > 0f

    private fun speed(c: Clip) = abs(c.speed).coerceAtLeast(1e-4f)

    /** Timeline seconds trimmed off the clip's start that can be brought back. */
    fun hiddenHead(c: Clip): Float = if (canExtend(c)) (c.srcIn / speed(c)).coerceAtLeast(0f) else 0f

    /** Timeline seconds after the clip's end, up to the file's end, that can be brought back. */
    fun hiddenTail(c: Clip): Float = when {
        canExtend(c) -> ((c.srcLen - c.srcIn) / speed(c) - c.length).coerceAtLeast(0f)
        // a title or an adjustment clip: as long as wanted
        c.kind == ClipKind.TITLE || c.kind == ClipKind.ADJUST -> (FREE_TAIL - c.length).coerceAtLeast(0f)
        else -> 0f
    }

    /**
     * A trim of [c]'s edge held to what the file has and to [MIN_LEN]: the start edge's [delta] > 0 cuts off, < 0
     * brings back; the end edge's > 0 lengthens, < 0 cuts off (the magnetic timeline's convention, [MagTimeline.trim]).
     */
    fun clamp(c: Clip, startEdge: Boolean, delta: Float): Float =
        if (startEdge) delta.coerceInSafe(-hiddenHead(c), c.length - MIN_LEN)
        else delta.coerceInSafe(-(c.length - MIN_LEN), hiddenTail(c))

    /**
     * [clamp], and held to the clip's transitions: what a transition takes of the clip stays in it (shortened, a
     * transition at each end still fits), and a transition into the next clip keeps the extra footage it shows past
     * the edit point (lengthened, the edge stops where that footage begins). The trim ripples, the clips still meet,
     * and the transition is put back where it was ([ProjectController]'s restore after a magnetic edit).
     */
    fun clamp(state: EditorState, c: Clip, startEdge: Boolean, delta: Float): Float {
        val d = clamp(c, startEdge, delta)
        val trs = state.transitions.filter { it.track == c.track && (it.to == c.id || it.from == c.id) }
        if (trs.isEmpty()) return d
        // (what of the clip the transitions at its start and its end cover, and what they show of it past its edges)
        val inT = trs.firstOrNull { it.to == c.id }
        val outT = trs.firstOrNull { it.from == c.id }
        val inside = (inT?.let { it.end - c.start } ?: 0f).coerceAtLeast(0f) + (outT?.let { c.end - it.start } ?: 0f).coerceAtLeast(0f)
        val before = inT?.takeIf { it.from != null }?.let { c.start - it.start }?.coerceAtLeast(0f) ?: 0f
        val after = outT?.takeIf { it.to != null }?.let { it.end - c.end }?.coerceAtLeast(0f) ?: 0f
        val shortest = (inside + MIN_LEN).coerceAtMost(c.length)
        return if (startEdge) d.coerceInSafe(-(hiddenHead(c) - before).coerceAtLeast(0f), c.length - shortest)
        else d.coerceInSafe(-(c.length - shortest), (hiddenTail(c) - after).coerceAtLeast(0f))
    }

    /** The clip's length after the trim. */
    fun lengthAfter(c: Clip, startEdge: Boolean, delta: Float): Float = if (startEdge) c.length - delta else c.length + delta

    /** Why simple mode leaves an edge or a clip alone (null = it can be trimmed / moved). */
    enum class Block { TRANSITION, LOCKED }

    fun block(state: EditorState, c: Clip, startEdge: Boolean): Block? {
        if (state.locked(c.track)) return Block.LOCKED
        return if (blockingTransitions(state, c, startEdge).isNotEmpty()) Block.TRANSITION else null
    }

    /**
     * The transitions that keep [c]'s edge from being trimmed in simple mode. In the storyline none: the trim ripples,
     * the two clips still meet and the transition stays ([clamp] keeps the footage it needs). On a row a trim parts the
     * clip from the one it is joined to – their transition would go. A fade in or out (nothing on its other side) goes
     * with its edge. And one on the track over the edge without clips of its own (the engine's from/to unknown).
     */
    fun blockingTransitions(state: EditorState, c: Clip, startEdge: Boolean): List<UiTransition> {
        val edge = if (startEdge) c.start else c.end
        val inLine = c.track == state.tracks.videoRow(0) && c.kind.track == TrackKind.VIDEO
        return state.transitions.filter { t ->
            (!inLine && (if (startEdge) t.to == c.id && t.from != null else t.from == c.id && t.to != null)) ||
                (t.from == null && t.to == null && t.track == c.track && edge >= t.start - 1e-3f && edge <= t.end + 1e-3f)
        }
    }

    /**
     * Why [c] can't be moved in simple mode: its track is locked. A clip joined to a neighbour by a transition moves and
     * takes the transition along, onto the same edge at its new place (see [carryTargets]) – it used to be refused.
     */
    fun moveBlock(state: EditorState, c: Clip): Block? = if (state.locked(c.track)) Block.LOCKED else null

    /**
     * Where [c] goes back in when dropped with its start at [toStart]: the magnetic timeline takes it out, closes up and
     * puts it back at the storyline's edit point nearest to [toStart] ([MagTimeline.move]). That edit point, in the
     * strip as it is now (with [c] still in it), for the marker shown while dragging.
     */
    fun dropPoint(line: List<Clip>, c: Clip, toStart: Float): Float {
        val rest = line.filter { it.id != c.id }
        // the storyline closed up without the clip: what came after it moves back by its length
        val shut = rest.map { if (it.start >= c.end - 1e-3f) it.start - c.length to it.end - c.length else it.start to it.end }
        val points = (listOf(0f) + shut.flatMap { listOf(it.first, it.second) }).distinct()
        val b = points.minByOrNull { abs(it - toStart) } ?: 0f
        // back to the strip as shown (with the clip): points after its old place lie its length later
        return if (b > c.start + 1e-3f) b + c.length else b
    }

    /** Moves [c] so that it starts near [toStart] (the nearest edit point), as one undo step; false = nothing changed. */
    fun move(state: EditorState, c: Clip, toStart: Float): Boolean {
        if (moveBlock(state, c) != null) return false
        return state.magMove(c, toStart, c.track, position = false, allTransitions = true)
    }

    /**
     * Whether [o]'s start is joined to the clip before it by a transition: no place to put a clip in – the transition
     * would go (dropped between the two, a moved clip took their cross dissolve away without a word).
     */
    fun joinedAtStart(state: EditorState, o: Clip): Boolean = state.transitions.any { it.to == o.id && it.from != null }

    /**
     * A place on a row where the strip shows a transition, or offers to add one: an edit point – two clips that meet
     * ([left] ends where [right] starts, at [t]) – with its transition or none, or a clip's fade in or out (the side
     * with nothing on it null).
     */
    data class Joint(val track: Int, val t: Float, val left: Long?, val right: Long?, val transition: UiTransition?)

    /** The [Joint]s of the row [track] holding [clips], in time order: every transition on it is one of them. */
    fun joints(state: EditorState, track: Int, clips: List<Clip>): List<Joint> {
        val trs = state.transitions.filter { it.track == track }
        val sorted = clips.sortedBy { it.start }
        val out = ArrayList<Joint>()
        val shown = HashSet<Long>()
        for (i in 0 until sorted.size - 1) {
            val a = sorted[i]
            val b = sorted[i + 1]
            if (abs(a.end - b.start) >= 0.02f) continue
            // (the transition between the two; or a fade at the edit point – into nothing – shown on it)
            val tr = trs.firstOrNull { it.from == a.id && it.to == b.id } ?: trs.firstOrNull { it.id !in shown && (it.to == b.id || it.from == a.id) }
            tr?.let { shown += it.id }
            out += Joint(track, b.start, a.id, b.id, tr)
        }
        val ids = sorted.map { it.id }.toSet()
        for (tr in trs) {
            if (tr.id in shown || ids.none { it == tr.from || it == tr.to }) continue
            val t = when (tr.anchor) { -1 -> tr.start; 1 -> tr.end; else -> tr.cut }
            out += Joint(track, t, tr.from, tr.to, tr)
        }
        return out.sortedBy { it.t }
    }

    /** One place earlier ([steps] -1) or later (+1) in the storyline (the screen reader's move). */
    fun moveBy(state: EditorState, c: Clip, steps: Int): Boolean {
        val line = storyline(state)
        val i = line.indexOfFirst { it.id == c.id }
        // (past places joined by a transition – see joinedAtStart)
        var j = i + steps
        while (true) {
            val o = line.getOrNull(j) ?: return false
            val after = if (steps < 0) o else line.getOrNull(j + 1)
            if (after == null || after.id == c.id || !joinedAtStart(state, after)) break
            j += steps
        }
        val other = line.getOrNull(j) ?: return false
        // earlier: where the clip before starts; later: after the next one, once the clip is out (the next starts where it did)
        return move(state, c, if (steps < 0) other.start else other.end - c.length)
    }

    /** Trims [c]'s edge by [delta] (clamped) as one undo step; false = nothing changed. */
    fun trim(state: EditorState, c: Clip, startEdge: Boolean, delta: Float): Boolean {
        if (block(state, c, startEdge) != null) return false
        val d = clamp(state, c, startEdge, delta)
        if (abs(d) < 1e-4f) return false
        val sideBefore = if (c.kind.track == TrackKind.AUDIO) pinInTime(state, listOf(c.id)) else null
        return state.magTrim(c.id, startEdge, d, sideBefore)
    }

    /** Brings back everything trimmed off [c]'s start (or end), as one undo step (a clip from a file only). */
    fun restore(state: EditorState, c: Clip, startEdge: Boolean): Boolean = canExtend(c) &&
        if (startEdge) trim(state, c, true, -hiddenHead(c)) else trim(state, c, false, hiddenTail(c))

    /** m:ss (a clip under 10 s also with tenths, "0:06.4" – the decimal mark of the language). */
    fun clock(sec: Float): String {
        val s = sec.coerceAtLeast(0f)
        val whole = s.toInt()
        val base = "%d:%02d".format(whole / 60, whole % 60)
        return if (s < 10f) base + java.text.DecimalFormatSymbols.getInstance().decimalSeparator + ((s - whole) * 10).toInt().coerceIn(0, 9) else base
    }
}

/** Where scrubbing the strip gives a click: every clip's start and end, the film's start and end. */
internal fun scrubStops(state: EditorState, total: Float): List<Float> =
    (listOf(0f, total) + state.clips.filter { it.id !in state.removing }.flatMap { listOf(it.start, it.end) }).distinct()

/** The stop the playhead at [t] snaps to – within [within] seconds of it, the nearest – or null. */
internal fun scrubSnap(state: EditorState, total: Float, t: Float, within: Float): Float? =
    scrubStops(state, total).minByOrNull { abs(it - t) }?.takeIf { abs(it - t) < within }

/**
 * The scrubbed playhead at [t] with the stops as soft detents: drawn towards a stop within [within] of it – slowing as
 * it comes, all but still on it, then easing away – with no corner anywhere (a smoothstep: the playhead's speed goes
 * smoothly from the finger's to nothing and back; holding it on the stop and then letting it catch up was a jerk, a
 * plain snap a jump). Returns the time and the stop it is caught by (null = none): close enough for the click.
 */
internal fun scrubDetent(state: EditorState, total: Float, t: Float, within: Float): Pair<Float, Float?> {
    val stop = scrubSnap(state, total, t, within) ?: return t to null
    val d = t - stop
    val u = abs(d) / within
    val k = u * u * (3f - 2f * u)
    return (stop + d * k) to (if (u < CATCH) stop else null)
}

/** The strip: the storyline's clips with their frames, the playhead, selection and the selected clip's trim handles. */
@Composable
internal fun SimpleStrip(state: EditorState, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val density = LocalDensity.current
    val stripScope = androidx.compose.runtime.rememberCoroutineScope()
    val line = SimpleStripModel.storyline(state)
    val others = SimpleStripModel.others(state)
    val audioOnly = line.isEmpty() && state.clips.isNotEmpty() && state.clips.all { it.kind.track == TrackKind.AUDIO }
    // no storyline yet (titles, captions and sound have their own rows): the first clip is offered where it will land, at zero
    val noLine = line.isEmpty()
    // Include sound past V1. Keep the existing minimum scale for films and the empty strip.
    val total = state.projectEnd.let { if (audioOnly && it > 0f) it else maxOf(it, 1f) }
    val lanes = SimpleStripModel.lanes(state)
    val laneClips = lanes.flatMap { it.clips }
    // (a clip in the storyline or on a row: its handles and the line over the strip)
    val selected = line.firstOrNull { it.id == state.selected } ?: laneClips.firstOrNull { it.id == state.selected }
    var blocked by remember { mutableStateOf<SimpleStripModel.Block?>(null) }
    // the edge a block was met at (clip, its start edge): what the dialog's Remove takes away
    var blockedEdge by remember { mutableStateOf<Pair<Long, Boolean>?>(null) }
    // the edge being dragged and how far (clamped), for the live feedback; null = no drag
    var dragEdge by remember { mutableStateOf<Boolean?>(null) }
    var dragDelta by remember { mutableFloatStateOf(0f) }
    // where the playhead goes once a trim has landed: the monitor seeks when the playhead changes, so it moves only
    // after the edit (set before, the seek ran on the old timeline and the picture stayed from it)
    var landing by remember { mutableStateOf<Float?>(null) }
    // a storyline move let go: where its clips are shown until the edit has landed (or a while, if nothing changed)
    var landingStarts by remember { mutableStateOf<Map<Long, Float>>(emptyMap()) }
    LaunchedEffect(state.clips) { landingStarts = emptyMap() }
    LaunchedEffect(landingStarts) { if (landingStarts.isNotEmpty()) { kotlinx.coroutines.delay(1500); landingStarts = emptyMap() } }
    LaunchedEffect(state.clips) { landing?.let { state.playhead = it; landing = null } }
    RemovalsAtOnce(state)
    // a clip held and dragged to a new place (the long press starts it), and how far
    var movingId by remember { mutableStateOf<Long?>(null) }
    // a swipe down cutting a clip: where (the red line)
    var knife by remember { mutableStateOf<KnifeMark?>(null) }
    var movingDx by remember { mutableFloatStateOf(0f) }
    var movingDy by remember { mutableFloatStateOf(0f) }
    // where on the clip it was taken hold of (px from its start): for the scroll at the strip's edge
    var movingGrab by remember { mutableFloatStateOf(0f) }
    // where the finger was in the strip when the clip was taken (px from the strip's top): for the row it is over
    var movingFingerY by remember { mutableFloatStateOf(0f) }
    // the zoom (1 = the whole film in view; negative = not set yet: at least 32 dp a second) and where a pinch is
    // centred (null = keep the playhead in place)
    var zoom by remember { mutableFloatStateOf(-1f) }
    // the zoom in use and the most it can be (worked out with the strip's width; read by the pinch)
    var zoomNow by remember { mutableFloatStateOf(1f) }
    var maxZoom by remember { mutableFloatStateOf(24f) }
    // Where the strip is: the time (s) scrolled out at its left. A number of its own – not a scrolling container's whole
    // pixels – so a pinch sets the zoom and the place in one go (set a frame apart, the strip slid sideways while it
    // zoomed), and nothing but the gestures below moves it. With the centred line it isn't used: the strip's place is
    // the playhead's, worked out as it is drawn – the two can't be out of step.
    var viewT by remember { mutableFloatStateOf(0f) }
    // (for the pinch, from the last layout: px a second at zoom 1, the room before the film, the strip's width, the
    // furthest it scrolls in s)
    val geo = remember { floatArrayOf(1f, 0f, 1f, 0f) }
    // the trim handles on the screen (start, end), for the large loupe over the one dragged
    var origin by remember { mutableStateOf(Offset.Zero) }
    val handles = remember { arrayOf(androidx.compose.ui.geometry.Rect.Zero, androidx.compose.ui.geometry.Rect.Zero) }
    Box(modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
    Column(Modifier.fillMaxSize().testTag("simpleStrip")) {
        // what is going on: the drag's result, the selected clip's choices, or how to start
        StripInfo(state, selected, dragEdge, dragDelta, moving = movingId != null, onOpenAdvanced = { state.switchMode(false) },
            // (only when zoomed in past the whole film – a short film fits from the start)
            onOverview = if (zoomNow <= 1.01f) null else ({ zoom = 1f }))
        SimpleTip()
        if (noLine && lanes.any { it.kind == SimpleStripModel.LaneKind.OVERLAY }) {
            // the film is only on other tracks: the strip can't show it – left as it is
            AdvancedOnly(stringResource(R.string.simple_only_other_tracks)) { state.switchMode(false) }
            return@Column
        }
        // the strip takes all the room down to the bar (the rows under the clips are in it): a drag anywhere scrolls it
        BoxWithConstraints(
            Modifier.fillMaxWidth().weight(1f).heightIn(min = RULER_H + MAIN_H + LANE_STEP + 8.dp)
                // two fingers: zoom about the playhead – it stays where it is on the screen, so nothing slides sideways
                // (out of view: about where the fingers first were). The fingers' own drift moves nothing.
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                        var anchor = Float.NaN
                        var many = false
                        do {
                            val ev = awaitPointerEvent(PointerEventPass.Initial)
                            // (a third finger ends it, also one beside the strip – the editor has taken the event then: three do nothing in Klipp)
                            if (ev.changes.count { it.pressed } > 2 || ev.changes.any { it.isConsumed }) many = true
                            if (!many && ev.changes.count { it.pressed } == 2) {
                                val z = ev.calculateZoom()
                                if (z != 1f) {
                                    // (from the zoom just set: several moves can come before the strip is laid out again)
                                    val was = if (zoom > 0f) zoom else zoomNow
                                    val now = (was * z).coerceIn(1f, maxZoom)
                                    if (!state.centerPlayhead && now != was) {
                                        val (fit, sidePx, viewPx, maxT) = geo
                                        val v0 = viewT.coerceIn(0f, maxT)
                                        if (anchor.isNaN()) {
                                            val line = sidePx + (state.playhead - v0) * fit * was
                                            anchor = if (line in 0f..viewPx) line else ev.calculateCentroid(useCurrent = false).x
                                        }
                                        // the time at the anchor stays at the anchor
                                        val ta = v0 + (anchor - sidePx) / (fit * was)
                                        viewT = (ta - (anchor - sidePx) / (fit * now)).coerceAtLeast(0f)
                                    }
                                    zoom = now
                                    // a click when the pinch reaches the whole film or the closest zoom
                                    if ((zoom == 1f || zoom == maxZoom) && zoom != was) haptics.press()
                                    ev.changes.forEach { it.consume() }
                                }
                            }
                        } while (ev.changes.any { it.pressed })
                    }
                }
                .testTag("simpleStrip:zoomable")
        ) {
            val viewPx = with(density) { maxWidth.toPx() }
            // the centred playhead: the strip moves under a still line in the middle (half a view of room at each end)
            val centered = state.centerPlayhead
            val side = if (centered) maxWidth / 2 else 24.dp
            val sidePx = with(density) { side.toPx() }
            // zoom 1: the whole film in view, however long (the overview); at first at least 32 dp a second, so clips
            // are big enough to take hold of; zoomed in up to 400 dp a second
            val fit = with(density) { (maxWidth - 48.dp).toPx() } / total
            zoomNow = if (zoom > 0f) zoom else maxOf(1f, with(density) { 32.dp.toPx() } / fit)
            maxZoom = maxOf(1f, with(density) { 400.dp.toPx() } / fit)
            val pps = fit * zoomNow
            // the strip's place, in px (see [viewT]); and moving it by [px] (returns how far it went)
            val contentPx = total * pps + sidePx * 2 + (if (centered) 0f else with(density) { 88.dp.toPx() })
            val maxT = if (centered) 0f else maxOf(0f, contentPx - viewPx) / pps
            geo[0] = fit; geo[1] = sidePx; geo[2] = viewPx; geo[3] = maxT
            fun scrollPx(): Float = if (centered) state.playhead.coerceIn(0f, total) * pps else viewT.coerceIn(0f, maxT) * pps
            fun panBy(px: Float): Float {
                if (centered) {
                    val a = state.playhead.coerceIn(0f, total); val b = (a + px / pps).coerceIn(0f, total)
                    state.playhead = b
                    return (b - a) * pps
                }
                val a = viewT.coerceIn(0f, maxT); val b = (a + px / pps).coerceIn(0f, maxT)
                viewT = b
                return (b - a) * pps
            }
            if (!centered) {
                // playing: the playhead stays in view
                LaunchedEffect(state.playhead, state.playing) {
                    if (!state.playing) return@LaunchedEffect
                    val x = sidePx + state.playhead * pps - scrollPx()
                    if (x < 0f || x > viewPx - sidePx * 2) viewT = ((sidePx + state.playhead * pps - viewPx / 3) / pps).coerceIn(0f, maxT)
                }
                // a clip selected out of view (the dock, a search, a test) comes into view
                // (when it is selected – not at every zoom step: that pulled the strip to the clip during a pinch)
                LaunchedEffect(state.selected) {
                    val c = line.firstOrNull { it.id == state.selected } ?: return@LaunchedEffect
                    val a = sidePx + c.start * pps - scrollPx()
                    val b = sidePx + c.end * pps - scrollPx()
                    if (a < 0f || b > viewPx) {
                        val to = ((sidePx + (c.start + c.end) / 2 * pps - viewPx / 2) / pps).coerceIn(0f, maxT)
                        androidx.compose.animation.core.animate(viewT.coerceIn(0f, maxT), to, animationSpec = androidx.compose.animation.core.spring(1f, 300f)) { v, _ -> viewT = v }
                    }
                }
            }
            // the centred line turned off: the playhead stays in view (the strip's own place takes over)
            val wasCentered = remember { booleanArrayOf(centered) }
            LaunchedEffect(centered) {
                if (wasCentered[0] && !centered) viewT = ((sidePx + state.playhead * pps - viewPx / 2) / pps).coerceIn(0f, maxT)
                wasCentered[0] = centered
            }
            // the rows, in the timeline's order: the video tracks over the storyline (the highest on top – what lies
            // higher covers what is under it, as in the picture), the sound tracks and the captions under it. While a
            // video clip is dragged and nothing lies over the film yet, a row to drop it on opens just over the storyline.
            val moving = (line + laneClips).firstOrNull { it.id == movingId }
            val videoLanes = lanes.filter { l -> l.track >= 0 && state.tracks.getOrNull(l.track)?.kind == TrackKind.VIDEO }
            // a new layer while a video clip (or a title) is dragged: a place to drop it at the strip's top, over the
            // ruler – over all the layers (so a layer can be laid over another), or just over the storyline when there
            // are none. (Nothing moves to make room: a row opening under the finger put the clip over another row.)
            val hasLayers = lanes.any { it.kind == SimpleStripModel.LaneKind.OVERLAY }
            val topLevel = (videoLanes.maxOfOrNull { state.tracks.engineIndex(it.track) } ?: 0) + 1
            fun offersNew(m: Clip?) = m != null && m.kind.track == TrackKind.VIDEO && topLevel < MAX_VIDEO_TRACKS
            val offerNew = offersNew(moving)
            val newRow = SimpleStripModel.Lane(SimpleStripModel.NEW_LAYER, SimpleStripModel.LaneKind.OVERLAY, emptyList(), newLevel = if (hasLayers) topLevel else 1)
            val above = videoLanes
            val under = lanes.filter { it !in above }
            val mainTop = RULER_H + LANE_STEP * above.size
            val underTop = mainTop + MAIN_H + 8.dp
            fun laneY(lane: SimpleStripModel.Lane): androidx.compose.ui.unit.Dp {
                val a = above.indexOf(lane)
                return if (a >= 0) RULER_H + LANE_STEP * a else underTop + LANE_STEP * under.indexOf(lane)
            }
            // all the rows, however many: the strip scrolls up and down when they don't fit
            // (with something selected the selection's chip lies over the strip's foot: room under the last row, so it can
            // come up over the chip – the captions' row lay half under it, its start handle hidden)
            val chipRoom = if (state.selected != null || state.selectedCaption != null || state.groupSelected) CHIP_ROOM else 0.dp
            val contentH = maxOf(maxHeight, underTop + LANE_STEP * under.size + chipRoom)
            // (the playhead's line runs down through the rows)
            val lineH = contentH - 22.dp
            val rulerPx = with(density) { RULER_H.toPx() }
            val mainTopPx = with(density) { mainTop.toPx() }
            val underTopPx = with(density) { underTop.toPx() }
            val laneStepPx = with(density) { LANE_STEP.toPx() }
            val edgePx = with(density) { 6.dp.toPx() }
            val mainHPx = with(density) { MAIN_H.toPx() }
            // where a dragged clip would go with the finger at [fy]: into the storyline, onto a new layer (the strip's
            // top), or onto the row under the finger (over or under the storyline). Worked out again when it is dropped:
            // the finger can move on before the strip is drawn again
            fun overMainAt(fy: Float, m: Clip?) = m != null && fy >= mainTopPx - edgePx && fy < mainTopPx + mainHPx + edgePx
            fun overNewAt(fy: Float, m: Clip?) = offersNew(m) && fy < (if (above.isEmpty()) mainTopPx - edgePx else rulerPx)
            fun overLaneAt(fy: Float, m: Clip?): SimpleStripModel.Lane? = when {
                m == null || overMainAt(fy, m) -> null
                overNewAt(fy, m) -> newRow
                fy < mainTopPx -> above.getOrNull(((fy - rulerPx) / laneStepPx).toInt().coerceIn(0, (above.size - 1).coerceAtLeast(0)))
                else -> under.getOrNull(((fy - underTopPx) / laneStepPx).toInt().coerceAtLeast(0))
            }
            // the magnet: a clip put on a row snaps its start or end to an edge of any row's clips, or to the playhead
            // (its start and the edge it caught; nothing near: the start as dragged and no edge)
            val snapSec = with(density) { 12.dp.toPx() } / pps
            fun edgesBut(c: Clip, playhead: Boolean) = (listOf(0f) + (if (playhead) listOf(state.playhead) else emptyList()) +
                (line + laneClips).filter { it.id != c.id && (c.link == null || it.link != c.link) }.flatMap { listOf(it.start, it.end) })
            fun snapOf(m: Clip, ts: Float): Pair<Float, Float?> {
                var best: Float = ts
                var bestD = snapSec
                var edge: Float? = null
                for (e in edgesBut(m, true)) {
                    if (abs(ts - e) < bestD) { bestD = abs(ts - e); best = e; edge = e }
                    if (abs(ts + m.length - e) < bestD) { bestD = abs(ts + m.length - e); best = e - m.length; edge = e }
                }
                return best.coerceAtLeast(0f) to edge
            }
            val fingerY = movingFingerY + movingDy
            val overMain = overMainAt(fingerY, moving)
            val overNew = overNewAt(fingerY, moving)
            val overLane = overLaneAt(fingerY, moving)
            val targetOk = moving != null && SimpleStripModel.fits(state, moving, overLane, overMain)
            val toStart = moving?.let { it.start + movingDx / pps }
            // (the finger on the strip, s)
            val fingerT = moving?.let { it.start + (movingDx + movingGrab) / pps }
            val snap = if (moving == null || toStart == null || overMain || !targetOk) null else snapOf(moving, toStart)
            val snapStart = snap?.first
            val snapEdge = snap?.second
            // every connected clip and the storyline clip it hangs on (they move with it)
            val hangers = remember(state.clips, state.magSide, state.tracks) { runCatching { state.mag().hangers() }.getOrDefault(emptyMap()) }
            // the storyline as it will be when the held clip is let go here: the others move aside (or close up), its own
            // place a gap of its length. Lifted out of the storyline, they go back – its old place stands empty.
            // Where it goes is read from the finger [tf] (s, on the strip as it is): before the first clip whose middle lies
            // past it, else after the last – at the film's end too. The clips connected to a storyline clip move with it.
            fun filmIf(m: Clip?, tf: Float?, main: Boolean, ok: Boolean): Map<Long, Float> {
                if (m == null || tf == null || !main || !ok) return emptyMap()
                val others = line.filter { it.id != m.id }
                val inLine = others.size < line.size
                // (in the storyline closed up without it)
                fun shut(o: Clip) = if (inLine && o.start >= m.end - 1e-3f) o.start - m.length else o.start
                var before = others.firstOrNull { (it.start + it.end) / 2f > tf }
                // (not between two clips joined by a transition: the next place after it – see joinedAtStart)
                while (before != null && SimpleStripModel.joinedAtStart(state, before)) before = others.getOrNull(others.indexOf(before) + 1)
                val p = before?.let { shut(it) } ?: (others.maxOfOrNull { shut(it) + it.length } ?: 0f)
                val film = others.associate { o -> o.id to (if (shut(o) >= p - 1e-3f) shut(o) + m.length else shut(o)) } + (m.id to p)
                // the connected clips: with the storyline clip they hang on, as far as it moves
                val hung = hangers.mapNotNull { (id, parent) ->
                    val c = laneClips.firstOrNull { it.id == id } ?: return@mapNotNull null
                    val to = parent?.let { film[it] } ?: return@mapNotNull null
                    val from = line.firstOrNull { it.id == parent }?.start ?: return@mapNotNull null
                    if (id == m.id || abs(to - from) < 1e-4f) null else id to c.start + (to - from)
                }
                return film + hung
            }
            // a clip dropped: to another place on its row (the storyline's own reorder), or onto another row
            fun drop(id: Long, cancelled: Boolean) {
                val dx = if (cancelled) 0f else movingDx
                val grab = movingGrab
                val fy = movingFingerY + movingDy
                movingId = null; movingDx = 0f; movingDy = 0f
                // (the clip as it is now – not as its tile was drawn)
                val now = state.clips.firstOrNull { it.id == id } ?: return
                if (cancelled) return
                val main = overMainAt(fy, now)
                val lane = overLaneAt(fy, now)
                val ok = SimpleStripModel.fits(state, now, lane, main)
                val inLine = line.any { it.id == id }
                val sameRow = !ok || (main && inLine) || (!main && lane?.track == now.track)
                if (sameRow && abs(dx) <= 1f) return
                val b = SimpleStripModel.moveBlock(state, now)
                if (b != null) { haptics.heavy(); blocked = b; return }
                val raw = now.start + dx / pps
                // into the storyline: the place the finger shows (as while it was held); onto a row: as dragged, snapped
                val film = if (main) filmIf(now, now.start + (dx + grab) / pps, true, ok) else emptyMap()
                // (its place in the film closed up without it is what the move takes: it looks for the nearest edit point
                // there – given the place in the film as it stands, a clip moved later could land a cut too far)
                val at = film[now.id] ?: if (!main && ok) snapOf(now, raw).first else raw
                // the storyline stays shown as it will be until the move has landed (back and forth otherwise)
                if (main) landingStarts = film
                val done = when {
                    sameRow && inLine -> SimpleStripModel.move(state, now, at)
                    sameRow -> SimpleStripModel.moveTo(state, now, at, state.tracks.engineIndex(now.track))
                    else -> SimpleStripModel.moveTo(state, now, at, SimpleStripModel.levelOf(state, lane, main))
                }
                if (done) haptics.confirm()
            }
            // the playhead moved by a finger (dragged along the clips, or the strip under the centred line): soft detents at
            // the cuts, a click as one catches it. Returns how far the playhead went, in px.
            val flingJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
            // the cut the playhead is caught on: shown as the timeline shows a snap – a line that lights up with a glow
            // (kept drawn while the glow fades out after it has let go)
            var snapAt by remember { mutableStateOf<Float?>(null) }
            var snapShown by remember { mutableStateOf<Float?>(null) }
            val snapGlow = remember { Animatable(0f) }
            LaunchedEffect(snapAt) {
                val s = snapAt
                if (s != null) {
                    snapShown = s
                    snapGlow.snapTo(1.6f)
                    snapGlow.animateTo(1f, Springs.pop())
                } else {
                    snapGlow.animateTo(0f, tween(160))
                    snapShown = null
                }
            }
            // (a run or a settle ends when the film starts playing or the zoom changes: it went on writing the playhead)
            LaunchedEffect(state.playing, pps) {
                if (state.playing || flingJob[0]?.isActive == true) flingJob[0]?.cancel()
                if (state.playing) snapAt = null
            }
            val caught = remember { floatArrayOf(Float.NaN) }
            fun scrubTo(raw: Float, within: Float): Float {
                val (t, found) = scrubDetent(state, total, raw, within)
                // (a cut caught stays caught until the finger is well away from it – resting at the edge of the catch
                // it was caught and let go over and over: a buzz of clicks, the line flickering)
                val held = if (caught[0].isNaN()) null else caught[0]
                val stop = if (held != null && abs(raw - held) < within * CATCH * STICKY_RELEASE) held else found
                if (stop != held) { if (stop != null) haptics.press(); caught[0] = stop ?: Float.NaN; snapAt = stop }
                val was = state.playhead
                state.playhead = t
                return (t - was) * pps
            }
            // let go: near a cut the playhead settles on it, the last pixels gliding
            // (the snap line stays a moment on the cut it settled on, then goes)
            suspend fun settle(within: Float) {
                try {
                    val stop = scrubSnap(state, total, state.playhead, within) ?: return
                    if (stop != state.playhead) {
                        if (snapAt != stop) haptics.press()
                        snapAt = stop
                        androidx.compose.animation.core.animate(state.playhead, stop, animationSpec = androidx.compose.animation.core.spring(1f, 600f)) { v, _ -> state.playhead = v }
                        state.playhead = stop
                    }
                    snapAt = stop
                    kotlinx.coroutines.delay(SNAP_HOLD_MS)
                } finally { snapAt = null; caught[0] = Float.NaN }
            }
            // let go moving ([v] px a second, + = later in the film): it runs on, slowing
            suspend fun runOn(v: Float, step: (Float) -> Float) {
                var last = 0f
                runOut(0f, v, density.density) { value ->
                    val d = value - last; last = value
                    d == 0f || step(d) != 0f
                }
            }
            // without the centred line the scrubbed playhead is kept in view: as it comes to the strip's edge the strip
            // goes along – never faster than the playhead itself moved ([moved] px), so nothing leaps
            var scrubX by remember { mutableStateOf<Float?>(null) }
            // (the scrubbed playhead's own place before the detents, s)
            val scrubRaw = remember { floatArrayOf(0f) }
            // (which way the finger last moved: +1 right, −1 left – the edge carries only a finger going into it or resting
            // there, not one on its way out: dragged back from the right edge the carry pushed the playhead forward while
            // the finger pulled it back, and at a cut the picture flickered between the clips on both sides)
            val scrubDir = remember { floatArrayOf(0f) }
            fun keepInView(moved: Float) {
                val margin = with(density) { 40.dp.toPx() }
                val x = sidePx + state.playhead * pps - scrollPx()
                if (moved > 0f && x > viewPx - margin) panBy(minOf(moved, x - (viewPx - margin)))
                else if (moved < 0f && x < margin) panBy(maxOf(moved, x - margin))
            }
            // the finger held at the strip's edge: the playhead goes on that way, the strip with it
            LaunchedEffect(scrubX != null, pps) {
                if (scrubX == null) return@LaunchedEffect
                val edge = with(density) { 48.dp.toPx() }
                // (at most 7 dp a frame – about 420 dp a second – reached gently: deeper in the edge is faster, and it
                // gathers speed over a third of a second; at full speed at once the strip seemed to leap)
                val most = with(density) { 7.dp.toPx() }
                val within = with(density) { SNAP_REACH.toPx() } / pps
                var heldFrames = 0
                while (true) {
                    val fx = scrubX ?: break
                    val depth = when {
                        fx > viewPx - edge -> ((fx - (viewPx - edge)) / edge).coerceIn(0f, 1f)
                        fx < edge -> -((edge - fx) / edge).coerceIn(0f, 1f)
                        else -> 0f
                    }.let { d -> if (d * scrubDir[0] < 0f) 0f else d }
                    val ease = (heldFrames / 20f).coerceAtMost(1f)
                    val step = most * kotlin.math.sign(depth) * depth * depth * ease
                    val next = (scrubRaw[0] + step / pps).coerceIn(0f, total)
                    val atEnd = (depth > 0f && scrubRaw[0] >= total) || (depth < 0f && scrubRaw[0] <= 0f)
                    if (depth != 0f && !atEnd) {
                        // (the first steps of the ramp can be too small to move it: the ramp goes on all the same)
                        heldFrames++
                        if (next != scrubRaw[0]) { scrubRaw[0] = next; keepInView(scrubTo(next, within)) }
                        withFrameNanos { }
                    }
                    // away from the edges (or at the film's end): wait for the finger to move
                    else { heldFrames = 0; snapshotFlow { scrubX }.first { it != fx } }
                }
            }
            // a clip held near the strip's edge: the strip scrolls that way (the clip stays under the finger)
            LaunchedEffect(movingId, pps) {
                val c = (line + laneClips).firstOrNull { it.id == movingId } ?: return@LaunchedEffect
                val edge = with(density) { 56.dp.toPx() }
                val most = with(density) { 14.dp.toPx() }
                while (movingId == c.id) {
                    val finger = sidePx + c.start * pps + movingDx + movingGrab - scrollPx()
                    val step = when {
                        finger > viewPx - edge -> most * ((finger - (viewPx - edge)) / edge).coerceIn(0.2f, 1f)
                        finger < edge -> -most * ((edge - finger) / edge).coerceIn(0.2f, 1f)
                        else -> 0f
                    }
                    val moved = if (step != 0f) panBy(step) else 0f
                    if (moved != 0f) { movingDx += moved; withFrameNanos { } }
                    // nothing to scroll (away from the edges, or at the strip's end): wait for the finger to move
                    else { val at = movingDx; snapshotFlow { movingDx to movingId }.first { it.first != at || it.second != c.id } }
                }
            }
            // (simple mode's clicks are the key click: a tick is too faint on many phones to be felt)
            LaunchedEffect(snapEdge) { if (snapEdge != null) haptics.press() }
            // a click when a held clip goes over another row (or into the storyline, or to a new layer), and when its
            // place in the storyline moves to another edit point
            val preview = filmIf(moving, fingerT, overMain, targetOk)
            val dropAt = moving?.let { preview[it.id] }
            val target = if (moving == null) null else Triple(overMain, overNew, overLane)
            val moved = remember { arrayOfNulls<Any>(2) }
            LaunchedEffect(target, dropAt) {
                if (moving != null && (moved[0] != null || moved[1] != null) && (moved[0] != target || moved[1] != dropAt)) haptics.press()
                moved[0] = target; moved[1] = dropAt
            }
            // (the clip shown where it will land: at the snapped place)
            fun shownAt(c: Clip) = Offset(if (snapStart != null) (snapStart - c.start) * pps else movingDx, movingDy)
            // a trimmed edge snaps the same way (not to the playhead: it follows the edge while trimming)
            fun snapTrim(c: Clip, from: Float): (Float) -> Float? = { t -> FineTrim.points(edgesBut(c, false), from, pps / density.density).minByOrNull { abs(it - t) }?.takeIf { abs(it - t) < snapSec * FineTrim.slowest(pps / density.density) } }
            // more rows over the storyline than fit: it starts in view (the rows over it a swipe down away)
            val vscroll = rememberScrollState()
            val viewH = with(density) { maxHeight.toPx() }
            LaunchedEffect(above.size, viewH) {
                val needed = mainTopPx + with(density) { (MAIN_H + 16.dp).toPx() } - viewH
                if (needed > vscroll.value) vscroll.scrollTo(needed.roundToInt())
            }
            // a row's clip or caption selected: its row comes up into view, clear of the selection's chip
            LaunchedEffect(state.selected, state.selectedCaption) {
                val lane = lanes.firstOrNull { l -> l.clips.any { it.id == state.selected } || l.captions.any { it.id == state.selectedCaption } }
                    ?.takeIf { it in under } ?: return@LaunchedEffect
                // (a frame for the room under the rows to be laid out)
                withFrameNanos { }
                val bottom = with(density) { (laneY(lane) + LANE_H + 6.dp).toPx() }
                val clear = viewH - with(density) { CHIP_ROOM.toPx() }
                if (bottom > vscroll.value + clear) vscroll.animateScrollTo((bottom - clear).roundToInt())
            }
            // where each layer hangs on the storyline: a pin and a thin line to the clip (music added here has none –
            // it stays where it is in the film)
            val conns = remember(state.clips, state.magSide, state.tracks) {
                runCatching { state.mag().connections() }.getOrDefault(emptyList()).filter { it.parent != null }.associateBy { it.clip }
            }
            // (the add tile after the last clip)
            val contentW = with(density) { (total * pps).toDp() } + side * 2 + (if (centered) 0.dp else 88.dp)
            Box(Modifier.fillMaxSize().verticalScroll(vscroll).testTag("simpleStrip:rows")) {
            // The strip's one sideways gesture, read on this still box (the clips move inside it – read on them, the
            // finger's place moved with the strip it was moving). A clip's own drags – its edges, a hold, a swipe down to
            // cut – come first.
            //  · the centred line: a drag anywhere moves the film under the line
            //  · otherwise: along the ruler, the rows over the film or its clips it moves the playhead – by the finger's
            //    way from where it is, never to the finger; under the clips it moves the strip
            // The playhead has soft detents at the cuts; let go, it settles on a cut near it; let go moving, the film (or
            // the strip) runs on.
            Box(
                Modifier.fillMaxWidth().height(contentH).clipToBounds()
                    .semantics { scrollBy { x, _ -> panBy(x) != 0f } }
                    .pointerInput(pps, sidePx, mainTopPx, centered, total, maxT) {
                        val bottom = mainTopPx + MAIN_H.toPx()
                        val within = SNAP_REACH.toPx() / pps
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            // (a run or a settle still going on stops where it is: the new touch takes over)
                            flingJob[0]?.cancel()
                            var over = 0f
                            val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { ch, o -> ch.consume(); over = o } ?: return@awaitEachGesture
                            if (dragEdge != null) return@awaitEachGesture
                            state.playing = false
                            // (from where the drag began, past the touch slop: the slop's own way isn't added at once)
                            var lastX = drag.position.x - over
                            // (a finger held still wanders: the playhead doesn't, see FingerLeash)
                            val leash = FingerLeash.of(this)
                            val vt = androidx.compose.ui.input.pointer.util.VelocityTracker()
                            val tracking = centered || down.position.y < bottom
                            if (tracking) state.scrubFinger = true
                            try { when {
                                centered -> {
                                    var raw = state.playhead.coerceIn(0f, total)
                                    fun to(x: Float, ms: Long) {
                                        vt.addPosition(ms, Offset(x, 0f))
                                        val held = leash.at(x, ms)
                                        raw = (raw - (held - lastX) / pps).coerceIn(0f, total); lastX = held
                                        scrubTo(raw, within)
                                    }
                                    leash.start(lastX, drag.uptimeMillis)
                                    to(drag.position.x, drag.uptimeMillis)
                                    var upMs = drag.uptimeMillis
                                    val ended = horizontalDrag(drag.id) { ch -> ch.consume(); upMs = ch.uptimeMillis; to(ch.position.x, ch.uptimeMillis) }
                                    upMs = currentEvent.changes.firstOrNull { it.id == drag.id }?.uptimeMillis ?: upMs
                                    if (ended) { val x = leash.lift(upMs); raw = (raw - (x - lastX) / pps).coerceIn(0f, total); lastX = x; scrubTo(raw, within) }
                                    val v = if (ended && !leash.resting(upMs)) -vt.calculateVelocity().x else 0f
                                    flingJob[0] = stripScope.launch { runOn(v) { d -> panBy(d) }; settle(within) }
                                }
                                down.position.y < bottom -> {
                                    // (the playhead out of view: the thumb takes it where it came down – the strip doesn't
                                    // jump to show it, and no line is seen to leap)
                                    val lineX = sidePx + state.playhead * pps - scrollPx()
                                    scrubRaw[0] = if (lineX < 0f || lineX > viewPx) ((scrollPx() + lastX - sidePx) / pps).coerceIn(0f, total) else state.playhead
                                    var lastFinger = lastX
                                    fun to(finger: Float, ms: Long) {
                                        val x = leash.at(finger, ms)
                                        // (the finger's own way, at once: turned back at the edge, the carry stops with it)
                                        if (kotlin.math.abs(finger - lastFinger) > 0.5f) scrubDir[0] = kotlin.math.sign(finger - lastFinger)
                                        lastFinger = finger
                                        scrubRaw[0] = (scrubRaw[0] + (x - lastX) / pps).coerceIn(0f, total); lastX = x
                                        scrubX = finger
                                        keepInView(scrubTo(scrubRaw[0], within))
                                    }
                                    val ended = try {
                                        leash.start(lastX, drag.uptimeMillis)
                                        to(drag.position.x, drag.uptimeMillis)
                                        horizontalDrag(drag.id) { ch -> ch.consume(); to(ch.position.x, ch.uptimeMillis) }
                                    } finally { scrubX = null }
                                    if (ended) {
                                        val x = leash.lift(currentEvent.changes.firstOrNull { it.id == drag.id }?.uptimeMillis ?: drag.uptimeMillis)
                                        if (x != lastX) { scrubRaw[0] = (scrubRaw[0] + (x - lastX) / pps).coerceIn(0f, total); lastX = x; scrubTo(scrubRaw[0], within) }
                                    }
                                    if (ended) flingJob[0] = stripScope.launch { settle(within) } else snapAt = null
                                }
                                else -> {
                                    fun to(x: Float, ms: Long) { vt.addPosition(ms, Offset(x, 0f)); panBy(-(x - lastX)); lastX = x }
                                    to(drag.position.x, drag.uptimeMillis)
                                    val ended = horizontalDrag(drag.id) { ch -> ch.consume(); to(ch.position.x, ch.uptimeMillis) }
                                    val v = if (ended) -vt.calculateVelocity().x else 0f
                                    flingJob[0] = stripScope.launch { runOn(v) { d -> panBy(d) } }
                                }
                            } } finally { if (tracking) state.scrubFinger = false }
                        }
                    }
            ) {
                Box(
                    // (as wide as the film, whatever the strip's width; shifted by the strip's place as it is drawn – in
                    // whole pixels, so the pictures and the text stay sharp)
                    Modifier.wrapContentWidth(Alignment.Start, unbounded = true).width(contentW).fillMaxHeight()
                        .graphicsLayer { translationX = -scrollPx().roundToInt().toFloat() }
                        // a tap beside the clips: nothing stays selected; in the ruler and the storyline's row the
                        // playhead goes there too (elsewhere, in the black, the tap only deselects)
                        .pointerInput(pps, sidePx, mainTopPx, total) {
                            detectTapGestures { o ->
                                state.playing = false
                                if (state.selected != null || state.multi.isNotEmpty()) haptics.press()
                                state.clearSelection()
                                if (o.y < rulerPx || (o.y >= mainTopPx && o.y < mainTopPx + MAIN_H.toPx()))
                                    state.playhead = ((o.x - sidePx) / pps).coerceIn(0f, total)
                            }
                        }
                        .testTag("simpleStrip:track")
                ) {
                    // the time ruler over the clips (a drag along it moves the playhead: the strip's gesture, above)
                    Ruler(pps, sidePx, total)
                    // the pins (under the clips): on the row's edge towards the storyline, a line to it
                    Canvas(Modifier.fillMaxSize()) {
                        for (lane in above + under) for (c in lane.clips) {
                            if (c.id == movingId) continue
                            val cn = conns[c.id] ?: continue
                            val x = sidePx + cn.at * pps
                            val over = lane in above
                            val y = if (over) (laneY(lane) + LANE_H).toPx() else laneY(lane).toPx()
                            val to = if (over) mainTopPx else mainTopPx + MAIN_H.toPx()
                            drawLine(K.OnSurfaceVar.copy(alpha = 0.5f), Offset(x, y), Offset(x, to), 1.dp.toPx())
                            drawCircle(K.OnSurface, 3.5.dp.toPx(), Offset(x, y))
                        }
                    }
                    // the row a dragged clip will land on
                    if (moving != null && overLane != null && overLane !== newRow && targetOk) {
                        val y = laneY(overLane)
                        Box(
                            Modifier.offset { IntOffset(0, y.roundToPx()) }.width(contentW).height(LANE_H)
                                .background(K.Primary.copy(alpha = 0.10f)).testTag("simpleLane:target")
                        )
                    }
                    val count = line.size
                    line.forEachIndexed { i, c -> key(c.id) {
                        StripClip(state, c, i, count, pps, side, mainTop, c.id == state.selected,
                            dragEdge.takeIf { c.id == state.selected }, if (c.id == state.selected) dragDelta else 0f,
                            moving = if (movingId == c.id) shownAt(c) else null,
                            shownStart = preview[c.id] ?: landingStarts[c.id],
                            onMoveStart = { grab ->
                                movingId = c.id; movingDx = 0f; movingDy = 0f; movingGrab = grab.x
                                movingFingerY = mainTopPx + grab.y
                            },
                            onMove = { d -> movingDx += d.x; movingDy += d.y },
                            onDrop = { cancelled -> drop(c.id, cancelled) },
                            onKnife = { t, on -> knife = if (t != null) KnifeMark(t, mainTop, MAIN_H, true, on) else knife?.copy(held = false) },
                        )
                    } }
                    // the rows: each track's clips (a tap selects, hold and drag moves – along the row or to another)
                    // (keyed: a row opening over the others must not make the dragged clip's tile anew – its drag would end)
                    for (lane in above + under) key(lane.track) {
                        val y = laneY(lane)
                        when {
                            lane.kind == SimpleStripModel.LaneKind.CAPTIONS -> for (cap in lane.captions) CaptionTile(state, cap, pps, sidePx, y)
                            else -> {
                                for (c in lane.clips) key(c.id) { LaneClip(
                                    state, c, pps, sidePx, y, c.id == state.selected,
                                    dragEdge.takeIf { c.id == state.selected }, if (c.id == state.selected) dragDelta else 0f,
                                    moving = if (movingId == c.id) shownAt(c) else null,
                                    shownStart = preview[c.id] ?: landingStarts[c.id],
                                    onMoveStart = { grab ->
                                        movingId = c.id; movingDx = 0f; movingDy = 0f; movingGrab = grab.x
                                        movingFingerY = with(density) { y.toPx() } + grab.y
                                    },
                                    onMove = { d -> movingDx += d.x; movingDy += d.y },
                                    onDrop = { cancelled -> drop(c.id, cancelled) },
                                    onKnife = { t, on -> knife = if (t != null) KnifeMark(t, y, LANE_H, true, on) else knife?.copy(held = false) },
                                ) }
                                LaneMarks(state, lane, y, with(density) { scrollPx().toDp() }) { b -> haptics.heavy(); blocked = b; blockedEdge = null }
                            }
                        }
                    }
                    // the transitions on the edit points and the fades, and a + where two clips meet without one (not
                    // while the storyline makes room or a clip lands: the clips aren't where the marks would be – nor on a
                    // held clip, nor on the row of the one being trimmed; the others stay)
                    if (preview.isEmpty() && landingStarts.isEmpty()) {
                        val rows = listOf(Triple(state.tracks.videoRow(0), line, mainTop to MAIN_H)) +
                            (above + under).filter { it.kind != SimpleStripModel.LaneKind.CAPTIONS }.map { Triple(it.track, it.clips, laneY(it) to LANE_H) }
                        for ((track, clips, place) in rows) if (dragEdge == null || clips.none { it.id == state.selected }) for (j in SimpleStripModel.joints(state, track, clips)) if (movingId == null || (j.left != movingId && j.right != movingId)) key("joint", track, j.left, j.right) {
                            JointMark(state, j, clips, pps, sidePx, place.first, place.second)
                        }
                    }
                    // a swipe down's cut: the red line on the row (as the timeline's knife)
                    KnifeLine(knife, pps, sidePx)
                    // the new layer's place, over the ruler (lit when the finger is over it)
                    if (offerNew) NewLayerRow(with(density) { scrollPx().toDp() }, with(density) { viewPx.toDp() }, overNew)
                    // Without a storyline, offer the first clip at zero in the space reserved for V1.
                    // Otherwise keep the add tile after the last clip.
                    if (noLine || !centered) state.onAddAction?.let { add ->
                        val addDesc = stringResource(R.string.simple_add_clips)
                        Box(
                            Modifier.offset {
                                val x = sidePx + (if (noLine) 0f else total * pps) + 8.dp.toPx()
                                IntOffset(x.roundToInt(), mainTop.roundToPx())
                            }
                                .size(MAIN_H).clip(RoundedCornerShape(12.dp)).background(K.SurfaceHigh)
                                .clickable(onClickLabel = addDesc, role = Role.Button) { haptics.press(); add(AddAction.MEDIA) }
                                .semantics { contentDescription = addDesc }.testTag("simpleStrip:add"),
                            contentAlignment = Alignment.Center,
                        ) { Icon(Ic.Plus, null, tint = K.OnSurface, modifier = Modifier.size(28.dp)) }
                    }
                    // where a clip dropped into the storyline goes in: its place in the film as it will be, lit
                    if (moving != null) preview[moving.id]?.let { slot ->
                        Box(
                            Modifier.offset { IntOffset((sidePx + slot * pps).roundToInt(), mainTop.roundToPx()) }
                                .zIndex(3f).width(with(density) { (moving.length * pps).toDp() }).height(MAIN_H)
                                .clip(RoundedCornerShape(12.dp)).background(K.Primary.copy(alpha = 0.14f))
                                .border(2.dp, K.Primary, RoundedCornerShape(12.dp)).testTag("simpleStrip:dropPoint")
                        )
                    }
                    // a layer dragged along: the storyline clip it will hang on lights up
                    if (moving != null && !overMain && targetOk && toStart != null && moving.kind.track == TrackKind.VIDEO) {
                        line.firstOrNull { it.id != moving.id && toStart >= it.start - 1e-3f && toStart < it.end }?.let { a ->
                            Box(
                                Modifier.offset { IntOffset((sidePx + a.start * pps).roundToInt(), mainTop.roundToPx()) }.zIndex(1f)
                                    .width(with(density) { (a.length * pps).toDp() }).height(MAIN_H)
                                    .border(2.dp, K.Primary.copy(alpha = 0.8f), RoundedCornerShape(12.dp)).testTag("simpleStrip:anchor")
                            )
                        }
                    }
                    // the magnet's guide: a lime line through every row at the edge the clip snapped to
                    snapEdge?.let { e ->
                        Box(
                            Modifier.offset { IntOffset((sidePx + e * pps - 1.dp.toPx()).roundToInt(), rulerPx.roundToInt()) }.zIndex(5f)
                                .width(2.dp).height(contentH - RULER_H).background(K.Primary).testTag("simpleStrip:snap")
                        )
                    }
                    // gaps in the storyline: dashed (the magnetic timeline's gap clips; trimmed in advanced mode for now)
                    var t = 0f
                    if (preview.isEmpty() && landingStarts.isEmpty()) for (c in line) {
                        if (c.start - t > 0.05f) StripGap(t, c.start - t, pps, side, mainTop)
                        t = maxOf(t, c.end)
                    }
                    if (selected != null && movingId == null) {
                        // the handles on the clip's edges: in the storyline, or on its row
                        val inLine = line.any { it.id == selected.id }
                        val lane = (above + under).firstOrNull { l -> l.clips.any { it.id == selected.id } }
                        if (inLine || lane != null) for (startEdge in listOf(true, false)) TrimHandle(
                            state, selected, startEdge, pps, side,
                            top = if (inLine || lane == null) mainTop - 6.dp else laneY(lane) - 4.dp,
                            height = if (inLine || lane == null) MAIN_H + 12.dp else LANE_H + 8.dp,
                            snap = snapTrim(selected, if (startEdge) selected.start else selected.end),
                            onBlocked = { b -> haptics.heavy(); blocked = b; blockedEdge = selected.id to startEdge },
                            onDrag = { d -> dragEdge = startEdge; dragDelta = d },
                            onEnd = { dragEdge = null; dragDelta = 0f },
                            onLanded = { t -> landing = t },
                            onPlaced = { handles[if (startEdge) 0 else 1] = it },
                        )
                    }
                    if (!centered) Playhead(state, pps, side, total, with(density) { contentW.toPx() }, lineH)
                    // the snap: a light line on the cut with a glow that pops as it catches (over the playhead)
                    snapShown?.let { cut ->
                        Canvas(Modifier.fillMaxSize().zIndex(6f).testTag(if (snapAt != null) "simpleStrip:snap" else "simpleStrip:snapFading")) {
                            val x = sidePx + cut * pps
                            val g = snapGlow.value
                            val top = 22.dp.toPx()
                            drawRect(K.Mark.copy(alpha = 0.18f * g), Offset(x - 6.dp.toPx() * g, top), Size(12.dp.toPx() * g, size.height - top))
                            drawRect(K.Mark.copy(alpha = min(1f, g)), Offset(x - 1.dp.toPx(), top), Size(2.dp.toPx(), size.height - top))
                        }
                    }
                }
            }
            }
            // the centred playhead: a still line in the middle with the time over it
            if (centered) CenterPlayhead(state, total, maxHeight - 22.dp, Modifier.align(Alignment.TopCenter))
        }
        if (others > 0 && line.isNotEmpty()) Text(
            pluralStringResource(R.plurals.simple_others_follow, others, others),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 24.dp, vertical = 4.dp).testTag("simpleStrip:others"),
        )
    }
    // the dragged edge large, over the clips: it lies on the line above (its words are in it) and takes no touches
    val trimmed = selected?.takeIf { dragEdge != null }
    val loupeOf = trimmed?.let { c ->
        val start = dragEdge == true
        val onLine = c.track == state.tracks.v1Row
        val place = handles[if (start) 0 else 1].translate(-origin)
        val out = with(density) { 24.dp.toPx() }
        val after = SimpleStripModel.lengthAfter(c, start, dragDelta)
        // (on the storyline what follows closes up: the clip beside stays against the edge)
        val beside = state.clips.firstOrNull { o -> o.track == c.track && o.id != c.id &&
            abs(if (start) o.end - (if (onLine) c.start else c.start + dragDelta) else o.start - (if (onLine) c.end else c.start + after)) < 0.02f }
        EdgeView(c, start, if (start) dragDelta else after, beside, if (start) beside?.length ?: 0f else 0f, place.top, place.bottom,
            (if (start) place.left + out else place.right - out) + dragDelta * geo[0] * zoomNow,
            stringResource(if (onLine) R.string.simple_trim_release else R.string.simple_trim_release_row),
            stringResource(R.string.simple_trim_left, SimpleStripModel.clock(after), SimpleStripModel.clock(c.length)))
    }
    EdgeLoupe({ loupeOf }, { geo[0] * zoomNow / density.density }, { c -> if (c.item > 0) state.uriOfItem?.invoke(c.item) else null })
    }
    blocked?.let { b ->
        // a transition in the way: it can be taken away here (then the edge trims); a locked track only in advanced mode
        val edge = blockedEdge?.let { (id, startEdge) -> state.clips.firstOrNull { it.id == id }?.let { it to startEdge } }
        val removable = if (b == SimpleStripModel.Block.TRANSITION && edge != null) SimpleStripModel.blockingTransitions(state, edge.first, edge.second) else emptyList()
        AlertDialog(
            onDismissRequest = { blocked = null },
            title = { Text(stringResource(if (b == SimpleStripModel.Block.LOCKED) R.string.simple_blocked_locked_title else R.string.simple_blocked_transition_title)) },
            text = { Text(stringResource(when (b) {
                SimpleStripModel.Block.TRANSITION -> R.string.simple_blocked_transition
                SimpleStripModel.Block.LOCKED -> R.string.simple_blocked_locked
            })) },
            confirmButton = {
                if (removable.isNotEmpty()) PillButton(stringResource(R.string.simple_blocked_remove_transition), {
                    blocked = null; haptics.confirm()
                    for (t in removable) state.props?.removeTransition(t.id)
                }, Modifier.testTag("simpleStrip:removeTransition"))
                else PillButton(stringResource(R.string.simple_open_advanced), { blocked = null; state.switchMode(false) }, Modifier.testTag("simpleStrip:openAdvanced"))
            },
            dismissButton = { PillButton(stringResource(android.R.string.cancel), { blocked = null }, filled = false) },
        )
    }
}

/** The line over the strip: the trim's result while dragging, the selected clip's length and choices, or a hint. */
@Composable
private fun StripInfo(
    state: EditorState, selected: Clip?, dragEdge: Boolean?, dragDelta: Float, moving: Boolean, onOpenAdvanced: () -> Unit,
    /** Zoomed in: back to the whole film (null = it is in view). */
    onOverview: (() -> Unit)?,
) {
    Row(
        // (taller with large text: the hint lost its last line)
        Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f)) {
            when {
                moving -> Text(stringResource(R.string.simple_move_hint), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.testTag("simpleStrip:moveInfo"))
                // (seen by a screen reader; on the screen the loupe over the clip says it, and lies partly over this)
                selected != null && dragEdge != null -> Column(Modifier.graphicsLayer { alpha = 0f }) {
                    val after = SimpleStripModel.lengthAfter(selected, dragEdge, dragDelta)
                    Text(
                        stringResource(R.string.simple_trim_left, SimpleStripModel.clock(after), SimpleStripModel.clock(selected.length)),
                        color = K.OnSurface, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.testTag("simpleStrip:trimInfo"),
                    )
                    // what letting go does (the storyline closes up; what is cut off can be brought back)
                    Text(stringResource(if (selected.track == state.tracks.v1Row) R.string.simple_trim_release else R.string.simple_trim_release_row),
                        color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.testTag("simpleStrip:releaseHint"))
                }
                selected != null -> Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    // (what can come back: up to the footage a transition at the edge shows past it)
                    val head = -SimpleStripModel.clamp(state, selected, true, -SimpleStripModel.hiddenHead(selected))
                    val tail = SimpleStripModel.clamp(state, selected, false, SimpleStripModel.hiddenTail(selected))
                    val file = SimpleStripModel.canExtend(selected)
                    val canStart = file && head > 0.05f && SimpleStripModel.block(state, selected, true) == null
                    val canEnd = file && tail > 0.05f && SimpleStripModel.block(state, selected, false) == null
                    if (!canStart && !canEnd) Text(stringResource(R.string.simple_trim_hint), color = K.OnSurfaceVar, fontSize = 13.sp)
                    val both = canStart && canEnd
                    val startLong = stringResource(R.string.simple_trim_restore_start, SimpleStripModel.clock(head))
                    val endLong = stringResource(R.string.simple_trim_restore_end, SimpleStripModel.clock(tail))
                    // (both: one button and the two ways in its menu – side by side the second was cut off at Advanced)
                    if (both) Box {
                        var open by remember { mutableStateOf(false) }
                        PillButton(stringResource(R.string.simple_trim_restore_menu), { open = true }, Modifier.testTag("simpleStrip:restore"), filled = false)
                        androidx.compose.material3.DropdownMenu(open, { open = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                            for ((label, startEdge) in listOf(startLong to true, endLong to false)) androidx.compose.material3.DropdownMenuItem(
                                text = { Text(label, color = K.OnSurface, fontWeight = FontWeight.Medium) },
                                onClick = { open = false; SimpleStripModel.restore(state, selected, startEdge) },
                                modifier = Modifier.testTag(if (startEdge) "simpleStrip:restoreStart" else "simpleStrip:restoreEnd"),
                            )
                        }
                    }
                    else if (canStart) PillButton(startLong, { SimpleStripModel.restore(state, selected, true) }, Modifier.testTag("simpleStrip:restoreStart"), filled = false)
                    else if (canEnd) PillButton(endLong, { SimpleStripModel.restore(state, selected, false) }, Modifier.testTag("simpleStrip:restoreEnd"), filled = false)
                }
                else -> Text(stringResource(R.string.simple_strip_hint), color = K.OnSurfaceVar, fontSize = 13.sp)
            }
        }
        // zoomed in: the whole film again in one tap (pinching out does the same)
        if (onOverview != null) {
            val d = stringResource(R.string.simple_overview)
            Box(
                Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                    .clickable(onClickLabel = d, role = Role.Button) { onOverview() }.semantics { contentDescription = d }.testTag("simpleStrip:overview"),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.Fullscreen, null, tint = K.OnSurface, modifier = Modifier.size(20.dp)) }
        }
        // the way to advanced mode, always in sight (the same switch as the ⋯ menu and Settings)
        PillButton(stringResource(R.string.simple_advanced_button), onOpenAdvanced, Modifier.testTag("simpleStrip:advanced"), filled = false)
    }
}

/** One storyline clip: its frames, name, selection frame and – while its edge is dragged – what goes or comes back. */
@Composable
private fun StripClip(
    state: EditorState, c: Clip, index: Int, count: Int, pps: Float, side: androidx.compose.ui.unit.Dp,
    top: androidx.compose.ui.unit.Dp, selected: Boolean, dragEdge: Boolean?, dragDelta: Float,
    moving: Offset?, onMoveStart: (Offset) -> Unit, onMove: (Offset) -> Unit, onDrop: (cancelled: Boolean) -> Unit,
    onKnife: (Float?, Boolean) -> Unit = { _, _ -> },
    /** Where it is shown (s), when not where it is: the film as it will be while another clip is held, or a move landing. */
    shownStart: Float? = null,
) {
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val knife by rememberUpdatedState(onKnife)
    // (the gesture outlives a composition: it calls the newest callbacks – the drop reads the row under the finger)
    val start by rememberUpdatedState(onMoveStart)
    val move by rememberUpdatedState(onMove)
    val drop by rememberUpdatedState(onDrop)
    // it slides to where it is shown (seconds, so a pinch moves it at once); held, it follows the finger – let go, it
    // slides on from there to where it lands
    val target = shownStart ?: c.start
    val shown = remember { androidx.compose.animation.core.Animatable(target) }
    val heldAt = remember { floatArrayOf(Float.NaN) }
    if (moving != null) heldAt[0] = c.start + moving.x / pps
    LaunchedEffect(target, moving == null) {
        if (moving != null) { shown.snapTo(target); return@LaunchedEffect }
        if (!heldAt[0].isNaN()) { shown.snapTo(heldAt[0]); heldAt[0] = Float.NaN }
        shown.animateTo(target, androidx.compose.animation.core.spring(0.9f, 450f))
    }
    val x = with(density) { side.toPx() } + (if (moving != null) c.start * pps + moving.x else shown.value * pps)
    val earlier = stringResource(R.string.simple_move_earlier)
    val later = stringResource(R.string.simple_move_later)
    val w = with(density) { (c.length * pps).toDp() }
    val desc = stringResource(R.string.simple_clip_desc, index + 1, count, c.name, SimpleStripModel.clock(c.length))
    val uri = state.uriOfItem?.invoke(c.item)
    Box(
        Modifier.offset { IntOffset(x.roundToInt(), with(density) { (if (moving != null) (top - 8.dp).toPx() + moving.y else top.toPx()).roundToInt() }) }
            .zIndex(if (moving != null) 4f else 0f)
            .width(w).height(MAIN_H)
            .then(if (moving != null) Modifier.shadow(12.dp, RoundedCornerShape(12.dp)) else Modifier)
            .clip(RoundedCornerShape(12.dp))
            .background(c.kind.bg)
            .then(if (selected) Modifier.border(3.dp, K.Primary, RoundedCornerShape(12.dp)) else Modifier)
            .semantics(mergeDescendants = true) {
                contentDescription = desc; this.selected = selected; role = Role.Button
                customActions = listOf(
                    CustomAccessibilityAction(earlier) { SimpleStripModel.moveBy(state, c, -1) },
                    CustomAccessibilityAction(later) { SimpleStripModel.moveBy(state, c, 1) },
                )
            }
            // hold and drag: the clip to another place in the film (dropped, it goes in at the nearest edit point)
            .pointerInput(c.id, pps) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { o -> haptics.heavy(); state.playing = false; state.tapSelect(c.id); start(o) },
                    onDrag = { ch, d -> ch.consume(); move(d) },
                    onDragEnd = { drop(false) },
                    // (cancelled: the clip goes back – nothing moves)
                    onDragCancel = { drop(true) },
                )
            }
            .clickable {
                haptics.press(); state.playing = false; state.tapSelect(c.id)
                // the picture shows the clip chosen: the playhead into it when it stands outside (at the film's end the
                // monitor was black)
                if (state.playhead < c.start || state.playhead >= c.end) state.playhead = c.start
            }
            .swipeCut(state, c, pps, haptics) { t, on -> knife(t, on) }
            .testTag("simpleClip:${c.id}")
    ) {
        if (uri != null) Filmstrip(c, uri, { liveSourceSpan(c.srcIn, c.length, c.speed, c.reverse, c.hold, c.length, 0f) }, { pps }, Modifier.fillMaxSize())
        // (the name on a chip of its own: it lies over the pictures)
        Text(c.name, color = c.kind.fg, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1,
            modifier = Modifier.padding(horizontal = 3.dp, vertical = 5.dp).then(if (c.kind == ClipKind.VIDEO) Modifier.background(Color(0xC70F1012), RoundedCornerShape(5.dp)) else Modifier).padding(horizontal = 3.dp))
        // what was made for the clip in advanced mode (kept and still in the film): the mark the timeline shows too
        BadgeMark(state.badgesOf(c, LocalGradeState.current), Modifier.align(Alignment.TopEnd).padding(4.dp).testTag("badgeMark:${c.id}"))
        // the part a drag cuts off: striped
        if (dragEdge != null) {
            val cut = when {
                dragEdge && dragDelta > 0f -> 0f to dragDelta
                !dragEdge && dragDelta < 0f -> c.length + dragDelta to c.length
                else -> null
            }
            if (cut != null) Canvas(Modifier.fillMaxSize().testTag("simpleClip:cut")) {
                val a = cut.first * pps
                val b = cut.second * pps
                drawRect(Color.Black.copy(alpha = 0.55f), Offset(a, 0f), androidx.compose.ui.geometry.Size(b - a, size.height))
                val step = 10.dp.toPx()
                var s = a - size.height
                while (s < b) {
                    drawLine(Color.White.copy(alpha = 0.35f), Offset(maxOf(a, s), (s - maxOf(a, s)) + size.height), Offset(minOf(b, s + size.height), size.height - (minOf(b, s + size.height) - s)), 2.dp.toPx())
                    s += step
                }
            }
            // what goes, said on it when there is room: "Cut away 0:05"
            if (cut != null && (cut.second - cut.first) * pps >= with(density) { 56.dp.toPx() }) Text(
                stringResource(R.string.simple_trim_cut_away, SimpleStripModel.clock(cut.second - cut.first)),
                color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold, lineHeight = 13.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.offset { IntOffset((cut.first * pps).roundToInt(), 0) }.width(with(density) { ((cut.second - cut.first) * pps).toDp() })
                    .align(Alignment.CenterStart).testTag("simpleClip:cutLabel"),
            )
        }
    }
    // brought back while dragging: the material outside the clip, as a pale strip beside it
    if (dragEdge != null && ((dragEdge && dragDelta < 0f) || (!dragEdge && dragDelta > 0f))) {
        val extra = abs(dragDelta)
        val gx = if (dragEdge) x - extra * pps else x + c.length * pps
        Box(
            // (over the neighbour: lengthened to the right it lay under the next clip and wasn't seen)
            Modifier.offset { IntOffset(gx.roundToInt(), with(density) { top.roundToPx() }) }.zIndex(2f)
                .width(with(density) { (extra * pps).toDp() }).height(MAIN_H)
                .clip(RoundedCornerShape(12.dp)).background(K.Primary.copy(alpha = 0.25f))
                .border(2.dp, K.Primary.copy(alpha = 0.7f), RoundedCornerShape(12.dp))
                .testTag("simpleClip:back")
        ) {
            if (uri != null) {
                val from = if (dragEdge) c.srcIn - extra * c.speed else c.srcIn + c.length * c.speed
                Filmstrip(c, uri, { from.toDouble() to (from + extra * c.speed).toDouble() }, { pps }, Modifier.fillMaxSize())
            }
        }
    }
}

/**
 * A [SimpleStripModel.Joint] on its row: a transition (or a fade) as a round mark on the edit point – a tap selects it,
 * and its card (type and length) and the bar's Remove come up, as in advanced mode; selected, the part of the film it
 * covers is lit. Where two clips meet without one, a + adds one (the edit point selected: the transitions to choose
 * from come up). Not on the selected clip's edges – its trim handles are there – and no + between clips too narrow for it.
 */
@Composable
private fun JointMark(state: EditorState, j: SimpleStripModel.Joint, clips: List<Clip>, pps: Float, sidePx: Float, top: androidx.compose.ui.unit.Dp, rowH: androidx.compose.ui.unit.Dp) {
    val sel = state.selected
    if (sel != null && (sel == j.left || sel == j.right)) return
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val tr = j.transition
    val left = clips.firstOrNull { it.id == j.left }
    val right = clips.firstOrNull { it.id == j.right }
    if (tr == null && (left == null || right == null || minOf(left.length, right.length) * pps < with(density) { 40.dp.toPx() })) return
    val small = rowH < 60.dp
    val on = tr != null && tr.id == state.selectedTransition
    val cutOn = tr == null && state.selectedCut?.let { it.left == j.left && it.right == j.right } == true
    // the part of the film a selected transition covers
    if (on) Box(
        Modifier.offset { IntOffset((sidePx + tr!!.start * pps).roundToInt(), top.roundToPx()) }.zIndex(2f)
            .width(with(density) { ((tr!!.end - tr.start) * pps).toDp() }.coerceAtLeast(2.dp)).height(rowH)
            .clip(RoundedCornerShape(if (small) 8.dp else 12.dp)).background(K.Primary.copy(alpha = 0.22f))
            .border(2.dp, K.Primary, RoundedCornerShape(if (small) 8.dp else 12.dp)).testTag("simpleJoint:span")
    )
    val desc = when {
        tr == null -> stringResource(R.string.simple_joint_add, left!!.name, right!!.name)
        left != null && right != null -> stringResource(R.string.simple_joint_transition, TransitionType.of(tr.effect).label, left.name, right.name)
        else -> stringResource(R.string.simple_joint_fade, stringResource(if (left == null) R.string.app_fade_in else R.string.app_fade_out), (right ?: left)?.name ?: "")
    }
    // (fades in when it comes back)
    val seen = remember { androidx.compose.animation.core.Animatable(0f) }
    LaunchedEffect(Unit) { seen.animateTo(1f, androidx.compose.animation.core.tween(180)) }
    val touch = if (small) 32.dp else 40.dp
    val mark = when { tr == null -> if (small) 20.dp else 24.dp; small -> 22.dp; else -> 28.dp }
    val x = sidePx + j.t * pps
    val bg = when { on || cutOn -> K.Primary; tr != null -> K.OnSurface; else -> K.SurfaceHighest.copy(alpha = 0.92f) }
    val fg = when { on || cutOn -> K.OnPrimary; tr != null -> K.Surface; else -> K.OnSurface }
    Box(
        Modifier.offset { IntOffset((x - touch.toPx() / 2).roundToInt(), (top.toPx() + (rowH.toPx() - touch.toPx()) / 2).roundToInt()) }
            .zIndex(3.5f).size(touch).clip(CircleShape)
            .clickable(role = Role.Button) {
                haptics.press(); state.playing = false
                if (tr != null) {
                    val again = on
                    state.clearSelection()
                    if (!again) state.selectedTransition = tr.id
                } else {
                    state.clearSelection()
                    if (!cutOn) state.selectedCut = UiCut(j.track, j.t, j.left!!, j.right!!)
                }
            }
            .semantics { contentDescription = desc; selected = on || cutOn }
            .testTag(if (tr != null) "simpleJoint:${tr.id}" else "simpleJoint:add:${j.right}"),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.graphicsLayer { alpha = seen.value }.size(mark).shadow(3.dp, CircleShape).clip(CircleShape).background(bg)
                .then(if (tr == null && !cutOn) Modifier.border(1.dp, K.Outline, CircleShape) else Modifier),
            contentAlignment = Alignment.Center,
        ) { Icon(if (tr != null) Ic.Transition else Ic.Plus, null, tint = fg, modifier = Modifier.size(mark * 0.6f)) }
    }
}

/** A gap in the storyline: dashed, not selectable here. */
@Composable
private fun StripGap(start: Float, length: Float, pps: Float, side: androidx.compose.ui.unit.Dp, top: androidx.compose.ui.unit.Dp) {
    val density = LocalDensity.current
    val desc = stringResource(R.string.simple_gap_desc, SimpleStripModel.clock(length))
    Box(
        Modifier.offset { IntOffset((side.toPx() + start * pps).roundToInt(), top.roundToPx()) }
            .width(with(density) { (length * pps).toDp() }).height(MAIN_H)
            .border(1.5.dp, K.Outline.copy(alpha = 0.6f), RoundedCornerShape(12.dp))
            .semantics { contentDescription = desc }
            .testTag("simpleGap")
    )
}

/**
 * One of the selected clip's trim handles: a lime bar on its edge, 48 dp to touch – less of it inside a small clip, whose
 * middle is always left for moving it ([TrimZone]). A drag shows its result as it goes
 * (the picture at the new edge in the monitor) and becomes one trim when the finger lifts – one undo step. An edge
 * simple mode can't trim safely (a transition, a locked track) says why and offers advanced mode instead.
 */
@Composable
private fun TrimHandle(
    state: EditorState, c: Clip, startEdge: Boolean, pps: Float, side: androidx.compose.ui.unit.Dp,
    top: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp,
    /** The edge's new time snapped to an edge nearby (null = none near). */
    snap: (Float) -> Float? = { null },
    onBlocked: (SimpleStripModel.Block) -> Unit, onDrag: (Float) -> Unit, onEnd: () -> Unit, onLanded: (Float) -> Unit,
    /** Where the handle is (in the root). */
    onPlaced: (androidx.compose.ui.geometry.Rect) -> Unit,
) {
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val block = SimpleStripModel.block(state, c, startEdge)
    val snapNow by rememberUpdatedState(snap)
    val clipNow by rememberUpdatedState(c)
    val ppsNow by rememberUpdatedState(pps)
    val out = 24.dp
    val inside = with(density) { TrimZone.inside((c.length * pps).toDp(), out) }
    val bar = if (height < 60.dp) 10.dp else 14.dp
    val edgeX = with(density) { side.toPx() } + (if (startEdge) c.start else c.end) * pps
    val label = stringResource(if (startEdge) R.string.simple_handle_start else R.string.simple_handle_end, c.name)
    val shorten = stringResource(R.string.simple_a11y_shorten)
    val lengthen = stringResource(R.string.simple_a11y_lengthen)
    // half a second each way, for a screen reader (each one trim, one undo step)
    val step = 0.5f
    Box(
        Modifier.offset { IntOffset((edgeX - (if (startEdge) out else inside).toPx()).roundToInt(), top.roundToPx()) }
            .zIndex(3f).size(out + inside, height)
            .onGloballyPositioned { onPlaced(androidx.compose.ui.geometry.Rect(it.positionInRoot(), androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat()))) }
            .semantics {
                contentDescription = label
                customActions = if (block != null) emptyList() else listOf(
                    CustomAccessibilityAction(shorten) { SimpleStripModel.trim(state, c, startEdge, if (startEdge) step else -step) },
                    CustomAccessibilityAction(lengthen) { SimpleStripModel.trim(state, c, startEdge, if (startEdge) -step else step) },
                )
            }
            // (keyed by the clip's id, not the clip: the clip is read anew while the app updates it – a new file
            // length, a proxy made – and a gesture keyed by the clip itself was cut off mid-drag; the rest of the drag
            // then scrolled the strip, which moved the centred playhead)
            .pointerInput(c.id, startEdge, block) {
                if (block != null) {
                    detectTapGestures { onBlocked(block) }
                    return@pointerInput
                }
                var raw = 0f
                var fine = FineTrim(ppsNow / density.density)
                var playheadBefore = 0f
                var dragging = false
                // the clip as it was when the drag began: the trim is measured from its edge
                var c0 = clipNow
                // the drag's trim, snapped to an edge of the other clips when one is near (a tick when it catches)
                var caught: Float? = null
                fun trimOf(r: Float): Float {
                    val edge = if (startEdge) c0.start else c0.end
                    val d = SimpleStripModel.clamp(state, c0, startEdge, r)
                    val e = snapNow(edge + d)
                    if (e != caught) { caught = e; if (e != null) haptics.press() }
                    return if (e != null) SimpleStripModel.clamp(state, c0, startEdge, e - edge) else d
                }
                try {
                    detectHorizontalDragGestures(
                        onDragStart = {
                            c0 = clipNow; raw = 0f; caught = null; dragging = true
                            fine = FineTrim(ppsNow / density.density)
                            playheadBefore = state.playhead; state.playing = false; haptics.press()
                        },
                        onHorizontalDrag = { ch, dx ->
                            ch.consume()
                            // (zoomed out a slow finger moves the edge finely: see FineTrim)
                            raw += fine.move(dx / density.density, ch.uptimeMillis - ch.previousUptimeMillis) * density.density / ppsNow
                            val d = trimOf(raw)
                            onDrag(d)
                            // the monitor shows the frame at the new edge (shortening: the material is there to show) –
                            // not with the centred playhead: the strip would move under the finger; it goes to the edit
                            // when the finger lifts
                            if (!state.centerPlayhead) {
                                val frame = 1f / projectFps.toFloat()
                                state.playhead = if (startEdge) c0.start + d.coerceAtLeast(0f)
                                    else c0.start + SimpleStripModel.lengthAfter(c0, false, d.coerceAtMost(0f)) - frame
                            }
                        },
                        onDragEnd = {
                            dragging = false
                            val d = trimOf(raw)
                            onEnd()
                            // back where it was for now; once the trim has landed, to the new edge (the start stays where
                            // the clip starts – what follows ripples)
                            state.playhead = playheadBefore
                            if (abs(d) >= 1e-4f && SimpleStripModel.trim(state, c0, startEdge, d)) {
                                haptics.confirm()
                                val frame = 1f / projectFps.toFloat()
                                onLanded(if (startEdge) c0.start else c0.start + SimpleStripModel.lengthAfter(c0, false, d) - frame)
                            }
                        },
                        onDragCancel = { dragging = false; onEnd(); state.playhead = playheadBefore },
                    )
                } finally {
                    // the gesture ended without a lift (the handle went away): nothing is trimmed, nothing is left shown
                    if (dragging) { onEnd(); state.playhead = playheadBefore }
                }
            }
            .testTag("simpleHandle:${if (startEdge) "start" else "end"}"),
        contentAlignment = Alignment.CenterStart,
    ) {
        // (centered on the edge)
        Box(
            Modifier.offset(x = (if (startEdge) out else inside) - bar / 2).requiredWidth(bar).height(height - 8.dp).clip(RoundedCornerShape(7.dp))
                .background(if (block != null) K.OnSurfaceVar else K.Primary),
            contentAlignment = Alignment.Center,
        ) {
            if (block != null) Icon(Ic.Lock, null, tint = K.Surface, modifier = Modifier.size(12.dp))
            else Box(Modifier.width(3.dp).height(if (height < 60.dp) 12.dp else 22.dp).clip(RoundedCornerShape(2.dp)).background(K.OnPrimary))
        }
    }
}

/** The playhead: a line over the strip with the time on top ("0:12 / 0:45"). */
@Composable
private fun Playhead(state: EditorState, pps: Float, side: androidx.compose.ui.unit.Dp, total: Float, width: Float, lineH: androidx.compose.ui.unit.Dp) {
    val density = LocalDensity.current
    val x = with(density) { side.toPx() } + state.playhead.coerceIn(0f, total) * pps
    val text = stringResource(R.string.simple_playhead, SimpleStripModel.clock(state.playhead.coerceIn(0f, total)), SimpleStripModel.clock(minOf(total, state.projectEnd)))
    Box(
        Modifier.offset { IntOffset((x - 1.dp.toPx()).roundToInt(), 22.dp.roundToPx()) }.zIndex(5f).width(2.dp).height(lineH).background(Color.White)
            .testTag("simplePlayhead")
    )
    // the time sits over the line, kept inside the strip at its ends
    var labelW by remember { mutableFloatStateOf(0f) }
    Text(
        text, color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
        modifier = Modifier.offset { IntOffset((x - labelW / 2).coerceIn(0f, (width - labelW).coerceAtLeast(0f)).roundToInt(), 0) }
            .onSizeChanged { labelW = it.width.toFloat() }
            .widthIn(min = 56.dp).clip(RoundedCornerShape(6.dp)).background(K.SurfaceHighest).padding(horizontal = 6.dp, vertical = 2.dp)
            .semantics { contentDescription = text }
            .testTag("simplePlayhead:time"),
    )
}

/** The time ruler over the clips: a tick each second (or more apart when zoomed out). A drag along it is the strip's. */
@Composable
private fun Ruler(pps: Float, sidePx: Float, total: Float) {
    val desc = stringResource(R.string.simple_ruler)
    Canvas(
        Modifier.fillMaxWidth().height(26.dp)
            .semantics { contentDescription = desc }
            .testTag("simpleStrip:ruler")
    ) {
        // a tick every 1, 2, 5, 10 … s: at least 24 dp apart
        val minGap = 24.dp.toPx()
        val step = listOf(0.5f, 1f, 2f, 5f, 10f, 30f, 60f).firstOrNull { it * pps >= minGap } ?: 120f
        var t = 0f
        while (t <= total + 1e-3f) {
            val x = sidePx + t * pps
            val major = (t / step).roundToInt() % 5 == 0
            drawLine(K.OnSurfaceVar.copy(alpha = if (major) 0.7f else 0.35f), Offset(x, size.height - (if (major) 10.dp else 6.dp).toPx()), Offset(x, size.height), 1.dp.toPx())
            t += step
        }
    }
}

/** The centred playhead: a line in the middle of the strip (which moves under it) with the time over it. */
@Composable
private fun CenterPlayhead(state: EditorState, total: Float, lineH: androidx.compose.ui.unit.Dp, modifier: Modifier) {
    val text = stringResource(R.string.simple_playhead, SimpleStripModel.clock(state.playhead.coerceIn(0f, total)), SimpleStripModel.clock(minOf(total, state.projectEnd)))
    Column(modifier.testTag("simplePlayhead"), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text, color = K.OnSurface, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
            modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(K.SurfaceHighest).padding(horizontal = 6.dp, vertical = 2.dp)
                .semantics { contentDescription = text }.testTag("simplePlayhead:time"),
        )
        Box(Modifier.width(2.dp).height(lineH).background(Color.White))
    }
}

/** Under the ruler (where the rows start, from the strip's top); the storyline's height; a row's height and step. */
private val RULER_H = 30.dp
/** How long the snap line stays on the cut the playhead settled on (ms). */
private const val SNAP_HOLD_MS = 350L
private val MAIN_H = 72.dp
private val LANE_H = 36.dp
private val LANE_STEP = 42.dp

/**
 * A clip on a row under the storyline: its colour, name (and frames, for video), a pin where it hangs on the storyline
 * drawn by the strip. A tap selects it (the bar below then acts on it, its handles trim it); hold and drag moves it –
 * along its row, onto another row of its kind, or (video) up into the storyline.
 */
@Composable
private fun LaneClip(
    state: EditorState, c: Clip, pps: Float, sidePx: Float, y: androidx.compose.ui.unit.Dp, selected: Boolean,
    dragEdge: Boolean?, dragDelta: Float, moving: Offset?,
    onMoveStart: (Offset) -> Unit, onMove: (Offset) -> Unit, onDrop: (cancelled: Boolean) -> Unit,
    onKnife: (Float?, Boolean) -> Unit = { _, _ -> },
    /** Where it is shown (s), when not where it is: with its storyline clip in the film as it will be, or a move landing. */
    shownStart: Float? = null,
) {
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val knife by rememberUpdatedState(onKnife)
    val start by rememberUpdatedState(onMoveStart)
    val move by rememberUpdatedState(onMove)
    val drop by rememberUpdatedState(onDrop)
    // while an edge is dragged: the clip as it will be
    val d = dragDelta
    // (as a storyline clip: sliding to where it is shown; held, with the finger)
    val target = shownStart ?: c.start
    val shown = remember { androidx.compose.animation.core.Animatable(target) }
    val heldAt = remember { floatArrayOf(Float.NaN) }
    if (moving != null) heldAt[0] = c.start + moving.x / pps
    LaunchedEffect(target, moving == null) {
        if (moving != null) { shown.snapTo(target); return@LaunchedEffect }
        if (!heldAt[0].isNaN()) { shown.snapTo(heldAt[0]); heldAt[0] = Float.NaN }
        shown.animateTo(target, androidx.compose.animation.core.spring(0.9f, 450f))
    }
    val a = (if (moving != null) c.start else shown.value) + (if (dragEdge == true) d else 0f)
    val len = SimpleStripModel.lengthAfter(c, dragEdge ?: false, if (dragEdge != null) d else 0f)
    val x = sidePx + a * pps + (moving?.x ?: 0f)
    val desc = stringResource(when (c.kind) {
        ClipKind.TITLE -> R.string.simple_text_band
        ClipKind.AUDIO, ClipKind.MUSIC -> R.string.simple_sound_band
        else -> R.string.simple_lane_overlay
    }, c.name)
    val uri = if (c.kind == ClipKind.VIDEO) state.uriOfItem?.invoke(c.item) else null
    Box(
        Modifier.offset { IntOffset(x.roundToInt(), (y.toPx() + (moving?.y ?: 0f)).roundToInt()) }
            .zIndex(if (moving != null) 4f else 1f)
            .width(with(density) { (len * pps).toDp() }.coerceAtLeast(2.dp)).height(LANE_H)
            .then(if (moving != null) Modifier.shadow(10.dp, RoundedCornerShape(8.dp)) else Modifier)
            .clip(RoundedCornerShape(8.dp))
            .background(c.kind.bg)
            .then(if (selected) Modifier.border(2.5.dp, K.Primary, RoundedCornerShape(8.dp)) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = desc; this.selected = selected; role = Role.Button }
            .pointerInput(c.id, pps) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { o -> haptics.heavy(); state.playing = false; state.tapSelect(c.id); start(o) },
                    onDrag = { ch, dd -> ch.consume(); move(dd) },
                    onDragEnd = { drop(false) },
                    onDragCancel = { drop(true) },
                )
            }
            .clickable { haptics.press(); state.playing = false; state.tapSelect(c.id) }
            .swipeCut(state, c, pps, haptics) { t, on -> knife(t, on) }
            .testTag("simpleLaneClip:${c.id}"),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (uri != null) Filmstrip(c, uri, { liveSourceSpan(c.srcIn, c.length, c.speed, c.reverse, c.hold, c.length, 0f) }, { pps }, Modifier.fillMaxSize())
        Text(c.name, color = c.kind.fg, fontSize = 11.sp, lineHeight = 16.sp, maxLines = 1,
            modifier = Modifier.padding(horizontal = 3.dp).then(if (c.kind == ClipKind.VIDEO) Modifier.background(Color(0xC70F1012), RoundedCornerShape(5.dp)) else Modifier).padding(horizontal = 3.dp))
    }
}

/**
 * A caption dragged in the strip, as the timeline does it: moved ([edge] 0) or one edge trimmed (−1 start, 1 end) by
 * [dt] s. Snaps to the film's start, the playhead where the drag began ([playhead]), the clips' edges and the other captions' within [snap] s, and stays
 * between its neighbours on its own track (the engine lets no two overlap), at least a frame long. Returns the start,
 * the end and the edge it snapped to (null = none).
 */
internal fun captionDrag(state: EditorState, cap: UiCaption, edge: Int, dt: Float, snap: Float, playhead: Float = state.playhead): Triple<Float, Float, Float?> {
    val same = state.captions.filter { it.track == cap.track && it.id != cap.id }
    val lo = same.filter { it.end <= cap.start + 1e-3f }.maxOfOrNull { it.end } ?: 0f
    val hi = same.filter { it.start >= cap.end - 1e-3f }.minOfOrNull { it.start } ?: Float.MAX_VALUE
    val cands = listOf(0f, playhead) + state.clips.flatMap { listOf(it.start, it.end) } +
        state.captions.filter { it.id != cap.id }.flatMap { listOf(it.start, it.end) }
    fun snapOf(v: Float): Float? = cands.minByOrNull { abs(it - v) }?.takeIf { abs(it - v) < snap }
    val len = cap.end - cap.start
    var ns = cap.start
    var ne = cap.end
    var snapped: Float? = null
    when (edge) {
        -1 -> { ns = cap.start + dt; snapOf(ns)?.let { ns = it; snapped = it }; ns = ns.coerceIn(lo, maxOf(lo, ne - FRAME)) }
        1 -> { ne = cap.end + dt; snapOf(ne)?.let { ne = it; snapped = it }; ne = ne.coerceIn(minOf(ns + FRAME, hi), hi) }
        else -> {
            ns = cap.start + dt
            val sa = snapOf(ns)
            val sb = snapOf(ns + len)
            if (sa != null && (sb == null || abs(sa - ns) <= abs(sb - ns - len))) { ns = sa; snapped = sa }
            else if (sb != null) { ns = sb - len; snapped = sb }
            ns = ns.coerceIn(lo, (hi - len).coerceAtLeast(lo))
            ne = ns + len
        }
    }
    if (snapped != null && (snapped!! < ns - 1e-4f || snapped!! > ne + 1e-4f)) snapped = null
    return Triple(ns, ne, snapped)
}

/**
 * A caption on the captions' row, in the timeline's caption colors (a blue block, light blue words, a captions mark when
 * there is room). A tap selects it, as in advanced mode – the bar below then edits, splits or deletes it – and takes
 * the playhead there; a second tap lets it go. Held and dragged it moves; selected, its edges have handles that make it
 * shorter or longer. Both snap (a click as they catch) and land as the timeline's own caption edits (one undo step).
 */
@Composable
private fun CaptionTile(state: EditorState, cap: UiCaption, pps: Float, sidePx: Float, y: androidx.compose.ui.unit.Dp) {
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val desc = stringResource(R.string.simple_caption_lane, cap.text)
    val selected = state.selectedCaption == cap.id
    // while dragged: where it is shown (start, end) – kept until the engine's answer has come (or a while)
    var shown by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    var dragging by remember { mutableStateOf(false) }
    LaunchedEffect(cap.start, cap.end) { if (!dragging) shown = null }
    LaunchedEffect(shown, dragging) { if (shown != null && !dragging) { kotlinx.coroutines.delay(1500); shown = null } }
    val snapSec = with(density) { SNAP_REACH.toPx() } / pps
    val s0 = shown?.first ?: cap.start
    val e0 = shown?.second ?: cap.end
    val w = with(density) { ((e0 - s0) * pps).toDp() }.coerceAtLeast(2.dp)
    // one drag ([edge]: 0 = the whole caption, −1/1 = an edge): the finger's way so far and the edge last snapped to
    // (the playhead where it began: it follows the drag, so it isn't snapped to as it goes)
    val run = remember { floatArrayOf(0f, 0f) }
    val lastSnap = remember { arrayOfNulls<Float>(1) }
    // (the gestures live on while the caption moves: its times are read as each one begins – a second drag went from where
    // it had been before the first)
    val capNow by rememberUpdatedState(cap)
    val held = remember { arrayOf(cap) }
    fun begin() { held[0] = capNow; dragging = true; run[0] = 0f; run[1] = state.playhead; lastSnap[0] = null; state.playing = false }
    fun step(edge: Int, dx: Float, total: Float? = null) {
        run[0] = total ?: (run[0] + dx)
        val (ns, ne, snapped) = captionDrag(state, held[0], edge, run[0] / pps, snapSec, run[1])
        if (snapped != lastSnap[0]) { if (snapped != null) haptics.tick(); lastSnap[0] = snapped }
        shown = ns to ne
        // the picture follows the start (or the end being trimmed)
        state.playhead = if (edge == 1) ne else ns
    }
    fun end(edge: Int, cancelled: Boolean) {
        dragging = false
        val sh = shown
        val cap = held[0]
        val b = state.props
        if (cancelled || sh == null || b == null || (abs(sh.first - cap.start) < 1e-4f && abs(sh.second - cap.end) < 1e-4f)) { shown = null; return }
        haptics.confirm()
        when (edge) {
            -1 -> b.trimCaption(cap.id, true, sh.first - cap.start)
            1 -> b.trimCaption(cap.id, false, sh.second - cap.end)
            else -> b.moveCaption(cap.id, sh.first - cap.start)
        }
    }
    fun select() {
        state.clearSelection()
        state.selectedCaption = cap.id
        state.captionTrack = cap.track
    }
    Box(
        Modifier.offset { IntOffset((sidePx + s0 * pps).roundToInt(), y.roundToPx()) }
            .zIndex(if (dragging) 4f else 1f)
            .width(w).height(LANE_H)
            .then(if (dragging) Modifier.shadow(10.dp, RoundedCornerShape(8.dp)) else Modifier)
            .clip(RoundedCornerShape(8.dp)).background(CaptionBg)
            .then(if (selected) Modifier.border(2.5.dp, K.Primary, RoundedCornerShape(8.dp)) else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = desc; role = Role.Button; this.selected = selected }
            .pointerInput(cap.id, pps) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { haptics.heavy(); begin(); select() },
                    onDrag = { ch, dd -> ch.consume(); step(0, dd.x) },
                    onDragEnd = { end(0, false) },
                    onDragCancel = { end(0, true) },
                )
            }
            .clickable {
                haptics.tick()
                state.playing = false
                if (selected) state.selectedCaption = null
                else { select(); state.playhead = cap.start }
            }
            .testTag("simpleCaption:${cap.id}"),
        contentAlignment = Alignment.CenterStart,
    ) {
        Row(Modifier.padding(horizontal = if (selected) 12.dp else 6.dp), verticalAlignment = Alignment.CenterVertically) {
            if (w > 96.dp) Icon(Ic.Subs, null, tint = CaptionFg.copy(alpha = 0.75f), modifier = Modifier.padding(end = 4.dp).size(14.dp))
            Text(cap.text.replace('\n', ' '), color = CaptionFg, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        }
        // selected: a handle on each edge, dragged to make it shorter or longer
        if (selected) for (edge in listOf(-1, 1)) Box(
            Modifier.align(if (edge < 0) Alignment.CenterStart else Alignment.CenterEnd).width(18.dp).fillMaxHeight()
                .pointerInput(cap.id, pps, edge) {
                    // (the edge follows the finger from where it came down – the touch slop's way included)
                    awaitEachGesture {
                        // (the down isn't consumed: a tap on a handle is still the caption's tap)
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val drag = awaitHorizontalTouchSlopOrCancellation(down.id) { ch, _ -> ch.consume() } ?: return@awaitEachGesture
                        haptics.tick(); begin()
                        step(edge, 0f, drag.position.x - down.position.x)
                        val ended = horizontalDrag(drag.id) { ch -> ch.consume(); step(edge, 0f, ch.position.x - down.position.x) }
                        end(edge, !ended)
                    }
                }
                .testTag("simpleCaption:${cap.id}:${if (edge < 0) "start" else "end"}"),
            contentAlignment = Alignment.Center,
        ) { Box(Modifier.width(4.dp).height(LANE_H * 0.55f).clip(RoundedCornerShape(2.dp)).background(K.Primary)) }
    }
}

/**
 * Where a dragged video clip (or title) is dropped to lie over everything as a new layer: the strip's top, over the
 * ruler, while it is dragged ([lit]: the finger is over it).
 */
@Composable
private fun NewLayerRow(left: androidx.compose.ui.unit.Dp, width: androidx.compose.ui.unit.Dp, lit: Boolean) {
    Box(
        Modifier.offset(left + 16.dp, 1.dp).zIndex(3f).width((width - 32.dp).coerceAtLeast(40.dp)).height(RULER_H - 2.dp)
            .clip(RoundedCornerShape(8.dp)).background(if (lit) K.Primary.copy(alpha = 0.25f) else K.Surface)
            .border(1.5.dp, K.Primary.copy(alpha = if (lit) 1f else 0.6f), RoundedCornerShape(8.dp)).testTag("simpleLane:new"),
        contentAlignment = Alignment.Center,
    ) { Text(stringResource(R.string.simple_lane_new), color = K.Primary, fontSize = 12.sp, maxLines = 1) }
}

/**
 * What the row's track has from advanced mode: locked, hidden or muted, its own sound effects – a small mark at the
 * row's start in view. A locked one says why its clips don't move (and offers advanced mode).
 */
@Composable
private fun LaneMarks(state: EditorState, lane: SimpleStripModel.Lane, y: androidx.compose.ui.unit.Dp, left: androidx.compose.ui.unit.Dp, onLocked: (SimpleStripModel.Block) -> Unit) {
    val t = state.trackStates.getOrNull(lane.track) ?: return
    val audio = state.tracks.getOrNull(lane.track)?.kind == TrackKind.AUDIO
    val marks = buildList {
        if (t.locked) add(Ic.Lock to R.string.simple_lane_locked)
        if (audio && t.muted) add(Ic.SpeakerOff to R.string.simple_lane_muted)
        if (!audio && !t.enabled) add(Ic.EyeOff to R.string.simple_lane_hidden)
        if (t.afx.isNotEmpty()) add(Ic.Sliders to R.string.simple_lane_effects)
    }
    if (marks.isEmpty()) return
    val desc = marks.map { stringResource(it.second) }.joinToString(", ")
    Row(
        Modifier.offset(left + 4.dp, y + 6.dp).zIndex(3f).height(LANE_H - 12.dp).clip(RoundedCornerShape(12.dp))
            .background(K.SurfaceHighest.copy(alpha = 0.92f))
            .then(if (t.locked) Modifier.clickable(role = Role.Button) { onLocked(SimpleStripModel.Block.LOCKED) } else Modifier)
            .semantics(mergeDescendants = true) { contentDescription = desc }
            .padding(horizontal = 6.dp).testTag("simpleLane:marks:${lane.track}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) { for (m in marks) Icon(m.first, null, tint = K.OnSurface, modifier = Modifier.size(14.dp)) }
}

/**
 * The timeline's quick swipe down on a clip, also in the strip (the gesture tips name it): through the clip it cuts it
 * where the finger went down (the playhead when that is close). Only a swipe down that leaves the touch slop within
 * [KNIFE_MS] and mostly downwards; anything slower, sideways or upwards is left to the tap, the hold-and-drag and the
 * scrolling. (Put after them in the chain: it sees the touch first.) Until the finger lifts the cut can be taken back:
 * the finger back up to where it went down ([KnifeBack]) greys the line, and letting go there cuts nothing. [onKnife]
 * gets where it cuts and whether it still does, and null when the finger is up. There is no flick up to delete: a clip
 * taken up is a layer over the film (the magnetic timeline's lanes) – Delete in the bar takes it out.
 */
internal fun Modifier.swipeCut(state: EditorState, clip: Clip, pps: Float, haptics: Haptics, onKnife: (Float?, Boolean) -> Unit): Modifier = pointerInput(clip.id, pps) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        // the clip as it is now, not as it was when the gesture began to be watched: keyed by its id, the handler lives on
        // while the clip moves (a clip before it shortened or moved, the film as long) – the cut then went where the clip
        // had been, to the right of the finger, and outside the clip cut nothing
        val c = state.clips.firstOrNull { it.id == clip.id } ?: return@awaitEachGesture
        var cutting = false
        val back = KnifeBack.of(this)
        val t = knifeAt(state, c, pps, down.position.x)
        while (true) {
            val ev = awaitPointerEvent()
            if (ev.changes.count { it.pressed } > 1) { if (cutting) onKnife(null, false); return@awaitEachGesture }
            val ch = ev.changes.firstOrNull { it.id == down.id } ?: run { if (cutting) onKnife(null, false); return@awaitEachGesture }
            if (cutting) {
                ch.consume()
                if (!ch.pressed) {
                    // (taken away by the system: nothing is cut)
                    if (ev.isSystemCancel()) { onKnife(null, false); return@awaitEachGesture }
                    break
                }
                // back up: taken back (grey); down again: it cuts again
                if (back.update(ch.position.y - down.position.y)) { haptics.press(); onKnife(t, back.on) }
                continue
            }
            if (!ch.pressed) return@awaitEachGesture
            val d = ch.position - down.position
            if (abs(d.x) <= viewConfiguration.touchSlop && abs(d.y) <= viewConfiguration.touchSlop) continue
            if (ch.uptimeMillis - down.uptimeMillis >= KNIFE_MS || d.y <= 0f || d.y < abs(d.x) * 1.5f) return@awaitEachGesture
            cutting = true
            state.playing = false
            haptics.press()
            ch.consume()
            back.update(d.y)
            // the red line where it will cut, while the finger is down (as the timeline's knife)
            onKnife(t, true)
        }
        if (back.on) { if (cutPoint(c, t) != null) haptics.confirm(); state.split(c.id, t) }
        onKnife(null, false)
    }
}

/** Where a swipe down at [x] (px into the clip) cuts: that frame, or the playhead within 12 dp of it. */
private fun androidx.compose.ui.unit.Density.knifeAt(state: EditorState, c: Clip, pps: Float, x: Float): Float {
    val t = snapFrame(c.start + x / pps)
    return if (abs(t - state.playhead) * pps < 12.dp.toPx()) state.playhead else t
}

/** The red line of a swipe-down cut, over the row it cuts (grey when taken back; it fades when the finger lifts, on the new edit point). */
private data class KnifeMark(val t: Float, val top: androidx.compose.ui.unit.Dp, val height: androidx.compose.ui.unit.Dp, val held: Boolean,
    /** Still cuts (false: taken back – the finger is back up where it went down). */
    val on: Boolean = true)

@Composable
private fun KnifeLine(mark: KnifeMark?, pps: Float, sidePx: Float) {
    var last by remember { mutableStateOf(mark) }
    if (mark != null) last = mark
    val alpha by androidx.compose.animation.core.animateFloatAsState(if (mark?.held == true) 1f else 0f,
        if (mark?.held == true) androidx.compose.animation.core.snap() else androidx.compose.animation.core.tween(400), label = "knife")
    val m = last ?: return
    if (alpha <= 0f) return
    Canvas(
        Modifier.offset { IntOffset(0, m.top.roundToPx()) }.fillMaxWidth().height(m.height).zIndex(5f)
            .then(if (mark?.held == true) Modifier.testTag(if (mark.on) "simpleStrip:knife" else "simpleStrip:knifeOff") else Modifier)
    ) {
        val x = sidePx + m.t * pps
        // red where it cuts; grey when taken back (the finger back up)
        val red = (if (m.on) Color(0xFFFF6B6B) else K.OnSurfaceVar).copy(alpha = alpha)
        drawRect(red.copy(alpha = 0.18f * alpha), Offset(x - 5.dp.toPx(), 0f), androidx.compose.ui.geometry.Size(10.dp.toPx(), size.height))
        drawRect(red, Offset(x - 1.dp.toPx(), 0f), androidx.compose.ui.geometry.Size(2.dp.toPx(), size.height))
        drawCircle(K.Surface.copy(alpha = alpha), 7.dp.toPx(), Offset(x, size.height / 2f))
        drawCircle(red, 5.dp.toPx(), Offset(x, size.height / 2f))
    }
}

/** Simple mode's first tip, once: how the strip is used (closed for good with OK). */
@Composable
private fun SimpleTip() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var seen by remember { mutableStateOf(AppPrefs.simpleTipSeen(ctx)) }
    if (seen) return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(K.PrimaryContainer)
            .padding(start = 14.dp, end = 6.dp, top = 8.dp, bottom = 8.dp).testTag("simpleTip"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.simple_tip), color = K.PrimarySoft, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.weight(1f))
        PillButton(stringResource(R.string.simple_tip_ok), { AppPrefs.setSimpleTipSeen(ctx); seen = true }, Modifier.testTag("simpleTip:ok"), filled = false)
    }
}

/** What the strip can't show, said plainly, with the way to advanced mode (the project is left as it is). */
@Composable
private fun AdvancedOnly(text: String, onOpen: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(24.dp).testTag("simpleStrip:advancedOnly"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text, color = K.OnSurface, fontSize = 14.sp, lineHeight = 20.sp)
        PillButton(stringResource(R.string.simple_open_advanced), onOpen, Modifier.testTag("simpleStrip:openAdvanced"))
        Spacer(Modifier.height(4.dp))
    }
}

/** How far from a cut (or the film's start or end) the scrubbed playhead is drawn to it. */
private val SNAP_REACH = 16.dp
/** The room the selection's chip takes over the strip's foot (its 44 dp and a little). */
private val CHIP_ROOM = 48.dp
/** How near a cut (a part of the detent's reach) the playhead is caught by it. */
internal const val CATCH = 0.25f

/** For a view shown instead of the timeline: a delete is done at once, as the removal animation that finishes it isn't here. */
@Composable
internal fun RemovalsAtOnce(state: EditorState) {
    LaunchedEffect(state) { snapshotFlow { state.removing.toList() }.collect { state.finishRemovals() } }
}
