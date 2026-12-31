package se.gendut.klipp

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import org.json.JSONArray
import org.json.JSONObject
import org.robolectric.Robolectric
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.TICKS_PER_SECOND
import java.io.File
import java.io.FileNotFoundException
import java.lang.reflect.InvocationTargetException
import java.util.concurrent.atomic.AtomicInteger

/** Files and folders as the system's picker hands them out: plain addresses, and folders with documents in them. */
class K75ControllerFiles : ContentProvider() {
    companion object {
        const val AUTHORITY = "klipp.k75"
        lateinit var dir: File
        /** Nothing can be written. */
        @Volatile var readOnly = false
        /** The folder takes no new files. */
        @Volatile var refuseNew = false
        /** Folders (names) that can't be listed. */
        val closed = HashSet<String>()

        fun reset(root: File) { dir = root; readOnly = false; refuseNew = false; closed.clear() }
    }

    private fun fileOf(uri: Uri): File {
        val s = uri.pathSegments
        return File(dir, if (s.first() != "tree") s.joinToString("/") else if (s.size >= 4) s[3] else s[1])
    }

    override fun onCreate() = true
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? {
        val f = fileOf(uri)
        val children = uri.pathSegments.size == 5 && uri.lastPathSegment == "children"
        if (children && f.name in closed) return null
        val rows = if (children) f.listFiles().orEmpty().sortedBy { it.name } else listOf(f).filter { it.exists() }
        val cols = projection ?: arrayOf(Document.COLUMN_DISPLAY_NAME)
        val c = MatrixCursor(cols)
        for (r in rows) {
            val row = arrayOfNulls<Any>(cols.size)
            for ((i, k) in cols.withIndex()) row[i] = when (k) {
                Document.COLUMN_DOCUMENT_ID -> r.relativeTo(dir).path
                Document.COLUMN_DISPLAY_NAME -> r.name
                Document.COLUMN_MIME_TYPE -> if (r.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
                Document.COLUMN_SIZE -> if (r.isDirectory) null else r.length()
                else -> null
            }
            c.addRow(row)
        }
        return c
    }

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = fileOf(uri)
        if ('w' in mode) {
            if (readOnly) throw FileNotFoundException("read only")
            if ('t' in mode) f.writeBytes(ByteArray(0))
        }
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.parseMode(mode))
    }

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uri = extras?.getParcelable("uri", Uri::class.java) ?: return null
        when (method) {
            "android:createDocument" -> {
                if (refuseNew) return Bundle()
                val f = File(fileOf(uri), extras.getString(Document.COLUMN_DISPLAY_NAME)!!)
                check(f.createNewFile())
                return Bundle().apply { putParcelable("uri", DocumentsContract.buildDocumentUriUsingTree(uri, f.relativeTo(dir).path)) }
            }
            "android:deleteDocument" -> { check(fileOf(uri).delete()); return Bundle() }
        }
        return null
    }
}

/**
 * What the ProjectController tests need beside [ProjectCoverageFixture]: picked files and folders, a film whose media have
 * files, and answers for the engine's commands the shared memory engine leaves out (import, link, place, freeze frame).
 * The answers change the memory engine's own project through its undo steps, so Undo and Redo work on them too.
 */
class K75ControllerDesk(private val fx: ProjectCoverageFixture) {
    companion object {
        private val count = AtomicInteger()
        private val contentField = ProjectCoverageMemoryEngine::class.java.getDeclaredField("content").apply { isAccessible = true }
        private val model = ProjectCoverageMemoryEngine::class.java.getDeclaredMethod("run", String::class.java, JSONObject::class.java).apply { isAccessible = true }
        private const val EPS = 1e-6

        fun clip(id: Long, item: Long, start: Double, seconds: Double, sourceIn: Double = 1.0, link: Long? = null): JSONObject =
            JSONObject().put("id", id).put("item", item).put("name", "Clip $id").put("start", start).put("duration", seconds)
                .put("sourceIn", sourceIn).put("speed", 1.0).put("link", link ?: JSONObject.NULL)

        fun transition(id: Long, effect: String, from: Long, to: Long, start: Double, seconds: Double): JSONObject =
            JSONObject().put("id", id).put("effect", effect).put("from", from).put("to", to).put("start", start).put("duration", seconds).put("reverse", false)

        /** Track [index] of [kind] ("video", "audio") in the project [content]. */
        fun track(content: JSONObject, kind: String, index: Int): JSONObject = content.getJSONObject("sequence").getJSONArray(kind).getJSONObject(index)
        fun clips(content: JSONObject, kind: String, index: Int): JSONArray = track(content, kind, index).getJSONArray("clips")
        fun media(content: JSONObject, id: Long): JSONObject = objs(content.getJSONArray("media")).first { it.getLong("id") == id }

        fun objs(a: JSONArray): List<JSONObject> = List(a.length()) { a.getJSONObject(it) }
        private fun tracks(content: JSONObject): List<JSONObject> = content.getJSONObject("sequence").let { objs(it.getJSONArray("video")) + objs(it.getJSONArray("audio")) }
        private fun newId(content: JSONObject): Long = content.getLong("nextId").also { content.put("nextId", it + 1) }
        private fun end(c: JSONObject) = c.getDouble("start") + c.getDouble("duration")
    }

