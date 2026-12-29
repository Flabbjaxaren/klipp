package se.gendut.klipp

import androidx.compose.foundation.selection.toggleable
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.expandHorizontally
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.shrinkHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.horizontalDrag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalTextStyle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.zIndex
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.SpeedRamp
import se.gendut.klipp.engine.standardFps
import se.gendut.klipp.engine.TransitionLooks
import se.gendut.klipp.engine.TransitionType
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign

// The shell around the pages: the top bar with the workspaces, the transport under the picture, the timeline's own row
// of tools, and at the bottom undo/redo next to the dock – the dock holds what can be done with what is selected (or,
// with nothing selected, what can be added), and on the sound and text pages their tabs.

/** A square-ish button of the shell (44 dp): an icon on a container. */
@Composable
internal fun ShellButton(
    icon: ImageVector, desc: String, radius: Dp, bg: Color, modifier: Modifier = Modifier, tint: Color = K.OnSurface,
    /** The long-press help's tag (see [HelpTexts]); null = none. */
    helpTag: String? = null, onClick: () -> Unit,
) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    Box(
        modifier.size(44.dp).pressPop(src, 0.86f).clip(RoundedCornerShape(radius)).background(bg)
            .combinedClickable(interactionSource = src, indication = null, onLongClick = longHelp(desc, HelpTexts.of(helpTag))) { haptics.press(); onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = tint, modifier = Modifier.size(22.dp)) }
}

/** The top bar: the projects, the workspaces and export. */
@Composable
internal fun TopBar(
    pageOf: () -> Float, onPick: (Int) -> Unit, onProjects: () -> Unit, onExport: () -> Unit,
    /** Simple mode: (the project's name, its length and clips) – shown instead of the workspaces, with Save video in words. */
    simple: Pair<String, String>? = null,
) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ShellButton(Ic.Folder, stringResource(R.string.app_projects), 22.dp, K.SurfaceHigh, Modifier.testTag("projects:open"), helpTag = "projects:open", onClick = onProjects)
        if (simple != null) {
            Column(Modifier.weight(1f).padding(horizontal = 12.dp).testTag("simpleTop")) {
                Text(simple.first, color = K.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                Text(simple.second, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1)
            }
            val haptics = rememberHaptics()
            Row(
                Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).background(K.Primary)
                    .clickable(role = Role.Button) { haptics.press(); onExport() }.padding(horizontal = 16.dp).testTag("simple:save"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Ic.Export, null, tint = K.OnPrimary, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.simple_save_video), color = K.OnPrimary, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
            return@Row
        }
        Workspaces(pageOf, Modifier.weight(1f), onPick)
        ShellButton(Ic.Export, stringResource(R.string.app_export), 14.dp, K.SurfaceHighest, Modifier.testTag("export"), helpTag = "export", onClick = onExport)
    }
}

/**
 * The workspaces (edit, color, sound, text) as a connected group: the current one is a pill with its name, the others
 * icons. Where the name doesn't fit beside the other icons (a small phone on its side, large text) the current one is its
 * icon alone, still in the accent – the icons are never pushed out.
 * Dragging sideways along the row steps the workspace: one on each time the finger passes into the next one's
 * place (a quarter of the row each), not following it smoothly; a quick flick that never got that far still steps one.
 */
@Composable
private fun Workspaces(pageOf: () -> Float, modifier: Modifier, onPick: (Int) -> Unit) {
    // read here (not by the caller): during a swipe only this row recomposes, not the whole screen
    val pageNow by rememberUpdatedState(pageOf)
    val current by remember { derivedStateOf { pageNow().roundToInt().coerceIn(0, MODES.lastIndex) } }
    val desc = stringResource(R.string.design_workspaces)
    BoxWithConstraints(modifier.fillMaxHeight()) {
        val itemPx = constraints.maxWidth / MODES.size.toFloat()
        val tabMin = if (maxWidth < 280.dp) 44.dp else 48.dp
        val nameStyle = LocalTextStyle.current.let { it.merge(TextStyle(fontSize = 14.sp, fontWeight = FontWeight.SemiBold, fontFamily = it.fontFamily ?: Type.Plain)) }
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        // what the current one's name can have: the row less the other icons with their gaps, and its own icon and margins
        val nameRoom = with(androidx.compose.ui.platform.LocalDensity.current) {
            constraints.maxWidth - (MODES.size - 1) * (tabMin.roundToPx() + 3.dp.roundToPx()) -
                2 * 12.dp.roundToPx() - 20.dp.roundToPx() - 6.dp.roundToPx() - 4.dp.roundToPx()
        }
        val dragging = Modifier.pointerInput(itemPx) {
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                // tracked from the touch down, so a short flick (mostly within the slop) still has its speed
                val vt = VelocityTracker().apply { addPosition(down.uptimeMillis, down.position) }
                val from = pageNow().roundToInt()
                var at = from
                var p = from.toFloat()
                fun follow(c: PointerInputChange, dx: Float) {
                    c.consume()
                    p += dx / itemPx
                    val step = p.roundToInt().coerceIn(0, MODES.lastIndex)
                    if (step != at) { at = step; onPick(step) }
                }
                // past the slop sideways it is a drag (a tap is left to the button's own click); every move counts for the speed
                var dx = 0f
                var dy = 0f
                while (true) {
                    val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                    if (!c.pressed || c.isConsumed) return@awaitEachGesture
                    vt.addPosition(c.uptimeMillis, c.position)
                    dx += c.positionChange().x
                    dy += c.positionChange().y
                    if (abs(dy) > viewConfiguration.touchSlop && abs(dy) > abs(dx)) return@awaitEachGesture
                    if (abs(dx) > viewConfiguration.touchSlop) { follow(c, dx - sign(dx) * viewConfiguration.touchSlop); break }
                }
                if (!horizontalDrag(down.id) { vt.addPosition(it.uptimeMillis, it.position); follow(it, it.positionChange().x) }) return@awaitEachGesture
                val v = vt.calculateVelocity().x / itemPx
                if (at == from && abs(v) > 1.5f) onPick(from + sign(v).toInt())
            }
        }
        Row(
            Modifier.fillMaxSize().then(dragging).semantics { contentDescription = desc }.testTag("modes"),
            horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            MODES.forEachIndexed { i, nameId ->
                val name = stringResource(nameId)
                val fits = measurer.measure(name, nameStyle, maxLines = 1, softWrap = false).size.width <= nameRoom
                Workspace(name, MODE_ICONS[i], i == current, i == 0, i == MODES.lastIndex, tabMin, nameStyle, fits, "modeTab:$i") { onPick(i) }
            }
        }
    }
}

@Composable
private fun Workspace(
    name: String, icon: ImageVector, selected: Boolean, first: Boolean, last: Boolean, minWidth: Dp, nameStyle: TextStyle,
    /** Whether there is room for the name while it is the current one; without it the icon still says it to a screen reader. */
    nameFits: Boolean, tag: String, onClick: () -> Unit,
) {
    val spec = spring<Dp>(0.6f, 500f)
    val l by animateDpAsState(if (selected || first) 22.dp else 8.dp, spec, label = "l")
    val r by animateDpAsState(if (selected || last) 22.dp else 8.dp, spec, label = "r")
    val bg by animateColorAsState(if (selected) K.Primary else K.SurfaceHigh, label = "bg")
    val fg by animateColorAsState(if (selected) K.OnPrimary else K.OnSurfaceVar, label = "fg")
    val src = remember { MutableInteractionSource() }
    Row(
        Modifier.pressPop(src, 0.9f).height(44.dp).defaultMinSize(minWidth = minWidth)
            .clip(RoundedCornerShape(topStart = l, bottomStart = l, topEnd = r, bottomEnd = r)).background(bg)
            .combinedClickable(interactionSource = src, indication = null, role = Role.Tab, onLongClick = longHelp(name, HelpTexts.of(tag)), onClick = onClick)
            .semantics { this.selected = selected }
            .testTag(tag)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, name, tint = fg, modifier = Modifier.size(20.dp))
        AnimatedVisibility(
            selected && nameFits,
            enter = expandHorizontally(spring(0.8f, 500f)) + fadeIn(),
            exit = shrinkHorizontally(spring(1f, 600f)) + fadeOut(),
        ) {
            Text(name, color = fg, style = nameStyle, maxLines = 1, softWrap = false, modifier = Modifier.padding(start = 6.dp, end = 4.dp))
        }
    }
}

private enum class PlayAction(val icon: androidx.compose.ui.graphics.vector.ImageVector, val label: Int) {
    TIMELINE(Ic.Play, R.string.app_play),
    CAPTION(Ic.PlayCaption, R.string.app_play_caption),
    PAUSE(Ic.Pause, R.string.app_pause),
}

private fun EditorState.playAction() = when {
    playing -> PlayAction.PAUSE
    captionToPlay() != null -> PlayAction.CAPTION
    else -> PlayAction.TIMELINE
}

/**
 * Simple mode's transport: to the start, play / pause, to the end – each with its name under it. The frame steps, edit
 * jumps and timecode confused beginners (the time is over the strip's playhead).
 */
@Composable
private fun SimpleTransport(state: EditorState, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    @Composable
    fun Labelled(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tag: String, primary: Boolean = false, onHold: (() -> Unit)? = null, onClick: () -> Unit) {
        Column(
            Modifier.width(88.dp).clip(RoundedCornerShape(16.dp))
                .combinedClickable(onClickLabel = label, onLongClick = onHold,
                    onLongClickLabel = if (onHold != null) stringResource(R.string.app_play_timeline) else null
                ) { haptics.press(); onClick() }.padding(vertical = 2.dp).testTag(tag),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(if (primary) 64.dp else 44.dp, 40.dp).clip(RoundedCornerShape(20.dp)).background(if (primary) K.Primary else K.SurfaceHigh),
                contentAlignment = Alignment.Center,
            ) { Icon(icon, null, tint = if (primary) K.OnPrimary else K.OnSurface, modifier = Modifier.size(if (primary) 24.dp else 20.dp)) }
            Text(label, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1)
        }
    }
    // (taller with large text: the names were cut off below)
    Row(modifier.fillMaxWidth().heightIn(min = 64.dp).padding(horizontal = 8.dp), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        Labelled(Ic.Prev, stringResource(R.string.simple_go_start), "simple:start") { state.playing = false; state.playhead = 0f }
        Spacer(Modifier.width(12.dp))
        val action = state.playAction()
        Labelled(action.icon, stringResource(action.label), "simple:play", primary = true,
            onHold = if (action == PlayAction.CAPTION) ({ haptics.heavy(); state.transportPlay(wholeTimeline = true) }) else null
        ) { state.transportPlay() }
        Spacer(Modifier.width(12.dp))
        Labelled(Ic.Next, stringResource(R.string.simple_go_end), "simple:end") { state.playing = false; state.playhead = state.projectEnd }
    }
}

/**
 * Under the picture: frame steps on the left, play between the previous and next edit in the middle, the time on the right.
 * [modifier] on the row itself (the editor hides it while a pinned sheet lies over it) – not a box around it: with one,
 * the switch from simple mode with the inspector opening failed in the scroll containers' bring-into-view (SimpleModeTest).
 */
@Composable
internal fun Transport(state: EditorState, modifier: Modifier = Modifier) {
    if (state.simple) { SimpleTransport(state, modifier); return }
    val haptics = rememberHaptics()
    Layout(modifier = modifier.fillMaxWidth().height(56.dp), measurePolicy = TransportRow, content = {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // loop: at the end, playback starts again from the start (the accent while on). The three share the space
            // left of the edit buttons evenly, each at most 44 dp – on a narrow phone they all get smaller, rather than
            // the last one squeezed to a sliver
            val each = Modifier.weight(1f, fill = false).sizeIn(maxWidth = 44.dp, maxHeight = 44.dp)
            RoundIcon(Ic.Loop, stringResource(if (state.loop) R.string.app_loop_off else R.string.app_loop), tint = if (state.loop) K.Primary else K.OnSurfaceVar,
                modifier = each.testTag("loop").semantics { selected = state.loop }, helpTag = "loop") { state.loop = !state.loop }
            RoundIcon(Ic.Prev, stringResource(R.string.app_prev_frame), tint = K.OnSurfaceVar, modifier = each, helpTag = "prevFrame") { state.stepFrame(-1) }
            RoundIcon(Ic.Next, stringResource(R.string.app_next_frame), tint = K.OnSurfaceVar, modifier = each, helpTag = "nextFrame") { state.stepFrame(1) }
        }
        RoundIcon(Ic.PrevEdit, stringResource(R.string.design_prev_edit), modifier = Modifier.size(44.dp), haptic = false, helpTag = "prevEdit") { state.toEdit(-1, haptics) }
        PlayButton(state, Modifier.height(48.dp))
        RoundIcon(Ic.NextEdit, stringResource(R.string.app_next_edit), modifier = Modifier.size(44.dp), haptic = false, helpTag = "nextEdit") { state.toEdit(1, haptics) }
        Box(contentAlignment = Alignment.CenterEnd) { TransportTime(state) }
    })
}

