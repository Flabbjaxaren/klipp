package se.gendut.klipp

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.input.pointer.pointerInput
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
)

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
    val limit = remember(state.clips, state.captions) { max(state.projectEnd, state.captions.maxOfOrNull { it.end } ?: 0f) }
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
    Column(Modifier.width(width).fillMaxHeight().background(K.Surface)) {
        Box(Modifier.fillMaxWidth().height(ruler), contentAlignment = androidx.compose.ui.Alignment.Center) {
            androidx.compose.material3.Icon(if (p.task == PanelTask.VOICE) Ic.Mic else Ic.Sliders, null,
                tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp))
        }
        if (captions.value > 0) Box(Modifier.height(captions).fillMaxWidth().background(K.Primary.copy(alpha = .13f)),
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
}

internal val playheadSnapReach = 14.dp

// One gesture surface above the real clips: seek only, never cut, move or select.
@Composable
internal fun PlacementInput(p: Placement, scale: Float, scroll: () -> Float, modifier: Modifier) {
    val state = p.editor
    val end = remember(state.clips, state.captions) { max(state.projectEnd, state.captions.maxOfOrNull { it.end } ?: 0f) }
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
        setProgress { seek(it); true }
    }
    Box(modifier.testTag("placementStrip").then(semantics).pointerInput(state, p.recording, end) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            // (a finger held still wanders, and rolls as it lifts: see FingerLeash)
            val leash = FingerLeash.of(this)
            leash.start(down.position.x, down.uptimeMillis)
            val old = state.playhead
            val origin = current()
            var moved = false
            var pinch = false
            val points = state.snapCandidates(includePlayhead = false)
            val reach = playheadSnapReach.toPx() / pixels
            var held: Float? = null
            // PlaybackSync owns the scrub still until the player confirms its replacement.
            fun place(raw: Float) {
                if (p.recording || (p.voice?.phase ?: 0) != 0) return
                val point = if (state.magnet) state.stickySnap(raw, points, reach, held)?.second else null
                if (point != null && point != held) haptics.tick()
                held = point
                seek(point ?: raw)
            }
            while (true) {
                val event = awaitPointerEvent()
                if (!p.recording && event.changes.size > 1) {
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
                if (moved) {
                    val x = if (ch.pressed) leash.at(ch.position.x, ch.uptimeMillis) else leash.lift(ch.uptimeMillis)
                    place(if (state.centerPlayhead) old - (x - down.position.x) / pixels else (origin + x) / pixels)
                } else if (!ch.pressed && !p.recording) place((origin + ch.position.x) / pixels)
                ch.consume()
                if (!ch.pressed) break
            }
        }
    })
}
