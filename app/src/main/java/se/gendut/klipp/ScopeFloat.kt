package se.gendut.klipp

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Where the color page's scope floats (per user, not per project): its top-left corner as fractions of the screen
 * area it floats over, and its size in dp. Nothing saved: over the picture's top left, as it was drawn before.
 */
internal object ScopePlace {
    data class Place(val x: Float, val y: Float, val wDp: Float, val hDp: Float)
    private fun p(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)
    fun load(c: Context): Place? = p(c).takeIf { it.contains("scopeW") }?.let {
        Place(it.getFloat("scopeX", 0f), it.getFloat("scopeY", 0f), it.getFloat("scopeW", 200f), it.getFloat("scopeH", 120f))
    }
    fun save(c: Context, pl: Place?) {
        p(c).edit().apply {
            if (pl == null) { remove("scopeX"); remove("scopeY"); remove("scopeW"); remove("scopeH") }
            else { putFloat("scopeX", pl.x); putFloat("scopeY", pl.y); putFloat("scopeW", pl.wDp); putFloat("scopeH", pl.hDp) }
        }.apply()
    }

    /** The smallest a scope gets (dp): still readable. */
    const val MIN_W = 120f
    const val MIN_H = 80f

    /** A scope's own shape (width / height): the vectorscope square, the waveform and the parade wide. */
    fun aspectOf(kind: Int): Float = if (kind == 3) 1f else 1.6f

    /**
     * [pl] kept on an area of [areaW]×[areaH] dp in the scope's own shape [aspect] (its height follows its width – a
     * scope is never stretched): at least [MIN_W] wide and [MIN_H] high, at most the area, and wholly inside it (a phone
     * turned, or a smaller window, never leaves the scope out of reach).
     */
    fun fit(pl: Place, areaW: Float, areaH: Float, aspect: Float): Place {
        val maxW = minOf(areaW, areaH * aspect).coerceAtLeast(1f)
        val minW = maxOf(MIN_W, MIN_H * aspect).coerceAtMost(maxW)
        val w = pl.wDp.coerceIn(minW, maxW)
        val h = w / aspect
        val x = (pl.x * areaW).coerceIn(0f, (areaW - w).coerceAtLeast(0f)) / areaW.coerceAtLeast(1f)
        val y = (pl.y * areaH).coerceIn(0f, (areaH - h).coerceAtLeast(0f)) / areaH.coerceAtLeast(1f)
        return Place(x, y, w, h)
    }

    /** The width after the corner is dragged by ([dx], [dy]) dp: both directions count, the shape stays [aspect]. */
    fun resized(wDp: Float, dx: Float, dy: Float, aspect: Float): Float = wDp + (dx + dy * aspect) / 2f
}

/**
 * The color page's scope as a window of its own over the whole screen: drag it anywhere, drag its corner to make it
 * larger or smaller in its own shape [aspect] (ScopePlace.aspectOf), double tap it to put it back over the picture's top
 * left. [home] is the picture's place on the screen (where it starts); [content] draws the scope.
 */
