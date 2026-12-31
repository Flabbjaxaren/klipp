package se.gendut.klipp

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.magnifier
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.zIndex
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Height of an empty track's slim lane (dp). */
private const val SLIM_TRACK_DP = 16
/** A swipe down that leaves the touch slop within this time (ms) is a cut, not a move. */
internal const val KNIFE_MS = 160L

/**
 * Whether a swipe-down cut still cuts, from how far the finger is below where it went down ([dy], px): once it has been
 * more than [arm] down, bringing it back up to within [back] of the start (or above) takes the cut back – letting go
 * there cuts nothing – and down past [arm] again cuts again. (Between the two it stays as it was: no flicker.)
 */
internal class KnifeBack(private val back: Float, private val arm: Float) {
    var on = true
        private set
    private var deep = false

    /** The finger is [dy] px below where it went down; true when that changed whether it cuts. */
    fun update(dy: Float): Boolean {
        val was = on
        if (dy > arm) { deep = true; on = true } else if (deep && dy < back) on = false
        return on != was
    }

    companion object {
        /** Back up to within this of where the finger went down (about a fingertip): the cut is taken back. */
        val BACK = 12.dp
        /** Down past this again: it cuts again. */
        val ARM = 28.dp
        fun of(d: androidx.compose.ui.unit.Density) = with(d) { KnifeBack(BACK.toPx(), ARM.toPx()) }
    }
}

/** The platform magnifier (Android 9+; not in the JVM test environment, which has no surfaces for it). */
private val LOUPE = Build.VERSION.SDK_INT >= 28 && Build.FINGERPRINT != "robolectric"

/**
 * SELECT move, RIPPLE ripple, RAZOR razor, TRIM trim (slip on the clip, roll on the edit point); POSITION (the magnetic
 * timeline's, in place of Ripple there: its trims ripple anyway) moves storyline clips over what is there, leaving gap clips.
 */
enum class Tool { SELECT, RIPPLE, RAZOR, TRIM, POSITION }

/** The tool moves and trims clips (as opposed to cutting, slipping or rolling). */
val Tool.moves: Boolean get() = this == Tool.SELECT || this == Tool.RIPPLE || this == Tool.POSITION

class Haptics(private val view: View) {
    companion object {
        /** Haptic feedback on touch (setting). */
        @Volatile var enabled = true
    }
    fun tick() {
        if (!enabled) return
        view.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK else HapticFeedbackConstants.CLOCK_TICK
        )
    }
    fun confirm() {
        if (!enabled) return
        view.performHapticFeedback(
            if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY
        )
    }
    fun heavy() { if (enabled) view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS) }
    /** A button pressed: the key click (a tick is too faint on many phones to be felt under a finger lifting off). */
    fun press() { if (enabled) view.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY) }
}

@Composable
fun rememberHaptics(): Haptics {
    val view = LocalView.current
    return remember(view) { Haptics(view) }
}

private class ClipAnim(start: Float, len: Float, track: Float, appear: Float) {
    val start = Animatable(start)
    val len = Animatable(len)
    val track = Animatable(track)
    val lift = Animatable(0f)
    val appear = Animatable(appear)
    val pulse = Animatable(1f)
    /** 1 = the clip is dragged out of the timeline and will be deleted on release. */
    val doom = Animatable(0f)
    /**
     * The clip's start edge is being trimmed (or was, until the engine's reply): what is cut off is at the start, so the
     * waveform and filmstrip keep their material where it is while [len] changes (see liveSourceSpan).
     */
    var leftEdge by mutableStateOf(false)
    /** The track (id) the clip was last shown on: the same track on a new row (rows shifted) snaps there, no slide. */
    var rowId: Long? = null
}

// A gesture can outlive a lock change or one of the clips it started on.
private fun UiTransition.editable(state: EditorState, before: Map<Long, Clip>): Boolean {
    fun present(id: Long?) = id == null || (before[id]?.track == track && state.clipsById[id] == before[id] && id !in state.removing)
    return !state.locked(track) && present(from) && present(to)
}

private sealed interface Hit {
    data class Body(val id: Long) : Hit
    data class TrimL(val id: Long) : Hit
    data class TrimR(val id: Long) : Hit
    /** Edge of a transition (drag = change duration). */
    data class TransEdge(val original: UiTransition, val left: Boolean) : Hit { val id get() = original.id }
    /** Middle of a transition (tap = select). */
    data class TransBody(val id: Long) : Hit
    /** Fade handle in the selected clip's top corner (drag inward = fade in/out or cross dissolve). */
    data class Fade(val clip: Clip, val inEdge: Boolean, val original: UiTransition?) : Hit { val id get() = clip.id }
    /** The edit point between two adjacent clips (trim tool: roll). */
    data class Roll(val left: Long, val right: Long) : Hit
    /** A caption in the caption lane: edge (−1 = in, 1 = out) or the whole (0). */
    data class Cap(val id: Long, val edge: Int) : Hit
    /** Empty area in the caption lane. */
    data object CapLane : Hit
    /** A keyframe on an audio clip's volume line (volume lines on): drag = time and level, double tap = delete. */
    data class VolKey(val id: Long, val mt: Long) : Hit
    /** An audio clip's volume line: drag = the level (between the keyframes around the finger), tap = a keyframe. */
    data class VolLine(val id: Long) : Hit
    data object Ruler : Hit
    data object Empty : Hit
    /** An edge of the selected gap clip (magnetic timeline): drag = its length, what follows ripples. */
    data class GapEdge(val gap: MGap, val left: Boolean) : Hit
}

