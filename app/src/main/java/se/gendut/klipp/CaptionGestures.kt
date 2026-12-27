package se.gendut.klipp

import kotlin.math.abs

/*
 * The caption lane's gestures as pure steps (Timeline.kt draws them and reads the finger): a swipe down cuts a caption,
 * a drag over the neighbour's middle swaps the two texts, a double tap opens the caption for writing.
 */

/** A swipe-down cut being shown: caption [id] in two at [at], with the text of each part; [on] false = taken back. */
internal data class CaptionCut(val id: Long, val at: Float, val left: String, val right: String, val on: Boolean = true)

/** The last tap on a caption: which one, where the finger was (px) and when it lifted (ms). */
internal data class CaptionTap(val id: Long, val x: Float, val y: Float, val upAt: Long)

/** A tap on an empty stretch of Write's lane: the playhead went to [at] (the magnet counted in), the finger was at [touched] (s). */
internal class GapTap(val tap: CaptionTap, val at: Float, val touched: Float)

/**
 * The caption a second tap opens: the one the first tap was on – that tap moves the playhead, and with it the timeline,
 * so another caption may lie under the finger by now. Null when it is no double tap: too soon (a bounce) or too late
 * after [last], or further from it than [reach] px.
 */
internal fun captionDoubleTap(last: CaptionTap?, downAt: Long, x: Float, y: Float, soonest: Long, latest: Long, reach: Float): Long? =
    last?.takeIf { downAt - it.upAt in soonest..latest && abs(x - it.x) <= reach && abs(y - it.y) <= reach }?.id

/**
 * Where a cut at [t] lands in [c]: on a whole frame with at least a frame on each side, on the playhead when that is
 * within [reach] seconds and inside the caption. Null: the caption is too short to cut.
 */
internal fun captionCutAt(c: UiCaption, t: Float, playhead: Float?, reach: Float): Float? {
    val lo = snapFrame(c.start) + FRAME
    val hi = snapFrame(c.end) - FRAME
    if (hi < lo - FRAME / 2) return null
    val at = playhead?.takeIf { abs(it - t) <= reach && it > lo - FRAME / 2 && it < hi + FRAME / 2 } ?: t
    return snapFrame(at).coerceInSafe(lo, hi)
}

private val captionWord = Regex("\\S+")

/** Number of complete words before a collapsed caret in a word gap. */
internal fun captionCaretGap(text: String, offset: Int): Int? {
    if (offset !in 1 until text.length) return null
    var count = 0
    for (word in captionWord.findAll(text)) {
        if (word.range.first >= offset) return count.takeIf { it > 0 }
        if (word.range.last >= offset) return null
        count++
    }
    return null
}

/** Word identity determines the two texts. Rounding affects only their shared frame. */
internal fun captionCaretCut(text: String, gap: Int, start: Double, end: Double, fps: Double,
                             starts: List<Double>?): Pair<Long, Pair<String, String>>? {
    val words = captionWord.findAll(text).map { it.range.first }.toList()
    if (gap !in 1 until words.size || fps <= 0.0 || !fps.isFinite()) return null
    val lo = Math.round(start * fps) + 1
    val hi = Math.round(end * fps) - 1
    if (lo > hi) return null
    val pos = words[gap]
    val at = starts?.takeIf { it.size == words.size }?.get(gap)?.takeIf { it > start && it < end }
        ?: (start + (end - start) * (pos - words.first()) / (text.trimEnd().length - words.first()))
    return Math.round(at * fps).coerceIn(lo, hi) to (text.take(pos).trim() to text.drop(pos).trim())
}

/** Whether [text] can be divided between two captions: it has at least two words. The one rule for every way to split. */
internal fun captionCanSplit(text: String): Boolean = captionWord.findAll(text).take(2).count() == 2

/**
 * How near (dp) the finger must come back to where it went down for a caption drag to be taken back: there the caption's
 * own place wins over everything it could snap to. Less than the snap's reach, so a snap just beside is still within reach.
 */
internal const val CAPTION_HOME_DP = 6

/**
 * [text], shown from [start] to [end], divided where it is cut at [at]: the words that have begun by then stay in the
 * first part. [starts] = when each word is spoken; without it the cut goes to the word gap nearest the same share of the
 * text. Each part gets at least a word, and line breaks inside a part stay; a single word can't be divided and stays in both.
 */
internal fun captionSplitText(text: String, start: Double, end: Double, at: Double, starts: List<Double>? = null): Pair<String, String> {
    val words = captionWord.findAll(text).map { it.range.first }.toList()
    if (words.size < 2) return text to text
    val first = if (starts != null && starts.size == words.size) starts.count { it < at - 5e-4 }.coerceIn(1, words.size - 1)
    else {
        val from = words.first()
        val share = ((at - start) / (end - start).coerceAtLeast(1e-6)).coerceIn(0.0, 1.0)
        val place = from + share * (text.trimEnd().length - from)
        (1 until words.size).minByOrNull { abs(words[it] - place) } ?: 1
    }
    return text.substring(0, words[first]).trim() to text.substring(words[first]).trim()
}

/** [a] and [b] with each other's text: their times stay, and so does the sound. */
internal fun captionSwapEdits(a: UiCaption, b: UiCaption): List<CaptionTextEdit> =
    listOf(CaptionTextEdit(a.id, a.text, b.text), CaptionTextEdit(b.id, b.text, a.text))

/**
 * The neighbour on its track that [c] swaps texts with when the finger dragging it is at [finger] (s): the one whose
 * middle the finger has passed. The finger must also be [reach] seconds into it – the middle of a very short caption is
 * passed by any small overshoot. [held] = the one it already swaps with: let go only [back] seconds before that line, so
 * a trembling finger doesn't flicker. Null: an ordinary move (also when both texts are the same).
 */
internal fun captionSwapTarget(c: UiCaption, all: List<UiCaption>, finger: Float, reach: Float, held: Long? = null, back: Float = 0f): UiCaption? {
    fun past(n: UiCaption, by: Float) = n.text != c.text && by >= if (n.id == held) -back else 0f
    captionAfter(c, all)?.takeIf { it.start >= c.end - 1e-3f }?.let { n ->
        if (past(n, finger - maxOf((n.start + n.end) / 2, n.start + reach))) return n
    }
    return all.filter { it.track == c.track && it.id != c.id && it.end <= c.start + 1e-3f }.maxByOrNull { it.end }
        ?.takeIf { n -> past(n, minOf((n.start + n.end) / 2, n.end - reach) - finger) }
}

/** In Write the picture must stay in the selected part. The end frame belongs to the next caption. */
internal fun captionPictureAt(at: Float, start: Float, end: Float): Float =
    at.coerceIn(start, maxOf(start, snapFrame(end - FRAME)))

internal fun finishCaptionSplit(state: EditorState, before: UiCaption, at: Float) {
    if (!state.editingCaption || state.selectedCaption != before.id || state.playing || state.scrubbing || state.playhead != at) return
    val left = state.captions.firstOrNull { it.id == before.id } ?: return
    if (left.start != before.start || left.end >= before.end || snapFrame(left.end) != snapFrame(at)) return
    state.playhead = captionPictureAt(at, left.start, left.end)
}
