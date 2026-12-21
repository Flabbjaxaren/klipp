package se.gendut.klipp

import kotlin.math.abs

/*
 * The magnetic timeline in the editor: the timeline's clips as the magnetic model ([MagTimeline]), its edits as one
 * undo step each (the engine's, or the local timeline's in tests and the demo), and how a plan becomes engine edits.
 */

/** Edges closer than this (s) are the same edge. */
private const val EPS = 1e-3f

/** [this] clip in the magnetic model (rows as [tracks]). */
fun Clip.toMClip(tracks: List<TrackDef>): MClip = MClip(
    id = id,
    video = tracks.getOrNull(track)?.kind?.let { it == TrackKind.VIDEO } ?: (kind.track == TrackKind.VIDEO),
    level = tracks.engineIndex(track).coerceAtLeast(0),
    start = start,
    len = length,
    link = link,
    group = group,
    // a freeze frame, a title or an adjustment shows the same thing whatever is cut off its start
    follows = !hold && (kind == ClipKind.VIDEO || kind == ClipKind.AUDIO || kind == ClipKind.MUSIC),
)

/**
 * The timeline's clips (rows as [tracks]) as the magnetic model; transitions between clips join connected clips, and
 * the captions hang on the storyline as connected clips do.
 */
fun magTimelineOf(clips: List<Clip>, tracks: List<TrackDef>, transitions: List<UiTransition>, side: MagSide, captions: List<UiCaption> = emptyList()): MagTimeline =
    MagTimeline(
        clips.map { it.toMClip(tracks) },
        transitions.mapNotNull { t -> if (t.from != null && t.to != null) t.from to t.to else null },
        side, tracks.videoCount, tracks.audioCount,
        captions = captions.map { MCaption(it.id, it.start, it.end) },
    )

/** The row of lane ([video], [level]) among [rows]. */
fun List<TrackDef>.rowOf(video: Boolean, level: Int): Int = if (video) videoRow(level) else audioRow(level)

/**
 * The clips after [plan] on the local timeline (no engine: tests, the demo), on [rows] (with as many tracks as the plan
 * needs). Pieces get new ids from [newId]; a cut off start moves the source in point.
 */
fun applyMagPlan(clips: List<Clip>, plan: MPlan, rows: List<TrackDef>, newId: () -> Long): List<Clip> {
    val byId = clips.associateBy { it.id }
    val out = ArrayList<Clip>()
    for (f in plan.clips) {
        val piece = plan.pieces.firstOrNull { it.id == f.id }
        val src = byId[piece?.from ?: f.id] ?: continue
        val inAt = if (piece != null) src.srcIn + (piece.at - src.start) * src.speed else src.srcIn
        out += src.copy(
            id = if (piece != null) newId() else src.id,
            track = rows.rowOf(f.video, f.level),
            start = f.start,
            length = f.len,
            srcIn = if (src.hold) inAt else inAt + f.head * src.speed,
        )
    }
    return out
}

/** An edge trim: the in edge moves [delta] s later (positive = shorter), the out edge [delta] s later (positive = longer). */
data class MagTrim(val id: Long, val inEdge: Boolean, val delta: Float)

/** A clip to its new lane and start. */
data class MagMove(val id: Long, val video: Boolean, val level: Int, val start: Float)

/** A plan as engine edits, in this order: the edges that get shorter, one move of everything, the edges that get longer. */
data class MagSteps(val shrink: List<MagTrim>, val moves: List<MagMove>, val extend: List<MagTrim>)

/**
 * How the engine gets from [now] (the clips once the plan's cuts and deletions are made) to [plan]: shorter edges first
 * (in place), then every clip that changes place in one move (they are lifted off together, so they never land on each
 * other), then longer edges – each clip moved to where its longer edge has room. [ids]: the engine's ids of the pieces.
 */