/**
 * [Transport]'s row: the frame steps, previous edit, play, next edit, the time. From 320 dp the steps and the time share
 * what the middle leaves evenly. In less (a small phone on its side: the row is under the picture, about 288 dp) the time
 * keeps the 72 dp it has at 320 – its smallest size needs nearly all of it, and it was cut. The room comes from the
 * margins and the gaps first, then from play (64 down to 48 dp); the steps are as wide as an even share made them.
 * Decided while measuring: the width composes nothing, and the row needs no box around it.
 */
private val TransportRow = androidx.compose.ui.layout.MeasurePolicy { parts, constraints ->
    val w = if (constraints.hasBoundedWidth) constraints.maxWidth else 320.dp.roundToPx()
    val h = constraints.maxHeight
    val loose = androidx.compose.ui.unit.Constraints(maxWidth = w, maxHeight = h)
    var edge = 8.dp.roundToPx()
    var gap = 4.dp.roundToPx()
    var playW = 64.dp.roundToPx()
    val prev = parts[1].measure(loose)
    val next = parts[3].measure(loose)
    val short = 320.dp.roundToPx() - w
    val timeW: Int
    if (short > 0) {
        timeW = 72.dp.roundToPx().coerceAtMost(w)
        val lost = (short + 1) / 2 // what an even share would take from the time
        val air = lost.coerceAtMost(16.dp.roundToPx())
        edge -= air / 4
        gap -= air / 4
        playW -= (lost - air).coerceAtMost(16.dp.roundToPx())
    } else {
        val rest = w - 2 * edge - 2 * gap - prev.width - playW - next.width
        timeW = rest - rest / 2
    }
    val stepsW = (w - 2 * edge - 2 * gap - prev.width - playW - next.width - timeW).coerceAtLeast(0)
    val steps = parts[0].measure(loose.copy(minWidth = stepsW, maxWidth = stepsW))
    val play = parts[2].measure(loose.copy(minWidth = playW, maxWidth = playW))
    val time = parts[4].measure(loose.copy(minWidth = timeW, maxWidth = timeW))
    layout(w, h) {
        var x = edge
        fun put(p: androidx.compose.ui.layout.Placeable, after: Int = 0) {
            p.placeRelative(x, Alignment.CenterVertically.align(p.height, h))
            x += p.width + after
        }
        put(steps); put(prev, gap); put(play, gap); put(next); put(time)
    }
}

/** One frame on ([d] = 1) or back (−1), paused. */
internal fun EditorState.stepFrame(d: Int) {
    playing = false
    playhead = snapFrame(if (d < 0) (playhead - FRAME).coerceAtLeast(0f) else playhead + FRAME)
}

/** To the edit before ([d] = −1) or after (1): where clips start and end, and the markers; a heavy tick at the ends. */
internal fun EditorState.toEdit(d: Int, haptics: Haptics) {
    playing = false
    val edits = clips.flatMap { listOf(it.start, it.end) } + markers
    if (d < 0) {
        val prev = edits.filter { it < playhead - 0.01f }.maxOrNull() ?: 0f
        if (playhead > 0.01f) { haptics.press(); playhead = prev } else haptics.heavy()
    } else {
        val next = edits.filter { it > playhead + 0.01f }.minOrNull()
        if (next != null) { haptics.press(); playhead = next } else haptics.heavy()
    }
}

/** Play and pause (from the start again at the end); round while playing. */
@Composable
internal fun PlayButton(state: EditorState, modifier: Modifier) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val action = state.playAction()
    val caption = action == PlayAction.CAPTION
    val playR by animateDpAsState(if (state.playing) 24.dp else 18.dp, spring(0.45f, 500f), label = "pr")
    Box(
        Modifier.pressPop(src, 0.86f)
            .then(modifier).clip(RoundedCornerShape(playR)).background(K.Primary)
            .testTag("transportPlay")
            .combinedClickable(interactionSource = src, indication = null, role = Role.Button,
                onLongClickLabel = if (caption) stringResource(R.string.app_play_timeline) else null,
                onLongClick = if (caption) ({ haptics.heavy(); state.transportPlay(wholeTimeline = true) })
                    else longHelp(stringResource(R.string.app_play), HelpTexts.of("play"))) {
                haptics.press()
                state.transportPlay()
            },
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            action,
            transitionSpec = { (scaleIn(spring(0.4f, 600f)) + fadeIn()) togetherWith (scaleOut() + fadeOut()) },
            label = "playicon",
        ) { shown ->
            Icon(shown.icon, stringResource(shown.label), tint = K.OnPrimary, modifier = Modifier.size(26.dp))
        }
    }
}

/** The playhead's time and the program's length; a tap = type a time to go to (digits, or +/- to move). */
@Composable
internal fun TransportTime(state: EditorState, modifier: Modifier = Modifier, centered: Boolean = false) {
    val haptics = rememberHaptics()
    var tcOpen by remember { mutableStateOf(false) }
    Box(modifier, contentAlignment = if (centered) Alignment.Center else Alignment.CenterEnd) {
            Column(
                Modifier.clip(RoundedCornerShape(12.dp)).combinedClickable(onLongClick = longHelp(stringResource(R.string.timecode_help_title), HelpTexts.of("timecode"))) { haptics.press(); state.playing = false; tcOpen = true }
                    .padding(horizontal = 4.dp, vertical = 2.dp).testTag("timecode"),
                horizontalAlignment = if (centered) Alignment.CenterHorizontally else Alignment.End,
            ) {
                // (on a narrow phone the numbers shrink to the room they have – never cut. The monospaced face is about
                // a quarter wider than the phone's tabular figures these sizes were first set for, so each size is that
                // much smaller: 14 sp here is as wide as 16–17 was, and the smallest as wide as the smallest was)
                // (with larger text the smallest sizes are as large on the screen as at the ordinary size, not as large
                // as the text setting makes them: else at 2× the numbers couldn't shrink to the room and were cut – in the
                // ordinary row as in Write's. Only what doesn't fit shrinks; with room the numbers keep the user's size)
                val density = androidx.compose.ui.platform.LocalDensity.current
                val large = density.fontScale > 1f
                fun floor(size: Float) = timecodeFloor(size, density)
                val tabular = LocalTextStyle.current.merge(TextStyle(fontFamily = Type.Mono, letterSpacing = 0.sp,
                    lineHeight = if (large) 1.2.em else androidx.compose.ui.unit.TextUnit.Unspecified))
                BasicText(
                    formatTc(state.playhead), color = { K.OnSurface }, maxLines = 1, softWrap = false,
                    style = tabular.merge(TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Medium)),
                    autoSize = TextAutoSize.StepBased(minFontSize = floor(8.5f), maxFontSize = 14.sp, stepSize = 0.5.sp),
                )
                BasicText(
                    stringResource(R.string.design_of_total, formatTc(state.projectEnd)), color = { K.OnSurfaceVar }, maxLines = 1, softWrap = false,
                    style = tabular.merge(TextStyle(fontSize = 11.sp)),
                    autoSize = TextAutoSize.StepBased(minFontSize = floor(6f), maxFontSize = 11.sp, stepSize = 0.5.sp),
                )
            }
        }
    // (a typed time past the end goes to the end)
    if (tcOpen) TimecodeDialog(state.playhead, onDismiss = { tcOpen = false }) { t ->
        tcOpen = false; haptics.confirm(); state.playhead = snapFrame(t.coerceIn(0f, state.projectEnd))
    }
}

/**
 * The least size (sp) the timecode's [size] may shrink to: with larger text as large on the screen as [size] sp at the
 * ordinary text size, never more than [size] sp itself (a text setting below 1× keeps its own).
 */
internal fun timecodeFloor(size: Float, density: androidx.compose.ui.unit.Density): androidx.compose.ui.unit.TextUnit =
    if (density.fontScale > 1f) with(density) { size.dp.toSp() } else size.sp

private fun saySnapping(on: Boolean, toaster: Toaster?) { toaster?.show(Str.t(if (on) R.string.app_snapping_on else R.string.app_snapping_off)) }

/** Snapping on or off over the timeline. */
internal fun toggleSnapping(state: EditorState, toaster: Toaster?) {
    state.magnet = !state.magnet
    saySnapping(state.magnet, toaster)
}

/** Snapping on or off in Write: the timeline's setting too in the advanced mode, Write's alone in simple mode. */
internal fun toggleWriteSnapping(state: EditorState, toaster: Toaster?) {
    state.writeMagnet = !state.writeMagnet
    saySnapping(state.writeMagnet, toaster)
}

/** A toggle in the timeline's row of tools: the accent's container when on. */
@Composable
private fun HeaderToggle(icon: ImageVector, desc: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "tb")
    val rot = remember { Animatable(0f) }
    val scope = rememberCoroutineScope()
    Box(
        Modifier.size(44.dp).clip(RoundedCornerShape(14.dp)).background(bg)
            .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Switch, onLongClick = longHelp(desc, HelpTexts.of(tag))) {
                haptics.press()
                scope.launch { rot.snapTo(-25f); rot.animateTo(0f, Springs.pop()) }
                onClick()
            }
            .semantics { selected = on }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = if (on) K.OnPrimary else K.OnSurfaceVar, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = rot.value }) }
}

/**
 * The edit page: the timeline on its own surface with a row of tools on top (the tool, snapping, linked selection, a
 * marker, and the rest in a menu). The actions for what is selected are in the dock at the bottom of the screen.
 */
