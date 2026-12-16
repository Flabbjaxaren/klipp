package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.offset
import kotlin.math.abs

/**
 * The part of the clip the keyframe lanes show (fractions 0..1 of the clip), shared by all lanes in a panel: zoomed with
 * the bar under the lanes or by pinching a lane, so close keyframes can be told apart and grabbed.
 */
class KfView {
    var a by mutableFloatStateOf(0f)
        private set
    var b by mutableFloatStateOf(1f)
        private set
    val zoomed: Boolean get() = b - a < 0.999f

    fun set(na: Float, nb: Float) {
        val w = (nb - na).coerceIn(MIN_SPAN, 1f)
        val s = na.coerceIn(0f, 1f - w)
        a = s; b = s + w
    }
    /** Zoom by [factor] (> 1 = in) keeping clip fraction [f] where it is on screen. */
    fun zoomAround(f: Float, factor: Float) {
        val w = ((b - a) / factor).coerceIn(MIN_SPAN, 1f)
        val rel = if (b > a) (f - a) / (b - a) else 0.5f
        set(f - rel * w, f - rel * w + w)
    }
    fun pan(df: Float) = set(a + df, b + df)
    /** Bring clip fraction [f] into view (centered) if it is outside. */
    fun show(f: Float) { if (f < a || f > b) { val w = b - a; set(f - w / 2, f + w / 2) } }
    fun reset() = set(0f, 1f)

    /** Counts the fits asked for (the clip sheet's Fit): an open graph fits its values to its keyframes on each. */
    var fits by androidx.compose.runtime.mutableIntStateOf(0)
        private set
    /** The whole clip in view, and the open graphs' values fitted to their keyframes. */
    fun fit() { reset(); fits++ }

    /** The lanes whose value graph is open. */
    var graphs by mutableStateOf(emptySet<String>())
    fun toggleGraph(key: String) { graphs = if (key in graphs) graphs - key else graphs + key }
    /** The clip sheet's Values: a lane's graph button goes to Graph with that property chosen (set by the sheet). */
    var openGraph: ((String) -> Unit)? = null
    /** The clip sheet's Graph: the chosen property's curve over the whole sheet (a double tap in the curve, or back). */
    var big by mutableStateOf(false)
    /** The times a dragged keyframe catches on: every other property's keyframes (set by the panel; [String] = the lane's key). */
    var snapTimes: (String) -> List<Float> = { emptyList() }
    /**
     * The clip sheet's Values: properties whose sliders share one lane (X and Y, a crop's sides) – the ones without the
     * lane note their key here while composing, so the next one knows it continues their block (one card, no line between).
     */
    internal val sharedLanes = mutableSetOf<String>()
    /** Where a dragged keyframe has caught on another one's time (the sheet's graph draws a line there), else null. */
    var snapAt by mutableStateOf<Float?>(null)

    /**
     * The clip sheet's graph: the keyframes chosen together (a long press on a point, a box drawn from a long press
     * beside them, a tap on a point while some are chosen) – one property's ([selKey]), by their timeline times, so a
     * move takes the choice along with them.
     */
    var selKey by mutableStateOf<String?>(null)
        private set
    var selTimes by mutableStateOf(emptyList<Float>())
        private set
    fun select(key: String, times: List<Float>) {
        if (times.isEmpty()) clearSel() else { selKey = key; selTimes = times.distinct().sorted() }
    }
    fun clearSel() { selKey = null; selTimes = emptyList() }
    /** [a]'s keyframes that are chosen (none when another property's are). */
    fun chosen(a: AnimUi): List<UiKf> =
        if (selKey != a.key || selTimes.isEmpty()) emptyList() else a.keys.filter { k -> selTimes.any { abs(it - k.t) < FRAME / 2 } }

    companion object {
        /** At most 50× zoom. */
        const val MIN_SPAN = 0.02f
    }
}

/** The color of a graph's [c]th curve (X, a crop's left side … in the accent; Y, its right side … in teal): its name and value too. */
internal fun graphColor(c: Int): Color = if (c % 2 == 0) K.Primary else K.Teal

/** Every interpolation the engine's keyframes take (KfEase), in the menus' order. */
val KfEaseAll = listOf(
    se.gendut.klipp.engine.KfEase.LINEAR, se.gendut.klipp.engine.KfEase.EASY, se.gendut.klipp.engine.KfEase.IN,
    se.gendut.klipp.engine.KfEase.OUT, se.gendut.klipp.engine.KfEase.HOLD,
)

/** Everything a slider row needs for keyframes. Times in timeline seconds. */
class AnimUi(
    val key: String,
    val keys: List<UiKf>,
    val clipStart: Float,
    val clipEnd: Float,
    /** Read only when needed (in drawing/lambdas), so the panel isn't recomposed every frame. */
    private val playheadOf: () -> Float,
    val onToggle: () -> Unit,
    val onKey: () -> Unit,
    val onJump: (Float) -> Unit,
    val onMove: (UiKf, Float) -> Unit,
    val onInterp: (UiKf) -> Unit,
    /** The lanes' zoom (shared by the panel's lanes). */
    val view: KfView = KfView(),
    /** This lane carries the zoom bar (the lowest animated lane in the panel). */
    val zoomBar: Boolean = true,
    /** Long-press menu: linear / easy ease / ease in / ease out / hold (KfEase). Null = long-press cycles via [onInterp]. */
    val onEase: ((UiKf, String) -> Unit)? = null,
    /**
     * The value graph: the ease handles' influence (in, out; null = unchanged) and, when the dragged side didn't ease
     * yet, the keyframe's new interpolation (see handleEase) …
     */
    val onInfluence: ((UiKf, Double?, Double?, String?) -> Unit)? = null,
    /** … and a keyframe's new value(s). Null = no graph. */
    val onValue: ((UiKf, List<Double>) -> Unit)? = null,
    /**
     * The keyframes as a drag in the graph has them right now (a point's value, a handle's influence), for the picture
     * to follow before the engine gets them on release; null = the drag is over.
     */
    val onLive: ((List<UiKf>?) -> Unit)? = null,
    /** A drag in the graph called off before it was let go (the system took it, the graph went): its live picture goes. */
    val onLiveDrop: (() -> Unit)? = null,
    /** The value as shown next to the slider (while dragging a point in the graph). */
    val format: (Float) -> String = { "%.1f".format(it) },
    /** Removes a keyframe (from its long-press menu). Null = no such item. */
    val onDelete: ((UiKf) -> Unit)? = null,
    /**
     * The clip plays its media backwards. The engine's holds and eases are in media time, so along the timeline they
     * turn round: a keyframe's hold keeps its value over the stretch BEFORE it (no engine setting holds a value on to
     * the next keyframe there), its ease in is the timeline's ease out and its in handle sits on its right (see
     * segmentValue). The lane, the graph and the menu show and edit them that way.
     */
    val reversed: Boolean = false,
    /** The values a keyframe can have (as the engine keeps them: opacity 0–100 %, scale from 0, level −60…+15 dB); null = any. */
    val limits: ClosedFloatingPointRange<Double>? = null,
    /** The interpolations [onEase] offers (KfEase), in the menus' order. */
    val eases: List<String> = KfEaseAll,
    /**
     * A crop's or a mask's keyframes: each segment blends by its media-earlier keyframe alone – linear, smooth
     * ("Bezier": ease in and out, as smoothstep) or hold – not by the engine's handles (see LayerMask.at). The graph draws
     * that curve and no handles.
     */
    val boxEase: Boolean = false,
    /**
     * Several keyframes changed as one undo step (the graph's chosen ones moved or their values shifted together; one
     * keyframe's typed value and time). Null = keyframes are changed one at a time only (no choosing several).
     */
    val onEdits: ((List<KfEdit>) -> Unit)? = null,
    /** The chosen keyframes removed, one undo step. */
    val onDeleteMany: ((List<UiKf>) -> Unit)? = null,
    /** The chosen keyframes' ease (KfEase, as the timeline plays it – see [onEase]), one undo step. */
    val onEaseMany: ((List<UiKf>, String) -> Unit)? = null,
    /** The unit a typed value is in, as [format] writes it (" %", "°", " dB"; "" = none). */
    val unit: String = "",
    /**
     * Keyframe [UiKf]'s values [List] as they would be kept (a crop's edges stop at each other): a dragged point stops
     * there – it showed where it was let go while the value kept was another. Null = as they are.
     */
    val keep: ((UiKf, List<Double>) -> List<Double>)? = null,
) {
    val animated get() = keys.isNotEmpty()
    /** The clip fraction of timeline time [t]. */
    fun frac(t: Float): Float = ((t - clipStart) / (clipEnd - clipStart).coerceAtLeast(0.01f)).coerceIn(0f, 1f)
    val playhead: Float get() = playheadOf()
    private val frame get() = FRAME
    /** Where the playhead stands for keyframe [k]: its time, at most the clip's last frame ([lastFrame]). */
    private fun at(k: UiKf) = k.t.coerceIn(clipStart, lastFrame(clipStart, clipEnd))
    /** The keyframe at the playhead (within half a frame). */
    val atPlayhead: UiKf? get() = keys.firstOrNull { abs(at(it) - playhead.coerceIn(clipStart, clipEnd)) < frame / 2 }
    val prev: UiKf? get() = keys.lastOrNull { at(it) < playhead - frame / 2 }
    val next: UiKf? get() = keys.firstOrNull { at(it) > playhead + frame / 2 }
}

