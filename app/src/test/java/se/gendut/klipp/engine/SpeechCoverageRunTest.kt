package se.gendut.klipp.engine

import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.EditorState
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import se.gendut.klipp.engine.SpeechCoverageNative as Native

/** Whole transcript and caption runs, from the sound file to what the engine is told to store. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv", shadows = [SpeechCoverageWhisper::class, SpeechCoverageEngine::class, SpeechCoverageSession::class,
    SpeechCoverageHashes::class, SpeechCoverageDecoders::class])
class SpeechCoverageRunTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(System.getProperty("java.io.tmpdir"), "speech-run-${System.nanoTime()}").apply { mkdirs() }
    private val alignBefore = WordAligner.enabled(ctx)
    private var controller: ProjectController? = null

    private val hello = speechCoverageJson(Triple(500, 900, " Hej"), Triple(1000, 1500, " allihop"))

    @Before fun setUp() {
        Native.reset()
        SourceIds.resetForTest()
        File(ctx.cacheDir, "caption-words").deleteRecursively()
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
        controller?.close()
        SourceIds.onProjectSource = null
        WordAligner.setEnabled(ctx, alignBefore)
        WordAligner.delete(ctx)
        SpeechModel.entries.forEach { SpeechModels.delete(ctx, it) }
        speechCoverageForgetAudio()
        SourceIds.resetForTest()
        Native.reset()
        dir.deleteRecursively()
    }

    private fun install(m: SpeechModel) { speechCoverageSparse(SpeechModels.file(ctx, m), m.pack?.installedBytes ?: m.bytes) }

    /** The word-edge model in place, switched on, and memory for it ([low]: none). */
    private fun installAligner(low: Boolean = false) {
        for (p in WordAligner.PARTS) speechCoverageSparse(File(WordAligner.dir(ctx), p.name), p.bytes)
        WordAligner.setEnabled(ctx, true)
        shadowOf(ctx.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { availMem = 16L shl 30; threshold = 1L shl 20; lowMemory = low })
    }

    private fun sound(name: String, seconds: Int, level: Float = 0f) = speechCoverageWav(File(dir, name), 8000, seconds * 8000) { _, _ -> level }

    private fun clip(id: Long, item: Long, seconds: Double, stream: Int = 0) = ClipSnap(id, item, "tal", 0.0, seconds, 0.0, 1.0, null, audioStream = stream)

    private fun sequence(vararg tracks: List<ClipSnap>, captions: List<CaptionSnap> = emptyList(), captionTracks: List<CaptionTrackSnap> = emptyList()) =
        SequenceSnap(1920, 1080, tracks.flatMap { it }.maxOfOrNull { it.end } ?: 0.0, listOf(TrackSnap(100, "V1", false, false, emptyList())),
            tracks.mapIndexed { i, c -> TrackSnap(11L + i, "A${i + 1}", false, false, c) }, captions = captions, captionTracks = captionTracks)

    private fun filesOf(c: ProjectController): MutableMap<Long, Uri> = c.projectSession.uris

    /** The open project: item 1 plays [file]. (Its own background work – saves, proxies – is off.) */
    private fun open(file: File, seconds: Double, q: SequenceSnap? = sequence(listOf(clip(1, 1, seconds))),
                     scopeJob: Job = Job().apply { cancel() }): ProjectController {
        Native.project = Snapshot(0.0, 25.0, false, false, listOf(MediaInfo(1, file.name, null, seconds, false, true, 0, 0, 0.0, null, null)), q)
        val c = ProjectController(ctx, EditorState(), CoroutineScope(Dispatchers.Main + scopeJob)) {}
        controller = c
        filesOf(c)[1L] = Uri.fromFile(file)
        runBlocking { c.refresh() }
        return c
    }

    private fun finish() = speechCoverageUntil("the run") { !AutoCaptions.running }

    private fun transcribe(c: ProjectController, model: SpeechModel = SpeechModel.SV_FAST, language: String = "sv") {
        AutoCaptions.transcriptOf(ctx, c, model, language, listOf(1L))
        finish()
    }

    private fun commands(id: String): List<JSONObject> = Native.commands.filter { it.first == id }.map { it.second }

    private class Word(val text: String, val start: Double, val end: Double)

    private fun wordsOf(p: JSONObject): List<Word> = p.getJSONObject("transcript").getJSONArray("words").let { a ->
        List(a.length()) { a.getJSONObject(it) }.map { Word(it.getString("text"), it.getLong("start") / TICKS_PER_SECOND.toDouble(), it.getLong("end") / TICKS_PER_SECOND.toDouble()) }
    }

    /** The engine imports captions into track 40; the files' texts are kept. */
    private fun importsCaptions(): List<String> {
        val texts = ArrayList<String>()
        Native.execute = { id, p ->
            if (id == "captions.import") { texts += File(p.getString("path")).readText(); JSONObject().put("track", 40) } else JSONObject()
        }
        return texts
    }

    private fun failed(why: String) = Str.t(R.string.transcribe_failed, why)

    // ---- transcripts

    @Test fun aTranscriptIsStoredForTheSoundWithTheModelsLanguage() {
        val c = open(sound("a.wav", 2), 2.0)
        Native.transcribe = { speechCoverageJson(Triple(100, 400, " Hej"), Triple(500, 900, " då"), Triple(900, 950, "!")) }
        transcribe(c, language = "en")
        assertEquals(listOf(SpeechModels.file(ctx, SpeechModel.SV_FAST).absolutePath to "base"), Native.opened.toList())
        val a = Native.asked.single()
        assertEquals("the Swedish model is told Swedish", "sv", a.language)
        assertEquals("one word a segment", 1, a.maxLen)
        assertEquals(listOf(105, -10, 53, 41), a.dtw)
        assertEquals(32_000.0, a.pcm.size.toDouble(), 2.0)
        assertTrue("voice detection has its model", File(a.vad!!).isFile)
        val p = commands("transcript.set").single()
        assertEquals(1L, p.getLong("item"))
        assertEquals(0, p.getInt("stream"))
        assertEquals("sv", p.getJSONObject("transcript").getString("language"))
        val w = wordsOf(p)
        assertEquals(listOf("Hej", "då!"), w.map { it.text })
        assertEquals(0.1, w[0].start, 1e-6)
        assertEquals("the mark's end", 0.95, w[1].end, 1e-6)
        assertTrue(AutoCaptions.message, AutoCaptions.message!!.startsWith("2 ord"))
        assertEquals("freed once", listOf(Native.HANDLE), Native.freed.toList())
        assertNull(AutoCaptions.progress)
        assertNull(AutoCaptions.item)
    }

    @Test fun aLongSoundIsHeardInPiecesAndItsWordsKeepTheFilesTimes() {
        install(SpeechModel.MULTI_BASE)
        val c = open(sound("long.wav", 301), 301.0)
        Native.transcribe = { if (Native.asked.size == 1) speechCoverageJson(Triple(1000, 1400, "first")) else speechCoverageJson(Triple(200, 600, "last")) }
        transcribe(c, SpeechModel.MULTI_BASE, "auto")
        assertEquals(2, Native.asked.size)
        assertEquals(300.0 * 16_000, Native.asked[0].pcm.size.toDouble(), 4.0)
        assertEquals(16_000.0, Native.asked[1].pcm.size.toDouble(), 4.0)
        assertEquals("auto", Native.asked[0].language)
        val p = commands("transcript.set").single()
        assertEquals("no language claimed for a detected one", "", p.getJSONObject("transcript").getString("language"))
        assertEquals(listOf(1.0, 300.2), wordsOf(p).map { Math.round(it.start * 1e6) / 1e6 })
        assertEquals("the second listen is KB-Whisper's only", 0, Native.probsAsked.get())
    }

    @Test fun silenceRemovesTheEarlierTranscript() {
        val c = open(sound("quiet.wav", 2), 2.0)
        transcribe(c)
        assertEquals(1L, commands("transcript.delete").single().getJSONArray("items").getLong(0))
        assertTrue(commands("transcript.set").isEmpty())
        assertEquals(Str.t(R.string.transcribe_no_speech), AutoCaptions.message)
    }

    @Test fun aPhraseTheFirstListenMissedIsPutInItsGap() {
        val c = open(sound("gap.wav", 8), 8.0)
        Native.transcribe = { speechCoverageJson(Triple(500, 900, "Hej"), Triple(6000, 6300, "då")) }
        Native.speechProbs = { pcm -> FloatArray((pcm.size + 511) / 512) { i -> if ((i + 0.5) * 0.032 in 2.0..4.0) 0.4f else 0.05f } }
        // (the piece begins 0.3 s before the speech, which is detected from frame 62: 1.984 s)
        Native.retry = { speechCoverageJson(Triple(416, 716, "vi"), Triple(716, 1116, "åker"), Triple(1216, 1616, "hem.")) }
        transcribe(c)
        assertEquals(1, Native.retried.size)
        val w = wordsOf(commands("transcript.set").single())
        assertEquals(listOf("Hej", "vi", "åker", "hem.", "då"), w.map { it.text })
        assertEquals(2.1, w[1].start, 0.002)
        assertEquals(3.3, w[3].end, 0.002)
        assertTrue(AutoCaptions.message!!.startsWith("5 ord"))
    }

    @Test fun aFailedSecondListenKeepsTheFirst() {
        val c = open(sound("gap2.wav", 8), 8.0)
        Native.transcribe = { speechCoverageJson(Triple(500, 900, "Hej"), Triple(6000, 6300, "då")) }
        Native.speechProbs = { null }
        transcribe(c)
        assertEquals(listOf("Hej", "då"), wordsOf(commands("transcript.set").single()).map { it.text })
        assertTrue(Native.retried.isEmpty())
    }

    @Test fun afterAFailureNothingIsStoredAndTheNextRunWorks() {
        val c = open(sound("b.wav", 2), 2.0)
        Native.transcribe = { null }
        transcribe(c)
        assertEquals(failed("speech recognition failed"), AutoCaptions.message)
        assertTrue(commands("transcript.set").isEmpty())
        assertEquals(listOf(Native.HANDLE), Native.freed.toList())
        Native.transcribe = { hello }
        transcribe(c)
        assertEquals(1, commands("transcript.set").size)
        assertEquals(2, Native.freed.size)
    }

    @Test fun cancelAndLeavingTheProjectStopTheNativeCallAndFreeTheModel() {
        val c = open(sound("c.wav", 2), 2.0)
        val ways = listOf<Pair<Int, () -> Unit>>(R.string.transcribe_canceled to { AutoCaptions.cancel() }, R.string.analysis_left_project to { AutoCaptions.leave() })
        for ((message, stop) in ways) {
            Native.freed.clear(); Native.aborted.clear()
            val entered = CountDownLatch(1)
            val aborted = CountDownLatch(1)
            Native.transcribe = { entered.countDown(); aborted.await(30, TimeUnit.SECONDS); null }
            Native.onAbort = { aborted.countDown() }
            AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
            assertEquals("the source view shows whose it is", 1L, AutoCaptions.item)
            speechCoverageUntil("the recognition") { entered.count == 0L }
            assertTrue("not freed while it is used", Native.freed.isEmpty())
            stop()
            finish()
            assertEquals(Str.t(message), AutoCaptions.message)
            assertEquals(listOf(Native.HANDLE), Native.aborted.toList())
            assertEquals(listOf(Native.HANDLE), Native.freed.toList())
        }
        assertTrue(commands("transcript.set").isEmpty() && commands("transcript.delete").isEmpty())
        // (nothing left to abort)
        AutoCaptions.cancel()
        assertEquals(1, Native.aborted.size)
    }

    @Test fun aMissingOrBrokenModelIsSaidAndNothingIsListenedTo() {
        val c = open(sound("d.wav", 2), 2.0)
        Native.handle = 0L
        transcribe(c)
        assertEquals(failed("the model could not be loaded"), AutoCaptions.message)
        assertTrue("there is nothing to free", Native.freed.isEmpty())
        // (cut short: the file is there but not whole)
        speechCoverageSparse(SpeechModels.file(ctx, SpeechModel.SV_FAST), SpeechModel.SV_FAST.bytes - 1)
        transcribe(c)
        assertEquals(failed("the model is not downloaded"), AutoCaptions.message)
        assertEquals("the cut file isn't opened", 1, Native.opened.size)
        assertTrue(Native.asked.isEmpty())
    }

    @Test fun aPhoneWithoutSpeechSupportIsTold() {
        val c = open(sound("e.wav", 2), 2.0)
        Native.available = false
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
        assertFalse(AutoCaptions.running)
        assertNull(AutoCaptions.item)
        assertEquals(Str.t(R.string.transcribe_unavailable), AutoCaptions.message)
        AutoCaptions.message = null
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertEquals(Str.t(R.string.transcribe_unavailable), AutoCaptions.message)
        assertTrue(Native.opened.isEmpty())
    }

    @Test fun wordsOfAFileRelinkedMeanwhileAreNotStored() {
        val c = open(sound("f.wav", 2), 2.0)
        val other = sound("other.wav", 2)
        Native.transcribe = { filesOf(c)[1L] = Uri.fromFile(other); hello }
        transcribe(c)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertTrue(commands("transcript.set").isEmpty())
    }

    @Test fun aSoundThatCannotBeReadFailsWithItsReason() {
        val c = open(sound("g.wav", 2), 2.0)
        AudioStreams.deviceScanForTest = { _, _ -> throw java.io.IOException("card gone") }
        AudioStreams.playerScanForTest = { _, _ -> throw java.io.IOException("card gone") }
        transcribe(c)
        assertEquals(failed(Str.t(R.string.audio_timing_unreadable)), AutoCaptions.message)
        assertTrue(Native.asked.isEmpty())
        assertEquals("the model is freed all the same", 1, Native.freed.size)
    }

    @Test fun eachMicrophoneOfAFileGetsItsOwnTranscript() {
        val file = sound("cam.wav", 2, 0.1f)
        val c = open(file, 2.0, sequence(listOf(clip(1, 1, 2.0)), listOf(clip(2, 1, 2.0, stream = 1))))
        AudioStreams.putForTest(Uri.fromFile(file), listOf(1, 1), mapOf(1 to sound("mic2.wav", 2, 0.5f)))
        Native.transcribe = { speechCoverageJson(Triple(500, 900, if (it.pcm[1000] > 0.3f) "mygga" else "kamera")) }
        AutoCaptions.transcript(ctx, c, SpeechModel.SV_FAST, "sv")
        finish()
        assertEquals(mapOf(0 to "kamera", 1 to "mygga"), commands("transcript.set").associate { it.getInt("stream") to wordsOf(it).single().text })
        assertEquals("the model is loaded once", 1, Native.opened.size)
    }

    @Test fun whatCannotBeTranscribedStartsNoRun() {
        val c = open(sound("h.wav", 2), 2.0, sequence(emptyList()))
        AutoCaptions.transcript(ctx, c, SpeechModel.SV_FAST, "sv")
        assertEquals(Str.t(R.string.transcribe_no_speech_clips), AutoCaptions.message)
        install(SpeechModel.SV_SUB_SMALL)
        // (a subtitle model leaves words out: never for text-based editing)
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_SUB_SMALL, "sv", listOf(1L))
        assertFalse(AutoCaptions.running)
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", emptyList())
        assertFalse(AutoCaptions.running)
        assertNull(AutoCaptions.item)
        assertTrue(Native.opened.isEmpty())
    }

    // ---- exact word edges

    @Test fun aTranscriptGetsItsWordEdgesFromTheSound() {
        installAligner()
        val c = open(sound("i.wav", 2), 2.0)
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "Hej")) }
        Native.logProbs = { speechCoverageProbs(it.size / 320, 25 to "hej") }
        transcribe(c)
        val w = wordsOf(commands("transcript.set").single()).single()
        assertEquals(0.50, w.start, 0.006)
        assertEquals(0.56, w.end, 0.006)
        assertEquals(1, Native.sessions.get())
        assertEquals(1, Native.sessionsClosed.get())
    }

    @Test fun aFailedAlignmentKeepsTheHeardTimesAndClosesTheModel() {
        installAligner()
        val c = open(sound("j.wav", 2), 2.0)
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "Hej")) }
        Native.logProbs = { error("out of memory") }
        transcribe(c)
        val w = wordsOf(commands("transcript.set").single()).single()
        assertEquals(0.3, w.start, 1e-6)
        assertEquals(0.6, w.end, 1e-6)
        assertEquals(1, Native.sessionsClosed.get())
    }

    /** The word-edge model can't be loaded (damaged, no memory): the words are stored with the times they were heard at, and it is tried once. */
    @Test fun aWordEdgeModelThatCannotBeLoadedDoesNotLoseTheTranscript() {
        installAligner()
        val c = open(sound("j2.wav", 301), 301.0)
        Native.transcribe = { if (Native.asked.size == 1) speechCoverageJson(Triple(1000, 1400, "Hej")) else speechCoverageJson(Triple(200, 600, "då")) }
        Native.openSession = { error("damaged") }
        transcribe(c)
        val w = wordsOf(commands("transcript.set").single())
        assertEquals(listOf("Hej", "då"), w.map { it.text })
        assertEquals(1.0, w[0].start, 1e-6)
        assertEquals(300.2, w[1].start, 1e-6)
        assertTrue(AutoCaptions.message, AutoCaptions.message!!.startsWith("2 ord"))
        assertEquals(1, Native.sessions.get())
        assertEquals("there is nothing to close", 0, Native.sessionsClosed.get())
        assertEquals(listOf(Native.HANDLE), Native.freed.toList())
    }

    // ---- captions

    @Test fun captionsAreImportedAndTheSameSoundIsNotHeardTwice() {
        val c = open(sound("k.wav", 3), 3.0)
        val srt = importsCaptions()
        val told = ArrayList<Long>()
        c.onCaptionsImported = { told += it }
        Native.transcribe = { hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertTrue(srt.single(), srt[0].contains("00:00:00,480") && srt[0].contains("Hej allihop"))
        assertEquals(Str.t(R.string.transcribe_track_name), commands("captions.import").single().getString("name"))
        assertEquals(40L, AutoCaptions.reportTrack)
        assertEquals(listOf(40L), told)
        assertTrue(AutoCaptions.message, AutoCaptions.message!!.startsWith("1 undertext"))
        assertTrue("never the project's transcript", commands("transcript.set").isEmpty())
        // again, the model deleted meanwhile: what was heard is still known
        SpeechModels.delete(ctx, SpeechModel.SV_FAST)
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertEquals(2, srt.size)
        assertEquals(srt[0], srt[1])
        assertEquals(1, Native.asked.size)
        assertEquals(1, Native.opened.size)
    }

    @Test fun captionsStartOnlyWhereTheyCanLand() {
        val lines = listOf(CaptionSnap(5, 0.5, 1.0, "gammal", 40))
        fun with(locked: Boolean) = sequence(listOf(clip(1, 1, 2.0)), captions = lines, captionTracks = listOf(CaptionTrackSnap(40, "Tal", true, 1, listOf(5), locked = locked)))
        val c = open(sound("l.wav", 2), 2.0, null)
        fun said(track: Int = 0, target: Long? = null): String? {
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", track, target = target)
            assertFalse(AutoCaptions.running)
            return AutoCaptions.message
        }
        assertEquals(Str.t(R.string.transcribe_no_sequence), said())
        Native.project = Native.project.copy(sequence = with(locked = true))
        runBlocking { c.refresh() }
        assertEquals(Str.t(R.string.transcribe_no_audio, 2), said(track = 1))
        assertEquals("no such caption track", Str.t(R.string.analysis_not_kept), said(target = 99))
        assertEquals(Str.t(R.string.projectcontroller_track_locked), said(target = 40))
        assertTrue(Native.opened.isEmpty())
    }

    @Test fun aChosenTrackIsReplacedUnlessItWasWrittenOnMeanwhile() {
        val q = sequence(listOf(clip(1, 1, 2.0)), captions = listOf(CaptionSnap(5, 0.5, 1.0, "gammal", 40)), captionTracks = listOf(CaptionTrackSnap(40, "Tal", true, 1, listOf(5))))
        val c = open(sound("m.wav", 2), 2.0, q)
        val srt = importsCaptions()
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        Native.transcribe = { entered.countDown(); go.await(30, TimeUnit.SECONDS); hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40)
        speechCoverageUntil("the recognition") { entered.count == 0L }
        Native.project = Native.project.copy(sequence = q.copy(captions = listOf(CaptionSnap(5, 0.5, 1.0, "rättad", 40))))
        runBlocking { c.refresh() }
        go.countDown()
        finish()
        assertEquals("the corrected line stays", 0, srt.size)
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertNull(AutoCaptions.report)
        // asked for again, with the line as it is now
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40)
        finish()
        assertEquals(1, srt.size)
        assertEquals(40L, commands("captions.import").single().getLong("target"))
        assertEquals(40L, AutoCaptions.reportTrack)
    }

    @Test fun captionsTakeTheirTimesFromTheSoundAndKeepThem() {
        installAligner()
        val c = open(sound("n.wav", 2), 2.0)
        val srt = importsCaptions()
        Native.transcribe = { hello }
        Native.logProbs = { speechCoverageProbs(it.size / 320, 41 to "hej", 60 to "allihop") }
        repeat(2) { AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0); finish() }
        assertEquals(2, srt.size)
        for (s in srt) assertTrue(s, s.contains("00:00:00,800"))
        assertEquals("the second run reads what the first kept", 1, Native.asked.size)
        assertEquals(1, Native.sessions.get())
        assertEquals(1, Native.sessionsClosed.get())
        assertFalse(AutoCaptions.message!!.contains(Str.t(R.string.autocaps_alignment_fallback)))
    }

    @Test fun captionsWithoutExactEdgesSaySoAndAreHeardAgainNextTime() {
        for (low in listOf(true, false)) {
            Native.asked.clear(); Native.sessions.set(0); Native.sessionsClosed.set(0)
            installAligner(low)
            val c = open(sound("o$low.wav", if (low) 2 else 3), 2.0)
            val srt = importsCaptions()
            Native.transcribe = { hello }
            Native.logProbs = { error("broken model") }
            repeat(2) {
                AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
                finish()
                assertTrue(AutoCaptions.message, AutoCaptions.message!!.contains(Str.t(R.string.autocaps_alignment_fallback)))
                assertTrue("the estimated times are to be looked at", AutoCaptions.report!!.review.isNotEmpty())
            }
            assertTrue(srt.last(), srt.last().contains("00:00:00,480"))
            assertEquals("estimates are not kept as exact times (low memory: $low)", 2, Native.asked.size)
            assertEquals("not opened without memory for it", if (low) 0 else 2, Native.sessions.get())
            assertEquals(Native.sessions.get(), Native.sessionsClosed.get())
            c.close()
        }
    }

    @Test fun rewordedSubtitlesAreAnchoredWhereTheyAreHeardAndMarkedWhereNot() {
        installAligner()
        install(SpeechModel.SV_SUB_SMALL)
        val c = open(sound("p.wav", 3), 3.0)
        val srt = importsCaptions()
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "jag"), Triple(600, 1300, "inte"), Triple(1400, 1700, "heter")) }
        Native.logProbs = { speechCoverageProbs(it.size / 320, 10 to "jag", 75 to "heter") }
        repeat(2) {
            AutoCaptions.start(ctx, c, SpeechModel.SV_SUB_SMALL, "sv", 0)
            finish()
            assertTrue("the word that isn't heard is marked", AutoCaptions.report!!.review.isNotEmpty())
        }
        assertTrue(srt[0], srt[0].contains("jag inte heter"))
        assertEquals("kept with its marks", 1, Native.asked.size)
        assertEquals("left-out words are not put back", 0, Native.probsAsked.get())
    }

    /** Edit on the main thread while the recognizer is busy, then let the result arrive. */
    private fun runMutating(c: ProjectController, track: Int = 0, target: Long? = null, mutate: () -> Unit) {
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        Native.transcribe = { entered.countDown(); check(go.await(30, TimeUnit.SECONDS)); hello }
        try {
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", track, target = target)
            speechCoverageUntil("the recognition") { entered.count == 0L }
            assertEquals(android.os.Looper.getMainLooper(), android.os.Looper.myLooper())
            mutate()
            runBlocking { c.refresh() }
        } finally { go.countDown() }
        finish()
    }

    private fun twoTracks(): SequenceSnap =
        sequence(listOf(clip(1, 1, 2.0)), listOf(ClipSnap(2, 1, "tal", 10.0, 2.0, 0.0, 1.0, null)))

    @Test fun trackIdSurvivesReorderDuringRun() {
        val c = open(sound("m.wav", 2), 2.0, twoTracks())
        val srt = importsCaptions()
        runMutating(c) {
            val q = Native.project.sequence!!
            Native.project = Native.project.copy(sequence = q.copy(audio = q.audio.reversed()))
        }
        assertEquals(1, srt.size)
        assertEquals(1, commands("captions.import").size)
        assertTrue("original track by ID", srt.single().contains("00:00:00,480"))
        assertFalse(srt.single().contains("00:00:10"))
    }

    @Test fun removedTrackDuringRunImportsNothing() {
        val c = open(sound("m.wav", 2), 2.0, twoTracks())
        val srt = importsCaptions()
        runMutating(c) {
            val q = Native.project.sequence!!
            Native.project = Native.project.copy(sequence = q.copy(audio = q.audio.drop(1)))
        }
        assertEquals(0, srt.size)
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.report)
        assertFalse(AutoCaptions.running)
    }

    @Test fun nullSequenceDuringRunImportsNothing() {
        val c = open(sound("m.wav", 2), 2.0)
        val srt = importsCaptions()
        runMutating(c) { Native.project = Native.project.copy(sequence = null) }
        assertEquals(0, srt.size)
        assertTrue(commands("captions.import").isEmpty())
        assertFalse(AutoCaptions.running)
    }

    private fun withTarget(): SequenceSnap = sequence(
        listOf(clip(1, 1, 2.0)),
        captions = listOf(CaptionSnap(5, 0.5, 1.0, "gammal", 40)),
        captionTracks = listOf(CaptionTrackSnap(40, "Tal", true, 1, listOf(5))))

    @Test fun targetLockedDuringRunIsNotWritten() {
        val c = open(sound("m.wav", 2), 2.0, withTarget())
        val srt = importsCaptions()
        runMutating(c, target = 40) {
            val q = Native.project.sequence!!
            Native.project = Native.project.copy(sequence = q.copy(captionTracks = q.captionTracks.map { it.copy(locked = true) }))
        }
        assertEquals(0, srt.size)
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.report)
    }

    @Test fun targetDeletedDuringRunIsNotWritten() {
        val c = open(sound("m.wav", 2), 2.0, withTarget())
        val srt = importsCaptions()
        runMutating(c, target = 40) {
            val q = Native.project.sequence!!
            Native.project = Native.project.copy(sequence = q.copy(captions = emptyList(), captionTracks = emptyList()))
        }
        assertEquals(0, srt.size)
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.reportTrack)
    }

    @Test fun aRenderedClipCountingAnotherFilesStreamsDoesNotReuseOrdinaryCaptions() {
        val normal = sequence(listOf(clip(1, 1, 2.0)))
        val c = open(sound("render.wav", 2), 2.0, normal)
        val srt = importsCaptions()
        Native.transcribe = { hello }
        fun listen(times: Int) {
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
            finish()
            assertEquals(times, Native.asked.size)
        }
        listen(1)
        listen(1)
        filesOf(c)[2L] = Uri.fromFile(sound("original.wav", 2))
        Native.project = Native.project.copy(sequence = sequence(listOf(clip(1, 1, 2.0).copy(layoutItem = 2L))))
        runBlocking { c.refresh() }
        Native.transcribe = { speechCoverageJson(Triple(300, 800, " Annat")) }
        listen(2)
        listen(3)
        Native.project = Native.project.copy(sequence = normal)
        runBlocking { c.refresh() }
        listen(3)
        assertEquals(5, srt.size)
        assertTrue(srt[2].contains("Annat") && srt[3].contains("Annat"))
        assertTrue(srt[0].contains("Hej allihop"))
        assertEquals(srt[0], srt[4])
    }

    private fun twoSounds(second: ClipSnap) = withTarget().copy(duration = 4.0, audio = listOf(
        TrackSnap(11, "A1", false, false, listOf(clip(1, 1, 2.0), second.copy(start = 2.0)))
    ))

    @Test fun oneMissingFileDoesNotReplaceManualLinesWithAPartialTranscript() {
        val c = open(sound("a.wav", 2), 2.0, twoSounds(clip(2, 2, 2.0)))
        Native.project = Native.project.let { it.copy(media = it.media + it.media.single().copy(id = 2L, name = "other.wav")) }
        runBlocking { c.refresh() }
        val texts = importsCaptions()
        Native.transcribe = { hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
        finish()
        assertTrue(Native.asked.isEmpty())
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(Str.t(R.string.speech_missing_source, "other.wav")))
        assertTrue(texts.isEmpty())
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.report)
        assertEquals("gammal", c.snapshot.sequence!!.captions.single().text)
    }

    private fun advanceUntilStopped() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (AutoCaptions.running) {
            check(System.nanoTime() < deadline) { "still waiting for the selected microphone" }
            main.idleFor(500, TimeUnit.MILLISECONDS)
            Thread.sleep(2)
        }
    }

    @Test fun failedSecondMicrophoneDoesNotReplaceManualLinesAndCanBeRetried() {
        val f = sound("camera.wav", 2)
        val c = open(f, 2.0, twoSounds(clip(2, 1, 2.0, stream = 1)))
        AudioStreams.putForTest(Uri.fromFile(f), listOf(1, 1))
        val texts = importsCaptions()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, out ->
            if (attempts.incrementAndGet() == 1) throw java.io.IOException("ENOSPC")
            speechCoverageWav(out, 8000, 16000) { _, _ -> 0.6f }
        }
        Native.transcribe = { if (it.pcm[1000] > 0.3f) speechCoverageJson(Triple(500, 900, " Mygga")) else hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
        advanceUntilStopped()
        assertEquals(1, attempts.get())
        assertTrue(texts.toString(), texts.isEmpty())
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.report)
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(Str.t(R.string.audio_standin_full)))
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
        advanceUntilStopped()
        assertEquals(2, attempts.get())
        assertTrue(texts.single(), "Mygga" in texts.single() && "Hej" in texts.single())
        assertEquals(40L, AutoCaptions.reportTrack)
    }

    private fun interruptWait(cancel: Boolean) {
        val f = sound("camera.wav", 2)
        val uri = Uri.fromFile(f)
        val c = open(f, 2.0, twoSounds(clip(2, 1, 2.0, stream = 1)))
        AudioStreams.putForTest(uri, listOf(1, 1))
        val srt = importsCaptions()
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, out ->
            attempts.incrementAndGet()
            entered.countDown()
            check(go.await(20, TimeUnit.SECONDS))
            speechCoverageWav(out, 8000, 16000) { _, _ -> 0.6f }
        }
        Native.transcribe = { if (it.pcm[1000] > 0.3f) speechCoverageJson(Triple(500, 900, " Mygga")) else hello }
        try {
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
            speechCoverageUntil("the alternate stream") { entered.count == 0L }
            if (cancel) AutoCaptions.cancel()
            advanceUntilStopped()
            val reason = if (cancel) Str.t(R.string.transcribe_canceled) else
                Str.t(R.string.audio_stream_missing_item, 2, f.name, Str.t(R.string.speech_stream_timeout))
            assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(reason))
            assertTrue(srt.isEmpty())
            assertNull(AutoCaptions.report)
            assertEquals("gammal", c.snapshot.sequence!!.captions.single().text)
        } finally {
            go.countDown()
        }
        speechCoverageUntil("preview preparation survives") { AudioStreams.standIn(uri, 1) != null }
        assertTrue(srt.isEmpty())
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
        advanceUntilStopped()
        assertTrue("Mygga" in srt.single())
        assertEquals(1, attempts.get())
    }

    @Test fun cancellingTheWaitDoesNotCancelPreviewPreparation() = interruptWait(cancel = true)

    @Test fun aTimedOutStreamCannotProducePartialCaptions() = interruptWait(cancel = false)

    @Test fun anIntermediateWithoutTheRequestedStreamFailsWithoutStartingAWorker() {
        val f = sound("camera.wav", 2)
        val mid = sound("intermediate.wav", 2)
        val c = open(f, 2.0, twoSounds(clip(2, 1, 2.0, stream = 1)))
        val texts = importsCaptions()
        val attempts = java.util.concurrent.atomic.AtomicInteger()
        AudioStreams.decodeForTest = { _, _, _, _ -> attempts.incrementAndGet(); error("unexpected preparation") }
        Native.transcribe = { hello }
        try {
            ProRes.putForTest(Uri.fromFile(f), mid, audio = listOf(ProResPlan.Slot(0, 1)))
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
            finish()
            val reason = Str.t(R.string.audio_stream_missing_item, 2, f.name, Str.t(R.string.audio_stream_unreadable))
            assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(reason))
            assertTrue(texts.isEmpty())
            assertEquals(0, attempts.get())
        } finally {
            ProRes.clearForTest()
        }
    }

    @Test fun failedFirstStreamTimingIsCheckedAgainBeforeRecognition() {
        val f = sound("camera.wav", 2)
        val uri = Uri.fromFile(f)
        val c = open(f, 2.0)
        val texts = importsCaptions()
        Native.transcribe = { hello }
        AudioStreams.deviceScanForTest = { _, _ -> throw java.io.IOException("read failed") }
        AudioStreams.playerScanForTest = AudioStreams.deviceScanForTest
        assertEquals(AudioStreams.Timing.FAILED, runBlocking { AudioStreams.awaitTiming(ctx, uri) })
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        advanceUntilStopped()
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(Str.t(R.string.audio_timing_unreadable)))
        assertTrue(Native.asked.isEmpty())
        assertTrue(texts.isEmpty())
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        advanceUntilStopped()
        assertEquals(AudioStreams.Timing.REGULAR, AudioStreams.timing(uri))
        assertTrue("Hej" in texts.single())
    }

    @Test fun conflictingActiveLayoutsCannotReuseCachedCaptions() {
        val c = open(sound("camera.wav", 2), 2.0, twoSounds(clip(2, 1, 2.0)))
        val texts = importsCaptions()
        Native.transcribe = { hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertEquals(1, texts.size)
        filesOf(c)[2L] = Uri.fromFile(sound("original.wav", 2))
        Native.project = Native.project.copy(sequence = twoSounds(clip(2, 1, 2.0).copy(layoutItem = 2L)))
        runBlocking { c.refresh() }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(Str.t(R.string.audio_stream_unreadable)))
        assertEquals(1, texts.size)
        assertEquals(1, Native.asked.size)
    }

    @Test fun aDisabledClipBeforeTheActiveOneDoesNotChooseTheStream() = disabledFirst(0, null)
    @Test fun aDisabledClipBeforeTheActiveOneDoesNotChooseTheLayout() = disabledFirst(1, 2L)

    private fun disabledFirst(stream: Int, layout: Long?) {
        val f = sound("camera.wav", 2)
        val off = clip(1, 1, 2.0, stream).copy(enabled = false, layoutItem = layout)
        val c = open(f, 2.0, sequence(listOf(off, clip(2, 1, 2.0, stream = 1).copy(start = 2.0))))
        filesOf(c)[2L] = Uri.fromFile(sound("layout.wav", 2))
        AudioStreams.putForTest(Uri.fromFile(f), listOf(1, 1))
        AudioStreams.decodeForTest = { _, _, _, out -> speechCoverageWav(out, 8000, 16000) { _, _ -> 0.6f } }
        val heard = java.util.Collections.synchronizedList(mutableListOf<Float>())
        Native.transcribe = { heard += it.pcm[1000]; hello }
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
        advanceUntilStopped()
        assertEquals(AutoCaptions.message, 1, heard.size)
        assertTrue("$heard", heard.single() > 0.3f)
    }

    @Test fun aRemovedUriIsNotHiddenByTheCache() = goneAfterCache { c, _ -> filesOf(c).remove(2L) }
    @Test fun aDeletedFileIsNotHiddenByTheCache() = goneAfterCache(deleted = true) { _, f -> assertTrue(f.delete()) }

    private fun goneAfterCache(deleted: Boolean = false, lose: (ProjectController, File) -> Unit) {
        val b = sound("other.wav", 2, 0.1f)
        val c = open(sound("a.wav", 2), 2.0, twoSounds(clip(2, 2, 2.0)))
        Native.project = Native.project.let { it.copy(media = it.media + it.media.single().copy(id = 2L, name = b.name)) }
        filesOf(c)[2L] = Uri.fromFile(b)
        runBlocking { c.refresh() }
        val srt = importsCaptions()
        Native.transcribe = { hello }
        fun run() { AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L); finish() }
        run()
        assertEquals(AutoCaptions.message, 1, srt.size)
        val asked = Native.asked.size
        lose(c, b)
        run()
        val reason = if (deleted) b.name else Str.t(R.string.speech_missing_source, b.name)
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(reason))
        if (!deleted) assertEquals(asked, Native.asked.size)
        assertEquals(1, srt.size)
        assertNull(AutoCaptions.report)
    }

    @Test fun aFileSwappedDuringTheWaitIsNotHeard() = changeDuringWait(project = false)
    @Test fun aProjectSwappedDuringTheWaitGetsNoCaptions() = changeDuringWait(project = true)

    private fun changeDuringWait(project: Boolean) {
        val f = sound("camera.wav", 2)
        val next = sound("next.wav", 2, 0.9f)
        val scopeJob = Job().apply { if (!project) cancel() }
        val c = open(f, 2.0, twoSounds(clip(2, 1, 2.0, stream = 1)), scopeJob)
        AudioStreams.putForTest(Uri.fromFile(f), listOf(1, 1))
        val srt = importsCaptions()
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        AudioStreams.decodeForTest = { _, _, _, out ->
            entered.countDown()
            check(go.await(20, TimeUnit.SECONDS))
            speechCoverageWav(out, 8000, 16000) { _, _ -> 0.6f }
        }
        val heard = java.util.Collections.synchronizedList(mutableListOf<Float>())
        Native.transcribe = { heard += it.pcm[1000]; hello }
        try {
            AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
            speechCoverageUntil("the alternate stream") { entered.count == 0L }
            assertEquals(1, heard.size)
            if (project) {
                // Saving the old project is required before switching. The native test engine
                // normally records file.save without creating the file for the sidecar checksum.
                val execute = Native.execute
                Native.execute = { id, params ->
                    if (id == "file.save") File(params.getString("path")).writeText("{}")
                    execute(id, params)
                }
                val epoch = c.projectEpoch
                val switch = c.newProject("next")
                speechCoverageUntil("new project") { switch.isCompleted }
                assertTrue(c.projectEpoch > epoch)
                // Reuse even the same path and item id so that only the project guard can tell.
                filesOf(c)[1L] = Uri.fromFile(f)
            } else {
                filesOf(c)[1L] = Uri.fromFile(next)
            }
        } finally {
            go.countDown()
            scopeJob.cancel()
        }
        advanceUntilStopped()
        assertEquals(1, heard.size)
        assertTrue(srt.isEmpty())
        assertNull(AutoCaptions.report)
        assertTrue(commands("captions.import").isEmpty())
    }

    private fun add(c: ProjectController, id: Long, file: File) {
        Native.project = Native.project.let { it.copy(media = it.media + it.media.first().copy(id = id, name = file.name)) }
        runBlocking { c.refresh() }
        filesOf(c)[id] = Uri.fromFile(file)
    }

    // Two spoken recordings make reuse observable even with a silent file in between.
    private fun reuse(verbatim: Boolean, silent: Int) {
        installAligner()
        val files = (0..2).map { sound("r$it.wav", 2, if (it == silent) 0f else 0.2f + 0.1f * it) }
        val c = open(files[0], 2.0, sequence((0..2).map { clip(it + 1L, it + 1L, 2.0).copy(start = 2.0 * it) }))
        add(c, 2L, files[1]); add(c, 3L, files[2])
        val srt = importsCaptions()
        var aligned = 0
        Native.transcribe = { if (it.pcm[1000] > 0.05f) hello else speechCoverageJson() }
        Native.logProbs = { aligned++; speechCoverageProbs(it.size / 320, 41 to "hej", 60 to "allihop") }
        if (verbatim) AutoCaptions.transcript(ctx, c, SpeechModel.SV_FAST, "sv")
        else AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        assertEquals(2, aligned)
        assertEquals(1, Native.sessions.get())
        assertEquals(1, Native.sessionsClosed.get())
        assertFalse(AutoCaptions.message.orEmpty().contains(Str.t(R.string.autocaps_alignment_fallback)))
        if (verbatim) assertEquals(4, commands("transcript.set").sumOf { wordsOf(it).size })
        else {
            val blocks = srt.single().trim().replace("\r", "").split("\n\n")
            assertEquals(2, blocks.size)
            for ((block, i) in blocks.zip((0..2) - silent)) {
                assertTrue(block, block.contains("Hej allihop"))
                assertTrue(block, block.contains("00:00:0${2 * i},800"))
            }
        }
    }

    @Test fun captionsReuseSessionPastSilence() = reuse(verbatim = false, silent = 1)
    @Test fun captionsOpenSessionAfterSilence() = reuse(verbatim = false, silent = 0)
    @Test fun verbatimReusesSessionPastSilence() = reuse(verbatim = true, silent = 1)
    @Test fun verbatimOpensSessionAfterSilence() = reuse(verbatim = true, silent = 0)

    private fun wholeSource(q: SequenceSnap?) {
        val c = open(sound("s.wav", 2, 0.1f), 2.0, q)
        var samples = 0
        Native.transcribe = { samples = maxOf(samples, it.pcm.size); hello }
        transcribe(c)
        assertTrue("hela källan, inte klippet: $samples", samples > 16000)
        assertEquals(listOf("Hej", "allihop"), wordsOf(commands("transcript.set").single()).map { it.text })
    }

    @Test fun sourceWithoutSequenceIsTranscribed() = wholeSource(null)
    @Test fun sourceWithOnlyDisabledClipIsTranscribed() =
        wholeSource(sequence(listOf(clip(1, 1, 2.0).copy(enabled = false))))
    @Test fun sourceWithOnlyTinyClipIsTranscribedWhole() = wholeSource(sequence(listOf(clip(1, 1, 0.1))))

    private fun offlineSource(mixed: Boolean) {
        val c = open(sound("online.wav", 2), 2.0, twoSounds(clip(2, 2, 2.0)))
        Native.project = Native.project.let { it.copy(media = it.media + it.media.single().copy(id = 2L, name = "offline.wav")) }
        runBlocking { c.refresh() }
        assertNull(c.uriOf(2L))
        Native.transcribe = { hello }
        if (mixed) AutoCaptions.transcript(ctx, c, SpeechModel.SV_FAST, "sv")
        else AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(2L))
        finish()
        assertTrue(AutoCaptions.message, "offline.wav" in AutoCaptions.message.orEmpty())
        assertTrue(Native.opened.isEmpty())
        assertTrue(Native.asked.isEmpty())
        assertTrue(commands("transcript.set").isEmpty())
        assertTrue(commands("transcript.delete").isEmpty())
        assertTrue(commands("captions.import").isEmpty())
        assertNull(AutoCaptions.item)
    }

    @Test fun sourceRemovedBeforeTranscriptionDoesNotStartWhisper() {
        val c = open(sound("a.wav", 2), 2.0, null)
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(9L))
        assertEquals(Str.t(R.string.analysis_not_kept), AutoCaptions.message)
        assertFalse(AutoCaptions.running)
        assertNull(AutoCaptions.item)
        assertTrue(Native.opened.isEmpty())
    }

    @Test fun offlineSourceIsNotDescribedAsSilence() = offlineSource(false)
    @Test fun missingSecondFileStopsBeforeTheFirstTranscriptIsReplaced() = offlineSource(true)

    @Test fun disabledClipsOnConflictingStreamsNeverSwapAudio() {
        val file = sound("cam.wav", 2, 0.1f)
        val c = open(file, 2.0, sequence(listOf(clip(1, 1, 2.0, stream = 1).copy(enabled = false)),
            listOf(clip(2, 1, 2.0).copy(enabled = false))))
        AudioStreams.putForTest(Uri.fromFile(file), listOf(1, 1), mapOf(1 to sound("mic2.wav", 2, 0.5f)))
        Native.transcribe = { speechCoverageJson(Triple(500, 900, if (it.pcm[1000] > 0.3f) "mygga" else "kamera")) }
        transcribe(c)
        val got = commands("transcript.set").associate { it.getInt("stream") to wordsOf(it).single().text }
        assertEquals(mapOf(0 to "kamera", 1 to "mygga"), got)
    }

    @Test fun aClipWithoutAMediaEntryIsNamedByTheClip() {
        val c = open(sound("a.wav", 2), 2.0, twoSounds(clip(2, 2, 2.0).copy(name = "gammalt klipp")))
        val texts = importsCaptions()
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0, target = 40L)
        finish()
        val expected = Str.t(R.string.speech_missing_source, "gammalt klipp")
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(expected))
        assertTrue(Native.asked.isEmpty())
        assertTrue(texts.isEmpty())
    }

    @Test fun cachedLayoutIsRememberedWhenTheFirstReferenceDisappears() {
        val c = open(sound("camera.wav", 2), 2.0, twoSounds(clip(2, 1, 2.0)))
        val texts = importsCaptions()
        Native.transcribe = { hello }
        AutoCaptions.start(ctx, c, SpeechModel.SV_FAST, "sv", 0)
        finish()
        filesOf(c)[2L] = Uri.fromFile(sound("other.wav", 2, 0.4f))
        filesOf(c)[9L] = Uri.fromFile(sound("original.wav", 2, 0.5f))
        val first = clip(1, 1, 2.0)
        val second = clip(2, 1, 2.0).copy(start = 2.0)
        val other = clip(3, 2, 2.0).copy(start = 4.0)
        fun edited(vararg clips: ClipSnap) = withTarget().copy(duration = 6.0,
            audio = listOf(TrackSnap(11, "A1", false, false, clips.toList())))
        Native.project = Native.project.let {
            it.copy(media = it.media + it.media.first().copy(id = 2L, name = "other.wav"),
                sequence = edited(first, second, other))
        }
        runBlocking { c.refresh() }
        assertEquals(1, texts.size)
        assertEquals(1, Native.asked.size)
        runMutating(c) {
            assertTrue("the second recording is the one being recognized", Native.asked.last().pcm[1000] > 0.3f)
            Native.project = Native.project.copy(sequence = edited(second.copy(layoutItem = 9L), other))
        }
        assertTrue(AutoCaptions.message, AutoCaptions.message.orEmpty().contains(Str.t(R.string.audio_stream_unreadable)))
        assertEquals(1, texts.size)
        assertEquals(2, Native.asked.size)
    }
}
