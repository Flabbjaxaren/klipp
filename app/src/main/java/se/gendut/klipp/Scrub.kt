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
import androidx.compose.animation.core.animateDecay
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

/**
 * A finger held still never is: the contact wanders a pixel or two all the time, each of them moved the playhead, and the
 * picture's landing began again – it came only once the finger had been lifted. The place follows the finger as on a
 * short leash instead: not at all within [slackPx], then along with it, that much behind. A finger that rests has the slack
 * around it on both sides (it stopped at the leash's end); what it lags for that is taken back little by little as it
 * moves on. Nothing jumps when it begins to move, a slow drag is followed all the way, and only the wander is gone (about
 * 2 dp is what a finger can't tell apart on a scrubber). And a thumb rolls as it is lifted: a finger that had rested
 * leaves the place it rested on ([lift]). Plain logic (px and ms), shared by everything that scrubs.
 */
class FingerLeash(private val slackPx: Float, private val liftPx: Float) {
    private var at = 0f
    private var finger = 0f
    // the finger's place against [at] in the middle of the slack
    private var middle = 0f
    private var centred = false
    private var movedAt = 0L
    // where the finger last rested, and when it left there
    private var restedAt = 0f
    private var leftAt = Long.MIN_VALUE / 2

    fun start(x: Float, ms: Long) {
        at = x; finger = x; middle = 0f; centred = false; movedAt = ms; restedAt = x; leftAt = Long.MIN_VALUE / 2
    }

    /** The place for the finger at [x]. */
    fun at(x: Float, ms: Long): Float {
        val rested = ms - movedAt >= REST_MS
        // (within bounds: moved on a hair at a time with a rest after each, it would fall further behind every time)
        if (rested && !centred) { middle = (finger - at).coerceIn(-2 * slackPx, 2 * slackPx); centred = true }
        leaving = false
        val step = abs(x - finger)
        finger = x
        val off = x - at - middle
        if (abs(off) <= slackPx) return at
        if (rested) { restedAt = at; leftAt = ms; leaving = true }
        centred = false
        movedAt = ms
        at += if (off > 0) off - slackPx else off + slackPx
        val back = middle.coerceIn(-step * CATCH_UP, step * CATCH_UP)
        // (only the way the finger goes: catching up never moves the place against it)
        if (back * off > 0) { middle -= back; at += back }
        return at
    }

    /** The latest [at] left a place the finger had rested on: what stood until then is what [rolled] goes back to. */
    var leaving = false
        private set

    /** Lifted at [ms]: whether the finger only left the place it rested on as it was lifted – then that place stands. */
    fun rolled(ms: Long): Boolean {
        val back = ms - leftAt <= LIFT_MS && abs(at - restedAt) <= liftPx
        if (back) { at = restedAt; movedAt = leftAt - REST_MS }
        return back
    }

    /** The place when the finger is lifted (see [rolled]). */
    fun lift(ms: Long): Float { rolled(ms); return at }

    /** Whether the finger rests (then nothing runs on as it is lifted). */
    fun resting(ms: Long): Boolean = ms - movedAt >= REST_MS

    companion object {
        const val REST_MS = 90L
        const val LIFT_MS = 80L
        /** How much of the finger's own way is added while the place has some lag to take back. */
        private const val CATCH_UP = 0.2f
        /** Half the wander taken away, and how far a lifted thumb may roll (dp). */
        const val SLACK_DP = 1.5f
        const val LIFT_DP = 5f
        fun of(density: androidx.compose.ui.unit.Density) = FingerLeash(SLACK_DP * density.density, LIFT_DP * density.density)
    }
}

/**
 * What was let go moving runs on: slowing as before, but ended while it still moves ([STOP_DP] a second) with a short, soft
 * stop where it would come to stand – on one of [grid]'s places, counted from [origin], when there is a grid (whole frames). Left to die out by itself it crept on for over a second at less than
 * a frame at a time – and the picture can't land before it stands (the user: "it takes a LONG time before it stops").
 * [v] px a second; [step] gets each new place and says whether to go on.
 */
internal suspend fun runOut(from: Float, v: Float, density: Float, grid: Float = 0f, origin: Float = 0f, step: (Float) -> Boolean) {
    if (abs(v) < LEAST_DP * density) return
    var at = from
    var speed = v
    var on = true
    androidx.compose.animation.core.AnimationState(from, v).animateDecay(
        androidx.compose.animation.core.exponentialDecay(frictionMultiplier = 1.4f, absVelocityThreshold = STOP_DP * density)) {
        at = value; speed = velocity
        on = step(value)
        if (!on) cancelAnimation()
    }
    if (!on) return
    // (critically damped, begun at the speed it has: it neither turns back nor passes the place)
    var end = at + speed / STOP_RATE
    if (grid > 0f) {
        end = origin + kotlin.math.round((end - origin) / grid) * grid
        // (the nearest one behind it: the next one ahead)
        if ((end - at) * speed < 0f) end += kotlin.math.sign(speed) * grid
    }
    // (nearer than its speed carries it: it slows to that at once – past the place and back again would show)
    val most = abs(end - at) * STOP_RATE
    androidx.compose.animation.core.animate(at, end, speed.coerceIn(-most, most), androidx.compose.animation.core.spring(1f, STOP_RATE * STOP_RATE, visibilityThreshold = 0.5f)) { x, _ -> step(x) }
}

/** Slower than this let go (dp/s), nothing runs on: a thumb lifted, not a throw. */
private const val LEAST_DP = 120f
/** The run ends here (dp/s), and how fast the soft stop is (1/s). */
private const val STOP_DP = 70f
private const val STOP_RATE = 26f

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
        val leash = FingerLeash.of(this)
        val secPerPx = MONITOR_SCRUB_SECONDS / size.width.coerceAtLeast(1)
        var scrubbing = false
        var restPh = state.playhead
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
                // (the playhead itself, not the finger's place again: the speed may have changed on the way)
                if (scrubbing && leash.rolled(c.uptimeMillis)) state.playhead = restPh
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
                state.scrubFinger = true
                state.playing = false
                tiers.start(c.position.x, down.position.y, state.playhead.toDouble())
                leash.start(c.position.x, c.uptimeMillis)
            }
            if (scrubbing) {
                val lim = within?.invoke()
                val x = leash.at(c.position.x, c.uptimeMillis)
                if (leash.leaving) restPh = state.playhead
                val t = tiers.at(x, c.position.y, secPerPx).coerceIn(0.0, state.projectEnd.toDouble().coerceAtLeast(0.0))
                if (tiers.changed) { onTier(tiers.tier); haptics.tick() }
                state.playhead = if (lim != null) snapFrame(t.toFloat()).coerceIn(lim.start, lim.endInclusive) else t.toFloat()
                c.consume()
            }
        } } finally {
            if (scrubbing) state.scrubFinger = false
            if (holding) onHold?.invoke(false)
        }
        if (scrubbing) onTier(0)
    }
}