/** The keyframe menu (long-press a keyframe): the interpolation after it, and the graph. */
@Composable
private fun EaseMenu(k: UiKf, anim: AnimUi, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    // (a reversed clip's ease in and out show as the timeline plays them)
    val cur = se.gendut.klipp.engine.KfEase.timeline(se.gendut.klipp.engine.KfEase.of(k.interp), anim.reversed)
    androidx.compose.material3.DropdownMenu(true, onDismiss, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest,
        modifier = Modifier.testTag("kfmenu:${anim.key}")) {
        Text(stringResource(R.string.keyframeui_interp_title), color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        // (a lane without eases – a mask's or a crop's: its interpolation steps on, as a long press did before)
        if (anim.onEase == null) androidx.compose.material3.DropdownMenuItem(
            text = { Text(stringResource(R.string.keyframeui_next_interp), color = K.OnSurface, fontSize = 14.sp) },
            onClick = { onDismiss(); anim.onInterp(k) },
            modifier = Modifier.testTag("kfnextinterp"),
        )
        if (anim.onEase != null) for ((ease, label) in listOf(
            se.gendut.klipp.engine.KfEase.LINEAR to R.string.keyframeui_linear,
            se.gendut.klipp.engine.KfEase.EASY to R.string.keyframeui_easy_ease,
            se.gendut.klipp.engine.KfEase.IN to R.string.keyframeui_ease_in,
            se.gendut.klipp.engine.KfEase.OUT to R.string.keyframeui_ease_out,
            se.gendut.klipp.engine.KfEase.HOLD to R.string.keyframeui_hold,
        ).filter { it.first in anim.eases }) {
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(label), color = K.OnSurface, fontSize = 14.sp) },
                leadingIcon = { EaseIcon(ease, ease == cur, anim.reversed) },
                onClick = { onPick(se.gendut.klipp.engine.KfEase.timeline(ease, anim.reversed)) },
                modifier = Modifier.testTag("kfease:$ease"),
            )
        }
        anim.onDelete?.let { del ->
            androidx.compose.material3.HorizontalDivider(color = K.OutlineVar)
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(R.string.keyframeui_remove_keyframe), color = K.Error, fontSize = 14.sp) },
                leadingIcon = { Icon(Ic.Delete, null, tint = K.Error, modifier = Modifier.size(20.dp)) },
                onClick = { onDismiss(); del(k) },
                modifier = Modifier.testTag("kfdelete"),
            )
        }
        if (anim.onValue != null) {
            androidx.compose.material3.HorizontalDivider(color = K.OutlineVar)
            val open = anim.key in anim.view.graphs
            androidx.compose.material3.DropdownMenuItem(
                text = { Text(stringResource(if (open) R.string.keyframeui_hide_graph else R.string.keyframeui_show_graph), color = K.OnSurface, fontSize = 14.sp) },
                leadingIcon = { Icon(Ic.Graph, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp)) },
                onClick = { onDismiss(); anim.view.toggleGraph(anim.key) },
                modifier = Modifier.testTag("kfmenugraph"),
            )
        }
    }
}

/**
 * A small picture of the curve for each interpolation in the menu (the segment after the keyframe; on a [reversed]
 * clip a hold is the segment before it, so its step comes first).
 */
@Composable
internal fun EaseIcon(ease: String, selected: Boolean, reversed: Boolean = false) {
    val col = if (selected) K.PrimarySoft else K.OnSurfaceVar
    Canvas(Modifier.size(22.dp)) {
        val w = size.width; val h = size.height
        val path = Path()
        val (aI, bI) = when (ease) {
            se.gendut.klipp.engine.KfEase.EASY -> "Bezier" to "Bezier"
            se.gendut.klipp.engine.KfEase.IN -> "Linear" to "EaseIn"
            se.gendut.klipp.engine.KfEase.OUT -> "EaseOut" to "Linear"
            se.gendut.klipp.engine.KfEase.HOLD -> "Hold" to "Linear"
            else -> "Linear" to "Linear"
        }
        for (i in 0..20) {
            val u = i / 20.0
            val y = if (aI == "Hold") (if (if (reversed) i > 0 else i == 20) 1.0 else 0.0) else se.gendut.klipp.engine.ease(aI, se.gendut.klipp.engine.DEFAULT_INFLUENCE, bI, se.gendut.klipp.engine.DEFAULT_INFLUENCE, u)
            val px = (u * w).toFloat(); val py = (h - y * h).toFloat()
            if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
        }
        drawPath(path, col, style = Stroke((if (selected) 2.5f else 1.8f) * density))
    }
}

/**
 * The clip's last frame: where a jump within the clip stops. The clip's end is the next clip's first frame, so a
 * keyframe at the end (e.g. after the clip was shortened) showed the next clip.
 */
fun lastFrame(start: Float, end: Float): Float = (end - FRAME).coerceAtLeast(start)

/** Next interpolation when long-pressing a keyframe: linear → smooth → hold → linear. */
fun nextInterp(i: String): String = when (i) {
    "Linear" -> "autoBezier"
    "Hold" -> "linear"
    "EaseIn", "EaseOut", "Bezier", "AutoBezier", "ContinuousBezier" -> "hold"
    else -> "linear"
}

/** The stopwatch before the label: lit = the property is animated. */
@Composable
fun Stopwatch(anim: AnimUi) {
    val haptics = rememberHaptics()
    val bg by animateColorAsState(if (anim.animated) K.Primary else Color.Transparent, label = "sw")
    val fg by animateColorAsState(if (anim.animated) K.OnPrimary else K.OnSurfaceVar, label = "swf")
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(14.dp)).background(bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { haptics.confirm(); anim.onToggle() }
            .testTag("stopwatch:${anim.key}"),
        contentAlignment = Alignment.Center,
    ) { Icon(Ic.Stopwatch, stringResource(R.string.keyframeui_animate), tint = fg, modifier = Modifier.size(18.dp)) }
}

/**
 * The keyframe lane under an animated slider: the clip's length, keyframes as diamonds (smooth = round,
 * hold = square), the playhead. Tap = jump there, drag a keyframe = move it, long-press = its menu (interpolation, remove).
 * ◀ ▶ jump between keyframes, ◆ adds or removes the keyframe at the playhead.
 */
/** The lanes, graphs and zoom bar start this far in: room for the graph button. */
private val LANE_START = 50.dp
/** In the clip sheet's Values: the lane and zoom bar start where the slider's track does (under the stopwatch's 28 + 6 dp). */
private val SHEET_LANE_START = 34.dp

/**
 * The lanes, graphs and zoom bar end this far before the edge: room for the graph's zoom strip beside it (outside the
 * graph, as value zooms usually are) – every row the same, so a time is at the same place in each.
 */
internal val GRAPH_TRAIL = 26.dp

/** Jump to the keyframe before, add or remove one at the playhead, jump to the next (in the slider's name row). */
@Composable
fun KeyframeNav(anim: AnimUi) {
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    // only when the keyframe at/before/after the playhead changes – not every frame
    val prev by remember { derivedStateOf { a.prev } }
    val next by remember { derivedStateOf { a.next } }
    val on by remember { derivedStateOf { a.atPlayhead } }
    Row(verticalAlignment = Alignment.CenterVertically) {
        SmallIcon(Ic.KfPrev, stringResource(R.string.keyframeui_prev_keyframe), prev != null, "kfprev:${anim.key}") { prev?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) } }
        SmallIcon(Ic.Diamond, if (on != null) stringResource(R.string.keyframeui_remove_keyframe) else stringResource(R.string.keyframeui_add_keyframe), true, "kf:${anim.key}", filled = on != null) { haptics.confirm(); anim.onKey() }
        SmallIcon(Ic.KfNext, stringResource(R.string.keyframeui_next_keyframe), next != null, "kfnext:${anim.key}") { next?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) } }
    }
}

