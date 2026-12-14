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
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.KfEase
import kotlin.math.roundToInt

/**
 * Inside the clip sheet (the clip's picture, sound or title, see [PropertiesPanel]): lower sliders and chips, parts flat on
 * the sheet with a small label instead of cards – the sheet keeps the picture's height, so its room is used closer.
 */
val LocalClipSheet = compositionLocalOf { false }

/** The grip at the top of a sheet that is pulled down to close. */
@Composable
internal fun SheetGrip() {
    Box(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 4.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(K.OutlineVar))
    }
}

/**
 * The clip sheet's head on one row: what it is and of which clip, undo and redo where the floating bar has stepped aside
 * for the sheet ([undo]: portrait – sideways the bar stays under the picture), and Done.
 */
@Composable
internal fun ClipSheetHead(title: String, subtitle: String?, state: EditorState, undo: Boolean, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(46.dp).padding(start = 16.dp, end = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(title, color = K.OnSurface, fontSize = 20.sp, lineHeight = 26.sp, fontFamily = Type.Heavy, maxLines = 1, softWrap = false,
                modifier = Modifier.alignByBaseline().testTag("sheet:title"))
            if (subtitle != null) Text(subtitle, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 8.dp).alignByBaseline().weight(1f, fill = false).testTag("sheet:subtitle"))
        }
        if (undo) {
            HeadIcon(Ic.Undo, stringResource(R.string.app_undo), state.undoCount > 0, "sheet:undo") { state.undoRedo?.invoke(true) }
            Spacer(Modifier.width(4.dp))
            HeadIcon(Ic.Redo, stringResource(R.string.app_redo), state.redoCount > 0, "sheet:redo") { state.undoRedo?.invoke(false) }
            Spacer(Modifier.width(8.dp))
        }
        val src = remember { MutableInteractionSource() }
        Box(
            Modifier.pressPop(src, 0.9f).height(36.dp).clip(RoundedCornerShape(18.dp)).background(K.SurfaceHighest)
                .clickable(interactionSource = src, indication = null, onClick = onDone).padding(horizontal = 16.dp).testTag("sheet:done"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(R.string.properties_done), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    }
}

@Composable
private fun HeadIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.pressPop(src, 0.88f).size(36.dp).clip(CircleShape).background(K.SurfaceHighest)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, desc, tint = if (enabled) K.OnSurface else K.Outline, modifier = Modifier.size(18.dp)) }
}

/**
 * The sheet's tools in one row across (all of them – it scrolls, fading at the edge where there are more): an icon and
 * the name in a pill, the selected one in the accent, a dot on the tools in use. A long press tells what a tool does.
 */
@Composable
internal fun ClipToolRow(tabs: List<ToolTab>, selected: Int, onSelect: (Int) -> Unit) {
    val haptics = rememberHaptics()
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().height(44.dp).fadingEdges(scroll, horizontal = true, length = 28.dp).horizontalScroll(scroll)
            .padding(horizontal = 12.dp).testTag("clipTools"),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((i, t) in tabs.withIndex()) {
            val on = i == selected
            val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "ctb")
            val fg by animateColorAsState(if (on) K.OnPrimary else K.OnSurface, label = "ctf")
            Row(
                Modifier.inRowViewWhen(on, scroll, 28.dp).height(34.dp).clip(RoundedCornerShape(17.dp)).background(bg)
                    .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab,
                        onLongClick = longHelp(t.label, HelpTexts.of(t.tag))) { if (!on) haptics.tick(); onSelect(i) }
                    .semantics { this.selected = on }
                    .testTag(t.tag)
                    .padding(start = 10.dp, end = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(t.icon, null, tint = fg, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(t.label, color = fg, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false)
                if (t.marked) {
                    Spacer(Modifier.width(6.dp))
                    Box(Modifier.size(6.dp).clip(CircleShape).background(if (on) K.OnPrimary else K.Primary).testTag("${t.tag}:used"))
                }
            }
        }
    }
}

/**
 * Values or Graph (null: the tool has no curves – no switch) and the playhead's time in the clip. Graph only swaps the
 * sheet's content: the tool's keyframes over the clip instead of its sliders.
 */
@Composable
internal fun ClipModeRow(graph: Boolean?, onGraph: (Boolean) -> Unit, time: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(38.dp).padding(start = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (graph != null) Row(Modifier.clip(RoundedCornerShape(17.dp)).background(K.SurfaceHigh).padding(3.dp)) {
            SegButton(Ic.Sliders, stringResource(R.string.clipsheet_values), !graph, "propMode:values") { onGraph(false) }
            SegButton(Ic.Graph, stringResource(R.string.clipsheet_graph), graph, "propMode:graph") { onGraph(true) }
        }
        Box(Modifier.weight(1f).padding(start = 8.dp), contentAlignment = Alignment.CenterEnd) { time() }
    }
}