@Composable
fun Timeline(state: EditorState, tool: Tool, modifier: Modifier = Modifier, focus: Placement? = null) {
    val density = LocalDensity.current
    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // (simple mode: the clips' and tracks' badges – what was made in advanced mode)
    val gsNow = LocalGradeState.current
    var trackBadgeOpen by remember { mutableStateOf<Pair<Int, Badge>?>(null) }
    trackBadgeOpen?.let { (i, b) ->
        val act = remember(state, gsNow) { BadgeActions(state, gsNow) }
        val ts = state.trackStates.getOrNull(i) ?: TrackState()
        val audio = state.tracks.getOrNull(i)?.name?.drop(1)?.toIntOrNull()?.minus(1) ?: 0
        BadgeDialog(b,
            onToggle = if (b.canToggle) ({ act.toggleTrack(audio, ts); trackBadgeOpen = null }) else null,
            onRemove = { act.removeTrack(audio, ts); trackBadgeOpen = null },
            onOpen = { trackBadgeOpen = null; act.openTrack(audio) },
            onDismiss = { trackBadgeOpen = null })
    }

    // room for the track name and a button (eye/speaker) right in the header
    val headerW = 68.dp
    val headerPx = with(density) { headerW.toPx() }
    // the caption lane is fixed under the ruler (as in other editing programs) when the sequence has a caption track
    val rulerBaseH = 28.dp
    val captionLane = focus?.let { it.task == PanelTask.CAPTION } ?: state.showCaptionLane
    var laneHeight by remember { mutableFloatStateOf(1f) }
    val rulerBasePx = with(density) { rulerBaseH.toPx() }
    val focusNow by androidx.compose.runtime.rememberUpdatedState(focus)
    // Opened with a double tap on TXT: taller, and it springs there as a track does. 0 = closed, 100 = open (the spring
    // stops within a hundredth of its unit). Only the toggle animates: a lane that comes or goes, or gets other room, is
    // there at once – and a strip's lane is always high, whatever the timeline's own is.
    val laneOpen = remember(state) { Animatable(if (state.captionLaneOpen) 100f else 0f) }
    LaunchedEffect(laneOpen, state.captionLaneOpen) { laneOpen.animateTo(if (state.captionLaneOpen) 100f else 0f, Springs.settle()) }
    val laneRows by remember(state) { derivedStateOf { captionRows(state) } }
    // The lane's height is read where it is used – in layout, drawing and gestures – so header, tracks and touches follow
    // each frame of it together, and the timeline isn't composed anew for it. (Don't read these in composition but in a strip.)
    val laneFullPx by remember(state, density) { derivedStateOf {
        val strip = focusNow != null
        val room = if (laneHeight > 1f) with(density) { laneHeight.toDp().value } - rulerBaseH.value else Float.MAX_VALUE
        with(density) { captionLaneHeight(if (strip) 1 else laneRows.size, room, strip).dp.toPx() }
    } }
    val capPx by remember(state, density) { derivedStateOf {
        val strip = focusNow
        val shut = with(density) { CAPTION_LANE_DP.dp.toPx() }
        val open = laneOpen.value / 100f
        when {
            !(if (strip != null) strip.task == PanelTask.CAPTION else state.showCaptionLane) -> 0f
            strip != null -> laneFullPx
            open == 0f -> shut
            // (the spring swings past closed: with many rows by more than the lane is high)
            else -> (shut + (laneFullPx - shut) * open).coerceAtLeast(shut * 0.8f)
        }
    } }
    val rulerPx by remember(state, density) { derivedStateOf { rulerBasePx + capPx } }
    // Write's strip goes on down beside undo and redo: that much of its foot is empty ground, for dragging the timeline
    val barSpace = LocalBarSpace.current
    val footPx = if (focus?.inWrite == true) with(density) { barSpace.toPx() } else 0f
    // reused drawing objects (not new ones every frame during playback and scrolling)
    val scratchPath = remember { Path() }
    val scratchPath2 = remember { Path() }
    val lassoDash = remember(density) { with(density) { androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(8.dp.toPx(), 5.dp.toPx())) } }
    val gapDash = remember(density) { with(density) { androidx.compose.ui.graphics.PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 4.dp.toPx())) } }
    /** Text in the caption lane (one object, not a new one on every draw). */
    val uiContext = androidx.compose.ui.platform.LocalContext.current
    // (subpixel: the letters keep their places against each other while the lane's text grows)
    val capPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG or android.graphics.Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = android.graphics.Color.rgb(0xD8, 0xF5, 0xEC)
            Type.plainTypeface(uiContext)?.let { typeface = it; runCatching { fontVariationSettings = Type.variation(500) } }
        }
    }
    /** The time in the playhead's head. */
    val headPaint = remember { android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG) }
    /** Caption being dragged right now: (id, start, end) – shown until the engine's reply arrives. */
    var capDrag by remember { mutableStateOf<Triple<Long, Float, Float>?>(null) }
    /** Group move: the selected captions shifted by this much (s) – shown until the engine's reply arrives. */
    var capGroupDt by remember { mutableStateOf<Pair<Set<Long>, Float>?>(null) }
    /** Two captions shown with each other's text: the drag is over the neighbour's middle (until the engine's reply arrives). */
    var capSwap by remember { mutableStateOf<Pair<UiCaption, UiCaption>?>(null) }
    /** A caption being cut by a swipe down (until the engine's reply arrives). */
    var captionCutPreview by remember { mutableStateOf<CaptionCut?>(null) }
    /** The last tap on a caption: a second one soon after opens it for writing. */
    val capTap = remember(state) { arrayOfNulls<Pair<CaptionTap, UiCaption>>(1) }
    /** In Write: the last tap on an empty stretch of the lane. A second one soon after begins a new line there. */
    val gapTap = remember(state) { arrayOfNulls<GapTap>(1) }
    /** What a line being written is called in the lane until it has a text. */
    val newLineText = stringResource(R.string.caption_write_new)
    /** The opened lane's lines, broken once and not on every draw. */
    val capWraps = remember { CaptionLaneWraps() }
    LaunchedEffect(state.captions) { capWraps.clear(); capDrag = null; capGroupDt = null; capSwap = null; captionCutPreview = null }
    // the rows follow the sequence's tracks (read live: gestures and drawing always see the current rows)
    fun rows(): List<TrackDef> = state.tracks
    fun fullPxOf(i: Int): Float = with(density) { (rows().getOrNull(i)?.heightDp ?: 44).dp.toPx() }
    val slimPx = with(density) { SLIM_TRACK_DP.dp.toPx() }
    // track heights, animated, per track (by id: a track added on top moves the rows, each track keeps its height): an
    // empty track (other than V1/A1 and the target tracks) shrinks to a slim lane and opens while a clip is dragged over it
    val trackH = remember(density) { HashMap<Long, Animatable<Float, androidx.compose.animation.core.AnimationVector1D>>() }
    fun hAnim(i: Int): Animatable<Float, androidx.compose.animation.core.AnimationVector1D> {
        val id = rows().getOrNull(i)?.id ?: Long.MIN_VALUE
        return trackH.getOrPut(id) { Animatable(fullPxOf(i)) }
    }
    /** The track a dragged clip is over right now (a slim lane opens under it). */
    var hoverTrack by remember { mutableIntStateOf(-1) }
    /** The track (id) whose deletion is being confirmed. */
    var deleting by remember { mutableStateOf<Long?>(null) }
    deleting?.let { id ->
        val row = rows().indexOfFirst { it.id == id }
        if (row < 0) deleting = null
        else DeleteTrackDialog(rows()[row].name, { deleting = null }) { deleting = null; haptics.confirm(); state.deleteTrack(row) }
    }
    for (i in rows().indices) key(rows()[i].id) {
        val full = i == rows().v1Row || i == rows().a1Row || i == state.targetVideo || i == state.targetAudio || i == hoverTrack ||
            state.clips.any { it.track == i && it.id !in state.removing }
        // opened with a double tap: taller (an audio track has room for its volume line to be dragged; a video track the same)
        val tall = state.volOn(i) || state.isOpen(i)
        val target = if (!full) slimPx else if (tall) with(density) { OPEN_TRACK_DP.dp.toPx() } else fullPxOf(i)
        val anim = hAnim(i)
        LaunchedEffect(anim, target) { anim.animateTo(target, Springs.settle()) }
    }
    // read at use (in gestures and drawing), so they always follow the animated heights
    val focusedRows = remember(focus, state.tracks, state.clips, state.trackStates, state.targetAudio, if (focus == null) 0f else laneHeight, if (focus == null) 0f else rulerPx, footPx, density) {
        focus?.let {
            val room = with(density) { (laneHeight - rulerPx - footPx).toDp().value }
            // (beside the captions the sound's row is shown only where it can be read)
            if (it.task == PanelTask.CAPTION && room < STRIP_ROW_DP) listOf(-1) else placementLanes(it, room)
        }
    }
    val targetRow = focusedRows?.firstOrNull()
    val heightsPx: List<Float> = remember(trackH, rows().size, focusedRows, if (focus == null) 0f else laneHeight, if (focus == null) 0f else rulerPx, footPx) {
        if (focusedRows != null) {
            // (the TXT lane may take all the room: no rows then, not one a fraction of a pixel high)
            val h = ((laneHeight - rulerPx - footPx) / focusedRows.count { it >= 0 }.coerceAtLeast(1)).let { if (it < 1f) 0f else it }
            rows().indices.map { if (it in focusedRows) h else 0f }
        } else object : AbstractList<Float>() { override val size get() = rows().size; override fun get(index: Int) = hAnim(index).value }
    }
    val topsPx: List<Float> = remember(heightsPx, trackH) {
        object : AbstractList<Float>() {
            override val size get() = rows().size
            override fun get(index: Int): Float { var a = 0f; for (k in 0 until index) a += heightsPx[k]; return a }
        }
    }
    val snapPx = with(density) { playheadSnapReach.toPx() }
    val handlePx = with(density) { 18.dp.toPx() }
    val fadeZonePx = with(density) { 26.dp.toPx() }
    /** The fade dot sits this far inside its clip's top corner – or inside the fade's end, when there is one. */
    val fadeDotInsetPx = with(density) { 9.dp.toPx() }
    /** A fade dragged this close to nothing snaps to nothing (a short distance: short fades stay possible). */
    val fadeZeroPx = with(density) { 6.dp.toPx() }
    /** How far down from the clip's top its fade dots can be grabbed: the top 40 % of the track, between these two (on a
     *  low track the rest of the edge trims – the dots took nearly all of it). */
    val fadeTopPx = with(density) { 24.dp.toPx() }
    val fadeTopMinPx = with(density) { 14.dp.toPx() }
    /** A caption narrower than this has no edges to drag. */
    val capTrimPx = with(density) { 24.dp.toPx() }
    val transEdgePx = with(density) { 14.dp.toPx() }
    /** How far outside a transition its edge can be grabbed. */
    val transEdgeOutPx = with(density) { 6.dp.toPx() }
    /** A tap this close to the edit point selects it (instead of the clip). */
    val cutTapPx = with(density) { 14.dp.toPx() }
    // the + on an edit point without a transition: its size, and how wide both clips must be for it (as simple mode's)
    val plusArmPx = with(density) { 4.5.dp.toPx() }
    val plusRoomPx = with(density) { 40.dp.toPx() }
    /** Any clip's edge can be dragged (trim) within this distance inside the clip. */
    val edgePx = with(density) { 12.dp.toPx() }
    /** [TrimZone.inside] in pixels. */
    fun trimZonePx(width: Float, most: Float) = with(density) { TrimZone.inside(width.toDp(), most.toDp()).toPx() }
    /** A clip released this far above the tracks (or flung up) is deleted. */
    val minSpan = with(density) { 40.dp.toPx() } // pinch zoom: minimum finger distance
    /** Preview while a transition is dragged: (id, start, end, anchor, edit point); id −1 = new. */
    var transPreview by remember { mutableStateOf<UiTransition?>(null) }

    // zoom and scroll are kept in the editor's state (the timeline leaves the screen, they stay)
    val zoom = remember(state) { state.timelineZoom.also { if (it.floatValue <= 0f) it.floatValue = with(density) { 16.dp.toPx() } } }
    var pps by zoom // pixels per second
    var freeScroll by state.timelineScroll
    var laneWidth by remember { mutableFloatStateOf(1f) }
    // vertical scrolling (to reach the audio tracks when the source panel takes up space)
    val editorScrollY = remember { mutableFloatStateOf(0f) }
    val placementScrollY = remember { mutableFloatStateOf(0f) }
    var scrollY by (if (focus == null) editorScrollY else placementScrollY)
    // a video track is added on top: everything below moves down a row – the view follows, so the add buttons (under the
    // last track) stay where the finger is instead of sliding under the dock
    var addedOnTop by remember { mutableStateOf(false) }
    // room under the last row: the add-track buttons (36 dp) and the floating dock / undo pill (~84 dp) – without it the
    // +V / +A buttons stayed under the dock and a tap there hit Undo
    val bottomPadPx = with(density) { 150.dp.toPx() }
    fun maxScrollY() = (topsPx[rows().lastIndex] + heightsPx[rows().lastIndex] + bottomPadPx - (laneHeight - rulerPx)).coerceAtLeast(0f)
    fun clampY(v: Float) = v.coerceIn(0f, maxScrollY())
    LaunchedEffect(rows().size) {
        if (addedOnTop) { addedOnTop = false; scrollY = clampY(scrollY + (heightsPx.getOrNull(0) ?: 0f)) }
    }
    // (the TXT lane closed again: the tracks have more room, and are not left scrolled past their end)
    LaunchedEffect(focus == null, heightsPx) { snapshotFlow { rulerPx }.drop(1).collect { if (scrollY > 0f) scrollY = clampY(scrollY) } }
    // Locked mode: the playhead stays in the center and the timeline slides under it.
    fun sx(): Float = if (state.centerPlayhead) state.playhead * pps - laneWidth / 2f else freeScroll
    fun setScroll(v: Float) {
        if (state.centerPlayhead) state.playhead = ((v + laneWidth / 2f) / pps).coerceAtLeast(0f)
        else freeScroll = v.coerceAtLeast(0f)
    }
    /** The captions in the row under a touch at [pos], as the rows are drawn; none outside the caption lane. */
    fun captionsInRow(pos: Offset): List<UiCaption> {
        if (pos.y < rulerBasePx || pos.y >= rulerPx) return emptyList()
        // several caption tracks: a row each – only the row under the finger counts (a strip for one track shows only that)
        focusNow?.captionTrack?.let { only -> return state.captions.filter { it.track == only } }
        val capRows = laneRows
        if (capRows.size < 2) return state.captions
        val row = (((pos.y - rulerBasePx) / (rulerPx - rulerBasePx)) * capRows.size).toInt().coerceIn(0, capRows.size - 1)
        return state.captions.filter { it.track == capRows[row] }
    }
    /** The caption whose block a touch at [pos] is on. */
    fun captionUnder(pos: Offset): UiCaption? {
        val cx = pos.x + sx()
        return captionsInRow(pos).firstOrNull { cx >= it.start * pps && cx < it.end * pps }
    }
    /** The caption, or its edge, under a touch at [pos] in the caption lane; null = none there. */
    fun captionHit(pos: Offset): Hit.Cap? {
        val cx = pos.x + sx()
        val sc = state.selectedCaption
        captionsInRow(pos).firstOrNull { it.id == sc }?.let { c ->
            val x0 = c.start * pps
            val x1 = c.end * pps
            // short blocks: the handles take at most a quarter each, the middle moves; a tiny one only moves
            val hz = if (x1 - x0 < capTrimPx) 0f else min(handlePx, (x1 - x0) / 4f)
            if (cx >= x0 - hz && cx < x0 + hz) return Hit.Cap(c.id, -1)
            if (cx > x1 - hz && cx <= x1 + hz) return Hit.Cap(c.id, 1)
        }
        return captionUnder(pos)?.let { Hit.Cap(it.id, 0) }
    }
    /** The caption [down] opens as the second tap of two, or null. */
    fun AwaitPointerEventScope.captionSecondTap(down: androidx.compose.ui.input.pointer.PointerInputChange): UiCaption? {
        val (tap, caption) = capTap[0] ?: return null
        return captionDoubleTap(tap, down.uptimeMillis, down.position.x, down.position.y,
            viewConfiguration.doubleTapMinTimeMillis, viewConfiguration.doubleTapTimeoutMillis, 48.dp.toPx())?.let { caption }
    }
    /** A scrub let go (or its fling over): the playhead glides the last bit to the nearest whole frame. */
    suspend fun settleOnFrame() {
        val target = snapFrame(state.playhead.coerceAtLeast(0f))
        if (state.playing || target == state.playhead) return
        glidePlayhead(state, target)
    }
    var dragId by remember { mutableStateOf<Long?>(null) }
    /** Selection box (hold a finger on an empty area, drag over clips): the corners in content coordinates. */
    var lassoPts by remember { mutableStateOf<List<Offset>?>(null) }
    var lassoLive by remember { mutableStateOf<Set<Long>>(emptySet()) }
    /** The captions inside the selection box right now. */
    var lassoCapLive by remember { mutableStateOf<Set<Long>>(emptySet()) }
    /** The razor dragged up/down: (time, first track, track under the finger). */
    var razorLine by remember { mutableStateOf<Triple<Float, Int, Int>?>(null) }
    // a swipe-down cut taken back (the finger back up where it went down): its line grey, and letting go cuts nothing
    var knifeOff by remember { mutableStateOf(false) }
    var snapLine by remember { mutableStateOf<Float?>(null) }
    /** Where the finger is while a transition's edge is dragged (the loupe magnifies there); null = no loupe. */
    var loupe by remember { mutableStateOf<Offset?>(null) }
    /** The edge a trim or a roll moves, as the large loupe shows it (EdgeLoupe.kt); null = none. */
    var edgeView by remember { mutableStateOf<EdgeView?>(null) }
    /** A dragged clip is out of the timeline: released now it is deleted. */
    /** Scrub speed tier while the playhead is dragged (finger moved down = slower, see ScrubTiers). */
    var scrubTier by remember { mutableIntStateOf(0) }
    val snapGlow = remember { Animatable(0f) }
    var flingJob by remember { mutableStateOf<Job?>(null) }
    var followJob by remember { mutableStateOf<Job?>(null) }
    /** The timeline let go at [v] px a second runs on; [settle] = the playhead then goes to a whole frame. */
    fun throwTimeline(v: Float, settle: Boolean) {
        flingJob = scope.launch {
            val center = laneWidth / 2f
            val centred = state.centerPlayhead
            runOut(sx(), v, density.density, grid = if (centred) FRAME * pps else 0f, origin = if (centred) -center else 0f) { x ->
                // (at the film's start: only what goes on into it ends there)
                setScroll(x); v > 0f || x > (if (centred) -center else 0f)
            }
            // (or the timeline flung while the playhead was on its last bit to a frame: that is finished too)
            if (settle) settleOnFrame()
        }
    }
    /** A finger is on the lanes (the timeline doesn't go after the playhead under it). */
    val touching = remember { booleanArrayOf(false) }

    val anims = remember { mutableStateMapOf<Long, ClipAnim>() }
    val plusFades = remember(state) { PlusFades() }
    val plusTool by androidx.compose.runtime.rememberUpdatedState(tool)
    LaunchedEffect(state) {
        // Whether an edit point's + is to be seen: as long as its two clips lie together and neither is held – whatever
        // else is moved on the timeline.
        fun plusShown(l: Clip, r: Clip): Boolean {
            if (plusTool == Tool.RAZOR || state.groupSelected || l.id == state.selected || r.id == state.selected) return false
            if (minOf(l.length, r.length) * pps < plusRoomPx) return false
            val la = anims[l.id] ?: return true
            val ra = anims[r.id] ?: return true
            if (la.lift.value > 0.01f || ra.lift.value > 0.01f) return false
            if (abs(la.track.value - ra.track.value) > 0.1f || abs(la.start.value + la.len.value - ra.start.value) * pps > plusArmPx) return false
            // a held clip over it covers it
            return anims.values.none { o ->
                o.lift.value > 0.01f && abs(o.track.value - ra.track.value) < 0.8f &&
                    ra.start.value * pps > o.start.value * pps - plusArmPx && ra.start.value * pps < (o.start.value + o.len.value) * pps + plusArmPx
            }
        }
        androidx.compose.runtime.snapshotFlow { state.bareVideoCuts.associate { (l, r) -> PlusCut(l.id, r.id, r.track, r.start) to plusShown(l, r) } }
            .collect { plusFades.update(it, this) }
    }
    // the magnetic timeline: the model of the timeline as it is (null when off), its gap clips and connections
    val magNow by remember(state) { derivedStateOf { if (state.magnetic) state.mag() else null } }
    val magGaps by remember(state) { derivedStateOf { magNow?.gaps().orEmpty() } }
    val magLinks by remember(state) { derivedStateOf { magNow?.connections().orEmpty() } }
    /** A storyline clip is dragged or trimmed (magnetic): the pill that keeps its connected clips in place shows. */
    var magDragging by remember { mutableStateOf(false) }
    /** The running drag's preview, made again when the pill is pressed. */
    val magRepreview = remember { arrayOfNulls<() -> Unit>(1) }
    LaunchedEffect(state.keepConnected) { magRepreview[0]?.invoke() }
    // a selected gap clip that is gone (an edit moved it) is let go
    LaunchedEffect(magGaps) { state.selectedGap?.let { g -> if (magGaps.none { abs(it.start - g.start) < 1e-3f && abs(it.end - g.end) < 1e-3f }) state.selectedGap = null } }
    var initialized by remember { mutableStateOf(false) }
    /** A volume line being dragged (or just released): the clip and its level as shown until the engine's reply arrives. */
    var volEdit by remember { mutableStateOf<Pair<Long, ClipLevel>?>(null) }
    LaunchedEffect(state.clipLevels) { volEdit = null }
    /** The level next to the finger while a volume line is dragged: (screen position, dB). */
    var volTip by remember { mutableStateOf<Pair<Offset, Float>?>(null) }
    /** What an edge or a fade being dragged changes: shown by the finger until it lifts (nothing else depends on it). */
    var dragTip by remember { mutableStateOf<DragTip?>(null) }
    val tipPaint = remember {
        android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            Type.plainTypeface(uiContext)?.let { typeface = it; runCatching { fontVariationSettings = Type.variation(700) } }
        }
    }
    /** The last tap on a volume keyframe (clip, media time, time) – a second one soon after deletes it. */
    val volTap = remember { longArrayOf(0L, 0L, 0L) }
    /** The last tap on an audio track's lane (track, time) – a second one soon after opens or closes its volume lines. */
    val trackTap = remember { longArrayOf(-1L, 0L) }
    val clipInsetPx = with(density) { 3.dp.toPx() }
    val volGrabPx = with(density) { 22.dp.toPx() }
    val volLinePx = with(density) { 18.dp.toPx() }
    /** A drag this long covers the whole level range (the line is short; a finger needs room for small steps). */
    val volRangePx = with(density) { 150.dp.toPx() }

    fun yOf(tf: Float): Float {
        val last = rows().lastIndex
        if (tf <= 0f) return topsPx[0] + tf * heightsPx[0]
        if (tf >= last) return topsPx[last] + (tf - last) * heightsPx[last]
        val i = floor(tf).toInt()
        val f = tf - i
        return topsPx[i] + (topsPx[i + 1] - topsPx[i]) * f
    }
    fun hOf(tf: Float): Float {
        val i = floor(tf.coerceIn(0f, rows().lastIndex.toFloat())).toInt()
        val j = min(i + 1, rows().lastIndex)
        val f = tf.coerceIn(0f, rows().lastIndex.toFloat()) - i
        return heightsPx[i] + (heightsPx[j] - heightsPx[i]) * f
    }
    fun trackAt(y: Float, kind: TrackKind): Int {
        val range = if (kind == TrackKind.VIDEO) rows().videoRows else rows().audioRows
        var best = range.first
        var bestD = Float.MAX_VALUE
        for (i in range) {
            val mid = topsPx[i] + heightsPx[i] / 2f
            val d = abs(mid - y)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    /** An audio clip's volume line band in content coordinates (top, bottom), as ClipView draws it. */
    fun volBand(a: ClipAnim): Pair<Float, Float> {
        val top = yOf(a.track.value) + clipInsetPx
        val h = hOf(a.track.value) - clipInsetPx * 2
        val b = volBandOf(h, density.density)
        return top + b.first to top + b.second
    }
    /** The volume line or one of its keyframes under (cx, y) (content coordinates), or null. */
    fun volHit(cx: Float, y: Float, list: List<Clip>): Hit? {
        for (c in list.asReversed()) {
            if (c.kind.track != TrackKind.AUDIO || state.locked(c.track) || !state.volOn(c.track)) continue
            val a = anims[c.id] ?: continue
            val x0 = a.start.value * pps
            val x1 = (a.start.value + a.len.value) * pps
            val (bt, bb) = volBand(a)
            if (cx < x0 || cx > x1 || y < bt - volLinePx || y > bb + volLinePx) continue
            val lv = state.clipLevels[c.id] ?: ClipLevel(0f)
            fun xOfT(t: Float) = (x0 + (t - c.start) / c.length.coerceAtLeast(0.001f) * (x1 - x0)).coerceIn(x0, x1)
            fun yOfDb(db: Float) = bb - ClipLevel.pos(db) * (bb - bt)
            val k = lv.kf.minByOrNull { kotlin.math.hypot(xOfT(it.t) - cx, yOfDb(it.v.firstOrNull()?.toFloat() ?: 0f) - y) }
            if (k != null && kotlin.math.hypot(xOfT(k.t) - cx, yOfDb(k.v.firstOrNull()?.toFloat() ?: 0f) - y) < volGrabPx) return Hit.VolKey(c.id, k.mt)
            val t = c.start + (cx - x0) / (x1 - x0).coerceAtLeast(1f) * c.length
            if (abs(yOfDb(lv.at(t)) - y) < volLinePx) return Hit.VolLine(c.id)
        }
        return null
    }

    /** The track (any kind) at height [y] in content coordinates. */
    fun anyTrackAt(y: Float): Int {
        for (i in rows().indices) if (y < topsPx[i] + heightsPx[i]) return i
        return rows().lastIndex
    }
    fun clipRects(): Map<Long, androidx.compose.ui.geometry.Rect> = state.clips.filter { it.id !in state.removing }.mapNotNull { c ->
        val a = anims[c.id] ?: return@mapNotNull null
        val ty = yOf(a.track.value)
        c.id to androidx.compose.ui.geometry.Rect(a.start.value * pps, ty, (a.start.value + a.len.value) * pps, ty + hOf(a.track.value))
    }.toMap()

    /**
     * The magnetic preview: every clip but [exclude] (those follow the finger) slides to where [plan] puts it – the
     * neighbors make room, connected clips go with their storyline clips, what the edit removes fades; no plan = back
     * to where the clips are.
     */
    fun magPreview(plan: MPlan?, exclude: Set<Long>) {
        val rws = rows()
        for (c in state.clips) {
            if (c.id in exclude || c.id in state.removing) continue
            val an = anims[c.id] ?: continue
            val f = plan?.clip(c.id)
            val st = f?.start ?: c.start
            val ln = f?.len ?: c.length
            // (a track the edit adds lies past the rows: above the top one, below the last)
            val tr = f?.let { rws.rowOf(it.video, it.level).toFloat() } ?: c.track.toFloat()
            val dm = if (plan != null && c.id in plan.removed) 0.6f else 0f
            if (abs(an.start.targetValue - st) > 1e-4f) scope.launch { an.start.animateTo(st, Springs.follow()) }
            if (abs(an.len.targetValue - ln) > 1e-4f) scope.launch { an.len.animateTo(ln, Springs.follow()) }
            if (abs(an.track.targetValue - tr) > 1e-4f) scope.launch { an.track.animateTo(tr, Springs.track()) }
            if (abs(an.doom.targetValue - dm) > 1e-4f) scope.launch { an.doom.animateTo(dm, Springs.lift()) }
        }
    }
    /** After a magnetic edit: what the engine leaves where it was slides back (moved clips follow their new place on their own). */
    fun magSettleLater() {
        scope.launch {
            delay(1500)
            if (dragId == null) magPreview(null, emptySet())
        }
    }

    /** Clear everything temporary from a gesture and return the clips to the model's state (cancelled gesture). */
    fun abandonGesture() {
        dragId = null; snapLine = null; scrubTier = 0; loupe = null; edgeView = null; dragTip = null; hoverTrack = -1; lassoPts = null; lassoLive = emptySet(); lassoCapLive = emptySet(); razorLine = null; knifeOff = false; transPreview = null; capDrag = null; capGroupDt = null; capSwap = null; captionCutPreview = null; capTap[0] = null
        state.trimView = null
        magDragging = false; magRepreview[0] = null; state.keepConnected = false
        for (c in state.clips) anims[c.id]?.let { a ->
            scope.launch { a.start.animateTo(c.start, Springs.settle()) }
            scope.launch { a.len.animateTo(c.length, Springs.settle()) }
            scope.launch { a.track.animateTo(c.track.toFloat(), Springs.track()) }
            scope.launch { a.lift.animateTo(0f, Springs.lift()) }
            scope.launch { a.doom.animateTo(0f, Springs.lift()) }
        }
    }

    // an edit the engine refused (a synced track in the way of a ripple trim): the clips' places never changed, so nothing
    // moved them back – the edge stood where the finger left it, beside a message that said it couldn't be done
    LaunchedEffect(state.putBack) {
        if (state.putBack == 0 || dragId != null || magDragging) return@LaunchedEffect
        for (c in state.clips) anims[c.id]?.let { a ->
            if (abs(a.start.targetValue - c.start) > 1e-4f) scope.launch { a.start.animateTo(c.start, Springs.settle()) }
            if (abs(a.len.targetValue - c.length) > 1e-4f) scope.launch { a.leftEdge = false; a.len.animateTo(c.length, Springs.settle()) }
            if (abs(a.track.targetValue - c.track) > 1e-4f) scope.launch { a.track.animateTo(c.track.toFloat(), Springs.track()) }
        }
    }

    /** The gap clip under a touch at [pos] (screen coordinates in the lanes), on the storyline's row; null = none or not magnetic. */
    fun gapAtTouch(pos: Offset): MGap? {
        if (magNow == null) return null
        val v1 = rows().v1Row
        val y = pos.y - rulerPx + scrollY
        val ty = yOf(v1.toFloat())
        if (y < ty || y > ty + hOf(v1.toFloat())) return null
        val t = (pos.x + sx()) / pps
        return magGaps.firstOrNull { t >= it.start && t < it.end }
    }

    // Glow on the snap line
    LaunchedEffect(snapLine) {
        if (snapLine != null) {
            snapGlow.snapTo(1.6f)
            snapGlow.animateTo(1f, Springs.pop())
        } else snapGlow.animateTo(0f, tween(160))
    }

    // Follow the playhead. During playback the timeline glides on when the playhead nears the right edge. Paused, a
    // jump that takes the playhead out of view (an edit point, a frame step, a typed time, the bar under the picture)
    // brings the timeline to it. The glide is its own job: a touch on the timeline stops it (otherwise it overwrote
    // the finger's scrolling), and a fling is stopped when playback starts.
    LaunchedEffect(Unit) {
        // (the lanes have a width once they are laid out)
        snapshotFlow { laneWidth }.first { it > 1f }
        var arrived = true
        var glideTo = freeScroll
        var before = state.playhead
        var played = false
        snapshotFlow { state.playhead }.collect { ph ->
            val first = arrived
            // (playback that starts, or goes back to the beginning, with the playhead out of view brings the timeline to it)
            val sent = state.playing && (!played || playheadJumped(before, ph))
            before = ph; played = state.playing
            arrived = false
            // back on screen (from another page, the full-screen viewer): only a playhead that has moved meanwhile
            // (the very first time the timeline is shown, it starts where it is)
            val moved = !state.timelineSeen.isNaN() && ph != state.timelineSeen
            state.timelineSeen = ph
            if (!moved || state.centerPlayhead) return@collect
            // (while a glide runs, where it is going is what counts)
            val x = ph * pps - if (followJob?.isActive == true) glideTo else freeScroll
            val out = x < 0f || x > laneWidth - edgePx
            when {
                first -> if (out) freeScroll = (ph * pps - laneWidth * 0.25f).coerceAtLeast(0f)
                state.playing -> if (sent && out || followJob?.isActive != true && x > laneWidth * 0.82f) {
                    glideTo = (ph * pps - laneWidth * 0.25f).coerceAtLeast(0f)
                    followJob?.cancel()
                    followJob = scope.launch { animate(freeScroll, glideTo, animationSpec = Springs.settle()) { v, _ -> freeScroll = v } }
                }
                out && !touching[0] -> {
                    // more of the timeline in the direction the playhead went
                    glideTo = (ph * pps - laneWidth * if (x < 0f) 0.75f else 0.25f).coerceAtLeast(0f)
                    followJob?.cancel()
                    followJob = scope.launch { animate(freeScroll, glideTo, animationSpec = Springs.settle()) { v, _ -> freeScroll = v } }
                }
            }
        }
    }
    LaunchedEffect(state.playing) { if (state.playing) flingJob?.cancel() else followJob?.cancel() }

    // Removal animations. Each removal gets its own job that always ends with finishRemove – even if
    // the animation is cancelled (another animation on the clip, the timeline leaves the screen). Otherwise a
    // clip could stay behind invisible without the engine knowing (undo did nothing, the picture still played).
    // (kept with the deletion it belongs to: undone and deleted again, the clip gets a new animation)
    val removeJobs = remember { HashMap<Long, Pair<EditorState.Removal?, Job>>() }
    LaunchedEffect(Unit) {
        snapshotFlow { state.removing.map { it to state.removalOf(it) } }.collect { list ->
            // undone while it was running: the animation stops (its finishRemove then does nothing)
            for ((id, running) in removeJobs.toList()) if ((id to running.first) !in list) { removeJobs.remove(id); running.second.cancel() }
            for ((id, removal) in list) {
                if (removeJobs.containsKey(id)) continue
                val a = anims[id]
                if (a == null) { state.finishRemove(id, removal); continue }
                removeJobs[id] = removal to scope.launch {
                    try {
                        kotlinx.coroutines.withTimeoutOrNull(700) {
                            a.lift.animateTo(0.6f, Springs.lift())
                            a.appear.animateTo(0f, tween(200))
                        }
                    } finally {
                        if (removeJobs[id]?.first === removal) removeJobs.remove(id)
                        state.finishRemove(id, removal)
                    }
                }
            }
        }
    }

    LaunchedEffect(state.clips) {
        val ids = state.clips.map { it.id }.toSet()
        anims.keys.retainAll(ids)
        initialized = true
    }

    LaunchedEffect(focus != null) {
        if (focus != null) { flingJob?.cancel(); followJob?.cancel() }
    }
    Box(modifier) {
    Row(Modifier.fillMaxSize().background(K.Lane)) {
        // Track headers
        if (focus != null) {
            PlacementHeaders(focus, headerW, rulerBaseH, with(density) { capPx.toDp() }, heightsPx, targetRow)
        } else Column(Modifier.width(headerW).fillMaxHeight().background(K.Surface)) {
            // the whole timeline in the corner: the visible part as a frame; tap or drag = go there
            Canvas(
                Modifier.height(rulerBaseH).fillMaxWidth().padding(start = 6.dp, end = 4.dp, top = 5.dp, bottom = 5.dp)
                    .pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            flingJob?.cancel(); followJob?.cancel()
                            state.playing = false
                            haptics.tick()
                            fun jump(x: Float) {
                                val total = max(state.projectEnd, (sx() + laneWidth) / pps).coerceAtLeast(1f)
                                setScroll((x / size.width).coerceIn(0f, 1f) * total * pps - laneWidth / 2f)
                            }
                            jump(down.position.x)
                            down.consume()
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!c.pressed) break
                                jump(c.position.x)
                                c.consume()
                            }
                        }
                    }
                    .testTag("minimap")
            ) {
                val total = max(state.projectEnd, (sx() + laneWidth) / pps).coerceAtLeast(1f)
                fun x(t: Float) = t / total * size.width
                drawRoundRect(K.Deep, cornerRadius = CornerRadius(4.dp.toPx()))
                val rowH = size.height / rows().size
                for (c in state.clips) {
                    if (c.id in state.removing) continue
                    drawRect(c.kind.fg.copy(alpha = 0.7f), Offset(x(c.start), c.track * rowH + rowH * 0.2f), Size((x(c.end) - x(c.start)).coerceAtLeast(1f), rowH * 0.6f))
                }
                val v0 = x(sx() / pps); val v1 = x((sx() + laneWidth) / pps)
                drawRoundRect(K.Mark, Offset(v0, 0f), Size((v1 - v0).coerceAtLeast(3f), size.height), CornerRadius(3.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx()))
                drawRect(K.Mark, Offset(x(state.playhead) - 0.75.dp.toPx(), 0f), Size(1.5.dp.toPx(), size.height))
            }
            if (state.showCaptionLane) Row(Modifier.layout { m, c ->
                val h = capPx.roundToInt().coerceIn(c.minHeight, c.maxHeight)
                val p = m.measure(c.copy(minHeight = h, maxHeight = h))
                layout(p.width, h) { p.place(0, 0) }
            }.fillMaxWidth().padding(end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                // (all of the header but the eye takes the double tap)
                Box(Modifier.weight(1f).fillMaxHeight().captionLaneTaps(state).padding(start = 8.dp), contentAlignment = Alignment.CenterStart) {
                    FixedRowText(11f, 14f) { size ->
                        Text("TXT", color = if (state.captionsOn) K.Teal else K.Outline, fontSize = size, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, softWrap = false)
                    }
                }
                // show/hide the captions (like the eye on a video track)
                HeaderToggle(if (state.captionsOn) Ic.Eye else Ic.EyeOff, if (state.captionsOn) stringResource(R.string.timeline_hide_captions) else stringResource(R.string.timeline_show_captions), !state.captionsOn, "capToggle") {
                    haptics.press(); state.onCaptionsVisible?.invoke(!state.captionsOn)
                }
            }
            Box(
                Modifier.weight(1f).fillMaxWidth().clipToBounds()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures { change, dy ->
                            scrollY = clampY(scrollY - dy)
                            change.consume()
                        }
                    }
            ) {
            Column(Modifier.layout { m, c ->
                val pl = m.measure(c.copy(maxHeight = Constraints.Infinity))
                layout(pl.width, c.maxHeight) { pl.place(0, -scrollY.roundToInt()) }
            }) {
            rows().forEachIndexed { i, t -> key(t.id) {
                val ts = state.trackStates.getOrNull(i) ?: TrackState()
                var menu by remember { mutableStateOf(false) }
                val targeted = i == state.targetVideo || i == state.targetAudio
                val lamp by androidx.compose.animation.animateColorAsState(if (targeted) K.Mark else K.OutlineVar, label = "lamp$i")
                val lampH by androidx.compose.animation.core.animateDpAsState(if (targeted) 24.dp else 16.dp, androidx.compose.animation.core.spring(0.35f, 500f), label = "lh$i")
                val slim = heightsPx[i] < fullPxOf(i) * 0.7f
                Row(
                    Modifier.height(with(density) { heightsPx[i].toDp() }).fillMaxWidth().clipToBounds()
                        .testTag("trackHeader:${t.name}")
                        // tap = target track, hold = track states (lock, hide/mute, solo, sync lock, add, delete); a double tap
                        // opens the track (audio: for the clips' volume lines; video: as tall) or closes it
                        // (simple mode: no track menu – a track's lock, solo and sync lock still apply and show)
                        .then(if (t.kind == TrackKind.AUDIO) Modifier.combinedClickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null,
                            onLongClick = if (state.simple) null else ({ haptics.heavy(); menu = true }),
                            onDoubleClick = { haptics.confirm(); state.toggleOpen(i) },
                        ) {
                            haptics.tick()
                            val cb = state.onTargetTrack
                            if (cb != null) cb(i) else state.targetAudio = i
                        } else Modifier.headerTaps(
                            // a video track is targeted at once (as before); the second tap of a double tap opens it
                            onTap = {
                                haptics.tick()
                                val cb = state.onTargetTrack
                                if (cb != null) cb(i) else state.targetVideo = i
                            },
                            onDoubleTap = { haptics.confirm(); state.toggleOpen(i) },
                            onLongPress = { if (!state.simple) { haptics.heavy(); menu = true } },
                        ))
                        .padding(start = 8.dp, end = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TrackMenu(menu, { menu = false }, t, ts, state.tracks.canDelete(i, state.clips.filter { it.id !in state.removing }, state.transitions),
                        canAdd = if (t.kind == TrackKind.VIDEO) state.tracks.canAddVideo else state.tracks.canAddAudio,
                        onAdd = { menu = false; haptics.confirm(); state.addTrack(t.kind) }, onDelete = { menu = false; deleting = t.id },
                    ) { flag, on -> haptics.tick(); state.setTrackFlag(i, flag, on) }
                    // an empty track as a slim lane: just its name (tap = target it, which opens it)
                    val largeText = density.fontScale > 1f
                    if (slim) {
                        // (enlarged, its line is no higher than the lane: the usual one hangs out under it)
                        FixedRowText(9f, 12f) { size ->
                            Text(t.name, color = K.Outline, fontSize = size, fontFamily = FontFamily.Monospace, modifier = Modifier.padding(start = 14.dp),
                                lineHeight = if (largeText) SLIM_TRACK_DP.sp else androidx.compose.ui.unit.TextUnit.Unspecified)
                        }
                        return@Row
                    }
                    Box(
                        Modifier.size(6.dp, lampH).clip(RoundedCornerShape(3.dp))
                            .background(lamp)
                    )
                    // (a larger name takes the gap's room, not the button's beside it: 22 dp are left for the name and the level
                    // meter. Three characters – A10 – have no room to grow, and fit only without the style's letter spacing)
                    Spacer(Modifier.width(if (largeText) 2.dp else 8.dp))
                    Column {
                        val long = t.name.length > 2
                        FixedRowText(12f, if (long) 12f else 15f) { size ->
                            Text(t.name, color = if (ts.enabled && !ts.muted) K.OnSurfaceVar else K.Outline, fontSize = size, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold,
                                letterSpacing = if (largeText && long) 0.sp else androidx.compose.ui.unit.TextUnit.Unspecified)
                        }
                        // the states as small badges under the name
                        Row(horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically) {
                            if (ts.locked) androidx.compose.material3.Icon(Ic.Lock, stringResource(R.string.timeline_locked), tint = K.Mark, modifier = Modifier.size(11.dp))
                            if (ts.solo) FixedRowText(9f, 11f) { size -> Text("S", color = K.Teal, fontSize = size, fontWeight = FontWeight.Bold) }
                            // the magnetic timeline: V1 is the storyline (what closes up and makes room)
                            if (state.magnetic && t.kind == TrackKind.VIDEO && t.name == "V1") androidx.compose.material3.Icon(Ic.Storyline,
                                stringResource(R.string.magnetic_storyline_badge), tint = K.PrimarySoft, modifier = Modifier.size(11.dp).testTag("storylineBadge"))
                            // simple mode: the track's own effects (made in advanced mode) – a tap offers their choices
                            if (state.simple) trackBadge(ts)?.let { b ->
                                BadgeMark(listOf(b), Modifier.clickable(onClickLabel = stringResource(b.kind.label)) { haptics.tick(); trackBadgeOpen = i to b }.testTag("trackBadge:${t.name}"))
                            }
                        }
                        // the audio track's level while it plays
                        if (t.kind == TrackKind.AUDIO) TrackMeter(t.name.drop(1).toInt() - 1, state.playing, Modifier.padding(top = 2.dp).size(22.dp, 3.dp))
                    }
                    Spacer(Modifier.weight(1f))
                    // hide the video track / mute the audio track directly (hold the header for lock, solo and sync lock)
                    if (t.kind == TrackKind.VIDEO) HeaderToggle(if (ts.enabled) Ic.Eye else Ic.EyeOff, if (ts.enabled) stringResource(R.string.timeline_hide_track) else stringResource(R.string.timeline_show_track), !ts.enabled, "trackToggle:${t.name}") {
                        haptics.press(); state.setTrackFlag(i, "enabled", !ts.enabled)
                    } else HeaderToggle(if (ts.muted) Ic.SpeakerOff else Ic.Speaker, if (ts.muted) stringResource(R.string.timeline_unmute) else stringResource(R.string.timeline_mute_track), ts.muted, "trackToggle:${t.name}") {
                        haptics.press(); state.setTrackFlag(i, "muted", !ts.muted)
                    }
                }
            } }
            // under the last track: add a video track (on top) or an audio track (at the bottom), up to the limits
            // (simple mode: the storyline and its connected clips find their tracks themselves)
            if (!state.simple) AddTrackRow(state.tracks.canAddVideo, state.tracks.canAddAudio) { kind -> haptics.confirm(); if (kind == TrackKind.VIDEO) addedOnTop = true; state.addTrack(kind) }
            }
            }
        }

        // Lanes + ruler
        Box(
            Modifier
                .weight(1f)
                .fillMaxHeight()
                .testTag("timeline")
                .clipToBounds()
                .systemGestureExclusion()
                // a loupe above the finger while a transition's edge is dragged (the finger covers what it moves; a clip's
                // edge has a larger one of its own: EdgeLoupe)
                .then(if (!LOUPE) Modifier else Modifier.magnifier(
                    sourceCenter = { loupe ?: Offset.Unspecified },
                    magnifierCenter = { loupe?.let { it - Offset(0f, 72.dp.toPx()) } ?: Offset.Unspecified },
                    zoom = 2f,
                    size = androidx.compose.ui.unit.DpSize(132.dp, 60.dp),
                    cornerRadius = 14.dp,
                ))
                .layout { m, c ->
                    val p = m.measure(c)
                    laneWidth = p.width.toFloat()
                    laneHeight = p.height.toFloat()
                    layout(p.width, p.height) { p.place(0, 0) }
                }
                // keys: what ends a gesture that is under way (the caption lane coming, going or toggled moves the tracks under it).
                // The lane's height itself is read live: a touch while it springs lands on what is drawn
                // (a strip in Write: only the captions – PlacementInput above takes every other touch)
                .pointerInput(tool, captionLane, focus == null && state.captionLaneOpen, density, focus != null, focus?.editsCaptions, focus?.captionTrack) {
                    if (focus != null && !focus.editsCaptions) return@pointerInput
                    awaitEachGesture {
                      // (a glide this finger stops – a fling, or the last bit to a whole frame – is finished when it lifts)
                      var glideStopped = false
                      var ph0 = Float.NaN // (none yet: no finger down)
                      try {
                        val down = awaitFirstDown(requireUnconsumed = focus != null)
                        if (focus != null) down.consume()
                        touching[0] = true
                        ph0 = state.playhead
                        glideStopped = flingJob?.isActive == true
                        flingJob?.cancel()
                        followJob?.cancel()
                        val start = down.position
                        // (where the tracks began when the finger went down: the lane may still be springing as it lifts)
                        val rulerAtDown = rulerPx
                        fun hitAtStart(): Hit {
                            val y = start.y - rulerAtDown + scrollY
                            val cx = start.x + sx()
                            if (start.y >= rulerBasePx && start.y < rulerPx) return captionHit(start) ?: Hit.CapLane
                            if (y < 0) return Hit.Ruler
                            val sel = state.selected
                            val list = state.clips.filter { it.id !in state.removing }
                            if (state.anyVolOn && tool != Tool.RAZOR && state.props != null) volHit(cx, y, list)?.let { return it }
                            val canFade = state.props != null && tool != Tool.RAZOR
                            // the fade handles in the selected clip's top corners
                            if (sel != null && canFade) {
                                val c = list.firstOrNull { it.id == sel && !state.locked(it.track) }
                                val a = c?.let { anims[it.id] }
                                if (a != null) {
                                    val ty = yOf(a.track.value)
                                    val x0 = a.start.value * pps
                                    val x1 = (a.start.value + a.len.value) * pps
                                    val fadeTop = (hOf(a.track.value) * 0.4f).coerceIn(fadeTopMinPx, fadeTopPx)
                                    if (y >= ty - 6f && y <= ty + fadeTop && x1 - x0 > fadeZonePx * 2) {
                                        // (where the dots are drawn: in the corners, or at the ends of the fades there are) –
                                        // only near the dot and inside the clip: outside its edge, the drag trims
                                        val nearIn = abs(cx - (x0 + fadeDotInsetPx + fadeReach(state.transitions, null, sel, true) * pps))
                                        val nearOut = abs(cx - (x1 - fadeDotInsetPx - fadeReach(state.transitions, null, sel, false) * pps))
                                        val zone = fadeZonePx * 0.5f
                                        if (cx >= x0 && nearIn <= zone && nearIn <= nearOut) return Hit.Fade(c, true, state.transitions.firstOrNull { it.to == sel })
                                        if (cx <= x1 && nearOut <= zone) return Hit.Fade(c, false, state.transitions.firstOrNull { it.from == sel })
                                    }
                                }
                            }
                            // transitions sit on top of the clips
                            if (canFade) for (tr in state.transitions) {
                                if (state.locked(tr.track)) continue
                                val ty = yOf(tr.track.toFloat())
                                if (y < ty || y > ty + hOf(tr.track.toFloat())) continue
                                val x0 = tr.start * pps
                                val x1 = tr.end * pps
                                // the edges: only a little bit outside the transition (otherwise it took touches far into the
                                // neighboring clips when the timeline is zoomed out), inside at most a third of the transition
                                val outside = transEdgeOutPx
                                val inside = minOf(transEdgePx, (x1 - x0) / 3f)
                                if (cx > x0 - outside && cx < x0 + inside && tr.anchor != -1) return Hit.TransEdge(tr, true)
                                if (cx > x1 - inside && cx < x1 + outside && tr.anchor != 1) return Hit.TransEdge(tr, false)
                                if (cx > x0 && cx < x1) return Hit.TransBody(tr.id)
                            }
                            // trim tool: the edit point between two adjacent clips = roll. The nearest one on the track under
                            // the finger: with short clips several are within reach, and the first found was not always it
                            if (tool == Tool.TRIM) {
                                val near = state.cutPairs()
                                    .filter { (l, _) -> val ty = yOf(l.track.toFloat()); y >= ty && y <= ty + hOf(l.track.toFloat()) }
                                    .minByOrNull { (_, r) -> abs(cx - r.start * pps) }
                                if (near != null && abs(cx - near.second.start * pps) < handlePx) return Hit.Roll(near.first.id, near.second.id)
                            }
                            if (sel != null && tool != Tool.RAZOR) {
                                val a = anims[sel]
                                if (a != null) {
                                    val ty = yOf(a.track.value)
                                    if (y >= ty && y <= ty + hOf(a.track.value)) {
                                        val x0 = a.start.value * pps
                                        val x1 = (a.start.value + a.len.value) * pps
                                        val inside = trimZonePx(x1 - x0, handlePx)
                                        // a little outside too – over a clip beside it no further than that clip's own edge
                                        val outside = if (inside == 0f) 0f else list.firstNotNullOfOrNull { c ->
                                            val o = anims[c.id]?.takeIf { c.id != sel && c.track == state.clipsById[sel]?.track } ?: return@firstNotNullOfOrNull null
                                            val w = o.len.value * pps
                                            if (cx >= o.start.value * pps && cx <= o.start.value * pps + w) trimZonePx(w, handlePx) else null
                                        } ?: handlePx
                                        if (cx > x0 - outside && cx < x0 + inside) return Hit.TrimL(sel)
                                        if (cx > x1 - inside && cx < x1 + outside) return Hit.TrimR(sel)
                                    }
                                }
                            }
                            // any clip's edge (not only the selected one's): drag = trim. Only the inner part, so the edge
                            // belongs to the clip under the finger (adjacent clips: left of the cut = the left clip's end)
                            if (tool.moves) for (c in list.asReversed()) {
                                val a = anims[c.id] ?: continue
                                val ty = yOf(a.track.value)
                                if (y < ty || y > ty + hOf(a.track.value)) continue
                                val x0 = a.start.value * pps
                                val x1 = (a.start.value + a.len.value) * pps
                                val zone = trimZonePx(x1 - x0, edgePx)
                                if (zone == 0f) continue
                                if (cx >= x0 && cx < x0 + zone) return Hit.TrimL(c.id)
                                if (cx > x1 - zone && cx <= x1) return Hit.TrimR(c.id)
                            }
                            for (c in list.asReversed()) {
                                val a = anims[c.id] ?: continue
                                val ty = yOf(a.track.value)
                                val x0 = a.start.value * pps
                                val x1 = (a.start.value + a.len.value) * pps
                                if (cx in x0..x1 && y >= ty && y <= ty + hOf(a.track.value)) return Hit.Body(c.id)
                            }
                            // the selected gap clip's edges (inside it: the clips around it keep theirs)
                            state.selectedGap?.takeIf { magNow != null && tool != Tool.RAZOR }?.let { g ->
                                val v1 = rows().v1Row
                                val ty = yOf(v1.toFloat())
                                if (y >= ty && y <= ty + hOf(v1.toFloat())) {
                                    val x0 = g.start * pps
                                    val x1 = g.end * pps
                                    val zone = maxOf(handlePx, edgePx)
                                    if (cx > x1 - zone && cx <= x1 + 4f) return Hit.GapEdge(g, false)
                                    if (cx >= x0 - 4f && cx < x0 + zone && g.start > 0f) return Hit.GapEdge(g, true)
                                }
                            }
                            return Hit.Empty
                        }
                        val hit = hitAtStart()
                        val fadeClips = if (hit is Hit.Fade || hit is Hit.TransEdge) state.clipsById else emptyMap()
                        if (focus != null && hit !is Hit.Cap && hit !is Hit.CapLane) return@awaitEachGesture

                        if (DEBUG_GESTURES) println("TL hit=$hit y=${start.y} x=${start.x}")
                        // A trim handle may reach over a gap or another caption. Only drags use the handle.
                        val under = if (hit is Hit.Cap || hit is Hit.CapLane) captionUnder(start) else null
                        // empty part of the caption lane: hold the finger still = selection box (as on an empty area among the tracks)
                        var capLaneLasso = false
                        var capPending: androidx.compose.ui.input.pointer.PointerEvent? = null
                        if (hit is Hit.CapLane && focus == null) {
                            val r = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var out: androidx.compose.ui.input.pointer.PointerEvent
                                while (true) {
                                    out = awaitPointerEvent()
                                    val p = out.changes.filter { it.pressed }
                                    if (p.size != 1 || out.changes.any { it.isConsumed } || (p[0].position - start).getDistance() > viewConfiguration.touchSlop) break
                                }
                                out
                            }
                            if (r == null) capLaneLasso = true else capPending = r
                        }
                        // a second tap in the caption lane, near the first: the caption the first one was on
                        val secondTap = if (hit is Hit.Cap || hit is Hit.CapLane) captionSecondTap(down) else null
                        capTap[0] = null
                        // caption lane: tap = select, double tap = write, drag = move (over the neighbour's middle: swap the
                        // texts), swipe down = split, drag an edge (selected) = trim
                        suspend fun AwaitPointerEventScope.captionGesture() {
                            val cap = (hit as? Hit.Cap)?.let { h -> state.captions.firstOrNull { it.id == h.id } }
                            val edge = (hit as? Hit.Cap)?.edge ?: 0
                            // Write is open: nothing is deselected (that closes it), and a dragged caption is opened only
                            // when the drag is done – a drag taken back leaves Write as it was
                            val write = focus != null || state.editingCaption
                            val typing0 = state.typingInPanel
                            // (what is typed is saved first: saved after, it would be written over a split's or a swap's text)
                            val flush = focusNow?.flushCaption
                            if (cap != null || under != null) flush?.invoke()
                            // Saving the draft can change the text during this gesture, but not the timing or track.
                            fun live(target: UiCaption?): UiCaption? {
                                if (target == null) return null
                                val current = state.captions.firstOrNull { it.id == target.id } ?: return null
                                return current.takeIf { it == target || flush != null && it.copy(text = target.text) == target }
                            }
                            /** Write shows caption [id], the playhead inside [from]–[to]. */
                            fun showInWrite(id: Long, from: Float, to: Float) {
                                val at = state.playhead
                                if (state.selectedCaption != id) openCaptionWrite(state, id, keyboard = false)
                                if (state.selectedCaption == id) state.followCaptionTrack(id)
                                state.playhead = captionPictureAt(at, from, to)
                            }
                            val scroll0 = sx()
                            val minLen = FRAME
                            // the neighbors on the same track set the limits (the engine doesn't let them overlap)
                            val same = state.captions.filter { cap != null && it.track == cap.track && it.id != cap.id }
                            val lo = cap?.let { c -> same.filter { it.end <= c.start + 1e-3f }.maxOfOrNull { it.end } } ?: 0f
                            val hi = cap?.let { c -> same.filter { it.start >= c.end - 1e-3f }.minOfOrNull { it.start } } ?: Float.MAX_VALUE
                            // (Write: only what its strip is about, and only where the caption has room to go – see writeSnapPoints)
                            val inWrite = focusNow?.takeIf { it.inWrite }
                            val cands = if (inWrite != null) writeSnapPoints(inWrite, cap).filter { it >= lo - 1e-3f && it <= hi + 1e-3f }
                                else listOf(0f, state.playhead) + state.markers + state.clips.filter { it.id !in state.removing }.flatMap { listOf(it.start, it.end) } +
                                    state.captions.filter { c -> c.id != cap?.id && focusNow?.captionTrack.let { it == null || it == c.track } }.flatMap { listOf(it.start, it.end) }
                            /** What an edge at [v] snaps to; in Write with the magnet on only, and nothing the edge can't reach ([from]–[to]). */
                            fun snapOf(v: Float, from: Float, to: Float): Float? {
                                if (inWrite != null && !inWrite.snaps) return null
                                val near = if (inWrite == null) cands else cands.filter { it >= from - 1e-3f && it <= to + 1e-3f }
                                return near.minByOrNull { abs(it - v) }?.takeIf { abs(it - v) * pps < snapPx }
                            }
                            // a selected group: the caption moves the whole group (captions and clips)

                            val group = focus == null && cap != null && edge == 0 && cap.id in state.multiCaptions
                            val groupCaps = if (group) state.multiCaptions else emptySet()
                            val groupClips = if (group) state.clips.filter { it.id in state.multi && !state.locked(it.track) } else emptyList()
                            // (magnetic, with clips: the neighbours make room, see EditorState.moveGroup)
                            val groupRange = if (!group) 0f..0f else if (state.magnetic && groupClips.isNotEmpty()) -(state.captions.filter { it.id in groupCaps }.minOfOrNull { it.start } ?: 0f)..Float.MAX_VALUE else state.captionGroupRange(groupCaps)
                            val groupFloor = groupClips.maxOfOrNull { -it.start } ?: -Float.MAX_VALUE
                            val groupCands = if (group) listOf(0f, state.playhead) + state.markers +
                                state.clips.filter { it.id !in state.multi && it.id !in state.removing }.flatMap { listOf(it.start, it.end) } +
                                state.captions.filter { it.id !in groupCaps }.flatMap { listOf(it.start, it.end) } else emptyList()
                            var groupD = 0f
                            var moved = false
                            var lastSnapC: Float? = null
                            // (not while a text is typed, nor in Write without a way to save it: what isn't saved yet would be
                            // written over the new one)
                            val textEdits = cap != null && edge == 0 && !group && !typing0 && state.props != null && (!write || flush != null)
                            var splits = false
                            val cutBack = KnifeBack.of(density)
                            fun selectDragged(c: UiCaption) {
                                haptics.tick(); state.playing = false
                                if (write) return
                                state.selectedCaption = c.id; state.captionTrack = c.track; state.selected = null; state.multi = emptySet()
                                state.multiCaptions = emptySet(); state.multiTransitions = emptySet(); state.selectedTransition = null; state.selectedCut = null
                            }
                            val homePx = CAPTION_HOME_DP.dp.toPx()
                            // nothing was done: what the drag showed goes back – the group's clips and captions, and the picture
                            fun dragBack() {
                                capDrag = null; capSwap = null; captionCutPreview = null; capGroupDt = null; dragTip = null; snapLine = null
                                if (!moved || cap == null) return
                                for (gc in groupClips) anims[gc.id]?.let { ga ->
                                    val now = state.clips.firstOrNull { it.id == gc.id } ?: gc
                                    scope.launch { ga.lift.animateTo(0f, Springs.lift()) }
                                    scope.launch { ga.start.animateTo(now.start, Springs.settle()) }
                                }
                                if (!state.centerPlayhead) state.playhead = ph0
                            }
                            // Write: the finger held still on a block opens that caption's menu – the block it is on, not the open
                            // one whose edge reaches out over it. Moved first, or with a second finger, it is a drag as before
                            val held = if (focusNow?.onCaptionHold != null) under else null
                            // Keep a deliberate short drag from turning into a hold on devices with a large slop.
                            val dragSlop = if (held == null) viewConfiguration.touchSlop else min(viewConfiguration.touchSlop, 8.dp.toPx())
                            var still = held != null
                            var lastAt = down.uptimeMillis
                            try { while (true) {
                                val ev = capPending?.also { capPending = null } ?: if (!still) awaitPointerEvent()
                                    else withTimeoutOrNull((down.uptimeMillis + viewConfiguration.longPressTimeoutMillis - lastAt).coerceAtLeast(1L)) { awaitPointerEvent() }
                                if (ev == null) {
                                    // (gone under the finger: no menu, and lifting it does nothing either)
                                    if (held != null && live(held) != null) {
                                        haptics.heavy()
                                        focusNow?.onCaptionHold?.invoke(held.id)
                                    }
                                    // what the finger does until it lifts is nothing: no tap, no seek, no drag
                                    while (true) {
                                        val rest = awaitPointerEvent()
                                        rest.changes.forEach { it.consume() }
                                        if (rest.changes.none { it.pressed }) break
                                    }
                                    return
                                }
                                lastAt = ev.changes.maxOf { it.uptimeMillis }
                                val p = ev.changes.filter { it.pressed }
                                // (the system took the gesture – ACTION_CANCEL, GestureCancel.kt: undone as two fingers are)
                                val sysCancel = p.isEmpty() && ev.isSystemCancel()
                                // (the keyboard came up under the finger: undone too)
                                val typed = state.typingInPanel && !typing0
                                if (p.isEmpty() && !sysCancel && !typed) break
                                if (sysCancel || typed || p.size >= 2 || ev.changes.any { it.isConsumed }) {
                                    dragBack()
                                    if (p.isNotEmpty()) while (awaitPointerEvent().changes.any { it.pressed }) { }
                                    return
                                }
                                val ch = p[0]
                                // (a strip lies in a panel that scrolls and is pulled down: the finger is the strip's)
                                if (focus != null) ch.consume()
                                val dx = ch.position.x - start.x
                                val dy = ch.position.y - start.y
                                if (still && (ch.position - start).getDistance() > dragSlop) still = false
                                if (!moved && textEdits && dy > maxOf(dragSlop, KnifeBack.ARM.toPx()) && dy > abs(dx) * 1.5f) {
                                    moved = true; splits = true
                                    selectDragged(cap)
                                }
                                if (splits && cap != null) {
                                    // a swipe down: the cut under the finger, which can slide it sideways; back up takes it back
                                    ch.consume()
                                    val now = live(cap) ?: cap
                                    if (!captionCanSplit(now.text)) { dragTip = DragTip(ch.position, Str.t(R.string.capgesture_split_word)); continue }
                                    val at = captionCutAt(cap, (ch.position.x + scroll0) / pps, state.playhead.takeIf { inWrite?.snaps ?: state.magnet }, snapPx / pps)
                                    if (cutBack.update(dy)) haptics.tick()
                                    if (at == null) dragTip = DragTip(ch.position, Str.t(R.string.capgesture_split_short))
                                    else {
                                        if (captionCutPreview?.at != at || captionCutPreview?.on != cutBack.on) {
                                            val (l, r) = state.props?.captionSplitTexts(now, at) ?: (now.text to now.text)
                                            captionCutPreview = CaptionCut(cap.id, at, l, r, cutBack.on)
                                        }
                                        dragTip = DragTip(ch.position, Str.t(if (cutBack.on) R.string.capgesture_split else R.string.capgesture_split_off))
                                    }
                                    continue
                                }
                                if (!moved && abs(dx) > dragSlop) {
                                    moved = true
                                    if (cap != null && !group) selectDragged(cap)
                                    if (group) { haptics.tick(); state.playing = false; for (gc in groupClips) anims[gc.id]?.let { ga -> scope.launch { ga.lift.animateTo(1f, Springs.lift()) } } }
                                }
                                if (!moved) continue
                                ch.consume()
                                if (cap == null) { setScroll(scroll0 - dx); continue }
                                // back where the finger went down: the caption's own place, whatever there is to snap to nearby
                                val home = abs(dx) < homePx
                                if (group) {
                                    // the whole group: snap the start/end of the dragged caption, within the group's limits
                                    var d = if (home) 0f else dx / pps
                                    val len = cap.end - cap.start
                                    var snapped: Float? = null
                                    if (state.magnet && !home) {
                                        val ns = cap.start + d
                                        val sa = groupCands.minByOrNull { abs(it - ns) }?.takeIf { abs(it - ns) * pps < snapPx }
                                        val sb = groupCands.minByOrNull { abs(it - ns - len) }?.takeIf { abs(it - ns - len) * pps < snapPx }
                                        if (sa != null && (sb == null || abs(sa - ns) <= abs(sb - ns - len))) { d = sa - cap.start; snapped = sa }
                                        else if (sb != null) { d = sb - len - cap.start; snapped = sb }
                                    }
                                    val limited = d.coerceIn(groupRange.start, groupRange.endInclusive).coerceAtLeast(groupFloor)
                                    if (limited != d) snapped = null
                                    d = limited
                                    if (snapped != lastSnapC) { if (snapped != null) haptics.tick(); lastSnapC = snapped; snapLine = snapped }
                                    groupD = d
                                    capGroupDt = groupCaps to d
                                    for (gc in groupClips) anims[gc.id]?.let { ga -> scope.launch { ga.start.animateTo(gc.start + d, Springs.follow()) } }
                                    if (!state.centerPlayhead) state.playhead = cap.start + d
                                    continue
                                }
                                // over the neighbour's middle: the texts change places, the captions stay; back again undoes it
                                val now = live(cap) ?: cap
                                val swapWith = if (!textEdits) null else captionSwapTarget(now, state.captions, (ch.position.x + scroll0) / pps,
                                    16.dp.toPx() / pps, held = capSwap?.second?.id, back = 10.dp.toPx() / pps)
                                if (swapWith?.id != capSwap?.second?.id) {
                                    haptics.press()
                                    capSwap = swapWith?.let { now to it }
                                    if (swapWith == null) dragTip = null
                                }
                                if (swapWith != null) {
                                    capDrag = null; snapLine = null; lastSnapC = null
                                    if (!state.centerPlayhead) state.playhead = cap.start
                                    dragTip = DragTip(ch.position, Str.t(R.string.capgesture_swap))
                                    continue
                                }
                                val dt = dx / pps
                                var ns = cap.start
                                var ne = cap.end
                                var snapped: Float? = null
                                if (!home) when (edge) {
                                    -1 -> { ns = cap.start + dt; snapOf(ns, lo, ne - minLen)?.let { ns = it; snapped = it }; ns = ns.coerceInSafe(lo, ne - minLen) }
                                    1 -> { ne = cap.end + dt; snapOf(ne, ns + minLen, hi)?.let { ne = it; snapped = it }; ne = ne.coerceInSafe(ns + minLen, hi) }
                                    else -> {
                                        val len = cap.end - cap.start
                                        ns = cap.start + dt
                                        val sa = snapOf(ns, lo, hi - len)
                                        val sb = snapOf(ns + len, lo + len, hi)
                                        if (sa != null && (sb == null || abs(sa - ns) <= abs(sb - ns - len))) { ns = sa; snapped = sa }
                                        else if (sb != null) { ns = sb - len; snapped = sb }
                                        ns = ns.coerceIn(lo, (hi - len).coerceAtLeast(lo))
                                        ne = ns + len
                                    }
                                }
                                if (snapped != lastSnapC) { if (snapped != null) haptics.tick(); lastSnapC = snapped; snapLine = snapped }
                                capDrag = Triple(cap.id, ns, ne)
                                if (edge != 0) dragTip = DragTip(ch.position, trimTip((ne - ns) - (cap.end - cap.start), ne - ns))
                                // the picture follows the edge/start being dragged
                                // (in Write its last frame: on the end itself the playhead stands outside it)
                                if (!state.centerPlayhead) state.playhead = if (edge != 1) ns else if (write) maxOf(ns, ne - FRAME) else ne
                            } } catch (e: kotlinx.coroutines.CancellationException) {
                                // (the strip went away or was locked mid-drag – the keyboard, a dialog: nothing is saved)
                                dragBack()
                                throw e
                            }
                            snapLine = null
                            dragTip = null
                            if (group && moved) {
                                if (abs(groupD) * pps < 0.5f) { dragBack(); return }
                                for (gc in groupClips) anims[gc.id]?.let { ga -> scope.launch { ga.lift.animateTo(0f, Springs.lift()) } }
                                haptics.confirm()
                                val pending = capGroupDt
                                state.moveGroup(groupD, insert = tool == Tool.RIPPLE)
                                // drop the preview state once the engine has replied; clips that didn't move (rejected) slide back
                                scope.launch {
                                    delay(1500)
                                    if (capGroupDt === pending) capGroupDt = null
                                    for (gc in groupClips) {
                                        val now = state.clips.firstOrNull { it.id == gc.id } ?: continue
                                        anims[gc.id]?.let { ga -> if (abs(ga.start.value - now.start) > 1e-3f && dragId == null) ga.start.animateTo(now.start, Springs.settle()) }
                                    }
                                }
                                return
                            }
                            if (!moved) {
                                if (secondTap != null && (write || !state.groupSelected)) {
                                    val first = live(secondTap) ?: return
                                    haptics.confirm()
                                    // (a line not saved yet is in the way: the caption is selected, Write says the rest)
                                    if (!openCaptionWrite(state, first.id, keyboard = true)) state.selectedCaption = first.id
                                    if (state.selectedCaption == first.id) state.followCaptionTrack(first.id)
                                    return
                                }
                                val tapped = live(under)
                                if (under != null && tapped == null) return
                                haptics.tick()
                                val up = currentEvent.changes.firstOrNull()?.uptimeMillis ?: down.uptimeMillis
                                val quick = up - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis
                                if (write) {
                                    if (tapped == null) {
                                        if (focus == null || cap == null) return
                                        val t = (start.x + scroll0) / pps
                                        state.playing = false
                                        state.playhead = snapFrame(t.coerceAtLeast(0f))
                                        if (quick) gapTap[0] = GapTap(CaptionTap(0, start.x, start.y, up), state.playhead, t.coerceAtLeast(0f))
                                        return
                                    }
                                    if (quick) capTap[0] = CaptionTap(tapped.id, start.x, start.y, up) to tapped
                                    // (the open one too when the playhead stands outside it: back into it)
                                    if (state.selectedCaption != tapped.id || !state.pictureHas(tapped)) openCaptionWrite(state, tapped.id, keyboard = false)
                                    if (state.selectedCaption == tapped.id) state.captionTrack = tapped.track
                                    return
                                }
                                if (tapped != null && state.groupSelected) {
                                    // a group is selected: tap adds or removes the caption
                                    state.toggleMultiCaption(tapped.id)
                                    return
                                }
                                if (tapped != null) {
                                    if (quick) capTap[0] = CaptionTap(tapped.id, start.x, start.y, up) to tapped
                                    state.selectedCaption = if (state.selectedCaption == tapped.id) null else tapped.id
                                    // (what is written, styled and generated goes to the track of the one selected; let go of, it stays there)
                                    if (state.selectedCaption != null) state.captionTrack = tapped.track
                                    state.selected = null; state.multi = emptySet(); state.multiCaptions = emptySet(); state.multiTransitions = emptySet(); state.selectedTransition = null; state.selectedCut = null
                                    if (state.selectedCaption != null && !state.centerPlayhead) state.playhead = tapped.start
                                }
                                // an empty stretch of the lane: nothing selected any more, as on an empty stretch of a track –
                                // it cleared a selected caption only, and a clip stayed selected under the tap (the lane is the
                                // first empty space under the ruler: the place a tap to let go of a clip lands)
                                else state.clearSelection()
                                return
                            }
                            // (changed under the finger – an undo, another project: what was shown is of a caption that is no more)
                            val now = live(cap)
                            if (cap != null && now == null) { dragBack(); return }
                            val cut = captionCutPreview
                            val swap = capSwap
                            if (splits) {
                                if (cap == null || cut == null || !cut.on) { captionCutPreview = null; return }
                                haptics.confirm()
                                // (the first part keeps the caption's id: Write stays on it)
                                if (write) showInWrite(cap.id, cap.start, cut.at)
                                state.props?.splitCaption(cap.id, cut.at)
                                scope.launch { delay(1500); if (captionCutPreview === cut) captionCutPreview = null }
                                return
                            }
                            if (swap != null) {
                                val from = now ?: swap.first
                                val to = swap.second
                                if (state.captions.none { it == to }) { dragBack(); return }
                                haptics.confirm()
                                val sel = state.selectedCaption
                                val editing = state.editingCaption
                                state.props?.let { backend ->
                                    val valid = state.captionSwapGuard(backend, from, to)
                                    val phSent = state.playhead
                                    backend.swapCaptionTexts(from, to) { done ->
                                        if (valid() && state.selectedCaption == sel && state.editingCaption == editing) {
                                            if (done && write) {
                                                if (!state.playing && state.playhead == phSent) showInWrite(to.id, to.start, to.start)
                                            }
                                            else if (done) state.selectedCaption = to.id
                                            else if (write && !state.centerPlayhead && !state.playing && state.playhead == phSent)
                                                state.playhead = ph0
                                        }
                                        if (capSwap === swap) capSwap = null // cleanup even when stale
                                    }
                                }
                                scope.launch { delay(1500); if (capSwap === swap) capSwap = null }
                                return
                            }
                            val d = capDrag
                            if (cap != null && d != null) {
                                // (let go where it was: no edit)
                                if (d.second == cap.start && d.third == cap.end) { dragBack(); return }
                                if (write) showInWrite(cap.id, d.second, d.third)
                                val b = state.props
                                when (edge) {
                                    -1 -> b?.trimCaption(cap.id, true, d.second - cap.start)
                                    1 -> b?.trimCaption(cap.id, false, d.third - cap.end)
                                    else -> b?.moveCaption(cap.id, d.second - cap.start)
                                }
                                // drop the preview state once the engine has replied – or anyway after a while (less than a
                                // frame, or a move the engine didn't accept: the list then stays the same and doesn't change)
                                if (b == null) capDrag = null
                                else scope.launch { delay(1500); if (capDrag === d) capDrag = null }
                            }
                            // (the captions were read anew just as the finger lifted: nothing is shown moved, so nothing moves)
                            else dragBack()
                        }
                        if ((hit is Hit.Cap || hit is Hit.CapLane) && !capLaneLasso) {
                            captionGesture()
                            return@awaitEachGesture
                        }
                        // the volume line: drag a keyframe (time and level) or the line (the level between the keyframes around
                        // the finger), tap the line = a keyframe there, double tap a keyframe = delete it
                        suspend fun AwaitPointerEventScope.volumeGesture() {
                            val id = (hit as? Hit.VolKey)?.id ?: (hit as Hit.VolLine).id
                            val c = state.clips.firstOrNull { it.id == id } ?: return
                            val lv = state.clipLevels[id] ?: ClipLevel(0f)
                            val keys = lv.kf.sortedBy { it.t }
                            val key = (hit as? Hit.VolKey)?.let { h -> keys.firstOrNull { it.mt == h.mt } }
                            val va = anims[id]
                            val t0 = if (va == null) c.start else (c.start + ((start.x + sx()) / pps - va.start.value) / va.len.value.coerceAtLeast(0.001f) * c.length).coerceIn(c.start, c.end)
                            // the keyframes the line drag moves: the ones on either side of the finger (none: the clip's level)
                            val around = if (key != null) emptyList() else listOfNotNull(keys.lastOrNull { it.t <= t0 }, keys.firstOrNull { it.t > t0 })
                            val db0 = key?.v?.firstOrNull()?.toFloat() ?: lv.at(t0)
                            val pos0 = ClipLevel.pos(db0)
                            val i = keys.indexOf(key)
                            val lo = maxOf(c.start, keys.getOrNull(i - 1)?.t?.plus(FRAME) ?: c.start)
                            val hi = minOf(lastFrame(c.start, c.end), keys.getOrNull(i + 1)?.t?.minus(FRAME) ?: Float.MAX_VALUE)
                            var moved = false
                            var origin = start
                            var lastDb = db0
                            var lastT = key?.t ?: t0
                            var lastStep = Math.round(db0)
                            try { while (true) {
                                val ev = awaitPointerEvent()
                                val p = ev.changes.filter { it.pressed }
                                // (the system took the gesture – ACTION_CANCEL, GestureCancel.kt: undone as two fingers are)
                                val sysCancel = p.isEmpty() && ev.isSystemCancel()
                                if (p.isEmpty() && !sysCancel) break
                                if (sysCancel || p.size >= 2 || ev.changes.any { it.isConsumed }) {
                                    volEdit = null; volTip = null; state.liveLevelDelta = null; state.liveLevelClip = null
                                    if (!sysCancel) while (awaitPointerEvent().changes.any { it.pressed }) { }
                                    return
                                }
                                val ch = p[0]
                                // measured from where the drag began (past the touch slop), so nothing jumps when it starts
                                if (!moved && (ch.position - start).getDistance() > viewConfiguration.touchSlop) { moved = true; origin = ch.position; haptics.tick() }
                                if (!moved) continue
                                ch.consume()
                                val d = ch.position - origin
                                var db = ClipLevel.dbAt(pos0 - d.y / volRangePx).coerceIn(ClipLevel.MIN_DB, ClipLevel.MAX_DB)
                                // 0 dB holds a little (the clip's own level)
                                if (abs(db) < 0.4f) db = 0f
                                val step = Math.round(db)
                                if (step != lastStep) { haptics.tick(); lastStep = step }
                                lastDb = db
                                val shown = if (key != null) {
                                    lastT = if (lo <= hi) snapFrame(key.t + d.x / pps).coerceIn(lo, hi) else key.t
                                    lv.copy(kf = lv.kf.map { if (it.mt == key.mt) it.copy(t = lastT, v = listOf(db.toDouble())) else it })
                                } else if (around.isEmpty()) ClipLevel(db)
                                else {
                                    val delta = db - db0
                                    lv.copy(kf = lv.kf.map { k -> if (around.any { it.mt == k.mt }) k.copy(v = listOf(((k.v.firstOrNull() ?: 0.0) + delta).coerceIn(ClipLevel.MIN_DB.toDouble(), ClipLevel.MAX_DB.toDouble()))) else k })
                                }
                                volEdit = id to shown
                                // heard while dragging: the change of the level where the playhead is (if it is in the clip)
                                val ph = state.playhead
                                state.liveLevelDelta = if (ph >= c.start && ph < c.end) shown.at(ph) - lv.at(ph) else null
                                state.liveLevelClip = c.id
                                // the level over the point being dragged (the line moves slower than the finger)
                                val tipAt = va?.let { an ->
                                    val (bt, bb) = volBand(an)
                                    val x = if (key == null) ch.position.x else (an.start.value + (lastT - c.start) / c.length.coerceAtLeast(0.001f) * an.len.value) * pps - sx()
                                    Offset(x, bb - ClipLevel.pos(db) * (bb - bt) + rulerPx - scrollY)
                                } ?: ch.position
                                volTip = tipAt to db
                            } } catch (e: kotlinx.coroutines.CancellationException) {
                                // (the timeline left mid-drag: nothing is saved, and the dragged level isn't heard any more)
                                volEdit = null; volTip = null; state.liveLevelDelta = null; state.liveLevelClip = null
                                throw e
                            }
                            volTip = null
                            state.liveLevelDelta = null; state.liveLevelClip = null
                            val b = state.props
                            if (!moved) {
                                if (key != null) {
                                    val now = down.uptimeMillis
                                    if (volTap[0] == id && volTap[1] == key.mt && now - volTap[2] < viewConfiguration.doubleTapTimeoutMillis * 2) {
                                        volTap[2] = 0L
                                        haptics.heavy()
                                        volEdit = id to lv.copy(kf = lv.kf.filter { it.mt != key.mt })
                                        b?.deleteLevelKey(id, key.mt)
                                    } else { volTap[0] = id; volTap[1] = key.mt; volTap[2] = now; haptics.tick() }
                                } else {
                                    haptics.confirm()
                                    b?.addLevelKey(id, snapFrame(t0).coerceIn(c.start, lastFrame(c.start, c.end)))
                                }
                                return
                            }
                            haptics.confirm()
                            when {
                                key != null -> b?.moveLevelKey(id, key.mt, lastT, lastDb.toDouble())
                                else -> b?.setLevelLine(id, around.map { k -> k.mt to ((k.v.firstOrNull() ?: 0.0) + (lastDb - db0)) }, lastDb.toDouble())
                            }
                            // the preview stays until the engine's levels arrive (or a while, if nothing changed)
                            val pending = volEdit
                            scope.launch { delay(1500); if (volEdit === pending) volEdit = null }
                        }
                        if (hit is Hit.VolKey || hit is Hit.VolLine) {
                            volumeGesture()
                            return@awaitEachGesture
                        }
                        // the selected gap clip's edge: its length (what follows ripples, as a storyline clip's trim)
                        suspend fun AwaitPointerEventScope.gapEdgeGesture(hit: Hit.GapEdge) {
                            val g = hit.gap
                            var moved = false
                            var lastD = 0f
                            magRepreview[0] = { magPreview(if (state.positionMode) magNow?.positionTrimGap(g.start, hit.left, lastD) else magNow?.trimGap(g.start, lastD, state.keepConnected), emptySet()) }
                            while (true) {
                                val ev = awaitPointerEvent()
                                val p = ev.changes.filter { it.pressed }
                                // (the system took the gesture – ACTION_CANCEL, GestureCancel.kt: undone as two fingers are)
                                val sysCancel = p.isEmpty() && ev.isSystemCancel()
                                if (p.isEmpty() && !sysCancel) break
                                if (sysCancel || p.size >= 2 || ev.changes.any { it.isConsumed }) {
                                    magPreview(null, emptySet()); snapLine = null; magDragging = false
                                    if (!sysCancel) while (awaitPointerEvent().changes.any { it.pressed }) { }
                                    return
                                }
                                val ch = p[0]
                                val dx = ch.position.x - start.x
                                if (!moved && abs(dx) > viewConfiguration.touchSlop) { moved = true; state.playing = false; haptics.tick(); magDragging = true }
                                if (!moved) continue
                                ch.consume()
                                // the right edge longer to the right, the left one longer to the left; as short as nothing
                                val d = ((if (hit.left) -dx else dx) / pps).coerceAtLeast(-g.len)
                                if ((d <= -g.len) != (lastD <= -g.len)) haptics.tick()
                                lastD = d
                                magRepreview[0]?.invoke()
                            }
                            magDragging = false
                            magRepreview[0] = null
                            if (moved && abs(lastD) * pps > 0.5f) {
                                haptics.confirm()
                                if (!state.magTrimGap(g.start, snapFrame(lastD), inEdge = hit.left)) magPreview(null, emptySet()) else magSettleLater()
                            } else magPreview(null, emptySet())
                            state.keepConnected = false
                        }
                        if (hit is Hit.GapEdge) {
                            gapEdgeGesture(hit)
                            return@awaitEachGesture
                        }
                        val orig: Clip? = when (hit) {
                            is Hit.Body -> state.clips.firstOrNull { it.id == hit.id }
                            is Hit.TrimL -> state.clips.firstOrNull { it.id == hit.id }
                            is Hit.TrimR -> state.clips.firstOrNull { it.id == hit.id }
                            else -> null
                        }
                        val a = orig?.let { anims[it.id] }
                        // linked clips (video ↔ audio) follow along while dragging
                        // several selected (lasso): the whole group follows along, tracks are kept
                        // (a clip in a compound clip, dragged without a tap first: all of it, as the tap selects it – the
                        // others were left behind)
                        val pressGroup = orig?.takeIf { hit is Hit.Body && tool != Tool.RAZOR && it.id !in state.multi && state.groupMembers(it).isNotEmpty() }
                            ?.let { state.withPartners(listOf(it.id)) }
                        val dragIds = pressGroup ?: state.multi
                        val groupDrag = orig != null && hit is Hit.Body && tool != Tool.RAZOR && orig.id in dragIds
                        // the magnetic timeline: the model as the gesture starts, and whether the clip is a storyline clip (its trims ripple)
                        val mag0 = magNow
                        val magLead = mag0 != null && orig != null && mag0.leadOf(orig.id) == orig.id
                        val magStory = mag0 != null && orig != null && mag0.isPrimary(orig.id)
                        // (Position mode: a storyline clip's trim overwrites its neighbour or leaves a gap clip – nothing ripples)
                        val positionTrim = mag0 != null && magLead && tool == Tool.POSITION
                        val rippleTrim = if (mag0 != null) magLead && !positionTrim else tool == Tool.RIPPLE
                        val partners: List<Pair<Clip, ClipAnim>> = if (groupDrag) {
                            state.clips.filter { it.id in dragIds && it.id != orig.id }.mapNotNull { pc -> anims[pc.id]?.let { pc to it } }
                        } else orig?.let { o -> state.partnersOf(o).mapNotNull { pc -> anims[pc.id]?.let { pc to it } } }.orEmpty()
                        val groupMinStart = if (groupDrag) (partners.map { it.first.start } + orig.start).min() else 0f
                        // selected captions move with the group (within their limits)
                        val groupCaps = if (groupDrag && pressGroup == null) state.multiCaptions else emptySet()
                        // (magnetic: the captions follow their clips and make room as they do – their neighbours don't stop the drag)
                        val capRange = if (groupCaps.isNotEmpty() && mag0 == null) state.captionGroupRange(groupCaps) else null
                        val candidates = if (groupDrag) {
                            val inGroup = dragIds
                            listOf(0f, state.playhead) + state.markers + state.clips.filter { it.id !in inGroup && it.id !in state.removing }.flatMap { listOf(it.start, it.end) }
                        } else state.snapCandidates(setOfNotNull(orig?.id) + partners.map { it.first.id })
                        val scroll0 = sx()
                        val scrollY0 = scrollY
                        var vertical = false
                        val seekPoints = state.snapCandidates(includePlayhead = false)
                        val centerCands = seekPoints.filter { abs(it - state.playhead) > 0.001f }
                        val vt = VelocityTracker()
                        vt.addPosition(down.uptimeMillis, down.position)
                        var moved = false
                        var multi = false
                        var cancelled = false
                        var lastSnap: Float? = null
                        var lastTarget = orig?.start ?: 0f
                        var lastLen = orig?.length ?: 0f
                        var curTrack = orig?.track ?: 0
                        var lastSpan = 0f
                        var pinchA: androidx.compose.ui.input.pointer.PointerId? = null
                        // scrubbing the playhead (ruler, or the timeline under a locked playhead): slower the further down the finger goes
                        val scrubT = ScrubTiers(28.dp.toPx(), 44.dp.toPx())
                        // (a finger held still wanders: the playhead doesn't, see FingerLeash)
                        val leash = FingerLeash.of(this)
                        leash.start(start.x, down.uptimeMillis)
                        // where the playhead stood while the finger rested: a thumb rolling as it lifts leaves it there
                        // (itself, not the finger's place again: snapping and the scrub's speed may answer otherwise)
                        var restPh = state.playhead
                        var scrubs = false
                        var rested = false
                        fun scrubX(ch: androidx.compose.ui.input.pointer.PointerInputChange): Float {
                            scrubs = true
                            return leash.at(ch.position.x, ch.uptimeMillis).also { if (leash.leaving) restPh = state.playhead }
                        }
                        scrubT.start(start.x, start.y, if (state.centerPlayhead) state.playhead.toDouble() else ((start.x + sx()) / pps).toDouble())
                        // clip edges and markers: a tick when the playhead passes one while scrubbing
                        val scrubEdges = centerCands.sorted()
                        var lastScrubPh = state.playhead
                        fun scrubTo(t: Float) {
                            state.scrubFinger = true
                            val lo = min(lastScrubPh, t); val hi = max(lastScrubPh, t)
                            if (lastSnap == null && scrubEdges.any { it > lo && it <= hi }) haptics.tick()
                            lastScrubPh = t
                            // (the finger's own way, not the frame grid's: the timeline under a locked playhead moved a whole
                            // frame at a time, 40 dp zoomed in – the monitor picks its frame itself, monitorTime)
                            state.playhead = t
                        }
                        var pinchB: androidx.compose.ui.input.pointer.PointerId? = null
                        var lastCentroid = Offset.Zero
                        val wasPlaying = state.playing

                        fun revert() {
                            // (what the drag showed goes at once: the loupe, its line and the frame at the edge)
                            edgeView = null; dragTip = null; state.trimView = null
                            // (the magnetic preview's neighbors back to where they are)
                            if (mag0 != null) magPreview(null, setOfNotNull(orig?.id) + partners.map { it.first.id })
                            if (orig != null && a != null && dragId == orig.id) {
                                capGroupDt = null
                                for ((pc, pa) in partners) {
                                    scope.launch { pa.start.animateTo(pc.start, Springs.settle()) }
                                    scope.launch { pa.len.animateTo(pc.length, Springs.settle()) }
                                    scope.launch { pa.track.animateTo(pc.track.toFloat(), Springs.track()) }
                                }
                                dragId = null
                                snapLine = null
                                scope.launch { a.start.animateTo(orig.start, Springs.settle()) }
                                scope.launch { a.len.animateTo(orig.length, Springs.settle()) }
                                scope.launch { a.track.animateTo(orig.track.toFloat(), Springs.track()) }
                                scope.launch { a.lift.animateTo(0f, Springs.lift()) }
                            }
                        }

                        fun applySnap(snap: Pair<Float, Float>?) {
                            val point = snap?.second
                            if (point != lastSnap) {
                                if (point != null) haptics.tick()
                                lastSnap = point
                                snapLine = point
                            }
                        }

                        // trim tool: slip (the clip's content) and roll (the edit point)
                        val slipping = tool == Tool.TRIM && hit is Hit.Body && orig != null
                        var slipD = 0f
                        val rollPair = (hit as? Hit.Roll)?.let { h -> state.clips.firstOrNull { it.id == h.left }?.let { l -> state.clips.firstOrNull { it.id == h.right }?.let { r -> l to r } } }
                        var rollD = 0f
                        // (a compound clip moves whole or not at all)
                        val lockedHit = (orig != null && state.locked(orig.track)) || pressGroup?.any { id -> state.clips.any { it.id == id && state.locked(it.track) } } == true || (rollPair != null && state.locked(rollPair.first.track))

                        fun beginDrag() {
                            if (orig == null || a == null) return
                            if (lockedHit) return
                            if (slipping) return
                            dragId = orig.id
                            if (!groupDrag) { state.selected = orig.id; state.multi = emptySet(); state.multiCaptions = emptySet() }
                            else if (pressGroup != null) { state.multiCaptions = emptySet(); state.selectedCaption = null; state.lassoSelect(pressGroup) }
                            // a storyline clip (or a group with one): the pill to keep its connected clips in place
                            if (mag0 != null && (magStory || (groupDrag && state.multi.any { mag0.isPrimary(it) })) && (hit is Hit.Body || magLead)) magDragging = true
                            haptics.tick()
                            if (hit is Hit.Body) scope.launch { a.lift.animateTo(1f, Springs.lift()) }
                        }

                        // hold the finger still on an empty area → selection box
                        var pendingEv: androidx.compose.ui.input.pointer.PointerEvent? = null
                        var lasso = false
                        var razorDrag = false
                        var razorT = 0f
                        var razorFrom = 0
                        // a quick swipe down through a clip (select/ripple tool) cuts it where the finger went down – unless
                        // the finger comes back up before it lifts
                        var knife = false
                        val knifeBack = KnifeBack.of(density)
                        knifeOff = false
                        if (capLaneLasso) lasso = true
                        else if (hit is Hit.Body && tool.moves && !lockedHit) {
                            val r = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var out: androidx.compose.ui.input.pointer.PointerEvent
                                while (true) {
                                    out = awaitPointerEvent()
                                    val p = out.changes.filter { it.pressed }
                                    if (p.size != 1 || out.changes.any { it.isConsumed } || (p[0].position - start).getDistance() > viewConfiguration.touchSlop) break
                                }
                                out
                            }
                            if (r == null) {
                                // held still on the clip → it lifts (free move, also between tracks)
                                moved = true
                                state.playing = false
                                beginDrag()
                                haptics.heavy()
                            } else pendingEv = r
                        } else if (hit is Hit.Empty) {
                            val r = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                                var out: androidx.compose.ui.input.pointer.PointerEvent
                                while (true) {
                                    out = awaitPointerEvent()
                                    val p = out.changes.filter { it.pressed }
                                    if (p.size != 1 || out.changes.any { it.isConsumed } || (p[0].position - start).getDistance() > viewConfiguration.touchSlop) break
                                }
                                out
                            }
                            if (r == null) lasso = true else pendingEv = r
                        }
                        suspend fun AwaitPointerEventScope.lassoGesture() {
                            haptics.heavy()
                            state.playing = false
                            fun content(o: Offset) = Offset(o.x + sx(), o.y - rulerPx + scrollY)
                            val pts = arrayListOf(content(start))
                            // (the magnetic timeline: transitions in the box are selected with the clips – they go with them)
                            var transHits = emptySet<Long>()
                            lassoPts = pts.toList()
                            val rects = clipRects()
                            val add = state.groupSelected || state.selected != null || state.selectedCaption != null
                            // the caption lane in screen coordinates (it doesn't scroll vertically)
                            val capTop = rulerBasePx
                            val capBottom = rulerPx
                            val capRows = laneRows
                            val capRowH = (capBottom - capTop) / capRows.size.coerceAtLeast(1)
                            var aborted = false
                            // (the system took the gesture: no finger is left to wait for)
                            var sysCancelled = false
                            // with the finger near the lane's left or right edge the timeline scrolls on its own
                            // (faster the closer it is), so the box can reach clips off screen; checked every frame,
                            // also while the finger rests there
                            val edgeZone = 44.dp.toPx()
                            val edgeStep = 22.dp.toPx()
                            var last: Offset? = null
                            while (true) {
                                val ev = withTimeoutOrNull(16L) { awaitPointerEvent() }
                                if (ev != null) {
                                    val p = ev.changes.filter { it.pressed }
                                    if (p.isEmpty()) { if (ev.isSystemCancel()) { aborted = true; sysCancelled = true }; break }
                                    if (p.size >= 2 || ev.changes.any { it.isConsumed }) { aborted = true; break }
                                    val ch = p[0]
                                    ch.consume()
                                    last = ch.position
                                }
                                val pos = last ?: continue
                                val push = when {
                                    pos.x < edgeZone -> -(edgeZone - pos.x) / edgeZone
                                    pos.x > laneWidth - edgeZone -> (pos.x - (laneWidth - edgeZone)) / edgeZone
                                    else -> 0f
                                }.coerceIn(-1f, 1f)
                                // (never past the project's end: the end can come into view, beyond it there is nothing to take in)
                                val endScroll = if (state.centerPlayhead) state.projectEnd * pps - laneWidth / 2f else state.projectEnd * pps - laneWidth + edgeZone
                                if (push != 0f) setScroll(min(sx() + push * edgeStep, max(sx(), endScroll)))
                                if (ev == null && push == 0f) continue
                                // selection box: from where the finger was held to where it is now
                                val q = content(pos)
                                val o = pts[0]
                                val box = listOf(o, Offset(q.x, o.y), q, Offset(o.x, q.y))
                                lassoPts = box
                                val drawnBox = abs(q.x - o.x) > 2f && abs(q.y - o.y) > 2f
                                val hits = if (drawnBox) TimelineTools.lassoHits(box, rects) else emptySet()
                                // (a transition is narrow: a box that comes within a finger's breadth of it catches it)
                                val reach = 8.dp.toPx()
                                transHits = if (drawnBox && state.magnetic) TimelineTools.lassoHits(box, state.transitions.filter { it.anchor == 0 && it.end > it.start }.associate { tr ->
                                    val ty = yOf(tr.track.toFloat())
                                    tr.id to androidx.compose.ui.geometry.Rect(tr.start * pps - reach, ty, tr.end * pps + reach, ty + hOf(tr.track.toFloat()))
                                }) else emptySet()
                                // captions: the box (in screen height) reaches into the lane – with several tracks into the
                                // caption's own row – and covers part of the block
                                val sy0 = min(o.y, q.y) + rulerPx - scrollY
                                val sy1 = max(o.y, q.y) + rulerPx - scrollY
                                val cx0 = min(o.x, q.x)
                                val cx1 = max(o.x, q.x)
                                val capHits = if (drawnBox && capBottom > capTop && sy1 >= capTop && sy0 <= capBottom)
                                    state.captions.filter { c ->
                                        val y = capTop + capRows.indexOf(c.track).coerceAtLeast(0) * capRowH
                                        c.end * pps >= cx0 && c.start * pps <= cx1 && sy1 >= y && sy0 <= y + capRowH
                                    }.map { it.id }.toSet() else emptySet()
                                if (hits != lassoLive || capHits != lassoCapLive) haptics.tick()
                                lassoLive = hits
                                lassoCapLive = capHits
                            }
                            val hits = lassoLive
                            val capHits = lassoCapLive
                            lassoCapLive = emptySet()
                            val drawn = lassoPts?.let { b -> b.size >= 4 && (abs(b[2].x - b[0].x) > 2f || abs(b[2].y - b[0].y) > 2f) } == true
                            lassoPts = null
                            lassoLive = emptySet()
                            if (aborted) {
                                if (!sysCancelled) while (awaitPointerEvent().changes.any { it.pressed }) { }
                                return
                            }
                            if (drawn) {
                                val any = hits.isNotEmpty() || capHits.isNotEmpty()
                                if (any) haptics.confirm()
                                // a lasso from an empty area adds to what was already selected only if new items were enclosed

                                if (any) state.lassoSelectAll(hits, capHits, add = add, transitionIds = transHits) else state.clearSelection()
                            }
                        }
                        if (lasso) {
                            lassoGesture()
                            return@awaitEachGesture
                        }

                        // an edge dragged: how far it has gone (px), a slow finger's movement made finer when zoomed out
                        val edgeDrag = !lockedHit && (hit is Hit.TrimL || hit is Hit.TrimR || hit is Hit.Roll)
                        var fine: FineTrim? = null
                        var fineX = 0f
                        /** The loupe over the row of [c]: its edge [at] s into the clip, against [beside] at [besideAt]. */
                        fun showEdge(c: Clip, startEdge: Boolean, at: Float, beside: Clip?, besideAt: Float, x: Float, title: String, text: String) {
                            val top = rulerPx + yOf(c.track.toFloat()) - scrollY
                            edgeView = EdgeView(c, startEdge, at, beside, besideAt, top, top + hOf(c.track.toFloat()), x + headerPx, title, text)
                        }
                        while (true) {
                            val ev = pendingEv?.also { pendingEv = null } ?: awaitPointerEvent()
                            if (ev.changes.any { it.isConsumed }) {
                                cancelled = true
                                transPreview = null
                                revert()
                                // wait until all fingers are lifted (the system's cancel has lifted them already)
                                if (ev.changes.any { it.pressed }) while (awaitPointerEvent().changes.any { it.pressed }) { }
                                break
                            }
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                val up = ev.changes.first().uptimeMillis
                                if (scrubs && !multi) {
                                    if (leash.rolled(up)) state.playhead = restPh
                                    rested = leash.resting(up)
                                }
                                break
                            }

                            if (pressed.size >= 2) {
                                // the same two fingers for the whole pinch (by id, not position in the list – a third finger
                                // being added or lifted otherwise caused a jump in the zoom)
                                var f0 = pressed.firstOrNull { it.id == pinchA }
                                var f1 = pressed.firstOrNull { it.id == pinchB }
                                val relock = f0 == null || f1 == null
                                if (relock) { f0 = pressed[0]; f1 = pressed[1]; pinchA = f0.id; pinchB = f1.id }
                                if (!multi || relock) {
                                    if (!multi) {
                                        multi = true
                                        transPreview = null
                                        revert()
                                    }
                                    lastSpan = max(minSpan, abs(f0.position.x - f1.position.x))
                                    lastCentroid = (f0.position + f1.position) / 2f
                                }
                                // horizontal distance with a floor: fingers on top of each other must not zoom ×30
                                val span = max(minSpan, abs(f0.position.x - f1.position.x))
                                val centroid = (f0.position + f1.position) / 2f
                                val zoom = span / lastSpan
                                // the time under the fingers follows the fingers (zoom + pan in one)
                                if (state.centerPlayhead) {
                                    // zoom around the playhead, panning moves the playhead
                                    pps = (pps * zoom).coerceIn(with(density) { 2.dp.toPx() }, with(density) { 400.dp.toPx() })
                                    state.playhead = (state.playhead - (centroid.x - lastCentroid.x) / pps).coerceAtLeast(0f)
                                } else {
                                    val anchorT = (lastCentroid.x + freeScroll) / pps
                                    pps = (pps * zoom).coerceIn(with(density) { 2.dp.toPx() }, with(density) { 400.dp.toPx() })
                                    freeScroll = (anchorT * pps - centroid.x).coerceAtLeast(0f)
                                }
                                lastSpan = span
                                lastCentroid = centroid
                                ev.changes.forEach { it.consume() }
                                continue
                            }
                            if (multi) continue

                            val ch = pressed.first()
                            vt.addPosition(ch.uptimeMillis, ch.position)
                            val d = ch.position - start
                            if (!moved && (abs(d.x) > viewConfiguration.touchSlop || abs(d.y) > viewConfiguration.touchSlop)) {
                                moved = true
                                vertical = hit is Hit.Empty && abs(d.y) > abs(d.x) * 1.2f
                                if (tool == Tool.RAZOR && (hit is Hit.Body || hit is Hit.Empty) && abs(d.y) > abs(d.x) * 1.2f) {
                                    // the razor is dragged up/down: the line shows across all tracks it passes
                                    razorDrag = true
                                    vertical = false
                                    razorT = ((start.x + sx()) / pps).coerceAtLeast(0f)
                                    if (abs(razorT - state.playhead) < snapPx / pps) razorT = state.playhead
                                    razorFrom = anyTrackAt(start.y - rulerAtDown + scrollY)
                                    razorLine = Triple(razorT, razorFrom, razorFrom)
                                    state.playing = false
                                    haptics.tick()
                                }
                                val quick = ch.uptimeMillis - down.uptimeMillis < KNIFE_MS
                                if (hit is Hit.Body && tool.moves && !lockedHit && quick && d.y > 0f && d.y > abs(d.x) * 1.5f) {
                                    knife = true
                                    knifeBack.update(d.y)
                                    razorDrag = true
                                    vertical = false
                                    razorT = snapFrame(((start.x + sx()) / pps).coerceAtLeast(0f))
                                    if (abs(razorT - state.playhead) < snapPx / pps) razorT = state.playhead
                                    razorFrom = anyTrackAt(start.y - rulerAtDown + scrollY)
                                    razorLine = Triple(razorT, razorFrom, razorFrom)
                                    state.playing = false
                                    haptics.tick()
                                }
                                if (knife) {
                                    // cutting, not moving
                                } else if (lockedHit && (hit is Hit.Body || hit is Hit.TrimL || hit is Hit.TrimR || hit is Hit.Roll)) {
                                    // locked track: nothing changes – the finger pans instead
                                    state.onNotice?.invoke(Str.t(R.string.timeline_track_locked))
                                    haptics.tick()
                                } else if (hit is Hit.Body || hit is Hit.TrimL || hit is Hit.TrimR) {
                                    if (tool == Tool.RAZOR && hit is Hit.Body) {
                                        // the razor doesn't drag clips – let it pan instead
                                    } else beginDrag()
                                }
                                if (hit is Hit.Ruler || (state.centerPlayhead && (hit is Hit.Empty || (hit is Hit.Body && tool == Tool.RAZOR)))) state.playing = false
                            }
                            if (!moved) continue
                            ch.consume()

                            // an edge, zoomed out: a slow finger moves it finely (see FineTrim), and it catches on fewer things
                            val dt = if (edgeDrag) {
                                val f = fine
                                if (f == null) {
                                    // (the way to where it began to count as a drag, at the speed it was made)
                                    fine = FineTrim(pps / density.density).also {
                                        fineX = it.move(d.x / density.density, ch.uptimeMillis - down.uptimeMillis) * density.density
                                    }
                                } else fineX += f.move((ch.position.x - ch.previousPosition.x) / density.density,
                                    ch.uptimeMillis - ch.previousUptimeMillis) * density.density
                                fineX / pps
                            } else d.x / pps
                            val thr = snapPx / pps * if (edgeDrag) FineTrim.slowest(pps / density.density) else 1f
                            when {
                                slipping && !lockedHit -> {
                                    // drag right = earlier frames into the clip (a slip, as in other editing programs)
                                    val want = state.slipFor(orig, dt)
                                    slipD = state.slipLimit(orig, want)
                                    if (DEBUG_GESTURES) println("slip move want=$want d=$slipD")
                                    if (orig.kind == ClipKind.VIDEO) state.trimView = orig.copy(srcIn = orig.srcIn + slipD).frameAt(orig.start)
                                }
                                rollPair != null && !lockedHit -> {
                                    val (l, r) = rollPair
                                    var d = state.rollLimit(l, r, dt)
                                    val snap = if (state.magnet) state.nearestSnap(listOf(r.start + d), candidates.filter { abs(it - r.start) > 0.001f }, thr) else null
                                    if (snap != null) d = state.rollLimit(l, r, d + snap.first)
                                    applySnap(snap)
                                    rollD = d
                                    val la = anims[l.id]; val ra = anims[r.id]
                                    val spec = if (snap != null) Springs.snap() else Springs.follow()
                                    la?.let { x -> scope.launch { x.len.animateTo(l.length + d, spec) } }
                                    ra?.let { x -> scope.launch { x.start.animateTo(r.start + d, spec) }; scope.launch { x.len.animateTo(r.length - d, spec) } }
                                    showEdge(r, true, d, l, l.length + d, ch.position.x, Str.t(R.string.timeline_edge_cut, l.name, r.name),
                                        signedSeconds(d))
                                    if (r.kind == ClipKind.VIDEO) state.trimView = r.frameAt(snapFrame(r.start + d)).copy(
                                        pair = l.takeIf { it.kind == ClipKind.VIDEO }?.let { it.frameAt(snapFrame(it.end + d) - FRAME) },
                                        pairLeft = true)
                                }
                                razorDrag -> {
                                    val cur = anyTrackAt(ch.position.y - rulerPx + scrollY)
                                    if (cur != razorLine?.third) {
                                        haptics.tick()
                                        razorLine = Triple(razorT, razorFrom, cur)
                                    }
                                    // the swipe's cut: back up where it went down takes it back, down again cuts again
                                    if (knife && knifeBack.update(ch.position.y - start.y)) {
                                        haptics.tick()
                                        knifeOff = !knifeBack.on
                                    }
                                }
                                hit is Hit.Body && dragId == orig?.id && orig != null && a != null -> {
                                    val floorT = if (groupDrag) orig.start - groupMinStart else 0f
                                    val raw = (orig.start + dt).coerceAtLeast(floorT)
                                    // magnetic, a storyline clip moved among the others: no snapping to the other clips' edges
                                    // – they are where they were, not where the preview shows them, and the clip lands at an
                                    // edit point anyway (the line shows which: see below)
                                    val magReorder = mag0 != null && tool != Tool.POSITION &&
                                        (if (groupDrag) state.multi.any { mag0.isPrimary(it) } else magStory && curTrack == orig.track)
                                    val snap = if (state.magnet && !magReorder) state.nearestSnap(listOf(raw, raw + orig.length), candidates, thr) else null
                                    var target = (raw + (snap?.first ?: 0f)).coerceAtLeast(floorT)
                                    if (capRange != null) {
                                        target = orig.start + (target - orig.start).coerceIn(capRange.start, capRange.endInclusive)
                                        capGroupDt = groupCaps to (target - orig.start)
                                    }
                                    applySnap(snap)
                                    // (off the storyline's row: the landing line doesn't stay behind)
                                    if (!magReorder && snap == null && mag0 != null) snapLine = null
                                    lastTarget = target
                                    val spec = if (snap != null) Springs.snap() else Springs.follow()
                                    scope.launch { a.start.animateTo(target, spec) }
                                    for ((pc, pa) in partners) scope.launch { pa.start.animateTo((pc.start + (target - orig.start)).coerceAtLeast(0f), spec) }
                                    val nt = if (groupDrag) curTrack else trackAt(ch.position.y - rulerPx + scrollY, orig.kind.track)
                                    if (nt != curTrack) {
                                        curTrack = nt
                                        haptics.tick()
                                        scope.launch { a.track.animateTo(nt.toFloat(), Springs.track()) }
                                        // linked partners go as many tracks the other way (as when released)
                                        if (!groupDrag) for ((pc, pa) in partners) scope.launch { pa.track.animateTo(state.partnerTrack(orig, nt, pc).toFloat(), Springs.track()) }
                                    }
                                    hoverTrack = if (groupDrag) -1 else curTrack
                                    // magnetic: the neighbors make room (or close up) while the clip is dragged
                                    if (mag0 != null) {
                                        val tgt = target
                                        val trk = curTrack
                                        val follow = setOf(orig.id) + partners.map { it.first.id }
                                        magRepreview[0] = {
                                            val m = magNow
                                            val plan = when {
                                                m == null -> null
                                                groupDrag -> m.moveBlock(state.multi, tgt - orig.start, state.keepConnected)
                                                tool == Tool.POSITION && m.isPrimary(orig.id) && trk == orig.track -> m.positionMove(orig.id, tgt, state.keepConnected)
                                                else -> m.move(orig.id, tgt, rows().engineIndex(trk), state.keepConnected, alone = !state.linkedSelection)
                                            }
                                            magPreview(plan, follow)
                                            // the line where the clip will land (in the timeline as the preview shows it); a
                                            // tick as it moves to another edit point
                                            if (magReorder && trk == orig.track) {
                                                val land = plan?.clip(orig.id)?.start ?: orig.start
                                                if (snapLine != land) { if (snapLine != null) haptics.tick(); snapLine = land }
                                            }
                                        }
                                        magRepreview[0]?.invoke()
                                    }
                                }
                                hit is Hit.TrimL && dragId == orig?.id && orig != null && a != null -> {
                                    // (as far as the source has material beyond the edge – a reversed clip's from its other end)
                                    var lo = max(0f, orig.start - orig.roomBefore())
                                    if (!rippleTrim && !positionTrim) {
                                        val prevEnd = state.clips.filter { it.track == orig.track && it.id != orig.id && it.end <= orig.start + 0.001f }.maxOfOrNull { it.end }
                                        if (prevEnd != null) lo = max(lo, prevEnd)
                                    }
                                    var s = (orig.start + dt).coerceInSafe(lo, orig.end - minOf(FRAME, orig.length))
                                    val snap = if (state.magnet) state.nearestSnap(listOf(s), FineTrim.points(candidates, orig.start, pps / density.density), thr) else null
                                    if (snap != null) s = (s + snap.first).coerceInSafe(lo, orig.end - minOf(FRAME, orig.length))
                                    applySnap(snap)
                                    lastTarget = s
                                    lastLen = orig.end - s
                                    // the edge large, with what the drag changes and the clip's new length
                                    val shownS = if (rippleTrim) orig.start else s
                                    // (against the edge, or partly under it: Position mode's trim takes over a part of the clip beside)
                                    val before = state.clips.firstOrNull { it.track == orig.track && it.id != orig.id && it.start < shownS - 0.004f && it.end > shownS - 0.004f }
                                    showEdge(orig, true, s - orig.start, before, before?.let { min(it.length, shownS - it.start) } ?: 0f, ch.position.x,
                                        Str.t(R.string.timeline_edge_start, orig.name), trimTip(orig.start - s, orig.end - s))
                                    // a line exactly on the new edge; and, where the clips after stay put, the outline of what is cut away
                                    dragTip = DragTip(
                                        ch.position, "", if (rippleTrim) orig.start else s,
                                        if (!rippleTrim && mag0 == null && s > orig.start + 1e-3f)
                                            Triple(orig.start, s, listOf(orig.track) + partners.filter { abs(it.first.start - orig.start) < 0.02f }.map { it.first.track })
                                        else null,
                                    )
                                    // the incoming frame, beside the outgoing clip's last frame when a clip ends right here
                                    // (the edge lands on a whole frame: the frame there, as the edit will start with it)
                                    if (orig.kind == ClipKind.VIDEO) state.trimView = orig.frameAt(snapFrame(s)).copy(
                                        // (a clip the edge has gone in over: its frame there)
                                        pair = (before?.takeIf { positionTrim } ?: state.clips.firstOrNull { it.track == orig.track && it.id != orig.id && it.kind == ClipKind.VIDEO && abs(it.end - orig.start) < 0.02f })
                                            ?.takeIf { it.kind == ClipKind.VIDEO }?.let { l -> l.frameAt(((if (l.end > shownS + 0.004f && l.id == before?.id) snapFrame(shownS) else l.end) - FRAME).coerceAtLeast(l.start)) },
                                        pairLeft = true)
                                    val spec = if (snap != null) Springs.snap() else Springs.follow()
                                    a.leftEdge = true
                                    // ripple: the clip stays put and only the start is shortened (the rest moves in) – as when released
                                    if (rippleTrim) scope.launch { a.start.animateTo(orig.start, spec) }
                                    else scope.launch { a.start.animateTo(s, spec) }
                                    scope.launch { a.len.animateTo(orig.end - s, spec) }
                                    for ((pc, pa) in partners) if (abs(pc.start - orig.start) < 0.02f) {
                                        pa.leftEdge = true
                                        if (rippleTrim) scope.launch { pa.len.animateTo(pc.length - (s - orig.start), spec) }
                                        else {
                                            scope.launch { pa.start.animateTo(s, spec) }
                                            scope.launch { pa.len.animateTo(pc.end - s, spec) }
                                        }
                                    }
                                    if (mag0 != null) {
                                        val cut = s - orig.start
                                        val follow = setOf(orig.id) + partners.map { it.first.id }
                                        magRepreview[0] = { magPreview(if (positionTrim) magNow?.positionTrim(orig.id, true, cut) else magNow?.trim(orig.id, true, cut, state.keepConnected), follow) }
                                        magRepreview[0]?.invoke()
                                    }
                                }
                                hit is Hit.TrimR && dragId == orig?.id && orig != null && a != null -> {
                                    var hi = orig.end + orig.roomAfter()
                                    if (!rippleTrim && !positionTrim) {
                                        val nextStart = state.clips.filter { it.track == orig.track && it.id != orig.id && it.start >= orig.end - 0.001f }.minOfOrNull { it.start }
                                        if (nextStart != null) hi = min(hi, nextStart)
                                    }
                                    var e = (orig.end + dt).coerceInSafe(orig.start + minOf(FRAME, orig.length), hi)
                                    val snap = if (state.magnet) state.nearestSnap(listOf(e), FineTrim.points(candidates, orig.end, pps / density.density), thr) else null
                                    if (snap != null) e = (e + snap.first).coerceInSafe(orig.start + minOf(FRAME, orig.length), hi)
                                    applySnap(snap)
                                    lastLen = e - orig.start
                                    val shownE = if (rippleTrim) orig.end else e
                                    val after = state.clips.firstOrNull { it.track == orig.track && it.id != orig.id && it.end > shownE + 0.004f && it.start < shownE + 0.004f }
                                    showEdge(orig, false, e - orig.start, after, after?.let { max(0f, shownE - it.start) } ?: 0f,
                                        ch.position.x, Str.t(R.string.timeline_edge_end, orig.name), trimTip(e - orig.end, e - orig.start))
                                    dragTip = DragTip(
                                        ch.position, "", e,
                                        if (!rippleTrim && mag0 == null && e < orig.end - 1e-3f)
                                            Triple(e, orig.end, listOf(orig.track) + partners.filter { abs(it.first.end - orig.end) < 0.02f }.map { it.first.track })
                                        else null,
                                    )
                                    // the outgoing frame, beside the next clip's first frame when one starts right here
                                    // (the last frame before the edge, which lands on a whole frame)
                                    if (orig.kind == ClipKind.VIDEO) state.trimView = orig.frameAt(snapFrame(e) - FRAME).copy(
                                        pair = after?.takeIf { positionTrim && it.kind == ClipKind.VIDEO }?.let { r -> r.frameAt(snapFrame(shownE).coerceIn(r.start, r.end - FRAME.coerceAtMost(r.length))) }
                                            ?: state.clips.firstOrNull { it.track == orig.track && it.id != orig.id && it.kind == ClipKind.VIDEO && abs(it.start - orig.end) < 0.02f }
                                                ?.let { r -> r.frameAt(r.start) },
                                        pairLeft = false)
                                    val spec = if (snap != null) Springs.snap() else Springs.follow()
                                    a.leftEdge = false
                                    scope.launch { a.len.animateTo(e - orig.start, spec) }
                                    for ((pc, pa) in partners) if (abs(pc.end - orig.end) < 0.02f) { pa.leftEdge = false; scope.launch { pa.len.animateTo(e - pc.start, spec) } }
                                    if (mag0 != null) {
                                        val dl = e - orig.end
                                        val follow = setOf(orig.id) + partners.map { it.first.id }
                                        magRepreview[0] = { magPreview(if (positionTrim) magNow?.positionTrim(orig.id, false, dl) else magNow?.trim(orig.id, false, dl, state.keepConnected), follow) }
                                        magRepreview[0]?.invoke()
                                    }
                                }
                                hit is Hit.TransEdge -> {
                                    val tr = state.transitions.firstOrNull { it.id == hit.id }
                                    if (tr != null) {
                                        val t = ((ch.position.x + sx()) / pps)
                                        loupe = ch.position
                                        val (r0, r1) = tr.resized(hit.left, snapFrame(t), FRAME)
                                        // within a few pixels of nothing: none (it snaps there – a short way only)
                                        val zero = (r1 - r0) * pps < fadeZeroPx
                                        val at = when (tr.anchor) { -1 -> tr.start; 1 -> tr.end; else -> tr.cut }
                                        val (s0, e0) = if (zero) at to at else r0 to r1
                                        val prev = transPreview
                                        val len = e0 - s0
                                        // tick for every half second, a firmer click at nothing
                                        if (prev != null && (prev.end <= prev.start) != zero) haptics.press()
                                        else if (prev != null && (len * 2).toInt() != ((prev.end - prev.start) * 2).toInt()) haptics.tick()
                                        transPreview = tr.copy(start = s0, end = e0)
                                    }
                                }
                                hit is Hit.Fade -> {
                                    val c = state.clips.firstOrNull { it.id == hit.id }
                                    if (c != null) {
                                        val neighbor = state.clips.firstOrNull { o ->
                                            o.id != c.id && o.track == c.track && o.kind.track == c.kind.track &&
                                                o.id !in state.removing && (if (hit.inEdge) meetAtCut(o, c) else meetAtCut(c, o))
                                        }
                                        // the dot moves with the finger from where it was: on from the fade (or crossfade) there is, so
                                        // a short drag gives a short fade
                                        val existing = state.transitions.firstOrNull { if (hit.inEdge) it.to == c.id else it.from == c.id }
                                        val dx = (ch.position.x - start.x) / pps
                                        val into = fadeReach(state.transitions, null, c.id, hit.inEdge) + if (hit.inEdge) dx else -dx
                                        // into the clip (away from its edge): a fade on this clip alone, also where another clip
                                        // touches the edge; across the edge into the clip beside it: a crossfade, centered on the cut;
                                        // within a few pixels of the edge: none (it snaps there – a short way only)
                                        val cut = if (hit.inEdge) c.start else c.end
                                        val zero = abs(into) * pps < fadeZeroPx || (into < 0f && neighbor == null)
                                        val cross = !zero && into < 0f
                                        val len = if (zero) 0f else maxOf(FRAME, snapFrame(
                                            if (cross) (-into).coerceAtMost(minOf(c.length, neighbor!!.length) * 0.9f)
                                            else into.coerceIn(0f, c.length * 0.9f)
                                        ))
                                        val prev = transPreview
                                        val id = existing?.id ?: -1L
                                        val next = when {
                                            cross -> UiTransition(id, c.track, cut - len, cut + len, 0, cut,
                                                from = if (hit.inEdge) neighbor!!.id else c.id, to = if (hit.inEdge) c.id else neighbor!!.id)
                                            hit.inEdge -> UiTransition(id, c.track, c.start, c.start + len, -1, to = c.id)
                                            else -> UiTransition(id, c.track, c.end - len, c.end, 1, from = c.id)
                                        }
                                        // (a click for each half second, and a firmer one where the fade turns into a crossfade or
                                        // into none)
                                        val prevLen = prev?.let { (it.end - it.start) / (if (it.anchor == 0) 2 else 1) }
                                        if (prev != null && ((prev.anchor == 0) != cross || (prevLen!! <= 0f) != zero)) haptics.press()
                                        else if (prevLen != null && (len * 2).toInt() != (prevLen * 2).toInt()) haptics.tick()
                                        transPreview = next
                                        // by the finger: which fade it is and how long
                                        dragTip = DragTip(
                                            ch.position,
                                            Str.t(if (cross) R.string.app_crossfade else if (hit.inEdge) R.string.app_fade_in else R.string.app_fade_out) +
                                                " · " + Str.t(R.string.design_seconds_decimal, next.end - next.start),
                                        )
                                    }
                                }
                                hit is Hit.Ruler && !state.centerPlayhead -> {
                                    val raw = scrubT.at(scrubX(ch), ch.position.y, 1.0 / pps).toFloat().coerceAtLeast(0f)
                                    if (scrubT.changed) { scrubTier = scrubT.tier; haptics.tick() }
                                    // snapping only at full speed (slowed down = precise positioning)
                                    val snap = if (state.magnet && scrubT.tier == 0) state.stickySnap(raw, seekPoints, thr, lastSnap) else null
                                    applySnap(snap)
                                    scrubTo(raw + (snap?.first ?: 0f))
                                }
                                hit is Hit.Empty && vertical -> {
                                    scrollY = clampY(scrollY0 - d.y)
                                }
                                else -> {
                                    if (state.centerPlayhead) {
                                        // drag the timeline under the playhead (slower further down); snap to clip edges at full speed
                                        val raw = scrubT.at(scrubX(ch), ch.position.y, -1.0 / pps).toFloat().coerceAtLeast(0f)
                                        if (scrubT.changed) { scrubTier = scrubT.tier; haptics.tick() }
                                        val snap = if (state.magnet && scrubT.tier == 0) state.stickySnap(raw, centerCands, thr, lastSnap) else null
                                        applySnap(snap)
                                        scrubTo((raw + (snap?.first ?: 0f)).coerceAtLeast(0f))
                                    } else setScroll(scroll0 - d.x)
                                }
                            }
                        }

                        if (DEBUG_GESTURES) println("TL end cancelled=$cancelled multi=$multi moved=$moved razor=$razorDrag knife=$knife line=$razorLine")
                        dragTip = null
                        if (cancelled || multi) {
                            // cancelled or two fingers (zoom): clear trim frame, snap line and previews
                            razorLine = null
                            knifeOff = false
                            scrubTier = 0
                            loupe = null
                            edgeView = null
                            hoverTrack = -1
                            snapLine = null
                            state.trimView = null
                            rollPair?.let { (l, r) ->
                                anims[l.id]?.let { x -> scope.launch { x.len.animateTo(l.length, Springs.settle()) } }
                                anims[r.id]?.let { x -> scope.launch { x.start.animateTo(r.start, Springs.settle()) }; scope.launch { x.len.animateTo(r.length, Springs.settle()) } }
                            }
                            return@awaitEachGesture
                        }
                        if (slipping && moved) {
                            loupe = null
                            edgeView = null
                            state.trimView = null
                            if (DEBUG_GESTURES) println("slip release d=$slipD"); if (abs(slipD) > 1e-4f) { haptics.confirm(); state.slip(orig.id, slipD) }
                            return@awaitEachGesture
                        }
                        if (rollPair != null && moved) {
                            loupe = null
                            edgeView = null
                            state.trimView = null
                            snapLine = null
                            val (l, r) = rollPair
                            if (abs(rollD) > 1e-4f && state.roll(l.id, r.id, rollD) != 0f) haptics.confirm()
                            else {
                                // no change: back
                                anims[l.id]?.let { x -> scope.launch { x.len.animateTo(l.length, Springs.settle()) } }
                                anims[r.id]?.let { x -> scope.launch { x.start.animateTo(r.start, Springs.settle()) }; scope.launch { x.len.animateTo(r.length, Springs.settle()) } }
                            }
                            return@awaitEachGesture
                        }
                        if (razorDrag) {
                            val line = razorLine
                            razorLine = null
                            knifeOff = false
                            if (line != null && !(knife && !knifeBack.on)) {
                                if (knife && line.second == line.third && orig != null) {
                                    // one track: the same as the razor's tap (linked sound follows the engine's rules)
                                    // (the same rule as every cut: at least a frame on each side; refused, it says why)
                                    if (cutPoint(orig, line.first) != null) haptics.confirm()
                                    state.split(orig.id, line.first)
                                } else {
                                    val n = state.razorAcross(line.first, min(line.second, line.third)..max(line.second, line.third))
                                    if (n > 0) haptics.confirm()
                                }
                            }
                            return@awaitEachGesture
                        }

                        fun tapped() {
                            // tap at the boundary between two clips: the edit point is selected (where a transition can be added)
                            if (tool != Tool.RAZOR && state.props != null && !state.groupSelected &&
                                (hit is Hit.Body || hit is Hit.TrimL || hit is Hit.TrimR || hit is Hit.Roll || hit is Hit.Fade)) {
                                val y = start.y - rulerAtDown + scrollY
                                val cx = start.x + sx()
                                val near = state.cutPairs().mapNotNull { (l, r) ->
                                    val ty = yOf(l.track.toFloat())
                                    if (y < ty || y > ty + hOf(l.track.toFloat())) return@mapNotNull null
                                    // short clips: the zone takes at most a quarter of each (the rest selects the clip)
                                    val zone = minOf(cutTapPx, l.length * pps / 4f, r.length * pps / 4f)
                                    val d = abs(cx - r.start * pps)
                                    if (d < zone) Triple(l, r, d) else null
                                }.minByOrNull { it.third }
                                if (near != null) {
                                    val (l, r) = near
                                    haptics.tick()
                                    state.playing = false
                                    // if there's already a transition there: it gets selected
                                    val existing = state.transitions.firstOrNull { it.track == l.track && it.anchor == 0 && abs(it.cut - r.start) < 0.02f }
                                    if (existing != null) { state.clearSelection(); state.selectedTransition = existing.id }
                                    else state.selectCut(UiCut(l.track, r.start, l.id, r.id))
                                    return
                                }
                            }
                            // Tap
                            // a double tap on a track (on a clip or between them) opens it – an audio track for the clips'
                            // volume lines, taller, with the line to draw keyframes on; a video track as tall (between its clips:
                            // two taps on a video clip still select and deselect it) – or closes it again
                            if (tool != Tool.RAZOR && state.props != null && (hit is Hit.Body || hit is Hit.TrimL || hit is Hit.TrimR || hit == Hit.Empty)) {
                                val ti = anyTrackAt(start.y - rulerAtDown + scrollY)
                                if (rows().getOrNull(ti)?.kind == TrackKind.VIDEO && hit != Hit.Empty) trackTap[0] = -1L
                                else {
                                    if (trackTap[0] == ti.toLong() && down.uptimeMillis - trackTap[1] < viewConfiguration.doubleTapTimeoutMillis) {
                                        trackTap[0] = -1L
                                        haptics.confirm()
                                        state.toggleOpen(ti)
                                        return
                                    }
                                    trackTap[0] = ti.toLong(); trackTap[1] = down.uptimeMillis
                                }
                            }

                            when (hit) {
                                is Hit.Body -> {
                                    val c = orig ?: return
                                    if (tool == Tool.RAZOR) {
                                        var t = (start.x + sx()) / pps
                                        if (abs(t - state.playhead) < snapPx / pps) t = state.playhead
                                        haptics.confirm()
                                        state.split(c.id, t)
                                    } else if (state.groupSelected) {
                                        // several selected: tap adds or removes the clip
                                        state.toggleMulti(c.id)
                                        haptics.tick()
                                    } else {
                                        // compound clip: the whole group is selected
                                        state.tapSelect(c.id)
                                        haptics.tick()
                                        a?.let { an -> scope.launch { an.pulse.snapTo(0.93f); an.pulse.animateTo(1f, Springs.pop()) } }
                                    }
                                }
                                is Hit.TrimL, is Hit.TrimR -> {
                                    // an edge of a clip that isn't selected: the tap selects the clip
                                    val id = (hit as? Hit.TrimL)?.id ?: (hit as Hit.TrimR).id
                                    if (state.groupSelected) { state.toggleMulti(id); haptics.tick() }
                                    else if (state.selected != id) { state.tapSelect(id); haptics.tick() }
                                }
                                is Hit.Fade, is Hit.Roll, is Hit.Cap, Hit.CapLane, is Hit.VolKey, is Hit.VolLine -> Unit
                                is Hit.TransBody, is Hit.TransEdge -> {
                                    val id = if (hit is Hit.TransBody) hit.id else (hit as Hit.TransEdge).id
                                    if (state.magnetic && state.multi.isNotEmpty()) {
                                        // a group selected: the transition is added to it (or taken out) – it goes with the clips
                                        state.toggleMultiTransition(id)
                                        haptics.tick()
                                        return
                                    }
                                    state.selected = null
                                    state.selectedTransition = if (state.selectedTransition == id) null else id
                                    haptics.tick()
                                }
                                Hit.Ruler -> {
                                    state.playing = false
                                    val raw = ((start.x + sx()) / pps).coerceAtLeast(0f)
                                    val point = if (state.magnet) state.stickySnap(raw, seekPoints, snapPx / pps, null)?.second else null
                                    if (point != null) haptics.tick()
                                    val target = snapFrame(point ?: raw)
                                    // A new gesture, starting playback or opening a panel cancels this motion.
                                    flingJob = scope.launch {
                                        glidePlayhead(state, target)
                                    }
                                }
                                Hit.Empty -> {
                                    // the magnetic timeline: a gap clip on the storyline is selected (as a clip)
                                    val g = gapAtTouch(start + Offset(0f, rulerPx - rulerAtDown))
                                    // (the caption open in Write stays: letting go of it would close Write)
                                    val open = state.selectedCaption.takeIf { state.editingCaption }
                                    state.clearSelection()
                                    state.selectedCaption = open
                                    if (g != null && open == null && tool != Tool.RAZOR) { haptics.tick(); state.selectedGap = g }
                                }
                                is Hit.GapEdge -> Unit
                            }
                        }
                        if (!moved) {
                            tapped()
                            return@awaitEachGesture
                        }

                        snapLine = null
                        loupe = null
                        edgeView = null
                        hoverTrack = -1
                        state.trimView = null
                        fun dropped() {
                        when (hit) {
                            is Hit.Body -> {
                                if (orig != null && a != null && dragId == orig.id) {
                                    dragId = null
                                    scope.launch { a.lift.animateTo(0f, Springs.lift()) }
                                    if (groupDrag) {
                                        for ((_, pa) in partners) scope.launch { pa.lift.animateTo(0f, Springs.lift()) }
                                        if (lastTarget != orig.start) {
                                            haptics.confirm()
                                            // (magnetic also with captions chosen along: they hang on the clips and go with them. An ordinary
                                            // move wrote over the clips it landed on)
                                            capGroupDt = capGroupDt.takeIf { mag0 == null }
                                            if (mag0 != null) { if (!state.magMoveBlock(state.multi, lastTarget - orig.start, state.multiCaptions)) magPreview(null, emptySet()); magSettleLater() }
                                            else state.moveGroup(lastTarget - orig.start, insert = tool == Tool.RIPPLE)
                                            val pending = capGroupDt
                                            if (pending != null) scope.launch { delay(1500); if (capGroupDt === pending) capGroupDt = null }
                                        } else capGroupDt = null
                                    } else if (mag0 != null) {
                                        // magnetic: the plan the preview showed, made again from the timeline as it is
                                        val changed = (lastTarget != orig.start || curTrack != orig.track) && state.magMove(orig, lastTarget, curTrack, position = tool == Tool.POSITION)
                                        if (changed) haptics.confirm()
                                        else {
                                            magPreview(null, emptySet())
                                            for ((cl, an) in listOf(orig to a) + partners) {
                                                scope.launch { an.start.animateTo(cl.start, Springs.settle()) }
                                                scope.launch { an.track.animateTo(cl.track.toFloat(), Springs.track()) }
                                            }
                                        }
                                        magSettleLater()
                                    } else if (lastTarget != orig.start || curTrack != orig.track) {
                                        haptics.confirm()
                                        state.moveClip(orig, lastTarget, curTrack, insert = tool == Tool.RIPPLE)
                                        // a move the engine didn't take (the timeline stays the same): the clips slide back
                                        scope.launch {
                                            delay(1500)
                                            for ((cl, an) in listOf(orig to a) + partners) {
                                                val now = state.clips.firstOrNull { it.id == cl.id } ?: continue
                                                if (dragId != null) break
                                                if (abs(an.track.value - now.track) > 0.01f) launch { an.track.animateTo(now.track.toFloat(), Springs.track()) }
                                                if (abs(an.start.value - now.start) > 1e-3f) launch { an.start.animateTo(now.start, Springs.settle()) }
                                            }
                                        }
                                    }
                                }
                            }
                            // back where it started: no trim (and no undo step)
                            is Hit.TrimL, is Hit.TrimR -> if (orig != null && dragId == orig.id && abs(lastLen - orig.length) < 1e-4f && abs(lastTarget - orig.start) < 1e-4f) {
                                revert()
                            } else if (mag0 != null && orig != null && dragId == orig.id) {
                                // magnetic: a storyline clip ripples (its connected clips keep to their frames), others trim alone
                                dragId = null
                                haptics.confirm()
                                val inEdge = hit is Hit.TrimL
                                val delta = if (inEdge) (if (rippleTrim) orig.length - lastLen else lastTarget - orig.start) else lastLen - orig.length
                                if (!state.magTrim(orig.id, inEdge, delta)) { a?.leftEdge = false; magPreview(null, emptySet()) }
                                magSettleLater()
                            } else if (hit is Hit.TrimL && orig != null && dragId == orig.id) {
                                dragId = null
                                haptics.confirm()
                                if (tool == Tool.RIPPLE) {
                                    val updated = orig.copy(length = lastLen, srcIn = orig.srcIn + (orig.length - lastLen))
                                    state.trimCommit(updated, lastLen - orig.length)
                                } else {
                                    val updated = orig.copy(start = lastTarget, length = lastLen, srcIn = orig.srcIn + (lastTarget - orig.start))
                                    state.trimCommit(updated, 0f)
                                }
                            }
                            else if (orig != null && dragId == orig.id) {
                                dragId = null
                                haptics.confirm()
                                state.trimCommit(orig.copy(length = lastLen), if (tool == Tool.RIPPLE) lastLen - orig.length else 0f)
                            }
                            is Hit.TransEdge -> {
                                val p = transPreview?.takeIf { it.editable(state, fadeClips) && hit.original in state.transitions }
                                transPreview = null
                                if (p != null) {
                                    val len = p.end - p.start
                                    haptics.confirm()
                                    if (len <= 0f) state.props?.removeTransition(hit.id) else state.props?.resizeTransition(hit.id, len)
                                }
                            }
                            is Hit.Fade -> {
                                val p = transPreview?.takeIf {
                                    it.editable(state, fadeClips) &&
                                        state.transitions.firstOrNull { tr -> if (hit.inEdge) tr.to == hit.id else tr.from == hit.id } == hit.original
                                }
                                transPreview = null
                                if (p != null && p.end - p.start >= FRAME) {
                                    haptics.confirm()
                                    // a crossfade (dragged across the cut) or a fade on the clip alone (dragged into it)
                                    if (p.anchor == 0) state.props?.setTransition(hit.id, hit.inEdge, p.end - p.start)
                                    else state.props?.setFade(hit.id, hit.inEdge, p.end - p.start)
                                } else if (p != null && state.transitions.any { if (hit.inEdge) it.to == hit.id else it.from == hit.id }) {
                                    // dragged back to nothing: the fade there goes
                                    haptics.confirm()
                                    state.props?.setTransition(hit.id, hit.inEdge, null)
                                }
                            }
                            Hit.Ruler -> if (wasPlaying && !state.centerPlayhead) state.playing = true
                            else -> Unit
                        }
                        }
                        dropped()
                        val snappedInCenter = state.centerPlayhead && lastSnap != null
                        val slowScrub = scrubTier > 0
                        // (a tap on the ruler has its own way to its frame)
                        val scrubbed = moved && !vertical && (hit is Hit.Ruler || state.centerPlayhead && (hit is Hit.Empty || (hit is Hit.Body && tool == Tool.RAZOR)))
                        scrubTier = 0
                        if (!vertical && !snappedInCenter && !slowScrub && (hit is Hit.Empty || (hit is Hit.Body && tool == Tool.RAZOR) || (hit is Hit.Ruler && state.centerPlayhead))) {
                            throwTimeline(if (rested) 0f else -vt.calculateVelocity().x, settle = scrubbed || glideStopped)
                        }
                      } catch (e: kotlinx.coroutines.CancellationException) {
                        // the gesture was cancelled (tool changed, view disappeared): no temporary state may remain
                        abandonGesture()
                        throw e
                      } finally {
                        state.scrubFinger = false
                        touching[0] = false
                        // however the gesture ended (lifted, two fingers, a tap on a clip): a playhead it moved or stopped stands on
                        // a whole frame
                        if (!ph0.isNaN() && (glideStopped || state.playhead != ph0) && !state.playing && flingJob?.isActive != true) flingJob = scope.launch { settleOnFrame() }
                        magDragging = false
                        magRepreview[0] = null
                        state.keepConnected = false
                      }
                    }
                }
        ) {
            // Background, ruler, markers
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width
                // empty tracks as slim lanes (a darker strip)
                rows().indices.forEach { i ->
                    if (heightsPx[i] < fullPxOf(i) - 0.5f) drawRect(K.Deep.copy(alpha = 0.7f), Offset(0f, rulerPx + topsPx[i] - scrollY), Size(w, heightsPx[i]))
                }
                if (focus != null && targetRow != null) {
                    val y = if (targetRow < 0) rulerBasePx else rulerPx + topsPx[targetRow]
                    val h = if (targetRow < 0) rulerPx - rulerBasePx else heightsPx[targetRow]
                    if (targetRow >= 0 && !(focus.task == PanelTask.SOUND && focus.audioIndex == null)) drawRect(K.Primary.copy(alpha = 0.13f), Offset(0f, y), Size(w, h))
                }
                // tracks
                rows().forEachIndexed { i, _ ->
                    val y = rulerPx + topsPx[i] + heightsPx[i] - 1f - scrollY
                    drawLine(K.Bg, Offset(0f, y), Offset(w, y), strokeWidth = 2f)
                }
                drawRect(K.Surface, size = Size(w, rulerBasePx))
                if (rulerPx > rulerBasePx) drawRect(if (focus != null) K.Primary.copy(alpha = 0.14f) else K.Deep, Offset(0f, rulerBasePx), Size(w, rulerPx - rulerBasePx))
                // Write: the page's own ground under the rows, down past undo and redo
                val grid = focus?.inWrite == true
                if (grid) (rulerPx + heightsPx.sum()).let { y -> if (y < size.height) drawRect(K.Bg, Offset(0f, y), Size(w, size.height - y)) }
                // before the start of the timeline (visible in locked mode)
                val zeroX = -sx()
                if (zeroX > 0f) drawRect(K.Deep, Offset(0f, rulerPx), Size(zeroX, size.height - rulerPx))
                // ticks
                val steps = TICK_STEPS
                val minor = steps.firstOrNull { it * pps >= 12.dp.toPx() } ?: 60f
                val major = steps.firstOrNull { it * pps >= 80.dp.toPx() } ?: 60f
                val t0 = floor(sx() / pps / minor) * minor
                var t = t0
                while (t * pps - sx() < w) {
                    if (t < -0.0001f) { t += minor; continue }
                    val x = t * pps - sx()
                    val isMajor = abs((t / major) - Math.round(t / major)) < 0.001f
                    // (in Write the ruler's lines go all the way down, faint: what is dragged there is seen to move)
                    if (grid) drawLine(K.OutlineVar.copy(alpha = if (isMajor) 0.8f else 0.3f), Offset(x, rulerBasePx), Offset(x, size.height), strokeWidth = 1.5f)
                    drawLine(
                        if (isMajor) K.Outline else K.OutlineVar,
                        Offset(x, rulerBasePx - if (isMajor) 12f.dp.toPx() else 6.dp.toPx()),
                        Offset(x, rulerBasePx), strokeWidth = 1.5f
                    )
                    t += minor
                }
                // pre-render state (a render bar, as in other editing programs): green = rendered (plays from a finished file), red = heavy
                // parts (layers, effects, transitions) computed in real time
                for (c in se.gendut.klipp.engine.RenderCache.states) {
                    if (!c.ready && !c.heavy) continue
                    val x0 = (c.a * pps).toFloat() - sx(); val x1 = (c.b * pps).toFloat() - sx()
                    if (x1 < 0f || x0 > w) continue
                    drawRect(if (c.ready) Color(0xFF4CAF7A) else Color(0xFFD9534F), Offset(x0, rulerBasePx - 3.dp.toPx()), Size(x1 - x0, 3.dp.toPx()))
                }
                // the chunk being rendered now: amber, filled as far as it has come
                se.gendut.klipp.engine.RenderCache.current?.let { (a, b) ->
                    val x0 = (a * pps).toFloat() - sx(); val x1 = (b * pps).toFloat() - sx()
                    if (x1 >= 0f && x0 <= w) {
                        val h = 3.dp.toPx(); val y = rulerBasePx - h
                        drawRect(Color(0x66E0A93B), Offset(x0, y), Size(x1 - x0, h))
                        drawRect(Color(0xFFE0A93B), Offset(x0, y), Size((x1 - x0) * se.gendut.klipp.engine.RenderCache.currentDone, h))
                    }
                }
                // markers
                for ((i, m) in state.markers.withIndex()) {
                    val x = m * pps - sx()
                    val p = scratchPath.apply {
                        reset()
                        moveTo(x - 6.dp.toPx(), 2.dp.toPx()); lineTo(x + 6.dp.toPx(), 2.dp.toPx())
                        lineTo(x + 6.dp.toPx(), 9.dp.toPx()); lineTo(x, 14.dp.toPx()); lineTo(x - 6.dp.toPx(), 9.dp.toPx()); close()
                    }
                    drawPath(p, if (i == 0) K.Teal else K.Pink)
                }
            }
            // time labels
            RulerLabels(pps = { pps }, scroll = { sx() }, width = { laneWidth })

            // Clips
            // (moved down, not made lower: the caption lane's spring only places the clips anew. The lanes clip the foot)
            Box(
                Modifier.fillMaxSize().layout { m, c ->
                    val p = m.measure(c)
                    layout(p.width, p.height) { p.place(0, rulerPx.roundToInt()) }
                }.clipToBounds()
            ) {
                // the selected clip's link group once (not a search through all clips for every clip)
                val selLink = if (state.linkedSelection) state.clips.firstOrNull { it.id == state.selected }?.link else null
                for (c in state.clips) key(c.id) {
                    // only read during composition; registering and consuming popFrom happen once the composition has gone through
                    val a = remember(c.id) {
                        anims[c.id] ?: run {
                            val pop = state.popFrom[c.id]
                            if (pop != null) ClipAnim(pop.first, c.length, pop.second, 0f)
                            else ClipAnim(c.start, c.length, c.track.toFloat(), if (initialized) 0f else 1f)
                        }.also { if (it.rowId == null) it.rowId = state.tracks.getOrNull(c.track)?.id }
                    }
                    DisposableEffect(a) {
                        if (anims[c.id] !== a) anims[c.id] = a
                        state.popFrom.remove(c.id)
                        onDispose { }
                    }
                    // in when the clip appears – and back if a removal didn't go through (the clip is still there)
                    val beingRemoved = c.id in state.removing
                    val wasRemoved = remember { booleanArrayOf(false) }
                    val removal = if (beingRemoved) state.removalOf(c.id) else null
                    val lastRemoval = remember { arrayOfNulls<EditorState.Removal>(1) }
                    LaunchedEffect(beingRemoved, removal) {
                        if (beingRemoved) { wasRemoved[0] = true; lastRemoval[0] = removal; return@LaunchedEffect }
                        if (wasRemoved[0]) {
                            // the engine has received the removal; if the clip is still there a while later, it didn't go through
                            // (undone before the engine got it: back at once)
                            kotlinx.coroutines.withTimeoutOrNull(1500) { snapshotFlow { lastRemoval[0]?.undone == true }.first { it } }
                            lastRemoval[0] = null
                            wasRemoved[0] = false
                            launch { a.lift.animateTo(0f, Springs.lift()) }
                            // (dragged out of the timeline it was drawn where it was dropped: back to its place)
                            if (dragId != c.id) {
                                launch { a.start.animateTo(c.start, Springs.settle()) }
                                launch { a.len.animateTo(c.length, Springs.settle()) }
                                launch { a.track.animateTo(c.track.toFloat(), Springs.track()) }
                            }
                        }
                        if (a.appear.value < 1f) a.appear.animateTo(1f, Springs.pop())
                    }
                    LaunchedEffect(c) {
                        if (dragId == c.id) return@LaunchedEffect
                        // the engine's reply to a trim: the clip's own source start now holds what was cut
                        a.leftEdge = false
                        // the same track on another row (a track was added on top or deleted): it moves with its row at once
                        val rowId = state.tracks.getOrNull(c.track)?.id
                        val shifted = rowId != null && rowId == a.rowId && abs(a.track.value - c.track) > 0.01f && abs(a.track.value - a.track.targetValue) < 0.01f
                        a.rowId = rowId
                        if (shifted) { a.track.snapTo(c.track.toFloat()); state.rippleDelay.remove(c.id) }
                        val d = state.rippleDelay.remove(c.id) ?: 0
                        if (d > 0) delay(d.toLong())
                        launch { a.start.animateTo(c.start, Springs.settle()) }
                        launch { a.len.animateTo(c.length, Springs.settle()) }
                        launch { a.track.animateTo(c.track.toFloat(), Springs.track()) }
                    }
                    if (focusedRows == null || c.track in focusedRows) ClipView(
                        clip = c,
                        anim = a,
                        uri = if ((c.kind == ClipKind.VIDEO || c.kind == ClipKind.AUDIO || c.kind == ClipKind.MUSIC) && c.item > 0) state.uriOfItem?.invoke(c.item) else null,
                        selected = state.selected == c.id || c.id in state.multi || c.id in lassoLive || (selLink != null && c.link == selLink),
                        pps = { pps },
                        scroll = { sx() },
                        yOf = { yOf(it) - scrollY },
                        hOf = ::hOf,
                        level = if (c.kind.track == TrackKind.AUDIO) volEdit?.takeIf { it.first == c.id }?.second ?: state.clipLevels[c.id] else null,
                        editLine = state.volOn(c.track),
                        // simple mode: a mark on a clip that holds something made in advanced mode (its choices: the dock's Advanced)
                        badges = if (state.simple) state.badgesOf(c, gsNow) else emptyList(),
                    )
                }
            }

            // Transitions (bow tie over the clip edge) and captions (bars under the ruler)
            Canvas(Modifier.fillMaxSize()) {
                // hidden/muted tracks are dimmed, locked ones get diagonal stripes
                state.trackStates.forEachIndexed { i, ts ->
                    if (i > rows().lastIndex) return@forEachIndexed
                    val top = rulerPx + topsPx[i] - scrollY
                    val h = heightsPx[i]
                    if (h <= 0f || top + h < rulerPx || top > size.height) return@forEachIndexed
                    if (!ts.enabled || ts.muted) drawRect(K.Lane.copy(alpha = 0.6f), Offset(0f, maxOf(top, rulerPx)), Size(size.width, h - maxOf(0f, rulerPx - top)))
                    if (ts.locked) {
                        val step = 10.dp.toPx()
                        clipRect(0f, maxOf(top, rulerPx), size.width, top + h) {
                            var x = -h
                            while (x < size.width) {
                                drawLine(K.OnSurface.copy(alpha = 0.12f), Offset(x, top + h), Offset(x + h, top), 1.5f)
                                x += step
                            }
                        }
                    }
                }
                // the magnetic timeline: gap clips on the storyline's row and a thin line from each connected clip to its
                // connection point on the storyline
                if (focus == null && magNow != null) {
                    val v1 = rows().v1Row.toFloat()
                    val a1 = rows().a1Row.toFloat()
                    val inset = 3.dp.toPx()
                    val gTop = rulerPx + yOf(v1) - scrollY + inset
                    val gH = hOf(v1) - inset * 2
                    if (dragId == null && gTop + gH > rulerPx) for (g in magGaps) {
                        val x0 = g.start * pps - sx()
                        val x1 = g.end * pps - sx()
                        if (x1 < 0f || x0 > size.width || x1 - x0 < 2f) continue
                        val sel = state.selectedGap?.let { abs(it.start - g.start) < 1e-3f } == true
                        drawRoundRect(K.Deep.copy(alpha = if (sel) 0.8f else 0.55f), Offset(x0 + 1f, gTop), Size(x1 - x0 - 2f, gH), CornerRadius(6.dp.toPx()))
                        drawRoundRect(if (sel) K.Mark else K.OutlineVar, Offset(x0 + 1f, gTop), Size(x1 - x0 - 2f, gH), CornerRadius(6.dp.toPx()),
                            style = androidx.compose.ui.graphics.drawscope.Stroke(if (sel) 2.dp.toPx() else 1.dp.toPx(), pathEffect = if (sel) null else gapDash))
                        if (sel) for (hx in listOf(x0 + 4.dp.toPx(), x1 - 4.dp.toPx())) drawRoundRect(K.Mark, Offset(hx - 2.dp.toPx(), gTop + gH * 0.25f), Size(4.dp.toPx(), gH * 0.5f), CornerRadius(2.dp.toPx()))
                    }
                    val lineCol = K.OnSurface.copy(alpha = 0.35f)
                    // a selected storyline clip: the clips connected to it are outlined (dashed) and their lines lit
                    val selLead = state.selected?.takeIf { magNow?.leadOf(it) == it }
                    for (cn in magLinks) {
                        val c = state.clipsById[cn.clip] ?: continue
                        if (c.id in state.removing) continue
                        val an = anims[c.id] ?: continue
                        val x = (cn.at + an.start.value - c.start) * pps - sx()
                        if (x < -4f || x > size.width + 4f) continue
                        val row = an.track.value
                        val video = rows().getOrNull(c.track)?.kind != TrackKind.AUDIO
                        val (y0, y1) = if (video) (rulerPx + yOf(row) + hOf(row) - scrollY - inset) to (rulerPx + yOf(v1) - scrollY + inset)
                            else (rulerPx + yOf(a1) + hOf(a1) - scrollY - inset) to (rulerPx + yOf(row) - scrollY + inset)
                        val mine = selLead != null && cn.parent == selLead
                        if (mine) {
                            val cx0 = an.start.value * pps - sx()
                            val cTop = rulerPx + yOf(row) - scrollY + inset
                            if (cTop + hOf(row) - inset * 2 > rulerPx) drawRoundRect(K.Mark, Offset(cx0, cTop), Size(an.len.value * pps, hOf(row) - inset * 2), CornerRadius(6.dp.toPx()),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx(), pathEffect = gapDash))
                        }
                        if (y1 - y0 < 4f) continue
                        val col = if (mine) K.Mark else lineCol
                        drawLine(col, Offset(x, maxOf(y0, rulerPx)), Offset(x, maxOf(y1, rulerPx)), if (mine) 1.5.dp.toPx() else 1.dp.toPx())
                        val dot = if (video) y1 else y0
                        if (dot > rulerPx) drawCircle(col, 2.5.dp.toPx(), Offset(x, dot))
                    }
                }
                val preview = transPreview
                val shown = if (preview == null) state.transitions else state.transitions.filter { it.id != preview.id } + preview
                val carried = state.carriedTransitionIds
                for (tr in shown) {
                    // a transition goes where its clip is drawn: with a dragged clip if it goes with it (selected with
                    // it, or between two dragged clips), otherwise with the clip that stays; and along while the
                    // clips slide aside or settle – before, it stayed put during the drag and jumped after the drop
                    val (dx, dRow) = if (tr === preview) 0f to 0f else {
                        val fa = tr.from?.let { anims[it] }
                        val ta = tr.to?.let { anims[it] }
                        val fLift = fa != null && fa.lift.value > 0.01f
                        val tLift = ta != null && ta.lift.value > 0.01f
                        val goes = tr.id in carried
                        val id = when {
                            fLift && tLift -> tr.to
                            fLift -> if (goes) tr.from else tr.to ?: tr.from
                            tLift -> if (goes) tr.to else tr.from ?: tr.to
                            else -> tr.to ?: tr.from
                        }
                        val an = id?.let { anims[it] }
                        val cl = id?.let { state.clipsById[it] }
                        if (an == null || cl == null) 0f to 0f else (an.start.value - cl.start) to (an.track.value - cl.track)
                    }
                    val x0 = (tr.start + dx) * pps - sx()
                    val x1 = (tr.end + dx) * pps - sx()
                    if (x1 < 0f || x0 > size.width || tr.end <= tr.start) continue
                    val row = tr.track + dRow
                    val top = rulerPx + yOf(row) - scrollY + 3.dp.toPx()
                    val h = hOf(row) - 6.dp.toPx()
                    if (h <= 0f || top + h < rulerPx) continue
                    val sel = tr.id == state.selectedTransition || tr === preview || tr.id in carried
                    // cross dissolve = bow tie; fade in/out = wedge showing which way the picture comes
                    val shape = scratchPath2.apply {
                        reset()
                        when (tr.anchor) {
                            -1 -> { moveTo(x0, top + h); lineTo(x1, top); lineTo(x1, top + h); close() }
                            1 -> { moveTo(x0, top); lineTo(x1, top + h); lineTo(x0, top + h); close() }
                            else -> { moveTo(x0, top); lineTo(x1, top + h); lineTo(x1, top); lineTo(x0, top + h); close() }
                        }
                    }
                    if (tr.anchor == 0) {
                        drawRoundRect(K.Surface.copy(alpha = 0.8f), Offset(x0, top), Size(x1 - x0, h), CornerRadius(6.dp.toPx()))
                        drawPath(shape, K.Mark.copy(alpha = if (sel) 0.75f else 0.55f))
                        // (selected with the clips – it goes with them: framed as they are)
                        val withClips = tr.id in carried
                        drawRoundRect(if (withClips) K.Primary else K.Mark, Offset(x0, top), Size(x1 - x0, h), CornerRadius(6.dp.toPx()),
                            style = androidx.compose.ui.graphics.drawscope.Stroke((if (withClips) 3f else if (sel) 2.5f else 1.5f).dp.toPx()))
                    } else {
                        // a fade lies on its clip: the part of the picture that is not there yet (or no longer) is darkened
                        // and a line follows the picture's strength – the clip under it stays in sight. Selected (or being
                        // dragged): framed
                        val fadeIn = tr.anchor == -1
                        val dark = scratchPath2.apply {
                            reset()
                            if (fadeIn) { moveTo(x0, top); lineTo(x1, top); lineTo(x0, top + h) }
                            else { moveTo(x0, top); lineTo(x1, top); lineTo(x1, top + h) }
                            close()
                        }
                        drawPath(dark, K.Bg.copy(alpha = 0.66f))
                        drawLine(
                            K.Mark, if (fadeIn) Offset(x0, top + h) else Offset(x0, top), if (fadeIn) Offset(x1, top) else Offset(x1, top + h),
                            2.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round,
                        )
                        if (sel) drawRoundRect(K.Mark, Offset(x0, top), Size(x1 - x0, h), CornerRadius(6.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(2.5.dp.toPx()))
                    }
                    // draggable edges
                    val gw = 3.dp.toPx()
                    if (tr.anchor != -1) drawRoundRect(K.OnSurface.copy(alpha = 0.8f), Offset(x0 + 2.dp.toPx(), top + h * 0.3f), Size(gw, h * 0.4f), CornerRadius(gw / 2))
                    if (tr.anchor != 1) drawRoundRect(K.OnSurface.copy(alpha = 0.8f), Offset(x1 - 2.dp.toPx() - gw, top + h * 0.3f), Size(gw, h * 0.4f), CornerRadius(gw / 2))
                }
                // where two video clips meet without a transition: a small + on the edit point (a tap there selects it, and
                // the transitions come up – as simple mode's strip shows it). Not on the selected clip's edges (its trim
                // handles), not between clips too narrow for it, not with the razor out ([plusShown])
                // (the chosen edit point drawn as its + here – then not as the marker below)
                var plusChosen = false
                if (focus == null && state.props != null) {
                    for ((l, r) in state.bareVideoCuts) {
                        val seen = plusFades.alpha(PlusCut(l.id, r.id, r.track, r.start))
                        if (seen <= 0.01f) continue
                        val chosen = state.selectedCut?.let { it.left == l.id && it.right == r.id } == true
                        // (where the clips are drawn: it goes with them as they slide)
                        val row = anims[r.id]?.track?.value ?: r.track.toFloat()
                        val x = (anims[r.id]?.start?.value ?: r.start) * pps - sx()
                        val top = rulerPx + yOf(row) - scrollY
                        val h = hOf(row)
                        if (x < -20f || x > size.width + 20f || top + h < rulerPx || top > size.height) continue
                        val c = Offset(x, top + h / 2f)
                        // a bare +, no disc – a dark edge under it keeps it readable on any picture
                        val arm = minOf(plusArmPx, h / 2f - 3.dp.toPx()) * (if (chosen) 1.12f else 1f)
                        if (arm < 3.dp.toPx()) continue
                        // chosen: the + in the accent, and the two clips' ends at the edit point framed in it (inside their
                        // edges, as a selected clip's border) – which two clips meet there
                        if (chosen) {
                            val bw = 2.dp.toPx()
                            val reach = 16.dp.toPx()
                            val cTop = top + clipInsetPx + bw / 2
                            val cH = h - clipInsetPx * 2 - bw
                            val rad = CornerRadius(8.dp.toPx() - bw / 2)
                            val lx0 = l.start * pps - sx()
                            val rx1 = (r.start + r.length) * pps - sx()
                            // (open around the + itself, so the two don't run together)
                            val gap = arm + 3.dp.toPx()
                            for ((y0, y1) in listOf(top to c.y - gap, c.y + gap to top + h)) {
                                clipRect(maxOf(lx0, x - reach), y0, x, y1) {
                                    drawRoundRect(K.Primary.copy(alpha = seen), Offset(lx0 + bw / 2, cTop), Size(x - lx0 - bw, cH), rad, style = androidx.compose.ui.graphics.drawscope.Stroke(bw))
                                }
                                clipRect(x, y0, minOf(rx1, x + reach), y1) {
                                    drawRoundRect(K.Primary.copy(alpha = seen), Offset(x + bw / 2, cTop), Size(rx1 - x - bw, cH), rad, style = androidx.compose.ui.graphics.drawscope.Stroke(bw))
                                }
                            }
                        }
                        if (chosen) plusChosen = true
                        val sw = (if (chosen) 2.2 else 1.5).dp.toPx()
                        val round = androidx.compose.ui.graphics.StrokeCap.Round
                        for ((col, w) in listOf(Color.Black.copy(alpha = 0.55f * seen) to sw + 2.dp.toPx(), (if (chosen) K.Primary else Color.White).copy(alpha = seen) to sw)) {
                            drawLine(col, Offset(c.x - arm, c.y), Offset(c.x + arm, c.y), w, cap = round)
                            drawLine(col, Offset(c.x, c.y - arm), Offset(c.x, c.y + arm), w, cap = round)
                        }
                    }
                }
                // selected edit point: a bright marker over the boundary
                state.selectedCut?.takeUnless { plusChosen || focus != null }?.let { cut ->
                    val x = cut.t * pps - sx()
                    val top = rulerPx + yOf(cut.track.toFloat()) - scrollY
                    val h = hOf(cut.track.toFloat())
                    if (x > -20f && x < size.width + 20f && top + h > rulerPx) {
                        val w = 10.dp.toPx()
                        drawRoundRect(K.Surface.copy(alpha = 0.8f), Offset(x - w / 2 - 2.dp.toPx(), top + 1.dp.toPx()), Size(w + 4.dp.toPx(), h - 2.dp.toPx()), CornerRadius(6.dp.toPx()))
                        drawRoundRect(K.Mark, Offset(x - w / 2, top + 3.dp.toPx()), Size(w, h - 6.dp.toPx()), CornerRadius(5.dp.toPx()))
                        drawLine(K.OnMark, Offset(x, top + h * 0.3f), Offset(x, top + h * 0.7f), 2.dp.toPx())
                    }
                }
                // fade handles on the selected video clip
                val selClip = state.selected?.let { state.clipsById[it] }
                val sa = selClip?.takeUnless { state.locked(it.track) }?.let { anims[it.id] }
                if (focus == null && state.props != null && sa != null && tool != Tool.RAZOR) {
                    val x0 = sa.start.value * pps - sx()
                    val x1 = (sa.start.value + sa.len.value) * pps - sx()
                    val top = rulerPx + yOf(sa.track.value) - scrollY
                    if (x1 - x0 > fadeZonePx * 2 && top + 8.dp.toPx() > rulerPx) {
                        val r = 6.dp.toPx()
                        val reachIn = fadeReach(state.transitions, transPreview, selClip.id, true) * pps
                        val reachOut = fadeReach(state.transitions, transPreview, selClip.id, false) * pps
                        for (cxp in listOf(x0 + fadeDotInsetPx + reachIn, x1 - fadeDotInsetPx - reachOut)) {
                            // on the clip's top edge (the clip is drawn 3 dp into its row) in its corner – or where its fade
                            // ends: the dot is the fade's end, dragged from there
                            drawCircle(K.Bg, r + 2.dp.toPx(), Offset(cxp, top + 3.dp.toPx()))
                            drawCircle(K.Mark, r, Offset(cxp, top + 3.dp.toPx()))
                        }
                    }
                }
                // track volume automation (yellow line with keyframes, as in other editing programs): +6 dB at the top, −60 dB at the bottom
                state.trackVolKf.forEachIndexed { k, kfs ->
                    if (kfs.isEmpty()) return@forEachIndexed
                    val ti = rows().audioRow(k)
                    val top = rulerPx + yOf(ti.toFloat()) - scrollY
                    val h = hOf(ti.toFloat())
                    if (h <= 0f || top + h < rulerPx || top > size.height) return@forEachIndexed
                    fun yDb(db: Float): Float {
                        // fader-like scale: 0 dB at 30 % from the top

                        val f = if (db >= 0f) 0.3f - 0.3f * (db / 6f).coerceAtMost(1f) else 0.3f + 0.7f * (1f - Math.pow(10.0, db / 40.0).toFloat())
                        return top + h * 0.12f + (h * 0.76f) * f.coerceIn(0f, 1f)
                    }
                    val col = Color(0xFFE2C15B)
                    var prev: Offset? = Offset(0f, yDb(kfs.first().second))
                    for (kf in kfs) {
                        val p = Offset(kf.first * pps - sx(), yDb(kf.second))
                        prev?.let { drawLine(col, Offset(maxOf(it.x, 0f), it.y), p, 1.5.dp.toPx()) }
                        prev = p
                    }
                    prev?.let { drawLine(col, it, Offset(size.width, it.y), 1.5.dp.toPx()) }
                    for (kf in kfs) {
                        val c = Offset(kf.first * pps - sx(), yDb(kf.second))
                        if (c.x < -10f || c.x > size.width + 10f) continue
                        val r = 4.dp.toPx()
                        val d = scratchPath.apply { reset(); moveTo(c.x, c.y - r); lineTo(c.x + r, c.y); lineTo(c.x, c.y + r); lineTo(c.x - r, c.y); close() }
                        drawPath(d, col)
                    }
                }
                // caption lane: blocks with the text, selected = bright border and handles at the edges
                if (rulerPx > rulerBasePx) {
                    // several caption tracks with captions: a row each (they were drawn on each other)
                    val capRows = focus?.captionTrack?.let { listOf(it) } ?: laneRows
                    val laneTop = rulerBasePx + 3.dp.toPx()
                    fun rowOf(lane: Float) = (lane - 6.dp.toPx()).let { if (capRows.size < 2) it else (it - (capRows.size - 1) * 2.dp.toPx()) / capRows.size }
                    val rowH = rowOf(rulerPx - rulerBasePx)
                    // opened: larger, and on as many lines as the row has room for. On the way the size goes evenly from one to
                    // the other (not with the spring's swing), and the lines are the open lane's from the start: they fade in
                    // over the closed lane's single one and are not broken anew for each height
                    val open = if (focus != null) 1f else (laneOpen.value / 100f).coerceIn(0f, 1f)
                    val shutRow = rowOf(CAPTION_LANE_DP.dp.toPx())
                    val shutSize = (shutRow * 0.62f).coerceIn(1f, 11.sp.toPx())
                    val fullRow = if (open > 0f) rowOf(laneFullPx) else shutRow
                    val fullSize = if (open > 0f) (fullRow * 0.62f).coerceIn(1f, 14.sp.toPx()) else shutSize
                    val most = if (open > 0f) ((fullRow - 4.dp.toPx()) / (fullSize * 1.25f)).toInt().coerceAtLeast(1) else 1
                    val shownSize = shutSize + (fullSize - shutSize) * open
                    val paint = capPaint.apply { textSize = shownSize }
                    val lineH = shownSize * 1.25f
                    // Read the scroll and drag snapshots once per draw. Cull after applying movement,
                    // so even captions dragged into view from outside the viewport stay visible.
                    val scroll = sx()
                    val scale = pps
                    val single = capDrag
                    val group = capGroupDt
                    val right = size.width
                    // (a line being written stands in its place as the open caption does, though it isn't in the project yet)
                    val newLine = if (focus?.inWrite == true) state.newLine()?.copy(text = state.captionDraft.ifBlank { newLineText }) else null
                    for (c0 in if (newLine == null) state.captions else state.captions + newLine) {
                        if (focus?.captionTrack != null && c0.track != focus.captionTrack) continue
                        val dt = if (group != null && c0.id in group.first) group.second else 0f
                        val dragged = single?.takeIf { it.first == c0.id }
                        val x0 = (dragged?.second ?: (c0.start + dt)) * scale - scroll
                        val x1 = (dragged?.third ?: (c0.end + dt)) * scale - scroll
                        if (x1 < 0f || x0 > right) continue
                        val ri = capRows.indexOf(c0.track).coerceAtLeast(0)
                        val top = laneTop + ri * (rowH + 2.dp.toPx())
                        val h = rowH
                        // the text it would have: a swap's or a cut's, shown before the finger lifts
                        val swapText = capSwap?.let { (a, b) -> when (c0.id) { a.id -> b.text; b.id -> a.text; else -> null } }
                        val cut = captionCutPreview?.takeIf { it.id == c0.id }
                        val sel = c0 === newLine || state.selectedCaption == c0.id || c0.id in state.multiCaptions || c0.id in lassoCapLive || swapText != null || cut != null || capDrag?.first == c0.id
                        val wpx = (x1 - x0 - 1.dp.toPx()).coerceAtLeast(2f)
                        // a quiet blue block with light blue text (a clip's colors: told apart by hue); selected = the
                        // accent, as a selected clip; a hidden caption track: gray
                        drawRoundRect(if (c0.hidden) K.Outline.copy(alpha = 0.18f) else CaptionBg, Offset(x0, top), Size(wpx, h), CornerRadius(6.dp.toPx()))
                        if (sel) {
                            drawRoundRect(K.Primary, Offset(x0, top), Size(wpx, h), CornerRadius(6.dp.toPx()), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
                            if (focus?.inWrite == true) state.captionPreview?.takeIf { it.id == c0.id }?.let { preview ->
                                val inset = 5.dp.toPx()
                                val width = (wpx - 2 * inset).coerceAtLeast(0f)
                                if (width > 0f) drawRoundRect(K.Primary, Offset(x0 + inset, top + h - 6.dp.toPx()),
                                    Size(width * preview.progress(state.playhead), 3.dp.toPx()), CornerRadius(1.5.dp.toPx()))
                            }
                            // the (trim) handles only on a single selected caption
                            if ((focus?.inWrite != true || focus.editsCaptions) && state.selectedCaption == c0.id && swapText == null && cut == null && x1 - x0 >= capTrimPx) for (hx in listOf(x0 + 3.dp.toPx(), x0 + wpx - 3.dp.toPx())) drawRoundRect(K.Primary, Offset(hx - 2.dp.toPx(), top + h * 0.2f), Size(4.dp.toPx(), h * 0.6f), CornerRadius(2.dp.toPx()))
                        }
                        fun label(text: String, from: Float, width: Float, part: Int = 0) {
                            if (width > 18.dp.toPx()) drawContext.canvas.nativeCanvas.let { cv ->
                                cv.save()
                                cv.clipRect(from + 6.dp.toPx(), top, from + width - 6.dp.toPx(), top + h)
                                paint.color = CaptionFgArgb
                                val full = if (c0.hidden) 110 else 255
                                fun writeSingle(strength: Float) {
                                    paint.alpha = (full * strength).roundToInt()
                                    cv.drawText(text.replace('\n', ' ').trim(), from + 8.dp.toPx(), top + h / 2 + shownSize * 0.36f, paint)
                                }
                                fun write(lines: List<String>, strength: Float) {
                                    paint.alpha = (full * strength).roundToInt()
                                    for ((i, line) in lines.withIndex())
                                        cv.drawText(line, from + 8.dp.toPx(), top + h / 2 + (i - (lines.size - 1) / 2f) * lineH + shownSize * 0.36f, paint)
                                }
                                val lines = if (most == 1) null else capWraps.lines(c0.id, part, text, width - 16.dp.toPx(), fullSize, most) { s, room ->
                                    paint.textSize = fullSize
                                    paint.breakText(s, true, room, null).also { paint.textSize = shownSize }
                                }
                                if (lines == null || lines.size < 2) writeSingle(1f)
                                else {
                                    if (open < 1f) writeSingle(1f - open)
                                    write(lines, open)
                                }
                                cv.restore()
                            }
                        }
                        if (cut == null) label(swapText ?: c0.text, x0, wpx)
                        else {
                            // where it is cut, each part with its own words; taken back: a grey line in the whole caption
                            val x = cut.at * pps - sx()
                            if (cut.on) { label(cut.left, x0, x - x0); label(cut.right, x, x0 + wpx - x, part = 1) } else label(c0.text, x0, wpx)
                            drawRect(if (cut.on) Color(0xFFFF6B6B) else K.OnSurfaceVar, Offset(x - 1.dp.toPx(), top - 2.dp.toPx()), Size(2.dp.toPx(), h + 4.dp.toPx()))
                        }
                    }
                }
            }

            // Snap line + playhead (+ lasso and razor line)
            Canvas(Modifier.fillMaxSize()) {
                lassoPts?.let { pts ->
                    if (pts.size > 1) {
                        val path = Path().apply {
                            moveTo(pts[0].x - sx(), pts[0].y + rulerPx - scrollY)
                            for (i in 1 until pts.size) lineTo(pts[i].x - sx(), pts[i].y + rulerPx - scrollY)
                            close()
                        }
                        drawPath(path, K.Mark.copy(alpha = 0.14f))
                        drawPath(path, K.Mark, style = androidx.compose.ui.graphics.drawscope.Stroke(
                            2.dp.toPx(), pathEffect = lassoDash,
                        ))
                    }
                }
                razorLine?.let { (t, a0, b0) ->
                    val lo = min(a0, b0)
                    val hi = max(a0, b0)
                    val x = t * pps - sx()
                    val top = rulerPx + yOf(lo.toFloat()) - scrollY
                    val bottom = rulerPx + yOf(hi.toFloat()) + hOf(hi.toFloat()) - scrollY
                    // grey: a swipe's cut taken back
                    val red = if (knifeOff) K.OnSurfaceVar else Color(0xFFFF6B6B)
                    drawRect(red.copy(alpha = 0.18f), Offset(x - 5.dp.toPx(), top), Size(10.dp.toPx(), bottom - top))
                    drawRect(red, Offset(x - 1.dp.toPx(), top), Size(2.dp.toPx(), bottom - top))
                    // mark where the cuts will land
                    for (c in TimelineTools.razorCuts(state.clips.filter { it.id !in state.removing }, t, lo..hi)) {
                        val cy = rulerPx + yOf(c.track.toFloat()) + hOf(c.track.toFloat()) / 2f - scrollY
                        drawCircle(K.Surface, 7.dp.toPx(), Offset(x, cy))
                        drawCircle(red, 5.dp.toPx(), Offset(x, cy))
                    }
                }
                volTip?.let { (at, db) ->
                    val paint = capPaint.apply { textSize = min(13.sp.toPx(), 18.dp.toPx()); color = android.graphics.Color.rgb(0xD8, 0xF5, 0xEC) }
                    val text = (if (db > 0.05f) "+" else "") + "%.1f dB".format(db).replace('-', '−')
                    val tw = paint.measureText(text)
                    val pad = 8.dp.toPx()
                    val edge = 4.dp.toPx()
                    val w = tw + pad * 2
                    val right = size.width - w - edge
                    val bx = if (right >= edge) (at.x - w / 2).coerceIn(edge, right) else (size.width - w) / 2
                    val by = (at.y - 40.dp.toPx()).coerceAtLeast(rulerBasePx + 2.dp.toPx())
                    drawRoundRect(K.Surface.copy(alpha = 0.93f), Offset(bx, by), Size(w, 26.dp.toPx()), CornerRadius(13.dp.toPx()))
                    drawContext.canvas.nativeCanvas.drawText(text, bx + pad, by + 13.dp.toPx() + paint.textSize * 0.36f, paint)
                }
                dragTip?.let { tip ->
                    // what a trim cuts away: its outline stays where the clip was
                    tip.ghost?.let { (t0, t1, tracks) ->
                        for (tr in tracks) {
                            val top = rulerPx + yOf(tr.toFloat()) - scrollY + 3.dp.toPx()
                            val h = hOf(tr.toFloat()) - 6.dp.toPx()
                            if (top + h > rulerPx) drawRoundRect(
                                K.Outline, Offset(t0 * pps - sx(), top), Size((t1 - t0) * pps, h), CornerRadius(8.dp.toPx()),
                                style = androidx.compose.ui.graphics.drawscope.Stroke(1.5.dp.toPx(), pathEffect = gapDash),
                            )
                        }
                    }
                    // the dragged edge: a line exactly where the clip now ends
                    tip.edge?.let { e -> drawRect(K.Primary, Offset(e * pps - sx() - 1.dp.toPx(), rulerPx), Size(2.dp.toPx(), size.height - rulerPx)) }
                    if (tip.text.isEmpty()) return@let  // (a trim's numbers are in the loupe)
                    val paint = tipPaint.apply { textSize = min(13.sp.toPx(), 18.dp.toPx()); color = K.OnPrimary.toArgb() }
                    val w = paint.measureText(tip.text) + 18.dp.toPx()
                    val edge = 4.dp.toPx()
                    // over the magnifier (it sits above the finger); with no room there, beside it
                    val above = tip.at.y - 136.dp.toPx()
                    val bx: Float
                    val by: Float
                    if (above >= rulerBasePx + 2.dp.toPx()) {
                        bx = (tip.at.x - w / 2).coerceIn(edge, (size.width - w - edge).coerceAtLeast(edge)); by = above
                    } else {
                        val right = tip.at.x + 74.dp.toPx()
                        bx = (if (right + w <= size.width - edge) right else tip.at.x - 74.dp.toPx() - w).coerceIn(edge, (size.width - w - edge).coerceAtLeast(edge))
                        by = (tip.at.y - 85.dp.toPx()).coerceAtLeast(2.dp.toPx())
                    }
                    drawRoundRect(K.Primary, Offset(bx, by), Size(w, 26.dp.toPx()), CornerRadius(13.dp.toPx()))
                    drawContext.canvas.nativeCanvas.drawText(tip.text, bx + 9.dp.toPx(), by + 13.dp.toPx() + paint.textSize * 0.36f, paint)
                }
                snapLine?.let { s ->
                    val x = s * pps - sx()
                    val g = snapGlow.value
                    if (focus?.inWrite == true) {
                        // (in the accent, wider than the playhead: that often stands on the very same place)
                        drawRect(K.Primary.copy(alpha = 0.4f), Offset(x - 3.dp.toPx(), 0f), Size(6.dp.toPx(), size.height))
                        drawRect(K.Primary, Offset(x - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                    } else {
                        drawRect(K.Mark.copy(alpha = 0.18f * g), Offset(x - 6.dp.toPx() * g, 0f), Size(12.dp.toPx() * g, size.height))
                        drawRect(K.Mark.copy(alpha = min(1f, g)), Offset(x - 1.dp.toPx(), 0f), Size(2.dp.toPx(), size.height))
                    }
                }
                val px = state.playhead * pps - sx()
                val voice = focus?.voice
                if (voice != null && voice.phase < 0 && targetRow != null && targetRow in heightsPx.indices) {
                    val left = (voice.startTime * pps - sx()).coerceAtLeast(0f)
                    if (px > left) drawRoundRect(Color(0xFFFFAFA7).copy(alpha = .65f),
                        Offset(left, rulerPx + topsPx[targetRow] + 3.dp.toPx()),
                        Size(px - left, (heightsPx[targetRow] - 6.dp.toPx()).coerceAtLeast(0f)), CornerRadius(6.dp.toPx()))
                }
                drawRect(K.Mark, Offset(px - 1.dp.toPx(), rulerBasePx - 4.dp.toPx()), Size(2.dp.toPx(), size.height))
                // the head: a chip with the time (minutes:seconds, as the ruler counts) – read where the eye already is
                val headText = formatTc(state.playhead).substring(3, 8)
                // (large text: no larger than the chip has room for)
                val hp = headPaint.apply { textSize = min(11.sp.toPx(), 16.dp.toPx()); color = K.OnMark.toArgb(); typeface = Type.monoTypeface ?: android.graphics.Typeface.MONOSPACE }
                val hw = hp.measureText(headText) + 12.dp.toPx()
                // (whole while its line is in view: at the lane's ends the chip stays inside and the line moves within it;
                // it leaves with the line)
                val hx = (px - hw / 2).let { x ->
                    if (x < 0f) min(0f, px - 1.dp.toPx()) else if (x + hw > size.width) max(size.width - hw, px + 1.dp.toPx() - hw) else x
                }
                drawRoundRect(
                    K.Mark, Offset(hx, 4.dp.toPx()), Size(hw, 18.dp.toPx()),
                    cornerRadius = CornerRadius(9.dp.toPx())
                )
                drawContext.canvas.nativeCanvas.drawText(headText, hx + 6.dp.toPx(), 13.dp.toPx() + hp.textSize * 0.36f, hp)
                // a marker beside the playhead stays in sight: the chip is wider than the head it replaces, so a marker it
                // would hide shows as its top edge along the chip's (clear of the digits; one right under the line is
                // covered, as it always was)
                for ((i, m) in state.markers.withIndex()) {
                    val mx = m * pps - sx()
                    if (mx < hx - 6.dp.toPx() || mx > hx + hw + 6.dp.toPx() || abs(mx - px) <= 7.dp.toPx()) continue
                    drawRoundRect(if (i == 0) K.Teal else K.Pink, Offset(mx - 6.dp.toPx(), 2.dp.toPx()), Size(12.dp.toPx(), 4.dp.toPx()), CornerRadius(1.dp.toPx()))
                }
                val my = maxScrollY()
                if (focus == null && my > 1f) {
                    val viewH = size.height - rulerPx
                    val barH = (viewH * viewH / (viewH + my)).coerceAtLeast(24.dp.toPx())
                    val barY = rulerPx + (viewH - barH) * (scrollY / my)
                    drawRoundRect(K.Outline.copy(alpha = 0.7f), Offset(size.width - 5.dp.toPx(), barY), Size(3.dp.toPx(), barH), CornerRadius(1.5.dp.toPx()))
                }
            }
            if (focus != null) PlacementInput(focus, pps, { sx() }, Modifier.fillMaxSize(),
                below = { if (focusNow?.inWrite == true) rulerPx + heightsPx.sum() else Float.MAX_VALUE },
                glide = { v -> throwTimeline(v, settle = state.centerPlayhead) },
                stop = { (flingJob?.isActive == true).also { flingJob?.cancel(); followJob?.cancel() } },
                captionAt = { captionUnder(it)?.id },
                inGap = { it.y >= rulerBasePx && it.y < rulerPx && captionUnder(it) == null }, gapTap = gapTap,
                onSnap = { snapLine = it }) { down ->
                // (the second tap of two may lie beside the caption: the first one moved the timeline)
                focusNow?.editsCaptions == true && down.position.y >= rulerBasePx && down.position.y < rulerPx &&
                    (captionHit(down.position) != null || captionSecondTap(down) != null)
            }
            ScrubSpeedBadge(scrubTier, Modifier.align(Alignment.TopCenter).layout { m, c ->
                val p = m.measure(c)
                layout(p.width, p.height) { p.place(0, (rulerPx + 6.dp.toPx()).roundToInt()) }
            })
        }
    }
    // (over the timeline's own edges: above the top track it lies over the transport)
    EdgeLoupe({ edgeView }, { pps / density.density }, { c -> if (c.item > 0) state.uriOfItem?.invoke(c.item) else null })
    }
}

