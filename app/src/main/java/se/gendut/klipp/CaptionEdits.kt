package se.gendut.klipp

import kotlin.math.abs

/** A caption track as the captions overview and the caption editor name it. */
data class CaptionTrackUi(val id: Long, val name: String, val count: Int, val enabled: Boolean)

/** Why an edge of a caption can't go to the playhead (the same rules as dragging it in the timeline). */
enum class CaptionEdgeProblem {
    /** The playhead is where the edge already is. */
    ALREADY_THERE,
    /** Set start: the playhead is at or after the caption's end. */
    AFTER_END,
    /** Set end: the playhead is at or before the caption's start. */
    BEFORE_START,
    /** The caption would be shorter than a frame. */
    TOO_SHORT,
    /** The start would go into the caption before it on the same track. */
    INTO_PREVIOUS,
    /** The end would go into the caption after it on the same track. */
    INTO_NEXT,
}

/** The move of an edge ([dt] seconds), or why it can't be made. */
data class CaptionEdgeMove(val dt: Float, val problem: CaptionEdgeProblem?) {
    val ok get() = problem == null
}

/**
 * "Set start/end at the playhead": the edge of [c] moved to [at] – checked against the rules the timeline's drag has
 * (at least [minLen] long, never into a neighbor on the same track, not before 0). The move is made with the same
 * engine command as the drag (captions.trim), so it is one undo step.
 */
fun captionEdgeTo(c: UiCaption, all: List<UiCaption>, at: Float, inEdge: Boolean, minLen: Float): CaptionEdgeMove {
    val same = all.filter { it.track == c.track && it.id != c.id }
    val tol = minLen / 2
    return if (inEdge) {
        val dt = at - c.start
        val lo = same.filter { it.end <= c.start + 1e-3f }.maxOfOrNull { it.end } ?: 0f
        when {
            abs(dt) < tol -> CaptionEdgeMove(0f, CaptionEdgeProblem.ALREADY_THERE)
            at >= c.end - 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.AFTER_END)
            c.end - at < minLen - 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.TOO_SHORT)
            at < lo - 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.INTO_PREVIOUS)
            else -> CaptionEdgeMove(dt, null)
        }
    } else {
        val dt = at - c.end
        val hi = same.filter { it.start >= c.end - 1e-3f }.minOfOrNull { it.start } ?: Float.MAX_VALUE
        when {
            abs(dt) < tol -> CaptionEdgeMove(0f, CaptionEdgeProblem.ALREADY_THERE)
            at <= c.start + 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.BEFORE_START)
            at - c.start < minLen - 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.TOO_SHORT)
            at > hi + 1e-4f -> CaptionEdgeMove(dt, CaptionEdgeProblem.INTO_NEXT)
            else -> CaptionEdgeMove(dt, null)
        }
    }
}

/**
 * The caption track a style change applies to: the only one, or the one the user chose ([chosen]). With several
 * tracks and none chosen: null – the user picks first (the style is the track's, never silently the first one's).
 */
fun captionStyleTrack(tracks: List<CaptionTrackUi>, chosen: Long?): Long? = when {
    tracks.size == 1 -> tracks.first().id
    chosen != null && tracks.any { it.id == chosen } -> chosen
    else -> null
}

/** The caption after [c] on its own track (hidden ones too), null for the last. */
fun captionAfter(c: UiCaption, all: List<UiCaption>): UiCaption? =
    all.filter { it.track == c.track && it.id != c.id && (it.start > c.start || it.start == c.start && it.id > c.id) }
        .minWithOrNull(compareBy({ it.start }, { it.id }))

/** The caption before [c] on its own track (hidden ones too), null for the first. */
fun captionBefore(c: UiCaption, all: List<UiCaption>): UiCaption? =
    all.filter { it.track == c.track && it.id != c.id && (it.start < c.start || it.start == c.start && it.id < c.id) }
        .maxWithOrNull(compareBy({ it.start }, { it.id }))

/** [a] joined with the caption after it, [b], as the engine joins them (captions.merge): a line break between the texts. */
fun captionMerged(a: UiCaption, b: UiCaption): UiCaption =
    a.copy(end = maxOf(a.end, b.end), text = listOf(a.text.trim(), b.text.trim()).filter { it.isNotEmpty() }.joinToString("\n"), shown = null)

/** A caption's text changed from [before] to [after]. */
data class CaptionTextEdit(val id: Long, val before: String, val after: String)

/** A place in a caption's text where the words searched for stand: [start] until [end]. */
data class CaptionMatch(val caption: Long, val start: Int, val end: Int)

/** Where the search stands: the first match from [offset] in [caption] on is the current one. */
data class CaptionCursor(val caption: Long, val offset: Int)

