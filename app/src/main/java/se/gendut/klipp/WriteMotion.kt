package se.gendut.klipp

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.flow.first
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt

/*
 * Write and the keyboard, in portrait.
 *
 * The phone tells of its keyboard after a frame has been composed but before it is laid out. Whatever is decided from the
 * insets themselves is therefore decided twice in that frame, differently. So there is one owner, [WriteMotion], and two
 * kinds of values:
 *  - what is so or not (typing, the keyboard's height in the end, whether it has arrived) is one immutable [WriteStage],
 *    replaced only as a frame begins, before anything is composed: composition and layout always see the same one;
 *  - how far the keyboard has come is read from its insets in layout alone, along the way the stage has laid out.
 *
 * Some phones move the keyboard without telling how far it has come: the insets stand still, or give the end alone. All of
 * Write is therefore laid out for a height of its own, [WriteMotion.shown]: the insets' as long as they move in ordinary
 * steps, and else [KeyboardPace]'s, on to the same end without a leap.
 */

/** The panel rises from the timeline while the monitor makes room, and goes down again while the monitor takes it back. */
internal const val WRITE_ENTER_MS = PANEL_MOVE_MS
/** The one move of the panel, the monitor and the timeline's row of tools: every panel's (see PanelMotion). */
internal fun <T> writeMove(): TweenSpec<T> = panelMove()
/** The captions' tabs, which are the row over Write. */
internal val WRITE_TABS = 44.dp
/** Let go of when pulled down, it slides on out. */
internal const val WRITE_PULLED_MS = 180
/** That move, of the panel and of the picture that takes its room back: quick from the start, as the finger was. */
internal fun <T> writePulledMove(): TweenSpec<T> = tween(WRITE_PULLED_MS, easing = LinearOutSlowInEasing)

/** A keyboard on its way whose insets have stood still this long (ms) is gone on for without them. */
internal const val KEYS_STILL_MS = 40L
/** A larger part of the keyboard than this in one step is no movement to follow but a leap to smooth out. */
private const val KEYS_LEAP = 0.25f
/** How quickly the layout goes on by itself (1/s): there in about a third of a second. */
private const val KEYS_PACE = 24f
/** The longest a frame counts as (s): after a slow one the move goes on, it doesn't leap to catch up. */
private const val KEYS_FRAME_MAX = 0.034f
private const val KEYS_FRAME = 0.016f

/** The phone's own account of its keyboard, read live. Heights in px from the window's bottom. */
internal class KeyboardInsets(
    val now: () -> Int,
    /** Where it is going: its height when it has arrived, 0 when it leaves. */
    val goal: () -> Int,
    /** It can be seen, also on its way out. */
    val seen: () -> Boolean = { goal() > 0 },
    /** It is up without taking any room. */
    val floating: () -> Boolean = { false },
    /** What the system's bars and the camera cover at the window's bottom. */
    val under: () -> Int = { 0 },
    /** The phone's animations are off: everything stands where it ends at once. */
    val still: () -> Boolean = { false },
)

/**
 * The keyboard as the layout knows it: [up] or not, [height] in the end, and the way there – from [from] (0..1), where the
 * layout was when the keyboard, then [start] high, was told to go. A keyboard turned round halfway, or one that grows, goes
 * on from where things are.
 */
internal class Keyboard(
    val up: Boolean = false,
    val seen: Boolean = false,
    val height: Int = 0,
    /** Its height the last time it took room. */
    val docked: Int = 0,
    /** The move is over, and stays so whatever the insets say until the keyboard is told to go somewhere else. */
    val arrived: Boolean = true,
    private val from: Float = 0f,
    val start: Int = 0,
) {
    private val end: Float get() = if (up) 1f else 0f

    /** How far (0..1) the layout is from without the keyboard to with it, the keyboard being [now] high. */
    fun way(now: Int): Float =
        if (arrived || start == height) end
        else from + (end - from) * ((now - start).toFloat() / (height - start)).coerceIn(0f, 1f)

    /** The keyboard after the insets have been read; the same object when nothing is new. */
    fun next(now: Int, goal: Int, seen: Boolean, floating: Boolean): Keyboard {
        val up = goal > 0 || floating
        val there = now == goal
        if (up != this.up || goal != height)
            return Keyboard(up, seen, goal, if (goal > 0) goal else docked, there, way(now), now)
        if (seen == this.seen && (arrived || !there)) return this
        return Keyboard(up, seen, goal, docked, arrived || there, from, start)
    }
}

