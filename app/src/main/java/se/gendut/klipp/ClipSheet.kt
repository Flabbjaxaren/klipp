package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.border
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
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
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
 * The clip sheet's head: what it is, and of which clip under it; undo and redo where the floating bar has stepped aside
 * for the sheet ([undo]: portrait – sideways the bar stays under the picture), and Done. Every button 48 dp to touch.
 */
@Composable
internal fun ClipSheetHead(title: String, subtitle: String?, state: EditorState, undo: Boolean, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(52.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 4.dp), verticalArrangement = Arrangement.Center) {
            Text(title, color = K.OnSurface, fontSize = 20.sp, lineHeight = 24.sp, fontFamily = Type.Heavy, maxLines = 1, softWrap = false,
                modifier = Modifier.testTag("sheet:title"))
            if (subtitle != null) Text(subtitle, color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("sheet:subtitle"))
        }
        if (undo) {
            HeadIcon(Ic.Undo, stringResource(R.string.app_undo), state.undoCount > 0, "sheet:undo") { state.undoRedo?.invoke(true) }
            HeadIcon(Ic.Redo, stringResource(R.string.app_redo), state.redoCount > 0, "sheet:redo") { state.undoRedo?.invoke(false) }
        }
        val src = remember { MutableInteractionSource() }
        Box(
            Modifier.height(48.dp).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onDone)
                .testTag("sheet:done").padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.pressPop(src, 0.9f).height(36.dp).clip(RoundedCornerShape(18.dp)).background(K.SurfaceHighest).padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.properties_done), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

/** A round button of the sheet: 36 dp to see, 48 dp to touch. */
@Composable
private fun HeadIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.88f).size(36.dp).clip(CircleShape).background(K.SurfaceHighest), contentAlignment = Alignment.Center) {
            Icon(icon, desc, tint = if (enabled) K.OnSurface else K.Outline, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * The sheet's tools in one row across (all of them – it scrolls, fading at the edge where there are more): the name in
 * a pill, the selected one in the accent, a dot on the tools in use; each 48 dp high to touch. A long press tells what
 * a tool does.
 */
@Composable
internal fun ClipToolRow(tabs: List<ToolTab>, selected: Int, onSelect: (Int) -> Unit) {
    val haptics = rememberHaptics()
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().height(48.dp).fadingEdges(scroll, horizontal = true, length = 28.dp).horizontalScroll(scroll)
            .padding(horizontal = 12.dp).testTag("clipTools"),
        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
    ) {
        for ((i, t) in tabs.withIndex()) {
            val on = i == selected
            val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "ctb")
            val fg by animateColorAsState(if (on) K.OnPrimary else K.OnSurface, label = "ctf")
            Box(
                Modifier.inRowViewWhen(on, scroll, 28.dp).fillMaxHeight()
                    .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab,
                        onLongClick = longHelp(t.label, HelpTexts.of(t.tag))) { if (!on) haptics.tick(); onSelect(i) }
                    .semantics { this.selected = on }
                    .testTag(t.tag),
                contentAlignment = Alignment.Center,
            ) {
                Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(bg).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(t.label, color = fg, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false)
                    if (t.marked) {
                        Spacer(Modifier.width(6.dp))
                        Box(Modifier.size(6.dp).clip(CircleShape).background(if (on) K.OnPrimary else K.Primary).testTag("${t.tag}:used"))
                    }
                }
            }
        }
    }
}

/**
 * Values or Graph (null: the tool has no curves – no switch) and the playhead's time in the clip. Graph only swaps the
 * sheet's content: the picture above keeps its size.
 */
@Composable
internal fun ClipModeRow(graph: Boolean?, onGraph: (Boolean) -> Unit, time: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (graph != null) {
            SegButton(stringResource(R.string.clipsheet_values), !graph, "propMode:values") { onGraph(false) }
            Spacer(Modifier.width(6.dp))
            SegButton(stringResource(R.string.clipsheet_graph), graph, "propMode:graph") { onGraph(true) }
        }
        Box(Modifier.weight(1f).padding(start = 8.dp), contentAlignment = Alignment.CenterEnd) { time() }
    }
}

