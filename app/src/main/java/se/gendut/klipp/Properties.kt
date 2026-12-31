package se.gendut.klipp

import se.gendut.klipp.engine.at
import se.gendut.klipp.engine.fromFrame
import se.gendut.klipp.engine.toFrame
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import se.gendut.klipp.engine.ClipGrade
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Slider for a real value: drag anywhere on the track (no snapping – a tick when passing the default position),
 * double tap = reset. The engine only gets the value when the finger lifts (one undo step per drag).
 */
/** The room at the sides of a [PropSlider] (the color page's narrow column has its own). */
val LocalSliderInset = androidx.compose.runtime.compositionLocalOf { 16.dp }

@Composable
fun PropSlider(
    label: String,
    value: Float,
    min: Float,
    max: Float,
    default: Float,
    format: (Float) -> String,
    tag: String = label,
    onLive: (Float) -> Unit = {},
    anim: AnimUi? = null,
    /** Show the keyframe lane under the slider (position X and Y share a lane – shown under Y). */
    lane: Boolean = true,
    /** The track's color: on a surface of the track's own color (a menu) another one, or the track can't be seen. */
    trackColor: Color = K.SurfaceHighest,
    /** Off: shown faded and not moved (simple mode, where the value is keyed – the reason is said beside it). */
    enabled: Boolean = true,
    /** The track's shape: 1 = even; 2 = the lower part of the range gets more of the track (a wide range like text size). */
    curve: Float = 1f,
    /**
     * A drag called off before it was let go (the slider left the screen mid-drag): its live value must not stay. (On the
     * color page the page's own, see [LocalDragCancel]; elsewhere nothing, unless said.)
     */
    onCancel: () -> Unit = LocalDragCancel.current,
    /**
     * Where a drag stops, below [max] (a crop's edge at the one across from it): the slider shows what is kept – a value
     * past it, kept as the stop, stayed drawn where it was let go.
     */
    stop: Float = max,
    onCommit: (Float) -> Unit,
) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val v = remember { Animatable(value) }
    var dragging by remember { mutableStateOf(false) }
    val lastTapRef = remember { longArrayOf(0L) }
    // the value from the engine (undo, reset …) springs in when not dragging
    LaunchedEffect(value) { if (!dragging) v.animateTo(value, Springs.settle()) }
    val commit by rememberUpdatedState(onCommit)
    // the gesture isn't restarted when the value changes – read the current value from here
    val current by rememberUpdatedState(value)
    val live by rememberUpdatedState(onLive)
    val cancelLive by rememberUpdatedState(onCancel)
    val stopNow by rememberUpdatedState(stop)
    val grow by animateFloatAsState(if (dragging) 1f else 0f, spring(0.4f, 600f), label = "grow")
    // in the clip sheet (see LocalClipSheet): each value a block – its slider the thickest bar, its keyframe lane and zoom
    // bar under it, a faint card behind an animated one and a line under the whole block (not between its parts)
    val dense = LocalClipSheet.current
    val trackH = if (dense) 40.dp else 44.dp
    // sliders sharing one lane (X then Y, a crop's sides): one block – the ones without the lane go on into the next
    val goesOn = dense && anim != null && !lane
    val goesFrom = dense && anim != null && anim.key in anim.view.sharedLanes
    if (goesOn) anim.view.sharedLanes += anim.key
    Column(
        (if (enabled) Modifier else Modifier.graphicsLayer { alpha = 0.45f }.semantics { disabled() })
            .then(if (dense) Modifier.drawBehind {
                if (anim != null && anim.animated) {
                    val ix = 8.dp.toPx()
                    val t = if (goesFrom) 0f else 4.dp.toPx()
                    val b = if (goesOn) size.height else size.height - 4.dp.toPx()
                    val top = CornerRadius(if (goesFrom) 0f else 14.dp.toPx())
                    val bottom = CornerRadius(if (goesOn) 0f else 14.dp.toPx())
                    drawPath(Path().apply { addRoundRect(RoundRect(Rect(ix, t, size.width - ix, b), topLeft = top, topRight = top, bottomLeft = bottom, bottomRight = bottom)) },
                        K.SurfaceHigh.copy(alpha = 0.55f))
                }
            }.padding(top = if (goesFrom) 0.dp else 8.dp, bottom = if (goesOn) 0.dp else 6.dp) else Modifier),
    ) {
    // (the track under the name – not under the stopwatch)
    Column(Modifier.fillMaxWidth().padding(horizontal = LocalSliderInset.current)) {
        // the name on the left and the value on the right, above the track (the track gets the whole width)
        val nav = anim != null && lane && anim.animated
        // a long press on the name: what the slider does
        Row(Modifier.fillMaxWidth().helpOnLongPress(label, HelpTexts.of(tag)).height(if (nav) 34.dp else if (anim != null) 28.dp else if (dense) 22.dp else 20.dp), verticalAlignment = Alignment.CenterVertically) {
            if (anim != null) Stopwatch(anim)
            Text(
                label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = if (anim != null) 6.dp else 0.dp, end = 8.dp),
            )
            // the keyframe jumps beside the name: the lane under the slider gets the whole width
            if (nav) { KeyframeNav(anim); Spacer(Modifier.width(8.dp)) }
            Text(format(v.value), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false, style = TextStyle(fontFeatureSettings = "tnum"))
        }
        Box(
            Modifier.fillMaxWidth().padding(start = if (dense && anim != null) 34.dp else 0.dp).height(trackH).testTag("prop:$tag")
                .then(if (enabled) Modifier else Modifier.semantics { disabled() })
                .pointerInput(min, max, default, enabled, curve) {
                    if (!enabled) return@pointerInput
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        // the value when the gesture started: live values can be fed back into [value] during the drag
                        // (color page), so the comparison on release is against the start value – otherwise nothing is saved
                        val start = current
                        var side = kotlin.math.sign(v.value - default)
                        var moved = false
                        var cancelled = false
                        var systemCancel = false
                        fun valueAt(x: Float): Float {
                            val nv = (min + Math.pow((x / size.width).coerceIn(0f, 1f).toDouble(), curve.toDouble()).toFloat() * (max - min)).coerceAtMost(maxOf(stopNow, min))
                            val s = kotlin.math.sign(nv - default)
                            if (s != side) { if (side != 0f || s == 0f) haptics.tick(); side = s }
                            return nv
                        }
                        var last = v.value
                        try { while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) { systemCancel = ev.isSystemCancel(); break }
                            if (!moved) {
                                if (c.isConsumed) { cancelled = true; break } // the panel is scrolling
                                val dx = abs(c.position.x - down.position.x)
                                val dy = abs(c.position.y - down.position.y)
                                if (dx > viewConfiguration.touchSlop / 2 && dx > dy) { moved = true; dragging = true }
                                else if (dy > viewConfiguration.touchSlop) { cancelled = true; break }
                            }
                            if (moved) {
                                last = valueAt(c.position.x)
                                live(last)
                                scope.launch { v.animateTo(last, Springs.follow()) }
                                c.consume()
                            }
                        } } catch (e: kotlinx.coroutines.CancellationException) {
                            // (the slider left mid-drag: nothing is saved, and the live value goes with it)
                            dragging = false
                            if (moved) cancelLive()
                            throw e
                        }
                        dragging = false
                        if (cancelled) return@awaitEachGesture
                        // (the system took the gesture: the drag is undone – nothing saved, the value back where it began)
                        if (systemCancel) {
                            if (moved) { cancelLive(); scope.launch { v.animateTo(start, Springs.pop()) } }
                            return@awaitEachGesture
                        }
                        if (!moved) {
                            // double tap = back to the default value
                            val now = System.currentTimeMillis()
                            if (now - lastTapRef[0] < 350) {
                                last = default
                                live(last)
                                haptics.confirm()
                                scope.launch { v.animateTo(last, Springs.pop()) }
                                lastTapRef[0] = 0L
                            } else {
                                lastTapRef[0] = now
                                return@awaitEachGesture
                            }
                        }
                        // (nothing to save – let go where it began: the live value goes, nothing stays dragged)
                        if (abs(last - start) > 1e-4f || abs(last - current) > 1e-4f) commit(last) else cancelLive()
                    }
                },
            contentAlignment = Alignment.CenterStart,
        ) {
            Canvas(Modifier.fillMaxWidth().height(trackH)) {
                val h = 16.dp.toPx()
                val top = (size.height - h) / 2
                fun xOf(f: Float) = Math.pow(((f - min) / (max - min)).coerceIn(0f, 1f).toDouble(), 1.0 / curve).toFloat() * size.width
                val x = xOf(v.value)
                val x0 = xOf(default.coerceIn(min, max))
                val hw = (4f + 2f * grow).dp.toPx()
                val hh = (if (dense) 32f + 4f * grow else 36f + 6f * grow).dp.toPx()
                // the track in two parts with a gap around the handle: round outer ends, tighter corners towards the handle
                val gap = 6.dp.toPx() + hw / 2
                val outer = CornerRadius(8.dp.toPx())
                val inner = CornerRadius(3.dp.toPx())
                val track = Path().apply {
                    if (x - gap > 1f) addRoundRect(RoundRect(Rect(0f, top, x - gap, top + h), topLeft = outer, bottomLeft = outer, topRight = inner, bottomRight = inner))
                    if (x + gap < size.width - 1f) addRoundRect(RoundRect(Rect(x + gap, top, size.width, top + h), topLeft = inner, bottomLeft = inner, topRight = outer, bottomRight = outer))
                }
                drawPath(track, trackColor)
                // filled from the default position to the value
                val a = kotlin.math.min(x, x0)
                val b = kotlin.math.max(x, x0)
                clipPath(track) { drawRect(K.Primary, Offset(a, top), Size((b - a).coerceAtLeast(0f), h)) }
                // the default position (hidden under the handle)
                if (abs(x - x0) > gap) drawCircle(if (b - a > 0f) K.OnPrimary.copy(alpha = 0.7f) else K.OnSurfaceVar, 2.dp.toPx(), Offset(x0.coerceIn(4.dp.toPx(), size.width - 4.dp.toPx()), size.height / 2))
                drawRoundRect(K.Primary, Offset(x - hw / 2, (size.height - hh) / 2), Size(hw, hh), CornerRadius(hw / 2))
            }
        }
    }
    // (in the clip sheet's Values too: the lane, its zoom bar, and a graph button that goes to Graph)
    if (anim != null && lane) KeyframeLane(anim)
    }
}


private fun fmtNum(v: Float, unit: String) = (if (v < -0.05f) "−" else "") + "%.0f".format(abs(v)) + unit

/** The value property [key] has at timeline time [t] with keyframes [ks] (a drag in the graph): the rest unchanged. */
internal fun ClipProps.keyedAt(key: String, ks: List<UiKf>, t: Float, reversed: Boolean): ClipProps {
    val sorted = ks.sortedBy { it.t }
    fun v(c: Int) = sorted.graphValueAt(t, c, reversed)?.toFloat()
    return when (key) {
        "position" -> copy(x = v(0) ?: x, y = v(1) ?: y)
        "scale" -> copy(scale = v(0) ?: scale)
        "rotation" -> copy(rotation = v(0) ?: rotation)
        "opacity" -> copy(opacity = v(0) ?: opacity)
        "level" -> copy(levelDb = v(0) ?: levelDb)
        else -> this
    }
}

/** Live values while a slider or gesture is dragged (shown directly in the image, the engine gets them on release). */
fun EditorState.setLive(p: ClipProps) { live = p; liveToken++ }

/** A drag on clip [id] called off before it was let go: its live values go (nothing was saved). */
fun EditorState.dropLive(id: Long) { if (live?.id == id) { live = null; liveToken++ } }

/**
 * A drag on clip [id] called off, back to what was live when it began ([before]): a change let go just before, still being
 * saved (or a title's text still being typed), stays shown its moment out; nothing live then – nothing now. Another
 * clip's live values (it was selected mid-drag) are never touched.
 */
private fun EditorState.backToLive(id: Long, before: ClipProps?) {
    if (live?.id != id) return
    if (before == null) dropLive(id) else { setLive(before); endLiveSoon() }
}

/** The clip the sheet's slider drag is on (null: no drag), and its live values when it began ([EditorState.backToLive]). */
private class DragStart { var id: Long? = null; var before: ClipProps? = null }

/** A drag on clip [id]'s layer (mask, crop, key) called off: the saved grade shows again; another clip's live grade stays. */
private fun GradeState.dropLive(id: Long) { if (live?.first == id) dropLive() }

/**
 * Layer [f] of clip [id] as it may be saved. While the mask is being tracked, what is shown – and so what the panels edit
 * from – holds the track so far: a feather or a crop set then kept half a track when the tracking was called off. The
 * saved place and keyframes go in instead; the track's own come when it is done.
 */
private fun GradeState.withoutHalfTrack(id: Long, f: se.gendut.klipp.engine.LayerFx): se.gendut.klipp.engine.LayerFx {
    val m = f.mask?.takeIf { MaskTrackService.target == id } ?: return f
    val was = of(id).layer?.mask ?: return f
    return f.copy(mask = m.copy(cx = was.cx, cy = was.cy, w = was.w, h = was.h, keys = was.keys))
}

/** Keep the live image a moment after release, until playback has had time to reload. */
suspend fun EditorState.endLive() {
    val tok = liveToken
    endLiveSoon()
    delay(900)
    if (liveToken == tok) live = null
}

/**
 * [endLive] without a coroutine of the caller's: on the main thread's queue, so it also runs when the panel that let go
 * is gone a moment later (Done right after a drag, or the panel closing under a finger – Compose lets that go as a
 * release). Launched from the panel's scope it never ran then: the dragged values stayed live for good, and a clip's
 * level after an Undo was heard off by the old drag.
 */
fun EditorState.endLiveSoon() {
    val tok = liveToken
    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({ if (liveToken == tok) live = null }, 900)
}

