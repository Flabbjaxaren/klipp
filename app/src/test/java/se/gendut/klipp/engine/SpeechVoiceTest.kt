package se.gendut.klipp.engine

import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Locale

/** The alpha.15 review's F28/F29: text read aloud by a voice on the phone itself, and kept per voice. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SpeechVoiceTest {
    private fun voice(name: String, locale: Locale, network: Boolean, quality: Int = Voice.QUALITY_NORMAL, missing: Boolean = false) =
        Voice(name, locale, quality, Voice.LATENCY_NORMAL, network, if (missing) setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) else emptySet())

    /** F29: a voice that needs the network sends the text away – never chosen; nothing else for the language: none. */
    @Test fun onlyAVoiceOnThePhoneIsChosen() {
        val sv = Locale("sv", "SE")
        val net = voice("sv-net", sv, network = true, quality = Voice.QUALITY_VERY_HIGH)
        assertNull("only a network voice", SpeechFile.offlineVoice(listOf(net), sv))
        assertNull("only one not downloaded", SpeechFile.offlineVoice(listOf(voice("sv-x", sv, false, missing = true)), sv))
        val local = voice("sv-local", sv, network = false)
        val better = voice("sv-local-hq", sv, network = false, quality = Voice.QUALITY_HIGH)
        val fi = voice("sv-fi", Locale("sv", "FI"), network = false, quality = Voice.QUALITY_VERY_HIGH)
        assertEquals("sv-local-hq", SpeechFile.offlineVoice(listOf(net, local, better, fi, voice("en", Locale.US, false)), sv)?.name)
        // the language's voice of another country when the country has none
        assertEquals("sv-fi", SpeechFile.offlineVoice(listOf(net, fi), sv)?.name)
    }

    /** F28: the kept file is per engine and voice – another voice chosen on the phone reads the text anew. */
    @Test fun theKeptFileIsPerVoice() {
        val a = SpeechFile.cacheName(Locale("sv"), "com.google.android.tts", "sv-local", "Hej")
        assertEquals(a, SpeechFile.cacheName(Locale("sv"), "com.google.android.tts", "sv-local", "Hej"))
        assertNotEquals(a, SpeechFile.cacheName(Locale("sv"), "com.google.android.tts", "sv-other", "Hej"))
        assertNotEquals(a, SpeechFile.cacheName(Locale("sv"), "org.other.tts", "sv-local", "Hej"))
    }
}
