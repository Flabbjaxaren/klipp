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
import se.gendut.klipp.engine.SpeedRamp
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
        assertEquals(listOf(100L to listOf(tail.id), 110L to listOf(sound.id)), splits.sortedBy { it.first })

        splits.clear()
        film.refused("nothing to cut there") { split(100, 4f) }
        assertEquals(emptyList<Any>(), splits)
    }

    @Test fun aShortFrozenTailStillInheritsFromItsOwnClip() {
        film.write("short", "Short") { movie ->
            val clips = movie.getJSONObject("sequence").getJSONArray("video").getJSONObject(0).getJSONArray("clips")
            clips.getJSONObject(0).put("hold", 1.0).put("duration", 1.001)
        }
        film.run { openProject("short") }
        val origins = mutableListOf<Pair<Long, List<Long>>>()
        film.controller.onSplit = { source, tails -> origins += source to tails }
        film.run { split(100, 1f) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        assertEquals(0.001, tail.duration, 1e-6)
        assertEquals(listOf(100L to listOf(tail.id)), origins.filter { it.first == 100L })
    }

    @Test fun aRazorThroughPictureAndSoundKeepsTheTailsLinked() {
        val origins = mutableListOf<Pair<Long, List<Long>>>()
        film.controller.onSplit = { source, tails -> origins += source to tails }
        film.oneStep { razorTracks(1f, listOf(V1, A1)) }
        val tail = film.seq.video[0].clips.single { it.start == 1.0 }
        val sound = film.seq.audio[0].clips.single { it.start == 1.0 }
        assertEquals(listOf(100L to listOf(tail.id), 110L to listOf(sound.id)), origins.sortedBy { it.first })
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

    private fun closingTitle(): Long {
        var id = 0L
        film.run { addTitle("Slut", 1f, "", 2.0) { id = it } }
        assertTrue(id > 0)
        return id
    }

    @Test fun changingAspectKeepsTheClosingTitleAndClipAtTheirRelativePositions() {
        val id = closingTitle()
        val initial = film.clip(id).text!!
        film.run { setProps(100, x = 320f, y = 540f) }
        film.oneStep { setSequenceSettings(720, 1280, 25.0, null) }
        val upright = film.clip(id).text!!
        assertEquals(360.0, upright.x!!, 1e-6)
        assertEquals(1280 * 0.82, upright.y!!, 1e-6)
        assertEquals(initial.size, upright.size, 1e-6)
        assertEquals(180.0 to 960.0, film.clip(100).let { it.x to it.y })

        film.oneStep { setSequenceSettings(640, 360, 25.0, null) }
        val small = film.clip(id).text!!
        assertEquals(320.0, small.x!!, 1e-6)
        assertEquals(360 * 0.82, small.y!!, 1e-6)
        assertEquals(initial.size / 2, small.size, 1e-6)
        assertEquals(160.0 to 270.0, film.clip(100).let { it.x to it.y })
    }

    @Test fun resizingMovesEachPositionKeyWithoutChangingItsMediaTime() {
        film.run { setProps(100, x = 160f, y = 90f) }
        film.run { toggleAnimation(100, KfKeys.POSITION, 0f) }
        film.state.playhead = 1f
        film.run { setProps(100, x = 960f, y = 540f) }
        fun keys() = film.clip(100).kf.getValue(KfKeys.POSITION)
        val times = keys().map { it.mt }
        assertEquals(2, times.distinct().size)
        film.oneStep { setSequenceSettings(640, 1440, 25.0, null) }
        assertEquals(times, keys().map { it.mt })
        assertEquals(listOf(listOf(80.0, 180.0), listOf(480.0, 1080.0)), keys().map { it.v })
    }

    @Test fun refusedResizeAndRateOnlyChangeLeaveTitleAndMotionAlone() {
        val id = closingTitle()
        film.run { setProps(100, x = 100f, y = 200f) }
        val title = film.clip(id)
        val picture = film.clip(100)
        val writes = film.engine.calls("effects.setParam").size
        film.engine.refuse("sequence.settings", "bad size")
        film.refused(Str.t(R.string.projectcontroller_change_failed, "bad size")) {
            setSequenceSettings(640, 360, 25.0, null)
        }
        film.engine.accept()
        film.run { setSequenceSettings(1280, 720, 50.0, null) }
        assertEquals(50.0, film.controller.snapshot.fps, 0.0)
        assertEquals(title, film.clip(id))
        assertEquals(picture, film.clip(100))
        assertEquals(writes, film.engine.calls("effects.setParam").size)
    }

    @Test fun refusedTitlePositionRollsBackSizeMotionAndFormatTogether() {
        closingTitle()
        film.run { setProps(100, x = 320f, y = 540f) }
        film.engine.refuse("effects.setParam", "title locked") {
            it.optString("effect") == "graphic_text" && it.optString("param") == "position"
        }
        se.gendut.klipp.engine.ProjectFit.fill = true
        film.refused(Str.t(R.string.projectcontroller_change_failed, locked)) {
            setSequenceSettings(640, 360, 50.0, null, fill = true, fitWas = false)
        }
        assertFalse(se.gendut.klipp.engine.ProjectFit.fill)
        assertEquals(25.0, film.controller.snapshot.fps, 0.0)
    }

    @Test fun refusedStaticPositionCannotLeaveTheNewFrame() {
        film.run { setProps(100, x = 320f, y = 540f) }
        film.engine.refuse("effects.setParam", "locked") { it.optString("effect") == "motion" }
        film.refused(Str.t(R.string.projectcontroller_change_failed, locked)) {
            setSequenceSettings(640, 360, 25.0, null)
        }
    }

    @Test fun refusedSecondPositionKeyRestoresTheFirstAndThePreviousEdit() {
        film.run { toggleAnimation(100, KfKeys.POSITION, 0f) }
        film.state.playhead = 1f
        film.run { setProps(100, x = 320f, y = 540f) }
        val last = film.clip(100).kf.getValue(KfKeys.POSITION).last().mt
        film.engine.refuse("effects.setKeyframe", "bad key") { it.getLong("mediaTime") == last }
        film.refused(Str.t(R.string.projectcontroller_change_failed, "bad key")) {
            setSequenceSettings(640, 360, 25.0, 44_100)
        }
        assertEquals(2, film.engine.calls("effects.setKeyframe").count { it.optString("param") == "position" })
    }

    @Test fun unstartedFormatGroupPreservesRedoAndNeverWritesSettings() {
        film.run { setProps(100, x = 100f, y = 200f) }
        film.run { undo() }
        val redo = film.controller.snapshot.redoIds
        assertTrue(redo.isNotEmpty())
        film.engine.refuse("klipp.beginGroup", "busy")
        film.messages.clear()
        film.run { setSequenceSettings(640, 360, 25.0, null) }
        assertTrue(film.engine.calls("sequence.settings").isEmpty())
        assertEquals(redo, film.controller.snapshot.redoIds)
        assertEquals(listOf(Str.t(R.string.projectcontroller_change_failed, "busy")), film.messages.toList())
    }

    @Test fun refusedSettingsLeaveAnExistingRedoUsable() {
        film.run { setProps(100, x = 100f, y = 200f) }
        film.run { undo() }
        val redo = film.controller.snapshot.redoIds
        assertTrue(redo.isNotEmpty())
        film.engine.refuse("sequence.settings", "bad size")
        film.messages.clear()
        film.run { setSequenceSettings(640, 360, 25.0, null) }
        assertEquals(redo, film.controller.snapshot.redoIds)
        assertEquals(listOf(Str.t(R.string.projectcontroller_change_failed, "bad size")), film.messages.toList())
        film.run { redo() }
        assertEquals(100.0 to 200.0, film.clip(100).let { it.x to it.y })
        assertEquals(1280, film.seq.width)
    }

    @Test fun failedFormatRollbackWarnsAndNeverRetriesUndo() {
        closingTitle()
        film.engine.refuse("effects.setParam", "bad size") { it.optString("param") == "size" }
        film.engine.refuse("edit.undo", "busy")
        film.messages.clear()
        film.run { setSequenceSettings(640, 360, 25.0, null) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_format_partial, "bad size")), film.messages.toList())
        assertEquals(1, film.engine.calls("edit.undo").size)
        assertEquals(640, film.seq.width)
        film.engine.accept()
        film.run { undo() }
        assertEquals(1280, film.seq.width)
    }

    @Test fun refusedFormatGroupEndNeverUndoesTheUsersPreviousStep() {
        film.run { setProps(100, x = 320f, y = 540f) }
        film.engine.refuse("klipp.endGroup", "busy")
        film.messages.clear()
        film.run { setSequenceSettings(640, 360, 25.0, null) }
        assertEquals(listOf(Str.t(R.string.projectcontroller_format_partial, "busy")), film.messages.toList())
        assertTrue(film.engine.calls("edit.undo").isEmpty())
    }

    @Test fun refitThatCannotStartRestoresTheProjectFitChoice() {
        se.gendut.klipp.engine.ProjectFit.fill = true
        film.engine.refuse("klipp.beginGroup", "busy")
        film.refused(Str.t(R.string.projectcontroller_change_failed, "busy")) {
            refitToFrame(true, false)
        }
        assertFalse(se.gendut.klipp.engine.ProjectFit.fill)
        assertFalse(film.state.canUndo)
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

    private enum class Switch { BEFORE, AFTER, BROKEN, MISSING }

    private fun queuedEdit(
        order: Switch,
        command: String,
        edit: se.gendut.klipp.engine.ProjectController.() -> Unit,
        changed: () -> Boolean,
    ) = queuedPrepared(order, command, edit, { film.write(it) }, changed = changed)

    private fun queuedPrepared(
        order: Switch,
        command: String,
        edit: se.gendut.klipp.engine.ProjectController.() -> Unit,
        prepareB: (String) -> Unit,
        calls: Int = 1,
        changed: () -> Boolean,
    ) {
        val a = film.controller.currentId
        val b = "other"
        if (order != Switch.MISSING) prepareB(b)
        if (order == Switch.BROKEN) film.project(b).writeText("not a project")
        val epoch = film.controller.projectEpoch
        val count = film.engine.calls(command).size
        assertFalse(changed())
        film.run {
            if (order == Switch.BEFORE) edit()
            openProject(b)
            if (order != Switch.BEFORE) edit()
        }
        when (order) {
            Switch.BEFORE, Switch.AFTER -> {
                assertEquals(b, film.controller.currentId)
                assertFalse(changed())
                film.run { openProject(a) }
            }
            Switch.BROKEN -> assertTrue(film.controller.projectEpoch > epoch)
            Switch.MISSING -> assertEquals(epoch, film.controller.projectEpoch)
        }
        assertEquals(a, film.controller.currentId)
        val applies = order == Switch.BEFORE || order == Switch.MISSING
        assertEquals(applies, changed())
        assertEquals(count + (if (applies) calls else 0), film.engine.calls(command).size)
        if (order == Switch.BROKEN) {
            film.run(edit)
            assertTrue(changed())
            assertEquals(count + calls, film.engine.calls(command).size)
        }
    }

    private fun viaRun(order: Switch) = queuedEdit(order, "timeline.setTrack",
        { setTrackFlag(V1, "locked", true) }, { film.state.locked(V1) })

    private fun viaRunEdit(order: Switch) = queuedEdit(order, "klipp.setLabel",
        { setLabel(listOf(100), ClipLabel.RED) }, { film.ui(100).label == ClipLabel.RED })

    private fun viaDelete(order: Switch) = queuedEdit(order, "edit.clear",
        { remove(100, false) }, { !film.has(100) })

    private fun viaMoveGroup(order: Switch) = queuedEdit(order, "timeline.move", {
        val moves = listOf(Triple(film.ui(101), 3f, V1), Triple(film.ui(111), 3f, A1))
        moveGroup(moves, false, listOf(401), 1f)
    }) {
        val positions = listOf(film.ui(101).start, film.ui(111).start, film.caption(401).start)
        assertEquals(1, positions.distinct().size)
        positions.first() == 3f
    }

    @Test fun trackLockBeforeSwitch() = viaRun(Switch.BEFORE)
    @Test fun labelBeforeSwitch() = viaRunEdit(Switch.BEFORE)
    @Test fun deleteBeforeSwitch() = viaDelete(Switch.BEFORE)
    @Test fun moveBeforeSwitch() = viaMoveGroup(Switch.BEFORE)

    @Test fun trackLockAfterSwitch() = viaRun(Switch.AFTER)
    @Test fun labelAfterSwitch() = viaRunEdit(Switch.AFTER)
    @Test fun deleteAfterSwitch() = viaDelete(Switch.AFTER)
    @Test fun moveAfterSwitch() = viaMoveGroup(Switch.AFTER)

    @Test fun trackLockBrokenOpen() = viaRun(Switch.BROKEN)
    @Test fun labelBrokenOpen() = viaRunEdit(Switch.BROKEN)
    @Test fun deleteBrokenOpen() = viaDelete(Switch.BROKEN)
    @Test fun moveBrokenOpen() = viaMoveGroup(Switch.BROKEN)

    @Test fun trackLockMissingOpen() = viaRun(Switch.MISSING)
    @Test fun labelMissingOpen() = viaRunEdit(Switch.MISSING)
    @Test fun deleteMissingOpen() = viaDelete(Switch.MISSING)
    @Test fun moveMissingOpen() = viaMoveGroup(Switch.MISSING)

    private val deleteSource: se.gendut.klipp.engine.ProjectController.() -> Unit = { deleteMedia(listOf(1), emptyList()) }

    private fun refusedAt(command: String, untouched: String? = null) {
        val media = film.controller.snapshot.media
        val cleared = film.engine.calls("edit.clear").size
        val ended = film.engine.calls("klipp.endGroup").size
        val before = untouched?.let { film.engine.calls(it).size }
        film.engine.refuse(command, "nej")
        film.refused("nej", deleteSource)
        assertEquals(media, film.controller.snapshot.media)
        assertTrue(film.has(100) && film.has(110))
        if (command == "project.delete") assertEquals(cleared + 1, film.engine.calls("edit.clear").size)
        if (command == "klipp.beginGroup") assertEquals(ended, film.engine.calls("klipp.endGroup").size)
        untouched?.let { assertEquals(before, film.engine.calls(it).size) }
    }

    @Test fun refusedClearStopsDelete() = refusedAt("edit.clear", "project.delete")
    @Test fun refusedDeleteRestoresClips() = refusedAt("project.delete")
    @Test fun refusedBeginChangesNothing() = refusedAt("klipp.beginGroup", "edit.clear")

    @Test fun refusalKeepsEarlierUndo() {
        val name = film.controller.snapshot.media.first { it.id == 1L }.name
        film.run { renameMedia(1, "ny.mp4") }
        refusedAt("klipp.beginGroup")
        film.run { undo() }
        assertEquals(name, film.controller.snapshot.media.first { it.id == 1L }.name)
    }

    private fun deletion(order: Switch) {
        val cleared = film.engine.calls("edit.clear").size
        queuedEdit(order, "project.delete", deleteSource,
            { film.controller.snapshot.media.none { it.id == 1L } })
        assertEquals(cleared + (if (order == Switch.AFTER) 0 else 1), film.engine.calls("edit.clear").size)
    }

    @Test fun deleteMediaBeforeSwitch() = deletion(Switch.BEFORE)
    @Test fun deleteMediaAfterSwitch() = deletion(Switch.AFTER)
    @Test fun deleteAfterBrokenSwitch() = deletion(Switch.BROKEN)
    @Test fun deleteWithMissingProject() = deletion(Switch.MISSING)

    @Test fun renameAfterSwitch() = queuedEdit(Switch.AFTER, "clip.rename",
        { renameMedia(1, "ny.mp4") },
        { film.controller.snapshot.media.first { it.id == 1L }.name == "ny.mp4" })

    @Test fun binAfterSwitch() = queuedEdit(Switch.AFTER, "file.newBin",
        { newBin("Ny", null) },
        { film.controller.snapshot.bins.any { it.name == "Ny" } })

    @Test fun appendAfterSwitchIsDropped() {
        film.write("other")
        val before = film.state.clips.size
        film.run {
            openProject("other")
            appendToTimeline(listOf(2))
        }
        assertEquals("other", film.controller.currentId)
        assertEquals(4, film.state.clips.size)
        film.run { openProject("film") }
        assertEquals("film", film.controller.currentId)
        assertEquals(before, film.state.clips.size)
        assertTrue(film.engine.calls("source.insert").isEmpty())
    }

    @Test fun queuedAppendIsAlsoDeleted() {
        film.run {
            appendToTimeline(listOf(1))
            deleteMedia(listOf(1), emptyList())
        }
        assertEquals(1, film.engine.calls("source.insert").size)
        assertEquals(0, film.controller.usage(1))
        assertTrue(film.state.clips.none { it.item == 1L })
    }

    @Test fun failedBinRemovalRestoresClipsAndKeepsTheFolder() {
        film.run { newBin("Dag 1", null) }
        val bin = film.controller.snapshot.bins.single().id
        film.run { moveToBin(listOf(1), bin) }
        film.engine.refuse("project.delete", "nej")
        film.refused("nej") { deleteMedia(emptyList(), listOf(bin)) }
        assertEquals(listOf(1L), film.controller.mediaInBin(bin))
        assertEquals(2, film.controller.usage(1))
        assertEquals(bin, film.controller.snapshot.bins.single().id)
    }

    @Test fun deletionWaitsForAReadableSnapshot() {
        film.engine.snapshotError = "busy"
        try {
            film.call { refresh() }
            film.refused(Str.t(R.string.projectcontroller_read_project_failed, "busy"), deleteSource)
            assertTrue(film.engine.calls("edit.clear").isEmpty())
            assertTrue(film.engine.calls("project.delete").isEmpty())
        } finally {
            film.engine.snapshotError = null
        }
        film.oneStep(deleteSource)
        assertEquals(0, film.controller.usage(1))
        assertEquals(listOf(2L), film.controller.snapshot.media.map { it.id })
    }

    @Test fun anEmptyFailureStillExplainsTheRefusal() {
        film.engine.refuse("project.delete", "")
        film.refused(Str.t(R.string.projectcontroller_remove_failed), deleteSource)
        assertEquals(2, film.controller.usage(1))
    }

    @Test fun aQueuedRemovalOwnsItsSelection() {
        val selected = mutableListOf(1L)
        film.run {
            deleteMedia(selected, emptyList())
            selected[0] = 2L
        }
        assertEquals(listOf(2L), film.controller.snapshot.media.map { it.id })
        assertEquals(0, film.controller.usage(1))
        assertEquals(2, film.controller.usage(2))
    }

    @Test fun deletingAnUnusedItemDoesNotClearTimelineClips() {
        film.run { removeMany(listOf(100, 110), false) }
        assertEquals(0, film.controller.usage(1))
        val clears = film.engine.calls("edit.clear").size
        film.oneStep(deleteSource)
        assertEquals(clears, film.engine.calls("edit.clear").size)
        assertEquals(listOf(2L), film.controller.snapshot.media.map { it.id })
        assertEquals(2, film.controller.usage(2))
    }

    private fun queuedAdd(order: Switch) {
        val n = film.seq.video.size
        queuedEdit(order, "sequence.addTracks",
            { addTrack(TrackKind.VIDEO) }, { film.seq.video.size > n })
    }

    private fun queuedDelete(order: Switch) {
        // Both projects are built from the same film with empty V2 (id 11).
        val n = film.seq.video.size
        queuedEdit(order, "sequence.deleteTracks",
            { deleteTrack(V2) }, { film.seq.video.size < n })
    }

    @Test fun addTrackBeforeSwitch() = queuedAdd(Switch.BEFORE)
    @Test fun addTrackAfterSwitch() = queuedAdd(Switch.AFTER)
    @Test fun addTrackBrokenSwitch() = queuedAdd(Switch.BROKEN)
    @Test fun addTrackMissingSwitch() = queuedAdd(Switch.MISSING)
    @Test fun deleteTrackBeforeSwitch() = queuedDelete(Switch.BEFORE)
    @Test fun deleteTrackAfterSwitch() = queuedDelete(Switch.AFTER)
    @Test fun deleteTrackBrokenSwitch() = queuedDelete(Switch.BROKEN)
    @Test fun deleteTrackMissingSwitch() = queuedDelete(Switch.MISSING)

    private fun historyAroundSwitch(
        command: String,
        edit: se.gendut.klipp.engine.ProjectController.() -> Unit,
    ) {
        val a = film.controller.currentId
        film.write("other")
        var n = film.engine.calls(command).size
        film.run { edit(); openProject("other") }
        assertEquals("other", film.controller.currentId)
        assertEquals(n + 1, film.engine.calls(command).size)

        film.run { openProject(a) }
        n = film.engine.calls(command).size
        film.run { openProject("other"); edit() }
        assertEquals("other", film.controller.currentId)
        assertEquals(n, film.engine.calls(command).size)
    }

    @Test fun queuedUndoStaysInProject() = historyAroundSwitch("edit.undo") { undo() }
    @Test fun queuedRedoStaysInProject() = historyAroundSwitch("edit.redo") { redo() }

    @Test fun undoAndRedoWithinProject() {
        val old = film.ui(100).label
        film.oneStep { setLabel(listOf(100), ClipLabel.RED) }
        film.run { undo() }
        assertEquals(old, film.ui(100).label)
        film.run { redo() }
        assertEquals(ClipLabel.RED, film.ui(100).label)
    }

    @Test fun queuedCopyKeepsItsIds() {
        var seen: Set<Long>? = null
        film.controller.onCopied = { seen = it.toSet() }
        val ids = mutableListOf(100L)
        film.run { copyClips(ids); ids[0] = 101L }
        assertEquals(setOf(100L, 110L), seen)
    }

    @Test fun queuedAttributePasteKeepsItsTargets() {
        var receivers: List<Long>? = null
        film.controller.onAttributes = { _, to, _, _ -> receivers = to }
        film.run { setProps(100, scale = 150f) }
        film.run { copyClips(listOf(100)) }
        val targets = mutableListOf(101L)
        film.run {
            pasteAttributes(targets, PasteWhat(motion = true, color = true))
            targets[0] = 110L
        }
        assertEquals(150.0, film.clip(101).scale, 0.0)
        assertEquals(listOf(101L), receivers)
    }

    @Test fun copyQueuedBehindSwitchIsDropped() {
        film.write("other")
        var called = false
        film.controller.onCopied = { called = true }
        val count = film.engine.calls("edit.copy").size
        film.run { openProject("other"); copyClips(listOf(100)) }
        assertEquals("other", film.controller.currentId)
        assertNull(film.state.clipboard)
        assertEquals(count, film.engine.calls("edit.copy").size)
        assertFalse(called)
    }

    @Test fun switchedProjectPastesNothing() {
        film.write("other")
        film.run { copyClips(listOf(100)) }
        val pastes = film.engine.calls("edit.paste").size
        val attributes = film.engine.calls("edit.pasteAttributes").size
        film.run {
            openProject("other")
            pasteClips(20.0, false)
            pasteAttributes(listOf(101), PasteWhat(motion = true))
        }
        assertEquals("other", film.controller.currentId)
        assertNull(film.state.clipboard)
        assertEquals(pastes, film.engine.calls("edit.paste").size)
        assertEquals(attributes, film.engine.calls("edit.pasteAttributes").size)
    }

    @Test fun copyThenPasteInOneQueueWorks() {
        film.run { setProps(100, scale = 150f) }
        val pastes = film.engine.calls("edit.paste").size
        film.run {
            copyClips(listOf(100))
            pasteAttributes(listOf(101), PasteWhat(motion = true))
            pasteClips(20.0, false)
        }
        assertEquals(150.0, film.clip(101).scale, 0.0)
        assertEquals(pastes + 1, film.engine.calls("edit.paste").size)
    }

    @Test fun refusedSelectDoesNotGroupOldSelection() {
        film.run { copyClips(listOf(100)) }
        film.engine.refuse("timeline.select", "nej")
        val before = film.engine.calls("clip.group").size
        film.refused("nej") { setGrouped(listOf(101), true) }
        assertEquals(before, film.engine.calls("clip.group").size)
    }

    @Test fun refusedSelectDoesNotUngroupOldSelection() {
        film.oneStep { setGrouped(listOf(100), true) }
        film.run { copyClips(listOf(100)) }
        film.engine.refuse("timeline.select", "nej")
        val before = film.engine.calls("clip.ungroup").size
        film.refused("nej") { setGrouped(listOf(101), false) }
        assertEquals(before, film.engine.calls("clip.ungroup").size)
    }

    @Test fun refusedSelectDoesNotToggleOldSelection() {
        film.run { copyClips(listOf(100)) }
        film.engine.refuse("timeline.select", "nej")
        val before = film.engine.calls("clip.enable").size
        film.refused("nej") { toggleEnabled(listOf(101)) }
        assertEquals(before, film.engine.calls("clip.enable").size)
    }

    @Test fun setGroupedFreezesIds() {
        val ids = mutableListOf<Long>(101)
        film.oneStep {
            setGrouped(ids, true)
            ids[0] = 100
        }
        assertNotNull(film.ui(101).group)
        assertEquals(film.ui(101).group, film.ui(111).group)
        assertNull(film.ui(100).group)
        assertNull(film.ui(110).group)
    }

    @Test fun toggleEnabledFreezesIds() {
        val ids = mutableListOf<Long>(101)
        film.oneStep {
            toggleEnabled(ids)
            ids.clear()
        }
        assertFalse(film.ui(101).enabled)
        assertTrue(film.ui(111).enabled)
        assertTrue(film.ui(100).enabled)
    }

    @Test fun groupQueuedAfterSwitch() = queuedEdit(
        Switch.AFTER, "clip.group",
        { setGrouped(listOf(100), true) }, { film.ui(100).group != null })

    @Test fun groupQueuedWithMissingProject() = queuedEdit(
        Switch.MISSING, "clip.group",
        { setGrouped(listOf(100), true) }, { film.ui(100).group != null })

    @Test fun enableQueuedAfterSwitch() = queuedEdit(
        Switch.AFTER, "clip.enable",
        { toggleEnabled(listOf(100)) }, { !film.ui(100).enabled })

    @Test fun enableQueuedWithMissingProject() = queuedEdit(
        Switch.MISSING, "clip.enable",
        { toggleEnabled(listOf(100)) }, { !film.ui(100).enabled })

    private fun refusedRamp(command: String) {
        var splits = 0
        film.controller.onSplit = { _, _ -> splits++ }
        val groups = film.engine.calls("clip.group").size
        film.engine.refuse(command, "refused")
        film.refused("refused") { speedRamp(100, SpeedRamp.SLOW_MID) }
        assertEquals(0, splits)
        assertEquals(groups + (if (command == "clip.group") 1 else 0), film.engine.calls("clip.group").size)
    }

    @Test fun refusedSelectRollsBackRamp() = refusedRamp("timeline.select")
    @Test fun refusedGroupRollsBackRamp() = refusedRamp("clip.group")

    @Test fun queuedRampDoesNotEditNewProject() {
        var splits = 0
        film.controller.onSplit = { _, _ -> splits++ }
        film.write("other")
        val before = film.seq
        film.run {
            openProject("other")
            speedRamp(100, SpeedRamp.SLOW_MID)
        }
        assertEquals("other", film.controller.currentId)
        assertEquals(before, film.seq)
        assertTrue(film.controller.snapshot.undoIds.isEmpty())
        assertFalse(film.controller.snapshot.canRedo)
        assertEquals(0, splits)
    }

    private fun viaSplit(order: Switch) = queuedEdit(order, "timeline.razor",
        { split(100, 1f) }, { film.clip(100).duration < 1.5 })

    private fun viaRoll(order: Switch) {
        val left = film.ui(100)
        val right = film.ui(101)
        queuedEdit(order, "timeline.roll",
            { roll(left, right, 0.4f) }, { film.clip(100).duration > 2.2 })
    }

    private fun viaFreeze(order: Switch) {
        val desk = K75ControllerDesk(film)
        try {
            queuedEdit(order, "clip.insertFrameHoldSegment",
                { freezeFrame(100, 1f, 2f) }, { film.seq.video[0].clips.any { it.hold != null } })
        } finally {
            desk.close()
        }
    }

    private fun viaSpeed(order: Switch) = queuedEdit(order, "clip.speedDuration",
        { setSpeed(100, 200.0) }, { film.clip(100).speed > 1.5 })

    private fun viaFit(order: Switch) = queuedEdit(order, "clip.speedDuration",
        { fitLength(100, 4.0) }, { film.clip(100).speed < 0.75 })

    private fun viaReverse(order: Switch) = queuedEdit(order, "clip.speedDuration",
        { setReverse(listOf(100), true) }, { film.clip(100).reverse })

    @Test fun splitAfterSwitch() { viaSplit(Switch.AFTER) }
    @Test fun splitMissingProject() { viaSplit(Switch.MISSING) }

    @Test fun rollAfterSwitch() { viaRoll(Switch.AFTER) }
    @Test fun rollMissingProject() { viaRoll(Switch.MISSING) }

    @Test fun freezeAfterSwitch() { viaFreeze(Switch.AFTER) }
    @Test fun freezeMissingProject() { viaFreeze(Switch.MISSING) }

    @Test fun speedAfterSwitch() { viaSpeed(Switch.AFTER) }
    @Test fun speedMissingProject() { viaSpeed(Switch.MISSING) }

    @Test fun fitAfterSwitch() { viaFit(Switch.AFTER) }
    @Test fun fitMissingProject() { viaFit(Switch.MISSING) }

    @Test fun reverseAfterSwitch() { viaReverse(Switch.AFTER) }
    @Test fun reverseMissingProject() { viaReverse(Switch.MISSING) }

    @Test fun queuedReverseKeepsItsOwnIds() {
        val ids = mutableListOf(100L)
        val count = film.engine.calls("clip.speedDuration").size
        film.run {
            setReverse(ids, true)
            ids[0] = 101L
        }
        assertTrue(film.clip(100).reverse)
        assertFalse(film.clip(101).reverse)
        assertEquals(count + 1, film.engine.calls("clip.speedDuration").size)
    }

    @Test fun delayedCaptionEditExpiresWhenTheSameProjectIsRestored() {
        val original = film.controller.currentId
        val valid = film.state.captionEditGuard(film.controller)
        assertTrue(valid())
        film.write("broken")
        film.project("broken").writeText("not a project")
        var accepted: Boolean? = null
        film.run {
            openProject("broken")
            afterCaptionEdits { accepted = valid() }
        }
        assertEquals(original, film.controller.currentId)
        assertEquals(false, accepted)
        assertTrue(film.state.captionEditGuard(film.controller)())
    }

    private enum class TransitionEdit(val needsCut: Boolean) {
        EDGE(false), FADE(false), RESIZE(true), TYPE(true), REMOVE(true), ADD(false), PICK(true)
    }

    /** Two projects with the very same clip and transition ids. Neither the edit nor
     * the callback that selects the transition may escape into the other project. */
    private fun transitionRace(op: TransitionEdit, order: Switch) {
        if (op.needsCut) film.run { addCutTransition(101, "cross_dissolve", 0.8f) }
        film.advance(60_000)
        val a = film.controller.currentId
        val b = "second"
        if (order != Switch.MISSING) {
            film.write(b)
            if (order == Switch.BROKEN) film.project(b).writeText("broken")
            else film.project(a).copyTo(film.project(b), overwrite = true)
        }
        val original = film.state.transitions.toList()
        val id = if (op.needsCut) original.single().id else -1L
        val callbacks = mutableListOf<Long>()
        val edit: se.gendut.klipp.engine.ProjectController.() -> Unit = {
            when (op) {
                TransitionEdit.EDGE -> setTransition(101, true, 0.4f)
                TransitionEdit.FADE -> setFade(100, false, 0.4f)
                TransitionEdit.RESIZE -> resizeTransition(id, 0.4f)
                TransitionEdit.TYPE -> setTransitionType(id, "push", true)
                TransitionEdit.REMOVE -> removeTransition(id)
                TransitionEdit.ADD, TransitionEdit.PICK -> addCutTransition(101, "cross_dissolve", 0.8f) { callbacks += it }
            }
        }
        val epoch = film.controller.projectEpoch
        film.run {
            if (order == Switch.BEFORE) edit()
            openProject(b)
            if (order != Switch.BEFORE) edit()
        }
        fun unchanged() = assertEquals(original, film.state.transitions.toList())
        when (order) {
            Switch.AFTER, Switch.BEFORE -> {
                assertEquals(b, film.controller.currentId)
                unchanged()
                if (order == Switch.AFTER) assertTrue(callbacks.isEmpty())
                film.run { openProject(a) }
            }
            Switch.BROKEN -> assertTrue(film.controller.projectEpoch > epoch)
            Switch.MISSING -> assertEquals(epoch, film.controller.projectEpoch)
        }
        assertEquals(a, film.controller.currentId)
        if (order == Switch.AFTER || order == Switch.BROKEN) {
            unchanged()
            assertTrue(callbacks.isEmpty())
            film.run(edit)
        }
        val now = film.state.transitions
        when (op) {
            TransitionEdit.EDGE -> assertEquals(101L, now.single().to)
            TransitionEdit.FADE -> {
                assertEquals(100L, now.single().from)
                assertNull(now.single().to)
            }
            TransitionEdit.RESIZE -> assertEquals(0.4f, now.single().end - now.single().start, 1e-4f)
            TransitionEdit.TYPE -> {
                assertEquals("push", now.single().effect)
                assertTrue(now.single().reverse)
            }
            TransitionEdit.REMOVE -> assertTrue(now.isEmpty())
            TransitionEdit.ADD -> assertEquals(listOf(now.single().id), callbacks)
            TransitionEdit.PICK -> {
                unchanged()
                assertEquals(listOf(id), callbacks)
            }
        }
    }

    @Test fun transitionEdgeBeforeSwitch() = transitionRace(TransitionEdit.EDGE, Switch.BEFORE)
    @Test fun transitionEdgeAfterSwitch() = transitionRace(TransitionEdit.EDGE, Switch.AFTER)
    @Test fun transitionEdgeMissingSwitch() = transitionRace(TransitionEdit.EDGE, Switch.MISSING)
    @Test fun transitionEdgeBrokenSwitch() = transitionRace(TransitionEdit.EDGE, Switch.BROKEN)

    @Test fun transitionFadeBeforeSwitch() = transitionRace(TransitionEdit.FADE, Switch.BEFORE)
    @Test fun transitionFadeAfterSwitch() = transitionRace(TransitionEdit.FADE, Switch.AFTER)
    @Test fun transitionFadeMissingSwitch() = transitionRace(TransitionEdit.FADE, Switch.MISSING)
    @Test fun transitionFadeBrokenSwitch() = transitionRace(TransitionEdit.FADE, Switch.BROKEN)

    @Test fun transitionResizeBeforeSwitch() = transitionRace(TransitionEdit.RESIZE, Switch.BEFORE)
    @Test fun transitionResizeAfterSwitch() = transitionRace(TransitionEdit.RESIZE, Switch.AFTER)
    @Test fun transitionResizeMissingSwitch() = transitionRace(TransitionEdit.RESIZE, Switch.MISSING)
    @Test fun transitionResizeBrokenSwitch() = transitionRace(TransitionEdit.RESIZE, Switch.BROKEN)

    @Test fun transitionTypeBeforeSwitch() = transitionRace(TransitionEdit.TYPE, Switch.BEFORE)
    @Test fun transitionTypeAfterSwitch() = transitionRace(TransitionEdit.TYPE, Switch.AFTER)
    @Test fun transitionTypeMissingSwitch() = transitionRace(TransitionEdit.TYPE, Switch.MISSING)
    @Test fun transitionTypeBrokenSwitch() = transitionRace(TransitionEdit.TYPE, Switch.BROKEN)

    @Test fun transitionRemoveBeforeSwitch() = transitionRace(TransitionEdit.REMOVE, Switch.BEFORE)
    @Test fun transitionRemoveAfterSwitch() = transitionRace(TransitionEdit.REMOVE, Switch.AFTER)
    @Test fun transitionRemoveMissingSwitch() = transitionRace(TransitionEdit.REMOVE, Switch.MISSING)
    @Test fun transitionRemoveBrokenSwitch() = transitionRace(TransitionEdit.REMOVE, Switch.BROKEN)

    @Test fun transitionAddBeforeSwitch() = transitionRace(TransitionEdit.ADD, Switch.BEFORE)
    @Test fun transitionAddAfterSwitch() = transitionRace(TransitionEdit.ADD, Switch.AFTER)
    @Test fun transitionAddMissingSwitch() = transitionRace(TransitionEdit.ADD, Switch.MISSING)
    @Test fun transitionAddBrokenSwitch() = transitionRace(TransitionEdit.ADD, Switch.BROKEN)

    @Test fun transitionPickBeforeSwitch() = transitionRace(TransitionEdit.PICK, Switch.BEFORE)
    @Test fun transitionPickAfterSwitch() = transitionRace(TransitionEdit.PICK, Switch.AFTER)
    @Test fun transitionPickMissingSwitch() = transitionRace(TransitionEdit.PICK, Switch.MISSING)
    @Test fun transitionPickBrokenSwitch() = transitionRace(TransitionEdit.PICK, Switch.BROKEN)

    private fun word() = se.gendut.klipp.engine.ProjectController.TxWord(
        0, "Hej", 2.0, 5.0, clip = 111, index = 4,
    )

    private fun inspect(language: String) {
        film.engine.answer("transcript.inspect") {
            JSONObject().put("items", JSONArray().put(JSONObject().put("language", language)))
        }
    }

    private fun queuedCommand(
        order: Switch,
        cmd: String,
        edit: se.gendut.klipp.engine.ProjectController.() -> Unit,
    ) {
        if (cmd == "transcript.removeFillers") inspect("en")
        val ranIn = mutableListOf<String>()
        film.engine.answer(cmd) {
            ranIn += film.controller.currentId
            JSONObject()
        }
        queuedEdit(order, cmd, edit) { film.controller.currentId in ranIn }
    }

    private fun queueTitle(order: Switch) {
        val addedIn = mutableListOf<String>()
        queuedEdit(order, "graphics.newText", {
            addTitle("Slut", 1f, "", 2.0) { addedIn += film.controller.currentId }
        }) { film.state.clips.any { it.kind == ClipKind.TITLE } }
        val expected = if (order == Switch.AFTER) emptyList() else listOf(film.controller.currentId)
        assertEquals(expected, addedIn)
    }

    private fun queueVisibility(order: Switch) {
        assertEquals(1, film.controller.captionTracks.size)
        queuedEdit(order, "captions.setTrack", { setCaptionsVisible(false) }) { !film.controller.captionsVisible }
    }

    @Test fun textQueueTitleBefore() = queueTitle(Switch.BEFORE)
    @Test fun textQueueTitleAfter() = queueTitle(Switch.AFTER)
    @Test fun textQueueTitleMissing() = queueTitle(Switch.MISSING)
    @Test fun textQueueTitleBroken() = queueTitle(Switch.BROKEN)

    @Test fun textQueueVisibilityBefore() = queueVisibility(Switch.BEFORE)
    @Test fun textQueueVisibilityAfter() = queueVisibility(Switch.AFTER)
    @Test fun textQueueVisibilityMissing() = queueVisibility(Switch.MISSING)
    @Test fun textQueueVisibilityBroken() = queueVisibility(Switch.BROKEN)

    @Test fun textQueueExtractBefore() = queuedCommand(Switch.BEFORE, "transcript.extract") { extractWords(listOf(word())) }
    @Test fun textQueueExtractAfter() = queuedCommand(Switch.AFTER, "transcript.extract") { extractWords(listOf(word())) }
    @Test fun textQueueExtractMissing() = queuedCommand(Switch.MISSING, "transcript.extract") { extractWords(listOf(word())) }
    @Test fun textQueueExtractBroken() = queuedCommand(Switch.BROKEN, "transcript.extract") { extractWords(listOf(word())) }

    @Test fun textQueuePausesBefore() = queuedCommand(Switch.BEFORE, "klipp.removePauses") { removePauses(0.5, 0.1) }
    @Test fun textQueuePausesAfter() = queuedCommand(Switch.AFTER, "klipp.removePauses") { removePauses(0.5, 0.1) }
    @Test fun textQueuePausesMissing() = queuedCommand(Switch.MISSING, "klipp.removePauses") { removePauses(0.5, 0.1) }
    @Test fun textQueuePausesBroken() = queuedCommand(Switch.BROKEN, "klipp.removePauses") { removePauses(0.5, 0.1) }

    @Test fun textQueueFillersBefore() = queuedCommand(Switch.BEFORE, "transcript.removeFillers") { removeFillers() }
    @Test fun textQueueFillersAfter() = queuedCommand(Switch.AFTER, "transcript.removeFillers") { removeFillers() }
    @Test fun textQueueFillersMissing() = queuedCommand(Switch.MISSING, "transcript.removeFillers") { removeFillers() }
    @Test fun textQueueFillersBroken() = queuedCommand(Switch.BROKEN, "transcript.removeFillers") { removeFillers() }

    @Test fun textQueueCopiesWordIds() {
        val cmd = "transcript.extract"
        film.engine.answer(cmd) { JSONObject() }
        val words = mutableListOf(word())
        film.run {
            extractWords(words)
            words[0] = word().copy(clip = 110, index = 9)
        }
        val picked = film.engine.calls(cmd).single().getJSONArray("words")
        assertEquals(1, picked.length())
        assertEquals(111L, picked.getJSONObject(0).getLong("clip"))
        assertEquals(4, picked.getJSONObject(0).getInt("index"))
    }

    private fun copiedTracks(command: String) {
        if (command == "transcript.removeFillers") inspect("en")
        film.engine.answer(command) { JSONObject() }
        val tracks = mutableListOf(20L)
        film.run {
            if (command == "klipp.removePauses") removePauses(0.5, 0.1, tracks)
            else removeFillers(tracks)
            tracks.clear()
        }
        assertEquals("[20]", film.engine.calls(command).single().getJSONArray("tracks").toString())
    }

    @Test fun textQueuePauseTracks() = copiedTracks("klipp.removePauses")
    @Test fun textQueueFillerTracks() = copiedTracks("transcript.removeFillers")

    @Test fun textQueueLanguageReadUnderLock() {
        val cmd = "transcript.removeFillers"
        film.engine.answer(cmd) { JSONObject() }
        inspect("en")
        film.run {
            removeFillers()
            inspect("")
        }
        film.run { inspect("en"); removeFillers() }
        val calls = film.engine.calls(cmd)
        fun includesUm(i: Int): Boolean {
            val fillers = calls[i].getJSONArray("fillers")
            return (0 until fillers.length()).any { fillers.getString(it) == "um" }
        }
        assertEquals(2, calls.size)
        assertFalse(includesUm(0))
        assertTrue(includesUm(1))
    }

    private fun copyCurrentTo(b: String) {
        film.advance(60_000)
        film.write(b)
        film.project(film.controller.currentId).copyTo(film.project(b), overwrite = true)
    }

    private fun queueVolume(order: Switch) =
        queuedEdit(order, "timeline.setTrack", { setAudioTrack(0, volumeDb = -3.0) }) {
            film.seq.audio[0].volumeDb == -3.0
        }

    private fun queueMute(order: Switch) =
        queuedEdit(order, "timeline.setTrack", { setAudioTrack(0, muted = true) }) {
            film.state.trackStates[A1].muted
        }

    private fun queueKeyframeSet(order: Switch) =
        queuedEdit(order, "mixer.setKeyframe", { setTrackKeyframe(0, 2.0, -6.0) }) {
            film.state.trackVolKf[0] == listOf(2f to -6f)
        }

    private fun queueKeyframeToggleAdd(order: Switch) =
        queuedEdit(order, "mixer.setKeyframe", { toggleTrackKeyframe(0, 1.0, -5.0) }) {
            film.state.trackVolKf[0] == listOf(1f to -5f)
        }

    private fun queueKeyframeToggleRemove(order: Switch) {
        film.run { setTrackKeyframe(0, 1.0, -5.0) }
        assertEquals(listOf(1f to -5f), film.state.trackVolKf[0])
        queuedPrepared(
            order, "mixer.deleteKeyframe", { toggleTrackKeyframe(0, 1.0, -5.0) },
            prepareB = ::copyCurrentTo,
        ) { film.state.trackVolKf[0].isEmpty() }
    }

    private fun hasMarker() = film.seq.markers.any { kotlin.math.abs(it.time - 1.0) < 0.01 }

    private fun queueAddMarker(order: Switch) =
        queuedEdit(order, "markers.add", { addMarker(1f) }) { hasMarker() }

    private fun queueRemoveMarker(order: Switch) {
        film.run { addMarker(1f) }
        assertTrue(hasMarker())
        queuedPrepared(
            order, "markers.delete", { removeMarker(1f) },
            prepareB = ::copyCurrentTo,
        ) { !hasMarker() }
    }

    private fun queueTarget(order: Switch) =
        queuedCommand(order, "timeline.setTargeting") { setTarget(A1) }

    private fun queueLinkedSelection(order: Switch) {
        val a = film.controller.currentId
        val b = "other"
        if (order != Switch.MISSING) film.write(b)
        if (order == Switch.BROKEN) film.project(b).writeText("not a project")
        val epoch = film.controller.projectEpoch
        fun offs() = film.engine.calls("sequence.linkedSelection").count { !it.getBoolean("on") }
        val count = offs()
        assertTrue(film.state.linkedSelection)

        film.run {
            if (order == Switch.BEFORE) setLinkedSelection(false)
            openProject(b)
            if (order != Switch.BEFORE) setLinkedSelection(false)
        }
        val applies = order == Switch.BEFORE || order == Switch.MISSING
        assertEquals(count + (if (applies) 1 else 0), offs())

        when (order) {
            Switch.BEFORE, Switch.AFTER -> {
                assertEquals(b, film.controller.currentId)
                assertTrue(film.state.linkedSelection)
                film.run { openProject(a) }
            }
            Switch.BROKEN -> assertTrue(film.controller.projectEpoch > epoch)
            Switch.MISSING -> assertEquals(epoch, film.controller.projectEpoch)
        }
        assertEquals(a, film.controller.currentId)
        assertEquals(!applies, film.state.linkedSelection)

        if (order == Switch.BROKEN) {
            val retry = offs()
            film.run { setLinkedSelection(false) }
            assertEquals(retry + 1, offs())
            assertFalse(film.state.linkedSelection)
        }
    }

    @Test fun tracksQueueVolumeBefore() = queueVolume(Switch.BEFORE)
    @Test fun tracksQueueVolumeAfter() = queueVolume(Switch.AFTER)
    @Test fun tracksQueueVolumeMissing() = queueVolume(Switch.MISSING)
    @Test fun tracksQueueVolumeBroken() = queueVolume(Switch.BROKEN)

    @Test fun tracksQueueMuteBefore() = queueMute(Switch.BEFORE)
    @Test fun tracksQueueMuteAfter() = queueMute(Switch.AFTER)
    @Test fun tracksQueueMuteMissing() = queueMute(Switch.MISSING)
    @Test fun tracksQueueMuteBroken() = queueMute(Switch.BROKEN)

    @Test fun tracksQueueKeyframeSetBefore() = queueKeyframeSet(Switch.BEFORE)
    @Test fun tracksQueueKeyframeSetAfter() = queueKeyframeSet(Switch.AFTER)
    @Test fun tracksQueueKeyframeSetMissing() = queueKeyframeSet(Switch.MISSING)
    @Test fun tracksQueueKeyframeSetBroken() = queueKeyframeSet(Switch.BROKEN)

    @Test fun tracksQueueKeyframeToggleAddBefore() = queueKeyframeToggleAdd(Switch.BEFORE)
    @Test fun tracksQueueKeyframeToggleAddAfter() = queueKeyframeToggleAdd(Switch.AFTER)
    @Test fun tracksQueueKeyframeToggleAddMissing() = queueKeyframeToggleAdd(Switch.MISSING)
    @Test fun tracksQueueKeyframeToggleAddBroken() = queueKeyframeToggleAdd(Switch.BROKEN)

    @Test fun tracksQueueKeyframeToggleRemoveBefore() = queueKeyframeToggleRemove(Switch.BEFORE)
    @Test fun tracksQueueKeyframeToggleRemoveAfter() = queueKeyframeToggleRemove(Switch.AFTER)
    @Test fun tracksQueueKeyframeToggleRemoveMissing() = queueKeyframeToggleRemove(Switch.MISSING)
    @Test fun tracksQueueKeyframeToggleRemoveBroken() = queueKeyframeToggleRemove(Switch.BROKEN)

    @Test fun tracksQueueAddMarkerBefore() = queueAddMarker(Switch.BEFORE)
    @Test fun tracksQueueAddMarkerAfter() = queueAddMarker(Switch.AFTER)
    @Test fun tracksQueueAddMarkerMissing() = queueAddMarker(Switch.MISSING)
    @Test fun tracksQueueAddMarkerBroken() = queueAddMarker(Switch.BROKEN)

    @Test fun tracksQueueRemoveMarkerBefore() = queueRemoveMarker(Switch.BEFORE)
    @Test fun tracksQueueRemoveMarkerAfter() = queueRemoveMarker(Switch.AFTER)
    @Test fun tracksQueueRemoveMarkerMissing() = queueRemoveMarker(Switch.MISSING)
    @Test fun tracksQueueRemoveMarkerBroken() = queueRemoveMarker(Switch.BROKEN)

    @Test fun tracksQueueTargetBefore() = queueTarget(Switch.BEFORE)
    @Test fun tracksQueueTargetAfter() = queueTarget(Switch.AFTER)
    @Test fun tracksQueueTargetMissing() = queueTarget(Switch.MISSING)
    @Test fun tracksQueueTargetBroken() = queueTarget(Switch.BROKEN)

    @Test fun tracksQueueLinkedSelectionBefore() = queueLinkedSelection(Switch.BEFORE)
    @Test fun tracksQueueLinkedSelectionAfter() = queueLinkedSelection(Switch.AFTER)
    @Test fun tracksQueueLinkedSelectionMissing() = queueLinkedSelection(Switch.MISSING)
    @Test fun tracksQueueLinkedSelectionBroken() = queueLinkedSelection(Switch.BROKEN)

    private fun kf(id: Long = 100, key: String = KfKeys.SCALE) = film.clip(id).kf[key].orEmpty()
    private fun values(id: Long = 100, key: String = KfKeys.SCALE) =
        kf(id, key).map { Math.round(it.v.single() * 1000) / 1000.0 }
    private fun near(a: Double, b: Double) = kotlin.math.abs(a - b) < 1e-6

    private fun seedScale(): List<Long> {
        film.run { toggleAnimation(100, KfKeys.SCALE, 0f) }
        film.state.playhead = 1f
        film.run { setProps(100, scale = 200f) }
        assertEquals(listOf(100.0, 200.0), values())
        return kf().map { it.mt }
    }

    private fun seedLevel(): List<Long> {
        film.run { addLevelKey(110, 0f) }
        film.run { addLevelKey(110, 1f) }
        assertEquals(2, kf(110, KfKeys.LEVEL).size)
        return kf(110, KfKeys.LEVEL).map { it.mt }
    }

    private fun queuedKeys(
        order: Switch, command: String, calls: Int = 1,
        changed: () -> Boolean,
        edit: se.gendut.klipp.engine.ProjectController.() -> Unit,
    ) = queuedPrepared(order, command, edit, ::copyCurrentTo, calls, changed)

    private fun queueToggleAnimation(o: Switch) =
        queuedKeys(o, "effects.setParam", changed = { kf().size == 1 }) {
            toggleAnimation(100, KfKeys.SCALE, 0f)
        }

    private fun queueToggleAnimations(o: Switch) =
        queuedKeys(o, "effects.setParam", 2,
            { kf().size == 1 && kf(key = KfKeys.ROTATION).size == 1 }) {
            val keys = mutableListOf(KfKeys.SCALE, KfKeys.ROTATION)
            toggleAnimations(100, keys, 0f)
            if (o == Switch.BEFORE || o == Switch.MISSING) keys.clear()
        }

    private fun queueToggleKeyframe(o: Switch) {
        seedScale()
        queuedKeys(o, "effects.deleteKeyframe", changed = { kf().size == 1 }) {
            toggleKeyframe(100, KfKeys.SCALE, 1f)
        }
    }

    private fun queueZoom(o: Switch) =
        queuedKeys(o, "effects.setInterpolation", 2, { values() == listOf(100.0, 115.0) }) {
            applyZoomPreset(100, true)
        }

    private fun queueMoveKeyframe(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.moveKeyframe", changed = { near(kf().last().t, 1.6) }) {
            moveKeyframe(100, KfKeys.SCALE, m[1], 1.6f)
        }
    }

    private fun queueInterpolation(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.setInterpolation", changed = { kf().first().interp == "Bezier" }) {
            setInterpolation(100, KfKeys.SCALE, m[0], "bezier")
        }
    }

    private fun queueEase(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.setInterpolation", changed = { kf().first().interp == "Bezier" }) {
            setEase(100, KfKeys.SCALE, m[0], KfEase.EASY)
        }
    }

    private fun queueEases(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.setInterpolation", 2, { kf().all { it.interp == "Bezier" } }) {
            val list = m.toMutableList()
            setEases(100, KfKeys.SCALE, list, KfEase.EASY)
            if (o == Switch.BEFORE || o == Switch.MISSING) list.clear()
        }
    }

    private fun queueInfluence(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.setKeyframe", changed = { kf().first().let { it.interp == "Bezier" && near(it.inInf, 0.6) && near(it.outInf, 0.7) } }) {
            setInfluence(100, KfKeys.SCALE, m[0], 0.6, 0.7, "bezier")
        }
    }

    private fun queueKeyframeValue(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.setKeyframe", changed = { values() == listOf(100.0, 300.0) }) {
            val v = mutableListOf(300.0)
            setKeyframeValue(100, KfKeys.SCALE, m[1], v)
            v[0] = 999.0
        }
    }

    private fun queueEditKeyframes(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.moveKeyframe",
            changed = { values() == listOf(50.0, 300.0) && near(kf().last().t, 1.6) }) {
            val first = mutableListOf(50.0)
            val second = mutableListOf(300.0)
            val edits = mutableListOf(KfEdit(m[0], first), KfEdit(m[1], second, 1.6f))
            editKeyframes(100, KfKeys.SCALE, edits)
            first[0] = 999.0
            second[0] = 999.0
            edits.clear()
        }
    }

    private fun queueDeleteKeyframes(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.deleteKeyframe", 2, { kf().isEmpty() }) {
            val list = m.toMutableList()
            deleteKeyframes(100, KfKeys.SCALE, list)
            if (o == Switch.BEFORE || o == Switch.MISSING) list.clear()
        }
    }

    private fun queueDeleteKeyframe(o: Switch) {
        val m = seedScale()
        queuedKeys(o, "effects.deleteKeyframe", changed = { kf().size == 1 }) {
            deleteKeyframe(100, KfKeys.SCALE, m[1])
        }
    }

    private fun queueAddLevel(o: Switch) =
        queuedKeys(o, "effects.setParam", changed = { kf(110, KfKeys.LEVEL).size == 1 }) {
            addLevelKey(110, 1f)
        }

    private fun queueMoveLevel(o: Switch) {
        val m = seedLevel()
        queuedKeys(o, "effects.moveKeyframe", changed = {
            kf(110, KfKeys.LEVEL).last().let { near(it.t, 1.6) && near(it.v.single(), -12.0) }
        }) { moveLevelKey(110, m[1], 1.6f, -12.0) }
    }

    private fun queueLevelLine(o: Switch) {
        val m = seedLevel()
        queuedKeys(o, "effects.setKeyframe", 2,
            { values(110, KfKeys.LEVEL) == listOf(-12.0, -12.0) }) {
            val keys = m.map { it to -12.0 }.toMutableList()
            setLevelLine(110, keys, -12.0)
            if (o == Switch.BEFORE || o == Switch.MISSING) keys.clear()
        }
    }

    private fun queueStaticLevel(o: Switch) =
        queuedKeys(o, "effects.setParam",
            changed = { near(film.clip(110).levelDb.toDouble(), -12.0) }) {
            setLevelLine(110, emptyList(), -12.0)
        }

    private fun queueDeleteLevel(o: Switch) {
        val m = seedLevel()
        queuedKeys(o, "effects.deleteKeyframe", changed = { kf(110, KfKeys.LEVEL).size == 1 }) {
            deleteLevelKey(110, m[1])
        }
    }

    private fun queueResetMotion(o: Switch) {
        film.run { toggleAnimation(100, KfKeys.SCALE, 0f) }
        film.run { setProps(100, x = 100f, y = 200f) }
        queuedKeys(o, "effects.toggleAnimation", changed = {
            kf().isEmpty() && film.clip(100).let {
                near(it.x!!.toDouble(), 640.0) && near(it.y!!.toDouble(), 360.0)
            }
        }) { resetMotion(100) }
    }
    @Test fun keysQueueToggleAnimationBefore() = queueToggleAnimation(Switch.BEFORE)
    @Test fun keysQueueToggleAnimationAfter() = queueToggleAnimation(Switch.AFTER)
    @Test fun keysQueueToggleAnimationMissing() = queueToggleAnimation(Switch.MISSING)
    @Test fun keysQueueToggleAnimationBroken() = queueToggleAnimation(Switch.BROKEN)

    @Test fun keysQueueToggleAnimationsBefore() = queueToggleAnimations(Switch.BEFORE)
    @Test fun keysQueueToggleAnimationsAfter() = queueToggleAnimations(Switch.AFTER)
    @Test fun keysQueueToggleAnimationsMissing() = queueToggleAnimations(Switch.MISSING)
    @Test fun keysQueueToggleAnimationsBroken() = queueToggleAnimations(Switch.BROKEN)

    @Test fun keysQueueToggleKeyframeBefore() = queueToggleKeyframe(Switch.BEFORE)
    @Test fun keysQueueToggleKeyframeAfter() = queueToggleKeyframe(Switch.AFTER)
    @Test fun keysQueueToggleKeyframeMissing() = queueToggleKeyframe(Switch.MISSING)
    @Test fun keysQueueToggleKeyframeBroken() = queueToggleKeyframe(Switch.BROKEN)

    @Test fun keysQueueZoomBefore() = queueZoom(Switch.BEFORE)
    @Test fun keysQueueZoomAfter() = queueZoom(Switch.AFTER)
    @Test fun keysQueueZoomMissing() = queueZoom(Switch.MISSING)
    @Test fun keysQueueZoomBroken() = queueZoom(Switch.BROKEN)

    @Test fun keysQueueMoveKeyframeBefore() = queueMoveKeyframe(Switch.BEFORE)
    @Test fun keysQueueMoveKeyframeAfter() = queueMoveKeyframe(Switch.AFTER)
    @Test fun keysQueueMoveKeyframeMissing() = queueMoveKeyframe(Switch.MISSING)
    @Test fun keysQueueMoveKeyframeBroken() = queueMoveKeyframe(Switch.BROKEN)

    @Test fun keysQueueInterpolationBefore() = queueInterpolation(Switch.BEFORE)
    @Test fun keysQueueInterpolationAfter() = queueInterpolation(Switch.AFTER)
    @Test fun keysQueueInterpolationMissing() = queueInterpolation(Switch.MISSING)
    @Test fun keysQueueInterpolationBroken() = queueInterpolation(Switch.BROKEN)

    @Test fun keysQueueEaseBefore() = queueEase(Switch.BEFORE)
    @Test fun keysQueueEaseAfter() = queueEase(Switch.AFTER)
    @Test fun keysQueueEaseMissing() = queueEase(Switch.MISSING)
    @Test fun keysQueueEaseBroken() = queueEase(Switch.BROKEN)

    @Test fun keysQueueEasesBefore() = queueEases(Switch.BEFORE)
    @Test fun keysQueueEasesAfter() = queueEases(Switch.AFTER)
    @Test fun keysQueueEasesMissing() = queueEases(Switch.MISSING)
    @Test fun keysQueueEasesBroken() = queueEases(Switch.BROKEN)

    @Test fun keysQueueInfluenceBefore() = queueInfluence(Switch.BEFORE)
    @Test fun keysQueueInfluenceAfter() = queueInfluence(Switch.AFTER)
    @Test fun keysQueueInfluenceMissing() = queueInfluence(Switch.MISSING)
    @Test fun keysQueueInfluenceBroken() = queueInfluence(Switch.BROKEN)

    @Test fun keysQueueKeyframeValueBefore() = queueKeyframeValue(Switch.BEFORE)
    @Test fun keysQueueKeyframeValueAfter() = queueKeyframeValue(Switch.AFTER)
    @Test fun keysQueueKeyframeValueMissing() = queueKeyframeValue(Switch.MISSING)
    @Test fun keysQueueKeyframeValueBroken() = queueKeyframeValue(Switch.BROKEN)

    @Test fun keysQueueEditKeyframesBefore() = queueEditKeyframes(Switch.BEFORE)
    @Test fun keysQueueEditKeyframesAfter() = queueEditKeyframes(Switch.AFTER)
    @Test fun keysQueueEditKeyframesMissing() = queueEditKeyframes(Switch.MISSING)
    @Test fun keysQueueEditKeyframesBroken() = queueEditKeyframes(Switch.BROKEN)

    @Test fun keysQueueDeleteKeyframesBefore() = queueDeleteKeyframes(Switch.BEFORE)
    @Test fun keysQueueDeleteKeyframesAfter() = queueDeleteKeyframes(Switch.AFTER)
    @Test fun keysQueueDeleteKeyframesMissing() = queueDeleteKeyframes(Switch.MISSING)
    @Test fun keysQueueDeleteKeyframesBroken() = queueDeleteKeyframes(Switch.BROKEN)

    @Test fun keysQueueDeleteKeyframeBefore() = queueDeleteKeyframe(Switch.BEFORE)
    @Test fun keysQueueDeleteKeyframeAfter() = queueDeleteKeyframe(Switch.AFTER)
    @Test fun keysQueueDeleteKeyframeMissing() = queueDeleteKeyframe(Switch.MISSING)
    @Test fun keysQueueDeleteKeyframeBroken() = queueDeleteKeyframe(Switch.BROKEN)

    @Test fun keysQueueAddLevelBefore() = queueAddLevel(Switch.BEFORE)
    @Test fun keysQueueAddLevelAfter() = queueAddLevel(Switch.AFTER)
    @Test fun keysQueueAddLevelMissing() = queueAddLevel(Switch.MISSING)
    @Test fun keysQueueAddLevelBroken() = queueAddLevel(Switch.BROKEN)

    @Test fun keysQueueMoveLevelBefore() = queueMoveLevel(Switch.BEFORE)
    @Test fun keysQueueMoveLevelAfter() = queueMoveLevel(Switch.AFTER)
    @Test fun keysQueueMoveLevelMissing() = queueMoveLevel(Switch.MISSING)
    @Test fun keysQueueMoveLevelBroken() = queueMoveLevel(Switch.BROKEN)

    @Test fun keysQueueLevelLineBefore() = queueLevelLine(Switch.BEFORE)
    @Test fun keysQueueLevelLineAfter() = queueLevelLine(Switch.AFTER)
    @Test fun keysQueueLevelLineMissing() = queueLevelLine(Switch.MISSING)
    @Test fun keysQueueLevelLineBroken() = queueLevelLine(Switch.BROKEN)

    @Test fun keysQueueStaticLevelBefore() = queueStaticLevel(Switch.BEFORE)
    @Test fun keysQueueStaticLevelAfter() = queueStaticLevel(Switch.AFTER)
    @Test fun keysQueueStaticLevelMissing() = queueStaticLevel(Switch.MISSING)
    @Test fun keysQueueStaticLevelBroken() = queueStaticLevel(Switch.BROKEN)

    @Test fun keysQueueDeleteLevelBefore() = queueDeleteLevel(Switch.BEFORE)
    @Test fun keysQueueDeleteLevelAfter() = queueDeleteLevel(Switch.AFTER)
    @Test fun keysQueueDeleteLevelMissing() = queueDeleteLevel(Switch.MISSING)
    @Test fun keysQueueDeleteLevelBroken() = queueDeleteLevel(Switch.BROKEN)

    @Test fun keysQueueResetMotionBefore() = queueResetMotion(Switch.BEFORE)
    @Test fun keysQueueResetMotionAfter() = queueResetMotion(Switch.AFTER)
    @Test fun keysQueueResetMotionMissing() = queueResetMotion(Switch.MISSING)
    @Test fun keysQueueResetMotionBroken() = queueResetMotion(Switch.BROKEN)

    private fun queueTrim(order: Switch) {
        val old = film.ui(100)
        queuedEdit(order, "timeline.trim", { trim(old, old.copy(length = 1f), true) }) {
            film.clip(100).duration == 1.0 && film.caption(401).start == 1f
        }
    }

    private fun queueSync(order: Switch) {
        queuedCommand(order, "clip.synchronize") {
            val input = mutableListOf(110L, 111L)
            syncByAudio(input)
            if (order == Switch.BEFORE || order == Switch.MISSING) input.clear()
        }
        if (order != Switch.AFTER) {
            assertEquals("[110,111]", film.engine.calls("clip.synchronize").single().getJSONArray("clips").toString())
        }
    }

    private enum class SourceAction(val command: String) {
        INSERT("source.insert"), OVERWRITE("source.overwrite"), CONNECT("timeline.place"), REPLACE("timeline.place")
    }

    private fun queueSource(order: Switch, op: SourceAction) {
        val a = film.controller.currentId
        val done = mutableListOf<String>()
        val desk = K75ControllerDesk(film)
        try {
            val complete = { done.add(film.controller.currentId); Unit }
            queuedEdit(order, op.command, {
                when (op) {
                    SourceAction.INSERT -> editFromSource(1, 2.0, false, complete)
                    SourceAction.OVERWRITE -> editFromSource(2, 0.0, true, complete)
                    SourceAction.CONNECT -> connectFromSource(1, 0.52, complete)
                    SourceAction.REPLACE -> replaceFromSource(2, 1.0, complete)
                }
            }) { film.seq.video.any { t -> t.clips.any { it.id !in listOf(100L, 101L) } } }
            assertEquals(if (order == Switch.AFTER) emptyList() else listOf(a), done)
        } finally {
            desk.close()
        }
    }

    private fun queueMagneticPlan(order: Switch, withSide: Boolean) {
        val visits = mutableListOf<String>()
        val a = film.controller.currentId
        queuedPrepared(order, "timeline.move", {
            val plan: (MagTimeline) -> MPlan? = { visits += film.controller.currentId; null }
            if (withSide) magnetic("test", MagSide() to MagSide(), plan)
            else magnetic("test", plan)
        }, ::copyCurrentTo, calls = 0) { film.controller.currentId in visits }
        assertEquals(if (order == Switch.AFTER) emptyList() else listOf(a), visits)
    }

    @Test fun sourceQueueRippleBefore() = queueTrim(Switch.BEFORE)
    @Test fun sourceQueueRippleAfter() = queueTrim(Switch.AFTER)
    @Test fun sourceQueueRippleMissing() = queueTrim(Switch.MISSING)
    @Test fun sourceQueueRippleBroken() = queueTrim(Switch.BROKEN)

    @Test fun sourceQueueSyncBefore() = queueSync(Switch.BEFORE)
    @Test fun sourceQueueSyncAfter() = queueSync(Switch.AFTER)
    @Test fun sourceQueueSyncMissing() = queueSync(Switch.MISSING)
    @Test fun sourceQueueSyncBroken() = queueSync(Switch.BROKEN)

    @Test fun sourceQueuePlanBefore() = queueMagneticPlan(Switch.BEFORE, false)
    @Test fun sourceQueuePlanAfter() = queueMagneticPlan(Switch.AFTER, false)
    @Test fun sourceQueuePlanMissing() = queueMagneticPlan(Switch.MISSING, false)
    @Test fun sourceQueuePlanBroken() = queueMagneticPlan(Switch.BROKEN, false)

    @Test fun sourceQueueSideBefore() = queueMagneticPlan(Switch.BEFORE, true)
    @Test fun sourceQueueSideAfter() = queueMagneticPlan(Switch.AFTER, true)
    @Test fun sourceQueueSideMissing() = queueMagneticPlan(Switch.MISSING, true)
    @Test fun sourceQueueSideBroken() = queueMagneticPlan(Switch.BROKEN, true)

    @Test fun sourceQueueInsertBefore() = queueSource(Switch.BEFORE, SourceAction.INSERT)
    @Test fun sourceQueueInsertAfter() = queueSource(Switch.AFTER, SourceAction.INSERT)
    @Test fun sourceQueueInsertMissing() = queueSource(Switch.MISSING, SourceAction.INSERT)
    @Test fun sourceQueueInsertBroken() = queueSource(Switch.BROKEN, SourceAction.INSERT)

    @Test fun sourceQueueOverwriteBefore() = queueSource(Switch.BEFORE, SourceAction.OVERWRITE)
    @Test fun sourceQueueOverwriteAfter() = queueSource(Switch.AFTER, SourceAction.OVERWRITE)
    @Test fun sourceQueueOverwriteMissing() = queueSource(Switch.MISSING, SourceAction.OVERWRITE)
    @Test fun sourceQueueOverwriteBroken() = queueSource(Switch.BROKEN, SourceAction.OVERWRITE)

    @Test fun sourceQueueConnectBefore() = queueSource(Switch.BEFORE, SourceAction.CONNECT)
    @Test fun sourceQueueConnectAfter() = queueSource(Switch.AFTER, SourceAction.CONNECT)
    @Test fun sourceQueueConnectMissing() = queueSource(Switch.MISSING, SourceAction.CONNECT)
    @Test fun sourceQueueConnectBroken() = queueSource(Switch.BROKEN, SourceAction.CONNECT)

    @Test fun sourceQueueReplaceBefore() = queueSource(Switch.BEFORE, SourceAction.REPLACE)
    @Test fun sourceQueueReplaceAfter() = queueSource(Switch.AFTER, SourceAction.REPLACE)
    @Test fun sourceQueueReplaceMissing() = queueSource(Switch.MISSING, SourceAction.REPLACE)
    @Test fun sourceQueueReplaceBroken() = queueSource(Switch.BROKEN, SourceAction.REPLACE)

    private fun queuedSettings(order: Switch) = queuedEdit(
        order,
        "sequence.settings",
        { setSequenceSettings(1000, 1500, 50.0, null) },
    ) {
        film.controller.snapshot.sequence?.let { it.width == 1000 && it.height == 1500 } == true
    }

    private fun queuedSrt(order: Switch) {
        val file = java.io.File.createTempFile("captions-", ".srt", film.context.cacheDir)
        try {
            file.writeText("1\n00:00:00,000 --> 00:00:01,000\nHej\n")
            queuedCommand(order, "captions.import") { importCaptionsFrom(android.net.Uri.fromFile(file)) }
        } finally {
            file.delete()
        }
    }

    @Test fun formatRefitDoesNotAddUndoInAnotherProject() {
        film.write("other")
        film.run {
            openProject("other")
            refitToFrame(true, false)
        }
        assertEquals("other", film.controller.currentId)
        assertFalse(film.state.canUndo)
        film.run { refitToFrame(true, false) }
        assertTrue(film.state.canUndo)
    }

    @Test fun formatSettingsBefore() = queuedSettings(Switch.BEFORE)
    @Test fun formatSettingsAfter() = queuedSettings(Switch.AFTER)
    @Test fun formatSettingsMissing() = queuedSettings(Switch.MISSING)
    @Test fun formatSettingsBroken() = queuedSettings(Switch.BROKEN)

    @Test fun formatSrtBefore() = queuedSrt(Switch.BEFORE)
    @Test fun formatSrtAfter() = queuedSrt(Switch.AFTER)
    @Test fun formatSrtMissing() = queuedSrt(Switch.MISSING)
    @Test fun formatSrtBroken() = queuedSrt(Switch.BROKEN)
}