/** Effect Controls for the selected clip: motion, opacity, fades, title or audio volume. */
@Composable
fun PropertiesPanel(state: EditorState, onClose: () -> Unit) {
    val backend = state.props ?: return
    val id = state.selected
    // the values at the playhead: the panel only redraws when they actually change (not 60 times a second during
    // playback – props reads the playhead)
    val pState = remember(id, backend) { androidx.compose.runtime.derivedStateOf { id?.let { backend.props(it) } } }
    val p = pState.value
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // (pulled down it closes, as Done – the whole sheet moves: see where it is shown)
    // (the sheet ends above the system's navigation bar; its ground goes on under it)
    // (darker than the cards on it: the parts stand out, as in the panels before the sheet)
    Column(Modifier.fillMaxSize().background(K.Bg).navigationBarsPadding().testTag("properties")) {
        // In portrait the monitor divider already occupies this edge. The header still pulls down.
        if (!LocalMonitorDivider.current) SheetGrip()
        // what the sheet is about – the clip's picture or sound – with the clip's name and length beside it (a title: its name)
        val groupTitle = when {
            p == null || p.isTitle -> null
            p.isAudio -> stringResource(R.string.app_mode_audio)
            state.inspectGroup == GROUP_PICTURE -> stringResource(R.string.design_picture)
            else -> null
        }
        ClipSheetHead(
            groupTitle ?: p?.name ?: stringResource(R.string.properties_title),
            if (p != null && groupTitle != null) p.name else null,
            state, undo = LocalBarSpace.current > 0.dp,
            length = if (p != null) stringResource(R.string.design_length, p.clipEnd - p.clipStart) else null,
        ) { haptics.tick(); onClose() }
        if (p == null) {
            Text(stringResource(R.string.properties_select_clip), color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
            return@Column
        }
        // the current value during a drag (otherwise the engine's)
        fun cur(): ClipProps = state.live?.takeIf { it.id == p.id } ?: p
        fun live(f: (ClipProps) -> ClipProps) = state.setLive(f(cur()))
        fun done() = state.endLiveSoon()
        // a slider's drag: its live values, let go, and called off
        // (not remembered per clip: called off after another clip was selected, it is the dragged clip's values that go)
        val dragStart = remember { DragStart() }
        fun drag(f: (ClipProps) -> ClipProps) {
            if (dragStart.id != p.id) { dragStart.id = p.id; dragStart.before = state.live?.takeIf { it.id == p.id } }
            live(f)
        }
        fun dragDone() { dragStart.id = null; dragStart.before = null; done() }
        fun dragOff() {
            val dragged = dragStart.id ?: return
            val before = dragStart.before
            dragStart.id = null; dragStart.before = null
            state.backToLive(dragged, before)
        }
        // keyframes: stopwatch, lane and ◀ ◆ ▶ per property; one zoom for all the clip's lanes, its bar under the lowest
        val kfView = remember(p.id) { KfView() }
        // a dragged keyframe catches on the other properties' keyframes
        kfView.snapTimes = { k -> p.kf.filterKeys { it != k }.values.flatten().map { it.t } }
        val lowest = (if (p.isAudio) listOf("level") else listOf("position", "scale", "rotation")).lastOrNull { p.kf[it].orEmpty().isNotEmpty() }
        // simple mode: no keyframes (no stopwatches or lanes); a keyed value can't be set there and says why
        val simple = state.simple
        fun keyed(vararg keys: String) = keys.any { p.kf[it].orEmpty().isNotEmpty() }
        fun anim(key: String): AnimUi? = if (simple) null else AnimUi(
            key, p.kf[key].orEmpty(), p.clipStart, p.clipEnd, { state.playhead },
            onToggle = { backend.toggleAnimation(p.id, key, state.playhead) },
            onKey = { backend.toggleKeyframe(p.id, key, state.playhead) },
            onJump = { t -> state.playing = false; state.playhead = t.coerceIn(p.clipStart, lastFrame(p.clipStart, p.clipEnd)) },
            onMove = { k, t -> backend.moveKeyframe(p.id, key, k.mt, t) },
            onInterp = { k -> backend.setInterpolation(p.id, key, k.mt, nextInterp(k.interp)) },
            view = kfView, zoomBar = key == lowest || key == "opacity",
            onEase = { k, ease -> backend.setEase(p.id, key, k.mt, ease) },
            onInfluence = { k, i, o, interp -> backend.setInfluence(p.id, key, k.mt, i, o, interp) },
            onValue = { k, v -> backend.setKeyframeValue(p.id, key, k.mt, v) },
            onLive = { ks -> if (ks == null) done() else live { it.keyedAt(key, ks, state.playhead, p.reverse) } },
            onLiveDrop = { state.dropLive(p.id) },
            onDelete = { k -> backend.deleteKeyframe(p.id, key, k.mt) },
            onEdits = { es -> backend.editKeyframes(p.id, key, es) },
            onDeleteMany = { ks -> backend.deleteKeyframes(p.id, key, ks.map { it.mt }) },
            onEaseMany = { ks, ease -> backend.setEases(p.id, key, ks.map { it.mt }, ease) },
            unit = when (key) { "level" -> " dB"; "scale", "opacity" -> " %"; "rotation" -> "°"; else -> "" },
            reversed = p.reverse,
            // (as the engine keeps them – see ProjectController.setKeyframeValue)
            limits = when (key) { "opacity" -> 0.0..100.0; "scale" -> 0.0..Double.MAX_VALUE; "level" -> -60.0..15.0; else -> null },
            format = when (key) {
                "level" -> { v -> "%+.1f dB".format(v).replace('-', '−') }
                "scale", "opacity" -> { v -> fmtNum(v, " %") }
                "rotation" -> { v -> fmtNum(v, "°") }
                else -> { v -> "%.0f".format(v) }
            },
        )
        // one bar for everything about the clip; a dot marks the tools that are in use
        val gsNow = LocalGradeState.current
        val layerFx = gsNow?.shown(p.id)?.layer
        // (a crop's and a mask's keyframes are caught on too – not by their own rows: they move together)
        run {
            val saved = gsNow?.of(p.id)?.layer
            val info = if (p.isTitle || p.isAudio) null else gsNow?.clipInfo?.let { ci -> remember(p.id, ci, state.clips.firstOrNull { it.id == p.id }) { ci(p.id) } }
            fun times(m: se.gendut.klipp.engine.LayerMask?) = if (m == null || info == null) emptyList() else m.keys.map { info.timelineAt(it.t) }
            val cropT = times(saved?.crop); val maskT = times(saved?.mask)
            kfView.snapTimes = { k ->
                p.kf.filterKeys { it != k }.values.flatten().map { it.t } +
                    (if (k.startsWith("crop.")) emptyList() else cropT) + (if (k.startsWith("mask.")) emptyList() else maskT)
            }
        }
        val moved = (p.x ?: (p.seqW / 2f)) != p.seqW / 2f || (p.y ?: (p.seqH / 2f)) != p.seqH / 2f || p.scale != 100f || p.rotation != 0f
        val fades = p.fadeIn != null || p.fadeOut != null
        val motionTab = ToolTab(stringResource(R.string.properties_motion), Ic.Center, "propTab:motion", moved)
        val fadeTab = ToolTab(stringResource(R.string.properties_fade), Ic.Fade, "propTab:fade", fades)
        val tabs = when {
            // (the fades: a button way beside the corner handle in the timeline)
            p.isAudio -> listOf(
                ToolTab(stringResource(R.string.properties_volume), Ic.Speaker, "propTab:volume", p.levelDb != 0f),
                ToolTab(stringResource(R.string.audioui_effects), Ic.Audio, "propTab:afx", p.afx.isNotEmpty()),
                fadeTab,
            )
            // a title: what it says, how it looks, where it is, how it comes and goes
            p.isTitle -> listOf(
                ToolTab(stringResource(R.string.titleui_tab_content), Ic.Text, "titleTab:0"),
                ToolTab(stringResource(R.string.titleui_tab_style), Ic.Sliders, "titleTab:1"),
                ToolTab(stringResource(R.string.titleui_tab_place), Ic.Center, "titleTab:place", moved || gsNow?.let { p.id in it.follows || p.id in it.pins } == true),
                ToolTab(stringResource(R.string.titleui_tab_animation), Ic.Bolt, "titleTab:anim", fades),
            )
            else -> {
                val crop = ToolTab(stringResource(R.string.properties_crop), Ic.Crop, "propTab:crop", layerFx?.crop != null)
                val blend = ToolTab(stringResource(R.string.properties_blend_tab), Ic.Layers, "propTab:blend", p.opacity != 100f || (layerFx?.blend ?: se.gendut.klipp.engine.BlendMode.NORMAL) != se.gendut.klipp.engine.BlendMode.NORMAL)
                val key = ToolTab(stringResource(R.string.properties_tab_key), Ic.Dropper, "propTab:key", layerFx?.key != null)
                val mask = ToolTab(stringResource(R.string.properties_mask), Ic.Window, "propTab:mask", layerFx?.mask != null)
                val g = gsNow?.of(p.id)
                // stabilization and motion blur need moving video from a file (not an adjustment layer or a freeze frame)
                val camera = state.clips.firstOrNull { it.id == p.id }?.let { it.kind == ClipKind.VIDEO && !it.hold } == true
                when {
                    // simple mode's picture: where it sits (and auto reframe), what of it shows, the camera steadied, the fades
                    simple -> listOf(ToolTab(stringResource(R.string.design_position), Ic.Center, "propTab:motion", moved), crop) +
                        (if (!camera) emptyList() else listOf(ToolTab(stringResource(R.string.design_stabilize), Ic.Target, "propTab:stab", g?.stab != null))) + fadeTab
                    // the picture: where it sits, what of it shows, how it lies over what is below, and the camera's
                    // movement (stabilized or smeared)
                    state.inspectGroup == GROUP_PICTURE -> listOf(
                        ToolTab(stringResource(R.string.design_position), Ic.Center, "propTab:motion", moved), crop, blend, key, mask,
                    ) + (if (!camera) emptyList() else listOf(
                        ToolTab(stringResource(R.string.design_stabilize), Ic.Target, "propTab:stab", g?.stab != null),
                        ToolTab(stringResource(R.string.design_motion_blur), Ic.Film, "propTab:mblur", g?.mblur != null),
                    )) + fadeTab
                    else -> listOf(motionTab, crop, blend, key, mask, fadeTab)
                }
            }
        }
        // (the clip's toolbar can ask for one of the tools: the sheet opens on it)
        var tab by androidx.compose.runtime.saveable.rememberSaveable(p.isTitle, p.isAudio, state.inspectGroup, simple) {
            mutableStateOf(tabs.indexOfFirst { it.tag == state.openTab }.coerceAtLeast(0))
        }
        LaunchedEffect(state.openTab) { tabs.indexOfFirst { it.tag == state.openTab }.takeIf { it >= 0 }?.let { tab = it; state.openTab = null } }
        val current = tab.coerceIn(0, tabs.lastIndex)
        @Composable fun opacitySlider() = PropSlider(stringResource(R.string.properties_opacity), p.opacity, 0f, 100f, 100f, { fmtNum(it, " %") }, "opacity", anim = anim("opacity"),
            onLive = { v -> drag { it.copy(opacity = v) } }, onCancel = ::dragOff) { backend.setProps(p.id, opacity = it); dragDone() }
        @Composable fun motion() = Column(Modifier.padding(top = 2.dp)) {
            val w = p.seqW.toFloat()
            val h = p.seqH.toFloat()
            // simple mode: position and scale (rotation, and a title's opacity, only when they are set – nothing is
            // hidden); keyed ones can't be set there (the reason under them, the keyframes are a badge on the clip)
            val moving = simple && keyed("position", "scale", "rotation")
            // X and Y side by side; keyed, one above the other (their ◀ ◆ ▶ beside Y need the width)
            SliderPair(stack = !simple && keyed("position"), {
                PropSlider(stringResource(R.string.properties_position_x), p.x ?: w / 2, -w / 2, w * 1.5f, w / 2, { "%.0f".format(it) }, "x", anim = anim("position"), lane = false,
                    onLive = { v -> drag { it.copy(x = v) } }, enabled = !moving, onCancel = ::dragOff) { backend.setProps(p.id, x = it); dragDone() }
            }, {
                PropSlider(stringResource(R.string.properties_position_y), p.y ?: h / 2, -h / 2, h * 1.5f, h / 2, { "%.0f".format(it) }, "y", anim = anim("position"),
                    onLive = { v -> drag { it.copy(y = v) } }, enabled = !moving, onCancel = ::dragOff) { backend.setProps(p.id, y = it); dragDone() }
            })
            PropSlider(stringResource(R.string.properties_scale), p.scale, 0f, 400f, 100f, { fmtNum(it, " %") }, "scale", anim = anim("scale"),
                onLive = { v -> drag { it.copy(scale = v) } }, enabled = !moving, onCancel = ::dragOff) { backend.setProps(p.id, scale = it); dragDone() }
            if (!simple || p.rotation != 0f || keyed("rotation")) PropSlider(stringResource(R.string.properties_rotation), p.rotation, -180f, 180f, 0f, { fmtNum(it, "°") }, "rotation", anim = anim("rotation"),
                onLive = { v -> drag { it.copy(rotation = v) } }, enabled = !moving, onCancel = ::dragOff) { backend.setProps(p.id, rotation = it); dragDone() }
            // (a title's opacity as a clip – keyframes, fades – beside the text's own opacity in Style)
            if (p.isTitle && (!simple || p.opacity != 100f)) PropSlider(stringResource(R.string.properties_clip_opacity), p.opacity, 0f, 100f, 100f, { fmtNum(it, " %") }, "opacity", anim = anim("opacity"),
                onLive = { v -> drag { it.copy(opacity = v) } }, enabled = !(simple && keyed("opacity")), onCancel = ::dragOff) { backend.setProps(p.id, opacity = it); dragDone() }
            if (moving) DisabledReason(stringResource(R.string.simple_reason_motion_keys), "reason:motion")
            // back to the middle at full size, and ready-made movement: Scale keyframes over the whole clip (they can
            // still be changed; not for a title)
            if (LocalClipSheet.current) Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                // the clip sheet: the ready-made movements on the left, Reset on its own at the right (48 dp to touch)
                if (!p.isTitle) for ((zoomIn, label) in listOf(true to R.string.properties_preset_zoom_in, false to R.string.properties_preset_zoom_out)) {
                    SpringChip(stringResource(label), false, { haptics.confirm(); backend.applyZoomPreset(p.id, zoomIn) }, Modifier.padding(end = 8.dp).testTag("preset:${if (zoomIn) "zoomIn" else "zoomOut"}"))
                }
                Spacer(Modifier.weight(1f))
                Box(
                    Modifier.height(48.dp).clickable(role = androidx.compose.ui.semantics.Role.Button) { haptics.confirm(); backend.resetMotion(p.id) }
                        .padding(horizontal = 12.dp).testTag("motion:reset"),
                    contentAlignment = Alignment.Center,
                ) { Text(stringResource(R.string.properties_reset), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1) }
            }
            else androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SpringChip(stringResource(R.string.properties_reset), false, { haptics.confirm(); backend.resetMotion(p.id) }, Modifier.testTag("motion:reset"))
                if (!p.isTitle) for ((zoomIn, label) in listOf(true to R.string.properties_preset_zoom_in, false to R.string.properties_preset_zoom_out))
                    SpringChip(stringResource(label), false, { haptics.confirm(); backend.applyZoomPreset(p.id, zoomIn) }, Modifier.testTag("preset:${if (zoomIn) "zoomIn" else "zoomOut"}"))
            }
            if (!moving) Text(stringResource(R.string.properties_motion_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            if (!p.isTitle) Text(stringResource(R.string.properties_presets_hint), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
            // auto reframe: fill the frame and keep the face in the middle (a clip of another shape than the sequence)
            val controller = state.props as? se.gendut.klipp.engine.ProjectController
            val ctx = androidx.compose.ui.platform.LocalContext.current
            // (a freeze frame: one picture – the reason instead of the buttons; the jobs refuse it too)
            val frozen = state.clips.firstOrNull { it.id == p.id }?.hold == true
            if (controller != null && !p.isTitle && !p.isAudio) ReframeRow(
                frozen = frozen, busy = AutoReframe.target == p.id, progress = AutoReframe.progress, message = AutoReframe.message,
                ownMessage = AutoReframe.messageFor == p.id,
                onStart = { haptics.confirm(); state.playing = false; AutoReframe.start(ctx, controller, p.id) }, onCancel = { AutoReframe.cancel() },
                onFollowPerson = state.onFollowPerson?.let { fp -> { haptics.press(); fp(p.id) } },
            )
        }
        @Composable fun fade() = Column(Modifier.padding(top = 4.dp)) {
            FadeRow(stringResource(R.string.properties_fade_in), "In", p.fadeIn) { haptics.confirm(); backend.setTransition(p.id, true, it) }
            FadeRow(stringResource(R.string.properties_fade_out), "Ut", p.fadeOut) { haptics.confirm(); backend.setTransition(p.id, false, it) }
        }
        // a clip's picture is judged over the clip, as on the color page: the playhead within it, and playback goes
        // round in it (see the app's loop range)
        val scrubClip = if (p.isTitle || p.isAudio) null
            else remember(p.id, gsNow?.clipInfo, state.clips.firstOrNull { it.id == p.id }) { gsNow?.clipInfo?.invoke(p.id) }
        val tag = tabs[current].tag
        // Graph: the keyframes of the tool's curves (simple mode has no keyframes; a crop's or a mask's keyframes have no
        // curve and stay under their sliders)
        val fmtPos = { v: Float -> "%.0f".format(v) }
        // a crop's or a mask's keyframes as curves (the saved ones: a drag's live picture doesn't move the graph's keys)
        val boxInfo = scrubClip
        @Composable fun boxEntries(crop: Boolean): List<GraphEntry> {
            val gs = gsNow ?: return emptyList()
            val info = boxInfo ?: return emptyList()
            val fx0 = gs.of(p.id).layer
            val box = (if (crop) fx0?.crop else fx0?.mask) ?: return emptyList()
            fun base() = gs.of(p.id).layer ?: se.gendut.klipp.engine.LayerFx()
            fun with(f: se.gendut.klipp.engine.LayerFx, m: se.gendut.klipp.engine.LayerMask) =
                if (crop) f.copy(crop = cropOrNull(m)) else f.copy(mask = m)
            val put: (se.gendut.klipp.engine.LayerMask) -> Unit = { m -> gs.set(p.id, gs.of(p.id).copy(layer = with(base(), m).takeUnless { it.isNone })) }
            val showLive: (se.gendut.klipp.engine.LayerMask) -> Unit = { m -> gs.setLive(p.id, gs.of(p.id).copy(layer = with(base(), m))) }
            val pairs = if (crop) listOf(
                BoxPair.CROP_LR to listOf(stringResource(R.string.clipsheet_part_left), stringResource(R.string.clipsheet_part_right)),
                BoxPair.CROP_TB to listOf(stringResource(R.string.clipsheet_part_top), stringResource(R.string.clipsheet_part_bottom)),
            ) else listOf(
                BoxPair.MASK_XY to listOf("X", "Y"),
                BoxPair.MASK_WH to listOf(stringResource(R.string.clipsheet_part_width), stringResource(R.string.clipsheet_part_height)),
            )
            val name = stringResource(if (crop) R.string.properties_crop else R.string.properties_mask)
            return pairs.map { (pair, parts) ->
                val a = boxGraphAnim(pair, info, box, state, kfView, put, showLive, liveEnd = { scope.launch { gs.endLive() } }, liveDrop = { gs.dropLive() })
                GraphEntry(name, a, parts) {
                    val at = box.at(info.srcAt(state.playhead))
                    pair.read(at.cx, at.cy, at.w, at.h).joinToString(", ") { "%.0f %%".format(it) }
                }
            }
        }
        @Composable fun entriesFor(tag: String): List<GraphEntry> = if (simple) emptyList() else when (tag) {
            "propTab:motion", "titleTab:place" -> listOfNotNull(
                anim("position")?.let { a -> GraphEntry(stringResource(R.string.design_position), a, listOf("X", "Y")) { "${fmtPos(p.x ?: p.seqW / 2f)}, ${fmtPos(p.y ?: p.seqH / 2f)}" } },
                anim("scale")?.let { a -> GraphEntry(stringResource(R.string.properties_scale), a) { fmtNum(p.scale, " %") } },
                anim("rotation")?.let { a -> GraphEntry(stringResource(R.string.properties_rotation), a) { fmtNum(p.rotation, "°") } },
                if (p.isTitle) anim("opacity")?.let { a -> GraphEntry(stringResource(R.string.properties_opacity), a) { fmtNum(p.opacity, " %") } } else null,
            )
            "propTab:blend" -> listOfNotNull(anim("opacity")?.let { a -> GraphEntry(stringResource(R.string.properties_opacity), a) { fmtNum(p.opacity, " %") } })
            // a crop's and a mask's keyframes (while there is one): their values in pairs, as their sliders pair them
            "propTab:crop" -> boxEntries(true)
            "propTab:mask" -> boxEntries(false)
            "propTab:volume" -> listOfNotNull(anim("level")?.let { a -> GraphEntry(stringResource(R.string.properties_volume), a) { "%+.1f dB".format(p.levelDb).replace('-', '−') } })
            else -> emptyList()
        }
        val graphEntries = entriesFor(tag)
        // the graph can show the curves of every tool of the sheet (all animated ones), each under its tool's name
        val graphGroups = if (graphEntries.isEmpty()) emptyList() else tabs.distinctBy { it.tag }.mapNotNull { t ->
            // (a tool with one curve is named by it: Blend's is Opacity)
            entriesFor(t.tag).takeIf { it.isNotEmpty() }?.let { GraphGroup(t.tag, it.singleOrNull()?.full ?: t.label, t.icon, it) }
        }
        // (kept while the tools are switched: a tool without curves shows its values, the next one with curves its graph)
        var graph by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
        val showGraph = graph && graphEntries.isNotEmpty()
        androidx.compose.runtime.DisposableEffect(state, showGraph && kfView.big) {
            state.graphExpanded = showGraph && kfView.big
            onDispose { state.graphExpanded = false }
        }
        val sheetCurves = graphEntries.isNotEmpty() || tabs.any { entriesFor(it.tag).isNotEmpty() }
        kfView.openGraph = { graph = true }
        // (the curve over the whole sheet: no tools or modes over it – back, or a double tap, brings them back)
        if (!(showGraph && kfView.big)) {
            // after the tabs: Values | Graph (a tool with curves), and the time where nothing else carries it – the
            // filmstrip (a picture's Values) and the ruler (Graph) have it on their playhead
            ClipToolRow(tabs, current, { tab = it }) {
                if (!showGraph && scrubClip == null) ClipTime(state, p.clipStart, p.clipEnd - p.clipStart)
                // (on every tool of a sheet that has curves: a tool without them dims Graph – the tabs keep their place)
                if (sheetCurves) ClipModeToggle(showGraph, { graph = it }, hasGraph = graphEntries.isNotEmpty())
            }
        }
        // (in the graph the lanes are the clip's time: they scrub, no strip)
        if (scrubClip != null && !showGraph) Box(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp).testTag("props:scrub")) {
            ClipScrubStrip(state, scrubClip, null, Modifier.fillMaxWidth().height(38.dp), gsNow)
            PlayheadTime(state, p.clipStart, p.clipEnd - p.clipStart, Modifier.matchParentSize())
        }
        CompositionLocalProvider(LocalClipSheet provides true) {
        if (showGraph) ClipGraph(graphGroups, tag, Modifier.weight(1f).fillMaxWidth())
        else Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
        when {
            p.isAudio -> when (current) {
                0 -> {
                    val curve = simple && keyed("level")
                    PropSlider(stringResource(R.string.properties_volume), p.levelDb, -40f, 15f, 0f, { "%+.1f dB".format(it).replace('-', '−') }, "volume", anim = anim("level"),
                        onLive = { v -> live { it.copy(levelDb = v) } }, enabled = !curve, onCancel = { state.dropLive(p.id) }) { backend.setLevel(p.id, it, state.onLevelSaving?.invoke(p.id, it - p.levelDb)); done() }
                    if (curve) DisabledReason(stringResource(R.string.simple_reason_volume_curve), "reason:volume")
                    p.layout?.let { ChannelLayoutCard(it, backend) }
                }
                // (simple mode: clean speech and remove noise as two switches – the same effects in the same rack)
                1 -> PanelCard(Modifier.padding(top = 4.dp)) { if (simple) SimpleSoundFx(p, backend) else AudioFxSection(state, p, backend) }
                else -> fade()
            }
            p.isTitle -> {
                // placement: the motion, then following an object or a surface; animation: the entrance, then the fades
                if (current == 2) motion()
                // (a drag called off on the text's sliders – size, spacing, plate, shadow: its live value goes, as the motion's)
                CompositionLocalProvider(LocalDragCancel provides { state.dropLive(p.id) }) { TitleSection(state, p, backend, current) }
                // (simple mode: the entrance presets only – a title's fades are its transitions in the timeline)
                if (current == 3 && !simple) fade()
            }
            else -> when (tag) {
                "propTab:motion" -> motion()
                "propTab:crop" -> gsNow?.let { CropSection(it, p, state, backend) }
                "propTab:fade" -> fade()
                // stabilization and motion blur used to be on the color page; one card here holds both
                "propTab:stab", "propTab:mblur" -> gsNow?.let { g -> g.clipInfo?.invoke(p.id)?.let { StabilizeCard(g, it, blurOnly = tag == "propTab:mblur") } }
                else -> PanelCard(Modifier.padding(top = 4.dp)) {
                    if (tag == "propTab:blend") opacitySlider()
                    gsNow?.let { LayerSection(it, p.id, state, when (tag) { "propTab:blend" -> 1; "propTab:key" -> 2; else -> 3 }) }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
        }
        }
    }
}

/**
 * Where a stream's channels play (more than two, the whole stream on the clip): what the file says, or the order Klipp
 * assumes when it says nothing – said, never silently – and the orders to choose from (the alpha.15 review's F15).
 */
@Composable
private fun ChannelLayoutCard(l: LayoutChoice, backend: PropsBackend) {
    val haptics = rememberHaptics()
    PanelCard(Modifier.padding(top = 10.dp).testTag("channels"), title = stringResource(R.string.properties_channels)) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            val why = when (l.current.source) {
                se.gendut.klipp.engine.ChannelLayout.Source.ASSUMED -> stringResource(R.string.properties_channels_assumed, l.current.count)
                se.gendut.klipp.engine.ChannelLayout.Source.FILE -> stringResource(R.string.properties_channels_file)
                se.gendut.klipp.engine.ChannelLayout.Source.USER -> stringResource(R.string.properties_channels_chosen)
            }
            Text(why, color = if (l.current.source == se.gendut.klipp.engine.ChannelLayout.Source.ASSUMED) K.Error else K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.testTag("channels:why"))
            androidx.compose.foundation.layout.FlowRow(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((k, c) in l.choices.withIndex()) {
                    val separate = c.speakers.all { it == se.gendut.klipp.engine.Speaker.OTHER }
                    SpringChip(if (separate) stringResource(R.string.properties_channels_separate) else c.label, l.current.sameOrder(c), {
                        haptics.confirm(); backend.setChannelLayout(l.item, l.stream, c)
                    }, Modifier.testTag("channels:$k"))
                }
                if (l.current.source == se.gendut.klipp.engine.ChannelLayout.Source.USER)
                    SpringChip(stringResource(R.string.properties_channels_reset), false, { haptics.tick(); backend.setChannelLayout(l.item, l.stream, null) }, Modifier.testTag("channels:reset"))
            }
        }
    }
}

/** The top of a sheet over the timeline: what it is about (and of which clip), and Done. */
@Composable
internal fun SheetHeader(title: String, subtitle: String? = null, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(60.dp).padding(start = 20.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, color = K.OnSurface, fontSize = 28.sp, lineHeight = 36.sp, fontFamily = Type.Heavy, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) Text(subtitle, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val src = remember { MutableInteractionSource() }
        Box(
            Modifier.pressPop(src, 0.9f).height(44.dp).clip(RoundedCornerShape(22.dp)).background(K.SurfaceHighest)
                .clickable(interactionSource = src, indication = null, onClick = onDone).padding(horizontal = 20.dp).testTag("sheet:done"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.properties_done), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    }
}

/**
 * The tools of a sheet as a rail on the left: an icon in a pill with its name under; a dot marks the tools in use.
 * The rail ends above undo and redo, which lie over the page's corner. When the tools don't all fit they scroll, sized
 * so that half a tool shows at the edge (and fades): there is more. The selected one is kept in view.
 * [dense] = the color page's rail: the tools close together, the selected one's name in the text color.
 */
@Composable
internal fun ToolRail(
    tabs: List<ToolTab>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, dense: Boolean = false,
    /**
     * Down to the page's bottom (undo and redo lie beside the rail, not under it): the tools spread over the height, the
     * last one level with the bar's middle.
     */
    toBottom: Boolean = false,
) {
    val haptics = rememberHaptics()
    val bar = LocalBarSpace.current
    val full = if (dense) 50.dp else 56.dp
    // (the bar's middle is 36 dp under its top: 72 dp high, over the page's last 84)
    val under = when { bar <= 0.dp -> 0.dp; toBottom -> (bar - 36.dp - full / 2).coerceAtLeast(0.dp); else -> bar + 4.dp }
    BoxWithConstraints(modifier.width(76.dp).fillMaxHeight().padding(top = if (dense) 0.dp else 6.dp, bottom = under)) {
        // spread: from the first tool at the top to the last at the bar (not on a very tall page: they would lie far apart)
        val spread = toBottom && bar > 0.dp && full * tabs.size <= maxHeight && maxHeight <= 68.dp * tabs.size
        val least = 44.dp
        val each = when {
            full * tabs.size <= maxHeight -> full
            least * tabs.size <= maxHeight -> maxHeight / tabs.size
            // they scroll: whole tools and half a one fill the height
            else -> (maxHeight / ((maxHeight / least - 0.5f).toInt().coerceAtLeast(1) + 0.5f)).coerceAtLeast(least)
        }
        val scroll = rememberScrollState()
        Column(
            Modifier.fillMaxSize().fadingEdges(scroll).verticalScroll(scroll), horizontalAlignment = Alignment.CenterHorizontally,
            // (the room left over shared between the tools: the column is then exactly the rail's height)
            verticalArrangement = if (spread && tabs.size > 1) Arrangement.spacedBy(((maxHeight - full * tabs.size) / (tabs.size - 1)).coerceAtLeast(0.dp)) else Arrangement.Top,
        ) {
            for ((i, t) in tabs.withIndex()) {
                val on = i == selected
                val bg by animateColorAsState(if (on) K.Primary else K.Primary.copy(alpha = 0f), label = "rb")
                val fg by animateColorAsState(if (on) K.OnPrimary else K.OnSurfaceVar, label = "rf")
                val name by animateColorAsState(if (on && dense) K.OnSurface else if (on) K.Primary else K.OnSurfaceVar, label = "rn")
                Column(
                    Modifier.width(76.dp).height(each).inViewWhen(on, each / 2, horizontal = false)
                        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab,
                            onLongClick = longHelp(t.label, HelpTexts.of(t.tag))) { if (!on) haptics.tick(); onSelect(i) }
                        .semantics { this.selected = on }
                        .testTag(t.tag),
                    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.size(52.dp, 28.dp).clip(RoundedCornerShape(14.dp)).background(bg), contentAlignment = Alignment.Center) {
                        Icon(t.icon, t.label, tint = fg, modifier = Modifier.size(20.dp))
                        if (t.marked) Box(Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = 9.dp).size(7.dp).clip(CircleShape).background(if (on) K.OnPrimary else K.Primary))
                    }
                    Spacer(Modifier.height(if (each < 52.dp) 2.dp else 3.dp))
                    // a long name shrinks to the rail's width instead of being cut
                    BasicText(
                        t.label, color = { name }, maxLines = 1,
                        style = TextStyle(fontSize = 11.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium, fontFamily = Type.Plain),
                        autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 11.sp, stepSize = 0.5.sp),
                        modifier = Modifier.padding(horizontal = 3.dp),
                    )
                }
            }
        }
    }
}