/** Search and replace in captions: pure steps on texts – times and styles are never touched. */
object CaptionSearch {
    /** What "Replace all" does: the [edits], how many places they change ([count]), and the captions left alone because nothing would remain of them ([blank]). */
    data class Plan(val edits: List<CaptionTextEdit>, val count: Int, val blank: Int)

    /** Every match in [lines], in their order; matches never overlap. The query is taken as it is written, spaces too. */
    fun matches(lines: List<UiCaption>, query: String, matchCase: Boolean, wholeWords: Boolean): List<CaptionMatch> {
        if (query.isBlank()) return emptyList()
        // (a sign made of several characters is never cut: 👍 is not found inside 👍🏽, whose skin tone was left behind)
        val signs = java.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
        return lines.flatMap { c ->
            val out = ArrayList<CaptionMatch>()
            signs.setText(c.text)
            var at = c.text.indexOf(query, 0, ignoreCase = !matchCase)
            while (at >= 0) {
                val end = at + query.length
                val hit = signs.isBoundary(at) && signs.isBoundary(end) && (!wholeWords || wordEdge(c.text, at) && wordEdge(c.text, end))
                if (hit) out += CaptionMatch(c.id, at, end)
                at = c.text.indexOf(query, if (hit) end else at + 1, ignoreCase = !matchCase)
            }
            out
        }
    }

    /** No word goes on across [i]. */
    private fun wordEdge(s: String, i: Int): Boolean {
        if (i <= 0 || i >= s.length || !Character.isLetterOrDigit(s.codePointAt(i))) return true
        // (an accent written as a sign of its own belongs to the letter before it)
        var k = i
        var cp: Int
        do { cp = s.codePointBefore(k); k -= Character.charCount(cp) } while (k > 0 && Character.getType(cp).let {
            it == Character.NON_SPACING_MARK.toInt() || it == Character.COMBINING_SPACING_MARK.toInt() || it == Character.ENCLOSING_MARK.toInt() })
        return !Character.isLetterOrDigit(cp)
    }

    /** The number of the current match: the first at or after [at], from the start again after the last; −1 without matches. */
    fun currentIndex(lines: List<UiCaption>, matches: List<CaptionMatch>, at: CaptionCursor?): Int {
        if (matches.isEmpty()) return -1
        val order = lines.withIndex().associate { (i, c) -> c.id to i }
        val from = at?.let { order[it.caption] } ?: return 0
        return matches.indexOfFirst { m -> order.getValue(m.caption).let { it > from || it == from && m.start >= at.offset } }.coerceAtLeast(0)
    }

    /** [text] with [ms] (its own matches) replaced by [with], as written. */
    private fun replaced(text: String, ms: List<CaptionMatch>, with: String): String = buildString {
        var from = 0
        for (m in ms.sortedBy { it.start }) { append(text, from, m.start).append(with); from = m.end }
        append(text, from, text.length)
    }

    /** The edits that replace [matches] in [lines]: a caption that would be left empty is skipped (a caption is deleted with Delete). */
    fun plan(lines: List<UiCaption>, matches: List<CaptionMatch>, with: String): Plan {
        val by = matches.groupBy { it.caption }
        val edits = ArrayList<CaptionTextEdit>()
        var count = 0
        var blank = 0
        for (c in lines) {
            // (a place that already reads as the replacement is no change)
            val ms = by[c.id].orEmpty().filter { c.text.substring(it.start, it.end) != with }
            if (ms.isEmpty()) continue
            val after = replaced(c.text, ms, with)
            if (after.isBlank()) { blank++; continue }
            edits += CaptionTextEdit(c.id, c.text, after)
            count += ms.size
        }
        return Plan(edits, count, blank)
    }

    /** Whether every edit starts from the text its caption has [now] (id → text). */
    fun current(edits: List<CaptionTextEdit>, now: Map<Long, String>): Boolean = edits.isNotEmpty() && edits.all { now[it.id] == it.before }
}

/** Where a written line goes, or why it can't go in at the playhead. */
data class CaptionSlot(val start: Float, val length: Float, val problem: CaptionSlotProblem?) {
    val ok get() = problem == null
    val end get() = start + length
}

enum class CaptionSlotProblem {
    /** The playhead stands in a caption on that track. */
    INSIDE_CAPTION,
    /** The next caption on that track starts right away: no room for a line. */
    NO_ROOM,
}

/**
 * How far (frames) [t] can be from the time it stands for: a Float rounds by half its last digit, 0.007 frames an hour
 * in at 60 fps. More than that past a frame is a time between two frames, not a rounding.
 */
private fun frameSlack(t: Float, fps: Double = projectFps): Double = Math.ulp(t) * 0.51 * fps + 1e-6

/** The first project frame that is free after something ending at [end]: the one it ends on, or – between two – the later. */
internal fun freeFrame(end: Float, fps: Double = projectFps): Long = kotlin.math.ceil(end * fps - frameSlack(end, fps)).toLong().coerceAtLeast(0)

