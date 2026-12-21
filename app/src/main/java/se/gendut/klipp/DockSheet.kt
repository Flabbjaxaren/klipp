package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.spring
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics

/**
 * How much of the screen a docked sheet takes: it opens [DOCK_HIGH] (expanded – the whole editor below the top bar) and
 * can be pulled down to [DOCK_LOW], a stable smaller state where the picture and the transport are in view above it.
 * Only these two: a release (on the handle or from the content's top) settles on the nearer one, or the one the finger
 * was moving towards.
 */
internal const val DOCK_LOW = 0.45f
internal const val DOCK_HIGH = 0.9f
/** In landscape: the editor's left column (App's landscape row). */
private const val SIDE_WIDTH = 0.46f
/** A release this fast (fraction of the screen per second) goes on in its direction, whatever the position. */
private const val FLING = 0.6f

/** Pulled this far under its smaller state (a fraction of the screen, as shown), a released sheet closes. */
internal const val DOCK_CLOSE_PULL = 0.04f

/**
 * Whether a sheet released at [frac] moving at [velocity] closes: pulled down past its smaller state, or flung down
 * from the lower half (a fling from high up only lowers it – the next one closes it).
 */
internal fun dockCloses(frac: Float, velocity: Float, low: Float = DOCK_LOW, high: Float = DOCK_HIGH): Boolean =
    frac < low - DOCK_CLOSE_PULL || (velocity < -FLING && frac < (low + high) / 2f)

/** The handle's height on a sheet pinned to its content's height (it only shows that the sheet can be pulled down). */
internal val DOCK_PINNED_HANDLE = 16.dp

/** Where a sheet released at [frac] moving at [velocity] (fraction per second, + = up) comes to rest. */
internal fun dockRestingPlace(frac: Float, velocity: Float): Float = when {
    velocity > FLING -> DOCK_HIGH
    velocity < -FLING -> DOCK_LOW
    else -> if (frac >= (DOCK_LOW + DOCK_HIGH) / 2f) DOCK_HIGH else DOCK_LOW
}

