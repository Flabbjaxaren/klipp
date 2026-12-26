package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CaptionWords
import se.gendut.klipp.engine.SpeechLine

/** Captions joined with the next one, and search and replace in them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionFindMergeTest {
    @get:Rule val rule = createComposeRule()

    private val a = UiCaption(1, 1f, 2f, "Hej Kalle, kalle!", track = 10)
    private val b = UiCaption(2, 2.5f, 4f, "Kallelse till\nKalle", track = 10)
    private val c = UiCaption(3, 5f, 6f, "Kalle", track = 10)
    private val other = UiCaption(4, 2.1f, 2.4f, "Kalle hidden", track = 11, hidden = true)
    private val all = listOf(a, other, b, c)

    // ------------------------------------------------------------------ the steps

    @Test fun theNextCaptionIsTheOneOnTheSameTrack() {
        assertEquals(b, captionAfter(a, all))
        assertNull(captionAfter(c, all))
        assertNull(captionAfter(other, all))
        assertEquals(UiCaption(1, 1f, 4f, "Hej Kalle, kalle!\nKallelse till\nKalle", track = 10), captionMerged(a, b))
    }

    @Test fun caseAndWholeWordsDecideWhatMatches() {
        val lines = listOf(a, b)
        fun at(case: Boolean, words: Boolean) = CaptionSearch.matches(lines, "Kalle", case, words).map { it.caption to it.start }
        assertEquals(listOf(1L to 4, 1L to 11, 2L to 0, 2L to 14), at(case = false, words = false))
        assertEquals(listOf(1L to 4, 2L to 0, 2L to 14), at(case = true, words = false))
        assertEquals(listOf(1L to 4, 1L to 11, 2L to 14), at(case = false, words = true))
        assertTrue(CaptionSearch.matches(lines, " ", false, false).isEmpty())
        // Swedish letters belong to the words, and matches don't overlap
        assertTrue(CaptionSearch.matches(listOf(a.copy(text = "ås")), "s", false, true).isEmpty())
        assertEquals(2, CaptionSearch.matches(listOf(a.copy(text = "aaaa")), "aa", false, false).size)
        // a sign of several characters is whole or not found
        fun n(text: String, q: String, words: Boolean = false) = CaptionSearch.matches(listOf(a.copy(text = text)), q, false, words).size
        assertEquals(0, n("Bra \uD83D\uDC4D\uD83C\uDFFD", "\uD83D\uDC4D"))
        assertEquals(1, n("Bra \uD83D\uDC4D!", "\uD83D\uDC4D"))
        assertEquals(1, n("\uD83D\uDC4D\uD83C\uDFFD Hej", "hej", words = true))
        assertEquals("the accent stays with its letter", 0, n("cafe\u0301", "cafe"))
        assertEquals("the word goes on after the accent", 0, n("cafe\u0301er", "cafe\u0301", words = true))
    }

    @Test fun replacingKeepsTheRestAndNeverEmptiesACaption() {
        val lines = listOf(a, b, c)
        val ms = CaptionSearch.matches(lines, "kalle", false, true)
        val p = CaptionSearch.plan(lines, ms, "\$1 Bo")
        assertEquals(listOf("Hej \$1 Bo, \$1 Bo!", "Kallelse till\n\$1 Bo", "\$1 Bo"), p.edits.map { it.after })
        assertEquals(4, p.count)
        // nothing left of the third: it stays
        val none = CaptionSearch.plan(lines, ms, "")
        assertEquals(listOf(1L, 2L), none.edits.map { it.id })
        assertEquals(1, none.blank)
        // what already reads so is no change
        assertEquals(listOf(CaptionTextEdit(1, a.text, "Hej Kalle, Kalle!")), CaptionSearch.plan(lines, ms, "Kalle").edits)
    }

    @Test fun aTextChangedSinceTheSearchStopsTheReplacement() {
        val edits = listOf(CaptionTextEdit(1, "a", "b"), CaptionTextEdit(2, "a", "b"))
        assertTrue(CaptionSearch.current(edits, mapOf(1L to "a", 2L to "a")))
        assertFalse(CaptionSearch.current(edits, mapOf(1L to "a", 2L to "typed")))
        assertFalse(CaptionSearch.current(edits, mapOf(1L to "a")))
        assertFalse(CaptionSearch.current(emptyList(), emptyMap()))
    }

    /** The word times follow the words: a replacement that only happens to give as many words as were heard moves none of the others. */
    @Test fun aReplacementLeavesTheOtherWordsTimes() {
        val heard = listOf("eh", "jag", "går", "hem").mapIndexed { i, w -> SpeechLine(i.toDouble(), i + 0.9, w) }
        val s = CaptionWords.spans("jag går hem nu", 0.0, 5.0, heard)
        assertEquals(2.0, s[1].first, 1e-6)
        assertEquals(3.0, s[2].first, 1e-6)
        // a word spelled otherwise keeps its time
        assertEquals(listOf(0.0, 1.0, 2.0, 3.0), CaptionWords.spans("eh jag gick hem", 0.0, 4.0, heard).map { it.first })
    }

    // ------------------------------------------------------------------ the panel and the editor

    /** Does to the captions what the engine does, and keeps what was asked for. */
    private class Backend(val st: EditorState, val fake: FakeProps) : PropsBackend by fake {
        val replaced = ArrayList<List<CaptionTextEdit>>()
        override fun replaceCaptionTexts(edits: List<CaptionTextEdit>, done: (Boolean) -> Unit) {
            replaced += edits
            st.captions = st.captions.map { c -> edits.firstOrNull { it.id == c.id }?.let { c.copy(text = it.after) } ?: c }
            done(true)
        }
        override fun setCaptionText(id: Long, text: String, session: Any?) {
            fake.setCaptionText(id, text, session)
            st.captions = st.captions.map { if (it.id == id) it.copy(text = text) else it }
        }
        override fun mergeCaptions(id: Long, next: Long) {
            fake.log += "merge $id $next"
            val m = captionMerged(st.captions.first { it.id == id }, st.captions.first { it.id == next })
            st.captions = st.captions.filter { it.id != next }.map { if (it.id == id) m else it }
        }
    }

    private fun backend(vararg tracks: CaptionTrackUi): Backend {
        val st = EditorState().apply { captions = all }
        return Backend(st, FakeProps().apply { this.tracks = tracks.toList() }).also { st.props = it }
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }

    private fun sheet(): Backend {
        val be = backend(CaptionTrackUi(10, "Tal", 3, true), CaptionTrackUi(11, "Dold", 1, false))
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { CaptionsSheet(be.st) {} } } }
        rule.waitForIdle()
        tap("capFind")
        rule.onNodeWithTag("capFind:query").performTextReplacement("kalle")
        rule.onNodeWithTag("capFind:with").performTextReplacement("Bo")
        rule.waitForIdle()
        return be
    }

    @Test fun replaceAllIsOneEditOnTheChosenTrackOnly() {
        val be = sheet()
        tap("capFind:words")
        rule.onNodeWithTag("capFind:words").assertIsSelected()
        tap("capFind:all")
        assertEquals("one edit", 1, be.replaced.size)
        assertEquals(listOf("Hej Bo, Bo!", "Kalle hidden", "Kallelse till\nBo", "Bo"), be.st.captions.map { it.text })
        assertEquals("the times stay", all.map { it.start to it.end }, be.st.captions.map { it.start to it.end })
        rule.onNodeWithTag("capFind:count").assertTextEquals(Str.t(R.string.capfind_none))
    }

    @Test fun allTracksAreSearchedOnlyWhenChosen() {
        val be = sheet()
        rule.onNodeWithTag("caption:row:4").assertDoesNotExist()
        tap("capFind:allTracks")
        rule.onNodeWithTag("caption:row:4").assertExists()
        tap("capFind:all")
        assertEquals(setOf(1L, 2L, 3L, 4L), be.replaced.single().map { it.id }.toSet())
    }

    @Test fun theStepsSelectTheCaptionAndReplaceGoesOnToTheNextMatch() {
        val be = sheet()
        fun count(n: Int, of: Int, at: Float) = rule.onNodeWithTag("capFind:count").assertTextEquals(Str.t(R.string.capfind_of, n, of, formatTc(at)))
        count(1, 5, 1f)
        tap("capFind:next")
        count(2, 5, 1f)
        tap("capFind:next")
        count(3, 5, 2.5f)
        assertEquals(2L, be.st.selectedCaption)
        assertEquals(2.5f, be.st.playhead, 0.001f)
        assertFalse("the sheet stays", be.st.editingCaption)
        // only this one: "Kallelse" becomes "Bolse", then the same caption's second match is the current one
        tap("capFind:one")
        assertEquals("Bolse till\nKalle", be.st.captions.first { it.id == 2L }.text)
        assertEquals("Hej Kalle, kalle!", be.st.captions.first { it.id == 1L }.text)
        count(3, 4, 2.5f)
        // from the first back to the last
        tap("capFind:prev"); tap("capFind:prev"); tap("capFind:prev")
        count(4, 4, 5f)
    }

    @Test fun nothingIsReplacedThatWouldEmptyACaption() {
        val be = sheet()
        rule.onNodeWithTag("capFind:with").performTextReplacement("")
        rule.waitForIdle()
        rule.onNodeWithTag("capFind:one").assertIsEnabled()
        tap("capFind:prev")
        // the last caption is that word only
        rule.onNodeWithTag("capFind:one").assertIsNotEnabled()
        rule.onNodeWithTag("capFind:blank").assertExists()
        tap("capFind:all")
        assertEquals("Kalle", be.st.captions.first { it.id == 3L }.text)
    }

    /** What is typed goes into the joined caption: saved before the merge, and not once more over it afterwards. */
    @Test fun mergingSavesWhatIsTypedFirst() {
        val be = backend(CaptionTrackUi(10, "Tal", 3, true))
        be.st.selectedCaption = 1L; be.st.editingCaption = true
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { CaptionInspector(be.st) } } }
        rule.waitForIdle()
        // (merged before the pause that saves is over)
        rule.onNodeWithTag("captionText").performTextReplacement("Hej Bo")
        rule.onNodeWithTag("captionDone").performClick()
        rule.onNodeWithTag("captionWriteMore").performClick()
        rule.waitForIdle()
        tap("captionMerge")
        rule.mainClock.advanceTimeBy(1500)
        rule.waitForIdle()
        assertEquals(listOf("captiontext 1 Hej Bo", "merge 1 2"), be.fake.log.filter { it.startsWith("captiontext") || it.startsWith("merge") })
        val m = be.st.captions.first { it.id == 1L }
        assertEquals("Hej Bo\nKallelse till\nKalle", m.text)
        assertEquals(1f to 4f, m.start to m.end)
        rule.onNodeWithTag("captionText").assertTextEquals("Hej Bo\nKallelse till\nKalle")
        rule.onNodeWithTag("captionText").performClick()
        rule.runOnUiThread { be.st.keyboard(true) }
        rule.onNodeWithTag("captionText").performTextReplacement("Tillfälligt")
        rule.mainClock.advanceTimeBy(1000)
        rule.onNodeWithTag("captionCancel").performClick()
        assertEquals(m.text, be.st.captions.first { it.id == 1L }.text)
    }

    @Test fun theLastCaptionHasNoneToMergeWith() {
        val be = backend(CaptionTrackUi(10, "Tal", 3, true))
        be.st.selectedCaption = 3L; be.st.editingCaption = true
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { CaptionInspector(be.st) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("captionWriteMore").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("captionMerge").assertIsNotEnabled()
        rule.onNodeWithTag("captionMergeInfo", useUnmergedTree = true).assertTextEquals(Str.t(R.string.capmerge_none))
    }
}