/**
 * The clip as a layer: green screen, mask and blend mode (saved with the clip's grade – undoable, carried over on
 * split). Sliders preview live; releasing one makes an undo step.
 */
@Composable
private fun LayerSection(gs: GradeState, clip: Long, state: EditorState, part: Int) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val shown = gs.shown(clip) ?: ClipGrade()
    val fx = shown.layer ?: se.gendut.klipp.engine.LayerFx()
    fun set(f: se.gendut.klipp.engine.LayerFx) = gs.set(clip, gs.of(clip).copy(layer = gs.withoutHalfTrack(clip, f).takeUnless { it.isNone }))
    fun live(f: se.gendut.klipp.engine.LayerFx) = gs.setLive(clip, gs.of(clip).copy(layer = f))
    fun done() { scope.launch { gs.endLive() } }

    if (part == 2) {
    SectionLabel(stringResource(R.string.properties_green_screen))
    val key = fx.key
    val green = se.gendut.klipp.engine.ChromaKey.GREEN; val blue = se.gendut.klipp.engine.ChromaKey.BLUE
    // any color: the picker is open while it is chosen, and stays open when the color passes a ready-made one
    var ownOpen by remember(clip) { mutableStateOf(false) }
    val own = key != null && (ownOpen || !(key.isColor(green) || key.isColor(blue)))
    fun chosen(on: Boolean, tag: String) = Modifier.semantics { selected = on }.testTag(tag)
    fun ready(c: Int) { haptics.confirm(); ownOpen = false; set(fx.copy(key = (key ?: se.gendut.klipp.engine.ChromaKey()).copy(color = c))) }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SpringChip(stringResource(R.string.properties_off), key == null, { haptics.tick(); ownOpen = false; set(fx.copy(key = null)) }, chosen(key == null, "key:off"))
        val onGreen = !own && key?.isColor(green) == true
        SpringChip(stringResource(R.string.properties_key_green), onGreen, { ready(green) }, chosen(onGreen, "key:green"))
        val onBlue = !own && key?.isColor(blue) == true
        SpringChip(stringResource(R.string.properties_key_blue), onBlue, { ready(blue) }, chosen(onBlue, "key:blue"))
        // (from Off the key comes on with the default color; from a ready-made one only the picker opens – no undo step)
        SpringChip(stringResource(R.string.yellow_chroma_own_color), own, {
            haptics.confirm(); ownOpen = true
            if (key == null) set(fx.copy(key = se.gendut.klipp.engine.ChromaKey()))
        }, chosen(own, "key:own"))
        // (from the clip's own picture; the picker opens on the color, to adjust it)
        ChromaEyedropper(gs, clip, state) { c -> ownOpen = true; set(fx.copy(key = (key ?: se.gendut.klipp.engine.ChromaKey()).copy(color = c or (0xFF shl 24)))) }
    }
    if (key != null) {
        fun pct(v: Float) = "%.0f %%".format(v * 100)
        if (own) ColorPicker(key.color and 0xFFFFFF, "keyColor", onLive = { c ->
            ownOpen = true
            // (a drag called off gives back the color it began with: the saved grade shows again, no live value is left)
            val saved = gs.of(clip).layer?.key
            if (saved == null || saved.isColor(c)) gs.dropLive() else live(fx.copy(key = key.copy(color = c or (0xFF shl 24))))
        }) { c -> ownOpen = true; set(fx.copy(key = key.copy(color = c or (0xFF shl 24)))); done() }
        if (key.neutral) Text(
            stringResource(R.string.yellow_chroma_neutral_hint),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("key:neutral"),
        )
        PropSlider(stringResource(R.string.properties_key_tolerance), key.tolerance, 0f, 1f, 0.35f, ::pct, "keyTol",
            onLive = { v -> live(fx.copy(key = key.copy(tolerance = v))) }, onCancel = { gs.dropLive(clip) }) { set(fx.copy(key = key.copy(tolerance = it))); done() }
        PropSlider(stringResource(R.string.properties_key_softness), key.softness, 0f, 0.6f, 0.15f, ::pct, "keySoft",
            onLive = { v -> live(fx.copy(key = key.copy(softness = v))) }, onCancel = { gs.dropLive(clip) }) { set(fx.copy(key = key.copy(softness = it))); done() }
        PropSlider(stringResource(R.string.properties_key_spill), key.spill, 0f, 1f, 0.6f, ::pct, "keySpill", enabled = !key.neutral,
            onLive = { v -> live(fx.copy(key = key.copy(spill = v))) }, onCancel = { gs.dropLive(clip) }) { set(fx.copy(key = key.copy(spill = it))); done() }
        Text(
            stringResource(R.string.properties_key_hint),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
        )
    }

    }
    if (part == 1) {
    androidx.compose.runtime.DisposableEffect(state, clip) {
        state.blendOpen = clip
        onDispose { if (state.blendOpen == clip) state.blendOpen = null }
    }
    SectionLabel(stringResource(R.string.properties_blend))
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (m in se.gendut.klipp.engine.BlendMode.entries) {
            SpringChip(m.label, fx.blend == m, { haptics.tick(); set(fx.copy(blend = m)) }, Modifier.testTag("blend:${m.name}"))
        }
    }
    if (fx.blend != se.gendut.klipp.engine.BlendMode.NORMAL) Text(
        stringResource(R.string.properties_blend_hint),
        color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
    )

    }
    if (part == 3) {
    SectionLabel(stringResource(R.string.properties_mask))
    val mask = fx.mask
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SpringChip(stringResource(R.string.properties_off), mask == null, { haptics.tick(); set(fx.copy(mask = null)) }, Modifier.testTag("mask:off"))
        SpringChip(stringResource(R.string.properties_mask_rect), mask?.shape == se.gendut.klipp.engine.LayerMask.RECT, {
            haptics.confirm(); set(fx.copy(mask = (mask ?: se.gendut.klipp.engine.LayerMask()).copy(shape = se.gendut.klipp.engine.LayerMask.RECT)))
        }, Modifier.testTag("mask:rect"))
        SpringChip(stringResource(R.string.properties_mask_ellipse), mask?.shape == se.gendut.klipp.engine.LayerMask.ELLIPSE, {
            haptics.confirm(); set(fx.copy(mask = (mask ?: se.gendut.klipp.engine.LayerMask()).copy(shape = se.gendut.klipp.engine.LayerMask.ELLIPSE)))
        }, Modifier.testTag("mask:ellipse"))
        if (mask != null) SpringChip(stringResource(R.string.properties_mask_invert), mask.invert, { haptics.tick(); set(fx.copy(mask = mask.copy(invert = !mask.invert))) }, Modifier.testTag("mask:invert"))
    }
    if (mask != null) MaskControls(gs, clip, state, fx, mask, ::set, ::live, ::done)
    }
}

