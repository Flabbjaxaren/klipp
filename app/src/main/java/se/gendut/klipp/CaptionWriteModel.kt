package se.gendut.klipp

import androidx.compose.foundation.ScrollState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/*
 * Write: where captions are written and edited, whichever way it was opened (the timeline, a line in the project, the
 * review of automatic captions, the Write tab). Here: the places a new line can take, what Write keeps, and its steps.
 */

/** The shortest place a new caption is offered (s). Editing one that exists keeps its own limit, a frame. */
internal const val CAPTION_NEW_MIN = 0.3f

/** Where a new line can go at the playhead: [here], or – when that is taken – right [before] and [after] what is in the way. */
internal data class CaptionPlaces(val here: CaptionSlot, val before: CaptionSlot? = null, val after: CaptionSlot? = null)

/** (as [captionWriteSlot]: a chosen track's lines, hidden or not; with none chosen the visible ones) */
private fun linesOn(captions: List<UiCaption>, track: Long?) = captions.filter { if (track != null) it.track == track else !it.hidden }

/** The places for a line [length] long at [at]. No caption is ever moved to make room. */
internal fun captionPlaces(captions: List<UiCaption>, track: Long?, at: Float, length: Float): CaptionPlaces {
    val here = captionWriteSlot(captions, track, at, length, CAPTION_NEW_MIN)
    if (here.ok) return CaptionPlaces(here)
    val lines = linesOn(captions, track)
    // what is in the way: the caption the playhead stands in, else the one that starts too soon after it
    val f = captionNewFrame(lines, at)
    val block = lines.firstOrNull { it.takes(f) }
        ?: lines.filter { it.startsAfter(f) }.minByOrNull { it.start } ?: return CaptionPlaces(here)
    val from = captionFree(lines.filter { it.id != block.id && it.end <= block.start + 1e-3f }.maxOfOrNull { it.end } ?: 0f)
    val room = block.start - from
    val before = if (room < CAPTION_NEW_MIN - 1e-4f) null else {
        val start = if (length >= room) from else maxOf(from, snapFrame(block.start - length))
        CaptionSlot(start, block.start - start, null)
    }
    return CaptionPlaces(here, before, captionWriteSlot(captions, track, block.end, length, CAPTION_NEW_MIN).takeIf { it.ok })
}

/** The place nearest [at] that is free: there, after or before what is in the way, else after the track's last caption. */
internal fun captionPlaceNear(captions: List<UiCaption>, track: Long?, at: Float, length: Float): CaptionSlot {
    val p = captionPlaces(captions, track, at, length)
    return p.here.takeIf { it.ok } ?: p.after ?: p.before ?: CaptionSlot(captionFree(linesOn(captions, track).maxOfOrNull { it.end } ?: 0f), length, null)
}

/**
 * Plus while a text is typed: the first gap from [from] on that has room for a new line, never one before it. After the
 * track's last caption there is always one. (One walk over the lines: a track can hold thousands without a gap.)
 */
internal fun captionFreeAfter(captions: List<UiCaption>, track: Long?, from: Float, length: Float): CaptionSlot {
    var at = from
    for (c in linesOn(captions, track).filter { it.end > from }.sortedBy { it.start }) {
        val start = maxOf(at, captionFree(at))
        val room = c.start - start
        if (room >= CAPTION_NEW_MIN - 1e-4f) return CaptionSlot(start, minOf(length, room), null)
        at = maxOf(at, c.end)
    }
    return CaptionSlot(maxOf(at, captionFree(at)), length, null)
}

/**
 * Where a line goes that was asked for with two taps in a gap: at [at], where the first one put the playhead – or, when the
 * magnet took that to a place where no line can start, in the gap at the finger itself, [touched]. Null: it is too short.
 */
internal fun captionGapSlot(captions: List<UiCaption>, track: Long?, at: Float, touched: Float, length: Float): CaptionSlot? {
    captionPlaces(captions, track, at, length).here.takeIf { it.ok }?.let { return it }
    val p = captionPlaces(captions, track, snapFrame(touched).coerceAtLeast(0f), length)
    return p.here.takeIf { it.ok } ?: p.before.takeIf { p.here.problem == CaptionSlotProblem.NO_ROOM }
}

/** Which of its track's texts one is, counted from 1, and its neighbours. A new line counts as one of them. */
internal data class CaptionPosition(val number: Int, val total: Int, val previous: UiCaption?, val next: UiCaption?)

private val byTime = compareBy<UiCaption>({ it.start }, { it.id })

internal fun captionPosition(captions: List<UiCaption>, c: UiCaption): CaptionPosition {
    val lines = captions.filter { it.track == c.track }.sortedWith(byTime)
    val i = lines.indexOfFirst { it.id == c.id }
    return CaptionPosition(i + 1, lines.size, lines.getOrNull(i - 1), if (i < 0) null else lines.getOrNull(i + 1))
}