/** One of Values and Graph: the chosen one lit with a check, the other outlined. */
@Composable
private fun SegButton(label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "seg")
    val fg = if (on) K.OnPrimary else K.OnSurface
    Box(
        Modifier.fillMaxHeight()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) { if (!on) { haptics.tick(); onClick() } }
            .semantics { selected = on }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Row(
            Modifier.height(34.dp).widthIn(min = 104.dp).clip(RoundedCornerShape(17.dp)).background(bg)
                .then(if (on) Modifier else Modifier.border(1.dp, K.OutlineVar, RoundedCornerShape(17.dp))).padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically,
        ) {
            if (on) { Icon(Ic.Check, null, tint = fg, modifier = Modifier.size(15.dp)); Spacer(Modifier.width(6.dp)) }
            Text(label, color = fg, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false)
        }
    }
}

/** A timecode without its hours while they are none (02:05 rather than 00:00:02:05), for a clip's short times. */
internal fun shortTc(sec: Float): String = formatTc(sec).let { if (it.startsWith("00:")) it.substring(3) else it }

/** Where the playhead is in the clip, as a whole timecode (its own restart scope: only it follows the playhead). */
@Composable
internal fun ClipTime(state: EditorState, start: Float, len: Float) {
    BasicText(
        formatTc((state.playhead - start).coerceIn(0f, len)),
        maxLines = 1, softWrap = false, color = { K.OnSurface },
        style = TextStyle(fontFamily = Type.Mono, letterSpacing = 0.sp, fontSize = 12.sp, fontWeight = FontWeight.SemiBold),
        autoSize = TextAutoSize.StepBased(minFontSize = 8.sp, maxFontSize = 12.sp, stepSize = 0.5.sp),
        modifier = Modifier.testTag("props:tc"),
    )
}

/**
 * Two sliders side by side (left and right …), or one above the other when [stack] – and always in the clip sheet,
 * where each value has a row of its own.
 */
@Composable
internal fun SliderPair(stack: Boolean, a: @Composable () -> Unit, b: @Composable () -> Unit) {
    if (stack || LocalClipSheet.current) { a(); b(); return }
    Row(Modifier.fillMaxWidth()) {
        CompositionLocalProvider(LocalSliderInset provides 12.dp) {
            Box(Modifier.weight(1f).padding(start = 4.dp)) { a() }
            Box(Modifier.weight(1f).padding(end = 4.dp)) { b() }
        }
    }
}

/** A property in the clip sheet's graph: its name, its keyframes, and its value at the playhead as the sliders say it. */
internal class GraphEntry(val label: String, val anim: AnimUi, val value: () -> String)

/** A tool's properties in the graph (Position: position, scale, rotation; Blend: opacity …), under the tool's name. */
internal class GraphGroup(val key: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val entries: List<GraphEntry>)

/** The graph's column of names, beside the lanes (and the value scale beside the open curve). */
private val GRAPH_NAMES = 100.dp

/** The lanes and the curve end this far before the sheet's padding: a keyframe at the clip's end can still be taken. */
private val SHEET_TRAIL = 10.dp

/**
 * The clip sheet's Graph. Over it: which properties (all animated ones, from every tool of the sheet, or one tool's),
 * Fit (the whole clip, the values to the keyframes – only the view changes) and − + (the time). Then one time axis for
 * all: the ruler and a lane per property (its name and keyframes), the chosen one's curve open under its lane (drag its
 * points and handles; one finger beside them moves the view, two pinch it). A tap on a lane chooses the property and
 * the time. At the bottom, kept in view: the chosen property at the playhead, the keyframe before, add or remove one
 * here, the one after, and how it eases on.
 */
