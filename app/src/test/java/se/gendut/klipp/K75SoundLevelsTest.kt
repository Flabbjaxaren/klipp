package se.gendut.klipp

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.K75SoundFilm.MUSIC
import se.gendut.klipp.K75SoundFilm.SONG
import se.gendut.klipp.K75SoundFilm.SONG_NAME
import se.gendut.klipp.K75SoundFilm.clip
import se.gendut.klipp.engine.AudioFxCatalog
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.ChannelLayout
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.Engine
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.ProjectChannelLayouts
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.secToTicks
import se.gendut.klipp.engine.speechCoverageForgetAudio
import se.gendut.klipp.engine.speechCoverageTiming
import se.gendut.klipp.engine.speechCoverageWav
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** [ProjectCoverageEngineShadow] and the loudness meter, which reads the mix's WAV as the test says. */
@Implements(value = Engine::class, isInAndroidSdk = false)
class K75SoundEngineShadow {
    @Implementation fun nativeNew(): Long = ProjectCoverageEngines.make()
    @Implementation fun nativeFree(h: Long) = ProjectCoverageEngines.free(h)
    @Implementation fun nativeExecute(h: Long, id: String, params: String): String = ProjectCoverageEngines.get(h).execute(id, params)
    @Implementation fun nativeSnapshot(h: Long): String = ProjectCoverageEngines.get(h).snapshot()

    companion object {
        @Volatile var meter: (File) -> String = { "{}" }
        @JvmStatic @Implementation fun nativeMeasureWav(path: String): String = meter(File(path))
    }
}

