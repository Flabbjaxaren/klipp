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
