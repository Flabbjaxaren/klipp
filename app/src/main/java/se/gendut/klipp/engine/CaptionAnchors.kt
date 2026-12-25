package se.gendut.klipp.engine

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlin.math.abs
import kotlin.math.ceil

/**
 * Word times for condensed captions. Their text is not word for word what is said, so forcing all of it through the CTC
 * model ([WordAligner.align]) puts reworded parts on other words' sound. Here only a word whose letters are really heard
 * near where Whisper put it is an anchor; the words between anchors keep their places in relation to them. Each short
 * piece is placed on its own, inside its own time, and one that can't be placed in order keeps Whisper's times.
 * All times are seconds within the piece of audio given.
 */
internal object CaptionAnchors {
    /** A pause that ends a segment, and the longest segment: a mistake spreads no further. */
    const val PAUSE = 0.35
    const val MAX_SECONDS = 6.0
    /** The mean log-probability of an anchor's letters at their best frames (about 0.35 a letter). */
    const val MIN_SCORE = -1.05f
    /** How far outside a segment's own time its words are looked for (at most halfway to the next one's). */
    private const val MARGIN = 0.4
    /** A single letter is found anywhere. */
    private const val MIN_LETTERS = 2
    private const val MAX_SHIFT = 1.0
    private const val MIN_WORD = 0.02
    /** Between anchors no further apart than this, a word can't be far off. */
    private const val HELD = 1.0

    /** [lp]: letter log-probabilities ([WordAligner.Session.logProbs]); [refine]: word edges moved to the sound's own ([WordAligner.Level.refine]). */
    suspend fun place(lp: Array<FloatArray>, words: List<SpeechLine>, refine: (List<Pair<Double, Double>?>) -> List<Pair<Double, Double>?>): HeardWords {
        val out = words.toMutableList()
        val uncertain = ArrayList<Double>()
        val total = lp.size * WordAligner.FRAME_S
        for (seg in segments(words)) {
            currentCoroutineContext().ensureActive()
            val ws = words.subList(seg.first, seg.last + 1)
            val a = ws.first().start
            val b = ws.maxOf { it.end }
            val lo = maxOf(0.0, a - MARGIN, words.getOrNull(seg.first - 1)?.let { (it.end + a) / 2 } ?: 0.0)
            val hi = minOf(total, b + MARGIN, words.getOrNull(seg.last + 1)?.let { (b + it.start) / 2 } ?: total)
            val anchors = if (hi > lo) anchors(lp, ws, lo, hi, refine) else null
            val placed = anchors?.let { warp(ws, it, lo, hi) }
            placed?.forEachIndexed { i, w -> out[seg.first + i] = w }
            for (i in ws.indices) if (anchors == null || placed == null || !held(anchors, i)) uncertain += out[seg.first + i].let { (it.start + it.end) / 2 }
        }
        return HeardWords(out, uncertain)
    }

    fun segments(words: List<SpeechLine>): List<IntRange> {
        val out = ArrayList<IntRange>()
        var from = 0
        for (i in 1 until words.size) {
            if (words[i].start - words[i - 1].end < PAUSE && words[i].end - words[from].start <= MAX_SECONDS) continue
            out += from until i
            from = i
        }
        if (words.isNotEmpty()) out += from..words.lastIndex
        return out
    }

    /** The times of the words that are clearly heard in [lo]–[hi]; null for the others. */
    private fun anchors(lp: Array<FloatArray>, words: List<SpeechLine>, lo: Double, hi: Double,
                        refine: (List<Pair<Double, Double>?>) -> List<Pair<Double, Double>?>): List<Pair<Double, Double>?>? {
        val f0 = (lo / WordAligner.FRAME_S).toInt()
        val f1 = ceil(hi / WordAligner.FRAME_S).toInt().coerceAtMost(lp.size)
        val fits = Ctc.fit(lp, f0, f1, words.map { it.text }) ?: return null
        // (every word's edges, also the unsure ones': an anchor's sound is not followed into its neighbour's)
        val raw = fits.map { f -> f?.let { it.from * WordAligner.FRAME_S to it.to * WordAligner.FRAME_S } }
        val edges = separate(raw, refine(raw)) ?: return null
        return words.mapIndexed { i, w ->
            val fit = fits[i] ?: return@mapIndexed null
            val e = edges[i] ?: return@mapIndexed null
            val letters = Ctc.tokens(w.text).size
            val s = maxOf(e.first, lo)
            val t = minOf(e.second, hi)
            val heard = fit.score >= MIN_SCORE && letters >= MIN_LETTERS && t - s >= MIN_WORD - 1e-9 && t - s <= 0.5 + 0.2 * letters &&
                abs((s + t) / 2 - (w.start + w.end) / 2) <= MAX_SHIFT
            if (heard) s to t else null
        }
    }