@Composable
fun KeyframeLane(anim: AnimUi) {
    AnimatedVisibility(anim.animated, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
        val haptics = rememberHaptics()
        // (in the clip sheet's Values the curve is not opened here: the button goes to Graph, that property chosen)
        val sheet = LocalClipSheet.current
        val toGraph = if (sheet) anim.view.openGraph else null
        androidx.compose.foundation.layout.Column {
        // (the clip sheet: the lane starts where the slider above it does – the graph button under the stopwatch – and ends with it)
        Row(Modifier.fillMaxWidth().height(if (sheet) 30.dp else 36.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            // the graph button keeps clear of the lane (a keyframe at the clip's start sits right at its edge)
            Box(Modifier.width(if (sheet) SHEET_LANE_START else LANE_START).padding(end = if (sheet) 0.dp else 16.dp), contentAlignment = Alignment.CenterStart) {
                if (anim.onValue != null) {
                    val open = toGraph == null && anim.key in anim.view.graphs
                    SmallIcon(Ic.Graph, stringResource(if (open) R.string.keyframeui_hide_graph else R.string.keyframeui_show_graph), true, "kfgraph:${anim.key}", filled = open) {
                        haptics.tick()
                        if (toGraph != null) { anim.view.graphs = setOf(anim.key); toGraph(anim.key) } else anim.view.toggleGraph(anim.key)
                    }
                }
            }
            LaneTrack(anim, Modifier.weight(1f))
            if (!sheet) Spacer(Modifier.width(GRAPH_TRAIL))
        }
        AnimatedVisibility(toGraph == null && anim.onValue != null && anim.key in anim.view.graphs, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            KfGraph(anim)
        }
        if (anim.zoomBar) KfZoomBar(anim, lead = if (sheet) SHEET_LANE_START else LANE_START, quiet = sheet)
        }
    }
}

/**
 * One property's keyframes along the clip (see [KeyframeLane]): tap = jump there, drag a keyframe = move it, drag beside
 * them = scrub, long-press a keyframe = its menu, pinch = zoom all the panel's lanes. The clip sheet's graph has a row of these.
 */
@Composable
internal fun LaneTrack(
    anim: AnimUi, modifier: Modifier = Modifier,
    /** Only the keyframes (the clip sheet's graph: no track, no lines, its playhead drawn across all rows at once). */
    bare: Boolean = false,
    /**
     * The keyframes drawn and taken (false: the clip sheet's open curve shows them – the lane only keeps the time: a tap
     * goes there, to a keyframe near it, and a drag scrubs).
     */
    keysShown: Boolean = true,
    /**
     * A tap on the lane went through (not called off): the sheet's graph chooses this property. Not a drag – a keyframe
     * moved or the playhead scrubbed along another property's lane leaves the open curve as it is.
     */
    onPick: (() -> Unit)? = null,
) {
    val quiet = LocalClipSheet.current
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    var drag by remember { mutableStateOf<Pair<UiKf, Float>?>(null) }
    val pick by rememberUpdatedState(onPick)
    val movable by rememberUpdatedState(keysShown)
    // the keyframe whose menu is open, and where (px in the lane)
    var menu by remember { mutableStateOf<Pair<UiKf, Float>?>(null) }
    // the zoom follows the playhead when it leaves the visible part (playback, jumps)
    androidx.compose.runtime.LaunchedEffect(anim.view) {
        androidx.compose.runtime.snapshotFlow { a.frac(a.playhead) }.collect { f -> if (a.view.zoomed) a.view.show(f) }
    }
    Box(
        modifier.height(32.dp).testTag("lane:${anim.key}")
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val span = (a.clipEnd - a.clipStart).coerceAtLeast(0.01f)
                    val v = a.view
                    // through the zoom: the lane shows the clip fractions v.a..v.b
                    fun tOf(x: Float) = a.clipStart + (v.a + (x / size.width).coerceIn(0f, 1f) * (v.b - v.a)) * span
                    // clamped like the drawing: a keyframe outside the clip (after a trim) sits at the lane's edge and is grabbed there
                    fun xOf(t: Float) = (((t - a.clipStart) / span).coerceIn(0f, 1f) - v.a) / (v.b - v.a) * size.width
                    val hit = a.keys.minByOrNull { abs(xOf(it.t) - down.position.x) }?.takeIf { abs(xOf(it.t) - down.position.x) < 16.dp.toPx() }
                    // (other properties' keyframes, inside the clip: what a dragged one catches on)
                    val others = if (hit == null || !movable) emptyList() else v.snapTimes(a.key).filter { it >= a.clipStart && it <= a.clipEnd }.distinct()
                    // (a scrub along the lane catches on every property's keyframes)
                    val stops = (v.snapTimes("") + a.keys.map { it.t }).filter { it >= a.clipStart && it <= a.clipEnd }.distinct()
                    var caughtAt: Float? = null
                    var moved = false
                    var cancelled = false
                    val longPress = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                    var now = down.uptimeMillis
                    // (the gesture's coroutine ended – the lane gone mid-drag: the keyframe drawn where it was, nothing moved)
                    try { while (true) {
                        // long-press on a keyframe: no movement before the timeout (counted from the press)
                        val wait = longPress - now
                        val ev = if (!moved && hit != null && movable) {
                            withTimeoutOrNull(wait.coerceAtLeast(1)) { awaitPointerEvent() }
                        } else awaitPointerEvent()
                        if (ev == null) {
                            haptics.confirm(); cancelled = true
                            if (a.onEase != null || a.onDelete != null) menu = hit!! to xOf(hit.t) else a.onInterp(hit!!)
                            while (awaitPointerEvent().changes.any { it.pressed }) { }
                            break
                        }
                        // two fingers: pinch = zoom the lanes (and pan with the fingers' midpoint)
                        if (ev.changes.count { it.pressed } >= 2) {
                            drag = null; cancelled = true
                            var last: Pair<Float, Float>? = null
                            var e2: androidx.compose.ui.input.pointer.PointerEvent = ev
                            while (true) {
                                val ps = e2.changes.filter { it.pressed }
                                if (ps.size < 2) break
                                val x0 = ps[0].position.x; val x1 = ps[1].position.x
                                val spanPx = abs(x1 - x0).coerceAtLeast(24.dp.toPx())
                                val mid = (x0 + x1) / 2
                                last?.let { (lSpan, lMid) ->
                                    val f = v.a + (lMid / size.width) * (v.b - v.a)
                                    v.zoomAround(f, spanPx / lSpan)
                                    v.pan(-(mid - lMid) / size.width * (v.b - v.a))
                                }
                                last = spanPx to mid
                                e2.changes.forEach { it.consume() }
                                e2 = awaitPointerEvent()
                            }
                            while (awaitPointerEvent().changes.any { it.pressed }) { }
                            break
                        }
                        // (the pointer lost, or the system taking the gesture away: undone, not moved – B05)
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: run { cancelled = true; null } ?: break
                        now = c.uptimeMillis
                        if (!c.pressed) { if (ev.isSystemCancel()) cancelled = true; break }
                        if (!moved && abs(c.position.x - down.position.x) > viewConfiguration.touchSlop / 2) {
                            if (abs(c.position.y - down.position.y) > abs(c.position.x - down.position.x)) { cancelled = true; break }
                            moved = true
                        }
                        if (moved && hit != null && movable) {
                            // it catches on another property's keyframe near the finger (a line shows where, in the graph)
                            val near = others.minByOrNull { abs(xOf(it) - c.position.x) }?.takeIf { abs(xOf(it) - c.position.x) <= 10.dp.toPx() }
                            val nt = near ?: snapFrame(tOf(c.position.x))
                            if (drag?.second != nt) { if (near != null && v.snapAt != near) haptics.confirm() else haptics.tick() }
                            v.snapAt = near
                            drag = hit to nt
                            c.consume()
                        } else if (moved) {
                            // scrub the playhead along the lane: it catches on a keyframe near the finger (a tick)
                            val near = stops.minByOrNull { abs(xOf(it) - c.position.x) }?.takeIf { abs(xOf(it) - c.position.x) <= 10.dp.toPx() }
                            if (near != null && near != caughtAt) haptics.tick()
                            caughtAt = near
                            a.onJump(near ?: snapFrame(tOf(c.position.x))); c.consume()
                        }
                    } } catch (e: kotlin.coroutines.cancellation.CancellationException) { drag = null; v.snapAt = null; throw e }
                    val d = drag
                    drag = null
                    v.snapAt = null
                    if (cancelled) return@awaitEachGesture
                    when {
                        d != null -> { haptics.confirm(); a.onMove(d.first, d.second); a.onJump(d.second) }
                        hit != null && !moved -> { haptics.tick(); a.onJump(hit.t) }
                        // (on a whole frame, as the timeline puts it: a keyframe added there lies on the frame shown)
                        !moved -> a.onJump(snapFrame(tOf(down.position.x)))
                    }
                    if (!moved) pick?.invoke()
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        val keyPath = remember { Path() }
        val sortedKeys = remember(anim.keys) { anim.keys.sortedBy { it.t } }
        Canvas(Modifier.fillMaxWidth().height(32.dp)) {
            val span = (anim.clipEnd - anim.clipStart).coerceAtLeast(0.01f)
            val v = anim.view
            // clipped to the lane – but in the sheet's graph a keyframe at the clip's start or end is drawn whole, past
            // the lane's edge, where the view reaches it (zoomed in, what is outside the view stays hidden)
            val m = if (bare) 9.dp.toPx() else 0f
            clipRect(left = if (v.a <= 1e-4f) -m else 0f, top = 0f, right = size.width + if (v.b >= 1f - 1e-4f) m else 0f, bottom = size.height) {
            fun xOf(t: Float) = (((t - anim.clipStart) / span).coerceIn(0f, 1f) - v.a) / (v.b - v.a) * size.width
            val cy = size.height / 2
            // (a thin track, quieter than the slider's: on the clip sheet's card a step lighter, or it would vanish)
            if (!bare) drawRoundRect(if (quiet) K.SurfaceHighest else K.SurfaceHigh, Offset(0f, cy - 2.dp.toPx()), Size(size.width, 4.dp.toPx()), CornerRadius(2.dp.toPx()))
            // lines between keyframes (dashed = hold)
            // without a drag the keyframes are already in time order (nothing new per frame while the playhead moves)
            val d = drag
            val ks = if (d == null) sortedKeys else anim.keys.map { k -> if (d.first == k) k.copy(t = d.second) else k }.sortedBy { it.t }
            if (!bare) for (i in 0 until ks.size - 1) {
                drawLine(K.Primary.copy(alpha = if (holds(ks, i, anim.reversed)) 0.3f else 0.7f), Offset(xOf(ks[i].t), cy), Offset(xOf(ks[i + 1].t), cy), 2.dp.toPx())
            }
            if (!bare) {
                val ph = xOf(anim.playhead)
                drawRect(K.Primary, Offset(ph - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
            }
            val on = anim.atPlayhead
            if (keysShown) for (k in ks) keyShape(keyPath, Offset(xOf(k.t), cy), k.interp, k.mt == on?.mt || d?.first?.mt == k.mt)
            }
        }
        menu?.let { (k, x) ->
            Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(x.toInt(), 0) }) {
                EaseMenu(k, anim, onDismiss = { menu = null }) { ease -> menu = null; haptics.confirm(); anim.onEase?.invoke(k, ease) }
            }
        }
    }
}

/**
 * The zoom bar under the lanes (as in FilmCraft's Effect Controls): the whole clip, with the visible part as a thumb.
 * Drag the thumb = pan, drag one of its ends = zoom, tap beside it = go there, double tap = the whole clip.
 */
@Composable
internal fun KfZoomBar(anim: AnimUi, lead: androidx.compose.ui.unit.Dp = LANE_START, side: androidx.compose.ui.unit.Dp = 16.dp,
                       /** The clip sheet: thinner and gray (lime is for values there), ending where the slider does. */
                       quiet: Boolean = false) {
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val v = anim.view
    Row(Modifier.fillMaxWidth().height(if (quiet) 22.dp else 26.dp).padding(horizontal = side), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(lead))
        Canvas(
            Modifier.weight(1f).height(if (quiet) 14.dp else 22.dp).testTag("kfzoom:${anim.key}")
                .pointerInput(Unit) {
                    var lastTap = 0L
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (down.uptimeMillis - lastTap < viewConfiguration.doubleTapTimeoutMillis) { lastTap = 0L; haptics.tick(); v.reset(); return@awaitEachGesture }
                        val w = size.width.toFloat()
                        val grab = 16.dp.toPx()
                        val x0 = v.a * w; val x1 = v.b * w
                        val x = down.position.x
                        // 1 = left end, 2 = right end, 3 = pan, 0 = beside the thumb
                        val mode = when {
                            abs(x - x0) < grab && abs(x - x0) <= abs(x - x1) -> 1
                            abs(x - x1) < grab -> 2
                            x in x0..x1 -> 3
                            else -> 0
                        }
                        if (mode == 0) { val ww = v.b - v.a; v.set(x / w - ww / 2, x / w + ww / 2) }
                        val a0 = v.a; val b0 = v.b
                        var moved = false
                        // a tick at each twentieth of the clip an end (or the whole thumb) passes
                        var steps = (v.a * 20).toInt() to (v.b * 20).toInt()
                        down.consume()
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val df = (c.position.x - down.position.x) / w
                            if (abs(c.position.x - down.position.x) > viewConfiguration.touchSlop / 2) moved = true
                            when (mode) {
                                1 -> v.set((a0 + df).coerceAtMost(b0 - KfView.MIN_SPAN), b0)
                                2 -> v.set(a0, (b0 + df).coerceAtLeast(a0 + KfView.MIN_SPAN))
                                else -> v.set(a0 + df, b0 + df)
                            }
                            val now = (v.a * 20).toInt() to (v.b * 20).toInt()
                            if (now != steps) { haptics.tick(); steps = now }
                            c.consume()
                        }
                        if (!moved && mode != 0) lastTap = down.uptimeMillis
                    }
                }
        ) {
            val h = size.height
            val r = CornerRadius(h / 2)
            // (quiet: all gray – the thumb a lighter gray, the playhead white)
            val tick = if (quiet) K.OnSurfaceVar.copy(alpha = 0.6f) else K.PrimarySoft.copy(alpha = 0.6f)
            val thumb = if (quiet) K.Outline.copy(alpha = 0.28f) else K.PrimaryContainer.copy(alpha = 0.85f)
            val edge = if (quiet) K.Outline else K.PrimarySoft
            drawRoundRect(if (quiet) K.SurfaceHighest else K.SurfaceHigh, Offset(0f, h * 0.25f), Size(size.width, h * 0.5f), CornerRadius(h / 4))
            // the keyframes over the whole clip, as small ticks
            for (k in a.keys) {
                val kx = a.frac(k.t) * size.width
                drawRect(tick, Offset(kx - 1f, h * 0.3f), Size(2f, h * 0.4f))
            }
            val x0 = v.a * size.width; val x1 = v.b * size.width
            drawRoundRect(thumb, Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(6.dp.toPx()), h), r)
            drawRoundRect(edge, Offset(x0, 0f), Size((x1 - x0).coerceAtLeast(6.dp.toPx()), h), r, style = Stroke((if (quiet) 1f else 1.5f).dp.toPx()))
            // grips at the ends
            for (gx in listOf(x0 + 5.dp.toPx(), x1 - 5.dp.toPx())) drawLine(edge, Offset(gx, h * 0.3f), Offset(gx, h * 0.7f), (if (quiet) 1.5f else 2f).dp.toPx())
            val ph = a.frac(a.playhead) * size.width
            drawRect(if (quiet) K.OnSurface else K.Primary, Offset(ph - 1.dp.toPx(), 0f), Size(2.dp.toPx(), h))
        }
        if (!quiet) Spacer(Modifier.width(GRAPH_TRAIL))
    }
}