@Composable
internal fun EditPage(
    state: EditorState, tool: Tool, setTool: (Tool) -> Unit, toaster: Toaster, tips: Boolean = false,
    /** The transition and edit-point cards and the render chip over the timeline; off while the source monitor is open (the timeline is short then and they covered its ruler). */
    overlays: Boolean = true,
    /** The project's settings (null without a project) and the app's, in the menu. */
    onSettings: (() -> Unit)? = null,
    onAppSettings: () -> Unit = {},
    /** The sequence's transcript, the timeline's other view (null without a project). */
    transcript: (@Composable (Modifier) -> Unit)? = null,
    /** The clip sheet's pull and way: the app's own, where the bar at the bottom goes along the same one. */
    clipPull: PanelPull = remember { PanelPull() },
    clipWay: State<Float> = panelWay(state.inspecting && state.selected != null, clipPull),
) {
    // the cards sit above the dock (portrait); in landscape the dock is elsewhere
    val bar = LocalBarSpace.current
    val barPad = if (bar > 0.dp) bar + 8.dp else 12.dp
    val haptics = rememberHaptics()
    // (simple mode has no transcript view: the button confused – the strip is its only view)
    val placing = state.placementView
    val inTranscript = placing == null && transcript != null && state.editView == EditView.TRANSCRIPT && !state.simple
    // (with the tool row on top nothing lies in the round corners, and nothing is cut off: the loupe over a trimmed edge
    // reaches up over the transport)
    val sheetShape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)
    val rowGoing by remember(state) { androidx.compose.runtime.derivedStateOf { state.sideTransport > 0f } }
    // (for Write in portrait the row goes and comes with the keyboard, see WriteMotion)
    val motion = state.writeMotion
    val rowShown = placing == null && (if (motion.on) !motion.rowAway else !state.typingInPanel)
    // (a text opened right from the timeline: the timeline's own tools leave with the panel's way in – Write's tabs were
    // never there, and the timeline didn't leap up under the panel)
    val direct = motion.directEntry
    LaunchedEffect(direct, motion.entries) { motion.enterRow() }
    val tabsPx = with(androidx.compose.ui.platform.LocalDensity.current) { WRITE_TABS.roundToPx() }
    val toolRow = rowShown && !rowGoing
    // (a new line too: the timeline's tools came for a moment as the keyboard was on its way; leaving asks about it)
    val tabs = !direct && state.captionWriteShown && (state.captionWrite.draft == null || motion.on)
    // Write and the captions sheet are one panel: Write takes over with its edge where the sheet had its own
    val panel = state.captionPanel
    val rising by remember(panel) { derivedStateOf { panel.rising } }
    // (on its way it is over the page's top, also where the keyboard has already taken the tabs away: not cut off there)
    val joining by remember(panel) { derivedStateOf { panel.joining } }
    LaunchedEffect(panel, panel.turns) { if (panel.joined) panel.run() }
    androidx.compose.runtime.DisposableEffect(panel) { onDispose { panel.page = null } }
    Column(Modifier.fillMaxSize().onPlaced { panel.page = it }.panelOver(panel, K.Surface).then(if (toolRow || joining) Modifier else Modifier.clip(sheetShape)).background(K.Surface, sheetShape)) {
      // the row's room: on a narrow phone the tool shows its icon only (its name is in its menu and read out)
      // (typing in a panel over the timeline: the row steps aside, the panel's text field gets its room)
      // (the clip sheet in a portrait project takes the row's place, the picture growing over it: see App.kt)
      // (the tabs can be on their way over the page, or up over the timeline: over both, and not clipped)
      if (rowShown) BoxWithConstraints(Modifier.zIndex(if (tabs) 1f else 0f).stepAside({ motion.rowGone() }) { if (direct) { motion.toolsPx = it; motion.rowPx = tabsPx } else motion.rowPx = it }
          .then(if (direct) Modifier.untouched().clearAndSetSemantics {} else Modifier).fillMaxWidth().then(if (tabs) Modifier else Modifier.collapseBy { state.sideTransport })) {
        val narrow = maxWidth < 400.dp
        // (under the tabs while they are on their way up from a lower sheet: the page's row doesn't go blank)
        if (!tabs || rising) Box(if (tabs) Modifier.fillMaxWidth().height(WRITE_TABS).untouched().clearAndSetSemantics {} else Modifier) {
          if (inTranscript) Row(
            Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // the transcript: back to the timeline, and what this view is (the sequence's – the source's is in the source)
            Row(
                Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                    .clickable { haptics.press(); state.editView = EditView.TIMELINE }.padding(start = 8.dp, end = 12.dp).testTag("view:timeline"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Ic.Back, null, tint = K.OnSurface, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.edit_view_timeline), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
            }
            Text(stringResource(R.string.transcript_view_title), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                modifier = Modifier.weight(1f).padding(start = 6.dp).testTag("view:title"))
            ShellButton(Ic.Gear, stringResource(R.string.app_app_settings), 14.dp, K.SurfaceHigh, Modifier.testTag("appSettings"), tint = K.OnSurfaceVar, helpTag = "appSettings") { onAppSettings() }
        } else Row(
            Modifier.fillMaxWidth().height(52.dp).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(if (narrow && transcript != null) 2.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // the magnetic timeline's trims ripple anyway: its second tool is Position (overwrite, leave gap clips)
            val tools = listOf(
                Tool.SELECT to (stringResource(R.string.app_tool_move) to Ic.Select),
                if (state.magnetic) Tool.POSITION to (stringResource(R.string.magnetic_tool_position) to Ic.Position)
                else Tool.RIPPLE to (stringResource(R.string.app_tool_ripple) to Ic.Ripple),
                Tool.TRIM to (stringResource(R.string.app_tool_trim) to Ic.Trim), Tool.RAZOR to (stringResource(R.string.app_tool_razor) to Ic.Razor),
            )
            LaunchedEffect(state.magnetic, tool, state.simple) { if (tools.none { it.first == tool } || state.simple && tool != Tool.SELECT) setTool(Tool.SELECT) }
            // the tool: one chip with a menu (simple mode: no chip – its strip moves and trims by itself)
            var toolsOpen by remember { mutableStateOf(false) }
            if (!state.simple) Box {
                val (label, icon) = (tools.firstOrNull { it.first == tool } ?: tools.first()).second
                Row(
                    Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                        .combinedClickable(onLongClick = longHelp(stringResource(R.string.design_tool), HelpTexts.of("tool:menu"))) { haptics.press(); toolsOpen = true }.padding(start = 12.dp, end = 8.dp).testTag("tool:menu"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(icon, if (narrow && transcript != null) label else null, tint = K.OnSurface, modifier = Modifier.size(18.dp))
                    if (!(narrow && transcript != null)) {
                        Spacer(Modifier.width(8.dp))
                        Text(label, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Icon(Ic.ChevronDown, stringResource(R.string.design_tool), tint = K.OnSurfaceVar, modifier = Modifier.padding(start = 4.dp).size(16.dp))
                }
                DropdownMenu(expanded = toolsOpen, onDismissRequest = { toolsOpen = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                    for ((t, li) in tools) DropdownMenuItem(
                        text = { Text(li.first, color = if (t == tool) K.PrimarySoft else K.OnSurface, fontWeight = FontWeight.Medium) },
                        leadingIcon = { Icon(li.second, null, tint = if (t == tool) K.PrimarySoft else K.OnSurface, modifier = Modifier.size(20.dp)) },
                        onClick = { toolsOpen = false; haptics.press(); setTool(t) },
                        modifier = Modifier.testTag("tool:${t.name}"),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            // the other view: the sequence's transcript (same picture, playhead and selection)
            if (transcript != null && !state.simple) HeaderToggle(Ic.Transcript, stringResource(R.string.edit_view_transcript), false, "view:transcript") {
                state.playing = false
                state.dockRow = DockRow.NONE
                state.editView = EditView.TRANSCRIPT
            }
            // (simple mode always snaps; linked selection stays on – shown there only if the project has it off, so it can be turned on)
            if (!state.simple) HeaderToggle(Ic.Magnet, stringResource(R.string.app_magnetic_snapping), state.magnet, "mode:magnet") { toggleSnapping(state, toaster) }
            if (!state.simple || !state.linkedSelection) HeaderToggle(Ic.Link, stringResource(R.string.app_linked_selection), state.linkedSelection, "mode:link") {
                val on = !state.linkedSelection
                state.linkedSelection = on
                state.onLinkedSelection?.invoke(on)
                toaster.show(Str.t(if (on) R.string.app_linked_on else R.string.app_linked_off))
            }
            // the marker button: lit while the playhead stands on a marker, and then it takes that marker away
            val onMarker by remember(state) { derivedStateOf { state.markers.firstOrNull { abs(it - state.playhead) < FRAME / 2f } } }
            val markerBg by animateColorAsState(if (onMarker != null) K.Primary else K.SurfaceHigh, label = "mk")
            ShellButton(
                Ic.Marker, stringResource(if (onMarker != null) R.string.app_remove_marker else R.string.app_add_marker), 14.dp, markerBg,
                Modifier.testTag("marker:add"), tint = if (onMarker != null) K.OnPrimary else K.OnSurfaceVar, helpTag = "marker:add",
            ) {
                val at = onMarker
                if (at != null) {
                    val cb = state.onRemoveMarker
                    if (cb != null) cb(at) else state.markers = state.markers - at
                } else {
                    val cb = state.onAddMarker
                    if (cb != null) cb(state.playhead) else state.markers = (state.markers + state.playhead).sorted()
                }
            }
            var modesOpen by remember { mutableStateOf(false) }
            Box {
                ShellButton(Ic.More, stringResource(R.string.design_timeline_modes), 14.dp, K.SurfaceHigh, Modifier.testTag("modes:menu"), tint = K.OnSurfaceVar, helpTag = "modes:menu") { modesOpen = true }
                DropdownMenu(expanded = modesOpen, onDismissRequest = { modesOpen = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                    @Composable fun mode(icon: ImageVector, label: String, on: Boolean, tag: String, flip: () -> Unit) =
                        DropdownMenuItem(
                            text = { Text(label, color = K.OnSurface, fontWeight = FontWeight.Medium) },
                            leadingIcon = { Icon(icon, null, tint = if (on) K.PrimarySoft else K.OnSurfaceVar, modifier = Modifier.size(20.dp)) },
                            trailingIcon = { if (on) Icon(Ic.Check, null, tint = K.Primary, modifier = Modifier.size(18.dp)) },
                            onClick = { haptics.press(); flip() },
                            modifier = Modifier.testTag(tag),
                        )
                    // simple or advanced (the same switch as in Settings → Experimental): the project stays as it is
                    if (state.experimental) mode(Ic.Bolt, stringResource(R.string.simple_mode_menu), state.simple, "mode:simple") {
                        modesOpen = false
                        val on = !state.simple
                        state.switchMode(on)
                        toaster.show(Str.t(if (on) R.string.simple_mode_on else R.string.simple_mode_off))
                    }
                    // the centred playhead: in both modes (in simple mode the strip moves under it)
                    mode(Ic.Center, stringResource(R.string.app_locked_playhead), state.centerPlayhead, "mode:center") { state.centerPlayhead = !state.centerPlayhead }
                    if (!state.simple) {
                    // the magnetic timeline (the same switch as in Settings → Experimental)
                    val ctx = androidx.compose.ui.platform.LocalContext.current
                    if (state.experimental) mode(Ic.Storyline, stringResource(R.string.magnetic_setting), state.magnetic, "mode:magnetic") {
                        val on = !state.magnetic
                        state.magnetic = on
                        AppPrefs.setMagneticTimeline(ctx, on)
                        state.selectedGap = null
                        toaster.show(Str.t(if (on) R.string.magnetic_on else R.string.magnetic_off))
                    }
                    mode(Ic.VolLine, stringResource(R.string.app_volume_lines), state.volLines, "mode:vol") { state.volLines = !state.volLines }
                    }
                    state.onAddAction?.let { add ->
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.design_captions_overview), color = K.OnSurface, fontWeight = FontWeight.Medium) },
                            leadingIcon = { Icon(Ic.Subs, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp)) },
                            onClick = { modesOpen = false; haptics.press(); add(AddAction.CAPTIONS) },
                            modifier = Modifier.testTag("menu:captions"),
                        )
                    }
                    val anyMarkers = state.markers.isNotEmpty() && !state.simple
                    if (anyMarkers || onSettings != null) HorizontalDivider(color = K.OutlineVar, modifier = Modifier.padding(vertical = 4.dp))
                    if (anyMarkers) DropdownMenuItem(
                        text = { Text(stringResource(R.string.app_remove_all_markers), color = K.OnSurface, fontWeight = FontWeight.Medium) },
                        leadingIcon = { Icon(Ic.Marker, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            modesOpen = false; haptics.press()
                            val cb = state.onClearMarkers
                            if (cb != null) cb() else state.markers = emptyList()
                        },
                        modifier = Modifier.testTag("markers:clear"),
                    )
                    if (onSettings != null) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.design_project_settings), color = K.OnSurface, fontWeight = FontWeight.Medium) },
                            leadingIcon = { Icon(Ic.Sliders, null, tint = K.OnSurfaceVar, modifier = Modifier.size(20.dp)) },
                            onClick = { modesOpen = false; haptics.press(); onSettings() },
                            modifier = Modifier.testTag("projectTitle"),
                        )
                    }
                }
            }
            ShellButton(Ic.Gear, stringResource(R.string.app_app_settings), 14.dp, K.SurfaceHigh, Modifier.testTag("appSettings"), tint = K.OnSurfaceVar, helpTag = "appSettings") { onAppSettings() }
          }
        }
        // Keep the five destinations in reach without taking any height from the timeline.
        if (tabs) Box(Modifier.offset { IntOffset(0, panel.tabs().roundToInt()) }.panelHead(panel, K.Surface)) {
            CaptionStyleHead(CaptionsPart.WRITE, { part ->
                if (part != CaptionsPart.WRITE) {
                    if (state.captionWrite.unfinished == null) state.captionWrite.back = part
                    closeCaptionWrite(state)
                }
            }, null)
        }
      }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            // (behind Write the timeline isn't laid out anew for every frame of the keyboard's way)
            val behindHeld = remember { IntArray(1) }
            val behind = if (motion.on && placing == null) Modifier.writeSettled(motion, behindHeld) { true } else Modifier
            // (the transcript ends above the dock: none of its words or buttons lie under the floating bar)
            if (inTranscript) {
                RemovalsAtOnce(state)
                transcript!!(Modifier.fillMaxSize().padding(bottom = bar))
            }
            // simple mode: the film as one strip of clips (SimpleStrip.kt) – the same clips, edits and undo steps
            else if (state.simple && placing == null) SimpleStrip(state, behind.fillMaxSize().padding(bottom = bar))
            else Timeline(state, tool, behind.fillMaxSize().padding(bottom = placing?.bottom ?: 0.dp), placing?.placement)
            // (simple mode's strip has no render chip: it lay over its Advanced button and the playhead time)
            if (placing == null && overlays && !inTranscript) {
                // (the chip first: a card that reaches up to it lies over it, not under)
                // (the selected clips' stretch: the chip can render just that)
                if (!state.simple) {
                    val sel = (state.multi + listOfNotNull(state.selected)).let { ids -> state.clips.filter { it.id in ids } }
                    // (in the ruler's row, at its right end: under the ruler it floated over the top track – a caption's or a
                    // title's edge there could not be taken hold of without scrolling it out from under the chip; the ruler
                    // has nothing of its own to take hold of, and the time under the chip is reached by scrolling)
                    RenderChip(Modifier.align(Alignment.TopEnd).padding(top = 2.dp, end = 6.dp),
                        selection = if (sel.isEmpty()) null else sel.minOf { it.start }.toDouble()..sel.maxOf { it.end }.toDouble())
                }
                // (in simple mode too: the strip's marks on the edit points select a transition or an edit point)
                TransitionCard(state, Modifier.align(Alignment.BottomCenter).padding(bottom = barPad, start = 12.dp, end = 12.dp))
                CutBar(state, Modifier.align(Alignment.BottomCenter).padding(bottom = barPad, start = 12.dp, end = 12.dp))
            }
            // first-run tips about the gestures, only when nothing is selected
            val nothingSelected = state.selected == null && !state.groupSelected && state.selectedTransition == null && state.selectedCut == null && state.selectedCaption == null && !state.captionWriteShown
            // (two video clips that meet without a transition: the tip about the + on the edit point comes first)
            val bareCut by remember(state) { androidx.compose.runtime.derivedStateOf { state.hasBareVideoCut() } }
            val cutReady = tips && bareCut
            TipCard(placing == null && tips && nothingSelected && state.clips.isNotEmpty(), Modifier.align(Alignment.BottomCenter).padding(bottom = barPad, start = 12.dp, end = 12.dp), simple = state.simple, cutReady = cutReady)
            // Properties slide up over the timeline; the picture above stays visible
            // (on one move with the picture, the transport and the bar at the bottom, also closed halfway up)
            PanelSlide(state.inspecting && state.selected != null, Modifier.fillMaxSize(), pull = clipPull, way = clipWay, fade = true) {
                // (the sheet takes the touches on its empty parts too: the timeline lies under it; pulled down it
                // closes, as Done – all of it follows the finger, its ground too)
                val haptics = rememberHaptics()
                Box(Modifier.fillMaxSize().pullDownToClose(pull = clipPull) { haptics.tick(); state.inspecting = false }
                    .background(K.Surface).clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).pointerInput(Unit) {}
                    // (the grip over the page is higher with the sheet: the page's foot is out of sight then, the sheet's isn't)
                    .then(if (LocalMonitorDivider.current) Modifier.background(K.Bg).aboveGripFoot() else Modifier)) {
                    PropertiesPanel(state) { state.inspecting = false }
                }
            }
            // Write: header, field, background and caption lane travel together. The original timeline stays visible above
            // the incoming edge, never through the sheet.
            val write = state.captionWrite
            // (hidden but still open for a moment, as the project is read anew, it stays where it is)
            val wasUp = remember { BooleanArray(1) }
            val writeUp = state.captionWriteShown || wasUp[0] && write.open && !write.slides && state.selected == null
            wasUp[0] = writeUp
            // (on the picture's own curve, also turned around halfway: the two are one move)
            val writeWay = panelWay(writeUp, when {
                // (from the captions sheet: there at once, its edge going on from the sheet's)
                writeUp -> if (panel.joined) androidx.compose.animation.core.snap() else writeMove()
                // (Done and Back: the same way down. To another panel, a clip or another project: gone at once)
                write.pulled -> writePulledMove()
                write.lowered -> writeMove()
                else -> androidx.compose.animation.core.snap()
            })
            val writeThere by remember(writeWay) { derivedStateOf { writeWay.value > 0f } }
            // (gone at once it is gone with this very frame: nothing left over the timeline takes its touches)
            if (writeUp || writeThere && write.slides) {
                // (how far down it goes is settled once, as it begins: the page's height changes on every frame with the picture's)
                val fall = remember { PanelFall() }
                Box(
                    // (right under its tabs while they are on their way, up or down: placed, never measured anew)
                    Modifier.panelFoot(panel, K.Bg).offset { IntOffset(0, panel.tabs().roundToInt()) }.fillMaxSize().layout { m, c ->
                        val p = m.measure(c)
                        layout(p.width, p.height) {
                            val now = if (writeUp && panel.joined) 1f else writeWay.value
                            p.placeWithLayer(0, fall.at(writeUp, now, p.height) { motion.fall(p.height) }.roundToInt())
                        }
                    },
                ) { androidx.compose.runtime.key(write.round) {
                    // (the dock comes back when this is gone, whatever took it away)
                    androidx.compose.runtime.DisposableEffect(write) { write.panels++; onDispose { write.panels-- } }
                    val haptics = rememberHaptics()
                    val held = remember { IntArray(1) }
                    // (pulled down it closes as Back does; with a line not saved it goes back up – Cancel, Next and Done are there)
                    // (all the way down is made above, from where the finger let go: one move, the picture's too)
                    Box(Modifier.fillMaxSize().pullDownToClose(canClose = { state.captionWriteShown && state.captionWrite.canPullDown(state.captionDraft) }, handOver = { fall.pulled = it }) {
                        haptics.tick(); state.captionWrite.pulled = true; closeCaptionWrite(state)
                    }.background(K.Surface).clip(RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp)).background(K.Bg).pointerInput(Unit) {}) {
                        Box(Modifier.turning(panel).writeSettled(motion, held) { state.captionWriteShown }) { CaptionInspector(state) }
                        // (on its way out nothing in it is pressed; the timeline it has left already is)
                        if (state.captionWriteLeaving) Box(Modifier.matchParentSize().untouched())
                    }
                } }
            }
        }
    }
}