/** The keyframe lane for a mask or crop rectangle [box] (keys in source time, shown in timeline time). */
private fun boxAnim(
    info: ColorClip, box: se.gendut.klipp.engine.LayerMask, tol: Double, state: EditorState, view: KfView,
    srcOf: (Float) -> Double?, keySrc: () -> Double?, put: (se.gendut.klipp.engine.LayerMask) -> Unit,
): AnimUi {
    val lo = info.srcIn
    val hi = info.srcIn + (info.end - info.start) * abs(info.speed)
    return AnimUi(
        "mask",
        box.keys.filter { it.t >= lo - tol && it.t <= hi + tol }.map { k ->
            UiKf(info.timelineAt(k.t), Math.round(k.t * 1e6), when (k.interp) {
                se.gendut.klipp.engine.MaskKey.HOLD -> "Hold"; se.gendut.klipp.engine.MaskKey.SMOOTH -> "AutoBezier"; else -> "Linear"
            })
        },
        info.start, info.end, { state.playhead },
        onToggle = { srcOf(state.playhead)?.let { put(box.toggleAnimation(it)) } },
        onKey = { keySrc()?.let { put(box.toggleKey(it, tol)) } },
        onJump = { t -> state.playing = false; state.playhead = t.coerceIn(info.start, lastFrame(info.start, info.end)) },
        onMove = { k, t ->
            val mk = box.keys.firstOrNull { Math.round(it.t * 1e6) == k.mt }
            val to = srcOf(t)
            if (mk != null && to != null) put(box.moveKey(mk, to, tol))
        },
        onInterp = { k ->
            box.keys.firstOrNull { Math.round(it.t * 1e6) == k.mt }?.let { mk ->
                val next = when (mk.interp) {
                    se.gendut.klipp.engine.MaskKey.LINEAR -> se.gendut.klipp.engine.MaskKey.SMOOTH
                    se.gendut.klipp.engine.MaskKey.SMOOTH -> se.gendut.klipp.engine.MaskKey.HOLD
                    else -> se.gendut.klipp.engine.MaskKey.LINEAR
                }
                put(box.setInterp(mk, next))
            }
        },
        view = view,
        onDelete = { k -> box.keys.firstOrNull { Math.round(it.t * 1e6) == k.mt }?.let { mk -> put(box.copy(keys = box.keys - mk)) } },
    )
}

/**
 * The two values a crop's or a mask's row in the clip sheet's graph shows, as their sliders pair them – in percent of
 * the picture: the crop's left and right or top and bottom edges, the mask's centre or size.
 */
internal enum class BoxPair(val key: String, val limits: ClosedFloatingPointRange<Double>) {
    CROP_LR("crop.lr", 0.0..100.0), CROP_TB("crop.tb", 0.0..100.0), MASK_XY("mask.xy", 0.0..100.0), MASK_WH("mask.wh", 2.0..150.0);

    fun read(cx: Float, cy: Float, w: Float, h: Float): List<Double> = when (this) {
        CROP_LR -> listOf(cx - w / 2f, 1f - cx - w / 2f)
        CROP_TB -> listOf(cy - h / 2f, 1f - cy - h / 2f)
        MASK_XY -> listOf(cx, cy)
        MASK_WH -> listOf(w, h)
    }.map { Math.round(it * 1e5) / 1e3 }

    /** Keyframe [k] with this pair set to [v] (percent; the other values kept, the crop's edges as its sliders keep them). */
    fun write(k: se.gendut.klipp.engine.MaskKey, v: List<Double>): se.gendut.klipp.engine.MaskKey {
        val a = (v.getOrNull(0) ?: return k).toFloat() / 100f
        val b = (v.getOrNull(1) ?: return k).toFloat() / 100f
        val m = se.gendut.klipp.engine.LayerMask(cx = k.cx, cy = k.cy, w = k.w, h = k.h)
        val n = when (this) {
            CROP_LR -> edgesStop(a, b, k.cx - k.w / 2f, 1f - k.cx - k.w / 2f).let { (l, r) -> m.withEdges(l, k.cy - k.h / 2f, r, 1f - k.cy - k.h / 2f) }
            CROP_TB -> edgesStop(a, b, k.cy - k.h / 2f, 1f - k.cy - k.h / 2f).let { (t, bb) -> m.withEdges(k.cx - k.w / 2f, t, 1f - k.cx - k.w / 2f, bb) }
            MASK_XY -> m.copy(cx = a.coerceIn(0f, 1f), cy = b.coerceIn(0f, 1f))
            MASK_WH -> m.copy(w = a.coerceIn(0.02f, 1.5f), h = b.coerceIn(0.02f, 1.5f))
        }
        // (set by hand: no longer the track's – it is animation now, as a slider's change makes it)
        return k.copy(cx = n.cx, cy = n.cy, w = n.w, h = n.h, tracked = false)
    }
}

