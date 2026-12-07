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

    /**
     * [pl] kept on an area of [areaW]×[areaH] dp: at least [MIN_W]×[MIN_H], at most the area, and wholly inside it
     * (a phone turned, or a smaller window, never leaves the scope out of reach).
     */
    fun fit(pl: Place, areaW: Float, areaH: Float): Place {
        val w = pl.wDp.coerceIn(minOf(MIN_W, areaW), areaW.coerceAtLeast(1f))
        val h = pl.hDp.coerceIn(minOf(MIN_H, areaH), areaH.coerceAtLeast(1f))
        val x = (pl.x * areaW).coerceIn(0f, (areaW - w).coerceAtLeast(0f)) / areaW.coerceAtLeast(1f)
        val y = (pl.y * areaH).coerceIn(0f, (areaH - h).coerceAtLeast(0f)) / areaH.coerceAtLeast(1f)
        return Place(x, y, w, h)
    }
}

/**
 * The color page's scope as a window of its own over the whole screen: drag it anywhere, drag its corner to make it
 * larger or smaller, double tap it to put it back over the picture's top left. [home] is the picture's place on the
 * screen (where it starts); [content] draws the scope.
 */
@Composable
internal fun FloatingScope(home: Rect?, content: @Composable (Modifier) -> Unit) {
    val ctx = LocalContext.current
    val density = LocalDensity.current
    var saved by remember { mutableStateOf(ScopePlace.load(ctx)) }
    var origin by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().onGloballyPositioned { origin = it.boundsInRoot().topLeft }) {
        val areaW = maxWidth.value; val areaH = maxHeight.value
        // (as before: over the picture's top left, 48 % of its width and 62 % of its height)
        val start = home?.let { r ->
            with(density) {
                ScopePlace.Place(((r.left - origin.x).toDp().value + 8f) / areaW, ((r.top - origin.y).toDp().value + 8f) / areaH,
                    0.48f * r.width.toDp().value, 0.62f * r.height.toDp().value)
            }
        } ?: ScopePlace.Place(0.02f, 0.08f, 0.48f * areaW, 0.3f * areaH)
        var live by remember { mutableStateOf<ScopePlace.Place?>(null) }
        val pl = ScopePlace.fit(live ?: saved ?: start, areaW, areaH)
        fun commit(p: ScopePlace.Place) { val f = ScopePlace.fit(p, areaW, areaH); saved = f; live = null; ScopePlace.save(ctx, f) }
        Box(
            Modifier.offset { IntOffset((pl.x * areaW).dp.roundToPx(), (pl.y * areaH).dp.roundToPx()) }
                .size(pl.wDp.dp, pl.hDp.dp).testTag("scopeFloat")
                // move: one finger anywhere on it; double tap: back over the picture
                .pointerInput(areaW, areaH) {
                    // (the last tap's lift, in the events' own time; none yet)
                    var lastUp: Long? = null
                    awaitEachGesture {
                        val down = awaitFirstDown()
                        if (lastUp?.let { down.uptimeMillis - it < viewConfiguration.doubleTapTimeoutMillis } == true) {
                            down.consume(); lastUp = null
                            saved = null; live = null; ScopePlace.save(ctx, null)
                            return@awaitEachGesture
                        }
                        val from = ScopePlace.fit(live ?: saved ?: start, areaW, areaH)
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
                                cur = ScopePlace.fit(from.copy(x = from.x + d.x.toDp().value / areaW, y = from.y + d.y.toDp().value / areaH), areaW, areaH)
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
                    .pointerInput(areaW, areaH) {
                        awaitEachGesture {
                            val down = awaitFirstDown()
                            down.consume()
                            val from = ScopePlace.fit(live ?: saved ?: start, areaW, areaH)
                            var cur = from
                            var d = Offset.Zero
                            while (true) {
                                val ev = awaitPointerEvent()
                                val c = ev.changes.firstOrNull { it.id == down.id } ?: break
                                if (!c.pressed) { if (ev.isSystemCancel()) { live = null; return@awaitEachGesture }; break }
                                d += c.position - c.previousPosition
                                cur = ScopePlace.fit(from.copy(wDp = from.wDp + d.x.toDp().value, hDp = from.hDp + d.y.toDp().value), areaW, areaH)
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
