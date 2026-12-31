package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.graphics.toArgb
import kotlin.math.abs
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.compositeOver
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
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
 * A clip's name where there is little room: without its file's extension – cut in the middle, the end that is left is
 * then the digits that tell takes apart, not ".mp4".
 */
internal fun shownName(name: String): String = name.replace(Regex("(?<=.)\\.(?=[A-Za-z0-9]*[A-Za-z])[A-Za-z0-9]{2,5}$"), "")

/**
 * The clip sheet's head: what it is (the title emphasized), and of which clip under it; undo and redo – plain icons –
 * where the floating bar has stepped aside for the sheet ([undo]: portrait – sideways the bar stays under the picture),
 * and Done, the one filled button (tonal). Every button 48 dp to touch.
 */
@Composable
internal fun ClipSheetHead(title: String, subtitle: String?, state: EditorState, undo: Boolean, length: String? = null, onDone: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 4.dp), verticalArrangement = Arrangement.Center) {
            // (cut in the middle: takes from one camera differ in their last digits)
            Text(shownName(title), color = K.OnSurface, fontSize = 23.sp, lineHeight = 27.sp, fontFamily = Type.Heavy, maxLines = 1, softWrap = false, overflow = TextOverflow.MiddleEllipsis,
                modifier = Modifier.testTag("sheet:title"))
            if (subtitle != null) Row {
                Text(shownName(subtitle), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.MiddleEllipsis,
                    modifier = Modifier.weight(1f, fill = false).testTag("sheet:subtitle"))
                if (length != null) Text(" · $length", color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, softWrap = false)
            }
        }
        if (undo) {
            HeadIcon(Ic.Undo, stringResource(R.string.app_undo), state.canUndo, "sheet:undo") { state.undoRedo?.invoke(true) }
            HeadIcon(Ic.Redo, stringResource(R.string.app_redo), state.redoCount > 0, "sheet:redo") { state.undoRedo?.invoke(false) }
        }
        val src = remember { MutableInteractionSource() }
        Box(
            Modifier.height(48.dp).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onDone)
                .testTag("sheet:done").padding(start = 4.dp, end = 2.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.pressPop(src, 0.9f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(K.PrimaryContainer).padding(horizontal = 20.dp),
                contentAlignment = Alignment.Center) {
                Text(stringResource(R.string.properties_done), color = K.PrimarySoft, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            }
        }
    }
}

/** A plain icon button of the sheet's head: the icon alone, 48 dp to touch. */
@Composable
private fun HeadIcon(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.84f).size(40.dp), contentAlignment = Alignment.Center) {
            Icon(icon, desc, tint = if (enabled) K.OnSurface else K.Outline.copy(alpha = 0.6f), modifier = Modifier.size(22.dp))
        }
    }
}

/**
 * The sheet's tools as tabs in one row across (all of them – it scrolls, fading at the edge where there are more): the
 * chosen one's name in the accent with a short bar under it, the others quiet; a dot on the tools in use; each 48 dp
 * high to touch. A long press tells what a tool does. [end] sits after the tabs (Values | Graph), a line under them all.
 */
@Composable
internal fun ClipToolRow(tabs: List<ToolTab>, selected: Int, onSelect: (Int) -> Unit, end: @Composable () -> Unit = {}) {
    val haptics = rememberHaptics()
    val scroll = rememberScrollState()
    Row(
        Modifier.fillMaxWidth().height(52.dp).drawBehind {
            drawRect(K.OutlineVar.copy(alpha = 0.55f), Offset(0f, size.height - 1.dp.toPx()), Size(size.width, 1.dp.toPx()))
        }.padding(end = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).fillMaxHeight().fadingEdges(scroll, horizontal = true, length = 28.dp).horizontalScroll(scroll)
                .padding(horizontal = 6.dp).testTag("clipTools"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for ((i, t) in tabs.withIndex()) {
                val on = i == selected
                val fg by animateColorAsState(if (on) K.Primary else K.OnSurfaceVar, label = "ctf")
                val bar by androidx.compose.animation.core.animateFloatAsState(if (on) 1f else 0f, label = "ctbar")
                Box(
                    Modifier.inRowViewWhen(on, scroll, 28.dp).fillMaxHeight()
                        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab,
                            onLongClick = longHelp(t.label, HelpTexts.of(t.tag))) { if (!on) haptics.tick(); onSelect(i) }
                        .semantics { this.selected = on }
                        .testTag(t.tag)
                        // the chosen tab's bar: 3 dp, round on top, as wide as its name (it grows in when chosen)
                        .drawBehind {
                            if (bar > 0f) {
                                val inset = 12.dp.toPx()
                                val w = (size.width - 2 * inset) * bar
                                val h = 3.dp.toPx()
                                val r = CornerRadius(h, h)
                                drawPath(androidx.compose.ui.graphics.Path().apply {
                                    addRoundRect(androidx.compose.ui.geometry.RoundRect(
                                        androidx.compose.ui.geometry.Rect((size.width - w) / 2, size.height - h, (size.width + w) / 2, size.height),
                                        topLeft = r, topRight = r))
                                }, K.Primary)
                            }
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(t.label, color = fg, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1, softWrap = false)
                        if (t.marked) {
                            Spacer(Modifier.width(5.dp))
                            Box(Modifier.size(6.dp).clip(CircleShape).background(K.Primary).testTag("${t.tag}:used"))
                        }
                    }
                }
            }
        }
        end()
    }
}

/**
 * Values | Graph as two connected icon buttons (the chosen one round and filled, the other with its inner corners
 * squarer – the shape follows the choice). Graph only swaps the sheet's content: the picture above keeps its size.
 */
@Composable
internal fun ClipModeToggle(graph: Boolean, onGraph: (Boolean) -> Unit,
                            /** The tool has no curves: Graph dimmed and not taken – the toggle keeps its place, the tabs don't move. */
                            hasGraph: Boolean = true) {
    // (each 48 dp to touch, the faces 46 dp: 2 dp apart)
    Row(Modifier.padding(start = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        ModeButton(Ic.Sliders, stringResource(R.string.clipsheet_values), !graph, left = true, "propMode:values") { onGraph(false) }
        ModeButton(Ic.Curve, stringResource(R.string.clipsheet_graph), graph, left = false, "propMode:graph", enabled = hasGraph) { onGraph(true) }
    }
}

/** One of Values and Graph: 46 × 40 to see, 48 × 48 to touch. */
@Composable
private fun ModeButton(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, on: Boolean, left: Boolean, tag: String,
                       enabled: Boolean = true, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "modebg")
    val fg by animateColorAsState(if (on) K.OnPrimary else K.OnSurface, label = "modefg")
    // inner corners: 8 dp apart from the other, 20 (round) when chosen
    val inner by androidx.compose.animation.core.animateDpAsState(if (on) 20.dp else 8.dp, label = "modeshape")
    val shape = if (left) RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = inner, bottomEnd = inner)
        else RoundedCornerShape(topStart = inner, bottomStart = inner, topEnd = 20.dp, bottomEnd = 20.dp)
    Box(
        Modifier.size(48.dp).alpha(if (enabled) 1f else 0.38f)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Tab) { if (!on) { haptics.tick(); onClick() } }
            .semantics { selected = on; contentDescription = label }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.9f).size(46.dp, 40.dp).clip(shape).background(bg), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
        }
    }
}

