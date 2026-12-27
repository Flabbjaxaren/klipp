package se.gendut.klipp

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.K75SoundFilm.PARKED
import se.gendut.klipp.K75SoundFilm.SONG
import se.gendut.klipp.K75SoundFilm.SONG_NAME
import se.gendut.klipp.K75SoundFilm.clip
import se.gendut.klipp.K75SoundFilm.track
import se.gendut.klipp.engine.SoundFx
import se.gendut.klipp.engine.secToTicks
import java.io.File

/** A recording or a sound effect put on the timeline: which track, one step, and nothing left behind when it fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75SoundPlacementTest {
    @get:Rule val film = ProjectCoverageFixture()

    private fun take(name: String = "take.wav", folder: String = "takes"): File = File(film.context.filesDir, "$folder/$name").apply {
        parentFile!!.mkdirs()
        writeBytes(SoundFx.wavHeader(96_000, 48_000, 1) + ByteArray(96_000))
    }

    /** The film with a third audio track where the song's clip is parked at 100 s. */
    private fun open(songSeconds: Double = 6.0, change: (JSONObject) -> Unit = {}) {
        film.openSoundFilm(songSeconds = songSeconds) { c -> c.k75Audio().put(track(22, "A3", clip(PARKED, 100.0, 2.0))); change(c) }
        film.placesParkedClip()
    }

    private fun trackOf(id: Long) = film.seq.audio.indexOfFirst { t -> t.clips.any { it.id == id } }
    private fun songName() = film.controller.snapshot.media.first { it.id == SONG }.name

    @Test fun aRecordingIsPlacedNamedAndUndoneAsOneStep() {
        open()
        val f = take()
        film.oneStep { placeRecording(f, 1.0, 1, "Röst 1") }
        assertEquals(1, trackOf(PARKED))
        assertEquals(1.0, film.clip(PARKED).start, 1e-6)
        assertEquals("Röst 1", songName())
        assertEquals(Uri.fromFile(f), film.controller.originalUriOf(SONG))
        assertEquals(Str.t(R.string.projectcontroller_voiceover_placed, 2), film.messages.first())
        assertEquals(Str.t(R.string.projectcontroller_undo_voiceover), film.engine.labels.last())
        val p = film.engine.calls("timeline.place").single()
        assertEquals("A2" to false, p.getString("track") to p.getBoolean("video"))
        assertTrue("no lead to cut", film.engine.calls("project.setMarks").isEmpty())
    }

    @Test fun whatWasRecordedBeforeTheFilmMovedIsCutOff() {
        open()
        var markedAtPlacing = -1.0
        val e = film.engine
        e.answer("timeline.place") { p ->
            val media = JSONObject(e.snapshot()).getJSONArray("media")
            markedAtPlacing = (0 until media.length()).map { media.getJSONObject(it) }.first { it.getLong("id") == SONG }.optDouble("markIn", -1.0)
            e.must("timeline.move", JSONObject().put("moves", JSONArray().put(JSONObject().put("clip", PARKED).put("track", p.getString("track")).put("time", p.getLong("time")))).put("linked", false))
            JSONObject()
        }
        film.run { placeRecording(take(), 1.0, 1, "Röst", lead = 0.5) }
        assertEquals(0.5, markedAtPlacing, 1e-9)
        val marks = e.calls("project.setMarks")
        assertEquals(listOf(secToTicks(0.5), null), marks.map { if (it.isNull("in")) null else it.getLong("in") })
        assertNull("the file's own marks are clear again", film.controller.snapshot.media.first { it.id == SONG }.markIn)
    }

    @Test fun aLeadAsLongAsTheTakeIsNotCut() {
        open(songSeconds = 0.55)
        film.run { placeRecording(take(), 1.0, 1, "Röst", lead = 0.5) }
        assertTrue(film.engine.calls("project.setMarks").isEmpty())
        assertEquals(1, trackOf(PARKED))
    }

    @Test fun aRefusedPlaceTakesTheImportBack() {
        open()
        film.engine.refuse("timeline.place", "no room there")
        film.refused(Str.t(R.string.projectcontroller_voiceover_failed, "no room there")) { placeRecording(take(), 1.0, 1, "Röst") }
        assertEquals("not renamed", SONG_NAME, songName())
        assertNull(film.controller.originalUriOf(SONG))
        assertTrue("the take itself stays", File(film.context.filesDir, "takes/take.wav").exists())
        film.engine.accept()
        film.run { placeRecording(take(), 1.0, 1, "Röst") }
        assertEquals("and can be placed after", 1, trackOf(PARKED))
    }

    @Test fun anImportThatGivesNothingIsAFailure() {
        open()
        film.engine.answer("file.import") { JSONObject() }
        film.refused(Str.t(R.string.projectcontroller_sound_failed, "the import produced no clip")) { placeSound(take(), 1.0, 1.0, "Whoosh") }
        assertTrue(film.engine.calls("timeline.place").isEmpty())
        film.engine.refuse("file.import", "unknown format")
        film.refused(Str.t(R.string.projectcontroller_sound_failed, "unknown format")) { placeSound(take(), 1.0, 1.0, "Whoosh") }
    }

    @Test fun aFileThatIsGoneIsNeverImported() {
        open()
        val before = film.seq
        film.run { placeRecording(File(film.context.filesDir, "takes/gone.wav"), 1.0, 1, "Röst") }
        assertEquals(before, film.seq)
        assertTrue(film.engine.calls("file.import").isEmpty())
        val said = film.messages.single()
        assertTrue(said, said.startsWith(Str.t(R.string.projectcontroller_voiceover_failed, "|").substringBefore('|')))
    }

    // ---- which track a sound effect goes on

    @Test fun aSoundGoesOnTheFirstFreeTrackBelowTheDialogue() {
        open()
        film.run { placeSound(take(), 1.0, 2.0, "Whoosh") }
        assertEquals(1, trackOf(PARKED))
        assertEquals(listOf(Str.t(R.string.projectcontroller_sound_placed, 2)), film.messages.toList())
        assertEquals(Str.t(R.string.projectcontroller_undo_sound), film.engine.labels.last())
    }

    @Test fun aTakenTrackIsPassedOver() {
        open { it.k75Track(1).k75Add(clip(200, 0.0, 5.0, item = 2)) }
        film.run { placeSound(take(), 1.0, 2.0, "Whoosh") }
        assertEquals(2, trackOf(PARKED))
        assertEquals("the sound there is whole", 5.0, film.clip(200).duration, 1e-6)
    }

    @Test fun aLockedTrackIsPassedOver() {
        open { it.k75Track(1).put("locked", true) }
        film.run { placeSound(take(), 1.0, 2.0, "Whoosh") }
        assertEquals(2, trackOf(PARKED))
        assertEquals(listOf(Str.t(R.string.projectcontroller_sound_placed, 3)), film.messages.toList())
    }

    @Test fun withEveryTrackLockedNothingIsImported() {
        open { c -> for (i in 0..2) c.k75Track(i).put("locked", true) }
        film.refused(Str.t(R.string.projectcontroller_sound_all_locked)) { placeSound(take(), 1.0, 2.0, "Whoosh") }
        assertTrue(film.engine.calls("file.import").isEmpty())
    }

    // ---- the magnetic timeline: connected below the storyline

    @Test fun magneticASoundIsConnectedWhereItCoversNothing() {
        open { it.k75Track(1).k75Add(clip(200, 0.0, 5.0, item = 2)) }
        film.state.magnetic = true
        film.run { placeRecording(take(), 1.0, 1, "Röst") }
        assertEquals("A2 is taken: A3, whatever was asked for", 2, trackOf(PARKED))
        val p = film.engine.calls("timeline.place").single()
        assertEquals("A3" to false, p.getString("audioTrack") to p.getBoolean("video"))
        assertEquals(5.0, film.clip(200).duration, 1e-6)
    }

    @Test fun magneticANewTrackIsMadeWhenTheOthersAreTaken() {
        open { c -> c.k75Track(1).k75Add(clip(200, 0.0, 5.0, item = 2)); c.k75Track(2).k75Add(clip(300, 0.0, 5.0, item = 2)) }
        film.state.magnetic = true
        film.oneStep { placeSound(take(), 1.0, 2.0, "Whoosh") }
        assertEquals(4, film.seq.audio.size)
        assertEquals(3, trackOf(PARKED))
        assertEquals(Str.t(R.string.projectcontroller_sound_placed, 4), film.messages.first())
    }

    @Test fun magneticARefusalIsSaidOnceAndLeavesNothing() {
        open()
        film.state.magnetic = true
        film.engine.refuse("timeline.place", "track A2 is locked")
        film.refused(Str.t(R.string.projectcontroller_track_locked)) { placeRecording(take(), 1.0, 1, "Röst") }
        assertNull(film.controller.originalUriOf(SONG))
    }

    @Test fun magneticATrackThatCantBeAddedStopsThePlacing() {
        open { c -> c.k75Track(1).k75Add(clip(200, 0.0, 5.0, item = 2)); c.k75Track(2).k75Add(clip(300, 0.0, 5.0, item = 2)) }
        film.state.magnetic = true
        film.engine.refuse("sequence.addTracks", "too many tracks")
        film.refused("too many tracks") { placeRecording(take(), 1.0, 1, "Röst") }
        assertTrue(film.engine.calls("timeline.place").isEmpty())
        assertEquals(3, film.seq.audio.size)
    }

    // ---- without a timeline, and on the way out of a project

    @Test fun theFirstSoundOfAProjectMakesItsTimeline() {
        film.openSoundFilm { it.remove("sequence") }
        assertNull(film.controller.snapshot.sequence)
        film.engine.answer("file.import") { JSONObject().put("items", JSONArray().put(SONG)) }
        film.engine.answer("timeline.place") { JSONObject() }
        film.run { placeRecording(take(), 0.0, 0, "Röst") }
        assertEquals(3, film.seq.audio.size)
        assertEquals("A1", film.engine.calls("timeline.place").single().getString("track"))
        assertEquals("the timeline and the sound are one step", 1, film.steps)
        assertEquals(listOf(Str.t(R.string.projectcontroller_voiceover_placed, 1)), film.messages.toList())
    }

    @Test fun aTakeStoppedByLeavingLandsInTheProjectItWasRecordedIn() {
        open()
        film.write("other", "Andra")
        film.run { placeRecordingBeforeLeaving(take(), 1.0, 1, "Röst") }
        assertEquals("waits for the project to be left", 100.0, film.clip(PARKED).start, 1e-6)
        film.run { openProject("other") }
        assertEquals("other", film.controller.currentId)
        assertEquals(1.0, film.savedStart("film", PARKED)!!, 1e-6)
        assertEquals(false, film.has(PARKED))
        assertTrue(film.messages.toString(), Str.t(R.string.projectcontroller_voiceover_placed, 2) in film.messages)
    }

    // ---- takes left by a run that died

    @Test fun onlyWholeOldTakesNoProjectHasAreLeft() {
        val old = System.currentTimeMillis() - 3_600_000
        fun voice(name: String, at: Long, bytes: Int = 40) = File(film.context.filesDir, "voiceover/$name").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(bytes)); setLastModified(at) }
        val second = voice("b.m4a", old + 60_000)
        val first = voice("c.m4a", old)
        val used = voice("used.m4a", old)
        voice("empty.m4a", old, 0)
        voice("note.txt", old)
        voice("now.m4a", System.currentTimeMillis())
        film.write("other", "Andra", JSONArray().put(JSONObject().put("item", 1).put("uri", Uri.fromFile(used).toString())))
        assertEquals(listOf(first, second), film.call { leftTakes() })
    }

    @Test fun noTakeIsOfferedWhenTheProjectsCantBeRead() {
        File(film.context.filesDir, "voiceover/a.m4a").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(40)); setLastModified(System.currentTimeMillis() - 3_600_000) }
        film.write("other")
        assertEquals(1, film.call { leftTakes() }.size)
        film.dir.deleteRecursively()
        assertEquals(emptyList<File>(), film.call { leftTakes() })
    }
}