@Composable
internal fun ClipGraph(groups: List<GraphGroup>, tool: String, modifier: Modifier = Modifier) {
    val all = groups.flatMap { it.entries }
    if (all.isEmpty()) return
    val haptics = rememberHaptics()
    val view = all.first().anim.view
    val toolGroup = groups.firstOrNull { it.key == tool } ?: groups.first()
    fun firstOf(g: GraphGroup) = (g.entries.firstOrNull { it.anim.animated } ?: g.entries.first()).anim.key
    // which properties: null = all animated (when there are any), else a tool's
    var filter by remember(view) { mutableStateOf(if (all.any { it.anim.animated }) null else toolGroup.key) }
    // (the property whose graph button was tapped in Values, else the tool's first)
    var chosen by remember(view) { mutableStateOf(view.graphs.firstOrNull { k -> toolGroup.entries.any { it.anim.key == k } } ?: firstOf(toolGroup)) }
    // another tool chosen: its property, and its properties if one tool's are shown
    var lastTool by remember(view) { mutableStateOf(tool) }
    if (tool != lastTool) {
        lastTool = tool
        chosen = firstOf(toolGroup)
        if (filter != null) filter = toolGroup.key
        view.graphs = all.firstOrNull { it.anim.key == chosen }?.takeIf { it.anim.onValue != null }?.let { setOf(it.anim.key) } ?: emptySet()
    }
    val sel = all.firstOrNull { it.anim.key == chosen } ?: toolGroup.entries.first()
    val shown: List<Pair<GraphGroup, List<GraphEntry>>> = when (val f = filter) {
        null -> groups.map { g -> g to g.entries.filter { it.anim.animated || it.anim.key == sel.anim.key } }.filter { it.second.isNotEmpty() }
        else -> (groups.firstOrNull { it.key == f } ?: toolGroup).let { listOf(it to it.entries) }
    }
    // the chosen property's curve is open (its keyframe's menu or its name can close it)
    LaunchedEffect(view) { view.graphs = if (sel.anim.onValue != null) setOf(sel.anim.key) else emptySet() }
    fun choose(e: GraphEntry) {
        if (e.anim.key == chosen) return
        chosen = e.anim.key
        view.graphs = if (e.anim.onValue != null) setOf(e.anim.key) else emptySet()
    }
    // the open graph is brought into sight
    val inSight = remember { androidx.compose.foundation.relocation.BringIntoViewRequester() }
    LaunchedEffect(sel.anim.key, sel.anim.animated) {
        if (!sel.anim.animated) return@LaunchedEffect
        kotlinx.coroutines.delay(320)
        inSight.bringIntoView()
    }
    // the chosen curve over the whole sheet: back (or another double tap in it) shows the lanes again; it ends when
    // its keyframes go (an undo) or the sheet closes
    LaunchedEffect(sel.anim.key, sel.anim.animated) { if (!sel.anim.animated || sel.anim.onValue == null) view.big = false }
    androidx.compose.runtime.DisposableEffect(view) { onDispose { view.big = false } }
    androidx.activity.compose.BackHandler(enabled = view.big) { haptics.tick(); view.big = false }
    Column(modifier) {
        GraphTop(groups, filter, view, sel.anim, onFilter = { haptics.tick(); filter = it }, big = if (view.big) sel.label else null)
        GraphRuler(sel.anim)
        if (view.big) {
            androidx.compose.foundation.layout.BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().sheetCard().graphLines(sel.anim) { size.height }.testTag("graph:big"),
            ) {
                KfGraph(sel.anim, lead = GRAPH_NAMES, height = (maxHeight - 10.dp).coerceAtLeast(80.dp), modifier = Modifier.padding(top = 6.dp),
                    zoomStrip = false, trail = SHEET_TRAIL, playhead = false, onDoubleTap = { view.big = false })
            }
            GraphKeyBar(sel)
            return@Column
        }
        // (where the last lane or curve ends in the list: the playhead's line stops there)
        var lanesEnd by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        Column(
            Modifier.weight(1f).fillMaxWidth().sheetCard().verticalScroll(rememberScrollState()).testTag("clipGraph")
                // one playhead across the lanes and the curve, down to the last of them (as on the ruler above them)
                .graphLines(sel.anim) { lanesEnd.toFloat() },
        ) {
            for ((gi, gs) in shown.withIndex()) {
                val (g, es) = gs
                // (the first tool's properties under no heading: the menu over them says which; the others under their tool)
                // (a tool with one curve has no heading: the curve's own name says it – Opacity, not Blend over it)
                if (gi > 0 && es.size > 1) Row(
                    Modifier.fillMaxWidth().height(26.dp).rowLine().padding(horizontal = 16.dp).testTag("graphGroup:${g.key}"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(g.icon, null, tint = K.OnSurfaceVar, modifier = Modifier.size(13.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(g.label, color = K.OnSurfaceVar, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
                for (e in es) {
                    val on = e.anim.key == sel.anim.key
                    val open = e.anim.onValue != null && e.anim.animated && e.anim.key in view.graphs
                    Row(Modifier.fillMaxWidth().height(34.dp).rowLine().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        val curve = e.anim.onValue != null
                        Box(
                            Modifier.width(GRAPH_NAMES).fillMaxHeight()
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) {
                                    haptics.tick()
                                    // the chosen one's name again: its curve closes (or opens), keyframes or not
                                    if (on) view.graphs = if (e.anim.key in view.graphs || !curve) emptySet() else setOf(e.anim.key)
                                    else choose(e)
                                }
                                .semantics { selected = on }.padding(end = 8.dp).testTag("kfgraph:${e.anim.key}"),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            val chev = if (open) Ic.ChevronDown else Ic.ChevronRight
                            if (on) Row(
                                Modifier.clip(RoundedCornerShape(8.dp)).background(K.Primary).padding(horizontal = 6.dp, vertical = 3.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Icon(Ic.Stopwatch, null, tint = K.OnPrimary, modifier = Modifier.size(12.dp))
                                Spacer(Modifier.width(4.dp))
                                BasicText(e.label, maxLines = 1, softWrap = false, color = { K.OnPrimary },
                                    style = TextStyle(fontSize = 11.5.sp, fontWeight = FontWeight.Bold, fontFamily = Type.Plain),
                                    autoSize = TextAutoSize.StepBased(minFontSize = 8.5.sp, maxFontSize = 11.5.sp, stepSize = 0.5.sp),
                                    modifier = Modifier.weight(1f, fill = false))
                                if (curve) { Spacer(Modifier.width(2.dp)); Icon(chev, null, tint = K.OnPrimary, modifier = Modifier.size(12.dp)) }
                            } else Row(verticalAlignment = Alignment.CenterVertically) {
                                if (curve) Icon(chev, null, tint = K.OnSurfaceVar, modifier = Modifier.size(12.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(e.label, color = K.OnSurfaceVar, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                        LaneTrack(e.anim, Modifier.weight(1f), bare = true, onPick = { choose(e) })
                        Spacer(Modifier.width(SHEET_TRAIL))
                    }
                    AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        // (a double tap in it: this curve over the whole sheet)
                        KfGraph(e.anim, lead = GRAPH_NAMES, height = 104.dp,
                            modifier = if (on) Modifier.bringIntoViewRequester(inSight) else Modifier,
                            zoomStrip = false, trail = SHEET_TRAIL, playhead = false, onDoubleTap = { choose(e); view.big = true })
                    }
                }
            }
            Spacer(Modifier.height(0.dp).onPlaced { lanesEnd = it.positionInParent().y.toInt() })
            if (!sel.anim.animated) Text(stringResource(R.string.clipsheet_no_keys), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("graph:noKeys"))
            Spacer(Modifier.height(8.dp))
        }
        GraphKeyBar(sel)
    }
}

/**
 * Over the graph's lanes and curves, down to [end] px: the playhead's line, and – while a dragged keyframe has caught on
 * another one's time – a line there.
 */
private fun Modifier.graphLines(anim: AnimUi, end: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Float): Modifier = drawWithContent {
    drawContent()
    val v = anim.view
    val left = 16.dp.toPx() + GRAPH_NAMES.toPx()
    val w = size.width - left - 16.dp.toPx() - SHEET_TRAIL.toPx()
    fun x(f: Float) = left + (f - v.a) / (v.b - v.a) * w
    val f = anim.frac(anim.playhead)
    if (f in v.a..v.b) drawRect(K.OnSurface, Offset(x(f) - 1.dp.toPx(), 0f), Size(2.dp.toPx(), end()))
    v.snapAt?.let { t ->
        val sf = anim.frac(t)
        if (sf in v.a..v.b) drawRect(K.Primary, Offset(x(sf) - 0.75f.dp.toPx(), 0f), Size(1.5f.dp.toPx(), end()))
    }
}

/**
 * The clip sheet's parts on a lighter card over the darker sheet (as the panels before it): drawn behind, so what is on
 * it keeps its place – 6 dp in from the sheet's sides.
 */
internal fun Modifier.sheetCard(): Modifier = drawBehind {
    val ix = 6.dp.toPx()
    drawRoundRect(K.Surface, Offset(ix, 0f), Size(size.width - 2 * ix, size.height), CornerRadius(20.dp.toPx()))
}

/** A thin line under a row of the graph (as wide as the rows' padding leaves). */
private fun Modifier.rowLine(): Modifier = drawBehind {
    val x = 16.dp.toPx()
    drawRect(K.OutlineVar.copy(alpha = 0.45f), Offset(x, size.height - 1f), Size(size.width - 2 * x, 1f))
}

/** Over the graph: which properties (a menu), Fit, and the time zoom out and in – each 48 dp to touch. */
@Composable
private fun GraphTop(groups: List<GraphGroup>, filter: String?, view: KfView, anim: AnimUi, onFilter: (String?) -> Unit,
                     /** The curve over the whole sheet: its property's name, with back to the lanes, instead of the menu. */
                     big: String? = null) {
    val haptics = rememberHaptics()
    var menu by remember { mutableStateOf(false) }
    val allLabel = stringResource(R.string.clipsheet_all_animated)
    Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (big != null) Box(Modifier.weight(1f)) {
            val backDesc = stringResource(R.string.clipsheet_graph_back)
            Box(
                Modifier.height(48.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button) { haptics.tick(); view.big = false }
                    .semantics { contentDescription = backDesc }.testTag("graph:back"),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(K.Primary).padding(start = 8.dp, end = 14.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Ic.Back, null, tint = K.OnPrimary, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text(big, color = K.OnPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        } else Box(Modifier.weight(1f)) {
            Box(
                Modifier.height(48.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button) { haptics.tick(); menu = true }
                    .testTag("graph:filter"),
                contentAlignment = Alignment.CenterStart,
            ) {
                Row(Modifier.height(36.dp).clip(RoundedCornerShape(18.dp)).background(K.SurfaceHigh).padding(start = 14.dp, end = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(groups.firstOrNull { it.key == filter }?.label ?: allLabel, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    Spacer(Modifier.width(6.dp))
                    Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(16.dp))
                }
            }
            androidx.compose.material3.DropdownMenu(menu, { menu = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                for ((key, label) in listOf<Pair<String?, String>>(null to allLabel) + groups.map { it.key to it.label }) {
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(label, color = K.OnSurface, fontSize = 14.sp) },
                        trailingIcon = { if (key == filter) Icon(Ic.Check, null, tint = K.Primary, modifier = Modifier.size(18.dp)) },
                        onClick = { menu = false; onFilter(key) },
                        modifier = Modifier.semantics { selected = key == filter }.testTag("graphFilter:${key ?: "all"}"),
                    )
                }
            }
        }
        val fitSrc = remember { MutableInteractionSource() }
        Box(
            Modifier.height(48.dp).clickable(interactionSource = fitSrc, indication = null, role = Role.Button) { haptics.confirm(); view.fit() }
                .testTag("graph:fit").padding(horizontal = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.pressPop(fitSrc, 0.9f).height(36.dp).clip(RoundedCornerShape(18.dp)).background(K.SurfaceHigh).padding(horizontal = 14.dp),
                contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.clipsheet_fit), color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        // (the time zooms around the playhead while it is in view, else around the middle)
        fun zoom(by: Float) {
            haptics.tick()
            val f = anim.frac(anim.playhead).takeIf { it in view.a..view.b } ?: ((view.a + view.b) / 2)
            view.zoomAround(f, by)
        }
        BarButton(Ic.Minus, stringResource(R.string.clipsheet_zoom_out), view.zoomed, "graph:zoomOut", size = 36.dp) { zoom(1 / 1.5f) }
        BarButton(Ic.Plus, stringResource(R.string.clipsheet_zoom_in), view.b - view.a > KfView.MIN_SPAN + 1e-4f, "graph:zoomIn", size = 36.dp) { zoom(1.5f) }
    }
}

/** A round button: [size] to see, 48 dp to touch. */
@Composable
private fun BarButton(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, tag: String,
                      size: Dp = 40.dp, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.88f).size(size).clip(CircleShape).background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
            Icon(icon, desc, tint = if (enabled) K.OnSurface else K.Outline, modifier = Modifier.size(18.dp))
        }
    }
}

/** A ruler label at clip time [t] with labels [step] seconds apart: minutes and seconds, the frame too below a second. */
internal fun rulerLabel(t: Float, step: Float): String {
    val tc = formatTc(t)
    return if (step < 1f) shortTc(t) else if (tc.startsWith("00:")) tc.substring(3, 8) else tc.substring(0, 8)
}

/** The ruler's step: the shortest of the usual ones that leaves at most about four labels across [span] seconds. */
internal fun rulerStep(span: Float): Float =
    listOf(0.04f, 0.1f, 0.2f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f, 600f, 1800f, 3600f).firstOrNull { it >= span / 4.5f } ?: 3600f

/**
 * Over the lanes: the clip's times through their zoom (labels with ticks between), the playhead as a dot with its line.
 * A tap or a drag along it puts the playhead there.
 */
@Composable
private fun GraphRuler(anim: AnimUi) {
    val a by rememberUpdatedState(anim)
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(170, 195, 198, 208) } }
    Row(Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.width(GRAPH_NAMES))
        Canvas(
            Modifier.weight(1f).fillMaxHeight().testTag("graph:ruler")
                .pointerInput(Unit) {
                    fun go(x: Float) {
                        val v = a.view
                        a.onJump(a.clipStart + (v.a + (x / size.width).coerceIn(0f, 1f) * (v.b - v.a)) * (a.clipEnd - a.clipStart))
                    }
                    detectTapGestures { go(it.x) }
                }
                .pointerInput(Unit) {
                    fun go(x: Float) {
                        val v = a.view
                        a.onJump(a.clipStart + (v.a + (x / size.width).coerceIn(0f, 1f) * (v.b - v.a)) * (a.clipEnd - a.clipStart))
                    }
                    detectHorizontalDragGestures(onDragStart = { go(it.x) }) { ch, _ -> ch.consume(); go(ch.position.x) }
                },
        ) {
            val len = (anim.clipEnd - anim.clipStart).coerceAtLeast(0.01f)
            val v = anim.view
            val t0 = v.a * len; val t1 = v.b * len
            fun x(t: Float) = (t - t0) / (t1 - t0) * size.width
            val step = rulerStep(t1 - t0)
            paint.textSize = 10.sp.toPx()
            Type.monoTypeface?.let { paint.typeface = it }
            val tick = K.OutlineVar
            val bottom = size.height
            // ticks a quarter of a step apart, longer at the labels; a label whose tick is just past an edge stays (kept
            // inside), so it doesn't come and go while the view moves a hair
            val minor = step / 4f
            val reach = 24.dp.toPx() / size.width * (t1 - t0)
            var k = kotlin.math.ceil((t0 - reach) / minor).toInt()
            while (k * minor <= t1 + reach + 1e-4f) {
                val tx = x(k * minor)
                val major = k % 4 == 0
                val inside = tx >= -0.5f && tx <= size.width + 0.5f
                if (inside) drawRect(tick, Offset(tx - 0.5f, bottom - (if (major) 6 else 3).dp.toPx()), Size(1f, (if (major) 6 else 3).dp.toPx()))
                // (not before the clip's start or past its end)
                if (major && k * minor >= -1e-4f && k * minor <= len + 1e-4f) {
                    val label = rulerLabel(k * minor, step)
                    val w = paint.measureText(label)
                    drawContext.canvas.nativeCanvas.drawText(label, (tx - w / 2).coerceIn(0f, size.width - w), 11.sp.toPx(), paint)
                }
                k++
            }
            val ph = x(anim.frac(anim.playhead) * len)
            if (ph in 0f..size.width) {
                val dot = bottom - 8.dp.toPx()
                drawRect(K.OnSurface, Offset(ph - 1.dp.toPx(), dot), Size(2.dp.toPx(), bottom - dot))
                drawCircle(K.OnSurface, 4.dp.toPx(), Offset(ph, dot))
            }
        }
        Spacer(Modifier.width(SHEET_TRAIL))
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
 * The chosen property at the playhead (its name, its value), the keyframe before, add (+) or remove (−) the one here,
 * the one after, and how the keyframe here eases on – a menu of the five the keyframe's menu has; faded while none is here.
 */
@Composable
private fun GraphKeyBar(sel: GraphEntry) {
    val anim = sel.anim
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val here by remember { derivedStateOf { a.atPlayhead } }
    val prev by remember { derivedStateOf { a.prev } }
    val next by remember { derivedStateOf { a.next } }
    Row(Modifier.fillMaxWidth().height(60.dp).padding(start = 16.dp, end = 8.dp).testTag("graph:keyBar"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 4.dp).testTag("graph:value")) {
            Text(sel.label, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            BasicText(
                sel.value(), maxLines = 1, softWrap = false, color = { K.OnSurface },
                style = TextStyle(fontSize = 14.sp, fontWeight = FontWeight.Bold, fontFamily = Type.Plain, fontFeatureSettings = "tnum"),
                autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 14.sp, stepSize = 0.5.sp),
            )
        }
        BarButton(Ic.KfPrev, stringResource(R.string.keyframeui_prev_keyframe), prev != null, "kfprev:${anim.key}") {
            prev?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) }
        }
        BarButton(if (here != null) Ic.Minus else Ic.Plus,
            stringResource(if (here != null) R.string.keyframeui_remove_keyframe else R.string.keyframeui_add_keyframe), true, "kf:${anim.key}") {
            haptics.confirm(); anim.onKey()
        }
        BarButton(Ic.KfNext, stringResource(R.string.keyframeui_next_keyframe), next != null, "kfnext:${anim.key}") {
            next?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) }
        }
        val onEase = anim.onEase
        if (onEase != null) {
            var menu by remember { mutableStateOf(false) }
            // (a reversed clip's ease in and out show as the timeline plays them)
            val cur = here?.let { KfEase.timeline(KfEase.of(it.interp), anim.reversed) }
            val name = EASES.firstOrNull { it.first == cur }?.let { stringResource(it.second) } ?: "–"
            Box {
                Box(
                    Modifier.height(48.dp).clickable(enabled = here != null, interactionSource = remember { MutableInteractionSource() }, indication = null,
                        role = Role.Button) { haptics.tick(); menu = true }
                        .graphicsLayer { alpha = if (here != null) 1f else 0.45f }.testTag("graph:ease").padding(start = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(Modifier.height(36.dp).widthIn(max = 136.dp).clip(RoundedCornerShape(18.dp)).background(K.SurfaceHigh).padding(start = 12.dp, end = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            stringResource(R.string.clipsheet_ease, name), maxLines = 1, softWrap = false, color = { K.OnSurface },
                            style = TextStyle(fontSize = 12.sp, fontWeight = FontWeight.SemiBold, fontFamily = Type.Plain),
                            autoSize = TextAutoSize.StepBased(minFontSize = 8.5.sp, maxFontSize = 12.sp, stepSize = 0.5.sp),
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(4.dp))
                        Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(14.dp))
                    }
                }
                androidx.compose.material3.DropdownMenu(menu && here != null, { menu = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                    for ((ease, label) in EASES) {
                        val on = ease == cur
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(label), color = K.OnSurface, fontSize = 14.sp) },
                            leadingIcon = { EaseIcon(ease, on, anim.reversed) },
                            trailingIcon = { if (on) Icon(Ic.Check, null, tint = K.Primary, modifier = Modifier.size(18.dp)) },
                            onClick = { menu = false; here?.let { k -> haptics.confirm(); onEase(k, KfEase.timeline(ease, anim.reversed)) } },
                            modifier = Modifier.semantics { selected = on }.testTag("graphEase:$ease"),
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