private fun DrawScope.keyShape(path: Path, c: Offset, interp: String, selected: Boolean) {
    val r = (if (selected) 7f else 6f) * density
    val fill = if (selected) K.Primary else K.Bg
    path.reset()
    when (interp) {
        "Hold" -> { path.addRect(androidx.compose.ui.geometry.Rect(c.x - r * 0.8f, c.y - r * 0.8f, c.x + r * 0.8f, c.y + r * 0.8f)) }
        "Linear" -> { path.moveTo(c.x, c.y - r); path.lineTo(c.x + r, c.y); path.lineTo(c.x, c.y + r); path.lineTo(c.x - r, c.y); path.close() }
        else -> { path.addOval(androidx.compose.ui.geometry.Rect(c, r * 0.85f)) }
    }
    drawPath(path, fill)
    drawPath(path, K.Primary, style = Stroke(2f * density))
}

@Composable
internal fun SmallIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, tag: String, filled: Boolean = false, onClick: () -> Unit) {
    val bg by animateColorAsState(if (filled) K.Primary else Color.Transparent, label = "kfb")
    Box(
        Modifier.size(34.dp).clip(RoundedCornerShape(17.dp)).background(bg)
            .clickable(enabled = enabled, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = if (filled) K.OnPrimary else if (enabled) K.OnSurface else K.OutlineVar, modifier = Modifier.size(18.dp)) }
}

/** The value of component [c] at timeline time [t] over keyframes sorted by time – the engine's curve ([reversed]: see segmentValue). */
internal fun List<UiKf>.graphValueAt(t: Float, c: Int, reversed: Boolean = false, box: Boolean = false): Double? {
    if (isEmpty()) return null
    if (t <= first().t) return first().v.getOrNull(c)
    if (t >= last().t) return last().v.getOrNull(c)
    val i = indexOfLast { it.t <= t }.coerceIn(0, size - 2)
    val a = this[i]; val b = this[i + 1]
    val va = a.v.getOrNull(c) ?: return null
    val vb = b.v.getOrNull(c) ?: return va
    val u = if (b.t > a.t) ((t - a.t) / (b.t - a.t)).toDouble() else 1.0
    if (box) return boxSegment(va, vb, u, if (reversed) b.interp else a.interp, reversed)
    return se.gendut.klipp.engine.segmentValue(va, vb, u, reversed, a.interp, a.inInf, a.outInf, b.interp, b.inInf, b.outInf)
}

/**
 * A crop's or a mask's segment at [p] (0..1 along the timeline), as LayerMask.at blends it: by its media-earlier
 * keyframe's [interp] alone (the right one on a [reversed] clip) – a hold keeps that one's value, smooth is smoothstep
 * (symmetric, so the same either way round), else linear.
 */
internal fun boxSegment(va: Double, vb: Double, p: Double, interp: String, reversed: Boolean): Double {
    if (interp == "Hold") return if (reversed && p > 0.0) vb else va
    val u = p.coerceIn(0.0, 1.0)
    val e = if (interp == "Bezier") u * u * (3 - 2 * u) else u
    return va + (vb - va) * e
}

/**
 * How far chosen keyframes at [times] move when one of them is dragged [dt]: no further than keeps them all between the
 * clip's [start] and its last frame ([end] = lastFrame), so they keep their spacing (none already outside moves further out).
 */
internal fun groupShift(times: List<Float>, dt: Float, start: Float, end: Float): Float {
    if (times.isEmpty()) return 0f
    val lo = minOf(0f, start - times.min()); val hi = maxOf(0f, end - times.max())
    return dt.coerceIn(lo, hi)
}

/**
 * How far chosen keyframes' values [vs] (one component) move when one of them is dragged [dv]: no further than keeps them
 * all within [limits], so the curve keeps its shape.
 */
internal fun groupLift(vs: List<Double>, dv: Double, limits: ClosedFloatingPointRange<Double>?): Double {
    if (vs.isEmpty() || limits == null) return dv
    val lo = minOf(0.0, limits.start - vs.min()); val hi = maxOf(0.0, limits.endInclusive - vs.max())
    return dv.coerceIn(lo, hi)
}

/** A typed value ("12,5", "−3", "40 %"): the number, or null. A decimal comma counts as a point; [unit] may follow. */
internal fun parseKfNumber(text: String, unit: String = ""): Double? {
    var t = text.trim().replace('\u2212', '-').replace(',', '.').replace(" ", "")
    val u = unit.trim()
    if (u.isNotEmpty() && t.endsWith(u)) t = t.dropLast(u.length)
    if (t.isEmpty() || t == "-" || t == ".") return null
    return t.toDoubleOrNull()?.takeIf { it.isFinite() }
}

/** The value range the graph shows: the keyframes' values with some air (a flat curve gets a band around it). */
internal fun graphRange(keys: List<UiKf>): Pair<Double, Double> {
    val vs = keys.flatMap { it.v }.filter { it.isFinite() }
    if (vs.isEmpty()) return 0.0 to 1.0
    val lo = vs.min(); val hi = vs.max()
    val pad = if (hi - lo < 1e-6) kotlin.math.max(1.0, kotlin.math.abs(hi) * 0.1) else (hi - lo) * 0.15
    return (lo - pad) to (hi + pad)
}

/** [range] moved by [by] (value units): the scale on the graph's left side dragged. */
internal fun panRange(range: Pair<Double, Double>, by: Double): Pair<Double, Double> = (range.first + by) to (range.second + by)

/**
 * [range] [factor] times as wide around its middle (the zoom strip on the graph's right edge): at least a ten-thousandth
 * of its size (a flat curve can't zoom into nothing), at most a million wide.
 */
internal fun zoomRange(range: Pair<Double, Double>, factor: Double): Pair<Double, Double> {
    val mid = (range.first + range.second) / 2
    val half = ((range.second - range.first) / 2 * factor).coerceIn(maxOf(1e-4, abs(mid) * 1e-4), 5e5)
    return (mid - half) to (mid + half)
}

/** [range] grown to show [v] (a point dragged past the top or bottom: the scale follows, the point stays in sight). */
internal fun rangeShowing(range: Pair<Double, Double>, v: Double): Pair<Double, Double> {
    val air = (range.second - range.first) * 0.04
    return when {
        v > range.second -> range.first to v + air
        v < range.first -> v - air to range.second
        else -> range
    }
}

/**
 * The value graph under a lane (as FilmCraft's Effect Controls graph): the property's curve over the visible part of the
 * clip (the lanes' zoom), keyframes as points, eased sides with flat handles whose length is the influence. Drag a point
 * up/down = its value, sideways = its time (catching on other properties' keyframes), drag a handle sideways = its
 * influence (longer = softer), drag elsewhere = move the playhead.
 * Position draws x and y; the handles sit on x (both share the influence).
 */