/**
 * The keyboard's height as Write is laid out for it, on the way to where the keyboard is told to go: [at] as this frame
 * began. It never goes back on its way. The insets are followed until they stand still or leap; from then on the move is
 * its own ([own]) until it is over, also when it is turned round: followed anew it would leap to them.
 */
internal class KeyboardPace(
    private val at: Float = 0f,
    /** px/s */
    private val speed: Float = 0f,
    private val own: Boolean = false,
    /** What the insets said as the frame began, and when that last was something new (ns). */
    private val said: Int = 0,
    private val saidAt: Long = 0L,
    private val time: Long = 0L,
    /** The keyboard's room was Write's: else the insets are the height. */
    val on: Boolean = false,
) {
    /** The height to lay out for, the insets saying [now]. */
    fun shown(now: Int, k: Keyboard): Int = when {
        !on -> now
        k.arrived -> k.height
        !own && ahead(now, k) in 0f..leap(k) -> now
        else -> at.roundToInt()
    }

    private fun way(k: Keyboard) = if (k.height >= k.start) 1f else -1f
    private fun ahead(now: Int, k: Keyboard) = (now - at) * way(k)
    private fun leap(k: Keyboard) = KEYS_LEAP * maxOf(k.start, k.height)

    /** The next frame's, begun at [time]; [was] is the keyboard as it was until now, [k] as it is told to be. */
    fun next(now: Int, was: Keyboard, k: Keyboard, time: Long): KeyboardPace {
        val here = shown(now, was)
        if (k.arrived) return KeyboardPace(k.height.toFloat(), said = now, saidAt = time, time = time, on = true)
        val begins = !on || was.arrived
        val dt = if (begins) KEYS_FRAME else ((time - this.time) / 1e9f).coerceIn(0f, KEYS_FRAME_MAX)
        val led = own && !begins
        val from = if (led) at else here.toFloat()
        val v = when {
            begins || dt == 0f -> 0f
            led -> speed
            else -> (from - at) / dt
        }.let { if (it * way(k) < 0f) 0f else it }
        val news = begins || now != said || was !== k && !led
        val since = if (news) time else saidAt
        val leads = led || time - since > KEYS_STILL_MS * 1_000_000 || (now - from) * way(k) > leap(k)
        if (!leads) return KeyboardPace(from, v, false, now, since, time, true)
        // (a spring that just doesn't swing, stepped exactly: as smooth at 60 frames as at 120)
        val left = from - k.height
        val c = v + KEYS_PACE * left
        val fade = exp(-KEYS_PACE * dt)
        val rest = (left + c * dt) * fade
        val there = abs(rest) < 2f || rest * way(k) > 0f
        return KeyboardPace(if (there) k.height.toFloat() else k.height + rest, (v - c * KEYS_PACE * dt) * fade, true, now, since, time, true)
    }
}

/** Everything about Write and the keyboard that is so or not; see the top of the file. */
internal data class WriteStage(
    val keyboard: Keyboard = Keyboard(),
    /** Write is open, or was as its keyboard began to leave. */
    val opened: Boolean = false,
    /** The bars' room at the page's foot without the keyboard: with it some phones make their own bar higher. */
    val under: Int = 0,
    /** The window [under] was measured in. */
    val window: Any? = null,
    /** The insets say that nothing of the keyboard is left, whatever the layout has come to. */
    val down: Boolean = true,
    /** The head is the typed text's: it changes halfway, where neither is seen. */
    val headTyped: Boolean = false,
    /** [under] waits for the bars to be as they were: some phones make them lower a little after the keyboard is gone. */
    val underHeld: Boolean = false,
    /** Undo and redo stay where they are: the keyboard comes with the panel's own way in, whose timeline isn't in place yet. */
    val footStays: Boolean = false,
)

