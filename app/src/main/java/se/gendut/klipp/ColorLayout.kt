package se.gendut.klipp

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs

/*
 * The color page's tool layout: each tool is a header (its parts as pills, reset at the right) and one part at a time
 * under it, instead of one long column; the tool's main control (a slider or an action) lies in the dock beside undo
 * and redo, where the color page had nothing.
 */

/** The dock's place on the color page: the selected tool's main control lies there (beside undo and redo). */
class ColorDock {
    var content by mutableStateOf<(@Composable () -> Unit)?>(null)
    /** A node's tools show, their rail down to the page's bottom: undo and redo lie beside the rail, in the tool's panel. */
    var tools by mutableStateOf(false)
}

/** The rail's width: undo and redo move this far in from the edge while a node's tools show. */
val ToolRailWidth = 76.dp

/** The height a tool has between the panel's top and the dock (unspecified outside the color page). */
val LocalToolViewport = compositionLocalOf { Dp.Unspecified }

/** The color page's dock, where the app has one (null: the tool's main control lies under the tool, as in tests). */
val LocalColorDock = staticCompositionLocalOf<ColorDock?> { null }

/**
 * False for a tool on its way out (it fades out while the next one fades in): its main control leaves the dock at
 * once, so it doesn't stay there under a tool that has none of its own.
 */
val LocalToolShown = compositionLocalOf { true }

/**
 * What a control here does when its drag is called off (the system took the gesture, see [isSystemCancel], or the
 * control left the screen under the finger): the color page puts the saved grade back in the picture. The dragged value
 * stayed there, and went along into the next change saved. Nothing where a control handles it itself.
 */
val LocalDragCancel = compositionLocalOf<() -> Unit> { {} }

/**
 * Where the tool's scrolling ends: above the bar where the dock shows the tool's main control (nothing scrolls behind
 * it), else at the page's bottom.
 */
@Composable
internal fun toolDockSpace(): androidx.compose.ui.unit.Dp =
    if (LocalColorDock.current != null) (LocalBarSpace.current - 4.dp).coerceAtLeast(0.dp) else 0.dp

/**
 * The tool's main control: into the dock beside undo and redo while the tool shows, else (no dock: tests, a tool on
 * its own) at this place in the tool.
 */
@Composable
fun ToolFooter(content: @Composable () -> Unit) {
    val dock = LocalColorDock.current
    if (dock == null) {
        Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { content() }
        return
    }
    val latest = rememberUpdatedState(content)
    val shown = LocalToolShown.current
    // (the dock lies outside the tool: a control there calls off its drag as one in the tool does)
    val dragCancel = rememberUpdatedState(LocalDragCancel.current)
    DisposableEffect(dock, shown) {
        if (!shown) return@DisposableEffect onDispose { }
        val c: @Composable () -> Unit = { CompositionLocalProvider(LocalDragCancel provides dragCancel.value) { latest.value() } }
        dock.content = c
        onDispose { if (dock.content === c) dock.content = null }
    }
}

/** What the dock shows on the color page (the tool's main control), the dock's height. */
@Composable
fun ColorDockContent(dock: ColorDock, modifier: Modifier = Modifier) {
    val c = dock.content
    // (its edges are the tool's: 4 dp after undo and redo, and the panel's 12 dp margin at the right – the bar has 8)
    Box(modifier.fillMaxWidth().height(72.dp).padding(start = 4.dp, end = 4.dp).testTag("colorDock"), contentAlignment = Alignment.Center) {
        if (c != null) CompositionLocalProvider(LocalSliderInset provides 0.dp) { c() }
    }
}

/**
 * A tool's header: its parts as a group of pills (the open one light – a choice of view, not something switched on),
 * sideways when they don't fit, with [trailing] (reset, a switch) at the right. [marked]: a dot on a part in use.
 */
