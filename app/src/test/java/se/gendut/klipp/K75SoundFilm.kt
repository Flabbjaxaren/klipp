package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.secToTicks
import java.io.File

/** What the K75Sound tests add to [ProjectCoverageFilm]: a song (media 3) and music clips on the audio tracks. */
internal object K75SoundFilm {
    const val SONG = 3L
    const val SONG_NAME = "song.mp3"
    const val MUSIC = 200L
    /** A clip of the song far past the film, which [placesParkedClip] moves to where the app asks for the sound. */
    const val PARKED = 900L

    fun song(seconds: Double = 6.0): JSONObject = JSONObject().put("id", SONG).put("name", SONG_NAME).put("duration", seconds).put("hasVideo", false)
        .put("hasAudio", true).put("kind", "audio").put("path", JSONObject.NULL)

    fun clip(id: Long, start: Double, seconds: Double, item: Long = SONG, levelDb: Double = 0.0): JSONObject = JSONObject().put("id", id).put("item", item)
        .put("name", "Music").put("start", start).put("duration", seconds).put("sourceIn", 0.0).put("speed", 1.0).put("levelDb", levelDb)

    fun track(id: Long, name: String, vararg clips: JSONObject): JSONObject =
        JSONObject().put("id", id).put("name", name).put("clips", JSONArray(clips.toList())).put("transitions", JSONArray())

    /** A volume curve as the engine keeps it: (media seconds, dB). */
    fun curve(vararg keys: Pair<Double, Double>): JSONObject = JSONObject().put(KfKeys.LEVEL, JSONArray(keys.map { (t, db) ->
        JSONObject().put("mt", secToTicks(t)).put("v", JSONArray().put(db)).put("interp", "Linear")
    }))
}

internal fun JSONObject.k75Audio(): JSONArray = getJSONObject("sequence").getJSONArray("audio")
internal fun JSONObject.k75Track(index: Int): JSONObject = k75Audio().getJSONObject(index)
internal fun JSONObject.k75Add(clip: JSONObject): JSONObject = also { getJSONArray("clips").put(clip) }

/** The film with the song in its media, as [change] makes it, opened; [files]: media item → its file. */
internal fun ProjectCoverageFixture.openSoundFilm(files: Map<Long, File> = emptyMap(), songSeconds: Double = 6.0, change: (JSONObject) -> Unit = {}) {
    engine.answer("media.relink") { JSONObject() }
    val media = JSONArray(files.map { (id, f) -> JSONObject().put("item", id).put("uri", android.net.Uri.fromFile(f).toString()) })
    write("film", "Filmen", media) { c -> c.getJSONArray("media").put(K75SoundFilm.song(songSeconds)); change(c) }
    run { openProject("film") }
    check(controller.currentId == "film") { "the film didn't open: $messages" }
    messages.clear()
}

/** Clip [id]'s volume curve: (timeline frame at 25 fps, dB). */
internal fun ProjectCoverageFixture.levelCurve(id: Long): List<Pair<Int, Double>> =
    clip(id).kf[KfKeys.LEVEL].orEmpty().map { Math.round(it.t * 25).toInt() to it.v.first() }

/** Clip [id] in the engine itself, also in the middle of a command. */
internal fun ProjectCoverageMemoryEngine.audioClip(id: Long): JSONObject {
    val tracks = JSONObject(snapshot()).getJSONObject("sequence").getJSONArray("audio")
    for (t in 0 until tracks.length()) {
        val clips = tracks.getJSONObject(t).getJSONArray("clips")
        for (i in 0 until clips.length()) if (clips.getJSONObject(i).getLong("id") == id) return clips.getJSONObject(i)
    }
    error("no audio clip $id")
}

/** A command the engine does as a part of an answer; refused, the test fails. */
internal fun ProjectCoverageMemoryEngine.must(id: String, params: JSONObject) {
    val r = JSONObject(execute(id, params.toString()))
    check(r.getBoolean("ok")) { "$id $params: $r" }
}

/**
 * The import gives the song's item, and placing it moves the song's parked clip to the track and time asked for: the
 * undo step, its rollback and the clip's place are then the engine's own.
 */
internal fun ProjectCoverageFixture.placesParkedClip() {
    val e = engine
    e.answer("file.import") { JSONObject().put("items", JSONArray().put(K75SoundFilm.SONG)) }
    e.answer("timeline.place") { p ->
        val track = p.optString("audioTrack").ifEmpty { p.getString("track") }
        val to = JSONObject().put("clip", K75SoundFilm.PARKED).put("track", track).put("time", p.getLong("time"))
        e.must("timeline.move", JSONObject().put("moves", JSONArray().put(to)).put("linked", false))
        JSONObject()
    }
}
