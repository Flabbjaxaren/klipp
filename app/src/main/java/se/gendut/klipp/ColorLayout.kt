package se.gendut.klipp

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
}

/** The color page's dock, where the app has one (null: the tool's main control lies under the tool, as in tests). */
val LocalColorDock = staticCompositionLocalOf<ColorDock?> { null }

/**
 * Where the tool's scrolling ends: above the bar where the dock shows the tool's main control (nothing scrolls behind
 * it), else at the page's bottom.
 */
@Composable
internal fun toolDockSpace(): androidx.compose.ui.unit.Dp =
    if (LocalColorDock.current != null) LocalBarSpace.current else 0.dp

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
    DisposableEffect(dock) {
        val c: @Composable () -> Unit = { latest.value() }
        dock.content = c
        onDispose { if (dock.content === c) dock.content = null }
    }
}

/** What the dock shows on the color page (the tool's main control), the dock's height. */
@Composable
fun ColorDockContent(dock: ColorDock, modifier: Modifier = Modifier) {
    val c = dock.content
    Box(modifier.fillMaxWidth().height(72.dp).testTag("colorDock"), contentAlignment = Alignment.Center) {
        if (c != null) CompositionLocalProvider(LocalSliderInset provides 12.dp) { c() }
    }
}

/**
 * A tool's header: its parts as pills (the open one light – a choice of view, not something switched on), sideways
 * when they don't fit, with [trailing] (reset, a switch) at the right. [marked]: a dot on a part in use.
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
        Row(Modifier.weight(1f).sideScroll(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            for ((i, l) in items.withIndex()) {
                HeaderPill(l, i == selected, tag(i), marked(i), markTag(i)) { if (i != selected) haptics.tick(); onSelect(i) }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, content = trailing)
    }
}

/** A part of a tool in its header: light when open; a dot after the name when it is in use (and not open). */
@Composable
private fun HeaderPill(label: String, on: Boolean, tag: String, marked: Boolean, markTag: String?, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.OnSurface else K.SurfaceHigh, label = "hp")
    val fg = if (on) K.OnMark else K.OnSurface
    Row(
        Modifier.pressPop(src, 0.94f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(bg)
            .clickable(interactionSource = src, indication = null, role = Role.Tab, onClick = onClick).semantics { selected = on }
            .padding(horizontal = 16.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = fg, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1)
        if (marked) Box(Modifier.padding(start = 6.dp).size(6.dp).clip(CircleShape).background(if (on) fg else K.Primary)
            .then(if (markTag != null) Modifier.testTag(markTag) else Modifier))
    }
}

/** A switch in a tool's header (qualifier: On, Show key, Invert): the accent while on. */
@Composable
fun HeaderToggle(label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg by animateColorAsState(if (on) K.Primary else K.SurfaceHigh, label = "ht")
    Box(
        Modifier.pressPop(src, 0.94f).height(40.dp).clip(RoundedCornerShape(20.dp)).background(bg)
            .clickable(interactionSource = src, indication = null, role = Role.Switch) { haptics.tick(); onClick() }
            .semantics { stateDescription = if (on) Str.t(R.string.colortools_on) else Str.t(R.string.colortools_off) }
            .padding(horizontal = 16.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1) }
}

/** A round icon action in a tool's header (reset, copy). */
@Composable
fun HeaderIcon(icon: ImageVector, desc: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    val src = remember { MutableInteractionSource() }
    Box(
        Modifier.pressPop(src, 0.88f).size(44.dp).clip(CircleShape)
            .clickable(enabled = enabled, interactionSource = src, indication = null, role = Role.Button, onClick = onClick)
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
        Modifier.size(56.dp, 44.dp).clickable(role = Role.Switch) { haptics.tick(); onClick() }
            .semantics { contentDescription = desc; stateDescription = if (on) Str.t(R.string.colortools_on) else Str.t(R.string.colortools_off) }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.size(50.dp, 28.dp).clip(RoundedCornerShape(14.dp)).background(track).padding(4.dp)) {
            Box(Modifier.padding(start = x).size(20.dp).clip(CircleShape).background(knob))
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
            .clickable(interactionSource = src, indication = null, role = Role.Button) { haptics.tick(); onClick() }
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

/** Two lines of text in the dock (the curve's point and how to remove it). */
@Composable
fun FooterText(main: String, hint: String?, tag: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag(tag), verticalArrangement = Arrangement.Center) {
        Text(main, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            style = TextStyle(fontFeatureSettings = "tnum"))
        if (hint != null) Text(hint, color = K.OnSurfaceVar, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** A row that opens and closes what is under it (the window's position and size, the tracking's settings). */
@Composable
fun FoldRow(label: String, summary: String, open: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp).height(48.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
            .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 14.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Text(summary, color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.End, style = TextStyle(fontFeatureSettings = "tnum"))
        Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.padding(start = 6.dp).size(18.dp)
            .graphicsLayer { rotationZ = if (open) 180f else 0f })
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
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                            if (!c.pressed) {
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
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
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
                            c.consume()
                        }
                        dragging = false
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
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                            if (!c.pressed) {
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
                        while (true) {
                            val c = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                            if (!c.pressed) break
                            val d = (c.position.x - down.position.x) / w * 360f
                            cur = if (widen) {
                                // an edge pulled away from the center widens the window on both sides
                                val sign = if (o >= 0f) 1f else -1f
                                c0 to (w0 + 2f * sign * d).coerceIn(2f, 360f)
                            } else {
                                (((c0 + d) % 360f + 360f) % 360f) to (if (all) 360f else w0)
                            }
                            live(cur.first, cur.second)
                            c.consume()
                        }
                        dragging = false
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
