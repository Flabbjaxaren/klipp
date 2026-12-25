package se.gendut.klipp.engine

import kotlin.math.abs

/** Looks through finished captions for what a person should check. Changes nothing. */
internal object CaptionQc {
    /** [frame]: a frame's length (s). */
    fun report(
        lines: List<SpeechLine>, cues: List<CaptionSegmenter.Cue>, tokens: List<CaptionSegmenter.Token>, breaks: CaptionBreaks,
        p: CaptionProfile, frame: Double, uncertain: List<Double>, fits: ((String) -> Boolean)?,
    ): CaptionReport {
        val unsure = uncertain.filter { it.isFinite() }.sorted().toDoubleArray()
        val again = repeated(tokens)
        val problems = ArrayList<CaptionProblem>()
        var chars = 0L
        var seconds = 0.0
        var said = emptyList<String>()
        for ((i, l) in lines.withIndex()) {
            val c = cues[i]
            val first = tokens[c.from]; val last = tokens[c.to - 1]
            val rows = l.text.split('\n')
            val count = CaptionSegmenter.shown(l.text)
            val time = l.end - l.start
            chars += count; seconds += time
            val found = java.util.EnumSet.noneOf(CaptionIssue::class.java)
            if (count > time * p.maxCps + 1e-6) found += CaptionIssue.TOO_FAST
            // (a frame's rounding isn't a fault)
            if (time < p.minSeconds - 1e-6) found += CaptionIssue.TOO_SHORT
            if (time > p.maxSeconds + frame) found += CaptionIssue.TOO_LONG
            if (rows.size > p.maxLines || rows.any { CaptionSegmenter.shown(it) > p.maxChars }) found += CaptionIssue.LONG_LINE
            if (i > 0 && l.start < lines[i - 1].end - 1e-6) found += CaptionIssue.OVERLAP
            if (c.breaks.any { tied(tokens, breaks, it - 1, p) } || i < lines.size - 1 && tied(tokens, breaks, c.to - 1, p)) found += CaptionIssue.BAD_BREAK
            if (among(unsure, first.start - 0.05, last.end + 0.05) || abs(l.start - first.start) > MOVED ||
                count > (last.end - first.start) * p.maxCps * 2.2) found += CaptionIssue.UNSURE_SYNC
            val now = (c.from until c.to).map { norm(tokens[it].text) }
            if ((c.from until c.to).any { again[it] } || now.size > 1 && now == said || madeUp(l.text)) found += CaptionIssue.SUSPECT_TEXT
            said = now
            if (fits != null && !fits(l.text)) found += CaptionIssue.OUTSIDE_PICTURE
            if (found.isNotEmpty()) problems += CaptionProblem(i, l.start, found)
        }
        return CaptionReport(lines, problems.map { it.start }, if (seconds > 0.0) chars / seconds else 0.0, problems)
    }

    private fun norm(s: String) = s.filter { it.isLetterOrDigit() }.lowercase()

    /** Words that belong together are parted after word [i], without a pause there. */
    private fun tied(tokens: List<CaptionSegmenter.Token>, breaks: CaptionBreaks, i: Int, p: CaptionProfile) =
        breaks.cost[i] >= CaptionBreaks.TIED && tokens[i + 1].start - tokens[i].end < p.pause

    private fun among(sorted: DoubleArray, from: Double, to: Double): Boolean {
        val k = sorted.binarySearch(from).let { if (it < 0) -it - 1 else it }
        return k < sorted.size && sorted[k] <= to
    }

    /** (The recognizer's pattern counts any text without a–z as noise on some systems: only texts with those are asked about.) */
    private fun madeUp(text: String) = text.any { it in 'a'..'z' || it in 'A'..'Z' } && SpeechText.isJunk(text.replace('\n', ' '))

    /** The words in a phrase said several times in a row: one word four times, two or three words three times, longer ones twice. */
    internal fun repeated(tokens: List<CaptionSegmenter.Token>): BooleanArray {
        val w = tokens.map { norm(it.text) }
        val out = BooleanArray(w.size)
        for (size in 1..8) {
            val times = when (size) { 1 -> 4; 2, 3 -> 3; else -> 2 }
            var run = 0
            for (i in size until w.size) {
                run = if (w[i].isNotEmpty() && w[i] == w[i - size]) run + 1 else 0
                if (run >= size * (times - 1)) for (k in i - size * times + 1..i) out[k] = true
            }
        }
        return out
    }

    /** A caption begun this far from its speech was moved to make room (s). */
    private const val MOVED = 0.3
}
