package se.gendut.klipp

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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.TrackSnap

/** The alpha.14 review's B12: a loudness reading of audio that has changed since is not shown as the mix now. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class LoudnessStaleTest {
    @get:Rule val rule = createComposeRule()

    @Test fun anOldReadingIsMarkedOutOfDate() {
        var audio by mutableStateOf(1)
        val tools = AudioTools(
            tracks = { listOf(TrackSnap(1, "A1", false, false, emptyList())) }, toggleKf = { _, _, _ -> }, clearKf = {},
            measure = { Result.success(Triple(-19.9, -11.9, 4.0)) }, voiceOver = VoiceOverUi(), audioKey = { audio },
        )
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { AudioPanel(AudioMix(), EditorState(), tools) } } }
        rule.onNodeWithTag("audioTab:loudness").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("measure").performScrollTo().performClick()
        rule.waitUntil(3000) { runCatching { rule.onNodeWithTag("lufs").assertTextContains("19,9", substring = true); true }.getOrDefault(false) }
        rule.onNodeWithTag("lufs:stale").assertDoesNotExist()
        // the audio changes (a clip removed, a track level changed, another project opened)
        audio = 2
        rule.waitForIdle()
        rule.onNodeWithTag("lufs").assertTextContains("– LUFS")
        rule.onNodeWithTag("lufs:stale").assertExists()
        // measured again: current
        rule.onNodeWithTag("measure").performScrollTo().performClick()
        rule.waitUntil(3000) { runCatching { rule.onNodeWithTag("lufs:stale").assertDoesNotExist(); true }.getOrDefault(false) }
    }
}
