package se.gendut.klipp

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ProjectController.TxWord
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TICKS_PER_SECOND

/**
 * A15-F27 review: what the transcript view says a text cut does (TranscriptCut.kt) against the cut the engine made. The
 * cases come from the bridge test f27_text_cuts_as_the_summary_says_them (rust/src/transcript_tests.rs), which makes each
 * cut and keeps it in f27_text_cuts.json – the engine's state before (read here with the app's Snapshot.parse), every word
 * of transcript.inspect, the picked words, transcript.extract's own account and the state and words after – and fails when
 * the engine's cuts change from the file. Here the summary is built from the state before, as the view builds it, and
 * every part of it is held against what the cut did: the range, every word that went (by identity) and the other words it
 * names, the picked words that stayed, the tracks cut and left, and the captions that went, were shortened or stayed.
 *
 * Before the review the summary counted a caption wholly inside the range as one that keeps its text (the cut removes it),
 * left out the captions of a hidden caption track (the cut shortens them too) and a locked caption track's (left as they
 * are), and said nothing of picked words on a track that isn't cut (they stay; the button said they would be deleted).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TranscriptCutEngineTest {
    private val cases = JSONObject(javaClass.classLoader!!.getResource("f27_text_cuts.json")!!.readText()).getJSONArray("cases")

    private fun <T> JSONObject.list(k: String, f: (JSONObject, Int) -> T) = getJSONArray(k).let { a -> (0 until a.length()).map { f(a.getJSONObject(it), it) } }

    @Test fun theSummaryOfEveryCutIsWhatTheEngineDid() {
        assertTrue(cases.length() >= 5)
        val failures = ArrayList<String>()
        for (n in 0 until cases.length()) {
            val c = cases.getJSONObject(n)
            val case = c.getString("name")
            fun check(what: String, said: Any?, did: Any?) { if (said != did) failures += "$case – $what: the summary says $said, the cut did $did" }
            val before = Snapshot.parse(c.getJSONObject("before"))
            val q = before.sequence!!
            val qa = Snapshot.parse(c.getJSONObject("after")).sequence!!
            // the summary's inputs, as the view has them (ProjectController fills the editor's state from the snapshot)
            val rows = trackRows(q.video.size, q.audio.size, q.video.map { it.id }, q.audio.map { it.id })
            fun clipsOf(s: se.gendut.klipp.engine.SequenceSnap) =
                s.video.flatMapIndexed { k, t -> t.clips.map { Clip(it.id, it.name, ClipKind.VIDEO, rows.videoRow(k), it.start.toFloat(), it.duration.toFloat(), it.sourceIn.toFloat(), it.duration.toFloat(), 0, it.item) } } +
                    s.audio.flatMapIndexed { k, t -> t.clips.map { Clip(it.id, it.name, ClipKind.AUDIO, rows.audioRow(k), it.start.toFloat(), it.duration.toFloat(), it.sourceIn.toFloat(), it.duration.toFloat(), 0, it.item) } }
            val clips = clipsOf(q)
            val states = rows.map { r -> (if (r.kind == TrackKind.VIDEO) q.video else q.audio).first { it.id == r.id }.let { TrackState(it.locked, it.enabled, it.muted, it.solo, it.syncLock) } }
            val caps = (q.captions.map { UiCaption(it.id, it.start.toFloat(), it.end.toFloat(), it.text, it.track) } +
                q.hiddenCaptions.map { UiCaption(it.id, it.start.toFloat(), it.end.toFloat(), it.text, it.track, hidden = true) }).sortedBy { it.start }
            val words = c.list("words") { o, k -> TxWord.of(o, k) }
            val wordsAfter = c.list("wordsAfter") { o, k -> TxWord.of(o, k) }
            val picked = c.list("picked") { p, _ -> words.first { it.clip == p.getLong("clip") && it.index == p.getInt("index") } }
            val cut = transcriptCut(picked, words, (1.0 / before.fps).toFloat(), clips, states, -1, -1, caps, rows, q.targeted,
                q.captionTracks.filter { it.cutByExtract }.mapTo(HashSet()) { it.id })
            val result = c.getJSONObject("result")
            // the range
            check("start", Math.round(cut.start * before.fps), Math.round(result.getLong("start") / TICKS_PER_SECOND.toDouble() * before.fps))
            check("end", Math.round(cut.end * before.fps), Math.round(result.getLong("end") / TICKS_PER_SECOND.toDouble() * before.fps))
            // every word that goes, by identity (clip and index in the words before), as the cut lists them – and they are the
            // words missing after it (where each is heard, counted: the words after the cut are in the new piece of a split clip)
            val listed = result.list("words") { o, _ -> o.getLong("clip") to o.getInt("index") }.toSet()
            check("words that go", cut.gone.toSet(), listed)
            val heard = { w: TxWord -> listOf(w.track, w.item, w.stream, w.channels, w.index).toString() }
            val left = wordsAfter.map(heard).toMutableList()
            check("words missing after the cut", words.filter { it.key in listed }.map(heard).sorted(), words.map(heard).filter { !left.remove(it) }.sorted())
            // the other words it names: every word that goes and wasn't picked, each on its own track (the same word heard on
            // another track too – the view shows it once)
            val name = { w: TxWord -> rows.first { it.id == w.trackId }.name }
            val pickedKeys = picked.mapTo(HashSet()) { it.key }
            check("other words", cut.otherWords.sortedBy { it.toString() },
                words.filter { it.key in listed && it.key !in pickedKeys }.map { CutWord(it.text, name(it)) }.sortedBy { it.toString() })
            // the picked words that stay, and the same words heard on a track that isn't cut
            val twins = picked.mapTo(HashSet()) { it.twinKey }
            check("picked words that stay", cut.keptWords,
                (picked.filter { it.key !in listed } + words.filter { it.key !in pickedKeys && it.twinKey in twins && it.key !in listed }).map { CutWord(it.text, name(it)) })
            // the tracks: a track cut is one whose clips changed; the tracks left as they are kept theirs
            val after = clipsOf(qa)
            val changed = rows.indices.filter { r -> clips.filter { it.track == r }.map { Triple(it.id, it.start, it.length) } != after.filter { it.track == r }.map { Triple(it.id, it.start, it.length) } }
            check("tracks cut", cut.tracks, changed.filter { r -> clips.any { it.track == r } }.map { rows[it].name })
            check("tracks left", cut.untouched, rows.indices.filter { r -> clips.any { it.track == r } && r !in changed }.map { rows[it].name })
            // the captions in the range: gone, shortened (their text as it was), or where they were
            val capsAfter = (qa.captions + qa.hiddenCaptions).associateBy { it.id }
            val inRange = (q.captions + q.hiddenCaptions).filter { it.start < cut.end - 1e-4 && it.end > cut.start + 1e-4 }
            check("captions that go", cut.captionsGone, inRange.count { it.id !in capsAfter })
            check("captions shortened", cut.captions, inRange.count { x -> capsAfter[x.id]?.let { it.duration < x.duration - 1e-6 && it.text == x.text } == true })
            check("captions that stay", cut.captionsKept, inRange.count { x -> capsAfter[x.id]?.let { it.start == x.start && it.duration == x.duration } == true })
        }
        assertEquals(emptyList<String>(), failures)
    }
}