@Composable
internal fun KfGraph(
    anim: AnimUi, lead: androidx.compose.ui.unit.Dp = LANE_START, height: androidx.compose.ui.unit.Dp = 150.dp, modifier: Modifier = Modifier,
    /** Drawn right under the graph, above its hint (within the graph's side padding). */
    under: @Composable () -> Unit = {},
    /**
     * The value zoom strip beside the graph (in [GRAPH_TRAIL]); without it (the clip sheet: Fit, − + and a pinch) the
     * graph ends [trail] before the edge, as its lanes do.
     */
    zoomStrip: Boolean = true,
    trail: androidx.compose.ui.unit.Dp = GRAPH_TRAIL,
    /** The playhead drawn in the graph (the clip sheet draws one line across its lanes and graph instead). */
    playhead: Boolean = true,
    /** A double tap in the graph (the clip sheet: the curve over the whole sheet, or back). */
    onDoubleTap: (() -> Unit)? = null,
    /**
     * Keyframes can be chosen together (the clip sheet, with [AnimUi.onEdits]): a long press on a point chooses it, a
     * long press beside the points draws a box that chooses those in it, a tap on a point while some are chosen adds or
     * drops it, a tap beside them lets them go. A chosen point dragged takes the others along – sideways in time, up or
     * down by the same amount.
     */
    choosing: Boolean = false,
) {
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val double by rememberUpdatedState(onDoubleTap)
    val canChoose by rememberUpdatedState(choosing && anim.onEdits != null)
    // what a drag changes, kept after release until the engine's keyframes arrive (no jump back)
    var value by remember { mutableStateOf<Triple<Long, Int, Double>?>(null) }
    var infl by remember { mutableStateOf<Triple<Long, Boolean, Double>?>(null) }
    // a point dragged sideways: its keyframe's new time (as a lane's keyframe moves)
    var retime by remember { mutableStateOf<Pair<Long, Float>?>(null) }
    // chosen points dragged: all of them moved in time, or one component's values moved by the same amount
    var shift by remember { mutableStateOf<GroupShift?>(null) }
    var lift by remember { mutableStateOf<GroupLift?>(null) }
    // the box a long press beside the points draws (what is in it is chosen on release)
    var boxSel by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    // the point marked (its keyframe's media time, its component): where points lie on top of each other a tap marks the
    // next of them, and a drag there takes the marked one
    var marked by remember { mutableStateOf<Pair<Long, Int>?>(null) }
    androidx.compose.runtime.LaunchedEffect(anim.key) { marked = null }
    androidx.compose.runtime.LaunchedEffect(anim.keys) { value = null; infl = null; retime = null; shift = null; lift = null }
    // a change let go is kept drawn until the keyframes arrive; nothing changed after all (a value the owner wouldn't
    // keep, a refused move): what the drag showed goes a moment later – it stayed until something else changed
    var settle by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    androidx.compose.runtime.LaunchedEffect(settle) {
        if (settle == 0) return@LaunchedEffect
        val v0 = value; val i0 = infl; val r0 = retime; val s0 = shift; val l0 = lift
        kotlinx.coroutines.delay(1500)
        // (only what that release left: a drag since has its own)
        if (value === v0) value = null; if (infl === i0) infl = null; if (retime === r0) retime = null
        if (shift === s0) shift = null; if (lift === l0) lift = null
    }
    val sortedState = rememberUpdatedState(remember(anim.keys) { anim.keys.sortedBy { it.t } })
    // the value scale stays put while the graph is open (a dragged point moves, not the axis); it only grows when a
    // value leaves it, so the lowest point doesn't snap back to the bottom after every change
    var range by remember { mutableStateOf(graphRange(anim.keys)) }
    // (Fit: the values fitted to the keyframes – the view's time is fitted by the view itself)
    androidx.compose.runtime.LaunchedEffect(anim.view.fits) { if (anim.view.fits > 0) range = graphRange(anim.keys) }
    androidx.compose.runtime.LaunchedEffect(anim.keys) {
        val vs = anim.keys.flatMap { it.v }.filter { it.isFinite() }
        if (vs.isNotEmpty() && (vs.min() < range.first || vs.max() > range.second)) {
            val r = graphRange(anim.keys)
            range = minOf(r.first, range.first) to maxOf(r.second, range.second)
        }
    }
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(150, 195, 198, 208) } }
    val comps = sortedState.value.maxOfOrNull { it.v.size } ?: 1
    // a dragged handle's influence is kept by the keyframe's engine side (out = true), which on a reversed clip is the
    // other one than its side on the screen
    // read through state: the gesture handler lives across recompositions and must see the current keyframes
    fun shown(): List<UiKf> {
        val r = retime; val sh = shift
        val sorted = sortedState.value.let { l ->
            if (r == null && sh == null) l
            else l.map { k -> when {
                r != null && k.mt == r.first -> k.copy(t = r.second)
                sh != null && k.mt in sh.mts -> k.copy(t = k.t + sh.dt)
                else -> k
            } }.sortedBy { it.t }
        }
        val v = value; val h = infl; val lf = lift
        if (v == null && h == null && lf == null) return sorted
        return sorted.map { k ->
            var n = k
            if (v != null && k.mt == v.first) n = n.copy(v = n.v.toMutableList().also { l -> if (v.second < l.size) l[v.second] = v.third })
            if (lf != null && k.mt in lf.mts) n = n.copy(v = n.v.toMutableList().also { l -> if (lf.c < l.size) l[lf.c] = lf.of(l[lf.c], a.limits) })
            // (as they will be kept)
            if (n.v != k.v) a.keep?.let { kp -> n = n.copy(v = kp(k, n.v)) }
            if (h != null && k.mt == h.first) {
                n = if (h.second) n.copy(outInf = h.third) else n.copy(inInf = h.third)
                // a side without ease eases while its handle is dragged (as it will after release)
                val i = sorted.indexOf(k)
                se.gendut.klipp.engine.handleEase(mediaPrev(sorted, i, a.reversed)?.interp, k.interp, h.second)?.let { n = n.copy(interp = it) }
            }
            n
        }
    }
    Column(modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // the value scale beside the graph: a double tap fits it to the keyframes; a drag there scrolls the panel (only
            // a drag in the graph changes anything – two fingers there show other values)
            GraphScale(anim, range, lead, height, onFit = { range = graphRange(anim.keys) }, onZoom = { range = zoomRange(range, it) })
            Box(Modifier.weight(1f).height(height)) {
            Canvas(
                Modifier.fillMaxSize().clip(RoundedCornerShape(12.dp)).background(K.Deep).testTag("kfgraphview:${anim.key}")
                    .pointerInput(Unit) {
                        // (the last tap's release, for a double tap)
                        var lastTap = 0L
                        var lastTapAt = Offset.Zero
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            var upAt = down.uptimeMillis
                            val g = Geo(a, size.width.toFloat(), size.height.toFloat(), range)
                            val ks = shown()
                            val grab = 22.dp.toPx()
                            // a handle, a point (any component) or else the playhead
                            var handle: Triple<UiKf, Boolean, Float>? = null // key, right side on screen, segment px
                            var best = grab
                            val rev = a.reversed
                            // (no handles where nothing has an influence – a crop's or a mask's keyframes)
                            if (a.onInfluence != null) for ((i, k) in ks.withIndex()) {
                                val y = g.y(k.v.getOrNull(0) ?: continue)
                                val kx = g.x(k.t)
                                if (hasOut(ks, i, rev)) {
                                    val seg = g.x(ks[i + 1].t) - kx
                                    val d = kotlin.math.hypot(kx + seg * sideInfluence(k, true, rev).toFloat() - down.position.x, y - down.position.y)
                                    if (d < best) { best = d; handle = Triple(k, true, seg) }
                                }
                                if (hasIn(ks, i, rev)) {
                                    val seg = kx - g.x(ks[i - 1].t)
                                    val d = kotlin.math.hypot(kx - seg * sideInfluence(k, false, rev).toFloat() - down.position.x, y - down.position.y)
                                    if (d < best) { best = d; handle = Triple(k, false, seg) }
                                }
                            }
                            // the nearest of points and handles wins (a point beats a handle at the same distance); points on
                            // top of the nearest one (on the screen) are a stack: of those the marked one is taken
                            var point: Pair<UiKf, Int>? = null
                            var bestPoint = grab
                            val hits = ArrayList<Triple<UiKf, Int, Float>>()
                            for (k in ks) for (c in k.v.indices) {
                                val d = kotlin.math.hypot(g.x(k.t) - down.position.x, g.y(k.v[c]) - down.position.y)
                                if (d < grab) hits += Triple(k, c, d)
                            }
                            var stack: List<Pair<UiKf, Int>> = emptyList()
                            hits.minByOrNull { it.third }?.let { n ->
                                val at = Offset(g.x(n.first.t), g.y(n.first.v[n.second]))
                                val on = STACK_DP.dp.toPx()
                                stack = hits.filter { (Offset(g.x(it.first.t), g.y(it.first.v[it.second])) - at).getDistance() <= on }
                                    .map { it.first to it.second }.sortedWith(compareBy({ it.first.t }, { it.second }))
                                val m = marked
                                point = stack.firstOrNull { m != null && it.first.mt == m.first && it.second == m.second } ?: (n.first to n.second)
                                bestPoint = n.third
                            }
                            if (point != null && bestPoint <= best) handle = null else { point = null; stack = emptyList() }
                            // beside the points: on the playhead line a drag moves the playhead (it catches on the
                            // keyframes' times); anywhere else it moves the view – other times and values come into
                            // sight, with one finger or two. The graph keeps the drag: the panel scrolls beside it
                            val scrub = handle == null && point == null && abs(down.position.x - g.x(a.playhead)) < 16.dp.toPx()
                            // choosing several: what is chosen as the finger goes down; a long press on a point adds it, one
                            // beside the points (not on the playhead's line, not on a handle) draws a box
                            val choose = canChoose
                            var chosenMts = if (choose) a.view.chosen(a).map { it.mt }.toSet() else emptySet()
                            fun keepChosen() = a.view.select(a.key, ks.filter { it.mt in chosenMts }.map { it.t })
                            val longAt = down.uptimeMillis + viewConfiguration.longPressTimeoutMillis
                            var lastAt = down.uptimeMillis
                            var longPressed = false
                            var boxFrom: Offset? = null
                            down.consume()
                            var moved = false
                            var lastStep = Int.MIN_VALUE
                            var live = false
                            // what a drag has caught on (a keyframe's value or time): a tick each time it catches
                            val snapPx = 8.dp.toPx()
                            var caught: Any? = null
                            fun catch(on: Any?) { if (on != null && on != caught) haptics.tick(); caught = on }
                            var panIds: Set<androidx.compose.ui.input.pointer.PointerId>? = null
                            var panAt = Offset.Zero
                            // (two fingers: their spread across and up/down at the last event – a pinch zooms that way)
                            var spanAt = Offset.Zero
                            var cancelled = false
                            val startPlayhead = a.playhead
                            // (one finger: the view moves from where it went down – nothing lost under the slop)
                            var last = down.position
                            // (one finger: mostly up/down moves only the values, mostly sideways only the time – the
                            // ruler doesn't jitter while the values are scrolled; decided past the slop)
                            var axis = 0 // 0 = both, 1 = time only, 2 = values only
                            var axisSet = false
                            // (a point: mostly sideways past the slop moves its keyframe in time, else its value)
                            var sideways: Boolean? = null
                            val stops = if (point == null) emptyList() else a.view.snapTimes(a.key).filter { it >= a.clipStart && it <= a.clipEnd }.distinct()
                            fun pan(d: Offset) {
                                // (Geo's padding: the values span the height less 10 px at each end)
                                val unit = (range.second - range.first) / (size.height - 20f).coerceAtLeast(1f)
                                if (d.y != 0f) range = panRange(range, d.y * unit)
                                val v = a.view
                                if (d.x != 0f) v.pan(-d.x / size.width.coerceAtLeast(1) * (v.b - v.a))
                            }
                            try { while (true) {
                                val waitLong = choose && !moved && !longPressed && panIds == null && handle == null && !scrub
                                val ev = if (waitLong) withTimeoutOrNull((longAt - lastAt).coerceAtLeast(1)) { awaitPointerEvent() } else awaitPointerEvent()
                                if (ev == null) {
                                    // held still: the point is chosen (with those chosen before), or beside the points a box begins
                                    longPressed = true; haptics.confirm()
                                    val p0 = point
                                    if (p0 != null) { chosenMts = chosenMts + p0.first.mt; keepChosen() }
                                    else { boxFrom = down.position; boxSel = androidx.compose.ui.geometry.Rect(down.position, down.position) }
                                    continue
                                }
                                lastAt = ev.changes.firstOrNull()?.uptimeMillis ?: lastAt
                                val pressed = ev.changes.filter { it.pressed }
                                // (two fingers move the view even where the first one went down on the playhead line)
                                if (handle == null && point == null && boxFrom == null && (pressed.size >= 2 || panIds != null)) {
                                    // (all fingers up: done – no jump to where the first one was)
                                    if (pressed.isEmpty()) return@awaitEachGesture
                                    val ids = pressed.map { it.id }.toSet()
                                    val at = Offset(pressed.map { it.position.x }.average().toFloat(), pressed.map { it.position.y }.average().toFloat())
                                    val span = if (pressed.size >= 2) Offset(
                                        pressed.maxOf { it.position.x } - pressed.minOf { it.position.x },
                                        pressed.maxOf { it.position.y } - pressed.minOf { it.position.y },
                                    ) else Offset.Zero
                                    // (a finger more or fewer moves the mean: counted from the new mean)
                                    if (ids == panIds) {
                                        pan(at - panAt)
                                        // a pinch zooms the way the fingers are apart (fingers side by side zoom the time
                                        // only, one above the other the values only): spread = in, closer = out
                                        val far = 40.dp.toPx()
                                        if (span.x > far && spanAt.x > far) {
                                            val v = a.view
                                            v.zoomAround(v.a + (at.x / size.width.coerceAtLeast(1)) * (v.b - v.a), span.x / spanAt.x)
                                        }
                                        if (span.y > far && spanAt.y > far) range = zoomRange(range, (spanAt.y / span.y).toDouble())
                                    }
                                    panIds = ids; panAt = at; spanAt = span
                                    ev.changes.forEach { it.consume() }
                                    continue
                                }
                                // (the pointer lost, or the system taking the gesture away: called off – nothing saved)
                                val ch = ev.changes.firstOrNull { it.id == down.id } ?: run { cancelled = true; null } ?: break
                                if (!ch.pressed) { if (ev.isSystemCancel()) cancelled = true; upAt = ch.uptimeMillis; break }
                                if (!moved && (ch.position - down.position).getDistance() > viewConfiguration.touchSlop / 2) moved = true
                                // (kept before the slop too: the panel doesn't take it as a scroll)
                                if (!moved) { ch.consume(); continue }
                                val h = handle; val pt = point
                                // (a chosen point takes the other chosen ones along)
                                val grp = pt?.let { p -> if (p.first.mt in chosenMts) chosenMts else null }
                                val bf = boxFrom
                                when {
                                    bf != null -> boxSel = androidx.compose.ui.geometry.Rect(
                                        Offset(minOf(bf.x, ch.position.x), minOf(bf.y, ch.position.y)),
                                        Offset(maxOf(bf.x, ch.position.x), maxOf(bf.y, ch.position.y)),
                                    )
                                    h != null -> {
                                        val dx = if (h.second) ch.position.x - g.x(h.first.t) else g.x(h.first.t) - ch.position.x
                                        val ni = (dx / h.third.coerceAtLeast(1f)).toDouble().coerceIn(0.01, 1.0)
                                        val step = (ni * 20).toInt()
                                        if (step != lastStep) { if (lastStep != Int.MIN_VALUE) haptics.tick(); lastStep = step }
                                        infl = Triple(h.first.mt, engineOut(h.second, a.reversed), ni)
                                    }
                                    pt != null && (sideways ?: run {
                                        val dd = ch.position - down.position
                                        (abs(dd.x) > 2f * abs(dd.y)).also { sideways = it }
                                    }) -> {
                                        // the keyframe's time: it catches on another property's keyframe near the finger (the
                                        // line shows where, as a lane's), else whole frames inside the clip
                                        val x = ch.position.x
                                        val near = stops.minByOrNull { abs(g.x(it) - x) }?.takeIf { abs(g.x(it) - x) <= 10.dp.toPx() }
                                        val nt = near ?: snapFrame(g.t(x).coerceIn(a.clipStart, a.clipEnd))
                                        if (grp == null) {
                                            if (retime?.second != nt) { if (near != null && a.view.snapAt != near) haptics.confirm() else haptics.tick() }
                                            a.view.snapAt = near
                                            retime = pt.first.mt to nt
                                        } else {
                                            // all the chosen ones, as far as keeps them in the clip (their spacing kept)
                                            val dt = groupShift(ks.filter { it.mt in grp }.map { it.t }, nt - pt.first.t, a.clipStart, lastFrame(a.clipStart, a.clipEnd))
                                            val on = near?.takeIf { abs(pt.first.t + dt - it) < 1e-4f }
                                            if (shift?.dt != dt) { if (on != null && a.view.snapAt != on) haptics.confirm() else haptics.tick() }
                                            a.view.snapAt = on
                                            shift = GroupShift(grp, dt)
                                        }
                                    }
                                    pt != null -> {
                                        // (the value by the scale the drag began with: past the top or bottom the scale grows with it)
                                        // it catches on another keyframe's value of the same component near the finger
                                        val y = ch.position.y
                                        val near = ks.filter { if (grp != null) it.mt !in grp else it.mt != pt.first.mt }.mapNotNull { it.v.getOrNull(pt.second) }
                                            .minByOrNull { abs(g.y(it) - y) }?.takeIf { abs(g.y(it) - y) <= snapPx }
                                        catch(near)
                                        // (never past what the property can be: 100 % opacity is the top, a scale stops at 0)
                                        val nv = (near ?: g.v(y)).let { v0 -> a.limits?.let { v0.coerceIn(it) } ?: v0 }
                                            // (where it will be kept: a crop's edge stops at the other one)
                                            .let { v0 -> a.keep?.invoke(pt.first, pt.first.v.toMutableList().also { it[pt.second] = v0 })?.getOrNull(pt.second) ?: v0 }
                                        if (grp == null) {
                                            value = Triple(pt.first.mt, pt.second, nv)
                                            range = rangeShowing(range, nv)
                                        } else {
                                            // the chosen ones' values move by as much (as far as keeps them all within the limits)
                                            val vs = ks.filter { it.mt in grp }.mapNotNull { it.v.getOrNull(pt.second) }
                                            val dv = groupLift(vs, nv - pt.first.v[pt.second], a.limits)
                                            lift = GroupLift(grp, pt.second, dv, pt.first.v[pt.second] + dv)
                                            range = rangeShowing(rangeShowing(range, vs.min() + dv), vs.max() + dv)
                                        }
                                    }
                                    scrub -> {
                                        // the playhead catches on a keyframe's time near the finger
                                        val k = ks.minByOrNull { abs(g.x(it.t) - ch.position.x) }?.takeIf { abs(g.x(it.t) - ch.position.x) <= snapPx }
                                        catch(k?.mt)
                                        a.onJump(k?.t ?: snapFrame(g.t(ch.position.x)))
                                    }
                                    else -> {
                                        if (!axisSet) {
                                            val dd = ch.position - down.position
                                            axis = when { abs(dd.y) > 2f * abs(dd.x) -> 2; abs(dd.x) > 2f * abs(dd.y) -> 1; else -> 0 }
                                            axisSet = true
                                        }
                                        val d = ch.position - last
                                        pan(when (axis) { 1 -> Offset(d.x, 0f); 2 -> Offset(0f, d.y); else -> d })
                                        last = ch.position
                                    }
                                }
                                // the picture follows a dragged point's value or a handle (as under a slider)
                                if (h != null || (pt != null && sideways != true)) { a.onLive?.invoke(shown()); live = true }
                                ch.consume()
                            } } catch (e: kotlin.coroutines.cancellation.CancellationException) {
                                // (the graph went mid-drag: nothing saved, the dragged point back, the live picture gone)
                                value = null; infl = null; retime = null; shift = null; lift = null; boxSel = null; a.view.snapAt = null
                                if (live) a.onLiveDrop?.invoke()
                                throw e
                            }
                            // called off: the drag is undone – the point or handle back, the playhead where it was
                            a.view.snapAt = null
                            if (cancelled) {
                                value = null; infl = null; retime = null; shift = null; lift = null; boxSel = null
                                if (live) a.onLiveDrop?.invoke()
                                if (scrub && moved) a.onJump(startPlayhead)
                                return@awaitEachGesture
                            }
                            // a long press: what it chose stays chosen (no tap after it); a box drawn adds the points in it
                            if (longPressed && point == null) {
                                val r = boxSel
                                boxSel = null
                                if (r != null && moved) {
                                    val inside = ks.filter { k -> k.v.indices.any { c -> r.contains(Offset(g.x(k.t), g.y(k.v[c]))) } }
                                    if (inside.isNotEmpty()) { haptics.confirm(); chosenMts = chosenMts + inside.map { it.mt }; keepChosen() }
                                }
                                return@awaitEachGesture
                            }
                            if (longPressed && !moved) return@awaitEachGesture
                            val h = handle; val pt = point
                            // a second tap close to the first one, soon after it: the double tap's (after the tap's own jump);
                            // not while points are chosen – a tap there chooses – nor on points on top of each other: each tap
                            // there marks the next
                            val onStack = pt != null && stack.size > 1
                            if (onStack) lastTap = 0L
                            if (!moved && double != null && chosenMts.isEmpty() && !onStack) {
                                val twice = upAt - lastTap < viewConfiguration.doubleTapTimeoutMillis && (down.position - lastTapAt).getDistance() < 40.dp.toPx()
                                if (twice) {
                                    lastTap = 0L
                                    haptics.confirm(); double?.invoke()
                                    return@awaitEachGesture
                                }
                                lastTap = upAt; lastTapAt = down.position
                            }
                            when {
                                // (let go where it was – the same value, or a limit it already had: nothing to save, and
                                // the keyframes won't change, so what the drag showed goes now rather than staying)
                                h != null && moved -> infl?.let { (_, out, ni) ->
                                    haptics.confirm()
                                    val ease = se.gendut.klipp.engine.handleEase(mediaPrev(ks, ks.indexOf(h.first), a.reversed)?.interp, h.first.interp, out)
                                    val was = if (out) h.first.outInf else h.first.inInf
                                    if (abs(ni - was) < 1e-9 && (ease == null || ease == h.first.interp)) infl = null
                                    else { a.onInfluence?.invoke(h.first, if (out) null else ni, if (out) ni else null, ease); settle++ }
                                }
                                pt != null && moved && sideways == true && shift != null -> shift?.let { s ->
                                    haptics.confirm()
                                    if (abs(s.dt) < 1e-6f) shift = null
                                    else {
                                        val members = ks.filter { it.mt in s.mts }
                                        a.onEdits?.invoke(members.map { KfEdit(it.mt, t = it.t + s.dt) }); settle++
                                        // (the choice goes with them)
                                        a.view.select(a.key, members.map { it.t + s.dt })
                                        a.onJump(pt.first.t + s.dt)
                                    }
                                }
                                pt != null && moved && lift != null -> lift?.let { l ->
                                    haptics.confirm()
                                    if (abs(l.dv) < 1e-9) lift = null
                                    else {
                                        a.onEdits?.invoke(ks.filter { it.mt in l.mts }.map { k ->
                                            KfEdit(k.mt, v = k.v.toMutableList().also { vs -> if (l.c < vs.size) vs[l.c] = l.of(vs[l.c], a.limits) })
                                        })
                                        settle++
                                    }
                                }
                                pt != null && moved && sideways == true -> retime?.let { (_, nt) ->
                                    haptics.confirm()
                                    if (abs(nt - pt.first.t) < 1e-6f) retime = null
                                    else { a.onMove(pt.first, nt); a.onJump(nt); settle++ }
                                }
                                pt != null && moved -> value?.let { (_, c, nv) ->
                                    haptics.confirm()
                                    marked = pt.first.mt to c
                                    if (abs(nv - pt.first.v[c]) < 1e-9) value = null
                                    else { a.onValue?.invoke(pt.first, pt.first.v.toMutableList().also { it[c] = nv }); settle++ }
                                }
                                // (while some are chosen: a tap on a point adds it or drops it)
                                pt != null && chosenMts.isNotEmpty() -> {
                                    haptics.tick()
                                    chosenMts = if (pt.first.mt in chosenMts) chosenMts - pt.first.mt else chosenMts + pt.first.mt
                                    keepChosen()
                                }
                                pt != null -> {
                                    haptics.tick()
                                    // the point tapped is marked; tapped again where several lie on top of each other: the next of them
                                    val m = marked
                                    val again = m != null && m.first == pt.first.mt && m.second == pt.second
                                    val i = stack.indexOfFirst { it.first.mt == pt.first.mt && it.second == pt.second }
                                    val next = if (again && stack.size > 1 && i >= 0) stack[(i + 1) % stack.size] else pt
                                    marked = next.first.mt to next.second
                                    a.onJump(next.first.t)
                                }
                                h == null && !moved -> { if (chosenMts.isNotEmpty()) a.view.clearSel(); marked = null; a.onJump(snapFrame(g.t(down.position.x))) }
                            }
                            if (live) a.onLive?.invoke(null)
                        }
                    }
            ) {
                val g = Geo(anim, size.width, size.height, range)
                val ks = shown()
                // grid: a line at each round value the scale names (zero a little brighter)
                for (gv in valueTicks(range, size.height / 30.dp.toPx())) {
                    val gy = g.y(gv)
                    drawRect(K.Outline.copy(alpha = if (gv == 0.0) 0.6f else 0.32f), Offset(0f, gy - 0.5f.dp.toPx()), Size(size.width, 1.dp.toPx()))
                }
                val step = 3.dp.toPx()
                // (the later curves under the first, wider: where two have the same values both colors still show – the
                // first's in the middle, the other's at its sides)
                fun under(c: Int) = c * 3.dp.toPx()
                for (c in comps - 1 downTo 0) {
                    val path = Path()
                    var x = 0f
                    var first = true
                    while (x <= size.width + step) {
                        val t = g.t(x.coerceAtMost(size.width))
                        val v = ks.graphValueAt(t, c, anim.reversed, anim.boxEase)
                        if (v != null) { val y = g.y(v); if (first) path.moveTo(x, y) else path.lineTo(x, y); first = false }
                        x += step
                    }
                    drawPath(path, graphColor(c), style = Stroke(2.dp.toPx() + under(c)))
                }
                // handles (on the first component's curve): light = the side eases, small gray = linear (drag it to ease)
                fun handle(kx: Float, hx: Float, y: Float, eased: Boolean) {
                    drawLine(K.OnSurfaceVar.copy(alpha = if (eased) 0.6f else 0.3f), Offset(kx, y), Offset(hx, y), 1.5f * density)
                    if (eased) drawCircle(K.PrimarySoft, 5.dp.toPx(), Offset(hx, y))
                    else drawCircle(K.Outline, 3.5f.dp.toPx(), Offset(hx, y))
                }
                val rev = anim.reversed
                if (anim.onInfluence != null) for ((i, k) in ks.withIndex()) {
                    val y = g.y(k.v.getOrNull(0) ?: continue)
                    val kx = g.x(k.t)
                    if (hasOut(ks, i, rev)) handle(kx, kx + (g.x(ks[i + 1].t) - kx) * sideInfluence(k, true, rev).toFloat(), y, sideEases(ks, i, true, rev))
                    if (hasIn(ks, i, rev)) handle(kx, kx - (kx - g.x(ks[i - 1].t)) * sideInfluence(k, false, rev).toFloat(), y, sideEases(ks, i, false, rev))
                }
                // keyframes as squares (the keyframe at the playhead filled; chosen ones filled and ringed)
                val here = anim.atPlayhead?.mt
                val chosenNow = if (choosing) anim.view.chosen(anim).map { it.mt }.toSet() else emptySet()
                val half = 5.dp.toPx()
                // (the marked point last, on top of any under it: ringed)
                val mk = marked?.let { m -> ks.firstOrNull { it.mt == m.first }?.takeIf { m.second < it.v.size }?.let { it to m.second } }
                val order = ks.flatMap { k -> k.v.indices.reversed().map { k to it } }.let { l -> if (mk == null) l else l.filter { it.first.mt != mk.first.mt || it.second != mk.second } + mk }
                for ((k, c) in order) {
                    val center = Offset(g.x(k.t), g.y(k.v[c]))
                    val isMarked = mk != null && k.mt == mk.first.mt && c == mk.second
                    val hc = if (isMarked) half + 1.dp.toPx() else half + under(c)
                    val tl = Offset(center.x - hc, center.y - hc)
                    val sq = Size(hc * 2, hc * 2)
                    val col = graphColor(c)
                    val on = k.mt in chosenNow
                    drawRect(if (k.mt == here || on || isMarked) col else K.Bg, tl, sq)
                    drawRect(if (isMarked) K.OnSurface else col, tl, sq, style = Stroke(2.dp.toPx()))
                    if (on) {
                        val o = 4.dp.toPx()
                        drawRect(K.OnSurface, Offset(tl.x - o, tl.y - o), Size(sq.width + 2 * o, sq.height + 2 * o), style = Stroke(1.5f.dp.toPx()))
                    }
                }
                boxSel?.let { r ->
                    drawRect(K.Primary.copy(alpha = 0.14f), r.topLeft, r.size)
                    drawRect(K.Primary, r.topLeft, r.size, style = Stroke(1.dp.toPx()))
                }
                if (playhead) {
                    val ph = g.x(anim.playhead)
                    drawRect(K.Primary.copy(alpha = 0.8f), Offset(ph - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                }
            }
            // the value under the finger while a point or handle is dragged, in the graph's corner
            val v = value; val h = infl; val lf = lift
            val txt = when {
                v != null -> anim.format(v.third.toFloat())
                lf != null -> anim.format(lf.at.toFloat())
                h != null -> stringResource(R.string.keyframeui_influence, Math.round(h.third * 100).toInt())
                else -> ""
            }
            Text(txt, color = K.OnSurface, fontSize = 12.sp, maxLines = 1, softWrap = false,
                modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).then(if (txt.isEmpty()) Modifier else Modifier.clip(RoundedCornerShape(6.dp)).background(K.Bg.copy(alpha = 0.75f)).padding(horizontal = 6.dp, vertical = 1.dp)).testTag("kfgraphvalue"))
            }
            // the value zoom beside the graph: up = finer, down = wider; a double tap fits the scale to the keyframes
            if (zoomStrip) GraphZoom(anim, height, onZoom = { range = zoomRange(range, it) }, onFit = { range = graphRange(anim.keys) })
            else Spacer(Modifier.width(trail))
        }
        // right under the graph (the clip sheet: the lanes' zoom bar)
        under()
    }
}