/** The same for a new line at [slot] on [track] (null: a track that isn't made yet). */
internal fun captionPosition(captions: List<UiCaption>, track: Long?, slot: CaptionSlot): CaptionPosition {
    val lines = captions.filter { track != null && it.track == track }.sortedWith(byTime)
    val i = lines.count { it.start < slot.start }
    return CaptionPosition(i + 1, lines.size + 1, lines.getOrNull(i - 1), lines.getOrNull(i))
}

/** The dialog belongs to the project editor. Switching between portrait and landscape
 * replaces the whole panel without replacing the open project. */
internal class CaptionRename(val project: Any?, val id: Long, name: String, val fromList: Boolean = false) {
    val field = mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(name, androidx.compose.ui.text.TextRange(0, name.length)))

    fun save(w: CaptionWriteState, backend: PropsBackend, name: String) {
        if (w.rename !== this) return
        if (project == w.project && backend.captionTracks.any { it.id == id })
            backend.renameCaptionTrack(id, name)
        w.rename = null
    }
}

/** What Write keeps while it is open, and what the captions sheet needs to come back as it was left. */
internal class CaptionWriteState {
    var cursorAtStart: Long? = null
    /** Only the latest navigation can be completed by an asynchronous save. */
    var switchRequest: Any? = null
    /** Write has been opened and not left ([EditorState.editingCaption] can be turned off under it, by an undo). */
    var open by mutableStateOf(false)
    /** Pulled down with the finger: it slides on out. */
    var pulled by mutableStateOf(false)
    /** Left for the timeline with Done or Back: it goes down the way it came up. (To another panel it is gone at once.) */
    var lowered by mutableStateOf(false)
    /** It slides out, or did as it was last closed. */
    val slides: Boolean get() = pulled || lowered
    /** Write's panels on the screen, one on its way out too: each counts itself in and out (see EditPage). */
    var panels by mutableStateOf(0)
    /** Direct entry from the timeline. Keep Write's navigation out of the way until
     * the keyboard has arrived or focus is released without an on-screen keyboard. */
    var enteringText by mutableStateOf<Long?>(null)
    /** Another round: opened again while it slides out it starts anew, not from where the finger let it go. */
    var round by mutableStateOf(0)
    fun opened(direct: Long? = null) {
        enteringText = direct
        if (slides) { pulled = false; lowered = false; round++ }
        open = true
    }
    /** The part of the captions sheet Write goes back to; null = the timeline. */
    var back by mutableStateOf<CaptionsPart?>(null)
    /** No caption is shown: a gap, or a new line being written ([draft]). */
    var empty by mutableStateOf(false)
    /** The place of the new line being written; its text is [EditorState.captionDraft]. */
    var draft by mutableStateOf<CaptionSlot?>(null)
    /** The new line's track (null: none yet – one is made when the line is saved). */
    var track by mutableStateOf<Long?>(null)
    /** The caption shown before the new line was begun (Cancel goes back to it). */
    var before: Long? = null
    /** The caption last shown. */
    var shown: Long? = null
    /** The caption being deleted: not shown again while the engine takes it away. */
    var removing by mutableStateOf<Long?>(null)
    /** This caption's field takes the keyboard, once. */
    var keyboard by mutableStateOf<Long?>(null)
    /** Plus was pressed where there is no room: Before or After is being chosen. */
    var choosing by mutableStateOf(false)
    /** The caption held in the timeline, by its id: its menu is open. Neither the playhead nor what Write shows moves for it. */
    var menu by mutableStateOf<Long?>(null)
    var rename by mutableStateOf<CaptionRename?>(null)
    /** Leaving with a line that isn't saved: asked about first. */
    var asking by mutableStateOf(false)
    /** The open caption has unsaved text or a pending change. */
    var unfinished: Long? = null
    /** Reserved only between the final check and refresh of an automatic import. */
    var importing by mutableStateOf<Long?>(null)
    fun canPullDown(text: String) = !saving && unfinished == null && (draft == null || text.isBlank())
    /** A new line is on its way to the engine. */
    var saving by mutableStateOf(false)
    var saveToken: Any? = null
    /** How long a new caption is (the setting). */
    var seconds: () -> Float = { 2f }

    /** The sheet opens again on this part, with its search and scroll as they were. */
    var returning: CaptionsPart? = null
    val find = CaptionFind()
    var listTrack: Long? = null
    var listShown = CAPTION_PAGE
    private val scrolls = HashMap<CaptionsPart, ScrollState>()
    fun scroll(part: CaptionsPart) = scrolls.getOrPut(part) { ScrollState(0) }

