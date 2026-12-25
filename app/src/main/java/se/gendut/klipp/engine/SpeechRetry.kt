package se.gendut.klipp.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray

/**
 * A careful second listen for word transcripts: where a more sensitive voice detection hears speech in a gap the first
 * pass left without words, that short piece is listened to again, and a phrase that is well supported is put into the
 * gap. The words of the first pass are never changed, moved or removed; any failure gives the first result back.
 * All times are seconds within the piece of audio given.
 */
internal object SpeechRetry {
    /** Voice detection threshold here (whisper.cpp's default, used by the first pass, is 0.5). */
    const val THRESHOLD = 0.32f
    const val MAX_WINDOWS = 3
    const val MAX_WINDOW = 12.0
    const val MARGIN = 0.3
    /** Samples per voice probability (Silero at 16 kHz). */
    const val FRAME = 512

    private const val MIN_REGION = 0.12
    private const val MIN_SILENCE = 0.1
    private const val MIN_GAP = 0.8
    private const val GUARD = 0.1
    private const val MIN_SPEECH = 0.5
    private const val JOIN = 2.0
    private const val MAX_TRIM = 0.1
    private const val PHRASE_PAUSE = 1.0
    private const val MIN_WORD_P = 0.2
    private const val MIN_PHRASE_P = 0.6
    private const val MIN_SUPPORT = 0.6
    private const val MAX_WORDS_PER_SECOND = 7.0

    /** The native calls (a seam: tests and instrumentation give their own). Null = failed. */
    interface Engine {
        /** One voice probability per [FRAME] samples. */
        suspend fun speechProbs(pcm: FloatArray): FloatArray?
        /** The words heard in a short piece, in seconds within it. */
        suspend fun listen(pcm: FloatArray): List<Heard>?
    }

    /** A word of the second listen; [p] = the mean probability of its tokens. */
    data class Heard(val start: Double, val end: Double, val text: String, val p: Double)

    data class Span(val start: Double, val end: Double)

    /** A piece worth another listen (without [MARGIN]); [speech] = seconds of detected speech in it. */
    data class Window(val start: Double, val end: Double, val speech: Double)

    /** [words] is the transcript to use; [failure] says why it is the first one unchanged. */
    data class Result(val words: List<SpeechLine>, val windows: List<Window> = emptyList(), val added: List<SpeechLine> = emptyList(), val failure: String? = null)

    suspend fun improve(pcm: FloatArray, first: List<SpeechLine>, engine: Engine): Result {
        var planned = emptyList<Window>()
        try {
            val duration = pcm.size.toDouble() / SpeechAudio.RATE
            if (gaps(first, duration).isEmpty()) return Result(first)
            val probs = engine.speechProbs(pcm) ?: error("voice detection failed")
            currentCoroutineContext().ensureActive()
            // (another frame length would put every region in the wrong place)
            check(kotlin.math.abs(probs.size - (pcm.size + FRAME - 1) / FRAME) <= 1) { "unexpected voice detection frames" }
            val regions = regions(probs)
            planned = plan(first, regions, duration)
            var words = first
            val added = ArrayList<SpeechLine>()
            for (w in planned) {
                currentCoroutineContext().ensureActive()
                val from = ((w.start - MARGIN) * SpeechAudio.RATE).toInt().coerceIn(0, pcm.size)
                val to = ((w.end + MARGIN) * SpeechAudio.RATE).toInt().coerceIn(from, pcm.size)
                val heard = engine.listen(pcm.copyOfRange(from, to)) ?: error("second listen failed")
                currentCoroutineContext().ensureActive()
                val offset = from.toDouble() / SpeechAudio.RATE
                val slice = Span(offset, to.toDouble() / SpeechAudio.RATE)
                val placed = heard.map { it.copy(start = it.start + offset, end = it.end + offset) }
                for (phrase in accept(placed, words, regions, slice, duration)) {
                    // (inserted, not sorted in: the first pass keeps its own order)
                    val at = words.indexOfLast { mid(it) <= mid(phrase.first()) } + 1
                    words = words.subList(0, at) + phrase + words.subList(at, words.size)
                    added += phrase
                }
            }
            return Result(words, planned, added)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            // (a call-off makes the native calls fail: that is a cancellation, not a fallback)
            currentCoroutineContext().ensureActive()
            return Result(first, planned, failure = e.javaClass.simpleName)
        }
    }