/**
 * Text in one of the timeline's fixed rows, whose height doesn't follow the phone's text size: [content] is given the
 * size to write with – [base] sp enlarged as the phone asks, up to the [most] dp the row has room for. The line keeps
 * the height it has at normal text size, so the letters stay in the middle of the row instead of sinking out of it.
 * At normal text size (and smaller) nothing is changed.
 */
@Composable
internal fun FixedRowText(base: Float, most: Float, content: @Composable (androidx.compose.ui.unit.TextUnit) -> Unit) {
    val d = LocalDensity.current
    val large = d.fontScale > 1f
    val size = if (large) with(d) { base.sp.toDp().value }.coerceIn(base, maxOf(base, most)) else base
    androidx.compose.runtime.CompositionLocalProvider(
        LocalDensity provides if (large) androidx.compose.ui.unit.Density(d.density, 1f) else d,
    ) { content(size.sp) }
}

@Composable
private fun RulerLabels(pps: () -> Float, scroll: () -> Float, width: () -> Float) {
    val density = LocalDensity.current
    val majorPx = with(density) { 80.dp.toPx() }
    val padX = with(density) { 4.dp.toPx() }
    val padY = with(density) { 3.dp.roundToPx() }
    // which labels exist changes only when a new one comes into view (or the zoom changes step); where they are
    // is read only when they're placed – during playback and scrolling they move without being recreated
    val major by remember { derivedStateOf { RULER_STEPS.firstOrNull { it * pps() >= majorPx } ?: 60f } }
    val range by remember {
        derivedStateOf {
            val p = pps(); val s = scroll(); val m = major
            val first = floor(s / p / m).toInt().coerceAtLeast(0)
            val last = ((s + width()) / p / m).toInt() + 1
            first..maxOf(first, last)
        }
    }
    Box(Modifier.fillMaxWidth().height(28.dp)) {
        FixedRowText(10f, 16f) { size ->
            for (k in range) key(k, major) {
                val t = k * major
                Text(
                    formatTc(t).substring(3, 8),
                    color = K.Outline,
                    fontSize = size,
                    fontFamily = FontFamily.Monospace,
                    modifier = Modifier.layout { m, c ->
                        val pl = m.measure(c)
                        layout(pl.width, pl.height) { pl.place((t * pps() - scroll() + padX).roundToInt(), padY) }
                    }
                )
            }
        }
    }
}

