package se.gendut.klipp

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.SoundFx
import kotlin.math.max

enum class PanelTask { FILTER, TITLE, CAPTION, SOUND, VOICE, FOLLOW }

data class Placement(
    val editor: EditorState,
    val task: PanelTask,
    val captionTrack: Long? = null,
    val audioIndex: Int? = null,
    val clipId: Long? = null,
    val recording: Boolean = false,
    val voice: VoiceOverUi? = null,
    /** Write is open on this strip: its captions take the caption lane's gestures. Off for a new line, a dialog, the keyboard. */
    val captionEditing: Boolean = false,
    /** Saves what is typed and not saved yet: called before a caption is touched. Without it texts are neither split nor swapped. */
    val flushCaption: (() -> Unit)? = null,
    /** A finger held still on a caption's block in Write: its id. Neither the playhead nor the selection is changed by it. */
    val onCaptionHold: ((Long) -> Unit)? = null,
    /** During text entry a tap selects another line. A drag remains a seek. */
    val onCaptionTap: ((Long) -> Unit)? = null,
    /** Two taps on an empty stretch of Write's lane: where the first put the playhead, and where the finger was (s). */
    val onGapTwice: ((at: Float, touched: Float) -> Unit)? = null,
) {
    internal val editsCaptions: Boolean get() = captionEditing && task == PanelTask.CAPTION && !recording
    /** The strip at the foot of the Write page (also while its captions are locked): it goes on down behind undo and redo. */
    internal val inWrite: Boolean get() = task == PanelTask.CAPTION && flushCaption != null
    /** Whether anything snaps here right now – the playhead, a caption moved, trimmed or cut: in Write its own magnet decides. */
    internal val snaps: Boolean get() = if (inWrite) editor.writeMagnet else editor.magnet
}

/**
 * What there is to snap to in Write: only what its strip is about – the start, the markers drawn on it and the captions
 * of the chosen track, never a clip or another track. [moving]: the caption being dragged or trimmed: not its own edges,
 * but the playhead – unless that stands on one of them (or on its last frame, where a trim leaves it), which would hold
 * the edge where it is.
 */
internal fun writeSnapPoints(p: Placement, moving: UiCaption? = null): List<Float> {
    val state = p.editor
    val out = ArrayList<Float>()
    out += 0f
    out += state.markers
    for (c in state.captions) if (c.id != moving?.id && (p.captionTrack == null || c.track == p.captionTrack)) {
        out += c.start
        // (the playhead stands on frames: at an end between two it went back into the caption, where no new line can start)
        out += if (moving == null) captionFree(c.end) else c.end
    }
    if (moving != null) {
        val at = state.playhead
        val own = kotlin.math.abs(at - moving.start) < FRAME / 2 || at > moving.end - FRAME * 1.5f && at < moving.end + FRAME / 2
        if (!own) out += at
    }
    return out
}

/** The caption a screen reader's "more actions" is for: the one at the playhead on [track], or else the open one. */
internal fun captionForActions(state: EditorState, track: Long?): UiCaption? =
    state.captionInPicture(track) ?: state.captions.firstOrNull { it.id == state.selectedCaption && (track == null || it.track == track) }

internal val LocalPlacementHost = compositionLocalOf { false }
internal data class PlacementView(val placement: Placement, val bottom: androidx.compose.ui.unit.Dp)

// Build the occupied ranges once, not for each frame of playback or scrubbing.
internal class AudioPlacement(state: EditorState) {
    private val rows = state.tracks.audioRows
    private val locked = rows.map { state.locked(it) }
    private val busy = state.clips.groupBy { it.track }.let { clips ->
        rows.map { row -> clips[row].orEmpty().map { it.start.toDouble() to it.end.toDouble() } }
    }

    fun suggest(at: Float, duration: Double): Int? =
        if (rows.isEmpty()) null else SoundFx.freeTrack(busy, at.toDouble(), duration, locked)
}

internal fun placementTime(origin: Float, x: Float, scale: Float, limit: Float): Float =
    snapFrame(origin + x / scale.coerceAtLeast(1f)).coerceIn(0f, limit.coerceAtLeast(0f))