/** A timecode without its hours while they are none (02:05 rather than 00:00:02:05), for a clip's short times. */
internal fun shortTc(sec: Float): String =
    // (to the nearest frame, as the ruler's labels: a playhead a hair short of its frame by float error names that frame)
    formatTcAt(sec.toDouble(), projectFps, nearest = true).let { if (it.startsWith("00:")) it.substring(3) else it }

/**
 * Where the playhead is in the clip, in a quiet pill (its own restart scope: only it follows the playhead) – after the
 * tabs of a sheet with no strip or ruler to carry it (a title's, a sound clip's Values).
 */
@Composable
internal fun ClipTime(state: EditorState, start: Float, len: Float) {
    Box(Modifier.padding(start = 6.dp).height(28.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh).padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center) {
        BasicText(
            shortTc((state.playhead - start).coerceIn(0f, len)),
            maxLines = 1, softWrap = false, color = { K.OnSurface },
            style = TextStyle(fontFamily = Type.Mono, letterSpacing = 0.sp, fontSize = 11.sp, fontWeight = FontWeight.SemiBold),
            modifier = Modifier.testTag("props:tc"),
        )
    }
}

/**
 * Where the playhead is in the clip, in the accent on the playhead itself (over the Values filmstrip): it moves with it,
 * kept inside at the ends; only it follows the playhead.
 */