/** What is seen (px) of Write's timeline over the page's foot without the keyboard, and over the keys with it. */
internal data class StripSeen(val rest: Int, val typed: Int)

/** A row [height] px high that steps aside: what is left of it (whole px, as it is laid out) at [f]. */
internal fun steppedHeight(height: Int, f: Float): Int = (height * (1f - f)).roundToInt().coerceIn(0, height)

/** Whole px between [rest] (0) and [typed] (1), exact at both ends. */
internal fun between(rest: Int, typed: Int, f: Float): Int =
    if (f <= 0f) rest else if (f >= 1f) typed else (rest + (typed - rest) * f).roundToInt()

/** The picture's height (whole px, as it is laid out) at [f]: from [now] without typing to [type]. */
internal fun writePicture(f: Float, now: Float, type: Float): Int =
    (if (f <= 0f) now else if (f >= 1f) type else now + (type - now) * f).roundToInt()

/**
 * How much (px) the page has left to shrink (−) or grow (+) until the move is over: with it the panel has its final height
 * from the first frame. [now]: the picture's height without typing as it is animated, [end] where that ends, [type] while
 * typing. [rows]: the rows that step aside for typing. Counted in the same whole px as the parts are laid out in: rounded
 * by itself, the sum was a pixel off on some frames, and the panel was measured anew for each of those.
 */
internal fun writeRest(typing: Boolean, f: Float, now: Float, end: Float, type: Float, rows: IntArray): Int =
    writePicture(f, now, type) + rows.sumOf { steppedHeight(it, f) } - if (typing) type.roundToInt() else end.roundToInt() + rows.sum()

/**
 * How far over the page's foot Write's timeline begins, both ways: from where it is without the keyboard ([rest]) to where
 * [typed] px of it are seen over the keys ([keys] high in the end), a little on every frame of the whole move and never less
 * than those px over the keyboard, [now] high.
 *
 * What it has over the keyboard to begin with goes along [f]. Counted from [now] and not from [keys], a keyboard that grows
 * or turns round to another height carries it on without a leap, and one that floats ([f] is 1, [now] 0) leaves it at rest.
 * A keyboard too low to reach it lets it down along [f] instead.
 */
internal fun writeStripOver(now: Int, keys: Int, typed: Int, rest: Int, f: Float): Int = maxOf(
    if (keys == 0 || keys + typed >= rest) rest else between(rest, keys + typed, f),
    if (now > 0) now + typed + (if (keys + typed >= rest) between((rest - typed).coerceAtLeast(0), 0, f) else 0) else 0,
)

/** The picture's height (px) without typing as the app lays it out ([set]) and in the end, and while typing. */
internal data class WritePicture(val set: Float = 0f, val end: Float = 0f, val type: Float = 0f)

/** What Write is laid out for: the keyboard up or not, and what it takes (px) of the page's foot. */
internal data class WriteRoom(val typing: Boolean = false, val keys: Int = 0)

/** The owner of Write's layout around the keyboard. Sideways, and on a page of its own, the keyboard is the page's and nothing moves here. */
internal class WriteMotion(private val state: EditorState) {
    /** The edit page shows in portrait. */
    var page by mutableStateOf(false)
    var stage by mutableStateOf(WriteStage())
        private set
    val keyboard: Keyboard get() = stage.keyboard

    /** The keyboard's room is Write's to give: the page keeps its height under it. */
    val on: Boolean get() = page && (state.captionWriteShown || stage.opened && !state.inspecting)

    /** The keyboard's height right now (px), as the insets have it. Read in layout only. */
    var now: () -> Int = { 0 }

