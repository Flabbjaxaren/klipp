package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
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

    private fun show() {
        val text = object : SourceText {
            override val revision get() = this@SourceTextChangeTest.revision
            override suspend fun words() = this@SourceTextChangeTest.words
            override fun transcribe(context: android.content.Context, pick: SpeechPick) {}
        }
        rule.setContent {
            KlippTheme {
                if (there) SourceTextView(1L, 10.0, 0.04, text, 0.0, Modifier.fillMaxSize(), selection, { selection = it }, { _, _ -> }, {})
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("src:s2").performClick()
        rule.runOnIdle { assertEquals(2..2, selection?.range) }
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
}
