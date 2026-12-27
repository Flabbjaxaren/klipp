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
import se.gendut.klipp.engine.PasteWhat

/** Copy and paste, attributes, tracks and the edits of several things at once: all of an edit, or none of it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75ControllerClipboardTest {
    @get:Rule val fx = ProjectCoverageFixture()
    private lateinit var desk: K75ControllerDesk

    @Before fun setUp() { desk = K75ControllerDesk(fx) }
    @After fun tearDown() = desk.close()

    private fun said() = fx.messages.toList().also { fx.messages.clear() }
    private fun starts(track: Int = 0) = fx.seq.video[track].clips.map { it.start }.sorted()

    // ---------------------------------------------------------------- copy and paste

    @Test fun aClipIsPastedWithItsSoundAndItsLook() {
        desk.openFilm()
        val copied = ArrayList<Long>()
        val pasted = HashMap<Long, Long>()
        fx.controller.onCopied = { copied += it }
        fx.controller.onPasted = { pasted += it }
        fx.run { copyClips(listOf(100)) }
        assertEquals(listOf(100L, 110L), copied)
        assertEquals(listOf(Str.p(R.plurals.clipboard_copied, 1, 1)), said())
        assertEquals(2, fx.state.clipboard!!.count)
        assertTrue(fx.state.clipboard!!.picture && fx.state.clipboard!!.sound)
        fx.state.playhead = 5f
        fx.run { pasteClips(5.013, false) }
        assertEquals("on a whole frame", listOf(0.0, 2.0, 5.0), starts())
        assertEquals("the copies are the originals'", setOf(100L, 110L), pasted.values.toSet())
        assertTrue(pasted.keys.all { fx.clip(it).start == 5.0 })
        assertEquals("the playhead stays where it was pasted", 5f, fx.state.playhead, 0f)
        assertEquals(1, fx.steps)
        val (v, a) = pasted.keys.map { fx.clip(it).link }
        assertNotNull(v)
        assertEquals(v, a)
        assertFalse("a pair of their own", v == fx.clip(100).link)
    }

    @Test fun aPasteGoesOverOrInBetween() {
        desk.openFilm()
        fx.run { copyClips(listOf(100)) }
        fx.oneStep { pasteClips(2.0, true) }
        assertEquals("the rest later", 4.0, fx.clip(101).start, 0.0)
        assertEquals(Str.t(R.string.projectcontroller_undo_paste_insert), fx.engine.labels.last())
        fx.run { undo(); clearRedo() }
        fx.oneStep { pasteClips(2.0, false) }
        assertEquals("cut from its start", 4.0, fx.clip(101).start, 0.0)
        assertEquals(1.0, fx.clip(101).duration, 1e-9)
        assertEquals(3.0, fx.clip(101).sourceIn, 1e-9)
        fx.run { undo(); clearRedo() }
        fx.engine.refuse("edit.paste", "no")
        fx.refused("no") { pasteClips(-3.0, false) }
        fx.engine.refuse("playhead.set", "stuck")
        fx.refused("stuck") { pasteClips(2.0, true) }
    }

    @Test fun nothingIsCopiedOrPastedWithoutClips() {
        desk.openFilm()
        val before = fx.seq
        fx.run { pasteClips(1.0, false); copyClips(emptyList()); pasteAttributes(listOf(100), PasteWhat(opacity = true)) }
        fx.state.magnetic = true
        fx.run { copyClips(listOf(100)) }
        assertEquals(0, fx.controller.copied.size)
        fx.state.magnetic = false
        fx.run { copyClips(listOf(100)) }
        said()
        fx.state.magnetic = true
        fx.run { pasteClips(1.0, false) }
        fx.state.magnetic = false
        assertEquals(before, fx.seq)
        for (command in listOf("timeline.select", "edit.copy")) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command") { copyClips(listOf(101)) }
            fx.engine.accept()
        }
        assertEquals("the clips copied before are still there", listOf(100L, 110L), fx.controller.copied.map { it.clip.id })
    }

    @Test fun aTrackDeletedSinceTheCopyIsMadeAgain() {
        desk.openFilm { clips(it, "video", 1).put(clip(120, 2, 0.0, 1.0)) }
        fx.run { copyClips(listOf(120)) }
        fx.run { remove(120, false) }
        fx.run { deleteTrack(ProjectCoverageFilm.V2) }
        assertEquals(1, fx.seq.video.size)
        said()
        fx.engine.refuse("edit.paste", "no")
        fx.refused("no") { pasteClips(1.0, false) }
        fx.engine.accept()
        val pasted = HashMap<Long, Long>()
        fx.controller.onPasted = { pasted += it }
        fx.oneStep { pasteClips(1.0, false) }
        assertEquals(listOf(1.0), starts(1))
        assertEquals("the film on V1 is not written over", listOf(0.0, 2.0), starts())
        assertEquals(listOf(120L), pasted.values.distinct())
        // V2 is another track now than the one it was copied from
        fx.refused(Str.t(R.string.clipboard_tracks_changed)) { pasteClips(3.0, false) }
    }

    // ---------------------------------------------------------------- attributes

    private class Look(val source: Long?, val targets: List<Long>, val what: PasteWhat, val step: Long?)

    @Test fun attributesGoOntoTheChosenClips() {
        desk.openFilm { clips(it, "video", 0).getJSONObject(0).put("opacity", 40.0).put("scale", 150.0) }
        val looks = ArrayList<Look>()
        fx.controller.onAttributes = { s, t, w, step -> looks += Look(s, t, w, step) }
        fx.run { copyClips(listOf(100)) }
        fx.oneStep { pasteAttributes(listOf(101, 111), PasteWhat(opacity = true, color = true)) }
        assertEquals(40.0, fx.clip(101).opacity, 0.0)
        assertEquals("not asked for", 100.0, fx.clip(101).scale, 0.0)
        val look = looks.single()
        assertEquals(100L, look.source)
        assertEquals("only the picture has a grade", listOf(101L), look.targets)
        assertNotNull("undone with the engine's step", look.step)
        looks.clear()
        val steps = fx.steps
        fx.run { pasteAttributes(listOf(101), PasteWhat(picture = true)) }
        assertEquals("nothing in the engine", steps, fx.steps)
        assertNull(looks.single().step)
        looks.clear()
        fx.run { pasteAttributes(listOf(101), PasteWhat()); pasteAttributes(emptyList(), PasteWhat(color = true)); pasteAttributes(listOf(111), PasteWhat(color = true)) }
        assertEquals("a sound has no grade", 0, looks.size)
        fx.engine.refuse("edit.pasteAttributes", "no")
        fx.refused("no") { pasteAttributes(listOf(101), PasteWhat(motion = true, color = true)) }
        assertEquals("all of it or none", 0, looks.size)
    }

    @Test fun soundEffectsTakeTheReceivingClipsPlace() {
        fun fx1(id: String) = JSONArray().put(JSONObject().put("i", 0).put("id", id).put("on", true).put("p", JSONObject()))
        desk.openFilm { c -> clips(c, "audio", 0).let { it.getJSONObject(0).put("afx", fx1("reverb")); it.getJSONObject(1).put("afx", fx1("echo")) } }
        fun named(p: JSONObject, c: JSONObject) = p.getJSONArray("clips").getLong(0).let { id -> K75ControllerDesk.objs(clips(c, "audio", 0)).first { it.getLong("id") == id } }
        desk.answer("edit.removeAttributes") { p, c -> if (p.getBoolean("effects")) named(p, c).put("afx", JSONArray()); null }
        desk.answer("edit.pasteAttributes") { p, c ->
            if (p.getBoolean("effects")) named(p, c).getJSONArray("afx").let { it.put(clips(c, "audio", 0).getJSONObject(0).getJSONArray("afx").getJSONObject(0)) }
            null
        }
        fx.run { copyClips(listOf(110)) }
        assertTrue(fx.state.clipboard!!.soundFx)
        fx.oneStep { pasteAttributes(listOf(111), PasteWhat(soundFx = true)) }
        assertEquals("in its place, not beside it", listOf("reverb"), fx.clip(111).afx.map { it.id })
        fx.run { undo(); clearRedo() }
        fx.engine.refuse("edit.pasteAttributes", "no")
        fx.refused("no") { pasteAttributes(listOf(111), PasteWhat(soundFx = true)) }
        assertEquals("its own are back", listOf("echo"), fx.clip(111).afx.map { it.id })
        fx.engine.accept()
        fx.engine.refuse("edit.removeAttributes", "busy")
        fx.refused("busy") { pasteAttributes(listOf(111), PasteWhat(soundFx = true)) }
    }

    // ---------------------------------------------------------------- tracks

    @Test fun tracksAreAddedUpToTheLimitAndDeletedEmpty() {
        desk.openFilm()
        fx.oneStep { addTrack(TrackKind.VIDEO) }
        fx.oneStep { addTrack(TrackKind.AUDIO) }
        assertEquals(3 to 3, fx.seq.video.size to fx.seq.audio.size)
        fx.run { repeat(MAX_AUDIO_TRACKS) { addTrack(TrackKind.VIDEO); addTrack(TrackKind.AUDIO) } }
        assertEquals(MAX_VIDEO_TRACKS to MAX_AUDIO_TRACKS, fx.seq.video.size to fx.seq.audio.size)
        val v1 = fx.state.tracks.indexOfFirst { it.id == 10L }
        val v2 = fx.state.tracks.indexOfFirst { it.id == 11L }
        val a2 = fx.state.tracks.indexOfFirst { it.id == 21L }
        val steps = fx.steps
        fx.run { deleteTrack(v1); deleteTrack(99) }
        assertEquals("one with clips stays", steps, fx.steps)
        // (from the lowest row up: the rows above keep their places)
        fx.run { deleteTrack(a2) }
        fx.run { deleteTrack(v2) }
        assertEquals(steps + 2, fx.steps)
        assertTrue(fx.seq.video.none { it.id == 11L } && fx.seq.audio.none { it.id == 21L })
        fx.run { clearRedo() }
        fx.engine.refuse("sequence.deleteTracks", "Track is locked")
        fx.refused(Str.t(R.string.projectcontroller_track_locked)) { deleteTrack(0) }
    }

    @Test fun aCutThroughTheTracksKeepsPictureAndSoundTogether() {
        desk.openFilm()
        val split = HashMap<Long, List<Long>>()
        fx.controller.onSplit = { old, new -> split[old] = new }
        fx.oneStep { razorTracks(1f, listOf(ProjectCoverageFilm.V1, ProjectCoverageFilm.A1, ProjectCoverageFilm.V2)) }
        fx.run { undo(); clearRedo() }
        split.clear()
        fx.run { razorTracks(1f, listOf(ProjectCoverageFilm.V1, ProjectCoverageFilm.A1)) }
        val v = split.getValue(100).single(); val a = split.getValue(110).single()
        assertNotNull(fx.clip(v).link)
        assertEquals(fx.clip(v).link, fx.clip(a).link)
        assertEquals(500L, fx.clip(100).link)
        said()
        fx.run { razorTracks(1f, listOf(ProjectCoverageFilm.V2)) }
        assertEquals("nothing there", listOf("nothing to cut there"), said())
    }

    @Test fun aSplitKeepsTheClipAndSaysWhatIsNew() {
        desk.openFilm()
        val new = ArrayList<Long>()
        fx.controller.onSplit = { old, ids -> assertEquals(true, old in setOf(101L, 111L)); new += ids }
        fx.run { split(101, 3f) }
        assertEquals(listOf(0.0, 2.0, 3.0), starts())
        assertTrue(fx.seq.video[0].clips.single { it.start == 3.0 }.id in new)
        fx.run { clearRedo() }
        fx.refused("nothing to cut there") { split(101, 9f) }
    }

    // ---------------------------------------------------------------- several things at once

    @Test fun clipsAndCaptionsMoveTogetherOrNotAtAll() {
        desk.openFilm()
        fx.oneStep { moveGroup(listOf(Triple(fx.ui(101), 6f, ProjectCoverageFilm.V1), Triple(fx.ui(111), 6f, ProjectCoverageFilm.A1)), false, listOf(401), 4f) }
        assertEquals(6.0, fx.clip(101).start, 0.0)
        assertEquals(6.0, fx.clip(111).start, 0.0)
        assertEquals(6f, fx.caption(401).start, 1e-3f)
        fx.oneStep { moveGroup(emptyList(), false, listOf(401), -1f) }
        assertEquals(5f, fx.caption(401).start, 1e-3f)
        for (command in listOf("captions.move", "timeline.move")) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command") { moveGroup(listOf(Triple(fx.ui(101), 8f, ProjectCoverageFilm.V1)), false, listOf(401), 2f) }
            fx.engine.accept()
        }
    }

    @Test fun clipsAndCaptionsGoTogetherOrNotAtAll() {
        desk.openFilm()
        for (command in listOf("captions.delete", "edit.rippleDelete")) {
            fx.engine.refuse(command, "no: $command")
            fx.refused("no: $command") { removeWithCaptions(listOf(100, 110), listOf(400), true) }
            fx.engine.accept()
        }
        fx.oneStep { removeWithCaptions(listOf(100, 110), listOf(400), true) }
        assertEquals(listOf(0.0), starts())
        assertEquals(listOf(401L to 0f), fx.state.captions.map { it.id to it.start })
        fx.run { deleteCaptions(emptyList()); deleteCaptions(listOf(401)) }
        assertTrue(fx.state.captions.isEmpty())
    }

    @Test fun aRippleASyncLockStopsLeavesTheGap() {
        desk.openFilm()
        fx.engine.refuse("edit.rippleDelete", "a sync-locked track is in the way")
        fx.run { remove(100, true) }
        assertFalse(fx.has(100))
        assertEquals("nothing after it moves", 2.0, fx.clip(101).start, 0.0)
        assertEquals(listOf(Str.t(R.string.projectcontroller_gap_left_sync)), said())
        fx.run { remove(101, true) }
        assertEquals("the last one leaves no gap to speak of", emptyList<String>(), said())
        assertTrue(fx.seq.video[0].clips.isEmpty())
    }

    @Test fun clipsAreLinedUpByTheirSound() {
        desk.openFilm()
        var answer = JSONObject()
        fx.engine.answer("clip.synchronize") { answer }
        fun sync(a: JSONObject): List<String> { answer = a; said(); fx.run { syncByAudio(listOf(110, 111)) }; return said() }
        fun one(key: String) = JSONObject().put(key, JSONArray().put("Beach"))
        fx.run { syncByAudio(listOf(110)) }
        assertEquals("one clip has nothing to match", 0, fx.engine.calls("clip.synchronize").size)
        assertEquals(listOf(Str.t(R.string.projectcontroller_sync_unsure, "”Beach”")), sync(one("unreliable")))
        assertEquals(listOf(Str.t(R.string.projectcontroller_sync_reversed, "”Beach”")), sync(one("reversed")))
        assertEquals(listOf(Str.t(R.string.projectcontroller_sync_would_cover, "Beach")), sync(one("covers")))
        assertEquals(listOf(Str.t(R.string.projectcontroller_sync_nothing)), sync(JSONObject()))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_synced, 1, 1)), sync(JSONObject().put("moved", 1)))
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_synced, 1, 1) + ". " + Str.t(R.string.projectcontroller_sync_trimmed, "”Beach”")), sync(one("trimmed").put("moved", 1)))
        fx.engine.refuse("clip.synchronize", "no sound")
        fx.refused(Str.t(R.string.projectcontroller_sync_failed, "no sound")) { syncByAudio(listOf(110, 111)) }
    }

    @Test fun theFrameIsChangedOnlyIfTheEngineTakesIt() {
        desk.openFilm()
        fx.engine.refuse("sequence.settings", "no")
        fx.refused(Str.t(R.string.projectcontroller_change_failed, "no")) { setSequenceSettings(1920, 1080, 50.0, 44_100) }
        fx.engine.accept()
        fx.run { setSequenceSettings(1920, 1080, 50.0, 44_100) }
        assertEquals(listOf(1920, 1080, 44_100), listOf(fx.seq.width, fx.seq.height, fx.seq.sampleRate))
        assertEquals(50.0, fx.controller.snapshot.fps, 0.0)
        assertEquals(Str.t(R.string.projectcontroller_sequence_now, 1920, 1080, "50"), said().last())
    }

    @Test fun markersAreFoundWithinHalfAFrame() {
        desk.openFilm()
        fx.run { addMarker(1.01f); addMarker(3f) }
        assertEquals("on a frame", listOf(1f, 3f), fx.state.markers)
        fx.run { removeMarker(1.1f) }
        assertEquals("not that one", 2, fx.state.markers.size)
        fx.run { removeMarker(1f) }
        assertEquals(listOf(3f), fx.state.markers)
        fx.oneStep { clearMarkers() }
        assertTrue(fx.state.markers.isEmpty())
    }

    @Test fun onlyTheNamedClipsAreTurnedOff() {
        desk.openFilm()
        fx.oneStep { toggleEnabled(listOf(100)) }
        assertFalse(fx.clip(100).enabled)
        assertTrue("its sound is still on", fx.clip(110).enabled)
        fx.oneStep { setGrouped(listOf(100, 101), true) }
        assertNotNull(fx.clip(100).group)
        assertEquals(fx.clip(100).group, fx.clip(111).group)
        fx.oneStep { setGrouped(listOf(100, 101), false) }
        assertNull(fx.clip(101).group)
        val steps = fx.steps
        fx.run { toggleEnabled(emptyList()); setGrouped(emptyList(), true); setLabel(emptyList(), null) }
        assertEquals(steps, fx.steps)
    }
}
