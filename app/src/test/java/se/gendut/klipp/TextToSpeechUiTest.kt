package se.gendut.klipp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SpeechFile
import java.io.File
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-rSE-w400dp-h800dp")
class TextToSpeechUiTest {
    @get:Rule val rule = createComposeRule()
    private fun lang(tag: String, vararg voices: String) = Locale.forLanguageTag(tag).let { l ->
        SpeechFile.Language(SpeechFile.key(l), l, voices.map { SpeechFile.LocalVoice(it, l) }) }

    @Test fun languageAndVoiceAreChosenAndHeard() {
        val made = ArrayList<String>(); var heard: File? = null; var added: String? = null
        rule.setContent { KlippTheme { TextToSpeechCard({ _, t, _ -> added = t }, listen = { heard = it },
            load = { listOf(lang("sv-SE", "sv1"), lang("en-US", "us1", "us2"), lang("en-GB", "gb1")) },
            make = { _, t, v -> made += "${v.name}:$t"; SpeechFile.Result(File("/x/${v.name}.wav"), 1.0) }) } }
        rule.onNodeWithTag("ttsListen").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("ttsText").performTextInput("Hej")
        rule.onNodeWithTag("ttsVoice").assertDoesNotExist() // one Swedish voice: nothing to choose
        rule.onNodeWithTag("ttsListen").performScrollTo().assertIsEnabled().performClick()
        rule.runOnIdle { assertEquals("sv1.wav", heard?.name) }
        rule.onNodeWithTag("ttsLanguage").performScrollTo().performClick()
        rule.onNodeWithTag("ttsLanguage:eng-USA").performClick()
        rule.runOnIdle { assertNull("another language stops the sound", heard) }
        rule.onNodeWithTag("ttsVoice").performScrollTo().performClick()
        rule.onNodeWithTag("ttsVoice:1").performClick()
        rule.onNodeWithTag("ttsAdd").performScrollTo().performClick()
        rule.runOnIdle { assertEquals(listOf("sv1:Hej", "us2:Hej"), made); assertEquals("Hej", added) }
    }

    @Test fun aMissingLanguageIsSaidAndNothingIsReadInAnother() {
        rule.setContent { KlippTheme { TextToSpeechCard({ _, _, _ -> }, load = { listOf(lang("en-US", "us1")) }) } }
        rule.onNodeWithTag("ttsText").performTextInput("Hej")
        rule.onNodeWithTag("ttsProblem").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ttsAdd").performScrollTo().assertIsNotEnabled()
        rule.onNodeWithTag("ttsMore").performScrollTo().assertIsDisplayed()
    }

    @Test fun noEngineIsSaid() {
        rule.setContent { KlippTheme { TextToSpeechCard({ _, _, _ -> }, load = { error("no engine") }) } }
        rule.onNodeWithTag("ttsProblem").performScrollTo().assertIsDisplayed()
        rule.onNodeWithTag("ttsLanguage").assertDoesNotExist()
    }

    /** What was being made for an earlier text, voice or an open sheet is neither added nor played, nor reported as failed. */
    @Test fun aChangeOrTheSheetClosingDropsWhatIsBeingMade() {
        val turns = ArrayList<CompletableDeferred<SpeechFile.Result?>>(); val added = ArrayList<String>(); val heard = ArrayList<File>()
        var open by mutableStateOf(true)
        rule.setContent { KlippTheme { TextToSpeechCard({ f, _, _ -> added += f.name }, listen = { if (it != null) heard += it }, open = open,
            load = { listOf(lang("sv-SE", "sv1", "sv2")) }, make = { _, _, _ -> CompletableDeferred<SpeechFile.Result?>().also { turns += it }.await() }) } }
        fun done(i: Int) = rule.runOnIdle { turns[i].complete(SpeechFile.Result(File("/x/$i.wav"), 1.0)) }
        rule.onNodeWithTag("ttsText").performTextInput("A")
        rule.onNodeWithTag("ttsAdd").performScrollTo().performClick()
        rule.onNodeWithTag("ttsText").performTextInput("B")
        rule.onNodeWithTag("ttsAdd").performScrollTo().assertIsEnabled()
        done(0)
        rule.onNodeWithTag("ttsListen").performScrollTo().performClick()
        rule.onNodeWithTag("ttsVoice").performScrollTo().performClick()
        rule.onNodeWithTag("ttsVoice:1").performClick()
        rule.runOnIdle { turns[1].complete(null) }
        rule.onNodeWithTag("ttsProblem").assertDoesNotExist()
        rule.onNodeWithTag("ttsAdd").performScrollTo().performClick()
        rule.runOnIdle { open = false }
        done(2)
        rule.runOnIdle { assertEquals(emptyList<String>(), added); assertEquals(emptyList<File>(), heard) }
    }
}