/**
 * A crop's or a mask's keyframes as a row of the clip sheet's graph ([pair]: which two values): the keyframes in
 * source time shown in timeline time, their values, ease (linear, smooth, hold – no handles), add or remove at the
 * playhead, moved in time; [put] saves the box, [live] shows a dragged value before it is let go.
 */
private fun boxGraphAnim(
    pair: BoxPair, info: ColorClip, box: se.gendut.klipp.engine.LayerMask, state: EditorState, view: KfView,
    put: (se.gendut.klipp.engine.LayerMask) -> Unit, live: (se.gendut.klipp.engine.LayerMask) -> Unit,
    liveEnd: () -> Unit, liveDrop: () -> Unit,
): AnimUi {
    // half a frame in source time: this close counts as the same keyframe
    val tol = (FRAME / 2.0) * abs(info.speed).coerceAtLeast(1e-3)
    val lo = info.srcIn
    val hi = info.srcIn + (info.end - info.start) * abs(info.speed)
    fun mt(k: se.gendut.klipp.engine.MaskKey) = Math.round(k.t * 1e6)
    fun keyOf(k: UiKf) = box.keys.firstOrNull { mt(it) == k.mt }
    fun srcOf(t: Float): Double = info.srcAt(t)
    // (at the clip's last frame a keyframe at its end – after it was shortened – counts as there, as under the sliders)
    fun keySrc(): Double {
        val s = srcOf(state.playhead)
        if (state.playhead < lastFrame(info.start, info.end) - FRAME / 2) return s
        val endSrc = info.srcAt(info.end)
        return box.keys.firstOrNull { k -> abs(k.t - s) > tol && (k.t - s) * (endSrc - s) > 0 && abs(k.t - s) <= abs(endSrc - s) + tol }?.t ?: s
    }
    fun interpOf(i: Int) = when (i) { se.gendut.klipp.engine.MaskKey.HOLD -> "Hold"; se.gendut.klipp.engine.MaskKey.SMOOTH -> "Bezier"; else -> "Linear" }
    return AnimUi(
        pair.key,
        box.keys.filter { it.t >= lo - tol && it.t <= hi + tol }.map { k ->
            UiKf(info.timelineAt(k.t), mt(k), interpOf(k.interp), pair.read(k.cx, k.cy, k.w, k.h))
        },
        info.start, info.end, { state.playhead },
        onToggle = { put(box.toggleAnimation(srcOf(state.playhead))) },
        onKey = { put(box.toggleKey(keySrc(), tol)) },
        onJump = { t -> state.playing = false; state.playhead = t.coerceIn(info.start, lastFrame(info.start, info.end)) },
        onMove = { k, t -> keyOf(k)?.let { put(box.moveKey(it, srcOf(t), tol)) } },
        onInterp = { k ->
            keyOf(k)?.let { mk ->
                put(box.setInterp(mk, when (mk.interp) {
                    se.gendut.klipp.engine.MaskKey.LINEAR -> se.gendut.klipp.engine.MaskKey.SMOOTH
                    se.gendut.klipp.engine.MaskKey.SMOOTH -> se.gendut.klipp.engine.MaskKey.HOLD
                    else -> se.gendut.klipp.engine.MaskKey.LINEAR
                }))
            }
        },
        view = view, zoomBar = false,
        onEase = { k, e ->
            keyOf(k)?.let { mk ->
                put(box.setInterp(mk, when (e) {
                    se.gendut.klipp.engine.KfEase.EASY -> se.gendut.klipp.engine.MaskKey.SMOOTH
                    se.gendut.klipp.engine.KfEase.HOLD -> se.gendut.klipp.engine.MaskKey.HOLD
                    else -> se.gendut.klipp.engine.MaskKey.LINEAR
                }))
            }
        },
        onValue = { k, v -> keyOf(k)?.let { mk -> put(box.copy(keys = box.keys.map { if (it == mk) pair.write(it, v) else it })) } },
        onLive = { ks ->
            if (ks == null) liveEnd()
            // (only the dragged keyframe changes: the others keep theirs, a track's keyframes still the track's)
            else live(box.copy(keys = box.keys.map { m ->
                ks.firstOrNull { it.mt == mt(m) }?.takeIf { it.v != pair.read(m.cx, m.cy, m.w, m.h) }?.let { pair.write(m, it.v) } ?: m
            }))
        },
        onLiveDrop = liveDrop,
        format = { "%.0f %%".format(it) },
        onDelete = { k -> keyOf(k)?.let { mk -> put(box.copy(keys = box.keys - mk)) } },
        onEdits = { es -> put(box.edited(es, tol, ::srcOf, pair)) },
        onDeleteMany = { ks ->
            val rest = box.keys.filter { m -> ks.none { it.mt == mt(m) } }
            // (all of them gone: the box as it is at the playhead, not animated – as the last keyframe's diamond leaves it)
            put(if (rest.isEmpty()) box.at(srcOf(state.playhead)) else box.copy(keys = rest))
        },
        onEaseMany = { ks, e ->
            val to = when (e) {
                se.gendut.klipp.engine.KfEase.EASY -> se.gendut.klipp.engine.MaskKey.SMOOTH
                se.gendut.klipp.engine.KfEase.HOLD -> se.gendut.klipp.engine.MaskKey.HOLD
                else -> se.gendut.klipp.engine.MaskKey.LINEAR
            }
            put(box.copy(keys = box.keys.map { m -> if (ks.any { it.mt == mt(m) }) m.copy(interp = to) else m }))
        },
        unit = " %",
        // (as the box keeps them: a crop's edge stops at the one across from it)
        keep = { k, v -> keyOf(k)?.let { m -> pair.write(m, v).let { w -> pair.read(w.cx, w.cy, w.w, w.h) } } ?: v },
        reversed = info.reverse,
        limits = pair.limits,
        eases = listOf(se.gendut.klipp.engine.KfEase.LINEAR, se.gendut.klipp.engine.KfEase.EASY, se.gendut.klipp.engine.KfEase.HOLD),
        boxEase = true,
    )
}

/**
 * This box with several keyframes changed at once ([BoxPair]'s values written, then the moves): the moved ones taken
 * out before any lands, so none lands on one still to move; one that stays where a moved one lands is replaced (as
 * [se.gendut.klipp.engine.LayerMask.moveKey] replaces it). [srcOf]: timeline time → source time.
 */
internal fun se.gendut.klipp.engine.LayerMask.edited(es: List<KfEdit>, tol: Double, srcOf: (Float) -> Double, pair: BoxPair): se.gendut.klipp.engine.LayerMask {
    fun mt(k: se.gendut.klipp.engine.MaskKey) = Math.round(k.t * 1e6)
    val written = keys.map { m -> es.firstOrNull { it.mt == mt(m) }?.v?.let { pair.write(m, it) } ?: m }
    val moves = written.mapNotNull { m -> es.firstOrNull { it.mt == mt(m) }?.t?.let { t -> m to srcOf(t) } }
    if (moves.isEmpty()) return copy(keys = written)
    val landed = moves.map { (m, to) -> m.copy(t = to) }
    val gone = moves.map { it.first }.toSet()
    val rest = written.filter { m -> m !in gone && landed.none { abs(it.t - m.t) <= tol } }
    return copy(keys = (rest + landed).sortedBy { it.t })
}

private val FULL_FRAME = se.gendut.klipp.engine.LayerMask(w = 1f, h = 1f, feather = 0f)

/**
 * Two crop edges across from each other ([a], [b]; [oa], [ob] what they were) as they may be: together at most the
 * whole picture, the one that changed stopping at the other (the other isn't pushed); both changed: [b] gives way.
 */
internal fun edgesStop(a: Float, b: Float, oa: Float, ob: Float): Pair<Float, Float> {
    val ca = a.coerceIn(0f, 1f); val cb = b.coerceIn(0f, 1f)
    if (ca + cb <= 1f) return ca to cb
    // (unchanged: as the graph reads it back – rounded to a thousandth of a percent)
    val aMoved = abs(ca - oa) > 2e-5f; val bMoved = abs(cb - ob) > 2e-5f
    return if (aMoved && !bMoved) (1f - cb) to cb else ca to (1f - ca)
}

/** Keeps the crop only while it does something: the whole frame, unfeathered and without keyframes, is no crop. */
private fun cropOrNull(c: se.gendut.klipp.engine.LayerMask) = c.takeUnless { !it.animated && it.feather <= 0f && it.w >= 0.999f && it.h >= 0.999f }

/**
 * The crop as edges, each a fraction of the picture in from its side; two across from each other meet at most (the
 * whole picture cropped away). Past that the right or bottom one gives way – a caller that knows which edge moves stops
 * that one first ([edgesStop]).
 */
internal fun se.gendut.klipp.engine.LayerMask.withEdges(l: Float, t: Float, r: Float, b: Float): se.gendut.klipp.engine.LayerMask {
    val ll = l.coerceIn(0f, 1f); val tt = t.coerceIn(0f, 1f)
    val rr = r.coerceIn(0f, 1f - ll); val bb = b.coerceIn(0f, 1f - tt)
    return copy(cx = (ll + 1f - rr) / 2f, cy = (tt + 1f - bb) / 2f, w = 1f - rr - ll, h = 1f - bb - tt)
}

/** Crop: formats, the four edges, feather, keyframes, and scaling the crop up to fill the frame. Handles on the picture while open. */
@Composable
private fun CropSection(gs: GradeState, p: ClipProps, state: EditorState, backend: PropsBackend) {
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val clip = p.id
    val fx = (gs.shown(clip) ?: ClipGrade()).layer ?: se.gendut.klipp.engine.LayerFx()
    val crop = fx.crop ?: FULL_FRAME
    androidx.compose.runtime.DisposableEffect(clip) { state.cropEdit = clip; onDispose { state.cropEdit = null } }
    fun set(c: se.gendut.klipp.engine.LayerMask?) = gs.set(clip, gs.of(clip).copy(layer = gs.withoutHalfTrack(clip, fx.copy(crop = c?.let(::cropOrNull))).takeUnless { it.isNone }))
    fun live(c: se.gendut.klipp.engine.LayerMask) = gs.setLive(clip, gs.of(clip).copy(layer = fx.copy(crop = c)))
    fun done() { scope.launch { gs.endLive() } }
    val info = remember(clip, gs.clipInfo, state.clips.firstOrNull { it.id == clip }) { gs.clipInfo?.invoke(clip) }
    fun srcOf(t: Float): Double? = info?.srcAt(t)
    val tol = (FRAME / 2.0) * abs(info?.speed ?: 1.0).coerceAtLeast(1e-3)
    val cur by remember(crop, info) { androidx.compose.runtime.derivedStateOf { if (crop.animated) crop.at(srcOf(state.playhead)) else crop } }
    fun keySrc(): Double? = srcOf(state.playhead)
    fun edges() = cur.let { c -> floatArrayOf(c.cx - c.w / 2f, c.cy - c.h / 2f, 1f - c.cx - c.w / 2f, 1f - c.cy - c.h / 2f) }
    fun edit(l: Float? = null, t: Float? = null, r: Float? = null, b: Float? = null): se.gendut.klipp.engine.LayerMask {
        val (l0, t0, r0, b0) = edges()
        // (the edge that moves stops at the one across from it – that one isn't pushed)
        return crop.withValues(cur.withEdges(l?.coerceAtMost(1f - r0) ?: l0, t?.coerceAtMost(1f - b0) ?: t0,
            r?.coerceAtMost(1f - l0) ?: r0, b?.coerceAtMost(1f - t0) ?: b0), keySrc(), tol)
    }
    val view = remember(clip) { KfView() }
    val anim = info?.let { boxAnim(it, crop, tol, state, view, ::srcOf, ::keySrc) { m -> set(m) } }
    fun pct(v: Float) = "%.0f %%".format(v * 100)
    // the crop is in the clip's own picture (fractions of it), so a format's shape is the picture's, not the project's
    // (F122: a 4:3 clip in a 16:9 project got 0.75:1 for 1:1); a clip of another shape is fitted inside the frame
    val aspect = rememberPictureAspect(info?.uri)
    val frame = aspect ?: (p.seqW.toFloat() / p.seqH.toFloat().coerceAtLeast(1f))
    PanelCard(Modifier.padding(top = 10.dp), title = stringResource(R.string.properties_crop_format), trailing = {
        SpringChip(stringResource(R.string.properties_reset), false, { haptics.confirm(); set(null) }, Modifier.testTag("crop:reset"))
    }) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((label, a) in listOf("16:9" to 16f / 9f, "9:16" to 9f / 16f, "1:1" to 1f, "4:5" to 4f / 5f)) {
                val (w, h) = cropFormat(a, frame)
                SpringChip(label, abs(cur.w - w) < 0.002f && abs(cur.h - h) < 0.002f && fx.crop != null, {
                    haptics.confirm(); set(crop.withValues(cur.copy(cx = 0.5f, cy = 0.5f, w = w, h = h), keySrc(), tol))
                }, Modifier.weight(1f).testTag("crop:$label"), tight = true)
            }
        }
    }
    PanelCard(Modifier.padding(top = 10.dp), title = stringResource(R.string.properties_crop_edges)) {
        // (in pairs; keyed, one above the other – the ◀ ◆ ▶ and the lane under Bottom need the width)
        SliderPair(stack = crop.animated, {
            PropSlider(stringResource(R.string.properties_crop_left), cur.cx - cur.w / 2f, 0f, 1f, 0f, ::pct, "cropL", anim = anim, lane = false,
                stop = 1f - edges()[2], onLive = { live(edit(l = it)) }, onCancel = { gs.dropLive(clip) }) { set(edit(l = it)); done() }
        }, {
            PropSlider(stringResource(R.string.properties_crop_right), 1f - cur.cx - cur.w / 2f, 0f, 1f, 0f, ::pct, "cropR", anim = anim, lane = false,
                stop = 1f - edges()[0], onLive = { live(edit(r = it)) }, onCancel = { gs.dropLive(clip) }) { set(edit(r = it)); done() }
        })
        SliderPair(stack = crop.animated, {
            PropSlider(stringResource(R.string.properties_crop_top), cur.cy - cur.h / 2f, 0f, 1f, 0f, ::pct, "cropT", anim = anim, lane = false,
                stop = 1f - edges()[3], onLive = { live(edit(t = it)) }, onCancel = { gs.dropLive(clip) }) { set(edit(t = it)); done() }
        }, {
            PropSlider(stringResource(R.string.properties_crop_bottom), 1f - cur.cy - cur.h / 2f, 0f, 1f, 0f, ::pct, "cropB", anim = anim,
                stop = 1f - edges()[1], onLive = { live(edit(b = it)) }, onCancel = { gs.dropLive(clip) }) { set(edit(b = it)); done() }
        })
        PropSlider(stringResource(R.string.properties_mask_feather), crop.feather, 0f, 0.5f, 0f, ::pct, "cropFeather", lane = false,
            onLive = { live(crop.copy(feather = it)) }, onCancel = { gs.dropLive(clip) }) { set(crop.copy(feather = it)); done() }
    }
    if (fx.crop != null) PillButton(stringResource(R.string.properties_crop_fill), {
        haptics.confirm()
        val (x, y, k) = cropFill(cur, p.seqW, p.seqH, aspect)
        backend.setProps(p.id, x = x, y = y, scale = 100f * k)
    }, Modifier.padding(horizontal = 16.dp, vertical = 10.dp).testTag("crop:fill"), icon = Ic.Center)
}

