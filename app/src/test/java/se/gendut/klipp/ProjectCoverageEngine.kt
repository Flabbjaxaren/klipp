package se.gendut.klipp

import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.Engine
import se.gendut.klipp.engine.TICKS_PER_SECOND
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong

/**
 * Stands in for [Engine]'s four private JNI functions, and only for them: the real Engine (its thread, its JSON and its
 * errors) and the real ProjectController run above it. Used through @Config(shadows = [ProjectCoverageEngineShadow::class]),
 * which also makes Robolectric instrument Engine, so that its System.loadLibrary call does nothing.
 */
@Implements(value = Engine::class, isInAndroidSdk = false)
class ProjectCoverageEngineShadow {
    @Implementation fun nativeNew(): Long = ProjectCoverageEngines.make()
    @Implementation fun nativeFree(h: Long) = ProjectCoverageEngines.free(h)
    @Implementation fun nativeExecute(h: Long, id: String, params: String): String = ProjectCoverageEngines.get(h).execute(id, params)
    @Implementation fun nativeSnapshot(h: Long): String = ProjectCoverageEngines.get(h).snapshot()
}

/** The test engines alive now, by the handle the real [Engine] holds. */
object ProjectCoverageEngines {
    private val next = AtomicLong(1)
    private val live = ConcurrentHashMap<Long, ProjectCoverageMemoryEngine>()
    @Volatile var latest: ProjectCoverageMemoryEngine? = null
        private set
    val alive: Int get() = live.size

    fun make(): Long {
        val e = ProjectCoverageMemoryEngine()
        latest = e
        return next.getAndIncrement().also { live[it] = e }
    }
    fun free(h: Long) { live.remove(h) }
    fun get(h: Long): ProjectCoverageMemoryEngine = checkNotNull(live[h]) { "engine $h is freed" }
    fun reset() { live.clear(); latest = null }
}

/**
 * A small project in memory behind the engine's JSON protocol: tracks, clips, captions, undo steps and real project files.
 * It models what ProjectController relies on, not the Rust engine's finer rules. A command or a case it doesn't model is
 * recorded in [gaps], which the fixture reports as a failure: nothing passes because the engine quietly did nothing.
 */
class ProjectCoverageMemoryEngine {
    class Call(val id: String, val params: JSONObject)
    private class Refused(message: String) : Exception(message)
    private class Refusal(val id: String, val message: String, val on: (JSONObject) -> Boolean)
    private class Step(val id: Long, val label: String, val before: String, val after: String)
    private class Copied(val video: Boolean, val track: Int, val clip: JSONObject)

    private var content = blank()
    private var playhead = 0L
    private val done = ArrayList<Step>()
    private val undone = ArrayList<Step>()
    private var lastStep = 0L
    private var serial = 0L
    private var depth = 0
    private var groupBefore = ""
    private var joined: Step? = null
    private var selection = emptySet<Long>()
    private var copied = emptyList<Copied>()
    private var source: Long? = null

    private val calls = CopyOnWriteArrayList<Call>()
    private val refusals = CopyOnWriteArrayList<Refusal>()
    private val answers = ConcurrentHashMap<String, (JSONObject) -> JSONObject>()
    val gaps = CopyOnWriteArrayList<String>()
    /** Set: the engine's state can't be read. */
    @Volatile var snapshotError: String? = null

    @Volatile var snapshotFailures = 0
    @Volatile var beforeSnapshot: (() -> Unit)? = null

    fun calls(id: String): List<JSONObject> = calls.filter { it.id == id }.map { it.params }
    /** From now on [id] is refused with [message] (when [on] says so), until [accept]. */
    fun refuse(id: String, message: String, on: (JSONObject) -> Boolean = { true }) { refusals += Refusal(id, message, on) }
    fun accept() = refusals.clear()
    /** [id] is answered by [with], for commands whose result only the real engine can work out (sound matching). */
    fun answer(id: String, with: (JSONObject) -> JSONObject) { answers[id] = with }
    @get:Synchronized val labels: List<String> get() = done.map { it.label }

    @Synchronized fun execute(id: String, text: String): String {
        val p = JSONObject(text)
        calls += Call(id, p)
        refusals.firstOrNull { it.id == id && it.on(p) }?.let { return failed(it.message) }
        return try {
            JSONObject().put("ok", true).put("result", answers[id]?.invoke(p) ?: run(id, p)).toString()
        } catch (e: Refused) {
            failed(e.message.orEmpty())
        } catch (e: Exception) {
            gaps += "$id $text: $e"
            failed("test engine: $e")
        }
    }

    private fun failed(m: String) = JSONObject().put("ok", false).put("error", m).toString()

    // ---------------------------------------------------------------- state

    private fun blank() = JSONObject().put("fps", 25.0).put("nextId", 1L).put("linkedSelection", true).put("media", JSONArray()).put("bins", JSONArray())

    private fun seq(): JSONObject = content.optJSONObject("sequence") ?: refuse("there is no sequence")
    private fun refuse(m: String): Nothing = throw Refused(m)
    private fun unmodelled(m: String): Nothing = throw IllegalStateException("not modelled: $m")
    private fun newId(): Long = content.getLong("nextId").also { content.put("nextId", it + 1) }