@Composable
private fun SegButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val bg by animateColorAsState(if (on) K.SurfaceHighest else K.SurfaceHigh, label = "seg")
    val fg = if (on) K.OnSurface else K.OnSurfaceVar
    Row(
        Modifier.height(30.dp).clip(RoundedCornerShape(15.dp)).background(bg)
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { if (!on) { haptics.tick(); onClick() } }
            .semantics { selected = on }.testTag(tag).padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(15.dp))
        Spacer(Modifier.width(5.dp))
        Text(label, color = fg, fontSize = 12.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false)
    }
}

/** A timecode without its hours while they are none (02:05 rather than 00:00:02:05), for a clip's short times. */
internal fun shortTc(sec: Float): String = formatTc(sec).let { if (it.startsWith("00:")) it.substring(3) else it }

/** Where the playhead is in the clip, of its length (its own restart scope: only it follows the playhead). */
@Composable
internal fun ClipTime(state: EditorState, start: Float, len: Float) {
    val tabular = TextStyle(fontFamily = Type.Mono, letterSpacing = 0.sp, fontSize = 12.sp)
    val now = shortTc((state.playhead - start).coerceIn(0f, len))
    BasicText(
        androidx.compose.ui.text.buildAnnotatedString {
            withStyle(androidx.compose.ui.text.SpanStyle(color = K.OnSurface, fontWeight = FontWeight.SemiBold)) { append(now) }
            withStyle(androidx.compose.ui.text.SpanStyle(color = K.Outline)) { append(" / " + shortTc(len)) }
        },
        maxLines = 1, softWrap = false, style = tabular,
        autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 12.sp, stepSize = 0.5.sp),
        modifier = Modifier.testTag("props:tc"),
    )
}

/**
 * Two sliders side by side (X and Y, left and right …), or one above the other when [stack]: a keyed pair, whose ◀ ◆ ▶
 * and lane need the whole width.
 */
@Composable
internal fun SliderPair(stack: Boolean, a: @Composable () -> Unit, b: @Composable () -> Unit) {
    if (stack) { a(); b(); return }
    Row(Modifier.fillMaxWidth()) {
        CompositionLocalProvider(LocalSliderInset provides 12.dp) {
            Box(Modifier.weight(1f).padding(start = 4.dp)) { a() }
            Box(Modifier.weight(1f).padding(end = 4.dp)) { b() }
        }
    }
}

/** A property in the clip sheet's graph: its name, its keyframes, and its value at the playhead as the sliders say it. */
internal class GraphEntry(val label: String, val anim: AnimUi, val value: () -> String)

/** The graph's column of names, beside the lanes. */
private val GRAPH_NAMES = 84.dp

/**
 * The clip sheet's Graph: the tool's properties as lanes over the clip (a name and its keyframes), the chosen one's curve
 * open under its lane (drag its points and handles), the lanes' zoom; under them, kept in view, the keyframe at the
 * playhead – to the one before or after, added or removed, and how it eases. A tap on a name chooses it.
 */