internal fun placementRows(p: Placement): List<Int> {
    val state = p.editor
    val rows = state.tracks
    val video = rows.v1Row
    val audio = p.audioIndex?.let { rows.audioRow(it) }
        ?: state.targetAudio.takeIf { it in rows.audioRows } ?: rows.a1Row
    return when (p.task) {
        PanelTask.CAPTION -> {
            val speech = state.clips.asSequence().filter { it.enabled && it.track in rows.audioRows &&
                state.trackStates.getOrNull(it.track)?.muted != true }.map { it.track }.toSet()
            listOf(-1, audio.takeIf { it in speech } ?: speech.minOrNull() ?: video)
        }
        PanelTask.TITLE -> listOf(rows.topVideoRow, video)
        PanelTask.FOLLOW -> listOf(state.clips.firstOrNull { it.id == p.clipId }?.track ?: video, video)
        PanelTask.SOUND, PanelTask.VOICE -> listOf(audio, video)
        PanelTask.FILTER -> emptyList()
    }.distinct().filter { it in rows.indices || (it == -1 && p.task == PanelTask.CAPTION) }
}

internal fun panelStripHeight(availableDp: Float): Int = when {
    availableDp >= 315 -> 100
    availableDp >= 240 -> 72
    else -> 52
}

// A read-only view of the project tracks. Dragging seeks only; no edit, selection or scroll state is replaced.
@Composable
internal fun PlacementStrip(p: Placement, modifier: Modifier = Modifier) {
    val state = p.editor
    if (p.task != PanelTask.FOLLOW) {
        Timeline(state, Tool.SELECT, modifier.fillMaxWidth(), p)
        return
    }
    val density = LocalDensity.current
    val lead = with(density) { 40.dp.toPx() }
    val scale = state.timelineZoom.floatValue.takeIf { it > 0f } ?: with(density) { 16.dp.toPx() }
    val rows = remember(state.tracks, state.trackStates, state.clips, state.targetAudio, p) { placementRows(p) }
    val lanes = remember(rows, state.clips) { rows.map { row -> state.clips.filter { it.track == row } } }
    val captions = remember(state.captions, p.captionTrack) {
        state.captions.filter { p.captionTrack == null || it.track == p.captionTrack }
    }
    val limit = remember(state.clips, state.captions) { state.projectEnd }
    val paint = remember(density) { Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = with(density) { 11.sp.toPx() } } }
    val desc = stringResource(R.string.placement_seek)
    var heldOrigin by remember { mutableStateOf<Float?>(null) }
    fun origin(width: Float) = heldOrigin ?: max(0f, state.playhead - (width - lead) * 0.5f / scale)
    fun seek(t: Float) { state.playing = false; state.playhead = t }
    val input = if (p.recording) Modifier.pointerInput(Unit) {
        // Keep taps off the editor beneath this read-only strip during a take and countdown.
        awaitPointerEventScope {
            while (true) awaitPointerEvent().changes.forEach { it.consume() }
        }
    } else Modifier.semantics {
        contentDescription = desc
        val end = max(state.playhead, limit)
        progressBarRangeInfo = ProgressBarRangeInfo(state.playhead.coerceIn(0f, end), 0f..end)
        setProgress { seek(snapFrame(it).coerceIn(0f, end)); true }
    }.pointerInput(state, scale, limit, lead) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            val end = max(limit, state.playhead)
            val start = origin(size.width.toFloat())
            heldOrigin = start
            state.scrubbing = true
            try {
                fun move(x: Float) = seek(placementTime(start, (x - lead).coerceAtLeast(0f), scale, end))
                move(down.position.x)
                // (a finger held still wanders, and rolls as it lifts: see FingerLeash)
                val leash = FingerLeash.of(this)
                leash.start(down.position.x, down.uptimeMillis)
                while (true) {
                    val change = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    if (change.isConsumed) break
                    if (!change.pressed) { if (leash.rolled(change.uptimeMillis)) move(leash.lift(change.uptimeMillis)); break }
                    move(leash.at(change.position.x, change.uptimeMillis))
                    change.consume()
                }
            } finally { heldOrigin = null; state.scrubbing = false }
        }
    }
    Canvas(modifier.fillMaxWidth().background(K.Bg).testTag("placementStrip").then(input)) {
        val start = origin(size.width)
        val top = 21.dp.toPx()
        val count = if (size.height < 68.dp.toPx()) minOf(1, rows.size) else rows.size
        val h = (size.height - top) / count.coerceAtLeast(1)
        fun x(t: Float) = lead + (t - start) * scale
        fun label(s: String, left: Float, y: Float) {
            paint.color = K.OnSurface.toArgb()
            drawContext.canvas.nativeCanvas.drawText(s, left, y, paint)
        }
        val step = rulerStep(size.width / scale)
        if (step > 0f) {
            val first = kotlin.math.ceil(start / step) * step
            for (i in 0..(size.width / (scale * step)).toInt().coerceIn(0, 40)) {
                val t = first + i * step
                if (t <= max(limit, state.playhead)) label(rulerLabel(t, step), x(t), top - 5.dp.toPx())
            }
        }
        for (i in 0 until count) {
            val row = rows[i]
            val y = top + i * h
            val base = y + h / 2f - (paint.ascent() + paint.descent()) / 2
            label(state.tracks.getOrNull(row)?.name ?: "TXT", 5.dp.toPx(), base)
            fun span(a: Float, b: Float, name: String, kind: ClipKind) {
                val left = x(a).coerceAtLeast(lead)
                val right = x(b).coerceAtMost(size.width)
                if (right <= left) return
                drawRoundRect(kind.bg, Offset(left, y), Size((right - left - 1.dp.toPx()).coerceAtLeast(1f), (h - 2.dp.toPx()).coerceAtLeast(1f)),
                    androidx.compose.ui.geometry.CornerRadius(5.dp.toPx()))
                clipRect(left, y, right, y + h) { label(name.take(70), left + 4.dp.toPx(), base) }
            }
            if (row == -1) captions.forEach { span(it.start, it.end, it.text, ClipKind.TITLE) }
            else lanes[i].forEach { span(it.start, it.end, it.name, it.kind) }
        }
        val at = x(state.playhead)
        val stamp = formatTc(state.playhead)
        val w = paint.measureText(stamp) + 10.dp.toPx()
        val left = (at - w / 2).coerceIn(0f, (size.width - w).coerceAtLeast(0f))
        drawRoundRect(K.SurfaceHighest, Offset(left, 0f), Size(w, top), androidx.compose.ui.geometry.CornerRadius(6.dp.toPx()))
        label(stamp, left + 5.dp.toPx(), top / 2 - (paint.ascent() + paint.descent()) / 2)
        drawLine(K.Primary, Offset(at, top), Offset(at, size.height), 2.dp.toPx())
    }
}