    private fun JSONArray.objs(): List<JSONObject> = List(length()) { getJSONObject(it) }
    private fun JSONArray.longs(): List<Long> = List(length()) { getLong(it) }
    private fun JSONObject.list(k: String): List<JSONObject> = optJSONArray(k)?.objs().orEmpty()
    private fun JSONObject.set(k: String, l: List<JSONObject>) { put(k, JSONArray(l)) }
    private fun JSONObject.add(k: String, o: JSONObject) = set(k, list(k) + o)
    private fun JSONObject.id(): Long = getLong("id")
    private fun JSONObject.tick(k: String): Long = Math.round(getDouble(k) * TICKS_PER_SECOND)
    private fun JSONObject.tick(k: String, t: Long) { put(k, t.toDouble() / TICKS_PER_SECOND) }
    private val JSONObject.from: Long get() = tick("start")
    private val JSONObject.until: Long get() = tick("start") + tick("duration")
    private fun JSONObject.linkOrNull(): Long? = if (has("link") && !isNull("link")) getLong("link") else null
    private fun JSONObject.speed(): Double = optDouble("speed", 1.0)
    private fun copyOf(o: JSONObject) = JSONObject(o.toString())
    private fun frames(n: Long): Long = Math.round(n * TICKS_PER_SECOND / content.getDouble("fps"))

    private fun tracks(): List<JSONObject> = seq().list("video") + seq().list("audio")
    private fun clips(): List<JSONObject> = tracks().flatMap { it.list("clips") }
    private fun clip(id: Long): JSONObject = clips().firstOrNull { it.id() == id } ?: refuse("clip $id not found")
    private fun trackWith(id: Long): JSONObject = tracks().firstOrNull { t -> t.list("clips").any { it.id() == id } } ?: refuse("clip $id not found")
    private fun isVideo(t: JSONObject) = seq().list("video").any { it.id() == t.id() }
    private fun partners(c: JSONObject): List<JSONObject> = c.linkOrNull()?.let { l -> clips().filter { it.linkOrNull() == l && it.id() != c.id() } }.orEmpty()
    private fun free(t: JSONObject): JSONObject = t.also { if (it.optBoolean("locked")) refuse("track ${it.optString("name")} is locked") }

    private fun track(ref: Any): JSONObject {
        if (ref is Number) return tracks().firstOrNull { it.id() == ref.toLong() } ?: refuse("track $ref not found")
        val name = ref.toString()
        return seq().list(if (name.startsWith("V")) "video" else "audio").getOrNull(name.drop(1).toInt() - 1) ?: refuse("track $name not found")
    }

    private fun newTrack(name: String) = JSONObject().put("id", newId()).put("name", name).put("clips", JSONArray()).put("transitions", JSONArray())

    // ---------------------------------------------------------------- undo steps

    /** [change] as one undo step (or a part of the open group's); refused, the project is as it was. */
    @Synchronized fun edit(change: () -> JSONObject?): JSONObject {
        val before = content.toString()
        val r = try {
            change() ?: JSONObject()
        } catch (e: Exception) {
            content = JSONObject(before)
            throw e
        }
        if (depth == 0) record(before, "")
        return r
    }

    private fun record(before: String, label: String) {
        val after = content.toString()
        if (after == before) return
        done += Step(++lastStep, label, before, after)
        undone.clear()
        serial++
    }

    private fun clearHistory() { done.clear(); undone.clear() }

    @Synchronized fun snapshot(): String {
        beforeSnapshot?.invoke()
        snapshotError?.let { return JSONObject().put("error", it).toString() }
        if (snapshotFailures > 0) {
            snapshotFailures--
            return JSONObject().put("error", "busy").toString()
        }
        val o = copyOf(content)
        o.put("playhead", playhead.toDouble() / TICKS_PER_SECOND).put("canUndo", done.isNotEmpty()).put("canRedo", undone.isNotEmpty())
            .put("undoIds", JSONArray(done.map { it.id })).put("redoIds", JSONArray(undone.map { it.id })).put("editSerial", serial)
        val q = o.optJSONObject("sequence") ?: return o.toString()
        val clips = (q.list("video") + q.list("audio")).flatMap { it.list("clips") }
        q.put("duration", (clips.maxOfOrNull { it.until } ?: 0L).toDouble() / TICKS_PER_SECOND)
        for (c in clips) c.optJSONObject("kf")?.let { kf ->
            for (k in kf.keys()) for (key in kf.list(k))
                key.put("t", (c.from + Math.round((key.getLong("mt") - c.tick("sourceIn")) / c.speed())).toDouble() / TICKS_PER_SECOND)
        }
        val all = q.list("captions")
        for (t in q.list("captionTracks")) all.filter { it.getLong("track") == t.id() }.let { own ->
            t.put("count", own.size).put("captionIds", JSONArray(own.map { it.id() }))
        }
        val hidden = q.list("captionTracks").filter { !it.optBoolean("enabled", true) }.map { it.id() }
        q.set("captions", all.filter { it.getLong("track") !in hidden })
        q.set("hiddenCaptions", all.filter { it.getLong("track") in hidden })
        return o.toString()
    }

    // ---------------------------------------------------------------- commands

    private fun run(id: String, p: JSONObject): JSONObject = when (id.substringBefore('.')) {
        "file", "history", "klipp", "playhead" -> session(id, p)
        "timeline", "clip", "edit" -> timeline(id, p)
        "effects", "mixer" -> values(id, p)
        "captions" -> edit { captions(id, p) }
        "sequence", "graphics", "markers" -> sequence(id, p)
        "project", "media", "source" -> media(id, p)
        else -> unmodelled(id)
    }

