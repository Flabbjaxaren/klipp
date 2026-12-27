package se.gendut.klipp

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import kotlin.math.roundToInt

/*
 * How the parts of the editor move when the app moves them: a panel comes or goes, the picture makes room, a row of tools
 * steps aside. What changes together starts in the same frame and takes the same time along the same curve, so the edges
 * that meet stay together.
 *
 * Not for what a finger lets go of (a spring that goes on with its speed), not for what follows the keyboard (its insets,
 * see WriteMotion), and not for small answers to a touch (a button's shape or color).
 */

/** How long a panel is on its way (ms). */
internal const val PANEL_MOVE_MS = 300

/** On its way with the first frame, and with a lower top speed than the standard curve: a panel crosses most of the screen. */
private val PANEL_EASE = CubicBezierEasing(0.3f, 0.1f, 0.5f, 1f)

/** The one move of panels, the picture and the rows of tools. (With the phone's animations off it is there at once.) */
internal fun <T> panelMove(): TweenSpec<T> = tween(PANEL_MOVE_MS, easing = PANEL_EASE)

/**
 * How far a panel has come: 0 = away, 1 = in place. Turned around halfway it goes back from where it is on the same move
 * as the picture's height does. (An AnimatedVisibility doesn't: interrupted, it leaves its tween for a quicker spring of
 * its own, and the panel's edge and the picture's came apart.)
 */
@Composable
internal fun panelWay(visible: Boolean, move: FiniteAnimationSpec<Float> = panelMove()): State<Float> =
    animateFloatAsState(if (visible) 1f else 0f, move, label = "panelWay")

/**
 * How far under its place (px) a panel is along its [panelWay], where the way down isn't as long as the way up: the page it
 * lies in changes height meanwhile. Each way's length is settled as it begins, and one turned around goes on from where the
 * panel is. Asked in placement; made anew with the panel.
 */
internal class PanelFall {
    private var up: Boolean? = null
    /** Where this way began: how far the panel had come (0..1), and how far under its place it was. */
    private var begun = 0f
    private var from = 0f
    private var end = 0f
    /** How far a finger had pulled the panel as it let go: the way down begins there. */
    var pulled = 0f

    /** [now]: how far the panel has come; [height]: its own, all of which it comes up; [out]: how far down it is out of sight. */
    fun at(visible: Boolean, now: Float, height: Int, out: () -> Int): Float {
        if (visible != up) {
            val first = up == null
            // (the way it leaves has gone on a frame since the panel was last placed: where that way has it now, as the
            // picture is – from where it was last seen the panel stayed a frame behind the picture)
            val here = if (first) 0f else along(now)
            up = visible
            if (visible) {
                begun = if (first) 0f else now
                from = if (first) height.toFloat() else here
            } else {
                begun = if (first) 1f else now
                from = here + pulled
                end = maxOf(out().toFloat(), from)
            }
            pulled = 0f
        }
        return along(now)
    }

    /** Where the way it is on has the panel at [now]. */
    private fun along(now: Float): Float = wayAt(up == true, now, begun, from, end)
}

/** A way that began at [begun] with the panel [from] px off: up it ends at 0, down at [end]. */
private fun wayAt(up: Boolean, now: Float, begun: Float, from: Float, end: Float): Float = when {
    up -> if (now >= 1f || begun >= 1f) 0f else from * (1f - now) / (1f - begun)
    begun <= 0f -> end
    else -> end + (from - end) * now / begun
}

/**
 * A finger's pull handed over to the panel's own way out, so that one move has all of it: [pullDownToClose] tells of it
 * ([letGo]), [panelWay] goes on with the finger's speed and [PanelSlide] places the panel from where it was let go. (Its
 * way out was added to a slide of the panel's own: down twice as fast, and what it dimmed on another clock.)
 *
 * What is kept here is how far (px) the panel lies from where its way alone would have it. Turned around on the way out
 * that goes back to nothing along the way in. Remembered with what shows the panel; the panel lies at the foot of its slide.
 */
internal class PanelPull {
    /** [px]: how far down the finger had it; [speed]: px/s, down; [own]: the height of what is seen of the panel. */
    private class LetGo(val px: Float, val speed: Float, val own: Int)

    private var last by mutableStateOf<LetGo?>(null)
    /** The one the way out began with, and the one whose speed has been asked for. (Plain: set while placing.) */
    private var taken: LetGo? = null
    private var asked: LetGo? = null

    private var up = false
    private var begun = 0f
    private var from = 0f
    private var end = 0f
    private var travel = 0f

    fun letGo(px: Float, speed: Float, own: Int) { last = LetGo(px, speed, own) }

    /** The panel wasn't closed after all: how far down it is held, which is the finger's again. Null: it is on its way out. */
    fun takeBack(): Float? = last?.takeIf { it !== taken }?.let { last = null; it.px }