@Composable
internal fun PlacementToggle(active: Boolean, toggle: () -> Unit) {
    PillButton(stringResource(if (active) R.string.placement_back else R.string.placement_place),
        toggle, Modifier.padding(start = 8.dp).testTag("choosePlacement"), filled = active)
}

// Priority determines which rows survive a short viewport. Timeline draws them in project order.
internal fun placementLanes(p: Placement, room: Float): List<Int> {
    val rows = p.editor.tracks
    val requested = placementRows(p)
    val audio = p.task == PanelTask.VOICE || p.task == PanelTask.SOUND
    val occupied = if (audio) rows.audioRows.filter { row -> p.editor.clips.any { it.track == row && it.enabled } } else emptyList()
    val priority = if (audio) requested.take(1) + occupied.take(1) + requested.drop(1) + occupied else requested
    val context = when (p.task) {
        PanelTask.VOICE, PanelTask.SOUND -> rows.audioRows.toList()
        PanelTask.CAPTION -> listOf(rows.v1Row, rows.a1Row)
        else -> listOf(rows.a1Row)
    }
    val available = (room / 34f).toInt().coerceAtLeast(1)
    val visible = (priority + context).distinct().filter { it in rows.indices }.take(available)
    return if (p.task == PanelTask.CAPTION) listOf(-1) + visible else visible
}

