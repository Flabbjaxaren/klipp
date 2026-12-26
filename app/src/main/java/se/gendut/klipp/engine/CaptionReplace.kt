package se.gendut.klipp.engine

import org.json.JSONObject

/**
 * Where an auto captions run puts its captions (testable with a fake engine): the lines of the caption track chosen when
 * it was asked for are replaced in place – the engine keeps the track's id, name, style, order and visibility, all in one
 * edit, so a file that can't be read leaves the old lines – or, with no track chosen, a new track. The track is told by
 * its id, never by its name: another track called "Auto captions" is left alone.
 */
internal object CaptionReplace {
    /** The chosen track and its lines (caption → text and timing) as the run was asked for: what the person agreed to replace. */
    class Target(val id: Long, val lines: Map<Long, CaptionSnap>)

    /** Track [id] as it is now, shown or hidden; null: there is no such caption track. */
    fun asConfirmed(q: SequenceSnap, id: Long): Target? =
        if (q.captionTracks.none { it.id == id }) null else Target(id, linesOf(id, q))

    /**
     * [target] may still be replaced: it is there, unlocked, and still has precisely the confirmed text and timing.
     */
    fun ready(q: SequenceSnap?, target: Target): Boolean {
        val t = q?.captionTracks?.firstOrNull { it.id == target.id } ?: return false
        return !t.locked && linesOf(target.id, q) == target.lines
    }

    /** Text being edited can be newer than the snapshot, even before the first autosave. */
    fun busy(target: Target, open: Long?, draftTrack: Long?, unfinished: Long?): Boolean =
        draftTrack == target.id || open in target.lines || unfinished in target.lines

    class BeingEdited : Exception()

    private fun linesOf(track: Long, q: SequenceSnap) = (q.captions + q.hiddenCaptions).filter { it.track == track }.associateBy { it.id }

    /** The captions file at [path] into track [target], or into a new track called [name]; the track they are on. */
    suspend fun run(target: Long?, path: String, name: String, exec: suspend (String, JSONObject) -> JSONObject): Long {
        val p = JSONObject().put("path", path)
        if (target != null) p.put("target", target) else p.put("name", name)
        val track = exec("captions.import", p).optLong("track", -1L)
        // (an engine library older than `target` makes a new track instead: said, not taken for the chosen one)
        check(track >= 0 && (target == null || track == target)) { "captions.import: track $track, asked for $target" }
        return track
    }
}