    private fun session(id: String, p: JSONObject): JSONObject {
        when (id) {
            "file.newProject" -> { content = blank(); playhead = 0; clearHistory() }
            "file.newSequence" -> edit {
                val q = JSONObject().put("width", p.optInt("width", 1920)).put("height", p.optInt("height", 1080))
                    .put("sampleRate", p.optInt("sampleRate", 48000)).put("mix", p.optString("mix", "Stereo"))
                if (p.has("fps")) content.put("fps", p.getDouble("fps"))
                q.set("video", List(3) { newTrack("V${it + 1}") })
                q.set("audio", List(3) { newTrack("A${it + 1}") })
                content.put("sequence", q)
                null
            }
            "file.newBin" -> edit { content.add("bins", JSONObject().put("id", newId()).put("name", p.getString("name")).put("parent", p.opt("parent") ?: JSONObject.NULL)); null }
            "file.save" -> File(p.getString("path")).writeText(ProjectCoverageFilm.file(content, playhead))
            "file.open" -> {
                val o = runCatching { JSONObject(File(p.getString("path")).readText()) }.getOrNull()?.takeIf { it.has(ProjectCoverageFilm.CONTENT) }
                    ?: refuse(ProjectCoverageFilm.DAMAGED)
                content = o.getJSONObject(ProjectCoverageFilm.CONTENT)
                playhead = o.getLong("playhead")
                clearHistory()
                if (o.has("legacySchema")) return JSONObject().put("migrated", true).put("schemaVersion", o.getInt("legacySchema"))
            }
            "history.clear" -> clearHistory()
            "playhead.set" -> playhead = p.getLong("time").coerceAtLeast(0)
            "klipp.beginGroup" -> {
                if (depth++ == 0) {
                    joined = if (p.optBoolean("withLast")) done.lastOrNull() else null
                    groupBefore = content.toString()
                }
            }
            "klipp.endGroup" -> {
                check(depth > 0) { "no group is open" }
                if (--depth == 0) {
                    val saved = joined
                    joined = null
                    if (saved == null) record(groupBefore, p.optString("label"))
                    else {
                        if (done.lastOrNull() !== saved) unmodelled("history changed inside a joined group")
                        val label = if (p.isNull("label")) saved.label else p.getString("label")
                        val after = content.toString()
                        done[done.lastIndex] = Step(saved.id, label, saved.before, after)
                        if (after != groupBefore) { serial++; undone.clear() }
                    }
                }
            }
            "klipp.clearRedo" -> undone.clear()
            "klipp.setLabel" -> edit { for (c in p.getJSONArray("clips").longs()) clip(c).put("label", p.opt("label")); null }
            "klipp.renameBin" -> edit { content.list("bins").first { it.id() == p.getLong("bin") }.put("name", p.getString("name")); null }
            "klipp.fadeAtCut" -> edit { transition(p, cross = p.optBoolean("cross")); null }
            else -> unmodelled(id)
        }
        return JSONObject()
    }

    private fun timeline(id: String, p: JSONObject): JSONObject = when (id) {
        "edit.undo" -> { val s = done.removeLastOrNullCompat() ?: refuse("nothing to undo"); content = JSONObject(s.before); undone += s; JSONObject() }
        "edit.redo" -> { val s = undone.removeLastOrNullCompat() ?: refuse("nothing to redo"); content = JSONObject(s.after); done += s; JSONObject() }
        "timeline.select" -> {
            val named = p.getJSONArray("clips").longs().map { clip(it) }
            selection = (named + if (p.optBoolean("linked", true)) named.flatMap { partners(it) } else emptyList()).mapTo(LinkedHashSet()) { it.id() }
            JSONObject()
        }
        "edit.copy" -> {
            copied = listOf("video", "audio").flatMap { kind -> seq().list(kind).flatMapIndexed { i, t ->
                t.list("clips").filter { it.id() in selection }.map { Copied(kind == "video", i, copyOf(it)) }
            } }
            JSONObject().put("copied", copied.size)
        }
        "timeline.setTargeting" -> edit { track(p.get("track")).let { seq().put(if (isVideo(it)) "videoTarget" else "audioTarget", it.id()) }; null }
        else -> edit { change(id, p) }
    }

    private fun <T> ArrayList<T>.removeLastOrNullCompat(): T? = if (isEmpty()) null else removeAt(size - 1)