@Composable
internal fun ClipGraph(entries: List<GraphEntry>, modifier: Modifier = Modifier) {
    if (entries.isEmpty()) return
    val haptics = rememberHaptics()
    val view = entries.first().anim.view
    var chosen by remember(view) { mutableStateOf(entries.firstOrNull { it.anim.animated }?.anim?.key ?: entries.first().anim.key) }
    val sel = entries.firstOrNull { it.anim.key == chosen } ?: entries.first()
    // the chosen property's curve is open (its keyframe's menu can close it)
    LaunchedEffect(view) { if (view.graphs.isEmpty() && sel.anim.onValue != null) view.graphs = setOf(sel.anim.key) }
    // the open graph is brought into sight with its zooms (on a phone the time zoom under it was below the fold)
    val shown = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(sel.anim.key, sel.anim.animated) {
        if (!sel.anim.animated) return@LaunchedEffect
        kotlinx.coroutines.delay(320)
        shown.bringIntoView()
    }
    Column(modifier) {
        // (the times stay in sight over the lanes)
        GraphRuler(sel)
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("clipGraph")) {
            for (e in entries) {
                val on = e.anim.key == sel.anim.key
                Row(Modifier.fillMaxWidth().height(34.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        e.label, color = if (on) K.Primary else K.OnSurfaceVar, fontSize = 12.sp,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.width(GRAPH_NAMES).fillMaxHeight()
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) {
                                haptics.tick()
                                // the chosen one's name again: its graph closes (or opens), keyframes or not
                                if (on) view.graphs = if (e.anim.key in view.graphs || e.anim.onValue == null) emptySet() else setOf(e.anim.key)
                                else { chosen = e.anim.key; view.graphs = if (e.anim.onValue != null) setOf(e.anim.key) else emptySet() }
                            }
                            .semantics { selected = on }.wrapContentHeight(Alignment.CenterVertically).padding(end = 8.dp)
                            .testTag("kfgraph:${e.anim.key}"),
                    )
                    LaneTrack(e.anim, Modifier.weight(1f))
                    Spacer(Modifier.width(GRAPH_TRAIL))
                }
                AnimatedVisibility(e.anim.onValue != null && e.anim.animated && e.anim.key in view.graphs,
                    enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                    KfGraph(e.anim, lead = GRAPH_NAMES, height = 104.dp,
                        modifier = if (e.anim.key == sel.anim.key) Modifier.bringIntoViewRequester(shown) else Modifier,
                        // the lanes' zoom right under the open graph
                        under = { if (e.anim.key == sel.anim.key) KfZoomBar(sel.anim, lead = GRAPH_NAMES, side = 0.dp) })
                }
            }
            // (no graph open – a box's keyframes, none yet: the zoom under the lanes)
            if (!(sel.anim.onValue != null && sel.anim.animated && sel.anim.key in view.graphs)) KfZoomBar(sel.anim, lead = GRAPH_NAMES)
            if (!sel.anim.animated) Text(stringResource(R.string.clipsheet_no_keys), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("graph:noKeys"))
            Spacer(Modifier.height(8.dp))
        }
        GraphKeyBar(sel)
    }
}

/** Over the lanes: the chosen property's value at the playhead, and the clip's times across the lanes (through their zoom). */
@Composable
private fun GraphRuler(sel: GraphEntry) {
    val anim = sel.anim
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(170, 195, 198, 208) } }
    Row(Modifier.fillMaxWidth().height(22.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(GRAPH_NAMES))
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val len = (anim.clipEnd - anim.clipStart).coerceAtLeast(0.01f)
            val v = anim.view
            paint.textSize = 10.sp.toPx()
            Type.monoTypeface?.let { paint.typeface = it }
            for (i in 0..4) {
                val t = (v.a + (v.b - v.a) * i / 4f) * len
                val label = if (len < 60f) "%.1f s".format(t) else "%d:%02d".format((t / 60f).toInt(), (t % 60f).toInt())
                val w = paint.measureText(label)
                val x = size.width * i / 4f - when (i) { 0 -> 0f; 4 -> w; else -> w / 2f }
                drawContext.canvas.nativeCanvas.drawText(label, x, size.height * 0.72f, paint)
            }
        }
        Spacer(Modifier.width(GRAPH_TRAIL))
    }
}

private val EASES = listOf(
    KfEase.LINEAR to R.string.keyframeui_linear,
    KfEase.EASY to R.string.keyframeui_easy_ease,
    KfEase.IN to R.string.keyframeui_ease_in,
    KfEase.OUT to R.string.keyframeui_ease_out,
    KfEase.HOLD to R.string.keyframeui_hold,
)

/**
 * The keyframe at the playhead of the chosen property: ◀ ◆ ▶ (to the one before, add or remove it here, to the next) and
 * how it eases on to the next one – the five the keyframe's menu has, the one it has lit; faded while none is here.
 */
