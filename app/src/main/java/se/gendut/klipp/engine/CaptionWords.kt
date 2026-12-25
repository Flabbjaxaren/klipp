package se.gendut.klipp.engine

/** When each word of a caption is spoken: from the transcript where the words match, otherwise spread by their length. */
object CaptionWords {
    private val space = Regex("\\s+")
    private fun norm(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

    /**
     * Each word of [text] as (start, end) in timeline seconds. They cover [start]–[end] without gaps, so the marking
     * stays on a word until the next one begins. [words]: the transcript on the timeline.
     */
    fun spans(text: String, start: Double, end: Double, words: List<SpeechLine>): List<Pair<Double, Double>> {
        val tokens = text.trim().split(space).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return emptyList()
        val heard = words.filter { (it.start + it.end) / 2 in start..end }.sortedBy { it.start }
        val at = arrayOfNulls<Double>(tokens.size + 1)
        // as many words as were heard: word by word – unless an edit only happened to give that number (a word replaced by
        // two in a line that already lacked one): then most words are found beside their place, and each one's own time counts
        val said = heard.map { norm(it.text) }
        val own = tokens.map { norm(it) }
        val inPlace = own.indices.count { own[it].isNotEmpty() && own[it] == said.getOrNull(it) }
        val beside = own.indices.count { i -> own[i].isNotEmpty() && own[i] != said.getOrNull(i) && (i - 3..i + 3).any { own[i] == said.getOrNull(it) } }
        if (heard.size == tokens.size && inPlace >= beside) heard.forEachIndexed { i, w -> at[i] = w.start }
        else {
            // edited text: the words still found keep their times (looking a few words ahead), the others are spread between them
            var j = 0
            for ((i, t) in tokens.withIndex()) {
                val k = (j until minOf(j + 4, heard.size)).firstOrNull { norm(heard[it].text) == norm(t) } ?: continue
                at[i] = heard[k].start
                j = k + 1
            }
        }
        at[0] = start
        at[tokens.size] = end
        var a = 0
        while (a < tokens.size) {
            var b = a + 1
            while (at[b] == null) b++
            val t0 = at[a]!!.coerceIn(start, end)
            val t1 = at[b]!!.coerceIn(t0, end)
            val total = (a until b).sumOf { tokens[it].length.coerceAtLeast(1) }.toDouble()
            var used = 0
            for (i in a until b) { at[i] = t0 + (t1 - t0) * used / total; used += tokens[i].length.coerceAtLeast(1) }
            at[b] = t1
            a = b
        }
        val edges = DoubleArray(tokens.size + 1) { at[it]!! }
        widen(edges, start, end)
        return tokens.indices.map { edges[it] to edges[it + 1] }
    }

    /** The shortest time a word is marked when its line has room for it (at 30 fps more than a frame). */
    private const val MIN_WORD = 0.05

    /**
     * Word edges [at] (nondecreasing, [start] first and [end] last) with every word at least [MIN_WORD] long – or, in a
     * line too short for that, all of them equally long. Words heard at the same moment had no time at all and were
     * never marked (with one word a page, never shown). Only the edges around words that are too short move: the
     * closest edges that keep every word that long (an isotonic fit of at[i] - i·min, pooled adjacent violators, held
     * inside the line); every other edge stays exactly where it was.
     */
    private fun widen(at: DoubleArray, start: Double, end: Double) {
        val n = at.size - 1
        if (n < 2 || end <= start) return
        val m = minOf(MIN_WORD, (end - start) / n)
        if ((0 until n).all { at[it + 1] - at[it] >= m - 1e-9 }) return
        // the inner edges' blocks: their mean value (shifted by i·m) and size
        val value = DoubleArray(n - 1)
        val size = IntArray(n - 1)
        var k = 0
        for (i in 1 until n) {
            var v = at[i] - i * m
            var c = 1
            while (k > 0 && value[k - 1] > v) {
                v = (value[k - 1] * size[k - 1] + v * c) / (size[k - 1] + c)
                c += size[k - 1]
                k--
            }
            value[k] = v; size[k] = c; k++
        }
        val lo = start
        val hi = maxOf(lo, end - n * m)
        var i = 1
        for (b in 0 until k) {
            val v = value[b].coerceIn(lo, hi)
            val moved = size[b] > 1 || v != value[b]
            repeat(size[b]) {
                if (moved) at[i] = (v + i * m).coerceIn(start, end)
                i++
            }
        }
    }

    /** One state of a marked caption: [text] is on screen from [start] to [end] with its word number [word] marked. */
    data class Step(val start: Double, val end: Double, val text: String, val word: Int)

    /** The caption word by word, showing [perPage] words at a time (0 = all of them). */
    fun steps(text: String, start: Double, end: Double, words: List<SpeechLine>, perPage: Int): List<Step> {
        val s = spans(text, start, end, words)
        if (perPage <= 0) return s.mapIndexed { k, (a, b) -> Step(a, b, text, k) }
        val tokens = text.trim().split(space).filter { it.isNotEmpty() }
        return s.mapIndexed { k, (a, b) ->
            val page = k / perPage * perPage
            Step(a, b, tokens.subList(page, minOf(page + perPage, tokens.size)).joinToString(" "), k - page)
        }
    }

    /** What is on screen at [t], null outside the caption. */
    fun stepAt(text: String, start: Double, end: Double, words: List<SpeechLine>, perPage: Int, t: Double): Step? =
        steps(text, start, end, words, perPage).lastOrNull { t >= it.start - 5e-4 && t < it.end - 5e-4 && it.end > it.start }
}