    /** The captions sheet opens: the part it comes back to, or null – opened anew, nothing searched and at the top. */
    fun openSheet(): CaptionsPart? {
        val part = returning
        returning = null
        if (part == null) { find.reset(); listTrack = null; listShown = CAPTION_PAGE; scrolls.clear() }
        return part
    }

    // A project may have been closed and reopened while a text save was pending.
    var projectVisit = 0L
        private set
    var project: Any? = null
        private set
    fun savedElsewhere(state: EditorState, owner: Any?, original: String) {
        if (owner == null) return
        if (drafts[owner] == original) drafts.remove(owner)
        if (project == owner && state.captionDraft == original && !saving) state.captionDraft = ""
    }
    private val drafts = HashMap<Any, String>()

    /** Another project is shown: Write starts over, and a line not saved waits in the project it was written in. True = it was another. */
    fun showProject(state: EditorState, id: Any?): Boolean {
        val old = project
        if (id == null || id == old) return false
        project = id
        rename = null
        if (old == null) return false
        projectVisit++
        // (the track chosen was the other project's: its id can be another track here)
        state.captionTrack = null
        if (state.captionDraft.isNotBlank()) drafts[old] = state.captionDraft
        state.captionDraft = drafts.remove(id).orEmpty()
        removing = null
        // (still on its way out: what it shows is the other project's)
        pulled = false; lowered = false
        switchRequest = null; enteringText = null; unfinished = null; open = false; back = null; empty = false; draft = null; track = null; before = null; shown = null; keyboard = null
        choosing = false; menu = null; asking = false; saving = false; saveToken = null; returning = null
        return true
    }
}

/** Write shows over the timeline. */
internal val EditorState.captionWriteShown: Boolean get() = editingCaption && (selectedCaption != null || captionWrite.empty)

/** Write is closed and slides out: a picture of what it showed, which takes no touches and follows nothing. */
internal val EditorState.captionWriteLeaving: Boolean get() = !captionWriteShown && captionWrite.slides

/** It was pulled down and is still on its way out: the picture goes with it, on [writePulledMove]. (Not once it is gone.) */
internal val EditorState.captionWritePulledOut: Boolean get() = captionWriteLeaving && captionWrite.pulled && captionWrite.panels > 0

/** Write shows, or something of it is still on the screen: the dock and the selection's chip wait until it is gone. */
internal val EditorState.captionWriteInTheWay: Boolean get() = captionWriteShown || captionWrite.panels > 0

/** The track Write is on: the shown caption's, the new line's, else the one the captions sheet edits. */
internal fun captionWriteTrack(state: EditorState): Long? {
    val c = state.selectedCaption?.let { id -> state.captions.firstOrNull { it.id == id } }
    if (c != null) return c.track
    if (state.captionWrite.empty && state.captionWrite.draft != null) return state.captionWrite.track
    return captionEditTrack(state, state.props?.captionTracks.orEmpty())
}

/** Shows [c] in Write. [still]: the playhead and the playback are left as they are. */
internal fun showCaptionInWrite(state: EditorState, c: UiCaption, keyboard: Boolean = false, still: Boolean = false) {
    val w = state.captionWrite
    if (!still) state.playing = false
    val direct = keyboard && !state.captionWriteShown
    state.captionPanel.toWrite(direct)
    // the picture shows what is typed: the playhead into the caption when it stands outside it
    if (!still && !state.pictureHas(c)) state.playhead = c.start
    state.clearSelection()
    state.selectedCaption = c.id
    // (its track is the one edited from here on, wherever captions are)
    state.captionTrack = c.track
    w.empty = false; w.draft = null; w.choosing = false; w.asking = false; w.removing = null
    w.shown = c.id; w.opened(if (direct) c.id else null)
    if (direct) state.writeMotion.enter()
    w.keyboard = if (keyboard) c.id else null
    state.editingCaption = true
}

/** Write with no caption: the playhead stands in a gap. */
internal fun showGapInWrite(state: EditorState) {
    val w = state.captionWrite
    state.captionPanel.toWrite(direct = false)
    state.clearSelection()
    w.empty = true; w.draft = null; w.choosing = false; w.asking = false; w.shown = null; w.opened()
    state.editingCaption = true
}

/** Begins (or goes on with) a new line at [slot] on [track]: nothing is in the project until it is saved. */
internal fun startCaptionDraft(state: EditorState, slot: CaptionSlot, track: Long?) {
    val w = state.captionWrite
    state.captionPanel.toWrite(direct = false)
    // (open, though hidden: the project read anew while a line was saved – the way back stays)
    if (!w.open) w.back = null
    // (a new line in place of another: Cancel goes back past both)
    w.before = state.selectedCaption ?: w.before.takeIf { w.empty && w.draft != null }
    state.playing = false
    state.playhead = slot.start
    state.clearSelection()
    w.track = track; w.empty = true; w.draft = slot; w.choosing = false; w.menu = null; w.asking = false; w.opened()
    state.editingCaption = true
}

