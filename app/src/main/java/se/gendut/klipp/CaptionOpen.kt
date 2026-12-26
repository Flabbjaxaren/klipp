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

/** The Write tab: the line not saved yet, else the caption at the playhead, else the gap it stands in. */
internal fun openCaptionWriteHere(state: EditorState, from: CaptionsPart?) {
    val track = captionEditTrack(state, state.props?.captionTracks.orEmpty())
    val here = state.captions.firstOrNull { (track == null || it.track == track) && state.playhead >= it.start - 1e-4f && state.playhead < it.end - 1e-4f }
    state.playing = false
    // (the sheet's track, not that of a caption still selected under it)
    state.clearSelection()
    when {
        state.captionDraft.isNotBlank() -> resumeCaptionDraft(state)
        here != null -> showCaptionInWrite(state, here)
        else -> showGapInWrite(state)
    }
    state.captionWrite.back = from
}
