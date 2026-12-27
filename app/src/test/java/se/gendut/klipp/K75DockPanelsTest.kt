package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.TrackSnap
import java.io.File
import kotlin.math.abs

/** The sound page (mixer, effects, loudness, ducking), the voice-over card and the timeline's look. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockPanelsTest {
    @get:Rule val rule = createComposeRule()

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun tapText(text: String) { rule.onNodeWithText(text).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }

    private val log = ArrayList<String>()
    private val mix = AudioMix().apply { onCommit = { log += "commit $it" }; onFlags = { log += "flags $it" } }
    private val state = EditorState()
    private var tracks by mutableStateOf(listOf(track(1), track(2)))
    private var audio by mutableIntStateOf(1)
    private var reading: Result<Triple<Double, Double, Double>> = Result.success(Triple(-20.0, -10.0, 4.0))
    private var whileMeasuring: () -> Unit = {}

    private fun track(id: Long, kf: List<Pair<Double, Double>> = emptyList(), afx: List<AfxSnap> = emptyList()) =
        TrackSnap(id, "A$id", false, false, emptyList(), volKf = kf, afx = afx)

    private fun panel(
        limiter: (suspend (Float, Float) -> Result<Triple<Double, Double, Double>>)? = null,
        duck: suspend (Int, Double) -> Result<Int> = { _, _ -> Result.success(0) },
        unduck: suspend (Int) -> Result<Int> = { Result.success(0) },
        fx: ((Int) -> AfxRackOps)? = null,
    ) {
        val tools = AudioTools(
            tracks = { tracks }, toggleKf = { _, _, _ -> }, clearKf = { log += "clear $it" },
            measure = { whileMeasuring(); reading }, measureMix = limiter, audioKey = { audio }, voiceOver = VoiceOverUi(),
            duck = duck, unduck = unduck, trackFx = fx,
        )
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { AudioPanel(mix, state, tools) } } }
        rule.waitForIdle()
    }

    private fun lufs(v: Double) = "%.1f LUFS".format(v).replace('-', '−')

    // ------------------------------------------------------------------ loudness

    @Test fun aReadingFollowsTheMasterAndGoesOutOfDateWithTheSound() {
        panel()
        tap("audioTab:loudness")
        rule.onNodeWithTag("lufs").assertTextEquals("– LUFS")
        tap("measure")
        rule.onNodeWithTag("lufs").assertTextEquals(lufs(-20.0))
        ui { mix.normDb = 3f }
        rule.onNodeWithTag("lufs").assertTextEquals(lufs(-17.0))
        assertFalse(has("lufs:stale"))
        ui { audio++ }
        rule.onNodeWithTag("lufs").assertTextEquals("– LUFS")
        assertTrue(has("lufs:stale"))
        reading = Result.failure(IllegalStateException("Inget ljud"))
        tap("measure")
        rule.onNodeWithTag("loudness:msg").assertTextEquals("Inget ljud")
        tap("target:-23")
        assertEquals(-23f, mix.normTarget, 0f)
        assertEquals(listOf("commit ${AudioMix.MASTER}"), log)
    }

    @Test fun normalizingRaisesToTheTargetOrAsFarAsThePeaksAllow() {
        mix.normTarget = -14f
        panel()
        tap("audioTab:loudness")
        tap("normalize")
        assertEquals(6f, mix.normDb, 1e-3f)
        rule.onNodeWithTag("loudness:msg").assertTextEquals(Str.t(R.string.panels_normalize_done, 6.0, -14.0).replace('-', '−'))
        // peaks at −3 dBTP leave room for 2 dB
        reading = Result.success(Triple(-20.0, -3.0, 4.0))
        tap("normalize")
        assertEquals(2f, mix.normDb, 1e-3f)
        assertEquals(0f, mix.normBoostDb, 0f)
        rule.onNodeWithTag("loudness:msg").assertTextEquals(Str.t(R.string.panels_normalize_limited, -18.0).replace('-', '−'))
        tap("normalize:remove")
        assertFalse(mix.normalized)
        assertFalse(has("normalize:remove")); assertFalse(has("loudness:msg"))
        assertEquals(3, log.size)
    }

    @Test fun theLimiterTakesTheMixPastItsPeaks() {
        mix.normTarget = -14f
        reading = Result.success(Triple(-20.0, -3.0, 4.0))
        val boosts = ArrayList<Float>()
        panel(limiter = { _, boost -> boosts += boost; Result.success(Triple(if (boosts.size == 1) -15.0 else -14.0, -1.0, 3.0)) })
        tap("audioTab:loudness"); tap("normalize")
        assertEquals("a second time, for what the limiter took", listOf(4f, 5f), boosts)
        assertEquals(5f, mix.normBoostDb, 1e-3f)
        rule.onNodeWithTag("lufs").assertTextEquals(lufs(-14.0))
        // the master moved: that reading is not of this mix any more
        ui { mix.normBoostDb = 2f }
        rule.onNodeWithTag("lufs").assertTextEquals("– LUFS")
        assertTrue(has("lufs:stale"))
        tap("measure")
        assertEquals(2f, boosts.last(), 0f)
        rule.onNodeWithTag("lufs").assertTextEquals(lufs(-14.0))
    }

    @Test fun nothingIsWrittenWhenTheSoundChangedMeanwhile() {
        mix.normTarget = -14f
        whileMeasuring = { audio++ }
        panel()
        tap("audioTab:loudness"); tap("normalize")
        assertEquals(0f, mix.normDb, 0f)
        assertTrue(log.isEmpty())
        rule.onNodeWithTag("loudness:msg").assertTextEquals(Str.t(R.string.panels_normalize_changed))
    }

    @Test fun theSumsBehindTheLoudness() {
        assertEquals(6.0, normalizeDb(-20.0, -10.0, 0.0, -14.0), 1e-9)
        assertEquals("the fader is reckoned in", 9.0, normalizeDb(-20.0, -10.0, -3.0, -14.0), 1e-9)
        assertEquals(40.0, normalizeDb(-90.0, -90.0, 0.0, -14.0), 0.0)
        assertEquals(-40.0, normalizeDb(50.0, 0.0, 0.0, -14.0), 0.0)
        assertNull(runBlocking { reachWithLimiter(-14.0, 3.0) { null } })
        var n = 0
        val r = runBlocking { reachWithLimiter(-14.0, 50.0) { n++; Triple(-20.0, -1.0, 2.0) } }
        assertEquals("no more than three times, no more than 30 dB", 3 to 30.0, n to r!!.first)
        assertEquals(0f, dbToFader(-60.0), 0f)
        assertEquals(0.75f, dbToFader(0.0), 1e-6f)
        assertEquals(1f, dbToFader(20.0), 0f)
        assertEquals("−∞", gainToDb(0f))
        assertEquals("+" + "%.1f".format(0f), gainToDb(0.75f))
        assertEquals("−" + "%.1f".format(6.0206f), gainToDb(0.375f))
        assertEquals("−" + "%.1f".format(12.0412f), gainToDb(0.375f, squared = true))
    }

    // ------------------------------------------------------------------ mixer, effects, ducking

    @Test fun theMixerFollowsTheTracksAutomation() {
        tracks = listOf(track(1, kf = listOf(0.0 to -6.0, 4.0 to -6.0)), track(2))
        mix.normDb = -2f
        state.playhead = 2f
        panel()
        assertEquals(dbToFader(-6.0), mix.gains[0].value, 1e-3f)
        assertEquals("no automation: the fader's own", 0.75f, mix.gains[1].value, 0f)
        assertTrue(has("mix:norm")); assertTrue(has("mixer:auto")); assertFalse(has("mixer:strips"))
        assertFalse(has("kfClear:A2"))
        tap("kfClear:A1")
        rule.onAllNodesWithText("M")[1].performSemanticsAction(SemanticsActions.OnClick)
        rule.onAllNodesWithText("S")[0].performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        assertTrue(mix.mute[1]); assertTrue(mix.solo[0])
        rule.onNodeWithTag("fader:A2").performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        rule.waitForIdle()
        assertEquals(0.5f, mix.gains[1].value, 0f)
        assertEquals(listOf("clear 0", "flags 1", "flags 0", "commit 1"), log)
        ui { tracks = (1L..5L).map { track(it) } }
        assertTrue("more than three scroll", has("mixer:strips"))
        assertTrue(has("fader:A5")); assertFalse(has("mixer:auto"))
    }

    @Test fun theEffectsTabIsForAdvancedModeAndExistingTracks() {
        tracks = listOf(track(1, afx = listOf(AfxSnap(0, "denoise", true, emptyMap()))), track(2))
        state.audioFxTrack = 7
        state.openTab = "audioTab:effects"
        val asked = ArrayList<Int>()
        panel(fx = { i -> asked += i; AfxRackOps({}, {}, {}, { _, _, _ -> }, { _, _ -> }, { _, _, _ -> }) })
        assertNull("opened once", state.openTab)
        assertEquals("a track that is gone: the first", 0, state.audioFxTrack)
        rule.onNodeWithTag("fxTrack:0").assertTextEquals("A1 · 1")
        tap("fxTrack:1")
        assertEquals(1, state.audioFxTrack)
        assertEquals(1, asked.last())
        ui { state.switchMode(true) }
        assertFalse(has("audioTab:effects"))
        assertTrue(has("audioTab:ducking"))
    }

    @Test fun duckingSaysWhatItDid() {
        val asked = ArrayList<String>()
        var answer: Result<Int> = Result.success(2)
        panel(duck = { t, db -> asked += "duck $t $db"; answer }, unduck = { t -> asked += "unduck $t"; answer })
        tap("audioTab:ducking")
        tap("duck:go")
        rule.onNodeWithTag("duck:msg").assertTextEquals(Str.p(R.plurals.panels_duck_done, 2, 2, 2))
        tap("duck:track:0"); tap("duck:db:-18"); tap("duck:remove")
        rule.onNodeWithTag("duck:msg").assertTextEquals(Str.p(R.plurals.panels_duck_removed, 2, 2))
        answer = Result.success(0)
        tap("duck:go")
        rule.onNodeWithTag("duck:msg").assertTextEquals(Str.t(R.string.panels_duck_no_speech, 1))
        tap("duck:remove")
        rule.onNodeWithTag("duck:msg").assertTextEquals(Str.t(R.string.panels_duck_none, 1))
        answer = Result.failure(IllegalStateException("Spåret är låst"))
        tap("duck:go")
        rule.onNodeWithTag("duck:msg").assertTextEquals("Spåret är låst")
        assertEquals(listOf("duck 1 -12.0", "unduck 0", "duck 0 -18.0", "unduck 0", "duck 0 -18.0"), asked)
    }

    // ------------------------------------------------------------------ voice-over

    @Test fun aVoiceOverStartsStopsAndRespectsALock() {
        val vo = VoiceOverUi().apply {
            onStart = { log += "start" }; onStop = { log += "stop" }
            locked = { it == 0 }; notice = { if (it == 0) "Låst" else null }
        }
        rule.setContent { KlippTheme { Column { VoiceOverCard(vo) } } }
        rule.waitForIdle()
        assertFalse(has("voNotice"))
        tap("voTrack:0")
        rule.onNodeWithTag("voNotice").assertTextEquals("Låst")
        tap("voStart")
        assertTrue("not on a locked track", log.isEmpty())
        tap("voTrack:2"); tap("voStart")
        ui { vo.phase = 2 }
        tap("voTrack:1")
        assertEquals("the track is settled once it counts down", 2, vo.track)
        tap("voCancel")
        ui { vo.phase = -1 }
        tap("voStop")
        assertEquals(listOf("start", "stop", "stop"), log)
        ui { vo.phase = 0; vo.tracks = 5 }
        tap("voTrack:4")
        assertEquals(4, vo.track)
    }

    @Test fun takesLeftBehindArePlacedOrThrownAwayAfterAsking() {
        val a = File("a.m4a"); val b = File("b.m4a")
        val vo = VoiceOverUi().apply { findLeft = { listOf(a, b) }; placeLeft = { log += "place ${it.name}" }; dropLeft = { log += "drop ${it.name}" } }
        rule.setContent { KlippTheme { Column { VoiceOverCard(vo) } } }
        rule.waitForIdle()
        rule.onAllNodesWithTag("voLeft:place")[0].performSemanticsAction(SemanticsActions.OnClick)
        rule.waitForIdle()
        tap("voLeft:drop")
        assertEquals("asked first", listOf("place a.m4a"), log)
        tap("voLeft:drop")
        assertEquals(listOf("place a.m4a", "drop b.m4a"), log)
        assertFalse(has("voLeft"))
    }

    // ------------------------------------------------------------------ the look

    @Test fun aPresetSetsTheLookAndResetTakesItAway() {
        val grade = ColorGrade()
        var imports = 0
        rule.setContent { KlippTheme { ColorPanel(grade, { imports++ }) } }
        rule.waitForIdle()
        tapText(Str.t(R.string.panels_preset_bw))
        rule.waitUntil(5000) { abs(grade.sat.value + 1f) < 1e-3f && abs(grade.contrast.value - 0.35f) < 1e-3f }
        assertEquals(0f, grade.exposure.value, 1e-3f)
        tapText(Str.t(R.string.panels_reset))
        rule.waitUntil(5000) { grade.all.all { abs(it.value) < 1e-3f } }
        assertFalse("no LUT, no strength", has("prop:lookLut"))
        ui { grade.lutName = "Egen" }
        assertTrue(has("prop:lookLut"))
        tapText(Str.t(R.string.panels_lut_trilinear))
        assertFalse(grade.tetra)
        tapText(Str.t(R.string.panels_lut_tetra))
        assertTrue(grade.tetra)
        tapText(Str.t(R.string.panels_lut_import))
        assertEquals(1, imports)
    }
}
