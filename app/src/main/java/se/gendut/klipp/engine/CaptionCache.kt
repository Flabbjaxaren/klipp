package se.gendut.klipp.engine

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** What automatic captions heard in a sound: its words (media seconds), and the times in words that are placed with low confidence. */
internal data class HeardWords(val words: List<SpeechLine>, val uncertain: List<Double> = emptyList())

/**
 * Everything that decides which words are heard, and when: the media file's content ([content], its SHA-256), the sound
 * of it that plays, the model and how it listens, and the word-edge model ([aligner], null = not used).
 */
internal data class CaptionKey(
    val content: String, val stream: Int, val channels: List<Int>, val layout: String,
    val model: String, val modelSha: String, val language: String, val condensed: Boolean, val dtw: SpeechDtw?,
    val vad: String?, val aligner: String?,
) {
    fun text(): String = listOf(
        "v${CaptionCache.VERSION}", "s${AudioStreams.VERSION}", content, stream, channels.joinToString(","), layout, model, modelSha, language, condensed,
        dtw?.run { "$heads,$startMs,$endMs,$startCharMs,$endCharMs" } ?: "-", vad ?: "-", aligner ?: "-",
    ).joinToString("|")
}

/**
 * The words automatic captions were made of, kept on the phone so that captions with another reading speed or line length
 * don't listen again. Apart from the project's transcripts (text-based editing): neither replaces the other. In the
 * cache folder; a file that can't be read, or is another key's, is dropped. Blocking – call off the main thread.
 */
internal object CaptionCache {
    /** Bumped when the same settings give other words or times: another whisper.cpp, listening parameters, [CaptionAnchors]. */
    const val VERSION = 1
    /** The most results kept; the ones used longest ago go first. */
    const val KEEP = 64
    private const val MAX_BYTES = 32L shl 20
    private const val STALE_MS = 10 * 60_000L

    fun file(dir: File, key: CaptionKey) = File(dir, CacheNames.id(key.text()) + ".json")

    fun load(dir: File, key: CaptionKey): HeardWords? {
        val f = file(dir, key)
        if (!f.isFile) return null
        val read = runCatching { if (f.length() > MAX_BYTES) null else parse(JSONObject(f.readText()), key) }.getOrNull()
        if (read == null) f.delete() else f.setLastModified(System.currentTimeMillis())
        return read
    }

    /** False = not kept (an earlier file for the key stays as it was). */
    fun store(dir: File, key: CaptionKey, heard: HeardWords): Boolean {
        if (!sound(heard)) return false
        var part: File? = null
        return try {
            dir.mkdirs()
            val words = JSONArray()
            for (w in heard.words) words.put(JSONArray().put(w.start).put(w.end).put(w.text))
            val json = JSONObject().put("key", key.text()).put("words", words).put("uncertain", JSONArray(heard.uncertain)).toString()
            val t = File.createTempFile("words", ".part", dir).also { part = it }
            FileOutputStream(t).use { it.write(json.toByteArray()); it.fd.sync() }
            val kept = t.renameTo(file(dir, key))
            trim(dir)
            kept
        } catch (e: Exception) {
            false
        } finally {
            part?.delete() // (renamed: nothing there)
        }
    }

    private fun parse(o: JSONObject, key: CaptionKey): HeardWords? {
        if (o.getString("key") != key.text()) return null
        val a = o.getJSONArray("words"); val u = o.getJSONArray("uncertain")
        return HeardWords(
            List(a.length()) { i -> a.getJSONArray(i).let { SpeechLine(it.getDouble(0), it.getDouble(1), it.getString(2)) } },
            List(u.length()) { u.getDouble(it) },
        ).takeIf { sound(it) }
    }

    private fun sound(h: HeardWords) =
        h.words.all { it.start.isFinite() && it.end.isFinite() && it.start >= 0 && it.end >= it.start && it.text.isNotBlank() } && h.uncertain.all { it.isFinite() }

    private fun trim(dir: File) {
        val all = dir.listFiles().orEmpty().map { it to it.lastModified() }
        val (kept, other) = all.partition { it.first.name.endsWith(".json") }
        kept.sortedByDescending { it.second }.drop(KEEP).forEach { it.first.delete() }
        val now = System.currentTimeMillis()
        other.filter { now - it.second > STALE_MS }.forEach { it.first.delete() }
    }
}
