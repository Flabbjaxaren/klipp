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

    /** Only voices on the phone, one entry per country, three-letter engines too, the double "-language" voice left out. */
    @Test fun theLanguagesOnThePhone() {
        val sv = Locale("sv", "SE")
        val all = SpeechFile.languages(listOf(voice("sv-b", sv, false), voice("sv-a", sv, false), voice("sv-SE-language", sv, false),
            voice("sv-net", sv, true), voice("us", Locale.US, false), voice("gb", Locale.UK, false), voice("de", Locale.GERMANY, false, missing = true)))
        assertEquals(setOf("swe-SWE", "eng-USA", "eng-GBR"), all.map { it.key }.toSet())
        assertEquals(listOf("sv-a", "sv-b"), all.first { it.key == "swe-SWE" }.voices.map { it.name })
        assertEquals("swe-SWE", SpeechFile.key(Locale("swe", "SWE")))
        assertEquals("eng-GBR", SpeechFile.choose(all, "eng-GBR", sv)?.key)
        assertEquals("swe-SWE", SpeechFile.choose(all, "fra-FRA", sv)?.key)
        assertEquals("swe-SWE", SpeechFile.choose(all, null, Locale("sv"))?.key)
        assertNull(SpeechFile.choose(all, null, Locale.FRANCE))
    }

    /** An older engine tells only through the features that a voice is read over the network. */
    @Suppress("DEPRECATION")
    @Test fun aNetworkVoiceKnownByItsFeaturesIsLeftOut() {
        val sv = Locale("sv", "SE")
        fun old(vararg f: String) = Voice("old", sv, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, f.toSet())
        val net = TextToSpeech.Engine.KEY_FEATURE_NETWORK_SYNTHESIS
        assertNull(SpeechFile.offlineVoice(listOf(old(net)), sv))
        assertEquals("old", SpeechFile.offlineVoice(listOf(old(net, TextToSpeech.Engine.KEY_FEATURE_EMBEDDED_SYNTHESIS)), sv)?.name)
        assertEquals("sv-SE", SpeechFile.shown(Locale("swe", "SWE")).toLanguageTag())
        assertEquals("en-GB", SpeechFile.shown(Locale("eng", "GBR")).toLanguageTag())
    }
}