    /** Voice probabilities → stretches of speech: short silences bridged, blips dropped. */
    fun regions(probs: FloatArray, threshold: Float = THRESHOLD): List<Span> {
        val frame = FRAME.toDouble() / SpeechAudio.RATE
        val out = ArrayList<Span>()
        for ((i, p) in probs.withIndex()) {
            if (!(p >= threshold)) continue
            val last = out.lastOrNull()
            if (last != null && i * frame - last.end <= MIN_SILENCE) out[out.lastIndex] = last.copy(end = (i + 1) * frame)
            else out += Span(i * frame, (i + 1) * frame)
        }
        return out.filter { it.end - it.start >= MIN_REGION }
    }

    /** Stretches without words, also before the first, after the last, or everything when there are none. */
    fun gaps(words: List<SpeechLine>, duration: Double): List<Span> {
        val out = ArrayList<Span>()
        var at = 0.0
        for (w in words.sortedBy { it.start }) {
            if (w.start - at >= MIN_GAP) out += Span(at, w.start)
            at = maxOf(at, w.end)
        }
        if (duration - at >= MIN_GAP) out += Span(at, duration)
        return out
    }

    /** The few pieces to listen to again: those with the most speech in gaps, in time order. */
    fun plan(words: List<SpeechLine>, regions: List<Span>, duration: Double): List<Window> {
        val all = ArrayList<Window>()
        for (gap in gaps(words, duration)) {
            // (a neighbouring word's own sound often reaches a little into the gap)
            val lo = if (gap.start > 0.0) gap.start + GUARD else 0.0
            val hi = if (gap.end < duration) gap.end - GUARD else duration
            var open: Window? = null
            for (r in regions) {
                val end = minOf(r.end, hi)
                var a = maxOf(r.start, lo)
                if (end - a < MIN_REGION) continue
                while (end - a > 1e-6) {
                    val b = minOf(a + MAX_WINDOW, end)
                    val o = open
                    open = if (o != null && a - o.end <= JOIN && b - o.start <= MAX_WINDOW) Window(o.start, b, o.speech + b - a)
                        else { if (o != null) all += o; Window(a, b, b - a) }
                    a = b
                }
            }
            open?.let { all += it }
        }
        return all.filter { it.speech >= MIN_SPEECH }.sortedByDescending { it.speech }.take(MAX_WINDOWS).sortedBy { it.start }
    }

    /** The phrases of [heard] that are safe to add to [words]. */
    fun accept(heard: List<Heard>, words: List<SpeechLine>, regions: List<Span>, slice: Span, duration: Double): List<List<SpeechLine>> {
        val phrases = ArrayList<MutableList<Heard>>()
        // Group before filtering: removing a single unplaceable word ("not", for example)
        // could reverse the meaning of what remains. Reject the entire affected phrase.
        for (h in heard) {
            val prev = phrases.lastOrNull()?.last()
            if (prev == null || h.start - prev.end > PHRASE_PAUSE) phrases.add(mutableListOf(h))
            else phrases.last().add(h)
        }
        return phrases.mapNotNull { phrase ->
            val candidates = withoutRepeats(phrase, words)
            val fitted = candidates.map { h ->
                if (slice.start > 0.0 && h.start < slice.start + 0.02 ||
                    slice.end < duration && h.end > slice.end - 0.02) return@mapNotNull null
                fit(h, words, duration) ?: return@mapNotNull null
            }
            if (!safe(fitted, words, regions)) return@mapNotNull null
            fitted.map { SpeechLine(it.start, it.end, it.text) }
        }
    }

