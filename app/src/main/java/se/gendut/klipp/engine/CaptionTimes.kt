package se.gendut.klipp.engine

/** How a clip's length changed: its start trimmed, its end trimmed, or its speed. */
enum class Ripple { START, END, SPEED }

/**
 * Where the captions stand once some of them have moved, in frames. The engine moves a caption only as far as its
 * neighbours let it, and refuses a place that is taken: after an edit that shortened a clip, the captions after it stopped
 * against one that hung over the new edge and were out of step with the speech from there on. Here every caption gets the
 * start it is to have, and one still being shown when the next begins ends there.
 */
object CaptionTimes {
    data class Cap(val id: Long, val track: Long, val start: Long, val end: Long)

    /** [times]: new start and end of the captions that change. [gone]: those of [Fit.cut] with no place left. */
    data class Fit(val times: Map<Long, Pair<Long, Long>>, val gone: Set<Long>)

    /**
     * [all] with [want]'s start and end. [cut]: captions whose words the edit took away – they stand only where the others
     * leave room. null: two captions would begin on the same frame, which no shortening mends.
     */
    fun fit(all: List<Cap>, want: Map<Long, Pair<Long, Long>>, cut: Set<Long> = emptySet()): Fit? {
        val times = HashMap<Long, Pair<Long, Long>>()
        val gone = HashSet<Long>()
        for ((_, caps) in all.groupBy { it.track }) {
            if (caps.none { it.id in want }) continue
            val now = caps.map { c -> want[c.id]?.let { (s, e) -> s.coerceAtLeast(0L).let { a -> c.copy(start = a, end = maxOf(e, a + 1)) } } ?: c }
            val placed = now.filter { it.id !in cut }.sortedBy { it.start }.toMutableList()
            for (i in 0 until placed.size - 1) {
                if (placed[i].end <= placed[i + 1].start) continue
                // (two that lay so before, within a frame of each other, and stand: not this edit's)
                if (placed[i].id !in want && placed[i + 1].id !in want) continue
                if (placed[i].start == placed[i + 1].start) return null
                placed[i] = placed[i].copy(end = placed[i + 1].start)
            }
            // (the latest first: of several put on the same frame, the one whose words come next)
            for (c in now.filter { it.id in cut }.sortedByDescending { c -> caps.first { it.id == c.id }.start }) {
                val room = placed.filter { it.start > c.start }.minOfOrNull { it.start } ?: Long.MAX_VALUE
                if (placed.any { c.start >= it.start && c.start < it.end }) { gone += c.id; continue }
                placed += c.copy(end = minOf(c.end, room))
            }
            val was = caps.associateBy { it.id }
            for (c in placed) was.getValue(c.id).let { if (it.start != c.start || it.end != c.end) times[c.id] = c.start to c.end }
        }
        return Fit(times, gone)
    }

    /**
     * A clip from [a] to [e0] now ends at [e1], and what follows moved with its end (frames): the new times of [all] and
     * the captions that give way, for [fit]. The captions after the clip go along. The clip's own: a trimmed START moves
     * the rest of the clip, so they go with it, and those over what was cut away give way; at a trimmed END those over the
     * part cut away do; at another SPEED no words are gone – they are drawn together with the clip when they would
     * otherwise be in the way of the ones after it.
     */
    fun ripple(all: List<Cap>, a: Long, e0: Long, e1: Long, how: Ripple): Pair<Map<Long, Pair<Long, Long>>, Set<Long>> {
        val f = e1 - e0
        if (f == 0L) return emptyMap<Long, Pair<Long, Long>>() to emptySet()
        val after = all.filter { it.start >= e0 }.associate { it.id to (it.start + f to it.end + f) }
        val inside = all.filter { it.start in a until e0 }
        return when (how) {
            Ripple.START -> {
                val (cut, stay) = inside.partition { it.start + f < a }
                (after + stay.associate { it.id to (it.start + f to it.end + f) } +
                    // (one still being said at the new start: the rest of it)
                    cut.filter { it.end + f > a }.associate { it.id to (a to it.end + f) }) to cut.mapTo(HashSet()) { it.id }
            }
            Ripple.END -> after to (if (f > 0) emptySet() else inside.filter { it.start >= e1 }.mapTo(HashSet()) { it.id })
            Ripple.SPEED -> {
                if (f > 0) return after to emptySet()
                // (each caption track by itself: a hidden language's captions don't move the shown one's)
                val tight = inside.filter { minOf(it.end, e0) > e1 }.map { it.track }.filter { t -> all.any { it.track == t && it.id in after } }.toSet()
                val k = (e1 - a).toDouble() / (e0 - a).coerceAtLeast(1L)
                fun drawn(t: Long) = a + Math.round((t - a) * k)
                after + inside.filter { it.track in tight }.associate { it.id to (drawn(it.start) to if (it.end <= e0) drawn(it.end) else it.end + f) } to emptySet()
            }
        }
    }
}
