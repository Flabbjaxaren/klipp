package se.gendut.klipp.engine

/**
 * Words with times → captions. The whole text is divided at once, at the lowest total cost (dynamic programming over the
 * places a caption can end; each caption is bounded by the profile, so the time grows with the number of words only),
 * each caption with its best line breaks. The words come out as they went in: all of them, in order, nothing added.
 */
object CaptionSegmenter {
    /** A caption: words [from] until [to], with a line break before each word in [breaks]. */
    internal class Cue(val from: Int, val to: Int, val breaks: List<Int>)

    /** A single word: its text without spaces, its times on the timeline (s). */
    internal class Token(val text: String, val start: Double, val end: Double)

    /**
     * [words]: timeline seconds, a word each (or several). [language]: "sv", "en" …, "auto" when not known. [duration]:
     * the project's length (s; 0: not known) – no caption ends after it. [cuts]: the visible cuts ([CaptionCuts]).
     * [uncertain]: moments in words whose times are unsure. [fits]: whether a caption's text, with its line breaks, fits
     * in the picture. [progress] is called now and then with 0–1; an exception thrown there ends the work.
     */
    fun generate(
        words: List<SpeechLine>, profile: CaptionProfile, language: String, fps: Double, duration: Double,
        cuts: List<Double> = emptyList(), uncertain: List<Double> = emptyList(),
        fits: ((String) -> Boolean)? = null, progress: (Float) -> Unit = {},
    ): CaptionReport {
        val p = profile.usable()
        progress(0f)
        val lastWord = words.maxOfOrNull { w -> maxOf(w.start.takeIf { it.isFinite() } ?: 0.0, w.end.takeIf { it.isFinite() } ?: 0.0) } ?: 0.0
        val grid = CaptionGrid(fps, duration, lastWord.coerceAtLeast(0.0))
        val tokens = tokenize(words, grid.seconds)
        if (tokens.isEmpty()) { progress(1f); return CaptionReport(emptyList(), emptyList(), 0.0) }
        val breaks = CaptionBreaks(tokens.map { it.text }, language)
        val plan = Plan(tokens, breaks, p, grid, cuts, fits)
        val cues = plan.withinFrames(plan.solve { progress(it * 0.9f) })
        val times = CaptionTiming(p, grid, cuts).place(cues.map { CaptionTiming.Block(tokens[it.from].start, tokens[it.to - 1].end, plan.length(it.from, it.to)) })
        val lines = cues.mapIndexed { i, c -> SpeechLine(grid.time(times[i].first), grid.time(times[i].second).let { if (duration > 0) minOf(duration, it) else it }, text(tokens, c)) }
        val report = CaptionQc.report(lines, cues, tokens, breaks, p, grid.time(1), uncertain, fits)
        progress(1f)
        return report
    }

    internal fun text(tokens: List<Token>, c: Cue): String = buildString {
        for (i in c.from until c.to) {
            if (i > c.from) append(if (i in c.breaks) '\n' else ' ')
            append(tokens[i].text)
        }
    }

    private val space = Regex("\\s+")
    private val formatting = Regex("<[^<>]*>|\\{\\\\[^{}]*\\}")

    /** The characters a reader reads in [text]: spaces too, formatting not. */
    internal fun shown(text: String): Int {
        val t = if ('<' in text || '{' in text) text.replace(formatting, "") else text
        return t.codePointCount(0, t.length)
    }

    /** [words] as single words inside 0–[limit], times rising and not overlapping. */
    internal fun tokenize(words: List<SpeechLine>, limit: Double): List<Token> {
        // Clips are in timeline order. An unreliable timestamp must never move a word ahead of its neighbours.
        val runs = ArrayList<Token>(words.size)
        var latest = Double.NEGATIVE_INFINITY
        var before = 0.0
        for (w in words) {
            val text = w.text.trim()
            if (text.isEmpty()) continue
            val start = (if (w.start.isFinite()) w.start else before).coerceIn(0.0, limit)
            val end = (if (w.end.isFinite()) w.end else start).coerceIn(start, limit)
            before = end
            latest = maxOf(latest, start)
            val parts = text.split(space)
            val all = parts.sumOf { it.length }.toDouble()
            var used = 0
            val from = latest; val to = maxOf(end, from)
            for (part in parts) {
                val a = from + (to - from) * used / all
                used += part.length
                runs += Token(part, a, from + (to - from) * used / all)
            }
            latest = runs.last().start
        }
        val t = runs
        val cut = t.mapIndexed { i, w -> t.getOrNull(i + 1)?.let { Token(w.text, w.start, minOf(w.end, it.start)) } ?: w }
        // silence counted into a word beside a pause (as in SpeechText.group)
        return cut.mapIndexed { i, w ->
            val long = plausible(w.text)
            when {
                w.end - w.start <= long -> w
                i == 0 || w.start - cut[i - 1].end >= SILENCE -> Token(w.text, w.end - long, w.end)
                i == cut.size - 1 || cut[i + 1].start - w.end >= SILENCE -> Token(w.text, w.start, w.start + long)
                else -> w
            }
        }
    }

