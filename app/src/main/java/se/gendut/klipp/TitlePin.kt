package se.gendut.klipp

import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.foundation.magnifier
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.CornerPins
import se.gendut.klipp.engine.PinTrack
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.WindowTracker
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Tracks a pinned title's four corners on the clip under it (each corner with its own window, see
 * [CornerPins.windows]) over the part of the clip the title covers, from the frame at the playhead.
 */
object PinTrackService {
    var progress by mutableStateOf<Float?>(null)
        private set
    /** The title being tracked right now. */
    var target by mutableStateOf<Long?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    private val scope = kotlinx.coroutines.MainScope()
    private var job by mutableStateOf<kotlinx.coroutines.Job?>(null)

    /** A restart can reuse the same title and pin. The displayed button stops only its own run. */
    internal fun cancelAction(): () -> Unit {
        val shown = job
        return { if (job === shown) shown?.cancel() }
    }

    internal fun sharedTime(title: Clip, c: ColorClip): ClosedFloatingPointRange<Float>? {
        val from = maxOf(title.start, c.start)
        val to = minOf(title.end, c.end) - 0.001f
        return if (to >= from) from..to else null
    }

    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(ctx: Context, gs: GradeState, title: Clip, c: ColorClip, playhead: Float) {
        val uri = c.uri ?: run { message = Str.t(R.string.colortools_clip_file_missing); return }
        // (a freeze frame under the title: one picture all along – srcAt gives the hold at both ends, and the "track"
        // was one frame long, said as tracked; F112. Its corners stay where they are put)
        if (c.hold != null) { message = Str.t(R.string.titlepin_freeze_frame); return }
        val pin = gs.pins[title.id] ?: return
        // A cut can move while the panel is open. Validate the shared interval before replacing a running track.
        val time = sharedTime(title, c) ?: run { message = Str.t(R.string.titleui_follow_no_clip); return }
        val from = time.start
        val to = time.endInclusive
        cancel()
        val at = playhead.coerceIn(from, to)
        // the corners where they show now → the clip's own picture (before its motion and stabilization)
        val shown = TitleFollow.pinQuad(title.id, at.toDouble()) ?: pin.quad
        val corners = FloatArray(8)
        for (i in 0 until 4) {
            val p = TitleFollow.pointToClip(c.id, at.toDouble(), shown[2 * i], shown[2 * i + 1]) ?: floatArrayOf(shown[2 * i], shown[2 * i + 1])
            corners[2 * i] = p[0]; corners[2 * i + 1] = p[1]
        }
        // only the part of the clip the title covers
        val a = c.srcAt(from); val b = c.srcAt(to)
        val lo = minOf(a, b); val hi = maxOf(a, b)
        val ref = c.srcAt(at).coerceIn(lo, hi)
        // (the picture as it is fitted in the frame – the windows are square on it; the track keeps its shape)
        val aspect = TitleFollow.aspectOf(c.id)
        val (pw, ph) = se.gendut.klipp.engine.fitIn(aspect, TitleFollow.width, TitleFollow.height)
        val wins = CornerPins.windows(corners, Math.round(pw), Math.round(ph))
        target = title.id
        progress = 0f
        message = null
        // (the project's titles and grades: the pin lands only there – see GradeState.publishPin)
        val session = gs.session
        // Even cancellation before the first dispatch must run the cleanup.
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self
            try {
                coroutineContext.ensureActive()
                val t0 = System.nanoTime()
                val tracked = wins.mapIndexed { i, w ->
                    val tr = WindowTracker.track(ctx, uri, ref, lo, hi, w, { p -> scope.launch { if (ours() && self.isActive) progress = (i + p) / 4f } }, face = false)
                    w.copy(track = tr)
                }
                coroutineContext.ensureActive()
                val weak = tracked.sumOf { it.track?.weak ?: 0 }
                // (another project's title with the same number, or another clip under it: not this one's track)
                if (gs.pins[title.id] !== pin || !gs.publishPin(session, title.id, c, CornerPin(shown, PinTrack(c.id, at.toDouble(), corners, tracked, aspect)))) {
                    message = Str.t(R.string.analysis_not_kept)
                    return@launch
                }
                val secs = (System.nanoTime() - t0) / 1e9
                message = Str.t(R.string.titlepin_tracked, hi - lo, secs) + (if (weak > 0) " · " + Str.p(R.plurals.colortools_uncertain_frames, weak, weak) else "")
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (ours()) message = Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.colortools_tracking_cancelled)
                throw e
            } catch (e: Throwable) {
                if (ours()) message = Str.t(R.string.colortools_tracking_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                if (ours()) { job = null; progress = null; target = null }
            }
        }
    }

    fun cancel() { job?.cancel() }

    /** The tracking stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /** The project is being left: a tracking running for it stops, and the last one's message goes. */
    fun leave() {
        message = null
        job?.let { left = it; it.cancel() }
    }
}

