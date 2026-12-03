package se.gendut.klipp.engine

import kotlin.math.abs

/**
 * The pieces an edit cut off existing clips. The engine cuts a clip in two for more than the razor: an insert at the
 * playhead (from the source, a paste) cuts every clip that lies across it, an overwrite or a removed stretch in the
 * middle of a clip leaves its two ends. The piece before the cut keeps the clip's id; the one after gets a new id –
 * and what the app keeps per clip id beside the engine (the grade with its nodes, the key, mask and blend, the
 * stabilization, a title's following) was not handed on to it except where the razor's own code did so: the second
 * half of a graded clip came out ungraded after an insert in its middle, the second half of a keyed clip unkeyed.
 *
 * Found from the timeline before and after, whatever the edit: a new clip is a piece of the clip
 * - on the same track, of the same file, at the same speed and direction (and the same held frame),
 * - whose stretch of the file contained the new clip's, and
 * - which no longer holds any of that stretch itself (it was shortened, or is gone): a clip that still plays that part
 *   of the file was not cut there – the new clip is then the same file put on the timeline once more (from the source),
 *   a clip of its own.
 * Where two new clips of one file hold the same part of it (the file inserted from the source into the middle of its
 * own clip), the piece is the one that carries on where the clip now ends, or lies where the clip had it.
 */
object SplitTails {
    private const val EPS = 2e-3

    private fun ClipSnap.srcEnd() = sourceIn + duration * abs(speed)
    private fun ClipSnap.overlaps(o: ClipSnap) = sourceIn < o.srcEnd() - EPS && o.sourceIn < srcEnd() - EPS
    /** The file's time at the timeline's zero: the same for every piece of a clip that has not moved. */
    private fun ClipSnap.zero() = if (reverse) srcEnd() + start * abs(speed) else sourceIn - start * abs(speed)

    /** New clip id → the id of the clip it was cut from. [fresh]: the ids the edit made. */
    fun of(before: List<TrackSnap>, after: List<TrackSnap>, fresh: Collection<Long>): Map<Long, Long> {
        if (fresh.isEmpty()) return emptyMap()
        val new = fresh.toSet()
        val out = HashMap<Long, Long>()
        val nowById = after.flatMap { it.clips }.associateBy { it.id }
        for (t in after) {
            val was = before.firstOrNull { it.id == t.id }?.clips ?: continue
            val made = t.clips.filter { it.id in new }
            if (made.isEmpty()) continue
            // per clip that was there: the new clips that can be its pieces
            val of = HashMap<Long, MutableList<ClipSnap>>()
            for (f in made) {
                val from = was.filter { o -> pieceOf(f, o, nowById[o.id]) }
                // (clips of one file cut at several places on a track: a piece follows what is left of its own clip – the
                // nearest of them before it on the timeline; a clip that is gone comes last, by the file's time)
                from.minByOrNull { o ->
                    val n = nowById[o.id]
                    if (n != null && n.start + n.duration <= f.start + EPS) f.start - (n.start + n.duration) else 1e12 + abs(f.sourceIn - o.sourceIn)
                }?.let { of.getOrPut(it.id) { ArrayList() } += f }
            }
            for ((old, pieces) in of) {
                val o = was.first { it.id == old }; val now = nowById[old]
                for (f in pieces) {
                    // the same part of the file twice among them: only one is the clip's own piece
                    val twice = o.hold == null && pieces.any { it.id != f.id && it.overlaps(f) }
                    if (!twice || anchored(f, o, now)) out[f.id] = old
                }
            }
        }
        return out
    }

    private fun pieceOf(f: ClipSnap, o: ClipSnap, now: ClipSnap?): Boolean {
        if (o.item != f.item || abs(o.speed - f.speed) > 1e-9 || o.reverse != f.reverse || !same(o.hold, f.hold) || (o.text == null) != (f.text == null)) return false
        // a held frame has no stretch of the file: its pieces are what a clip that got shorter (or went) left
        if (o.hold != null) return now == null || now.duration < o.duration - EPS
        if (f.sourceIn < o.sourceIn - EPS || f.srcEnd() > o.srcEnd() + EPS) return false
        return now == null || !f.overlaps(now)
    }

    /** [f] carries on in the file where the clip now ends (a cut at one point), or lies on the timeline where the clip had that part. */
    private fun anchored(f: ClipSnap, o: ClipSnap, now: ClipSnap?): Boolean {
        val carriesOn = now != null && (if (f.reverse) abs(f.srcEnd() - now.sourceIn) < EPS else abs(f.sourceIn - now.srcEnd()) < EPS)
        return carriesOn || abs(f.zero() - o.zero()) < EPS * abs(f.speed).coerceAtLeast(1.0)
    }

    private fun same(a: Double?, b: Double?) = if (a == null || b == null) a == b else abs(a - b) < EPS
}