/** The clip's picture shape (width / height, as shown) for [uri]; null until known, or for a file without one. */
@Composable
internal fun rememberPictureAspect(uri: android.net.Uri?): Float? {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val aspect by androidx.compose.runtime.produceState<Float?>(null, uri) {
        value = uri?.let { u -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { StabService.aspectOf(ctx, u) } }
    }
    return aspect
}

/** The largest crop of shape [a] (width / height) in a picture of shape [picture], as fractions of the picture. */
internal fun cropFormat(a: Float, picture: Float): Pair<Float, Float> {
    val ratio = a / picture
    return if (ratio >= 1f) 1f to 1f / ratio else ratio to 1f
}

/**
 * "Fill": the position (px) and scale factor that make crop [c] fill the [w]×[h] frame, centered. The picture of
 * [aspect] is fitted inside the frame first (bars beside or above it, as playback draws it – null: it fills the frame),
 * so the crop's size and offset are in that fitted picture (F123: a portrait clip in a landscape project kept its bars,
 * and a crop off-center was centered by the frame's size, not the picture's).
 */
internal fun cropFill(c: se.gendut.klipp.engine.LayerMask, w: Int, h: Int, aspect: Float?): Triple<Float, Float, Float> {
    val (fw, fh) = se.gendut.klipp.engine.fitIn(aspect, w, h)
    val k = maxOf(w / (c.w.coerceAtLeast(0.02f) * fw), h / (c.h.coerceAtLeast(0.02f) * fh))
    return Triple(w * 0.5f + (0.5f - c.cx) * fw * k, h * 0.5f + (0.5f - c.cy) * fh * k, k)
}

/** The crop's corners and edges on the picture: drag a handle, or inside the crop to move it. */
@Composable
fun CropOverlay(state: EditorState, gs: GradeState, modifier: Modifier = Modifier) {
    val id = state.cropEdit ?: return
    val controller = state.props as? se.gendut.klipp.engine.ProjectController ?: return
    controller.revision
    val snap = controller.snapshot.sequence?.video?.firstNotNullOfOrNull { t -> t.clips.firstOrNull { it.id == id } } ?: return
    val seqW = controller.snapshot.sequence?.width ?: return
    val seqH = controller.snapshot.sequence?.height ?: return
    val haptics = rememberHaptics()
    val info = remember(id, gs.clipInfo, state.clips.firstOrNull { it.id == id }) { gs.clipInfo?.invoke(id) }
    // the clip's picture shape: a clip of another shape than the sequence is fitted inside the frame (bars), and the
    // outline and handles must lie where its picture is
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val aspect by androidx.compose.runtime.produceState<Float?>(null, info?.uri) {
        value = info?.uri?.let { u -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { StabService.aspectOf(ctx, u) } }
    }
    fun box(): se.gendut.klipp.engine.LayerMask {
        val c = gs.shown(id)?.layer?.crop ?: FULL_FRAME
        return if (c.animated) c.at(info?.srcAt(state.playhead)) else c
    }
    val placed = { snap.at(state.playhead.toDouble()) }
    Box(modifier.fillMaxSize().testTag("cropOverlay").pointerInput(id) {
        awaitEachGesture {
            val down = awaitFirstDown()
            val w = size.width.toFloat(); val h = size.height.toFloat()
            val start = box()
            val c0 = placed()
            val l = start.cx - start.w / 2f; val r = start.cx + start.w / 2f; val t = start.cy - start.h / 2f; val b = start.cy + start.h / 2f
            // handles: which edges each one moves (-1 left/top, 1 right/bottom, 0 none)
            val handles = listOf(Triple(l, t, -1 to -1), Triple(r, t, 1 to -1), Triple(r, b, 1 to 1), Triple(l, b, -1 to 1),
                Triple(l, start.cy, -1 to 0), Triple(r, start.cy, 1 to 0), Triple(start.cx, t, 0 to -1), Triple(start.cx, b, 0 to 1))
            fun screen(u: Float, v: Float) = c0.toFrame(u, v, seqW, seqH, aspect).let { Offset(it[0] * w, it[1] * h) }
            val hit = handles.minByOrNull { (screen(it.first, it.second) - down.position).getDistance() }?.takeIf { (screen(it.first, it.second) - down.position).getDistance() < 44.dp.toPx() }
            val p0 = c0.fromFrame(down.position.x / w, down.position.y / h, seqW, seqH, aspect)
            val inside = p0[0] in l..r && p0[1] in t..b
            if (hit == null && !inside) return@awaitEachGesture
            down.consume()
            haptics.tick()
            val g0 = gs.of(id)
            val fx0 = g0.layer ?: se.gendut.klipp.engine.LayerFx()
            val all = fx0.crop ?: FULL_FRAME
            val tol = (FRAME / 2.0) * abs(info?.speed ?: 1.0).coerceAtLeast(1e-3)
            var result = all
            // (the system took the gesture, or the overlay went away under the finger: nothing saved, the saved crop shows)
            try { while (true) {
                val ev = awaitPointerEvent()
                if (ev.isSystemCancel()) { gs.dropLive(id); return@awaitEachGesture }
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                if (!c.pressed) break
                val q = c0.fromFrame(c.position.x / w, c.position.y / h, seqW, seqH, aspect)
                var nl = l; var nt = t; var nr = 1f - r; var nb = 1f - b
                if (hit != null) {
                    val (ex, ey) = hit.third
                    // (a handle's edge stops at the one across from it – that one isn't pushed)
                    if (ex < 0) nl = q[0].coerceAtMost(1f - nr); if (ex > 0) nr = (1f - q[0]).coerceAtMost(1f - nl)
                    if (ey < 0) nt = q[1].coerceAtMost(1f - nb); if (ey > 0) nb = (1f - q[1]).coerceAtMost(1f - nt)
                } else {
                    val dx = (q[0] - p0[0]).coerceIn(-l, 1f - r); val dy = (q[1] - p0[1]).coerceIn(-t, 1f - b)
                    nl = l + dx; nr = 1f - r - dx; nt = t + dy; nb = 1f - b - dy
                }
                result = all.withValues(start.withEdges(nl, nt, nr, nb), info?.srcAt(state.playhead), tol)
                gs.setLive(id, g0.copy(layer = fx0.copy(crop = result)))
                c.consume()
            } } catch (e: kotlinx.coroutines.CancellationException) { gs.dropLive(id); throw e }
            haptics.confirm()
            gs.set(id, g0.copy(layer = fx0.copy(crop = cropOrNull(result)).takeUnless { it.isNone }))
            scope0(gs)
        }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            val c = box(); val pl = placed()
            fun pt(u: Float, v: Float) = pl.toFrame(u, v, seqW, seqH, aspect).let { Offset(it[0] * size.width, it[1] * size.height) }
            val l = c.cx - c.w / 2f; val r = c.cx + c.w / 2f; val t = c.cy - c.h / 2f; val b = c.cy + c.h / 2f
            val path = androidx.compose.ui.graphics.Path().apply { pt(l, t).let { moveTo(it.x, it.y) }; pt(r, t).let { lineTo(it.x, it.y) }; pt(r, b).let { lineTo(it.x, it.y) }; pt(l, b).let { lineTo(it.x, it.y) }; close() }
            drawPath(path, Color.Black.copy(alpha = 0.5f), style = androidx.compose.ui.graphics.drawscope.Stroke(3.5.dp.toPx()))
            drawPath(path, K.Primary, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            for ((u, v) in listOf(l to t, r to t, r to b, l to b, l to c.cy, r to c.cy, c.cx to t, c.cx to b)) {
                drawCircle(Color.Black.copy(alpha = 0.5f), 8.dp.toPx(), pt(u, v))
                drawCircle(K.PrimarySoft, 6.5.dp.toPx(), pt(u, v))
            }
        }
    }
}

private fun scope0(gs: GradeState) { kotlinx.coroutines.MainScope().launch { gs.endLive() } }

/** A mask's outline in the clip's own frame (fractions, y down): the rectangle's corners, or points around the ellipse. */
internal fun maskOutline(m: se.gendut.klipp.engine.LayerMask, steps: Int = 72): List<Pair<Float, Float>> {
    val hw = m.w / 2f; val hh = m.h / 2f
    return if (m.shape == se.gendut.klipp.engine.LayerMask.ELLIPSE) List(steps) { i ->
        val a = 2.0 * Math.PI * i / steps
        (m.cx + hw * kotlin.math.cos(a).toFloat()) to (m.cy + hh * kotlin.math.sin(a).toFloat())
    } else listOf(m.cx - hw to m.cy - hh, m.cx + hw to m.cy - hh, m.cx + hw to m.cy + hh, m.cx - hw to m.cy + hh)
}

/**
 * A mask moved by its handles: [ex], [ey] which edges a handle moves (−1 left/top, 1 right/bottom, 0 none) to the point
 * [u], [v] (clip frame); without a handle ([ex] = [ey] = 0) the whole shape moves by [du], [dv]. The opposite edge stays;
 * never smaller than 2 % of the frame.
 */
internal fun maskDragged(m: se.gendut.klipp.engine.LayerMask, ex: Int, ey: Int, u: Float, v: Float, du: Float, dv: Float): se.gendut.klipp.engine.LayerMask {
    if (ex == 0 && ey == 0) return m.copy(cx = m.cx + du, cy = m.cy + dv)
    var l = m.cx - m.w / 2f; var r = m.cx + m.w / 2f; var t = m.cy - m.h / 2f; var b = m.cy + m.h / 2f
    val min = 0.02f
    if (ex < 0) l = minOf(u, r - min); if (ex > 0) r = maxOf(u, l + min)
    if (ey < 0) t = minOf(v, b - min); if (ey > 0) b = maxOf(v, t + min)
    return m.copy(cx = (l + r) / 2f, cy = (t + b) / 2f, w = r - l, h = b - t)
}

/**
 * The mask on the picture while it is edited (Properties › Mask): its outline (and the feather's, dashed) and handles at
 * the corners and edges of its box. A handle resizes, a drag inside moves it – the clip itself never moves here (a drag
 * outside the mask does nothing). Keyframed or tracked: the change is a keyframe at the playhead, the rest stay; one
 * undo step per drag.
 */
@Composable
fun MaskOverlay(state: EditorState, gs: GradeState, modifier: Modifier = Modifier) {
    val id = state.maskEdit ?: return
    val controller = state.props as? se.gendut.klipp.engine.ProjectController ?: return
    controller.revision
    val snap = controller.snapshot.sequence?.video?.firstNotNullOfOrNull { t -> t.clips.firstOrNull { it.id == id } } ?: return
    val seqW = controller.snapshot.sequence?.width ?: return
    val seqH = controller.snapshot.sequence?.height ?: return
    val haptics = rememberHaptics()
    val info = remember(id, gs.clipInfo, state.clips.firstOrNull { it.id == id }) { gs.clipInfo?.invoke(id) }
    // the clip's picture shape: a clip of another shape than the sequence is fitted inside the frame (bars), and the
    // outline and handles must lie where its picture is
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val aspect by androidx.compose.runtime.produceState<Float?>(null, info?.uri) {
        value = info?.uri?.let { u -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { StabService.aspectOf(ctx, u) } }
    }
    fun shown(): se.gendut.klipp.engine.LayerMask? {
        val m = gs.shown(id)?.layer?.mask ?: return null
        return if (m.animated) m.at(info?.srcAt(state.playhead)) else m
    }
    val placed = { snap.at(state.playhead.toDouble()) }
    val tracking = MaskTrackService.target == id
    Box(modifier.fillMaxSize().testTag("maskOverlay").pointerInput(id, tracking) {
        if (tracking) return@pointerInput
        awaitEachGesture {
            val down = awaitFirstDown()
            // (every touch is the mask's while it is edited: the clip doesn't move under it)
            down.consume()
            val start = shown() ?: return@awaitEachGesture
            val w = size.width.toFloat(); val h = size.height.toFloat()
            val c0 = placed()
            val l = start.cx - start.w / 2f; val r = start.cx + start.w / 2f; val t = start.cy - start.h / 2f; val b = start.cy + start.h / 2f
            val handles = listOf(Triple(l, t, -1 to -1), Triple(r, t, 1 to -1), Triple(r, b, 1 to 1), Triple(l, b, -1 to 1),
                Triple(l, start.cy, -1 to 0), Triple(r, start.cy, 1 to 0), Triple(start.cx, t, 0 to -1), Triple(start.cx, b, 0 to 1))
            fun screen(u: Float, v: Float) = c0.toFrame(u, v, seqW, seqH, aspect).let { Offset(it[0] * w, it[1] * h) }
            // the nearest handle within reach – unless the shape's center is nearer (a small mask on a small picture:
            // its middle lies within reach of the handles, and a drag there is meant to move it)
            val toCenter = (screen(start.cx, start.cy) - down.position).getDistance()
            val hit = handles.minByOrNull { (screen(it.first, it.second) - down.position).getDistance() }
                ?.takeIf { (screen(it.first, it.second) - down.position).getDistance().let { d -> d < 36.dp.toPx() && d < toCenter } }
            val p0 = c0.fromFrame(down.position.x / w, down.position.y / h, seqW, seqH, aspect)
            val inside = if (start.shape == se.gendut.klipp.engine.LayerMask.ELLIPSE) {
                val dx = (p0[0] - start.cx) / (start.w / 2f).coerceAtLeast(1e-4f); val dy = (p0[1] - start.cy) / (start.h / 2f).coerceAtLeast(1e-4f)
                dx * dx + dy * dy <= 1f
            } else p0[0] in l..r && p0[1] in t..b
            if (hit == null && !inside) return@awaitEachGesture
            haptics.tick()
            val g0 = gs.of(id)
            val fx0 = g0.layer ?: se.gendut.klipp.engine.LayerFx()
            val all = fx0.mask ?: return@awaitEachGesture
            val tol = (FRAME / 2.0) * abs(info?.speed ?: 1.0).coerceAtLeast(1e-3)
            val key = info?.srcAt(state.playhead)
            var result = all
            var moved = false
            // (called off as the crop's, see CropOverlay – and by a tracking that starts under the finger: only a drag's
            // own live mask goes)
            fun drop() { if (moved) gs.dropLive(id) }
            try { while (true) {
                val ev = awaitPointerEvent()
                if (ev.isSystemCancel()) { drop(); return@awaitEachGesture }
                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                if (!c.pressed) break
                val q = c0.fromFrame(c.position.x / w, c.position.y / h, seqW, seqH, aspect)
                val (ex, ey) = hit?.third ?: (0 to 0)
                result = all.withValues(maskDragged(start, ex, ey, q[0], q[1], q[0] - p0[0], q[1] - p0[1]), key, tol)
                gs.setLive(id, g0.copy(layer = fx0.copy(mask = result)))
                moved = true
                c.consume()
            } } catch (e: kotlinx.coroutines.CancellationException) { drop(); throw e }
            if (!moved) return@awaitEachGesture
            haptics.confirm()
            gs.set(id, g0.copy(layer = fx0.copy(mask = result)))
            scope0(gs)
        }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            val m = shown() ?: return@Canvas
            val pl = placed()
            fun pt(u: Float, v: Float) = pl.toFrame(u, v, seqW, seqH, aspect).let { Offset(it[0] * size.width, it[1] * size.height) }
            fun path(mm: se.gendut.klipp.engine.LayerMask) = androidx.compose.ui.graphics.Path().apply {
                maskOutline(mm).forEachIndexed { i, (u, v) -> pt(u, v).let { if (i == 0) moveTo(it.x, it.y) else lineTo(it.x, it.y) } }
                close()
            }
            // the feather's band, dashed: where the mask starts to fade and where it has faded out (the shader's distances)
            if (m.feather > 0.005f) {
                val dash = androidx.compose.ui.graphics.drawscope.Stroke(1.dp.toPx(), pathEffect = androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(10f, 8f)))
                val (inner, outer) = m.featherBounds(aspect ?: (seqW / seqH.toFloat()))
                drawPath(path(outer), Color.White.copy(alpha = 0.55f), style = dash)
                drawPath(path(inner), Color.White.copy(alpha = 0.55f), style = dash)
            }
            val outline = path(m)
            drawPath(outline, Color.Black.copy(alpha = 0.5f), style = androidx.compose.ui.graphics.drawscope.Stroke(3.5.dp.toPx()))
            drawPath(outline, K.Primary, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            if (!tracking) {
                val l = m.cx - m.w / 2f; val r = m.cx + m.w / 2f; val t = m.cy - m.h / 2f; val b = m.cy + m.h / 2f
                for ((u, v) in listOf(l to t, r to t, r to b, l to b, l to m.cy, r to m.cy, m.cx to t, m.cx to b)) {
                    drawCircle(Color.Black.copy(alpha = 0.5f), 8.dp.toPx(), pt(u, v))
                    drawCircle(K.PrimarySoft, 6.5.dp.toPx(), pt(u, v))
                }
                drawCircle(Color.Black.copy(alpha = 0.5f), 4.dp.toPx(), pt(m.cx, m.cy))
                drawCircle(Color.White, 3.dp.toPx(), pt(m.cx, m.cy))
            }
        }
    }
}

/**
 * The mask's position and size, with keyframes (stopwatch, lane, ◀ ◆ ▶ – in source time, so they follow the clip) and
 * tracking: the mask follows an object and the track becomes keyframes. Animated: the sliders show and change the
 * values at the playhead (a keyframe there).
 */
@Composable
private fun MaskControls(
    gs: GradeState, clip: Long, state: EditorState, fx: se.gendut.klipp.engine.LayerFx, mask: se.gendut.klipp.engine.LayerMask,
    set: (se.gendut.klipp.engine.LayerFx) -> Unit, live: (se.gendut.klipp.engine.LayerFx) -> Unit, done: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val haptics = rememberHaptics()
    // its outline and handles on the picture while the mask is shown here (see MaskOverlay)
    androidx.compose.runtime.DisposableEffect(clip) { state.maskEdit = clip; onDispose { state.maskEdit = null } }
    // the clip's placement (timeline ↔ source time); re-read when the timeline changes (trim, move)
    val info = remember(clip, gs.clipInfo, state.clips.firstOrNull { it.id == clip }) { gs.clipInfo?.invoke(clip) }
    fun srcOf(t: Float): Double? = info?.srcAt(t)
    // half a frame in source time: this close counts as the same keyframe
    val tol = (FRAME / 2.0) * abs(info?.speed ?: 1.0).coerceAtLeast(1e-3)
    // the values at the playhead (only when they actually change – not every frame while the mask stands still)
    val cur by remember(mask, info) { androidx.compose.runtime.derivedStateOf { if (mask.animated) mask.at(srcOf(state.playhead)) else mask } }
    /**
     * The source time of the keyframe "at the playhead": at the clip's last frame a keyframe at its end (after it was
     * shortened) counts as there – the jump to it stops on the last frame ([lastFrame]).
     */
    fun keySrc(): Double? {
        val s = srcOf(state.playhead) ?: return null
        val i = info ?: return s
        if (state.playhead < lastFrame(i.start, i.end) - FRAME / 2) return s
        val endSrc = i.srcAt(i.end)
        return mask.keys.firstOrNull { k -> abs(k.t - s) > tol && (k.t - s) * (endSrc - s) > 0 && abs(k.t - s) <= abs(endSrc - s) + tol }?.t ?: s
    }
    fun edit(f: (se.gendut.klipp.engine.LayerMask) -> se.gendut.klipp.engine.LayerMask): se.gendut.klipp.engine.LayerFx =
        fx.copy(mask = mask.withValues(f(cur), keySrc(), tol))
    val maskView = remember(clip) { KfView() }
    val anim = info?.let { boxAnim(it, mask, tol, state, maskView, ::srcOf, ::keySrc) { m -> set(fx.copy(mask = m)) } }
    fun pct(v: Float) = "%.0f %%".format(v * 100)
    // (in pairs; keyed, one above the other – the ◀ ◆ ▶ and the lane under Height need the width)
    SliderPair(stack = mask.animated, {
        PropSlider(stringResource(R.string.properties_mask_center_x), cur.cx, 0f, 1f, 0.5f, ::pct, "maskX", anim = anim, lane = false,
            onLive = { v -> live(edit { it.copy(cx = v) }) }, onCancel = { gs.dropLive(clip) }) { v -> set(edit { it.copy(cx = v) }); done() }
    }, {
        PropSlider(stringResource(R.string.properties_mask_center_y), cur.cy, 0f, 1f, 0.5f, ::pct, "maskY", anim = anim, lane = false,
            onLive = { v -> live(edit { it.copy(cy = v) }) }, onCancel = { gs.dropLive(clip) }) { v -> set(edit { it.copy(cy = v) }); done() }
    })
    SliderPair(stack = mask.animated, {
        PropSlider(stringResource(R.string.properties_mask_width), cur.w, 0.02f, 1.5f, 0.6f, ::pct, "maskW", anim = anim, lane = false,
            onLive = { v -> live(edit { it.copy(w = v) }) }, onCancel = { gs.dropLive(clip) }) { v -> set(edit { it.copy(w = v) }); done() }
    }, {
        PropSlider(stringResource(R.string.properties_mask_height), cur.h, 0.02f, 1.5f, 0.6f, ::pct, "maskH", anim = anim,
            onLive = { v -> live(edit { it.copy(h = v) }) }, onCancel = { gs.dropLive(clip) }) { v -> set(edit { it.copy(h = v) }); done() }
    })
    PropSlider(stringResource(R.string.properties_mask_feather), mask.feather, 0f, 0.5f, 0.03f, ::pct, "maskFeather",
        onLive = { v -> live(fx.copy(mask = mask.copy(feather = v))) }, onCancel = { gs.dropLive(clip) }) { set(fx.copy(mask = mask.copy(feather = it))); done() }
    // tracking: the mask follows an object through the clip (from the frame at the playhead, in both directions) → keyframes
    if (info != null && info.hold == null && info.uri != null) {
        val session = gs.session
        val busy = MaskTrackService.target == clip
        val progress = MaskTrackService.progress
        if (!busy) TrackDensityRow()
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (busy) {
                PillButton(stringResource(R.string.properties_cancel), MaskTrackService.cancelAction(), Modifier.testTag("mask:trackCancel"), icon = Ic.Close, filled = false)
            } else {
                PillButton(stringResource(if (mask.animated) R.string.properties_track_again else if (se.gendut.klipp.engine.WindowTracker.faces) R.string.colortools_track_face else R.string.properties_track_object), {
                    if (session != gs.session || MaskTrackService.target == clip ||
                        gs.clipInfo?.invoke(clip) != info || gs.shown(clip)?.layer?.mask != mask
                    ) return@PillButton
                    MaskTrackService.start(ctx, gs, info, state.playhead) { t -> state.playing = false; state.playhead = t }
                }, Modifier.testTag("mask:track"), icon = if (se.gendut.klipp.engine.WindowTracker.faces) Ic.Face else Ic.Target)
                if (mask.animated) PillButton(stringResource(R.string.properties_clear_keyframes), {
                    haptics.confirm(); srcOf(state.playhead)?.let { set(fx.copy(mask = mask.at(it))) }
                }, Modifier.testTag("mask:keysClear"), icon = Ic.Delete, filled = false)
            }
        }
        if (busy && progress != null) {
            androidx.compose.material3.LinearProgressIndicator(progress = { progress }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), color = K.Primary)
            Text(stringResource(R.string.properties_tracking_progress, progress * 100), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp))
        }
        val msg = MaskTrackService.message?.takeIf { !busy && MaskTrackService.lastClip == clip && (mask.animated || !MaskTrackService.done) }
        Text(
            msg ?: stringResource(R.string.properties_track_hint),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("mask:trackMsg"),
        )
    }
}