/** The line not saved yet is shown again: where it was, else at the free place nearest the playhead. */
internal fun resumeCaptionDraft(state: EditorState) {
    val w = state.captionWrite
    if (state.captionWriteShown && w.empty && w.draft != null) return
    val track = captionWriteTrack(state)
    startCaptionDraft(state, captionPlaceNear(state.captions, track, state.playhead, w.seconds()), track)
}

/** Plus: a new line at the playhead – or, where there is no room, the choice of Before and After. */
internal fun captionPlus(state: EditorState) {
    val w = state.captionWrite
    if (state.captionDraft.isNotBlank()) { resumeCaptionDraft(state); return }
    val track = captionWriteTrack(state)
    val p = captionPlaces(state.captions, track, state.playhead, w.seconds())
    if (p.here.ok) { startCaptionDraft(state, p.here, track); return }
    if (!state.captionWriteShown) {
        val c = state.captions.firstOrNull { it.id == state.selectedCaption }
        w.back = null
        if (c != null) { val at = state.playhead; showCaptionInWrite(state, c); state.playhead = at } else showGapInWrite(state)
    }
    w.choosing = true
}

/** Cancel: the new line is thrown away, and what was shown before it shows again. */
internal fun cancelCaptionDraft(state: EditorState) {
    val w = state.captionWrite
    if (w.saving) return
    state.captionDraft = ""
    w.saving = false; w.saveToken = null
    val c = w.before?.let { id -> state.captions.firstOrNull { it.id == id } }
    if (c != null) showCaptionInWrite(state, c) else showGapInWrite(state)
}

/**
 * Saves the line in [EditorState.captionDraft] at [slot]; with no track yet a named one is made first. The text goes from
 * the draft only once the caption is in the project – a refusal leaves it. [onSaved]: the caption and its track.
 */
internal fun saveCaptionLine(state: EditorState, backend: PropsBackend, slot: CaptionSlot, track: Long?, onSaved: (Long, Long) -> Unit) {
    val w = state.captionWrite
    val text = state.captionDraft.trim()
    if (text.isEmpty() || !slot.ok || w.saving) return
    val token = Any()
    w.saveToken = token; w.saving = true
    val owner = w.project
    val original = state.captionDraft
    val name = newCaptionTrackName(backend.captionTracks) { Str.t(R.string.captiontracks_new_name, it) }
    backend.saveWrittenCaption(slot, text, track, name) { id, on ->
        if (w.saveToken !== token) {
            if (id != null && on != null) w.savedElsewhere(state, owner, original)
            return@saveWrittenCaption
        }
        w.saveToken = null
        w.saving = false
        if (id == null || on == null) {
            if (track != null && backend.captionTracks.none { it.id == track }) {
                w.track = captionEditTrack(state, backend.captionTracks)
                w.draft = captionPlaceNear(state.captions, w.track, slot.start, w.seconds())
                state.playhead = w.draft!!.start
                state.onNotice?.invoke(Str.t(R.string.caption_write_place_taken))
            }
            return@saveWrittenCaption
        }
        state.captionTrack = on
        if (state.captionDraft == original) {
            state.captionDraft = ""
            onSaved(id, on)
        }
    }
}

/**
 * Done and plus on a new line: saved, then shown in Write – or, with [next], a new line in the first gap after it. [go]:
 * where to instead, once it is saved (false: nowhere, the saved line is shown). Has the user meanwhile played, dragged or
 * asked for something else, the saved line is shown with the playhead and the playback left alone.
 */
internal fun finishCaptionDraft(state: EditorState, next: Boolean, close: Boolean = false, go: (() -> Boolean)? = null) {
    val w = state.captionWrite
    val backend = state.props ?: return
    val asked = w.draft ?: return
    if (state.captionDraft.isBlank() || w.saving) return
    // (the captions may have changed since the line was begun)
    val slot = captionWriteSlot(state.captions, w.track, asked.start, asked.length, CAPTION_NEW_MIN)
    if (!slot.ok) {
        val near = captionPlaceNear(state.captions, w.track, asked.start, w.seconds())
        w.draft = near
        state.playhead = near.start
        state.onNotice?.invoke(Str.t(R.string.caption_write_place_taken))
        return
    }
    val request = Any()
    w.switchRequest = request
    saveCaptionLine(state, backend, slot, w.track) { id, track ->
        val latest = w.switchRequest === request
        if (latest) w.switchRequest = null
        // (left meanwhile: the caption is saved, Write stays closed)
        if (w.open) {
            val c = state.captions.firstOrNull { it.id == id }
            when {
                close -> closeCaptionWrite(state)
                // (a listen to the new line goes on as one to the caption it became)
                !latest && c != null -> { state.captionPreview?.saved(id); showCaptionInWrite(state, c, keyboard = state.typingInPanel, still = true) }
                latest && go != null && go() -> {}
                latest && next -> writeCaptionAfter(state, c?.end ?: slot.end, track, id)
                c != null -> showCaptionInWrite(state, c)
                else -> showGapInWrite(state)
            }
        }
    }
}