private val RULER_STEPS = floatArrayOf(1f, 2f, 5f, 10f, 15f, 30f, 60f)
private val TICK_STEPS = floatArrayOf(0.04f, 0.2f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f)

@Composable
private fun ClipView(
    clip: Clip,
    anim: ClipAnim,
    uri: android.net.Uri?,
    selected: Boolean,
    pps: () -> Float,
    scroll: () -> Float,
    yOf: (Float) -> Float,
    hOf: (Float) -> Float,
    /** An audio clip's level: its volume line (and the waveform follows it). */
    level: ClipLevel? = null,
    /** The volume lines can be edited: drawn bolder, with large keyframes. */
    editLine: Boolean = false,
    /** Simple mode: what the clip holds from advanced mode (a small mark in its corner). */
    badges: List<Badge> = emptyList(),
) {
    val density = LocalDensity.current
    val shape = RoundedCornerShape(8.dp)
    val inset = with(density) { 3.dp.toPx() }
    Box(
        Modifier
            .zIndex(if (anim.lift.value > 0.01f) 10f else if (selected) 5f else 0f)
            .layout { m, _ ->
                val x = anim.start.value * pps() - scroll()
                val w = max(1f, anim.len.value * pps())
                val y = yOf(anim.track.value) + inset
                val h = max(1f, hOf(anim.track.value) - inset * 2)
                val p = m.measure(Constraints.fixed(w.roundToInt(), h.roundToInt()))
                layout(0, 0) { p.place(x.roundToInt(), y.roundToInt()) }
            }
            .graphicsLayer {
                val l = anim.lift.value
                val ap = anim.appear.value
                // lifted, it grows in height only: its edges are where it will land (the snap line)
                scaleX = anim.pulse.value * (0.85f + 0.15f * ap)
                scaleY = (1f + 0.06f * l) * anim.pulse.value * (0.4f + 0.6f * ap)
                alpha = ap.coerceIn(0f, 1f)
                shadowElevation = 18.dp.toPx() * l.coerceAtLeast(0f)
                this.shape = shape
                this.clip = true
                // disabled clip: the grayscale is drawn in its own layer (saturation is removed only from the clip)
                compositingStrategy = if (clip.enabled) androidx.compose.ui.graphics.CompositingStrategy.Auto else androidx.compose.ui.graphics.CompositingStrategy.Offscreen
            }
            // (for tests; a clip turned off or labelled has its own tag below)
            .then(if (clip.enabled && clip.label == null) Modifier.testTag("clip:${clip.id}") else Modifier)
            // selected: the accent, drawn inside the clip – the clip's own edge is exactly where it ends
            .then(if (selected) Modifier.border(3.dp, K.Primary, shape) else Modifier)
            .then(if (clip.enabled) Modifier else Modifier.testTag("clipOff:${clip.id}").drawWithContent {
                drawContent()
                drawRect(Color(0xFF808080), blendMode = androidx.compose.ui.graphics.BlendMode.Saturation)
                drawRect(Color.Black.copy(alpha = 0.45f))
            })
            .background(clip.kind.bg)
            // color label: a frame inside the clip's edge (inside the selection border when selected)
            .then(clip.label?.let { l -> Modifier.testTag("clipLabel:${clip.id}:${l.name}").drawWithContent {
                drawContent()
                val w = 2.5.dp.toPx(); val inset = (if (selected) 3.dp.toPx() else 0f) + w / 2
                drawRoundRect(l.color, Offset(inset, inset), Size(size.width - inset * 2, size.height - inset * 2),
                    CornerRadius((8.dp.toPx() - inset).coerceAtLeast(0f)), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
            } } ?: Modifier)
            // dragged out of the timeline: red (released now, it is deleted)
            .drawWithContent { drawContent(); val d = anim.doom.value; if (d > 0.01f) drawRect(Color(0xFFE5484D).copy(alpha = 0.6f * d)) }
    ) {
        // the source the box shows now: while an edge is dragged the material stays where it is (nothing stretches)
        val leftCut = { if (anim.leftEdge) clip.length - anim.len.value else 0f }
        val span = { liveSourceSpan(clip.srcIn, clip.length, clip.speed, clip.reverse, clip.hold, anim.len.value, leftCut()) }
        if (clip.kind == ClipKind.AUDIO || clip.kind == ClipKind.MUSIC) {
            Waveform(clip, uri, span, { f -> clip.start + leftCut() + f * anim.len.value }, pps, Modifier.fillMaxSize(), level)
        } else if (uri != null) Filmstrip(clip, uri, span, pps, Modifier.fillMaxSize())
        FixedRowText(11f, 16f) { size -> Text(
            (if (clip.enabled) "" else stringResource(R.string.timeline_clip_off_prefix)) + (if (clip.hold) "❄ " else "") + (if (clip.reverse) "◀◀ " else "") + (if (clip.group != null) "⧉ " else "") + (if (clip.kind == ClipKind.MUSIC) "♪ " else "") + (if (clip.kind == ClipKind.TITLE) "T  ${clip.name}" else clip.name) +
                if (!clip.hold && kotlin.math.abs(clip.speed - 1f) > 0.001f) "  ${(clip.speed * 100).roundToInt()}%" else "",
            color = clip.kind.fg,
            fontSize = size,
            fontWeight = FontWeight.Medium,
            lineHeight = (size.value * 16f / 11f).sp,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Clip,
            // (the text starts where it always did – 8 dp in, 14 past a selected clip's trim bar. Over a video clip's
            // pictures it lies on a dark chip of its own; the other kinds are flat and need none)
            modifier = Modifier.padding(start = if (selected) 10.dp else 4.dp, top = 4.dp, end = 4.dp)
                .then(if (clip.kind == ClipKind.VIDEO) Modifier.background(Color(0xC70F1012), RoundedCornerShape(5.dp)) else Modifier)
                .padding(horizontal = 4.dp)
        ) }
        if (level != null && (editLine || level.animated || abs(level.db) > 0.05f)) VolumeLine(clip, level, editLine, Modifier.fillMaxSize())
        BadgeMark(badges, Modifier.align(Alignment.TopEnd).padding(top = 3.dp, end = if (selected) 13.dp else 4.dp).testTag("badgeMark:${clip.id}"))
        if (selected) {
            // the trim handles: rounded bars inside the clip, clear of its edge – what is at the edge stays in sight. None on
            // a clip too small to be trimmed at this zoom
            val trims by remember(clip.length, density) {
                androidx.compose.runtime.derivedStateOf { with(density) { TrimZone.inside((clip.length * pps()).toDp(), 18.dp) > 0.dp } }
            }
            // (zoomed in to where they fit, they grow out of the middle of the edge)
            val grown = androidx.compose.animation.core.animateFloatAsState(if (trims) 1f else 0f,
                if (trims) androidx.compose.animation.core.spring(0.7f, 500f) else androidx.compose.animation.core.tween(120), label = "trimBars")
            val bars = Modifier.graphicsLayer { alpha = grown.value.coerceIn(0f, 1f); scaleY = 0.2f + 0.8f * grown.value }
            Box(Modifier.align(Alignment.CenterStart).then(bars).padding(start = 6.dp).width(5.dp).fillMaxHeight(0.62f).background(K.Primary, RoundedCornerShape(3.dp)))
            Box(Modifier.align(Alignment.CenterEnd).then(bars).padding(end = 6.dp).width(5.dp).fillMaxHeight(0.62f).background(K.Primary, RoundedCornerShape(3.dp)))
        }
    }
}

/**
 * What a drag changes, shown by the finger: [text] (a fade's kind and length; empty: the loupe has it), the
 * dragged [edge]'s time (a line is drawn exactly on it) and, for a trim that leaves a gap, the [ghost] of what it cuts
 * away (from, to, the tracks it is on).
 */
internal class DragTip(val at: Offset, val text: String, val edge: Float? = null, val ghost: Triple<Float, Float, List<Int>>? = null)

/** "−1,5 s · 5,5 s": how much an edge has been moved (longer +, shorter −) and the clip's new length. */
internal fun trimTip(delta: Float, length: Float): String =
    signedSeconds(delta) + " · " + Str.t(R.string.design_seconds_decimal, length)

/** "−1,5 s", "+0,2 s". */
internal fun signedSeconds(delta: Float): String = (if (delta < -0.0005f) "−" else "+") + Str.t(R.string.design_seconds_decimal, abs(delta))

/** Audio tracks are this much taller while the volume lines are edited. */
const val VOL_TRACK_SCALE = 2.2f
/** A track opened with a double tap (audio: for its volume lines; video: the same height). */
const val OPEN_TRACK_DP = 44f * VOL_TRACK_SCALE

/** Where an audio clip [h] px tall draws its volume line: (top, bottom) within the clip – under the name, to the bottom edge. */
fun volBandOf(h: Float, density: Float): Pair<Float, Float> = 17f * density to (h - 3f * density).coerceAtLeast(17f * density + 1f)

/** An audio clip's volume line: its level over time on the fader scale, with the keyframes. */
@Composable
private fun VolumeLine(clip: Clip, level: ClipLevel, edit: Boolean, modifier: Modifier) {
    val path = remember { Path() }
    val diamond = remember { Path() }
    Canvas(modifier.testTag("volline:${clip.id}")) {
        val (bt, bb) = volBandOf(size.height, density)
        if (bb - bt < 6f) return@Canvas
        fun y(db: Float) = bb - ClipLevel.pos(db) * (bb - bt)
        fun x(t: Float) = ((t - clip.start) / clip.length.coerceAtLeast(0.001f) * size.width).coerceIn(0f, size.width)
        path.reset()
        if (level.animated) {
            // a point every 2 px (at most 600 per clip, also when zoomed far in): eased keyframes bend the line
            val n = (size.width / 2f).toInt().coerceIn(1, 600)
            for (i in 0..n) {
                val px = size.width * i / n
                val py = y(level.at(clip.start + px / size.width * clip.length))
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
        } else { path.moveTo(0f, y(level.db)); path.lineTo(size.width, y(level.db)) }
        val w = (if (edit) 2f else 1.2f).dp.toPx()
        val a = if (edit) 1f else 0.6f
        drawPath(path, Color.Black.copy(alpha = 0.5f * a), style = androidx.compose.ui.graphics.drawscope.Stroke(w + 2.dp.toPx()))
        drawPath(path, Color(0xFFFFE08A).copy(alpha = a), style = androidx.compose.ui.graphics.drawscope.Stroke(w))
        val r = (if (edit) 5f else 3f).dp.toPx()
        for (k in level.kf) {
            val cx = x(k.t); val cy = y(k.v.firstOrNull()?.toFloat() ?: 0f)
            val d = diamond.apply { reset(); moveTo(cx, cy - r); lineTo(cx + r, cy); lineTo(cx, cy + r); lineTo(cx - r, cy); close() }
            drawPath(d, Color.Black.copy(alpha = 0.6f * a), style = androidx.compose.ui.graphics.drawscope.Stroke(2.dp.toPx()))
            drawPath(d, Color(0xFFFFE08A).copy(alpha = a))
        }
    }
}

/**
 * The waveform from the file's real audio (peak values, see Peaks), for the part of the source the box shows now
 * ([span], source seconds at its left and right edge – it follows a trim live). The bars sit on a fixed grid of source
 * time (a bar per [WaveDetail] step at the timeline's zoom), so the peaks under the finger stand still while an edge is
 * dragged. Without a file (prototype mode) or while it decodes: a calm placeholder.
 */
@Composable
internal fun Waveform(clip: Clip, uri: android.net.Uri?, span: () -> Pair<Double, Double>, timeAt: (Float) -> Float, pps: () -> Float, modifier: Modifier, level: ClipLevel? = null) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    // the clip's own stream and channels (one of a camera's microphone tracks): that file and those channels
    val pick = remember(uri, clip.audioStream, clip.sourceChannels, se.gendut.klipp.engine.AudioStreams.revision) {
        uri?.let { se.gendut.klipp.engine.AudioChannels.resolve(it, it, clip.audioStream, clip.sourceChannels) }
    }
    val peaks by androidx.compose.runtime.produceState(pick?.let { se.gendut.klipp.engine.Peaks.cachedLevels(it.uri, it.picks) }, pick) {
        if (pick != null && value == null) value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { se.gendut.klipp.engine.Peaks.loadLevels(ctx, pick.uri, pick.picks) }
    }
    val detail = WaveDetail.current
    val outline = remember { Path() }
    Canvas(modifier.testTag(if (peaks != null) "wave:${clip.id}" else "wavePending:${clip.id}")) {
        val mid = size.height * 0.6f
        val maxH = size.height * 0.36f
        val col = clip.kind.fg.copy(alpha = 0.55f)
        val p = peaks
        if (p == null) {
            drawLine(clip.kind.fg.copy(alpha = 0.25f), Offset(0f, mid), Offset(size.width, mid), 1.dp.toPx())
            return@Canvas
        }
        val step = if (detail == WaveDetail.MAX) 1f else detail.stepDp.dp.toPx()
        val (from, to) = span()
        // dB scale (−48 … 0 dBFS) so speech shows even when it's quiet; with the clip's level (as it plays)
        fun height(m: Float, x: Float): Float {
            if (m <= 0.002f) return 0f
            val gain = level?.at(timeAt(x / size.width)) ?: 0f
            return ((20f * kotlin.math.log10(m) + gain + 48f) / 48f).coerceIn(0.03f, 1f)
        }
        val dSrc = waveBarSource(step, pps(), clip.speed)
        if (detail == WaveDetail.MAX) {
            // one value per pixel: a filled outline (separate lines would be a pixel wide each)
            outline.reset()
            val ys = ArrayList<Pair<Float, Float>>()
            forEachWaveBar(from, to, size.width, dSrc) { x, t0 -> ys += x to height(p.peak(t0, t0 + dSrc), x) }
            if (ys.isEmpty()) return@Canvas
            ys.sortBy { it.first }
            outline.moveTo(ys.first().first, mid)
            for ((x, v) in ys) outline.lineTo(x, mid - maxH * v)
            outline.lineTo(ys.last().first, mid)
            for (i in ys.indices.reversed()) outline.lineTo(ys[i].first, mid + maxH * ys[i].second * 0.55f)
            outline.close()
            drawPath(outline, col)
            return@Canvas
        }
        forEachWaveBar(from, to, size.width, dSrc) { x, t0 ->
            val v = height(p.peak(t0, t0 + dSrc), x)
            if (v > 0f) drawLine(col, Offset(x, mid - maxH * v), Offset(x, mid + maxH * v * 0.55f), strokeWidth = step * 0.7f)
        }
    }
}

/** How fine the timeline draws waveforms (Settings → Experimental). [stepDp]: a bar per this many dp (MAX: one per pixel). */
enum class WaveDetail(val stepDp: Float) {
    NORMAL(2f),
    DETAILED(1f),
    MAX(0f);

    companion object {
        /** The detail in use (set from the settings when the app starts and when it is changed). */
        var current by mutableStateOf(NORMAL)
    }
}

/**
 * Which part of its source a clip box shows while its edges may be dragged: the source time (s) at the box's left and
 * at its right edge (reversed: the left is the later one; a freeze frame: its first frame throughout). [liveLen] is the
 * box's length now (s on the timeline) and [leftCut] how much of the clip's committed start is trimmed away right now
 * (< 0: extended). The material stays anchored where it was: a trim shows more or less of it, never stretches it.
 */
internal fun liveSourceSpan(srcIn: Float, length: Float, speed: Float, reverse: Boolean, hold: Boolean, liveLen: Float, leftCut: Float): Pair<Double, Double> {
    if (hold) return srcIn.toDouble() to srcIn.toDouble()
    val s = abs(speed).toDouble()
    val a = leftCut.toDouble()
    val b = (leftCut + liveLen).toDouble()
    if (!reverse) return (srcIn + a * s) to (srcIn + b * s)
    // reversed: the clip's start shows the end of its source (as the engine's source time)
    val end = srcIn + length * s
    return (end - a * s) to (end - b * s)
}

/** Source seconds per waveform bar: a bar per [stepPx] at [pps] (pixels per timeline second), at the clip's speed. */
internal fun waveBarSource(stepPx: Float, pps: Float, speed: Float): Double = stepPx.toDouble() / pps.coerceAtLeast(1e-3f) * abs(speed).coerceAtLeast(1e-3f)

/**
 * The bars of a box [width] px wide showing source [from]..[to] (s; reversed: from > to): bars on a fixed grid of
 * source time, [dSrc] s each – (the bar's middle in the box, the bar's source start). The grid doesn't move with the
 * box's edges, so the bars stand still while one is dragged.
 */
internal inline fun forEachWaveBar(from: Double, to: Double, width: Float, dSrc: Double, f: (x: Float, t0: Double) -> Unit) {
    if (dSrc <= 0.0 || width <= 0f || from == to) return
    val lo = minOf(from, to)
    val hi = maxOf(from, to)
    val scale = width / (to - from)
    var k = kotlin.math.floor(lo / dSrc).toLong()
    while (k * dSrc < hi) {
        val t0 = k * dSrc
        val x = ((t0 + dSrc / 2 - from) * scale).toFloat()
        if (x >= 0f && x <= width) f(x, t0)
        k++
    }
}

/**
 * Filmstrip: frames from the clip's source, on a fixed grid of source time (one tile per ~64 dp, at most ~8 per clip,
 * as a power of two of seconds so zooming reuses the frames). The tiles stay where their frames are while an edge is
 * trimmed ([span], as the waveform): extending shows the new frames, nothing stretches.
 */
@Composable
internal fun Filmstrip(clip: Clip, uri: android.net.Uri, span: () -> Pair<Double, Double>, pps: () -> Float, modifier: Modifier) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val density = LocalDensity.current
    val tileW = with(density) { 64.dp.toPx() }
    // source seconds per tile and the tiles in view, read in derivedStateOf: the clip recomposes only when they change,
    // not per pinch or drag frame
    val dSrc by remember(clip.length, clip.speed, tileW, pps) {
        androidx.compose.runtime.derivedStateOf { filmTileSource(tileW, pps(), clip.speed, clip.length) }
    }
    val tiles by remember(clip.hold, span, dSrc) {
        androidx.compose.runtime.derivedStateOf {
            val (a, b) = span()
            if (clip.hold) listOf(Long.MIN_VALUE) else {
                val d = dSrc
                (kotlin.math.floor(minOf(a, b) / d).toLong() until kotlin.math.ceil(maxOf(a, b) / d).toLong()).toList()
            }
        }
    }
    // the frame each tile shows: its middle, in whole seconds (the cache is reused while zooming); freeze frame: the frozen one
    fun frameOf(k: Long): Double = if (k == Long.MIN_VALUE) (clip.holdAt ?: clip.srcIn).toDouble() else kotlin.math.floor((k + 0.5) * dSrc)
    val times = remember(tiles, dSrc, clip.srcIn, clip.holdAt) { tiles.map { frameOf(it) }.distinct() }
    // loaded frames per source time: a changed tile set loads only the new ones, old ones show meanwhile
    val frames = remember(uri, clip.hold) { androidx.compose.runtime.mutableStateMapOf<Double, androidx.compose.ui.graphics.ImageBitmap>() }
    LaunchedEffect(uri, clip.hold, times) {
        for (t in times) if (t !in frames) Thumbs.load(ctx, uri, t, exact = clip.hold)?.let { frames[t] = it }
        if (frames.size > 24) frames.keys.retainAll(times.toSet())
    }
    Canvas(modifier) {
        val (from, to) = span()
        val d = dSrc
        fun xOf(t: Double): Float = if (from == to) 0f else ((t - from) / (to - from) * size.width).toFloat()
        // the tiles' edges in the box (a freeze frame: the same frame every tileW px)
        val rects: List<Pair<Long, Pair<Float, Float>>> = if (clip.hold) List(kotlin.math.ceil(size.width / tileW).toInt().coerceIn(1, 64)) { i -> Long.MIN_VALUE to (i * tileW to (i + 1) * tileW) }
            else tiles.map { k -> k to xOf(k * d).let { a -> xOf((k + 1) * d).let { b -> minOf(a, b) to maxOf(a, b) } } }
        for ((k, edges) in rects) {
            val t = frameOf(k)
            val img = frames[t] ?: frames.keys.minByOrNull { abs(it - t) }?.let { frames[it] } ?: continue
            val (x0, x1) = edges
            val w = x1 - x0
            if (w < 1f || x1 < 0f || x0 > size.width) continue
            val scale = maxOf(w / img.width, size.height / img.height)
            val sw = (w / scale).toInt().coerceIn(1, img.width)
            val sh = (size.height / scale).toInt().coerceIn(1, img.height)
            drawImage(
                img,
                srcOffset = androidx.compose.ui.unit.IntOffset((img.width - sw) / 2, (img.height - sh) / 2),
                srcSize = androidx.compose.ui.unit.IntSize(sw, sh),
                dstOffset = androidx.compose.ui.unit.IntOffset(x0.roundToInt(), 0),
                dstSize = androidx.compose.ui.unit.IntSize(w.roundToInt() + 1, size.height.roundToInt()),
            )
        }
    }
}