@Composable
private fun FadeRow(label: String, tag: String, current: Float?, set: (Float?) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.width(32.dp))
        SpringChip(stringResource(R.string.properties_off), current == null, { set(null) }, Modifier.weight(1f), selectedColor = K.SurfaceHighest, selectedText = K.OnSurface, tight = true)
        // 3 and 5 s too (a slow fade at the end of a film)
        for (s in listOf(0.5f, 1f, 2f, 3f, 5f)) {
            val on = current != null && abs(current - s) < 0.03f
            SpringChip(if (s < 1f) stringResource(R.string.properties_fade_half) else "${s.roundToInt()} s", on, { set(s) }, Modifier.weight(1f).testTag("fade$tag$s"), tight = true)
        }
    }
}

/**
 * Direct manipulation in the program monitor: one finger moves, two fingers pinch (scale) and rotate.
 * A tick when passing the center, 100 % and right angles; a title snaps its text to the middle of the picture
 * (across, up and down – a lime line shows it). The engine gets the values when the fingers lift.
 */
@Composable
fun MotionOverlay(state: EditorState, modifier: Modifier = Modifier) {
    val backend = state.props ?: return
    val id = state.selected ?: return
    val pState = remember(id, backend) { androidx.compose.runtime.derivedStateOf { backend.props(id) } }
    val p = pState.value ?: return
    if (p.isAudio) return
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    val w = p.seqW.toFloat()
    val h = p.seqH.toFloat()
    var x by remember(id) { mutableFloatStateOf(p.x ?: w / 2) }
    var y by remember(id) { mutableFloatStateOf(p.y ?: h / 2) }
    var k by remember(id) { mutableFloatStateOf(p.scale) }
    var r by remember(id) { mutableFloatStateOf(p.rotation) }
    var active by remember { mutableStateOf(false) }
    val glow = remember { Animatable(0f) }
    LaunchedEffect(p) {
        if (!active) { x = p.x ?: w / 2; y = p.y ?: h / 2; k = p.scale; r = p.rotation }
    }
    val pNow by rememberUpdatedState(p)
    // a title's own snapshot (its text and look) for the box around the text; follows the engine's revision
    val controller = backend as? se.gendut.klipp.engine.ProjectController
    val titleSnap = if (!p.isTitle) null else controller?.let { c ->
        c.revision
        se.gendut.klipp.engine.TitleFollow.revision
        c.snapshot.sequence?.video?.firstNotNullOfOrNull { tr -> tr.clips.firstOrNull { it.id == id && it.text != null } }
    }
    val titleNow by rememberUpdatedState(titleSnap)
    // a video clip's picture size (as shown), for the soft stop at the frame's edge (EdgeStop); not for a cropped one,
    // whose visible part is smaller than its picture
    val picture by androidx.compose.runtime.produceState<Pair<Int, Int>?>(null, id, controller) {
        value = if (p.isTitle) null else controller?.clipPictureSize(id)
    }
    val cropped = LocalGradeState.current?.shown(id)?.layer?.crop != null
    val pictureNow by rememberUpdatedState(picture.takeUnless { cropped })
    // a title held at the middle of the picture (across / up and down): drawn as a lime line
    var midX by remember { mutableStateOf(false) }
    var midY by remember { mutableStateOf(false) }
    BoxWithConstraints(modifier.fillMaxSize().testTag("motion")) {
        val s = constraints.maxWidth / w // screen pixels per sequence pixel
        Box(
            Modifier.fillMaxSize().pointerInput(id, s, w, h) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    active = true
                    scope.launch { glow.animateTo(1f, Springs.pop()) }
                    var rawX = x; var rawY = y; var rawK = k; var rawR = r
                    // the drag called off (the system took the gesture, the overlay went away): nothing is saved and the
                    // clip lies where it did – the next drag would else have started from, and saved, the dragged place
                    val p0 = pNow; val before = state.live?.takeIf { it.id == id }
                    val x0 = x; val y0 = y; val k0 = k; val r0 = r
                    fun callOff() {
                        val now = pNow
                        if (now == p0) { x = x0; y = y0; k = k0; r = r0 }
                        else { x = now.x ?: w / 2; y = now.y ?: h / 2; k = now.scale; r = now.rotation }
                        active = false; midX = false; midY = false
                        scope.launch { glow.animateTo(0f, Springs.settle()) }
                        state.backToLive(id, before)
                    }
                    var edgeHeld = false
                    val slack = 40.dp.toPx() / s
                    // (a picture already out past the frame's edge follows the finger at once, see EdgeStop.start)
                    pictureNow?.let { (pw, ph) ->
                        val (sx0, sy0) = EdgeStop.start(x, y, r, w, h, EdgeStop.limits(pw, ph, k, r, w, h), slack)
                        rawX = sx0; rawY = sy0
                    }
                    var snapX = rawX > w / 2; var snapY = rawY > h / 2; var snapK = rawK > 100f; var snapR = kotlin.math.floor(rawR / 90f).roundToInt()
                    // a title: where its text's middle lies from its position (the text box's center, as drawn now)
                    val textMid = if (!pNow.isTitle) null else (titleNow?.let { c ->
                        se.gendut.klipp.engine.titleBoxQuad(c.copy(x = x.toDouble(), y = y.toDouble(), scale = k.toDouble(), rotation = r.toDouble(), kf = emptyMap()),
                            state.playhead.toDouble().coerceIn(c.start, c.end - 1e-3), w.toInt(), h.toInt())
                    }?.let { q -> Offset((q[0] + q[2] + q[4] + q[6]) / 4f * w - x, (q[1] + q[3] + q[5] + q[7]) / 4f * h - y) } ?: Offset.Zero)
                    val near = 12.dp.toPx() / s
                    // if the gesture is canceled (clip changes, view goes away) the overlay must not get stuck as active
                    try { while (true) {
                        val ev = awaitPointerEvent()
                        if (ev.isSystemCancel()) { callOff(); return@awaitEachGesture }
                        val pressed = ev.changes.filter { it.pressed }
                        if (pressed.isEmpty()) break
                        val moving = ev.changes.filter { it.pressed && it.previousPressed }
                        if (moving.isNotEmpty()) {
                            // movement of the centroid = pan
                            val pan = moving.fold(Offset.Zero) { acc, c -> acc + c.positionChange() } / moving.size.toFloat()
                            rawX += pan.x / s; rawY += pan.y / s
                            if (moving.size >= 2) {
                                val a = moving[0]; val b = moving[1]
                                val d1 = hypot(a.position.x - b.position.x, a.position.y - b.position.y)
                                val d0 = hypot(a.previousPosition.x - b.previousPosition.x, a.previousPosition.y - b.previousPosition.y)
                                // (1–1000 %, or as large as it was: only a pinch changes the size – one finger moving a clip
                                // that a crop's Fill, the graph or its slider had set outside that changed its scale too)
                                if (d0 > 1f) rawK = (rawK.coerceAtLeast(1f) * d1 / d0).coerceIn(1f, maxOf(1000f, k0))
                                val ang1 = Math.toDegrees(atan2((b.position.y - a.position.y).toDouble(), (b.position.x - a.position.x).toDouble()))
                                val ang0 = Math.toDegrees(atan2((b.previousPosition.y - a.previousPosition.y).toDouble(), (b.previousPosition.x - a.previousPosition.x).toDouble()))
                                var da = (ang1 - ang0).toFloat()
                                if (da > 180f) da -= 360f
                                if (da < -180f) da += 360f
                                rawR += da
                            }
                            // no snapping: a tick when passing the center, 100 % or a multiple of 90°
                            val sx = rawX > w / 2; val sy = rawY > h / 2; val sk = rawK > 100f
                            val sr = kotlin.math.floor(rawR / 90f).roundToInt()
                            if (sx != snapX || sy != snapY || sk != snapK || sr != snapR) haptics.tick()
                            snapX = sx; snapY = sy; snapK = sk; snapR = sr
                            x = rawX; y = rawY; k = rawK; r = rawR
                            // a picture that covers the frame stops softly at its edge (a tick as it catches)
                            pictureNow?.let { (pw, ph) ->
                                val held = EdgeStop.hold(rawX, rawY, rawR, w, h, EdgeStop.limits(pw, ph, rawK, rawR, w, h), slack)
                                if (held.held && !edgeHeld) haptics.tick()
                                edgeHeld = held.held
                                x = held.x; y = held.y
                            }
                            // a title near the middle: held there (with a tick as it catches)
                            if (textMid != null) {
                                val mx = abs(rawX + textMid.x - w / 2) < near
                                val my = abs(rawY + textMid.y - h / 2) < near
                                if (mx) x = w / 2 - textMid.x
                                if (my) y = h / 2 - textMid.y
                                if ((mx && !midX) || (my && !midY)) haptics.tick()
                                midX = mx; midY = my
                            }
                            state.setLive(pNow.copy(x = x, y = y, scale = k, rotation = r))
                        }
                        ev.changes.forEach { it.consume() }
                    } } catch (e: kotlinx.coroutines.CancellationException) {
                        callOff()
                        throw e
                    }
                    active = false; midX = false; midY = false
                    scope.launch { glow.animateTo(0f, Springs.settle()) }
                    val q = pNow
                    val changed = abs(x - (q.x ?: w / 2)) > 0.5f || abs(y - (q.y ?: h / 2)) > 0.5f || abs(k - q.scale) > 0.05f || abs(r - q.rotation) > 0.05f
                    if (changed) {
                        haptics.confirm()
                        backend.setProps(q.id, x = x, y = y, scale = k, rotation = r)
                    }
                    state.endLiveSoon()
                }
            }
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val cx = x * s
                val cy = y * s
                val fw = w * s * k / 100f
                val fh = h * s * k / 100f
                val g = glow.value
                // guide lines through the center while dragging
                if (g > 0.01f) {
                    val dash = PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 6.dp.toPx()))
                    drawLine(K.OnSurface.copy(alpha = 0.35f * g), Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 1.dp.toPx(), pathEffect = dash)
                    drawLine(K.OnSurface.copy(alpha = 0.35f * g), Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 1.dp.toPx(), pathEffect = dash)
                }
                // a title held at the middle: the line it is held on, lime
                if (midX) drawLine(K.Primary, Offset(size.width / 2, 0f), Offset(size.width / 2, size.height), 2.dp.toPx())
                if (midY) drawLine(K.Primary, Offset(0f, size.height / 2), Offset(size.width, size.height / 2), 2.dp.toPx())
                // a title: the box right around its text (as it is drawn now, with the live values while dragging)
                val quad = titleSnap?.let { c -> se.gendut.klipp.engine.titleBoxQuad(c.copy(x = x.toDouble(), y = y.toDouble(), scale = k.toDouble(), rotation = r.toDouble(), kf = if (active) emptyMap() else c.kf),
                    state.playhead.toDouble().coerceIn(c.start, c.end - 1e-3), w.toInt(), h.toInt()) }
                val hs = (8f + 4f * g).dp.toPx()
                if (quad != null) {
                    val path = androidx.compose.ui.graphics.Path().apply {
                        moveTo(quad[0] * size.width, quad[1] * size.height)
                        for (i in 1 until 4) lineTo(quad[2 * i] * size.width, quad[2 * i + 1] * size.height)
                        close()
                    }
                    drawPath(path, K.Primary.copy(alpha = 0.85f), style = Stroke((1.5f + 1.5f * g).dp.toPx()))
                    for (i in 0 until 4) drawRoundRect(K.PrimarySoft, Offset(quad[2 * i] * size.width - hs / 2, quad[2 * i + 1] * size.height - hs / 2), Size(hs, hs), CornerRadius(hs / 3))
                } else rotate(r, Offset(cx, cy)) {
                    drawRect(
                        K.Primary.copy(alpha = 0.85f), Offset(cx - fw / 2, cy - fh / 2), Size(fw, fh),
                        style = Stroke((1.5f + 1.5f * g).dp.toPx()),
                    )
                    for (dx in listOf(-1f, 1f)) for (dy in listOf(-1f, 1f)) {
                        drawRoundRect(K.PrimarySoft, Offset(cx + dx * fw / 2 - hs / 2, cy + dy * fh / 2 - hs / 2), Size(hs, hs), CornerRadius(hs / 3))
                    }
                }
                drawCircle(K.PrimarySoft, (4f + 2f * g).dp.toPx(), Offset(cx, cy))
            }
            if (active) {
                Text(
                    "X ${x.roundToInt()}  Y ${y.roundToInt()}  ·  ${k.roundToInt()} %  ·  ${r.roundToInt()}°",
                    color = K.OnSurface, fontSize = 12.sp, fontFamily = FontFamily.Monospace,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(8.dp).graphicsLayer { alpha = glow.value }
                        .clip(RoundedCornerShape(10.dp)).background(Color(0xCC000000)).padding(horizontal = 10.dp, vertical = 4.dp),
                )
            }
        }
    }
}


