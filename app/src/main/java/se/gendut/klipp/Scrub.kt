package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import kotlin.math.abs
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Scrub speed by how far the finger has moved down from where it went down: a dead zone, then every [stepPx] halves
 * the speed (1×, ½, ¼, ⅛, 1/16). The time is re-anchored at each change, so nothing jumps – only the rate changes.
 * Plain logic (no Compose), shared by the timeline ruler, the program monitor and the source scrub bar.
 */
class ScrubTiers(private val deadPx: Float, private val stepPx: Float, private val maxTier: Int = 4) {
    var tier = 0
        private set
    /** The current speed factor (1, 0.5, 0.25 …). */
    val factor: Double get() = 1.0 / (1 shl tier)
    private var anchorX = 0f
    private var anchorT = 0.0
    private var startY = 0f

    fun start(x: Float, y: Float, t: Double) { anchorX = x; anchorT = t; startY = y; tier = 0 }

    /** The tier the finger's depth asks for, with a little hysteresis (no flicker at a boundary). */
    private fun wanted(dy: Float): Int {
        fun edge(k: Int) = deadPx + (k - 1) * stepPx // depth where tier k begins
        var k = tier
        while (k < maxTier && dy >= edge(k + 1)) k++
        while (k > 0 && dy < edge(k) - stepPx * 0.25f) k--
        return k
    }

    /** The time for the finger at ([x], [y]); [secPerPx] is the full-speed rate (negative = inverted). True in [changed] when the tier changed. */
    fun at(x: Float, y: Float, secPerPx: Double): Double {
        val want = wanted(y - startY)
        changed = want != tier
        if (changed) {
            anchorT += (x - anchorX) * secPerPx * factor
            anchorX = x
            tier = want
        }
        return anchorT + (x - anchorX) * secPerPx * factor
    }

    /** The last call to [at] changed the tier (for a haptic tick). */
    var changed = false
        private set

    companion object {
        fun label(tier: Int): String = when (tier) { 0 -> "1×"; 1 -> "½×"; 2 -> "¼×"; 3 -> "⅛×"; else -> "1/${1 shl tier}×" }
    }
}

/** A small pill with the scrub speed while it is slower than normal. */
@Composable
fun ScrubSpeedBadge(tier: Int, modifier: Modifier = Modifier) {
    AnimatedVisibility(tier > 0, modifier = modifier, enter = scaleIn(spring(0.5f, 600f), initialScale = 0.7f) + fadeIn(), exit = scaleOut(targetScale = 0.7f) + fadeOut()) {
        Text(
            ScrubTiers.label(tier.coerceAtLeast(1)), color = K.PrimarySoft, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(K.PrimaryContainer).padding(horizontal = 9.dp, vertical = 3.dp).testTag("scrubSpeed"),
        )
    }
}

/** Full monitor width = this many seconds when the picture is scrubbed at full speed. */
private const val MONITOR_SCRUB_SECONDS = 6.0

/**
 * Touch on the program picture: drag sideways = scrub (slower the further down the finger goes, see [ScrubTiers]),
 * a second finger tapping while the first is held = one frame forward (right of it) or back (left of it), double tap =
 * [onDoubleTap]. Off while [enabled] is false (the picture's own tools – motion, color windows – have it then).
 *
 * With [within] (the color page): only the scrub, kept inside the range it gives – the clip being graded. The picture
 * has its own double tap and two-finger zoom there, and a zoomed picture is moved with the finger instead.
 *
 * With [pictureZoom] (the edit page's picture can be zoomed, see [pictureZoomable]): the picture's own touch has the double
 * tap and the pinch, a zoomed picture is moved with the finger, and the second finger steps a frame when it is lifted
 * again after a tap – a second finger that moves (a pinch) steps nothing.
 *
 * With [onHold] (the color page): one finger held still on the picture for a long press shows it without its grade
 * until it lets go – onHold(true), then onHold(false) whatever ends it (a lift, a second finger, the system).
 */