@Composable
internal fun PlayheadTime(state: EditorState, start: Float, len: Float, modifier: Modifier = Modifier) {
    val l = len.coerceAtLeast(1e-3f)
    Box(modifier.layout { m, c ->
        val p = m.measure(c.copy(minWidth = 0, minHeight = 0))
        layout(c.maxWidth, c.maxHeight) {
            val f = ((state.playhead - start) / l).coerceIn(0f, 1f)
            val x = (c.maxWidth * f - p.width / 2f).roundToInt().coerceIn(0, (c.maxWidth - p.width).coerceAtLeast(0))
            p.place(x, (c.maxHeight - p.height) / 2)
        }
    }) {
        Box(Modifier.height(20.dp).clip(RoundedCornerShape(10.dp)).background(K.Primary).padding(horizontal = 7.dp), contentAlignment = Alignment.Center) {
            BasicText(
                shortTc((state.playhead - start).coerceIn(0f, len)), maxLines = 1, softWrap = false, color = { K.OnPrimary },
                style = TextStyle(fontFamily = Type.Mono, letterSpacing = 0.sp, fontSize = 10.5.sp, fontWeight = FontWeight.Bold),
                modifier = Modifier.testTag("props:tc"),
            )
        }
    }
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
internal class GraphEntry(
    val label: String, val anim: AnimUi,
    /** The values its curves show, by name (X | Y, a crop's sides …) – each in its curve's color ([graphColor]). */
    val parts: List<String> = emptyList(),
    /** At the playhead, as the sliders say it (several values: ", " between them, in [parts]' order). */
    val value: () -> String,
) {
    /** The name with its parts, plain (for the screen reader and where colors can't go). */
    val full: String get() = if (parts.isEmpty()) label else "$label ${parts.joinToString(" | ")}"

    /** The name with each part in its curve's color; the name itself in [base]. */
    fun colored(base: androidx.compose.ui.graphics.Color): androidx.compose.ui.text.AnnotatedString =
        androidx.compose.ui.text.buildAnnotatedString {
            withStyle(androidx.compose.ui.text.SpanStyle(color = base)) { append(label) }
            for ((i, p) in parts.withIndex()) {
                withStyle(androidx.compose.ui.text.SpanStyle(color = base)) { append(if (i == 0) " " else " | ") }
                withStyle(androidx.compose.ui.text.SpanStyle(color = graphColor(i))) { append(p) }
            }
        }

    /** [value] with each of its values in its curve's color (one value: as it is, in [base]). */
    fun coloredValue(base: androidx.compose.ui.graphics.Color): androidx.compose.ui.text.AnnotatedString {
        val vs = value().split(", ")
        return androidx.compose.ui.text.buildAnnotatedString {
            if (parts.size < 2 || vs.size != parts.size) { withStyle(androidx.compose.ui.text.SpanStyle(color = base)) { append(vs.joinToString(", ")) }; return@buildAnnotatedString }
            for ((i, v) in vs.withIndex()) {
                if (i > 0) withStyle(androidx.compose.ui.text.SpanStyle(color = base)) { append(", ") }
                withStyle(androidx.compose.ui.text.SpanStyle(color = graphColor(i))) { append(v) }
            }
        }
    }
}

/** A tool's properties in the graph (Position: position, scale, rotation; Blend: opacity …), under the tool's name. */
internal class GraphGroup(val key: String, val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector, val entries: List<GraphEntry>)

/** The graph's column of names, beside the lanes (and the value scale beside the open curve). */
private val GRAPH_NAMES = 100.dp

/** The curve over the whole sheet: no names beside it – only its value scale, so the curve takes the rest. */
private val GRAPH_SCALE_BIG = 60.dp

/** The lanes and the curve end this far before the sheet's padding: a keyframe at the clip's end can still be taken. */
private val SHEET_TRAIL = 10.dp

/**
 * The clip sheet's Graph: one time axis for every property of the sheet with a curve – the ruler (the playhead's time
 * on it; Fit in its corner while no curve is open) and a tile per property (its name and keyframes), the chosen one's
 * curve open under its name (drag its points up/down = value, sideways = time, and handles; one finger beside them moves
 * the view, two pinch it), its row carrying Fit and the curve over the whole sheet instead of its keyframes. A tap on a
 * lane chooses the property and the time (a drag there moves a keyframe or scrubs, choosing nothing). At the bottom,
 * kept in view: the chosen property at the playhead, the keyframe before, add or remove one here, the one after, and
 * how it eases on.
 */
@Composable
internal fun ClipGraph(groups: List<GraphGroup>, tool: String, modifier: Modifier = Modifier) {
    val all = groups.flatMap { it.entries }
    if (all.isEmpty()) return
    val haptics = rememberHaptics()
    val view = all.first().anim.view
    val toolGroup = groups.firstOrNull { it.key == tool } ?: groups.first()
    fun firstOf(g: GraphGroup) = (g.entries.firstOrNull { it.anim.animated } ?: g.entries.first()).anim.key
    // (the property whose graph button was tapped in Values, else the tool's first)
    var chosen by remember(view) { mutableStateOf(view.graphs.firstOrNull { k -> toolGroup.entries.any { it.anim.key == k } } ?: firstOf(toolGroup)) }
    // another tool chosen: its property
    var lastTool by remember(view) { mutableStateOf(tool) }
    if (tool != lastTool) {
        lastTool = tool
        view.clearSel()
        chosen = firstOf(toolGroup)
        view.graphs = all.firstOrNull { it.anim.key == chosen }?.takeIf { it.anim.onValue != null }?.let { setOf(it.anim.key) } ?: emptySet()
    }
    val sel = all.firstOrNull { it.anim.key == chosen } ?: toolGroup.entries.first()
    // every property of the sheet with a curve, animated or not, in the tools' order – each once (a title's opacity is
    // in two tools); no menu and no headings: the names say what they are
    val shown = all.distinctBy { it.anim.key }
    // the chosen property's curve is open (its keyframe's menu or its name can close it)
    LaunchedEffect(view) { view.graphs = if (sel.anim.onValue != null) setOf(sel.anim.key) else emptySet() }
    fun choose(e: GraphEntry) {
        if (e.anim.key == chosen) return
        view.clearSel()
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
    androidx.compose.runtime.DisposableEffect(view) { onDispose { view.big = false; view.clearSel() } }
    // the chosen keyframes: only those still there (an undo, a keyframe removed); a move took the choice along
    LaunchedEffect(sel.anim.key, sel.anim.keys) {
        if (view.selKey == sel.anim.key) view.select(sel.anim.key, view.chosen(sel.anim).map { it.t })
        else if (view.selKey != null) view.clearSel()
    }
    androidx.activity.compose.BackHandler(enabled = view.big) { haptics.tick(); view.big = false }
    Column(modifier) {
        // (over the whole sheet: back to the lanes and Fit over the curve; else Fit sits on the open property's row)
        if (view.big) GraphBigTop(view, sel.full)
        // (Fit rides on the open curve's row; with none open – all closed, or the chosen one without keyframes – it sits in
        // the ruler's corner, so the whole clip can always be brought back)
        val anyOpen = shown.any { it.anim.onValue != null && it.anim.animated && it.anim.key in view.graphs }
        GraphRuler(sel.anim, lead = if (view.big) GRAPH_SCALE_BIG else GRAPH_NAMES) { if (!view.big && !anyOpen) GraphViewButtons(view) }
        if (view.big) {
            androidx.compose.foundation.layout.BoxWithConstraints(
                Modifier.weight(1f).fillMaxWidth().laneTile(true, 20.dp, 20.dp).graphLines(sel.anim, lead = GRAPH_SCALE_BIG) { size.height }.testTag("graph:big"),
            ) {
                KfGraph(sel.anim, lead = GRAPH_SCALE_BIG, height = (maxHeight - 10.dp).coerceAtLeast(80.dp), modifier = Modifier.padding(top = 6.dp),
                    zoomStrip = false, trail = SHEET_TRAIL, playhead = false, onDoubleTap = { view.big = false }, choosing = true)
            }
            GraphKeyBar(sel)
            return@Column
        }
        // (where the last lane or curve ends in the list: the playhead's line stops there)
        var lanesEnd by remember { androidx.compose.runtime.mutableIntStateOf(0) }
        // (where Fit and the curve-over-the-sheet buttons are in the list: the playhead's line goes behind them)
        val list = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(2) }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()).testTag("clipGraph")
                .onPlaced { list[0] = it }
                // one playhead across the lanes and the curve, down to the last of them (as on the ruler above them)
                .graphLines(sel.anim, gap = {
                    val c = list[0]; val b = list[1]
                    if (c != null && b != null && c.isAttached && b.isAttached) c.localBoundingBoxOf(b) else null
                }) { lanesEnd.toFloat() },
        ) {
            // each property a tile of its own, 2 dp apart – the list's outer corners rounder; the chosen one tonal in the
            // accent, round all round (its shape follows the choice)
            for ((i, e) in shown.withIndex()) {
                val on = e.anim.key == sel.anim.key
                val open = e.anim.onValue != null && e.anim.animated && e.anim.key in view.graphs
                val curve = e.anim.onValue != null
                val top by androidx.compose.animation.core.animateDpAsState(if (on || i == 0) 20.dp else 4.dp, label = "tileTop")
                val bottom by androidx.compose.animation.core.animateDpAsState(if (on || i == shown.lastIndex) 20.dp else 4.dp, label = "tileBottom")
                if (i > 0) Spacer(Modifier.height(2.dp))
                Column(Modifier.fillMaxWidth().laneTile(on, top, bottom).testTag("graphTile:${e.anim.key}")) {
                    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            Modifier.width(GRAPH_NAMES).fillMaxHeight()
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab) {
                                    haptics.tick()
                                    // the chosen one's name again: its curve closes (or opens), keyframes or not
                                    if (on) { view.clearSel(); view.graphs = if (e.anim.key in view.graphs || !curve) emptySet() else setOf(e.anim.key) }
                                    else choose(e)
                                }
                                .semantics { selected = on }.padding(end = 6.dp).testTag("kfgraph:${e.anim.key}"),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            val chev = if (open) Ic.ChevronDown else Ic.ChevronRight
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (on) { Icon(Ic.Stopwatch, null, tint = K.Primary, modifier = Modifier.size(15.dp)); Spacer(Modifier.width(5.dp)) }
                                else if (curve) { Icon(chev, null, tint = K.OnSurfaceVar, modifier = Modifier.size(13.dp)); Spacer(Modifier.width(5.dp)) }
                                BasicText(e.colored(if (on) K.PrimarySoft else K.OnSurfaceVar), maxLines = 1, softWrap = false,
                                    style = TextStyle(fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, fontFamily = Type.Plain),
                                    autoSize = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 13.sp, stepSize = 0.5.sp),
                                    modifier = Modifier.weight(1f, fill = false))
                                if (on && curve) { Spacer(Modifier.width(3.dp)); Icon(chev, null, tint = K.PrimarySoft, modifier = Modifier.size(13.dp)) }
                            }
                        }
                        // (the open curve shows its keyframes: its row keeps the time – a tap there goes to it, on a
                        // keyframe near it – and carries Fit and the curve over the whole sheet at its end)
                        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                            LaneTrack(e.anim, Modifier.fillMaxWidth(), bare = true, keysShown = !open, onPick = { choose(e) })
                            if (open) Box(Modifier.onPlaced { list[1] = it }) { GraphViewButtons(view) { choose(e); haptics.tick(); view.big = true } }
                        }
                        Spacer(Modifier.width(SHEET_TRAIL))
                    }
                    AnimatedVisibility(open, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
                        // (a double tap in it: this curve over the whole sheet)
                        KfGraph(e.anim, lead = GRAPH_NAMES, height = 112.dp,
                            modifier = (if (on) Modifier.bringIntoViewRequester(inSight) else Modifier).padding(bottom = 8.dp),
                            zoomStrip = false, trail = SHEET_TRAIL, playhead = false, onDoubleTap = { choose(e); view.big = true }, choosing = true)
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
private fun Modifier.graphLines(anim: AnimUi, lead: Dp = GRAPH_NAMES, gap: () -> androidx.compose.ui.geometry.Rect? = { null },
                                end: androidx.compose.ui.graphics.drawscope.DrawScope.() -> Float): Modifier = drawWithContent {
    drawContent()
    val v = anim.view
    val left = 16.dp.toPx() + lead.toPx()
    val w = size.width - left - 16.dp.toPx() - SHEET_TRAIL.toPx()
    fun x(f: Float) = left + (f - v.a) / (v.b - v.a) * w
    val bottom = end()
    // (behind the buttons on the open property's row: a line stops above them and goes on under them – the buttons are
    // 34 dp of their 48 dp to touch)
    val g0 = gap()?.let { it.copy(top = it.top + 7.dp.toPx(), bottom = it.bottom - 7.dp.toPx()) }
    fun line(lx: Float, lw: Float, col: androidx.compose.ui.graphics.Color) {
        val g = g0?.takeIf { lx + lw > it.left && lx < it.right }
        if (g == null) drawRect(col, Offset(lx, 0f), Size(lw, bottom))
        else {
            drawRect(col, Offset(lx, 0f), Size(lw, g.top.coerceIn(0f, bottom)))
            if (g.bottom < bottom) drawRect(col, Offset(lx, g.bottom), Size(lw, bottom - g.bottom))
        }
    }
    // the clip's start and end, on from the ruler's brackets (only where the view reaches them)
    val elw = 1.5f.dp.toPx()
    if (v.a <= 1e-4f) line(x(0f), elw, K.OnSurfaceVar.copy(alpha = 0.55f))
    if (v.b >= 1f - 1e-4f) line(x(1f) - elw, elw, K.OnSurfaceVar.copy(alpha = 0.55f))
    val f = anim.frac(anim.playhead)
    if (f in v.a..v.b) { val lw = 2.dp.toPx(); line(x(f) - lw / 2, lw, K.OnSurface) }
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

/**
 * A property's tile in the graph: drawn behind, 8 dp in from the sheet's sides (what is on it keeps its place) – the
 * sheet's lighter surface, the chosen one tonal in the accent; [top] and [bottom] its corners.
 */
private fun Modifier.laneTile(on: Boolean, top: Dp, bottom: Dp): Modifier = drawBehind {
    val ix = 8.dp.toPx()
    val t = CornerRadius(top.toPx()); val b = CornerRadius(bottom.toPx())
    drawPath(androidx.compose.ui.graphics.Path().apply {
        addRoundRect(androidx.compose.ui.geometry.RoundRect(androidx.compose.ui.geometry.Rect(ix, 0f, size.width - ix, size.height), t, t, b, b))
    }, if (on) K.PrimaryContainer.copy(alpha = 0.5f).compositeOver(K.Surface) else K.Surface)
}

/** Over the curve when it fills the sheet: back to the lanes (its property's name on it) and Fit – each 48 dp to touch. */
@Composable
private fun GraphBigTop(view: KfView, label: String) {
    val haptics = rememberHaptics()
    Row(Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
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
                    Text(label, color = K.OnPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        GraphViewButtons(view)
    }
}

/**
 * Fit (the whole clip in view, the open curve's values fitted to its keyframes) and – with [onFill] – the curve over the
 * whole sheet: two connected icon buttons, 48 dp to touch, the outer corners round.
 */
@Composable
private fun GraphViewButtons(view: KfView, onFill: (() -> Unit)? = null) {
    val haptics = rememberHaptics()
    // (each 48 dp to touch, the faces 46 dp: 2 dp apart)
    Row(verticalAlignment = Alignment.CenterVertically) {
        val fitShape = if (onFill != null) RoundedCornerShape(topStart = 17.dp, bottomStart = 17.dp, topEnd = 6.dp, bottomEnd = 6.dp) else RoundedCornerShape(17.dp)
        ViewButton(Ic.FitKeys, stringResource(R.string.clipsheet_fit), fitShape, "graph:fit") { haptics.confirm(); view.fit() }
        if (onFill != null) ViewButton(Ic.FillSheet, stringResource(R.string.clipsheet_fill), RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 17.dp, bottomEnd = 17.dp),
            "graph:fill", onFill)
    }
}

@Composable
private fun ViewButton(icon: androidx.compose.ui.graphics.vector.ImageVector, desc: String, shape: androidx.compose.ui.graphics.Shape, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.88f).size(46.dp, 34.dp).clip(shape).background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = K.OnSurface, modifier = Modifier.size(18.dp))
        }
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
    // (to the nearest frame: a tick's time in seconds can fall a hair before its frame at 29.97 fps)
    val tc = formatTcAt(t.toDouble(), projectFps, nearest = true)
    return if (step < 1f) (if (tc.startsWith("00:")) tc.substring(3) else tc) else if (tc.startsWith("00:")) tc.substring(3, 8) else tc.substring(0, 8)
}