fun magSteps(plan: MPlan, now: Map<Long, MClip>, ids: Map<Long, Long> = emptyMap()): MagSteps {
    val shrink = ArrayList<MagTrim>()
    val moves = ArrayList<MagMove>()
    val extend = ArrayList<MagTrim>()
    for (f in plan.clips) {
        val id = ids[f.id] ?: f.id
        val cur = now[id] ?: continue
        val headCut = f.head
        val tailCut = cur.len - f.head - f.len
        if (headCut > EPS) shrink += MagTrim(id, true, headCut)
        if (tailCut > EPS) shrink += MagTrim(id, false, -tailCut)
        val pos = cur.start + headCut.coerceAtLeast(0f)
        val target = f.start + (-headCut).coerceAtLeast(0f)
        if (abs(target - pos) > EPS || cur.video != f.video || cur.level != f.level) moves += MagMove(id, f.video, f.level, target)
        if (headCut < -EPS) extend += MagTrim(id, true, headCut)
        if (tailCut < -EPS) extend += MagTrim(id, false, -tailCut)
    }
    return MagSteps(shrink, moves, extend)
}

// ------------------------------------------------------------------ the editor's magnetic edits

/** The timeline as the magnetic model (clips being deleted left out). */
fun EditorState.mag(): MagTimeline = magTimelineOf(clips.filter { it.id !in removing }, tracks, transitions, magSide, captions)

/**
 * A magnetic edit as one undo step. With the engine, [plan] is made again from the engine's timeline (the same clips
 * the UI shows); locally the plan is applied at once. False if nothing changes or a locked track is in the way.
 */
fun EditorState.magEdit(
    label: String,
    carry: List<CarriedTransition> = emptyList(),
    dragged: Set<Long> = emptySet(),
    sideBefore: MagSide? = null,
    plan: (MagTimeline) -> MPlan?,
): Boolean {
    // (side state changed for this edit: back to before it when the edit doesn't happen)
    // (only what this edit pinned: another one's, made meanwhile, stays)
    val pinned = if (sideBefore == null) emptySet() else magSide.disconnected - sideBefore.disconnected
    val giveBack = { if (pinned.isNotEmpty()) { magSide = magSide.copy(disconnected = magSide.disconnected - pinned); props?.requestSave() } }
    val mt = mag()
    val p = plan(mt) ?: return false.also { giveBack() }
    // a locked track: nothing on it may move, change or go
    val before = mt.clips.associateBy { it.id }
    val touched = p.removed.mapNotNull { before[it] } + p.clips.mapNotNull { f ->
        val b = before[f.id]
        when {
            b == null -> null
            abs(b.start - f.start) > EPS || abs(b.len - f.len) > EPS || b.level != f.level || b.video != f.video || abs(f.head) > EPS -> b
            else -> null
        }
    } + p.pieces.mapNotNull { before[it.from] }
    val lockedLanes = touched.map { tracks.rowOf(it.video, it.level) } + p.clips.filter { f -> before[f.id]?.let { it.level != f.level } == true }
        .mapNotNull { f -> if (f.level < (if (f.video) tracks.videoCount else tracks.audioCount)) tracks.rowOf(f.video, f.level) else null }
    if (lockedLanes.any { locked(it) }) { onNotice?.invoke(Str.t(R.string.model_track_locked)); giveBack(); return false }
    if (p.stuck > 0) onNotice?.invoke(Str.t(R.string.magnetic_no_free_track))
    backend?.let { b ->
        val withCarry: (MagTimeline) -> MPlan? = { m -> plan(m)?.let { x -> if (carry.isEmpty()) x else x.copy(carry = carry, dragged = dragged) } }
        if (sideBefore != null && sideBefore != magSide) b.magnetic(label, sideBefore to magSide, withCarry) else b.magnetic(label, withCarry)
        return true
    }

    val rows = if (p.videoLanes > tracks.videoCount || p.audioLanes > tracks.audioCount)
        trackRows(maxOf(p.videoLanes, tracks.videoCount), maxOf(p.audioLanes, tracks.audioCount)) else tracks
    val next = applyMagPlan(clips.filter { it.id !in removing }, p, rows, ::newId)
    if (rows != tracks) setTrackRows(rows)
    commit(next)
    if (pinned.isNotEmpty()) linkToLastStep({ magSide = magSide.copy(disconnected = magSide.disconnected - pinned) }, { magSide = magSide.copy(disconnected = magSide.disconnected + pinned) })
    // (the local timeline's captions: moved with what they hang on – not part of its undo, as there)
    if (p.captionShift.isNotEmpty() || p.captionsRemoved.isNotEmpty()) captions = captions.filter { it.id !in p.captionsRemoved }
        .map { c -> p.captionShift[c.id]?.let { d -> c.copy(start = c.start + d, end = c.end + d) } ?: c }
    return true
}

