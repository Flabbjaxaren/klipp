package se.gendut.klipp.engine

import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The live preview's margin, measured while it plays: every frame the main player's chain shows is checked against the
 * time it was to be shown (the effect chain's frame hook, after the frame went to the screen). A frame drawn after that
 * time, shown "at once" or dropped as late, is a frame the phone did not keep up with.
 *
 * When playback stops, the pre-render chunks of the stretch played that had such frames are marked as too slow to play
 * live ([RenderCache.markSlow]): they are rendered ahead like transitions and shown red on the render bar until then.
 * The preview's quality never changes – the parts that don't keep up play from finished files instead.
 *
 * Pure apart from the hook; [lateIn] is tested.
 */
object PlaybackMargin {
    /** After play the first frames are left out (the start's own latency, not the material's). */
    private const val SETTLE_NS = 300_000_000L

    /** A chunk is too slow with this many late frames in one playback, or one dropped. */
    const val LATE_FRAMES = 2

    data class Frame(val ptsUs: Long, val dropped: Boolean, val timeline: Boolean = false)

    // Each run owns its queue. A GL callback finishing after pause cannot
    // attribute a late frame to the next project or playback run.
    private class Run(val since: Long) {
        val late = ConcurrentLinkedQueue<Frame>()
    }
    @Volatile private var run: Run? = null

    fun onFrame(ptsUs: Long, presentNs: Long, dropped: Boolean) {
        val r = run ?: return
        val now = System.nanoTime()
        if (now >= r.since && (dropped || presentNs < 0 || now > presentNs))
            r.late.add(Frame(ptsUs, dropped))
    }

    // A missed texture update is a hint, not proof of a dropped display frame.
    // Require repeated observations in the same chunk just like late frames.
    fun onLayerGap(timelineUs: Long) {
        val r = run ?: return
        if (System.nanoTime() >= r.since) r.late.add(Frame(timelineUs, dropped = false, timeline = true))
    }

    // Substituting only half of a short upper shot adds a decoder switch
    // inside it. Include the immediate neighbor across a continuous segment,
    // never a whole track or a different shot. Keep the extra work bounded.
    internal fun withLayerNeighbors(chunks: List<RenderCache.Chunk>, slow: Set<String>, upper: List<Layer>): Set<String> {
        if (upper.isEmpty() || slow.isEmpty()) return slow
        val keys = slow.toMutableSet()
        for (i in 1 until chunks.size) {
            val left = chunks[i - 1]
            val right = chunks[i]
            if ((left.hash in slow) == (right.hash in slow)) continue
            if (right.b - left.a > RenderCache.MAX_CHUNK || kotlin.math.abs(left.b - right.a) > Layer.EDGE) continue
            if (upper.any { layer ->
                    val seg = layer.at(right.a)
                    seg != null && seg.start < right.a - Layer.EDGE && seg.src is SegSrc.Media
                }) {
                keys.add(left.hash)
                keys.add(right.hash)
            }
        }
        return keys
    }

    fun begin() { run = Run(System.nanoTime() + SETTLE_NS) }
    fun end(): List<Frame> {
        val r = run ?: return emptyList()
        run = null
        return r.late.toList()
    }

    /**
     * The chunks ([a, b) in timeline seconds, with their keys) that had too many late frames: [late] in the composition's
     * time, which starts at [originUs] on the timeline.
     */
    fun lateIn(chunks: List<Triple<Double, Double, String>>, late: List<Frame>, originUs: Long): Set<String> {
        if (late.isEmpty() || chunks.isEmpty()) return emptySet()
        // Pause runs on the UI thread. Index once even if many chunks were
        // played. Layer and GL observations may arrive out of timeline order.
        fun time(f: Frame) = (if (f.timeline) f.ptsUs else f.ptsUs + originUs) / 1e6
        val frames = late.sortedBy(::time)
        val slow = mutableSetOf<String>()
        for ((a, b, key) in chunks) {
            var lo = 0
            var hi = frames.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (time(frames[mid]) < a) lo = mid + 1 else hi = mid
            }
            var count = 0
            while (lo < frames.size && time(frames[lo]) < b) {
                if (frames[lo++].dropped || ++count >= LATE_FRAMES) {
                    slow.add(key)
                    break
                }
            }
        }
        return slow
    }
}

/**
 * The effect chain's one frame hook: the cut trace (when it runs) and the playback margin (always, cheap).
 */
object FrameHook {
    // Layer chains can output more frames than the main chain, especially
    // over synthetic gaps. Identify the program by its actual output surface.
    @Volatile var monitor: android.view.Surface? = null

    /** The last frame drawn into the monitor's surface: its number (since the app started) and the size it was drawn at. */
    class Drawn(val count: Long, val width: Int, val height: Int)
    @Volatile var drawn: Drawn? = null
        private set

    fun install() {
        androidx.media3.effect.KlippPrecision.frameTrace = object : androidx.media3.effect.KlippPrecision.FrameTrace {
            override fun onFrame(output: android.view.Surface?, chain: Int, ptsUs: Long, presentNs: Long, dropped: Boolean) {
                if (CutTrace.on) CutTrace.log("gl", "chain=$chain pts=$ptsUs ${if (dropped) "DROPPED" else "present=$presentNs"} thread=${Thread.currentThread().name}")
                if (output != null && output === monitor) PlaybackMargin.onFrame(ptsUs, presentNs, dropped)
            }
            override fun onDrawn(output: android.view.Surface, width: Int, height: Int) {
                if (output === monitor) drawn = Drawn((drawn?.count ?: 0) + 1, width, height)
            }
        }
    }
}
