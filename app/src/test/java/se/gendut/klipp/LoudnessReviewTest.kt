package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TrackSnap

/** The alpha.15 review's loudness findings (F07, F11, F12, F13, F30): what is measured, written and shown belongs together. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class LoudnessReviewTest {
    @get:Rule val rule = createComposeRule()

    private fun show(mix: AudioMix, tools: AudioTools) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { AudioPanel(mix, EditorState(), tools) } } }
        rule.onNodeWithTag("audioTab:loudness").performClick(); rule.waitForIdle()
    }
    private val track = listOf(TrackSnap(1, "A1", false, false, emptyList()))

    /** F07: the sound changed (an edit, another project opened) while Normalize measured: nothing is written into it. */
    @Test fun aNormalizationOfSoundThatChangedMeanwhileIsNotApplied() {
        var audio by mutableStateOf(1)
        val mix = AudioMix()
        show(mix, AudioTools(
            tracks = { track }, toggleKf = { _, _, _ -> }, clearKf = {}, voiceOver = VoiceOverUi(), audioKey = { audio },
            measure = { audio = 2; Result.success(Triple(-20.0, -10.0, 4.0)) },
        ))
        rule.onNodeWithTag("normalize").performScrollTo().performClick()
        rule.waitUntil(3000) { runCatching { rule.onNodeWithTag("loudness:msg").assertExists(); true }.getOrDefault(false) }
        assertEquals("not applied", 0f, mix.normDb, 0f)
        rule.onNodeWithTag("loudness:msg").assertTextContains("mät igen", substring = true)
    }

    /**
     * F30 + F12: a reading through the limiter is labelled with the master values it was measured at (it took those read
     * after the wait), and with the master changed since, no sum of the raw reading is shown as if limited.
     */
    @Test fun aLimitedReadingIsShownOnlyForTheMasterItWasMeasuredAt() {
        val mix = AudioMix().apply { normBoostDb = 3f }
        show(mix, AudioTools(
            tracks = { track }, toggleKf = { _, _, _ -> }, clearKf = {}, voiceOver = VoiceOverUi(), audioKey = { 1 },
            measure = { Result.success(Triple(-20.0, -4.0, 4.0)) },
            measureMix = { _, _ ->
                // the master moved while the mix was measured
                mix.gains[AudioMix.MASTER].snapTo(0.4f)
                Result.success(Triple(-14.0, -1.0, 3.0))
            },
        ))
        rule.onNodeWithTag("measure").performScrollTo().performClick()
        rule.waitUntil(3000) { runCatching { rule.onNodeWithTag("measure").assertTextContains("Mät", substring = true); true }.getOrDefault(false) }
        rule.waitForIdle()
        rule.onNodeWithTag("lufs").assertTextContains("– LUFS")
        rule.onNodeWithTag("lufs:stale").assertExists()
    }

    /** F13: a normalization that falls short of the target says so (it said "normalized to" the value reached). */
    @Test fun aNormalizationShortOfTheTargetSaysSo() {
        val mix = AudioMix()
        show(mix, AudioTools(
            tracks = { track }, toggleKf = { _, _, _ -> }, clearKf = {}, voiceOver = VoiceOverUi(), audioKey = { 1 },
            measure = { Result.success(Triple(-35.0, -1.0, 4.0)) },
            // the limiter keeps taking what is raised: the mix never gets past −15.3
            measureMix = { _, _ -> Result.success(Triple(-15.3, -1.0, 4.0)) },
        ))
        rule.onNodeWithTag("normalize").performScrollTo().performClick()
        rule.waitUntil(3000) { runCatching { rule.onNodeWithTag("loudness:msg").assertExists(); true }.getOrDefault(false) }
        rule.onNodeWithTag("loudness:msg").assertTextContains("inte ända fram", substring = true)
    }

    /** F11: the reading's key holds what the measurement depends on beyond the tracks – Mono, sample rate, the files. */
    @Test fun theLoudnessKeyHoldsMonoRateAndFiles() {
        fun seq(edit: (JSONObject) -> Unit = {}) = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot_audio.json")!!.readText()).also { o -> edit(o.getJSONObject("sequence")) }).sequence
        val uris: (Long) -> Uri? = { Uri.parse("file:///m/$it.mp4") }
        val base = loudnessKey(3, seq(), uris)
        assertEquals(base, loudnessKey(3, seq(), uris))
        assertNotEquals("epoch", base, loudnessKey(4, seq(), uris))
        assertNotEquals("mono", base, loudnessKey(3, seq { it.put("mix", "Mono") }, uris))
        assertNotEquals("rate", base, loudnessKey(3, seq { it.put("sampleRate", 44100) }, uris))
        assertNotEquals("a file relinked", base, loudnessKey(3, seq(), { Uri.parse("file:///n/$it.mp4") }))
        assertNotEquals("a file offline", base, loudnessKey(3, seq(), { null }))
        assertTrue(base.toString().isNotEmpty()); assertFalse(base == null)
    }
}
