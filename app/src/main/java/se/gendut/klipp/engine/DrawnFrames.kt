package se.gendut.klipp.engine

/**
 * The main player's pictures by when the chain had finished drawing them and queued them for the surface – unlike
 * [se.gendut.klipp.ReleasedFrames], whose time is when a frame is meant to be shown: with a new clip's effects just built
 * the drawing comes tens of milliseconds after.
 */
class DrawnFrames {
    private val us = LongArray(16)
    private val at = LongArray(16)
    private var n = 0

    /** The picture at [timelineUs] was finished at [doneNs] (System.nanoTime). */
    @Synchronized fun add(timelineUs: Long, doneNs: Long) { us[n % 16] = timelineUs; at[n % 16] = doneNs; n++ }
    @Synchronized fun clear() { n = 0 }

    /** The last picture finished no later than [byNs] (timeline µs); null = none. */
    @Synchronized fun latest(byNs: Long): Long? {
        for (k in 1..minOf(n, 16)) { val j = (n - k) % 16; if (at[j] <= byNs) return us[j] }
        return null
    }
}