// Keep the end exclusive. A sub-millisecond title has only its start to sample.
internal fun Clip.titleTime(at: Float) = at.coerceIn(start, maxOf(start, end - 0.001f))
private fun Clip.titleTime(at: Double) = at.coerceIn(start.toDouble(), maxOf(start.toDouble(), end.toDouble() - 1e-3))

/**
 * A title's corner pin in its Properties: pin the text's box by its corners (drag them onto a surface in the picture),
 * track the corners, or let go of the pin.
 */
@Composable
fun PinSection(state: EditorState, p: ClipProps, gs: GradeState) {
    val haptics = rememberHaptics()
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val title = state.clips.firstOrNull { it.id == p.id } ?: return
    val controller = state.props as? se.gendut.klipp.engine.ProjectController
    val pin = gs.pins[p.id]
    SectionLabel(stringResource(R.string.titlepin_title))
    val busy = PinTrackService.target == p.id
    val session = gs.session
    fun current() = gs.session == session && gs.pins[p.id] === pin && PinTrackService.target != p.id &&
        state.clips.any { it.id == p.id && it.kind == ClipKind.TITLE && it.start == title.start && it.length == title.length }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        if (pin == null) {
            PillButton(stringResource(R.string.titlepin_pin), {
                if (!current()) return@PillButton
                val at = title.titleTime(state.playhead)
                haptics.confirm()
                // the text's box as it shows now becomes the pin; then its corners can be dragged
                val snap = controller?.snapshot?.sequence?.video?.firstNotNullOfOrNull { tr -> tr.clips.firstOrNull { it.id == p.id && it.text != null } }
                val q = snap?.let { se.gendut.klipp.engine.titleBoxQuad(it, at.toDouble(), p.seqW, p.seqH) } ?: return@PillButton
                state.playing = false
                state.playhead = at
                gs.setPin(p.id, CornerPin(q))
                state.pinEdit = p.id
            }, Modifier.testTag("pin:add"), icon = Ic.Target)
        } else if (busy) {
            PillButton(stringResource(R.string.titleui_cancel), PinTrackService.cancelAction(), Modifier.testTag("pin:cancel"), icon = Ic.Close, filled = false)
        } else {
            ToggleChip(stringResource(R.string.titlepin_edit), state.pinEdit == p.id, {
                if (!current()) return@ToggleChip
                haptics.tick()
                state.pinEdit = if (state.pinEdit == p.id) null else p.id
            }, Modifier.testTag("pin:edit"))
            PillButton(stringResource(if (pin.track != null) R.string.titlepin_retrack else R.string.titlepin_track), {
                if (!current()) return@PillButton
                val under = state.topVideoAt(title.titleTime(state.playhead))
                haptics.confirm()
                val c = under?.let { gs.clipInfo?.invoke(it.id) }
                if (c == null || c.uri == null) { PinTrackService.message = Str.t(R.string.titleui_follow_no_clip); return@PillButton }
                state.playing = false
                state.pinEdit = null
                PinTrackService.start(ctx, gs, title, c, state.playhead)
            }, Modifier.testTag("pin:track"), icon = Ic.Target)
            PillButton(stringResource(R.string.titlepin_remove), {
                if (!current()) return@PillButton
                haptics.tick()
                state.pinEdit = null
                gs.setPin(p.id, null)
            }, Modifier.testTag("pin:remove"), icon = Ic.Delete, filled = false)
        }
    }
    if (pin != null && !busy) TrackDensityRow(follow = false)
    PinTrackService.progress?.takeIf { busy }?.let { pr ->
        androidx.compose.material3.LinearProgressIndicator(progress = { pr }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), color = K.Primary)
    }
    val msg = PinTrackService.message?.takeIf { !busy }
    Text(msg ?: stringResource(if (pin == null) R.string.titlepin_hint else R.string.titlepin_hint_edit),
        color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("pin:msg"))
}

/**
 * The pinned title's four corners on the picture: drag one onto the corner of a surface. A drag lets go of the
 * tracking (the corners are where you put them; track again from there).
 */
