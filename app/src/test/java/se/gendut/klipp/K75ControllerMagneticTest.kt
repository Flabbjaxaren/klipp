package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.K75ControllerDesk.Companion.clip
import se.gendut.klipp.K75ControllerDesk.Companion.clips
import se.gendut.klipp.K75ControllerDesk.Companion.track
import se.gendut.klipp.K75ControllerDesk.Companion.transition
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.SpeedRamp

/**
 * The magnetic timeline's edits carried out in the engine – the source, pieces, transitions, captions and connected clips –
 * and the freeze frames, speeds and speed ramps on both kinds of timeline. Each is one undo step, or nothing at all.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75ControllerMagneticTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private val frame = 0.04
    private fun said() = fx.messages.toList().also { fx.messages.clear() }
    private fun List<ClipSnap>.spans() = sortedBy { it.start }.map { Math.round(it.start * 25) to Math.round(it.duration * 25) }
    private fun video(track: Int = 0) = fx.seq.video[track].clips.spans()
    private fun audio(track: Int = 0) = fx.seq.audio[track].clips.spans()
    private fun span(from: Double, seconds: Double) = Math.round(from * 25) to Math.round(seconds * 25)

    /** The film on a magnetic timeline; [change] adds to it. */
    private fun magnetic(change: (JSONObject) -> Unit = {}) {
        desk.openFilm(change = change)
        fx.state.magnetic = true
    }

    /** Media 1 and 2 marked one second long, media 3 a sound of four. */
    private fun marked(content: JSONObject) {
        for (id in listOf(1L, 2L)) K75ControllerDesk.media(content, id).put("markIn", 1.0).put("markOut", 1.96)
        content.getJSONArray("media").put(JSONObject().put("id", 3).put("name", "music.wav").put("duration", 4.0).put("hasVideo", false).put("hasAudio", true)
            .put("fps", 25.0).put("kind", "audio").put("path", JSONObject.NULL))
    }

    /** A third storyline clip, 102 (5–7 s) with its sound 112. */
    private fun third(content: JSONObject) {
        clips(content, "video", 0).put(clip(102, 1, 5.0, 2.0, link = 502))
        clips(content, "audio", 0).put(clip(112, 1, 5.0, 2.0, link = 502))
    }

    /** Clip [id] connected on V2. */
    private fun connected(content: JSONObject, id: Long, start: Double, seconds: Double) { clips(content, "video", 1).put(clip(id, 2, start, seconds)) }

    // ---------------------------------------------------------------- the source

    @Test fun anInsertCutsTheClipAndMovesTheRest() {
        magnetic(::marked)
        var done = 0
        fx.oneStep { editFromSource(1, 1.0, false) { done++ } }
        val want = listOf(span(0.0, 1.0), span(1.0, 1.0), span(2.0, 1.0), span(3.0, 3.0))
        assertEquals(want, video())
        assertEquals("the sound the same", want, audio())
        assertEquals(1, done)
        assertEquals("on the words it belongs to", 3f, fx.caption(401).start, 1e-3f)
        assertEquals(0f, fx.caption(400).start, 1e-3f)
        // the piece's picture and sound are one clip, and it goes on where the clip was cut
        val piece = fx.seq.video[0].clips.first { Math.abs(it.start - 2.0) < 1e-3 }
        val sound = fx.seq.audio[0].clips.first { Math.abs(it.start - 2.0) < 1e-3 }
        assertNotNull(piece.link)
        assertEquals(piece.link, sound.link)
        assertEquals(2.0, piece.sourceIn, 1e-6)
        assertEquals(Str.t(R.string.projectcontroller_undo_insert), fx.engine.labels.last())
    }

    @Test fun thePlayheadGoesAfterWhatWasInserted() {
        magnetic(::marked)
        fx.run { editFromSource(1, 2.0, false) }
        assertEquals(3f, fx.state.playhead, 1e-3f)
        assertEquals(listOf(span(0.0, 2.0), span(2.0, 1.0), span(3.0, 3.0)), video())
    }

    @Test fun anInsertTheEngineRefusesIsTakenBackWhole() {
        magnetic(::marked)
        for (command in listOf("timeline.razor", "timeline.move", "captions.setTimes")) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command") { editFromSource(1, 1.0, false) }
            fx.engine.accept()
        }
        assertEquals(0f, fx.state.playhead, 0f)
    }

    @Test fun anOverwriteMovesNothing() {
        magnetic { marked(it); K75ControllerDesk.media(it, 2).put("markIn", 1.0).put("markOut", 2.96) }
        fx.oneStep { editFromSource(2, 0.0, true) }
        assertFalse(fx.has(100)); assertFalse(fx.has(110))
        assertEquals(listOf(span(0.0, 2.0), span(2.0, 3.0)), video())
        assertEquals(2f, fx.caption(401).start, 1e-3f)
        fx.engine.refuse("timeline.place", "no")
        fx.refused("no") { editFromSource(2, 0.0, true) }
    }

    @Test fun aConnectedClipTakesTheFirstFreeTrack() {
        magnetic(::marked)
        var done = 0
        fx.oneStep { connectFromSource(1, 0.52) { done++ } }
        assertEquals(listOf(span(0.52, 1.0)), video(1))
        assertEquals(listOf(span(0.52, 1.0)), audio(1))
        assertEquals("the storyline is as it was", listOf(span(0.0, 2.0), span(2.0, 3.0)), video())
        assertEquals("the playhead too", 0f, fx.state.playhead, 0f)
        fx.oneStep { connectFromSource(2, 1.0) { done++ } }
        assertEquals("a new track over the first", 3, fx.seq.video.size)
        assertEquals(listOf(span(1.0, 1.0)), video(2))
        assertEquals(2, done)
        fx.engine.refuse("sequence.addTracks", "enough")
        fx.refused("enough") { connectFromSource(1, 1.0) { done++ } }
        assertEquals(2, done)
    }

    @Test fun aConnectedClipWithoutAFreeTrackIsRefused() {
        magnetic { c ->
            marked(c)
            connected(c, 120, 0.0, 5.0)
            for (k in 3..MAX_VIDEO_TRACKS) c.getJSONObject("sequence").getJSONArray("video").put(JSONObject().put("id", 10L + k).put("name", "V$k")
                .put("clips", JSONArray().put(clip(120L + k, 2, 0.0, 5.0))).put("transitions", JSONArray()))
        }
        fx.refused(Str.t(R.string.magnetic_no_free_track)) { connectFromSource(1, 1.0) }
        fx.run { connectFromSource(1, 5.0) }
        assertEquals("free after them", span(5.0, 1.0), video(1).last())
    }

    @Test fun aSoundIsAlwaysConnected() {
        magnetic(::marked)
        fx.oneStep { editFromSource(3, 1.0, false) }
        assertEquals(listOf(span(1.0, 4.0)), audio(1))
        assertEquals("no picture made", listOf(span(0.0, 2.0), span(2.0, 3.0)), video())
        assertTrue(fx.seq.video[1].clips.isEmpty())
        assertEquals("the playhead stays for a sound", 0f, fx.state.playhead, 0f)
        assertEquals(ClipKind.MUSIC, fx.state.clips.first { it.id == fx.seq.audio[1].clips.single().id }.kind)
    }

    @Test fun aReplacedClipGivesItsPlaceToTheNewOne() {
        magnetic(::marked)
        fx.state.selected = 100
        fx.oneStep { replaceFromSource(2, 4.0) }
        assertFalse("the selected one, not the one at the playhead", fx.has(100))
        assertEquals(listOf(span(0.0, 1.0), span(1.0, 3.0)), video())
        assertEquals(1f, fx.caption(401).start, 1e-3f)
        fx.run { undo(); clearRedo() }
        fx.state.selected = null
        fx.run { replaceFromSource(1, 4.0) }
        assertTrue(fx.has(100)); assertFalse(fx.has(101))
        assertEquals(listOf(span(0.0, 2.0), span(2.0, 1.0)), video())
    }

    @Test fun nothingIsReplacedPastTheEnd() {
        magnetic(::marked)
        var done = 0
        fx.refused(Str.t(R.string.magnetic_replace_nothing)) { replaceFromSource(1, 60.0) { done++ } }
        fx.run { replaceFromSource(77, 1.0) { done++ } }
        assertEquals("media that isn't there", 0, done)
        assertEquals(0, fx.engine.calls("timeline.place").size)
    }

    @Test fun appendedMediaGoToTheEndOfTheStoryline() {
        magnetic(::marked)
        fx.state.playhead = 1f
        fx.oneStep { appendToTimeline(listOf(2, 3, 1)) }
        assertTrue(Str.p(R.plurals.projectcontroller_clips_added, 3, 3) in said())
        assertEquals(listOf(span(0.0, 2.0), span(2.0, 3.0), span(5.0, 1.0), span(6.0, 1.0)), video())
        assertEquals(listOf(2L, 1L), fx.seq.video[0].clips.sortedBy { it.start }.drop(2).map { it.item })
        assertEquals("the sound at the playhead", listOf(span(1.0, 4.0)), audio(1))
    }

    @Test fun theFirstMagneticEditMakesTheSequence() {
        val edits = listOf<se.gendut.klipp.engine.ProjectController.() -> Unit>(
            { editFromSource(1, 0.0, false) }, { editFromSource(1, 0.0, true) }, { connectFromSource(1, 0.0) })
        for ((i, edit) in edits.withIndex()) {
            fx.state.magnetic = true
            fx.write("bare$i", change = { marked(it); it.remove("sequence") })
            fx.run { openProject("bare$i") }
            fx.run(edit)
            val on = if (i == 2) 1 else 0
            assertEquals("edit $i", listOf(span(0.0, 1.0)), video(on))
            assertEquals("edit $i", listOf(span(0.0, 1.0)), audio(on))
        }
    }

    // ---------------------------------------------------------------- plans carried out

    /** The engine drops a moved clip's transitions, as the real one does. */
    private fun movesDropTransitions() = desk.after("timeline.move") { p, c ->
        val moved = K75ControllerDesk.objs(p.getJSONArray("moves")).map { it.getLong("clip") }.toSet()
        for (kind in listOf("video", "audio")) track(c, kind, 0).let { t ->
            t.put("transitions", JSONArray(K75ControllerDesk.objs(t.getJSONArray("transitions")).filter { it.optLong("from") !in moved && it.optLong("to") !in moved }))
        }
    }

    private fun withTransitions(c: JSONObject) {
        third(c)
        track(c, "video", 0).getJSONArray("transitions").put(transition(900, "cross_dissolve", 101, 102, 4.8, 0.4))
        track(c, "audio", 0).getJSONArray("transitions").put(transition(901, "constant_power", 111, 112, 5.0, 0.4))
    }

    @Test fun aDeletedStorylineClipClosesUp() {
        magnetic { connected(it, 120, 0.52, 1.0); connected(it, 121, 2.52, 1.0) }
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(listOf(span(0.0, 3.0)), video())
        assertEquals(listOf(span(0.0, 3.0)), audio())
        assertFalse("what hung on it goes", fx.has(120))
        assertEquals(0.52, fx.clip(121).start, 1e-6)
        assertEquals("its caption too", listOf(401L), fx.state.captions.map { it.id })
        assertEquals(0f, fx.caption(401).start, 1e-3f)
        assertEquals("Delete", fx.engine.labels.last())
    }

    @Test fun transitionsBetweenClipsThatStillMeetArePutBack() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 2.0)), video())
        val v = fx.seq.video[0].transitions.single()
        assertEquals(listOf<Any?>("cross_dissolve", 101L, 102L), listOf(v.effect, v.from, v.to))
        assertEquals(2.8, v.start, 1e-6)
        assertEquals(0.4, v.duration, 1e-6)
        val a = fx.seq.audio[0].transitions.single()
        assertEquals("beside the cut as before, not centered on it", 3.0, a.start, 1e-6)
        assertEquals(0.4, a.duration, 1e-6)
        assertEquals(emptyList<String>(), said())
    }

    @Test fun aTransitionWithoutFootageIsSaid() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.engine.refuse("sequence.applyVideoTransition", "too little footage")
        fx.run { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(listOf(Str.t(R.string.magnetic_transition_not_kept)), said())
        assertEquals("the edit stands", listOf(span(0.0, 3.0), span(3.0, 2.0)), video())
        assertTrue(fx.seq.video[0].transitions.isEmpty())
        assertEquals(1, fx.seq.audio[0].transitions.size)
    }

    private val restoreWarning get() = Str.t(R.string.magnetic_transition_restore_incomplete)

    @Test fun failedRealignmentLeavesTheCutAndWarnsOnce() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.engine.refuse("sequence.setTransition", "not enough handles")
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(2.8, fx.seq.audio[0].transitions.single().start, 1e-6)
        assertEquals(2.8, fx.seq.video[0].transitions.single().start, 1e-6)
        assertEquals(listOf(restoreWarning), said())
    }

    @Test fun successfulApplyWithoutTheRequestedCutIsReported() {
        magnetic(::withTransitions)
        movesDropTransitions()
        desk.answer("sequence.applyVideoTransition") { _, _ -> JSONObject() }
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertTrue(fx.seq.video[0].transitions.isEmpty())
        assertEquals(3.0, fx.seq.audio[0].transitions.single().start, 1e-6)
        assertEquals(listOf(restoreWarning), said())
    }

    @Test fun missingVideoAndRejectedSoundPlacementGiveOneWarning() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.engine.refuse("sequence.applyVideoTransition", "no footage")
        fx.engine.refuse("sequence.setTransition", "bad alignment")
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(listOf(restoreWarning), said())
        assertTrue(fx.seq.video[0].transitions.isEmpty())
        assertEquals(2.8, fx.seq.audio[0].transitions.single().start, 1e-6)
    }

    private fun adjustedSound(field: String, delta: Long, warn: Boolean) {
        magnetic(::withTransitions)
        movesDropTransitions()
        desk.answer("sequence.setTransition") { p, c ->
            val x = track(c, "audio", 0).getJSONArray("transitions").getJSONObject(0)
            assertEquals(p.getLong("transition"), x.getLong("id"))
            val result = p.getLong(field) + delta
            x.put("start", p.getLong("start") / ticks)
            x.put(field, result / ticks)
            JSONObject().put(field, result)
        }
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        val a = fx.seq.audio[0].transitions.single()
        assertEquals(3.0 + (if (field == "start") delta / ticks else 0.0), a.start, 1e-6)
        assertEquals(0.4 + (if (field == "duration") delta / ticks else 0.0), a.duration, 1e-6)
        assertEquals(if (warn) listOf(restoreWarning) else emptyList<String>(), said())
    }

    private val ticks = se.gendut.klipp.engine.TICKS_PER_SECOND.toDouble()
    private val halfFrame = Math.round(frame * ticks / 2)
    @Test fun halfFramePlacementRoundingIsAccepted() = adjustedSound("start", -halfFrame, false)
    @Test fun shiftedStartBeyondRoundingIsReported() = adjustedSound("start", -halfFrame - 1, true)
    @Test fun shortenedDurationBeyondRoundingIsReported() = adjustedSound("duration", -halfFrame - 1, true)
    @Test fun exactDurationIsAccepted() = adjustedSound("duration", 0, false)

    @Test fun reverseDirectionAndSelectionFollowTheRecreatedCut() {
        magnetic { c ->
            withTransitions(c)
            track(c, "video", 0).getJSONArray("transitions").getJSONObject(0).put("reverse", true)
        }
        fx.state.selectedTransition = 900L
        movesDropTransitions()
        fx.run { magnetic("Delete") { it.delete(setOf(100)) } }
        val x = fx.seq.video[0].transitions.single()
        assertTrue(x.reverse)
        assertTrue(x.id != 900L)
        assertEquals(x.id, fx.state.selectedTransition)
        assertEquals(emptyList<String>(), said())
    }

    @Test fun existingCutAndOneSidedFadesAreNotReapplied() {
        magnetic { c ->
            withTransitions(c)
            track(c, "video", 0).getJSONArray("transitions")
                .put(transition(902, "cross_dissolve", 0, 101, 2.0, 0.4).put("from", JSONObject.NULL))
                .put(transition(903, "cross_dissolve", 102, 0, 6.6, 0.4).put("to", JSONObject.NULL))
        }
        fx.oneStep { magnetic("Delete") { it.delete(setOf(100)) } }
        assertEquals(setOf(900L, 902L, 903L), fx.seq.video[0].transitions.map { it.id }.toSet())
        assertEquals(901L, fx.seq.audio[0].transitions.single().id)
        for (kind in listOf("Video", "Audio")) assertTrue(fx.engine.calls("sequence.apply${kind}Transition").isEmpty())
        assertEquals(emptyList<String>(), said())
    }

    @Test fun transitionsOfClipsThatPartAreNotPutBack() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.run { magnetic("Move") { it.move(102, 0f, 0) } }
        assertEquals(listOf(102L, 100L, 101L), fx.seq.video[0].clips.sortedBy { it.start }.map { it.id })
        assertTrue(fx.seq.video[0].transitions.isEmpty() && fx.seq.audio[0].transitions.isEmpty())
        assertEquals("no word about it", emptyList<String>(), said())
    }

    private fun carried(m: MagTimeline) = m.move(101, 0f, 0)!!.copy(
        carry = listOf(CarriedTransition(101, 102, "cross_dissolve", false, 0.4f, -0.2f, false)), dragged = setOf(101))

    @Test fun aSelectedTransitionGoesWithItsClip() {
        magnetic(::withTransitions)
        movesDropTransitions()
        fx.run { magnetic("Move", ::carried) }
        assertEquals(listOf(101L, 100L, 102L), fx.seq.video[0].clips.sortedBy { it.start }.map { it.id })
        val x = fx.seq.video[0].transitions.single()
        assertEquals("onto its new cut", 101L to 100L, x.from to x.to)
        assertEquals(2.8, x.start, 1e-4)
        assertEquals("still selected", setOf(x.id), fx.state.multiTransitions)
        fx.run { undo(); clearRedo() }
        said()
        fx.engine.refuse("sequence.applyVideoTransition", "too little footage")
        fx.run { magnetic("Move", ::carried) }
        assertEquals(listOf(Str.t(R.string.magnetic_transition_not_carried)), said())
        assertTrue(fx.state.multiTransitions.isEmpty())
    }

    @Test fun aLiftedClipGetsANewTrackWhenItsIsTaken() {
        magnetic { connected(it, 120, 0.52, 1.0) }
        fx.oneStep { magnetic("Lift") { it.liftFromStoryline(100) } }
        assertEquals(3, fx.seq.video.size)
        assertEquals(listOf(100L), fx.seq.video[2].clips.map { it.id })
        assertEquals(listOf(110L), fx.seq.audio[1].clips.map { it.id })
        assertEquals("a gap where it was", listOf(span(2.0, 3.0)), video())
        assertEquals(0.52, fx.clip(120).start, 1e-6)
    }

    @Test fun trimmedEdgesRipple() {
        magnetic { connected(it, 120, 2.52, 1.0) }
        fx.oneStep { magnetic("Trim") { it.trim(100, false, -1f) } }
        assertEquals(listOf(span(0.0, 1.0), span(1.0, 3.0)), video())
        assertEquals(1.52, fx.clip(120).start, 1e-6)
        assertEquals(1f, fx.caption(401).start, 1e-3f)
        fx.oneStep { magnetic("Trim") { it.trim(100, false, 2f) } }
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 3.0)), video())
        fx.oneStep { magnetic("Trim") { it.trim(101, true, 1f) } }
        assertEquals(listOf(span(0.0, 3.0), span(3.0, 2.0)), video())
        assertEquals("a second later into its file", 2.0, fx.clip(101).sourceIn, 1e-6)
    }

    @Test fun aPlanStoppedHalfwayLeavesNothing() {
        magnetic()
        for ((command, plan) in listOf<Pair<String, (MagTimeline) -> MPlan?>>(
            "edit.clear" to { m -> m.delete(setOf(100)) }, "timeline.move" to { m -> m.delete(setOf(100)) },
            "captions.delete" to { m -> m.delete(setOf(100)) }, "timeline.trim" to { m -> m.trim(100, false, -1f) },
            "sequence.addTracks" to { m -> m.liftFromStoryline(100)!!.copy(videoLanes = 5) },
        )) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command") { magnetic("Edit", plan) }
            fx.engine.accept()
        }
        fx.engine.refuse("timeline.move", "Track V1 is locked")
        fx.refused(Str.t(R.string.projectcontroller_track_locked)) { magnetic("Edit") { it.delete(setOf(100)) } }
        fx.engine.accept()
        val steps = fx.steps
        fx.run { magnetic("Nothing") { null } }
        assertEquals("no plan, no step", steps, fx.steps)
        fx.refused(Str.t(R.string.projectcontroller_edit_failed)) { magnetic("Edit") { m -> m.delete(setOf(100))!!.copy(pieces = listOf(MPiece(-1, 777, 1f))) } }
    }

    @Test fun whatAnEditPinnedGoesWithItsStep() {
        magnetic { connected(it, 120, 0.52, 1.0) }
        val before = MagSide()
        val after = MagSide(disconnected = setOf(120))
        fx.state.magSide = after
        fx.run { magnetic("Delete", before to after) { it.delete(setOf(101)) } }
        assertEquals(setOf(120L), fx.state.magSide.disconnected)
        fx.state.magSide = MagSide(disconnected = setOf(120, 5))
        fx.engine.refuse("timeline.trim", "no")
        fx.run { magnetic("Trim", MagSide(setOf(5)) to MagSide(setOf(5, 120))) { it.trim(100, false, -1f) } }
        assertEquals("the edit didn't happen: only its own pin goes", setOf(5L), fx.state.magSide.disconnected)
    }

    // ---------------------------------------------------------------- freeze frames

    @Test fun aFreezeFrameIsAPieceOfItsClip() {
        desk.openFilm()
        val split = HashMap<Long, List<Long>>()
        fx.controller.onSplit = { old, new -> split.merge(old, new) { a, b -> a + b } }
        fx.run { freezeFrame(100, 1f, 2f) }
        assertEquals(listOf(span(0.0, 1.0), span(1.0, 2.0), span(3.0, 1.0), span(4.0, 3.0)), video())
        val held = fx.seq.video[0].clips.single { it.hold != null }
        assertEquals(2.0, held.hold!!, 1e-6)
        assertTrue("it has the clip's look", held.id in split.getValue(100))
        assertEquals(1, fx.steps)
        fx.run { undo(); clearRedo() }
        fx.engine.refuse("clip.insertFrameHoldSegment", "outside the clip")
        fx.refused(Str.t(R.string.projectcontroller_freeze_failed, "outside the clip")) { freezeFrame(100, 9f, 2f) }
    }

    @Test fun connectedClipsAreNotCutByAFreezeFrame() {
        magnetic { connected(it, 120, 0.52, 1.0); connected(it, 121, 2.52, 1.0) }
        fx.oneStep { freezeFrame(100, 1f, 2f) }
        assertEquals(listOf(span(0.0, 1.0), span(1.0, 2.0), span(3.0, 1.0), span(4.0, 3.0)), video())
        assertEquals("whole, where it hung", listOf(span(0.52, 1.0), span(4.52, 1.0)), video(1))
        assertEquals(setOf(120L, 121L), fx.seq.video[1].clips.map { it.id }.toSet())
        assertEquals(4f, fx.caption(401).start, 1e-3f)
        assertEquals(0f, fx.caption(400).start, 1e-3f)
        fx.run { undo(); clearRedo() }
        fx.engine.refuse("edit.clear", "no")
        fx.refused("no") { freezeFrame(100, 1f, 2f) }
        fx.engine.accept()
        fx.engine.refuse("captions.setTimes", "no caption")
        fx.refused("no caption") { freezeFrame(100, 1f, 2f) }
    }

    // ---------------------------------------------------------------- speed

    @Test fun captionsFollowAnotherSpeed() {
        desk.openFilm()
        fx.oneStep { setSpeed(100, 200.0) }
        assertEquals(listOf(span(0.0, 1.0), span(1.0, 3.0)), video())
        assertEquals(1f, fx.caption(401).start, 1e-3f)
        fx.oneStep { fitLength(100, 4.0) }
        assertEquals(listOf(span(0.0, 4.0), span(4.0, 3.0)), video())
        assertEquals(0.5, fx.clip(100).speed, 1e-6)
        assertEquals("the sound with it", 0.5, fx.clip(110).speed, 1e-6)
        assertEquals(4f, fx.caption(401).start, 1e-3f)
        fx.refused(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())) { fitLength(100, 0.0) }
        fx.refused(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())) { fitLength(999, 1.0) }
        fx.engine.refuse("captions.setTimes", "no")
        fx.refused("no") { setSpeed(100, 100.0) }
    }

    @Test fun aReversedClipStaysReversed() {
        desk.openFilm()
        fx.oneStep { setReverse(listOf(100, 999), true) }
        assertTrue(fx.clip(100).reverse)
        assertEquals(1.0, fx.clip(100).speed, 1e-9)
        fx.run { setSpeed(100, 50.0) }
        assertTrue(fx.clip(100).reverse)
        assertEquals(4.0, fx.clip(100).duration, 1e-6)
        fx.run { setReverse(listOf(100), false) }
        assertFalse(fx.clip(100).reverse)
        assertEquals("the speed is its own", 0.5, fx.clip(100).speed, 1e-9)
    }

    @Test fun connectedClipsFollowAnotherSpeed() {
        magnetic { connected(it, 120, 2.52, 1.0) }
        fx.oneStep { setSpeed(100, 50.0) }
        assertEquals(listOf(span(0.0, 4.0), span(4.0, 3.0)), video())
        assertEquals(4.52, fx.clip(120).start, 1e-6)
        assertEquals(4f, fx.caption(401).start, 1e-3f)
        fx.engine.refuse("clip.speedDuration", "no")
        fx.refused("no") { setSpeed(100, 100.0) }
        fx.engine.accept()
        fx.engine.refuse("captions.setTimes", "no caption")
        fx.refused("no caption") { setSpeed(100, 100.0) }
    }

    private fun pieces(from: ClipSnap?, end: Double) = fx.seq.video[0].clips.filter { it.start < end - 1e-3 }.sortedBy { it.start }.also { assertEquals(100L, it.first().id); assertNull(from) }

    @Test fun aSpeedRampIsOneCompoundClip() {
        desk.openFilm()
        for (ramp in SpeedRamp.entries) {
            val split = ArrayList<Long>()
            fx.controller.onSplit = { old, new -> if (old == 100L) split += new }
            fx.state.selected = 100
            fx.oneStep { speedRamp(100, ramp) }
            val next = fx.clip(101).start
            val made = pieces(null, next)
            assertEquals(ramp.label, SpeedRamp.plan(ramp, 0.0, 2.0, 1.0).speeds, made.map { Math.round(it.speed * 100).toInt() })
            for ((a, b) in made.zipWithNext()) assertEquals("no gap", a.start + a.duration, b.start, 1e-3)
            assertEquals("the next clip follows", made.last().let { it.start + it.duration }, next, 1e-3)
            assertEquals("the whole source is played", 2.0, made.sumOf { it.duration * it.speed }, 1e-3)
            assertEquals("its caption too", next.toFloat(), fx.caption(401).start, frame.toFloat())
            assertEquals(1, made.map { it.group }.distinct().size)
            assertNotNull(made.first().group)
            assertTrue("each piece has the clip's look", split.containsAll(made.drop(1).map { it.id }))
            fx.run { undo(); clearRedo() }
        }
    }

    @Test fun aRampInACompoundClipStaysInIt() {
        desk.openFilm { clips(it, "video", 0).getJSONObject(0).put("group", 77) }
        fx.run { speedRamp(100, SpeedRamp.INTO_SLOW) }
        assertEquals(setOf<Long?>(77L), pieces(null, fx.clip(101).start).map { it.group }.toSet())
        assertEquals(0, fx.engine.calls("clip.group").size)
    }

    @Test fun aRampTheEngineRefusesLeavesTheClipWhole() {
        desk.openFilm()
        var n = 0
        fx.engine.refuse("clip.speedDuration", "in the way") { ++n == 3 }
        fx.refused("in the way") { speedRamp(100, SpeedRamp.SLOW_MID) }
        fx.engine.accept()
        n = 0
        fx.engine.refuse("timeline.razor", "no cut") { ++n == 2 }
        fx.refused("no cut") { speedRamp(100, SpeedRamp.FAST_MID) }
        fx.engine.accept()
        val before = fx.seq
        fx.run { speedRamp(999, SpeedRamp.SLOW_MID) }
        assertEquals("a clip that isn't there", before, fx.seq)
        assertEquals(0, fx.steps)
    }

    @Test fun connectedClipsFollowARamp() {
        magnetic { connected(it, 120, 2.52, 1.0) }
        fx.oneStep { speedRamp(100, SpeedRamp.FAST_MID) }
        val next = fx.clip(101).start
        assertTrue("shorter", next < 2.0)
        assertEquals(next + 0.52, fx.clip(120).start, frame)
        assertEquals(1.0, fx.clip(120).duration, 1e-6)
        assertEquals(next.toFloat(), fx.caption(401).start, frame.toFloat())
    }
}