    /** How far from its way's own place the panel lies, having come [now] (0..1) of its slide of [travel] px. In placement. */
    fun at(visible: Boolean, now: Float, travel: Float): Float {
        this.travel = travel
        val new = last?.takeIf { it !== taken }
        if (visible != up || !visible && new != null) {
            // (where the way it leaves has it now, not where it was last placed: see PanelFall)
            val here = along(now)
            up = visible
            begun = now
            from = if (visible && now <= 0f) 0f else here + (new?.px ?: 0f)
            // (a panel lower than its slide is out of sight before the slide's end: let go of it ends there, with its dimming)
            end = if (!visible && new != null) minOf(new.own - travel, 0f) else 0f
            taken = last
        }
        // (let go of, and what shows it hasn't closed it yet: it stays where the finger had it)
        return along(now) + if (visible && new != null) new.px else 0f
    }

    private fun along(now: Float): Float = wayAt(up, now, begun, from, end)

    /** The finger's speed as the way's own (1/s), the panel having come [now]; null when no finger let go. Once for each. */
    fun speed(now: Float): Float? {
        val l = last?.takeIf { it !== asked } ?: return null
        asked = l
        // (asked before or after the panel is placed on its way out: from the same place)
        val start = (1f - now) * travel + if (l === taken) from else along(now) + l.px
        return (-l.speed * now / (l.own - start).coerceAtLeast(1f)).coerceAtLeast(-PULL_SPEED_MAX)
    }
}

/** Faster (1/s) than this the panel is gone with the next frame anyway. */
private const val PULL_SPEED_MAX = 60f

/** As [panelWay], but let go of by a finger the panel goes on out with its speed ([pull]). */
@Composable
internal fun panelWay(visible: Boolean, pull: PanelPull): State<Float> {
    val way = remember { Animatable(if (visible) 1f else 0f) }
    LaunchedEffect(visible) {
        val to = if (visible) 1f else 0f
        val flung = pull.speed(way.value)
        if (way.value == to) return@LaunchedEffect
        if (visible || flung == null) way.animateTo(to, panelMove())
        // (doesn't swing, and is there in about as long as every other panel)
        else way.animateTo(to, spring(1f, 800f, visibilityThreshold = 0.002f), initialVelocity = flung)
    }
    return way.asState()
}

/**
 * How far (0..1) the bar at the bottom has come where the clip sheet makes it step aside: as far as the sheet ([panel], its
 * own way) has gone, also with a finger's speed, and no farther than its other reasons let it ([own]). The sheet belongs to
 * the first page: with the pages ([page], 0 = the first) moving on, the bar comes back with them.
 */
internal fun barBesidePanel(own: Float, panel: Float, page: Float): Float =
    minOf(own, 1f - clipSheetThere(panel, page))

/** How far (0..1) the clip sheet has come on what is seen of the first page (see [barBesidePanel]). */
internal fun clipSheetThere(panel: Float, page: Float): Float = panel.coerceIn(0f, 1f) * (1f - page.coerceIn(0f, 1f))

/**
 * How far (0..1) what makes room for the clip sheet has gone: along the sheet's own way ([panel]), also with a finger's
 * speed, and no farther than its other reasons let it ([wanted]: looked at while the sheet is [open], on their own move
 * while it is up). What the sheet leaves behind goes back with it alone. Read only where it changes: with [wanted] false
 * the sheet's way composes nothing.
 */
@Composable
internal fun besideClipSheet(open: Boolean, wanted: Boolean, panel: State<Float>): State<Float> {
    val held = remember { booleanArrayOf(false) }
    if (open) held[0] = wanted
    // (with the sheet away nothing of it is seen: settled at once, and the sheet's way alone has it from the first frame)
    val away = Snapshot.withoutReadObservation { panel.value <= 0f }
    val own = animateFloatAsState(if (held[0]) 1f else 0f, if (away) snap() else panelMove(), label = "besideClipSheet")
    return remember(own, panel) { derivedStateOf { minOf(own.value, panel.value.coerceIn(0f, 1f)) } }
}

/**
 * A panel that slides in from below along [way] and is gone when it has slid out. Only placed anew on its way, never
 * measured or composed. [share]: how much of its height it slides; [fade]: it fades as well. [pull]: it can be pulled
 * down, with the same one given to [pullDownToClose] and [panelWay].
 */
@Composable
internal fun PanelSlide(
    visible: Boolean,
    modifier: Modifier = Modifier,
    pull: PanelPull? = null,
    way: State<Float> = if (pull != null) panelWay(visible, pull) else panelWay(visible),
    share: Float = 1f,
    fade: Boolean = false,
    content: @Composable () -> Unit,
) {
    val there by remember(way) { derivedStateOf { way.value > 0f } }
    if (visible || there) Box(
        modifier.layout { m, c ->
            val p = m.measure(c)
            layout(p.width, p.height) {
                val travel = share * p.height
                val pulled = pull?.at(visible, way.value, travel) ?: 0f
                p.placeWithLayer(0, ((1f - way.value) * travel + pulled).roundToInt()) { alpha = if (fade) way.value.coerceIn(0f, 1f) else 1f }
            }
        },
        propagateMinConstraints = true,
    ) { content() }
}
