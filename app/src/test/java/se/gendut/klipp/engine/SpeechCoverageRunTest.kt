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

    @Suppress("UNCHECKED_CAST")
    private fun filesOf(c: ProjectController) =
        ProjectController::class.java.getDeclaredField("uris").apply { isAccessible = true }.get(c) as MutableMap<Long, Uri>

    /** The open project: item 1 plays [file]. (Its own background work – saves, proxies – is off.) */
    private fun open(file: File, seconds: Double, q: SequenceSnap? = sequence(listOf(clip(1, 1, seconds)))): ProjectController {
        Native.project = Snapshot(0.0, 25.0, false, false, listOf(MediaInfo(1, file.name, null, seconds, false, true, 0, 0, 0.0, null, null)), q)
        val c = ProjectController(ctx, EditorState(), CoroutineScope(Dispatchers.Main + Job().apply { cancel() })) {}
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
}
