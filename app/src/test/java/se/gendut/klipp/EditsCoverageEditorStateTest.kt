package se.gendut.klipp

import android.os.Looper
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipboardInfo
import se.gendut.klipp.engine.PasteWhat
import java.time.Duration

/** The editor's edits without a screen: what is refused and why, what follows an edit, and what undo takes with it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class EditsCoverageEditorStateTest {
    /** Notes what reaches the engine. */
    private class Engine : EditBackend {
        val log = mutableListOf<String>()
        override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) { log += "move ${clip.id}" }
        override fun trim(old: Clip, updated: Clip, ripple: Boolean) { log += "trim ${old.id} $ripple" }
        override fun split(id: Long, at: Float) { log += "split $id" }
        override fun remove(id: Long, ripple: Boolean) { log += "remove $id" }
        override fun undo() { log += "undo" }
        override fun redo() { log += "redo" }
        val freezes = mutableListOf<Float>()
        override fun freezeFrame(id: Long, at: Float, seconds: Float) { freezes += at }
        override fun setReverse(ids: List<Long>, reverse: Boolean) { log += "reverse $ids $reverse" }
        override fun syncByAudio(ids: List<Long>) { log += "sync $ids" }
    }

    private val engine = Engine()
    private val said = mutableListOf<String>()
    private fun state(clips: List<Clip> = EditorState.initialClips()) = EditorState(clips).apply { onNotice = { said += it } }
    private fun EditorState.clip(id: Long) = clips.first { it.id == id }
    private fun EditorState.lock(row: Int) { trackStates = trackStates.mapIndexed { i, t -> if (i == row) t.copy(locked = true) else t } }
    private fun said(vararg ids: Int) { assertEquals(ids.map { Str.t(it) }, said); said.clear() }

    @Test fun aFreezeFrameStaysWithinItsClip() {
        val st = state().apply { backend = engine }
        st.freezeFrame(1, 50f, 2f); st.freezeFrame(1, -3f, 2f); st.freezeFrame(1, 4f, 2f)
        assertEquals(8f - FRAME, engine.freezes[0], 1e-4f)
        assertEquals(listOf(0f, 4f), engine.freezes.drop(1))
        st.freezeFrame(11, 4f, 2f)
        said(R.string.model_freeze_video_only)
        st.lock(2)
        st.freezeFrame(1, 4f, 2f)
        said(R.string.model_track_locked)
        assertEquals("the refused ones never reached the engine", 3, engine.freezes.size)
    }

    @Test fun reverseIsTurnedRoundAndRefusedWhereItHasNoMeaning() {
        val st = state(EditorState.initialClips().map { when (it.id) { 2L -> it.copy(reverse = true); 3L -> it.copy(hold = true); else -> it } })
        st.backend = engine
        st.toggleReverse(1); st.toggleReverse(2)
        assertEquals(listOf("reverse [1] true", "reverse [2] false"), engine.log)
        st.toggleReverse(3)
        said(R.string.model_freeze_no_direction)
        st.toggleReverse(6)
        said(R.string.model_reverse_av_only)
        st.lock(2)
        st.toggleReverse(1)
        said(R.string.model_track_locked)
        assertEquals(2, engine.log.size)
    }

    @Test fun syncNeedsTwoSourcesAndALinkedPairIsOne() {
        val st = state(EditorState.initialClips().map { if (it.id == 1L || it.id == 7L) it.copy(link = 5L) else it })
        st.backend = engine
        st.syncByAudio(listOf(1, 7))
        said(R.string.model_select_two_clips)
        st.syncByAudio(listOf(1, 7, 9))
        assertEquals(listOf("sync [1, 7, 9]"), engine.log)
        st.lock(4)
        st.syncByAudio(listOf(1, 9))
        said(R.string.model_track_locked)
        assertEquals(1, engine.log.size)
    }

    @Test fun pasteNeedsSomethingCopiedAndLeavesLockedClipsAlone() {
        val st = state().apply { playhead = 6f; playing = true }
        val pastes = mutableListOf<Pair<Float, Boolean>>()
        val attrs = mutableListOf<Collection<Long>>()
        val copies = mutableListOf<Collection<Long>>()
        st.onPasteClips = { t, insert -> pastes += t to insert }
        st.onPasteAttributes = { ids, _ -> attrs += ids }
        st.onCopyClips = { copies += it }
        st.copyClips(emptyList()); st.pasteClips(true)
        assertTrue(copies.isEmpty() && pastes.isEmpty()); assertTrue("playback goes on", st.playing)
        st.copyClips(setOf(1L, 7L))
        assertEquals(listOf(listOf(1L, 7L)), copies.map { it.toList() })
        st.clipboard = ClipboardInfo(1, picture = true, title = false, sound = false, soundFx = false)
        st.pasteClips(true)
        assertEquals(listOf(6f to true), pastes); assertFalse(st.playing)
        st.lock(2)
        st.pasteAttributes(listOf(1, 5, 999), PasteWhat(opacity = true))
        said(R.string.model_locked_left)
        assertEquals(listOf(listOf(5L)), attrs.map { it.toList() })
        st.pasteAttributes(listOf(5), PasteWhat())
        assertEquals("nothing chosen, nothing pasted", 1, attrs.size)
    }

    @Test fun aFasterClipPullsItsTrackAlongAndUndoes() {
        val st = state(); val before = st.clips
        st.setSpeed(2, 200)
        assertEquals(2.5f, st.clip(2).length, 1e-4f); assertEquals(2f, st.clip(2).speed, 0f)
        assertEquals(listOf(10.5f, 19.5f), listOf(st.clip(3).start, st.clip(4).start))
        assertEquals("the other tracks stay", before.filter { it.track != 2 }, st.clips.filter { it.track != 2 })
        // back to normal from there: the length it had, not twice the short one's
        st.setSpeed(2, 100)
        assertEquals(before, st.clips)
        st.undo(); st.undo()
        assertEquals(before, st.clips)
        st.lock(2)
        st.setSpeed(2, 50)
        said(R.string.model_track_locked)
        assertEquals(before, st.clips); assertEquals(0, st.undoCount)
    }

    @Test fun splittingAtOrBesideTheClipSaysWhichAndCutsNothing() {
        val st = state(); val before = st.clips
        st.split(1, 8f)
        said(R.string.model_split_at_edge)
        st.split(1, 12f)
        said(R.string.model_split_not_over)
        assertEquals(before, st.clips); assertEquals(0, st.undoCount)
    }

    @Test fun aClipPutInsideAnotherGoesAfterItAndPushesTheRest() {
        val st = state(emptyList())
        fun c(id: Long, start: Float, length: Float, track: Int = 2) = Clip(id, "c$id", ClipKind.VIDEO, track, start, length, 0f, 20f, 0)
        val others = listOf(c(1, 0f, 4f), c(2, 4f, 3f), c(3, 12f, 2f), c(4, 4f, 3f, track = 1))
        val placed = st.placeWithRipple(others, c(9, 1f, 5f)).associate { it.id to it.start }
        assertEquals(mapOf(1L to 0f, 9L to 4f, 2L to 9f, 3L to 12f, 4L to 4f), placed)
        assertEquals("never before the start", 0f, st.placeWithRipple(emptyList(), c(9, -2f, 5f)).single().start, 0f)
    }

    @Test fun whatBelongsToAStepIsUndoneNewestFirstAndRedoneOldestFirst() {
        val order = mutableListOf<String>()
        val st = state().apply { backend = engine }
        st.linkToLastStep({ order += "none" }, { order += "none" })
        st.applyEngine(st.clips, listOf(7L), emptyList(), 1)
        st.linkToLastStep({ order += "undo a" }, { order += "redo a" })
        st.alsoToStep(7L, { order += "undo b" }, { order += "redo b" })
        assertTrue(st.undo())
        assertEquals(listOf("undo b", "undo a"), order)
        assertEquals(0, st.undoCount); assertEquals(1, st.redoCount)
        order.clear()
        assertTrue(st.redo())
        assertEquals(listOf("redo a", "redo b"), order)
        assertEquals(listOf("undo", "redo"), engine.log)
    }

    @Test fun anotherProjectForgetsTheLastOnesColorStepsAndSelection() {
        var undone = 0
        val st = state().apply { selected = 1L; multi = setOf(1L, 3L) }
        st.recordSide("color", { undone++ }, {})
        assertEquals(1, st.undoCount)
        st.clearSideHistory()
        st.applyEngine(listOf(st.clip(3)), emptyList(), emptyList(), 1)
        assertNull(st.selected); assertEquals(setOf(3L), st.multi)
        assertFalse(st.undo()); assertFalse(st.redo())
        assertEquals(0, undone)
    }

    @Test fun snappingTakesTheNearestPointWithinReach() {
        val st = state().apply { playhead = 3.3f }
        assertTrue(3.3f in st.snapCandidates())
        val c = st.snapCandidates(exclude = setOf(4L), includePlayhead = false)
        assertFalse(3.3f in c)
        assertTrue("start and markers", c.containsAll(listOf(0f, 9f, 31f)))
        val near = st.nearestSnap(listOf(7.8f, 12.9f), listOf(8f, 13f), 0.5f)!!
        assertEquals(13f, near.second, 0f); assertEquals(0.1f, near.first, 1e-4f)
        assertNull("the reach itself is outside", st.nearestSnap(listOf(7.5f), listOf(8f), 0.5f))
    }

    @Test fun aTransitionsEdgeKeepsWhatItIsAnchoredTo() {
        val dissolve = UiTransition(1, 2, 7f, 9f)
        assertEquals(6.5f to 9.5f, dissolve.resized(leftEdge = true, t = 6.5f, minLen = 0.5f))
        assertEquals("no shorter than the least", 7.75f to 8.25f, dissolve.resized(leftEdge = false, t = 8f, minLen = 0.5f))
        val fadeIn = UiTransition(2, 2, 0f, 1f, anchor = -1)
        assertEquals(0f to 3f, fadeIn.resized(false, 3f, 0.5f)); assertEquals(0f to 0.5f, fadeIn.resized(false, -1f, 0.5f))
        val fadeOut = UiTransition(3, 2, 7f, 8f, anchor = 1)
        assertEquals(6f to 8f, fadeOut.resized(true, 6f, 0.5f)); assertEquals(7.5f to 8f, fadeOut.resized(true, 9f, 0.5f))
    }

    @Test fun anOldDragsTimerLeavesANewDragAlone() {
        val looper = shadowOf(Looper.getMainLooper())
        val st = state()
        val p = ClipProps(1, "A", false, null, null)
        st.setLive(p); st.endLiveSoon()
        looper.idleFor(Duration.ofMillis(500))
        assertEquals("kept until playback has caught up", p, st.live)
        st.setLive(p.copy(scale = 150f))
        looper.idleFor(Duration.ofMillis(1000))
        assertEquals(150f, st.live!!.scale, 0f)
        st.dropLive(2)
        assertEquals("another clip's cancel", 150f, st.live!!.scale, 0f)
        st.endLiveSoon()
        looper.idleFor(Duration.ofMillis(1000))
        assertNull(st.live)
    }

    @Test fun theLookAndMasterAreTheSameAfterSaving() = runBlocking {
        val look = LookValues(0.2f, -0.3f, 0.1f, -0.1f, 0.4f, "Brand", 0.6f, false)
        val g = ColorGrade(); val m = AudioMix()
        look.applyTo(g)
        m.gains[AudioMix.MASTER].snapTo(0.5f); m.normDb = -3f; m.normBoostDb = 4f; m.normTarget = -23f
        val g2 = ColorGrade(); val m2 = AudioMix()
        gradeFromJson(JSONObject(gradeToJson(g, m).toString()), g2, m2)
        assertEquals(look, LookValues.of(g2))
        assertEquals(MasterValues(0.5f, -3f, 4f), MasterValues.of(m2))
        assertEquals(-23f, m2.normTarget, 0f)
    }

    @Test fun brokenSoundValuesInAProjectBecomeSafeOnes() = runBlocking {
        val m = AudioMix().apply { normTarget = -20f; normDb = 5f }
        gradeFromJson(JSONObject("""{"norm":"NaN","normBoost":"NaN","normTarget":"NaN"}"""), ColorGrade(), m)
        assertEquals(MasterValues(0.75f, 0f, 0f), MasterValues.of(m)); assertEquals(-14f, m.normTarget, 0f)
        for (bad in listOf(3, -60)) {
            gradeFromJson(JSONObject().put("normTarget", bad), ColorGrade(), m)
            assertEquals("$bad", -14f, m.normTarget, 0f)
        }
        assertEquals(30f, boostFromJson(JSONObject().put("normBoost", 99)), 0f)
        assertEquals(0f, boostFromJson(JSONObject().put("normBoost", -3)), 0f)
    }
}