/** The ruler's step: the shortest of the usual ones that leaves at most about four labels across [span] seconds. */
internal fun rulerStep(span: Float): Float =
    listOf(0.04f, 0.1f, 0.2f, 0.5f, 1f, 2f, 5f, 10f, 15f, 30f, 60f, 120f, 300f, 600f, 1800f, 3600f).firstOrNull { it >= span / 4.5f } ?: 3600f

/**
 * Over the lanes: the clip's times through their zoom (labels above, ticks between), and the playhead as a pill in the
 * accent with its time in the clip, its line going on down the lanes. A tap or a drag along it puts the playhead there;
 * near a keyframe (any property's) it catches on its time, with a tick.
 */
@Composable
private fun GraphRuler(anim: AnimUi, lead: Dp = GRAPH_NAMES,
                       /** In the corner beside it, over the names (Fit, while no curve is open to carry it). */
                       corner: @Composable () -> Unit = {}) {
    val a by rememberUpdatedState(anim)
    val haptics = rememberHaptics()
    val paint = remember { android.graphics.Paint().apply { isAntiAlias = true; color = android.graphics.Color.argb(170, 195, 198, 208) } }
    val pill = remember { android.graphics.Paint().apply { isAntiAlias = true; isFakeBoldText = true } }
    val edgePaint = remember { android.graphics.Paint().apply { isAntiAlias = true; isFakeBoldText = true } }
    Row(Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(lead), contentAlignment = Alignment.CenterStart) { corner() }
        Box(Modifier.weight(1f).fillMaxHeight()) {
        // (the time on the pill, for those who listen to the screen)
        RulerTime(anim, Modifier.matchParentSize())
        Canvas(
            Modifier.matchParentSize().testTag("graph:ruler")
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val v = a.view
                        val span = (a.clipEnd - a.clipStart).coerceAtLeast(0.01f)
                        fun tOf(x: Float) = a.clipStart + (v.a + (x / size.width).coerceIn(0f, 1f) * (v.b - v.a)) * span
                        fun xOf(t: Float) = ((t - a.clipStart) / span - v.a) / (v.b - v.a) * size.width
                        val stops = (v.snapTimes("") + a.keys.map { it.t }).filter { it >= a.clipStart && it <= a.clipEnd }.distinct()
                        var caught: Float? = null
                        fun go(x: Float) {
                            if (size.width <= 0) return
                            val near = stops.minByOrNull { abs(xOf(it) - x) }?.takeIf { abs(xOf(it) - x) <= 10.dp.toPx() }
                            if (near != null && near != caught) haptics.tick()
                            caught = near
                            // (on a whole frame, as the timeline puts it)
                            a.onJump(near ?: snapFrame(tOf(x)))
                        }
                        // a tap puts it there when the finger lifts; a drag along scrubs; a pull down is the sheet's (to close it)
                        var scrubbing = false
                        val slop = viewConfiguration.touchSlop
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) {
                                if (!scrubbing && !ev.isSystemCancel() && !ch.isConsumed) { ch.consume(); go(down.position.x) }
                                break
                            }
                            if (ch.isConsumed) break
                            if (!scrubbing) {
                                val d = ch.position - down.position
                                if (abs(d.y) > slop && abs(d.y) > abs(d.x)) break
                                if (abs(d.x) <= slop / 2) continue
                                scrubbing = true
                            }
                            if (ch.positionChanged()) { ch.consume(); go(ch.position.x) }
                        }
                    }
                },
        ) {
            if (size.width <= 0f) return@Canvas
            val len = (anim.clipEnd - anim.clipStart).coerceAtLeast(0.01f)
            val v = anim.view
            val t0 = v.a * len; val t1 = v.b * len
            fun x(t: Float) = (t - t0) / (t1 - t0) * size.width
            val step = rulerStep(t1 - t0)
            paint.textSize = 10.sp.toPx()
            Type.monoTypeface?.let { paint.typeface = it; pill.typeface = it; edgePaint.typeface = it }
            val tick = K.OutlineVar
            // labels on top, ticks under them, the playhead's pill in the lower half (down to the lanes)
            val labelBase = 14.dp.toPx()
            val tickBottom = 24.dp.toPx()
            // ticks a quarter of a step apart, longer at the labels; a label whose tick is just past an edge stays (kept
            // inside), so it doesn't come and go while the view moves a hair
            // (in timecode: at 29.97 fps a timecode second is 1.001 s – a tick at 2 s of timecode, not of clock, so its
            // label is the time the playhead's pill shows there)
            val minor = step / 4f * (FPS.toFloat() / projectFps.toFloat())
            val reach = (24.dp.toPx() / size.width).coerceAtMost(1f) * (t1 - t0)
            var k = kotlin.math.ceil((t0 - reach) / minor).toInt()
            // the labels: those whose tick is in view first, then one just past an edge only where it has room
            val labels = mutableListOf<Triple<String, Float, Boolean>>() // text, left x, tick in view
            while (k * minor <= t1 + reach + 1e-4f) {
                val tx = x(k * minor)
                val major = k % 4 == 0
                val inside = tx >= -0.5f && tx <= size.width + 0.5f
                if (inside) drawRect(tick, Offset(tx - 0.5f, tickBottom - (if (major) 6 else 3).dp.toPx()), Size(1f, (if (major) 6 else 3).dp.toPx()))
                // (not before the clip's start or past its end)
                if (major && k * minor >= -1e-4f && k * minor <= len + 1e-4f) {
                    val label = rulerLabel(k * minor, step)
                    val w = paint.measureText(label)
                    if (w <= size.width) labels += Triple(label, (tx - w / 2).coerceIn(0f, size.width - w), inside)
                }
                k++
            }
            val gap = 6.dp.toPx()
            val placed = mutableListOf<Pair<Float, Float>>()
            // the clip's start and end: brackets ⎡ ⎤ down to the lanes (their lines go on through them), a line along the
            // ticks between them, and their times beside them, brighter – the tick labels give way to them
            val sx = x(0f); val ex = x(len)
            val lw = 1.5f.dp.toPx(); val foot = 5.dp.toPx(); val top = 3.dp.toPx()
            val edgeCol = K.OnSurfaceVar
            run {
                val l = sx.coerceAtLeast(0f); val r = ex.coerceAtMost(size.width)
                if (r > l) drawRect(K.Outline.copy(alpha = 0.55f), Offset(l, tickBottom - 0.5f.dp.toPx()), Size(r - l, 1.dp.toPx()))
            }
            edgePaint.textSize = 10.sp.toPx(); edgePaint.color = K.OnSurface.toArgb()
            for ((ex0, start) in listOf(sx to true, ex to false)) {
                if (ex0 < -0.5f || ex0 > size.width + 0.5f) continue
                val xx = if (start) ex0.coerceAtLeast(0f) else ex0.coerceAtMost(size.width)
                val lineX = if (start) xx else xx - lw
                drawRect(edgeCol, Offset(lineX, top), Size(lw, size.height - top))
                drawRect(edgeCol, Offset(if (start) lineX else lineX - foot + lw, top), Size(foot, lw))
                // (the start as the ticks say it – always nought, short, leaving room for theirs; the end to the frame)
                val text = if (start) rulerLabel(0f, step) else shortTc(len)
                val w = edgePaint.measureText(text)
                val lx = if (start) xx + foot + 2.dp.toPx() else xx - foot - 2.dp.toPx() - w
                if (foot + 2.dp.toPx() + w > size.width || placed.any { (pl, pr) -> lx < pr + gap && lx + w > pl - gap }) continue
                placed += lx to lx + w
                drawContext.canvas.nativeCanvas.drawText(text, lx, labelBase, edgePaint)
            }
            for (l in labels.sortedByDescending { it.third }) {
                val w = paint.measureText(l.first)
                if (placed.any { (pl, pr) -> l.second < pr + gap && l.second + w > pl - gap }) continue
                placed += l.second to l.second + w
                drawContext.canvas.nativeCanvas.drawText(l.first, l.second, labelBase, paint)
            }
            val ph = x(anim.frac(anim.playhead) * len)
            if (ph in -0.5f..size.width + 0.5f) {
                val bottom = size.height
                val ph2 = ph.coerceIn(0f, size.width)
                drawRect(K.OnSurface, Offset(ph2 - 1.dp.toPx(), bottom - 6.dp.toPx()), Size(2.dp.toPx(), 6.dp.toPx()))
                // the pill: the time in the clip, kept inside the ruler at its ends
                pill.textSize = 10.5f.sp.toPx()
                val text = shortTc((anim.playhead - anim.clipStart).coerceIn(0f, len))
                val tw = pill.measureText(text)
                val pw = tw + 14.dp.toPx(); val ph = 20.dp.toPx()
                if (pw > size.width) return@Canvas
                val left = (ph2 - pw / 2).coerceIn(0f, size.width - pw)
                val top = bottom - 6.dp.toPx() - ph + 2.dp.toPx()
                drawRoundRect(K.Primary, Offset(left, top), Size(pw, ph), CornerRadius(ph / 2))
                pill.color = K.OnPrimary.toArgb()
                val fm = pill.fontMetrics
                drawContext.canvas.nativeCanvas.drawText(text, left + (pw - tw) / 2, top + ph / 2 - (fm.ascent + fm.descent) / 2, pill)
            }
        }
        }
        Spacer(Modifier.width(SHEET_TRAIL))
    }
}

