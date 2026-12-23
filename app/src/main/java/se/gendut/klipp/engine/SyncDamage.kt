package se.gendut.klipp.engine

/** What moving clips into sync did to the others: whether one was covered by a clip put on top of it. */
internal object SyncDamage {
    /** The name of the first clip that is gone or was cut shorter between [before] and [after]; null: none was. */
    fun first(before: SequenceSnap?, after: SequenceSnap?, fps: Double): String? {
        if (before == null || after == null) return null
        // (a clip put on the frame grid at its new place may change by a frame)
        val frame = 1.5 / fps.coerceAtLeast(1.0)
        val now = (after.video + after.audio).flatMap { it.clips }.associateBy { it.id }
        return (before.video + before.audio).flatMap { it.clips }.firstOrNull { c ->
            val n = now[c.id]
            n == null || n.duration < c.duration - frame
        }?.name
    }
}
