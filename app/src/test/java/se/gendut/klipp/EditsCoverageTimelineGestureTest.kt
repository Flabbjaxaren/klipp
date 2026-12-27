package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Clip drags in the timeline that are called off, refused, or undone. Places come from the clips' own nodes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class EditsCoverageTimelineGestureTest {
    @get:Rule val rule = createComposeRule()

    private val clips = listOf(
        Clip(1, "A", ClipKind.VIDEO, 2, 2f, 5f, 5f, 20f, 0),
        Clip(2, "B", ClipKind.VIDEO, 2, 7f, 5f, 5f, 20f, 0),
        Clip(3, "C", ClipKind.VIDEO, 2, 14f, 3f, 5f, 20f, 0),
    )
    private val st = EditorState(clips).apply { playhead = 30f; magnet = false; markers = emptyList() }

    private fun show(tool: Tool) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, tool, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
    }

    private val timeline get() = rule.onNodeWithTag("timeline")

    /** Clip [id]'s place in the timeline's own coordinates. */
    private fun box(id: Long): Rect {
        val origin = timeline.fetchSemanticsNode().boundsInRoot.topLeft
        return rule.onNodeWithTag("clip:$id", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.translate(-origin)
    }

    /** One finger down at [from] and on by [dx] px, not lifted. Shorter than the touch slop (16 dp here) it would be a tap. */
    private fun dragBy(from: Offset, dx: Float) {
        timeline.performTouchInput { down(from); for (i in 1..12) moveTo(from + Offset(dx * i / 12f, 0f)) }
        rule.waitForIdle()
    }

    private fun end(cancel: Boolean) {
        timeline.performTouchInput { if (cancel) cancel() else up() }
        rule.waitForIdle()
    }

    private fun clip(id: Long) = st.clips.first { it.id == id }

    @Test fun aMoveTheSystemCancelsIsNoEditAndTheNextOneIs() {
        show(Tool.SELECT)
        val b = box(3); val second = b.width / 3f
        dragBy(b.center, second * 2f)
        assertEquals("taken hold of", 3L, st.selected)
        end(cancel = true)
        assertEquals(clips, st.clips); assertEquals(0, st.undoCount)
        rule.mainClock.advanceTimeBy(1000); rule.waitForIdle()
        assertEquals("drawn where it was", b.left, box(3).left, 1f)
        dragBy(box(3).center, second * 2f)
        end(cancel = false)
        val moved = st.clips
        assertEquals(16f, clip(3).start, 0.1f)
        assertEquals(1, st.undoCount)
        rule.runOnIdle { st.undo() }
        assertEquals(clips, st.clips)
        rule.runOnIdle { st.redo() }
        assertEquals(moved, st.clips)
    }

    @Test fun aSecondFingerCallsOffAMove() {
        show(Tool.SELECT)
        val b = box(3)
        dragBy(b.center, b.width / 2f)
        assertEquals(3L, st.selected)
        timeline.performTouchInput {
            down(1, Offset(width * 0.8f, height * 0.8f)); moveBy(1, Offset(4f, 0f))
            up(1); up(0)
        }
        rule.waitForIdle()
        assertEquals(clips, st.clips); assertEquals(0, st.undoCount)
    }

    @Test fun aCancelledTrimLeavesTheClipAndItsEdgeFrame() {
        show(Tool.SELECT)
        val b = box(3); val d = rule.density.density
        dragBy(Offset(b.right - 5f * d, b.top + b.height * 0.7f), -b.width / 2f)
        val shown = st.trimView
        assertNotNull("the frame at the edge is shown", shown)
        // half of the 3 s are left, from 5 s into the file: the last frame before the edge
        assertEquals(5.0 + 1.5 - FRAME, shown!!.sec, 0.1)
        end(cancel = true)
        assertNull(st.trimView)
        assertEquals(clips, st.clips); assertEquals(0, st.undoCount)
    }

    @Test fun aRippleTrimMovesWhatFollowsAndUndoesWhole() {
        show(Tool.RIPPLE)
        val b = box(1); val d = rule.density.density
        dragBy(Offset(b.right - 5f * d, b.top + b.height * 0.7f), -b.width * 2f / 5f)
        end(cancel = false)
        val cut = 5f - clip(1).length
        assertEquals(2f, cut, 0.15f)
        assertEquals("its start stays", 2f, clip(1).start, 1e-3f)
        assertEquals("no gap", clip(1).end, clip(2).start, 1e-3f)
        assertEquals("the gap further on is kept", 14f - cut, clip(3).start, 1e-3f)
        assertEquals(1, st.undoCount)
        rule.runOnIdle { st.undo() }
        assertEquals(clips, st.clips)
    }

    @Test fun aSlipIsCalledOffOrSavedAsOneStep() {
        show(Tool.TRIM)
        val b = box(3)
        dragBy(b.center, b.width * 2f / 3f)
        assertEquals("the first frame as it would be", 3.0, st.trimView!!.sec, 0.1)
        end(cancel = true)
        assertNull(st.trimView)
        assertEquals(clips, st.clips); assertEquals(0, st.undoCount)
        dragBy(b.center, b.width * 2f / 3f)
        end(cancel = false)
        assertNull(st.trimView)
        assertEquals("two seconds earlier in the file", 3f, clip(3).srcIn, 0.1f)
        assertEquals(clips[2], clip(3).copy(srcIn = 5f))
        assertEquals(1, st.undoCount)
    }

    @Test fun aLockedClipIsNotTakenHoldOfAndSaysWhy() {
        val said = mutableListOf<String>()
        st.onNotice = { said += it }
        st.setTrackFlag(2, "locked", true)
        show(Tool.SELECT)
        val b = box(3)
        dragBy(b.center, -b.width / 2f)
        end(cancel = false)
        assertEquals("said once", listOf(Str.t(R.string.timeline_track_locked)), said)
        assertEquals("the finger pans instead", b.width / 2f, st.timelineScroll.floatValue, 1f)
        assertEquals(clips, st.clips); assertEquals(0, st.undoCount)
        assertNull(st.selected)
    }
}