/** Points closer than this on the screen lie on top of each other in a graph (a tap there marks the next of them). */
private const val STACK_DP = 8f

/**
 * The graph's value zoom, in the [GRAPH_TRAIL] beside it: a track with + (finer) at the top and − (wider) at the bottom.
 * Dragged up or down it zooms the scale around its middle ([onZoom]: the factor); a double tap fits it ([onFit]).
 */
@Composable
private fun GraphZoom(anim: AnimUi, height: androidx.compose.ui.unit.Dp, onZoom: (Double) -> Unit, onFit: () -> Unit) {
    val zoom by rememberUpdatedState(onZoom)
    val fit by rememberUpdatedState(onFit)
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(190, 195, 198, 208); textAlign = android.graphics.Paint.Align.CENTER } }
    Canvas(
        Modifier.width(GRAPH_TRAIL).height(height).testTag("kfgraphzoom:${anim.key}")
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { fit() }) }
            .pointerInput(Unit) {
                val per = 90.dp.toPx()
                detectVerticalDragGestures { ch, dy -> ch.consume(); zoom(kotlin.math.exp(dy / per).toDouble()) }
            }
    ) {
        val zx = size.width / 2 + 2.dp.toPx()
        drawLine(K.OutlineVar, Offset(zx, 24.dp.toPx()), Offset(zx, size.height - 24.dp.toPx()), 3.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        drawContext.canvas.nativeCanvas.run {
            paint.textSize = 15.sp.toPx()
            drawText("+", zx, 16.dp.toPx(), paint)
            drawText("\u2212", zx, size.height - 4.dp.toPx(), paint)
        }
    }
}

