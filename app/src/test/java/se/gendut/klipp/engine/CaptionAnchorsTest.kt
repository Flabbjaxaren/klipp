package se.gendut.klipp.engine

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Captions step 5 (word times): condensed text is anchored only where its words are really heard. */
class CaptionAnchorsTest {
    /** Log-probabilities that spell each word from its frame on, one letter a frame; blank elsewhere. */
    private fun sound(frames: Int, vararg said: Pair<Int, String>): Array<FloatArray> {
        val marks = HashMap<Int, Int>()
        for ((at, word) in said) Ctc.tokens(word).forEachIndexed { i, t -> marks[at + i] = t }
        return Array(frames) { f -> FloatArray(WordAligner.VOCAB.size) { v -> if (v == (marks[f] ?: WordAligner.BLANK)) 0f else -10f } }
    }

    private fun place(lp: Array<FloatArray>, words: List<SpeechLine>) = runBlocking { CaptionAnchors.place(lp, words) { it } }

    private fun inOrder(words: List<SpeechLine>) {
        for (w in words) assertTrue("$w", w.end > w.start)
        for ((a, b) in words.zipWithNext()) assertTrue("$a before $b", b.start >= a.end - 1e-9)
    }

    @Test fun aHeardWordScoresHighAndAnUnheardOneLow() {
        val fit = Ctc.fit(sound(60, 10 to "jag"), 0, 60, listOf("jag", "inte"))!!
        assertTrue(fit[0]!!.score > CaptionAnchors.MIN_SCORE)
        assertTrue(fit[1]!!.score < CaptionAnchors.MIN_SCORE)
    }

    @Test fun wordsThatAreHeardGetTheirSoundsTimes() {
        val r = place(sound(110, 20 to "jag", 40 to "heter"), listOf(SpeechLine(0.3, 0.6, "Jag"), SpeechLine(0.6, 1.1, "heter.")))
        assertEquals(0.40, r.words[0].start, 1e-6); assertEquals(0.46, r.words[0].end, 1e-6)
        assertEquals(0.80, r.words[1].start, 1e-6); assertEquals(0.90, r.words[1].end, 1e-6)
        assertEquals(listOf("Jag", "heter."), r.words.map { it.text })
        assertTrue(r.uncertain.isEmpty())
    }

    @Test fun aRewordedWordIsPlacedBetweenItsHeardNeighbours() {
        val words = listOf(SpeechLine(0.3, 0.6, "jag"), SpeechLine(0.6, 1.3, "inte"), SpeechLine(1.4, 1.7, "heter"))
        val r = place(sound(110, 10 to "jag", 75 to "heter"), words)
        inOrder(r.words)
        assertTrue(r.words[1].start >= 0.26 - 1e-9 && r.words[1].end <= 1.5 + 1e-9)
        assertEquals("told to be uncertain", 1, r.uncertain.size)
        assertTrue(r.uncertain[0] in r.words[1].start..r.words[1].end)
    }

    @Test fun textThatIsNotHeardKeepsItsOwnTimes() {
        val words = listOf(SpeechLine(0.3, 0.6, "helt"), SpeechLine(0.6, 1.0, "omskrivet"))
        val r = place(sound(80), words)
        assertEquals(words, r.words)
        assertEquals(2, r.uncertain.size)
    }

    @Test fun aWordIsNeverTakenFromTheNextPhrase() {
        val words = listOf(SpeechLine(0.5, 0.8, "nej"), SpeechLine(2.0, 2.3, "nej"))
        val r = place(sound(150, 105 to "nej"), words)
        assertEquals(words[0], r.words[0])
        assertEquals(2.1, r.words[1].start, 1e-6)
        assertEquals(1, r.uncertain.size)
    }

    @Test fun aSingleLetterIsNoAnchor() {
        val r = place(sound(60, 20 to "å"), listOf(SpeechLine(0.3, 0.5, "å")))
        assertEquals(listOf(SpeechLine(0.3, 0.5, "å")), r.words)
        assertEquals(1, r.uncertain.size)
    }

