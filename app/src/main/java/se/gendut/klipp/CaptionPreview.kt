package se.gendut.klipp

/** A single listen on the project clock. No change to the user's loop or in/out points. */
internal class CaptionPreview(caption: UiCaption, limit: Float, fps: Double, val project: Any?) {
    var id = caption.id
        private set
    /** The new line listened to ([NEW_LINE]) has been saved as caption [now]: the same listen, of that one. */
    fun saved(now: Long) { if (id == NEW_LINE) id = now }
    private val first = caption.start
    private val last = caption.end
    // Round the context separately. Adding 300 ms to a Float first gives different
    // numbers of frames before and after identical lines at 25 fps.
    private val context = kotlin.math.ceil(0.3 * fps - 1e-8).toLong()
    val returnTime = (freeFrame(first, fps) / fps).takeIf { it < last && it < limit } ?: playheadSec(first, fps)
    val start = (returnTime - context / fps).coerceAtLeast(0.0).toFloat()
    val end = minOf(freeFrame(last, fps) + context, Math.round(limit * fps)) / fps

    fun progress(position: Float) = ((position - first) / (last - first)).coerceIn(0f, 1f)
}

/** The id of a line being written that isn't in the project yet. No caption of the engine's has it. */
internal const val NEW_LINE = Long.MIN_VALUE

/** The new line at its place, for what shows or plays it as a caption. [text]: read only by what writes it out. */
internal fun EditorState.newLine(text: String = ""): UiCaption? =
    if (!captionWriteShown || selectedCaption != null || !captionWrite.empty) null
    else captionWrite.draft?.let { UiCaption(NEW_LINE, it.start, it.end, text, track = captionWrite.track ?: NEW_LINE) }

/** What Play listens to while a text is typed: its caption, or the new line's place in the film. */
internal fun EditorState.captionToPlay(): UiCaption? {
    if (!captionWriteShown || !typingInPanel) return null
    newLine()?.let { return it }
    val id = selectedCaption ?: return null
    return captions.firstOrNull { it.id == id && it.end > it.start }
}

internal fun EditorState.transportPlay(wholeTimeline: Boolean = false) {
    captionWrite.switchRequest = null
    if (playing) {
        playing = false
        return
    }
    val caption = if (wholeTimeline) null else captionToPlay()
    val limit = projectEnd
    if (caption != null) {
        val preview = CaptionPreview(caption, limit, projectFps, captionWrite.project)
        if (preview.end <= preview.start) return
        captionPreview = preview
        playhead = preview.start
    } else if (playhead >= limit - 0.05f) playhead = 0f
    playing = true
}

/** Return to the edited line only on natural completion. Never seek over a user's scrub. */
internal fun EditorState.finishCaptionPreview(position: Double, ended: Boolean = false): Boolean {
    val preview = captionPreview ?: return false
    if (!ended && position < preview.end) return false
    playhead = minOf(preview.returnTime.toFloat(), projectEnd)
    playing = false
    return true
}

/** A natural stop already paused the mixer at the end of the listen. Consume exactly
 * one ensuing idle transition, unless the player has started again in the meantime. */
internal class CaptionReturn {
    private var paused = false
    fun starting() { paused = false }

    fun finish(position: Double, pause: (Double) -> Unit, returnToText: () -> Unit) {
        pause(position)
        paused = true
        returnToText()
    }

    fun alreadyPaused(wantsPlayback: Boolean): Boolean {
        val skip = paused && !wantsPlayback
        paused = false
        return skip
    }
}