/**
 * The graph's value scale, in the [lead] beside it: the round values of the grid at their heights, on a track.
 * Dragged up with a thumb it zooms the values in (finer), down out (wider) – [onZoom]: the factor, around the middle;
 * a double tap fits it to the keyframes ([onFit]).
 */
@Composable
private fun GraphScale(anim: AnimUi, range: Pair<Double, Double>, lead: androidx.compose.ui.unit.Dp, height: androidx.compose.ui.unit.Dp,
                       onFit: () -> Unit, onZoom: (Double) -> Unit) {
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val fit by rememberUpdatedState(onFit)
    val zoom by rememberUpdatedState(onZoom)
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(215, 205, 208, 216); textAlign = android.graphics.Paint.Align.RIGHT } }
    val rangeNow by rememberUpdatedState(range)
    Canvas(
        Modifier.width(lead).height(height).testTag("kfgraphscale:${anim.key}")
            .pointerInput(Unit) {
                var lastUp = 0L
                val per = 90.dp.toPx()
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    // only the numbers and the track zoom (from the widest number, at least 48 dp): the black to their
                    // left is the panel's – a drag there scrolls between the properties
                    paint.textSize = 10.sp.toPx()
                    val widest = valueTicks(rangeNow, size.height / 30.dp.toPx()).maxOfOrNull { paint.measureText(a.format(it.toFloat())) } ?: 0f
                    val zone = maxOf(48.dp.toPx(), widest + 12.dp.toPx() + 8.dp.toPx())
                    if (down.position.x < size.width - zone) return@awaitEachGesture
                    var dragging = false
                    var lastY = down.position.y
                    var startY = lastY
                    var lastStep = 0
                    while (true) {
                        val ev = awaitPointerEvent()
                        val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!c.pressed) {
                            if (!dragging && !ev.isSystemCancel()) {
                                if (c.uptimeMillis - lastUp < viewConfiguration.doubleTapTimeoutMillis) { lastUp = 0L; haptics.tick(); fit() } else lastUp = c.uptimeMillis
                            }
                            break
                        }
                        // (kept from the start: the panel doesn't scroll from here)
                        c.consume()
                        if (!dragging && abs(c.position.y - down.position.y) > viewConfiguration.touchSlop) { dragging = true; lastY = c.position.y; startY = lastY; haptics.tick() }
                        if (dragging) {
                            zoom(kotlin.math.exp((c.position.y - lastY) / per).toDouble()); lastY = c.position.y
                            // a tick at each quarter more or less zoom (from where the drag began)
                            val step = kotlin.math.floor((c.position.y - startY) / (per * kotlin.math.ln(1.25f))).toInt()
                            if (step != lastStep) { haptics.tick(); lastStep = step }
                        }
                    }
                }
            }
    ) {
        val pad = 10f
        fun y(v: Double) = (pad + (1 - (v - range.first) / (range.second - range.first)) * (size.height - 2 * pad)).toFloat()
        val tx = size.width - 4.dp.toPx()
        drawLine(K.OutlineVar.copy(alpha = 0.7f), Offset(tx, 6.dp.toPx()), Offset(tx, size.height - 6.dp.toPx()), 2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round)
        val ticks = valueTicks(range, size.height / 30.dp.toPx())
        // a notch on the track at each value named
        for (v in ticks) drawRect(K.Outline.copy(alpha = 0.7f), Offset(tx - 5.dp.toPx(), y(v) - 0.5f.dp.toPx()), Size(5.dp.toPx(), 1.dp.toPx()))
        drawContext.canvas.nativeCanvas.run {
            paint.textSize = 10.sp.toPx()
            val right = size.width - 12.dp.toPx()
            val half = 3.5f.sp.toPx()
            for (v in ticks) drawText(anim.format(v.toFloat()), right, (y(v) + half).coerceIn(10.sp.toPx() - 2f, size.height), paint)
        }
    }
}

