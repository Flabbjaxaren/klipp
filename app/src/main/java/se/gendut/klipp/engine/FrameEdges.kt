package se.gendut.klipp.engine

import kotlin.math.abs

/**
 * The video clips' edges on the project's frames, for what is shown and exported ([playable]) – the timeline keeps its
 * own times. A changed speed, another project frame rate or a file whose length isn't whole frames ends a clip between
 * two frames, while the next one starts on a frame: the sliver between them was played and exported as a black frame, and
 * the clip after it lost one (measured: a clip starting 4 ms after its frame, 30 fps).
 *
 * An edge moves at most half a frame, each for itself, so nothing adds up and the sound stays where it is. The clip starts
 * with the same source frame, and never reads a frame past its out point: its last frame lies less than its length in.
 * Left as they are: the edges of a transition (its own times go by them), the film's end (its length goes by it) and a
 * clip too short to reach another frame (with its neighbours' edges there).
 */
internal object FrameEdges {
    /** Closer than this is on the frame: the engine's times as decimals, the player's whole microseconds. */
    private const val ON_FRAME_S = 2e-6

    fun of(q: SequenceSnap, fps: Double): SequenceSnap {
        if (!fps.isFinite() || fps < 1.0) return q
        // (asked for on every recomposition: the same timeline gets the same answer)
        last?.let { if (it.from === q && it.fps == fps) return it.to }
        val video = q.video.map { track(it, fps, q.duration) }
        val to = if (video.indices.all { video[it] === q.video[it] }) q else q.copy(video = video)
        last = Done(q, fps, to)
        return to
    }

    private class Done(val from: SequenceSnap, val fps: Double, val to: SequenceSnap)
    @Volatile private var last: Done? = null

    private fun track(t: TrackSnap, fps: Double, filmEnd: Double): TrackSnap {
        fun slot(s: Double) = Math.round(s * fps)
        fun on(s: Double) = abs(slot(s) / fps - s) <= ON_FRAME_S
        if (t.clips.all { it.text != null || on(it.start) && on(it.end) }) return t
        // (by frame, not by clip: the clip on the other side of the same edge has to keep to it as well)
        val kept = HashSet<Long>()
        val to = t.transitions.mapNotNullTo(HashSet()) { it.to }
        val from = t.transitions.mapNotNullTo(HashSet()) { it.from }
        for (c in t.clips) {
            if (c.id in to || slot(c.start) == slot(c.end)) kept += slot(c.start)
            if (c.id in from) kept += slot(c.end)
        }
        fun edge(s: Double) = if (on(s) || slot(s) in kept || abs(filmEnd - s) * fps < 0.5) s else slot(s) / fps
        return t.copy(clips = t.clips.map { c ->
            if (c.text != null) return@map c
            val a = edge(c.start)
            val b = edge(c.end)
            if (a == c.start && b == c.end || b - a <= ON_FRAME_S) return@map c
            val length = b - a
            // (a clip played backwards starts at its source out point: that is the frame it keeps)
            val sourceIn = if (c.reverse && c.hold == null) (c.sourceIn + (c.duration - length) * abs(c.speed)).coerceAtLeast(0.0) else c.sourceIn
            c.copy(start = a, duration = length, sourceIn = sourceIn)
        })
    }
}