    /** This test's own part of every address: what is remembered per address never meets another test's. */
    private val token = "t${count.incrementAndGet()}"
    val picked = File(fx.context.cacheDir, "k75").apply { mkdirs() }.let { root ->
        K75ControllerFiles.reset(root)
        File(root, token).apply { mkdirs() }
    }

    /** Changes an imported item before the project gets it (its size, rate, length). */
    var shape: (JSONObject) -> Unit = {}
    /** Changes an item as it is linked to another file. */
    var onLink: (JSONObject) -> Unit = {}

    init {
        SourceIds.resetForTest()
        MediaProbe.clearForTest()
        MediaProbe.reader = { _, _ -> null }
        AudioStreams.probeForTest = { listOf(2) }
        Robolectric.setupContentProvider(K75ControllerFiles::class.java, K75ControllerFiles.AUTHORITY)
        Robolectric.setupContentProvider(K75ControllerFiles::class.java, "media")
        install()
    }

    fun close() {
        MediaProbe.clearForTest()
        AudioStreams.probeForTest = null
        SourceIds.resetForTest()
    }

    // ---------------------------------------------------------------- files

    /** The address of the picked file [path] (it need not exist). */
    fun uri(path: String): Uri = Uri.Builder().scheme("content").authority(K75ControllerFiles.AUTHORITY).appendPath(token).apply { path.split('/').forEach { appendPath(it) } }.build()
    fun file(path: String) = File(picked, path)
    fun put(path: String, bytes: ByteArray = path.toByteArray()): Uri {
        file(path).apply { parentFile!!.mkdirs() }.writeBytes(bytes)
        return uri(path)
    }
    fun tree(path: String): Uri = DocumentsContract.buildTreeDocumentUri(K75ControllerFiles.AUTHORITY, "$token/$path")
    fun document(folder: String, path: String): Uri = DocumentsContract.buildDocumentUriUsingTree(tree(folder), "$token/$path")

    /** A file of Klipp's own: imported as it is, without a look at whether the phone can play it. */
    fun own(name: String): Uri = Uri.fromFile(File(fx.context.filesDir, "egna/$name").apply { parentFile!!.mkdirs(); writeBytes(name.toByteArray()) })

    // ---------------------------------------------------------------- the film

    fun links(vararg l: Pair<Long, Uri>): JSONArray = JSONArray().apply { for ((item, u) in l) put(JSONObject().put("item", item).put("uri", u.toString())) }

    /** [ProjectCoverageFilm] with its two media as picked files, opened; the files of [missing] are gone. */
    fun openFilm(missing: Set<Long> = emptySet(), size: Int = 100, change: (JSONObject) -> Unit = {}) {
        val media = listOf(1L to "beach.mp4", 2L to "forest.mp4")
        for ((id, name) in media) if (id !in missing) put(name, ByteArray(size) { (it * 31 + (it shr 7) * 17 + id).toByte() })
        fx.write("film", "Filmen", links(*media.map { (id, name) -> id to uri(name) }.toTypedArray()), change)
        fx.run { openProject("film") }
        check(fx.controller.currentId == "film" && fx.controller.snapshot.media.size >= 2) { "the film didn't open: ${fx.messages}" }
        if (missing.isEmpty()) fx.messages.clear()
    }

    // ---------------------------------------------------------------- the engine

    /** The memory engine's project as it is, to be changed within an edit. */
    private fun content(e: ProjectCoverageMemoryEngine) = contentField.get(e) as JSONObject

    /** Command [id] as the memory engine itself does it, then [then] on its project – all in one edit. */
    fun after(id: String, then: (JSONObject, JSONObject) -> Unit) {
        val e = fx.engine
        e.answer(id) { p ->
            e.edit {
                val r = try { model.invoke(e, id, p) as JSONObject } catch (x: InvocationTargetException) { throw x.targetException }
                then(p, content(e))
                r
            }
        }
    }

    /** Command [id] done by [change] on the project. */
    fun answer(id: String, change: (JSONObject, JSONObject) -> JSONObject?) {
        val e = fx.engine
        e.answer(id) { p -> e.edit { change(p, content(e)) } }
    }