/**
 * Draw a box around something in the picture (a title follows it, see FollowSection): drag from corner to corner; a
 * tap gives a box around the point. Back or the cancel chip leaves without one.
 */
@Composable
fun BoxPickOverlay(state: EditorState, modifier: Modifier = Modifier) {
    val pick = state.boxPick ?: return
    var a by remember(pick) { mutableStateOf<Offset?>(null) }
    var b by remember(pick) { mutableStateOf<Offset?>(null) }
    androidx.activity.compose.BackHandler { state.boxPick = null }
    Box(
        modifier.fillMaxSize().border(2.dp, K.Primary).testTag("boxPick").pointerInput(pick) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                a = down.position; b = down.position
                var released = false
                while (true) {
                    val ev = awaitPointerEvent()
                    val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                    if (!c.pressed) { released = !ev.isSystemCancel(); break }
                    b = c.position; c.consume()
                }
                // (the system took the drag: no box was drawn, the next try starts over)
                if (!released) { a = null; b = null; return@awaitEachGesture }
                val p = a ?: return@awaitEachGesture; val q = b ?: p
                val w = size.width.toFloat(); val h = size.height.toFloat()
                var rx = kotlin.math.abs(q.x - p.x) / 2f / w; var ry = kotlin.math.abs(q.y - p.y) / 2f / h
                var cx = (p.x + q.x) / 2f / w; var cy = (p.y + q.y) / 2f / h
                // a tap (or a tiny box): a box around the point, square on screen
                if (rx * w < 12.dp.toPx() || ry * h < 12.dp.toPx()) { ry = 0.08f; rx = ry * h / w; cx = p.x / w; cy = p.y / h }
                a = null; b = null
                if (state.boxPick !== pick) return@awaitEachGesture
                state.boxPick = null
                pick(cx.coerceIn(0f, 1f), cy.coerceIn(0f, 1f), rx.coerceIn(0.01f, 0.5f), ry.coerceIn(0.01f, 0.5f))
            }
        }
    ) {
        val p = a; val q = b
        if (p != null && q != null) Canvas(Modifier.fillMaxSize()) {
            val tl = Offset(minOf(p.x, q.x), minOf(p.y, q.y))
            val sz = androidx.compose.ui.geometry.Size(kotlin.math.abs(q.x - p.x), kotlin.math.abs(q.y - p.y))
            drawRect(Color.Black.copy(alpha = 0.25f), tl, sz)
            drawRect(Color.White, tl, sz, style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
        }
        Row(Modifier.align(Alignment.TopCenter).padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.properties_box_pick_hint), color = Color.White, fontSize = 12.sp,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000)).padding(horizontal = 8.dp, vertical = 4.dp))
            Text(stringResource(R.string.properties_cancel), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 6.dp).clip(RoundedCornerShape(8.dp)).background(Color(0xAA000000))
                    .clickable { state.boxPick = null }.padding(horizontal = 8.dp, vertical = 4.dp).testTag("boxPick:cancel"))
        }
    }
}

/**
 * Auto reframe and Follow person on a clip's card: the buttons, the running reframe's progress and how the last one
 * went ([message]; [ownMessage]: it was this clip's). A freeze frame gets the reason instead of the buttons – but a
 * reframe still running on a clip made a freeze frame meanwhile keeps its Cancel and progress (they were hidden), and
 * its message shows there when it ends. Another clip's message never shows on a card, freeze frame or not: a moving
 * clip's card shows the hint instead.
 */
@Composable
internal fun ReframeRow(
    frozen: Boolean, busy: Boolean, progress: Float?, message: String?, ownMessage: Boolean,
    onStart: () -> Unit, onCancel: () -> Unit, onFollowPerson: (() -> Unit)?,
) {
    if (frozen) DisabledReason(stringResource(R.string.analysis_freeze_frame), "reason:reframeFreeze")
    if (frozen && !busy) {
        message?.takeIf { ownMessage }?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("reframe:msg")) }
        return
    }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (busy) PillButton(stringResource(R.string.colortools_cancel), onCancel, Modifier.testTag("reframe:cancel"), icon = Ic.Close, filled = false)
        else PillButton(stringResource(R.string.reframe_btn), onStart, Modifier.testTag("reframe:start"), icon = Ic.Face, filled = false)
        // a person without a face in view (walking away): chosen in the picture, in a sheet of its own
        if (!busy) onFollowPerson?.let { fp ->
            PillButton(stringResource(R.string.followperson_short), fp, Modifier.testTag("followPerson:open"), icon = Ic.Person, filled = false)
        }
    }
    progress?.takeIf { busy }?.let { pr ->
        androidx.compose.material3.LinearProgressIndicator(progress = { pr }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), color = K.Primary)
    }
    (message?.takeIf { !busy && ownMessage } ?: if (!busy) stringResource(R.string.reframe_hint) else null)?.let {
        Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("reframe:msg"))
    }
}
