package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * The engine command behind setting the transition at a clip's edge (the fade dot dragged across the cut, a fade length
 * chosen in Properties): never more than one, so one gesture is one undo step and a refused change leaves the old
 * transition where it was. It used to be two – the old transitions removed, then the new one applied – which took two
 * Undos (the first leaving no transition at all) and lost the old one for good when the apply was refused.
 */
internal object EdgeTransition {
    /** Two clips a sliver apart: [ticks] between [left]'s end and [right]'s start. */
    data class Sliver(val left: ClipSnap, val right: ClipSnap, val ticks: Long)

    /**
     * The sliver at [id]'s in or out edge on its track, when the clips there are shown edge to edge all the same: less than
     * half a frame wide and on one and the same frame ([FrameEdges]). The engine only takes clips that meet exactly as
     * neighbours – over a sliver a transition became a fade from black. Null: they meet, or there is a real gap.
     */
    fun sliver(t: TrackSnap, id: Long, edgeIn: Boolean, fps: Double): Sliver? {
        val clips = t.clips.sortedBy { it.start }
        val i = clips.indexOfFirst { it.id == id }
        val l = clips.getOrNull(if (edgeIn) i - 1 else i) ?: return null
        val r = clips.getOrNull(if (edgeIn) i else i + 1) ?: return null
        if (i < 0 || l.text != null || r.text != null) return null
        val gap = Math.round((r.start - l.end) * TICKS_PER_SECOND)
        if (gap <= 0 || (r.start - l.end) * fps >= 0.5 || Math.round(l.end * fps) != Math.round(r.start * fps)) return null
        return Sliver(l, r, gap)
    }

    /**
     * [frames] null removes the transitions [old] on that edge; otherwise the bridge's klipp.fadeAtCut with "cross"
     * puts a crossfade into a clip that touches the edge (a fade to or from nothing where none does) in place of what
     * is there, keeping the look of a transition already on that edge. Video: Cross Dissolve, audio: Constant Power.
     */
    fun command(id: Long, edgeIn: Boolean, frames: Int?, audio: Boolean, old: List<Long>): Pair<String, JSONObject>? {
        if (frames == null) {
            if (old.isEmpty()) return null
            return "sequence.removeTransition" to JSONObject().put("transitions", JSONArray(old))
        }
        return "klipp.fadeAtCut" to JSONObject().put("clip", id).put("effect", if (audio) "constant_power" else "cross_dissolve")
            .put("frames", frames.coerceAtLeast(1)).put("edge", if (edgeIn) "in" else "out").put("audio", audio).put("cross", true)
    }
}