/** A new line in the first gap from [end] on, with [from] to go back to on Cancel. */
internal fun writeCaptionAfter(state: EditorState, end: Float, track: Long?, from: Long) {
    startCaptionDraft(state, captionFreeAfter(state.captions, track, end, state.captionWrite.seconds()), track)
    state.captionWrite.before = from
}

/** From the text being typed to [c]: at its start, and the keyboard stays up. */
internal fun goToCaption(state: EditorState, c: UiCaption) {
    showCaptionInWrite(state, c, keyboard = true)
    state.playhead = c.start
}

/** From a new line to caption [to] on its track: the line is saved first, an empty one is let go of. */
internal fun leaveCaptionDraft(state: EditorState, to: Long) {
    val w = state.captionWrite
    val track = w.track
    if (w.saving || w.draft == null) return
    fun go(): Boolean {
        val c = state.captions.firstOrNull { it.id == to && it.track == track } ?: return false
        goToCaption(state, c)
        return true
    }
    if (state.captionDraft.isNotBlank()) finishCaptionDraft(state, next = false, go = ::go)
    else if (state.captions.any { it.id == to && it.track == track }) { state.captionDraft = ""; go() }
}

/** Two taps in a gap: a new line there ([at] and [touched]: see [captionGapSlot]). False, and why is said, when it is too short. */
internal fun writeInGap(state: EditorState, track: Long?, at: Float, touched: Float): Boolean {
    val slot = captionGapSlot(state.captions, track, at, touched, state.captionWrite.seconds())
    if (slot == null) { state.onNotice?.invoke(Str.t(R.string.titleui_caps_write_no_room)); return false }
    startCaptionDraft(state, slot, track)
    return true
}

/** The same with a new line already begun: that one is saved first, an empty one moves here. Inside its own place nothing happens. */
internal fun leaveDraftForGap(state: EditorState, at: Float, touched: Float) {
    val w = state.captionWrite
    val draft = w.draft ?: return
    val track = w.track
    if (w.saving || touched >= draft.start && touched < draft.end) return
    if (state.captionDraft.isNotBlank()) finishCaptionDraft(state, next = false, go = { writeInGap(state, track, at, touched) })
    else { state.captionDraft = ""; writeInGap(state, track, at, touched) }
}

// ---------------------------------------------------------------- the layout (dp)

/** The head, the track chosen under it (its name only, in simple mode with several tracks), the keys and the line under them. */
internal const val WRITE_HEAD = 54f
internal const val WRITE_HEAD_TYPING = 52f
internal const val WRITE_TRACK = 44f
internal const val WRITE_TRACK_NAME = 20f
/** Between the text's box and the keys, and between the keys and the line under them. */
internal const val WRITE_GAP = 8f
/** Between the line under the keys and the ruler. */
internal const val WRITE_RULER_GAP = 12f
/** The text's box: its least height (it takes what the panel has to spare), and the air around it, half on each side. */
internal const val WRITE_TEXT_MIN = 60f
internal const val WRITE_TEXT_AIR = 12f
/** The keys with their air: what the text's own air lacks of the gap over them, and the gap under them. */
internal const val WRITE_KEYS_TOP = WRITE_GAP - WRITE_TEXT_AIR / 2f
internal const val WRITE_KEYS = WRITE_KEYS_TOP + 48f + WRITE_GAP
/** The line under the keys, as high whether it says something or is empty, and the air to the ruler. The tip is higher, with less air under it. */
internal const val WRITE_TIP_HEIGHT = 48f
internal const val WRITE_NOTE = 44f + WRITE_RULER_GAP
/** The ruler and the high TXT lane; the floating bar's height is added under them. */
internal const val WRITE_STRIP = 88f
/** The sound's row under the TXT lane, where there is room to spare. */
internal const val WRITE_SOUND = 40f
/** Between the timeline's last row and undo and redo under it: a part of the ground the timeline is dragged on. */
internal const val WRITE_AIR = 10f

/**
 * The least height of Write's panel (the floating bar not counted) at which all of it shows without scrolling, at the
 * ordinary text size: what the picture above must leave.
 */
internal const val WRITE_PANEL_MIN = WRITE_HEAD + WRITE_TRACK + WRITE_TEXT_MIN + WRITE_TEXT_AIR + WRITE_KEYS + WRITE_NOTE + WRITE_STRIP + WRITE_AIR

/** With the transport beside Write there is usually no dock below it. Keep the
 * ruler, caption blocks and keys reachable before spending height on hints. */