/** The ruler pill's time as text (its own restart scope: only it follows the playhead). */
@Composable
private fun RulerTime(anim: AnimUi, modifier: Modifier) {
    val t = shortTc((anim.playhead - anim.clipStart).coerceIn(0f, (anim.clipEnd - anim.clipStart).coerceAtLeast(0f)))
    Box(modifier.testTag("props:tc").clearAndSetSemantics { text = androidx.compose.ui.text.AnnotatedString(t) })
}

private val EASES = listOf(
    KfEase.LINEAR to R.string.keyframeui_linear,
    KfEase.EASY to R.string.keyframeui_easy_ease,
    KfEase.IN to R.string.keyframeui_ease_in,
    KfEase.OUT to R.string.keyframeui_ease_out,
    KfEase.HOLD to R.string.keyframeui_hold,
)

/**
 * The chosen property at the playhead (its name, its value – a tap there types a value, and a time, for the keyframe
 * here); the keyframe before (‹◆), add one here – a big diamond in the accent with + (on a keyframe: − = remove it) – and
 * the one after (◆›); then how the keyframe here eases on, as a split button: its curve, and the menu of the five the
 * keyframe's menu has (faded while none is here). While keyframes are chosen in the curve the bar is about them: how
 * many (a tap types a value for all of them), let them go, choose all, remove them, and their ease.
 */
