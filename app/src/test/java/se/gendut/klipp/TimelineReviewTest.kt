package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Undo during a removal's animation, a clip with two sounds moved between tracks, and slipping a reversed clip. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class TimelineReviewTest {
    @get:Rule
    val rule = createComposeRule()

    private class Engine : EditBackend {
        val log = ArrayList<String>()
        override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) { log += "move ${clip.id}" }
        override fun moveMany(moves: List<Triple<Clip, Float, Int>>, insert: Boolean) { log += moves.joinToString("; ") { "${it.first.id} ${DEFAULT_TRACKS[it.third].name}" } }
        override fun trim(old: Clip, updated: Clip, ripple: Boolean) {}
        override fun split(id: Long, at: Float) {}
        override fun remove(id: Long, ripple: Boolean) { log += "remove $id" }
        override fun removeMany(ids: List<Long>, ripple: Boolean) { log += "removeMany ${ids.sorted()}" }
        override fun undo() { log += "undo" }
        override fun redo() { log += "redo" }
    }

    private fun timeline(st: EditorState, tool: Tool = Tool.SELECT) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, tool, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
    }

    // ------------------------------------------------------------------ undo while a clip is on its way out

    /** An engine with one step to undo (an earlier edit). */
    private fun withStep(): Pair<EditorState, Engine> {
        val st = EditorState()
        val e = Engine()
        st.backend = e
        st.applyEngine(st.clips, listOf(1L), emptyList(), 1)
        return st to e
    }

    @Test fun undoDuringARemovalTakesTheRemovalNotTheStepBefore() {
        val (st, e) = withStep()
        st.requestRemove(2L, ripple = true)
        assertTrue(st.undo())
        assertTrue(st.removing.isEmpty())
        st.finishRemove(2L) // the animation ends all the same
        assertEquals("nothing reached the engine", emptyList<String>(), e.log)
        assertEquals("the earlier edit is still there to undo", 1, st.undoCount)
        // the next undo is the earlier edit's
        assertTrue(st.undo())
        assertEquals(listOf("undo"), e.log)
    }

    @Test fun undoDuringAGroupsRemovalBringsBackAllOfIt() {
        val (st, e) = withStep()
        st.lassoSelect(setOf(2L, 9L))
        st.removeMarked(ripple = false)
        st.finishRemove(2L) // the first one's animation is done, the other's isn't
        assertTrue(st.undo())
        st.finishRemove(9L)
        assertEquals(emptyList<String>(), e.log)
        assertTrue(st.removing.isEmpty())
        // deleted again: goes as usual
        st.lassoSelect(setOf(2L, 9L))
        st.removeMarked(ripple = false)
        st.finishRemove(2L); st.finishRemove(9L)
        assertEquals(listOf("removeMany [2, 9]"), e.log)
    }

    @Test fun undoTakesTheLatestOfTwoRemovals() {
        val (st, e) = withStep()
        st.requestRemove(2L, false)
        st.requestRemove(4L, false)
        st.undo()
        assertEquals(listOf(2L), st.removing.toList())
        st.finishRemove(2L); st.finishRemove(4L)
        assertEquals(listOf("remove 2"), e.log)
    }

    @Test fun theTimelineLetsTheClipStayWhenItsRemovalIsUndoneMidway() {
        val (st, e) = withStep()
        timeline(st)
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { st.requestRemove(2L, false); Snapshot.sendApplyNotifications() }
        rule.mainClock.advanceTimeBy(100)
        assertEquals("still being animated", listOf(2L), st.removing.toList())
        val removal = st.removalOf(2L)!!
        rule.runOnUiThread { assertTrue(st.undo()); Snapshot.sendApplyNotifications() }
        assertTrue("the timeline is told to bring it back", removal.undone)
        assertNull("nothing is kept", st.removalOf(2L))
        rule.mainClock.advanceTimeBy(300)
        rule.mainClock.autoAdvance = true
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals(emptyList<String>(), e.log)
        assertTrue(st.clips.any { it.id == 2L })
        // and it can be deleted after that
        rule.runOnUiThread { st.requestRemove(2L, false) }
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals(listOf("remove 2"), e.log)
    }

    @Test fun anUndoneRemovalsAnimationCannotFinishALaterOneOfTheSameClip() {
        val (st, e) = withStep()
        st.requestRemove(2L, ripple = true)
        val first = st.removalOf(2L)
        st.undo()
        st.requestRemove(2L, ripple = false)
        val second = st.removalOf(2L)
        st.finishRemove(2L, first) // the first one's animation ends late
        assertEquals(listOf(2L), st.removing.toList())
        assertEquals(emptyList<String>(), e.log)
        st.finishRemove(2L, second)
        assertEquals(listOf("remove 2"), e.log)
        assertNull("nothing is kept", st.removalOf(2L))
    }

    @Test fun aClipAlreadyOnItsWayOutIsNotTakenByAnotherRemoval() {
        val (st, e) = withStep()
        st.lassoSelect(setOf(2L, 9L))
        st.removeMarked(ripple = false)
        st.finishRemove(2L) // waits for the other
        st.requestRemove(2L, false)
        st.multi = setOf(2L, 4L)
        st.removeMarked(ripple = false)
        assertEquals(listOf(9L, 4L), st.removing.toList())
        assertTrue(st.undo()) // the second group: 4 alone
        assertEquals(listOf(9L), st.removing.toList())
        st.finishRemove(9L)
        assertEquals(listOf("removeMany [2, 9]"), e.log)
    }

    @Test fun deletedAgainRightAfterUndoTheClipGetsAWholeNewAnimation() {
        val (st, e) = withStep()
        timeline(st)
        rule.mainClock.autoAdvance = false
        rule.runOnUiThread { st.requestRemove(2L, false); Snapshot.sendApplyNotifications() }
        rule.mainClock.advanceTimeBy(100)
        // undone and deleted again before the timeline has seen either
        rule.runOnUiThread { st.undo(); st.requestRemove(2L, false); Snapshot.sendApplyNotifications() }
        rule.mainClock.advanceTimeBy(32)
        assertEquals("the first animation's end didn't remove it", listOf(2L), st.removing.toList())
        assertEquals(emptyList<String>(), e.log)
        rule.mainClock.autoAdvance = true
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertEquals("once", listOf("remove 2"), e.log)
    }

    @Test fun theUndoButtonsWorkDuringARemovalWithNoStepBeforeIt() {
        val st = EditorState()
        st.undoRedo = { u -> if (u) st.undo() else st.redo() }
        rule.setContent { KlippTheme { Column { UndoRedo(st, { st.undo() }, { st.redo() }); ClipSheetHead("Klipp", null, st, undo = true) {} } } }
        for (tag in listOf("undo", "sheet:undo")) {
            rule.waitForIdle()
            rule.onNodeWithTag(tag).assertIsNotEnabled()
            rule.runOnUiThread { st.requestRemove(2L, false) }
            rule.waitForIdle()
            rule.onNodeWithTag(tag).assertIsEnabled().performClick()
            rule.waitForIdle()
            assertTrue(tag, st.removing.isEmpty())
            assertTrue(tag, st.clips.any { it.id == 2L })
            rule.onNodeWithTag(tag).assertIsNotEnabled()
        }
    }

    // ------------------------------------------------------------------ a clip with two sounds

    /** A picture on row [video] with its sounds on the rows [sounds] (rows: V3 V2 V1 A1 A2 A3). */
    private fun camera(video: Int, vararg sounds: Int): Pair<EditorState, Engine> {
        val clips = listOf(Clip(1, "cam", ClipKind.VIDEO, video, 0f, 10f, 0f, 10f, 0, link = 7)) +
            sounds.mapIndexed { i, row -> Clip(11L + i, "cam", ClipKind.AUDIO, row, 0f, 10f, 0f, 10f, 0, link = 7) }
        val e = Engine()
        return EditorState(clips).also { it.backend = e } to e
    }

    @Test fun twoSoundsNeverLandOnTheSameTrack() {
        // V2 → V1 with the sounds on A1 and A2: no track further in
        camera(1, 3, 4).let { (st, e) ->
            st.moveClip(st.clips[0], 1f, 2, insert = false)
            assertEquals(listOf("1 V1; 11 A1; 12 A2"), e.log)
        }
        // V1 → V3 with the sounds on A1 and A2: only one track further out
        camera(2, 3, 4).let { (st, e) ->
            st.moveClip(st.clips[0], 1f, 0, insert = false)
            assertEquals(listOf("1 V3; 11 A2; 12 A3"), e.log)
        }
        // with room, both go as many tracks as the picture
        camera(1, 4, 5).let { (st, e) ->
            st.moveClip(st.clips[0], 1f, 2, insert = false)
            assertEquals(listOf("1 V1; 11 A1; 12 A2"), e.log)
        }
    }

    @Test fun aSoundDraggedOntoItsSistersTrackChangesPlacesWithIt() {
        val (st, e) = camera(2, 3, 4)
        st.moveClip(st.clips[2], 1f, 3, insert = false)
        assertEquals(listOf("12 A1; 1 V1; 11 A2"), e.log)
    }

    private fun MPlan.level(id: Long) = clips.first { it.id == id }.level

    @Test fun twoSoundsKeepTheirOwnTracksOnTheMagneticTimeline() {
        fun v(id: Long, start: Float, len: Float, level: Int, link: Long?) = MClip(id, true, level, start, len, link)
        fun a(id: Long, start: Float, len: Float, level: Int, link: Long?) = MClip(id, false, level, start, len, link)
        // a connected clip on V3 with sounds on A1 and A2, down to V2
        val high = MagTimeline(listOf(v(1, 0f, 20f, 0, null), v(2, 5f, 4f, 2, 7), a(21, 5f, 4f, 0, 7), a(22, 5f, 4f, 1, 7)))
        high.move(2, 6f, 1)!!.let { p ->
            assertEquals(1, p.level(2))
            assertFalse("on one track", p.level(21) == p.level(22))
        }
        // a connected clip on V2 with sounds on A1 and A2, into the storyline
        val low = MagTimeline(listOf(v(1, 0f, 20f, 0, null), v(2, 5f, 4f, 1, 7), a(21, 5f, 4f, 0, 7), a(22, 5f, 4f, 1, 7)))
        low.move(2, 20f, 0)!!.let { p ->
            assertEquals(0, p.level(2))
            assertEquals(0 to 1, p.level(21) to p.level(22))
        }
    }

    // ------------------------------------------------------------------ slip

    /** The clip's content goes with the finger: to the right, what was at a place is found further to the right. */
    @Test fun slippingAReversedClipFollowsTheFinger() {
        val fwd = Clip(1, "c", ClipKind.VIDEO, 2, 0f, 10f, 10f, 40f, 0, item = 1, speed = 2f)
        for (c in listOf(fwd, fwd.copy(reverse = true))) {
            val st = EditorState(listOf(c)).apply { playhead = 30f; magnet = false }
            val d = st.slipFor(c, 1.5f)
            val slipped = c.copy(srcIn = c.srcIn + d)
            assertEquals("reversed ${c.reverse}", c.frameAt(4f).sec, slipped.frameAt(5.5f).sec, 1e-4)
        }
    }

    @Test fun theTrimToolSlipsAReversedClipWithTheFinger() {
        val c = Clip(1, "c", ClipKind.VIDEO, 2, 0f, 20f, 10f, 40f, 0, reverse = true)
        val st = EditorState(listOf(c)).apply { playhead = 30f; magnet = false }
        timeline(st, Tool.TRIM)
        // (where the clip is drawn: the empty V2 and V3 above it are slim lanes, so V1 lies higher than with clips on them)
        val lanes = rule.onNodeWithTag("timeline").fetchSemanticsNode().positionInRoot
        val from = rule.onNodeWithTag("clip:1", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.center - lanes
        rule.onNodeWithTag("timeline").performTouchInput {
            down(from)
            for (i in 1..10) moveTo(Offset(from.x + 16f * density * 2f * i / 10, from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(12f, st.clips.single().srcIn, 0.15f)
        assertEquals(0f, st.clips.single().start, 0f)
    }
}
