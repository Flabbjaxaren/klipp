package se.gendut.klipp

import se.gendut.klipp.engine.ProjectController.TxSource
import se.gendut.klipp.engine.ProjectController.TxText
import se.gendut.klipp.engine.ProjectController.TxWord

/**
 * The transcript view's text from the sequence's words (A15-F27). The engine lists every source's words – where clips on
 * several audio tracks play at once (music with sung words, two speakers, a camera file's two microphones) each keeps its
 * words, each word with the clip and track it is heard in. Which sources are shown is the view's choice ([hidden]: audio
 * track ids left out), not the project's: the words stay stored, and a cut still says what it takes of a hidden track.
 *
 * - The same word heard through two clips at once (one clip copied to two tracks, two microphones – streams of one file
 *   – that heard the same words at the same times, or a file's streams reading the one transcript of a project made
 *   before sounds were told apart) is shown once, at its first track. That is a visual de-duplication only: both words
 *   keep their identity in [TxText.all] and in the engine; leaving the first track out shows the other's; a cut names
 *   both ([transcriptCut]: the other with the words that go, or that stay); ducking hears each source on its own
 *   (SpeechDuck.duckWords). Tests: TwoMicrophonesTest, TranscriptSourcesTest.theSameWordHeardThroughTwoClipsIsShownOnce.
 * - Each source's words read as its own paragraphs (split at a pause of [gap] s), never interleaved with another
 *   speaker's words; the paragraphs are ordered by their first word's time, then track.
 * - [TxText.words] is that reading order (the selection's indices), [TxText.all] every word of every source (what a cut
 *   can take), [TxText.sources] the tracks that have words, shown or not.
 */
fun transcriptLayout(all: List<TxWord>, hidden: Set<Long> = emptySet(), gap: Double = 1.5): TxText {
    val sources = all.groupBy { it.trackId }.map { (id, ws) -> TxSource(id, ws.first().track, ws.size, id !in hidden) }.sortedBy { it.track }
    // (shown once – not lost: see above)
    val seen = HashSet<se.gendut.klipp.engine.ProjectController.TwinKey>()
    val shown = all.filter { it.trackId !in hidden && seen.add(it.twinKey) }
    val paragraphs = ArrayList<List<TxWord>>()
    for ((_, ws) in shown.groupBy { it.source }) {
        var cur = ArrayList<TxWord>()
        for (w in ws) {
            if (cur.isNotEmpty() && w.start - cur.last().end >= gap) { paragraphs += cur; cur = ArrayList() }
            cur += w
        }
        if (cur.isNotEmpty()) paragraphs += cur
    }
    paragraphs.sortWith(compareBy({ it.first().start }, { it.first().track }))
    val words = paragraphs.flatten()
    var k = 0
    val ranges = paragraphs.map { p -> (k until k + p.size).also { k += p.size } }
    return TxText(words, ranges, all, sources)
}