internal fun writePanelMin(simple: Boolean) = WRITE_PANEL_MIN - if (simple) WRITE_TRACK - WRITE_TRACK_NAME else 0f

internal const val WRITE_INLINE_WIDTH = 385f
internal const val WRITE_LARGE_TEXT = 1.3f
/** The least room of the low panel where the track has a row of its own (too narrow for it in the head). */
internal const val WRITE_COMPACT_MIN = 334f
internal fun compactWrite(width: Float, room: Float, scale: Float = 1f, simple: Boolean = false) =
    scale <= WRITE_LARGE_TEXT && room < writePanelMin(simple) &&
        (width >= WRITE_INLINE_WIDTH || room >= WRITE_COMPACT_MIN)

internal const val WRITE_COMPACT_KEYS = 52f
internal fun compactGround(room: Float): Float =
    (room - WRITE_HEAD_TYPING - WRITE_TEXT_MIN - WRITE_TEXT_AIR - WRITE_COMPACT_KEYS - WRITE_STRIP).coerceIn(0f, 48f)

/** The low panel's heights. The ground under the rows is the [bar]'s room and the air over it – without a bar, what is left. */
internal fun compactSizes(height: Float, bar: Float, track: Float): WriteSizes {
    val room = height - bar
    val left = compactGround(room - track)
    val ground = if (bar > 0f) bar + minOf(left, WRITE_AIR) else left
    return WriteSizes(WRITE_STRIP + ground, WRITE_TEXT_MIN, ground)
}

/**
 * Write's heights without the keyboard: the [strip] with the empty [ground] at its foot (the bar's room and the air over
 * it), and the [text]'s box.
 */
internal data class WriteSizes(val strip: Float, val text: Float, val ground: Float = 0f)

/**
 * How much of the timeline is to be seen over the keyboard, with [room] over the keys: its rows as they are without the
 * keyboard ([rest]) – none is made lower or higher – or the ruler and the TXT lane alone, the rest under the keys.
 */
internal fun typedRows(room: Float, rest: WriteSizes): Float = if (room >= 388f) rest.strip - rest.ground else WRITE_STRIP

/** From this width plus is in the head while a text is typed; narrower it is in the menu beside it. */
internal const val WRITE_PLUS_WIDTH = 360f
/** Up to this text size Done is a word in the typed head, larger it is a check mark. */
internal const val WRITE_DONE_WORD = 1.15f
/** Under the text, between it and the keys: the air a field of whole lines has inside it, over and under together. */
private const val WRITE_TYPED_AIR = 28f

/**
 * What stands over the keyboard, each part whole or not at all: the timeline's [strip], the [track] chosen for a new line,
 * the [tools] (start, split, end) and the [note] under them. What isn't there is in the menu, and the timeline is scrolled
 * up. [field]: the most the text's box is high (dp). [word]: there is room under an empty text to say it isn't saved.
 * [count]: there is room for the position, also where it has a line of its own.
 */
internal data class TypedLayout(val field: Float, val strip: Boolean, val tools: Boolean, val note: Boolean, val track: Boolean = false, val word: Boolean = true,
                                val count: Boolean = true)

/** The position's own line under the text, when the text is too large to share its box with it. */
internal fun typedCountHeight(scale: Float): Float = if (scale > WRITE_LARGE_TEXT) 16f * scale else 0f

/**
 * [TypedLayout] for [room] (dp) over the keys. It follows from the height the panel will have, not from where the keyboard
 * is on its way: nothing comes or goes under the move. [strip]: the timeline's height, [track] the row's (0: none asked for).
 */
internal fun typedLayout(room: Float, strip: Float, scale: Float, track: Float = 0f): TypedLayout {
    val large = scale > WRITE_LARGE_TEXT
    val least = maxOf(WRITE_TEXT_MIN, WRITE_TYPED_AIR + 21f * scale)
    val wanted = maxOf(88f * scale.coerceIn(1f, WRITE_LARGE_TEXT), least)
    var left = room - WRITE_HEAD_TYPING - WRITE_TEXT_AIR - typedCountHeight(scale)
    val seen = left - least >= strip
    if (seen) left -= strip
    val field = minOf(wanted, left).coerceAtLeast(least)
    left -= wanted
    fun fits(height: Float): Boolean = (seen && left >= height).also { if (it) left -= height }
    val picker = track > 0f && fits(if (large) track * scale / WRITE_LARGE_TEXT else track)
    val tools = fits(12f + maxOf(48f, 40f * scale))
    val note = tools && fits(36f * maxOf(1f, scale))
    // (the lowest field, as WriteTextRoom.tight has it: one line with 5 dp over and under. The air under the count may go)
    val count = !large || room - WRITE_HEAD_TYPING - WRITE_TEXT_AIR / 2f - typedCountHeight(scale) >= maxOf(48f, 10f + 21f * scale)
    return TypedLayout(field, seen, tools, note, picker, field - least >= 20f * scale, count)
}