    private fun change(id: String, p: JSONObject): JSONObject? {
        when (id) {
            "timeline.move" -> move(p)
            "timeline.razor" -> {
                val at = p.getLong("time")
                val cut = if (p.has("clip")) clip(p.getLong("clip")).let { listOf(it) + partners(it) }
                    else track(p.get("track")).list("clips")
                val hit = cut.filter { it.from < at && it.until > at }
                if (hit.isEmpty()) refuse("nothing to cut there")
                val link = if (hit.any { it.linkOrNull() != null }) newId() else null
                for (c in hit) {
                    val t = free(trackWith(c.id()))
                    val tail = copyOf(c).put("id", newId()).put("link", link ?: JSONObject.NULL)
                    tail.tick("start", at)
                    tail.tick("duration", c.until - at)
                    tail.tick("sourceIn", c.tick("sourceIn") + Math.round((at - c.from) * c.speed()))
                    c.tick("duration", at - c.from)
                    t.add("clips", tail)
                }
            }
            "timeline.trim" -> {
                val c = clip(p.getLong("clip"))
                val d = p.getLong("delta")
                val start = p.getString("edge") == "in"
                val ripple = p.getString("mode") == "ripple"
                val end = c.until
                val both = listOf(c) + if (p.optBoolean("linked", true)) partners(c) else emptyList()
                for (x in both) {
                    free(trackWith(x.id()))
                    val length = x.tick("duration") + if (start) -d else d
                    if (length <= 0) refuse("the clip would be empty")
                    x.tick("duration", length)
                    if (start) {
                        x.tick("sourceIn", x.tick("sourceIn") + Math.round(d * x.speed()))
                        if (!ripple) x.tick("start", x.from + d)
                    }
                }
                if (ripple) shift(end, if (start) -d else d, both.map { it.id() })
            }
            "timeline.roll" -> {
                val d = p.getLong("delta")
                val left = clip(p.getLong("left"))
                val right = clip(p.getLong("right"))
                for (c in listOf(left) + partners(left)) { free(trackWith(c.id())); c.tick("duration", c.tick("duration") + d) }
                for (c in listOf(right) + partners(right)) {
                    c.tick("start", c.from + d); c.tick("duration", c.tick("duration") - d)
                    c.tick("sourceIn", c.tick("sourceIn") + Math.round(d * c.speed()))
                }
            }
            "timeline.slip" -> clip(p.getLong("clip")).let { c ->
                for (x in listOf(c) + partners(c)) { free(trackWith(x.id())); x.tick("sourceIn", x.tick("sourceIn") + p.getLong("delta")) }
            }
            "timeline.setTrack" -> track(p.get("track")).let { t -> for (k in p.keys()) if (k != "track") t.put(k, p.get(k)) }
            "edit.clear" -> drop(p.getJSONArray("clips").longs())
            "edit.rippleDelete" -> {
                val gone = p.getJSONArray("clips").longs().map { clip(it) }
                val from = gone.minOf { it.from }
                val until = gone.maxOf { it.until }
                drop(gone.map { it.id() })
                shift(until, from - until, emptyList())
                for (c in seq().list("captions")) if (c.from >= until) c.tick("start", c.from + from - until)
            }
            "edit.paste", "edit.pasteInsert" -> paste(id == "edit.pasteInsert")
            "edit.pasteAttributes" -> {
                if (p.optBoolean("effects")) unmodelled("pasted effects")
                for (c in p.getJSONArray("clips").longs().map { clip(it) }) {
                    val video = isVideo(trackWith(c.id()))
                    val from = copied.filter { it.video == video }.minWithOrNull(compareBy({ it.track }, { it.clip.from }))?.clip ?: continue
                    val keys = (if (p.optBoolean("motion")) listOf("x", "y", "scale", "rotation") else emptyList()) +
                        (if (p.optBoolean("opacity")) listOf("opacity") else emptyList()) + if (p.optBoolean("volume")) listOf("levelDb") else emptyList()
                    for (k in keys) if (from.has(k)) c.put(k, from.get(k)) else c.remove(k)
                }
            }
            "clip.link" -> { val l = newId(); for (c in p.getJSONArray("clips").longs()) clip(c).put("link", l); return JSONObject().put("linked", true) }
            "clip.rename" -> if (p.has("item")) item(p.getLong("item")).put("name", p.getString("name")) else clip(p.getLong("clip")).put("name", p.getString("name"))
            "clip.group" -> { val g = newId(); for (c in selection) clip(c).put("group", g) }
            "clip.ungroup" -> for (c in selection) clip(c).remove("group")
            "clip.enable" -> for (c in selection.map { clip(it) }) c.put("enabled", !c.optBoolean("enabled", true))
            "clip.speedDuration" -> {
                val speed = p.getDouble("speed") / 100.0
                val named = p.getJSONArray("clips").longs().map { clip(it) }
                val end = named.first().until
                val all = (named + named.flatMap { partners(it) }).distinctBy { it.id() }
                for (c in all) {
                    free(trackWith(c.id()))
                    val length = Math.round(c.tick("duration") * c.speed() / speed)
                    c.tick("duration", length)
                    c.put("speed", speed).put("reverse", p.optBoolean("reverse"))
                }
                if (p.optBoolean("ripple")) shift(end, named.first().until - end, all.map { it.id() })
            }
            else -> unmodelled(id)
        }
        return null
    }

    private fun move(p: JSONObject) {
        if (p.optBoolean("insert")) unmodelled("a move that inserts")
        class To(val clip: JSONObject, val from: JSONObject, val to: JSONObject, val at: Long)
        val plan = LinkedHashMap<Long, To>()
        for (m in p.list("moves")) {
            val c = clip(m.getLong("clip"))
            plan[c.id()] = To(c, trackWith(c.id()), track(m.get("track")), m.getLong("time"))
            if (p.optBoolean("linked", true)) for (x in partners(c)) if (x.id() !in plan)
                trackWith(x.id()).let { t -> plan[x.id()] = To(x, t, t, x.from + m.getLong("time") - c.from) }
        }
        for (m in plan.values) { free(m.from); free(m.to) }
        for (m in plan.values) m.from.set("clips", m.from.list("clips").filter { it.id() != m.clip.id() })
        for (m in plan.values) {
            m.clip.tick("start", m.at)
            carve(m.to, m.at, m.at + m.clip.tick("duration"), plan.keys)
            m.to.add("clips", m.clip)
        }
    }

    /** Takes [from]–[until] on [t] from the clips lying there. */
    private fun carve(t: JSONObject, from: Long, until: Long, keep: Set<Long>) {
        val left = ArrayList<JSONObject>()
        for (c in t.list("clips")) {
            if (c.id() in keep || c.until <= from || c.from >= until) { left += c; continue }
            if (c.from < from && c.until > until) unmodelled("an overwrite in the middle of a clip")
            if (c.from >= from && c.until <= until) continue
            if (c.from < from) c.tick("duration", from - c.from)
            else {
                val d = until - c.from
                c.tick("sourceIn", c.tick("sourceIn") + Math.round(d * c.speed())); c.tick("duration", c.tick("duration") - d); c.tick("start", until)
            }
            left += c
        }
        t.set("clips", left)
    }

    private fun shift(at: Long, by: Long, except: List<Long>) {
        for (t in tracks()) if (!t.optBoolean("locked")) for (c in t.list("clips")) if (c.id() !in except && c.from >= at) c.tick("start", c.from + by)
    }

    private fun drop(ids: List<Long>) {
        for (id in ids) {
            val t = free(trackWith(id))
            t.set("clips", t.list("clips").filter { it.id() != id })
            t.set("transitions", t.list("transitions").filter { it.optLong("from") != id && it.optLong("to") != id })
        }
    }