/**
 * A sheet docked at the bottom of the editor (Add › Title, Captions, Sound, Voice-over): it lies over the lower part
 * only and doesn't block the rest – what is above it can still be touched while it is open. It opens expanded; its
 * handle or a pull down from the top of its content lowers it to the smaller state, a push up raises it again (before
 * the content scrolls). One animation owns the height: it follows the finger exactly and goes on from the finger's
 * speed when released – no jump to a lagging spring, no bounce. With the keyboard up it takes the room above it, on a
 * low screen (landscape) all of it. It is a part of the editor's own window, so the editor's finger taps (undo, redo)
 * work on it as everywhere else. [onDismiss] after it has slid away; [canClose] can keep it open (a recording
 * voice-over). [onClosing] as it starts to slide away.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DockSheet(
    tag: String,
    onDismiss: () -> Unit,
    canClose: () -> Boolean = { true },
    /** A tall sheet (most): expanded or smaller; a short one keeps its own height (the voice-over). */
    tall: Boolean = true,
    /**
     * The content asks for the smaller state: what it changes shows in the picture (a caption style), and the expanded
     * sheet lies over it. The sheet lowers itself when this turns true and comes back up when it turns false – unless
     * it has been moved by hand meanwhile: then it stays where it was put.
     */
    low: Boolean = false,
    /**
     * The content's own height (the handle included, the system bar under the sheet not): the sheet rests at exactly
     * this height and isn't raised while it is given – what the content changes shows in the picture above it, which
     * fits itself into the room that is left (the caption style). Pulled down it closes, as from the smaller state.
     * Null again: back to where it rested before.
     */
    pinned: androidx.compose.ui.unit.Dp? = null,
    onClosing: () -> Unit = {},
    /**
     * A phone held sideways: the sheet lies over the timeline on the right – not over the picture on the left, where
     * the others lie – when what it changes shows in the picture (the caption style).
     */
    overTimeline: Boolean = false,
    /** Where the timeline's column starts then (px from the left); null = not known: the column's usual share. */
    timelineLeft: Float? = null,
    placement: Placement? = null,
    content: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    val vis = remember { MutableTransitionState(false) }
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { vis.targetState = true; started = true }
    val close = { if (canClose()) vis.targetState = false }
    // gone once it has slid away
    LaunchedEffect(vis.currentState, vis.isIdle) { if (started && vis.isIdle && !vis.currentState && !vis.targetState) onDismiss() }
    LaunchedEffect(vis.targetState) { if (started && !vis.targetState) onClosing() }
    androidx.activity.compose.BackHandler(enabled = vis.targetState) { close() }
    val compact = LocalConfiguration.current.screenHeightDp < COMPACT_SHEET_HEIGHT
    // landscape: over the left column (the picture and the tools, as the editor's bottom bar) – the timeline on the
    // right stays usable (or over the timeline, see [overTimeline])
    val side = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
    val screenPx = with(androidx.compose.ui.platform.LocalDensity.current) { LocalConfiguration.current.screenHeightDp.dp.toPx() }
    val ime = WindowInsets.isImeVisible
    // pinned to its content's height: a fraction of the room the sheet is laid out in (the screen's until it is measured)
    var boxPx by remember { mutableStateOf(0) }
    val navDp = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
    val pinFrac = if (pinned == null || !tall || compact) null
        else (with(androidx.compose.ui.platform.LocalDensity.current) { (pinned + navDp).toPx() } / (if (boxPx > 0) boxPx.toFloat() else screenPx)).coerceIn(0.1f, DOCK_HIGH)
    val pinNow = androidx.compose.runtime.rememberUpdatedState(pinFrac)
    // the height as a fraction of the screen: the finger's while dragged, then animated from there (see dockRestingPlace)
    // (its "arrived" threshold well under a pixel: the default 0.01 of the screen is ~28 px – the last bit jumped)
    val pos = remember { androidx.compose.animation.core.Animatable(pinFrac ?: if (low && tall) DOCK_LOW else DOCK_HIGH, visibilityThreshold = 0.0002f) }
    var rest by remember { mutableStateOf(if (low && tall) DOCK_LOW else DOCK_HIGH) }
    // lowered for the content (not by hand): raised again when the content no longer asks
    var loweredForContent by remember { mutableStateOf(low && tall) }
    val manual = remember { mutableMapOf<PanelTask?, Float>() }
    val task = placement?.task
    val lastTask = remember { arrayOf(task) }
    val currentTask = androidx.compose.runtime.rememberUpdatedState(task)
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val locked = compact || ime
    // the keyboard's height now (it slides): the sheet waits for it to be gone before it moves itself
    val imeBottom = WindowInsets.ime.getBottom(androidx.compose.ui.platform.LocalDensity.current)
    val imeNow = androidx.compose.runtime.rememberUpdatedState(imeBottom)
    // keyboard up or a low screen: the whole room (the field being typed in stays in view); back to where it rested
    // after – once the keyboard has slid away, not while it does (two movements at once read as a jump); and only when
    // it rested lower (at the top it simply stays)
    LaunchedEffect(locked) {
        if (locked) { if (pos.value != DOCK_HIGH) pos.animateTo(DOCK_HIGH, spring(1f, 500f)) }
        else if (pos.value != (pinNow.value ?: rest)) {
            androidx.compose.runtime.snapshotFlow { imeNow.value }.first { it == 0 }
            pos.animateTo(pinNow.value ?: rest, spring(1f, 500f))
        }
    }
    LaunchedEffect(task, low, locked, pinFrac != null) {
        if (locked || !tall || pinNow.value != null) return@LaunchedEffect
        val changed = lastTask[0] != task
        lastTask[0] = task
        if (changed && !manual.containsKey(task)) {
            rest = if (low) DOCK_LOW else DOCK_HIGH
            loweredForContent = low
            if (pos.value != rest) pos.animateTo(rest, spring(1f, 500f))
        } else if (manual.containsKey(task)) {
            rest = manual.getValue(task)
            loweredForContent = false
            if (pos.value != rest) pos.animateTo(rest, spring(1f, 500f))
        } else if (low && rest == DOCK_HIGH) { rest = DOCK_LOW; loweredForContent = true; pos.animateTo(DOCK_LOW, spring(1f, 500f)) }
        else if (!low && loweredForContent) {
            loweredForContent = false
            if (rest == DOCK_LOW) { rest = DOCK_HIGH; pos.animateTo(DOCK_HIGH, spring(1f, 500f)) }
        }
    }
    val haptics = rememberHaptics()
    // the finger's own height, kept here at once (several moves can come in one frame – read back from the animation,
    // all but the last were lost); NaN = no drag going on
    val finger = remember { floatArrayOf(Float.NaN) }
    // pinned: to its content's height; let go again: back to where it rested
    // (not while the keyboard or a low screen holds it at the top: the effect above takes it from there)
    val lockedNow = androidx.compose.runtime.rememberUpdatedState(locked)
    LaunchedEffect(pinFrac) {
        if (lockedNow.value || !tall) return@LaunchedEffect
        val to = pinFrac ?: rest
        if (pos.value != to && finger[0].isNaN()) pos.animateTo(to, spring(1f, 500f))
    }
    // a drag or its settling under way: the sheet keeps its tallest layout and only moves (see the Column below) – not
    // for the keyboard's coming and going (the layout switched for a frame then: the sheet's bottom jumped)
    var dragging by remember { mutableStateOf(false) }
    // the height last shown for the finger (the animation may not have taken it yet when the finger lifts)
    val shown = remember { floatArrayOf(DOCK_HIGH) }
    fun dragBy(dyPx: Float) {
        if (locked) return
        if (finger[0].isNaN()) { finger[0] = pos.value; dragging = true }
        // (pinned: its one height is both its states – it only goes down from there)
        val lowAt = pinNow.value ?: DOCK_LOW
        val highAt = pinNow.value ?: DOCK_HIGH
        finger[0] = (finger[0] - dyPx / screenPx).coerceIn(lowAt - 0.3f, highAt + 0.08f)
        val f = finger[0]
        // past the top the finger is resisted (a third of its way); under the smaller state half (it closes there)
        val v = when {
            f > highAt -> highAt + (f - highAt) / 3f
            f < lowAt -> lowAt - (lowAt - f) / 2f
            else -> f
        }
        // a click as it crosses the line where letting go closes it
        val wasClosing = shown[0] < lowAt - DOCK_CLOSE_PULL
        if (wasClosing != (v < lowAt - DOCK_CLOSE_PULL)) haptics.tick()
        shown[0] = v
        scope.launch { pos.snapTo(v) }
    }
    suspend fun settle(velocityPxPerS: Float) {
        val dragged = !finger[0].isNaN()
        finger[0] = Float.NaN
        try {
            if (locked) return
            val v = -velocityPxPerS / screenPx
            val from = if (dragged) shown[0] else pos.value
            // pulled down past its smaller state (or flung down from there): it closes – no Done needed
            val pin = pinNow.value
            if (dockCloses(from, v, pin ?: DOCK_LOW, pin ?: DOCK_HIGH) && canClose()) { pos.snapTo(from); vis.targetState = false; return }
            // (pinned: back to its height – where it rests when let go again is not changed by this)
            if (pin != null) { pos.snapTo(from); pos.animateTo(pin, spring(1f, 500f), initialVelocity = v); return }
            rest = dockRestingPlace(from, v)
            manual[currentTask.value] = rest
            // (put there by hand: it is no longer the content's to raise)
            loweredForContent = false
            pos.snapTo(from)
            // (critically damped: it arrives without overshooting)
            pos.animateTo(rest, spring(1f, 500f), initialVelocity = v)
        } finally { dragging = false }
    }
    // a finger on the sheet: only then does a scroll of its content move it – the content's own scrolling (the field
    // being typed in kept in view as the keyboard comes and goes) is no drag: it moved the sheet, which then stayed
    // laid out for moving (its bottom, the add button, under the screen's edge)
    val touching = remember { booleanArrayOf(false) }
    // the content's scrolls: up raises the sheet before the content moves, down from the content's top lowers it; a
    // fling that ends a drag of the sheet settles it
    val nested = remember(screenPx, locked) {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
                if (locked || !touching[0] || source != androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) return androidx.compose.ui.geometry.Offset.Zero
                return if (currentTask.value == null && available.y < 0f && pos.value < (pinNow.value ?: DOCK_HIGH) - 1e-3f) { dragBy(available.y); androidx.compose.ui.geometry.Offset(0f, available.y) }
                else androidx.compose.ui.geometry.Offset.Zero
            }
            override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
                if (locked || !touching[0] || source != androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) return androidx.compose.ui.geometry.Offset.Zero
                return if (available.y > 0f) { dragBy(available.y); androidx.compose.ui.geometry.Offset(0f, available.y) } else androidx.compose.ui.geometry.Offset.Zero
            }
            override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                // the sheet moved in this gesture: it takes the whole fling
                if (locked || finger[0].isNaN()) return androidx.compose.ui.unit.Velocity.Zero
                settle(available.y)
                return available
            }
            override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity, available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (!locked && !finger[0].isNaN()) settle(available.y)
                return androidx.compose.ui.unit.Velocity.Zero
            }
        }
    }
    // (the box itself takes no touches: only the sheet does – what lies above it stays usable)
    // sideways: on the left as wide as the picture's column usually is; over the timeline from where its column starts.
    // Changed while it shows (another part of the sheet), it slides across
    val right = side && (overTimeline || placement != null)
    val splitLeft = timelineLeft ?: placement?.editor?.timelineLeftPx
    var boxW by remember { mutableStateOf(0) }
    val sideBias by androidx.compose.animation.core.animateFloatAsState(if (right) 1f else -1f, spring(1f, 500f), label = "side")
    val sideShare = when {
        !side -> 1f
        !right -> SIDE_WIDTH
        splitLeft != null && boxW > 0 -> (1f - splitLeft / boxW).coerceIn(0.25f, 0.75f)
        else -> 1f - SIDE_WIDTH
    }
    val sideWidth by androidx.compose.animation.core.animateFloatAsState(sideShare, if (side) spring(1f, 500f) else androidx.compose.animation.core.snap(), label = "sideWidth")
    var shortPx by remember { mutableStateOf(0) }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val dockHeight = if (tall) boxPx * DOCK_LOW else shortPx.toFloat()
    val fitting = placement != null && !side && !locked && vis.targetState &&
        dockHeight > 0 && (!tall || (rest == DOCK_LOW && pinFrac == null))
    val heightDp = with(density) { dockHeight.toDp() }
    val free = with(density) { (boxPx - dockHeight).toDp().value }
    val strip = if (fitting && placement.task != PanelTask.FILTER && free >= 195f) panelStripHeight(free).dp else 0.dp
    // The edit page owns the timeline. On short landscape screens a full sheet
    // replaces that column, so the timeline lives inside the sheet instead.
    val unified = placement != null && placement.task != PanelTask.FILTER && placement.task != PanelTask.FOLLOW
    val hosted = unified && LocalPlacementHost.current && vis.targetState && !ime &&
        (fitting || (side && !tall && shortPx > 0) || (side && tall && !compact && rest == DOCK_LOW))
    val timelineRoom = if (!hosted) strip else when (placement?.task) {
        PanelTask.VOICE -> 192.dp
        PanelTask.CAPTION -> 112.dp
        else -> 132.dp
    }
    val reserve = if (fitting) (heightDp + timelineRoom - navDp).value.coerceAtLeast(0f) else null
    val view = if (hosted && placement != null) PlacementView(placement, (heightDp - navDp).coerceAtLeast(0.dp)) else null
    androidx.compose.runtime.DisposableEffect(view) {
        val state = view?.placement?.editor
        if (state != null) state.placementView = view
        onDispose { if (state != null && state.placementView === view) state.placementView = null }
    }
    androidx.compose.runtime.DisposableEffect(placement?.editor, reserve) {
        val state = placement?.editor
        if (reserve != null) state?.panelReserve = reserve
        onDispose { if (reserve != null && state?.panelReserve == reserve) state.panelReserve = null }
    }
    Box(Modifier.fillMaxSize().onSizeChanged { boxPx = it.height; boxW = it.width },
        contentAlignment = if (side) androidx.compose.ui.BiasAlignment(sideBias, 1f) else Alignment.BottomCenter) {
        if (!hosted && strip > 0.dp && placement != null && !dragging && vis.isIdle) {
            PlacementStrip(placement, Modifier.align(Alignment.BottomCenter).padding(bottom = heightDp).height(strip))
        }
        AnimatedVisibility(vis, enter = slideInVertically(spring(0.8f, 400f)) { it }, exit = slideOutVertically(spring(1f, 500f)) { it }) {
            // while it moves the sheet is laid out at its tallest and only shifted down (a layer offset: no measuring of
            // its content in every frame – the drag stuttered on the OnePlus, 8 % of the frames late with a slow UI
            // thread); at rest it gets its own height, once
            val moving = tall && !locked && dragging
            val layoutFrac = if (moving) DOCK_HIGH + 0.02f else pos.value.coerceIn(0.05f, 1f)
            Column(
                // (pinned: shifted by the room it is laid out in, which its height is a fraction of)
                (if (tall) Modifier.fillMaxHeight(layoutFrac).graphicsLayer { translationY = if (moving) (layoutFrac - pos.value) * (if (pinNow.value != null && boxPx > 0) boxPx.toFloat() else screenPx) else 0f }
                // a short sheet keeps its height: pulled down it closes (unless [canClose] keeps it – a recording)
                else Modifier.onSizeChanged { shortPx = it.height }.pullDownToClose(canClose = canClose) { haptics.tick(); vis.targetState = false })
                    .fillMaxWidth(sideWidth)
                    .clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(K.Surface)
                    // (at the right edge: its content clear of a camera hole there)
                    .then(if (right) Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(androidx.compose.foundation.layout.WindowInsetsSides.End)) else Modifier)
                    // the sheet's empty parts take the touch too (the editor lies under them); and when the last finger
                    // lifts from a drag that moved the sheet without a fling after it (content that didn't scroll), it
                    // settles here – it was left between its states, laid out for moving
                    // (seen before the content: its scrolls come in the same events)
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) touching[0] = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial).changes.any { it.pressed }
                        }
                    }
                    .pointerInput(Unit) {
                        awaitPointerEventScope {
                            while (true) {
                                val ev = awaitPointerEvent()
                                if (ev.changes.none { it.pressed } && !finger[0].isNaN()) {
                                    // (after the content's own fling has had its turn: it settles with the finger's speed)
                                    scope.launch { kotlinx.coroutines.delay(32); if (!finger[0].isNaN()) settle(0f) }
                                }
                            }
                        }
                    }
                    .then(if (tall) Modifier.nestedScroll(nested)
                        // the whole sheet drags where nothing in it scrolls (the handle, the header, the tabs, the button
                        // row – a scrolling list takes its own drags first and hands them on through [nested])
                        .draggable(rememberDraggableState { dy -> dragBy(dy) }, Orientation.Vertical, onDragStopped = { v -> settle(v) })
                        else Modifier)
                    .imePadding().navigationBarsPadding()
                    .testTag(tag),
            ) {
                // the handle: tap = the other state (dragged with the whole sheet); a short sheet has none
                // (pinned: it has the one height – the handle only shows that it can be pulled down)
                val handleH by androidx.compose.animation.core.animateDpAsState(if (pinFrac != null) DOCK_PINNED_HANDLE else 28.dp, label = "handle")
                if (tall && !compact) Box(
                    Modifier.fillMaxWidth().height(handleH)
                        .clickable(enabled = pinFrac == null, onClickLabel = stringResource(if (rest > (DOCK_LOW + DOCK_HIGH) / 2f) R.string.dock_lower else R.string.dock_raise)) {
                            if (locked) return@clickable
                            haptics.tick()
                            rest = if (rest > (DOCK_LOW + DOCK_HIGH) / 2f) DOCK_LOW else DOCK_HIGH
                            manual[task] = rest
                            loweredForContent = false
                            // (moved as a drag is: laid out tall, only shifted)
                            scope.launch { dragging = true; try { pos.animateTo(rest, spring(1f, 500f)) } finally { dragging = false } }
                        }
                        .semantics { contentDescription = "dockHandle" }.testTag("dockHandle"),
                    contentAlignment = Alignment.Center,
                ) { Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar)) }
                // (a short one: only the look of it – pulled, the whole sheet goes down)
                else if (!compact) Box(Modifier.fillMaxWidth().height(28.dp), contentAlignment = Alignment.Center) {
                    Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar))
                }
                else Box(Modifier.height(10.dp))
                if (side && !hosted && placement != null && placement.task != PanelTask.FILTER && !ime &&
                    LocalConfiguration.current.screenHeightDp >= 300) {
                    PlacementStrip(placement, Modifier.height(if (unified) 96.dp else 58.dp))
                }
                content(close)
            }
        }
    }
}