@Composable
fun ToolHeader(
    items: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    tag: (Int) -> String,
    modifier: Modifier = Modifier,
    marked: (Int) -> Boolean = { false },
    markTag: (Int) -> String? = { null },
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val haptics = rememberHaptics()
    Row(modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).sideScroll(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((i, l) in items.withIndex()) {
                // (the chosen part whole in the row: a part half under the row's end – the film's Grain on a narrow phone – stayed half hidden when chosen)
                GroupPill(l, i == selected, i == 0, i == items.lastIndex, tag(i), marked(i), markTag(i), inView = true) { if (i != selected) haptics.tick(); onSelect(i) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/**
 * A choice as a group of pills that keep their own widths (the chosen one light): the window's shape, the film's mode,
 * what a tracking follows. Sideways if they don't fit.
 */
@Composable
fun PillGroup(
    items: List<String>, selected: Int, onSelect: (Int) -> Unit, modifier: Modifier = Modifier, tag: (Int) -> String? = { null },
    /** Closer set (beside a setting's name on its line, where three choices must fit a phone's width). */
    compact: Boolean = false,
) {
    val haptics = rememberHaptics()
    Row(modifier.sideScroll(), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        for ((i, l) in items.withIndex()) {
            GroupPill(l, i == selected, i == 0, i == items.lastIndex, tag(i), false, null, compact) { if (i != selected) haptics.tick(); onSelect(i) }
        }
    }
}

/**
 * A pill of a group: the group's two ends round, the joints between its pills small; light when chosen; a dot after
 * the name when it is in use.
 */
@Composable
private fun GroupPill(label: String, on: Boolean, first: Boolean, last: Boolean, tag: String?, marked: Boolean, markTag: String?, compact: Boolean = false, inView: Boolean = false, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.OnSurface else K.SurfaceHigh, label = "hp")
    val fg = if (on) K.OnMark else K.OnSurface
    val round = 20.dp
    val joint = 8.dp
    Box(
        Modifier.then(if (inView) Modifier.inViewWhen(on, 20.dp) else Modifier).pressPop(src, 0.94f).height(40.dp)
            .clip(RoundedCornerShape(topStart = if (first) round else joint, bottomStart = if (first) round else joint, topEnd = if (last) round else joint, bottomEnd = if (last) round else joint))
            .background(bg)
            .combinedClickable(interactionSource = src, indication = null, role = Role.Tab, onLongClick = longHelp(label, HelpTexts.of(tag)), onClick = onClick).semantics { selected = on }
            .then(if (tag != null) Modifier.testTag(tag) else Modifier),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, fontSize = if (compact) 13.sp else 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1,
            modifier = Modifier.padding(horizontal = if (compact) 11.dp else 15.dp))
        // the dot lies in the pill's own margin after the name: a part coming into use (a slider let go) doesn't widen its
        // pill and move the ones after it
        if (marked) Box(Modifier.align(Alignment.CenterEnd).padding(end = 5.dp).size(6.dp).clip(CircleShape).background(if (on) fg else K.Primary)
            .then(if (markTag != null) Modifier.testTag(markTag) else Modifier))
    }
}

/**
 * A setting on one line: its name at the left, its choices ([group]) at the right; the choices under the name when
 * the two don't fit beside each other.
 */
@Composable
fun OptionRow(label: String, modifier: Modifier = Modifier, group: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(
        content = { Text(label, color = K.OnSurface, fontSize = 14.sp, maxLines = 1); Box { group() } },
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) { ms, c ->
        val name = ms[0].measure(androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth))
        val g = ms[1].measure(androidx.compose.ui.unit.Constraints(maxWidth = c.maxWidth))
        val gap = 12.dp.roundToPx()
        if (name.width + gap + g.width <= c.maxWidth) {
            val h = maxOf(name.height, g.height)
            layout(c.maxWidth, h) { name.place(0, (h - name.height) / 2); g.place(c.maxWidth - g.width, (h - g.height) / 2) }
        } else {
            val top = name.height + 6.dp.roundToPx()
            layout(c.maxWidth, top + g.height) { name.place(0, 0); g.place(0, top) }
        }
    }
}

/** A switch in a tool's header (qualifier: On, Show key, Invert): the accent while on. */
@Composable
fun HeaderToggle(label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "ht")
    val r by animateDpAsState(if (on) 20.dp else 12.dp, spring(0.55f, 700f), label = "htr")
    Box(
        Modifier.pressPop(src, 0.94f).height(40.dp).clip(RoundedCornerShape(r)).background(bg)
            .combinedClickable(interactionSource = src, indication = null, role = Role.Switch, onLongClick = longHelp(label, HelpTexts.of(tag))) { haptics.tick(); onClick() }
            .semantics { stateDescription = if (on) Str.t(R.string.colortools_on) else Str.t(R.string.colortools_off) }
            .padding(horizontal = 16.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1) }
}