    private fun paste(insert: Boolean) {
        if (copied.isEmpty()) refuse("nothing is copied")
        val first = copied.minOf { it.clip.from }
        val length = copied.maxOf { it.clip.until } - first
        if (insert) shift(playhead, length, emptyList())
        val links = HashMap<Long, Long>()
        val ids = HashSet<Long>()
        for (c in copied) {
            val t = free(seq().list(if (c.video) "video" else "audio")[c.track])
            val x = copyOf(c.clip).put("id", newId())
            ids += x.id()
            x.linkOrNull()?.let { l -> x.put("link", links.getOrPut(l) { newId() }) }
            x.tick("start", playhead + c.clip.from - first)
            if (!insert) carve(t, x.from, x.until, ids)
            t.add("clips", x)
        }
        playhead += length
    }

    // ---------------------------------------------------------------- values and keyframes

    private fun key(p: JSONObject): String = when (val e = p.get("effect").toString() + "." + p.getString("param")) {
        "motion.position" -> "position"
        "motion.scale" -> "scale"
        "motion.rotation" -> "rotation"
        "opacity.opacity" -> "opacity"
        "volume.level" -> "level"
        else -> unmodelled(e)
    }

    private fun fixed(c: JSONObject, key: String, v: JSONArray) {
        when (key) {
            "position" -> c.put("x", v.getDouble(0)).put("y", v.getDouble(1))
            "level" -> c.put("levelDb", v.getDouble(0))
            else -> c.put(key, v.getDouble(0))
        }
    }

    private fun wrap(v: Any): JSONArray = v as? JSONArray ?: JSONArray().put((v as Number).toDouble())
    private fun keys(c: JSONObject, key: String): List<JSONObject> = c.optJSONObject("kf")?.list(key).orEmpty()
    private fun keys(c: JSONObject, key: String, l: List<JSONObject>) {
        val kf = c.optJSONObject("kf") ?: JSONObject().also { c.put("kf", it) }
        if (l.isEmpty()) kf.remove(key) else kf.set(key, l.sortedBy { it.getLong("mt") })
    }
    private fun keyAt(c: JSONObject, p: JSONObject): JSONObject =
        keys(c, key(p)).firstOrNull { it.getLong("mt") == p.getLong("mediaTime") } ?: refuse("there is no keyframe there")

    /** The media tick of timeline tick [t], as ClipSnap.mediaTicksAt counts it for a clip playing forwards. */
    private fun mediaTick(c: JSONObject, t: Long): Long {
        if (c.optBoolean("reverse")) unmodelled("keyframes on a reversed clip")
        return c.tick("sourceIn") + Math.round((t - c.from) * c.speed())
    }

    private fun valueAt(l: List<JSONObject>, mt: Long): JSONArray {
        val a = l.lastOrNull { it.getLong("mt") <= mt } ?: return l.first().getJSONArray("v")
        val b = l.firstOrNull { it.getLong("mt") > mt } ?: return a.getJSONArray("v")
        val f = (mt - a.getLong("mt")).toDouble() / (b.getLong("mt") - a.getLong("mt"))
        val va = a.getJSONArray("v"); val vb = b.getJSONArray("v")
        return JSONArray().apply { for (i in 0 until va.length()) put(va.getDouble(i) + (vb.getDouble(i) - va.getDouble(i)) * f) }
    }

    private fun values(id: String, p: JSONObject): JSONObject = edit {
        if (id.startsWith("mixer.")) mixer(id, p) else effects(id, p)
        null
    }

    private fun rack(o: JSONObject, index: Int): JSONObject = o.list("afx").firstOrNull { it.getInt("i") == index } ?: refuse("there is no effect $index")
    private fun addTo(o: JSONObject, effect: String) = o.add("afx", JSONObject().put("i", o.list("afx").size).put("id", effect).put("on", true).put("p", JSONObject()))
    private fun removeFrom(o: JSONObject, index: Int) {
        rack(o, index)
        o.set("afx", o.list("afx").filter { it.getInt("i") != index }.onEachIndexed { i, fx -> fx.put("i", i) })
    }

    private fun effects(id: String, p: JSONObject) {
        if (id == "effects.apply") { for (c in p.getJSONArray("clips").longs()) addTo(clip(c), p.getString("effect")); return }
        val c = clip(p.getLong("clip"))
        free(trackWith(c.id()))
        when (id) {
            "effects.remove" -> removeFrom(c, p.getInt("index"))
            "effects.toggleEnabled" -> rack(c, p.getInt("index")).let { it.put("on", !it.getBoolean("on")) }
            "effects.setParam" -> when {
                p.get("effect") is Number -> rack(c, p.getInt("effect")).getJSONObject("p").put(p.getString("param"), p.get("value"))
                p.getString("effect") == "graphic_text" -> textParam(c, p)
                else -> {
                    val k = key(p)
                    val v = wrap(p.get("value"))
                    if (p.optBoolean("keyframe") || keys(c, k).isNotEmpty()) {
                        val mt = mediaTick(c, if (p.has("time")) p.getLong("time") else playhead)
                        val had = keys(c, k).firstOrNull { it.getLong("mt") == mt }
                        if (had != null) had.put("v", v) else keys(c, k, keys(c, k) + JSONObject().put("mt", mt).put("v", v).put("interp", "Linear"))
                    } else fixed(c, k, v)
                }
            }
            "effects.setKeyframe" -> keyAt(c, p).let { k ->
                if (p.has("value")) k.put("v", wrap(p.get("value")))
                if (p.has("inInfluence")) k.put("inInf", p.getDouble("inInfluence"))
                if (p.has("outInfluence")) k.put("outInf", p.getDouble("outInfluence"))
            }
            "effects.deleteKeyframe" -> { val k = keyAt(c, p); keys(c, key(p), keys(c, key(p)).filter { it !== k }) }
            "effects.moveKeyframe" -> {
                val k = keyAt(c, p)
                val others = keys(c, key(p)).filter { it !== k && it.getLong("mt") != p.getLong("to") }
                k.put("mt", p.getLong("to"))
                if (p.has("value")) k.put("v", wrap(p.get("value")))
                keys(c, key(p), others + k)
            }
            "effects.setInterpolation" -> keyAt(c, p).put("interp", when (val i = p.getString("interpolation")) {
                "linear" -> "Linear"; "bezier" -> "Bezier"; "easeIn" -> "EaseIn"; "easeOut" -> "EaseOut"; "hold" -> "Hold"; else -> unmodelled(i)
            })
            "effects.toggleAnimation" -> {
                val l = keys(c, key(p))
                if (l.isEmpty()) unmodelled("animation turned on without a value")
                fixed(c, key(p), valueAt(l, mediaTick(c, playhead)))
                keys(c, key(p), emptyList())
            }
            else -> unmodelled(id)
        }
    }