/** The head's height (dp) without the keyboard, [head] at the ordinary text size: with large text its title (34 sp a line) is higher than that. */
internal fun restHeadSeen(head: Float, typing: Boolean, scale: Float): Float =
    if (scale > WRITE_LARGE_TEXT && !typing) maxOf(head, 34f * scale) else head

/**
 * What the timeline leaves (dp) under the head without the keyboard, in a panel too low for it all: the text's least room.
 * With large text that is a whole line of it, and the [track]'s row over it (0: none) as high as its words make it.
 */
internal fun restBody(track: Float, scale: Float, simple: Boolean): Float =
    if (scale <= WRITE_LARGE_TEXT) WRITE_TEXT_MIN + WRITE_TEXT_AIR
    else maxOf(WRITE_TEXT_MIN, 16f + 21f * scale) + WRITE_TEXT_AIR + if (track > 0f) maxOf(track, (if (simple) 15f else 24f) * scale) else 0f

/**
 * How much (px) of the timeline's [strip] stands in a panel [panel] high: what the [head] and the text's least room
 * ([body]) leave. The rest lies under the panel's foot, or the keyboard, and comes up as the text is scrolled away.
 */
internal fun stripSeen(panel: Int, head: Int, body: Int, strip: Int): Int = (panel - head - body).coerceIn(0, strip)

/**
 * How far (px) the timeline has come up at [scroll] of [max]: the last [hidden] px of the way are its own, right behind the
 * end of what is scrolled.
 */
internal fun stripLift(scroll: Int, max: Int, hidden: Int): Int = (scroll - (max - hidden).coerceAtLeast(0)).coerceIn(0, hidden)

/** What is always left (dp) of the head as the timeline is scrolled up: there the finger scrolls it down again. */
internal const val WRITE_HEAD_LEFT = 32f

/**
 * Where (px) the timeline's top stands when it begins at [at] and is scrolled up by [lift]: never over the [head] – but
 * over the keyboard, where there is less room under the head than its [rows] are high (0: they have it), as far over the
 * head's foot as they need to be whole, with [keep] px of the head left. [way]: how far the layout is on its way there.
 */
internal fun stripTop(at: Int, lift: Int, head: Int, rows: Int, keep: Int, way: Float): Int {
    if (lift <= 0) return at
    val least = between(head, maxOf(at - rows, keep).coerceAtMost(head), way)
    return maxOf(at - lift, minOf(at, least))
}

/**
 * Write in a panel [height] high, of which the floating bar covers [bar]. The same for a caption and for a gap, so the
 * timeline never moves. In a panel too low for it all a part of the timeline is under the foot, see [stripSeen].
 *
 * The text gets the pixels the other parts leave, each rounded on its own as the layout does: summed in dp they were up
 * to four pixels higher than the panel (440 dpi), and it scrolled. At the least height the text gives those pixels.
 */
internal fun writeSizes(height: Float, bar: Float, head: Float, track: Float, density: Density = Density(1f)): WriteSizes {
    val room = height - bar
    val strip = WRITE_STRIP + if (room >= WRITE_PANEL_MIN + WRITE_SOUND) WRITE_SOUND else 0f
    val ground = if (bar > 0f) bar + WRITE_AIR else 0f
    val text = with(density) {
        fun px(dp: Float) = dp.dp.roundToPx()
        val left = px(height) - px(strip + ground) - px(head) - px(track) - 2 * px(WRITE_TEXT_AIR / 2f) -
            writeKeysTop().roundToPx() - px(48f) - px(WRITE_GAP) - px(WRITE_NOTE)
        left.coerceAtLeast(px(WRITE_TEXT_MIN) - WRITE_ROUNDING).toDp().value
    }
    return WriteSizes(strip + ground, text, ground)
}

/** The most pixels Write's eight rounded parts can be over their sum in dp (half a pixel each). */
private const val WRITE_ROUNDING = 4

/** [WRITE_KEYS_TOP] in whole pixels: with the text's own air under it, rounded apart, the gap is as high as the one under the keys. */
internal fun Density.writeKeysTop(): Dp = (WRITE_GAP.dp.roundToPx() - (WRITE_TEXT_AIR / 2f).dp.roundToPx()).toDp()

// ---------------------------------------------------------------- the menu of a caption, shown or held

/**
 * Caption [id] was held in Write's timeline: its menu opens. Nothing while a line or a text isn't saved, or something is
 * asked. [saved]: the engine has just taken the text, which Write knows of only when it is composed.
 */
internal fun holdCaption(state: EditorState, id: Long, saved: Boolean = false) {
    val w = state.captionWrite
    if (!state.captionWriteShown || w.draft != null || w.saving || !saved && w.unfinished != null || w.asking || w.choosing) return
    if (state.captions.none { it.id == id }) return
    w.menu = id
}

