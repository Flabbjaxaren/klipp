package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ProjectController.TxWord

/**
 * A15-F27: where clips on several audio tracks play at once, the transcript keeps every source's words (the engine let
 * the top track claim the time and dropped the others'). The view chooses which tracks it shows; a cut of picked words
 * says exactly which words of every source go with them – the same numbers as the bridge test
 * f27_a_text_cut_by_word_identity_removes_what_the_view_says, where the engine makes the cut.
 */
class TranscriptSourcesTest {
    // V3 V2 V1 A1 A2 A3 with the engine's track ids 11, 12, 13 for A1–A3
    private val tracks = trackRows(3, 3, listOf(1L, 2L, 3L), listOf(11L, 12L, 13L))
    private val a = mapOf(0 to 11L, 1 to 12L, 2 to 13L)

    private fun w(text: String, s: Double, e: Double, track: Int, clip: Long, index: Int, item: Long = clip, stream: Int = 0) =
        TxWord(0, text, s, e, clip = clip, index = index, item = item, track = track, trackId = a.getValue(track), stream = stream)

    // A1: music with sung words; A2 and A3: two speakers – "Hello" and "Goodbye" start together
    private val all = listOf(
        w("la", 1.0, 1.2, 0, 1, 0), w("Hello", 1.0, 1.4, 1, 2, 0), w("Goodbye", 1.0, 1.79, 2, 3, 0),
        w("there", 2.0, 2.4, 1, 2, 1), w("now", 2.6, 2.9, 2, 3, 1), w("friend.", 3.0, 3.5, 1, 2, 2),
        w("love", 6.0, 6.8, 0, 1, 1), w("pal.", 6.2, 6.6, 2, 3, 2),
    ).sortedWith(compareBy({ it.start }, { it.track }))
    private val clips = (0..2).map { k -> Clip(k + 1L, "c$k", ClipKind.AUDIO, tracks.audioRow(k), 0f, 10f, 0f, 10f, 0) }

    @Test fun everySourceKeepsItsWordsAsItsOwnParagraphs() {
        val t = transcriptLayout(all, gap = 1.5)
        assertEquals(8, t.words.size)
        // each source reads on its own, never interleaved with another's words; by first word, then track
        assertEquals(listOf(listOf("la"), listOf("Hello", "there", "friend."), listOf("Goodbye", "now"), listOf("love"), listOf("pal.")),
            t.paragraphs.map { r -> r.map { t.words[it].text } })
        assertEquals(listOf(11L, 12L, 13L), t.sources.map { it.trackId })
        assertTrue(t.sources.all { it.shown })
    }

    @Test fun aTrackLeftOutIsNotShownButItsWordsStay() {
        val t = transcriptLayout(all, hidden = setOf(11L))
        assertEquals(listOf("Hello", "there", "friend.", "Goodbye", "now", "pal."), t.words.map { it.text })
        assertEquals(8, t.all.size)
        assertEquals(listOf(false, true, true), t.sources.map { it.shown })
    }

    /**
     * One clip copied to two tracks, or a file's streams reading the one transcript of an older project: shown once – a
     * visual de-duplication. Both words stay in [ProjectController.TxText.all]; a cut of the shown one names the other
     * where it goes too (its own track), or where it stays.
     */
    @Test fun theSameWordHeardThroughTwoClipsIsShownOnce() {
        val twice = listOf(w("Hi", 1.0, 1.3, 0, 1, 0, item = 5), w("Hi", 1.0, 1.3, 1, 2, 0, item = 5), w("you", 1.4, 1.6, 0, 1, 1, item = 5), w("you", 1.4, 1.6, 1, 2, 1, item = 5))
        val t = transcriptLayout(twice)
        assertEquals(listOf("Hi", "you"), t.words.map { it.text })
        assertTrue(t.words.all { it.track == 0 })
        assertEquals(twice.size, t.all.size)
        // picking A1's: A2's copy goes too, on A2 – and the summary says so
        val cut = transcriptCut(t.words.take(1), t.all, 0.04f, clips, List(tracks.size) { TrackState() }, -1, -1, emptyList(), tracks)
        assertEquals(listOf(CutWord("Hi", "A2")), cut.otherWords)
        assertEquals(emptyList<CutWord>(), cut.keptWords)
        // A2 locked: its copy stays, still heard there
        val locked = List(tracks.size) { if (it == tracks.audioRow(1)) TrackState(locked = true) else TrackState() }
        val c2 = transcriptCut(t.words.take(1), t.all, 0.04f, clips, locked, -1, -1, emptyList(), tracks)
        assertEquals(emptyList<CutWord>(), c2.otherWords)
        assertEquals(listOf(CutWord("Hi", "A2")), c2.keptWords)
    }

    /** The view says what goes: the picked word's range (to whole frames), on the tracks cut – and the other speaker's word. */
    @Test fun aCutOfPickedWordsSaysEveryWordItTakes() {
        val states = List(tracks.size) { if (it == tracks.audioRow(0)) TrackState(locked = true) else TrackState() }
        val goodbye = all.first { it.text == "Goodbye" }
        val c = transcriptCut(listOf(goodbye), all, 0.04f, clips, states, -1, -1, emptyList(), tracks)
        assertEquals(1.0f, c.start, 1e-4f)
        assertEquals(1.8f, c.end, 1e-4f)
        assertEquals(listOf("A2", "A3"), c.tracks)
        assertEquals(listOf("A1"), c.untouched)
        // "Hello" (A2) has its middle in 1.0–1.8 s; "la" lies on the locked A1 and stays
        assertEquals(listOf(CutWord("Hello", "A2")), c.otherWords)
        // the shorter word that starts at the same time: its own range, and "Goodbye" (middle 1.395 s) goes with it
        val hello = all.first { it.text == "Hello" }
        val c2 = transcriptCut(listOf(hello), all, 0.04f, clips, states, -1, -1, emptyList(), tracks)
        assertEquals(1.4f, c2.end, 1e-4f)
        assertEquals(listOf(CutWord("Goodbye", "A3")), c2.otherWords)
        // a track left out of the view still says what it loses: A1 unlocked, its "la" goes too
        val c3 = transcriptCut(listOf(goodbye), all, 0.04f, clips, List(tracks.size) { TrackState() }, -1, -1, emptyList(), tracks)
        assertEquals(listOf(CutWord("la", "A1"), CutWord("Hello", "A2")), c3.otherWords)
    }

    /** The engine's targeted tracks decide with the sync locks, as its extract does (not only the two target rows). */
    @Test fun theEnginesTargetedTracksAreWhatIsCut() {
        val noSync = List(tracks.size) { TrackState(syncLock = false) }
        val goodbye = all.first { it.text == "Goodbye" }
        // only A3 targeted in the engine: A2 is left as it is, and its "Hello" stays
        val c = transcriptCut(listOf(goodbye), all, 0.04f, clips, noSync, -1, -1, emptyList(), tracks, targeted = setOf(13L))
        assertEquals(listOf("A3"), c.tracks)
        assertEquals(emptyList<CutWord>(), c.otherWords)
        assertEquals(listOf("A1", "A2"), c.untouched)
    }
}