    private fun textParam(c: JSONObject, p: JSONObject) {
        val t = c.optJSONObject("text") ?: refuse("the clip is no title")
        when (val k = p.getString("param")) {
            "position" -> p.getJSONArray("value").let { at ->
                t.put("x", at.getDouble(0)).put("y", at.getDouble(1))
            }
            "size" -> t.put("size", p.getDouble("value"))
            "name" -> t.put("name", p.getString("value"))
            "fill_color" -> p.getString("value").removePrefix("#").toInt(16).let { v ->
                t.put("color", JSONArray(listOf((v shr 16 and 255) / 255.0, (v shr 8 and 255) / 255.0, (v and 255) / 255.0, 1.0)))
            }
            else -> unmodelled(k)
        }
    }

    private fun mixer(id: String, p: JSONObject) {
        val t = track(p.getString("strip"))
        fun points() = t.optJSONArray("volKf")?.let { a -> List(a.length()) { a.getJSONArray(it) } }.orEmpty()
        fun without(time: Long) = points().filter { Math.round(it.getDouble(0) * TICKS_PER_SECOND) != time }
        when (id) {
            "mixer.setKeyframe" -> {
                val at = p.getLong("time")
                t.put("volKf", JSONArray((without(at) + JSONArray().put(at.toDouble() / TICKS_PER_SECOND).put(p.getDouble("value"))).sortedBy { it.getDouble(0) }))
            }
            "mixer.deleteKeyframe" -> without(p.getLong("time")).let { left ->
                if (left.size == points().size) refuse("there is no keyframe there")
                t.put("volKf", JSONArray(left))
            }
            "mixer.clearLane" -> t.put("volKf", JSONArray())
            "mixer.addInsert" -> addTo(t, p.getString("effect"))
            "mixer.removeInsert" -> removeFrom(t, p.getInt("slot"))
            "mixer.setInsert" -> rack(t, p.getInt("slot")).let { fx ->
                if (p.has("enabled")) fx.put("on", p.getBoolean("enabled"))
                p.optJSONObject("params")?.let { v -> for (k in v.keys()) fx.getJSONObject("p").put(k, v.get(k)) }
            }
            else -> unmodelled(id)
        }
    }

    // ---------------------------------------------------------------- captions

    private fun caption(id: Long): JSONObject = seq().list("captions").firstOrNull { it.id() == id } ?: refuse("caption $id not found")
    private fun captionTrack(id: Long): JSONObject = seq().list("captionTracks").firstOrNull { it.id() == id } ?: refuse("caption track $id not found")
    private fun newCaptionTrack(name: String): Long = newId().also { seq().add("captionTracks", JSONObject().put("id", it).put("name", name).put("enabled", true)) }

    private fun place(c: JSONObject, from: Long, until: Long) {
        if (from < 0 || until <= from) refuse("the caption would be empty")
        if (seq().list("captions").any { it.id() != c.id() && it.getLong("track") == c.getLong("track") && it.from < until && it.until > from }) refuse("captions overlap")
        c.tick("start", from); c.tick("duration", until - from)
    }

