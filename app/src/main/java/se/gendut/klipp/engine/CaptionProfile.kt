package se.gendut.klipp.engine

/**
 * How automatic captions are divided and timed ([CaptionSegmenter]). Reading speed ([targetCps], [maxCps]) counts
 * characters and spaces, not line breaks or formatting.
 */
data class CaptionProfile(
    /** The longest line, in characters. */
    val maxChars: Int = 37,
    val maxLines: Int = 2,
    val targetCps: Double = 14.0,
    val maxCps: Double = 17.0,
    val minSeconds: Double = 1.0,
    val maxSeconds: Double = 7.0,
    /** Frames left empty between two captions that follow each other directly. */
    val gapFrames: Int = 2,
    /** Move caption edges near a visible cut onto it. */
    val snap: Boolean = true,
    /** Prefer lines of about the same length, the lower one slightly longer. */
    val balance: Boolean = true,
    /** A pause in the speech that is a good place to divide (s). */
    val pause: Double = 0.45,
    /** A pause no caption is held over (s). */
    val longPause: Double = 0.8,
    /** The longest a caption stays after its speech to be read (s). */
    val extension: Double = 0.5,
    /** How near a cut an edge must be to be moved onto it (s). */
    val snapSeconds: Double = 0.16,
) {
    /** The same profile with every value in a range the segmenter can work with. */
    internal fun usable(): CaptionProfile {
        fun Double.ok(def: Double, lo: Double, hi: Double) = if (isFinite()) coerceIn(lo, hi) else def
        val least = minSeconds.ok(1.0, 0.0, 30.0)
        val target = targetCps.ok(14.0, 1.0, 200.0)
        return copy(
            maxChars = maxChars.coerceIn(4, 200), maxLines = maxLines.coerceIn(1, 3),
            targetCps = target, maxCps = maxCps.ok(17.0, 1.0, 200.0).coerceAtLeast(target),
            minSeconds = least, maxSeconds = maxSeconds.ok(7.0, 0.1, 60.0).coerceAtLeast(least),
            gapFrames = gapFrames.coerceIn(0, 30), pause = pause.ok(0.45, 0.05, 60.0), longPause = longPause.ok(0.8, 0.1, 60.0),
            extension = extension.ok(0.5, 0.0, 10.0), snapSeconds = snapSeconds.ok(0.16, 0.0, 1.0),
        )
    }

    companion object {
        val TV = CaptionProfile()
        val SOCIAL = CaptionProfile(24, 2, 16.0, 20.0, 0.7, 4.0)
        val VERBATIM = CaptionProfile(42, 2, 17.0, 21.0, 0.8, 7.0)
    }
}

/** What may be wrong with a finished caption. */
enum class CaptionIssue {
    /** Faster to read than the profile's highest speed. */
    TOO_FAST,
    TOO_SHORT,
    TOO_LONG,
    /** A line longer than the profile's, or more lines. */
    LONG_LINE,
    /** Overlaps the caption before it. */
    OVERLAP,
    /** A line or caption ends between words that belong together. */
    BAD_BREAK,
    /** The word times are unsure, or the caption had to be moved away from its speech. */
    UNSURE_SYNC,
    /** The same words again and again, or a text the recognizer is known to make up. */
    SUSPECT_TEXT,
    /** Doesn't fit in the picture. */
    OUTSIDE_PICTURE,
}

/** A caption worth looking at: its place in [CaptionReport.lines], its start (s) and what was found. */
data class CaptionProblem(val index: Int, val start: Double, val issues: Set<CaptionIssue>)

/**
 * Finished captions. [review]: the starts (s) of those with something to check, [problems] says what. [averageCps]:
 * all characters over all time on screen.
 */
data class CaptionReport(
    val lines: List<SpeechLine>,
    val review: List<Double>,
    val averageCps: Double,
    val problems: List<CaptionProblem> = emptyList(),
)
