package se.gendut.klipp.engine

import kotlin.math.abs

/** Where the picture changes on the timeline, for captions to begin and end at. */
object CaptionCuts {
    private const val EPS = 5e-4
    /** A transition longer than this has no one frame where the picture changes (s). */
    private const val SOFT = 0.25

    private class Shot(val clip: ClipSnap, val track: TrackSnap)

    /**
     * The visible cuts of [q] (s, rising). The picture at a moment is the topmost clip that fills the frame, or without one
     * the lowest shown: a cut under a covering clip, a title or a small picture coming and going are none. Nor are hidden
     * tracks, clips turned off, a clip merely split in two, cuts drawn out by a transition, and the audio's own edges
     * (sound that begins before its picture or goes on after it).
     */
    fun visible(q: SequenceSnap): List<Double> {
        val tracks = q.video.filter { it.enabled }.map { t -> t to t.clips.filter { shown(it) }.sortedBy { it.start } }.filter { it.second.isNotEmpty() }
        val edges = tracks.flatMap { (_, clips) -> clips.flatMap { listOf(it.start, it.end) } }.sorted()
        if (edges.isEmpty()) return emptyList()
        val at = IntArray(tracks.size)
        fun shotAt(t: Double): Shot? {
            var lowest: Shot? = null
            var filling: Shot? = null
            for ((k, x) in tracks.withIndex()) {
                val (track, clips) = x
                while (at[k] < clips.size && clips[at[k]].end <= t) at[k]++
                val c = clips.getOrNull(at[k])?.takeIf { it.start <= t } ?: continue
                val s = Shot(c, track)
                if (lowest == null) lowest = s
                if (fills(c, q)) filling = s
            }
            return filling ?: lowest
        }
        val out = ArrayList<Double>()
        var before: Shot? = null
        var i = 0
        while (i < edges.size) {
            // (edges within a hair of each other are one)
            var j = i
            while (j + 1 < edges.size && edges[j + 1] - edges[j] < EPS) j++
            val t = edges[i]
            val next = edges.getOrNull(j + 1)
            val now = if (next == null) null else shotAt((edges[j] + next) / 2)
            if (t > EPS && (q.duration <= 0.0 || t < q.duration - EPS) && changes(before, now) && !soft(before, t) && !soft(now, t)) out += t
            before = now
            i = j + 1
        }
        return out
    }

    private fun shown(c: ClipSnap) = c.enabled && c.text == null && c.start.isFinite() && c.duration.isFinite() && c.duration > EPS && (c.opacity > 0.01 || c.hasOpacity && c.kf.containsKey(KfKeys.OPACITY))

    /** Fills the frame, as far as the timeline tells: opaque, upright, not made smaller or moved aside. */
    private fun fills(c: ClipSnap, q: SequenceSnap): Boolean {
        if (c.hasOpacity || c.scale < 99.99 || abs(c.rotation) > 0.01) return false
        return c.animatedMotion || !c.copy(scale = 100.0).hasMotion(q.width, q.height)
    }

    private fun changes(a: Shot?, b: Shot?): Boolean {
        if (a == null || b == null) return a !== b
        val x = a.clip; val y = b.clip
        if (x.id == y.id) return false
        // split without anything taken away: the picture runs on
        val runsOn = x.item == y.item && x.reverse == y.reverse && x.hold == y.hold && abs(x.speed - y.speed) < 1e-6 &&
            abs(x.end - y.start) < EPS && abs(x.sourceAt(x.end) - y.sourceAt(y.start)) < 2e-3 &&
            x.x == y.x && x.y == y.y && x.scale == y.scale && x.rotation == y.rotation
        return !runsOn
    }

    /** The clip comes or goes in a transition over [t]. */
    private fun soft(s: Shot?, t: Double) = s != null && s.track.transitions.any {
        (it.from == s.clip.id || it.to == s.clip.id) && it.duration > SOFT && t >= it.start - EPS && t <= it.end + EPS
    }
}