    /** [h] within the free space around it (at most [MAX_TRIM] cut off), or null when it collides with a word there. */
    private fun fit(h: Heard, words: List<SpeechLine>, duration: Double): Heard? {
        val m = mid(h)
        val lo = words.filter { mid(it) <= m }.maxOfOrNull { it.end } ?: 0.0
        val hi = words.filter { mid(it) > m }.minOfOrNull { it.start } ?: duration
        val s = maxOf(h.start, lo)
        val e = minOf(h.end, hi)
        return if (e - s < 0.05 || (h.end - h.start) - (e - s) > MAX_TRIM) null else h.copy(start = s, end = e)
    }

    /** Without words at its ends that only say the neighbouring words again. */
    private fun withoutRepeats(phrase: List<Heard>, words: List<SpeechLine>): List<Heard> {
        var out = phrase
        val before = words.filter { mid(it) <= mid(phrase.first()) }.takeLast(3)
        if (before.isNotEmpty() && phrase.first().start - before.last().end <= 0.5) {
            val k = (minOf(before.size, out.size) downTo 1).firstOrNull { k -> before.takeLast(k).map { bare(it.text) } == out.take(k).map { bare(it.text) } }
            if (k != null) out = out.drop(k)
        }
        val after = words.filter { mid(it) > mid(phrase.last()) }.take(3)
        if (after.isNotEmpty() && after.first().start - phrase.last().end <= 0.5) {
            val k = (minOf(after.size, out.size) downTo 1).firstOrNull { k -> after.take(k).map { bare(it.text) } == out.takeLast(k).map { bare(it.text) } }
            if (k != null) out = out.dropLast(k)
        }
        return out
    }

    private val invented = Regex("(?i)(tack för att (ni|du) (har )?(titta|lyssna)|prenumerera|amara\\.org|[\\[\\]()♪*])")

    private fun safe(phrase: List<Heard>, words: List<SpeechLine>, regions: List<Span>): Boolean {
        if (phrase.size < 2 || phrase.any { bare(it.text).isEmpty() }) return false
        if (phrase.zipWithNext().any { (a, b) -> b.start < a.end || words.any { mid(it) in a.end..b.start } }) return false
        if (phrase.any { it.p !in MIN_WORD_P..1.0 } || !(phrase.map { it.p }.average() >= MIN_PHRASE_P)) return false
        val text = phrase.joinToString(" ") { it.text }
        if (SpeechText.isJunk(text) || invented.containsMatchIn(text)) return false
        val said = phrase.map { bare(it.text) }
        // the same few words over and over, or more than anyone says in that time: a decoder loop
        if (said.distinct().size * 2 <= said.size) return false
        if (said.size / (phrase.last().end - phrase.first().start) > MAX_WORDS_PER_SECOND) return false
        // sound where the words are
        val heard = phrase.map { w -> regions.sumOf { (minOf(w.end, it.end + GUARD) - maxOf(w.start, it.start - GUARD)).coerceAtLeast(0.0) }.coerceAtMost(w.end - w.start) }
        if (heard.any { it <= 0.0 } || heard.sum() < MIN_SUPPORT * phrase.sumOf { it.end - it.start }) return false
        // the same phrase already written down close by
        val near = words.filter { it.end > phrase.first().start - 10 && it.start < phrase.last().end + 10 }.map { bare(it.text) }
        return near.windowed(said.size).none { it == said }
    }

    /** nativeRetry's JSON (ms, probability in thousandths) → words; punctuation on its own joins the word before it. */
    fun parse(json: String): List<Heard> {
        val a = JSONArray(json)
        val out = ArrayList<Heard>()
        for (i in 0 until a.length()) {
            val o = a.getJSONObject(i)
            val text = o.optString("text").trim()
            if (text.isEmpty()) continue
            if (bare(text).isEmpty()) { out.lastOrNull()?.let { out[out.lastIndex] = it.copy(text = it.text + text) }; continue }
            val s = o.optLong("t0") / 1000.0
            out += Heard(s, maxOf(s, o.optLong("t1") / 1000.0), text, o.optInt("p") / 1000.0)
        }
        return out
    }

    private fun bare(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()
    private fun mid(w: SpeechLine) = (w.start + w.end) / 2
    private fun mid(w: Heard) = (w.start + w.end) / 2
}
