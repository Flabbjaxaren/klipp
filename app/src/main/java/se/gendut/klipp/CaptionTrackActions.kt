package se.gendut.klipp

/** Duplicate into the following gap without shortening a line or lengthening the project. */
internal fun canDuplicateCaption(state: EditorState, c: UiCaption): Boolean {
    val length = c.end - c.start
    if (length <= 0f || c.text.isBlank()) return false
    val slot = captionWriteSlot(state.captions, c.track, c.end, length, length)
    return slot.ok && slot.start + length <= state.projectEnd + 1e-4f
}

/** Preserve the user's edit target when removing a different row. Prefer the row taking the deleted one's place. */
internal fun captionTrackAfterRemoval(order: List<Long>, selected: Long?, removed: Set<Long>): Long? {
    if (selected !in removed) return selected
    val index = order.indexOf(selected)
    return order.drop(index + 1).firstOrNull { it !in removed } ?: order.lastOrNull { it !in removed }
}