/**
 * The height at the bottom of a page that the floating bar (undo/redo and the dock) lies over; 0 where the bar is
 * elsewhere (landscape) or the page is shown on its own. What a page must keep clear of the bar ends this far up.
 */
val LocalBarSpace = compositionLocalOf { 0.dp }

/**
 * Undo and redo at the bottom (within the thumb's reach), next to the dock. The pill is narrow (72 dp) so the dock has
 * the width for six actions on a narrow phone; each half is pressed over the pill's whole height. [inPanel]: on the
 * color page, beside the tools' rail in the tool's own panel – one low, wide pill, as tall as the tool's main control
 * beside it. [way]: how far (0..1) it has come from the one to the other; its whole shape follows from that, and what makes
 * room for it beside the rail goes along the same way (see App).
 */
@Composable
internal fun UndoRedo(state: EditorState, undo: () -> Unit, redo: () -> Unit, inPanel: Boolean = false, way: State<Float> = panelWay(inPanel)) {
    val f = way.value.coerceIn(0f, 1f)
    val h = lerp(72.dp, 52.dp, f)
    val half = lerp(36.dp, 50.dp, f)
    val gap = lerp(2.dp, 0.dp, f)
    val joint = lerp(8.dp, 0.dp, f)
    val lift = lerp(10.dp, 0.dp, f)
    val fill = lerp(K.SurfaceHighest, K.SurfaceHigh, f)
    val ground = lerp(K.Bg, K.SurfaceHigh, f)
    // two halves joined into one pill: each its own surface, a thin gap between them (none in the panel: one surface)
    Row(
        // (the gap between the halves is the page's ground, not a hole: the pill lies over a panel's content)
        Modifier.height(h).shadow(lift, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)).background(ground).testTag("undoRedo"),
        horizontalArrangement = Arrangement.spacedBy(gap), verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.clip(RoundedCornerShape(topStart = 28.dp, bottomStart = 28.dp, topEnd = joint, bottomEnd = joint)).background(fill)) {
            RoundIcon(Ic.Undo, stringResource(R.string.app_undo), enabled = state.canUndo, modifier = Modifier.size(half, h).testTag("undo"), haptic = false, helpTag = "undo", onClick = undo)
        }
        Box(Modifier.clip(RoundedCornerShape(topStart = joint, bottomStart = joint, topEnd = 28.dp, bottomEnd = 28.dp)).background(fill)) {
            RoundIcon(Ic.Redo, stringResource(R.string.app_redo), enabled = state.redoCount > 0, modifier = Modifier.size(half, h).testTag("redo"), haptic = false, helpTag = "redo", onClick = redo)
        }
    }
}

/**
 * One thing the dock offers. [primary] = an "on" state (the tab that is open, a label that is set): the accent's
 * container behind the icon. Nothing is marked only for being the main action. [strong] = the long press's
 * heavier feel (delete); every other press gives the key click. [desc] = the whole name, where the label is a short
 * form of it (for a screen reader).
 */
internal class DockItem(
    val icon: ImageVector, val label: String, val tag: String? = null, val primary: Boolean = false,
    val tint: Color? = null, val marked: Boolean = false, val strong: Boolean = false, val desc: String? = null,
    /** Choices in a menu that a press opens over the item, in place of an action of its own. */
    val menu: List<DockChoice>? = null,
    val onClick: () -> Unit = {},
)

/** A choice in a dock item's menu ([DockItem.menu]); one that can't be made now is shown dimmed. */
internal class DockChoice(val label: String, val tag: String, val enabled: Boolean = true, val onClick: () -> Unit)

/**
 * The smallest a dock name shrinks to on one line before it breaks onto two. (8, not the 8.5 it was in the phone's own
 * face: a few names are some percent wider in the interface's, and they stay on the one line they were on.)
 */
private val ONE_LINE_MIN = 8.sp

@Composable
internal fun DockAction(item: DockItem, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (item.primary) K.Primary else K.Primary.copy(alpha = 0f), label = "db")
    val fg = item.tint ?: if (item.primary) K.OnPrimary else K.OnSurface
    var menuOpen by remember(item.tag) { mutableStateOf(false) }
    Column(
        modifier.height(64.dp).pressPop(src, 0.88f)
            .then(if (item.tag != null) Modifier.testTag(item.tag) else Modifier)
            .semantics { selected = item.primary; item.desc?.let { contentDescription = it } }
            // a long press: what it does (its help text, else its description) – never the action itself: a finger held on
            // Delete to learn what it is deleted the caption as it lifted
            .combinedClickable(interactionSource = src, indication = null, onLongClick = longHelp(item.label, HelpTexts.of(item.tag) ?: item.desc) ?: {}) {
                if (item.strong) haptics.heavy() else haptics.press()
                if (item.menu != null) menuOpen = true else item.onClick()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        // the "on" state is a pill around the icon only (as in a navigation bar): it stays clear of the dock's edges
        Box(
            Modifier.padding(horizontal = 3.dp).widthIn(max = 52.dp).fillMaxWidth().height(30.dp).clip(RoundedCornerShape(15.dp)).background(bg),
            contentAlignment = Alignment.Center,
        ) {
            Box {
                Icon(item.icon, null, tint = fg, modifier = Modifier.size(22.dp))
                if (item.marked) Box(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-2).dp).size(7.dp).clip(CircleShape).background(if (item.primary) K.OnPrimary else K.Primary))
            }
        }
        Spacer(Modifier.height(3.dp))
        // a long name shrinks to its place on one line; only when it doesn't fit even a little smaller (large text on a
        // narrow phone) does it break onto a second line, where its name has a soft hyphen (Under-/texter) – never cut
        val style = IconLabel.merge(TextStyle(
            fontSize = 11.sp, fontWeight = if (item.primary) FontWeight.Bold else FontWeight.SemiBold, textAlign = TextAlign.Center,
            fontFamily = Type.Plain,
            hyphens = androidx.compose.ui.text.style.Hyphens.Auto, lineHeight = 1.05.em,
        ))
        androidx.compose.foundation.layout.BoxWithConstraints(Modifier.padding(horizontal = 1.dp), contentAlignment = Alignment.Center) {
            val measurer = androidx.compose.ui.text.rememberTextMeasurer()
            val room = constraints.maxWidth
            val oneLine = remember(item.label, room, style) {
                measurer.measure(item.label, style.copy(fontSize = ONE_LINE_MIN), maxLines = 1, softWrap = false).size.width <= room
            }
            BasicText(
                item.label, color = { item.tint ?: K.OnSurface }, maxLines = if (oneLine) 1 else 2, softWrap = !oneLine, style = style,
                autoSize = TextAutoSize.StepBased(minFontSize = if (oneLine) ONE_LINE_MIN else 7.sp, maxFontSize = 11.sp, stepSize = 0.5.sp),
            )
        }
        item.menu?.let { choices ->
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                for (c in choices) DropdownMenuItem(
                    text = { Text(c.label, color = if (c.enabled) K.OnSurface else K.Outline, fontWeight = FontWeight.Medium) },
                    enabled = c.enabled, onClick = { menuOpen = false; haptics.confirm(); c.onClick() },
                    modifier = Modifier.testTag(c.tag),
                )
            }
        }
    }
}

/**
 * Copy and paste for the clips [ids] (the selected clip, or the selected group), as one dock item with its choices:
 * Copy; Paste attributes (the copied clip's settings onto these – [askAttributes] opens the choice of which); Paste and
 * Paste insert at the playhead; [toSource] = the clip opened in the source monitor with its in and out. The pastes are
 * dimmed while nothing is copied. Null where the timeline has no copy and paste (no engine; the magnetic timeline,
 * whose clips are placed by its own rules).
 */
@Composable
internal fun clipboardItem(state: EditorState, ids: () -> Collection<Long>, askAttributes: () -> Unit, toSource: (() -> Unit)? = null): DockItem? {
    if (state.onCopyClips == null || state.magnetic) return null
    val has = state.clipboard != null
    return DockItem(Ic.Copy, stringResource(R.string.clipboard_copy), "ctx:copy", desc = stringResource(R.string.clipboard_copy_desc), menu = listOfNotNull(
        DockChoice(stringResource(R.string.clipboard_copy), "copy:copy") { state.copyClips(ids()) },
        DockChoice(stringResource(R.string.clipboard_attributes), "copy:attributes", has) { askAttributes() },
        DockChoice(stringResource(R.string.clipboard_paste_over), "copy:paste", has) { state.pasteClips(false) },
        DockChoice(stringResource(R.string.clipboard_paste_insert), "copy:insert", has) { state.pasteClips(true) },
        toSource?.let { DockChoice(stringResource(R.string.app_copy), "copy:source") { it() } },
    ))
}