fun Modifier.monitorTouch(
    state: EditorState,
    enabled: Boolean,
    haptics: Haptics,
    onTier: (Int) -> Unit,
    onDoubleTap: () -> Unit,
    within: (() -> ClosedFloatingPointRange<Float>?)? = null,
    pictureZoom: Boolean = false,
    onHold: ((Boolean) -> Unit)? = null,
): Modifier = this.pointerInput(enabled, within != null, pictureZoom, onHold != null) {
    if (!enabled) return@pointerInput
    val color = within != null
    // the picture has its own double tap and pinch (and moves a zoomed picture)
    val zoomHost = color || pictureZoom
    var lastTapUp = 0L
    var lastTapPos = androidx.compose.ui.geometry.Offset.Zero
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        // (on the color page the picture's double tap has taken the press already)
        if (down.isConsumed && !zoomHost) return@awaitEachGesture
        if (!zoomHost && down.uptimeMillis - lastTapUp < viewConfiguration.doubleTapTimeoutMillis && (down.position - lastTapPos).getDistance() < 48.dp.toPx()) {
            lastTapUp = 0L
            haptics.confirm()
            onDoubleTap()
            return@awaitEachGesture
        }
        val tiers = ScrubTiers(32.dp.toPx(), 48.dp.toPx())
        val secPerPx = MONITOR_SCRUB_SECONDS / size.width.coerceAtLeast(1)
        var scrubbing = false
        var stepped = false
        var moved = false
        // more than one finger was down at some point: never a scrub (a pinch that ends with one finger still moving)
        var multi = false
        // (pictureZoom) the second finger's tap that steps a frame when it lifts: its id, down time, place and direction
        var tapId: androidx.compose.ui.input.pointer.PointerId? = null
        var tapAt = 0L
        var tapFrom = androidx.compose.ui.geometry.Offset.Zero
        var tapDir = 0
        fun step(dir: Int) {
            state.playing = false
            state.playhead = snapFrame((state.playhead + dir * FRAME).coerceIn(0f, state.projectEnd.coerceAtLeast(0f)))
            haptics.tick()
            stepped = true
        }
        // (onHold) the finger held still past a long press: the picture without its grade until it ends
        var holding = false
        try { while (true) {
            val waitHold = onHold != null && !holding && !scrubbing && !stepped && !moved && !multi
            val ev = if (!waitHold) awaitPointerEvent() else {
                val left = viewConfiguration.longPressTimeoutMillis - (android.os.SystemClock.uptimeMillis() - down.uptimeMillis)
                var e = if (left > 0) withTimeoutOrNull(left) { awaitPointerEvent() } else null
                if (e == null) {
                    holding = true
                    state.playing = false
                    haptics.tick()
                    onHold?.invoke(true)
                    e = awaitPointerEvent()
                }
                e
            }
            if (holding) {
                // held: nothing else until it ends (a second finger ends it – the picture's pinch takes over)
                val c = ev.changes.firstOrNull { it.id == down.id }
                if (c == null || !c.pressed || ev.changes.count { it.pressed } > 1) break
                c.consume()
                continue
            }
            if (ev.changes.count { it.pressed } > 1) multi = true
            // two fingers on the color page: the picture's zoom
            if (color && !scrubbing && ev.changes.count { it.pressed } > 1) break
            if (!color) for (c in ev.changes) if (c.id != down.id && c.changedToDownIgnoreConsumed() && !scrubbing) {
                val first = ev.changes.firstOrNull { it.id == down.id }?.position ?: down.position
                val dir = if (c.position.x >= first.x) 1 else -1
                if (pictureZoom) { tapId = c.id; tapAt = c.uptimeMillis; tapFrom = c.position; tapDir = dir }
                else { step(dir); c.consume() }
            }
            tapId?.let { id ->
                val t = ev.changes.firstOrNull { it.id == id }
                when {
                    t == null -> tapId = null
                    // the picture's pinch took it, or it moved: not a tap
                    t.isConsumed || (t.position - tapFrom).getDistance() > viewConfiguration.touchSlop -> tapId = null
                    !t.pressed -> {
                        if (t.uptimeMillis - tapAt < viewConfiguration.longPressTimeoutMillis) { step(tapDir); t.consume() }
                        tapId = null
                    }
                }
            }
            val c = ev.changes.firstOrNull { it.id == down.id } ?: break
            if (!c.pressed) {
                if (!scrubbing && !stepped && !moved && c.uptimeMillis - down.uptimeMillis < viewConfiguration.longPressTimeoutMillis) {
                    lastTapUp = c.uptimeMillis; lastTapPos = c.position
                }
                break
            }
            // the picture's own touch took the finger (a zoomed picture moved, a pinch)
            if (zoomHost && !scrubbing && c.isConsumed) break
            val d = c.position - down.position
            if (d.getDistance() > viewConfiguration.touchSlop) moved = true
            if (!scrubbing && !stepped && !multi && ev.changes.count { it.pressed } == 1 && abs(d.x) > viewConfiguration.touchSlop && abs(d.x) > abs(d.y)) {
                scrubbing = true
                state.playing = false
                tiers.start(c.position.x, down.position.y, state.playhead.toDouble())
            }
            if (scrubbing) {
                val lim = within?.invoke()
                val t = tiers.at(c.position.x, c.position.y, secPerPx).coerceIn(0.0, state.projectEnd.toDouble().coerceAtLeast(0.0))
                if (tiers.changed) { onTier(tiers.tier); haptics.tick() }
                state.playhead = if (lim != null) snapFrame(t.toFloat()).coerceIn(lim.start, lim.endInclusive) else t.toFloat()
                c.consume()
            }
        } } finally {
            if (holding) onHold?.invoke(false)
        }
        if (scrubbing) onTier(0)
    }
}