    /** (replaced with every frame of a move: read in layout only, never in composition) */
    private var pace by mutableStateOf(KeyboardPace())
    /** The keyboard's height (px) Write is laid out for. Read in layout only. */
    private fun shown(): Int = pace.shown(now(), keyboard)

    private fun next(k: KeyboardInsets, window: Any?, time: Long, still: Boolean): Pair<KeyboardPace, WriteStage> {
        val now = k.now()
        val goal = k.goal()
        val was = stage.keyboard
        fun told(at: Int, from: Keyboard) = from.next(at, goal, k.seen(), k.floating())
        val here = if (!on) now else if (still) goal else pace.shown(now, was)
        var keyboard = told(here, was)
        var at = KeyboardPace(now.toFloat(), said = now, saidAt = time, time = time)
        if (on) {
            at = pace.next(now, was, keyboard, time)
            // (there with this very frame)
            if (!keyboard.arrived) keyboard = told(at.shown(now, keyboard), keyboard)
        }
        // (gone from the phone too, not only from the layout: until then the bars are the keyboard's)
        val gone = !keyboard.up && keyboard.arrived && now == 0
        val under = k.under()
        val held = window == stage.window && (!gone || on && stage.underHeld && under > stage.under)
        return at to WriteStage(
            keyboard,
            state.captionWriteShown || stage.opened && (now > 0 || keyboard.height > 0 || !keyboard.arrived),
            if (held) stage.under else under,
            window,
            now == 0,
            if (!on || keyboard.arrived) keyboard.up else keyboard.way(at.shown(now, keyboard)) >= 0.5f,
            held,
            // (settled as a move begins, for all of it: turned round or closed halfway, they don't leap)
            if (was.arrived && !keyboard.arrived) keyboard.up && (directEntry || state.captionWrite.draft != null) else stage.footStays,
        )
    }
    /** Something is new, or a move is on its way: it takes a step with every frame. */
    fun due(k: KeyboardInsets, window: Any?, still: Boolean = k.still()): Boolean =
        moving || pace.on != on || next(k, window, 0L, still).second != stage
    /** The only place the stage changes. Called as a frame begins, at [time] (ns). */
    fun follow(k: KeyboardInsets, window: Any?, time: Long = 0L, still: Boolean = k.still()) {
        val (at, to) = next(k, window, time, still)
        pace = at
        if (to != stage) stage = to
    }

    /** The bars' room at the foot of the page; [live] until it has been measured in this [window]. */
    fun under(window: Any?, live: Int): Int = if (stage.window == window) stage.under else live

    /** The text of a caption or a title is being typed. Outside Write in portrait: as long as the keyboard can be seen. */
    val typingInPanel: Boolean
        get() = (state.editingCaption || state.inspecting) && if (on) keyboard.up else keyboard.seen
    private val typing: Boolean get() = on && keyboard.up && state.editingCaption

    val room: WriteRoom get() = WriteRoom(typingInPanel && state.editingCaption, if (typing) over(keyboard.height) else 0)
    /** What a docked keyboard takes of the page, also while there is none (as it was last). */
    val docked: Int get() = if (on) over(keyboard.docked) else 0
    /**
     * What the keyboard takes of the page right now, never less than it covers. The bars' room is taken off along the way:
     * taken off at once, the timeline stood still until the keyboard was over the bars, and stopped short on the way back.
     */
    fun covered(): Int = shown().let { (it - between(0, stage.under, if (on) keyboard.way(it) else 1f)).coerceAtLeast(0) }
    private fun over(height: Int): Int = (height - stage.under).coerceAtLeast(0)

    fun fraction(): Float = if (on) keyboard.way(shown()) else 0f

    /** See [WriteStage.headTyped]. */
    val headTyped: Boolean get() = stage.headTyped
    /** How much of the head is seen: it goes out before halfway, and the other one comes in after. */
    fun headSeen(f: Float = fraction()): Float = (abs(2f * f - 1f) * 2f).coerceIn(0f, 1f)

