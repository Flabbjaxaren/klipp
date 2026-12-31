package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import android.content.Context
import java.io.File
import org.junit.After
import org.junit.Before
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.robolectric.RuntimeEnvironment
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.WordAligner
import se.gendut.klipp.engine.speechCoverageSparse
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.SpeechLine

/**
 * The source clip's transcript changing under the marked sentences: a transcription of the timeline that finishes, an Undo.
 * The marks are numbers into the sentences – with fewer of them the view crashed, with as many it marked others (also
 * when the transcript changed while the view was away: the marks now carry the words they were made in).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class SourceTextChangeTest {
    @get:Rule
    val rule = createComposeRule()

    private var words = listOf(SpeechLine(1.0, 1.5, "Ett."), SpeechLine(2.0, 2.5, "Två."), SpeechLine(3.0, 3.5, "Tre."))
    private var revision by mutableIntStateOf(0)
    private var selection by mutableStateOf<SentenceMarks?>(null)
    private var there by mutableStateOf(true)

    private val marks = mutableListOf<Pair<Double, Double>>()
    private val seeks = mutableListOf<Double>()
    private var transcribes = 0
    private var requested: SpeechModel? = null

    private fun render(duration: Double = 10.0) {
        val text = object : SourceText {
            override val revision get() = this@SourceTextChangeTest.revision
            override suspend fun words() = this@SourceTextChangeTest.words
            override fun transcribe(context: android.content.Context, pick: SpeechPick) { transcribes++; requested = pick.model }
        }
        rule.setContent {
            KlippTheme {
                if (there) SourceTextView(1L, duration, 0.04, text, 1.25, Modifier.fillMaxSize(), selection,
                    { selection = it }, { i, o -> marks += i to o }, { seeks += it })
            }
        }
        rule.waitForIdle()
    }

    private fun show() { render(); tap(2); rule.runOnIdle { assertEquals(2..2, selection?.range) } }
    private fun tap(i: Int) { rule.onNodeWithTag("src:s$i").performClick(); rule.waitForIdle() }
    private fun string(id: Int) = org.robolectric.RuntimeEnvironment.getApplication().getString(id)

    private fun assertLast(i: Double, o: Double) {
        assertEquals(i, marks.last().first, 1e-9)
        assertEquals(o, marks.last().second, 1e-9)
        assertEquals(i, seeks.last(), 1e-9)
    }

    @Test fun exactMarksSeekAndClear() {
        show(); assertLast(2.88, 3.66)
        tap(2)
        assertNull(selection); assertEquals(1, marks.size); assertEquals(1, seeks.size)
    }

    @Test fun reverseMarkingStretchesBack() {
        show(); tap(0)
        assertEquals(0..2, selection?.range); assertLast(0.88, 3.66)
    }

    @Test fun tailStopsAtClipEnd() { render(3.6); tap(2); assertLast(2.88, 3.56) }
    @Test fun speechEndingAtClipEnd() { render(3.5); tap(2); assertLast(2.88, 3.46) }
    @Test fun wordCrossingClipEnd() { render(3.3); tap(2); assertLast(2.88, 3.26) }

    @Test fun invalidIndicesAreNotShown() {
        render()
        for (bad in listOf(3..3, -1..0, 0..5, 5..-1, 2..1)) {
            rule.runOnIdle { selection = SentenceMarks(bad, words) }
            rule.onNodeWithText(string(R.string.source_text_hint)).assertExists()
            tap(1)
            assertEquals(1..1, selection?.range)
        }
    }

    @Test fun cancelRedoReturnsWithMarks() {
        show()
        rule.onNodeWithTag("src:redo").performClick()
        rule.onNodeWithText(string(R.string.titleui_cancel)).performScrollTo().performClick()
        rule.onNodeWithTag("src:s2").assertExists()
        assertEquals(2..2, selection?.range); assertEquals(0, transcribes)
    }

    @Test fun emptyTranscriptShowsMessage() {
        val old = AutoCaptions.message
        try {
            words = emptyList()
            AutoCaptions.message = "Inget tal hittades"
            render()
            rule.onNodeWithTag("src:message").assertTextEquals("Inget tal hittades")
            assertEquals(0, transcribes)
        } finally { AutoCaptions.message = old }
    }

    private fun change(to: List<SpeechLine>) {
        rule.runOnIdle { words = to; revision++ }
        rule.waitForIdle()
    }

    @Test fun fewerSentencesClearTheMarkedOnes() {
        show()
        change(listOf(SpeechLine(1.0, 3.5, "Allt.")))
        rule.onNodeWithTag("src:s0").assertExists()
        assertNull(selection)
    }

    @Test fun otherSentencesAreNotMarkedInTheirPlace() {
        show()
        change(listOf(SpeechLine(1.0, 1.4, "One."), SpeechLine(1.6, 2.0, "Two."), SpeechLine(2.2, 2.6, "Three."), SpeechLine(3.0, 3.5, "Four.")))
        rule.onNodeWithTag("src:s3").assertExists()
        assertNull(selection)
    }

    @Test fun theSameWordsReadAgainKeepTheMarks() {
        show()
        change(words.toList())
        assertEquals(2..2, selection?.range)
    }

    /** The picture was shown meanwhile (the view away, the panel keeping the marks): no crash on the way back. */
    @Test fun fewerSentencesWhileTheViewWasAwayDoNotCrashIt() {
        show()
        rule.runOnIdle { there = false }
        change(listOf(SpeechLine(1.0, 3.5, "Allt.")))
        rule.runOnIdle { there = true }
        rule.waitForIdle()
        rule.onNodeWithTag("src:s0").performClick()
        rule.runOnIdle { assertEquals(0..0, selection?.range) }
    }

    /**
     * As many sentences or more, changed while the view was away: the old marks are not shown on the new sentences, and a
     * tap starts new marks (it stretched the old ones, or cleared them on a tap inside).
     */
    @Test fun otherSentencesWhileTheViewWasAwayAreNotMarked() {
        show()
        rule.runOnIdle { there = false }
        change(listOf(SpeechLine(1.0, 1.4, "One."), SpeechLine(1.6, 2.0, "Two."), SpeechLine(2.2, 2.6, "Three."), SpeechLine(3.0, 3.5, "Four.")))
        rule.runOnIdle { there = true }
        rule.waitForIdle()
        rule.onNodeWithTag("src:s3").assertExists()
        rule.runOnIdle { assertNull(selection) }
        rule.onNodeWithTag("src:s1").performClick()
        rule.runOnIdle { assertEquals(1..1, selection?.range) }
    }

    /** The same words while the view was away: the marks are still theirs. */
    @Test fun theSameWordsWhileTheViewWasAwayKeepTheMarks() {
        show()
        rule.runOnIdle { there = false }
        change(words.toList())
        rule.runOnIdle { there = true }
        rule.waitForIdle()
        rule.onNodeWithTag("src:s0").assertExists()
        rule.runOnIdle { assertEquals(2..2, selection?.range) }
    }

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val prefs get() = ctx.getSharedPreferences("klipp", Context.MODE_PRIVATE)
    private val created = mutableListOf<File>()
    private lateinit var saved: Map<String, *>
    private var edgesBefore = false

    @Before fun saveSpeechChoice() {
        saved = prefs.all
        edgesBefore = WordAligner.enabled(ctx)
    }

    @After fun restoreSpeechChoice() {
        WordAligner.setEnabled(ctx, edgesBefore)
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
        created.forEach { it.delete() }
    }

    private fun own(f: File, size: Long) {
        check(!f.exists())
        created += f
        speechCoverageSparse(f, size)
    }

    private fun install(m: SpeechModel) = own(SpeechModels.file(ctx, m), m.pack?.installedBytes ?: m.bytes)

    private fun picker(pick: SpeechPick) {
        rule.setContent { KlippTheme { SpeechPicker(pick, "sp", words = true) } }
    }

    @Test fun transcribingAgainClearsTheOldSentenceSelection() {
        SpeechChoice.save(ctx, "sv", 0)
        install(SpeechModel.SV_FAST)
        show()
        rule.onNodeWithTag("src:redo").performClick()
        rule.runOnIdle { assertEquals(2..2, selection?.range) }
        rule.onNodeWithTag("src:transcribe").performScrollTo().performClick()
        rule.waitForIdle()
        assertNull(selection)
        assertEquals(1, transcribes)
        assertEquals(SpeechModel.SV_FAST, requested)
    }

    @Test fun anEmptySourceCanUseWhisperWithoutDownloadingWordEdges() {
        SpeechChoice.save(ctx, "sv", 0)
        install(SpeechModel.SV_FAST)
        WordAligner.setEnabled(ctx, true)
        words = emptyList()
        render()
        rule.onNodeWithTag("src:edgesDownload").assertExists()
        rule.onNodeWithTag("src:edges").performClick()
        rule.onNodeWithTag("src:edgesDownload").assertDoesNotExist()
        rule.onNodeWithTag("src:transcribe").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(1, transcribes)
        assertEquals(SpeechModel.SV_FAST, requested)
    }

    @Test fun switchingToHighestTierSavesAndPicksLarge() {
        install(SpeechModel.SV_LARGE)
        val pick = SpeechPick("sv", 0)
        picker(pick)
        rule.onNodeWithTag("sp:tier2").performClick(); rule.waitForIdle()
        assertEquals(SpeechModel.SV_LARGE, pick.model)
        assertEquals(2, SpeechChoice.tier(ctx))
        assertEquals("sv", SpeechChoice.language(ctx))
        rule.onNodeWithText(string(R.string.transcribe_best_hint)).assertExists()
    }

    @Test fun wordEdgesOffThenOn() {
        install(SpeechModel.SV_FAST)
        for (p in WordAligner.PARTS) own(File(WordAligner.dir(ctx), p.name), p.bytes)
        WordAligner.setEnabled(ctx, false)
        picker(SpeechPick("sv", 0))
        rule.onNodeWithText(string(R.string.speech_word_edges_off)).assertExists()
        rule.onNodeWithTag("sp:edges").performClick(); rule.waitForIdle()
        assertTrue(WordAligner.enabled(ctx))
        rule.onNodeWithText(string(R.string.speech_word_edges_ready)).assertExists()
        rule.onNodeWithTag("sp:edgesDownload").assertDoesNotExist()   // aligner present: nothing to fetch
        rule.onNodeWithTag("sp:edges").performClick(); rule.waitForIdle()
        assertFalse(WordAligner.enabled(ctx))
    }

    @Test fun nonSwedishHasNoWordEdges() {
        val pick = SpeechPick("en", 0)
        picker(pick)
        rule.onNodeWithTag("sp:tier0").assertExists()
        rule.onNodeWithTag("sp:edges").assertDoesNotExist()
        rule.runOnIdle { pick.language = "auto" }
        rule.onNodeWithTag("sp:edges").assertDoesNotExist()
        rule.runOnIdle { pick.language = "sv" }
        rule.onNodeWithTag("sp:edges").assertExists()
    }
}
