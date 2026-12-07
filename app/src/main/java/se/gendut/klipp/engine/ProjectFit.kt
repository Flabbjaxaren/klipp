package se.gendut.klipp.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject

/**
 * How the open project places its clips in the frame (saved with the project in its extra data): fitted inside it
 * (bars where the shapes differ – Klipp's own placement, Scale 100 %) or filling it (cropped). A setting that holds
 * until it is changed: clips added later follow it, and changing it refits the clips that follow it (a scale set by
 * hand stays as it is).
 */
object ProjectFit {
    var fill by mutableStateOf(false)
    fun toJson(): Any = if (fill) "fill" else "fit"
    fun load(o: JSONObject?) { fill = o?.optString("fit") == "fill" }
}

/** Which undo step an automatic fill belongs to (see ProjectController.fillClips). Pure – tested. */
object FillStep {
    /**
     * The fill joins the step that added the clips ([adding]) when that step is still the latest one ([latest]); with
     * another step on top of it – an edit that got in between – it is a step of its own (joined to "the latest" it
     * became a part of that other edit).
     */
    fun joins(adding: Long?, latest: Long?): Boolean = adding != null && adding == latest
}