@Composable
private fun GraphKeyBar(sel: GraphEntry) {
    val anim = sel.anim
    val haptics = rememberHaptics()
    val a by rememberUpdatedState(anim)
    val here by remember { derivedStateOf { a.atPlayhead } }
    val prev by remember { derivedStateOf { a.prev } }
    val next by remember { derivedStateOf { a.next } }
    val chosen by remember { derivedStateOf { a.view.chosen(a) } }
    val many = chosen.isNotEmpty()
    // the keyframes a value is typed for (the one here, or the chosen ones)
    var typing by remember { mutableStateOf<List<UiKf>?>(null) }
    val typable = anim.onEdits != null && (many || here != null)
    Row(Modifier.fillMaxWidth().height(72.dp).padding(start = 16.dp, end = 8.dp).testTag("graph:keyBar"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 4.dp).testTag("graph:value")) {
            val typeDesc = stringResource(R.string.clipsheet_type_value)
            Column(
                Modifier.then(if (!typable) Modifier else Modifier.clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Button, onClickLabel = typeDesc,
                ) { haptics.tick(); typing = if (many) chosen else listOfNotNull(here) }).testTag("graph:type"),
            ) {
                Text(sel.colored(K.OnSurfaceVar), fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val style = TextStyle(fontSize = 17.sp, fontWeight = FontWeight.ExtraBold, fontFamily = Type.Plain, fontFeatureSettings = "tnum")
                    val auto = TextAutoSize.StepBased(minFontSize = 9.sp, maxFontSize = 17.sp, stepSize = 0.5.sp)
                    // (sized to the width only: while a keyboard is up the sheet is squeezed, and a size fitted to that
                    // height stayed small after it went)
                    val fit = Modifier.weight(1f, fill = false).wrapContentHeight(unbounded = true)
                    if (many) BasicText(androidx.compose.ui.res.pluralStringResource(R.plurals.clipsheet_n_chosen, chosen.size, chosen.size),
                        maxLines = 1, softWrap = false, color = { K.OnSurface }, style = style, autoSize = auto, modifier = fit)
                    else BasicText(sel.coloredValue(K.OnSurface), maxLines = 1, softWrap = false, style = style, autoSize = auto, modifier = fit)
                    // (a pencil: the value can be typed)
                    if (typable) { Spacer(Modifier.width(5.dp)); Icon(Ic.Pencil, null, tint = K.OnSurfaceVar, modifier = Modifier.size(13.dp)) }
                }
            }
        }
        if (many) {
            BarButton(Ic.Close, stringResource(R.string.clipsheet_unchoose), true, "graph:unchoose", size = 44.dp) { haptics.tick(); anim.view.clearSel() }
            BarText(stringResource(R.string.clipsheet_all), stringResource(R.string.clipsheet_choose_all), chosen.size < anim.keys.size, "graph:chooseAll") {
                haptics.tick(); anim.view.select(anim.key, anim.keys.map { it.t })
            }
            BarButton(Ic.Delete, stringResource(R.string.keyframeui_remove_keyframes), anim.onDeleteMany != null, "graph:deleteChosen", size = 44.dp) {
                haptics.confirm(); anim.onDeleteMany?.invoke(chosen); anim.view.clearSel()
            }
        } else {
            BarButton(Ic.KeyPrev, stringResource(R.string.keyframeui_prev_keyframe), prev != null, "kfprev:${anim.key}", size = 44.dp) {
                prev?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) }
            }
            KeyDiamond(here != null, stringResource(if (here != null) R.string.keyframeui_remove_keyframe else R.string.keyframeui_add_keyframe), "kf:${anim.key}") {
                haptics.confirm(); anim.onKey()
            }
            BarButton(Ic.KeyNext, stringResource(R.string.keyframeui_next_keyframe), next != null, "kfnext:${anim.key}", size = 44.dp) {
                next?.let { haptics.tick(); anim.onJump(it.t); anim.view.show(anim.frac(it.t)) }
            }
        }
        val onEase = anim.onEase
        if (onEase != null) {
            var menu by remember { mutableStateOf(false) }
            // what the ease is for: the chosen keyframes (all of them at once), else the one here
            val target = if (many) chosen.takeIf { anim.onEaseMany != null }.orEmpty() else listOfNotNull(here)
            // (a reversed clip's ease in and out show as the timeline plays them; chosen ones with different eases: none)
            val cur = target.map { KfEase.timeline(KfEase.of(it.interp), anim.reversed) }.distinct().singleOrNull()
            val name = EASES.firstOrNull { it.first == cur }?.let { stringResource(it.second) } ?: "–"
            val desc = stringResource(R.string.clipsheet_ease, name)
            Box(Modifier.padding(start = 4.dp)) {
                // the split button: the ease's own curve, and its menu – one button to touch and to hear (both halves
                // open the same menu)
                val src = remember { MutableInteractionSource() }
                Row(
                    Modifier.height(48.dp).graphicsLayer { alpha = if (target.isNotEmpty()) 1f else 0.45f }
                        .clickable(enabled = target.isNotEmpty(), interactionSource = src, indication = null, role = Role.Button) { haptics.tick(); menu = true }
                        .semantics { contentDescription = desc }.testTag("graph:ease"),
                    horizontalArrangement = Arrangement.spacedBy(2.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.pressPop(src, 0.9f).size(40.dp, 40.dp).clip(RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 4.dp, bottomEnd = 4.dp))
                        .background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
                        if (cur != null) EaseIcon(cur, false, anim.reversed) else Icon(Ic.Curve, null, tint = K.Outline, modifier = Modifier.size(18.dp))
                    }
                    Box(Modifier.pressPop(src, 0.9f).size(28.dp, 40.dp).clip(RoundedCornerShape(topStart = 4.dp, bottomStart = 4.dp, topEnd = 20.dp, bottomEnd = 20.dp))
                        .background(K.SurfaceHigh).testTag("graph:easeMenu"), contentAlignment = Alignment.Center) {
                        Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(15.dp))
                    }
                }
                androidx.compose.material3.DropdownMenu(menu && target.isNotEmpty(), { menu = false }, shape = RoundedCornerShape(20.dp), containerColor = K.SurfaceHighest) {
                    for ((ease, label) in EASES.filter { it.first in anim.eases }) {
                        val on = ease == cur
                        androidx.compose.material3.DropdownMenuItem(
                            text = { Text(stringResource(label), color = K.OnSurface, fontSize = 14.sp) },
                            leadingIcon = { EaseIcon(ease, on, anim.reversed) },
                            trailingIcon = { if (on) Icon(Ic.Check, null, tint = K.Primary, modifier = Modifier.size(18.dp)) },
                            onClick = {
                                menu = false
                                haptics.confirm()
                                val e = KfEase.timeline(ease, anim.reversed)
                                if (many) anim.onEaseMany?.invoke(chosen, e) else here?.let { k -> onEase(k, e) }
                            },
                            modifier = Modifier.semantics { selected = on }.testTag("graphEase:$ease"),
                        )
                    }
                }
            }
        }
    }
    typing?.let { ks -> KeyValueDialog(sel, ks) { typing = null } }
}