/**
 * Paste attributes: which of the copied clip's settings go onto the clips [ids]. What the clipboard can't give (no
 * picture copied, no sound) isn't shown; everything shown starts ticked.
 */
@Composable
internal fun PasteAttributesDialog(state: EditorState, ids: Collection<Long>, onDismiss: () -> Unit) {
    val offers = state.clipboard?.offers ?: run { onDismiss(); return }
    var what by remember { mutableStateOf(offers) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.clipboard_attr_title)) },
        text = {
            Column {
                Text(stringResource(R.string.clipboard_attr_hint), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(bottom = 6.dp))
                @Composable fun row(label: Int, tag: String, on: Boolean, set: (Boolean) -> Unit) {
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).toggleable(on, role = Role.Checkbox, onValueChange = set).padding(vertical = 4.dp).testTag(tag),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        androidx.compose.material3.Checkbox(on, null, colors = androidx.compose.material3.CheckboxDefaults.colors(checkedColor = K.Primary, checkmarkColor = K.OnPrimary, uncheckedColor = K.Outline))
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(label), color = K.OnSurface, fontSize = 15.sp)
                    }
                }
                if (offers.motion) row(R.string.clipboard_attr_motion, "attr:motion", what.motion) { what = what.copy(motion = it) }
                if (offers.opacity) row(R.string.clipboard_attr_opacity, "attr:opacity", what.opacity) { what = what.copy(opacity = it) }
                if (offers.color) row(R.string.clipboard_attr_color, "attr:color", what.color) { what = what.copy(color = it) }
                if (offers.picture) row(R.string.clipboard_attr_picture, "attr:picture", what.picture) { what = what.copy(picture = it) }
                if (offers.volume) row(R.string.clipboard_attr_volume, "attr:volume", what.volume) { what = what.copy(volume = it) }
                if (offers.soundFx) row(R.string.clipboard_attr_soundfx, "attr:soundfx", what.soundFx) { what = what.copy(soundFx = it) }
                // a message (an action refused, an error) shows in the dialog, not behind it
                MessageHost(inline = true)
            }
        },
        confirmButton = {
            FlatTextButton(onClick = { onDismiss(); state.pasteAttributes(ids, what) }, enabled = what.any, modifier = Modifier.testTag("attr:paste")) { Text(stringResource(R.string.clipboard_paste)) }
        },
        dismissButton = { FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.app_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * A row of the dock: at most six actions, which share the width – the dock never scrolls. (Six get less air around
 * them, so each stays wide enough to press on a narrow phone.)
 */
@Composable
internal fun DockItems(items: List<DockItem>, modifier: Modifier = Modifier) {
    val tight = items.size > 5
    Row(
        modifier.fillMaxSize().padding(horizontal = if (tight) 6.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(if (tight) 2.dp else 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        for (item in items) DockAction(item, Modifier.weight(1f))
    }
}

/**
 * A row of the dock with other things than actions (the steps of a value, the labels): Back stays where it is and the
 * rest scrolls sideways beside it, fading at the edge it continues past.
 */
@Composable
private fun DockScroll(onBack: () -> Unit, content: @Composable RowScope.() -> Unit) {
    val scroll = rememberScrollState()
    Row(Modifier.fillMaxSize().padding(start = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        RoundIcon(Ic.Back, stringResource(R.string.app_back), modifier = Modifier.size(44.dp, 56.dp), helpTag = "dock:back") { onBack() }
        Row(
            Modifier.weight(1f).fillMaxHeight().sideScroll(scroll).padding(start = 2.dp, end = 8.dp),
            verticalAlignment = Alignment.CenterVertically, content = content,
        )
    }
}

/** A step of a value in the dock (a speed, a level, a length). [tight] = the steps share a row's width: less air beside the text. */
@Composable
private fun DockStep(label: String, on: Boolean, tag: String? = null, modifier: Modifier = Modifier, tight: Boolean = false, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Box(
        modifier.padding(horizontal = 2.dp).height(44.dp).clip(RoundedCornerShape(if (on) 22.dp else 12.dp))
            .background(if (on) K.Primary else K.SurfaceHigh)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { haptics.press(); onClick() }
            .padding(horizontal = if (tight) 4.dp else 12.dp)
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false) }
}

private enum class DockKind { NONE, ADD, CLIP, MULTI, CAPTION, TRANSITION, AUDIO, GAP, COLOR }

/**
 * The dock: on the edit page the actions for what is selected (a clip, several, a caption, a transition) or, with
 * nothing selected, the things to add; on the sound page its tabs. Hidden on the color page (its tools are
 * in the page) and while a sheet is open over the timeline.
 *
 * [withRow]: for the clip's sheet the whole row it lies in goes away (portrait). It then stays as it was and goes with the
 * row, as undo and redo do, and nothing in it is pressed on the way.
 */
@Composable
internal fun Dock(state: EditorState, pageOf: () -> Float, audioTabs: List<ToolTab>, modifier: Modifier = Modifier, colorDock: ColorDock? = null, withRow: Boolean = false) {
    val pageNow by rememberUpdatedState(pageOf)
    val page by remember { derivedStateOf { pageNow().roundToInt() } }
    // (not from Write, which it would come up over)
    val leaving = withRow && page == 0 && state.inspecting && state.selected != null && !state.captionWriteInTheWay
    val held = remember { arrayOfNulls<DockKind>(1) }
    val kind = held[0]?.takeIf { leaving } ?: when {
        // the color page: the selected tool's main control (a slider, the dropper, tracking), where it has one
        page == 1 -> if (colorDock?.content != null) DockKind.COLOR else DockKind.NONE
        page == 2 -> DockKind.AUDIO
        state.inspecting && state.selected != null -> DockKind.NONE
        state.captionWriteInTheWay -> DockKind.NONE
        state.selected != null -> DockKind.CLIP
        state.groupSelected -> DockKind.MULTI
        state.selectedCaption != null && state.props != null && state.captions.any { it.id == state.selectedCaption } -> DockKind.CAPTION
        state.selectedTransition != null && state.props != null && state.transitions.any { it.id == state.selectedTransition } -> DockKind.TRANSITION
        state.selectedGap != null && state.magnetic -> DockKind.GAP
        state.onAddAction != null -> DockKind.ADD
        else -> DockKind.NONE
    }
    held[0] = kind
    // a row of steps belongs to what was selected: another kind of dock starts without it
    LaunchedEffect(kind) { state.dockRow = DockRow.NONE }
    // (and so does the dock when it comes back with its row)
    androidx.compose.runtime.DisposableEffect(state) { onDispose { state.dockRow = DockRow.NONE } }
    // (to Write at once: the dock faded away over Write's own timeline. Back it fades in, when Write is out of sight)
    val cut = kind == DockKind.NONE && state.captionWriteShown
    AnimatedContent(
        kind, modifier.then(if (leaving) Modifier.untouched().clearAndSetSemantics {} else Modifier),
        transitionSpec = {
            if (cut) EnterTransition.None togetherWith ExitTransition.None
            else (fadeIn() + scaleIn(spring(0.6f, 500f), initialScale = 0.94f)) togetherWith fadeOut()
        },
        label = "dock",
    ) { k ->
        // (cut: a dock still fading in as Write is opened again would go on doing so over it)
        if (k == DockKind.NONE || cut) Spacer(Modifier.fillMaxWidth().height(72.dp))
        // (no dock surface: the control lies on the page's own ground, as the tool's other controls do)
        else if (k == DockKind.COLOR) colorDock?.let { ColorDockContent(it) } ?: Spacer(Modifier.fillMaxWidth().height(72.dp))
        else Box(
            Modifier.fillMaxWidth().height(72.dp).shadow(10.dp, RoundedCornerShape(28.dp)).clip(RoundedCornerShape(28.dp)).background(K.SurfaceHighest).testTag("dock"),
            contentAlignment = Alignment.Center,
        ) {
            when (k) {
                DockKind.ADD -> AddDock(state)
                DockKind.CLIP -> ClipDock(state)
                DockKind.MULTI -> MultiDock(state)
                DockKind.CAPTION -> CaptionDock(state)
                DockKind.TRANSITION -> TransitionDock(state)
                DockKind.GAP -> GapDock(state)
                DockKind.AUDIO -> DockItems(audioTabs.mapIndexed { i, t ->
                    DockItem(t.icon, t.label, t.tag, primary = i == state.audioTab.coerceIn(0, audioTabs.lastIndex), marked = t.marked) { state.audioTab = i }
                })
                DockKind.NONE, DockKind.COLOR -> {}
            }
        }
    }
}

/**
 * Nothing selected: add media, sound, a title, captions or a voice-over. Each opens its own sheet over the edit page
 * (the timeline stays where it is), and what is made lands on the timeline at the playhead.
 */
@Composable
private fun AddDock(state: EditorState) {
    val add = state.onAddAction ?: return
    // simple mode: the mockup's five – add clips, music, text (titles and captions), filter, format
    if (state.simple) {
        DockItems(
            listOf(
                DockItem(Ic.Media, stringResource(R.string.simple_add), "add:media") { add(AddAction.MEDIA) },
                DockItem(Ic.Note, stringResource(R.string.simple_sounds), "add:sound", desc = stringResource(R.string.sfx_title)) { add(AddAction.SOUND) },
                DockItem(Ic.Text, stringResource(R.string.simple_text), "add:title") { add(AddAction.TITLE) },
                DockItem(Ic.Wheels, stringResource(R.string.simple_filter), "add:filter") { add(AddAction.FILTER) },
                DockItem(Ic.Crop, stringResource(R.string.simple_format), "add:format") { add(AddAction.FORMAT) },
            ),
            Modifier.testTag("addBar"),
        )
        return
    }
    // what was copied can be pasted at the playhead: over what lies there, or pushed in (not on the magnetic timeline)
    val paste = if (state.clipboard != null && state.onPasteClips != null && !state.magnetic) DockItem(Ic.Paste, stringResource(R.string.clipboard_paste), "add:paste", menu = listOf(
        DockChoice(stringResource(R.string.clipboard_paste_over), "paste:over") { state.pasteClips(false) },
        DockChoice(stringResource(R.string.clipboard_paste_insert), "paste:insert") { state.pasteClips(true) },
    )) else null
    DockItems(
        listOfNotNull(
            paste,
            DockItem(Ic.Media, stringResource(R.string.design_add_media), "add:media") { add(AddAction.MEDIA) },
            // (a short name on the button; the sheet and the read-out name say what it is: the sound library)
            DockItem(Ic.Note, stringResource(R.string.design_add_sound), "add:sound", desc = stringResource(R.string.sfx_title)) { add(AddAction.SOUND) },
            DockItem(Ic.Text, stringResource(R.string.design_add_title), "add:title") { add(AddAction.TITLE) },
            DockItem(Ic.Subs, stringResource(R.string.design_add_captions), "add:captions") { add(AddAction.CAPTIONS) },
            // (the action on the button, what it makes read out: a voice-over)
            DockItem(Ic.Mic, stringResource(R.string.design_add_voice), "add:voice", desc = stringResource(R.string.panels_voice_over)) { add(AddAction.VOICE) },
        ),
        Modifier.testTag("addBar"),
    )
}

/** A selected clip: the actions follow what it is (video, sound or a title); some open a row of steps or the rest behind More. */
@Composable
private fun ClipDock(state: EditorState) {
    val haptics = rememberHaptics()
    // the row of steps lives in the editor state: back closes it before anything else (see Back.kt)
    fun row(r: DockRow) { state.dockRow = r }
    LaunchedEffect(state.selected) { state.dockRow = DockRow.NONE }
    val sel = state.clips.firstOrNull { it.id == state.selected }
    val isSound = sel?.kind == ClipKind.AUDIO || sel?.kind == ClipKind.MUSIC
    val isTitle = sel?.kind == ClipKind.TITLE
    val back = stringResource(R.string.app_back)
    // copy and paste: one item with its choices (the clip, or its whole compound clip); Open in Source is one of them
    var askAttributes by remember { mutableStateOf(false) }
    val copyIds = { state.selected?.let { state.withPartners(listOf(it)) }.orEmpty() }
    if (askAttributes) PasteAttributesDialog(state, copyIds()) { askAttributes = false }
    val copyItem = clipboardItem(state, copyIds, { askAttributes = true },
        toSource = state.onCopyToSource?.takeIf { !isTitle }?.let { copy -> { state.selected?.let { copy(it) }; Unit } })
    // the label and on/off: behind More, or in the row itself where there is room (a title)
    val labelItem = DockItem(Ic.Tag, stringResource(R.string.app_label), "ctx:label", primary = sel?.label != null) { row(DockRow.LABEL) }
    val powerItem = DockItem(Ic.Power, stringResource(if (sel?.enabled == false) R.string.app_enable else R.string.app_disable), "ctx:power") {
        state.selected?.let { state.toggleEnabled(listOf(it)) }
    }
    // simple mode: what was made for the clip in advanced mode (badges) – one opens its choices, several a row of them
    val simple = state.simple
    val gsNow = LocalGradeState.current
    val badges = if (simple && sel != null) state.badgesOf(sel, gsNow) else emptyList()
    var badgeOpen by remember(state.selected) { mutableStateOf<Badge?>(null) }
    badgeOpen?.let { b -> sel?.let { c -> ClipBadgeDialog(state, gsNow, c.id, b) { badgeOpen = null } } }
    val badgeItem = if (badges.isEmpty()) null else DockItem(Ic.Sliders, stringResource(R.string.simple_dock_advanced), "ctx:badges", marked = true,
        desc = stringResource(R.string.simple_dock_advanced_desc)) { if (badges.size == 1) badgeOpen = badges[0] else row(DockRow.BADGES) }
    AnimatedContent(
        state.dockRow,
        transitionSpec = { (fadeIn() + scaleIn(spring(0.6f, 500f), initialScale = 0.94f)) togetherWith fadeOut() }, label = "ctx",
    ) { r ->
        if (r == DockRow.SPEED) DockScroll(onBack = { row(DockRow.NONE) }) {
            val cur = sel?.speed ?: 1f
            val steps = listOf(25, 50, 100, 150, 200, 400)
            for (p in steps) {
                // (the speed the clip has is never out of sight)
                val on = abs(cur * 100 - p) < 0.5f
                DockStep("$p%", on, modifier = Modifier.inViewWhen(on)) { state.selected?.let { state.setSpeed(it, p) } }
            }
            // slow motion: a high-frame-rate clip at the project's rate, every source frame used once (120 → 24 fps = 20 %:
            // 5× slower, no frame repeated or dropped); exact when 100 × project / clip rate is whole, "≈" otherwise. The
            // clip's measured rate is taken as the standard rate it was shot at (a variable 119.6 is 120)
            val clipFps = sel?.takeIf { it.kind == ClipKind.VIDEO && it.item > 0 }
                ?.let { MediaProbe.frameRate(state.uriOfItem?.invoke(it.item), 0.0) }?.takeIf { it > 0.0 }?.let(::standardFps) ?: 0.0
            val proj = projectFps
            var conformOn = false
            if (clipFps > proj * 1.01 && proj >= 1.0) {
                val pc = Math.round(100.0 * proj / clipFps).toInt().coerceAtLeast(1)
                val exact = abs(100.0 * proj / clipFps - pc) < 0.01
                val on = abs(cur * 100 - pc) < 0.5f
                conformOn = on
                fun fps(f: Double) = if (abs(f - Math.round(f)) < 0.01) Math.round(f).toString() else "%.2f".format(f)
                DockStep(stringResource(R.string.app_conform, fps(clipFps), fps(proj)) + if (exact) "" else " ≈", on, "speed:conform",
                    modifier = Modifier.inViewWhen(on)) { state.selected?.let { state.setSpeed(it, pc) } }
            }
            // any speed, or the length the clip is to have (advanced mode): the steps are six speeds – a shot that must fill
            // four seconds, or play at 80 %, had no way. A speed that is none of the steps shows here, lit
            if (!simple && sel != null) {
                var ask by remember { mutableStateOf(false) }
                val own = !SpeedFit.isStep(cur * 100.0, steps) && !conformOn
                DockStep(if (own) SpeedFit.text(cur * 100.0) + "%" else stringResource(R.string.speed_custom), own, "speed:custom", modifier = Modifier.inViewWhen(own)) { ask = true }
                if (ask) SpeedDialog(sel.length, cur, onDismiss = { ask = false },
                    onSpeed = { p -> ask = false; state.setSpeed(sel.id, p) }, onLength = { s -> ask = false; state.fitLength(sel.id, s) })
            }
            // ramp: the speed changes smoothly along the clip (advanced mode: simple mode has the steps)
            if (!simple) state.onSpeedRamp?.let { ramp ->
                var open by remember { mutableStateOf(false) }
                Box {
                    DockStep(stringResource(R.string.app_ramp), false, "speed:ramp") { open = true }
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                        for (r in SpeedRamp.entries) {
                            DropdownMenuItem(
                                text = { Text(r.label, color = K.OnSurface, fontWeight = FontWeight.Medium) },
                                onClick = { open = false; state.selected?.let { haptics.confirm(); ramp(it, r); row(DockRow.NONE) } },
                                modifier = Modifier.testTag("ramp:${r.name}"),
                            )
                        }
                    }
                }
            }
        } else if (r == DockRow.VOLUME) Row(Modifier.fillMaxSize().padding(start = 4.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // the clip's level, set freely: heard while dragging, saved on release (keyframes are in the clip's sheet).
            // The slider lies in a well of the page's surface: its track has the dock's own color
            RoundIcon(Ic.Back, back, modifier = Modifier.size(44.dp, 56.dp), helpTag = "dock:back") { row(DockRow.NONE) }
            // (a video clip's sound is in its linked sound clips: the slider shows the first one's level and sets them all)
            val targets = state.selected?.let { state.levelTargets(it) }.orEmpty()
            val p = targets.firstOrNull()?.let { id -> state.props?.props(id) }
            if (p != null) Box(Modifier.weight(1f).height(64.dp).clip(RoundedCornerShape(24.dp)).background(K.Surface).padding(top = 2.dp).testTag("dockVolume")) {
                val scope = rememberCoroutineScope()
                CompositionLocalProvider(LocalSliderInset provides 14.dp) {
                    // (an animated level: the slider sets the keyframe at the playhead, not one level for the clip – said;
                    // simple mode has no keyframes: the slider is off there, and says why)
                    val keyed = p.kf["level"].orEmpty().isNotEmpty()
                    PropSlider(
                        stringResource(if (keyed && simple) R.string.simple_reason_volume_curve else if (keyed) R.string.app_clip_volume_keyframe else R.string.app_volume), p.levelDb, -40f, 15f, 0f, { "%+.1f dB".format(it).replace('-', '−') }, "level",
                        onLive = { v -> state.setLive(p.copy(levelDb = v)) }, enabled = !(keyed && simple), onCancel = { state.dropLive(p.id) },
                    ) { v -> targets.forEach { id -> state.props?.setProps(id, levelDb = v) }; state.endLiveSoon() }
                }
            }
        } else if (r == DockRow.LABEL) DockScroll(onBack = { row(DockRow.NONE) }) {
            LabelPicker(sel?.label) { l -> state.selected?.let { haptics.confirm(); state.setLabel(listOf(it), l); row(DockRow.NONE) } }
        } else if (r == DockRow.FREEZE) Row(Modifier.fillMaxSize().padding(start = 4.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            // freeze frame at the playhead: choose how long the frame is held (the four lengths share the row)
            RoundIcon(Ic.Back, back, modifier = Modifier.size(44.dp, 56.dp), helpTag = "dock:back") { row(DockRow.NONE) }
            Text(stringResource(R.string.app_freeze), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.padding(horizontal = 6.dp))
            for (sec in listOf(1f, 2f, 3f, 5f)) {
                DockStep(stringResource(R.string.app_seconds, sec.toInt()), false, "freeze:${sec.toInt()}", Modifier.weight(1f), tight = true) {
                    state.selected?.let { state.freezeFrame(it, state.playhead, sec); row(DockRow.NONE) }
                }
            }
        } else if (r == DockRow.MAGNETIC && sel != null) {
            DockItems(listOf(DockItem(Ic.Back, back, "dock:back") { row(DockRow.NONE) }) + magneticItems(state, sel))
        } else if (r == DockRow.BADGES) {
            // simple mode: each thing made in advanced mode; a tap opens its choices
            val items = badges.map { b ->
                DockItem(b.kind.icon, badgeName(b), "badge:${b.kind.name}", marked = b.on != false) { badgeOpen = b }
            }
            // (Back and five share the width; with more, Back stays and the rest scrolls – none is left out. The width
            // of each leaves one cut at the edge on a common phone: the row is seen to go on)
            if (items.size <= 5) DockItems(listOf(DockItem(Ic.Back, back, "dock:back") { row(DockRow.NONE) }) + items, Modifier.testTag("badgeBar"))
            else Box(Modifier.fillMaxSize().testTag("badgeBar")) {
                DockScroll(onBack = { row(DockRow.NONE) }) { for (item in items) DockAction(item, Modifier.width(76.dp)) }
            }
        } else if (r == DockRow.MORE && simple) {
            // simple mode's More: freeze, reverse, beats, reframe and on/off (no label, copy or storyline commands)
            val items = buildList {
                add(DockItem(Ic.Back, back, "dock:back") { row(DockRow.NONE) })
                // (a sound clip's row is full: its badges are here)
                if (isSound) badgeItem?.let { add(it) }
                if (sel?.kind == ClipKind.VIDEO) add(DockItem(Ic.Freeze, stringResource(R.string.app_freeze), "ctx:freeze") { row(DockRow.FREEZE) })
                sel?.takeIf { (it.kind == ClipKind.VIDEO || it.kind == ClipKind.AUDIO || it.kind == ClipKind.MUSIC) && !it.hold }?.let { c ->
                    add(DockItem(Ic.Reverse, stringResource(if (c.reverse) R.string.app_forward else R.string.app_reverse), "ctx:reverse") { state.toggleReverse(c.id) })
                }
                if (!isTitle) state.onBeatMarkers?.let { beats -> add(DockItem(Ic.Bolt, stringResource(R.string.beats_btn), "ctx:beats") { state.selected?.let { beats(it) } }) }
                if (sel?.kind == ClipKind.VIDEO && !sel.hold) state.onReframe?.let { rf -> add(DockItem(Ic.Face, stringResource(R.string.reframe_short), "ctx:reframe") { state.selected?.let { rf(it) } }) }
                if (sel?.kind == ClipKind.VIDEO && !sel.hold) state.onFollowPerson?.let { fp -> add(DockItem(Ic.Person, stringResource(R.string.followperson_short), "ctx:followPerson") { state.selected?.let { fp(it) } }) }
                add(powerItem)
            }
            DockItems(items)
        } else if (r == DockRow.MORE) {
            // the rest of the clip's actions, behind More
            val items = buildList {
                add(DockItem(Ic.Back, back, "dock:back") { row(DockRow.NONE) })
                // on tracks: delete and close the gap (the row's Delete leaves it; the magnetic timeline's always closes up)
                if (!state.magnetic) add(DockItem(Ic.Ripple, stringResource(R.string.design_ripple_short), "ctx:ripple", tint = K.Error,
                    desc = stringResource(R.string.app_ripple_delete)) { state.selected?.let { row(DockRow.NONE); state.requestRemove(it, true) } })
                // (a video clip has Copy in its row; on the magnetic timeline, without copy and paste, a sound clip is opened
                // in the source from here as before)
                if (isSound) copyItem?.let { add(it) } ?: state.onCopyToSource?.let { copy ->
                    add(DockItem(Ic.Copy, stringResource(R.string.app_copy)) { state.selected?.let { copy(it) } })
                }
                if (sel?.kind == ClipKind.VIDEO) add(DockItem(Ic.Freeze, stringResource(R.string.app_freeze), "ctx:freeze") { row(DockRow.FREEZE) })
                sel?.takeIf { (it.kind == ClipKind.VIDEO || it.kind == ClipKind.AUDIO || it.kind == ClipKind.MUSIC) && !it.hold }?.let { c ->
                    add(DockItem(Ic.Reverse, stringResource(if (c.reverse) R.string.app_forward else R.string.app_reverse), "ctx:reverse") { state.toggleReverse(c.id) })
                }
                if (!isTitle) state.onBeatMarkers?.let { beats -> add(DockItem(Ic.Bolt, stringResource(R.string.beats_btn), "ctx:beats") { state.selected?.let { beats(it) } }) }
                if (sel?.kind == ClipKind.VIDEO && !sel.hold) state.onReframe?.let { rf -> add(DockItem(Ic.Face, stringResource(R.string.reframe_short), "ctx:reframe") { state.selected?.let { rf(it) } }) }
                if (sel?.kind == ClipKind.VIDEO && !sel.hold) state.onFollowPerson?.let { fp -> add(DockItem(Ic.Person, stringResource(R.string.followperson_short), "ctx:followPerson") { state.selected?.let { fp(it) } }) }
                // the magnetic timeline's storyline commands: a row of their own
                if (sel != null && state.magnetic) add(DockItem(Ic.Storyline, stringResource(R.string.magnetic_storyline_short), "ctx:magnetic") { row(DockRow.MAGNETIC) })
                add(labelItem)
                add(powerItem)
            }
            DockItems(items)
        } else {
            // one row per kind of clip, in the order the actions are used: delete first, then the picture, copy and the
            // rest; each group opens its sheet
            fun open(group: Int) {
                // the picture shows the clip being changed: the playhead into it when it stands outside (the handles
                // were drawn over another clip's frame)
                state.clips.firstOrNull { it.id == state.selected }?.let { c ->
                    if (state.playhead < c.start || state.playhead >= c.start + c.length) { state.playing = false; state.playhead = c.start }
                }
                state.inspectGroup = group; state.inspecting = true
            }
            val items = buildList {
                // (the magnetic timeline closes up – Replace with gap is behind More)
                add(DockItem(Ic.Delete, stringResource(R.string.app_delete), "ctx:delete", tint = K.Error, strong = true,
                    desc = stringResource(if (state.magnetic && !state.positionMode) R.string.magnetic_ripple_delete else R.string.app_delete_leave_gap)) { state.selected?.let { state.requestRemove(it, state.magnetic && !state.positionMode) } })
                val split = DockItem(Ic.Split, stringResource(R.string.app_split), "ctx:split") { state.selected?.let { state.split(it, state.playhead) } }
                // simple mode: the everyday actions of each kind, in the same order; what was made in advanced mode last
                if (simple) when {
                    isTitle -> {
                        if (state.props != null) add(DockItem(Ic.Text, stringResource(R.string.design_edit_short), "ctx:editText", desc = stringResource(R.string.app_edit_text)) { open(0) })
                        add(split)
                        add(powerItem)
                        badgeItem?.let { add(it) }
                    }
                    isSound -> {
                        add(split)
                        if (state.props != null) {
                            add(DockItem(Ic.Speaker, stringResource(R.string.app_volume), "ctx:volume") { row(DockRow.VOLUME) })
                            add(DockItem(Ic.Audio, stringResource(R.string.design_sound_fx), "ctx:afx") { state.openTab = "propTab:afx"; open(0) })
                        }
                        add(DockItem(Ic.Speed, stringResource(R.string.app_speed), "ctx:speed") { row(DockRow.SPEED) })
                        add(DockItem(Ic.More, stringResource(R.string.design_more), "ctx:more", marked = badgeItem != null) { row(DockRow.MORE) })
                    }
                    else -> {
                        // the mockup's clip sheet: split here, speed, sound, filter, zoom (the picture's crop and
                        // position), delete – each the advanced action of that name
                        add(DockItem(Ic.Split, stringResource(R.string.simple_split_here), "ctx:split") { state.selected?.let { state.split(it, state.playhead) } })
                        add(DockItem(Ic.Speed, stringResource(R.string.app_speed), "ctx:speed") { row(DockRow.SPEED) })
                        // (only where there is sound to set: a video clip without linked sound has no level)
                        if (state.props != null && sel != null && state.levelTargets(sel.id).isNotEmpty())
                            add(DockItem(Ic.Speaker, stringResource(R.string.simple_sound), "ctx:volume") { row(DockRow.VOLUME) })
                        state.onAddAction?.let { a -> add(DockItem(Ic.Wheels, stringResource(R.string.simple_filter), "ctx:filter") { a(AddAction.FILTER) }) }
                        if (state.props != null) add(DockItem(Ic.Crop, stringResource(R.string.simple_zoom_clip), "ctx:picture") { open(GROUP_PICTURE) })
                        // (delete last, as in the mockup: the row reads from the gentle actions to the final one)
                        add(removeAt(0))
                        badgeItem?.let { add(it) }
                    }
                } else when {
                    isTitle -> {
                        // a title has few actions: they are all in its row, nothing behind More
                        if (state.props != null) add(DockItem(Ic.Text, stringResource(R.string.design_edit_short), "ctx:editText", desc = stringResource(R.string.app_edit_text)) { open(0) })
                        // (a title copied and pasted is the same title once more: its text, look and entrance)
                        copyItem?.let { add(it) }
                        add(split)
                        if (sel != null && state.magnetic) add(DockItem(Ic.Storyline, stringResource(R.string.magnetic_storyline_short), "ctx:magnetic") { row(DockRow.MAGNETIC) })
                        add(labelItem)
                        add(powerItem)
                    }
                    isSound -> {
                        add(split)
                        if (state.props != null) {
                            add(DockItem(Ic.Speaker, stringResource(R.string.app_volume), "ctx:volume") { row(DockRow.VOLUME) })
                            add(DockItem(Ic.Audio, stringResource(R.string.design_sound_fx), "ctx:afx") { state.openTab = "propTab:afx"; open(0) })
                        }
                        add(DockItem(Ic.Speed, stringResource(R.string.app_speed), "ctx:speed") { row(DockRow.SPEED) })
                    }
                    else -> {
                        // the picture: position, crop, blending, keying, mask, stabilization, motion blur
                        if (state.props != null) add(DockItem(Ic.Crop, stringResource(R.string.design_picture), "ctx:picture") { open(GROUP_PICTURE) })
                        copyItem?.let { add(it) } ?: state.onCopyToSource?.let { copy -> add(DockItem(Ic.Copy, stringResource(R.string.app_copy), "ctx:copy") { state.selected?.let { copy(it) } }) }
                        add(split)
                        add(DockItem(Ic.Speed, stringResource(R.string.app_speed), "ctx:speed") { row(DockRow.SPEED) })
                    }
                }
                if (!isTitle && !simple) add(DockItem(Ic.More, stringResource(R.string.design_more), "ctx:more") { row(DockRow.MORE) })
            }
            DockItems(items)
        }
    }
}

/**
 * The magnetic timeline's commands for clip [c]: a storyline clip can be lifted out (a connected clip, a gap clip left)
 * or replaced with a gap clip; a connected clip can go down into the storyline (video), be disconnected or reconnected,
 * and have its connection point at the playhead.
 */
@Composable
private fun magneticItems(state: EditorState, c: Clip): List<DockItem> {
    val haptics = rememberHaptics()
    val m = state.mag()
    val out = ArrayList<DockItem>()
    if (m.isPrimary(c.id)) {
        val lead = m.leadOf(c.id) ?: c.id
        out += DockItem(Ic.LiftUp, stringResource(R.string.magnetic_lift_short), "mag:lift", desc = stringResource(R.string.magnetic_lift)) { haptics.confirm(); state.liftFromStoryline(lead) }
        out += DockItem(Ic.Ripple, stringResource(R.string.magnetic_replace_gap_short), "mag:gap", desc = stringResource(R.string.magnetic_replace_gap)) { haptics.confirm(); state.requestRemove(c.id, false) }
        // the clips connected to it stay where they are when it moves (each can be reconnected from its own row)
        val mine = m.connections().filter { it.parent == lead }.map { it.clip }
        if (mine.isNotEmpty()) out += DockItem(Ic.Unlink, stringResource(R.string.magnetic_disconnect_connected_short), "mag:disconnectAll",
            desc = stringResource(R.string.magnetic_disconnect_connected)) { haptics.tick(); state.setDisconnected(mine, true) }
    } else {
        if (c.kind != ClipKind.AUDIO && c.kind != ClipKind.MUSIC) out += DockItem(Ic.DropDown, stringResource(R.string.magnetic_overwrite_short), "mag:primary", desc = stringResource(R.string.magnetic_overwrite_primary)) {
            haptics.confirm(); state.overwriteToPrimary(c.id)
        }
        val off = c.id in state.magSide.disconnected
        out += DockItem(if (off) Ic.Link else Ic.Unlink, stringResource(if (off) R.string.magnetic_reconnect else R.string.magnetic_disconnect), "mag:disconnect", primary = off) {
            haptics.tick(); state.setDisconnected(listOf(c.id), !off)
        }
        if (!off) out += DockItem(Ic.Target, stringResource(R.string.magnetic_connection_point_short), "mag:point", desc = stringResource(R.string.magnetic_connection_point)) {
            haptics.tick(); state.setConnectionPoint(c.id, state.playhead)
        }
    }
    return out
}

/**
 * Several clips selected with the lasso: delete them (leaving the gap, or closing it with Ripple), group them, label
 * them, turn them off and on, or line them up by their sound. Drag one of them to move them all.
 */
@Composable
private fun MultiDock(state: EditorState) {
    val haptics = rememberHaptics()
    val nClips = state.multi.size
    if (state.dockRow == DockRow.LABEL) {
        DockScroll(onBack = { state.dockRow = DockRow.NONE }) {
            val labels = state.multi.map { id -> state.clips.firstOrNull { it.id == id }?.label }.toSet()
            LabelPicker(labels.singleOrNull()) { l -> haptics.confirm(); state.setLabel(state.multi, l); state.dockRow = DockRow.NONE }
        }
        return
    }
    var askAttributes by remember { mutableStateOf(false) }
    if (askAttributes) PasteAttributesDialog(state, state.multi) { askAttributes = false }
    val copyItem = if (state.simple) null else clipboardItem(state, { state.multi }, { askAttributes = true })
    val items = buildList {
        // (delete first, as in a clip's row; six share the dock, so two have short names – the whole ones are read out)
        add(DockItem(Ic.Delete, stringResource(R.string.app_delete), "multi:delete", tint = K.Error, strong = true, desc = stringResource(R.string.app_delete_leave_gap)) { state.removeGroup(false) })
        if (nClips > 0) add(DockItem(Ic.Ripple, stringResource(R.string.design_ripple_short), "multi:ripple", strong = true, desc = stringResource(R.string.app_ripple_delete)) { state.removeGroup(true) })
        // (simple mode: delete, ripple delete and on/off – grouping, labels and syncing are advanced mode's)
        if (state.simple) {
            if (nClips > 0) add(DockItem(Ic.Power, stringResource(R.string.app_toggle_enabled), "multi:power") { state.toggleEnabled(state.multi) })
            return@buildList
        }
        // compound clip: selected, moved and graded together
        if (state.props != null && nClips > 0) {
            val groups = state.multi.mapNotNull { id -> state.clips.firstOrNull { it.id == id }?.group }.toSet()
            val whole = groups.size == 1 && state.clips.all { it.group != groups.first() || it.id in state.multi } && state.multi.all { id -> state.clips.firstOrNull { it.id == id }?.group == groups.first() }
            if (whole) add(DockItem(Ic.Ungroup, stringResource(R.string.app_ungroup)) { state.setGrouped(state.multi, false) })
            else add(DockItem(Ic.Group, stringResource(R.string.app_group)) { state.setGrouped(state.multi, true) })
        }
        // copy and paste for the group (a compound clip – a speed ramp – is copied whole)
        if (nClips > 0) copyItem?.let { add(it) }
        if (nClips > 0) add(DockItem(Ic.Tag, stringResource(R.string.app_label), "multi:label") { state.dockRow = DockRow.LABEL })
        // on/off, and separate sound (a recorder, another camera) lined up by the audio: in the row – or, where Copy has
        // taken a place in it (six share the dock: a seventh leaves none wide enough to press), behind More
        val syncs = state.props != null && nClips > 1
        if (copyItem != null && nClips > 0) add(DockItem(Ic.More, stringResource(R.string.design_more), "multi:more", menu = listOfNotNull(
            DockChoice(stringResource(R.string.app_toggle_enabled), "multi:power") { state.toggleEnabled(state.multi) },
            if (syncs) DockChoice(stringResource(R.string.app_sync_audio), "syncAudio") { state.syncByAudio(state.multi) } else null,
        ))) else {
            if (nClips > 0) add(DockItem(Ic.Power, stringResource(R.string.app_toggle_enabled), "multi:power") { state.toggleEnabled(state.multi) })
            if (syncs) add(DockItem(Ic.SyncAudio, stringResource(R.string.design_sync_short), "syncAudio", desc = stringResource(R.string.app_sync_audio)) { state.syncByAudio(state.multi) })
        }
    }
    DockItems(items, Modifier.testTag("multiBar"))
}

/**
 * A selected gap clip (magnetic timeline): close it (what follows moves back, its connected clips go with it) or let go.
 * Its length is dragged at its edges.
 */
@Composable
private fun GapDock(state: EditorState) {
    val haptics = rememberHaptics()
    DockItems(listOf(
        DockItem(Ic.Delete, stringResource(R.string.magnetic_close_gap), "gap:delete", tint = K.Error, strong = true) {
            val g = state.selectedGap ?: return@DockItem
            haptics.confirm()
            state.magDeleteGap(g.start)
        },
        DockItem(Ic.Check, stringResource(R.string.properties_done), "gap:done") { state.selectedGap = null },
    ), Modifier.testTag("gapBar"))
}

/** A selected transition: remove it, pre-render it (the picture's), or done. Its type, length and blur are in the card above. */
@Composable
private fun TransitionDock(state: EditorState) {
    val tr = state.selectedTransition?.let { id -> state.transitions.firstOrNull { it.id == id } }
    val items = buildList {
        add(DockItem(Ic.Delete, stringResource(R.string.app_remove), "transition:remove", tint = K.Error, strong = true) {
            val id = state.selectedTransition ?: return@DockItem
            state.selectedTransition = null; state.props?.removeTransition(id)
        })
        add(DockItem(Ic.Check, stringResource(R.string.properties_done), "transition:done") { state.selectedTransition = null })
    }
    DockItems(items)
}

/**
 * What is selected, above the dock: its name and length, and a way to let go of it. [withRow]: as the [Dock]'s – for the
 * clip's sheet it stays as it was and goes with the row, if it was there.
 */
@Composable
internal fun SelectionChip(state: EditorState, pageOf: () -> Float, modifier: Modifier = Modifier, withRow: Boolean = false) {
    val haptics = rememberHaptics()
    val pageNow by rememberUpdatedState(pageOf)
    val page by remember { derivedStateOf { pageNow().roundToInt() } }
    val sheet = state.inspecting && state.selected != null || state.captionWriteInTheWay
    val sel = state.clips.firstOrNull { it.id == state.selected }
    val cap = state.selectedCaption?.let { id -> state.captions.firstOrNull { it.id == id } }
    val text = when {
        // (in the transcript it lay over the text and the speech model's name; the clip is not in sight there anyway)
        page != 0 || sheet || state.editView == EditView.TRANSCRIPT && !state.simple -> null
        sel != null -> stringResource(R.string.design_selection, shownName(sel.name), sel.length)
        state.groupSelected -> {
            val nClips = state.multi.size
            val nCaps = state.multiCaptions.size
            listOfNotNull(
                if (nClips > 0) pluralStringResource(R.plurals.app_n_clips, nClips, nClips) else null,
                if (nCaps > 0) pluralStringResource(R.plurals.app_n_captions, nCaps, nCaps) else null,
            ).joinToString(" · ")
        }
        cap != null && state.props != null -> cap.text.replace('\n', ' ')
        state.selectedGap != null && state.magnetic -> stringResource(R.string.magnetic_gap_selection, state.selectedGap!!.len)
        else -> null
    }
    // (the last text stays while the chip fades out)
    val last = remember { arrayOf("") }
    if (text != null) last[0] = text
    val held = remember { BooleanArray(1) }
    val leaving = held[0] && withRow && page == 0 && state.inspecting && state.selected != null && !state.captionWriteInTheWay
    held[0] = text != null || leaving
    AnimatedVisibility(
        text != null || leaving, modifier.then(if (leaving) Modifier.untouched().clearAndSetSemantics {} else Modifier),
        enter = fadeIn() + scaleIn(spring(0.6f, 500f), initialScale = 0.9f),
        exit = if (state.captionWriteShown) ExitTransition.None else fadeOut() + scaleOut(targetScale = 0.9f),
    ) {
        // the chip is 32 dp high; its cross is pressed over 44 (the area reaches a little past the chip's end and edges)
        // (never over Write, also when it was still fading in)
        if (!state.captionWriteShown) Box(Modifier.padding(bottom = 2.dp).height(44.dp)) {
            Row(
                Modifier.align(Alignment.CenterStart).padding(end = 6.dp).height(32.dp).shadow(6.dp, RoundedCornerShape(16.dp)).clip(RoundedCornerShape(16.dp)).background(K.SurfaceHighest)
                    .padding(start = 12.dp, end = 32.dp).testTag("selectionChip"),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(last[0], color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.MiddleEllipsis, modifier = Modifier.widthIn(max = 220.dp))
            }
            Box(
                Modifier.align(Alignment.CenterEnd).size(44.dp).clip(CircleShape).clickable { haptics.tick(); state.clearSelection() }.testTag("selection:clear"),
                contentAlignment = Alignment.Center,
            ) { Icon(Ic.Close, stringResource(R.string.app_deselect), tint = K.OnSurfaceVar, modifier = Modifier.size(16.dp)) }
        }
    }
}

/** A choice among a few (a transition's type): the accent's container when chosen. */
@Composable
private fun ChoiceTile(label: String, on: Boolean, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHighest, label = "ct")
    Box(
        modifier.height(44.dp).clip(RoundedCornerShape(if (on) 22.dp else 14.dp)).background(bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .semantics { selected = on }
            .padding(horizontal = 14.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false) }
}

/**
 * Selected edit point (tap the boundary between two clips): choose a transition and its length – it is inserted centered
 * on the edit point and becomes selected (type, direction and length can then be changed there). Audio: a crossfade.
 */
@Composable
internal fun CutBar(state: EditorState, modifier: Modifier) {
    val haptics = rememberHaptics()
    val cut = state.selectedCut
    // the edit point still exists (the clips still meet)
    val valid = cut != null && state.cutPairs().any { (l, r) -> l.id == cut.left && r.id == cut.right }
    val audio = cut != null && state.clips.firstOrNull { it.id == cut.right }?.kind?.track == TrackKind.AUDIO
    var len by remember { mutableStateOf(1f) }
    AnimatedVisibility(
        visible = valid && state.props != null,
        enter = slideInVertically(panelMove()) { it } + fadeIn(panelMove()),
        exit = slideOutVertically(panelMove()) { it } + fadeOut(panelMove()),
        modifier = modifier,
    ) {
        fun add(effect: String) {
            val c = state.selectedCut ?: return
            haptics.confirm()
            state.props?.addCutTransition(c.right, effect, len) { id -> state.selectedCut = null; state.selectedTransition = id }
        }
        Column(
            Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(K.SurfaceHigh)
                .padding(vertical = 8.dp).testTag("cutbar"),
        ) {
            Row(Modifier.padding(start = 16.dp, end = 4.dp).height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.design_transition), color = K.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                RoundIcon(Ic.Close, stringResource(R.string.app_deselect), tint = K.OnSurfaceVar, modifier = Modifier.size(44.dp)) { state.selectedCut = null }
            }
            Row(
                Modifier.sideScroll().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                val types = if (audio) listOf(TransitionType.CROSS) else TransitionType.entries.toList()
                for (ty in types) ChoiceTile(if (audio) stringResource(R.string.app_crossfade) else ty.label, false, "cut:${ty.effect}") { add(ty.effect) }
            }
            Row(Modifier.padding(start = 16.dp, end = 12.dp, top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.app_length), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(end = 8.dp))
                for (sec in listOf(0.5f, 1f, 2f)) {
                    DockStep(if (sec < 1f) stringResource(R.string.app_half_second) else stringResource(R.string.app_seconds, sec.toInt()), abs(len - sec) < 0.03f, "cutlen:$sec") { haptics.tick(); len = sec }
                }
            }
        }
    }
}

/**
 * Selected transition: its type, length, motion blur and direction, in a card over the timeline (the edges can also be
 * dragged directly in the timeline). Removing it is in the dock. Between two sounds it is a crossfade, with only a length.
 */
@Composable
internal fun TransitionCard(state: EditorState, modifier: Modifier) {
    val haptics = rememberHaptics()
    val now = state.selectedTransition?.let { id -> state.transitions.firstOrNull { it.id == id } }
    // (the last one stays while the card slides out)
    val kept = remember { arrayOfNulls<UiTransition>(1) }
    if (now != null) kept[0] = now
    AnimatedVisibility(
        visible = now != null && state.props != null,
        enter = slideInVertically(panelMove()) { it } + fadeIn(panelMove()),
        exit = slideOutVertically(panelMove()) { it } + fadeOut(panelMove()),
        modifier = modifier,
    ) {
        val tr = kept[0] ?: return@AnimatedVisibility
        val type = TransitionType.of(tr.effect)
        val between = tr.anchor == 0
        val audio = state.tracks.getOrNull(tr.track)?.kind == TrackKind.AUDIO
        // a video clip's own start or end can move too (a title's fade is only its opacity)
        val edge = !between && !audio && state.clips.firstOrNull { it.id == (tr.to ?: tr.from) }?.kind == ClipKind.VIDEO
        val moves = edge && type.moves
        Column(
            Modifier.fillMaxWidth().shadow(8.dp, RoundedCornerShape(24.dp)).clip(RoundedCornerShape(24.dp)).background(K.SurfaceHigh)
                .padding(vertical = 8.dp).testTag("transitionCard"),
        ) {
            Row(Modifier.padding(start = 16.dp, end = 12.dp).height(44.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(if (audio && between) R.string.app_crossfade else R.string.design_transition), color = K.OnSurface, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                    // between which clips, or which fade it is
                    val a = state.clips.firstOrNull { it.id == tr.from }?.name
                    val b = state.clips.firstOrNull { it.id == tr.to }?.name
                    val sub = when {
                        moves -> stringResource(if (tr.anchor == -1) R.string.properties_fade_in else R.string.properties_fade_out) + " · " + type.label
                        tr.anchor == -1 -> stringResource(if (type == TransitionType.DIP_WHITE) R.string.app_fade_in_from_white else R.string.app_fade_in)
                        tr.anchor == 1 -> stringResource(if (type == TransitionType.DIP_WHITE) R.string.app_fade_out_to_white else R.string.app_fade_out)
                        a != null && b != null -> "$a → $b"
                        audio -> null
                        else -> type.label
                    }
                    if (sub != null) Text(sub, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (type.directional && (between || moves) && !audio && !state.simple) {
                    val bg by animateColorAsState(if (tr.reverse) K.Primary else K.SurfaceHighest, label = "rv")
                    val fg = if (tr.reverse) K.OnPrimary else K.OnSurface
                    Row(
                        Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(bg)
                            .clickable(role = Role.Switch) { haptics.tick(); state.props?.setTransitionType(tr.id, type.effect, !tr.reverse) }
                            .semantics { selected = tr.reverse }
                            .padding(start = 10.dp, end = 14.dp).testTag("transition:reverse"),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Ic.Reverse, null, tint = fg, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.app_reverse_direction), color = fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
            // the type: between two clips all of them, a fade in or out to black or white, a video clip's also the moves on
            // its own edge (sound has no types)
            if (!audio) Row(
                Modifier.sideScroll().padding(horizontal = 12.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                for (ty in if (between) TransitionType.entries.toList() else if (edge) TransitionType.FADES + TransitionType.EDGE_MOVES else TransitionType.FADES) {
                    val label = when {
                        between || ty.moves -> ty.label
                        ty == TransitionType.DIP_WHITE -> stringResource(R.string.app_to_white)
                        ty == TransitionType.DIP_BLACK -> stringResource(R.string.transitions_fade_cinema)
                        else -> stringResource(R.string.app_to_black)
                    }
                    ChoiceTile(label, ty == type, "transition:${ty.effect}", Modifier.inViewWhen(ty == type)) { haptics.confirm(); state.props?.setTransitionType(tr.id, ty.effect, tr.reverse) }
                }
            }
            PropSlider(
                stringResource(R.string.app_length), tr.end - tr.start, 0.2f, if (between) 3f else 6f, 1f, { Str.t(R.string.design_seconds_decimal, it) }, tag = "transition:length",
            ) { sec -> haptics.confirm(); state.props?.resizeTransition(tr.id, sec) }
            // how much the picture smears while it moves (the default is 100 %)
            val from = tr.from; val to = tr.to
            // (simple mode: the type and length only – the direction and the blur are advanced mode's)
            if (type.blurs && (from != null && to != null && between || moves) && !audio && !state.simple) {
                // (the drag shows its value at once: what it was, for a drag called off)
                val blurBefore = remember(from, to) { arrayOfNulls<Float>(1) }
                PropSlider(
                    stringResource(R.string.design_transition_blur), TransitionLooks.blurOf(from, to) * 100f, 0f, TransitionLooks.MAX_BLUR * 100f, 100f,
                    { "%.0f %%".format(it) }, tag = "transition:blur", onLive = {
                        if (blurBefore[0] == null) blurBefore[0] = TransitionLooks.blurOf(from, to)
                        TransitionLooks.setBlur(from, to, it / 100f)
                    },
                    onCancel = { blurBefore[0]?.let { TransitionLooks.setBlur(from, to, it) }; blurBefore[0] = null },
                ) {
                    // one undo step from before the drag to where it was let go (the live values are no steps)
                    val was = blurBefore[0] ?: TransitionLooks.blurOf(from, to)
                    TransitionLooks.setBlur(from, to, it / 100f); blurBefore[0] = null
                    // (as kept: values near 100 % are kept as 100 % – no step that changes nothing)
                    val now = TransitionLooks.blurOf(from, to)
                    if (abs(now - was) > 1e-4f) state.recordSide(Str.t(R.string.design_transition_blur),
                        { TransitionLooks.setBlur(from, to, was) }, { TransitionLooks.setBlur(from, to, now) })
                }
            }
            // simple mode: what it has that only advanced mode shows (kept as it is – a new type or length leaves it be)
            if (state.simple && !audio) {
                val reversed = type.directional && (between || moves) && tr.reverse
                val blurred = type.blurs && (from != null && to != null && between || moves) && abs(TransitionLooks.blurOf(from, to) - 1f) > 0.02f
                // (more than a frame off the edit point: an odd number of frames is half a frame off in the middle)
                val offCentre = between && abs(tr.cut - (tr.start + tr.end) / 2f) > 1f / projectFps.toFloat().coerceAtLeast(1f) + 1e-3f
                if (reversed || blurred || offCentre) Row(
                    Modifier.padding(start = 16.dp, end = 12.dp, top = 4.dp).testTag("transition:more"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.simple_transition_more), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.weight(1f).padding(end = 8.dp))
                    PillButton(stringResource(R.string.simple_advanced_button), { state.switchMode(false) }, Modifier.testTag("transition:advanced"), filled = false)
                }
            }
        }
    }
}
