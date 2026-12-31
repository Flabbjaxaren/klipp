package se.gendut.klipp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import android.net.Uri
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import se.gendut.klipp.engine.*
import se.gendut.klipp.engine.SpeechCoverageNative as Native

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp", shadows = [SpeechCoverageEngine::class, SpeechCoverageWhisper::class, SpeechCoverageDecoders::class, SpeechCoverageHashes::class])
class K90kTranscriptPanelTest {
    @get:Rule val ui = createComposeRule()
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val state = EditorState()
    private val job = Job()
    private lateinit var dir: File
    private lateinit var c: ProjectController

    private var shown by mutableStateOf<Long?>(null)
    private val source = object : SourceText {
        override val revision = 0
        override suspend fun words() = emptyList<SpeechLine>()
        override fun transcribe(context: Context, pick: SpeechPick) {
            AutoCaptions.transcriptOf(context, c, pick.model, pick.language, listOf(checkNotNull(shown)))
        }
    }

    @Before fun setUp() {
        Native.reset()
        Str.init(ctx)
        dir = Files.createTempDirectory(ctx.cacheDir.toPath(), "k90k").toFile()
        val words = JSONArray().apply {
            listOf("ett", "två", "tre", "fyra").forEachIndexed { n, text ->
                val mic = n % 2
                put(JSONObject().put("i", n).put("text", text)
                    .put("start", n * 2L * TICKS_PER_SECOND).put("end", (n * 2L + 1) * TICKS_PER_SECOND)
                    .put("clip", mic + 1).put("index", n / 2).put("item", mic + 1)
                    .put("track", mic).put("trackId", 11 + mic).put("stream", 0))
            }
        }
        Native.execute = { id, _ -> if (id == "transcript.inspect") JSONObject().put("words", words) else JSONObject() }
        fun clip(id: Long) = ClipSnap(id, id, "tal$id", 0.0, 8.0, 0.0, 1.0, null)
        val files = (1L..2L).associateWith { speechCoverageWav(File(dir, "mic$it.wav"), 8000, 64000) }
        val seq = SequenceSnap(1920, 1080, 8.0, listOf(TrackSnap(100, "V1", false, false, emptyList())),
            (1L..2L).map { TrackSnap(10 + it, "A$it", false, false, listOf(clip(it))) })
        Native.project = Snapshot(0.0, 25.0, false, false,
            files.map { (id, f) -> MediaInfo(id, f.name, null, 8.0, false, true, 0, 0, 0.0, null, null) }, seq)
        state.onAddAction = { added += it }
        c = ProjectController(ctx, state, CoroutineScope(Dispatchers.Main + job)) {}
        files.forEach { (id, f) -> c.projectSession.uris[id] = Uri.fromFile(f) }
        runBlocking { c.refresh() }
        ui.setContent {
            KlippTheme {
                val item = shown
                if (item == null) TranscriptView(c, state, Modifier.fillMaxSize())
                else SourceTextView(item, 8.0, 0.04, source, 0.0, Modifier.fillMaxSize(), null, {}, { _, _ -> }, {})
            }
        }
        awaitTag("tx:w3")
    }

    @After fun tearDown() {
        job.cancel()
        if (::c.isInitialized) c.close()
        Native.reset()
        if (::dir.isInitialized) dir.deleteRecursively()
    }

