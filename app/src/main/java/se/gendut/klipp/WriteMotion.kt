package se.gendut.klipp

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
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
 */

/** Write's content comes to rest from this far down (dp), in this long: a short move on ground that is opaque at once. */
internal const val WRITE_SETTLE = 16f
internal const val WRITE_SETTLE_MS = 160
/** Let go of when pulled down, it slides on out. */
internal const val WRITE_PULLED_MS = 180

/** A size that has stood still this long (ms) is the monitor's new one … */
internal const val MONITOR_STILL_MS = 100L
/** … and while the keyboard moves it waits for that, but no longer than this: a keyboard that never says it has arrived. */
internal const val KEYS_HOLD_MS = 1000L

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
    private val start: Int = 0,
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

/** Everything about Write and the keyboard that is so or not; see the top of the file. */
internal data class WriteStage(
    val keyboard: Keyboard = Keyboard(),
    /** Write is open, or was as its keyboard began to leave. */
    val opened: Boolean = false,
    /** The bars' room at the page's foot without the keyboard: with it some phones make their own bar higher. */
    val under: Int = 0,
    /** The window [under] was measured in. */
    val window: Any? = null,
)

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
 * How far over the page's foot Write's timeline begins, both ways: where it is without the keyboard ([rest]) until the
 * keyboard, [now] high, reaches the [typed] px of it that are seen over the keys and carries it. A keyboard ([keys] in the
 * end) too low to reach it lets it down along [f] instead.
 */
internal fun writeStripOver(now: Int, keys: Int, typed: Int, rest: Int, f: Float): Int = maxOf(
    if (keys == 0 || keys + typed >= rest) rest else between(rest, keys + typed, f),
    if (now > 0) now + typed else 0,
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

    /** The keyboard's height right now (px). Read in layout only. */
    var now: () -> Int = { 0 }

    private fun next(k: KeyboardInsets, window: Any?): WriteStage {
        val now = k.now()
        val keyboard = stage.keyboard.next(now, k.goal(), k.seen(), k.floating())
        val gone = !keyboard.up && keyboard.arrived
        return WriteStage(
            keyboard,
            state.captionWriteShown || stage.opened && (now > 0 || keyboard.height > 0),
            if (gone || window != stage.window) k.under() else stage.under,
            window,
        )
    }
    fun due(k: KeyboardInsets, window: Any?): Boolean = next(k, window) != stage
    /** The only place the stage changes. Called as a frame begins. */
    fun follow(k: KeyboardInsets, window: Any?) { stage = next(k, window) }

    /** The bars' room at the foot of the page; [live] until it has been measured in this [window]. */
    fun under(window: Any?, live: Int): Int = if (stage.window == window) stage.under else live

    /** The text of a caption or a title is being typed. Outside Write in portrait: as long as the keyboard can be seen. */
    val typingInPanel: Boolean
        get() = (state.editingCaption || state.inspecting) && if (on) keyboard.up else keyboard.seen
    private val typing: Boolean get() = on && keyboard.up && state.editingCaption

    val room: WriteRoom get() = WriteRoom(typingInPanel && state.editingCaption, if (typing) over(keyboard.height) else 0)
    /** What a docked keyboard takes of the page, also while there is none (as it was last). */
    val docked: Int get() = if (on) over(keyboard.docked) else 0
    /** What the keyboard covers of the page right now. */
    fun covered(): Int = over(now())
    private fun over(height: Int): Int = (height - stage.under).coerceAtLeast(0)

    fun fraction(): Float = if (on) keyboard.way(now()) else 0f

    /** The keyboard is on its way, up or down (never one that floats, nor where it isn't Write's). */
    val moving: Boolean get() = on && !keyboard.arrived

    /** The keyboard is wholly down and out of sight, also one that floated. Not so as it begins to leave. */
    val away: Boolean get() = keyboard.let { !it.up && it.arrived && !it.seen }

    /** Returns when the keyboard has arrived – at once when it isn't moving – and after [KEYS_HOLD_MS] whatever it says. */
    suspend fun arrived() { withTimeoutOrNull(KEYS_HOLD_MS) { snapshotFlow { moving }.first { !it } } }

    /** The top bar and the tabs are wholly away, and not composed. */
    val rowsGone by derivedStateOf { on && keyboard.up && keyboard.arrived }

    /** The heights (px) of the rows that step aside, as they were last laid out. */
    var barPx by mutableIntStateOf(0)
    var dividerPx by mutableIntStateOf(0)
    var rowPx by mutableIntStateOf(0)
    private fun rows() = intArrayOf(barPx, dividerPx, rowPx)

    var picture by mutableStateOf(WritePicture())
    /** The picture's height (px) without typing, as it is animated. */
    var animated: () -> Float = { 0f }

    /** What the picture's height differs from the one it is composed with (whole px). */
    fun monitorShift(): Int = if (!on) 0 else writePicture(fraction(), animated(), picture.type) - picture.set.roundToInt()

    fun rest(): Int = if (!on) 0 else writeRest(typing, fraction(), animated(), picture.end, picture.type, rows())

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
            snapshotFlow { motion.due(live, at) }.first { it }
            withFrameNanos { motion.follow(live, at) }
        }
    }
}

/**
 * [set] gets the monitor's size as measured ([size]): the first at once, then each new one when it has stood still – and
 * not while the keyboard moves the picture: one size when it has arrived, not one for a slow frame on the way. [size] is
 * read here, not in composition: the picture's players aren't composed again for each frame of the move.
 */
internal suspend fun settledSizes(size: () -> IntSize, motion: WriteMotion, set: (IntSize) -> Unit) {
    var first = true
    snapshotFlow(size).filter { it != IntSize.Zero }.collectLatest {
        if (!first) {
            delay(MONITOR_STILL_MS)
            motion.arrived()
        }
        first = false
        set(size())
    }
}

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

/** Empty room [h] px high, read in layout. */
internal fun Modifier.asHigh(h: () -> Int): Modifier = layout { m, _ ->
    val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(0, h().coerceAtLeast(0)))
    layout(p.width, p.height) { p.place(0, 0) }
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

/** The room of Write's text: [rest] high without the keyboard; with it as high as the text, within limits. */
internal class WriteTextRoom(val rest: Dp, val f: () -> Float)
internal val WRITE_FIELD_AIR = 8.dp
internal val WRITE_FIELD_AIR_TYPED = 14.dp

/**
 * The text's own height (px), whatever room its field was given. Not the layout's size: that is never less than the least
 * height asked for, so a field sized after it kept the height it had, and let go of it all on the last step.
 */
internal fun androidx.compose.ui.text.TextLayoutResult.ownHeight(): Int = kotlin.math.ceil(multiParagraph.height).toInt()

/** The text field's height in [room]. [text]: the text's own height (px, see [ownHeight]), [taken]: what else shares the room without the keyboard. */
internal fun Modifier.writeField(room: WriteTextRoom, least: Dp, most: Dp, text: () -> Int, taken: () -> Int = { 0 }): Modifier = layout { m, c ->
    val f = room.f()
    val low = least.roundToPx()
    val high = most.roundToPx()
    val p = m.measure(if (f >= 1f) c.copy(minHeight = low, maxHeight = high) else {
        val typed = (text() + 2 * WRITE_FIELD_AIR_TYPED.roundToPx()).coerceIn(low, high)
        val h = between((room.rest.roundToPx() - taken()).coerceAtLeast(0), typed, f)
        c.copy(minHeight = h, maxHeight = h)
    })
    layout(p.width, p.height) { p.place(0, 0) }
}