/**
 * Source seconds per filmstrip tile: one per [tileW] px at [pps], at least an eighth of the clip (at most ~8 decodes per
 * clip), rounded up to a power of two of seconds so a pinch doesn't change it every frame.
 */
internal fun filmTileSource(tileW: Float, pps: Float, speed: Float, length: Float): Double {
    val s = abs(speed).coerceAtLeast(1e-3f).toDouble()
    val raw = maxOf(tileW / pps.coerceAtLeast(1e-3f) * s, length * s / 8.0, 1.0 / 64)
    return Math.pow(2.0, kotlin.math.ceil(kotlin.math.log2(raw)))
}

/** Small button in the track header: [off] = off state (red). */
@Composable
private fun HeaderToggle(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, off: Boolean, tag: String, onClick: () -> Unit) {
    // the touch area is the button itself: Compose otherwise enlarges small buttons to 48 dp, and then the button
    // takes the touches on the track name (target track, hold for the menu)
    val vc = androidx.compose.ui.platform.LocalViewConfiguration.current
    val tight = remember(vc) {
        object : androidx.compose.ui.platform.ViewConfiguration by vc {
            override val minimumTouchTargetSize = androidx.compose.ui.unit.DpSize(28.dp, 28.dp)
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalViewConfiguration provides tight) {
        HeaderToggleBox(icon, label, off, tag, onClick)
    }
}

@Composable
private fun HeaderToggleBox(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, off: Boolean, tag: String, onClick: () -> Unit) {
    Box(
        Modifier.size(28.dp).clip(RoundedCornerShape(8.dp))
            .background(if (off) K.Error.copy(alpha = 0.16f) else Color.Transparent)
            .combinedClickable(onClickLabel = label, onLongClick = longHelp(label, HelpTexts.of(if (tag.startsWith("trackToggle:A")) "trackMute" else "trackEye")), onClick = onClick)
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(icon, label, tint = if (off) K.Error else K.Outline, modifier = Modifier.size(16.dp))
    }
}

/**
 * A track header's taps without waiting for a second one: [onTap] at once on every tap, [onDoubleTap] on the second of
 * two quick taps (instead of a second [onTap]), [onLongPress] when held. (A clickable with a double click delays every
 * single tap by the double-tap timeout – targeting a video track by tapping its header must stay immediate.)
 */
@Composable
private fun Modifier.headerTaps(onTap: () -> Unit, onDoubleTap: () -> Unit, onLongPress: () -> Unit): Modifier {
    val tap by androidx.compose.runtime.rememberUpdatedState(onTap)
    val double by androidx.compose.runtime.rememberUpdatedState(onDoubleTap)
    val long by androidx.compose.runtime.rememberUpdatedState(onLongPress)
    val last = remember { longArrayOf(Long.MIN_VALUE / 2) }
    return this
        .semantics {
            onClick { tap(); true }
            onLongClick { long(); true }
        }
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                down.consume()
                var up: androidx.compose.ui.input.pointer.PointerInputChange? = null
                val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                    up = waitForUpOrCancellation()
                    true
                }
                if (ended == null) {
                    long()
                    // the rest of the press is the menu's
                    while (awaitPointerEvent().changes.any { it.pressed }) { }
                    return@awaitEachGesture
                }
                val u = up ?: return@awaitEachGesture
                u.consume()
                if (u.uptimeMillis - last[0] < viewConfiguration.doubleTapTimeoutMillis) { last[0] = Long.MIN_VALUE / 2; double() }
                else { last[0] = u.uptimeMillis; tap() }
            }
        }
}

