package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The selection box over captions: select, move as a group (with clips), delete. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionGroupTest {
    @get:Rule val rule = createComposeRule()

    private fun state() = EditorState(listOf(Clip(3, "B", ClipKind.VIDEO, 2, 5f, 5f, 0f, 20f, 0))).apply {
        playhead = 30f
        magnet = false
        markers = emptyList()
        hasCaptionLane = true
        captions = listOf(
            UiCaption(101, 2f, 4f, "ett", 1),
            UiCaption(102, 6f, 8f, "två", 1),
            UiCaption(103, 12f, 14f, "tre", 1),
        )
    }

    @Test fun groupRangeAndMoveFollowTheEngineRules() {
        val st = state()
        st.lassoSelectAll(emptySet(), setOf(101L, 102L), add = false)
        assertEquals(setOf(101L, 102L), st.multiCaptions)
        // left: not before 0 (2 s); right: up to "tre" (12 − 8 = 4 s)
        val r = st.captionGroupRange()
        assertEquals(-2f, r.start, 1e-4f)
        assertEquals(4f, r.endInclusive, 1e-4f)
        // a move further than possible: stops at the neighbor
        st.moveGroup(10f, insert = false)
        assertEquals(6f, st.captions.first { it.id == 101L }.start, 1e-4f)
        assertEquals(10f, st.captions.first { it.id == 102L }.start, 1e-4f)
        assertEquals("the neighbor untouched", 12f, st.captions.first { it.id == 103L }.start, 1e-4f)
    }

    @Test fun singleCaptionInTheBoxIsAPlainSelection() {
        val st = state()
        st.lassoSelectAll(emptySet(), setOf(103L), add = false)
        assertEquals(103L, st.selectedCaption)
        assertTrue(st.multiCaptions.isEmpty())
    }

    @Test fun captionsAndAClipMoveTogether() {
        val st = state()
        st.lassoSelectAll(setOf(3L), setOf(101L), add = false)
        assertEquals(setOf(3L), st.multi)
        assertEquals(setOf(101L), st.multiCaptions)
        st.moveGroup(1f, insert = false)
        assertEquals(6f, st.clips.first { it.id == 3L }.start, 1e-4f)
        assertEquals(3f, st.captions.first { it.id == 101L }.start, 1e-4f)
        st.removeGroup(false)
        assertTrue(st.multiCaptions.isEmpty())
        // the caption goes with the clip, in the same step, once the clip's removal animation is done
        st.finishRemove(3L)
        assertTrue(st.captions.none { it.id == 101L })
        assertTrue(st.clips.none { it.id == 3L })
    }

    private fun recording(log: MutableList<String>) = object : EditBackend {
        override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) {}
        override fun trim(old: Clip, updated: Clip, ripple: Boolean) {}
        override fun split(id: Long, at: Float) {}
        override fun remove(id: Long, ripple: Boolean) { log += "remove $id" }
        override fun undo() {}
        override fun redo() {}
        override fun removeMany(ids: List<Long>, ripple: Boolean) { log += "removeMany $ids $ripple" }
        override fun deleteCaptions(ids: List<Long>) { log += "deleteCaptions $ids" }
        override fun removeWithCaptions(ids: List<Long>, captions: List<Long>, ripple: Boolean) { log += "removeWithCaptions $ids $captions $ripple" }
    }

    /** Clips and captions deleted together go in one step – one Undo brings back both. */
    @Test fun aMixedSelectionIsDeletedInOneStep() {
        val log = mutableListOf<String>()
        val st = state().apply { backend = recording(log) }
        st.lassoSelectAll(setOf(3L), setOf(101L, 102L), add = false)
        st.removeGroup(ripple = true)
        // the clip is animated away first: nothing is deleted yet – the captions wait for it
        assertTrue(log.toString(), log.isEmpty())
        st.finishRemove(3L)
        assertEquals(listOf("removeWithCaptions [3] [101, 102] true"), log)
    }

    /** With no clip that can go (a locked track), the captions are deleted on their own at once. */
    @Test fun captionsGoAloneWhenNoClipCan() {
        val log = mutableListOf<String>()
        val st = state().apply { backend = recording(log) }
        st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == 2) t.copy(locked = true) else t }
        st.lassoSelectAll(setOf(3L), setOf(101L), add = false)
        st.removeGroup(ripple = false)
        assertEquals(listOf("deleteCaptions [101]"), log)
        // and captions alone, without clips: at once
        log.clear()
        st.lassoSelectAll(emptySet(), setOf(102L, 103L), add = false)
        st.removeGroup(ripple = false)
        assertEquals(listOf("deleteCaptions [102, 103]"), log)
    }

    /** A tap on an empty stretch of the caption lane lets go of whatever is selected – a clip too, not only a caption. */
    @Test fun aTapOnTheEmptyCaptionLaneDeselectsAClip() {
        val st = state()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val d = rule.density.density
        fun at(sec: Float, yDp: Float) = Offset(sec * 16f * d, yDp * d)
        val free = (0..40).map { it * 0.5f }.first { t -> st.captions.none { t > it.start - 0.4f && t < it.end + 0.4f } }
        st.selected = st.clips.first().id
        rule.waitForIdle()
        rule.onNodeWithTag("timeline").performTouchInput { click(at(free, 43f)) }
        rule.waitForIdle()
        assertNull("the clip is let go of", st.selected)
        // a group (clips and captions) too
        st.lassoSelectAll(setOf(3L), setOf(101L), add = false)
        rule.waitForIdle()
        rule.onNodeWithTag("timeline").performTouchInput { click(at(free, 43f)) }
        rule.waitForIdle()
        assertTrue(st.multi.isEmpty()); assertTrue(st.multiCaptions.isEmpty())
    }

    /** A clip of a compound clip dragged straight away, without a tap first: the whole compound clip follows. */
    @Test fun draggingAnUnselectedCompoundClipMovesAllOfIt() {
        val st = EditorState(listOf(
            Clip(1, "A", ClipKind.VIDEO, 2, 2f, 5f, 0f, 20f, 0, group = 7),
            Clip(2, "B", ClipKind.VIDEO, 2, 7f, 5f, 0f, 20f, 0, group = 7),
            Clip(3, "C", ClipKind.VIDEO, 2, 16f, 3f, 0f, 20f, 0),
        )).apply { playhead = 30f; magnet = false; markers = emptyList() }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val d = rule.density.density
        val box = rule.onNodeWithTag("clip:1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        val by = 2f * box.width / 5f
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = box.center
            down(from)
            for (i in 1..12) moveTo(from + Offset(by * i / 12f, 0f))
            advanceEventTime(300)
            moveTo(from + Offset(by, 0f))
            up()
        }
        rule.waitForIdle()
        fun start(id: Long) = st.clips.first { it.id == id }.start
        assertTrue("moved: ${start(1)}", start(1) > 3f)
        assertEquals("the rest of the compound clip as far", start(1) + 5f, start(2), 1e-3f)
        assertEquals("the one outside stays", 16f, start(3), 1e-3f)
        assertEquals(setOf(1L, 2L), st.multi)
    }

    /** With one of its clips on a locked track it stays whole, where it is. */
    @Test fun aCompoundClipWithALockedPartDoesNotMove() {
        val st = EditorState(listOf(
            Clip(1, "A", ClipKind.VIDEO, 2, 2f, 5f, 0f, 20f, 0, group = 7),
            Clip(2, "B", ClipKind.VIDEO, 1, 2f, 5f, 0f, 20f, 0, group = 7),
        )).apply { playhead = 30f; magnet = false; markers = emptyList() }
        st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == 1) t.copy(locked = true) else t }
        assertTrue(st.locked(1))
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val box = rule.onNodeWithTag("clip:1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
        rule.onNodeWithTag("timeline").performTouchInput {
            down(box.center)
            for (i in 1..12) moveTo(box.center + Offset(box.width / 5f * 2f * i / 12f, 0f))
            up()
        }
        rule.waitForIdle()
        assertEquals(listOf(2f, 2f), st.clips.map { it.start })
    }

    @Test fun boxFromATrackUpIntoTheCaptionLaneThenDragTheGroup() {
        val st = state()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val d = rule.density.density
        // ruler 28 dp, caption lane 28–58 dp, V3 from 58 dp; 16 dp per second
        fun at(sec: Float, yDp: Float) = Offset(sec * 16f * d, yDp * d)
        rule.onNodeWithTag("timeline").performTouchInput {
            down(at(1f, 72f))
            advanceEventTime(700)
            val to = at(9f, 40f)
            val from = at(1f, 72f)
            for (i in 1..12) moveTo(from + (to - from) * (i / 12f))
            up()
        }
        rule.waitForIdle()
        assertEquals(setOf(101L, 102L), st.multiCaptions)
        assertTrue("the clip on V1 is outside the box", st.multi.isEmpty())
        assertNull(st.selectedCaption)
        // drag "ett" 2 s to the right: both follow
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = at(3f, 43f)
            down(from)
            for (i in 1..10) moveTo(from + Offset(2f * 16f * d * i / 10, 0f))
            up()
        }
        rule.waitForIdle()
        assertEquals(4f, st.captions.first { it.id == 101L }.start, 0.05f)
        assertEquals(8f, st.captions.first { it.id == 102L }.start, 0.05f)
        assertEquals(12f, st.captions.first { it.id == 103L }.start, 1e-4f)
    }
}