    private fun captions(id: String, p: JSONObject): JSONObject? {
        when (id) {
            "captions.newTrack" -> return JSONObject().put("track", newCaptionTrack(p.getString("name")))
            "captions.add" -> {
                val track = if (p.has("track")) captionTrack(p.getLong("track")).id()
                    else seq().list("captionTracks").firstOrNull()?.id() ?: newCaptionTrack("Captions")
                val at = p.getLong("time")
                val same = seq().list("captions").filter { it.getLong("track") == track }
                if (same.any { it.from <= at && it.until > at }) refuse("a caption already covers that time")
                val length = frames(Math.floor(p.getDouble("durationSeconds") * content.getDouble("fps")).toLong())
                val until = minOf(at + length, same.filter { it.from > at }.minOfOrNull { it.from } ?: Long.MAX_VALUE)
                val c = JSONObject().put("id", newId()).put("text", p.getString("text")).put("track", track)
                c.tick("start", at); c.tick("duration", until - at)
                seq().add("captions", c)
                return JSONObject().put("caption", c.id())
            }
            "captions.setText" -> caption(p.getLong("caption")).put("text", p.getString("text"))
            "captions.delete" -> p.getJSONArray("captions").longs().let { ids ->
                ids.forEach { caption(it) }
                seq().set("captions", seq().list("captions").filter { it.id() !in ids })
            }
            "captions.move" -> frames(p.getLong("deltaFrames")).let { d ->
                val moved = p.getJSONArray("captions").longs().map { caption(it) }
                for (c in if (d > 0) moved.sortedByDescending { it.from } else moved.sortedBy { it.from }) place(c, c.from + d, c.until + d)
            }
            "captions.trim" -> caption(p.getLong("caption")).let { c ->
                val d = frames(p.getLong("deltaFrames"))
                if (p.getString("edge") == "in") place(c, c.from + d, c.until) else place(c, c.from, c.until + d)
            }
            "captions.setTimes" -> place(caption(p.getLong("caption")), frames(p.getLong("startFrame")), frames(p.getLong("endFrame")))
            "captions.split" -> {
                val c = caption(p.getLong("caption"))
                val at = frames(p.getLong("frame"))
                if (at <= c.from || at >= c.until) refuse("the cut is outside the caption")
                val right = copyOf(c).put("id", newId())
                right.tick("start", at); right.tick("duration", c.until - at)
                c.tick("duration", at - c.from)
                seq().add("captions", right)
                return JSONObject().put("captions", JSONArray().put(right.id()))
            }
            "captions.merge" -> {
                val (a, b) = p.getJSONArray("captions").longs().map { caption(it) }.sortedBy { it.from }
                val between = seq().list("captions").any { it.getLong("track") == a.getLong("track") && it.from > a.from && it.from < b.from }
                if (a.getLong("track") != b.getLong("track") || between) refuse("captions must be next to each other")
                a.tick("duration", b.until - a.from)
                a.put("text", a.getString("text") + "\n" + b.getString("text"))
                seq().set("captions", seq().list("captions").filter { it.id() != b.id() })
            }
            "captions.setTrack" -> captionTrack(p.getLong("track")).let { t -> for (k in p.keys()) if (k != "track") t.put(k, p.get(k)) }
            "captions.setStyle" -> captionTrack(p.getLong("track")).let { t ->
                val style = t.optJSONObject("style") ?: JSONObject().also { t.put("style", it) }
                for (k in p.keys()) if (k != "track") style.put(k, p.get(k))
            }
            "captions.deleteTrack" -> captionTrack(p.getLong("track")).id().let { t ->
                seq().set("captionTracks", seq().list("captionTracks").filter { it.id() != t })
                seq().set("captions", seq().list("captions").filter { it.getLong("track") != t })
            }
            else -> unmodelled(id)
        }
        return null
    }

    // ---------------------------------------------------------------- sequence, titles, markers, transitions

    private fun sequence(id: String, p: JSONObject): JSONObject {
        if (id == "sequence.linkedSelection") { content.put("linkedSelection", p.getBoolean("on")); return JSONObject() }
        return edit {
            when (id) {
                "sequence.addTracks" -> for (kind in listOf("video", "audio")) repeat(p.getInt(kind)) {
                    seq().add(kind, newTrack(kind.take(1).uppercase() + (seq().list(kind).size + 1)))
                }
                "sequence.deleteTracks" -> for (kind in listOf("video", "audio")) if (p.has(kind)) {
                    val t = track(p.getLong(kind))
                    seq().set(kind, seq().list(kind).filter { it.id() != t.id() })
                }
                "sequence.settings" -> {
                    seq().put("width", p.getInt("width")).put("height", p.getInt("height"))
                    if (p.has("sampleRate")) seq().put("sampleRate", p.getInt("sampleRate"))
                    content.put("fps", p.getDouble("fps"))
                }
                "sequence.applyVideoTransition", "sequence.applyAudioTransition" -> transition(p, cross = true)
                "sequence.removeTransition" -> for (x in p.getJSONArray("transitions").longs()) {
                    val t = trackOfTransition(x)
                    t.set("transitions", t.list("transitions").filter { it.id() != x })
                }
                "sequence.setTransition" -> {
                    val x = trackOfTransition(p.getLong("transition")).list("transitions").first { it.id() == p.getLong("transition") }
                    val length = if (p.has("frames")) frames(p.getLong("frames")) else p.getLong("duration")
                    val start = when {
                        p.has("start") -> p.getLong("start")
                        x.isNull("from") -> x.from
                        x.isNull("to") -> x.until - length
                        else -> x.from + (x.tick("duration") - length) / 2
                    }
                    x.tick("start", start); x.tick("duration", length)
                }
                "graphics.newText" -> {
                    val t = free(seq().list("video")[p.getInt("track")])
                    val at = p.getJSONArray("position")
                    val c = JSONObject().put("id", newId()).put("item", 0L).put("name", p.getString("text").lines().first()).put("sourceIn", 0.0)
                        .put("text", JSONObject().put("text", p.getString("text")).put("size", p.getDouble("size")).put("x", at.getDouble(0)).put("y", at.getDouble(1)))
                    c.tick("start", p.getLong("time")); c.put("duration", p.getDouble("seconds"))
                    if (t.list("clips").any { it.from < c.until && it.until > c.from }) refuse("the track isn't free there")
                    t.add("clips", c)
                    return@edit JSONObject().put("clip", c.id())
                }
                "graphics.setText" -> (clip(p.getLong("clip")).optJSONObject("text") ?: refuse("the clip is no title")).put("text", p.getString("text"))
                "markers.add" -> seq().add("markers", JSONObject().put("id", newId()).put("name", "").put("color", "Green").also { it.tick("time", p.getLong("time")) })
                "markers.delete" -> seq().set("markers", seq().list("markers").filter { it.id() != p.getLong("marker") })
                "markers.clearAll" -> seq().put("markers", JSONArray())
                else -> unmodelled(id)
            }
            null
        }
    }

    private fun trackOfTransition(id: Long): JSONObject = tracks().firstOrNull { t -> t.list("transitions").any { it.id() == id } } ?: refuse("transition $id not found")