@Composable
fun PinOverlay(state: EditorState, gs: GradeState, modifier: Modifier = Modifier) {
    val id = state.pinEdit ?: return
    val pin = gs.pins[id] ?: return
    fun editedTitle() = state.clipsById[id]?.takeIf { it.kind == ClipKind.TITLE && state.pinEdit == id }
    val title = editedTitle() ?: return
    val haptics = rememberHaptics()
    val t = title.titleTime(state.playhead.toDouble())
    TitleFollow.revision
    val quad = TitleFollow.pinQuad(id, t) ?: pin.quad
    androidx.activity.compose.BackHandler { state.pinEdit = null }
    // the corners are placed on a frame of the title: the playhead goes inside it (and stands still)
    androidx.compose.runtime.LaunchedEffect(id, title.start, title.length) {
        state.playing = false
        if (state.playhead < title.start || state.playhead >= title.end) state.playhead = title.start
    }
    // the corner being dragged (local pixels): a magnifier shows what is under it
    var dragAt by remember { mutableStateOf(Offset.Unspecified) }
    var dragIdx by remember { mutableStateOf(-1) }
    // how many screen pixels one of the overlay's pixels takes (the monitor's pinch zoom scales the overlay) – measured
    // through the layout's transform (its bounds in the root are clipped to the screen, so they don't tell when zoomed)
    var screenPerLocal by remember { mutableStateOf(1f) }
    var coords by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    Box(
        modifier.fillMaxSize().testTag("pinOverlay")
            .onGloballyPositioned { c ->
                coords = c
                if (c.isAttached) screenPerLocal = (c.localToRoot(Offset(1f, 0f)) - c.localToRoot(Offset.Zero)).getDistance().takeIf { it > 0f } ?: 1f
            }
            // the magnifier shows exactly what is inside a corner's ring (radius HANDLE_R on screen): its 120 dp circle
            // is the ring, enlarged – with the fine cross in the middle on the corner itself. Its source is taken as
            // the layout's position plus an unscaled offset, so the corner goes in as its offset on screen (zoomed: scaled
            // and moved with the monitor) – it used to magnify somewhere else as soon as the monitor was zoomed.
            .magnifier(sourceCenter = { magnifierSource(coords, dragAt) }, zoom = (LOUPE / 2f / HANDLE_R).coerceAtLeast(1f),
                size = androidx.compose.ui.unit.DpSize(LOUPE.dp, LOUPE.dp), cornerRadius = (LOUPE / 2).dp)
            .pointerInput(state, gs, id) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val origin = editedTitle() ?: return@awaitEachGesture
                val bounds = size
                val start = gs.pins[id] ?: return@awaitEachGesture
                val q0 = TitleFollow.pinQuad(id, origin.titleTime(state.playhead.toDouble())) ?: start.quad
                // the nearest corner within reach
                val w = size.width.toFloat(); val h = size.height.toFloat()
                val i = (0 until 4).minByOrNull { k -> kotlin.math.hypot(q0[2 * k] * w - down.position.x, q0[2 * k + 1] * h - down.position.y) } ?: return@awaitEachGesture
                if (kotlin.math.hypot(q0[2 * i] * w - down.position.x, q0[2 * i + 1] * h - down.position.y) > 48.dp.toPx()) return@awaitEachGesture
                down.consume()
                haptics.tick()
                val grab = Offset(q0[2 * i] * w - down.position.x, q0[2 * i + 1] * h - down.position.y)
                var q = q0.copyOf()
                // (a corner is only moved once the finger has: a tap on it saved a new pin without its tracking – F109)
                val session = gs.session
                var moved = false
                fun owns() = gs.session == session &&
                    if (moved) gs.isPinDrag(id, start) else gs.pins[id] === start
                // (taken away by the system, or the overlay gone mid-drag: the corner goes back, and the tracking with it)
                var released = false
                var drain = false
                try { while (true) {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    // A release can be the first event after a trim or resize. Keep the old
                    // gesture away from the monitor, but never undo a replacement pin.
                    val current = editedTitle()
                    if (!owns() || size != bounds || current?.start != origin.start || current.length != origin.length) {
                        c.consume()
                        drain = c.pressed
                        break
                    }
                    if (!c.pressed) { released = !ev.isSystemCancel(); break }
                    if (!moved && (c.position - down.position).getDistance() <= viewConfiguration.touchSlop) { c.consume(); continue }
                    moved = true
                    q = q.copyOf().also { it[2 * i] = ((c.position.x + grab.x) / w).coerceIn(-0.5f, 1.5f); it[2 * i + 1] = ((c.position.y + grab.y) / h).coerceIn(-0.5f, 1.5f) }
                    gs.livePin(id, CornerPin(q))
                    dragAt = Offset(q[2 * i] * w, q[2 * i + 1] * h)
                    dragIdx = i
                    c.consume()
                } } finally {
                    dragAt = Offset.Unspecified
                    dragIdx = -1
                    if (moved && !released && owns()) gs.cancelPin(id, start)
                }
                while (drain) {
                    val rest = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    rest.consume()
                    drain = rest.pressed
                }
                if (!moved || !released) return@awaitEachGesture
                haptics.confirm()
                gs.commitPin(id, CornerPin(q), start)
            }
        }
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val path = Path().apply {
                moveTo(quad[0] * size.width, quad[1] * size.height)
                for (k in 1 until 4) lineTo(quad[2 * k] * size.width, quad[2 * k + 1] * size.height)
                close()
            }
            // sizes in screen dp whatever the monitor's zoom
            val u = 1f / screenPerLocal
            val drag = dragIdx >= 0
            // while a corner is dragged the edges are hairlines (they are magnified too)
            drawPath(path, Color.Black.copy(alpha = 0.5f), style = Stroke((if (drag) 1f else 3.5f).dp.toPx() * u))
            drawPath(path, K.Primary, style = Stroke((if (drag) 0.5f else 2f).dp.toPx() * u))
            for (k in 0 until 4) {
                val o = Offset(quad[2 * k] * size.width, quad[2 * k + 1] * size.height)
                if (k == dragIdx) {
                    // the corner being dragged: only a fine cross on the exact point – the magnifier shows it large
                    val l = (HANDLE_R * 0.5f).dp.toPx() * u
                    for (pass in 0..1) {
                        val c = if (pass == 0) Color.Black.copy(alpha = 0.7f) else Color.White
                        val sw = (if (pass == 0) 0.9f else 0.4f).dp.toPx() * u
                        drawLine(c, Offset(o.x - l, o.y), Offset(o.x + l, o.y), sw)
                        drawLine(c, Offset(o.x, o.y - l), Offset(o.x, o.y + l), sw)
                    }
                    continue
                }
                // a ring with an open middle and a fine cross: the exact point stays visible
                drawCircle(Color.Black.copy(alpha = 0.5f), HANDLE_R.dp.toPx() * u, o, style = Stroke(3.5.dp.toPx() * u))
                drawCircle(Color.White, HANDLE_R.dp.toPx() * u, o, style = Stroke(2.dp.toPx() * u))
                val l = 4.dp.toPx() * u; val sw = 1.dp.toPx() * u
                drawLine(K.Primary, Offset(o.x - l, o.y), Offset(o.x + l, o.y), sw)
                drawLine(K.Primary, Offset(o.x, o.y - l), Offset(o.x, o.y + l), sw)
            }
        }
        // at the top, beside the monitor's "Program" badge (titles' corners are often low in the frame)
        // (a portrait picture has no room beside the badge: the hint became a column of single letters over the corners)
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.align(Alignment.TopCenter).fillMaxWidth()) {
        val narrow = maxWidth < 320.dp
        Row(Modifier.fillMaxWidth().padding(start = if (narrow) 8.dp else 110.dp, top = 8.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            // the hint gives way (wraps) – the done button keeps its size
            Text(stringResource(R.string.titlepin_overlay_hint), color = Color.White, fontSize = 12.sp,
                modifier = Modifier.weight(1f, fill = false).clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000)).padding(horizontal = 8.dp, vertical = 4.dp))
            Text(stringResource(R.string.titlepin_done), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000))
                    .clickable { state.pinEdit = null }.padding(horizontal = 8.dp, vertical = 4.dp).testTag("pin:done"))
        }
        }
    }
}

/**
 * The magnifier's source for the local point [p]: Compose places it at the layout's position in the root plus the given
 * offset as is, which is only right unscaled – so the offset is [p]'s distance from the layout's origin on screen.
 */
internal fun magnifierSource(c: androidx.compose.ui.layout.LayoutCoordinates?, p: Offset): Offset {
    if (c == null || !c.isAttached || !p.isSpecified) return p
    return c.localToRoot(p) - c.positionInRoot()
}

/** A corner handle's ring radius and the magnifier's size (dp on screen): the magnifier is the ring, enlarged. */
private const val HANDLE_R = 12f
private const val LOUPE = 120f
