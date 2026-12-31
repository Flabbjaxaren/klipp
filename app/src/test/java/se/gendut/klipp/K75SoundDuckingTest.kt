package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.K75SoundFilm.MUSIC
import se.gendut.klipp.K75SoundFilm.SONG
import se.gendut.klipp.K75SoundFilm.clip
import se.gendut.klipp.K75SoundFilm.curve
import se.gendut.klipp.K75SoundFilm.track
import se.gendut.klipp.engine.SoundFx
import se.gendut.klipp.engine.secToTicks
import java.io.File

/** The music lowered under speech: from the words, from the engine's own listening, and taken away again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75SoundDuckingTest {
    @get:Rule val film = ProjectCoverageFixture()

    private fun word(from: Double, to: Double, clip: Long = 110, track: Int = 0, item: Long = 1, reversed: Boolean = false): JSONObject =
        JSONObject().put("start", secToTicks(from)).put("end", secToTicks(to)).put("text", "ord").put("clip", clip).put("track", track).put("item", item).put("reversed", reversed)

    private fun heard(vararg words: JSONObject) { film.engine.answer("transcript.inspect") { JSONObject().put("words", JSONArray(words.toList())) } }

    /** Three words that make one stretch, 0.92–2.16 s: the curve's keys land on frames 14, 23, 54 and 63. */
    private fun sentence() = heard(word(1.07, 1.3), word(1.4, 1.6), word(1.7, 1.91))

    private fun duck(track: Int = 1, db: Double = -12.0, keep: Boolean = false, onKept: ((Int) -> Unit)? = null) = film.call { autoDuck(track, db, keep, onKept) }

    private fun withMusic(level: Double = -3.0, change: (JSONObject) -> Unit = {}) = film.openSoundFilm { c ->
        c.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0, levelDb = level))
        change(c)
    }

    private fun listens(regions: Int = 1, during: () -> Unit = {}) {
        film.engine.answer("essentialSound.setType") { JSONObject() }
        film.engine.answer("essentialSound.set") { JSONObject() }
        film.engine.answer("essentialSound.generateDucking") { p ->
            during()
            val ids = p.getJSONArray("clips")
            JSONObject().put("clips", JSONArray(List(ids.length()) { i -> JSONObject().put("clip", ids.getLong(i)).put("regions", JSONArray(List(regions) { JSONObject() })) }))
        }
    }

    @Test fun theMusicGoesDownUnderTheWordsAsOneStep() {
        withMusic()
        sentence()
        val before = film.seq
        val had = film.steps
        assertEquals(1, duck().getOrThrow())
        assertEquals(listOf(14 to -3.0, 23 to -15.0, 54 to -15.0, 63 to -3.0), film.levelCurve(MUSIC))
        assertEquals(had + 1, film.steps)
        assertEquals(Str.t(R.string.projectcontroller_undo_duck_music), film.engine.labels.last())
        assertEquals("the speech itself is untouched", before.audio[0], film.seq.audio[0])
        film.run { undo() }
        assertEquals(before, film.seq)
    }

    @Test fun anotherRunStartsFromTheLevelBeforeTheFirst() {
        withMusic()
        sentence()
        duck().getOrThrow()
        assertEquals(1, duck(db = -6.0).getOrThrow())
        assertEquals(listOf(14 to -3.0, 23 to -9.0, 54 to -9.0, 63 to -3.0), film.levelCurve(MUSIC))
        // Undo brings the first run's curve back: still ducking, so the switch may take it away
        film.run { undo() }
        assertEquals(-15.0, film.levelCurve(MUSIC)[1].second, 0.0)
        assertEquals(1, film.call { removeDucking(1, onlyDucking = true) }.getOrThrow())
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
        assertEquals(-3.0, film.clip(MUSIC).levelDb, 0.0)
    }

    @Test fun duckingWithNothingSaidOverItAnyMoreGoesAway() {
        withMusic()
        sentence()
        duck().getOrThrow()
        heard(word(20.0, 20.2), word(20.3, 20.5), word(20.6, 20.8))
        assertEquals(0, duck().getOrThrow())
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
        assertEquals(-3.0, film.clip(MUSIC).levelDb, 0.0)
        assertFalse(MUSIC in film.state.duckMarks)
    }

    @Test fun onlyWordsHeardForwardsOnOtherPlayingTracksCount() {
        withMusic { c ->
            c.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0, item = 2)).put("muted", true))
            c.k75Track(0).getJSONArray("clips").getJSONObject(1).put("enabled", false)
        }
        // two that count; the music's own, one backwards, one on a muted track, one in a clip that is off, one of no length
        heard(word(0.2, 0.4), word(0.5, 0.7), word(1.0, 1.2, MUSIC, 1, SONG), word(1.0, 1.2, reversed = true),
            word(1.0, 1.2, 300, 2, 2), word(2.5, 2.8, 111, 0, 2), word(1.5, 1.5))
        val asked = ArrayList<Boolean>()
        listens { asked += film.engine.audioClip(300).optBoolean("enabled", true) }
        assertEquals(1, duck().getOrThrow())
        assertEquals("too few words: the engine listens, with the muted track's clip off", listOf(false), asked)
        assertTrue("and on again after", film.clip(300).enabled)
        assertFalse("a clip that was off stays off", film.clip(111).enabled)
        val set = film.engine.calls("essentialSound.set").single()
        assertEquals(MUSIC, set.getJSONArray("clips").getLong(0))
        assertEquals(-12.0, set.getJSONObject("values").getDouble("ducking.reduce_db"), 0.0)
    }

    @Test fun aRecordedVoiceWithoutATranscriptLowersTheMusicToo() {
        val voice = File(film.context.filesDir, "speech/read.wav").apply { parentFile!!.mkdirs(); writeBytes(SoundFx.wavHeader(96_000, 48_000, 1) + ByteArray(96_000)) }
        film.openSoundFilm(mapOf(1L to voice)) { c -> c.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0)) }
        heard(word(3.55, 3.7, 111, item = 2), word(3.8, 4.0, 111, item = 2), word(4.1, 4.31, 111, item = 2))
        assertEquals(1, duck().getOrThrow())
        // clip 110 (0–2 s) is spoken from its start to its end, then the other file's words
        assertEquals(listOf(0 to -12.0, 56 to -12.0, 65 to 0.0, 76 to 0.0, 85 to -12.0, 114 to -12.0, 123 to 0.0), film.levelCurve(MUSIC))
    }

    @Test fun theEnginesOwnDuckingStartsFromTheLevelBeforeTheLast() {
        withMusic()
        sentence()
        duck().getOrThrow()
        heard()
        val found = ArrayList<Pair<Double, Boolean>>()
        listens {
            val c = film.engine.audioClip(MUSIC)
            found += c.getDouble("levelDb") to (c.optJSONObject("kf")?.has("level") == true)
            film.engine.must("effects.setParam", JSONObject().put("clip", MUSIC).put("effect", "volume").put("param", "level").put("value", -9.0)
                .put("time", secToTicks(1.0)).put("keyframe", true))
        }
        assertEquals(1, duck(db = -6.0).getOrThrow())
        assertEquals(listOf(-3.0 to false), found)
        assertEquals(listOf(25 to -9.0), film.levelCurve(MUSIC))
        assertEquals(-3.0, film.state.duckMarks.getValue(MUSIC).base, 0.0)
        film.call { removeDucking(1, onlyDucking = true) }.getOrThrow()
        assertEquals(-3.0, film.clip(MUSIC).levelDb, 0.0)
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
    }

    @Test fun clipsWithoutSpeechUnderThemAreNotCounted() {
        withMusic()
        heard()
        listens(regions = 0)
        assertEquals(0, duck().getOrThrow())
    }

    @Test fun aFailureIsSaidAndTheSilentTracksComeBackOn() {
        withMusic { it.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0, item = 2)).put("muted", true)) }
        heard()
        listens()
        film.engine.refuse("essentialSound.generateDucking", "no analysis")
        assertEquals(Str.t(R.string.projectcontroller_ducking_failed, "no analysis"), duck().exceptionOrNull()?.message)
        assertTrue(film.clip(300).enabled)
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
    }

    @Test fun theEngineDoesntListenWhenTheSilentTracksCantBeTurnedOff() {
        withMusic { it.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0, item = 2)).put("muted", true)) }
        heard()
        listens()
        film.engine.refuse("clip.enable", "track A3 is locked")
        assertEquals(Str.t(R.string.projectcontroller_ducking_failed, Str.t(R.string.projectcontroller_track_locked)), duck().exceptionOrNull()?.message)
        assertEquals(0, film.engine.calls("essentialSound.generateDucking").size)
    }

    @Test fun nothingToDuckIsSaidForWhatIsMissing() {
        assertEquals(Str.t(R.string.projectcontroller_timeline_empty), duck().exceptionOrNull()?.message)
        assertEquals(0, film.call { removeDucking(1) }.getOrThrow())
        withMusic()
        assertEquals(Str.t(R.string.projectcontroller_no_music, 3), duck(track = 2).exceptionOrNull()?.message)
        film.run { setAudioTrack(0, muted = true) }
        assertEquals(Str.t(R.string.projectcontroller_no_speech), duck().exceptionOrNull()?.message)
        film.run { setAudioTrack(0, muted = false) }
        film.run { setAudioTrack(1, solo = true) }
        assertEquals("the music alone is heard", Str.t(R.string.projectcontroller_no_speech), duck().exceptionOrNull()?.message)
        film.run { setAudioTrack(1, solo = false) }
        film.run { setAudioTrack(0, volumeDb = -80.0) }
        assertEquals("a track turned all the way down", Str.t(R.string.projectcontroller_no_speech), duck().exceptionOrNull()?.message)
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
    }

    @Test fun musicThatIsOffIsNoMusic() {
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0).put("enabled", false)) }
        sentence()
        assertEquals(Str.t(R.string.projectcontroller_no_music, 2), duck().exceptionOrNull()?.message)
    }

    @Test fun aCurveDrawnByHandIsKeptWhenAskedAndReplacedOtherwise() {
        withMusic { it.k75Track(1).k75Add(clip(201, 6.0, 2.0).put("kf", curve(0.0 to -6.0, 1.0 to -2.0))) }
        sentence()
        val own = film.levelCurve(201)
        val kept = ArrayList<Int>()
        assertEquals(1, duck(keep = true) { kept += it }.getOrThrow())
        assertEquals(listOf(1), kept)
        assertEquals("told to the caller, not twice", emptyList<String>(), film.messages.toList())
        assertEquals(own, film.levelCurve(201))
        duck(keep = true).getOrThrow()
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_duck_kept_own, 1, 1)), film.messages.toList())

        heard(word(6.57, 6.8, 111), word(6.9, 7.1, 111), word(7.2, 7.41, 111))
        assertEquals("only clip 201 is spoken over now", 1, duck().getOrThrow())
        assertEquals("its highest level is the one it is lowered from", listOf(-2.0, -14.0, -14.0), film.levelCurve(201).map { it.second }.take(3))
    }

    @Test fun onlyCurvesDrawnByHandLeavesNothingToDuck() {
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0).put("kf", curve(0.0 to -6.0))) }
        sentence()
        val had = film.steps
        assertEquals(0, duck(keep = true).getOrThrow())
        assertEquals(had, film.steps)
        assertEquals(listOf(Str.p(R.plurals.projectcontroller_duck_kept_own, 1, 1)), film.messages.toList())
        assertEquals(0, film.engine.calls("transcript.inspect").size)
    }

    @Test fun removingAHandDrawnCurveIsOnlyDoneWhenAskedFor() {
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0).put("kf", curve(0.0 to -8.0, 2.0 to -2.0, 3.0 to -5.0))) }
        assertEquals(Str.t(R.string.projectcontroller_unduck_own_curves), film.call { removeDucking(1, onlyDucking = true) }.exceptionOrNull()?.message)
        assertEquals(3, film.levelCurve(MUSIC).size)
        assertEquals("a track without curves", 0, film.call { removeDucking(0) }.getOrThrow())
        assertEquals("a track that isn't there", 0, film.call { removeDucking(7, onlyDucking = true) }.getOrThrow())
        assertEquals(1, film.call { removeDucking(1) }.getOrThrow())
        assertEquals("the full level back", -2.0, film.clip(MUSIC).levelDb, 0.0)
        assertEquals(Str.t(R.string.projectcontroller_undo_remove_ducking), film.engine.labels.last())
    }

    // ---- simple mode's switch

    private fun twoMusicTracks(change: (JSONObject) -> Unit = {}) = withMusic { c ->
        c.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0)))
        change(c)
    }

    @Test fun theSwitchDucksEveryTrackInOneStepAndTakesItBack() {
        twoMusicTracks()
        sentence()
        var done = 0
        film.oneStep { simpleDucking(listOf(1, 2), true) { done++ } }
        assertEquals(1, done)
        assertEquals(SimpleSounds.duckMessage(true, 2, 0), film.messages.first())
        assertEquals(-15.0, film.levelCurve(MUSIC)[1].second, 0.0)
        assertEquals(-12.0, film.levelCurve(300)[1].second, 0.0)
        film.messages.clear()
        film.oneStep { simpleDucking(listOf(1, 2), false) { done++ } }
        assertEquals(2, done)
        assertEquals(SimpleSounds.duckMessage(false, 2, 0), film.messages.first())
        assertEquals(listOf(-3.0, 0.0), listOf(film.clip(MUSIC).levelDb, film.clip(300).levelDb))
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC) + film.levelCurve(300))
    }

    @Test fun theSwitchSaysWhatItKeptAndWhatWentWrong() {
        twoMusicTracks { it.k75Track(2).getJSONArray("clips").getJSONObject(0).put("kf", curve(0.0 to -6.0)) }
        sentence()
        film.run { simpleDucking(listOf(1, 2), true) {} }
        assertEquals(listOf(SimpleSounds.duckMessage(true, 1, 1)), film.messages.toList())
        assertEquals(listOf(0 to -6.0), film.levelCurve(300))
        film.messages.clear()
        // (the ducked track goes back; the hand-drawn one is said)
        film.run { simpleDucking(listOf(1, 2), false) {} }
        assertEquals(listOf(Str.t(R.string.projectcontroller_unduck_own_curves)), film.messages.toList())
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC))
        assertEquals(listOf(0 to -6.0), film.levelCurve(300))
        film.messages.clear()
        film.run { simpleDucking(listOf(5), true) {} }
        assertEquals(listOf(Str.t(R.string.projectcontroller_no_music, 6)), film.messages.toList())
        assertNull(film.state.duckMarks[300])
    }

    private fun failed(reason: String) = Str.t(R.string.projectcontroller_ducking_failed, reason)

    private fun unchangedAfterFailure(reason: String, edit: () -> Result<Int>) {
        val before = film.seq
        val marks = film.state.duckMarks
        val steps = film.steps
        assertEquals(failed(reason), edit().exceptionOrNull()?.message)
        assertEquals(before, film.seq)
        assertEquals(marks, film.state.duckMarks)
        assertEquals(steps, film.steps)
        assertFalse(film.controller.snapshot.canRedo)
    }

    @Test fun refusingAKeyOnTheLastTrackLeavesNeitherTrackHalfDucked() {
        twoMusicTracks()
        sentence()
        var keys = 0
        film.engine.refuse("effects.setParam", "bad key") {
            it.getLong("clip") == 300L && it.has("time") && ++keys == 2
        }
        var done = 0
        film.refused(failed("bad key")) { simpleDucking(listOf(1, 2), true) { done++ } }
        assertEquals(2, keys)
        assertEquals(1, done)
        assertTrue(film.state.duckMarks.isEmpty())
        assertEquals(emptyList<Any>(), film.levelCurve(MUSIC) + film.levelCurve(300))
    }

    @Test fun failureToRestoreSilentClipsIsAnEditFailure() {
        withMusic { it.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0, item = 2)).put("muted", true)) }
        heard()
        listens()
        var calls = 0
        film.engine.refuse("clip.enable", "restore") { ++calls == 2 }
        unchangedAfterFailure("restore") { duck() }
        assertEquals(2, calls)
        assertTrue(film.clip(300).enabled)
    }

    @Test fun analysisAndRestoreFailureKeepTheOriginalReasonAndRestoreTheClip() {
        withMusic { it.k75Audio().put(track(22, "A3", clip(300, 0.0, 5.0, item = 2)).put("muted", true)) }
        heard()
        listens()
        var calls = 0
        film.engine.refuse("clip.enable", "restore") { ++calls == 2 }
        film.engine.refuse("essentialSound.generateDucking", "analysis")
        unchangedAfterFailure("analysis") { duck() }
        assertEquals(2, calls)
        assertTrue(film.clip(300).enabled)
    }

    @Test fun refusedListeningOrSetupKeepsAnEarlierDuckingAndItsBase() {
        withMusic()
        sentence()
        duck().getOrThrow()
        heard()
        listens()
        for (command in listOf("essentialSound.setType", "essentialSound.set", "essentialSound.generateDucking")) {
            film.engine.refuse(command, command)
            unchangedAfterFailure(command) { duck() }
            film.engine.accept()
        }
        assertEquals(-3.0, film.state.duckMarks.getValue(MUSIC).base, 0.0)
    }

    @Test fun aRefusedLevelRestoreKeepsTheOriginalCurve() {
        withMusic()
        sentence()
        duck().getOrThrow()
        for (command in listOf("effects.toggleAnimation", "effects.setParam")) {
            film.engine.refuse(command, "no")
            unchangedAfterFailure("no") { film.call { removeDucking(1, true) } }
            film.engine.accept()
        }
    }

    @Test fun refusingToBeginDoesNotWriteOrUndoAnEarlierEdit() {
        withMusic()
        sentence()
        duck().getOrThrow()
        val writes = film.engine.calls("effects.setParam").size
        film.engine.refuse("klipp.beginGroup", "busy")
        unchangedAfterFailure("busy") { duck(db = -8.0) }
        assertEquals(writes, film.engine.calls("effects.setParam").size)
    }

    @Test fun repeatedTrackInTheSwitchIsOnlyWrittenAndCountedOnce() {
        twoMusicTracks()
        sentence()
        film.oneStep { simpleDucking(listOf(1, 2, 1), true) {} }
        assertEquals(listOf(SimpleSounds.duckMessage(true, 2, 0)), film.messages.toList())
        assertEquals(8, film.engine.calls("effects.setParam").size)
    }

    @Test fun manuallyAdjustedDuckingIsProtectedEvenWhenADifferentTrackIsCleared() {
        twoMusicTracks()
        sentence()
        film.run { simpleDucking(listOf(1, 2), true) {} }
        film.engine.must("effects.setParam", JSONObject().put("clip", 300L).put("effect", "volume")
            .put("param", "level").put("value", -4.0).put("time", secToTicks(0.0)).put("keyframe", true))
        film.call { refresh() }
        val adjusted = film.levelCurve(300)
        assertEquals(0 to -4.0, adjusted.first())
        film.messages.clear()
        film.oneStep { simpleDucking(listOf(1, 2), false) {} }
        assertEquals(listOf(Str.t(R.string.projectcontroller_unduck_own_curves)), film.messages.toList())
        assertTrue(film.levelCurve(MUSIC).isEmpty())
        assertEquals(adjusted, film.levelCurve(300))
    }

    @Test fun failedFirstReadAfterDuckingDoesNotMarkTheOldManualCurve() {
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0).put("kf", curve(0.0 to -6.0))) }
        sentence()
        film.engine.beforeSnapshot = {
            if (film.engine.calls("effects.setParam").isNotEmpty()) {
                film.engine.snapshotFailures = 1
                film.engine.beforeSnapshot = null
            }
        }
        assertEquals(1, duck().getOrThrow())
        assertEquals(4, film.levelCurve(MUSIC).size)
        assertEquals(1, film.call { removeDucking(1, true) }.getOrThrow())
        assertTrue(film.levelCurve(MUSIC).isEmpty())
        assertEquals(-6.0, film.clip(MUSIC).levelDb, 0.0)
    }

    private fun failAfterVolumeWrite() {
        val n = film.engine.calls("effects.setParam").size
        film.engine.beforeSnapshot = {
            if (film.engine.calls("effects.setParam").size > n) {
                film.engine.snapshotFailures = 2
                film.engine.beforeSnapshot = null
            }
        }
    }

    @Test fun noMusicDoesNotNeedAFinalReadOrClaimThatAnythingChanged() {
        withMusic()
        var reads = 0
        film.engine.beforeSnapshot = { if (++reads > 1) film.engine.snapshotFailures = 1 }
        film.run { simpleDucking(listOf(8), true) {} }
        film.engine.beforeSnapshot = null
        assertEquals(listOf(Str.t(R.string.projectcontroller_no_music, 9)), film.messages.toList())
        assertTrue(film.engine.calls("effects.setParam").isEmpty())
    }

    @Test fun unreadableChangedTimelineReportsOnceAndDoesNotMarkStaleCurves() {
        withMusic()
        sentence()
        failAfterVolumeWrite()
        film.run { simpleDucking(listOf(1), true) {} }
        assertEquals(listOf(Str.t(R.string.projectcontroller_ducking_refresh)), film.messages.toList())
        assertTrue(film.state.duckMarks.isEmpty())
        film.call { refresh() }
        assertEquals(4, film.levelCurve(MUSIC).size)
    }

    @Test fun unreadableTimelineAfterMixedRemovalStillReportsTheCommittedChangeOnce() {
        twoMusicTracks { it.k75Track(2).getJSONArray("clips").getJSONObject(0).put("kf", curve(0.0 to -6.0)) }
        sentence()
        film.run { simpleDucking(listOf(1, 2), true) {} }
        film.messages.clear()
        failAfterVolumeWrite()
        film.run { simpleDucking(listOf(1, 2), false) {} }
        assertEquals(listOf(Str.t(R.string.projectcontroller_ducking_refresh)), film.messages.toList())
        film.call { refresh() }
        assertTrue(film.levelCurve(MUSIC).isEmpty())
        assertEquals(listOf(0 to -6.0), film.levelCurve(300))
    }

    @Test fun secondRemovalFailureKeepsBothTracksAndTheirMarks() {
        twoMusicTracks()
        sentence()
        film.run { simpleDucking(listOf(1, 2), true) {} }
        val marks = film.state.duckMarks
        assertEquals(2, marks.size)
        film.engine.refuse("effects.setParam", "no") { it.getLong("clip") == 300L }
        film.refused(failed("no")) { simpleDucking(listOf(1, 2), false) {} }
        assertEquals(marks, film.state.duckMarks)
    }

    private fun switchWhileQueued(on: Boolean) {
        withMusic()
        sentence()
        film.write("other") { c ->
            c.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0))
        }
        var callbacks = 0
        val groups = film.engine.calls("klipp.beginGroup").size
        film.run {
            openProject("other")
            simpleDucking(listOf(1), on) { callbacks++ }
        }
        assertEquals("other", film.controller.currentId)
        assertEquals(1, callbacks)
        assertEquals(groups, film.engine.calls("klipp.beginGroup").size)
        assertTrue(film.levelCurve(MUSIC).isEmpty())
        assertEquals(0, film.steps)
    }

    @Test fun queuedSwitchCannotDuckAnotherProject() = switchWhileQueued(true)
    @Test fun queuedSwitchCannotUnduckAnotherProject() = switchWhileQueued(false)

    @Test fun staleReadCannotOverwriteAnUnknownCurve() {
        withMusic()
        sentence()
        film.engine.snapshotError = "busy"
        film.call { refresh() }
        film.messages.clear()
        val groups = film.engine.calls("klipp.beginGroup").size
        film.run { simpleDucking(listOf(1), true) {} }
        film.engine.snapshotError = null
        assertEquals(listOf(Str.t(R.string.projectcontroller_ducking_unreadable)), film.messages.toList())
        assertEquals(groups, film.engine.calls("klipp.beginGroup").size)
        assertTrue(film.engine.calls("effects.setParam").isEmpty())
    }

    private fun queuedSingleTrack(on: Boolean) {
        withMusic()
        sentence()
        film.write("other") { c ->
            c.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0).put("kf", curve(0.0 to -6.0)))
        }
        val result = film.call {
            openProject("other")
            kotlinx.coroutines.yield()
            if (on) autoDuck(1, -8.0) else removeDucking(1)
        }
        assertEquals("other", film.controller.currentId)
        assertEquals(Str.t(R.string.projectcontroller_ducking_elsewhere), result.exceptionOrNull()?.message)
        assertEquals(listOf(0 to -6.0), film.levelCurve(MUSIC))
        assertEquals(0, film.steps)
    }

    @Test fun queuedAutoDuckCannotReplaceAnotherProjectsManualCurve() = queuedSingleTrack(true)
    @Test fun queuedRemovalCannotClearAnotherProjectsManualCurve() = queuedSingleTrack(false)

    @Test fun queuedSwitchCannotWriteAfterReloadingTheSameProject() {
        withMusic()
        sentence()
        val epoch = film.controller.projectEpoch
        var callbacks = 0
        film.run {
            restore()
            simpleDucking(listOf(1), true) { callbacks++ }
        }
        assertEquals("film", film.controller.currentId)
        assertTrue(film.controller.projectEpoch > epoch)
        assertEquals(1, callbacks)
        assertTrue(film.messages.contains(Str.t(R.string.projectcontroller_ducking_elsewhere)))
        assertTrue(film.engine.calls("effects.setParam").isEmpty())
    }

    @Test fun refreshFailureAfterRollbackDoesNotObscureTheWriteError() {
        withMusic()
        sentence()
        var calls = 0
        film.engine.refuse("effects.setParam", "bad level") { ++calls == 2 }
        film.engine.beforeSnapshot = {
            if (film.engine.calls("edit.undo").isNotEmpty()) film.engine.snapshotFailures = 1
        }
        film.run { simpleDucking(listOf(1), true) {} }
        film.engine.beforeSnapshot = null
        assertEquals(listOf(failed("bad level")), film.messages.toList())
        film.call { refresh() }
        assertTrue(film.levelCurve(MUSIC).isEmpty())
        assertEquals(0, film.steps)
    }

    private fun uncertainRollback(refuseUndo: Boolean) {
        withMusic()
        sentence()
        var writes = 0
        film.engine.refuse("effects.setParam", "bad key") { ++writes == 2 }
        if (refuseUndo) film.engine.refuse("edit.undo", "no undo")
        else film.engine.beforeSnapshot = {
            if (writes > 0) {
                film.engine.snapshotFailures = 1
                film.engine.beforeSnapshot = null
            }
        }
        val error = duck().exceptionOrNull()
        assertEquals(Str.t(R.string.projectcontroller_ducking_partial, "bad key"), error?.message)
        assertEquals("bad key", error?.cause?.message)
        assertEquals(if (refuseUndo) 1 else 0, film.engine.calls("edit.undo").size)
        assertEquals(1, film.levelCurve(MUSIC).size)
        assertTrue(film.state.duckMarks.isEmpty())
        film.engine.accept()
        // The unidentified curve must be protected like a manual edit until the user decides.
        assertEquals(0, duck(keep = true).getOrThrow())
        assertEquals(1, film.levelCurve(MUSIC).size)
        film.run { assertTrue(film.state.undo()) }
        assertTrue(film.levelCurve(MUSIC).isEmpty())
    }

    @Test fun refusedRollbackWarnsAndLeavesOneManualUndo() = uncertainRollback(true)
    @Test fun unreadableHistoryNeverUndoesBlindly() = uncertainRollback(false)

    @Test fun unreadableHistoryBeforeStartingCannotChangeTheMix() {
        withMusic()
        sentence()
        film.engine.snapshotFailures = 1
        unchangedAfterFailure("busy") { duck() }
        assertTrue(film.engine.calls("klipp.beginGroup").isEmpty())
        assertTrue(film.engine.calls("effects.setParam").isEmpty())
    }

    @Test @Config(qualifiers = "en-rUS")
    fun anEnglishLockedTrackMessageKeepsThePartialChangeWarning() {
        withMusic()
        sentence()
        var writes = 0
        film.engine.refuse("effects.setParam", "track locked") { ++writes == 2 }
        film.engine.refuse("edit.undo", "no undo")
        film.run { simpleDucking(listOf(1), true) {} }
        val reason = Str.t(R.string.projectcontroller_track_locked)
        assertTrue(reason.contains("locked"))
        assertEquals(listOf(Str.t(R.string.projectcontroller_ducking_partial, reason)), film.messages.toList())
    }
}
