package se.gendut.klipp

import android.app.ActivityManager
import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.fail
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.CaptionReplace
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.CaptionCache
import se.gendut.klipp.engine.CaptionKey
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.ProjectChannelLayouts
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProResPlan
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.HeardWords
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.SpeechAudio
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import se.gendut.klipp.engine.SpeechCoverageEngine
import se.gendut.klipp.engine.SpeechCoverageHashes
import se.gendut.klipp.engine.SpeechCoverageSession
import se.gendut.klipp.engine.SpeechCoverageWhisper
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.SpeechSource
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.Whisper
import se.gendut.klipp.engine.WordAligner
import se.gendut.klipp.engine.speechCoverageForgetAudio
import se.gendut.klipp.engine.speechCoverageJson
import se.gendut.klipp.engine.speechCoverageProbs
import se.gendut.klipp.engine.speechCoverageSparse
import se.gendut.klipp.engine.speechCoverageTiming
import se.gendut.klipp.engine.speechCoverageUntil
import se.gendut.klipp.engine.speechCoverageWav
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import se.gendut.klipp.engine.SpeechCoverageNative as Native

/** Speech runs that are called off, turned away or go without a part they usually have. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv", shadows = [SpeechCoverageWhisper::class, SpeechCoverageEngine::class, SpeechCoverageSession::class,
    SpeechCoverageHashes::class, SpeechCoverageDecoders::class])
class K90SpeechRunTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(System.getProperty("java.io.tmpdir"), "k90-speech-${System.nanoTime()}").apply { mkdirs() }
    private val speech = File(ctx.filesDir, "speech")
    private val alignBefore = WordAligner.enabled(ctx)
    private var controller: ProjectController? = null
    private val hello = speechCoverageJson(Triple(500, 900, " Hej"), Triple(1000, 1500, " allihop"))

    private lateinit var savedLayouts: JSONObject

    @Before fun setUp() {
        savedLayouts = ProjectChannelLayouts.toJson()
        Native.reset()
        SourceIds.resetForTest()
        File(ctx.cacheDir, "caption-words").deleteRecursively()
        speech.deleteRecursively()
        AudioStreams.probeForTest = { listOf(1) }
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        WordAligner.setEnabled(ctx, false)
        install(SpeechModel.SV_FAST)
    }

    @After fun tearDown() {
        AutoCaptions.cancel()
        speechCoverageUntil("the run's end") { !AutoCaptions.running }
        AutoCaptions.leave()
        AutoCaptions.message = null
        Whisper.rawDtw = false
        controller?.close()
        SourceIds.onProjectSource = null
        WordAligner.setEnabled(ctx, alignBefore)
        speech.deleteRecursively()
        if (::mixUri.isInitialized) {
            ProjectChannelLayouts.load(savedLayouts)
            ProjectChannelLayouts.apply { null }
        }
        speechCoverageForgetAudio()
        SourceIds.resetForTest()
        Native.reset()
        dir.deleteRecursively()
    }

    private fun install(m: SpeechModel) { speechCoverageSparse(SpeechModels.file(ctx, m), m.pack?.installedBytes ?: m.bytes) }

    /** The word-edge model in place and switched on, with [free] bytes of memory. */
    private fun installAligner(free: Long = 16L shl 30) {
        for (p in WordAligner.PARTS) speechCoverageSparse(File(WordAligner.dir(ctx), p.name), p.bytes)
        WordAligner.setEnabled(ctx, true)
        shadowOf(ctx.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { availMem = free; threshold = 1L shl 20; lowMemory = false })
    }

    private fun sound(name: String, seconds: Double) = speechCoverageWav(File(dir, name), 8000, (seconds * 8000).toInt())
    private fun clip(id: Long, item: Long, seconds: Double) = ClipSnap(id, item, "tal", 0.0, seconds, 0.0, 1.0, null)

    private fun filesOf(c: ProjectController): MutableMap<Long, Uri> = c.projectSession.uris

    /** The open project: item 1 is [file], played by one clip on A1. (Its own background work is off.) */
    private fun open(file: File, seconds: Double, picks: List<Int> = emptyList()): ProjectController {
        controller?.close()
        val q = SequenceSnap(1920, 1080, seconds, listOf(TrackSnap(100, "V1", false, false, emptyList())), listOf(TrackSnap(11, "A1", false, false, listOf(clip(1, 1, seconds).copy(sourceChannels = picks)))))
        Native.project = Snapshot(0.0, 25.0, false, false, listOf(MediaInfo(1, file.name, null, seconds, false, true, 0, 0, 0.0, null, null)), q)
        val c = ProjectController(ctx, EditorState(), CoroutineScope(Dispatchers.Main + Job().apply { cancel() })) {}
        controller = c
        filesOf(c)[1L] = Uri.fromFile(file)
        runBlocking { c.refresh() }
        return c
    }

    private fun finish() = speechCoverageUntil("the run") { !AutoCaptions.running }
    private fun transcribe(c: ProjectController) { AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L)); finish() }
    private fun caption(c: ProjectController, model: SpeechModel = SpeechModel.SV_FAST) { AutoCaptions.start(ctx, c, model, "sv", 0); finish() }
    private fun commands(id: String): List<JSONObject> = Native.commands.filter { it.first == id }.map { it.second }
    private fun importsCaptions() { Native.execute = { id, _ -> if (id == "captions.import") JSONObject().put("track", 40) else JSONObject() } }

    /** The one stored transcript's words with their starts. */
    private fun stored(): List<Pair<String, Double>> = commands("transcript.set").single().getJSONObject("transcript").getJSONArray("words").let { a ->
        List(a.length()) { a.getJSONObject(it) }.map { it.getString("text") to it.getLong("start") / TICKS_PER_SECOND.toDouble() }
    }

    // ---- one job at a time, and calling it off

    @Test fun nothingElseStartsWhileASoundIsListenedTo() {
        val c = open(sound("a.wav", 2.0), 2.0)
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        Native.transcribe = { entered.countDown(); go.await(30, TimeUnit.SECONDS); hello }
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
        speechCoverageUntil("the recognition") { entered.count == 0L }
        val phase = AutoCaptions.phase
        AutoCaptions.transcript(ctx, c, SpeechModel.SV_FAST, "sv")
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(7L))
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        AutoCaptions.captions(ctx, listOf(clip(1, 1, 2.0)), Fake())
        AutoCaptions.download(ctx, SpeechModel.MULTI)
        AutoCaptions.downloadForWords(ctx, SpeechModel.MULTI, "en")
        AutoCaptions.downloadAligner(ctx)
        assertFalse(AutoCaptions.downloading)
        assertEquals("the run's own phase stays", phase, AutoCaptions.phase)
        assertEquals("whose sound it is, too", 1L, AutoCaptions.item)
        go.countDown()
        finish()
        assertEquals(1, Native.opened.size)
        assertEquals(1, Native.asked.size)
        assertEquals(listOf("Hej", "allihop"), stored().map { it.first })
        assertTrue(commands("captions.import").isEmpty())
    }

    @Test fun aCallOffWhileTheWordsArePlacedStoresNothingAndClosesTheModel() {
        installAligner()
        val c = open(sound("b.wav", 2.0), 2.0)
        importsCaptions()
        Native.transcribe = { hello }
        val runs = listOf<() -> Unit>({ AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L)) }, { AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0) })
        for ((n, run) in runs.withIndex()) {
            val placing = CountDownLatch(1)
            val go = CountDownLatch(1)
            Native.logProbs = { placing.countDown(); go.await(30, TimeUnit.SECONDS); speechCoverageProbs(it.size / 320, 25 to "hej") }
            run()
            speechCoverageUntil("the placing") { placing.count == 0L || !AutoCaptions.running }
            assertEquals("run $n: ${AutoCaptions.message} sessions ${Native.sessions}", 0L, placing.count)
            assertEquals(Str.t(R.string.transcribe_aligning, 1, 1), AutoCaptions.phase)
            AutoCaptions.cancel()
            go.countDown()
            finish()
            assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
            assertEquals(n + 1, Native.sessionsClosed.get())
            assertEquals("the speech model too", n + 1, Native.freed.size)
        }
        assertTrue(commands("transcript.set").isEmpty() && commands("captions.import").isEmpty())
    }

    @Test fun aDownloadCalledOffOrDamagedLeavesTheWordModelForTheNextTry() {
        val m = SpeechModel.SV_FAST
        SpeechModels.delete(ctx, m)
        WordAligner.setEnabled(ctx, true)
        val parts = WordAligner.PARTS.map { p -> speechCoverageSparse(File(WordAligner.dir(ctx), p.name + ".part"), p.bytes) }
        fun part() = speechCoverageSparse(File(SpeechModels.file(ctx, m).path + ".part"), m.bytes)
        // the first file isn't the right one: the second isn't touched
        part()
        Native.hash = { "0".repeat(64) }
        AutoCaptions.downloadForWords(ctx, m, "sv")
        assertEquals(Str.t(R.string.transcribe_downloading, (m.bytes + WordAligner.BYTES) / 1_000_000), AutoCaptions.phase)
        finish()
        assertTrue(AutoCaptions.message, AutoCaptions.message!!.contains("not the expected one"))
        assertTrue(!SpeechModels.ready(ctx, m) && parts.all { it.isFile })
        // both ways to fetch the word-edge model, called off while a file is checked
        for (alone in listOf(false, true)) {
            if (!alone) part()
            val checking = CountDownLatch(1)
            val go = CountDownLatch(1)
            Native.hash = { checking.countDown(); go.await(30, TimeUnit.SECONDS); if (alone) WordAligner.PARTS.first { p -> it.name == p.name + ".part" }.sha256 else m.sha256 }
            val revision = AutoCaptions.modelRevision
            if (alone) AutoCaptions.downloadAligner(ctx) else AutoCaptions.downloadForWords(ctx, m, "sv")
            speechCoverageUntil("the check") { checking.count == 0L }
            assertTrue(AutoCaptions.downloading)
            AutoCaptions.cancel()
            go.countDown()
            finish()
            assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
            assertFalse(AutoCaptions.downloading)
            assertNull(AutoCaptions.progress)
            assertEquals(revision, AutoCaptions.modelRevision)
            assertFalse(WordAligner.ready(ctx))
            if (!alone) assertTrue("the second download never began", parts.all { it.isFile })
        }
    }

    // ---- without a part it usually has

    @Test fun withoutTheVoiceModelTheSoundIsHeardOnce() {
        // (its place taken by something that can't be replaced)
        File(speech, "silero-vad-v6.2.0.bin/inside").apply { parentFile!!.mkdirs(); writeText("x") }
        assertNull(SpeechModels.vad(ctx))
        val c = open(sound("c.wav", 8.0), 8.0)
        Native.transcribe = { speechCoverageJson(Triple(500, 900, "Hej"), Triple(6000, 6300, "då")) }
        transcribe(c)
        assertNull(Native.asked.single().vad)
        assertEquals("no second listen without it", 0, Native.probsAsked.get())
        assertEquals(listOf("Hej" to 0.5, "då" to 6.0), stored())
    }

    @Test fun aSecondListenThatFailsLosesNoWord() {
        val c = open(sound("d.wav", 8.0), 8.0)
        Native.transcribe = { speechCoverageJson(Triple(500, 900, "Hej"), Triple(6000, 6300, "då")) }
        Native.speechProbs = { pcm -> FloatArray((pcm.size + 511) / 512) { i -> if ((i + 0.5) * 0.032 in 2.0..4.0) 0.4f else 0.05f } }
        Native.retry = { null }
        transcribe(c)
        assertEquals("the gap was listened to", 1, Native.retried.size)
        assertEquals(listOf("Hej" to 0.5, "då" to 6.0), stored())
    }

    @Test fun tooLittleFreeMemoryKeepsTheHeardTimesWithoutLoadingTheModel() {
        installAligner(free = WordAligner.BYTES)
        val c = open(sound("e.wav", 2.0), 2.0)
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "Hej")) }
        transcribe(c)
        assertEquals(listOf("Hej" to 0.3), stored())
        assertEquals(0, Native.sessions.get())
    }

    @Test fun aSubtitleModelWithoutWordTimesUsesWhispersOwn() {
        install(SpeechModel.SV_SUB_BASE)
        val c = open(sound("f.wav", 3.0), 3.0)
        importsCaptions()
        Native.transcribe = { hello }
        caption(c, SpeechModel.SV_SUB_BASE)
        assertEquals(listOf(SpeechModels.file(ctx, SpeechModel.SV_SUB_BASE).absolutePath to null), Native.opened.toList())
        assertEquals(listOf(0, 0, 0, 0), Native.asked.single().dtw)
        assertEquals(1, commands("captions.import").size)
        assertEquals("edited captions get no second listen", 0, Native.probsAsked.get())
    }

    @Test fun wordsMeasuredRawAreNeverKeptForLater() {
        val c = open(sound("g.wav", 3.0), 3.0)
        importsCaptions()
        Native.transcribe = { hello }
        Whisper.rawDtw = true
        repeat(2) { caption(c) }
        assertEquals(2, Native.asked.size)
        Whisper.rawDtw = false
        repeat(2) { caption(c) }
        assertEquals("heard once more, then known", 3, Native.asked.size)
    }

    @Test fun aSoundThatIsGoneOrTooShortIsNotListenedTo() {
        val c = open(sound("h.wav", 2.0), 2.0)
        importsCaptions()
        filesOf(c).remove(1L)
        transcribe(c)
        assertEquals(Str.t(R.string.speech_missing_source, "h.wav"), AutoCaptions.message)
        assertTrue("an earlier transcript stays: nothing was heard", commands("transcript.delete").isEmpty())
        caption(c)
        assertEquals(Str.t(R.string.transcribe_failed, Str.t(R.string.speech_missing_source, "h.wav")), AutoCaptions.message)
        assertTrue(commands("captions.import").isEmpty())
        // a quarter of a second is the least the model is asked about
        transcribe(open(sound("short.wav", 0.24), 0.24))
        assertTrue(Native.asked.isEmpty())
        assertEquals(1, commands("transcript.delete").size)
    }

    @Test fun captionsOfAFileRelinkedMeanwhileAreNotImported() {
        val c = open(sound("i.wav", 2.0), 2.0)
        val other = sound("other.wav", 2.0)
        importsCaptions()
        Native.transcribe = { filesOf(c)[1L] = Uri.fromFile(other); hello }
        caption(c)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.report)
    }

    @Volatile private var sha: String? = "a".repeat(64)

    private fun prepare(size: Long, time: Long): ProjectController {
        val c = open(sound("cache.wav", 3.0), 3.0)
        importsCaptions()
        sha = "a".repeat(64)
        SourceIds.cheapForTest = { size to time }
        SourceIds.hashForTest = { sha }
        Native.transcribe = { hello }
        return c
    }

    private fun expect(c: ProjectController, asked: Int, imports: Int) {
        caption(c)
        assertEquals(asked, Native.asked.size)
        assertEquals(imports, commands("captions.import").size)
    }

    @Test fun unknownStatWithStableHashIsReused() {
        val c = prepare(-1, -1)
        expect(c, 1, 1)
        expect(c, 1, 2)
    }

    @Test fun changeWhileListeningIsNeitherImportedNorCached() {
        val c = prepare(-1, -1)
        Native.transcribe = { sha = "b".repeat(64); hello }
        expect(c, 1, 0)
        Native.transcribe = { hello }
        expect(c, 2, 1)
        expect(c, 2, 2)
        sha = "a".repeat(64) // No cache entry should have been written for the original sound.
        expect(c, 3, 3)
    }

    @Test fun unhashableRunIsUsedButNotCached() {
        val c = prepare(-1, -1)
        sha = null
        expect(c, 1, 1)
        sha = "a".repeat(64)
        expect(c, 2, 2)
        expect(c, 2, 3)
    }

    @Test fun sameNameSizeAndTimeWithNewContentIsHeardAgain() {
        val c = prepare(100, 1000)
        expect(c, 1, 1)
        sha = "b".repeat(64)
        expect(c, 2, 2)
        expect(c, 2, 3)
    }

    @Test fun lowMemoryFallbackStillChecksTheSource() {
        installAligner(free = WordAligner.BYTES)
        val c = prepare(-1, -1)
        Native.transcribe = { sha = "b".repeat(64); hello }
        expect(c, 1, 0)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertNull(AutoCaptions.report)
        assertEquals(0, Native.sessions.get())
        Native.transcribe = { hello }
        expect(c, 2, 1)
        expect(c, 3, 2)
    }

    // ---- the sound as it is read

    @Test fun aDecoderThatDoesNotSayItsFormatIsReadAsTheFileSays() {
        val levels = floatArrayOf(0.1f, 0.2f, 0.3f, 0.4f)
        fun level(channels: Int, picks: List<Int>): Float {
            val f = speechCoverageWav(File(dir, "$channels-$picks.wav"), 8000, 8000, channels) { _, k -> levels[k] }
            Native.decoder = { SpeechCoverageDecoder(MediaFormat()) }
            val pcm = runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0, picks = picks) }
            assertEquals("the file's rate, a second long", 16_000.0, pcm.size.toDouble(), 2.0)
            return pcm[8000]
        }
        assertEquals("both channels", 0.15f, level(2, emptyList()), 0.001f)
        assertEquals("the second one", 0.2f, level(2, listOf(1)), 0.001f)
        assertEquals("three of four", (0.1f + 0.2f + 0.4f) / 3, level(4, listOf(0, 1, 3)), 0.001f)
        assertEquals("one past the last is the last", 0.4f, level(4, listOf(9)), 0.001f)
    }

    private fun fmt(rate: Int, ch: Int, mask: Int? = null) = MediaFormat().apply {
        setInteger(MediaFormat.KEY_SAMPLE_RATE, rate); setInteger(MediaFormat.KEY_CHANNEL_COUNT, ch)
        mask?.let { setInteger(MediaFormat.KEY_CHANNEL_MASK, it) }
    }

    /** A decoder that announces an invalid format must fail before the first block is mixed. */
    private fun mustFail(f: File, said: MediaFormat?) {
        var made: SpeechCoverageDecoder? = null
        Native.decoder = { object : SpeechCoverageDecoder(said) {
            // Fail safely if the guard regresses. Resampling at 0 Hz could otherwise exhaust the test JVM.
            override fun getOutputBuffer(index: Int): java.nio.ByteBuffer = error("invalid block reached PCM conversion")
        }.also { made = it } }
        try {
            runBlocking { withTimeout(10_000) { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0) } }
            fail("invalid PCM format was accepted")
        } catch (e: IOException) { /* expected */ }
        assertNotNull("the decoder received the file", made)
        assertEquals("released exactly once", 1, made!!.released.get())
    }

    @Test fun formatChangeToZeroRateIsIOException() =
        mustFail(sound("zero.wav", 0.1), fmt(0, 1))

    @Test fun overflowingFrameSizeIsIOException() =
        mustFail(sound("wide.wav", 0.1), fmt(8000, Int.MAX_VALUE))

    @Test fun formatChangeToNegativeRateIsIOException() =
        mustFail(speechCoverageWav(File(dir, "a.wav"), 8000, 80, 2) { _, _ -> 0.1f }, fmt(-1, 2))

    @Test fun formatChangeToZeroChannelsIsIOException() =
        mustFail(speechCoverageWav(File(dir, "b.wav"), 8000, 80, 2) { _, _ -> 0.1f }, fmt(8000, 0))

    @Test fun temporarilyEmptyInputGivesSameSound() {
        val f = speechCoverageWav(File(dir, "d.wav"), 8000, 8000, 2) { _, k -> if (k == 0) 0.1f else 0.3f }
        fun run(misses: Int): FloatArray {
            Native.decoder = { object : SpeechCoverageDecoder(MediaFormat()) {
                var left = misses
                override fun dequeueInputBuffer(timeoutUs: Long) = if (left-- > 0) -1 else super.dequeueInputBuffer(timeoutUs)
            } }
            return runBlocking { withTimeout(10_000) { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0) } }
        }
        val reference = run(0)
        assertEquals(0.2f, reference[8000], 0.001f)
        assertArrayEquals(reference, run(5), 0f)
    }

    @Test fun twoPointOneMaskKeepsTheSubwooferOutOfSpeech() {
        val f = speechCoverageWav(File(dir, "lfe.wav"), 8000, 8000, 3) { _, channel -> if (channel == 2) 0.9f else 0f }
        // Same channel count, but the third channel is centre in 3.0 and LFE in 2.1.
        fun run(mask: Int, repeatFormat: Boolean = false): Float {
            Native.decoder = { object : SpeechCoverageDecoder(fmt(8000, 3, mask)) {
                private var first = repeatFormat
                override fun dequeueOutputBuffer(info: android.media.MediaCodec.BufferInfo, timeoutUs: Long): Int {
                    if (!first) return super.dequeueOutputBuffer(info, timeoutUs)
                    first = false
                    return android.media.MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
                }
                private var reads = 0
                override val outputFormat: MediaFormat
                    get() = if (reads++ == 0) super.outputFormat else fmt(8000, 3)
            } }
            return runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0) }[8000]
        }
        assertTrue(run(0x1c) > 0.1f)
        assertEquals(0f, run(0x2c), 0.001f)
        assertEquals(0f, run(0x2c, repeatFormat = true), 0.001f)
    }

    @Test fun cancelStopsAndReleasesDecoder() {
        val f = speechCoverageWav(File(dir, "g.wav"), 8000, 8000, 2) { _, _ -> 0.1f }
        val polls = AtomicInteger(); var made: SpeechCoverageDecoder? = null
        Native.decoder = { object : SpeechCoverageDecoder(MediaFormat()) {
            override fun dequeueInputBuffer(timeoutUs: Long): Int { polls.incrementAndGet(); return -1 }
        }.also { made = it } }
        runBlocking {
            val job = launch(Dispatchers.Default) { SpeechAudio.decode(ctx, Uri.fromFile(f), 0.0, 1.0) }
            withTimeout(5_000) { while (polls.get() == 0) delay(5) }
            withTimeout(5_000) { job.cancelAndJoin() }
            assertTrue(job.isCancelled)
        }
        assertEquals(1, made!!.released.get())
    }

    // ---- what the project answers

    private val known = HeardWords(listOf(SpeechLine(0.5, 0.9, "Hej"), SpeechLine(1.0, 1.5, "allihop")))

    /** A project whose sounds are already heard and that takes every captions file; a test changes the part it is about. */
    private open inner class Fake : AutoCaptions.CaptionProject {
        val files = ArrayList<String>()
        val looked = ArrayList<Long>()
        override fun sameLoad() = true
        override suspend fun heard(sound: SpeechSource): HeardWords? { looked += sound.item; return known }
        override suspend fun import(srt: File): Boolean { files += srt.readText(); return true }
        override fun importedTrack(): Long? = 40L
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("nothing is missing")
    }

    private fun <P : AutoCaptions.CaptionProject> run(project: P, vararg clips: ClipSnap = arrayOf(clip(1, 1, 2.0))): P {
        AutoCaptions.captions(ctx, clips.toList(), project)
        finish()
        return project
    }

    @Test fun aFailedImportIsToldByItsCause() {
        run(object : Fake() { override suspend fun import(srt: File): Boolean = throw CaptionReplace.BeingEdited() })
        assertEquals(Str.t(R.string.captiontracks_busy), AutoCaptions.message)
        run(object : Fake() { override suspend fun import(srt: File): Boolean = throw UnsupportedOperationException() })
        assertEquals("an error without words: what it is", Str.t(R.string.transcribe_failed, "UnsupportedOperationException"), AutoCaptions.message)
        run(object : Fake() { override suspend fun import(srt: File) = false })
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertNull(AutoCaptions.report)
        assertNull(AutoCaptions.reportTrack)
        // the next one goes through
        run(Fake())
        assertNotNull(AutoCaptions.report)
        assertEquals(40L, AutoCaptions.reportTrack)
    }

    @Test fun aProjectLeftWhileItsSoundIsHeardGetsNoCaptions() {
        val p = run(object : Fake() {
            var load = true
            override fun sameLoad() = load
            override suspend fun heard(sound: SpeechSource): HeardWords? = null
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = then().also { load = false }
        })
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertTrue(p.files.isEmpty())
    }

    @Test fun aProjectLeftRightAfterTheImportGetsNoReport() {
        var load = true
        var told = false
        val p = run(object : Fake() {
            override fun sameLoad() = load
            override suspend fun import(srt: File): Boolean { load = false; return super.import(srt) }
            override fun onImported(track: Long) { told = true }
        })
        assertEquals(1, p.files.size)
        assertNull(AutoCaptions.report)
        assertFalse(told)
    }

    @Test fun aSoundThatIsNotHeardGivesTheReasonOrNoSpeech() {
        val refused = run(object : Fake() {
            override suspend fun heard(sound: SpeechSource): HeardWords? = null
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = "ingen modell"
        })
        assertEquals("ingen modell", AutoCaptions.message)
        assertTrue(refused.files.isEmpty())
        // listened to, and there were still no words
        val silent = run(object : Fake() {
            override suspend fun heard(sound: SpeechSource): HeardWords? = null
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = then()
        })
        assertEquals(Str.t(R.string.transcribe_no_speech), AutoCaptions.message)
        assertTrue(silent.files.isEmpty())
    }

    @Test fun aProjectWithoutAFrameRateIsCaptionedAtTwentyFive() {
        fun at(rate: Double) = run(object : Fake() { override fun fps() = rate }).files.single()
        val expected = at(25.0)
        assertTrue(expected, expected.contains("Hej allihop"))
        for (rate in listOf(0.0, -1.0, Double.NaN, Double.POSITIVE_INFINITY)) assertEquals("$rate", expected, at(rate))
    }

    @Test fun onlyClipsWithASoundOfTheirOwnAreHeard() {
        val p = run(Fake(), clip(1, 1, 2.0), clip(2, 2, 0.2), clip(3, 0, 2.0), clip(4, -5, 2.0), clip(5, 6, 2.0).copy(enabled = false))
        assertEquals(listOf(1L), p.looked.distinct())
        assertEquals(1, p.files.size)
        // none left: no speech, not a crash
        assertTrue(run(Fake(), clip(2, 2, 0.1)).files.isEmpty())
        assertEquals(Str.t(R.string.transcribe_no_speech), AutoCaptions.message)
    }

    private fun snd(c: ClipSnap) = SpeechSource.of(c)

    /** Hears nothing until asked; [say] gives the word of each sound. Logs sounds listened to. */
    private open inner class Sounds(val say: (SpeechSource) -> String) : Fake() {
        val words = HashMap<SpeechSource, HeardWords>()
        val listened = ArrayList<SpeechSource>()
        var marked = emptyList<SpeechLine>()
        override suspend fun importWords(srt: File, lines: List<SpeechLine>, revision: Int?): Boolean {
            marked = lines
            return import(srt)
        }
        override suspend fun heard(sound: SpeechSource): HeardWords? = words[sound]
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String {
            listened += sounds
            sounds.forEach { words[it] = HeardWords(listOf(SpeechLine(0.5, 0.9, say(it)))) }
            onListened()
            return then()
        }
        open fun onListened() {}
    }

    @Test fun aChannelSwitchWhileListeningKeepsOnlyTheNewSoundsWords() {
        val old = clip(1, 1, 2.0)
        val new = old.copy(audioStream = 2, sourceChannels = listOf(1), start = 3.0)
        val p = object : Sounds({ if (it == snd(old)) "gammal" else "ny" }) {
            var switched = false
            override fun clips(): List<ClipSnap>? = if (switched) listOf(new) else null
            override fun onListened() { switched = true }
        }
        run(p, old)
        assertEquals(SpeechSource(1, 2, listOf(1)), snd(new))
        assertEquals("each sound is listened to under its own key", listOf(snd(old), snd(new)), p.listened)
        val srt = p.files.single()
        assertTrue(srt, "ny" in srt && "gammal" !in srt)
        assertEquals(listOf(SpeechLine(3.5, 3.9, "ny")), p.marked)
        assertTrue("new time (clip at 3 s): $srt", "00:00:03" in srt)
    }

    @Test fun aClipRemovedWhileListeningLeavesNoCaptions() {
        val p = object : Sounds({ "ord" }) {
            var gone = false
            override fun clips(): List<ClipSnap>? = if (gone) emptyList() else null
            override fun onListened() { gone = true }
        }
        run(p, clip(1, 1, 2.0))
        assertTrue(p.files.isEmpty())
        assertEquals(Str.t(R.string.transcribe_no_speech), AutoCaptions.message)
    }

    @Test fun aSwitchDuringOptimizationKeepsNothing() {
        val left = object : Sounds({ "ord" }) {
            var gone = false
            override fun sameLoad() = !gone
            override fun style(): CaptionStyle { gone = true; return CaptionStyle() } // called after listening, before import
        }
        run(left, clip(1, 1, 2.0))
        assertTrue(left.files.isEmpty())
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertNull(AutoCaptions.report)
        assertNull(AutoCaptions.reportTrack)
    }

    @Test fun anInvalidSequenceLengthFallsBackToTheClipLength() {
        for (d in listOf(0.0, -4.0, Double.NaN)) {
            val p = run(object : Fake() {
                override fun sequence(): SequenceSnap? = SequenceSnap(1920, 1080, d, emptyList(), emptyList())
            }, clip(1, 1, 2.0))
            assertEquals("length $d", 1, p.files.size)
            assertTrue("length $d", "Hej" in p.files.single())
        }
    }

    @Test fun theRightSoundIsIdentified() {
        val a = clip(1, 1, 2.0)
        val b = a.copy(id = 2, sourceChannels = listOf(1), start = 5.0) // same file, other microphone
        val p = Sounds { if (it == snd(a)) "alfa" else "beta" }
        run(p, a, b)
        assertEquals(listOf(snd(a), snd(b)), p.listened)
        assertTrue("alfa" in p.files.single() && "beta" in p.files.single())
        // the same sound twice is listened to once (assumes start is not part of the key)
        val q = Sounds { "ord" }
        run(q, a, a.copy(id = 2, start = 5.0))
        assertEquals(1, q.listened.size)
        assertEquals(listOf(0.5, 5.5), q.marked.map { it.start })
    }

    private lateinit var mixUri: Uri

    private fun setMix(code: String) {
        ProjectChannelLayouts.set(1L, 0, ChannelLayouts.decode(code)!!)
        ProjectChannelLayouts.apply { if (it == 1L) mixUri else null }
    }

    private fun prepareMix(picks: List<Int> = emptyList()): ProjectController {
        val f = speechCoverageWav(File(dir, "mix.wav"), 8000, 24000, 3) { _, channel -> if (channel == 2) 0.7f else 0f }
        mixUri = Uri.fromFile(f)
        AudioStreams.probeForTest = { listOf(3) }
        AudioStreams.probe(ctx, mixUri)
        val c = open(f, 3.0, picks)
        importsCaptions()
        SourceIds.cheapForTest = { -1L to -1L }
        SourceIds.hashForTest = { sha }
        setMix("FL,FR,FC")
        return c
    }

    @Test fun layoutChangeWhileListeningIsNeitherImportedNorCached() {
        val c = prepareMix()
        Native.transcribe = { setMix("FL,FR,LFE"); hello }
        expect(c, 1, 0)
        assertTrue(Native.asked.first().pcm[8000] > 0.1f)
        assertNull(AutoCaptions.report)
        Native.transcribe = { hello }
        expect(c, 2, 1)
        assertEquals(0f, Native.asked.last().pcm[8000], 0.001f)
        expect(c, 2, 2)
        setMix("FL,FR,FC")
        expect(c, 3, 3)   // inget FC-inlägg skrevs av första körningen
    }

    @Test fun layoutChangeOnUnhashableFileIsNotImported() {
        val c = prepareMix()
        sha = null
        Native.transcribe = { setMix("FL,FR,LFE"); hello }
        expect(c, 1, 0)
        assertTrue(Native.asked.first().pcm[8000] > 0.1f)
        assertNull(AutoCaptions.report)
        Native.transcribe = { hello }
        expect(c, 2, 1)
        expect(c, 3, 2)   // ohashbar: aldrig cachad
    }

    @Test fun fixedChannelPickIgnoresMixChange() {
        val c = prepareMix(listOf(0))
        Native.transcribe = { setMix("FL,FR,LFE"); hello }
        expect(c, 1, 1)
        setMix("FL,FR,LFE")
        expect(c, 1, 2)
    }

    @Test fun automaticMixIsNotAUserOverrideEvenForTheSameSpeakerOrder() {
        val c = prepareMix()
        Native.transcribe = { hello }
        ProjectChannelLayouts.set(1L, 0, null)
        c.applyChannelLayouts()
        expect(c, 1, 1)
        setMix("FL,FR,FC")
        expect(c, 2, 2)
        setMix("FL,FR,FC")
        expect(c, 2, 3)
    }

    @Test fun aCacheHitIsRecheckedWhenTheNextFileFinishes() {
        val c = prepareMix()
        Native.transcribe = { hello }
        expect(c, 1, 1)
        val second = sound("other.wav", 3.0)
        filesOf(c)[2L] = Uri.fromFile(second)
        SourceIds.hashForTest = { if (it == mixUri) sha else "b".repeat(64) }
        AudioStreams.probeForTest = { listOf(1) }
        val snap = Native.project
        val q = snap.sequence!!
        val a = q.audio.single()
        Native.project = snap.copy(media = snap.media + snap.media.single().copy(id = 2L, name = second.name),
            sequence = q.copy(duration = 6.0, audio = listOf(a.copy(clips = a.clips + clip(2, 2, 3.0).copy(start = 3.0)))))
        runBlocking { c.refresh() }
        setMix("FL,FR,FC")
        Native.transcribe = { setMix("FL,FR,LFE"); hello }
        expect(c, 2, 1)
        assertNull(AutoCaptions.report)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
    }

    @Test fun otherFilesLayoutChangeDoesNotAffectThisRun() {
        val c = prepareMix()
        Native.transcribe = {
            val other = Uri.fromFile(File(dir, "other.wav"))
            ChannelLayouts.setUsers(mapOf("$mixUri#0" to ChannelLayouts.decode("FL,FR,FC")!!,
                "$other#0" to ChannelLayouts.decode("FL,FR,LFE")!!))
            hello
        }
        expect(c, 1, 1)
    }

    @Test fun anOldMultichannelCacheWithoutTheOverrideFlagIsNotRead() {
        val c = prepareMix()
        val model = SpeechModel.SV_FAST
        val vad = SpeechModels.vad(ctx)?.let { File(it) }?.let { "${it.name}:${it.length()}" }
        val legacy = CaptionKey(sha!!, 0, emptyList(), "FL,FR,FC", model.name, model.sha256,
            "sv", model.condensed, model.dtw, vad, null)
        val cache = File(ctx.cacheDir, "caption-words")
        assertTrue(CaptionCache.store(cache, legacy, HeardWords(emptyList())))
        assertNotNull(CaptionCache.load(cache, legacy))
        Native.transcribe = { hello }
        expect(c, 1, 1)
        assertNotNull(CaptionCache.load(cache, legacy.copy(layout = "U:FL,FR,FC")))
        expect(c, 1, 2)
    }

    @Test fun aProResIntermediateFollowsTheOriginalFilesChannelChoice() {
        val c = prepareMix()
        val mid = speechCoverageWav(File(dir, "intermediate.wav"), 8000, 24000, 3) { _, k -> if (k == 2) 0.6f else 0f }
        try {
            ProRes.putForTest(mixUri, mid, audio = listOf(ProResPlan.Slot(0, 3)))
            assertEquals(Uri.fromFile(mid), c.uriOf(1))
            assertEquals(mixUri, ProRes.originalOf(Uri.fromFile(mid)))
            Native.transcribe = { setMix("FL,FR,LFE"); hello }
            expect(c, 1, 0)
            assertTrue(Native.asked.first().pcm[8000] > 0.1f)
            Native.transcribe = { hello }
            expect(c, 2, 1)
            assertEquals(0f, Native.asked.last().pcm[8000], 0.001f)
        } finally {
            ProRes.clearForTest()
        }
    }

    @Test fun lateCallbackFromFinishedJobIsIgnored() {
        val c = open(sound("speech.wav", 2.0), 2.0)
        Native.transcribe = { hello }
        transcribe(c)
        val old = Native.asked.single().listener!!
        val main = shadowOf(android.os.Looper.getMainLooper())
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        Native.transcribe = { entered.countDown(); check(go.await(15, TimeUnit.SECONDS)); hello }
        try {
            AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
            speechCoverageUntil("the second recognition") { entered.count == 0L }
            main.idle()
            val before = checkNotNull(AutoCaptions.progress)
            assertTrue(before in 0.49f..0.51f)
            old.onProgress(98)
            main.idle()
            assertEquals("the first run cannot advance the second", before, AutoCaptions.progress)
        } finally {
            go.countDown()
            finish()
        }
        old.onProgress(22)
        main.idle()
        assertNull("an old callback cannot reopen progress", AutoCaptions.progress)
    }

    private val page = 256 * 1024

    private fun SpeechAudio.FloatArrayBuilder.ramp(end: Int) {
        for (i in size until end) add(i.toFloat())
    }

    private fun assertRamp(n: Int, a: FloatArray) {
        assertEquals(n, a.size)
        assertArrayEquals(FloatArray(n) { it.toFloat() }, a, 0f)
    }

    @Test fun soundStorageStartsSmallEvenWithAnExtremeCapacityHint() {
        val pageField = SpeechAudio.FloatArrayBuilder::class.java.getDeclaredField("page").apply { isAccessible = true }
        fun capacity(b: SpeechAudio.FloatArrayBuilder) = (pageField.get(b) as FloatArray).size
        assertEquals(32 * 1024, capacity(SpeechAudio.FloatArrayBuilder()))
        assertEquals(1024, capacity(SpeechAudio.FloatArrayBuilder(-1)))
        assertEquals(page, capacity(SpeechAudio.FloatArrayBuilder(Int.MAX_VALUE)))
    }

    @Test fun aShortWavAskedForAnHourEndsAtTheSameSample() {
        val file = speechCoverageWav(File(dir, "short.wav"), 8000, 8000, 1) { _, _ -> 0.1f }
        Native.decoder = { SpeechCoverageDecoder(MediaFormat()) }
        val pcm = runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(file), 0.0, 3600.0) }
        assertEquals(16_000.0, pcm.size.toDouble(), 2.0)
        val exact = runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(file), 0.0, 1.0) }
        assertArrayEquals(exact, pcm, 0f)
    }

    @Test fun lateStreamsStillHaveRoomForInsertedSilence() {
        val b = SpeechAudio.FloatArrayBuilder()
        val placer = SpeechAudio.TimePlacer(0.0, 60.0)
        placer.block(30.0, 16_000, floatArrayOf(0.75f), b::add)
        assertEquals(480_001, b.size)
        val a = b.toArray()
        assertTrue((0 until 480_000).all { a[it] == 0f })
        assertEquals(0.75f, a.last(), 0f)
    }

    @Test fun samplesPastTheFirstEstimateAreKept() {
        val b = SpeechAudio.FloatArrayBuilder(32_000)
        b.ramp(100_000)
        assertRamp(100_000, b.toArray())
    }

    @Test fun pageBoundariesKeepEverySample() {
        for (n in listOf(0, 1, page - 1, page, page + 1, 2 * page, 3 * page + 7)) {
            val b = SpeechAudio.FloatArrayBuilder(page)
            b.ramp(n)
            assertEquals(n, b.size)
            assertRamp(n, b.toArray())
        }
    }

    @Test fun snapshotsAreIndependentAndAddingContinues() {
        val b = SpeechAudio.FloatArrayBuilder(0)
        assertRamp(0, b.toArray())
        b.ramp(1024)
        val early = b.toArray()
        b.ramp(page + 2000)
        assertRamp(1024, early)
        val later = b.toArray()
        later[0] = -1f
        assertRamp(page + 2000, b.toArray())
        b.ramp(2 * page + 2000)
        assertEquals(2 * page + 2000, b.size)
        assertRamp(2 * page + 2000, b.toArray())
    }

    @Test fun anHourRequestedForTwentySecondsKeepsEverySignedSampleAcrossPages() {
        val expected = FloatArray(20 * 16_000) { ((it % 251) - 125) / 256f }
        val file = speechCoverageWav(File(dir, "pages.wav"), 16_000, expected.size) { i, _ -> expected[i] }
        Native.decoder = { SpeechCoverageDecoder(MediaFormat()) }
        val pcm = runBlocking { SpeechAudio.decode(ctx, Uri.fromFile(file), 0.0, 3600.0) }
        assertEquals(expected.size, pcm.size)
        assertArrayEquals(expected, pcm, 0f)
    }
}
