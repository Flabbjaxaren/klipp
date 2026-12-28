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
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.EditorState
import java.io.File
import se.gendut.klipp.engine.SpeechCoverageNative as Native

/**
 * A transcript (not captions) with the word-edge model switched on and too little memory to load it: the model was loaded
 * anyway (only captions asked [ActivityManager.MemoryInfo] first), and its ~1.3 GB could take the app down with the whole
 * transcription. Now it isn't loaded, and the words are kept with the times they were heard at.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv", shadows = [SpeechCoverageWhisper::class, SpeechCoverageEngine::class, SpeechCoverageSession::class,
    SpeechCoverageHashes::class, SpeechCoverageDecoders::class])
class TranscriptAlignerMemoryTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val dir = File(System.getProperty("java.io.tmpdir"), "transcript-aligner-${System.nanoTime()}").apply { mkdirs() }
    private val alignBefore = WordAligner.enabled(ctx)
    private var controller: ProjectController? = null

    @Before fun setUp() {
        Native.reset()
        SourceIds.resetForTest()
        AudioStreams.probeForTest = { listOf(1) }
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        speechCoverageSparse(SpeechModels.file(ctx, SpeechModel.SV_FAST), SpeechModel.SV_FAST.pack?.installedBytes ?: SpeechModel.SV_FAST.bytes)
    }

    @After fun tearDown() {
        AutoCaptions.cancel()
        speechCoverageUntil("the run's end") { !AutoCaptions.running }
        AutoCaptions.leave()
        AutoCaptions.message = null
        controller?.close()
        WordAligner.setEnabled(ctx, alignBefore)
        WordAligner.delete(ctx)
        SpeechModel.entries.forEach { SpeechModels.delete(ctx, it) }
        speechCoverageForgetAudio()
        SourceIds.resetForTest()
        Native.reset()
        dir.deleteRecursively()
    }

    private fun installAligner(low: Boolean) {
        for (p in WordAligner.PARTS) speechCoverageSparse(File(WordAligner.dir(ctx), p.name), p.bytes)
        WordAligner.setEnabled(ctx, true)
        shadowOf(ctx.getSystemService(ActivityManager::class.java)).setMemoryInfo(
            ActivityManager.MemoryInfo().apply { availMem = if (low) 0L else 16L shl 30; threshold = 1L shl 20; lowMemory = low })
    }

    @Suppress("UNCHECKED_CAST")
    private fun open(file: File, seconds: Double): ProjectController {
        val q = SequenceSnap(1920, 1080, seconds, listOf(TrackSnap(100, "V1", false, false, emptyList())),
            listOf(TrackSnap(11L, "A1", false, false, listOf(ClipSnap(1, 1, "tal", 0.0, seconds, 0.0, 1.0, null)))))
        Native.project = Snapshot(0.0, 25.0, false, false, listOf(MediaInfo(1, file.name, null, seconds, false, true, 0, 0, 0.0, null, null)), q)
        val c = ProjectController(ctx, EditorState(), CoroutineScope(Dispatchers.Main + Job().apply { cancel() })) {}
        controller = c
        (ProjectController::class.java.getDeclaredField("uris").apply { isAccessible = true }.get(c) as MutableMap<Long, Uri>)[1L] = Uri.fromFile(file)
        runBlocking { c.refresh() }
        return c
    }

    private fun transcribe(c: ProjectController) {
        AutoCaptions.transcriptOf(ctx, c, SpeechModel.SV_FAST, "sv", listOf(1L))
        speechCoverageUntil("the run") { !AutoCaptions.running }
    }

    private fun words(): List<Triple<String, Double, Double>> {
        val p = Native.commands.filter { it.first == "transcript.set" }.map { it.second }.single()
        val a = p.getJSONObject("transcript").getJSONArray("words")
        return List(a.length()) { a.getJSONObject(it) }.map { w: JSONObject ->
            Triple(w.getString("text"), w.getLong("start") / TICKS_PER_SECOND.toDouble(), w.getLong("end") / TICKS_PER_SECOND.toDouble())
        }
    }

    @Test fun aTranscriptWithoutMemoryForTheWordEdgeModelKeepsTheHeardTimesAndNeverLoadsIt() {
        installAligner(low = true)
        val c = open(speechCoverageWav(File(dir, "low.wav"), 8000, 2 * 8000) { _, _ -> 0f }, 2.0)
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "Hej")) }
        Native.logProbs = { speechCoverageProbs(it.size / 320, 25 to "hej") }
        transcribe(c)
        val w = words().single()
        assertEquals("Hej", w.first)
        assertEquals("the heard start is kept", 0.3, w.second, 1e-6)
        assertEquals("the heard end is kept", 0.6, w.third, 1e-6)
        assertEquals("the model is not loaded without memory for it", 0, Native.sessions.get())
    }

    /** The other side: with memory the same transcript still gets its edges from the model (the check isn't too strict). */
    @Test fun aTranscriptWithMemoryStillGetsItsWordEdges() {
        installAligner(low = false)
        val c = open(speechCoverageWav(File(dir, "ok.wav"), 8000, 2 * 8000) { _, _ -> 0f }, 2.0)
        Native.transcribe = { speechCoverageJson(Triple(300, 600, "Hej")) }
        Native.logProbs = { speechCoverageProbs(it.size / 320, 25 to "hej") }
        transcribe(c)
        val w = words().single()
        assertEquals(0.50, w.second, 0.006)
        assertEquals(1, Native.sessions.get())
        assertEquals(1, Native.sessionsClosed.get())
    }

    @Test fun skipsEdgesOnlyWhenAskedAndShort() {
        var asked = 0
        assertFalse(AutoCaptions.skipsEdges(false) { asked++; false })
        assertEquals("memory isn't asked when no edges are wanted", 0, asked)
        assertTrue(AutoCaptions.skipsEdges(true) { false })
        assertFalse(AutoCaptions.skipsEdges(true) { true })
    }
}