@Composable
private fun GraphKeyBar(sel: GraphEntry) {
    val anim = sel.anim
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val here by remember { derivedStateOf { a.atPlayhead } }
    Column(Modifier.fillMaxWidth().padding(bottom = 6.dp).testTag("graph:keyBar")) {
        Row(Modifier.fillMaxWidth().height(42.dp).padding(start = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
            KeyframeNav(anim)
            // the chosen property at the playhead, and the keyframe there
            Text(
                sel.label + " " + sel.value() + (here?.let { k -> " · " + stringResource(R.string.clipsheet_key_at, shortTc((k.t - anim.clipStart).coerceAtLeast(0f))) } ?: ""),
                color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                style = TextStyle(fontFeatureSettings = "tnum"), modifier = Modifier.weight(1f).padding(start = 8.dp).testTag("graph:value"),
            )
        }
        val onEase = anim.onEase
        if (onEase != null) {
            // (a reversed clip's ease in and out show as the timeline plays them)
            val cur = here?.let { KfEase.timeline(KfEase.of(it.interp), anim.reversed) }
            Row(
                Modifier.fillMaxWidth().height(38.dp).padding(horizontal = 12.dp).graphicsLayer { alpha = if (here != null) 1f else 0.45f },
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically,
            ) {
                for ((ease, label) in EASES) {
                    val on = ease == cur
                    Box(
                        Modifier.weight(1f).height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (on) K.Primary else K.SurfaceHigh)
                            .clickable(enabled = here != null, role = Role.RadioButton) {
                                here?.let { k -> haptics.confirm(); onEase(k, KfEase.timeline(ease, anim.reversed)) }
                            }
                            .semantics { selected = on }.testTag("graphEase:$ease").padding(horizontal = 3.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        // (five across a narrow phone: a long name shrinks rather than being cut)
                        BasicText(
                            stringResource(label), maxLines = 1, softWrap = false, color = { if (on) K.OnPrimary else K.OnSurface },
                            style = TextStyle(fontSize = 12.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, fontFamily = Type.Plain),
                            autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 12.sp, stepSize = 0.5.sp),
                        )
                    }
                }
            }
        }
    }
}

/**
 * A part that gives up its height as [gone] (0..1, read when laid out) goes from 0 to 1, its lower edge staying where it
 * was: what is above it grows over it (the edit page's row of tools while the clip sheet takes its place, see App.kt).
 */
internal fun Modifier.collapseBy(gone: () -> Float): Modifier = this.clipToBounds().layout { m, c ->
    val p = m.measure(c)
    val k = (1f - gone()).coerceIn(0f, 1f)
    val h = (p.height * k).roundToInt()
    layout(p.width, h) { p.place(0, h - p.height) }
}.graphicsLayer { alpha = (1f - gone()).coerceIn(0f, 1f) }

/**
 * The transport beside a tall picture (the clip sheet open in a portrait project): loop, the frame steps and the edit
 * before on the left; the edit after, play and the time on the right – each in the black beside the picture, [side] wide,
 * the right one clear of the sound meter at the edge. The same buttons as [Transport], doing the same.
 */
@Composable
internal fun SideTransport(state: EditorState, side: Dp, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    Box(modifier) {
        Column(
            Modifier.align(Alignment.CenterStart).width(side).fillMaxHeight().testTag("sideTransport:left"),
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val each = Modifier.size(44.dp)
            RoundIcon(Ic.Loop, stringResource(if (state.loop) R.string.app_loop_off else R.string.app_loop), tint = if (state.loop) K.Primary else K.OnSurfaceVar,
                modifier = each.testTag("loop").semantics { selected = state.loop }, helpTag = "loop") { state.loop = !state.loop }
            RoundIcon(Ic.Prev, stringResource(R.string.app_prev_frame), tint = K.OnSurfaceVar, modifier = each) { state.stepFrame(-1) }
            RoundIcon(Ic.Next, stringResource(R.string.app_next_frame), tint = K.OnSurfaceVar, modifier = each) { state.stepFrame(1) }
            RoundIcon(Ic.PrevEdit, stringResource(R.string.design_prev_edit), modifier = each, haptic = false) { state.toEdit(-1, haptics) }
        }
        Column(
            // (the program's sound meter lies along the monitor's right edge: 6 dp in, 16 wide)
            Modifier.align(Alignment.CenterEnd).width(side).fillMaxHeight().padding(end = 24.dp).testTag("sideTransport:right"),
            verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically), horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            RoundIcon(Ic.NextEdit, stringResource(R.string.app_next_edit), modifier = Modifier.size(44.dp), haptic = false) { state.toEdit(1, haptics) }
            PlayButton(state, Modifier.size(56.dp, 48.dp))
            TransportTime(state, Modifier.fillMaxWidth(), centered = true)
        }
    }
}

/** Whether there is room for [SideTransport] beside a picture of [aspect] (width / height) in a monitor [w] × [h]. */
internal fun sideRoom(w: Dp, h: Dp, aspect: Float): Dp = ((w - h * aspect) / 2).coerceAtLeast(0.dp)

/** The edit page's row of tools (EditPage), whose room the picture takes while the transport is beside it. */
internal val EDIT_ROW_H = 52.dp

/** The least room beside the picture for the transport to move there. */
internal val SIDE_TRANSPORT_MIN = 64.dp