    /** Both neighbours can expand into the same sound. Share that gap, never their original CTC frames. */
    internal fun separate(raw: List<Pair<Double, Double>?>, refined: List<Pair<Double, Double>?>): List<Pair<Double, Double>?>? {
        val edges = refined.toMutableList()
        var previous = -1
        for (i in raw.indices) {
            val right = raw[i] ?: continue
            val b = edges[i] ?: continue
            if (previous >= 0) {
                val left = raw[previous]!!
                val a = edges[previous]!!
                if (left.second > right.first) return null
                if (a.second > b.first) {
                    val middle = (left.second + right.first) / 2
                    edges[previous] = a.first to maxOf(left.second, minOf(a.second, middle))
                    edges[i] = minOf(right.first, maxOf(b.first, middle)) to b.second
                }
            }
            previous = i
        }
        return edges
    }

    /**
     * [words] with the anchored ones at their anchors and the others moved along: in proportion between two anchors, by
     * the nearest one's shift before the first and after the last. Null when there is no anchor, or no order or room.
     */
    fun warp(words: List<SpeechLine>, anchors: List<Pair<Double, Double>?>, lo: Double, hi: Double): List<SpeechLine>? {
        // (Whisper's time to the anchor's)
        val knots = ArrayList<Pair<Double, Double>>()
        // Whisper's token spans can overlap. Only their interpolation axis needs to be monotone.
        for ((i, w) in words.withIndex()) anchors[i]?.let {
            val start = maxOf(knots.lastOrNull()?.first ?: w.start, w.start)
            knots += start to it.first
            knots += maxOf(start, w.end) to it.second
        }
        if (knots.isEmpty() || knots.zipWithNext().any { (a, b) -> b.first < a.first || b.second < a.second }) return null
        fun at(t: Double): Double {
            val i = knots.indexOfLast { it.first <= t }
            if (i < 0) return t + knots.first().second - knots.first().first
            val a = knots[i]
            val b = knots.getOrNull(i + 1) ?: return t + a.second - a.first
            return a.second + (b.second - a.second) * (t - a.first) / (b.first - a.first)
        }
        val out = ArrayList<SpeechLine>(words.size)
        var before = lo
        for ((i, w) in words.withIndex()) {
            val own = anchors[i]
            val s: Double
            val e: Double
            if (own != null) { s = own.first; e = own.second } else {
                val next = (i + 1 until words.size).firstOrNull { anchors[it] != null } ?: words.size
                val room = (anchors.getOrNull(next)?.first ?: hi) - (next - i - 1) * MIN_WORD
                if (room - before < MIN_WORD - 1e-9) return null
                s = at(w.start).coerceIn(before, maxOf(before, room - MIN_WORD))
                e = maxOf(at(w.end), s + MIN_WORD).coerceAtMost(room)
            }
            if (!(s >= before - 1e-9 && e - s >= MIN_WORD - 1e-9)) return null
            out += w.copy(start = s, end = e)
            before = e
        }
        return out
    }

    /** Word [i] is an anchor, or stands between two that are close together. */
    private fun held(anchors: List<Pair<Double, Double>?>, i: Int): Boolean {
        if (anchors[i] != null) return true
        val before = (i - 1 downTo 0).firstNotNullOfOrNull { anchors[it] } ?: return false
        val after = (i + 1 until anchors.size).firstNotNullOfOrNull { anchors[it] } ?: return false
        return after.first - before.second <= HELD
    }
}