    /** A transition on a clip's edge; [cross]: with the clip that touches it, when there is one. */
    private fun transition(p: JSONObject, cross: Boolean) {
        val c = clip(p.getLong("clip"))
        val t = free(trackWith(c.id()))
        val edgeIn = p.getString("edge") == "in"
        val other = if (!cross) null else t.list("clips").firstOrNull { if (edgeIn) it.until == c.from else it.from == c.until }
        val from = if (edgeIn) other else c
        val to = if (edgeIn) c else other
        val length = frames(p.getLong("frames"))
        val start = when { from == null -> c.from; to == null -> c.until - length; else -> to.from - length / 2 }
        val x = JSONObject().put("id", newId()).put("effect", p.getString("effect")).put("from", from?.id() ?: JSONObject.NULL).put("to", to?.id() ?: JSONObject.NULL)
            .put("reverse", p.optBoolean("reverse"))
        x.tick("start", start); x.tick("duration", length)
        t.set("transitions", t.list("transitions").filter { if (edgeIn) it.optLong("to") != c.id() else it.optLong("from") != c.id() } + x)
    }

    // ---------------------------------------------------------------- media

    private fun item(id: Long): JSONObject = content.list("media").firstOrNull { it.id() == id } ?: refuse("media $id not found")

    private fun media(id: String, p: JSONObject): JSONObject {
        when (id) {
            "source.open" -> source = item(p.getLong("item")).id()
            "source.insert", "source.overwrite" -> edit { putSource(id == "source.insert"); null }
            "media.makeOffline" -> edit { for (m in p.getJSONArray("items").longs()) item(m).put("offline", true); null }
            "project.moveToBin" -> edit { for (m in p.getJSONArray("items").longs()) item(m).put("bin", p.get("bin")); null }
            "project.setMarks" -> edit {
                val m = item(p.getLong("item"))
                for ((from, to) in listOf("in" to "markIn", "out" to "markOut")) if (p.isNull(from)) m.remove(to) else m.tick(to, p.getLong(from))
                null
            }
            "project.delete" -> edit {
                val gone = p.getJSONArray("items").longs()
                content.set("media", content.list("media").filter { it.id() !in gone && it.optLong("bin", -1) !in gone })
                content.set("bins", content.list("bins").filter { it.id() !in gone })
                null
            }
            else -> unmodelled(id)
        }
        return JSONObject()
    }

    private fun putSource(insert: Boolean) {
        val m = item(source ?: refuse("no source is open"))
        val from = if (m.has("markIn")) m.tick("markIn") else 0L
        // (Out is the start of the last frame)
        val until = if (m.has("markOut")) m.tick("markOut") + Math.round(TICKS_PER_SECOND / m.getDouble("fps")) else m.tick("duration")
        if (insert) shift(playhead, until - from, emptyList())
        val link = newId()
        for (kind in listOf("video", "audio")) {
            val t = free(seq().list(kind).first())
            val c = JSONObject().put("id", newId()).put("item", m.id()).put("name", m.getString("name")).put("link", link)
            c.tick("start", playhead); c.tick("duration", until - from); c.tick("sourceIn", from)
            if (!insert) carve(t, c.from, c.until, emptySet())
            t.add("clips", c)
        }
        playhead += until - from
    }
}

/**
 * The film the tests open, 25 fps and 1280×720. V1: clip 100 (0–2 s, media 1) and 101 (2–5 s, media 2), both read from 1 s
 * into their files; A1: their linked sound 110 and 111; V2 and A2 empty. Captions 400 (0–1 s) and 401 (2–3 s) on track 40.
 */
object ProjectCoverageFilm {
    const val CONTENT = "projectCoverageContent"
    const val DAMAGED = "damaged project file"
    /** The timeline's rows, from the top. */
    const val V2 = 0
    const val V1 = 1
    const val A1 = 2
    const val A2 = 3

    fun file(content: JSONObject, playhead: Long = 0): String = JSONObject().put(CONTENT, content).put("playhead", playhead).toString()

    fun content(): JSONObject {
        fun media(id: Long, name: String, seconds: Double) = JSONObject().put("id", id).put("name", name).put("duration", seconds).put("hasVideo", true)
            .put("hasAudio", true).put("width", 1280).put("height", 720).put("fps", 25.0).put("kind", "movie").put("path", JSONObject.NULL)
        fun clip(id: Long, item: Long, name: String, start: Double, seconds: Double, link: Long) = JSONObject().put("id", id).put("item", item).put("name", name)
            .put("start", start).put("duration", seconds).put("sourceIn", 1.0).put("speed", 1.0).put("link", link)
        fun track(id: Long, name: String, vararg clips: JSONObject) = JSONObject().put("id", id).put("name", name).put("clips", JSONArray(clips.toList())).put("transitions", JSONArray())
        fun caption(id: Long, start: Double, text: String) = JSONObject().put("id", id).put("start", start).put("duration", 1.0).put("text", text).put("track", 40L)
        val q = JSONObject().put("width", 1280).put("height", 720).put("sampleRate", 48000).put("mix", "Stereo")
            .put("video", JSONArray(listOf(track(10, "V1", clip(100, 1, "Beach", 0.0, 2.0, 500), clip(101, 2, "Forest", 2.0, 3.0, 501)), track(11, "V2"))))
            .put("audio", JSONArray(listOf(track(20, "A1", clip(110, 1, "Beach", 0.0, 2.0, 500), clip(111, 2, "Forest", 2.0, 3.0, 501)), track(21, "A2"))))
            .put("captionTracks", JSONArray(listOf(JSONObject().put("id", 40L).put("name", "Captions").put("enabled", true))))
            .put("captions", JSONArray(listOf(caption(400, 0.0, "Hello there friend"), caption(401, 2.0, "Second line"))))
        return JSONObject().put("fps", 25.0).put("nextId", 1000L).put("linkedSelection", true)
            .put("media", JSONArray(listOf(media(1, "beach.mp4", 10.0), media(2, "forest.mp4", 8.0)))).put("bins", JSONArray()).put("sequence", q)
    }
}