    /** The answers for the engine the controller has now (again after a restart). */
    fun install() {
        answer("file.import", ::import)
        answer("media.relink") { p, c -> media(c, p.getLong("item")).put("path", p.getString("path")).put("offline", false).let(onLink); null }
        answer("timeline.place", ::place)
        answer("clip.insertFrameHoldSegment", ::hold)
        fx.engine.answer("transcript.forget") { JSONObject() }
    }

    /** The kind goes by the extension, as the controller passes it on: a video, a sound, a picture – or nothing (.bad). */
    var importReceipts = true
    var rejectImport: (Int) -> Boolean = { false }
    var importReceipt: (JSONObject) -> Unit = {}
    private fun import(p: JSONObject, c: JSONObject): JSONObject {
        val accepted = JSONArray()
        val items = JSONArray()
        val errors = JSONArray()
        val paths = p.getJSONArray("paths")
        for (i in 0 until paths.length()) {
            val path = paths.getString(i)
            val ext = path.substringAfterLast('.')
            if (ext == "bad" || rejectImport(i)) { errors.put(path); continue }
            val video = ext != "wav"
            val m = JSONObject().put("id", newId(c)).put("name", path.substringAfterLast('/')).put("path", path).put("duration", 4.0)
                .put("hasVideo", video).put("hasAudio", ext != "jpg").put("fps", 30.0)
                .put("width", if (video) 1920 else 0).put("height", if (video) 1080 else 0).put("kind", if (ext == "jpg") "still" else if (video) "movie" else "audio")
            accepted.put(path)
            shape(m)
            c.getJSONArray("media").put(m)
            items.put(m.getLong("id"))
        }
        return JSONObject().put("items", items).put("errors", errors).apply { if (importReceipts) put("itemPaths", accepted) }.also(importReceipt)
    }

    /** The marked part of an item on the named tracks, over what lies there. */
    private fun place(p: JSONObject, c: JSONObject): JSONObject {
        val m = media(c, p.getLong("item"))
        val from = m.optDouble("markIn", 0.0)
        val until = if (m.has("markOut")) m.getDouble("markOut") + 1.0 / m.getDouble("fps") else m.getDouble("duration")
        val start = p.getLong("time").toDouble() / TICKS_PER_SECOND
        val length = until - from
        val link = if (p.has("track") && p.has("audioTrack")) newId(c) else null
        val made = JSONArray()
        for ((key, kind) in listOf("track" to "video", "audioTrack" to "audio")) {
            if (!p.has(key)) continue
            val t = track(c, kind, p.getString(key).drop(1).toInt() - 1)
            val left = JSONArray()
            for (x in objs(t.getJSONArray("clips"))) {
                val a = x.getDouble("start"); val b = end(x)
                if (b <= start + EPS || a >= start + length - EPS) { left.put(x); continue }
                check(!(a < start - EPS && b > start + length + EPS)) { "placed in the middle of a clip" }
                if (a < start - EPS) { x.put("duration", start - a); left.put(x) }
                else if (b > start + length + EPS) {
                    val d = start + length - a
                    left.put(x.put("start", a + d).put("duration", b - a - d).put("sourceIn", x.getDouble("sourceIn") + d * x.getDouble("speed")))
                }
            }
            val id = newId(c)
            left.put(clip(id, m.getLong("id"), start, length, from, link).put("name", m.getString("name")))
            t.put("clips", left)
            made.put(id)
        }
        return JSONObject().put("clips", made)
    }

    /** A freeze frame put into a clip: every track is cut there and what follows moves on. */
    private fun hold(p: JSONObject, c: JSONObject): JSONObject {
        val at = p.getLong("time").toDouble() / TICKS_PER_SECOND
        val length = p.getDouble("seconds")
        val links = HashMap<Long, Long>()
        val made = newId(c)
        for (t in tracks(c)) {
            val all = t.getJSONArray("clips")
            for (x in objs(all)) {
                val a = x.getDouble("start")
                if (a >= at - EPS) { x.put("start", a + length); continue }
                if (end(x) <= at + EPS) continue
                val tail = JSONObject(x.toString()).put("id", newId(c)).put("start", at + length).put("duration", end(x) - at)
                    .put("sourceIn", x.getDouble("sourceIn") + (at - a) * x.getDouble("speed"))
                if (!x.isNull("link")) tail.put("link", links.getOrPut(x.getLong("link")) { newId(c) })
                x.put("duration", at - a)
                all.put(tail)
                if (x.getLong("id") == p.getLong("clip"))
                    all.put(clip(made, x.getLong("item"), at, length, tail.getDouble("sourceIn")).put("hold", tail.getDouble("sourceIn")))
            }
        }
        return JSONObject().put("clip", made)
    }
}