@Composable
internal fun PlacementHeaders(p: Placement, width: androidx.compose.ui.unit.Dp, ruler: androidx.compose.ui.unit.Dp,
                              captions: androidx.compose.ui.unit.Dp, heights: List<Float>, target: Int?) {
    val state = p.editor
    val d = LocalDensity.current
    // (in Write the ground under the rows is the page's own, beside the lanes' too)
    Box(Modifier.width(width).fillMaxHeight()) {
    Column(Modifier.fillMaxSize().background(if (p.inWrite) K.Bg else K.Surface)) {
        Box(Modifier.fillMaxWidth().height(ruler).background(K.Surface), contentAlignment = androidx.compose.ui.Alignment.Center) {
            // (Write has its magnet here instead, see below)
            if (!p.inWrite) androidx.compose.material3.Icon(if (p.task == PanelTask.VOICE) Ic.Mic else Ic.Sliders, null,
                tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp).testTag("placementCorner"))
        }
        // Write always shows a tall lane, independently of the timeline.
        if (captions.value > 0) Box(Modifier.height(captions).fillMaxWidth().background(K.Surface).background(K.Primary.copy(alpha = .13f)).testTag("captionLaneHead"),
            contentAlignment = androidx.compose.ui.Alignment.Center) {
            androidx.compose.material3.Text("TXT", color = K.Primary, fontSize = 12.sp)
        }
        for (i in heights.indices) if (heights[i] > 0f) {
            val on = target == i && !(p.task == PanelTask.SOUND && p.audioIndex == null)
            val index = state.tracks.audioRows.indexOf(i)
            val voice = p.voice
            val change = if (voice != null && index in 0 until voice.tracks && !p.recording)
                Modifier.clickable { if (voice.phase == 0) voice.track = index } else Modifier
            Row(Modifier.fillMaxWidth().height(with(d) { heights[i].toDp() })
                .background(if (on) K.Primary.copy(alpha = .13f) else K.Surface).then(change)
                .testTag("placeRow:" + state.tracks[i].name),
                verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center) {
                val color = if (on) K.Primary else K.OnSurfaceVar
                androidx.compose.material3.Text(state.tracks[i].name, color = color, fontSize = 13.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
                Spacer(Modifier.width(5.dp))
                val icon = when {
                    state.locked(i) -> Ic.Lock
                    on && voice != null -> Ic.Mic
                    index >= 0 -> if (state.trackStates.getOrNull(i)?.muted == true) Ic.SpeakerOff else Ic.Speaker
                    else -> Ic.Eye
                }
                androidx.compose.material3.Icon(icon, null, tint = color, modifier = Modifier.size(16.dp))
            }
        }
    }
    if (p.inWrite) WriteMagnet(state, ruler)
    }
}

/**
 * Snapping on or off, in Write's corner beside the ruler: the timeline's own toggle, lower – in simple mode, whose
 * timeline has none, Write's alone (see [EditorState.writeMagnet]). It is seen in the corner
 * ([ruler] high) and pressed down over the TXT beneath too, which takes no touches: 48 dp for the finger.
 */
@Composable
private fun WriteMagnet(state: EditorState, ruler: androidx.compose.ui.unit.Dp) {
    val haptics = rememberHaptics()
    val toaster = LocalToaster.current
    val label = stringResource(R.string.app_magnetic_snapping)
    val on = state.writeMagnet
    val bg by androidx.compose.animation.animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "writeMagnet")
    Box(
        Modifier.fillMaxWidth().height(48.dp)
            .combinedClickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null,
                role = Role.Switch, onLongClick = longHelp(label, HelpTexts.of("mode:magnet"))) { haptics.press(); toggleWriteSnapping(state, toaster) }
            .semantics { contentDescription = label; toggleableState = androidx.compose.ui.state.ToggleableState(on) }
            .testTag("write:magnet"),
        contentAlignment = androidx.compose.ui.Alignment.TopCenter,
    ) {
        Box(Modifier.height(ruler), contentAlignment = androidx.compose.ui.Alignment.Center) {
            Box(Modifier.size(44.dp, 24.dp).background(bg, androidx.compose.foundation.shape.RoundedCornerShape(12.dp)),
                contentAlignment = androidx.compose.ui.Alignment.Center) {
                androidx.compose.material3.Icon(Ic.Magnet, null, tint = if (on) K.OnPrimary else K.OnSurfaceVar, modifier = Modifier.size(18.dp))
            }
        }
    }
}

internal val playheadSnapReach = 14.dp

