package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectController.TxWord
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.SpeechDuck

/**
 * A15-F27 review, the user's point 4: two microphones that heard the same words at the same times – streams 1 and 2 of
 * one camera file on A2 and A3 (its first stream on A1), each with its own transcript, word for word alike. The view shows
 * each such word once; that is only a visual de-duplication: both microphones' words stay in the engine's list with their
 * own identity, each can be shown on its own, a cut and its summary name both, and ducking hears each microphone on its own.
 *
 * The words, states and cuts are the engine's: the bridge test f27_text_cuts_as_the_summary_says_them makes the cases
 * "two microphones, the same words" and "two microphones, the second one's track locked" and keeps them in
 * f27_text_cuts.json (see TranscriptCutEngineTest).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TwoMicrophonesTest {
    private val cases = JSONObject(javaClass.classLoader!!.getResource("f27_text_cuts.json")!!.readText()).getJSONArray("cases")
        .let { a -> (0 until a.length()).map { a.getJSONObject(it) }.associateBy { it.getString("name") } }
    private val both = cases.getValue("two microphones, the same words")
    private val secondLocked = cases.getValue("two microphones, the second one's track locked")

    private fun words(c: JSONObject, k: String = "words") = c.getJSONArray(k).let { a -> (0 until a.length()).map { TxWord.of(a.getJSONObject(it), it) } }
    private fun seq(c: JSONObject, k: String = "before") = Snapshot.parse(c.getJSONObject(k)).sequence!!

    /** The summary the view shows for the case's picked words, built as TranscriptCutEngineTest builds it; and the words the cut listed. */
    private fun summary(c: JSONObject): Pair<TranscriptCut, Set<Pair<Long, Int>>> {
        val before = Snapshot.parse(c.getJSONObject("before"))
        val q = before.sequence!!
        val rows = trackRows(q.video.size, q.audio.size, q.video.map { it.id }, q.audio.map { it.id })
        val clips = q.video.flatMapIndexed { k, t -> t.clips.map { Clip(it.id, it.name, ClipKind.VIDEO, rows.videoRow(k), it.start.toFloat(), it.duration.toFloat(), it.sourceIn.toFloat(), it.duration.toFloat(), 0, it.item) } } +
            q.audio.flatMapIndexed { k, t -> t.clips.map { Clip(it.id, it.name, ClipKind.AUDIO, rows.audioRow(k), it.start.toFloat(), it.duration.toFloat(), it.sourceIn.toFloat(), it.duration.toFloat(), 0, it.item) } }
        val states = rows.map { r -> (if (r.kind == TrackKind.VIDEO) q.video else q.audio).first { it.id == r.id }.let { TrackState(it.locked, it.enabled, it.muted, it.solo, it.syncLock) } }
        val w = words(c)
        val picked = c.getJSONArray("picked").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { p -> w.first { it.clip == p.getLong("clip") && it.index == p.getInt("index") } } }
        val cut = transcriptCut(picked, w, (1.0 / before.fps).toFloat(), clips, states, -1, -1, emptyList(), rows, q.targeted)
        val listed = c.getJSONObject("result").getJSONArray("words").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { it.getLong("clip") to it.getInt("index") } }.toSet()
        return cut to listed
    }

    /** (a) Both microphones' words are in the engine's list, each with its own clip, track and stream: two identities, two sources, one word to read. */
    @Test fun bothMicrophonesWordsAreKeptEachWithItsOwnIdentity() {
        val w = words(both)
        assertEquals(6, w.size)
        for (text in listOf("Hello", "again", "friend.")) {
            val same = w.filter { it.text == text }
            assertEquals(text, listOf(1 to 1, 2 to 2), same.map { it.track to it.stream })
            assertEquals(text, 2, same.map { it.key }.toSet().size)
            assertEquals(text, 2, same.map { it.source }.toSet().size)
            // (alike in item, index, times and text: the view reads them as one word)
            assertEquals(text, 1, same.map { it.twinKey }.toSet().size)
        }
    }

    /** (b) The view shows each word once (the first track's) – the chips list both microphones' tracks with all their words, and either can be shown on its own. */
    @Test fun theViewShowsEachWordOnceAndEitherMicrophoneOnItsOwn() {
        val w = words(both)
        val q = seq(both)
        val (a2, a3) = q.audio[1].id to q.audio[2].id
        val t = transcriptLayout(w)
        assertEquals(listOf("Hello", "again", "friend."), t.words.map { it.text })
        assertTrue(t.words.all { it.trackId == a2 })
        assertEquals("no word is lost: every identity is still there", w, t.all)
        assertEquals(listOf(a2 to 3, a3 to 3), t.sources.map { it.trackId to it.words })
        // A2 left out: A3's words are shown – the same text, A3's identities
        val second = transcriptLayout(w, hidden = setOf(a2))
        assertEquals(listOf("Hello", "again", "friend."), second.words.map { it.text })
        assertEquals(w.filter { it.trackId == a3 }.map { it.key }, second.words.map { it.key })
        // A3 left out: A2's
        val first = transcriptLayout(w, hidden = setOf(a3))
        assertEquals(w.filter { it.trackId == a2 }.map { it.key }, first.words.map { it.key })
    }

    /**
     * (c, d) The shown word picked (A2's "Hello"): by the rule its range is cut on every track that is cut – A2 and A3 – so
     * both microphones' "Hello" go, and the cut lists exactly those two. The summary names both words and both tracks: the
     * picked one, and A3's as a word that goes too (before the review the twin was left out of what the summary named).
     */
    @Test fun aCutOfTheShownWordNamesBothMicrophonesWords() {
        val (cut, listed) = summary(both)
        val hello = words(both).filter { it.text == "Hello" }
        assertEquals(hello.map { it.key }.toSet(), listed)
        assertEquals(listed, cut.gone.toSet())
        assertTrue(cut.tracks.containsAll(listOf("A2", "A3")))
        assertEquals(listOf(CutWord("Hello", "A3")), cut.otherWords)
        assertEquals(listOf("A3"), cut.otherTracks)
        assertEquals(emptyList<CutWord>(), cut.keptWords)
        // and afterwards neither microphone has it
        assertTrue(words(both, "wordsAfter").none { it.text == "Hello" })
    }

    /**
     * (c, d) The second microphone's track locked: only A2's "Hello" goes; A3's stays and is still heard – the summary says
     * so (before the review it said nothing of it, and the word the view shows came back from A3 after the delete).
     */
    @Test fun theSecondMicrophoneLockedKeepsItsWordAndTheSummarySaysSo() {
        val (cut, listed) = summary(secondLocked)
        val hello = words(secondLocked).filter { it.text == "Hello" }
        assertEquals(setOf(hello[0].key), listed)
        assertEquals(listed, cut.gone.toSet())
        assertEquals(emptyList<CutWord>(), cut.otherWords)
        assertEquals(listOf(CutWord("Hello", "A3")), cut.keptWords)
        assertEquals(listOf("A3"), cut.untouched)
        val after = transcriptLayout(words(secondLocked, "wordsAfter"))
        assertEquals(hello[1].key, after.words.first { it.text == "Hello" }.key)
    }

    /** (e) Ducking hears each microphone on its own: both count; one muted (or the other soloed) leaves the other's words; both muted, none. */
    @Test fun duckingHearsEachMicrophoneOnItsOwn() {
        val w = words(both)
        val q = seq(both)
        val heard = w.map { SpeechDuck.HeardWord(it.start, it.end, it.track, it.clip, it.reversed) }
        fun ducked(muted: Set<Int> = emptySet(), solo: Set<Int> = emptySet()): List<Pair<Double, Double>> =
            SpeechDuck.duckWords(heard, SequenceSnap(q.width, q.height, q.duration, q.video, q.audio.mapIndexed { k, t -> t.copy(muted = k in muted, solo = k in solo) }), music = 0)
        fun on(track: Int) = w.filter { it.track == track }.map { it.start to it.end }
        val byTime = compareBy<Pair<Double, Double>>({ it.first }, { it.second })
        // both microphones' words, each once per microphone (the same times twice), never A1's (the music)
        assertEquals((on(1) + on(2)).sortedWith(byTime), ducked().sortedWith(byTime))
        assertEquals(3, on(1).size)
        // the first microphone muted: the second one's words still lower the music, over the same stretches
        assertEquals(on(2), ducked(muted = setOf(1)))
        assertEquals(on(1), ducked(muted = setOf(2)))
        assertEquals(SpeechDuck.regions(ducked()), SpeechDuck.regions(ducked(muted = setOf(1))))
        // the second microphone soloed (with the music): only its words
        assertEquals(on(2), ducked(solo = setOf(0, 2)))
        // both muted: nothing to duck for
        assertEquals(emptyList<Pair<Double, Double>>(), ducked(muted = setOf(1, 2)))
    }
}