/** Drag a clip to [start] on row [track]: magnetic, or – [position] mode – overwriting and leaving a gap clip. */
fun EditorState.magMove(orig: Clip, start: Float, track: Int, position: Boolean, allTransitions: Boolean = false): Boolean {
    if (locked(orig.track) || locked(track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); return false }
    val level = tracks.engineIndex(track)
    val keep = keepConnected
    val dragged = if (linkedSelection) withPartners(listOf(orig.id)) else setOf(orig.id)
    return magEdit(Str.t(R.string.projectcontroller_undo_move), carried(dragged, allTransitions), dragged) { m ->
        if (position && m.isPrimary(orig.id) && level == orig.toMClip(tracks).level) m.positionMove(orig.id, start, keep)
        else m.move(orig.id, start, level, keep, alone = !linkedSelection)
    }
}

/**
 * The selected clips dragged together by [dt]. The [captions] chosen with them that lie over other clips go as far as the
 * finger went; those over the dragged clips go where their clip goes.
 */
fun EditorState.magMoveBlock(ids: Set<Long>, dt: Float, captions: Set<Long> = emptySet()): Boolean =
    magEdit(Str.t(R.string.projectcontroller_undo_move), carried(ids), ids) { m ->
        val own = m.clips.filter { it.id in ids }
        val apart = m.captions.filter { c -> c.id in captions && own.none { c.start >= it.start - 1e-3f && c.start < it.end - 1e-3f } }
        m.moveBlock(ids, dt, keepConnected)?.let { p ->
            if (apart.isEmpty()) p else p.copy(captionShift = p.captionShift + apart.associate { it.id to dt.coerceAtLeast(-it.start) })
        }
    }

/**
 * The transitions that go with a drag of [dragged]: those selected with it ([EditorState.carriedTransitionIds]), or –
 * [all] (simple mode, where transitions are not selected: a clip takes its cross dissolves along) – every one between a
 * dragged clip and its neighbour.
 */
fun EditorState.carried(dragged: Set<Long>, all: Boolean = false): List<CarriedTransition> {
    val ids = if (all) transitions.map { it.id }.toSet() else carriedTransitionIds
    if (ids.isEmpty()) return emptyList()
    return transitions.filter { it.id in ids && it.anchor == 0 }.mapNotNull { t ->
        val from = t.from ?: return@mapNotNull null
        val to = t.to ?: return@mapNotNull null
        if (from !in dragged && to !in dragged) return@mapNotNull null
        val cut = clips.firstOrNull { it.id == to }?.start ?: t.cut
        CarriedTransition(from, to, t.effect, t.reverse, t.end - t.start, t.start - cut, tracks.getOrNull(t.track)?.kind == TrackKind.AUDIO,
            se.gendut.klipp.engine.TransitionLooks.blurOf(from, to))
    }
}

/**
 * Delete clips: storyline clips close up and take their connected clips; [ripple] false = they become gap clips. The
 * selected [captions] go in the same step.
 */
fun EditorState.magDelete(ids: Set<Long>, ripple: Boolean, captions: Collection<Long> = emptyList()): Boolean =
    magEdit(Str.t(R.string.magnetic_undo_delete)) { m ->
        (if (ripple) m.delete(ids) else m.replaceWithGap(ids))?.let { p ->
            if (captions.isEmpty()) p else p.copy(captionsRemoved = p.captionsRemoved + captions, captionShift = p.captionShift - captions.toSet())
        }
    }