/** The volume line, fades at the film's end, effect parameters, routing and the mix's loudness. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75SoundEngineShadow::class, SpeechCoverageDecoders::class])
class K75SoundLevelsTest {
    @get:Rule val film = ProjectCoverageFixture()

    @After fun forget() {
        K75SoundEngineShadow.meter = { "{}" }
        speechCoverageForgetAudio()
        SpeechCoverageNative.reset()
        ProjectChannelLayouts.load(null)
        ChannelLayouts.clearForTest()
    }

    private fun wav(name: String, channels: Int = 1, level: Float = 0.5f): File = File(film.context.filesDir, "media/$name").let { f ->
        f.parentFile!!.mkdirs()
        speechCoverageWav(f, 48_000, 48_000 * 3, channels) { _, _ -> level }
    }

    // ---- the volume line

    @Test fun aKeyIsAddedAtTheClipsLevelMovedAndRemoved() {
        film.openFilm()
        film.run { setProps(110, levelDb = -4f) }
        film.oneStep { addLevelKey(110, 1f) }
        val key = film.clip(110).kf.getValue(KfKeys.LEVEL).single()
        assertEquals(secToTicks(2.0), key.mt)
        assertEquals(-4.0, key.v.single(), 1e-6)
        film.oneStep { moveLevelKey(110, key.mt, 1.4f, 40.0) }
        assertEquals("no louder than the slider goes", listOf(35 to 15.0), film.levelCurve(110))
        film.run { moveLevelKey(110, film.clip(110).kf.getValue(KfKeys.LEVEL).single().mt, 9f, -99.0) }
        assertEquals("on the clip's last frame at the latest", listOf(49 to -60.0), film.levelCurve(110))
        film.oneStep { deleteLevelKey(110, film.clip(110).kf.getValue(KfKeys.LEVEL).single().mt) }
        assertEquals(emptyList<Any>(), film.levelCurve(110))
    }

    @Test fun theLineIsDraggedAsOneStepOrAsTheClipsLevel() {
        film.openFilm()
        film.oneStep { setLevelLine(111, emptyList(), -100.0) }
        assertEquals(-60.0, film.clip(111).levelDb, 0.0)
        film.run { addLevelKey(110, 0.4f); addLevelKey(110, 1.2f) }
        val keys = film.clip(110).kf.getValue(KfKeys.LEVEL).map { it.mt }
        film.oneStep { setLevelLine(110, listOf(keys[0] to -80.0, keys[1] to 3.0), 0.0) }
        assertEquals(listOf(10 to -60.0, 30 to 3.0), film.levelCurve(110))
        assertEquals(Str.t(R.string.timeline_undo_volume_line), film.engine.labels.last())
        film.oneStep { setLevelLine(110, listOf(keys[1] to 1.0), 0.0) }
        assertEquals(listOf(10 to -60.0, 30 to 1.0), film.levelCurve(110))
    }

    @Test fun aRefusedKeyIsSaidAndChangesNothing() {
        film.openFilm()
        film.refused("there is no keyframe there") { deleteLevelKey(110, 5) }
        film.refused("there is no keyframe there") { moveLevelKey(110, 5, 1f, 0.0) }
        film.refused("there is no keyframe there") { setLevelLine(110, listOf(5L to 0.0), 0.0) }
        film.engine.refuse("effects.setParam", "track A1 is locked")
        val locked = Str.t(R.string.projectcontroller_track_locked)
        film.refused(locked) { addLevelKey(110, 1f) }
        film.refused(locked) { setLevelLine(110, emptyList(), -3.0) }
        val asked = film.engine.calls("effects.setParam").size
        film.messages.clear()
        film.run { addLevelKey(999, 1f); moveLevelKey(999, 5, 1f, 0.0) }
        assertEquals("a clip that isn't there: nothing asked, nothing said", asked to 0, film.engine.calls("effects.setParam").size to film.messages.size)
    }

    // ---- the fade at the film's end

    private fun fade(ids: List<Long>, on: Boolean, end: Double = 5.0) = film.call { fadeSoundsAtEnd(ids, end, on) }

    @Test fun musicPastThePictureIsShortenedAndFadesOut() {
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 8.0)).k75Add(clip(201, 10.0, 1.2)) }
        val had = film.steps
        assertEquals("a clip that isn't there isn't counted", 1, fade(listOf(MUSIC, 999), true).getOrThrow())
        assertEquals(5.0, film.clip(MUSIC).duration, 1e-6)
        assertEquals(had + 1, film.steps)
        assertEquals(Str.t(R.string.simple_undo_fade_end), film.engine.labels.last())
        fun fadeOut() = film.seq.audio[1].transitions.single { it.from == MUSIC }
        fadeOut().let { assertEquals(3.0, it.start, 1e-6); assertEquals(2.0, it.duration, 1e-6); assertNull(it.to); assertEquals("constant_power", it.effect) }
        fade(listOf(MUSIC), true).getOrThrow()
        fadeOut() // (one fade still, not two)
        assertEquals(1, fade(listOf(MUSIC), false).getOrThrow())
        assertEquals(0, film.seq.audio[1].transitions.size)
        assertEquals("the length stays", 5.0, film.clip(MUSIC).duration, 1e-6)
        assertEquals(Str.t(R.string.simple_undo_fade_end_off), film.engine.labels.last())
        assertEquals("nothing left to take away", 0, fade(listOf(MUSIC), false).getOrThrow())
        // a short sound: half of it, and one wholly after the film's end isn't cut to nothing
        assertEquals(1, fade(listOf(201), true).getOrThrow())
        assertEquals(1.2, film.clip(201).duration, 1e-6)
        assertEquals(0.6, film.seq.audio[1].transitions.single().duration, 1e-6)
    }

    @Test fun aFadeThatCantBeMadeIsAFailure() {
        assertEquals("no timeline", 0, fade(listOf(MUSIC), true).getOrThrow())
        film.openSoundFilm { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 8.0)) }
        film.engine.refuse("timeline.trim", "no media there")
        assertEquals(Str.t(R.string.projectcontroller_fade_failed, "no media there"), fade(listOf(MUSIC), true).exceptionOrNull()?.message)
        film.engine.accept()
        film.engine.refuse("sequence.applyAudioTransition", "track A2 is locked")
        assertEquals(Str.t(R.string.projectcontroller_fade_failed, Str.t(R.string.projectcontroller_track_locked)), fade(listOf(MUSIC), true).exceptionOrNull()?.message)
    }

    // ---- effect parameters

    private val mixed = linkedMapOf("lim_on" to 1.0, "hp_on" to 0.2, "hp_slope" to 1.6, "detector" to 0.4, "gain" to 2.5)

    private fun assertTyped(value: (String) -> Any) {
        assertEquals(true, value("lim_on"))
        assertEquals(false, value("hp_on"))
        assertEquals(2, (value("hp_slope") as Number).toInt())
        assertEquals(0, (value("detector") as Number).toInt())
        assertEquals(2.5, (value("gain") as Number).toDouble(), 0.0)
    }

    @Test fun aClipsSwitchesAndChoicesAreSentAsWhatTheyAre() {
        film.openFilm()
        film.run { addAudioFx(110, "k75_effect") }
        val saved = ArrayList<Long>()
        film.oneStep { setAudioFxParams(110, 0, mixed) { saved += it } }
        val sent = film.engine.calls("effects.setParam").associate { it.getString("param") to it.get("value") }
        assertTyped { sent.getValue(it) }
        assertEquals(AudioFxCatalog.label("k75_effect"), film.engine.labels.last())
        assertTrue("$saved", saved.single() > 0)
        film.run { setAudioFxParams(110, 0, emptyMap()) { saved += it } }
        film.engine.refuse("effects.setParam", "no such parameter")
        film.refused("no such parameter") { setAudioFxParams(110, 0, mapOf("gain" to 1.0)) { saved += it } }
        assertEquals("nothing was saved", listOf(-1L, -1L), saved.drop(1))
        assertEquals(2.5, film.clip(110).afx.single().params.getValue("gain"), 0.0)
    }

    @Test fun aTracksSwitchesAndChoicesAreSentAsWhatTheyAre() {
        film.openFilm()
        film.run { addTrackFx(0, "k75_effect") }
        val saved = ArrayList<Long>()
        film.oneStep { setTrackFxParams(0, 0, mixed) { saved += it } }
        val sent = film.engine.calls("mixer.setInsert").single().getJSONObject("params")
        assertTyped { sent.get(it) }
        assertTrue("$saved", saved.single() > 0)
        film.run { setTrackFxParams(0, 0, emptyMap()) { saved += it } }
        film.engine.refuse("mixer.setInsert", "track A1 is locked")
        film.refused(Str.t(R.string.projectcontroller_track_locked)) { setTrackFxParams(0, 0, mapOf("gain" to 1.0)) { saved += it } }
        assertEquals(listOf(-1L, -1L), saved.drop(1))
        film.run { toggleTrackFx(0, 4) }
        assertEquals("a slot that isn't there", 2, film.engine.calls("mixer.setInsert").size)
    }

    // ---- where sound goes and comes from

    @Test fun theSourcesSoundGoesToTheChosenTrack() {
        film.openFilm()
        film.run { setTarget(ProjectCoverageFilm.A2) }
        assertEquals(21L, film.seq.audioTarget)
        assertNull(film.seq.videoTarget)
        film.engine.refuse("timeline.setTargeting", "can't target it")
        film.refused("can't target it") { setTarget(ProjectCoverageFilm.V2) }
        assertEquals(21L, film.seq.audioTarget)
    }

    @Test fun aSurroundClipsLayoutIsChosenKeptAndTakenBack() {
        val f = wav("surround.wav", 6)
        val uri = android.net.Uri.fromFile(f)
        fun open() {
            speechCoverageTiming(AudioTiming.Verdict.REGULAR)
            AudioStreams.probeForTest = { listOf(6) }
            AudioStreams.putForTest(uri, listOf(6))
        }
        open()
        film.openSoundFilm(mapOf(1L to f)) { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 2.0, item = 1).put("sourceChannels", org.json.JSONArray().put(0))) }
        val first = checkNotNull(film.controller.props(110)?.layout)
        assertEquals(1L to 0, first.item to first.stream)
        assertEquals(ChannelLayout.Source.ASSUMED, first.current.source)
        assertEquals(ChannelLayouts.choices(6), first.choices)
        assertNull("one channel of it: nothing to fold", film.controller.props(MUSIC)?.layout)
        assertNull("a picture", film.controller.props(100)?.layout)
        assertNull("a file that isn't there", film.controller.props(111)?.layout)

        film.run { setChannelLayout(1, 0, first.choices[2]) }
        assertEquals(first.choices[2], film.controller.props(110)?.layout?.current)
        val saved = ProjectChannelLayouts.toJson()
        ProjectChannelLayouts.load(null)
        film.controller.applyChannelLayouts()
        assertEquals(ChannelLayout.Source.ASSUMED, film.controller.props(110)?.layout?.current?.source)
        ProjectChannelLayouts.load(saved)
        film.controller.applyChannelLayouts()
        assertEquals("kept in the project", first.choices[2], film.controller.props(110)?.layout?.current)
        film.run { setChannelLayout(1, 0, null) }
        assertEquals(ChannelLayout.Source.ASSUMED, film.controller.props(110)?.layout?.current?.source)
    }

    @Test fun onlyMissingSoundThatIsHeardStopsAnExport() {
        val gone = File(film.context.filesDir, "media/gone.mp3")
        film.openSoundFilm(mapOf(SONG to gone)) { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 5.0)) }
        fun missing(audio: Boolean = true, master: Float = 1f) = SONG_NAME in film.controller.missingInUse(audio = audio, master = master)
        assertTrue(missing())
        assertEquals("an export without sound, or with the master down", false to false, missing(audio = false) to missing(master = 0f))
        film.run { setAudioTrack(1, muted = true) }
        assertEquals("muted", false, missing())
        film.run { setAudioTrack(1, muted = false) }
        film.run { setAudioTrack(0, solo = true) }
        assertEquals("another track soloed", false, missing())
        film.run { setAudioTrack(1, solo = true) }
        assertTrue(missing())
    }

    @Test fun beatsOfAnUnknownStreamAreNotLookedFor() {
        val f = wav("song.wav")
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        AudioStreams.probeForTest = { listOf(1) }
        AudioStreams.putForTest(android.net.Uri.fromFile(f), listOf(1))
        film.openSoundFilm(mapOf(SONG to f)) { it.k75Track(1).k75Add(clip(MUSIC, 0.0, 2.0).put("audioStream", 1)) }
        film.refused(Str.t(R.string.beats_not_ready)) { addBeatMarkers(MUSIC) }
        film.messages.clear()
        // a clip that isn't there, and one without a file: nothing to say
        film.run { addBeatMarkers(999); addBeatMarkers(111) }
        assertEquals(emptyList<String>(), film.messages.toList())
        assertEquals(0, film.seq.markers.size)
    }

    // ---- the mix's loudness

    /** The film with only [f] on A2, 0–2 s. */
    private fun openMix(f: File, change: (JSONObject) -> Unit = {}) {
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        AudioStreams.probeForTest = { listOf(1) }
        film.openSoundFilm(mapOf(SONG to f)) { c ->
            c.k75Track(0).put("clips", org.json.JSONArray())
            c.k75Track(1).k75Add(clip(MUSIC, 0.0, 2.0))
            change(c)
        }
    }

    /** The float WAV's samples at [seconds], left and right. */
    private fun frameAt(f: File, seconds: Double): List<Float> = ByteBuffer.wrap(f.readBytes()).order(ByteOrder.LITTLE_ENDIAN).let { b ->
        val at = 44 + (seconds * 48_000).toInt() * 8
        listOf(b.getFloat(at), b.getFloat(at + 4))
    }

    @Test fun theMixIsMeasuredAsItPlaysAndThrownAway() {
        openMix(wav("tone.wav", level = 0.5f))
        val seen = ArrayList<File>()
        var middle = emptyList<Float>()
        K75SoundEngineShadow.meter = { f -> seen += f; middle = frameAt(f, 1.0); """{"lufs":-18.5,"truePeak":-6.0,"lra":3.25}""" }
        assertEquals(Triple(-18.5, -6.0, 3.25), film.call { measureLoudness() }.getOrThrow())
        assertEquals("the sound itself, on both sides", listOf(0.5f, 0.5f), middle.map { Math.round(it * 1000) / 1000f })
        assertEquals(false, seen.single().exists())
        film.call { measureMix(0.5f, 0f) }.getOrThrow()
        assertEquals("under the master", 0.25f, middle.first(), 0.001f)
    }

    @Test fun aSilentOrUnreadableMixHasNoLoudness() {
        openMix(wav("quiet.wav", level = 0f))
        val silent = Str.t(R.string.projectcontroller_mix_silent)
        fun said(answer: String): String? { K75SoundEngineShadow.meter = { answer }; return film.call { measureLoudness() }.exceptionOrNull()?.message }
        assertEquals(silent, said("""{"lufs":-90.0}"""))
        assertEquals(silent, said("{}"))
        assertEquals("not a wav", said("""{"error":"not a wav"}"""))
        assertNotNull("an answer that isn't one", said("nonsense"))
        film.run { setAudioTrack(1, muted = true) }
        assertEquals("nothing is heard: nothing to measure", silent, said("""{"lufs":-18.0}"""))
    }

    @Test fun withoutSoundThereIsNothingToMeasure() {
        film.openSoundFilm { it.k75Track(0).put("clips", org.json.JSONArray()) }
        assertEquals(Str.t(R.string.projectcontroller_no_audio), film.call { measureLoudness() }.exceptionOrNull()?.message)
    }

    // ---- beat markers

    /** 120 BPM: a short, decaying burst every half second. */
    private fun pulseWav(name: String): File = File(film.context.filesDir, "media/$name").let { f ->
        f.parentFile!!.mkdirs()
        speechCoverageWav(f, 48_000, 48_000 * 6) { i, _ ->
            val since = (i % 24_000) / 48_000f
            (if (i / 24 % 2 == 0) 1f else -1f) * (0.02f + 0.9f * kotlin.math.exp(-since * 25f))
        }
    }

    private fun openBeats(f: File, duration: Double = 6.0) {
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        AudioStreams.probeForTest = { listOf(1) }
        AudioStreams.putForTest(android.net.Uri.fromFile(f), listOf(1))
        film.openSoundFilm(mapOf(SONG to f)) { it.k75Track(1).k75Add(clip(MUSIC, 0.0, duration)) }
    }

    /** Stores a 120 BPM waveform for [f], as an earlier reading of it would have. */
    private fun keepPulsePeaks(f: File) {
        val uri = android.net.Uri.fromFile(f)
        val key = "$uri|${se.gendut.klipp.engine.SourceIds.tag(uri)}"
        val peaks = ByteArray(6000) { i -> ((0.05 + 0.9 * kotlin.math.exp(-(i % 500) / 1000.0 * 25)) * 255).toInt().toByte() }
        val dir = File(film.context.cacheDir, "peaks").apply { mkdirs() }
        File(dir, se.gendut.klipp.engine.Peaks.fileName(key)).writeBytes(se.gendut.klipp.engine.Peaks.pack(key, peaks))
    }

    private fun added(n: Int) = Str.t(R.string.beats_added, n)

    @Test fun beatMarkersAreAddedInOneStep() = fallback("pulse.wav") {
        film.oneStep { addBeatMarkers(MUSIC) }
        val n = film.seq.markers.size
        assertTrue("$n markers", n > 1)
        assertEquals(n, film.engine.calls("markers.add").size)
        assertTrue("${film.messages}", added(n) in film.messages)
    }

    @Test fun silenceGivesNoMarkers() {
        openBeats(wav("silent.wav", level = 0f))
        film.run { addBeatMarkers(MUSIC) }
        assertTrue("${film.messages}", Str.t(R.string.beats_none) in film.messages)
        assertEquals(0, film.engine.calls("markers.add").size)
        assertEquals(0, film.seq.markers.size)
    }

    @Test fun refusedMarkersAreNotReportedAsAdded() = fallback("locked.wav") {
        film.engine.refuse("markers.add", "locked") { _ -> true }
        film.run { addBeatMarkers(MUSIC) }
        val tried = film.engine.calls("markers.add").size
        assertTrue("nothing tried", tried > 0)
        assertEquals(0, film.seq.markers.size)
        assertEquals(listOf(Str.t(R.string.projectcontroller_add_marker_failed)), film.messages.toList())
    }

    @Test fun onlyTheMarkersTheEngineTookAreCounted() = fallback("partly.wav") {
        var call = 0
        film.engine.refuse("markers.add", "locked") { _ -> call++ % 2 == 1 }
        film.oneStep { addBeatMarkers(MUSIC) }
        val n = film.seq.markers.size
        assertTrue("$n of $call", n in 1 until call)
        assertEquals(listOf(Str.t(R.string.beats_partial, n, call)), film.messages.toList())
    }

    private fun fallback(name: String, fail: () -> Nothing = { error("decode unavailable") }, test: () -> Unit) {
        val old = SpeechCoverageNative.decoder
        try {
            val f = pulseWav(name)
            openBeats(f)
            keepPulsePeaks(f)
            SpeechCoverageNative.decoder = { fail() }
            test()
        } finally { SpeechCoverageNative.decoder = old }
    }

    @Test fun cancellationDoesNotFallBack() =
        fallback("cancel.wav", { throw kotlinx.coroutines.CancellationException() }) {
            film.run { addBeatMarkers(MUSIC) }
            assertEquals(0, film.engine.calls("markers.add").size)
            assertTrue(Str.t(R.string.beats_none) !in film.messages)
        }

    @Test fun clipShorterThanASecondHasNoBeats() {
        openBeats(pulseWav("short.wav"), duration = 0.5)
        film.refused(Str.t(R.string.beats_none)) { addBeatMarkers(MUSIC) }
    }

    private fun openSurround(change: (JSONObject) -> Unit = {}): android.net.Uri {
        val f = wav("surround.wav", 6)
        val uri = android.net.Uri.fromFile(f)
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        AudioStreams.probeForTest = { listOf(6) }
        AudioStreams.putForTest(uri, listOf(6))
        film.openSoundFilm(mapOf(1L to f), change = change)
        return uri
    }

    private fun told(
        uri: android.net.Uri, stream: Int = 0, n: Int = 6,
        callback: (android.net.Uri, Int, Int) -> Unit = ChannelLayouts.onUnknown!!,
    ): List<String> {
        film.messages.clear()
        callback(uri, stream, n)
        return film.messages.toList()
    }

    private fun assertTold(messages: List<String>) {
        val expected = Str.t(R.string.channel_layout_assumed, film.clip(110).name, ChannelLayouts.assumed(6).label)
        assertEquals(listOf(expected), messages)
    }

    private fun assertSilent(messages: List<String>) = assertEquals(emptyList<String>(), messages)

    @Test fun unknownLayoutIsToldOnlyForTheRightSurroundStream() {
        val uri = openSurround()
        assertTold(told(uri))
        assertSilent(told(android.net.Uri.parse("file:///other.wav")))
        assertSilent(told(uri, stream = 1))
        assertSilent(told(uri, n = 2))
    }

    @Test fun aChosenLayoutIsNotToldAsUnknown() {
        val uri = openSurround()
        assertTold(told(uri))
        film.run { setChannelLayout(1, 0, ChannelLayouts.choices(6)[2]) }
        assertSilent(told(uri))
    }

    @Test fun aLearnedLayoutIsNotToldAsUnknown() {
        val uri = openSurround()
        assertTold(told(uri))
        val known = ChannelLayouts.choices(6)[2].copy(source = ChannelLayout.Source.FILE)
        ChannelLayouts.learned(uri, 0, known)
        assertSilent(told(uri))
    }

    @Test fun pickedChannelsAreNotToldAsUnknownSurround() {
        val uri = openSurround {
            it.k75Track(0).getJSONArray("clips").getJSONObject(0).put("sourceChannels", org.json.JSONArray().put(0))
        }
        assertEquals(listOf(0), film.clip(110).sourceChannels)
        assertNull(film.controller.props(110)?.layout)
        assertSilent(told(uri))
    }

    @Test fun aLateUnknownLayoutSaysNothingAfterAnotherProjectOpens() {
        val uri = openSurround()
        val late = ChannelLayouts.onUnknown!!
        assertTold(told(uri, callback = late))
        film.write("other", "Andra")
        film.run { openProject("other") }
        assertEquals("other", film.controller.currentId)
        assertSilent(told(uri, callback = late))
    }

    private fun twoEffects() {
        film.openFilm()
        film.run { addAudioFx(110, "k75_effect") }
        film.run { addAudioFx(110, "k75_effect") }
    }

    private fun gain(i: Int) = film.clip(110).afx[i].params["gain"]

    @Test fun secondIndexAndRemovedEffectLeaveTheOtherAlone() {
        twoEffects()
        val first = gain(0)
        val second = film.clip(110).afx[1].index
        val saved = ArrayList<Long>()
        film.run { setAudioFxParams(110, second, mapOf("gain" to 2.5)) { saved += it } }
        assertEquals(2.5, gain(1)!!, 0.0)
        assertEquals(first, gain(0))
        film.run { removeAudioFx(110, second) }
        film.refused("there is no effect $second") {
            setAudioFxParams(110, second, mapOf("gain" to 3.0)) { saved += it }
        }
        assertEquals(first, gain(0))
        assertEquals(2, saved.size)
        assertTrue(saved[0] > 0)
        assertEquals(-1L, saved[1])
    }

    @Test fun aMissingClipSavesNothing() {
        twoEffects()
        val before = gain(0)
        val saved = ArrayList<Long>()

        film.refused("clip 999 not found") {
            setAudioFxParams(999, 0, mapOf("gain" to 3.0)) { saved += it }
        }
        assertEquals(listOf(-1L), saved)
        assertEquals(before, gain(0))
    }

    private fun lostRead(
        command: String,
        write: se.gendut.klipp.engine.ProjectController.(Double, (Long) -> Unit) -> Unit,
        sent: (JSONObject) -> Double,
        shown: () -> Double,
        again: Boolean,
    ) {
        val saved = ArrayList<Long>()
        val done: (Long) -> Unit = { saved += it }
        val calls = film.engine.calls(command).size
        val serial = film.controller.snapshot.editSerial
        val lost = Str.t(R.string.projectcontroller_read_project_failed, "läsfel")
        var messages = film.messages.size

        fun step(value: Double, result: Long, writes: Int, message: List<String>) {
            val callbacks = saved.size
            film.run { write(value, done) }
            assertEquals(callbacks + 1, saved.size)
            assertEquals(result, saved.last())
            assertEquals(calls + writes, film.engine.calls(command).size)
            assertEquals(message, film.messages.drop(messages))
            messages = film.messages.size
        }

        try {
            film.engine.snapshotError = "läsfel"
            step(-6.0, -1L, 1, listOf(lost))
            if (again) step(-7.0, -1L, 1, listOf(lost))
            assertEquals(serial, film.controller.snapshot.editSerial)
        } finally {
            film.engine.snapshotError = null
        }
        film.engine.refuse(command, "no such parameter")
        step(-9.0, -1L, 2, listOf("no such parameter"))
        val recovered = film.controller.snapshot.editSerial
        assertTrue("$recovered > $serial", recovered > serial)
        assertEquals(-6.0, shown(), 0.0)

        film.engine.accept()
        film.run { write(-12.0, done) }
        val latest = film.controller.snapshot.editSerial
        assertTrue("$latest > $recovered", latest > recovered)
        assertEquals(latest, saved.last())
        assertEquals(if (again) 4 else 3, saved.size)
        assertEquals(calls + 3, film.engine.calls(command).size)
        assertEquals(-12.0, sent(film.engine.calls(command).last()), 0.0)
        assertEquals(emptyList<String>(), film.messages.drop(messages))
        assertEquals(-12.0, shown(), 0.0)
    }

    private fun clipLost(again: Boolean) {
        film.openFilm()
        film.run { addAudioFx(110, "k75_effect") }
        lostRead("effects.setParam",
            { v, done -> setAudioFxParams(110, 0, mapOf("gain" to v), done) },
            { it.getDouble("value") },
            { film.clip(110).afx.single().params.getValue("gain") },
            again)
    }

    private fun trackLost(again: Boolean) {
        film.openFilm()
        film.run { addTrackFx(0, "k75_effect") }
        lostRead("mixer.setInsert",
            { v, done -> setTrackFxParams(0, 0, mapOf("gain" to v), done) },
            { it.getJSONObject("params").getDouble("gain") },
            { film.controller.snapshot.sequence!!.audio[0].afx.single().params.getValue("gain") },
            again)
    }

    private fun levelLost(again: Boolean) {
        film.openFilm()
        lostRead("effects.setParam",
            { v, done -> setLevel(110, v.toFloat(), done) },
            { it.getDouble("value") },
            { film.clip(110).levelDb },
            again)
    }

    @Test fun clipRefusalAfterLostRead() = clipLost(false)
    @Test fun clipRepeatedLostRead() = clipLost(true)
    @Test fun trackRefusalAfterLostRead() = trackLost(false)
    @Test fun trackRepeatedLostRead() = trackLost(true)
    @Test fun levelRefusalAfterLostRead() = levelLost(false)
    @Test fun levelRepeatedLostRead() = levelLost(true)

    @Test fun queuedLevelCannotChangeTheSameClipNumberInAnotherProject() {
        film.openFilm()
        film.write("other")
        val saved = ArrayList<Long>()
        val before = film.clip(110).levelDb
        val picture = film.clip(100)
        val clipCalls = film.engine.calls("effects.setParam").size
        val trackCalls = film.engine.calls("mixer.setInsert").size
        film.run {
            openProject("other")
            setProps(100, scale = 150f, opacity = 40f)
            setLevel(110, -14f) { saved += it }
            setTrackFxParams(0, 0, mapOf("gain" to 3.0)) { saved += it }
            setAudioFxParams(110, 0, mapOf("gain" to 3.0)) { saved += it }
        }
        assertEquals("other", film.controller.currentId)
        assertEquals(before, film.clip(110).levelDb, 0.0)
        assertEquals(listOf(-1L, -1L, -1L), saved)
        assertEquals(picture.scale, film.clip(100).scale, 0.0)
        assertEquals(picture.opacity, film.clip(100).opacity, 0.0)
        assertEquals(clipCalls, film.engine.calls("effects.setParam").size)
        assertEquals(trackCalls, film.engine.calls("mixer.setInsert").size)
    }

    @Test fun queuedValuesBelongToTheGestureThatSentThem() {
        twoEffects()
        film.run { addTrackFx(0, "k75_effect") }
        val values = mutableMapOf("gain" to 2.5)
        film.run {
            setAudioFxParams(110, 1, values)
            setTrackFxParams(0, 0, values)
            values["gain"] = 4.5
        }
        assertEquals(2.5, gain(1)!!, 0.0)
        assertEquals(2.5, film.seq.audio[0].afx.single().params.getValue("gain"), 0.0)
    }

    @Test fun aSecondEditFromTheCallbackGetsItsOwnSerial() {
        film.openFilm()
        val saved = ArrayList<Long>()
        val before = film.controller.snapshot.editSerial
        film.run {
            setLevel(110, -5f) { first ->
                saved += first
                setLevel(110, -10f) { second -> saved += second }
            }
        }
        assertEquals(2, saved.size)
        assertTrue(saved[0] > before)
        assertTrue(saved[1] > saved[0])
        assertEquals(film.controller.snapshot.editSerial, saved[1])
        assertEquals(-10.0, film.clip(110).levelDb, 0.0)
    }
}