/**
 * A panel with Done that also closes when pulled down (as the docked sheets): it follows the finger down from a part
 * that doesn't scroll (its header, tabs, rail) or from its content's top, and released past a fifth of its height, or
 * flung down, it slides away and [onClose] runs; otherwise it goes back. Drags across (sliders) and in two directions
 * (a wheel's puck, a curve's point) stay with what they are on.
 *
 * [hostSlides]: what shows the panel slides it away itself (and fades what it dims): [onClose] runs as the finger lets
 * go, so both go at once – run after the slide, the dimming stayed a moment after the panel had gone. False for a
 * panel that is simply replaced (it slides away here first). [canClose] can keep it (it goes back).
 */
@Composable
internal fun Modifier.pullDownToClose(hostSlides: Boolean = true, canClose: () -> Boolean = { true }, onClose: () -> Unit): Modifier {
    val off = remember { androidx.compose.animation.core.Animatable(0f) }
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val haptics = rememberHaptics()
    val close by androidx.compose.runtime.rememberUpdatedState(onClose)
    val height = remember { intArrayOf(1) }
    // the finger's offset, kept here at once (several moves can come in one frame); NaN = no pull going on
    val finger = remember { floatArrayOf(Float.NaN) }
    val flingPx = with(androidx.compose.ui.platform.LocalDensity.current) { 900.dp.toPx() }
    // a finger on the panel: only then does a scroll that runs out pull it (the content's own scrolling into view – a
    // rail keeping its tool in sight – is no pull)
    val touching = remember { booleanArrayOf(false) }
    fun closing(v: Float) = v > height[0] / 5f
    fun by(dy: Float): Float {
        val from = if (finger[0].isNaN()) off.value else finger[0]
        val to = (from + dy).coerceAtLeast(0f)
        if (closing(from) != closing(to)) haptics.tick()
        finger[0] = to
        scope.launch { off.snapTo(to) }
        return to - from
    }
    suspend fun release(velocity: Float) {
        val at = if (finger[0].isNaN()) off.value else finger[0]
        finger[0] = Float.NaN
        if (at <= 0f) return
        if ((closing(at) || velocity > flingPx) && canClose()) {
            if (hostSlides) close()
            off.animateTo(height[0].toFloat(), spring(1f, 600f), initialVelocity = velocity.coerceAtLeast(0f))
            if (!hostSlides) close()
            // it stays down while what shows it lets it go (its own slide away runs with this one). Put back at once it
            // was shown again for that slide: it went away twice. Still here a while later (the panel didn't go): it
            // comes back
            kotlinx.coroutines.delay(700)
            off.animateTo(0f, spring(1f, 600f))
        } else off.animateTo(0f, spring(1f, 600f), initialVelocity = velocity)
    }
    val nested = remember {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset {
                // pulled down already: up takes it back before the content scrolls
                if (!touching[0] || source != androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput || available.y >= 0f) return Offset.Zero
                val now = if (finger[0].isNaN()) off.value else finger[0]
                return if (now > 0f) Offset(0f, by(available.y)) else Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): Offset =
                // the content at its top and pulled further down: the panel follows
                if (touching[0] && source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput && available.y > 0f) Offset(0f, by(available.y)) else Offset.Zero
            override suspend fun onPreFling(available: androidx.compose.ui.unit.Velocity): androidx.compose.ui.unit.Velocity {
                if (finger[0].isNaN() && off.value <= 0f) return androidx.compose.ui.unit.Velocity.Zero
                release(available.y)
                return available
            }
        }
    }
    return this
        .onSizeChanged { height[0] = it.height.coerceAtLeast(1) }
        .graphicsLayer { translationY = off.value }
        .pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val ev = awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial)
                    touching[0] = ev.changes.any { it.pressed }
                    // lifted after a pull that no fling ended (content that didn't scroll): it settles here
                    if (!touching[0] && !finger[0].isNaN()) scope.launch { kotlinx.coroutines.delay(32); if (!finger[0].isNaN()) release(0f) }
                }
            }
        }
        .nestedScroll(nested)
        .draggable(rememberDraggableState { dy -> by(dy) }, Orientation.Vertical, onDragStopped = { v -> release(v) })
}