/**
 * Under the last track header: add a video track (it goes on top) or an audio track (at the bottom); greyed out at the
 * limits (MAX_VIDEO_TRACKS, MAX_AUDIO_TRACKS).
 */
@Composable
private fun AddTrackRow(canVideo: Boolean, canAudio: Boolean, onAdd: (TrackKind) -> Unit) {
    Row(Modifier.fillMaxWidth().height(36.dp).padding(start = 6.dp, end = 4.dp, top = 4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        for ((kind, on) in listOf(TrackKind.VIDEO to canVideo, TrackKind.AUDIO to canAudio)) {
            val label = stringResource(if (kind == TrackKind.VIDEO) R.string.timeline_add_video_track else R.string.timeline_add_audio_track)
            Box(
                Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(8.dp)).background(K.SurfaceHigh)
                    .combinedClickable(enabled = on, onClickLabel = label, onLongClick = longHelp(label, HelpTexts.of("addTrack"))) { onAdd(kind) }
                    .testTag("addTrack:${kind.name.lowercase()}"),
                contentAlignment = Alignment.Center,
            ) {
                FixedRowText(11f, 16f) { size ->
                    Text("+" + if (kind == TrackKind.VIDEO) "V" else "A", color = if (on) K.OnSurfaceVar else K.OutlineVar, fontSize = size,
                        fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

/** "Delete track V4?" – only an empty track is offered; the deletion is one undo step. */
@Composable
private fun DeleteTrackDialog(name: String, onDismiss: () -> Unit, onDelete: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.timeline_delete_track_title, name)) },
        text = { Text(stringResource(R.string.timeline_delete_track_text)) },
        confirmButton = { FlatTextButton(onDelete, Modifier.testTag("deleteTrackConfirm")) { Text(stringResource(R.string.timeline_delete_track)) } },
        dismissButton = { FlatTextButton(onDismiss) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * Track states (hold the track header). Video tracks: lock, show/hide, sync lock. Audio tracks: lock, mute, solo, sync
 * lock. Then: add a track of the same kind ([canAdd]: below the limit), delete this track ([canDelete]: it is empty).
 */
@Composable
private fun TrackMenu(
    open: Boolean, onDismiss: () -> Unit, t: TrackDef, ts: TrackState, canDelete: Boolean,
    canAdd: Boolean, onAdd: () -> Unit, onDelete: () -> Unit, set: (String, Boolean) -> Unit,
) {
    androidx.compose.material3.DropdownMenu(open, onDismiss, containerColor = K.SurfaceHighest, modifier = Modifier.testTag("trackMenu:${t.name}")) {
        @Composable
        fun item(label: String, on: Boolean, tag: String, click: () -> Unit) = androidx.compose.material3.DropdownMenuItem(
            text = { Text(label, color = K.OnSurface, fontSize = 14.sp) },
            trailingIcon = { androidx.compose.material3.Switch(on, null) },
            onClick = click,
            modifier = Modifier.testTag("trackFlag:${t.name}:$tag"),
        )
        Text(t.name, color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
        item(stringResource(R.string.timeline_lock_track), ts.locked, "locked") { set("locked", !ts.locked) }
        if (t.kind == TrackKind.VIDEO) item(stringResource(R.string.timeline_show_track), ts.enabled, "enabled") { set("enabled", !ts.enabled) }
        else {
            item(stringResource(R.string.timeline_mute), ts.muted, "muted") { set("muted", !ts.muted) }
            item(stringResource(R.string.timeline_solo), ts.solo, "solo") { set("solo", !ts.solo) }
        }
        item(stringResource(R.string.timeline_sync_lock), ts.syncLock
, "syncLock") { set("syncLock", !ts.syncLock) }
        androidx.compose.material3.HorizontalDivider(color = K.OutlineVar)
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(stringResource(if (t.kind == TrackKind.VIDEO) R.string.timeline_add_video_track else R.string.timeline_add_audio_track), color = if (canAdd) K.OnSurface else K.Outline, fontSize = 14.sp) },
            onClick = onAdd, enabled = canAdd,
            modifier = Modifier.testTag("trackAdd:${t.name}"),
        )
        androidx.compose.material3.DropdownMenuItem(
            text = { Text(stringResource(R.string.timeline_delete_track_menu), color = if (canDelete) K.OnSurface else K.Outline, fontSize = 14.sp) },
            onClick = onDelete, enabled = canDelete,
            modifier = Modifier.testTag("trackDelete:${t.name}"),
        )
    }
}

/**
 * [coerceIn] that never throws: when the range is empty (a clip or caption shorter than the minimum, next to its
 * neighbour) the lower bound wins – the edge stays where it may be.
 */
internal fun Float.coerceInSafe(lo: Float, hi: Float): Float = coerceIn(lo, maxOf(lo, hi))

/**
 * The caption lane's rows: the caption tracks that have captions, in the tracks' order (one row – the whole lane – when
 * only one has). Captions of several tracks at the same time were drawn on each other.
 */
internal fun captionRows(state: EditorState): List<Long> {
    val used = state.captions.map { it.track }.distinct()
    if (used.size < 2) return used
    val order = state.props?.captionTracks?.map { it.id }.orEmpty()
    return used.sortedBy { t -> order.indexOf(t).let { if (it < 0) Int.MAX_VALUE else it } }
}

/** The caption lane's height (dp) as it usually is, whatever the number of rows. */
internal const val CAPTION_LANE_DP = 30f

/**
 * The opened caption lane's height (dp) for [rows] caption tracks, with [room] dp under the ruler: room for two lines of
 * text in each row. The tracks under it keep at least two fifths of the room; in a [strip] (Write), which is low, the
 * captions come first and other rows get what is left.
 */
internal fun captionLaneHeight(rows: Int, room: Float, strip: Boolean): Float {
    val want = if (rows < 2) 60f else rows * 46f
    return minOf(want, if (strip) room else room * 0.6f).coerceAtLeast(CAPTION_LANE_DP)
}

/** Lower than this (dp) a track's row under a strip's captions can't be read, and isn't shown. */
private const val STRIP_ROW_DP = 24f

/**
 * [text] on at most [most] lines, broken between words; [fit] = how many characters from the start of a text have room on
 * a line. What is left over stays on the last line (it is cut off where it is drawn).
 */
internal inline fun captionLaneLines(text: String, most: Int, fit: (String) -> Int): List<String> {
    var rest = text.replace('\n', ' ').trim()
    val out = ArrayList<String>(most)
    while (rest.isNotEmpty()) {
        val n = if (out.size >= most - 1) rest.length else fit(rest)
        if (n >= rest.length) { out += rest; break }
        val space = rest.lastIndexOf(' ', n)
        val end = if (space > 0) space else n.coerceAtLeast(1)
        out += rest.substring(0, end).trimEnd()
        rest = rest.substring(end).trimStart()
    }
    return out
}

/**
 * The opened caption lane's texts as they are broken into lines. Drawn on every frame of playback, scrolling and the
 * lane's spring, they are measured only when the text, its room, its size or the number of lines is another.
 */
internal class CaptionLaneWraps {
    private class Wrap(val text: String, val width: Float, val size: Float, val most: Int, val lines: List<String>)

    /** By caption: the whole text or a cut's first part, and its second part. */
    private val parts = arrayOf(HashMap<Long, Wrap>(), HashMap<Long, Wrap>())

    fun clear() = parts.forEach { it.clear() }

    /** [text] on at most [most] lines in [width] px at the text size [size]; [fit]: how many characters have room in a width. */
    fun lines(id: Long, part: Int, text: String, width: Float, size: Float, most: Int, fit: (String, Float) -> Int): List<String> {
        val map = parts[part]
        // (the width comes from two rounded edges: it wavers by a hair as the timeline moves)
        map[id]?.let { if (it.text == text && abs(it.width - width) < 0.5f && it.size == size && it.most == most) return it.lines }
        return captionLaneLines(text, most) { fit(it, width) }.also { map[id] = Wrap(text, width, size, most, it) }
    }
}

/**
 * The TXT header's double tap: the caption lane opens or closes, as a track does. A single tap does nothing; a screen
 * reader's click is the toggle.
 */
@Composable
internal fun Modifier.captionLaneTaps(state: EditorState): Modifier {
    val haptics = rememberHaptics()
    val label = stringResource(if (state.captionLaneOpen) R.string.textlane_lower else R.string.textlane_raise)
    fun toggle() { haptics.confirm(); state.captionLaneOpen = !state.captionLaneOpen }
    return this
        .semantics(mergeDescendants = true) { onClick(label) { toggle(); true } }
        .pointerInput(state) { detectTapGestures(onDoubleTap = { toggle() }) }
        .testTag("captionLaneHead")
}

/**
 * How far the fade at clip [clip]'s edge reaches into it, in seconds: a fade its length, a crossfade minus its half (it
 * lies across the cut), none 0. [preview] (being dragged) before [transitions].
 */
internal fun fadeReach(transitions: List<UiTransition>, preview: UiTransition?, clip: Long, inEdge: Boolean): Float {
    fun matches(t: UiTransition) = if (inEdge) t.to == clip else t.from == clip
    val tr = preview?.takeIf { matches(it) }
        ?: transitions.firstOrNull { it.id != preview?.id && matches(it) } ?: return 0f
    return if (tr.from != null && tr.to != null) -(tr.end - tr.start) / 2f else tr.end - tr.start
}

/** A caption's block in the timeline and its text (as the other clips: a quiet tone of its own hue). */
/** A caption's colors on the timeline (and simple mode's strip): a quiet blue block with light blue text. */
internal val CaptionBg = Color(0xFF1E3350)
internal val CaptionFg = Color(0xFFCFE3FF)
private const val CaptionFgArgb = 0xFFCFE3FF.toInt()

/**
 * Whether the playhead was sent from [before] to [now] (s) rather than played there: back (from the end to the start, the
 * loop) or further on than playback moves between two pictures. Someone who scrolls away during playback is left alone.
 */
internal fun playheadJumped(before: Float, now: Float): Boolean = now < before - 0.05f || now > before + 1f

/**
 * The playhead springs to [target]. The spring swings a little past it, but never past the film's end unless that is where
 * it goes: there the monitor is black – a tap near the end of a short film flashed black (OnePlus 12, 0.5 s past the end).
 */
internal suspend fun glidePlayhead(state: EditorState, target: Float) {
    val from = state.playhead
    val most = glideLimit(from, target, state.projectEnd)
    animate(from, target, animationSpec = Springs.settle()) { v, _ -> state.playhead = v.coerceIn(0f, most) }
}

/** The furthest a glide from [from] to [target] may swing in a film that ends at [end]. */
internal fun glideLimit(from: Float, target: Float, end: Float): Float = maxOf(from, target, end, 0f)