    /** The keyboard is on its way, up or down (never one that floats, nor where it isn't Write's). */
    val moving: Boolean get() = on && !keyboard.arrived

    /** The keyboard is wholly down and out of sight, also one that floated. Not so as it begins to leave. */
    val away: Boolean get() = stage.down && keyboard.let { !it.up && it.arrived && !it.seen }

    /** The top bar and the tabs are wholly away, and not composed. */
    val rowsGone by derivedStateOf { on && keyboard.up && keyboard.arrived }

    /** The heights (px) of the rows that step aside, as they were last laid out. */
    var barPx by mutableIntStateOf(0)
    var dividerPx by mutableIntStateOf(0)
    var rowPx by mutableIntStateOf(0)
    val directEntry: Boolean get() = on && state.selectedCaption?.let { it == state.captionWrite.enteringText } == true
    private fun rows() = intArrayOf(barPx, dividerPx, if (directEntry) 0 else rowPx)

    /** The height (px) of the timeline's own row of tools, which goes as a text is opened right from the timeline. */
    var toolsPx by mutableIntStateOf(0)
    /** How far (0..1) that row has gone, with the panel and the picture and not with the keyboard. Read in layout only. */
    var entry by mutableFloatStateOf(0f)
    /** Counts the texts opened that way. */
    var entries by mutableIntStateOf(0)
        private set
    fun enter() { entry = 0f; entries++ }
    /** The row over Write's panel: how far it has stepped aside. */
    fun rowGone(): Float = if (on) maxOf(fraction(), entry) else 0f
    /** That row is wholly away, and not composed. */
    val rowAway by derivedStateOf { rowsGone || directEntry && entry >= 1f }

    /** Takes that row away with a text opened from the timeline, and brings Write's tabs should its keyboard never come. */
    suspend fun enterRow() {
        val to = if (directEntry) 1f else 0f
        if (to == 0f && (!on || keyboard.up)) entry = 0f
        else if (entry != to) animate(entry, to, animationSpec = writeMove()) { v, _ -> entry = v }
    }

    /** Write's timeline as it was last laid out for, with and without the keyboard. */
    var strip by mutableStateOf<StripSeen?>(null)
    /**
     * How far (px) undo and redo, [bar] px high from the page's foot, are lifted: as far as Write's timeline over them, on
     * every frame. With the keyboard up they are always wholly behind it. Read in layout only.
     */
    fun footLift(bar: Int): Int {
        val s = strip
        if (s == null || !on || stage.footStays) return 0
        return writeStripOver(covered(), docked, minOf(s.typed, s.rest - bar), s.rest, fraction()) - s.rest
    }

    /**
     * How far (px) the panel, [height] px high now, goes down to be just out of sight: the page it lies in goes down too as
     * the picture grows. Asked once, as it begins: with another end on each frame it wouldn't keep to its curve.
     */
    fun fall(height: Int): Int = (height + if (on) rest() else (animated() - picture.end).roundToInt()).coerceAtLeast(0)

    var picture by mutableStateOf(WritePicture())
    /** The picture's height (px) without typing, as it is animated. */
    var animated: () -> Float = { 0f }

    /** What the picture's height differs from the one it is composed with (whole px). */
    fun monitorShift(): Int = if (!on) 0 else writePicture(fraction(), animated(), picture.type) - picture.set.roundToInt()

    fun rest(): Int {
        if (!on) return 0
        val row = steppedHeight(if (directEntry) toolsPx else rowPx, rowGone()) - if (typing || directEntry) 0 else rowPx
        return row + writeRest(typing, fraction(), animated(), picture.end, picture.type, intArrayOf(barPx, dividerPx))
    }

    /** How much higher the page is while typing (px), the keyboard's room counted in. */
    val gained: Int get() = if (!on) 0 else picture.end.roundToInt() + rows().sum() - picture.type.roundToInt()
}