    /** The longest a word is taken to last (s); digits are read out as several syllables. */
    private fun plausible(w: String) = 0.35 + w.sumOf { if (it.isDigit()) 0.3 else if (it.isLetter()) 0.1 else 0.0 }

    private const val SILENCE = 0.3

    private class Plan(
        private val tokens: List<Token>, private val breaks: CaptionBreaks, private val p: CaptionProfile, private val grid: CaptionGrid,
        cuts: List<Double>, private val fits: ((String) -> Boolean)?,
    ) {
        private val n = tokens.size
        /** Characters before word i, a space after each word. */
        private val before = IntArray(n + 1).also { for (i in 0 until n) it[i + 1] = it[i] + shown(tokens[i].text) + 1 }
        private val gapAfter = DoubleArray(n) { if (it == n - 1) Double.MAX_VALUE else tokens[it + 1].start - tokens[it].end }
        private val between = p.gapFrames * grid.time(1)
        /** The cost of a caption ending after word i. */
        private val boundary: DoubleArray
        /** The cost of holding a caption over the place after word i. */
        private val inside = DoubleArray(n) { (if (breaks.sentence[it]) 34.0 else 0.0) + (if (gapAfter[it] >= p.pause) 8.0 else 0.0) }

        init {
            val at = if (p.snap) cuts.filter { it.isFinite() }.sorted().toDoubleArray() else DoubleArray(0)
            boundary = DoubleArray(n) { i ->
                if (i == n - 1 || gapAfter[i] >= p.longPause) return@DoubleArray 0.0
                var c = breaks.cost[i]
                if (gapAfter[i] >= p.pause) c *= 0.5
                if (at.isNotEmpty()) {
                    val k = at.binarySearch(tokens[i + 1].start - p.snapSeconds).let { if (it < 0) -it - 1 else it }
                    if (k < at.size && at[k] <= tokens[i + 1].start + p.snapSeconds) c -= 4.0
                }
                c
            }
        }

        /** The characters of words [a] until [b], spaces included. */
        fun length(a: Int, b: Int) = before[b] - before[a] - 1

        private fun lineFits(a: Int, b: Int) = b - a == 1 || length(a, b) <= p.maxChars

        fun solve(progress: (Float) -> Unit): List<Cue> {
            val best = DoubleArray(n + 1) { Double.MAX_VALUE }
            val prev = IntArray(n + 1)
            val lines = arrayOfNulls<List<Int>>(n + 1)
            best[0] = 0.0
            val widest = (p.maxChars + 1) * p.maxLines - 1
            for (a in 0 until n) {
                if (a and 127 == 0) progress(a.toFloat() / n)
                var held = 0.0
                for (b in a + 1..n) {
                    if (b > a + 1) {
                        if (gapAfter[b - 2] >= p.longPause || length(a, b) > widest || tokens[b - 1].end - tokens[a].start > p.maxSeconds) break
                        held += inside[b - 2]
                    }
                    val c = best[a] + held + block(a, b)
                    if (c >= best[b]) continue
                    val w = wrap(a, b) ?: continue
                    if (c + w.cost < best[b]) { best[b] = c + w.cost; prev[b] = a; lines[b] = w.breaks }
                }
            }
            val out = ArrayList<Cue>()
            var b = n
            while (b > 0) { out += Cue(prev[b], b, lines[b].orEmpty()); b = prev[b] }
            return out.asReversed().toList()
        }

        /** What words [a] until [b] cost as one caption, line breaks aside. */
        private fun block(a: Int, b: Int): Double {
            val start = tokens[a].start; val last = tokens[b - 1]
            val chars = length(a, b)
            val held = maxOf(last.end + p.extension, start + p.minSeconds)
            val room = if (b < n) tokens[b].start - between else grid.seconds
            val time = (minOf(held, room) - start).coerceIn(grid.time(1), maxOf(p.maxSeconds, grid.time(1)))
            var c = 12.0 + boundary[b - 1]
            if (time < p.minSeconds) c += (p.minSeconds - time) * 40.0
            // (bounded: words without times must not drown everything else)
            val cps = (chars / time).coerceAtMost(100.0)
            if (cps > p.targetCps) c += cps - p.targetCps
            if (cps > p.maxCps) c += (cps - p.maxCps) * 3.0
            val whole = breaks.sentence[b - 1] && (a == 0 || breaks.sentence[a - 1])
            if (!whole) { if (b - a == 1) c += 18.0 else if (chars < 12) c += 6.0 }
            return c
        }

        private class Wrap(val cost: Double, val breaks: List<Int>)

        /** The best line breaks for words [a] until [b]; null: they don't fit in the lines there are, or in the picture. */
        private fun wrap(a: Int, b: Int): Wrap? {
            val one = lineFits(a, b)
            val inPicture = fits
            if (inPicture == null) {
                if (one) return Wrap(0.0, emptyList())
                var cost = Double.MAX_VALUE; var i1 = 0; var i2 = 0
                each(a, b) { c, i, j -> if (c < cost) { cost = c; i1 = i; i2 = j } }
                return if (i1 == 0) null else Wrap(cost, listOfNotNull(i1, i2.takeIf { it > 0 }))
            }
            if (one && inPicture(text(tokens, Cue(a, b, emptyList())))) return Wrap(0.0, emptyList())
            val all = ArrayList<Wrap>()
            each(a, b) { c, i, j -> all += Wrap(c, listOfNotNull(i, j.takeIf { it > 0 })) }
            all.sortBy { it.cost }
            for (w in all.take(TRIES)) if (inPicture(text(tokens, Cue(a, b, w.breaks)))) return w
            // a word alone has nowhere else to go
            return if (b - a == 1) Wrap(80.0, emptyList()) else null
        }

        /** Every way to set words [a] until [b] in two lines, or in three when two don't do: its cost, and the breaks (0: none). */
        private inline fun each(a: Int, b: Int, use: (Double, Int, Int) -> Unit) {
            if (p.maxLines < 2) return
            var two = false
            for (i in a + 1 until b) {
                if (!lineFits(a, i)) break
                if (!lineFits(i, b)) continue
                two = true
                use(3.0 + at(i) + balance(length(a, i), length(i, b)), i, 0)
            }
            if (two || p.maxLines < 3) return
            for (i in a + 1 until b - 1) {
                if (!lineFits(a, i)) break
                for (j in i + 1 until b) {
                    if (!lineFits(i, j)) break
                    if (lineFits(j, b)) use(6.0 + at(i) + at(j) + balance(length(a, i), length(i, j)) + balance(length(i, j), length(j, b)), i, j)
                }
            }
        }

        private fun at(i: Int) = breaks.cost[i - 1] * (if (gapAfter[i - 1] >= p.pause) 0.25 else 0.5)

        /** A lower line a little longer than the upper one costs nothing. */
        private fun balance(upper: Int, lower: Int): Double {
            if (!p.balance) return 0.0
            val d = upper - lower
            return if (d > 0) d * 0.35 else (-d - 6).coerceAtLeast(0) * 0.15
        }

        /** More captions than the project has frames: neighbours put together until each has one. */
        fun withinFrames(cues: List<Cue>): List<Cue> {
            if (cues.size <= grid.frames) return cues
            val m = grid.frames.toInt()
            fun edge(k: Int) = (k.toLong() * cues.size / m).toInt()
            return List(m) { k ->
                val a = cues[edge(k)].from; val b = cues[edge(k + 1) - 1].to
                Cue(a, b, wrap(a, b)?.breaks ?: even(a, b))
            }
        }

        /** Too much text for the lines there are: about as much in each. */
        private fun even(a: Int, b: Int): List<Int> = (1 until p.maxLines).mapNotNull { k ->
            val goal = before[a] + (before[b] - before[a]).toLong() * k / p.maxLines
            (a + 1 until b).minByOrNull { kotlin.math.abs(before[it] - goal) }
        }.distinct()

        private companion object {
            /** How many ways to break the lines are measured in the picture before the words are divided otherwise. */
            const val TRIES = 5
        }
    }
}