/** A round icon action in a tool's header (reset, copy). */
@Composable
fun HeaderIcon(icon: ImageVector, desc: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.pressPop(src, 0.88f).size(44.dp).clip(CircleShape)
            .combinedClickable(enabled = enabled, interactionSource = src, indication = null, role = Role.Button, onLongClick = longHelp(desc, HelpTexts.of(tag)), onClick = onClick)
            .semantics { contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (enabled) K.OnSurface else K.Outline, modifier = Modifier.size(20.dp)) }
}

/** The film's on/off switch in its header. */
@Composable
fun HeaderSwitch(on: Boolean, desc: String, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val x by animateDpAsState(if (on) 22.dp else 0.dp, spring(0.6f, 700f), label = "sw")
    val track by animateColorAsState(if (on) K.Primary else K.SurfaceHighest, label = "swt")
    val knob by animateColorAsState(if (on) K.OnPrimary else K.Outline, label = "swk")
    Box(
        Modifier.size(56.dp, 44.dp).combinedClickable(role = Role.Switch, onLongClick = longHelp(desc, HelpTexts.of(tag))) { haptics.tick(); onClick() }
            .semantics { contentDescription = desc; stateDescription = if (on) Str.t(R.string.colortools_on) else Str.t(R.string.colortools_off) }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(50.dp, 28.dp).clip(RoundedCornerShape(14.dp)).background(track).padding(4.dp)) {
            // (moved, not padded: the spring passes its ends, and a padding under zero is an error)
            Box(Modifier.graphicsLayer { translationX = x.toPx() }.size(20.dp).clip(CircleShape).background(knob))
        }
    }
}

/**
 * An action in the dock: the width it is given, an icon and a name. [primary] = the step the tool is there for (filled
 * with the accent); [on] = a mode that waits (the dropper): the accent too; else an outlined pill.
 */
@Composable
fun FooterButton(label: String, icon: ImageVector?, tag: String, modifier: Modifier = Modifier, primary: Boolean = false, on: Boolean = false, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val pressed by src.collectIsPressedAsState()
    val r by animateDpAsState(if (pressed) 12.dp else 26.dp, spring(0.55f, 700f), label = "fbr")
    val fill = primary || on
    val bg by animateColorAsState(if (fill) K.Primary else K.Primary.copy(alpha = 0f), label = "fbb")
    val fg = if (fill) K.OnPrimary else K.OnSurface
    Row(
        modifier.fillMaxWidth().height(52.dp).pressPop(src, 0.96f).clip(RoundedCornerShape(r)).background(bg)
            .then(if (fill) Modifier else Modifier.border(1.5.dp, K.Outline, RoundedCornerShape(r)))
            .combinedClickable(interactionSource = src, indication = null, role = Role.Button, onLongClick = longHelp(label, HelpTexts.of(tag))) { haptics.tick(); onClick() }
            .padding(horizontal = 14.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        if (icon != null) Icon(icon, null, tint = fg, modifier = Modifier.size(18.dp))
        BasicText(
            label, color = { fg }, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontSize = 14.sp, fontWeight = if (fill) FontWeight.Bold else FontWeight.SemiBold, fontFamily = Type.Plain),
            autoSize = TextAutoSize.StepBased(10.sp, 14.sp, 0.5.sp), modifier = Modifier.weight(1f, fill = false),
        )
    }
}

/** Two lines of text in the dock: what is chosen with its [value] at the right (the curve's point), and a hint under. */
@Composable
fun FooterText(main: String, value: String?, hint: String?, tag: String) {
    Column(Modifier.fillMaxWidth().padding(start = 8.dp).testTag(tag), verticalArrangement = Arrangement.Center) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // (alone – no value, no hint – it may take both lines)
            Text(main, color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = if (value == null && hint == null) 2 else 1,
                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            if (value != null) Text(value, color = K.OnSurface, fontSize = 13.sp, maxLines = 1, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                modifier = Modifier.padding(start = 8.dp))
        }
        // (one line: a long one shrinks to the width it has beside undo and redo)
        if (hint != null) BasicText(
            hint, color = { K.OnSurfaceVar }, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontSize = 12.sp, fontFamily = Type.Plain), autoSize = TextAutoSize.StepBased(9.sp, 12.sp, 0.5.sp),
            modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        )
    }
}

/**
 * A row that opens and closes what is under it. [card]: on a surface of its own, the name dimmed and the summary strong
 * (the tracking's settings); else a plain line, the name as a control's and the summary dimmed (the window's position
 * and size).
 */
