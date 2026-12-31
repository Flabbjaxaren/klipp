package se.gendut.klipp.engine

/**
 * Test builds (the bridge): the timeline's frame rule as it runs – every frame's time into the rule ([FrameRateEffect],
 * the composition's µs as Media3 gives them), the segment it counted it in and that segment's start, the slot it found
 * and the time it gave (or that it dropped the frame) – and the plan each build gave the rule (its segment starts, the
 * items' clipping as Media3 got it). µs as they are, nothing rounded. Only read: the rule decides as without it.
 */
object TauTrace {
    @Volatile var on = false
        private set

    private val lock = Any()
    private val lines = ArrayList<String>()
    /** Lines dropped from the front (the buffer keeps [MAX]). */
    private var dropped = 0

    private const val MAX = 400_000

    /** Media3's own times (525: the preview renderer's streams and frames, the export's items and decoded frames) go here too. */
    private val media3 = androidx.media3.transformer.KlippTimeTrace.Sink { log(it) }

    fun start() {
        synchronized(lock) { lines.clear(); dropped = 0 }
        on = true
        androidx.media3.transformer.KlippTimeTrace.sink = media3
    }
    fun stop() {
        on = false
        androidx.media3.transformer.KlippTimeTrace.sink = null
    }

    fun log(line: String) {
        if (!on) return
        synchronized(lock) {
            if (lines.size >= MAX) { lines.subList(0, MAX / 10).clear(); dropped += MAX / 10 }
            lines.add(line)
        }
    }

    /** Lines from number [from] (counted from the trace's start) on, at most [max]; and the number after the last. */
    fun read(from: Int, max: Int): Pair<List<String>, Int> = synchronized(lock) {
        val i = (from.coerceAtLeast(0) - dropped).coerceAtLeast(0)
        val part = if (i >= lines.size) emptyList() else lines.subList(i, i + max.coerceIn(0, lines.size - i)).toList()
        part to (dropped + i + part.size)
    }
}