/**
 * The round values in [range] for a grid of about [lines] lines (1, 2, 2.5 or 5 times a power of ten apart), so the
 * scale's labels and the graph's lines are at the same, readable values.
 */
internal fun valueTicks(range: Pair<Double, Double>, lines: Float): List<Double> {
    val span = range.second - range.first
    if (!(span > 0) || !span.isFinite()) return emptyList()
    val want = lines.coerceIn(2f, 12f)
    val p = Math.pow(10.0, kotlin.math.floor(kotlin.math.log10(span / want)))
    // (the round step whose count of lines is nearest the one asked for)
    val step = listOf(1.0, 2.0, 2.5, 5.0, 10.0, 20.0).map { it * p }.minBy { abs(span / it - want) }
    val first = kotlin.math.ceil(range.first / step) * step
    return generateSequence(first) { it + step }.takeWhile { it <= range.second + step * 1e-6 }.take(40)
        .map { if (abs(it) < step * 1e-6) 0.0 else it }.toList()
}

/**
 * The segment from keyframe [i] to the next (timeline order) is a hold: the engine holds a segment by its media-earlier
 * keyframe's interpolation, which on a [reversed] clip is the right one.
 */
internal fun holds(ks: List<UiKf>, i: Int, reversed: Boolean = false) = (if (reversed) ks[i + 1] else ks[i]).interp == "Hold"

/** Keyframe [i] has a handle on its right: there is a next keyframe and the segment isn't a hold (a step has no curve). */
internal fun hasOut(ks: List<UiKf>, i: Int, reversed: Boolean = false) = i < ks.size - 1 && !holds(ks, i, reversed)

/** Keyframe [i] has a handle on its left: there is a previous keyframe and that segment isn't a hold. */
internal fun hasIn(ks: List<UiKf>, i: Int, reversed: Boolean = false) = i > 0 && !holds(ks, i - 1, reversed)

/** A handle on a keyframe's [right] side on screen is its engine out side (else in) – the other way round on a [reversed] clip. */
internal fun engineOut(right: Boolean, reversed: Boolean) = right != reversed

/** The keyframe before [i] in media time (its Bezier can ease [i]'s incoming side): the right neighbour on a [reversed] clip. */
internal fun mediaPrev(ks: List<UiKf>, i: Int, reversed: Boolean): UiKf? = if (reversed) ks.getOrNull(i + 1) else ks.getOrNull(i - 1)

/** The influence of keyframe [k]'s handle on its [right] (else left) side on screen. */
internal fun sideInfluence(k: UiKf, right: Boolean, reversed: Boolean) = if (engineOut(right, reversed)) k.outInf else k.inInf

/** Keyframe [i]'s [right] (else left) side on screen eases, as the engine evaluates the segment there. */
internal fun sideEases(ks: List<UiKf>, i: Int, right: Boolean, reversed: Boolean): Boolean =
    if (engineOut(right, reversed)) se.gendut.klipp.engine.easesOut(ks[i].interp)
    else se.gendut.klipp.engine.easesIn(mediaPrev(ks, i, reversed)?.interp ?: "Linear", ks[i].interp)

/** Chosen keyframes [mts] dragged sideways: moved [dt] in time together. */
private class GroupShift(val mts: Set<Long>, val dt: Float)

/** Chosen keyframes [mts] dragged up or down: component [c] moved by [dv] (the dragged point's value now [at]). */
private class GroupLift(val mts: Set<Long>, val c: Int, val dv: Double, val at: Double) {
    fun of(v: Double, limits: ClosedFloatingPointRange<Double>?) = (v + dv).let { x -> limits?.let { x.coerceIn(it) } ?: x }
}

/** Graph geometry: timeline time ↔ x through the lanes' zoom, value ↔ y over [range]. */
private class Geo(val anim: AnimUi, val w: Float, val h: Float, val range: Pair<Double, Double>) {
    private val span = (anim.clipEnd - anim.clipStart).coerceAtLeast(0.01f)
    private val v = anim.view
    private val pad = 10f
    fun x(t: Float) = ((t - anim.clipStart) / span - v.a) / (v.b - v.a) * w
    fun t(x: Float) = anim.clipStart + (v.a + (x / w).coerceIn(0f, 1f) * (v.b - v.a)) * span
    fun y(value: Double) = (pad + (1 - (value - range.first) / (range.second - range.first)) * (h - 2 * pad)).toFloat()
    fun v(y: Float) = range.first + (1 - ((y - pad) / (h - 2 * pad)).toDouble()) * (range.second - range.first)
}