@Composable
fun FoldRow(label: String, summary: String, open: Boolean, tag: String, card: Boolean = true, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).height(48.dp).clip(RoundedCornerShape(14.dp))
            .then(if (card) Modifier.background(K.SurfaceHigh) else Modifier)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = if (card) 14.dp else 0.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = if (card) K.OnSurfaceVar else K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Text(summary, color = if (card) K.OnSurface else K.OnSurfaceVar, fontSize = 13.sp, fontWeight = if (card) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End,
            fontFamily = if (card) null else androidx.compose.ui.text.font.FontFamily.Monospace, style = TextStyle(fontFeatureSettings = "tnum"))
        // (points right while closed, down while open)
        Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.padding(start = 6.dp).size(18.dp)
            .graphicsLayer { rotationZ = if (open) 0f else -90f })
    }
}

/**
 * A choice from a list on one row: its name at the left, what is chosen ([value], else the option's own name) at the
 * right; a press opens the list. Test tags: the row [tag], the options "[tag]:key".
 */
@Composable
fun <T> DropRow(label: String, options: List<Opt<T>>, selected: T, tag: String, modifier: Modifier = Modifier, value: String? = null, onPick: (T) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val haptics = rememberHaptics()
    val cur = options.firstOrNull { it.value == selected }
    Box(modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Row(
            Modifier.fillMaxWidth().height(48.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                .clickable(role = Role.DropdownList, onClickLabel = label) { haptics.tick(); open = true }.padding(horizontal = 14.dp).testTag(tag),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(label, color = K.OnSurfaceVar, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            Spacer(Modifier.width(12.dp))
            Text(value ?: cur?.label ?: "–", color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End)
            Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.padding(start = 6.dp).size(18.dp).graphicsLayer { rotationZ = if (open) 180f else 0f })
        }
        androidx.compose.material3.DropdownMenu(
            open, { open = false }, containerColor = K.SurfaceHighest,
            modifier = Modifier.heightIn(max = 420.dp).widthIn(min = 220.dp).testTag("$tag:menu"),
        ) {
            options.forEachIndexed { i, o ->
                val on = o.value == selected
                androidx.compose.material3.DropdownMenuItem(
                    text = {
                        Column {
                            Text(o.label, color = if (on) K.PrimarySoft else K.OnSurface, fontSize = 14.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium)
                            o.hint?.let { Text(it, color = K.OnSurfaceVar, fontSize = 11.sp) }
                        }
                    },
                    trailingIcon = if (on) ({ Icon(Ic.Check, null, tint = K.Primary, modifier = Modifier.size(18.dp)) }) else null,
                    enabled = o.enabled,
                    onClick = { open = false; haptics.tick(); onPick(o.value) },
                    modifier = Modifier.testTag("$tag:${o.key ?: i}"),
                )
            }
        }
    }
}

/**
 * A range on a bar: two edges, dragged one at a time (the nearer one), or the whole range from its middle; a tap
 * outside moves the nearer edge there; a double tap = all of it again. Values 0..1; [lo] ≤ [hi] at least [gap] apart.
 * The bar's own picture is [fill] (luma black → white, saturation gray → color); outside the range it is dimmed.
 */
@Composable
fun RangeBar(
    label: String, readout: String, lo: Float, hi: Float, tag: String,
    fill: Brush, gap: Float = 0.02f,
    onLive: (Float, Float) -> Unit, onCommit: (Float, Float) -> Unit,
) {
    val haptics = rememberHaptics()
    var cur by remember { mutableStateOf(lo to hi) }
    var dragging by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(lo, hi) { if (!dragging) cur = lo to hi }
    val live by rememberUpdatedState(onLive)
    val commit by rememberUpdatedState(onCommit)
    val cancelLive by rememberUpdatedState(LocalDragCancel.current)
    val lastTap = remember { longArrayOf(0L) }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(Modifier.fillMaxWidth().height(20.dp).helpOnLongPress(label, HelpTexts.of(tag)), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
            Text(readout, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, style = TextStyle(fontFeatureSettings = "tnum"))
        }
        Canvas(
            Modifier.fillMaxWidth().height(44.dp).semantics { contentDescription = "$label $readout" }.testTag("range:$tag")
                .pointerInput(gap) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat()
                        fun at(x: Float) = (x / w).coerceIn(0f, 1f)
                        val (l0, h0) = cur
                        val x0 = at(down.position.x)
                        val edge = 24.dp.toPx() / w
                        // what the finger holds: 0 the low edge, 1 the high edge, 2 the whole range
                        val dl = abs(x0 - l0); val dh = abs(x0 - h0)
                        val part = when {
                            dl <= edge && dl <= dh -> 0
                            dh <= edge -> 1
                            x0 > l0 && x0 < h0 -> 2
                            dl < dh -> 0
                            else -> 1
                        }
                        // horizontal: ours; vertical: the page scrolls; let go without moving: a tap
                        var claimed: Boolean? = null
                        while (claimed == null) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                            if (!c.pressed) {
                                // (taken by the system: no tap)
                                if (ev.isSystemCancel()) return@awaitEachGesture
                                val now = System.currentTimeMillis()
                                if (now - lastTap[0] < 320) {
                                    lastTap[0] = 0
                                    haptics.confirm(); cur = 0f to 1f; commit(0f, 1f)
                                } else {
                                    lastTap[0] = now
                                    // a tap outside the range: the nearer edge comes to it
                                    if (part != 2 && (x0 < l0 || x0 > h0)) {
                                        cur = if (part == 0) x0.coerceAtMost(h0 - gap) to h0 else l0 to x0.coerceAtLeast(l0 + gap)
                                        haptics.tick(); commit(cur.first, cur.second)
                                    }
                                }
                                return@awaitEachGesture
                            }
                            if (c.isConsumed) return@awaitEachGesture
                            val dx = abs(c.position.x - down.position.x); val dy = abs(c.position.y - down.position.y)
                            if (dx > viewConfiguration.touchSlop / 2 && dx > dy) { c.consume(); claimed = true }
                            else if (dy > viewConfiguration.touchSlop) return@awaitEachGesture
                        }
                        dragging = true
                        var released = false
                        var moved = false
                        try {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!c.pressed) { released = !ev.isSystemCancel(); break }
                                val x = at(c.position.x)
                                cur = when (part) {
                                    0 -> x.coerceIn(0f, h0 - gap) to h0
                                    1 -> l0 to x.coerceIn(l0 + gap, 1f)
                                    else -> {
                                        val d = (x - x0).coerceIn(-l0, 1f - h0)
                                        (l0 + d) to (h0 + d)
                                    }
                                }
                                live(cur.first, cur.second)
                                moved = true
                                c.consume()
                            }
                        } finally {
                            dragging = false
                            // called off, or let go where it began: nothing to save, and nothing dragged stays in the picture
                            if (!released) cur = l0 to h0
                            if (moved && cur == l0 to h0) cancelLive()
                        }
                        if (cur != l0 to h0) commit(cur.first, cur.second)
                    }
                },
        ) {
            val (l, h) = cur
            rangeBar(fill, l * size.width, h * size.width, null)
        }
    }
}