// One gesture surface above the real clips: seek only, never cut, move or select. [pass]: a touch left, untouched, to the
// timeline beneath (a caption while Write is open). [below]: from here down (px) lies the empty ground under the rows, where
// the timeline itself is dragged as in the editor: it slides under a locked playhead, or past one that stays, and runs on
// when let go ([glide], px a second). [stop] ends such a run, and says whether there was one. [onSnap]: in Write, the point
// the playhead is held on right now; null when it lets go and when the gesture is over. [inGap]: a touch is on an empty
// stretch of the caption lane; [gapTap] keeps the last tap there, shared with the timeline beneath, which takes some of them.
@Composable
internal fun PlacementInput(p: Placement, scale: Float, scroll: () -> Float, modifier: Modifier,
                            below: () -> Float = { Float.MAX_VALUE }, glide: (Float) -> Unit = {}, stop: () -> Boolean = { false },
                            onSnap: (Float?) -> Unit = {},
                            captionAt: (Offset) -> Long? = { null },
                            inGap: (Offset) -> Boolean = { false },
                            gapTap: Array<GapTap?> = remember { arrayOfNulls(1) },
                            pass: AwaitPointerEventScope.(PointerInputChange) -> Boolean = { false }) {
    val state = p.editor
    val passes by rememberUpdatedState(pass)
    val hitCaption by rememberUpdatedState(captionAt)
    val hitGap by rememberUpdatedState(inGap)
    val ground by rememberUpdatedState(below)
    val runOn by rememberUpdatedState(glide)
    val halt by rememberUpdatedState(stop)
    // (the chosen track changes without the gestures starting anew)
    val placement by rememberUpdatedState(p)
    val snapped by rememberUpdatedState(onSnap)
    val more = stringResource(R.string.write13_gest_caption_actions)
    // (in Write also the first free frame after a last caption that ends between two)
    val end = remember(state.clips, state.captions, p.inWrite, projectFps) { state.projectEnd.let { if (p.inWrite) maxOf(it, captionFree(it)) else it } }
    val current by rememberUpdatedState(scroll)
    val pixels by rememberUpdatedState(scale)
    val desc = stringResource(R.string.placement_seek)
    val haptics = rememberHaptics()
    fun seek(t: Float) {
        if (p.recording || (p.voice?.phase ?: 0) != 0) return
        state.playing = false
        state.playhead = snapFrame(t).coerceIn(0f, max(end, state.playhead))
    }
    val semantics = if (p.recording) Modifier else Modifier.semantics {
        contentDescription = desc
        val limit = max(end, state.playhead)
        progressBarRangeInfo = ProgressBarRangeInfo(state.playhead.coerceIn(0f, limit), 0f..limit)
        setProgress { if (p.inWrite) state.captionWrite.switchRequest = null; seek(it); true }
        // (the held finger's menu, for who can't hold a finger on a drawn block)
        val hold = p.onCaptionHold
        if (hold != null && p.editsCaptions) captionForActions(state, p.captionTrack)?.let { c ->
            customActions = listOf(CustomAccessibilityAction(more) { hold(c.id); true })
        }
    }
    Box(modifier.testTag("placementStrip").then(semantics).pointerInput(state, p.recording, end) {
        awaitEachGesture {
            val down = awaitFirstDown()
            // (the second tap of two on an empty stretch, wherever the first one has taken the timeline: no caption's touch)
            val first = gapTap[0]?.takeIf { placement.onGapTwice != null && captionDoubleTap(it.tap, down.uptimeMillis, down.position.x, down.position.y,
                viewConfiguration.doubleTapMinTimeMillis, viewConfiguration.doubleTapTimeoutMillis, 48.dp.toPx()) != null }
            gapTap[0] = null
            if (first == null && passes(this, down)) return@awaitEachGesture
            down.consume()
            if (placement.inWrite) state.captionWrite.switchRequest = null
            val stopped = halt()
            val block = if (placement.onCaptionTap != null) hitCaption(down.position) else null
            val free = !p.recording && down.position.y >= ground()
            val velocity = VelocityTracker()
            velocity.addPosition(down.uptimeMillis, down.position)
            // (a finger held still wanders, and rolls as it lifts: see FingerLeash)
            val leash = FingerLeash.of(this)
            leash.start(down.position.x, down.uptimeMillis)
            val old = state.playhead
            val origin = current()
            var moved = false
            var pinch = false
            val inWrite = placement.inWrite
            // (in Write a marker past the end, where the playhead can't go, is nothing to snap to)
            val points = if (inWrite) max(end, old).let { last -> writeSnapPoints(placement).filter { it <= last + 1e-3f } }
                else state.snapCandidates(includePlayhead = false)
            val reach = playheadSnapReach.toPx() / pixels
            var held: Float? = null
            fun show(point: Float?) { if (inWrite) snapped(point) }
            // PlaybackSync owns the scrub still until the player confirms its replacement.
            fun place(raw: Float) {
                if (p.recording || (p.voice?.phase ?: 0) != 0) return
                val point = if (placement.snaps) state.stickySnap(raw, points, reach, held)?.second else null
                if (point != null && point != held) haptics.tick()
                if (point != held) show(point)
                held = point
                seek(point ?: raw)
            }
            try { while (true) {
                val event = awaitPointerEvent()
                if (!p.recording && event.changes.size > 1) {
                    if (!pinch) show(null)
                    pinch = true
                    val a = event.changes[0]
                    val b = event.changes[1]
                    if (a.pressed && b.pressed && a.previousPressed && b.previousPressed) {
                        val before = kotlin.math.abs(a.previousPosition.x - b.previousPosition.x).coerceAtLeast(40.dp.toPx())
                        val now = kotlin.math.abs(a.position.x - b.position.x).coerceAtLeast(40.dp.toPx())
                        val oldScale = state.timelineZoom.floatValue
                        val newScale = (oldScale * now / before).coerceIn(2.dp.toPx(), 400.dp.toPx())
                        val anchor = (a.previousPosition.x + b.previousPosition.x) / 2
                        val mid = (a.position.x + b.position.x) / 2
                        state.timelineZoom.floatValue = newScale
                        if (state.centerPlayhead) seek(state.playhead - (mid - anchor) / newScale)
                        else state.timelineScroll.floatValue = ((anchor + state.timelineScroll.floatValue) * newScale / oldScale - mid).coerceAtLeast(0f)
                    }
                    event.changes.forEach { it.consume() }
                    continue
                }
                val ch = event.changes.firstOrNull { it.id == down.id } ?: break
                if (pinch) { ch.consume(); if (!ch.pressed) break; continue }
                if (ch.isConsumed) break
                val delta = ch.position.x - down.position.x
                if (!p.recording && kotlin.math.abs(delta) > viewConfiguration.touchSlop) moved = true
                velocity.addPosition(ch.uptimeMillis, ch.position)
                if (moved) {
                    val x = if (ch.pressed) leash.at(ch.position.x, ch.uptimeMillis) else leash.lift(ch.uptimeMillis)
                    if (free && !state.centerPlayhead) state.timelineScroll.floatValue = (origin - (x - down.position.x)).coerceAtLeast(0f)
                    else place(if (state.centerPlayhead) old - (x - down.position.x) / pixels else (origin + x) / pixels)
                    // (caught on an edit point, or let go after a rest, it stays there)
                    if (free && !ch.pressed && held == null && !leash.resting(ch.uptimeMillis)) runOn(-velocity.calculateVelocity().x)
                } else if (!ch.pressed && !p.recording) {
                    // (a touch that only stopped the run doesn't also send the playhead there)
                    val select = placement.onCaptionTap
                    val quick = ch.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
                    val twice = placement.onGapTwice
                    if (first != null && twice != null && quick) {
                        haptics.confirm()
                        // (the last thing the gesture does: a new line changes what the strip is about)
                        ch.consume()
                        twice(first.at, first.touched)
                        break
                    }
                    if (!stopped && block != null && select != null &&
                        (ch.position - down.position).getDistance() <= viewConfiguration.touchSlop) {
                        if (ch.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis)
                            placement.onCaptionHold?.invoke(block)
                        else if (block == state.selectedCaption) place((origin + ch.position.x) / pixels)
                        else select(block)
                    } else if (!stopped) {
                        val touched = (origin + ch.position.x) / pixels
                        val gap = twice != null && quick && hitGap(down.position)
                        place(touched)
                        if (gap) gapTap[0] = GapTap(CaptionTap(0, down.position.x, down.position.y, ch.uptimeMillis), state.playhead, touched)
                    } else if (state.centerPlayhead) seek(state.playhead)
                }
                ch.consume()
                if (!ch.pressed) break
            } } finally { show(null) }
        }
    })
}