/** A round button with a short word on it (Alla): 44 dp to see, 48 dp to touch; [desc] for the screen reader. */
@Composable
private fun BarText(text: String, desc: String, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.88f).size(44.dp).clip(CircleShape).background(K.SurfaceHigh), contentAlignment = Alignment.Center) {
            Text(text, color = if (enabled) K.OnSurface else K.Outline, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1)
        }
    }
}

/** A value as typed into a field: up to three decimals, no trailing zeros, the language's decimal sign. */
internal fun plainNumber(v: Double): String = java.text.DecimalFormat("0.###").format(v)

/**
 * Typing a keyframe's value – or, for several chosen ones, one value for all of them (a field left empty keeps each
 * one's own) – each part in its curve's color, in the unit the graph shows; for one keyframe also its time in the clip
 * (a timecode, or + / − frames or seconds from where it is). One undo step.
 */
@Composable
private fun KeyValueDialog(sel: GraphEntry, keys: List<UiKf>, onDismiss: () -> Unit) {
    val anim = sel.anim
    val haptics = rememberHaptics()
    val comps = keys.maxOf { it.v.size }.coerceAtLeast(1)
    val one = keys.singleOrNull()
    // one keyframe: its values; several: the value they share, else empty
    val texts = remember { androidx.compose.runtime.mutableStateListOf(*Array(comps) { c ->
        keys.mapNotNull { it.v.getOrNull(c) }.distinct().singleOrNull()?.let(::plainNumber) ?: ""
    }) }
    val local = one?.let { (it.t - anim.clipStart).coerceAtLeast(0f) }
    var time by remember { mutableStateOf(local?.let { formatTc(it) } ?: "") }
    val nums = texts.map { if (it.isBlank()) null else parseKfNumber(it, anim.unit) }
    val newT = local?.let { l -> parseTimecode(time, l)?.let { snapFrame((anim.clipStart + it).coerceIn(anim.clipStart, lastFrame(anim.clipStart, anim.clipEnd))) } }
    val bad = texts.indices.any { texts[it].isNotBlank() && nums[it] == null } || (one != null && time.isNotBlank() && newT == null)
    fun apply() {
        if (bad) return
        val edits = keys.mapNotNull { k ->
            val nv = k.v.mapIndexed { c, x -> nums.getOrNull(c)?.let { n -> anim.limits?.let { n.coerceIn(it) } ?: n } ?: x }
            val vChanged = nv.indices.any { abs(nv[it] - k.v[it]) > 1e-9 }
            val t = newT?.takeIf { one != null && abs(it - k.t) > FRAME / 2 }
            if (!vChanged && t == null) null else KfEdit(k.mt, v = nv.takeIf { vChanged }, t = t)
        }
        if (edits.isNotEmpty()) {
            haptics.confirm()
            anim.onEdits?.invoke(edits)
            edits.firstNotNullOfOrNull { it.t }?.let { t ->
                // (a chosen keyframe stays chosen where it went)
                if (anim.view.selKey == anim.key && one != null) anim.view.select(anim.key, anim.view.selTimes.map { if (abs(it - one.t) < FRAME / 2) t else it })
                anim.onJump(t)
            }
        }
        onDismiss()
    }
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val title: @Composable () -> Unit = { Text(sel.full) }
    val body: @Composable () -> Unit = {
            Column(Modifier.testTag("kfType")) {
                if (one == null) Text(androidx.compose.ui.res.pluralStringResource(R.plurals.clipsheet_type_many, keys.size, keys.size),
                    color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(bottom = 8.dp))
                for (c in 0 until comps) {
                    val label = if (sel.parts.size == comps && comps > 1) androidx.compose.ui.text.buildAnnotatedString {
                        withStyle(androidx.compose.ui.text.SpanStyle(color = graphColor(c), fontWeight = FontWeight.Bold)) { append(sel.parts[c]) }
                    } else androidx.compose.ui.text.AnnotatedString(sel.label)
                    NumberField(label, texts[c], anim.unit, bad = texts[c].isNotBlank() && nums[c] == null,
                        placeholder = if (one == null && texts[c].isEmpty()) stringResource(R.string.clipsheet_type_keep) else null,
                        number = true, tag = "kfType:$c", first = c == 0, modifier = if (c == 0) Modifier.focusRequester(focus) else Modifier,
                        onDone = ::apply) { texts[c] = it }
                }
                if (one != null) {
                    NumberField(androidx.compose.ui.text.AnnotatedString(stringResource(R.string.clipsheet_type_time)), time, "",
                        bad = time.isNotBlank() && newT == null, placeholder = null, number = false, tag = "kfType:time", onDone = ::apply) { time = it }
                    Text(stringResource(R.string.clipsheet_type_time_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(top = 4.dp))
                }
            }
    }
    val confirm: @Composable () -> Unit = { FlatTextButton(onClick = ::apply, enabled = !bad, modifier = Modifier.testTag("kfType:ok")) { Text(stringResource(R.string.app_ok)) } }
    val dismiss: @Composable () -> Unit = { FlatTextButton(onClick = onDismiss, modifier = Modifier.testTag("kfType:cancel")) { Text(stringResource(R.string.app_cancel)) } }
    if (LocalInlineDialogs.current) Column(Modifier.background(K.SurfaceHigh).padding(16.dp)) { title(); body(); Row { dismiss(); confirm() } }
    else androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss, title = title, text = body, confirmButton = confirm, dismissButton = dismiss, containerColor = K.SurfaceHigh,
    )
}