/**
 * The qualifier's hue: a window [center] ± [width]/2 (degrees) on the hue bar, wrapping around its ends. Drag the
 * window to move it, its edges to widen or narrow it (both sides together); a double tap = all hues.
 */
@Composable
fun HueRangeBar(
    label: String, readout: String, center: Float, width: Float, tag: String,
    onLive: (Float, Float) -> Unit, onCommit: (Float, Float) -> Unit,
) {
    val haptics = rememberHaptics()
    var cur by remember { mutableStateOf(center to width) }
    var dragging by remember { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(center, width) { if (!dragging) cur = center to width }
    val live by rememberUpdatedState(onLive)
    val commit by rememberUpdatedState(onCommit)
    val cancelLive by rememberUpdatedState(LocalDragCancel.current)
    val lastTap = remember { longArrayOf(0L) }
    val hues = remember { Brush.horizontalGradient((0..12).map { i -> Color(android.graphics.Color.HSVToColor(floatArrayOf(i * 30f % 360f, 0.8f, 0.85f))) }) }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(Modifier.fillMaxWidth().height(20.dp).helpOnLongPress(label, HelpTexts.of(tag)), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, modifier = Modifier.weight(1f))
            Text(readout, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, style = TextStyle(fontFeatureSettings = "tnum"))
        }
        Canvas(
            Modifier.fillMaxWidth().height(44.dp).semantics { contentDescription = "$label $readout" }.testTag("range:$tag")
                .pointerInput(Unit) {
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        val w = size.width.toFloat()
                        val (c0, w0) = cur
                        val all = w0 >= 359.5f
                        val x0 = down.position.x / w * 360f
                        // signed distance from the window's center along the wrapping hue axis
                        fun off(deg: Float) = ((deg - c0 + 540f) % 360f) - 180f
                        val edgeDeg = 24.dp.toPx() / w * 360f
                        val o = off(x0)
                        // 1 = an edge (the width), 0 = the window (moves it); all hues: a drag picks the center
                        val widen = !all && abs(abs(o) - w0 / 2f) <= edgeDeg
                        var claimed: Boolean? = null
                        while (claimed == null) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                            if (!c.pressed) {
                                // (taken by the system: no tap)
                                if (ev.isSystemCancel()) return@awaitEachGesture
                                val now = System.currentTimeMillis()
                                if (now - lastTap[0] < 320) { lastTap[0] = 0; haptics.confirm(); cur = c0 to 360f; commit(c0, 360f) }
                                else {
                                    lastTap[0] = now
                                    // a tap outside the window (or anywhere, with all hues): the window's center goes there
                                    if (all || abs(o) > w0 / 2f) {
                                        cur = (x0.coerceIn(0f, 360f) % 360f) to (if (all) 40f else w0)
                                        haptics.tick(); commit(cur.first, cur.second)
                                    }
                                }
                                return@awaitEachGesture
                            }
                            if (c.isConsumed) return@awaitEachGesture
                            val dx = abs(c.position.x - down.position.x); val dy = abs(c.position.y - down.position.y)
                            if (dx > viewConfiguration.touchSlop / 2 && dx > dy) { c.consume(); claimed = true }
                            else if (dy > viewConfiguration.touchSlop) return@awaitEachGesture
                        }
                        dragging = true
                        var released = false
                        var moved = false
                        try {
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!c.pressed) { released = !ev.isSystemCancel(); break }
                                val d = (c.position.x - down.position.x) / w * 360f
                                cur = if (widen) {
                                    // an edge pulled away from the center widens the window on both sides
                                    val sign = if (o >= 0f) 1f else -1f
                                    c0 to (w0 + 2f * sign * d).coerceIn(2f, 360f)
                                } else {
                                    (((c0 + d) % 360f + 360f) % 360f) to (if (all) 360f else w0)
                                }
                                live(cur.first, cur.second)
                                moved = true
                                c.consume()
                            }
                        } finally {
                            dragging = false
                            // (as RangeBar)
                            if (!released) cur = c0 to w0
                            if (moved && cur == c0 to w0) cancelLive()
                        }
                        if (cur != c0 to w0) commit(cur.first, cur.second)
                    }
                },
        ) {
            val (c, wd) = cur
            if (wd >= 359.5f) { rangeBar(hues, 0f, size.width, null); return@Canvas }
            val half = wd / 2f
            val a = (c - half) / 360f * size.width
            val b = (c + half) / 360f * size.width
            rangeBar(hues, a, b, size.width)
        }
    }
}