/**
 * Keeps [motion]'s stage in step with the keyboard. The insets change in the middle of a frame; the stage waits for the
 * start of the next, where it is set before that frame is composed. [window]: what the window looks like, turned or resized.
 */
@Composable
internal fun FollowKeyboard(motion: WriteMotion, window: Any?, insets: KeyboardInsets) {
    val live by rememberUpdatedState(insets)
    val at by rememberUpdatedState(window)
    SideEffect { motion.now = insets.now }
    LaunchedEffect(motion) {
        while (true) {
            fun still() = live.still() || coroutineContext[MotionDurationScale]?.scaleFactor == 0f
            snapshotFlow { motion.due(live, at, still()) }.first { it }
            withFrameNanos { motion.follow(live, at, it, still()) }
        }
    }
}

/** Seen, but on its way out or in: it takes the touches, and nothing in it is pressed. */
internal fun Modifier.untouched(): Modifier = pointerInput(Unit) {
    awaitPointerEventScope { while (true) awaitPointerEvent(PointerEventPass.Initial).changes.forEach { it.consume() } }
}

/**
 * The place of the app's row at the bottom (undo, redo and the dock), [bar] high with its air: on the page's own [foot]
 * while that is Write's (null: over the phone's [bars] as they are), and lifted with Write's timeline.
 */
internal fun Modifier.barFoot(motion: WriteMotion, foot: Int?, bars: WindowInsets, bar: Dp): Modifier =
    offset { IntOffset(0, -motion.footLift(bar.roundToPx())) }
        .windowInsetsPadding(if (foot == null) bars else bars.only(WindowInsetsSides.Horizontal).union(WindowInsets(bottom = foot)))

/** A row that goes up out of the way as [gone] goes to 1, opaque; [natural] is told its whole height. */
internal fun Modifier.stepAside(gone: () -> Float, natural: (Int) -> Unit = {}): Modifier =
    graphicsLayer { clip = gone() > 0f }.layout { m, c ->
        val p = m.measure(c)
        natural(p.height)
        val h = steppedHeight(p.height, gone())
        layout(p.width, h) { p.place(0, h - p.height) }
    }

/**
 * As high as it will be when the move is over, from its top: the height changes once, not with every frame. Not [live]
 * (on its way out) it keeps the height it had, in [held].
 */
internal fun Modifier.writeSettled(motion: WriteMotion, held: IntArray, live: () -> Boolean): Modifier = layout { m, c ->
    val h = if (live() || held[0] == 0) (c.maxHeight + motion.rest()).coerceAtLeast(0) else held[0]
    held[0] = h
    val p = m.measure(c.copy(minHeight = h, maxHeight = h))
    layout(c.maxWidth, c.maxHeight) { p.place(0, 0) }
}

// ---------------------------------------------------------------- Write's parts on the way: [f] is read in layout only

/**
 * Empty room [h] px high under it, read in layout. What is scrolled is first as high as the view it is scrolled in (its
 * least height): all of the room can then be scrolled to, also under a text that doesn't fill the view.
 */
internal fun Modifier.roomUnder(h: () -> Int): Modifier = layout { m, c ->
    val p = m.measure(c)
    layout(p.width, p.height + h().coerceAtLeast(0)) { p.place(0, 0) }
}

/** At least [rest] high without the keyboard, [typed] with it. */
internal fun Modifier.leastBetween(rest: Dp, typed: Dp, f: () -> Float): Modifier = layout { m, c ->
    val least = between(rest.roundToPx(), typed.roundToPx(), f())
    val p = m.measure(c.copy(minHeight = maxOf(c.minHeight, least).coerceAtMost(c.maxHeight)))
    layout(p.width, p.height) { p.place(0, 0) }
}