    private fun node(tag: String) = ui.onNodeWithTag(tag)
    private fun tap(tag: String) { node(tag).performClick(); ui.waitForIdle() }
    private fun awaitTag(tag: String) = ui.waitUntil(5_000) { ui.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    private fun sent(id: String): JSONObject {
        ui.waitUntil(5_000) { Native.commands.any { it.first == id } }
        return Native.commands.last { it.first == id }.second
    }
    private fun deleted(): List<Pair<Long, Int>> {
        node("tx:delete").assertIsEnabled()
        tap("tx:delete")
        node("tx:delete").assertDoesNotExist()
        val a = sent("transcript.extract").getJSONArray("words")
        return List(a.length()) { a.getJSONObject(it).let { w -> w.getLong("clip") to w.getInt("index") } }
    }

    @Test fun backwardSelectionSendsExactWordIds() {
        tap("tx:w3"); tap("tx:w1")
        assertEquals(listOf(2L to 0, 1L to 1, 2L to 1), deleted())
    }

    @Test fun tappingInsideTheRangeSelectsJustThatWord() {
        tap("tx:w3"); tap("tx:w1"); tap("tx:w2")
        assertEquals(listOf(1L to 1), deleted())
    }

    @Test fun aHiddenSourceCanBeShownAgain() {
        tap("tx:source:A1")
        ui.onNodeWithText("ett").assertDoesNotExist()
        ui.onNodeWithText("två").assertExists()
        tap("tx:source:A1")
        ui.onNodeWithText("ett").assertExists()
    }

    private fun remove(tag: String, command: String): JSONObject {
        Native.commands.clear()
        tap("tx:remove"); tap(tag)
        return sent(command)
    }

    @Test fun bulkEditsRespectVisibleTracks() {
        val actions = listOf("tx:pauses" to "klipp.removePauses", "tx:fillers" to "transcript.removeFillers")
        for ((tag, command) in actions) assertFalse(remove(tag, command).has("tracks"))
        tap("tx:source:A1")
        for ((tag, command) in actions) {
            val tracks = remove(tag, command).getJSONArray("tracks")
            assertEquals(listOf(12L), List(tracks.length()) { tracks.getLong(it) })
        }
    }

    @Test fun listeningAgainCanBeDismissed() {
        tap("tx:redo")
        node("tx:w0").assertDoesNotExist()
        ui.onNodeWithText(ctx.getString(R.string.titleui_cancel)).performScrollTo().performClick()
        awaitTag("tx:w0")
    }

    private val added = mutableListOf<AddAction>()

    private fun lock(match: (Int) -> Boolean) {
        ui.runOnIdle {
            state.trackStates = state.trackStates.mapIndexed { i, t ->
                if (match(i)) t.copy(locked = true) else t
            }
        }
        ui.waitForIdle()
    }

    @Test fun lockedTracksShowNothingToCut() {
        lock { true }
        tap("tx:w0"); tap("tx:sel:summary")
        node("tx:delete").assertIsNotEnabled()
        node("tx:cut:none").assertExists()
        node("tx:cut:tracks").assertDoesNotExist()
    }

    @Test fun deselectForgetsTheAnchor() {
        tap("tx:w0"); tap("tx:deselect")
        node("tx:delete").assertDoesNotExist()
        tap("tx:w3")
        assertEquals(listOf(2L to 1), deleted())
    }

    @Test fun changingSourcesDropsSelection() {
        tap("tx:w0"); tap("tx:source:A1")
        node("tx:delete").assertDoesNotExist()
        ui.onNodeWithText("fyra").performClick()
        assertEquals(listOf(2L to 1), deleted())
    }

    @Test fun captionsButtonAsksForCaptions() {
        tap("tx:captions")
        ui.runOnIdle { assertEquals(listOf(AddAction.CAPTIONS), added) }
    }

    @Test fun invalidIndicesNeverReachSlice() {
        val t = ProjectController.TxText(listOf(ProjectController.TxWord(0, "Hej", 0.0, 1.0)), listOf(0..0))
        assertEquals(0..0, WordPick(t, 0).rangeIn(t))
        assertNull(WordPick(t, 0).rangeIn(t.copy()))
        val n = t.words.size
        listOf(WordPick(t, -1), WordPick(t, n), WordPick(t, 0, n), WordPick(t, 0, -1))
            .forEach { assertNull(it.rangeIn(t)) }
    }

    @Test fun lockingOnlyThePickedTrackPreventsCuttingOtherTracks() {
        val picked = ui.runOnIdle { state.clips.first { it.id == 1L }.track }
        lock { it == picked }
        tap("tx:w0"); tap("tx:sel:summary")
        node("tx:cut:tracks").assertExists()
        node("tx:cut:kept").assertExists()
        node("tx:delete").assertIsNotEnabled()
    }

    private fun gated(body: (CountDownLatch) -> Unit) {
        val prefs = ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        val saved = prefs.all
        val before = WordAligner.enabled(ctx)
        val model = SpeechModel.SV_FAST
        val file = SpeechModels.file(ctx, model)
        check(!file.exists())
        val entered = CountDownLatch(1)
        val go = CountDownLatch(1)
        try {
            speechCoverageSparse(file, model.pack?.installedBytes ?: model.bytes)
            SpeechChoice.save(ctx, "sv", 0)
            AudioStreams.probeForTest = { listOf(1) }
            speechCoverageTiming(AudioTiming.Verdict.REGULAR)
            WordAligner.setEnabled(ctx, false)
            Native.onAbort = { go.countDown() }
            Native.transcribe = {
                entered.countDown()
                check(go.await(15, TimeUnit.SECONDS)) { "recognition gate never released" }
                speechCoverageJson(Triple(500, 900, " Hej"), Triple(1000, 1500, " allihop"))
            }
            body(entered)
        } finally {
            go.countDown()
            try {
                if (AutoCaptions.running) AutoCaptions.cancel()
                awaitSpeech { !AutoCaptions.running }
            } finally {
                AutoCaptions.leave()
                ui.waitForIdle()
                speechCoverageForgetAudio()
                WordAligner.setEnabled(ctx, before)
                prefs.edit().apply {
                    for (key in listOf("speechLang", "speechTier", "alignWords")) {
                        when (val v = saved[key]) {
                            is String -> putString(key, v)
                            is Int -> putInt(key, v)
                            is Boolean -> putBoolean(key, v)
                            null -> remove(key)
                        }
                    }
                }.apply()
                file.delete()
            }
        }
    }

    private fun awaitSpeech(done: () -> Boolean) = ui.waitUntil(5_000) {
        org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle()
        done()
    }

    private fun cancelRecognition() {
        ui.onNodeWithText(ctx.getString(R.string.titleui_cancel)).performClick()
        awaitSpeech { !AutoCaptions.running }
        assertNull(AutoCaptions.item)
        assertEquals(listOf(Native.HANDLE), Native.aborted.toList())
        assertEquals(listOf(Native.HANDLE), Native.freed.toList())
        assertFalse(Native.commands.any { it.first == "transcript.set" || it.first == "transcript.delete" })
        assertEquals(ctx.getString(R.string.transcribe_canceled), AutoCaptions.message)
    }

    @Test fun cancelListeningAgainPreservesTheExistingTranscript() = gated { entered ->
        tap("tx:redo")
        node("tx:start").performScrollTo().performClick()
        awaitSpeech { entered.count == 0L }
        node("tx:start").assertDoesNotExist()
        cancelRecognition()
        awaitTag("tx:w3")
        node("tx:msg").assertTextEquals(ctx.getString(R.string.transcribe_canceled))
    }

    @Test fun aSecondSourceCannotCancelOrReplaceTheFirstSourcesRun() = gated { entered ->
        ui.runOnIdle { shown = 1L }
        awaitTag("src:transcribe")
        node("src:transcribe").performScrollTo().performClick()
        awaitSpeech { entered.count == 0L }
        assertEquals(1L, AutoCaptions.item)
        node("src:transcribe").assertDoesNotExist()
        ui.onNodeWithText(ctx.getString(R.string.titleui_cancel)).assertIsDisplayed()
        ui.runOnIdle { shown = 2L }
        ui.waitForIdle()
        ui.onNodeWithText(ctx.getString(R.string.source_transcribing_other)).assertExists()
        node("src:transcribe").assertDoesNotExist()
        ui.onNodeWithText(ctx.getString(R.string.titleui_cancel)).assertDoesNotExist()
        ui.runOnIdle { shown = 1L }
        cancelRecognition()
        awaitTag("src:transcribe")
    }
}
