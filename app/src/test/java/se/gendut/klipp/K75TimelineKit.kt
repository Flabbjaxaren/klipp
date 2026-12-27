package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Before

/** How a finger that dragged something ends. */
enum class K75TimelineEnd { UP, HOLD, SECOND_FINGER, SYSTEM_CANCEL }

/**
 * Real touches on the timeline, placed from what is on the screen: times by the zoom and scroll there are, heights by
 * the track headers. Nothing snaps unless a test turns the magnet on, so a drag goes exactly as far as the finger.
 */
abstract class K75TimelineBase {
    abstract val rule: ComposeContentTestRule
    protected lateinit var st: EditorState
    protected val notices = mutableListOf<String>()

    protected companion object {
        const val V3 = 0
        const val V2 = 1
        const val V1 = 2
        const val A1 = 3
        const val A2 = 4
    }

    @Before fun knownFrameRate() { projectFps = 25.0 }

    protected fun clip(
        id: Long, track: Int, start: Float, length: Float, srcIn: Float = 5f, srcLen: Float = 60f, link: Long? = null,
        kind: ClipKind = if (track >= A1) ClipKind.AUDIO else ClipKind.VIDEO,
    ) = Clip(id, "k$id", kind, track, start, length, srcIn, srcLen, 0, item = id, link = link)

    protected fun state(vararg clips: Clip, init: EditorState.() -> Unit = {}): EditorState =
        EditorState(clips.toList()).apply {
            markers = emptyList(); magnet = false; playhead = 0f
            onNotice = { notices += it }
            init()
        }

    /**
     * What was started is over. While the film plays the track meters ask for a new frame for ever, so a test that
     * begins playing has its clock by hand ([show]) and is given the time a spring needs instead.
     */
    protected fun settle() {
        if (!rule.mainClock.autoAdvance) rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
    }

    protected fun show(state: EditorState, tool: Tool = Tool.SELECT, heightDp: Int? = null) {
        st = state
        if (state.playing) rule.mainClock.autoAdvance = false
        rule.setContent {
            KlippTheme {
                Box((if (heightDp == null) Modifier.fillMaxSize() else Modifier.fillMaxWidth().height(heightDp.dp)).background(K.Bg)) {
                    Timeline(state, tool, Modifier.fillMaxSize())
                }
            }
        }
        settle()
    }

    protected val dp: Float get() = rule.density.density
    protected val pps: Float get() = st.timelineZoom.floatValue
    protected val lanes get() = rule.onNodeWithTag("timeline")

    /** Where time [sec] is in the lanes, and [inset] dp beside it. */
    protected fun x(sec: Float, inset: Float = 0f): Float {
        val scroll = if (st.centerPlayhead) st.playhead * pps - lanes.fetchSemanticsNode().size.width / 2f else st.timelineScroll.floatValue
        return sec * pps - scroll + inset * dp
    }

    /** The height in the lanes [part] of the way down track [name]. */
    protected fun y(name: String, part: Float = 0.75f): Float {
        val head = rule.onNodeWithTag("trackHeader:$name", useUnmergedTree = true).fetchSemanticsNode()
        return head.positionInRoot.y - lanes.fetchSemanticsNode().positionInRoot.y + head.size.height * part
    }

    protected fun at(sec: Float, track: String = "V1", inset: Float = 0f, part: Float = 0.75f) = Offset(x(sec, inset), y(track, part))

    protected fun TouchInjectionScope.finish(end: K75TimelineEnd, last: Offset) {
        when (end) {
            K75TimelineEnd.UP -> up()
            K75TimelineEnd.HOLD -> Unit
            K75TimelineEnd.SECOND_FINGER -> { down(1, last + Offset(0f, 50f * density)); up(1); up(0) }
            K75TimelineEnd.SYSTEM_CANCEL -> cancel()
        }
    }

    /** From [from] by [dx], [dy] px; [wait] ms before the finger moves (a slow drag down moves, a quick one cuts). */
    protected fun drag(from: Offset, dx: Float, dy: Float = 0f, wait: Long = 0, end: K75TimelineEnd = K75TimelineEnd.UP) {
        lanes.performTouchInput {
            down(from)
            if (wait > 0) advanceEventTime(wait)
            for (i in 1..12) moveTo(Offset(from.x + dx * i / 12, from.y + dy * i / 12))
            finish(end, Offset(from.x + dx, from.y + dy))
        }
        settle()
    }

    protected fun lift() { lanes.performTouchInput { up() }; settle() }

    protected fun tap(at: Offset) { lanes.performTouchInput { down(at); up() }; settle() }

    /** Held still, then a box from [from] to [to]; the finger rests there for [rest] ms before it ends. */
    protected fun lasso(from: Offset, to: Offset, rest: Long = 0, end: K75TimelineEnd = K75TimelineEnd.UP) {
        rule.mainClock.autoAdvance = false
        lanes.performTouchInput { down(from) }
        rule.mainClock.advanceTimeBy(900)
        lanes.performTouchInput { for (i in 1..10) moveTo(from + (to - from) * (i / 10f)) }
        rule.mainClock.advanceTimeBy(64 + rest)
        lanes.performTouchInput { finish(end, to) }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
    }

    protected fun c(id: Long): Clip = st.clips.first { it.id == id }

    protected fun assertPlace(id: Long, start: Float, length: Float, tolerance: Float = 0.03f) {
        assertEquals("clip $id starts", start, c(id).start, tolerance)
        assertEquals("clip $id is long", length, c(id).length, tolerance)
    }

    /** [block] leaves the clips as they were, with no undo step. */
    protected fun unchanged(what: String, block: () -> Unit) {
        val clips = st.clips
        val steps = st.undoCount
        block()
        assertEquals("$what: the clips", clips, st.clips)
        assertEquals("$what: undo steps", steps, st.undoCount)
    }

    /** What was just done is one step: one Undo gives [before] back. */
    protected fun assertOneStep(before: List<Clip>) {
        assertEquals("undo steps", 1, st.undoCount)
        rule.runOnIdle { st.undo() }
        rule.waitForIdle()
        assertEquals("after Undo", before, st.clips)
    }
}
