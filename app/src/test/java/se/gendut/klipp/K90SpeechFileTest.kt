@file:Suppress("FunctionName", "TestFunctionName", "UNUSED_PARAMETER", "DEPRECATION")

package se.gendut.klipp

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.SpeechFile
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** The phone's speech engine as the test has it. A sound file it writes holds its length in seconds as text. */
internal object K90SpeechVoices {
    @Volatile var status = TextToSpeech.SUCCESS
    @Volatile var voices: () -> Set<Voice>? = { emptySet() }
    @Volatile var takesVoice = TextToSpeech.SUCCESS
    /** Reads a text into the file and tells the listener; its answer is synthesizeToFile's. */
    @Volatile var read: (File, String, UtteranceProgressListener) -> Int = ::readWell
    val chosen = CopyOnWriteArrayList<String>()
    val texts = CopyOnWriteArrayList<String>()
    val opened = AtomicInteger()
    val shut = AtomicInteger()
    val extractors = AtomicInteger()
    val released = AtomicInteger()

    fun readWell(f: File, id: String, l: UtteranceProgressListener): Int {
        l.onStart(id)
        f.writeText("2.5")
        l.onDone(id)
        return TextToSpeech.SUCCESS
    }

    fun reset() {
        status = TextToSpeech.SUCCESS; voices = { emptySet() }; takesVoice = TextToSpeech.SUCCESS; read = ::readWell
        chosen.clear(); texts.clear()
        for (n in listOf(opened, shut, extractors, released)) n.set(0)
    }
}

@Implements(TextToSpeech::class)
internal class K90SpeechEngineShadow {
    private var listener: UtteranceProgressListener? = null
    @Implementation fun initTts(): Int = TextToSpeech.SUCCESS

    @Implementation fun __constructor__(context: Context, ready: TextToSpeech.OnInitListener) {
        K90SpeechVoices.opened.incrementAndGet()
        ready.onInit(K90SpeechVoices.status)
    }

    @Implementation fun getVoices(): Set<Voice>? = K90SpeechVoices.voices()
    @Implementation fun setVoice(voice: Voice): Int { K90SpeechVoices.chosen += voice.name; return K90SpeechVoices.takesVoice }
    @Implementation fun getDefaultEngine(): String = "test.engine"
    @Implementation fun setOnUtteranceProgressListener(l: UtteranceProgressListener): Int { listener = l; return TextToSpeech.SUCCESS }
    @Implementation fun synthesizeToFile(text: CharSequence, params: Bundle?, file: File, id: String): Int {
        K90SpeechVoices.texts += text.toString()
        return K90SpeechVoices.read(file, id, listener!!)
    }
    @Implementation fun shutdown() { K90SpeechVoices.shut.incrementAndGet() }
}

@Implements(MediaExtractor::class)
internal class K90SpeechLengthShadow {
    private var seconds = 0.0

    @Implementation fun setDataSource(path: String) {
        K90SpeechVoices.extractors.incrementAndGet()
        val f = File(path)
        seconds = (if (f.isFile) f.readText().toDoubleOrNull() else null) ?: throw IOException("not a sound: $path")
    }
    @Implementation fun getTrackFormat(index: Int): MediaFormat = MediaFormat().apply { setLong(MediaFormat.KEY_DURATION, (seconds * 1e6).toLong()) }
    @Implementation fun release() { K90SpeechVoices.released.incrementAndGet() }
}