/** [freeFrame] as a time: where the playhead snaps and a new line starts after a caption ending at [end]. */
internal fun captionFree(end: Float): Float = (freeFrame(end) / projectFps).toFloat()

/** The first frame that is free after the captions that have ended at [at]; 0 when none has. */
private fun freeFrameAt(lines: List<UiCaption>, at: Float): Long {
    var end = 0f
    for (c in lines) if (c.end <= at && c.end > end) end = c.end
    return freeFrame(end)
}

/**
 * The frame a new line at [at] is saved on: the nearest – but from a caption's own end on, never back into that caption
 * (an end between two frames was rounded down, and the engine refused the line).
 */
internal fun captionNewFrame(lines: List<UiCaption>, at: Float): Long =
    maxOf(Math.round(at * projectFps), freeFrameAt(lines, at))

/** The caption begins after frame [f]. */
internal fun UiCaption.startsAfter(f: Long): Boolean = start * projectFps > f + frameSlack(start)

/** Frame [f] begins in the caption: no new line can start there. */
internal fun UiCaption.takes(f: Long): Boolean = !startsAfter(f) && f < freeFrame(end)

/**
 * A new line at [at] on [track]: [length] long, shortened so it ends where the next caption on the track starts (the
 * engine won't let captions on a track overlap); at least [minLen] of room, else not – and why. [track] null = the
 * track the engine picks (the first visible). At the end of a caption it starts on the first free frame.
 */
fun captionWriteSlot(captions: List<UiCaption>, track: Long?, at: Float, length: Float, minLen: Float): CaptionSlot {
    // every line of the chosen track counts, hidden or not: a hidden track still has its lines, and the engine refused (or
    // shortened) a line the slot had called free; with no track chosen, the engine's pick – the visible lines
    val same = captions.filter { if (track != null) it.track == track else !it.hidden }
    val free = freeFrameAt(same, at)
    val f = maxOf(Math.round(at * projectFps), free)
    if (same.any { it.takes(f) }) return CaptionSlot(at, 0f, CaptionSlotProblem.INSIDE_CAPTION)
    // (as asked – but between a caption's end and the first free frame the room is counted from that frame, also when the
    // time asked for is rounded up to it: the gap was called long enough, and the line saved in it was shorter)
    val start = if (f == free) maxOf(at, (f / projectFps).toFloat()) else at
    val next = same.filter { it.startsAfter(f) }.minOfOrNull { it.start } ?: Float.MAX_VALUE
    val room = next - start
    if (room < minLen - 1e-4f) return CaptionSlot(start, 0f, CaptionSlotProblem.NO_ROOM)
    return CaptionSlot(start, minOf(length, room), null)
}

/**
 * A caption track as SubRip (.srt): its captions in time order, numbered from 1, each "HH:MM:SS,mmm --> HH:MM:SS,mmm"
 * and its text. Times are rounded to the millisecond (an end never before its start); a blank line inside a caption
 * would end its block in SRT, so blank lines in the text are left out. Empty captions are skipped.
 */
object CaptionSrt {
    /**
     * A sequence's captions as an SRT export takes them: shown and hidden tracks alike – hiding a track's burned-in text
     * doesn't make it a track that can't be saved as its own file (the alpha.14 review's B07: the hidden ones were left
     * out, and their track said "nothing to export").
     */
    fun exportable(shown: List<se.gendut.klipp.engine.CaptionSnap>, hidden: List<se.gendut.klipp.engine.CaptionSnap>) =
        (shown + hidden).distinctBy { it.id }

    fun of(captions: List<se.gendut.klipp.engine.CaptionSnap>, track: Long): String = buildString {
        var n = 0
        for (c in captions.filter { it.track == track }.sortedWith(compareBy({ it.start }, { it.id }))) {
            val text = c.text.replace("\r\n", "\n").split('\n').map { it.trimEnd() }.filter { it.isNotBlank() }.joinToString("\n")
            if (text.isEmpty()) continue
            val a = ms(c.start)
            val b = maxOf(a, ms(c.start + c.duration))
            append(++n).append('\n').append(tc(a)).append(" --> ").append(tc(b)).append('\n').append(text).append("\n\n")
        }
    }

    /** How many captions [of] writes for [track]. */
    fun count(captions: List<se.gendut.klipp.engine.CaptionSnap>, track: Long): Int =
        captions.count { it.track == track && it.text.isNotBlank() }

    private fun ms(t: Double): Long = Math.round(t.coerceAtLeast(0.0) * 1000)
    private fun tc(ms: Long): String = "%02d:%02d:%02d,%03d".format(java.util.Locale.ROOT, ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms % 1000)
}