/**
 * Tests: a dialog's content drawn in place instead of in a window of its own – a text field in a dialog window never
 * lets the test machinery settle (the go-to-time dialog's as well).
 */
internal val LocalInlineDialogs = androidx.compose.runtime.staticCompositionLocalOf { false }

/** A field of [KeyValueDialog]: its name on the left, the value (with its [unit] after it) in a box; red while [bad]. */
@Composable
private fun NumberField(label: androidx.compose.ui.text.AnnotatedString, text: String, unit: String, bad: Boolean, placeholder: String?,
                        number: Boolean, tag: String, onDone: () -> Unit, modifier: Modifier = Modifier, first: Boolean = false, onChange: (String) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    // (the caret kept here; in the [first] field, which takes the keyboard, all of the text chosen at first: typing replaces it)
    var field by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(if (first) 0 else text.length, text.length))) }
    if (field.text != text) field = field.copy(text = text, selection = androidx.compose.ui.text.TextRange(text.length))
    val shape = RoundedCornerShape(12.dp)
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, color = K.OnSurfaceVar, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(72.dp))
        androidx.compose.foundation.text.BasicTextField(
            value = field,
            onValueChange = { field = it; if (it.text != text) onChange(it.text) },
            singleLine = true,
            textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(K.Primary),
            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                keyboardType = if (number) androidx.compose.ui.text.input.KeyboardType.Decimal else androidx.compose.ui.text.input.KeyboardType.Number,
                imeAction = androidx.compose.ui.text.input.ImeAction.Done,
            ),
            keyboardActions = androidx.compose.foundation.text.KeyboardActions(onDone = { onDone() }),
            modifier = modifier.weight(1f).onFocusChanged { focused = it.isFocused }
                .clip(shape).background(K.SurfaceHighest).border(1.dp, if (bad) K.Error else if (focused) K.Primary else K.OutlineVar, shape)
                .padding(horizontal = 14.dp, vertical = 11.dp).testTag(tag),
            decorationBox = { inner ->
                Box {
                    if (field.text.isEmpty() && placeholder != null) Text(placeholder, color = K.OnSurfaceVar.copy(alpha = 0.6f), fontSize = 15.sp, maxLines = 1)
                    inner()
                }
            },
        )
        // (the unit after the box, as the graph writes it)
        Text(unit.trim(), color = K.OnSurfaceVar, fontSize = 15.sp, maxLines = 1, modifier = Modifier.width(32.dp).padding(start = 8.dp))
    }
}

/** Add a keyframe here (+) or remove the one here (−): a big diamond in the accent, 64 dp to touch. */
@Composable
private fun KeyDiamond(here: Boolean, desc: String, tag: String, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.size(64.dp).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.pressPop(src, 0.88f), contentAlignment = Alignment.Center) {
            Box(Modifier.size(40.dp).graphicsLayer { rotationZ = 45f }.clip(RoundedCornerShape(10.dp)).background(K.Primary))
            Icon(if (here) Ic.Minus else Ic.Plus, null, tint = K.OnPrimary, modifier = Modifier.size(22.dp))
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