    @Test fun anchorsOutOfOrderGiveTheOriginalTimes() {
        val words = listOf(SpeechLine(0.0, 0.4, "ett"), SpeechLine(0.4, 0.8, "två"))
        assertNull(CaptionAnchors.warp(words, listOf(0.6 to 0.8, 0.1 to 0.3), 0.0, 1.0))
        assertNull(CaptionAnchors.warp(words, listOf(null, null), 0.0, 1.0))
        assertNotNull(CaptionAnchors.warp(words, listOf(0.1 to 0.3, 0.6 to 0.8), 0.0, 1.0))
    }

    @Test fun overlappingWhisperTokensDoNotInvalidateSeparateAcousticAnchors() {
        val words = listOf(SpeechLine(0.3, 0.65, "jag"), SpeechLine(0.6, 1.1, "heter"))
        val r = place(sound(110, 20 to "jag", 40 to "heter"), words)
        assertTrue(r.uncertain.isEmpty())
        assertEquals(0.40, r.words.first().start, 1e-6)
        assertEquals(0.80, r.words.last().start, 1e-6)
        inOrder(r.words)
    }

    @Test fun expandedEdgesDoNotRejectAWholeSentence() {
        val words = listOf(SpeechLine(0.3, 0.6, "jag"), SpeechLine(0.6, 1.1, "heter"))
        val r = runBlocking {
            CaptionAnchors.place(sound(110, 20 to "jag", 40 to "heter"), words) { listOf(0.35 to 0.74, 0.52 to 0.95) }
        }
        inOrder(r.words)
        assertTrue(r.uncertain.isEmpty())
        assertEquals(0.63, r.words.first().end, 1e-6)
        assertEquals(0.63, r.words.last().start, 1e-6)
    }

    @Test fun expansionsOnlyShareTheGapAndOnlyWhereTheyCollide() {
        val raw = listOf(0.1 to 0.25, 0.25 to 0.5, 0.75 to 1.0, 1.2 to 1.4)
        val moved = listOf(0.0 to 0.3, 0.2 to 0.7, 0.6 to 1.05, 1.15 to 1.45)
        assertEquals(listOf(0.0 to 0.25, 0.25 to 0.625, 0.625 to 1.05, moved.last()), CaptionAnchors.separate(raw, moved))
        assertNull(CaptionAnchors.separate(moved, moved))
    }

    @Test fun noRoomBetweenTwoAnchorsGivesTheOriginalTimes() {
        val words = listOf(SpeechLine(0.0, 0.4, "ett"), SpeechLine(0.4, 0.6, "och"), SpeechLine(0.6, 1.0, "två"))
        assertNull(CaptionAnchors.warp(words, listOf(0.0 to 0.5, null, 0.5 to 1.0), 0.0, 1.0))
    }

    @Test fun segmentsAreShortAndCoverEveryWordOnce() {
        val words = List(100) { SpeechLine(it * 0.5, it * 0.5 + 0.5, "ord") } + SpeechLine(60.0, 60.4, "slut")
        val s = CaptionAnchors.segments(words)
        assertEquals(words.indices.toList(), s.flatMap { it.toList() })
        for (r in s) assertTrue(words[r.last].end - words[r.first].start <= CaptionAnchors.MAX_SECONDS + 1e-9)
        assertEquals(100..100, s.last())
        assertTrue(CaptionAnchors.segments(emptyList()).isEmpty())
    }

    @Test fun emptyOrVeryShortSoundIsNoError() {
        assertTrue(place(emptyArray(), emptyList()).words.isEmpty())
        val words = listOf(SpeechLine(0.0, 0.5, "hej"), SpeechLine(0.5, 0.5, "där"))
        assertEquals(words, place(sound(2), words).words)
    }
}
