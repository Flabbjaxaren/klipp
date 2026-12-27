package se.gendut.klipp.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import se.gendut.klipp.engine.SpeechCoverageNative as Native

/** The sound the speech model is given ([SpeechAudio.decode]) and the words placed in it ([WordAligner]). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv", shadows = [SpeechCoverageWhisper::class, SpeechCoverageEngine::class, SpeechCoverageSession::class,
    SpeechCoverageHashes::class, SpeechCoverageDecoders::class])
class SpeechCoverageSoundTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(System.getProperty("java.io.tmpdir"), "speech-sound-${System.nanoTime()}").apply { mkdirs() }

    @Before fun setUp() { Native.reset(); speechCoverageTiming(AudioTiming.Verdict.REGULAR) }
    @After fun tearDown() { speechCoverageForgetAudio(); Native.reset(); dir.deleteRecursively() }

    private fun resource(name: String, copy: String = name) =
        File(dir, copy).apply { writeBytes(this@SpeechCoverageSoundTest.javaClass.classLoader!!.getResource("audio_timing/$name")!!.readBytes()) }

    private fun decode(f: File, from: Double = 0.0, to: Double = 1.0, picks: List<Int> = emptyList()) =
        runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(f), from, to, picks = picks) }

    /** Decoded AAC: 1024 frames a packet, all at 0.25. */
    private fun tone(channels: Int) = ByteArray(1024 * 2 * channels).also { b -> for (i in b.indices step 2) b[i + 1] = 0x20 }
    private fun aac(said: MediaFormat? = null) = SpeechCoverageDecoder(said) { _, ch -> tone(ch) }

    @Test fun aRangeIsReadFromItsFirstSampleToItsLast() {
        val f = speechCoverageWav(File(dir, "ramp.wav"), 16_000, 16_000) { i, _ -> i / 32768f }
        val d = SpeechCoverageDecoder()
        Native.decoder = { d }
        val o = decode(f, 0.25, 0.75)
        assertEquals(8000.0, o.size.toDouble(), 1.0)
        for (i in listOf(0, 1, 4000, 7999)) assertEquals("sample $i", (4000 + i) / 32768f, o[i], 1.5f / 32768)
        assertEquals(1, d.released.get())
    }

    @Test fun theClipsOwnMicrophoneIsHeardAndTheRateIsWhispers() {
        val f = speechCoverageWav(File(dir, "stereo.wav"), 48_000, 48_000, channels = 2) { _, c -> if (c == 0) 0.5f else -0.25f }
        for ((picks, level) in listOf(emptyList<Int>() to 0.125f, listOf(0) to 0.5f, listOf(1) to -0.25f)) {
            val o = decode(f, picks = picks)
            assertEquals(16_000.0, o.size.toDouble(), 2.0)
            assertTrue("$picks", o.all { Math.abs(it - level) < 1e-3f })
        }
    }

    /** A OnePlus decoder passes 24-bit samples through and says they are 16-bit: read as said, they are noise. */
    @Test fun samplesAreReadAsTheFileHasThemWhateverTheDecoderSays() {
        val f = speechCoverageWav(File(dir, "deep.wav"), 16_000, 16_000, bits = 24) { _, _ -> 0.3f }
        val said = MediaFormat.createAudioFormat("audio/raw", 16_000, 1).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT) }
        Native.decoder = { SpeechCoverageDecoder(said) }
        val o = decode(f)
        assertEquals(16_000.0, o.size.toDouble(), 1.0)
        assertTrue(o.all { Math.abs(it - 0.3f) < 1e-4f })
    }

    /** The gap in a file off its time stays silence, so the words after it are placed where they sound. */
    @Test fun aGapIsKeptOnlyWhereThePlayerKeepsIt() {
        Native.decoder = { aac() }
        val counted = decode(resource("gap.mp4", "counted.mp4"), to = 30.0)
        speechCoverageTiming(AudioTiming.Verdict.IRREGULAR)
        val timed = decode(resource("gap.mp4", "timed.mp4"), to = 30.0)
        assertTrue("by count there is no silence", counted.isNotEmpty() && counted.none { it == 0f })
        val gap = timed.size - counted.size
        assertTrue("a gap of a second or more: $gap", gap >= 16_000)
        assertEquals(gap.toDouble(), timed.count { it == 0f }.toDouble(), 200.0)
        assertTrue("sound on both sides of it", timed.first() != 0f && timed.last() != 0f)
    }

    @Test fun aFileWithoutSoundHasNoSpeechAndNeedsNoDecoder() {
        assertEquals(0, decode(resource("noaudio.mp4")).size)
        assertEquals(0, Native.decoders.get())
    }

    @Test fun aFileThatCannotBeCheckedIsNotGuessedAt() {
        AudioStreams.deviceScanForTest = { _, _ -> throw IOException("card gone") }
        AudioStreams.playerScanForTest = { _, _ -> throw IOException("card gone") }
        val e = assertThrows(IOException::class.java) { decode(resource("regular.mp4")) }
        assertEquals(Str.t(R.string.audio_timing_unreadable), e.message)
        assertEquals(0, Native.decoders.get())
    }

    @Test fun aDecoderThatFailsIsReleasedAndTheNextReadWorks() {
        val f = resource("regular.mp4")
        val broken = object : SpeechCoverageDecoder(output = { _, ch -> tone(ch) }) {
            var given = 0
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
                if (++given > 3) throw IllegalStateException("codec died")
                return super.dequeueOutputBuffer(info, timeoutUs)
            }
            // (Android refuses to stop a codec in that state)
            override fun stop() = throw IllegalStateException("not executing")
        }
        Native.decoder = { broken }
        assertEquals("codec died", assertThrows(IllegalStateException::class.java) { decode(f) }.message)
        assertEquals(1, broken.released.get())
        val odd = aac(MediaFormat.createAudioFormat("audio/raw", 48_000, 1).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_AC3) })
        Native.decoder = { odd }
        assertTrue(assertThrows(IOException::class.java) { decode(f) }.message!!.contains("isn't supported"))
        assertEquals(1, odd.released.get())
        Native.decoder = { aac() }
        assertTrue(decode(f).isNotEmpty())
    }

    @Test fun aCallOffReleasesADecoderThatStoppedAnswering() = runBlocking {
        val waiting = CountDownLatch(1)
        val silent = object : SpeechCoverageDecoder() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int { waiting.countDown(); return MediaCodec.INFO_TRY_AGAIN_LATER }
        }
        Native.decoder = { silent }
        val f = speechCoverageWav(File(dir, "stuck.wav"), 16_000, 1600)
        val job = launch(Dispatchers.Default) { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0) }
        assertTrue(waiting.await(30, TimeUnit.SECONDS))
        job.cancel()
        job.join()
        assertTrue(job.isCancelled)
        assertEquals(1, silent.released.get())
    }

    // ---- words from Whisper's answer

    @Test fun wordsAreCleanedOfMarksAndInventions() {
        val json = speechCoverageJson(Triple(0, 50, "..."), Triple(100, 400, " Hej"), Triple(400, 700, ","), Triple(800, 700, "du"),
            Triple(900, 1000, " "), Triple(1000, 1500, "[MUSIK]"), Triple(1500, 1900, "www.undertext.se"))
        val w = SpeechText.words(json, 10.0)
        assertEquals(listOf("Hej,", "du"), w.map { it.text })
        assertEquals("the word lasts to its comma's end", 10.7, w[0].end, 1e-9)
        assertEquals("an end before the start is no length, not a negative one", w[1].start, w[1].end, 0.0)
        assertTrue(SpeechText.words("[]", 0.0).isEmpty())
    }

    @Test fun aWordCutByTheClipsEdgeStaysWhenMostOfItPlays() {
        val words = listOf(SpeechLine(0.5, 1.2, "bort"), SpeechLine(0.9, 1.4, "in"), SpeechLine(2.8, 3.1, "ut"), SpeechLine(2.9, 3.4, "efter"))
        // (seconds 1–3 of the file; the engine gives a backwards speed as a negative one)
        for (speed in listOf(1.0, -1.0)) {
            val w = SpeechText.onTimeline(words, start = 10.0, sourceIn = 1.0, duration = 2.0, speed = speed)
            assertEquals(listOf("in", "ut"), w.map { it.text })
            assertEquals("cut at the clip's start", 10.0, w[0].start, 1e-9)
            assertEquals("and at its end", 12.0, w[1].end, 1e-9)
        }
    }

    // ---- words placed in the sound

    private val silence = FloatArray(2 * SpeechAudio.RATE)

    @Test fun eachPhraseIsPlacedOnItsOwn() = runBlocking<Unit> {
        Native.logProbs = { speechCoverageProbs(it.size / 320, 70 to "hej") }
        val words = listOf(SpeechLine(0.1, 0.3, "…"), SpeechLine(1.2, 1.3, "–"), SpeechLine(1.3, 1.6, "hej"), SpeechLine(5.0, 5.4, "borta"))
        val out = WordAligner.align(WordAligner.Session(ctx), silence, words)
        assertEquals("a phrase without letters keeps its times", words[0], out[0])
        assertEquals("a mark beside a word too", words[1], out[1])
        assertEquals(1.40, out[2].start, 0.006)
        assertEquals(1.46, out[2].end, 0.006)
        assertEquals("one past the end of a cut sound keeps its times", words[3], out[3])
    }

    @Test fun tooLittleSoundIsNotAskedAbout() = runBlocking<Unit> {
        Native.logProbs = { error("asked") }
        val words = listOf(SpeechLine(0.0, 0.1, "hej"))
        val short = FloatArray(SpeechAudio.RATE / 4 - 1)
        val s = WordAligner.Session(ctx)
        assertSame(words, WordAligner.align(s, short, words))
        assertEquals(HeardWords(words), WordAligner.anchored(s, short, words))
        assertTrue(WordAligner.align(s, silence, emptyList()).isEmpty())
    }

    @Test fun aCallOffDuringTheAlignmentGivesNoWords() = runBlocking<Unit> {
        var finished = false
        val job = launch(Dispatchers.Default, kotlinx.coroutines.CoroutineStart.LAZY) {
            WordAligner.align(WordAligner.Session(ctx), silence, listOf(SpeechLine(0.5, 0.8, "hej")))
            finished = true
        }
        Native.logProbs = { job.cancel(); speechCoverageProbs(it.size / 320, 25 to "hej") }
        job.start()
        job.join()
        assertTrue(job.isCancelled)
        assertTrue(!finished)
    }

    @Test fun aDoubleLetterNeedsABreathBetween() {
        // "nn": n, blank, n – three frames at least
        assertEquals(null, Ctc.align(speechCoverageProbs(2), 0, 2, listOf("nn")))
        assertEquals(listOf(0 to 3), Ctc.align(speechCoverageProbs(3, 0 to "nn"), 0, 3, listOf("nn")))
        assertEquals("the letters don't fit", null, Ctc.align(speechCoverageProbs(2), 0, 2, listOf("hej")))
        assertEquals("nothing to look for", null, Ctc.align(speechCoverageProbs(5), 0, 5, listOf("…")))
    }

    @Test fun aLongUnbrokenStretchIsDividedAtTwentySeconds() {
        val words = List(30) { SpeechLine(it.toDouble(), it + 1.0, "ord") }
        assertEquals(listOf(0..19, 20..29).map { it.toList() }, Ctc.blocks(words))
        assertTrue(Ctc.blocks(emptyList()).isEmpty())
    }
}