/**
 * The bar with [fill], dimmed outside a..b (pixels) and the range outlined. [wrap] = the bar's width: the range may
 * run past either end and comes in at the other (the hue).
 */
private fun DrawScope.rangeBar(fill: Brush, a: Float, b: Float, wrap: Float?) {
    val top = 6.dp.toPx(); val hgt = size.height - 2 * top
    val r = CornerRadius(8.dp.toPx())
    drawRoundRect(fill, Offset(0f, top), Size(size.width, hgt), r)
    val dim = Color(0xB0101114)
    val stroke = 2.dp.toPx()
    fun span(x0: Float, x1: Float) {
        drawRoundRect(Color.White, Offset(x0, top), Size((x1 - x0).coerceAtLeast(stroke), hgt), r, style = Stroke(stroke))
    }
    if (wrap == null || (a >= 0f && b <= size.width)) {
        val x0 = a.coerceIn(0f, size.width); val x1 = b.coerceIn(0f, size.width)
        if (x0 > 0f) drawRect(dim, Offset(0f, top), Size(x0, hgt))
        if (x1 < size.width) drawRect(dim, Offset(x1, top), Size(size.width - x1, hgt))
        span(x0, x1)
    } else {
        // past an end: the part that comes in at the other side
        val (s0, s1) = if (a < 0f) (a + wrap) to b else a to (b - wrap)
        // lit: 0..s1 and s0..width; dimmed between
        drawRect(dim, Offset(s1, top), Size((s0 - s1).coerceAtLeast(0f), hgt))
        span(0f, s1); span(s0, size.width)
    }
}