@Composable
internal fun FloatingScope(home: Rect?, aspect: Float, content: @Composable (Modifier) -> Unit) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    var saved by remember { mutableStateOf(ScopePlace.load(ctx)) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { origin = it.boundsInRoot().topLeft }) {
        val areaW = maxWidth.value; val areaH = maxHeight.value
        // (as before: over the picture's top left, 48 % of its width – its height from the scope's shape)
        val start = home?.let { r ->
            with(density) {
                val w = 0.48f * r.width.toDp().value
                ScopePlace.Place(((r.left - origin.x).toDp().value + 8f) / areaW, ((r.top - origin.y).toDp().value + 8f) / areaH, w, w / aspect)
            }
        } ?: ScopePlace.Place(0.02f, 0.08f, 0.48f * areaW, 0.48f * areaW / aspect)
        var live by remember { mutableStateOf<ScopePlace.Place?>(null) }
        fun fit(p: ScopePlace.Place) = ScopePlace.fit(p, areaW, areaH, aspect)
        val pl = fit(live ?: saved ?: start)
        fun commit(p: ScopePlace.Place) { val f = fit(p); saved = f; live = null; ScopePlace.save(ctx, f) }
        val scopeDesc = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_float_desc)
        val actBack = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_back)
        val actLarger = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_larger)
        val actSmaller = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_smaller)
        val actUp = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_up)
        val actDown = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_down)
        val actLeft = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_left)
        val actRight = androidx.compose.ui.res.stringResource(se.gendut.klipp.R.string.scope_act_right)
        Box(
            Modifier.offset { IntOffset((pl.x * areaW).dp.roundToPx(), (pl.y * areaH).dp.roundToPx()) }
                .size(pl.wDp.dp, pl.hDp.dp).testTag("scopeFloat")
                // (what the fingers do, as actions too – TalkBack, a switch: move it, size it, put it back; F10)
                .semantics {
                    contentDescription = scopeDesc
                    customActions = listOf(
                        CustomAccessibilityAction(actBack) { saved = null; live = null; ScopePlace.save(ctx, null); true },
                        CustomAccessibilityAction(actLarger) { commit(pl.copy(wDp = pl.wDp * 1.25f, hDp = pl.hDp * 1.25f)); true },
                        CustomAccessibilityAction(actSmaller) { commit(pl.copy(wDp = pl.wDp * 0.8f, hDp = pl.hDp * 0.8f)); true },
                        CustomAccessibilityAction(actUp) { commit(pl.copy(y = pl.y - 0.1f)); true },
                        CustomAccessibilityAction(actDown) { commit(pl.copy(y = pl.y + 0.1f)); true },
                        CustomAccessibilityAction(actLeft) { commit(pl.copy(x = pl.x - 0.1f)); true },
                        CustomAccessibilityAction(actRight) { commit(pl.copy(x = pl.x + 0.1f)); true },
                    )
                }
                // move: one finger anywhere on it; double tap: back over the picture
                .pointerInput(areaW, areaH, aspect) {
                    // (the last tap's lift, in the events' own time; none yet)
                    var lastUp: Long? = null
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (lastUp?.let { down.uptimeMillis - it < viewConfiguration.doubleTapTimeoutMillis } == true) {
                            down.consume(); lastUp = null
                            saved = null; live = null; ScopePlace.save(ctx, null)
                            return@awaitEachGesture
                        }
                        val from = fit(live ?: saved ?: start)
                        var moved = false
                        var cur = from
                        // (the finger's path summed from each event's change: the window moves under it, so its own
                        // coordinates aren't a fixed frame)
                        var d = Offset.Zero
                        var upAt = down.uptimeMillis
                        while (true) {
                            val ev = awaitPointerEvent()
                            val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                            upAt = c.uptimeMillis
                            if (!c.pressed) { if (ev.isSystemCancel()) { live = null; return@awaitEachGesture }; break }
                            d += c.position - c.previousPosition
                            if (!moved && d.getDistance() > viewConfiguration.touchSlop) moved = true
                            if (moved) {
                                cur = fit(from.copy(x = from.x + d.x.toDp().value / areaW, y = from.y + d.y.toDp().value / areaH))
                                live = cur
                                c.consume()
                            }
                        }
                        if (moved) { commit(cur); lastUp = null } else lastUp = upAt
                    }
                }
        ) {
            content(Modifier.fillMaxSize())
            // resize: the corner grip
            Box(
                Modifier.align(Alignment.BottomEnd).size(36.dp).testTag("scopeResize")
                    .pointerInput(areaW, areaH, aspect) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            val from = fit(live ?: saved ?: start)
                            var cur = from
                            var d = Offset.Zero
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!c.pressed) { if (ev.isSystemCancel()) { live = null; return@awaitEachGesture }; break }
                                d += c.position - c.previousPosition
                                cur = fit(from.copy(wDp = ScopePlace.resized(from.wDp, d.x.toDp().value, d.y.toDp().value, aspect)))
                                live = cur
                                c.consume()
                            }
                            commit(cur)
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.padding(6.dp).size(14.dp).clip(RoundedCornerShape(topStart = 14.dp)).background(Color(0x99FFFFFF)))
            }
        }
    }
}
