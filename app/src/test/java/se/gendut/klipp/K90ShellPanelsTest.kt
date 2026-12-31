package se.gendut.klipp

import android.content.Context
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Meters
import se.gendut.klipp.engine.TrackSnap

/** The look, the mixer, loudness, ducking and the voice-over card: small moves, answers that wait, and failures. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi")
class K90ShellPanelsTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val rule = createAndroidComposeRule<ComponentActivity>()

    private val mix = AudioMix()
    private val state = EditorState()
    private val tracks = List(3) { TrackSnap(it + 1L, "A${it + 1}", false, false, emptyList()) }

    /** What was started is under way, and short delays have passed. */
    private fun rest(ms: Long = 200) { rule.waitForIdle(); rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rest() }
    private fun shown(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun panel(tools: AudioTools? = null) {
        rule.setContent { KlippTheme { AudioPanel(mix, state, tools) } }
        rule.waitForIdle()
    }

    @Test fun aFaderIgnoresATrembleAndCatchesAtZero() {
        val saved = mutableListOf<Double>()
        mix.onCommit = { saved += mix.db(it) }
        panel()
        val fader = rule.onNodeWithTag("fader:A1").performScrollTo()
        fader.performTouchInput { down(center); moveBy(Offset(0f, 1f)); up() }
        rule.waitForIdle()
        assertEquals(0.75f, mix.gains[0].value, 1e-4f)
        assertTrue("a tremble saves nothing", saved.isEmpty())
        fun drag(share: Float) {
            fader.performTouchInput { down(center); moveBy(Offset(0f, height * share)) }
            rest()
            assertTrue(mix.dragging[0])
            fader.performTouchInput { up() }
            rest()
        }
        drag(0.4f)
        assertEquals(0.35f, mix.gains[0].value, 0.02f)
        drag(-0.39f)
        assertEquals("near 0 dB it is 0 dB", 0.75f, mix.gains[0].value, 1e-3f)
        assertEquals(2, saved.size); assertEquals(0.0, saved[1], 1e-3)
        assertFalse(mix.dragging[0])
    }

    @Test fun aSilentFaderAndTheMastersOwnLaw() {
        runBlocking { mix.gains[0].snapTo(0f); mix.gains[1].snapTo(0.375f); mix.gains[AudioMix.MASTER].snapTo(0.375f) }
        assertEquals(-60.0, mix.db(0), 0.0)
        assertEquals("half the fader: 6 dB on a track, 12 on the mix", 2 * mix.db(1), mix.db(AudioMix.MASTER), 1e-6)
        assertEquals("−∞", gainToDb(0f)); assertEquals("−12.0", gainToDb(0.375f, squared = true).replace(',', '.'))
    }

    @Test fun theMetersFollowTheSoundAndFallWhenItStops() {
        try {
            Meters.clear()
            for (k in 0..30) { val t = 1_000_000L + k * 10_000L; Meters.report(0, t, 0.7f); Meters.reportMaster(t, 0.2f, 1.2f) }
            Meters.playing(true)
            panel()
            rule.mainClock.autoAdvance = false
            rule.runOnUiThread { state.playing = true }
            repeat(50) { if (mix.levels[0].value < 0.9f) { Meters.position(1_000_000L); rule.k75Step(40) } }
            assertEquals("−3.1 dBFS", 0.948f, mix.levels[0].value, 0.03f)
            assertTrue("over full scale", mix.levels[AudioMix.MASTER].value > 1f)
            assertEquals("nothing on A2", 0f, mix.levels[1].value, 0f)
            Meters.playing(false)
            val loud = mix.levels[0].value
            rule.k75Step(70)
            assertTrue("it falls, not at once", mix.levels[0].value < loud && mix.levels[0].value > loud - 0.2f)
            rule.runOnUiThread { state.playing = false }
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
            assertEquals(0f, mix.levels[0].value, 0.01f)
        } finally { Meters.playing(false); Meters.clear() }
    }

    @Test fun theMetersColorSaysHowLoud() {
        panel()
        rule.runOnIdle { runBlocking { mix.levels[0].snapTo(0.97f); mix.levels[1].snapTo(0.85f); mix.levels[2].snapTo(0.3f) } }
        rule.waitForIdle()
        val colors = listOf(K.Error, Color(0xFFE2C15B), Color(0xFF5BC27A)).map { it.toArgb() }
        for (i in 0..2) {
            val b = rule.onNodeWithTag("fader:A${i + 1}").captureToImage().asAndroidBitmap()
            val seen = (0 until b.width).flatMap { x -> (0 until b.height step 5).map { y -> b.getPixel(x, y) } }.toSet()
            assertEquals("A${i + 1}", listOf(colors[i]), colors.filter { it in seen })
        }
    }

    @Test fun theLookWithoutAPageOfItsOwn() {
        val grade = ColorGrade().apply { lutName = "Not on this phone" }
        var imports = 0
        rule.setContent { KlippTheme { Column(Modifier.verticalScroll(rememberScrollState())) { ColorPanel(grade, { imports++ }, scroll = false) } } }
        fun chip(text: Int) { rule.onAllNodesWithText(Str.t(text)).onLast().performSemanticsAction(SemanticsActions.OnClick); rest(2000) }
        assertTrue(shown("prop:lookLut"))
        chip(R.string.panels_lut_trilinear); assertFalse(grade.tetra)
        chip(R.string.panels_lut_tetra); assertTrue(grade.tetra)
        chip(R.string.panels_lut_import); assertEquals(1, imports)
        chip(R.string.panels_lut_none)
        assertNull(grade.lutName); assertFalse("no LUT, no strength", shown("prop:lookLut"))
        for ((tag, to) in listOf("lookExposure" to 0.9f, "lookContrast" to 0.1f))
            rule.onNodeWithTag("prop:$tag").performScrollTo().performTouchInput { down(center); moveTo(Offset(width * to, centerY)); up() }
        rule.waitForIdle()
        assertEquals(0.8f, grade.exposure.value, 0.03f); assertEquals(-0.8f, grade.contrast.value, 0.03f)
        chip(R.string.panels_preset_warm)
        assertEquals(listOf(0.1f, 0.15f, 0.55f, 0.1f, 0.15f), grade.all.map { Math.round(it.value * 100) / 100f })
        rule.onAllNodesWithText(Str.t(R.string.panels_reset)).onFirst().performSemanticsAction(SemanticsActions.OnClick)
        rest(2000)
        for (a in grade.all) assertEquals(0f, a.value, 0.01f)
    }

    @Test fun loudnessIsMeasuredOnceAtATimeAndAFailureChangesNothing() {
        var gate = CompletableDeferred<Result<Triple<Double, Double, Double>>>()
        var asked = 0; var saved = 0
        mix.onCommit = { saved++ }
        state.openTab = "audioTab:loudness"
        panel(AudioTools({ tracks }, { _, _, _ -> }, {}, measure = { asked++; gate.await() }, voiceOver = VoiceOverUi()))
        fun answer(r: Result<Triple<Double, Double, Double>>) { rule.runOnUiThread { gate.complete(r) }; rest(); gate = CompletableDeferred() }
        for (button in listOf("measure", "normalize")) {
            asked = 0
            tap(button); tap("measure"); tap("normalize")
            assertEquals("$button: one at a time", 1, asked)
            rule.onNodeWithTag("lufs").assertTextEquals(Str.t(R.string.panels_measuring_value))
            answer(Result.failure(IllegalStateException("no sound: $button")))
            rule.onNodeWithTag("loudness:msg").assertTextEquals("no sound: $button")
            rule.onNodeWithTag("lufs").assertTextEquals("– LUFS")
        }
        assertEquals(0 to 0f, saved to mix.normDb)
        // the peaks stand in the way, and there is no limiter to take them
        tap("normalize"); answer(Result.success(Triple(-30.0, -1.0, 4.0)))
        rule.onNodeWithTag("loudness:msg").assertTextEquals(Str.t(R.string.panels_normalize_limited, -30.0).replace('-', '−'))
        assertEquals(0f, mix.normDb, 1e-4f)
        tap("target:-23"); tap("normalize"); answer(Result.success(Triple(-20.0, -10.0, 4.0)))
        rule.onNodeWithTag("loudness:msg").assertTextEquals(Str.t(R.string.panels_normalize_done, -3.0, -23.0).replace('-', '−'))
        assertEquals(-3f, mix.normDb, 1e-4f); assertTrue(mix.normalized)
        tap("normalize:remove")
        assertEquals(0f, mix.normDb, 0f); assertFalse(shown("normalize:remove") || shown("loudness:msg"))
    }

    @Test fun duckingListensOnceAndTellsWhatItFound() {
        val gate = CompletableDeferred<Result<Int>>()
        val asked = mutableListOf<String>()
        state.openTab = "audioTab:ducking"
        panel(AudioTools({ tracks }, { _, _, _ -> }, {}, measure = { error("not asked for") }, voiceOver = VoiceOverUi(),
            duck = { t, db -> asked += "duck $t $db"; gate.await() }, unduck = { asked += "unduck $it"; Result.failure(IllegalStateException("track gone")) }))
        tap("duck:track:2"); tap("duck:db:-18")
        tap("duck:go"); tap("duck:go"); tap("duck:remove")
        assertEquals("one at a time", listOf("duck 2 -18.0"), asked)
        rule.onNodeWithTag("duck:go").assertTextEquals(Str.t(R.string.panels_duck_listening))
        rule.runOnUiThread { gate.complete(Result.success(0)) }
        rest()
        rule.onNodeWithTag("duck:msg").assertTextEquals(Str.t(R.string.panels_duck_no_speech, 3))
        tap("duck:remove")
        assertEquals("unduck 2", asked.last())
        rule.onNodeWithTag("duck:msg").assertTextEquals("track gone")
    }

    @Test fun theVoiceOverKeepsItsTrackWhileItRuns() {
        val prefs = RuntimeEnvironment.getApplication().getSharedPreferences("klipp", Context.MODE_PRIVATE)
        val calls = mutableListOf<String>()
        val vo = VoiceOverUi().apply {
            tracks = 5; phase = 2; onStart = { calls += "start" }; onStop = { calls += "stop" }; locked = { it == 3 }
            findLeft = { throw java.io.IOException("folder gone") }
        }
        rule.setContent { KlippTheme { Column { VoiceOverCard(vo) } } }
        tap("voTrack:3")
        assertEquals("not during the countdown", 1, vo.track)
        tap("voCancel"); assertEquals(listOf("stop"), calls)
        rule.runOnUiThread { vo.phase = 0 }; rule.waitForIdle()
        tap("voTrack:3")
        assertEquals(3, vo.track)
        tap("voStart"); assertEquals("a locked track takes no recording", listOf("stop"), calls)
        assertFalse("takes that can't be read are not offered", shown("voLeft"))
        tap("voTrack:4")
        tap("voStart"); assertEquals(listOf("stop", "start"), calls)
        assertFalse(prefs.getBoolean("voicePlacementUsed", false))
        rule.runOnUiThread { vo.phase = -1 }; rule.waitForIdle()
        assertTrue(prefs.getBoolean("voicePlacementUsed", false))
        tap("voStop"); assertEquals("stop", calls.last())
    }

    @Test fun theMicrophonesLeadIsNeverNegativeNorLong() {
        val vo = VoiceOverUi().apply { startTime = 2f; recordingFrom = SystemClock.elapsedRealtime() - 600 }
        assertEquals("the film has not moved", 0.0, vo.leadAt(2f), 0.0)
        assertEquals(0.5, vo.leadAt(2.1f), 0.05)
        assertEquals(0.0, vo.leadAt(9f), 0.0)
        vo.recordingFrom -= 60_000
        assertEquals(5.0, vo.leadAt(2.1f), 0.0)
    }
}
