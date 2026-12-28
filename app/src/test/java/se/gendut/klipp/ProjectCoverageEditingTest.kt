package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.KfEase
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.PasteWhat
import se.gendut.klipp.engine.secToTicks

/**
 * ProjectController's edits on an open film: each is one undo step on the timeline and in the engine, and one the engine
 * refuses – also halfway – leaves the film as it was and says why.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class ProjectCoverageEditingTest {
    @get:Rule val film = ProjectCoverageFixture()

    private val V2 = ProjectCoverageFilm.V2
    private val V1 = ProjectCoverageFilm.V1
    private val A1 = ProjectCoverageFilm.A1
    private val locked get() = Str.t(R.string.projectcontroller_track_locked)

    @Before fun open() = film.openFilm()

    // ---------------------------------------------------------------- clips

    @Test fun aClipMovesWithItsSound() {
        film.oneStep { move(film.ui(101), 3f, V1, false) }
        assertEquals(3f, film.ui(101).start, 0f)
        assertEquals(3f, film.ui(111).start, 0f)
        film.oneStep { move(film.ui(100), 0f, V2, false) }
        assertEquals(V2, film.ui(100).track)
        assertEquals(A1, film.ui(110).track)
        assertEquals(emptyList<String>(), film.messages.toList())
    }

    @Test fun aRefusedMovePutsTheClipBackAndSavesNothing() {
        film.run { setTrackFlag(V1, "locked", true) }
        assertTrue(film.state.locked(V1))
        film.advance(5000)
        // (the save gave the engine the playhead shown, which the snapshot read before it doesn't have: read again, so
        // that the refused move is all that happens below)
        film.call { refresh() }
        film.advance(5000)
        val saves = film.engine.calls("file.save").size
        val back = film.state.putBack
        val revision = film.controller.revision
        film.refused(locked) { move(film.ui(101), 3f, V1, false) }
        assertEquals(back + 1, film.state.putBack)
        assertEquals("playback isn't rebuilt", revision, film.controller.revision)
        film.advance(5000)
        assertEquals(saves, film.engine.calls("file.save").size)
    }

    @Test fun aRippleTrimTakesTheCaptionsAlong() {
        film.oneStep { trim(film.ui(100), film.ui(100).copy(length = 1f), true) }
        assertEquals(1.0, film.clip(100).duration, 0.0)
        assertEquals(1.0, film.clip(101).start, 0.0)
        assertEquals(1.0, film.clip(111).start, 0.0)
        assertEquals("with the words after the clip", 1f, film.caption(401).start, 1e-4f)
        assertEquals(0f, film.caption(400).start, 0f)
    }

    @Test fun aRippleTrimWhoseCaptionsCantFollowIsTakenBack() {
        film.engine.refuse("captions.setTimes", "captions can't be moved")
        film.refused("captions can't be moved") { trim(film.ui(100), film.ui(100).copy(length = 1f), true) }
    }

    @Test fun aPlainTrimMovesOnlyThatEdge() {
        film.oneStep { trim(film.ui(101), film.ui(101).copy(srcIn = 2f, start = 3f, length = 2f), false) }
        assertEquals(listOf(3.0, 2.0, 2.0), film.clip(101).let { listOf(it.start, it.duration, it.sourceIn) })
        assertEquals(2f, film.caption(401).start, 0f)
    }

    @Test fun rollAndSlipKeepTheFilmsLength() {
        film.oneStep { roll(film.ui(100), film.ui(101), 0.4f) }
        assertEquals(2.4, film.clip(100).duration, 1e-9)
        assertEquals(listOf(2.4, 2.6, 1.4), film.clip(101).let { listOf(it.start, it.duration, it.sourceIn) }.map { Math.round(it * 1e6) / 1e6 })
        film.oneStep { slip(film.ui(100), 0.2f) }
        assertEquals(1.2, film.clip(100).sourceIn, 1e-9)
        assertEquals(0.0, film.clip(100).start, 0.0)
        assertEquals(5.0, film.seq.duration, 1e-9)
    }

    @Test fun aSplitTellsWhichClipThePiecesCameFrom() {
        val splits = ArrayList<Pair<Long, List<Long>>>()
        film.controller.onSplit = { old, fresh -> splits += old to fresh }
        film.run { split(100, 1f) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        val sound = film.seq.audio[0].clips.single { it.start == 1.0 }
        assertEquals(1.0, film.clip(100).duration, 0.0)
        assertEquals(2.0, tail.sourceIn, 0.0)
        assertTrue("$splits", 100L to listOf(tail.id, sound.id) in splits)

        splits.clear()
        film.refused("nothing to cut there") { split(100, 4f) }
        assertEquals(emptyList<Any>(), splits)
    }

    @Test fun aRazorThroughPictureAndSoundKeepsTheTailsLinked() {
        film.oneStep { razorTracks(1f, listOf(V1, A1)) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        val sound = film.seq.audio[0].clips.single { it.start == 1.0 }
        assertNotNull(tail.link)
        assertEquals(tail.link, sound.link)
        assertNotEquals(film.clip(100).link, tail.link)
        assertEquals(film.clip(100).link, film.clip(110).link)
        film.refused("nothing to cut there") { razorTracks(9f, listOf(V1, A1)) }
    }

    @Test fun aRippleDeleteBlockedBySyncLockLeavesTheGap() {
        film.engine.refuse("edit.rippleDelete", "a sync locked track is in the way")
        film.oneStep { remove(100, true) }
        assertFalse(film.has(100))
        assertEquals(2.0, film.clip(101).start, 0.0)
        assertEquals(listOf(Str.t(R.string.projectcontroller_gap_left_sync)), film.messages.toList())
        film.messages.clear()
        film.run { remove(101, true) }
        assertEquals("nothing after it: no gap to speak of", emptyList<String>(), film.messages.toList())
    }

    @Test fun clipsAndCaptionsAreDeletedTogetherOrNotAtAll() {
        film.engine.refuse("edit.rippleDelete", "track V1 is locked")
        film.refused(locked) { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        film.engine.accept()
        film.oneStep { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        assertEquals(0.0, film.clip(101).start, 0.0)
        assertEquals(listOf(401L), film.state.captions.map { it.id })
    }

    @Test fun clipsAndCaptionsMoveTogetherOrNotAtAll() {
        fun group() = listOf(Triple(film.ui(101), 3f, V1), Triple(film.ui(111), 3f, A1))
        film.engine.refuse("captions.move", "captions overlap")
        film.refused("captions overlap") { moveGroup(group(), false, listOf(401), 1f) }
        film.engine.accept()
        film.oneStep { moveGroup(group(), false, listOf(401), 1f) }
        assertEquals(listOf(3f, 3f, 3f), listOf(film.ui(101).start, film.ui(111).start, film.caption(401).start))
    }

    @Test fun speedMovesWhatFollowsAndStaysWithinItsLimits() {
        film.oneStep { setSpeed(100, 200.0) }
        assertEquals(1.0, film.clip(100).duration, 1e-9)
        assertEquals(2.0, film.clip(110).speed, 0.0)
        assertEquals(1.0, film.clip(101).start, 1e-9)
        assertEquals(1f, film.caption(401).start, 1e-4f)
        film.oneStep { fitLength(100, 4.0) }
        assertEquals(0.5, film.clip(100).speed, 1e-9)
        assertEquals(4.0, film.clip(101).start, 1e-6)
        film.refused(Str.t(R.string.speed_range, SpeedFit.MIN.toInt(), SpeedFit.MAX.toInt())) { fitLength(100, 1000.0) }
    }

    @Test fun reverseKeepsTheSpeedAndSpeedKeepsReverse() {
        film.run { setSpeed(100, 50.0) }
        film.oneStep { setReverse(listOf(100), true) }
        assertEquals(0.5, film.clip(100).speed, 0.0)
        film.oneStep { setSpeed(100, 100.0) }
        assertTrue(film.clip(100).reverse)
        assertEquals(2.0, film.clip(100).duration, 1e-9)
    }

    @Test fun groupsLabelsAndSwitchedOffClips() {
        film.oneStep { setGrouped(listOf(100, 101), true) }
        assertNotNull(film.ui(100).group)
        assertEquals("the sound with it", setOf(film.ui(100).group), film.state.clips.map { it.group }.toSet())
        film.oneStep { setGrouped(listOf(100, 101), false) }
        assertNull(film.ui(101).group)
        film.oneStep { toggleEnabled(listOf(100)) }
        assertFalse(film.ui(100).enabled)
        assertTrue("exactly the one named", film.ui(110).enabled)
        film.oneStep { setLabel(listOf(100), ClipLabel.RED) }
        assertEquals(ClipLabel.RED, film.ui(100).label)
    }

    @Test fun aSyncThatWouldCutAClipIsTakenBack() {
        val e = film.engine
        // (the clear is the sync's one undo step: within an edit of its own it would be recorded twice)
        e.answer("clip.synchronize") { e.execute("edit.clear", """{"clips":[111]}"""); JSONObject().put("moved", 1) }
        film.refused(Str.t(R.string.projectcontroller_sync_would_cover, "Forest")) { syncByAudio(listOf(110, 111)) }
        e.answer("clip.synchronize") { JSONObject().put("unreliable", JSONArray().put("Beach")) }
        film.refused(Str.t(R.string.projectcontroller_sync_unsure, "”Beach”")) { syncByAudio(listOf(110, 111)) }
        e.answer("clip.synchronize") { JSONObject().put("moved", 1) }
        film.refused(Str.p(R.plurals.projectcontroller_synced, 1, 1)) { syncByAudio(listOf(110, 111)) }
    }

    // ---------------------------------------------------------------- copy and paste

    @Test fun aPasteTellsWhichClipEachCopyIsOf() {
        var pasted = emptyMap<Long, Long>()
        film.controller.onPasted = { pasted = it }
        film.run { copyClips(listOf(100)) }
        assertEquals("its sound with it", 2, film.state.clipboard?.count)
        assertEquals(listOf(Str.p(R.plurals.clipboard_copied, 1, 1)), film.messages.toList())
        film.oneStep { pasteClips(6.0, false) }
        assertEquals(setOf(100L, 110L), pasted.values.toSet())
        val copy = film.clip(pasted.entries.single { it.value == 100L }.key)
        assertEquals(listOf(6.0, 2.0, 1.0), listOf(copy.start, copy.duration, copy.sourceIn))

        film.oneStep { pasteClips(2.0, true) }
        assertEquals("what follows is pushed later", 4.0, film.clip(101).start, 0.0)
    }

    @Test fun aRefusedPasteAndAForeignTrackChangeNothing() {
        film.run { copyClips(listOf(100)) }
        film.engine.refuse("edit.paste", "track V1 is locked")
        film.refused(locked) { pasteClips(6.0, false) }
        film.write("other")
        film.run { openProject("other") }
        assertNull("what was copied belongs to the project left", film.state.clipboard)
        film.engine.accept()
        val before = film.seq
        film.run { pasteClips(6.0, false) }
        assertEquals(before, film.seq)
    }

    @Test fun attributesArePastedOrRefusedWhole() {
        var grade: Pair<Long?, List<Long>>? = null
        film.controller.onAttributes = { from, to, _, _ -> grade = from to to }
        film.run { setProps(100, scale = 150f, opacity = 40f) }
        film.run { copyClips(listOf(100)) }
        film.engine.refuse("edit.pasteAttributes", "not here")
        film.refused("not here") { pasteAttributes(listOf(101), PasteWhat(motion = true, color = true)) }
        assertNull("nor the grade's part", grade)
        film.engine.accept()
        film.oneStep { pasteAttributes(listOf(101), PasteWhat(motion = true, color = true)) }
        assertEquals(150.0, film.clip(101).scale, 0.0)
        assertEquals("not asked for", 100.0, film.clip(101).opacity, 0.0)
        assertEquals(100L to listOf(101L), grade)
    }

    // ---------------------------------------------------------------- tracks, markers, media

    @Test fun onlyAnEmptyTrackIsDeleted() {
        film.oneStep { addTrack(TrackKind.VIDEO) }
        assertEquals(listOf("V3", "V2", "V1", "A1", "A2"), film.state.tracks.map { it.name })
        assertEquals("the clips follow their row", 2, film.ui(100).track)
        film.oneStep { deleteTrack(0) }
        assertEquals(listOf("V2", "V1", "A1", "A2"), film.state.tracks.map { it.name })
        film.run { deleteTrack(V1) }
        assertEquals(1, film.engine.calls("sequence.deleteTracks").size)
        assertEquals(2, film.seq.video.size)
    }

    @Test fun markersAreFoundByTheFrame() {
        film.oneStep { addMarker(1f) }
        film.oneStep { addMarker(2f) }
        film.run { removeMarker(1.5f) }
        assertEquals(listOf(1f, 2f), film.state.markers)
        film.oneStep { removeMarker(1.01f) }
        assertEquals(listOf(2f), film.state.markers)
        film.oneStep { clearMarkers() }
        assertEquals(emptyList<Float>(), film.state.markers)
    }

    @Test fun aBinGoesWithItsMediaAndTheirClipsAsOneStep() {
        film.run { newBin("Dag 1", null) }
        val bin = film.controller.snapshot.bins.single().id
        film.run { moveToBin(listOf(1), bin) }
        film.run { renameBin(bin, "Dag 2") }
        film.run { renameMedia(1, "strand.mp4") }
        assertEquals("Dag 2", film.controller.snapshot.bins.single().name)
        assertEquals("strand.mp4", film.controller.snapshot.media.first { it.id == 1L }.name)
        assertEquals(listOf(1L), film.controller.mediaInBin(bin))
        assertEquals(2, film.controller.usage(1))

        val had = film.steps
        film.run { deleteMedia(emptyList(), listOf(bin)) }
        assertEquals(had + 1, film.steps)
        assertEquals(listOf(2L), film.controller.snapshot.media.map { it.id })
        assertEquals(listOf(101L, 111L), film.state.clips.map { it.id }.sorted())
        film.run { undo() }
        assertEquals(2, film.controller.usage(1))
        assertEquals(listOf(1L), film.controller.mediaInBin(bin))
    }

    @Test fun theMarkedPartOfASourceGoesIn() {
        film.call { setMarks(2, 1.0, 1.96) }
        film.oneStep { appendToTimeline(listOf(2)) }
        val added = film.seq.video[0].clips.last()
        assertEquals(listOf(5.0, 1.0, 1.0), listOf(added.start, added.duration, added.sourceIn).map { Math.round(it * 1e6) / 1e6 })
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_clips_added, 1, 1)), film.messages.toList())
        assertEquals("the playhead on what was added", 5f, film.state.playhead, 1e-4f)

        film.oneStep { editFromSource(2, 2.0, false) }
        assertEquals(3.0, film.clip(101).start, 1e-6)
        var done = false
        film.engine.refuse("source.overwrite", "the track is full")
        film.refused("the track is full") { editFromSource(2, 0.0, true) { done = true } }
        assertFalse(done)
    }

    @Test fun projectSettingsSayWhatTheEngineTook() {
        film.engine.refuse("sequence.settings", "bad size")
        film.refused(Str.t(R.string.projectcontroller_change_failed, "bad size")) { setSequenceSettings(1920, 1080, 50.0, null) }
        assertEquals(25.0, projectFps, 0.0)
        film.engine.accept()
        film.messages.clear()
        film.run { setSequenceSettings(1920, 1080, 50.0, 44_100) }
        assertEquals(listOf(1920, 1080, 44_100), listOf(film.seq.width, film.seq.height, film.seq.sampleRate))
        assertEquals(50.0, projectFps, 0.0)
        assertEquals(listOf(Str.t(R.string.projectcontroller_sequence_now, 1920, 1080, "50")), film.messages.toList())
    }

    // ---------------------------------------------------------------- properties and keyframes

    @Test fun oneGestureIsOneStepAndNoChangeIsNone() {
        film.oneStep { setProps(100, x = 100f, y = 200f, scale = 150f) }
        assertEquals(listOf(100.0, 200.0, 150.0), film.clip(100).let { listOf(it.x, it.y, it.scale) })
        val had = film.steps
        film.run { setProps(100, x = 100f, y = 200f, scale = 150f) }
        assertEquals(had, film.steps)
        film.oneStep { resetMotion(100) }
        assertEquals(listOf(640.0, 360.0, 100.0), film.clip(100).let { listOf(it.x, it.y, it.scale) })
    }

    @Test fun aLevelWriteAlwaysAnswers() {
        val answers = ArrayList<Long>()
        film.run { setLevel(110, -6f) { answers += it } }
        assertEquals(-6f, film.state.clipLevels.getValue(110).db, 0f)
        assertEquals(listOf(film.controller.snapshot.editSerial), answers)
        film.engine.refuse("effects.setParam", "track A1 is locked")
        film.refused(locked) { setLevel(110, -9f) { answers += it } }
        film.run { setLevel(999, -9f) { answers += it } }
        assertEquals("refused, and a clip that is gone", listOf(-1L, -1L), answers.drop(1))
    }

    @Test fun keyframesAreSetMovedEasedAndRemoved() {
        fun keys() = film.clip(100).kf[KfKeys.SCALE].orEmpty()
        film.oneStep { toggleAnimation(100, KfKeys.SCALE, 0f) }
        film.state.playhead = 1f
        film.oneStep { setProps(100, scale = 200f) }
        assertEquals(listOf(0.0 to 100.0, 1.0 to 200.0), keys().map { it.t to it.v.single() })
        assertEquals("in between", 150f, film.run { state.playhead = 0.5f }.let { film.controller.props(100)!!.scale }, 0.01f)

        val (first, second) = keys().map { it.mt }
        film.oneStep { editKeyframes(100, KfKeys.SCALE, listOf(KfEdit(first, listOf(50.0)), KfEdit(second, listOf(300.0), 1.6f))) }
        assertEquals(listOf(50.0, 300.0), keys().map { it.v.single() })
        assertEquals(1.6, keys().last().t, 1e-6)
        film.oneStep { setEase(100, KfKeys.SCALE, first, KfEase.EASY) }
        assertEquals("Bezier", keys().first().interp)

        film.oneStep { toggleKeyframe(100, KfKeys.SCALE, 1.6f) }
        assertEquals(listOf(first), keys().map { it.mt })
        film.refused("there is no keyframe there") { deleteKeyframe(100, KfKeys.SCALE, secToTicks(9.0)) }
        film.oneStep { toggleAnimation(100, KfKeys.SCALE, 0f) }
        assertEquals(emptyList<Any>(), keys())
        assertEquals("the value at the playhead stays", 50.0, film.clip(100).scale, 0.0)
    }

    @Test fun aZoomChosenAgainDoesntAddUp() {
        fun scales() = film.clip(100).kf[KfKeys.SCALE].orEmpty().map { Math.round(it.v.single() * 1000) / 1000.0 }
        film.oneStep { applyZoomPreset(100, true) }
        assertEquals(listOf(100.0, 115.0), scales())
        assertEquals("on the clip's last frame", 1.96, film.clip(100).kf.getValue(KfKeys.SCALE).last().t, 1e-6)
        film.oneStep { applyZoomPreset(100, false) }
        film.run { applyZoomPreset(100, false) }
        assertEquals(listOf(115.0, 100.0), scales())
    }

    @Test fun trackVolumeAndItsAutomation() {
        film.oneStep { setAudioTrack(0, volumeDb = -3.0, muted = true) }
        assertEquals(-3.0, film.seq.audio[0].volumeDb, 0.0)
        assertTrue(film.state.trackStates[A1].muted)
        film.oneStep { toggleTrackKeyframe(0, 1.0, -5.0) }
        film.oneStep { setTrackKeyframe(0, 2.0, 40.0) }
        assertEquals("kept to the fader's range", listOf(1f to -5f, 2f to 12f), film.state.trackVolKf[0])
        film.oneStep { toggleTrackKeyframe(0, 1.01, -5.0) }
        assertEquals(listOf(2f to 12f), film.state.trackVolKf[0])
        film.oneStep { clearTrackKeyframes(0) }
        assertEquals(emptyList<Any>(), film.state.trackVolKf[0])
    }

    @Test fun soundEffectsOnAClipAndOnItsTrack() {
        val answers = ArrayList<Long>()
        film.oneStep { addAudioFx(110, "delay") }
        film.oneStep { setAudioFxParams(110, 0, mapOf("delay" to 0.5, "mix" to 30.0)) { answers += it } }
        assertEquals(mapOf("delay" to 0.5, "mix" to 30.0), film.clip(110).afx.single().params)
        film.oneStep { toggleAudioFx(110, 0) }
        assertFalse(film.clip(110).afx.single().on)
        film.oneStep { removeAudioFx(110, 0) }
        assertEquals(emptyList<Any>(), film.clip(110).afx)

        film.oneStep { addTrackFx(0, "hard_limiter") }
        film.oneStep { setTrackFxParams(0, 0, mapOf("boost" to 3.0)) { answers += it } }
        film.oneStep { toggleTrackFx(0, 0) }
        assertEquals(3.0, film.state.trackStates[A1].afx.single().params.getValue("boost"), 0.0)
        assertFalse(film.state.trackStates[A1].afx.single().on)
        film.run { setTrackFxParams(0, 5, mapOf("boost" to 3.0)) { answers += it } }
        assertEquals(3, answers.size)
        assertTrue(answers[0] > 0 && answers[1] > answers[0])
        assertEquals("no such effect", -1L, answers[2])
    }

    // ---------------------------------------------------------------- transitions

    @Test fun aTransitionKeepsItsPlaceWhenItsTypeChanges() {
        val added = ArrayList<Long>()
        film.oneStep { addCutTransition(101, "cross_dissolve", 0.8f) { added += it } }
        val x = film.state.transitions.single()
        assertEquals(listOf<Any?>(100L, 101L, added.single()), listOf(x.from, x.to, x.id))
        assertEquals(2f, x.cut, 0f)
        val had = film.steps
        film.run { addCutTransition(101, "push", 0.8f) { added += it } }
        assertEquals("the one there is picked instead", listOf(x.id, x.id), added)
        assertEquals(had, film.steps)

        film.oneStep { setTransitionType(x.id, "push", true) }
        film.state.transitions.single().let { n ->
            assertEquals(listOf<Any>("push", true), listOf(n.effect, n.reverse))
            assertEquals(x.start, n.start, 0f)
            assertEquals(x.end, n.end, 0f)
        }
    }

    @Test fun aTransitionTypeThatFailsLeavesTheOldOne() {
        film.run { addCutTransition(101, "cross_dissolve", 0.8f) }
        film.engine.refuse("sequence.applyVideoTransition", "unknown effect") { it.getString("effect") == "wipe" }
        film.run { setTransitionType(film.state.transitions.single().id, "wipe", false) }
        assertEquals("cross_dissolve", film.state.transitions.single().effect)
        assertEquals(listOf(Str.t(R.string.projectcontroller_transition_change_failed)), film.messages.toList())
    }

    @Test fun fadesAreSetResizedAndRemoved() {
        film.oneStep { setTransition(100, true, 0.4f) }
        val fade = film.state.transitions.single()
        assertEquals(listOf<Any?>(null, 100L), listOf(fade.from, fade.to))
        film.oneStep { resizeTransition(fade.id, 0.8f) }
        assertEquals(0.8f, film.controller.props(100)!!.fadeIn!!, 1e-4f)
        film.oneStep { setTransition(100, true, null) }
        assertEquals(emptyList<Any>(), film.state.transitions)

        film.run { addCutTransition(101, "cross_dissolve", 0.8f) }
        film.oneStep { setFade(101, true, 0.4f) }
        assertNull("from nothing, though a clip touches the edge", film.state.transitions.single().from)
        film.oneStep { removeTransition(film.state.transitions.single().id) }
        film.engine.refuse("klipp.fadeAtCut", "the clip is too short")
        film.refused(Str.t(R.string.projectcontroller_fade_failed, "the clip is too short")) { setTransition(100, true, 0.4f) }
    }

    @Test fun aMoveOnOneEdgeStaysOneSidedAndKeepsItsLookWithItsLength() {
        // clips 100 and 101 meet: each its own fade at the cut
        film.oneStep { setFade(100, false, 0.4f) }
        film.oneStep { setFade(101, true, 0.4f) }
        fun out() = film.state.transitions.single { it.from == 100L }
        fun into() = film.state.transitions.single { it.to == 101L }
        film.oneStep { setTransitionType(out().id, "push", true) }
        film.oneStep { setTransitionType(into().id, "whip", false) }
        assertEquals(listOf<Any?>("push", true, null, 1), out().let { listOf(it.effect, it.reverse, it.to, it.anchor) })
        assertEquals(listOf<Any?>("whip", false, null, -1), into().let { listOf(it.effect, it.reverse, it.from, it.anchor) })
        // the handle sets the length only
        film.oneStep { setFade(100, false, 0.8f) }
        assertEquals(listOf<Any?>("push", true, null), out().let { listOf(it.effect, it.reverse, it.to) })
        assertEquals(0.8f, out().let { it.end - it.start }, 1e-4f)
        assertEquals("the other edge is untouched", "whip", into().effect)
        assertEquals(2, film.state.transitions.size)
    }

    // ---------------------------------------------------------------- titles and captions

    @Test fun aTitleIsPlacedOnTopAndTypedAsOneStep() {
        var id = 0L
        var selected: Long? = null
        film.oneStep { addTitle("Slut", 1f, "", 2.0) { id = it; selected = film.state.selected } }
        assertTrue("a title was made", id > 0)
        assertEquals("selected as it is added", id, selected)
        assertNull("oneStep's undo took the title, and its selection with it", film.state.selected)
        assertEquals(listOf<Any>(V2, 1f, 2f, ClipKind.TITLE), film.ui(id).let { listOf(it.track, it.start, it.length, it.kind) })

        val had = film.steps
        val typing = Any()
        film.run { setTitle(id, text = "The", session = typing) }
        film.run { setTitle(id, text = "The end\nof it", session = typing) }
        assertEquals("one step for the typing", had + 1, film.steps)
        assertEquals("The end", film.ui(id).name)
        assertEquals("The end\nof it", film.controller.props(id)!!.title)
        film.run { undo() }
        assertEquals("Slut", film.controller.props(id)!!.title)
        film.run { setTitle(id, color = 0xFF0000) }
        assertEquals(0xFF0000, film.controller.props(id)!!.textColor)

        film.run { addTitle("Till", 1f, "", 2.0) }
        assertEquals("the top track is taken there: a new one", 3, film.seq.video.size)
        assertEquals("Till", film.seq.video[2].clips.single().text?.text)
    }

    @Test fun aCaptionTypedInOneSessionIsOneStep() {
        val had = film.steps
        val typing = Any()
        film.run { setCaptionText(400, "H", typing) }
        film.run { setCaptionText(400, "Hej", typing) }
        assertEquals(had + 1, film.steps)
        film.run { setCaptionText(400, "Hej då", Any()) }
        assertEquals("another session", had + 2, film.steps)
        film.run { undo(); undo() }
        assertEquals("Hello there friend", film.caption(400).text)
    }

    @Test fun aWrittenLineAndItsNewTrackComeTogetherOrNotAtAll() {
        var saved: Pair<Long?, Long?>? = null
        film.engine.refuse("captions.add", "a caption already covers that time")
        film.refused(Str.t(R.string.projectcontroller_caption_exists)) { saveWrittenCaption(CaptionSlot(4f, 1f, null), "Ny rad", null, "Svenska") { c, t -> saved = c to t } }
        assertEquals(null to null, saved)
        film.engine.accept()
        film.oneStep { saveWrittenCaption(CaptionSlot(4f, 1f, null), "Ny rad", null, "Svenska") { c, t -> saved = c to t } }
        val line = film.caption(saved!!.first!!)
        assertEquals(listOf<Any>("Ny rad", 4f, 5f, saved!!.second!!), listOf(line.text, line.start, line.end, line.track))
        assertEquals(listOf("Captions", "Svenska"), film.controller.captionTracks.map { it.name })
        film.refused(Str.t(R.string.capfind_changed)) { saveWrittenCaption(CaptionSlot(4f, 1f, null), "Ny rad", 999, "") { _, _ -> } }
    }

    @Test fun cursorSplitCannotFollowAnIdenticalLineIntoAnotherProject() {
        film.write("other", "Annat")
        val original = film.caption(400)
        var right: Long? = -1L
        film.run {
            openProject("other")
            splitAtCaptionCaret(original, 1) { right = it }
        }
        assertEquals("Annat", film.controller.currentName)
        assertEquals(null, right)
        assertEquals(original, film.caption(400))
    }

    @Test fun cursorSplitIsOneExactAndReversibleEdit() {
        film.run { setCaptionText(400, "Hej hej igen") }
        val original = film.caption(400)
        var right: Long? = -1L
        film.engine.refuse("captions.setText", "no")
        film.refused("no") { splitAtCaptionCaret(original, 1) { right = it } }
        assertEquals(null, right)
        assertEquals(original, film.caption(400))
        film.engine.accept()
        film.oneStep { splitAtCaptionCaret(original, 1) { right = it } }
        assertEquals("Hej", film.caption(400).text)
        assertEquals("hej igen", film.caption(right!!).text)
        film.run { undo() }
        assertEquals(original, film.caption(400))
    }

    @Test fun aCaptionIsSplitWithItsWordsOrNotAtAll() {
        film.engine.refuse("captions.setText", "no")
        film.refused("no") { splitCaption(400, 0.48f) }
        film.engine.accept()
        film.oneStep { splitCaption(400, 0.48f) }
        val parts = film.state.captions.filter { it.start < 1f }
        assertEquals(2, parts.size)
        assertEquals("Hello there friend", parts.joinToString(" ") { it.text.trim() })
        assertEquals(parts[0].end, parts[1].start, 1e-4f)

        film.oneStep { mergeCaptions(parts[0].id, parts[1].id) }
        assertEquals(1f, film.caption(400).end, 1e-4f)
        film.run { setCaptionText(401, "Ord") }
        film.refused(Str.t(R.string.capgesture_split_word)) { splitCaption(401, 2.48f) }
    }

    @Test fun replacedTextsAreCheckedAgainstTheFilmFirst() {
        var changed: Boolean? = null
        val good = CaptionTextEdit(400, "Hello there friend", "Hi")
        film.refused(Str.t(R.string.capfind_changed)) { replaceCaptionTexts(listOf(good, CaptionTextEdit(401, "An older text", "x"))) { changed = it } }
        assertEquals(false, changed)
        film.oneStep { replaceCaptionTexts(listOf(good, CaptionTextEdit(401, "Second line", "Two"))) { changed = it } }
        assertEquals(true, changed)
        assertEquals(listOf("Hi", "Two"), film.state.captions.map { it.text })
    }

    @Test fun captionsMoveTrimAndAreCopiedInTheirGap() {
        film.oneStep { moveCaption(401, 0.4f) }
        assertEquals(2.4f, film.caption(401).start, 1e-4f)
        film.oneStep { trimCaption(400, false, 0.2f) }
        assertEquals(1.2f, film.caption(400).end, 1e-4f)
        film.refused("captions overlap") { moveCaption(400, 1.6f) }
        film.oneStep { duplicateCaption(400) }
        assertEquals(listOf(0f, 1.2f, 2.4f), film.state.captions.map { Math.round(it.start * 1000) / 1000f })
        film.refused(Str.t(R.string.capfind_changed)) { duplicateCaption(400) }
        film.oneStep { deleteCaptions(listOf(400, 401)) }
        assertEquals(listOf("Hello there friend"), film.state.captions.map { it.text })
    }

    @Test fun captionTracksAreHiddenStyledAndDeleted() {
        film.oneStep { setCaptionTrackVisible(40, false) }
        assertTrue(film.state.captions.all { it.hidden })
        assertFalse(film.state.captionsOn)
        film.oneStep { setCaptionStyle(40, mapOf("size" to 60f, "wordColor" to "#ff0000")) }
        assertEquals(60f, film.controller.captionStyle(40)!!.size, 0f)
        assertEquals(0xFFFF0000.toInt(), film.controller.captionStyle(40)!!.wordColor)
        film.oneStep { renameCaptionTrack(40, "Text") }
        assertEquals("Text", film.controller.captionTracks.single().name)
        assertEquals("its style with the new name", 0xFFFF0000.toInt(), film.controller.captionStyle(40)!!.wordColor)

        var made = 0L
        film.oneStep { newCaptionTrack("Svenska") { made = it } }
        film.refused(Str.t(R.string.capfind_changed)) { deleteCaptionTrack(40, "Text", 1) }
        film.refused(Str.t(R.string.capfind_changed)) { deleteCaptionTracks(listOf(40, made)) }
        film.oneStep { deleteCaptionTrack(40, "Text", 2) }
        assertEquals(listOf(made), film.controller.captionTracks.map { it.id })
        assertEquals(emptyList<Any>(), film.state.captions)
    }
}
