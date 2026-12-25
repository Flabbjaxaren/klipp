package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/**
 * When the words of automatically made captions are spoken, kept per caption and beside the engine – never part of the
 * sequence transcript ([SequenceSnap.words]), which text-based editing cuts by. The times count from the caption's start,
 * so they follow a caption that is moved. They hold only for the caption they were made for: the same id, track, text and
 * length. Anything else (edited text, a trim, a split, an id the engine used again after an undo, an SRT, an older
 * project) has none here, and the marking falls back to the transcript as before. An undo that brings the caption back
 * as it was brings its times back too.
 *
 * Immutable: a snapshot keeps the one it was read with, and two snapshots compare it by reference.
 */
class CaptionWordTimes private constructor(private val entries: Map<Long, Entry>) {
    /** [at]: each word's start in ms from the caption's start, in order. */
    private class Entry(val track: Long, val duration: Double, val text: String, val at: IntArray)

    /** The words of [c] on the timeline, inside the caption; null when none are kept for it as it is now. */
    fun at(c: CaptionSnap): List<SpeechLine>? {
        val e = entries[c.id]?.takeIf { it.fits(c) } ?: return null
        val own = tokens(c.text)
        if (own.size != e.at.size) return null
        // (no length of their own: CaptionWords marks a word until the next one starts, and picks words by their middle –
        // held inside the caption, every one of them counts, also where the caption was shown a little after its first word)
        return own.mapIndexed { i, w -> (c.start + e.at[i] / 1000.0).coerceIn(c.start, c.end).let { SpeechLine(it, it, w) } }
    }

    private fun Entry.fits(c: CaptionSnap) = track == c.track && abs(duration - c.duration) <= SAME_LENGTH && text == c.text

    /**
     * These and the times for the new track [track]: its [captions] matched, in order, with the [words] they were made
     * from (timeline seconds). A caption whose text isn't a run of those words, word for word, gets none. One pass over
     * both lists. What was kept for a track with this id is of an import since undone, and goes.
     */
    fun withTrack(track: Long, captions: List<CaptionSnap>, words: List<SpeechLine>): CaptionWordTimes {
        val kept = LinkedHashMap<Long, Entry>()
        for ((id, e) in entries) if (e.track != track) kept[id] = e
        val said = ArrayList<SpeechLine>()
        var latest = 0.0
        for (w in words) {
            if (!w.start.isFinite() || !w.end.isFinite()) continue
            for (t in tokens(w.text)) {
                latest = maxOf(latest, w.start)
                said += w.copy(text = t, start = latest, end = maxOf(latest, w.end))
            }
        }
        var from = 0
        for (c in captions.filter { it.track == track }.sortedBy { it.start }) {
            val own = tokens(c.text)
            if (own.isEmpty()) continue
            // (words long past belong to a line that wasn't kept)
            while (from < said.size && said[from].end < c.start - LATE) from++
            var k = from
            while (k + own.size <= said.size && said[k].start <= c.end && !own.indices.all { said[k + it].text == own[it] }) k++
            if (k + own.size > said.size || said[k].start > c.end) continue
            val longest = Math.round(c.duration * 1000).toInt().coerceAtLeast(0)
            kept.remove(c.id)
            var previous = 0
            kept[c.id] = Entry(track, c.duration, c.text, IntArray(own.size) {
                previous = Math.round((said[k + it].start - c.start) * 1000).toInt().coerceIn(previous, longest)
                previous
            })
            from = k + own.size
        }
        return of(kept)
    }

    /** For the side file: the times that hold for [captions] as they are now; null when there are none. */
    fun toJson(captions: List<CaptionSnap>): JSONArray? {
        if (entries.isEmpty()) return null
        val a = JSONArray()
        for (c in captions) {
            val e = entries[c.id]?.takeIf { it.fits(c) } ?: continue
            a.put(JSONObject().put("caption", c.id).put("track", e.track).put("duration", e.duration).put("line", e.text).put("at", e.at.joinToString(",")))
        }
        return a.takeIf { it.length() > 0 }
    }

    companion object {
        /** The side file's key. An older app version ignores it (and its next save writes the file without it). */
        const val KEY = "captionWords"
        val EMPTY = CaptionWordTimes(emptyMap())

        /** The words kept at the most, all runs of a session together (about 20 hours of speech; the oldest go first). */
        internal const val MAX_WORDS = 200_000
        /** Lengths this close (s) are the same: far less than a frame. */
        private const val SAME_LENGTH = 1e-3
        /** How long after its words a caption can come (s): a crowded line waits for the one before it (SpeechText.tidy). */
        private const val LATE = 2.0

        private val space = Regex("\\s+")
        /** The words of a caption, as [CaptionWords] divides it. */
        private fun tokens(text: String) = text.trim().split(space).filter { it.isNotEmpty() }

        private fun of(entries: LinkedHashMap<Long, Entry>): CaptionWordTimes {
            var n = entries.values.sumOf { it.at.size }
            val oldest = entries.entries.iterator()
            while (n > MAX_WORDS && oldest.hasNext()) { n -= oldest.next().value.at.size; oldest.remove() }
            return if (entries.isEmpty()) EMPTY else CaptionWordTimes(entries)
        }

        /** What [toJson] wrote. A damaged entry is left out: its caption is marked as before. */
        fun fromJson(a: JSONArray?): CaptionWordTimes {
            if (a == null) return EMPTY
            val all = LinkedHashMap<Long, Entry>()
            for (i in 0 until a.length()) {
                val o = a.optJSONObject(i) ?: continue
                val id = o.optLong("caption", -1L).takeIf { it >= 0 } ?: continue
                val duration = o.optDouble("duration").takeIf { it.isFinite() } ?: continue
                val at = o.optString("at").split(',').map { it.toIntOrNull() ?: -1 }
                if (at.any { it < 0 } || at.zipWithNext().any { (x, y) -> y < x }) continue
                all[id] = Entry(o.optLong("track"), duration, o.optString("line"), at.toIntArray())
            }
            return of(all)
        }
    }
}

/** This snapshot with the caption word times [t] beside the engine's own content. */
fun Snapshot.withCaptionWords(t: CaptionWordTimes): Snapshot {
    val q = sequence ?: return this
    return if (q.captionWords === t) this else copy(sequence = q.copy(captionWords = t))
}