/** Trim clip [id]'s edge by [delta] (see [MagTimeline.trim]): storyline clips ripple. */
fun EditorState.magTrim(id: Long, inEdge: Boolean, delta: Float, sideBefore: MagSide? = null): Boolean {
    val c = clips.firstOrNull { it.id == id } ?: return false.also { if (sideBefore != null) magSide = sideBefore }
    if (locked(c.track)) { onNotice?.invoke(Str.t(R.string.model_track_locked)); if (sideBefore != null) magSide = sideBefore; return false }
    val keep = keepConnected
    val position = positionMode
    return magEdit(Str.t(R.string.projectcontroller_undo_trim), sideBefore = sideBefore) { if (position) it.positionTrim(id, inEdge, delta) else it.trim(id, inEdge, delta, keep) }
}

/**
 * The gap clip starting at [start] made [delta] s longer (negative = shorter) at its end, or at its start ([inEdge]).
 * Position mode: only longer, over what is next to it – nothing ripples.
 */
fun EditorState.magTrimGap(start: Float, delta: Float, inEdge: Boolean = false): Boolean {
    val keep = keepConnected
    val position = positionMode
    return magEdit(Str.t(R.string.magnetic_undo_gap)) { if (position) it.positionTrimGap(start, inEdge, delta) else it.trimGap(start, delta, keep) }
        .also { selectedGap = null }
}

/**
 * Delete the gap clip starting at [start] (what follows closes up; its connected clips go with it). Not in Position
 * mode, where nothing closes up: it says so.
 */
fun EditorState.magDeleteGap(start: Float): Boolean {
    if (positionMode) { onNotice?.invoke(Str.t(R.string.magnetic_gap_position)); return false }
    return magEdit(Str.t(R.string.magnetic_undo_gap)) { it.delete(emptySet(), listOf(start)) }.also { selectedGap = null }
}

/** Lift from storyline: the clip becomes a connected clip where it is, a gap clip takes its place. */
fun EditorState.liftFromStoryline(id: Long): Boolean = magEdit(Str.t(R.string.magnetic_lift)) { it.liftFromStoryline(id) }

/** Overwrite to primary: the connected clip goes down into the storyline where it is. */
fun EditorState.overwriteToPrimary(id: Long): Boolean = magEdit(Str.t(R.string.magnetic_overwrite_primary)) { it.overwriteToPrimary(id) }

/** The side state as an undo step of the shared history (saved with the project). */
private fun EditorState.setSide(label: String, next: MagSide) {
    val before = magSide
    if (next == before) return
    magSide = next
    props?.requestSave()
    recordSide(label, { magSide = before; props?.requestSave() }, { magSide = next; props?.requestSave() })
}

/** Disconnect (or reconnect) connected clips: a disconnected clip stays where it is when the storyline changes. */
fun EditorState.setDisconnected(ids: Collection<Long>, disconnected: Boolean) {
    val all = withPartners(ids)
    val s = magSide
    setSide(Str.t(if (disconnected) R.string.magnetic_disconnect else R.string.magnetic_reconnect),
        s.copy(disconnected = if (disconnected) s.disconnected + all else s.disconnected - all))
}

/** The clip's connection point at timeline time [at] (within the clip); outside it = back to its first frame. */
fun EditorState.setConnectionPoint(id: Long, at: Float) {
    val c = clips.firstOrNull { it.id == id } ?: return
    val off = at - c.start
    val s = magSide
    val points = if (off > EPS && off < c.length - EPS) s.points + (id to off) else s.points - id
    setSide(Str.t(R.string.magnetic_connection_point), s.copy(points = points))
}

/** The clip is a connected clip (in the magnetic timeline): not on V1 and not linked to a V1 clip. */
fun EditorState.isConnected(id: Long): Boolean = magnetic && clips.any { it.id == id } && !mag().isPrimary(id)