/** Padding over and under: [top] and [bottom] without the keyboard, [typedTop] and [typedBottom] with it. */
internal fun Modifier.paddingBetween(top: Dp, bottom: Dp, typedTop: Dp, typedBottom: Dp, f: () -> Float): Modifier = layout { m, c ->
    val at = f()
    val over = between(top.roundToPx(), typedTop.roundToPx(), at)
    val both = over + between(bottom.roundToPx(), typedBottom.roundToPx(), at)
    val p = m.measure(c.copy(
        minHeight = (c.minHeight - both).coerceAtLeast(0),
        maxHeight = if (c.hasBoundedHeight) (c.maxHeight - both).coerceAtLeast(0) else c.maxHeight,
    ))
    layout(p.width, p.height + both) { p.place(0, over) }
}

/**
 * The line under Write's keys: at least [rest] high with the air [under] it without the keyboard, and with it ([keys]) as high
 * as what it says then. That height is kept in [typed] for the way back, where the line says something else from the first
 * frame: a height that came or went at once there moved the end of the scroll, and the timeline and the text with it.
 * Without [room] it is there with the keyboard only, and what it says is cut on the way.
 */
internal fun Modifier.noteRoom(rest: Dp, under: Dp, room: Boolean, keys: Boolean, typed: IntArray, f: () -> Float): Modifier =
    graphicsLayer { clip = !room && f() < 1f }.layout { m, c ->
        val at = f()
        val air = between(under.roundToPx(), 0, at)
        val p = m.measure(c.copy(minHeight = 0))
        if (keys) typed[0] = p.height
        val way = between(rest.roundToPx(), typed[0], at)
        val h = if (room) maxOf(p.height + air, way) else way
        layout(p.width, h) { p.place(0, ((h - air - p.height) / 2).coerceAtLeast(0)) }
    }

/**
 * The room of Write's text: [rest] high without the keyboard; with it as high as the text, within limits – no more than
 * [most] (null: the field's own limit). [word]: there is room for the word about an empty text under it.
 */
internal class WriteTextRoom(val rest: Dp, val most: Dp? = null, val word: Boolean = true, val tight: Boolean = false, val f: () -> Float) {
    val padding = if (tight) 5.dp else WRITE_FIELD_AIR_TYPED
}
internal val WRITE_FIELD_AIR = 8.dp
internal val WRITE_FIELD_AIR_TYPED = 14.dp

/**
 * The text's own height (px), whatever room its field was given. Not the layout's size: that is never less than the least
 * height asked for, so a field sized after it kept the height it had, and let go of it all on the last step.
 */
internal fun androidx.compose.ui.text.TextLayoutResult.ownHeight(): Int = kotlin.math.ceil(multiParagraph.height).toInt()

/** The height (px) of a line of it. */
internal fun androidx.compose.ui.text.TextLayoutResult.lineHeight(): Int = if (lineCount > 0) kotlin.math.ceil(multiParagraph.height / lineCount).toInt() else 0

/** A field at most [most] px high for a [text] px high text with the [air] around it: more text than that is cut between two lines [line] px high, never through one. */
internal fun wholeLines(most: Int, text: Int, air: Int, line: Int): Int =
    if (line <= 0 || text + air <= most) most else air + ((most - air) / line).coerceAtLeast(1) * line

/** The text field's height in [room]. [text]: the text's own height (px, see [ownHeight]), [line] one line's, [taken]: what else shares the room without the keyboard. */
internal fun Modifier.writeField(room: WriteTextRoom, least: Dp, most: Dp, text: () -> Int, line: () -> Int = { 0 }, taken: () -> Int = { 0 }): Modifier = layout { m, c ->
    val f = room.f()
    val low = (if (room.tight) 48.dp else least).roundToPx()
    val air = 2 * room.padding.roundToPx()
    val high = wholeLines((room.most ?: most).roundToPx(), text(), air, line()).coerceAtLeast(low)
    val p = m.measure(if (f >= 1f) c.copy(minHeight = low, maxHeight = high) else {
        val typed = (text() + air).coerceIn(low, high)
        val h = between((room.rest.roundToPx() - taken()).coerceAtLeast(0), typed, f)
        c.copy(minHeight = h, maxHeight = h)
    })
    layout(p.width, p.height) { p.place(0, 0) }
}
