package se.gendut.klipp.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SpeechRetryTest {
    private val rate = SpeechAudio.RATE

    /** Each sample holds its own index, so the fake engine can tell which piece it was given. */
    private fun pcm(seconds: Double) = FloatArray((seconds * rate).toInt()) { it.toFloat() }

    private fun probs(seconds: Double, vararg speech: Pair<Double, Double>): FloatArray {
        val n = ((seconds * rate).toInt() + SpeechRetry.FRAME - 1) / SpeechRetry.FRAME
        return FloatArray(n) { i ->
            val t = (i + 0.5) * SpeechRetry.FRAME / rate
            if (speech.any { t >= it.first && t < it.second }) 0.4f else 0.05f
        }
    }

    private fun word(start: Double, end: Double, text: String, p: Double = 0.9) = SpeechRetry.Heard(start, end, text, p)

    /** [answer] gives words in the whole audio's time. */
    private inner class Fake(val probs: FloatArray?, val answer: suspend (Int) -> List<SpeechRetry.Heard>?) : SpeechRetry.Engine {
        val pieces = ArrayList<Double>()
        override suspend fun speechProbs(pcm: FloatArray) = probs
        override suspend fun listen(pcm: FloatArray): List<SpeechRetry.Heard>? {
            pieces += pcm.size.toDouble() / rate
            val at = pcm[0].toDouble() / rate
            return answer(pieces.size)?.map { it.copy(start = it.start - at, end = it.end - at) }
        }
    }

    private val first = listOf(SpeechLine(0.5, 0.9, "Hej"), SpeechLine(6.0, 6.3, "då"))
    private val phrase = listOf(word(2.1, 2.4, "vi"), word(2.4, 2.8, "åker"), word(2.9, 3.3, "hem."))

    private fun run(heard: List<SpeechRetry.Heard>, words: List<SpeechLine> = first, speech: Pair<Double, Double> = 2.0 to 4.0) =
        runBlocking { SpeechRetry.improve(pcm(8.0), words, Fake(probs(8.0, speech)) { heard }) }

    private fun texts(words: List<SpeechLine>) = words.map { it.text }

    @Test fun addsAPhraseInAGapAndKeepsTheFirstWords() {
        val r = run(phrase)
        assertNull(r.failure)
        assertEquals(listOf("Hej", "vi", "åker", "hem.", "då"), texts(r.words))
        assertSame(first[0], r.words.first())
        assertSame(first[1], r.words.last())
        assertEquals(2.1, r.added.first().start, 1e-3)
        assertEquals(3.3, r.added.last().end, 1e-3)
    }

    @Test fun addsBeforeTheFirstWordAndWithoutAnyWords() {
        assertEquals(listOf("vi", "åker", "hem.", "då"), texts(run(phrase, listOf(first[1])).words))
        assertEquals(listOf("vi", "åker", "hem."), texts(run(phrase, emptyList()).words))
    }

    @Test fun listensOnlyWhereSpeechHasNoWords() = runBlocking {
        val quiet = Fake(probs(8.0)) { phrase }
        assertEquals(first, SpeechRetry.improve(pcm(8.0), first, quiet).words)
        assertTrue(quiet.pieces.isEmpty())
        val spoken = Fake(probs(8.0, 0.5 to 0.95, 6.0 to 6.35)) { phrase }
        SpeechRetry.improve(pcm(8.0), first, spoken)
        assertTrue(spoken.pieces.isEmpty())
    }

    @Test fun rejectsUnsafeWords() {
        val unsafe = mapOf(
            "isolated" to listOf(word(2.1, 2.5, "Ja.")),
            "unlikely" to phrase.map { it.copy(p = 0.4) },
            "one very unlikely word" to phrase.mapIndexed { i, w -> if (i == 1) w.copy(p = 0.1) else w },
            "subtitle credit" to listOf(word(2.1, 2.6, "Undertexter"), word(2.6, 2.9, "från"), word(2.9, 3.5, "Amara.org")),
            "thanks" to listOf(word(2.0, 2.2, "Tack"), word(2.2, 2.4, "för"), word(2.4, 2.6, "att"), word(2.6, 2.8, "ni"), word(2.8, 3.4, "tittade.")),
            "loop" to List(6) { word(2.1 + it * 0.25, 2.3 + it * 0.25, if (it % 2 == 0) "det" else "är") },
            "too fast" to listOf("en", "två", "tre", "fyra", "fem").mapIndexed { i, t -> word(2.1 + i * 0.06, 2.16 + i * 0.06, t) },
        )
        for ((why, heard) in unsafe) {
            val r = run(heard)
            assertNull(why, r.failure)
            assertEquals(why, first, r.words)
        }
    }

    @Test fun rejectsWordsWhereThereIsNoSpeech() = runBlocking {
        val e = Fake(probs(8.0, 2.0 to 2.6, 4.0 to 4.6)) { listOf(word(3.0, 3.3, "vi"), word(3.3, 3.6, "åker")) }
        assertEquals(first, SpeechRetry.improve(pcm(8.0), first, e).words)
        assertEquals(1, e.pieces.size)
    }

    @Test fun leavesOutRepeatedNeighboursAndCollisions() {
        val again = run(listOf(word(1.15, 1.35, "hej"), word(1.4, 1.7, "vi"), word(1.7, 2.1, "åker")), speech = 1.0 to 3.0)
        assertEquals(listOf("Hej", "vi", "åker", "då"), texts(again.words))
        val next = listOf(first[0], SpeechLine(4.1, 4.5, "nu"))
        val hit = run(listOf(word(2.1, 2.5, "alla"), word(2.5, 3.0, "bilar"), word(3.9, 4.25, "kör")), next)
        assertEquals(next, hit.words)
        assertTrue(hit.words.zipWithNext().all { (a, b) -> a.end <= b.start })
    }

    @Test fun neverBridgeAMissingNegativeOrInsertOverlappingWords() {
        val sentence = listOf(word(2.1, 2.4, "jag"), word(2.4, 2.7, "vill"),
            word(2.7, 2.7, "inte"), word(2.7, 3.2, "gå"))
        assertEquals(first, run(sentence).words)
        assertEquals(first, run(listOf(word(2.1, 2.6, "vi"), word(2.4, 2.8, "går"))).words)
        assertEquals(first, run(listOf(word(2.1, 2.6, "ja"), word(2.6, 2.9, "ja."))).words)
    }

    @Test fun listensToAFewShortPiecesOnly() = runBlocking {
        val many = Fake(probs(300.0, *Array(14) { (5.0 + it * 20) to (6.0 + it * 20) })) { emptyList() }
        SpeechRetry.improve(pcm(300.0), emptyList(), many)
        assertEquals(SpeechRetry.MAX_WINDOWS, many.pieces.size)
        val long = Fake(probs(60.0, 1.0 to 50.0)) { emptyList() }
        SpeechRetry.improve(pcm(60.0), emptyList(), long)
        assertEquals(SpeechRetry.MAX_WINDOWS, long.pieces.size)
        assertTrue(long.pieces.all { it <= SpeechRetry.MAX_WINDOW + 2 * SpeechRetry.MARGIN + 0.01 })
    }

    @Test fun regionsDropBlipsAndBridgeShortSilences() {
        fun p(s: String) = FloatArray(s.length) { if (s[it] == '#') 0.33f else 0.3f }
        assertTrue(SpeechRetry.regions(p("..###...")).isEmpty())
        assertEquals(1, SpeechRetry.regions(p(".####..####.")).size)
        assertEquals(2, SpeechRetry.regions(p(".####......####.")).size)
    }

    @Test fun anyFailureGivesTheFirstResult() = runBlocking {
        val speech = probs(8.0, 2.0 to 4.0)
        val engines = listOf(
            Fake(null) { phrase },
            Fake(FloatArray(3)) { phrase },
            Fake(speech) { null },
            Fake(speech) { throw IllegalStateException("broken") },
        )
        for (e in engines) {
            val r = SpeechRetry.improve(pcm(8.0), first, e)
            assertSame(first, r.words)
            assertTrue(r.added.isEmpty())
            assertNotNull(r.failure)
        }
        // also when an earlier piece had already given words
        val second = Fake(probs(20.0, 2.0 to 4.0, 12.0 to 14.0)) { if (it == 1) phrase else null }
        val r = SpeechRetry.improve(pcm(20.0), first, second)
        assertEquals(2, second.pieces.size)
        assertSame(first, r.words)
        assertTrue(r.added.isEmpty())
    }

    @Test fun cancellationIsNotAFallback() {
        val speech = probs(8.0, 2.0 to 4.0)
        try {
            runBlocking { SpeechRetry.improve(pcm(8.0), first, Fake(speech) { throw CancellationException("off") }) }
            fail("cancellation was swallowed")
        } catch (_: CancellationException) {
        }
        // called off during the native call, which then fails
        var finished = false
        runBlocking {
            launch {
                SpeechRetry.improve(pcm(8.0), first, Fake(speech) { currentCoroutineContext().cancel(); null })
                finished = true
            }.join()
        }
        assertFalse(finished)
    }

    private fun said(
        heard: List<SpeechRetry.Heard>,
        words: List<SpeechLine> = emptyList(),
        regions: List<SpeechRetry.Span> = listOf(SpeechRetry.Span(0.0, 30.0)),
        slice: SpeechRetry.Span = SpeechRetry.Span(0.0, 30.0),
    ) = SpeechRetry.accept(heard, words, regions, slice, 30.0).map { p -> p.map { it.text } }

    private fun pair(start: Double, end: Double) =
        listOf(word(start, start + 0.35, "vi"), word(end - 0.35, end, "går"))

    private val ok = listOf(listOf("vi", "går"))
    private val none = emptyList<List<String>>()

    @Test fun acceptHandlesFileAndSliceEdges() {
        assertEquals(ok, said(pair(0.0, 0.8)))
        assertEquals(ok, said(pair(29.2, 30.0)))
        val slice = SpeechRetry.Span(2.0, 8.0)
        assertEquals(none, said(pair(2.01, 2.81), slice = slice))
        assertEquals(ok, said(pair(2.03, 2.83), slice = slice))
        assertEquals(none, said(pair(7.19, 7.99), slice = slice))
        assertEquals(ok, said(pair(7.17, 7.97), slice = slice))
    }

    @Test fun acceptNeverDropsOnlyTheNegative() {
        val h = listOf(word(2.0, 2.3, "jag"), word(2.3, 2.7, "vill"),
            word(2.7, 3.0, "inte"), word(3.0, 3.4, "gå"))
        assertEquals(listOf(h.map { it.text }), said(h))
        assertEquals(none, said(h.map { if (it.text == "inte") it.copy(p = 0.1) else it }))
        assertEquals(none, said(h, words = listOf(SpeechLine(2.72, 3.0, "öh"))))
    }

    @Test fun acceptRejectsTooFastText() {
        fun phrase(step: Double) = listOf("vi", "går", "hem", "nu").mapIndexed { i, t ->
            word(2.0 + i * step, 2.0 + (i + 1) * step, t)
        }
        assertEquals(none, said(phrase(0.1)))
        assertEquals(1, said(phrase(0.2)).size)
    }

    @Test fun acceptRequiresSupportForEveryWordAndTheWholePhrase() {
        val h = listOf(word(2.0, 3.0, "vi"), word(3.0, 4.0, "går"))
        fun span(a: Double, b: Double) = SpeechRetry.Span(a, b)
        assertEquals(none, said(h, regions = listOf(span(2.0, 2.8))))
        assertEquals(none, said(h, regions = listOf(span(2.2, 2.3), span(3.2, 3.3))))
        assertEquals(ok, said(h, regions = listOf(span(2.0, 2.6), span(3.0, 3.6))))
    }

    @Test fun acceptTrimsRepeatsOnBothSides() {
        val words = listOf(SpeechLine(1.0, 1.5, "Hej,"), SpeechLine(3.5, 4.0, "då."))
        val h = listOf(word(1.55, 1.9, "hej"), word(1.9, 2.5, "vi"),
            word(2.5, 3.1, "går"), word(3.15, 3.45, "då"))
        assertEquals(ok, said(h, words))
    }

    @Test fun acceptTreatsDistantRepeatsByDistance() {
        fun written(at: Double) =
            listOf(SpeechLine(at, at + 0.3, "Vi"), SpeechLine(at + 0.3, at + 0.6, "går."))
        assertEquals(none, said(pair(2.0, 2.8), written(7.0)))
        assertEquals(ok, said(pair(2.0, 2.8), written(20.0)))
        // Too far to be trimmed as an edge repeat.
        val h = listOf(word(2.0, 2.3, "hej")) + pair(2.3, 3.1)
        assertEquals(listOf(listOf("hej", "vi", "går")),
            said(h, listOf(SpeechLine(0.5, 1.0, "Hej"))))
    }

    @Test fun acceptKeepsGoodPhrasesAroundARejectedOne() {
        val bad = listOf(word(4.0, 4.4, "inte"), word(4.4, 4.8, "nu", p = 0.1))
        val last = listOf(word(7.0, 7.4, "kom"), word(7.4, 7.8, "hit"))
        assertEquals(ok + listOf(listOf("kom", "hit")), said(pair(1.0, 1.8) + bad + last))
    }
}

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [35])
class SpeechRetryJsonTest {
    @Test fun acceptKeepsPunctuationFromJson() {
        val heard = SpeechRetry.parse("""[
            {"text":"  "},
            {"text":",","t0":1900,"t1":1900,"p":100},
            {"text":" Vi","t0":2000,"t1":2400,"p":900},
            {"text":",","t0":2400,"t1":2400,"p":100},
            {"text":" går","t0":2500,"t1":2900,"p":900},
            {"text":".","t0":2900,"t1":4500,"p":0}
        ]""")
        val all = SpeechRetry.Span(0.0, 30.0)
        assertEquals(
            listOf(listOf(SpeechLine(2.0, 2.4, "Vi,"), SpeechLine(2.5, 2.9, "går."))),
            SpeechRetry.accept(heard, emptyList(), listOf(all), all, 30.0),
        )
    }
}