/** The playhead stands in [c] with at least a frame on each side of it, as a clip's cut asks. */
internal fun captionHolds(c: UiCaption, at: Float): Boolean = snapFrame(at).let { it - c.start > FRAME / 2 && c.end - it > FRAME / 2 }

/** A delayed Write action belongs to this visit, even if another project has identical captions. */
internal fun EditorState.captionEditGuard(backend: PropsBackend): () -> Boolean {
    val visit = captionWrite.projectVisit
    val controller = backend as? se.gendut.klipp.engine.ProjectController
    val epoch = controller?.snapshotEpoch
    return { props === backend && captionWrite.projectVisit == visit && controller?.projectEpoch == epoch }
}

/** A late swap answer counts only if both captions are still where they were; texts may differ. */
internal fun EditorState.captionSwapGuard(backend: PropsBackend, from: UiCaption, to: UiCaption): () -> Boolean {
    val sameVisit = captionEditGuard(backend)
    fun unmoved(c: UiCaption) =
        captions.any { it.id == c.id && it.track == c.track && it.start == c.start && it.end == c.end }
    return { sameVisit() && unmoved(from) && unmoved(to) }
}

/** Cuts [c] at [at]; when it is the one shown, the picture stays on its first part. */
internal fun splitInWrite(state: EditorState, backend: PropsBackend, c: UiCaption, at: Float) {
    val sameProject = state.captionEditGuard(backend)
    backend.splitCaption(c.id, at)
    backend.afterCaptionEdits { if (sameProject()) finishCaptionSplit(state, c, at) }
}

/** Shows [c] with the playhead left where it is. */
private fun showInPlace(state: EditorState, c: UiCaption) {
    val at = state.playhead
    showCaptionInWrite(state, c)
    state.playhead = at
}

/**
 * [first] joined with [second], the one after it. The joined caption is [first]'s: Write goes over to it before [second]
 * goes away under it – and back, when they weren't joined.
 */
internal fun mergeInWrite(state: EditorState, backend: PropsBackend, first: UiCaption, second: UiCaption) {
    val sameProject = state.captionEditGuard(backend)
    val moved = state.selectedCaption == second.id
    if (moved) showInPlace(state, first)
    backend.mergeCaptions(first.id, second.id)
    if (moved) backend.afterCaptionEdits {
        if (sameProject() && state.captionWriteShown && state.selectedCaption == first.id)
            state.captions.firstOrNull { it.id == second.id }?.let { showInPlace(state, it) }
    }
}

/** Deletes [c]. The one shown leaves Write on the gap after it; another one leaves what is shown as it is. */
internal fun deleteInWrite(state: EditorState, backend: PropsBackend, c: UiCaption) {
    val w = state.captionWrite
    if (state.selectedCaption == c.id) { state.captionTrack = c.track; showGapInWrite(state) }
    if (w.empty) w.removing = c.id
    backend.deleteCaption(c.id)
}

/**
 * Leaves Write for where it was opened from – or, with [toTimeline] (Done in its head), always for the timeline. A line not
 * saved is asked about first; kept open, Write still knows its way back.
 */
internal fun closeCaptionWrite(state: EditorState, toTimeline: Boolean = false) {
    val w = state.captionWrite
    // (closed already: Done once more on its way out)
    if (w.saving || state.captionWriteLeaving) return
    if (w.unfinished != null && w.unfinished == state.selectedCaption) {
        state.onNotice?.invoke(Str.t(R.string.caption_write_finish))
        return
    }
    if (state.captionWriteShown && w.empty && w.draft != null && state.captionDraft.isNotBlank()) { w.asking = true; return }
    if (toTimeline) w.back = null
    // (what it showed stays while it slides away: [CaptionWriteState.empty] is set anew when it is opened, and the panel
    // keeps the rest itself)
    if (state.captionWriteShown && w.back == null && !w.pulled) w.lowered = true
    // (to another part of the captions: the sheet goes on from where Write's edge is. Pulled down, Write is on its way out)
    if (!w.pulled && state.onAddAction != null) w.back?.let { state.captionPanel.toSheet(it) }
    w.enteringText = null; w.open = false; w.draft = null; w.choosing = false; w.menu = null; w.rename = null; w.asking = false; w.keyboard = null
    state.editingCaption = false
    val part = w.back
    w.back = null
    if (part != null) state.onAddAction?.let { w.returning = part; it(AddAction.CAPTIONS) }
}

/** The system back in Write: a new line first (an empty one just goes), then Write itself. */
internal fun captionWriteBack(state: EditorState) {
    val w = state.captionWrite
    if (w.saving) return
    if (w.empty && w.draft != null && state.captionDraft.isBlank()) cancelCaptionDraft(state) else closeCaptionWrite(state)
}
