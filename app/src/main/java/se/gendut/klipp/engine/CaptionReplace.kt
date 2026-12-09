package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject

/**
 * The auto captions track replaced by a new run (pure engine steps, testable with a fake [exec]): the new captions go in
 * first and get the previous run's style, settings and visibility; then the previous run's track goes – its lines and
 * the track itself (an emptied track was left behind before, one more "Auto captions" per run). The old ones were
 * deleted first, and an import that failed left neither (the alpha.15 review's F25: an undo group doesn't roll back).
 */
internal object CaptionReplace {
    suspend fun run(prev: List<CaptionTrackSnap>, path: String, name: String, exec: suspend (String, JSONObject) -> JSONObject) {
        val r = exec("captions.import", JSONObject().put("path", path).put("name", name))
        prev.firstOrNull()?.let { was ->
            val id = r.optLong("track")
            val st = was.style
            exec("captions.setStyle", JSONObject().put("track", id).put("font", st.font).put("size", st.size.toDouble())
                .put("color", CaptionStyle.hex(st.color)).put("background", st.background).put("backgroundColor", CaptionStyle.hex(st.backgroundColor))
                .put("align", st.align).put("anchor", st.anchor).put("margin", st.margin.toDouble()).put("lineSpacing", st.lineSpacing.toDouble())
                .put("outline", st.outline.toDouble()).put("outlineColor", CaptionStyle.hex(st.outlineColor)))
            exec("captions.setTrack", JSONObject().put("track", id).put("name", was.name).put("enabled", was.enabled))
        }
        val old = prev.flatMap { it.captionIds }
        if (old.isNotEmpty()) exec("captions.delete", JSONObject().put("captions", JSONArray().apply { old.forEach { put(it) } }))
        for (t in prev) exec("captions.deleteTrack", JSONObject().put("track", t.id))
    }
}
