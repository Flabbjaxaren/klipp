package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Selections, linked and grouped clips, moves, trims, tracks and the undo order in the editor's own timeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class K75DockSelectionTest {
    private val notices = ArrayList<String>()

    private fun c(id: Long, kind: ClipKind, track: Int, start: Float, len: Float, link: Long? = null, group: Long? = null) =
        Clip(id, "c$id", kind, track, start, len, 2f, 20f, 0, link = link, group = group)

    /** V1: 1 (0–4, with sound 11), 2 (4–8), 3 (10–12); a title 5 over them and music 7 below. */
    private fun state() = EditorState(listOf(
        c(1, ClipKind.VIDEO, 2, 0f, 4f, 9), c(11, ClipKind.AUDIO, 3, 0f, 4f, 9), c(2, ClipKind.VIDEO, 2, 4f, 4f), c(3, ClipKind.VIDEO, 2, 10f, 2f),
        c(5, ClipKind.TITLE, 1, 5f, 2f), c(7, ClipKind.MUSIC, 4, 0f, 12f),
    )).apply {
        onNotice = { notices += it }
        captions = listOf(UiCaption(70, 1f, 2f, "a"), UiCaption(71, 3f, 4f, "b"), UiCaption(72, 6f, 7f, "c"), UiCaption(73, 2.2f, 2.8f, "d", track = 1))
    }

    private fun EditorState.clip(id: Long) = clips.first { it.id == id }

    /** Notes what the editor asks of the engine. */
    private class Engine : EditBackend {
        val log = ArrayList<String>()
        override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) { log += "move ${clip.id} $start $track $insert" }
        override fun moveMany(moves: List<Triple<Clip, Float, Int>>, insert: Boolean) { log += "many ${moves.map { "${it.first.id}@${it.second}/${it.third}" }} $insert" }
        override fun trim(old: Clip, updated: Clip, ripple: Boolean) { log += "trim ${old.id} ${updated.length} $ripple" }
        override fun split(id: Long, at: Float) { log += "split $id $at" }
        override fun remove(id: Long, ripple: Boolean) { log += "remove $id $ripple" }
        override fun undo() { log += "undo" }
        override fun redo() { log += "redo" }
    }

    // ------------------------------------------------------------------ selecting

    @Test fun oneSourceIsOneClipAndTwoAreAGroup() {
        val st = state()
        st.lassoSelect(setOf(1L, 11L))
        assertEquals("the picture stands for both", 1L, st.selected)
        assertFalse(st.groupSelected)
        st.toggleMulti(2)
        assertEquals("only what was marked before counts", 2L, st.selected)
        st.lassoSelect(setOf(1L), add = true)
        assertEquals(setOf(1L, 11L, 2L), st.multi)
        assertNull(st.selected)
        st.toggleMulti(1)
        assertEquals("one left is an ordinary selection", 2L, st.selected)
        assertTrue(st.multi.isEmpty())
        // linked selection off: picture and sound are two
        st.linkedSelection = false
        st.lassoSelect(setOf(1L, 11L))
        assertEquals(setOf(1L, 11L), st.multi)
        st.lassoSelect(setOf(11L))
        assertEquals(11L, st.selected)
        st.lassoSelect(emptySet())
        assertNull(st.selected)
    }

    @Test fun aGroupIsTappedAsOne() {
        val st = state()
        st.commit(st.clips.map { if (it.id == 1L || it.id == 3L) it.copy(group = 4L) else it })
        assertEquals(listOf(3L), st.groupMembers(st.clip(1)).map { it.id })
        st.tapSelect(1)
        assertEquals(setOf(1L, 3L, 11L), st.multi)
        st.tapSelect(3)
        assertFalse("again: let go", st.groupSelected)
        st.tapSelect(2)
        assertEquals(2L, st.selected)
        st.tapSelect(2)
        assertNull(st.selected)
        st.tapSelect(99)
        assertNull(st.selected)
    }

    @Test fun captionsAndTransitionsJoinTheMarquee() {
        val st = state()
        st.transitions = listOf(UiTransition(20, 2, 3.5f, 4.5f, from = 1L, to = 2L), UiTransition(21, 2, 11f, 12f, anchor = 1, from = 3L))
        st.lassoSelectAll(emptySet(), setOf(70L), add = false)
        assertEquals("a lone caption is an ordinary selection", 70L, st.selectedCaption)
        assertFalse(st.groupSelected)
        st.lassoSelectAll(emptySet(), setOf(71L), add = true)
        assertEquals(setOf(70L, 71L), st.multiCaptions)
        assertNull(st.selectedCaption)
        st.lassoSelectAll(setOf(1L), setOf(70L), add = false, transitionIds = setOf(20L, 21L))
        assertEquals("a single clip belongs to the group with a caption", setOf(1L, 11L), st.multi)
        assertEquals("only those on its edges go along", setOf(20L), st.carriedTransitionIds)
        st.toggleMultiTransition(20L)
        assertTrue(st.carriedTransitionIds.isEmpty())
        st.toggleMultiTransition(20L)
        st.toggleMultiCaption(70L); st.toggleMultiCaption(72L)
        assertEquals(setOf(72L), st.multiCaptions)
        st.lassoSelectAll(emptySet(), emptySet(), add = false, transitionIds = setOf(20L))
        assertFalse(st.groupSelected)
        assertTrue("transitions are taken only with clips", st.multiTransitions.isEmpty())
    }

    // ------------------------------------------------------------------ moving and deleting together

    @Test fun aGroupMovesAsFarAsItsCaptionsCan() {
        val st = state()
        st.multiCaptions = setOf(70L, 71L)
        val r = st.captionGroupRange()
        assertEquals(-1f, r.start, 1e-4f)
        assertEquals("up to the next on the same track", 2f, r.endInclusive, 1e-4f)
        st.multi = setOf(3L)
        st.moveGroup(5f, false)
        assertEquals(12f, st.clip(3).start, 1e-4f)
        assertEquals(listOf(3f, 5f, 6f, 2.2f), st.captions.map { it.start })
        assertEquals(1, st.undoCount)
        // at the film's start the clips hold it back
        st.multi = setOf(1L)
        st.moveGroup(-1f, false)
        assertEquals(1, st.undoCount)
        st.multiCaptions = emptySet(); st.multi = setOf(2L, 3L)
        st.moveGroup(-9f, false)
        assertEquals(0f, st.clip(2).start, 1e-4f)
        assertEquals("the space between stays", 8f, st.clip(3).start, 1e-4f)
    }

    @Test fun lockedClipsStayBehind() {
        val st = state()
        st.setTrackFlag(1, "locked", true)
        st.multi = setOf(2L, 5L)
        st.moveMarked(1f, false)
        assertEquals(listOf(5f, 5f), listOf(st.clip(2).start, st.clip(5).start))
        assertEquals(Str.t(R.string.model_locked_not_moved), notices.last())
        st.multi = setOf(5L)
        st.moveMarked(1f, false)
        assertFalse(st.removeMarked(false))
        assertEquals(1, st.undoCount)
        assertEquals(Str.t(R.string.model_locked_left), notices.last())
        st.toggleEnabled(listOf(5L, 3L))
        assertFalse(st.clip(3).enabled); assertTrue(st.clip(5).enabled)
        // the razor skips the locked track too
        assertEquals(2, st.razorAcross(6f, 0..5))
        assertEquals(2f, st.clip(5).length, 0f)
        assertEquals(0, st.razorAcross(50f, 0..5))
    }

    @Test fun clipsAndCaptionsAreDeletedInOneStep() {
        val st = state()
        st.multi = setOf(1L, 2L); st.multiCaptions = setOf(70L)
        st.removeGroup(ripple = true)
        assertEquals("they go when the animation is done", 4, st.captions.size)
        st.finishRemove(1)
        assertNotNull(st.clips.firstOrNull { it.id == 1L })
        st.finishRemove(2)
        assertEquals(setOf(3L, 5L, 7L, 11L), st.clips.map { it.id }.toSet())
        assertEquals(2f, st.clip(3).start, 1e-4f)
        assertEquals(listOf(71L, 72L, 73L), st.captions.map { it.id })
        assertEquals(1, st.undoCount)
    }

    // ------------------------------------------------------------------ one clip

    @Test fun aClipIsPlacedAndWhatFollowsMakesRoom() {
        val st = state()
        st.moveClip(st.clip(3), 1f, 2, insert = true)
        assertEquals("not into the middle of a clip: after it", listOf(1L to 0f, 3L to 4f, 2L to 6f), st.clips.filter { it.track == 2 }.sortedBy { it.start }.map { it.id to it.start })
        st.moveClip(st.clip(3), -3f, 0, insert = true)
        assertEquals(0f, st.clip(3).start, 0f)
        st.setTrackFlag(0, "locked", true)
        st.moveClip(st.clip(2), 0f, 0, insert = true)
        assertEquals(2, st.clip(2).track)
        assertEquals(listOf(Str.t(R.string.model_track_locked)), notices)
    }

    @Test fun theLinkedSoundGoesAsManyTracksTheOtherWay() {
        val st = state()
        val e = Engine()
        st.backend = e
        assertEquals(4, st.partnerTrack(st.clip(1), 1, st.clip(11)))
        assertEquals("no further than the last track", 5, st.partnerTrack(st.clip(1), 0, st.clip(11)))
        st.moveClip(st.clip(1), 1f, 1, insert = false)
        st.moveClip(st.clip(1), 1f, 2, insert = true)
        st.linkedSelection = false
        st.moveClip(st.clip(1), 1f, 1, insert = false)
        assertEquals(listOf("many [1@1.0/1, 11@1.0/4] false", "move 1 1.0 2 true", "move 1 1.0 1 false"), e.log)
        // the sound's new track is locked: the picture stays too
        st.linkedSelection = true
        st.trackStates = st.trackStates.mapIndexed { i, t -> t.copy(locked = i == 4) }
        st.moveClip(st.clip(1), 1f, 1, insert = false)
        assertEquals(3, e.log.size)
        assertEquals(Str.t(R.string.model_track_locked), notices.last())
    }

    @Test fun slippingAndRollingStopWhereTheFileEnds() {
        val st = state()
        assertEquals(-2f, st.slip(1, -5f), 1e-4f)
        assertEquals(0f, st.clip(1).srcIn, 1e-4f)
        assertEquals("its sound with it", 0f, st.clip(11).srcIn, 1e-4f)
        assertEquals(16f, st.slip(1, 99f), 1e-4f)
        assertEquals(0f, st.slip(1, 1f), 0f)
        assertEquals(0f, st.slip(99, 1f), 0f)
        // 1 has nothing left after its end; 2 has two seconds before its start
        assertEquals(0f, st.roll(1, 2, 1f), 0f)
        assertEquals(-2f, st.roll(1, 2, -9f), 1e-4f)
        assertEquals(2f to 6f, st.clip(1).length to st.clip(2).length)
        assertEquals(0f, st.roll(1, 99, 1f), 0f); assertEquals(0f, st.roll(99, 1, 1f), 0f)
        st.setTrackFlag(2, "locked", true)
        assertEquals(0f, st.slip(1, -1f), 0f); assertEquals(0f, st.roll(1, 2, 1f), 0f)
        assertEquals(2, notices.size)
    }

    @Test fun aLengthThatNeedsAnImpossibleSpeedIsRefused() {
        val st = state()
        st.fitLength(2, 2.0)
        assertEquals(2f, st.clip(2).speed, 1e-3f)
        assertEquals(2f, st.clip(2).length, 1e-3f)
        assertEquals("what follows moves with its end", 8f, st.clip(3).start, 1e-3f)
        st.fitLength(2, 1e6)
        assertEquals(1, notices.size)
        assertEquals(2f, st.clip(2).length, 1e-3f)
        st.fitLength(99, 2.0); st.setSpeed(99, 200)
        assertEquals(1, st.undoCount)
        val asked = ArrayList<String>()
        st.onSpeed = { id, p -> asked += "$id $p" }; st.onFitLength = { id, s -> asked += "$id for $s" }
        st.setSpeed(1, 50); st.fitLength(1, 3.0)
        assertEquals(listOf("1 50.0", "1 for 3.0"), asked)
    }

    @Test fun theVolumeOfAClipIsItsSounds() {
        val st = state()
        assertEquals(listOf(11L), st.levelTargets(1))
        assertEquals(listOf(7L), st.levelTargets(7))
        assertTrue(st.levelTargets(2).isEmpty()); assertTrue(st.levelTargets(99).isEmpty())
    }

    // ------------------------------------------------------------------ cuts, snapping, tracks

    @Test fun aCutWithATransitionIsNotBare() {
        val st = state()
        assertEquals(listOf(1L to 2L), st.cutPairs().map { it.first.id to it.second.id })
        assertTrue(st.hasBareVideoCut())
        st.transitions = listOf(UiTransition(20, 2, 0f, 1f, anchor = -1, to = 1L), UiTransition(21, 1, 3.5f, 4.5f))
        assertTrue("a fade, or one on another track, is not on it", st.hasBareVideoCut())
        st.transitions = listOf(UiTransition(22, 2, 5f, 6f), UiTransition(23, 2, 2f, 3f))
        assertTrue(st.hasBareVideoCut())
        for (cut in listOf(4f, 4.01f, 3.99f)) {
            st.transitions = listOf(UiTransition(20, 2, 3.5f, 4.5f, cut = cut))
            assertFalse("at $cut", st.hasBareVideoCut())
        }
        st.requestRemove(2, false)
        assertTrue("one of them on its way out", st.cutPairs().isEmpty())
    }

    @Test fun anEdgeSnapsToTheNearestAndHoldsOn() {
        val st = state().apply { markers = listOf(9f); playhead = 7.3f }
        val all = st.snapCandidates()
        assertTrue(listOf(0f, 7.3f, 9f, 4f, 12f).all { it in all })
        val some = st.snapCandidates(exclude = setOf(3L, 7L), includePlayhead = false)
        assertFalse(7.3f in some); assertFalse(12f in some)
        val (by, at) = st.nearestSnap(listOf(3.9f, 8.95f), all, 0.2f)!!
        assertEquals(9f, at, 0f); assertEquals(0.05f, by, 1e-4f)
        assertNull(st.nearestSnap(listOf(5.6f), listOf(4f), 0.2f))
        assertNull("past the reach it is not caught", st.stickySnap(4.21f, listOf(4f), 0.2f, null))
        assertEquals("but one held is held a little longer", 4f, st.stickySnap(4.21f, listOf(4f), 0.2f, 4f)!!.second, 0f)
        assertNull("not one that is gone", st.stickySnap(4.21f, listOf(5f), 0.2f, 4f))
    }

    @Test fun tracksComeAndGoWithoutMovingClipsBetweenThem() {
        val st = state()
        st.setTrackFlag(3, "muted", true)
        st.toggleOpen(3)
        assertTrue(st.isOpen(3)); assertTrue(st.volOn(3)); assertFalse(st.volOn(4)); assertFalse("a video track has no volume lines", st.volOn(2))
        st.addTrack(TrackKind.VIDEO)
        assertEquals(7, st.tracks.size)
        assertEquals("one row down, still V1", 3, st.clip(1).track)
        assertTrue("the muted track is still that one", st.trackStates[4].muted); assertFalse(st.trackStates[3].muted)
        assertTrue(st.isOpen(4))
        st.deleteTrack(3)
        assertEquals("V1 can't go", 7, st.tracks.size)
        st.deleteTrack(0)
        assertEquals(6, st.tracks.size)
        assertEquals(2, st.clip(1).track)
        assertTrue(st.trackStates[3].muted)
        st.addTrack(TrackKind.AUDIO)
        assertEquals(2 to 7, st.clip(1).track to st.tracks.size)
        st.setTrackFlag(0, "solo", true); st.setTrackFlag(0, "syncLock", false); st.setTrackFlag(0, "enabled", false); st.setTrackFlag(0, "?", true)
        assertEquals(TrackState(solo = true, syncLock = false, enabled = false), st.trackStates[0])
        st.toggleOpen(99)
        assertFalse(st.isOpen(99))
    }

    // ------------------------------------------------------------------ undo

    @Test fun undoTakesTimelineAndColorInTheOrderTheyWereMade() {
        val st = state()
        val log = ArrayList<String>()
        fun side(n: String) = st.recordSide(n, { log += "-$n" }, { log += "+$n" })
        st.setLabel(listOf(3L), ClipLabel.RED)
        side("a")
        st.setLabel(listOf(3L), ClipLabel.BLUE)
        assertEquals(3, st.undoCount)
        st.undo()
        assertEquals(ClipLabel.RED, st.clip(3).label); assertTrue(log.isEmpty())
        st.undo()
        assertEquals(listOf("-a"), log)
        assertEquals(ClipLabel.RED, st.clip(3).label)
        st.undo()
        assertNull(st.clip(3).label)
        assertFalse(st.undo())
        assertEquals(3, st.redoCount)
        st.redo(); st.redo()
        assertEquals(listOf("-a", "+a"), log)
        assertEquals(ClipLabel.RED, st.clip(3).label)
        // a new color step: what was undone can't be made again
        side("b")
        assertEquals(0, st.redoCount)
        assertFalse(st.redo())
    }

    @Test fun whatRestsBecomesItsStepFirst() {
        val st = state()
        val log = ArrayList<String>()
        st.settlePending = { st.settlePending = null; st.recordSide("look", { log += "look back" }, {}) }
        st.recordSide("color", { log += "color back" }, {})
        st.undo(); st.undo()
        assertEquals(listOf("color back", "look back"), log)
        // what belongs to a timeline step goes and comes with it
        st.linkToLastStep({ log += "no step to belong to" }, {})
        st.setLabel(listOf(3L), ClipLabel.RED)
        st.linkToLastStep({ log += "fit back" }, { log += "fit again" })
        log.clear()
        st.undo(); st.redo()
        assertEquals(listOf("fit back", "fit again"), log)
        st.clearSideHistory()
        st.undo()
        assertEquals(2, log.size)
    }

    @Test fun theEnginesTimelineKeepsTheSelectionThatIsLeft() {
        val st = state()
        val e = Engine()
        st.backend = e
        st.multi = setOf(1L, 2L); st.selected = 3L
        st.applyEngine(st.clips.filter { it.id != 2L && it.id != 3L }, listOf(5L), emptyList(), 1)
        assertEquals(setOf(1L), st.multi)
        assertNull(st.selected)
        assertTrue(st.undo())
        assertEquals("seen as undone at once", 0 to 1, st.undoCount to st.redoCount)
        assertFalse(st.undo())
        assertTrue(st.redo()); assertFalse(st.redo())
        assertEquals(listOf("undo", "redo"), e.log)
    }
}