/** Text read aloud to a file: which voice reads it, what is kept, and what is left behind when it goes wrong. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90SpeechEngineShadow::class, K90SpeechLengthShadow::class])
class K90SpeechFileTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(ctx.filesDir, "speech")
    private val sv = Locale("sv", "SE")
    private val localeBefore = Locale.getDefault()

    @Before fun setUp() {
        dir.deleteRecursively()
        K90SpeechVoices.reset()
        K90SpeechVoices.voices = { setOf(voice("sv-a", sv), voice("us-a", Locale.US)) }
    }

    /** Whatever happened, the engine and the file readers were let go and no part file is left. */
    @After fun tearDown() {
        Locale.setDefault(localeBefore)
        val left = temps()
        val open = K90SpeechVoices.opened.get() - K90SpeechVoices.shut.get()
        val readers = K90SpeechVoices.extractors.get() - K90SpeechVoices.released.get()
        dir.deleteRecursively()
        K90SpeechVoices.reset()
        assertEquals("part files", emptyList<String>(), left)
        assertEquals("engines left open", 0, open)
        assertEquals("extractors left open", 0, readers)
    }

    private fun temps() = dir.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }.map { it.name }
    private fun voice(name: String, locale: Locale, network: Boolean = false) = Voice(name, locale, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, network, emptySet())
    private fun make(text: String = "Hej", voice: SpeechFile.LocalVoice? = null, locale: Locale = sv) = runBlocking { SpeechFile.make(ctx, text, voice, locale) }
    private fun fails(why: String, block: () -> Unit) = assertEquals(why, assertThrows(IOException::class.java) { block() }.message)
    private fun kept(text: String = "Hej") = File(dir, SpeechFile.cacheName(sv, "test.engine", "sv-a", text) + ".wav")

    @Test fun thePhonesLanguagesAreAskedOfItsEngine() {
        K90SpeechVoices.voices = { setOf(voice("sv-a", sv), voice("sv-net", sv, network = true), voice("us-a", Locale.US)) }
        val all = runBlocking { SpeechFile.languages(ctx) }
        assertEquals(mapOf("swe-SWE" to listOf("sv-a"), "eng-USA" to listOf("us-a")), all.associate { l -> l.key to l.voices.map { it.name } })
        K90SpeechVoices.voices = { null }
        fails("no voice list") { runBlocking { SpeechFile.languages(ctx) } }
    }

    @Test fun aPhoneWithoutAWorkingEngineSaysSo() {
        K90SpeechVoices.status = TextToSpeech.ERROR
        fails("no speech engine") { runBlocking { SpeechFile.languages(ctx) } }
        fails("no speech engine") { make() }
        assertTrue(K90SpeechVoices.texts.isEmpty())
        assertEquals("both were let go", 2, K90SpeechVoices.shut.get())
    }

    @Test fun aTextIsReadOnceAndThenTakenFromItsFile() {
        val first = make()!!
        assertEquals(kept(), first.file)
        assertEquals(2.5, first.seconds, 1e-9)
        val again = make()!!
        assertEquals(first.file, again.file)
        assertEquals(2.5, again.seconds, 1e-9)
        assertEquals("the second one isn't read aloud", listOf("Hej"), K90SpeechVoices.texts.toList())
        // another text is another file
        assertFalse(make("Hej då")!!.file == first.file)
        assertEquals(listOf("Hej", "Hej då"), K90SpeechVoices.texts.toList())
    }

    @Test fun aKeptFileThatCannotBeReadIsMadeAgain() {
        dir.mkdirs()
        kept().writeText("damaged")
        assertEquals(2.5, make()!!.seconds, 1e-9)
        assertEquals("2.5", kept().readText())
        // (and an empty one)
        kept().writeText("")
        assertEquals(2.5, make()!!.seconds, 1e-9)
        assertEquals(2, K90SpeechVoices.texts.size)
    }

    @Test fun theChosenVoiceReadsTheTextOrNoneDoes() {
        K90SpeechVoices.voices = { setOf(voice("sv-a", sv), voice("sv-b", sv), voice("sv-net", sv, network = true)) }
        assertNotNull(make(voice = SpeechFile.LocalVoice("sv-b", sv)))
        assertEquals(listOf("sv-b"), K90SpeechVoices.chosen.toList())
        // removed from the phone, now another language's, or read over the network: never another voice instead
        for (gone in listOf(SpeechFile.LocalVoice("sv-c", sv), SpeechFile.LocalVoice("sv-b", Locale.US), SpeechFile.LocalVoice("sv-net", sv)))
            assertNull(gone.name, make(voice = gone))
        assertEquals("the text went to no other voice", 1, K90SpeechVoices.texts.size)
    }

    @Test fun aLanguageThePhoneCannotReadGivesNoFile() {
        assertNull(make(locale = Locale.FRANCE))
        K90SpeechVoices.voices = { null }
        assertNull(make())
        K90SpeechVoices.voices = { throw IllegalStateException("the engine died") }
        assertNull(make())
        assertTrue(K90SpeechVoices.chosen.isEmpty() && K90SpeechVoices.texts.isEmpty())
    }

    @Test fun withoutAChoiceTheAppsOwnLanguageIsRead() {
        Locale.setDefault(Locale.US)
        assertNotNull(runBlocking { SpeechFile.make(ctx, "Hello") })
        // (a voice given: its language, not the app's)
        assertNotNull(runBlocking { SpeechFile.make(ctx, "Hej", SpeechFile.LocalVoice("sv-a", sv)) })
        assertEquals(listOf("us-a", "sv-a"), K90SpeechVoices.chosen.toList())
        assertTrue(kept().isFile)
    }

    @Test fun everyWayTheEngineFailsIsToldAndNothingIsKept() {
        K90SpeechVoices.takesVoice = TextToSpeech.ERROR
        fails("voice refused") { make() }
        assertTrue(K90SpeechVoices.texts.isEmpty())
        K90SpeechVoices.takesVoice = TextToSpeech.SUCCESS
        fun way(read: (File, String, UtteranceProgressListener) -> Int) = read
        val ways = listOf(
            "speech refused" to way { _, _, _ -> TextToSpeech.ERROR },
            "speech failed" to way { f, id, l -> f.writeText("1.0"); l.onError(id); TextToSpeech.SUCCESS },
            "speech failed" to way { f, id, l -> f.writeText("1.0"); l.onError(id, TextToSpeech.ERROR_SYNTHESIS); TextToSpeech.SUCCESS },
            // (said to be done, with nothing in the file)
            "speech failed" to way { _, id, l -> l.onDone(id); TextToSpeech.SUCCESS },
        )
        for ((why, way) in ways) {
            K90SpeechVoices.read = way
            fails(why) { make() }
            assertEquals(emptyList<String>(), temps())
            assertFalse(why, kept().exists())
        }
        // the next try works
        K90SpeechVoices.read = K90SpeechVoices::readWell
        assertNotNull(make())
    }

    @Test fun aSoundThatCannotBeReadOrKeptIsNotGivenOut() {
        K90SpeechVoices.read = { f, id, l -> f.writeText("noise"); l.onDone(id); TextToSpeech.SUCCESS }
        assertTrue(assertThrows(IOException::class.java) { make() }.message!!.startsWith("not a sound"))
        assertFalse(kept().exists())
        // its place is taken by something that can't be replaced
        K90SpeechVoices.read = K90SpeechVoices::readWell
        File(kept(), "inside").apply { parentFile!!.mkdirs(); writeText("x") }
        fails("speech not kept") { make() }
        assertTrue(File(kept(), "inside").isFile)
    }

    @Test fun aCallOffWhileTheTextIsReadLetsTheEngineGo() = runBlocking {
        val reading = CountDownLatch(1)
        K90SpeechVoices.read = { f, _, _ -> f.writeText("1.0"); reading.countDown(); TextToSpeech.SUCCESS }
        val job = launch(Dispatchers.Default) { SpeechFile.make(ctx, "Hej", null, sv) }
        assertTrue(reading.await(30, TimeUnit.SECONDS))
        assertEquals("the part file while it is read", 1, temps().size)
        job.cancelAndJoin()
        assertEquals(emptyList<String>(), temps())
        assertFalse(kept().exists())
        assertEquals(1, K90SpeechVoices.shut.get())
    }

    // ---- languages and voices

    @Test fun bothWaysOfWritingNorwegianAreOneLanguageAndUnknownCodesStay() {
        assertEquals("nor-NOR", SpeechFile.key(Locale("nb", "NO")))
        assertEquals("nor-NOR", SpeechFile.key(Locale("nn", "NO")))
        assertTrue(SpeechFile.sameLanguage(Locale("no"), Locale("nb", "NO")))
        // (codes Java has no three letters for: as they are, not a crash)
        assertEquals("xx-XX", SpeechFile.key(Locale("xx", "XX")))
        assertEquals(Locale("qqq", "QQQ"), SpeechFile.shown(Locale("qqq", "QQQ")))
        assertEquals(sv, SpeechFile.shown(sv))
        assertEquals(Locale("sv", "SE"), SpeechFile.shown(Locale("swe", "SE")))
    }

    @Test fun aLanguageWithOnlyItsStandardVoiceKeepsIt() {
        val only = SpeechFile.languages(listOf(voice("sv-SE-language", sv))).single()
        assertEquals(listOf("sv-SE-language"), only.voices.map { it.name })
        // an engine that gives no features at all
        val bare = Voice("sv-bare", sv, Voice.QUALITY_NORMAL, Voice.LATENCY_NORMAL, false, null)
        assertEquals("sv-bare", SpeechFile.offlineVoice(listOf(bare), sv)?.name)
    }

    @Test fun ofEquallyGoodVoicesTheQuickestIsFirst() {
        val slow = Voice("a-slow", sv, Voice.QUALITY_HIGH, Voice.LATENCY_VERY_HIGH, false, emptySet())
        val quick = Voice("z-quick", sv, Voice.QUALITY_HIGH, Voice.LATENCY_LOW, false, emptySet())
        val poor = Voice("a-poor", sv, Voice.QUALITY_LOW, Voice.LATENCY_VERY_LOW, false, emptySet())
        assertEquals("z-quick", SpeechFile.offlineVoice(listOf(slow, poor, quick), sv)?.name)
        assertEquals(listOf("z-quick", "a-slow", "a-poor"), SpeechFile.languages(listOf(poor, slow, quick)).single().voices.map { it.name })
    }

    @Test fun sweepingAFolderThatIsNotThereMakesNone() {
        SpeechFile.sweepTemps(File(dir, "none"), System.currentTimeMillis())
        assertFalse(File(dir, "none").exists())
    }
}
