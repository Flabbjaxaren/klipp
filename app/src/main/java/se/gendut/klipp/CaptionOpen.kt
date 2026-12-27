package se.gendut.klipp

/**
 * Opens caption [id] in Write from the timeline (Edit, a double tap): the one way in for both. [keyboard]: the field takes
 * the keyboard at once, the cursor after the text. False when the caption wasn't opened – it is gone, or a new line not
 * saved yet is in the way: that line is then shown, and said to be what must be saved or thrown away first.
 * Write goes back to the timeline – or, when it was open already, to where it was opened from.
 */
internal fun openCaptionWrite(state: EditorState, id: Long, keyboard: Boolean): Boolean = openCaptionWrite(state, id, keyboard, null)

/** As above, from [from]: the part of the captions sheet that Write goes back to. */
internal fun openCaptionWrite(state: EditorState, id: Long, keyboard: Boolean, from: CaptionsPart?): Boolean {
    val c = state.captions.firstOrNull { it.id == id } ?: return false
    val w = state.captionWrite
    val back = if (from != null || !state.captionWriteShown) from else w.back
    if (state.captionDraft.isNotBlank()) {
        resumeCaptionDraft(state)
        w.back = back
        state.onNotice?.invoke(Str.t(R.string.caption_write_unsaved_first))
        return false
    }
    showCaptionInWrite(state, c, keyboard)
    w.back = back
    return true
}

/** How much before its edge a caption counts as begun or ended (s): the monitor's own margin. */
private const val CAPTION_EDGE_S = 5e-4

/**
 * The picture at the playhead has [c] (if its track is shown): by the edges the monitor draws it by, not its own times –
 * with an edge between two frames Write opened the caption before the one seen. On the film's end itself there is none: a
 * new line can be written there. [t]: the monitor's time, given when many are asked about.
 */
internal fun EditorState.pictureHas(c: UiCaption, t: Double = monitorTime()): Boolean =
    t >= (c.shown?.start ?: playheadSec(c.start)) - CAPTION_EDGE_S && t < (c.shown?.end ?: playheadSec(c.end)) - CAPTION_EDGE_S &&
        playhead < projectEnd - 1e-4f

/** The caption on [track] (null: on any) at the playhead, as the monitor shows it. [except]: this one doesn't count. */
internal fun EditorState.captionInPicture(track: Long?, except: Long? = null): UiCaption? {
    val t = monitorTime()
    return captions.firstOrNull { (track == null || it.track == track) && it.id != except && pictureHas(it, t) }
}

/** The Write tab: the line not saved yet, else the caption at the playhead, else the gap it stands in. */
internal fun openCaptionWriteHere(state: EditorState, from: CaptionsPart?) {
    val track = captionEditTrack(state, state.props?.captionTracks.orEmpty())
    // (stopped first: a standing monitor goes by whole frames)
    state.playing = false
    val here = state.captionInPicture(track)
    // (the sheet's track, not that of a caption still selected under it)
    state.clearSelection()
    when {
        state.captionDraft.isNotBlank() -> resumeCaptionDraft(state)
        here != null -> showCaptionInWrite(state, here)
        else -> showGapInWrite(state)
    }
    state.captionWrite.back = from
}
