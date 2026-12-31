package se.gendut.klipp

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipboardInfo
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.PasteWhat

/** The editor's state at its edges: refusals, half-locked groups, removals called off, long histories and simple backends. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K90ShellModelTest {
    @get:Rule val strings = StrUnset()
    private var fps = 0.0
    private val said = mutableListOf<String>()

    @Before fun start() { Str.init(RuntimeEnvironment.getApplication()); fps = projectFps; projectFps = 25.0 }
    @After fun end() { projectFps = fps }

    private fun editor(clips: List<Clip> = EditorState.initialClips()) = EditorState(clips).also { s -> s.onNotice = { said += it } }
    private fun EditorState.clip(id: Long) = clips.first { it.id == id }

    /** Only what every engine must have; the rest is the interface's own. */
    private open class PlainEngine : EditBackend {
        val log = mutableListOf<String>()
        override fun move(clip: Clip, start: Float, track: Int, insert: Boolean) { log += "move ${clip.id} $start $track $insert" }
        override fun trim(old: Clip, updated: Clip, ripple: Boolean) { log += "trim ${old.id} $ripple" }
        override fun split(id: Long, at: Float) { log += "split $id" }
        override fun remove(id: Long, ripple: Boolean) { log += "remove $id $ripple" }
        override fun undo() { log += "undo" }
        override fun redo() { log += "redo" }
    }

    @Test fun anEngineWithoutGroupEditsGetsThemOneByOne() {
        val e = PlainEngine()
        val s = editor().apply { backend = e; captions = listOf(UiCaption(50, 40f, 41f, "text")) }
        s.multi = setOf(1L, 5L)
        s.moveMarked(2f, false)
        assertEquals(listOf("move 1 2.0 2 false", "move 5 6.0 1 false"), e.log)
        e.log.clear()
        s.multiCaptions = setOf(50L)
        s.moveGroup(1f, true)
        assertEquals(listOf("move 1 1.0 2 true", "move 5 5.0 1 true"), e.log)
        e.log.clear()
        s.removeGroup(true)
        s.finishRemove(1)
        assertEquals("the group goes when the last clip has", emptyList<String>(), e.log)
        s.finishRemove(5)
        assertEquals(listOf("remove 1 true", "remove 5 true"), e.log)
        assertEquals("the engine owns the timeline", EditorState.initialClips(), s.clips)
    }

    @Test fun whatAnEngineCannotDoChangesNothingBehindItsBack() {
        val e = PlainEngine()
        val s = editor().apply { backend = e }
        s.applyEngine(s.clips.filter { it.track != 0 }, listOf(1L), listOf(2L), 1)
        val before = s.clips
        s.freezeFrame(1, 1f, 2f); s.toggleReverse(1); s.setGrouped(listOf(1L, 5L), true); s.syncByAudio(listOf(1L, 7L))
        assertEquals(-1f, s.slip(1, -1f), 1e-4f)
        assertEquals(1f, s.roll(1, 2, 1f), 1e-4f)
        assertEquals(0f, s.roll(1, 2, 0f), 0f)
        s.setTrackFlag(2, "locked", true); s.addTrack(TrackKind.AUDIO); s.deleteTrack(0)
        s.toggleEnabled(listOf(1L)); s.setLabel(listOf(1L), ClipLabel.RED)
        assertTrue(s.razorAcross(5f, 1..3) > 0)
        s.multiCaptions = setOf(50L); s.captions = listOf(UiCaption(50, 1f, 2f, "text")); s.removeGroup(false)
        e.magnetic("x") { error("no plan is asked for") }
        e.magnetic("x", MagSide() to MagSide(setOf(1L))) { error("no plan is asked for") }
        assertEquals(before, s.clips)
        assertEquals(1, s.captions.size)
        assertFalse(s.locked(2))
        assertEquals(6, s.tracks.size)
        assertEquals(emptyList<String>(), e.log)
        s.recordSide("Look", {}, {})
        assertEquals("the redo step no longer applies", 2 to 0, s.undoCount to s.redoCount)
    }

    /** The properties' must-haves, and the single edits the interface makes its group edits of. */
    private class PlainProps : PropsBackend {
        val log = mutableListOf<String>()
        override fun props(id: Long): ClipProps? = null
        override fun setProps(id: Long, x: Float?, y: Float?, scale: Float?, rotation: Float?, opacity: Float?, levelDb: Float?) { log += "props $id $levelDb" }
        override fun resetMotion(id: Long) { log += "reset" }
        override fun setTransition(id: Long, edgeIn: Boolean, seconds: Float?) { log += "transition $id $edgeIn $seconds" }
        override fun resizeTransition(transition: Long, seconds: Float) { log += "resize" }
        override fun removeTransition(transition: Long) { log += "remove" }
        override fun addTitle(text: String, at: Float, look: String, seconds: Double?, onAdded: (Long) -> Unit) { log += "title" }
        override fun setTitle(id: Long, text: String?, size: Float?, color: Int?, look: String?, session: Any?) { log += "setTitle" }
        override fun importCaptions() { log += "import" }
        override fun setCaptionsVisible(visible: Boolean) { log += "visible" }
        override val captionsVisible = true
        override val hasCaptionTrack = false
        override fun toggleAnimation(id: Long, key: String, at: Float) { log += "anim $key $at" }
        override fun setKeyframeValue(id: Long, key: String, mt: Long, v: List<Double>) { log += "value $mt $v" }
        override fun moveKeyframe(id: Long, key: String, mt: Long, to: Float) { log += "to $mt $to" }
        override fun deleteKeyframe(id: Long, key: String, mt: Long) { log += "delete $mt" }
        override fun setEase(id: Long, key: String, mt: Long, ease: String) { log += "ease $mt $ease" }
        override fun setAudioFxParam(id: Long, index: Int, param: String, value: Double) { log += "fx $index $param $value" }
    }

    @Test fun groupEditsOfPropertiesAreTheSingleOnesInOrder() {
        val p = PlainProps()
        p.setFade(1, true, 0.5f)
        p.setLevel(1, -6f)
        p.toggleAnimations(1, listOf("scale", "opacity"), 2f)
        p.editKeyframes(1, "scale", listOf(KfEdit(10, v = listOf(1.0)), KfEdit(20, t = 3f), KfEdit(30), KfEdit(40, listOf(2.0), 4f)))
        p.deleteKeyframes(1, "scale", listOf(10, 20))
        p.setEases(1, "scale", listOf(30, 40), KfEase.HOLD)
        p.setAudioFxParams(1, 2, mapOf("mix" to 0.5))
        assertEquals(listOf("transition 1 true 0.5", "props 1 -6.0", "anim scale 2.0", "anim opacity 2.0",
            "value 10 [1.0]", "to 20 3.0", "value 40 [2.0]", "to 40 4.0", "delete 10", "delete 20",
            "ease 30 ${KfEase.HOLD}", "ease 40 ${KfEase.HOLD}", "fx 2 mix 0.5"), p.log)
    }

    @Test fun aBackendWithoutCaptionEditsSaysNothingWasSaved() {
        val p = PlainProps()
        val a = UiCaption(1, 0f, 4f, "one two three four"); val b = UiCaption(2, 4f, 5f, "five")
        val answers = mutableListOf<Any?>()
        p.swapCaptionTexts(a, b) { answers += it }
        p.replaceCaptionTexts(emptyList()) { answers += it }
        p.splitAtCaptionCaret(a, 1) { answers += it }
        p.afterCaptionEdits { answers += "after" }
        assertEquals(listOf(false, false, null, "after"), answers)
        val (left, right) = p.captionSplitTexts(a, 2f)
        assertEquals(a.text.split(" "), (left.split(" ") + right.split(" ")).filter { it.isNotBlank() })
        assertTrue(left.isNotBlank() && right.isNotBlank())
        val never = { _: Long -> throw AssertionError("nothing was added") }
        p.addCaption(0f, "x", onAdded = never); p.newCaptionTrack("x", never); p.addCutTransition(1, "x", 1f, never)
        assertNull(p.captionStyle(1))
        assertTrue(p.captionTracks.isEmpty() && !p.portrait && p.fitCaptionsToSafeArea(1, "x").isEmpty())
        assertEquals(emptyList<String>(), p.log)
    }

    @Test fun everyRefusalSaysWhyOnceAndLeavesTheTimeline() {
        val held = Clip(12, "still", ClipKind.VIDEO, 1, 10f, 2f, 0f, 4f, 0, hold = true)
        fun locked(s: EditorState) = s.apply { setTrackFlag(2, "locked", true); multi = setOf(1L) }
        val lock = R.string.model_track_locked
        val refusals = listOf<Pair<Int, (EditorState) -> Unit>>(
            lock to { it.slip(1, -1f) }, lock to { it.roll(1, 2, 1f) }, lock to { it.setGrouped(listOf(1L, 5L), true) },
            lock to { it.syncByAudio(listOf(1L, 7L)) }, lock to { it.freezeFrame(1, 1f, 1f) }, lock to { it.toggleReverse(1) },
            lock to { it.moveClip(it.clip(5), 0f, 2, false) }, lock to { it.moveClip(it.clip(1), 0f, 1, false) },
            lock to { it.trimCommit(it.clip(1).copy(length = 4f), 0f) }, lock to { it.split(1, 4f) }, lock to { it.requestRemove(1, false) },
            R.string.model_locked_left to { it.toggleEnabled(listOf(1L)) },
            R.string.model_locked_left to { it.pasteAttributes(listOf(1L), PasteWhat(color = true)) },
            R.string.model_locked_left to { assertFalse(it.removeMarked(true)) },
            R.string.model_locked_not_moved to { it.moveMarked(1f, false) },
            R.string.model_freeze_video_only to { it.freezeFrame(5, 5f, 1f) }, R.string.model_reverse_av_only to { it.toggleReverse(5) },
            R.string.model_freeze_no_direction to { it.toggleReverse(12) },
            R.string.model_select_two_clips to { it.setGrouped(listOf(5L), true) }, R.string.model_select_two_clips to { it.syncByAudio(listOf(5L)) },
            R.string.model_split_at_edge to { it.split(5, 4f) }, R.string.model_split_not_over to { it.split(5, 20f) },
        )
        for ((i, r) in refusals.withIndex()) {
            val (message, edit) = r
            val s = locked(editor(EditorState.initialClips() + held)); val before = s.clips
            said.clear(); edit(s)
            assertEquals("refusal $i", listOf(Str.t(message)), said)
            assertEquals("refusal $i", before, s.clips)
            assertEquals("refusal $i", 0, s.undoCount)
            // the same without anyone listening
            val quiet = locked(EditorState(before)); edit(quiet)
            assertEquals("refusal $i, quiet", before, quiet.clips)
        }
        val s = editor(); said.clear()
        s.fitLength(1, 1_000_000.0)
        assertEquals(listOf(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())), said)
        assertEquals(8f, s.clip(1).length, 0f)
    }

    @Test fun aClipThatIsGoneIsNoEdit() {
        val s = editor(); val before = s.clips; val gone = before[0].copy(id = 99)
        assertEquals(0f, s.slip(99, 1f), 0f); assertEquals(0f, s.roll(99, 2, 1f), 0f); assertEquals(0f, s.roll(1, 99, 1f), 0f)
        s.split(99, 1f); s.freezeFrame(99, 1f, 1f); s.toggleReverse(99); s.setSpeed(99, 50); s.fitLength(99, 2.0)
        s.trimCommit(gone, 1f); s.setLabel(listOf(99L), ClipLabel.RED); s.toggleEnabled(listOf(99L)); s.tapSelect(99)
        s.setGrouped(listOf(99L), false); s.copyClips(emptyList()); s.pasteClips(true); s.followCaptionTrack(99)
        s.requestRemove(99, true); s.finishRemove(99); s.finishRemove(99)
        assertEquals(0, s.razorAcross(500f, 0..5))
        assertFalse(s.undo()); assertFalse(s.redo()); assertFalse(s.canUndo)
        assertEquals(before, s.clips)
        assertNull(s.selected); assertNull(s.captionTrack)
        assertEquals(emptyList<String>(), said)
    }

    @Test fun aLinkedSoundsLockedTrackStopsTheMoveOfBoth() {
        val e = PlainEngine()
        val s = editor(EditorState.initialClips().map { if (it.id == 1L || it.id == 7L) it.copy(link = 9) else it }).apply { backend = e }
        s.trackStates = s.trackStates.mapIndexed { i, t -> t.copy(locked = i == 4) }
        s.moveClip(s.clip(1), 1f, 1, false)
        assertEquals(listOf(Str.t(R.string.model_track_locked)), said)
        assertEquals(emptyList<String>(), e.log)
        s.trackStates = s.trackStates.map { it.copy(locked = false) }
        s.moveClip(s.clip(1), 1f, 1, false)
        assertEquals(listOf("move 1 1.0 1 false", "move 7 1.0 4 false"), e.log)
    }

    @Test fun aGroupStopsAtTheStartAndLeavesItsLockedClips() {
        val s = editor().apply { captions = listOf(UiCaption(50, 1f, 2f, "a", shown = ShownEdges(1.0, 2.0))) }
        s.setTrackFlag(2, "locked", true)
        s.multi = setOf(1L, 5L); s.multiCaptions = setOf(50L)
        s.moveGroup(-9f, false)
        assertEquals(listOf(Str.t(R.string.model_locked_not_moved)), said)
        assertEquals(listOf(0f, 3f), listOf(s.clip(1).start, s.clip(5).start))
        assertEquals(UiCaption(50, 0f, 1f, "a"), s.captions.single())
        s.moveGroup(-1f, false)
        assertEquals("already at the start: no empty step", 1, s.undoCount)
        // the neighbours on the same track hold a caption in; one on another track does not
        s.captions = listOf(UiCaption(50, 2f, 3f, "a"), UiCaption(51, 1f, 1.5f, "b"), UiCaption(52, 4f, 5f, "c"), UiCaption(53, 3.1f, 3.2f, "d", track = 7))
        val r = s.captionGroupRange(setOf(50L))
        assertEquals(-0.5f, r.start, 1e-4f); assertEquals(1f, r.endInclusive, 1e-4f)
    }

    @Test fun aRemovalUnderWayIsCalledOffWholeAndOtherwiseClosesUp() {
        val s = editor().apply { captions = listOf(UiCaption(50, 1f, 2f, "a")) }
        val before = s.clips
        s.multi = setOf(1L, 2L)
        assertTrue(s.removeMarked(true))
        assertTrue(s.canUndo && s.undo())
        s.finishRemove(1); s.finishRemove(2)
        assertEquals(before, s.clips)
        s.multi = setOf(1L, 2L); s.multiCaptions = setOf(50L)
        s.removeGroup(true)
        s.requestRemove(1, false); s.multi = setOf(1L)
        assertFalse("already on its way", s.removeMarked(false))
        s.finishRemove(1)
        assertEquals("waits for the other", before, s.clips)
        s.finishRemove(2)
        assertEquals(mapOf(3L to 0f, 4L to 9f), s.clips.filter { it.track == 2 }.associate { it.id to it.start })
        assertTrue(s.captions.isEmpty())
        assertEquals(1, s.undoCount)
    }

    @Test fun undoAndRedoLetGoOfClipsThatAreGone() {
        val s = editor()
        s.split(1, 3f)
        val right = checkNotNull(s.selected)
        s.multi = setOf(right, 2L)
        assertTrue(s.undo())
        assertNull(s.selected); assertEquals(setOf(2L), s.multi)
        s.requestRemove(2, false); s.finishRemove(2); s.undo()
        s.selected = 2; s.multi = setOf(2L, 3L)
        assertTrue(s.redo())
        assertNull(s.selected); assertEquals(setOf(3L), s.multi)
    }

    @Test fun theHistoriesKeepTheLatestTwoHundred() {
        val side = editor(); var undone = 0
        repeat(201) { side.recordSide("Look", { undone++ }, {}) }
        repeat(200) { assertTrue(side.undo()) }
        assertFalse(side.undo()); assertEquals(200, undone)
        val local = editor()
        repeat(201) { local.commit(local.clips) }
        assertEquals(200, local.undoCount)
        val e = PlainEngine(); val s = editor().apply { backend = e }; val linked = mutableListOf<Long>()
        for (n in 1L..201L) s.linkToStep(n, { linked += n }, { linked += -n })
        s.applyEngine(s.clips, listOf(1L, 201L), emptyList(), 1)
        s.undo(); s.undo(); s.redo(); s.redo()
        assertEquals("the oldest link was dropped", listOf(201L, -201L), linked)
        assertEquals(listOf("undo", "undo", "redo", "redo"), e.log)
    }

    @Test fun aDeletedTracksTargetGoesToTheFirstOfItsKind() {
        val s = editor(EditorState.initialClips().filter { it.track in 2..3 })
        s.targetVideo = 0; s.targetAudio = 5
        s.setTrackFlag(2, "locked", true); s.setTrackFlag(3, "solo", true); s.setTrackFlag(3, "nothing", true)
        s.deleteTrack(2)
        assertEquals("a track with clips stays", 6, s.tracks.size)
        s.deleteTrack(0); s.deleteTrack(4)
        assertEquals(listOf("V2", "V1", "A1", "A2"), s.tracks.map { it.name })
        assertEquals(1 to 2, s.targetVideo to s.targetAudio)
        assertEquals(setOf(1, 2), s.clips.map { it.track }.toSet())
        assertTrue(s.locked(1) && s.trackStates[2].solo && !s.locked(0))
    }

    @Test fun aMarqueeAroundACaptionJoinsTheSelectedClip() {
        val s = editor().apply { captions = listOf(UiCaption(50, 1f, 2f, "a", track = 4)); selected = 5 }
        s.lassoSelectAll(emptySet(), setOf(50L), add = true)
        assertEquals(setOf(5L) to setOf(50L), s.multi to s.multiCaptions)
        assertNull(s.selected)
        s.toggleMultiCaption(50)
        assertEquals(setOf(5L), s.multi)
        s.clearSelection()
        s.lassoSelectAll(emptySet(), setOf(50L), add = true)
        assertEquals("alone it is an ordinary selection", 50L to 4L, s.selectedCaption to s.captionTrack)
        assertFalse(s.groupSelected)
    }

    @Test fun pasteStopsTheFilmAndNewClipsLandBesideTheOneUnderThePlayhead() {
        val s = editor(); val pasted = mutableListOf<Pair<Float, Boolean>>(); var attributes = 0
        s.onPasteClips = { at, insert -> pasted += at to insert }; s.onPasteAttributes = { _, _ -> attributes++ }
        s.playing = true; s.playhead = 3f
        s.pasteClips(true); assertTrue("nothing copied", s.playing && pasted.isEmpty())
        s.clipboard = ClipboardInfo(1, picture = true, title = false, sound = false, soundFx = false)
        s.pasteClips(true); assertEquals(listOf(3f to true), pasted); assertFalse(s.playing)
        s.pasteAttributes(listOf(5L), PasteWhat()); assertEquals("nothing chosen", 0, attributes)
        for ((at, start) in listOf(1f to 0f, 7f to 8f, 40f to 40f)) {
            val e = editor()
            e.playhead = at
            e.addClipAtPlayhead()
            assertEquals(start, e.clip(checkNotNull(e.selected)).start, 1e-4f)
        }
        s.applyEngine(s.clips + listOf(s.clip(7).copy(id = 70, start = 50f), s.clip(1).copy(id = 71, start = 50f, track = 99)), false, false)
        assertEquals("sound comes in from below, the rest from above", 8f to -3f, s.popFrom[70L]?.second to s.popFrom[71L]?.second)
    }

    @Test fun timesAtTheEdgesOfWhatCanBeRead() {
        for (t in listOf("+", "-", " + ", "123456789", "1::2", "12345:00", "1:x")) assertNull(t, parseTimecode(t, 3f))
        assertEquals("00:00:01:00", formatTcAt(1.0, 0.0))
        assertEquals("00:00:00:24" to "00:00:01:00", formatTcAt(0.99, 25.0) to formatTcAt(0.99, 25.0, nearest = true))
        assertEquals(0.999, sourceFrameTime(1.0, true, null), 1e-9); assertEquals(0.0, sourceFrameTime(0.0, true, 5000.0), 0.0)
        assertEquals(0.5, sourceFrameTime(0.5, false, 0.0), 0.0)
        assertEquals(0.96, sourceFrameTime(1.0, true, 25.0), 1e-9); assertEquals(1.0, sourceFrameTime(1.0, false, 25.0), 1e-9)
        assertEquals(listOf(0f, 0f, 1f), listOf(-200f, -96f, 40f).map { ClipLevel.pos(it) })
        assertEquals(listOf(-96f, 15f), listOf(-1f, 2f).map { ClipLevel.dbAt(it) })
    }

    @Test fun damagedDuckingMarksAreLeftOutAndOthersKept() {
        assertTrue(DuckMark.fromJson(null).isEmpty())
        val o = JSONObject("""{"x":{"keys":[]},"7":"text","8":{"base":1},"9":{"keys":"no"},"10":{"base":-3,"keys":[[1000,-12],"bad",[2000,-3]]}}""")
        val m = DuckMark(-3.0, listOf(1000L to -12.0, 2000L to -3.0))
        assertEquals(mapOf(10L to m), DuckMark.fromJson(o))
        assertTrue(m.matches(m.keys.reversed()))
        assertFalse(m.matches(m.keys.take(1)))
        assertFalse(m.matches(listOf(1000L to -12.0, 2001L to -3.0)))
        assertFalse(m.matches(listOf(1000L to -12.0, 2000L to -3.1)))
        assertEquals(listOf(5L to 0.0), DuckMark.keysOf(listOf(UiKf(0f, 5, "Linear"))))
        assertTrue(DuckMark.keysOf(null).isEmpty())
    }

    private fun linkedEditor() = editor(EditorState.initialClips().map {
        if (it.id == 1L || it.id == 7L) it.copy(link = 9) else it
    }).apply {
        captions = listOf(UiCaption(50, 2f, 3f, "a", track = 4), UiCaption(51, 4f, 5f, "b", track = 4))
        transitions = listOf(UiTransition(20, 2, 7f, 9f, from = 1, to = 2))
    }

    @Test fun marqueeOnOneCaptionReplacesThePreviousCutOrGap() {
        for (add in listOf(false, true)) {
            val s = linkedEditor()
            s.selectCut(UiCut(2, 8f, 1, 2))
            s.lassoSelectAll(emptySet(), setOf(50L), add)
            assertNull(s.selectedCut)
            assertEquals(50L, s.selectedCaption)
            s.clearSelection()
            s.selectedGap = MGap(1f, 2f)
            s.lassoSelectAll(emptySet(), setOf(51L), add)
            assertNull(s.selectedGap)
            assertEquals(51L, s.selectedCaption)
        }
    }

    @Test fun marqueeIgnoresClipsGoneBeforeReleaseIncludingEarlierSelections() {
        val s = linkedEditor()
        s.selected = 99L
        s.lassoSelectAll(setOf(98L), setOf(50L), true)
        assertEquals(50L, s.selectedCaption)
        assertFalse(s.groupSelected)
        s.clearSelection()
        s.multi = setOf(99L, 7L)
        s.removing.add(7L)
        s.lassoSelectAll(setOf(1L), emptySet(), true)
        assertEquals(1L, s.selected)
        assertTrue(s.multi.isEmpty())
    }

    @Test fun marqueeCannotPullInAGroupThroughARemovingClip() {
        val s = editor(EditorState.initialClips().map { if (it.id in 1L..2L) it.copy(group = 37) else it })
        s.removing.add(1L)
        s.lassoSelectAll(setOf(1L), emptySet(), false, setOf(80L))
        assertTrue(s.multiTransitions.isEmpty())
        assertNull(s.selected)
        assertTrue(s.multi.isEmpty())
        s.lassoSelect(setOf(2L))
        assertEquals(2L, s.selected)
    }

    @Test fun marqueeCannotCarryAnOldTransitionThroughACaptionOnlySelection() {
        val s = linkedEditor()
        s.lassoSelectAll(emptySet(), setOf(50L), true, setOf(20L))
        assertTrue(s.multiTransitions.isEmpty())
        s.lassoSelectAll(setOf(7L), emptySet(), true)
        assertEquals(setOf(7L, 1L), s.multi)
        assertTrue(s.carriedTransitionIds.isEmpty())
        s.lassoSelectAll(emptySet(), emptySet(), true, setOf(20L))
        assertEquals(setOf(20L), s.carriedTransitionIds)
        s.toggleMulti(1L)
        assertTrue(s.multiTransitions.isEmpty())
        assertEquals(setOf(50L), s.multiCaptions)
    }

    @Test fun marqueeSyncAndGroupingCountLinkedSourcesOnlyOnce() {
        val e = object : PlainEngine() {
            override fun syncByAudio(ids: List<Long>) { log += "sync $ids" }
            override fun setGrouped(ids: List<Long>, grouped: Boolean) { log += "group $grouped $ids" }
        }
        val s = linkedEditor().apply { backend = e }
        s.syncByAudio(listOf(1, 7))
        s.setGrouped(listOf(1, 7), true)
        assertEquals(List(2) { Str.t(R.string.model_select_two_clips) }, said)
        assertTrue(e.log.isEmpty())
        s.syncByAudio(listOf(1, 7, 2, 99))
        s.setGrouped(listOf(1, 7, 2, 99), true)
        s.setGrouped(listOf(2), false)
        assertEquals(listOf("sync [1, 7, 2]", "group true [1, 7, 2]", "group false [2]"), e.log)
    }

    @Test fun marqueeGroupMoveSharesOneClampedDeltaWithCaptions() {
        val e = object : PlainEngine() {
            override fun moveGroup(moves: List<Triple<Clip, Float, Int>>, insert: Boolean, captions: List<Long>, dt: Float) {
                log += "${moves.map { it.first.id to it.second }} $insert $captions $dt"
            }
        }
        val s = linkedEditor().apply { backend = e }
        s.lassoSelectAll(setOf(2L), setOf(50L), false)
        s.moveGroup(0f, false)
        s.moveGroup(8f, true)
        s.moveGroup(-20f, false)
        assertEquals(listOf("[(2, 9.0)] true [50] 1.0", "[(2, 6.0)] false [50] -2.0"), e.log)
        s.moveMarked(0f, false)
        assertEquals(2, e.log.size)
    }
}
