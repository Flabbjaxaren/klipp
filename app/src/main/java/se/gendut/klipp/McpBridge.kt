package se.gendut.klipp

import android.graphics.Bitmap
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.View
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import se.gendut.klipp.engine.ProjectController
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A small MCP server inside the app, so an agent (Claude Code on the computer) can see and drive Klipp over adb:
 *
 *     adb forward tcp:8765 localabstract:klipp-mcp
 *     claude mcp add --transport http klipp http://127.0.0.1:8765/mcp
 *
 * Off unless turned on in Settings. It listens on an abstract local socket (never the network) and only answers adb –
 * the shell user, who can do all of this on the phone anyway; other apps on the phone are turned away. Streamable HTTP with plain JSON
 * answers (no event stream): initialize, tools/list, tools/call.
 */
object McpBridge {
    const val SOCKET = "klipp-mcp"
    private const val SHELL_UID = 2000

    @Volatile var activity: ComponentActivity? = null
    @Volatile private var state: EditorState? = null
    @Volatile private var ui: AppUi? = null
    @Volatile private var controller: ProjectController? = null
    /** The clips' grades (for the render diagnostics: a chunk's key holds them). */
    @Volatile var gradesOf: (() -> Map<Long, se.gendut.klipp.engine.ClipGrade>)? = null
    /** The grades themselves (test runs set a clip's grade and stabilization through the tool "grade"). */
    @Volatile var gradeState: GradeState? = null
    /** Test builds: the timeline look (Look panel), for the lut_import tool's look option. */
    @Volatile var timelineLook: ColorGrade? = null
    /** Test builds: the program monitor's playback (scrub hooks). */
    @Volatile var playbackRef: se.gendut.klipp.engine.ProgramPlayback? = null
    @Volatile private var server: LocalServerSocket? = null
    private val conns = java.util.Collections.synchronizedSet(HashSet<LocalSocket>())

    fun attach(state: EditorState, ui: AppUi, controller: ProjectController?) {
        this.state = state; this.ui = ui; this.controller = controller
    }

    /** Drop the closed editor even if the process stays alive. A replacement
     * activity may already have attached its own editor before disposal. */
    fun detach(owner: EditorState) {
        if (state !== owner) return
        controller = null
        state = null
        ui = null
        gradesOf = null
        gradeState = null
        timelineLook = null
    }

    /** Listen (the setting "let the computer control Klipp" is on). */
    @Synchronized fun start() {
        if (server != null) return
        val srv = runCatching { LocalServerSocket(SOCKET) }.getOrElse { CrashReport.note("mcp: no socket: ${it.message}"); return }
        server = srv
        Thread({
            while (server === srv) {
                val s = runCatching { srv.accept() }.getOrNull() ?: run { if (server === srv) Thread.sleep(100); null } ?: continue
                if (server !== srv) { runCatching { s.close() }; break }
                val uid = runCatching { s.peerCredentials.uid }.getOrDefault(-1)
                if (uid != SHELL_UID && uid != Process.myUid()) { runCatching { s.close() }; continue }
                conns += s
                Thread({ try { serve(s) } finally { conns -= s } }, "mcp-conn").apply { isDaemon = true }.start()
            }
        }, "mcp").apply { isDaemon = true }.start()
    }

    /** Stop listening and drop the connections (the setting turned off). */
    @Synchronized fun stop() {
        val srv = server ?: return
        server = null
        // closing doesn't wake a waiting accept(): connect once so it returns and sees it is stopped
        runCatching { LocalSocket().use { it.connect(android.net.LocalSocketAddress(SOCKET)) } }
        runCatching { srv.close() }
        synchronized(conns) { conns.forEach { runCatching { it.close() } }; conns.clear() }
    }

    // ------------------------------------------------------------------ HTTP (just enough of it)

    private fun serve(s: LocalSocket) = runCatching {
        s.use {
            val input = BufferedInputStream(s.inputStream)
            val out = s.outputStream
            while (true) {
                val line = readLine(input) ?: break
                if (line.isEmpty()) continue
                val method = line.substringBefore(' ')
                val headers = HashMap<String, String>()
                while (true) {
                    val h = readLine(input) ?: return@use
                    if (h.isEmpty()) break
                    headers[h.substringBefore(':').trim().lowercase()] = h.substringAfter(':').trim()
                }
                val len = headers["content-length"]?.toIntOrNull() ?: 0
                val body = ByteArray(len).also { b -> var r = 0; while (r < len) { val n = input.read(b, r, len - r); if (n < 0) break; r += n } }
                when (method) {
                    "POST" -> {
                        val text = String(body, Charsets.UTF_8).trim()
                        val reply: String? = if (text.startsWith("[")) {
                            val arr = JSONArray(text)
                            val outs = JSONArray()
                            for (i in 0 until arr.length()) handle(arr.getJSONObject(i))?.let { outs.put(it) }
                            if (outs.length() == 0) null else outs.toString()
                        } else handle(JSONObject(text))?.toString()
                        if (reply == null) respond(out, 202, "Accepted", null) else respond(out, 200, "OK", reply)
                    }
                    "DELETE" -> respond(out, 200, "OK", null)
                    else -> respond(out, 405, "Method Not Allowed", null)
                }
            }
        }
    }

    private fun readLine(input: InputStream): String? {
        val b = ByteArrayOutputStream()
        while (true) {
            val c = input.read()
            if (c < 0) return if (b.size() == 0) null else b.toString(Charsets.UTF_8.name())
            if (c == '\n'.code) return b.toString(Charsets.UTF_8.name()).trimEnd('\r')
            b.write(c)
        }
    }

    private fun respond(out: OutputStream, code: Int, reason: String, json: String?) {
        val body = json?.toByteArray(Charsets.UTF_8) ?: ByteArray(0)
        val head = buildString {
            append("HTTP/1.1 $code $reason\r\n")
            if (json != null) append("Content-Type: application/json\r\n")
            append("Content-Length: ${body.size}\r\nConnection: keep-alive\r\n\r\n")
        }
        out.write(head.toByteArray(Charsets.US_ASCII)); out.write(body); out.flush()
    }

    // ------------------------------------------------------------------ JSON-RPC / MCP

    private fun handle(msg: JSONObject): JSONObject? {
        if (!msg.has("id")) return null // a notification
        val id = msg.get("id")
        val params = msg.optJSONObject("params") ?: JSONObject()
        fun ok(r: JSONObject) = JSONObject().put("jsonrpc", "2.0").put("id", id).put("result", r)
        return when (msg.optString("method")) {
            "initialize" -> ok(JSONObject()
                .put("protocolVersion", params.optString("protocolVersion", "2025-06-18"))
                .put("capabilities", JSONObject().put("tools", JSONObject()))
                .put("serverInfo", JSONObject().put("name", "klipp").put("version", BuildConfigShim.version))
                .put("instructions", "Klipp, the video editor on the phone. Read with app_state/timeline/ui_nodes/screenshot; edit through the " +
                    "engine (engine_commands lists them, engine_exec runs one – one undo step each); touch with tap/drag (window pixels)."))
            "ping" -> ok(JSONObject())
            "tools/list" -> ok(JSONObject().put("tools", JSONArray(TOOLS.map { it.spec() })))
            "tools/call" -> {
                val name = params.optString("name")
                val args = params.optJSONObject("arguments") ?: JSONObject()
                val tool = TOOLS.firstOrNull { it.name == name }
                val content = runCatching { tool?.run?.invoke(args) ?: error("no tool $name") }
                ok(content.fold(
                    { JSONObject().put("content", it) },
                    { e -> JSONObject().put("isError", true).put("content", JSONArray().put(text("${e.javaClass.simpleName}: ${e.message}"))) },
                ))
            }
            else -> JSONObject().put("jsonrpc", "2.0").put("id", id)
                .put("error", JSONObject().put("code", -32601).put("message", "unknown method ${msg.optString("method")}"))
        }
    }

    private class Tool(val name: String, val description: String, val props: JSONObject = JSONObject(), val required: List<String> = emptyList(),
                       val run: (JSONObject) -> JSONArray) {
        fun spec(): JSONObject = JSONObject().put("name", name).put("description", description)
            .put("inputSchema", JSONObject().put("type", "object").put("properties", props).put("required", JSONArray(required)))
    }

    private fun prop(type: String, description: String) = JSONObject().put("type", type).put("description", description)
    private fun text(s: String) = JSONObject().put("type", "text").put("text", s)
    private fun texts(s: String) = JSONArray().put(text(s))
    private fun ctl() = controller ?: error("the engine isn't running (prototype mode)")
    private fun st() = state ?: error("the app isn't showing yet")

    /** [block] on the main thread, waited for (up to 10 s). */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: Result<T>? = null
        val done = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post { result = runCatching(block); done.countDown() }
        if (!done.await(10, TimeUnit.SECONDS)) error("the app's main thread didn't answer in 10 s")
        return result!!.getOrThrow()
    }

    // (no text mode since the UI build: titles and captions are added in Edit, the transcript is Edit's other view)
    private val MODE_NAMES = listOf("edit", "color", "audio")

    private val TOOLS: List<Tool> by lazy { listOf(
        Tool("app_state", "Version, mode (edit/color/audio/text), playhead and playing, the selection, whether Properties is open; " +
            "while an edge is dragged, the trim monitor's frame (trim: item, sec, ending, pair).") {
            val s = st()
            val o = onMain {
                fun tv(v: TrimView) = JSONObject().put("item", v.item).put("sec", v.sec).put("ending", v.ending)
                JSONObject().put("version", BuildConfigShim.version)
                    .put("mode", MODE_NAMES.getOrNull(ui?.page?.value?.let { kotlin.math.round(it).toInt() } ?: 0))
                    .put("playhead", s.playhead.toDouble()).put("playing", s.playing).put("scrubbing", s.scrubbing).put("holdStill", s.holdStill)
                    .put("selected", s.selected).put("multi", JSONArray(s.multi.toList())).put("inspecting", s.inspecting)
                    .put("projectEnd", s.projectEnd.toDouble())
                    .put("trim", s.trimView?.let { v -> tv(v).put("pair", v.pair?.let(::tv) ?: JSONObject.NULL) } ?: JSONObject.NULL)
            }
            texts(o.toString(2))
        },
        Tool("timeline", "The engine's project state as JSON: the active sequence (tracks, clips, transitions, captions, markers; " +
            "times in seconds). media=true adds the media pool.", JSONObject().put("media", prop("boolean", "include the media pool"))) { a ->
            val o = JSONObject(runBlocking { ctl().engine.snapshotJson() })
            if (!a.optBoolean("media")) { o.remove("media"); o.remove("bins") }
            texts(o.toString())
        },
        Tool("engine_commands", "The engine's commands: id, label and parameters. filter = part of the id or label.",
            JSONObject().put("filter", prop("string", "only commands whose id or label contains this"))) { a ->
            val r = runBlocking { ctl().engine.exec("command.list") }
            val list = r.optJSONArray("commands") ?: r.optJSONArray("value") ?: JSONArray()
            val f = a.optString("filter").lowercase()
            val out = StringBuilder()
            for (i in 0 until list.length()) {
                val c = list.optJSONObject(i) ?: continue
                val id = c.optString("id"); val label = c.optString("label")
                if (f.isNotEmpty() && f !in id.lowercase() && f !in label.lowercase()) continue
                out.append(id).append(" – ").append(label).append("  ").append(c.optString("params")).append('\n')
            }
            texts(out.toString().ifEmpty { if (f.isEmpty()) r.toString() else "no command matches \"$f\"" })
        },
        Tool("engine_exec", "Run an engine command (as the app's own edits do: one undo step, the timeline follows, the project is saved).",
            JSONObject().put("command", prop("string", "command id, e.g. timeline.split")).put("params", prop("object", "its parameters")),
            listOf("command")) { a ->
            val r = runBlocking(Dispatchers.Main) { ctl().execExternal(a.getString("command"), a.optJSONObject("params") ?: JSONObject()) }
            texts(r.toString())
        },
        Tool("screenshot", "The app's window as a JPEG (the video surfaces included). scale: 0.1–1 (default 0.5).",
            JSONObject().put("scale", prop("number", "size relative to the screen"))) { a -> JSONArray().put(shot(a.optDouble("scale", 0.5))) },
        Tool("ui_nodes", "What is on screen: elements with a test tag, text or description and their bounds in window pixels (for tap/drag). " +
                "The topmost window (dialog, sheet) comes first; a full-screen page can cover elements still listed after it.",
            JSONObject().put("filter", prop("string", "only elements whose tag/text/description contains this"))) { a ->
            texts(nodes(a.optString("filter")).joinToString("\n") { n -> "${n.label}  [${n.l},${n.t},${n.r},${n.b}]" }.ifEmpty { "nothing matches" })
        },
        Tool("tap", "Tap at window pixel (x, y), or on an element by test tag or text (node).",
            JSONObject().put("x", prop("number", "")).put("y", prop("number", "")).put("node", prop("string", "test tag or text"))) { a ->
            val (x, y) = point(a, "x", "y", "node")
            gesture(listOf(x to y, x to y), 60, 0, false)
            texts("tapped ($x, $y)")
        },
        Tool("drag", "A finger from (x1, y1) to (x2, y2) over duration_ms (and on through then's points), held hold_ms before lifting. shot_while_held=true returns a " +
            "screenshot taken while the finger is still down (e.g. a magnifier). press_ms: rest before moving (a long press).",
            JSONObject().put("x1", prop("number", "")).put("y1", prop("number", "")).put("x2", prop("number", "")).put("y2", prop("number", ""))
                .put("from_node", prop("string", "start on this element instead of (x1, y1)"))
                .put("duration_ms", prop("number", "default 400")).put("press_ms", prop("number", "default 0"))
                .put("hold_ms", prop("number", "default 0")).put("shot_while_held", prop("boolean", "")).put("scale", prop("number", "screenshot scale"))
                .put("then", prop("array", "more points [[x, y], …] the finger goes on to after (x2, y2), each over then_ms (before it lifts)"))
                .put("then_ms", prop("number", "default 200")),
            listOf("x2", "y2")) { a ->
            val (x1, y1) = point(a, "x1", "y1", "from_node")
            val x2 = a.getDouble("x2").toFloat(); val y2 = a.getDouble("y2").toFloat()
            val dur = a.optLong("duration_ms", 400).coerceIn(16, 10_000)
            val steps = (dur / 16).toInt().coerceAtLeast(1)
            val path = ArrayList<Pair<Float, Float>>()
            path += x1 to y1
            val press = a.optLong("press_ms", 0)
            if (press > 0) repeat((press / 16).toInt()) { path += x1 to y1 }
            for (i in 1..steps) path += (x1 + (x2 - x1) * i / steps) to (y1 + (y2 - y1) * i / steps)
            // (and on: e.g. a swipe down and back up before the finger lifts)
            a.optJSONArray("then")?.let { pts ->
                val legSteps = (a.optLong("then_ms", 200).coerceIn(16, 10_000) / 16).toInt().coerceAtLeast(1)
                for (k in 0 until pts.length()) {
                    val pt = pts.getJSONArray(k)
                    val (fx, fy) = path.last()
                    val tx = pt.getDouble(0).toFloat(); val ty = pt.getDouble(1).toFloat()
                    for (i in 1..legSteps) path += (fx + (tx - fx) * i / legSteps) to (fy + (ty - fy) * i / legSteps)
                }
            }
            val shot = gesture(path, 16, a.optLong("hold_ms", 0), a.optBoolean("shot_while_held"), a.optDouble("scale", 0.5))
            JSONArray().put(text("dragged ($x1, $y1) → ($x2, $y2)")).also { if (shot != null) it.put(shot) }
        },
        Tool("pinch", "Two fingers around (x, y), from span1 to span2 pixels apart (horizontally) over duration_ms: pinch zoom.",
            JSONObject().put("x", prop("number", "")).put("y", prop("number", "")).put("span1", prop("number", ""))
                .put("span2", prop("number", "")).put("duration_ms", prop("number", "default 500")),
            listOf("x", "y", "span1", "span2")) { a ->
            pinch(a.getDouble("x").toFloat(), a.getDouble("y").toFloat(), a.getDouble("span1").toFloat(), a.getDouble("span2").toFloat(),
                a.optLong("duration_ms", 500).coerceIn(50, 5000))
            texts("pinched")
        },
        Tool("set_playhead", "Stop and move the playhead to a time (seconds).", JSONObject().put("seconds", prop("number", "")), listOf("seconds")) { a ->
            val t = a.getDouble("seconds").toFloat()
            onMain { st().playing = false; st().playhead = t }
            texts("playhead at $t s")
        },
        Tool("set_mode", "Switch mode: edit, color or audio.", JSONObject().put("mode", prop("string", "edit | color | audio")), listOf("mode")) { a ->
            val i = MODE_NAMES.indexOf(a.getString("mode").lowercase()).also { require(it >= 0) { "mode is one of $MODE_NAMES" } }
            val page = ui?.page ?: error("no app")
            runBlocking(Dispatchers.Main) { page.snapTo(i.toFloat()) }
            texts("mode ${MODE_NAMES[i]}")
        },
        Tool("select", "Select a clip by id (null clears the selection); inspect=true opens its Properties. clips and/or captions " +
                "(id lists) select a group instead, as the selection box does.",
            JSONObject().put("clip", prop("number", "clip id")).put("inspect", prop("boolean", ""))
                .put("clips", JSONObject().put("type", "array").put("items", prop("number", "clip id")))
                .put("captions", JSONObject().put("type", "array").put("items", prop("number", "caption id")))) { a ->
            if (a.has("clips") || a.has("captions")) {
                fun ids(k: String) = a.optJSONArray(k)?.let { arr -> (0 until arr.length()).map { arr.getLong(it) }.toSet() }.orEmpty()
                val clips = ids("clips"); val caps = ids("captions")
                onMain { st().lassoSelectAll(clips, caps, add = false) }
                return@Tool texts("selected clips $clips, captions $caps")
            }
            val id = if (a.isNull("clip")) null else a.optLong("clip")
            onMain { st().selected = id; if (id == null) st().multi = emptySet(); st().inspecting = id != null && a.optBoolean("inspect") }
            texts("selected $id")
        },
        Tool("projects", "Projects: op=list (id, name, modified, current), op=open (id; the current one is saved first), " +
                "op=new (name, width, height, fps: an empty project with one sequence, opened), op=export_package (id, path, " +
                "media: as Projects → Export, to a file path), op=import_package (path; cancel_ms: cancel the import that long " +
                "after it starts), op=files (the app's project files, versions and unpacked media folders with their ages in s, to see what an import left). " +
                "For test runs that work in a project of their own and reopen the user's afterwards.",
            JSONObject().put("op", prop("string", "list | open | new | export_package | import_package | files")).put("id", prop("string", "project id (open, export_package)"))
                .put("name", prop("string", "new")).put("width", prop("number", "new")).put("height", prop("number", "new")).put("fps", prop("number", "new"))
                .put("path", prop("string", "export_package, import_package")).put("media", prop("boolean", "export_package"))
                .put("cancel_ms", prop("number", "import_package")).put("first_clip", prop("boolean", "new: mono, its sequence made by the first import")),
            listOf("op")) { a ->
            val c = ctl()
            when (a.getString("op")) {
                "list" -> texts(JSONArray().apply {
                    for (p in c.listProjects()) put(JSONObject().put("id", p.id).put("name", p.name).put("modified", p.modified).put("current", p.id == c.currentId))
                }.toString())
                "open" -> {
                    val id = a.getString("id")
                    runBlocking { c.openProject(id).join() }
                    texts(JSONObject().put("current", c.currentId).put("opened", c.currentId == id).toString())
                }
                "new" -> {
                    if (a.optBoolean("first_clip")) runBlocking { c.newProject(name = a.optString("name"), fps = a.optDouble("fps", 24.0), mono = true).join() }
                    else runBlocking { c.newProject(a.optString("name"), a.optInt("width", 1920), a.optInt("height", 1080), a.optDouble("fps", 25.0)).join() }
                    texts(JSONObject().put("current", c.currentId).toString())
                }
                "export_package" -> {
                    val f = java.io.File(a.getString("path"))
                    runBlocking { c.exportProject(a.getString("id"), a.optBoolean("media", true), android.net.Uri.fromFile(f)).join() }
                    texts(JSONObject().put("path", f.path).put("exists", f.exists()).put("size", f.length()).toString())
                }
                "import_package" -> {
                    val before = c.listProjects().map { it.id }.toSet()
                    val cancel = a.optLong("cancel_ms", 0L)
                    val t0 = System.currentTimeMillis()
                    val cancelled = runBlocking {
                        val job = c.importProject(android.net.Uri.fromFile(java.io.File(a.getString("path"))))
                        if (cancel > 0) { kotlinx.coroutines.delay(cancel); val was = job.isActive; job.cancel(); job.join(); was } else { job.join(); false }
                    }
                    val added = c.listProjects().filter { it.id !in before }.map { JSONObject().put("id", it.id).put("name", it.name) }
                    texts(JSONObject().put("ms", System.currentTimeMillis() - t0).put("cancelled", cancelled).put("added", JSONArray(added)).toString())
                }
                "files" -> {
                    val fd = (activity ?: error("no activity")).filesDir
                    texts(JSONObject()
                        .put("projekt", JSONArray(java.io.File(fd, "projekt").list().orEmpty().sorted()))
                        .put("media", JSONArray(java.io.File(fd, "media").listFiles().orEmpty().sortedBy { it.name }.map { d ->
                            JSONObject().put("dir", d.name).put("files", d.list()?.size ?: 0).put("bytes", d.walkTopDown().filter { it.isFile }.sumOf { it.length() })
                                .put("age_s", (System.currentTimeMillis() - d.lastModified()) / 1000) }))
                        // (how long ago each project file changed: the leftovers sweep takes only what is old enough)
                        .put("age_s", JSONObject().also { o -> java.io.File(fd, "projekt").listFiles().orEmpty().filter { it.isFile }
                            .forEach { o.put(it.name, (System.currentTimeMillis() - it.lastModified()) / 1000) } })
                        .put("versions", JSONArray(java.io.File(fd, "projekt/versions").list().orEmpty().sorted()))
                        .put("free", fd.usableSpace).toString())
                }
                else -> error("op is list, open, new, export_package, import_package or files")
            }
        },
        Tool("grade", "A clip's grade: op=get (the grade as JSON, with its node cache's status), op=set (grade: JSON as get " +
                "returns it; {} = neutral), op=stabilize (strength 0–1: analyses the clip as the Stabilize button does), op=status " +
                "(the stabilization running: clip, progress, message).",
            JSONObject().put("op", prop("string", "get | set | stabilize | status")).put("clip", prop("number", "clip id"))
                .put("grade", prop("object", "set")).put("strength", prop("number", "stabilize, default 0.6")),
            listOf("op")) { a ->
            val gs = gradeState ?: error("the app isn't showing yet")
            val sv = StabService
            when (a.getString("op")) {
                "get" -> {
                    val id = a.getLong("clip")
                    val g = onMain { gs.of(id) }
                    texts(JSONObject().put("clip", id).put("grade", g.toJson()).put("nodeCache", se.gendut.klipp.engine.NodeCache.status(id) ?: JSONObject.NULL).toString())
                }
                "set" -> {
                    val id = a.getLong("clip")
                    val g = se.gendut.klipp.engine.ClipGrade.fromJson(a.getJSONObject("grade"))
                    onMain { gs.set(id, g) }
                    texts(JSONObject().put("clip", id).put("grade", onMain { gs.of(id) }.toJson()).toString())
                }
                "stabilize" -> {
                    val id = a.getLong("clip")
                    val ctx = activity ?: error("no activity")
                    onMain {
                        val c = gs.clipInfo?.invoke(id) ?: error("clip $id isn't a video clip from a file")
                        sv.start(ctx, gs, c, a.optDouble("strength", 0.6).toFloat())
                    }
                    texts("stabilizing $id")
                }
                "status" -> texts(onMain { JSONObject().put("clip", sv.target ?: JSONObject.NULL).put("progress", sv.progress?.toDouble() ?: JSONObject.NULL).put("message", sv.message ?: JSONObject.NULL) }.toString())
                else -> error("op is get, set, stabilize or status")
            }
        },
        Tool("logs", "The app's recent event trail (the same as in crash reports).") { texts(CrashReport.trail().joinToString("\n")) },
        Tool("speech_raw", "Measuring a speech model's word-edge offsets: on = word transcripts hold each word's raw DTW times (10 ms) with " +
                "its first/last token's length in the last digit, not word edges – transcribe test recordings, read them, and turn it off again.",
            JSONObject().put("on", prop("boolean", "raw DTW times in word transcripts"))) { a ->
            if (a.has("on")) se.gendut.klipp.engine.Whisper.rawDtw = a.optBoolean("on")
            texts("raw DTW: ${se.gendut.klipp.engine.Whisper.rawDtw}")
        },
        Tool("threads", "The app's threads and where each one is (stack traces), for a hang: name = part of the thread's name to show only those.",
            JSONObject().put("name", prop("string", "part of a thread name (optional)"))) { a ->
            val want = a.optString("name")
            texts(Thread.getAllStackTraces().entries.filter { want.isEmpty() || it.key.name.contains(want, true) }.sortedBy { it.key.name }
                .joinToString("\n\n") { (t, st) -> "${t.name} (${t.state})\n" + st.take(40).joinToString("\n") { "  at $it" } })
        },
        Tool("import_files", "Import files by path (e.g. the app's external files dir) through the app's own import, as the picker does " +
                "(a MotionCam .mcraw is developed first, as from the MotionCam picker: its placeholder at once, the develop in its place).",
            JSONObject().put("paths", JSONObject().put("type", "array").put("items", prop("string", "absolute path")))) { a ->
            val arr = a.getJSONArray("paths")
            val uris = (0 until arr.length()).map { android.net.Uri.fromFile(java.io.File(arr.getString(it))) }
            val c = ctl()
            if (uris.any { it.path.orEmpty().endsWith(".mcraw", ignoreCase = true) }) {
                val ctx = activity ?: error("no activity")
                @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
                kotlinx.coroutines.GlobalScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                    importMcraw(ctx, uris, onEach = { c.import(it) }) { msg -> CrashReport.note("bridge import: $msg") }
                }
                texts("importing ${uris.size} files (MotionCam developed first; see mcraw_log.txt)")
            } else {
                c.import(uris)
                texts("importing ${uris.size} files")
            }
        },
        Tool("render_diag", "Pre-render diagnostics: op=live deletes the renders (of every project) and holds rendering (the timeline plays live), op=resume lets it render again; op=hold holds rendering and keeps the renders; op=status: what is being made (pre-render progress, proxies and node caches in progress); op=rebuild makes the player build its composition again (nothing deleted); op=chunks lists the timeline's chunks (a, b, ready); op=copy copies the chunk and joined files that exist to the app's external files/diag; op=render renders a..b into files/diag/<name>.mp4 without the cache (mode chunk: as a chunk, from the proxies; export: export settings from the originals; grades: overrides for this render only).",
            JSONObject().put("op", prop("string", "live | resume | hold | rebuild | status | chunks | copy | render")).put("a", prop("number", "s")).put("b", prop("number", "s"))
                .put("mode", prop("string", "chunk | export")).put("name", prop("string", "file name"))
                .put("grades", prop("object", "op=render: grades for this render only, clip id → grade JSON (the project's grades are left as they are)"))
                .put("passes", prop("boolean", "op=render: count Klipp's GPU stages (nodes, film, …) during the render – glFinish around each, so not for timing"))) { a ->
            val c = ctl(); val ctx = activity ?: error("no activity")
            val snap = c.snapshot
            val grades = gradesOf?.invoke().orEmpty().toMutableMap().also { g ->
                a.optJSONObject("grades")?.let { o -> o.keys().forEach { k -> k.toLongOrNull()?.let { id -> g[id] = se.gendut.klipp.engine.ClipGrade.fromJson(o.optJSONObject(k)) } } }
            }
            val dirOut = java.io.File(ctx.getExternalFilesDir(null), "diag").apply { mkdirs() }
            val chunks = se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, c::uriOf)
                ?.let { p -> se.gendut.klipp.engine.RenderCache.chunks(p, { id -> grades[id] }, c::uriOf, snap.fps, se.gendut.klipp.engine.VideoPipeline.renderShortFor(p.width, p.height)) }.orEmpty()
            when (a.optString("op")) {
                // the timeline live: nothing rendered and nothing being rendered, until "resume"
                "live" -> { se.gendut.klipp.engine.RenderCache.hold = true; se.gendut.klipp.engine.RenderCache.clear(); texts("live: renders deleted, rendering held") }
                "resume" -> { se.gendut.klipp.engine.RenderCache.hold = false; texts("rendering resumed") }
                // (test runs: the whole timeline rendered – as the project settings' "Render timeline")
                "all" -> { onMain { se.gendut.klipp.engine.RenderCache.halted = false; se.gendut.klipp.engine.RenderCache.renderAll = true }; texts("rendering the timeline") }
                // (test runs: hold rendering without deleting anything – the renders of every project stay)
                // (test runs: what is still being made – the pre-render, proxies, node caches)
                "status" -> texts(onMain {
                    JSONObject().put("hold", se.gendut.klipp.engine.RenderCache.hold)
                        .put("render", se.gendut.klipp.engine.RenderCache.progress?.toDouble() ?: JSONObject.NULL)
                        .put("proxies", JSONObject(se.gendut.klipp.engine.Proxies.progress.toMap()))
                        .put("nodeCache", JSONObject(se.gendut.klipp.engine.NodeCache.progress.mapKeys { it.key.toString() }))
                }.toString())
                "hold" -> { se.gendut.klipp.engine.RenderCache.hold = true; texts("rendering held, renders kept") }
                // (test runs: the player builds its composition again, nothing deleted – as after any change)
                "rebuild" -> { onMain { se.gendut.klipp.engine.RenderCache.touch() }; texts("rebuild asked") }
                "chunks" -> texts(chunks.joinToString("\n") { k -> "%.4f–%.4f ready=%s heavy=%s %s".format(java.util.Locale.ROOT, k.a, k.b, se.gendut.klipp.engine.RenderCache.isReady(k), k.heavy, k.hash.take(12)) })
                "copy" -> {
                    dirOut.listFiles()?.filter { it.name.startsWith("chunk_") || it.name.startsWith("join_") }?.forEach { it.delete() }
                    val files = se.gendut.klipp.engine.RenderCache.diagFiles(chunks)
                    texts(files.joinToString("\n") { (kind, at, f) ->
                        val to = java.io.File(dirOut, "%s_%08.4f.mp4".format(java.util.Locale.ROOT, kind, at)); f.copyTo(to, overwrite = true); to.path })
                }
                "render" -> {
                    val from = a.getDouble("a"); val to = a.getDouble("b")
                    val out = java.io.File(dirOut, a.optString("name", "range") + ".mp4")
                    val exp = if (a.optString("mode") == "export") se.gendut.klipp.engine.ExportSettings(codec = androidx.media3.common.MimeTypes.VIDEO_H264, audio = false, hdr = false, bitDepth = 8) else null
                    val count = a.optBoolean("passes")
                    val was = se.gendut.klipp.engine.PassTimes.enabled
                    if (count) { se.gendut.klipp.engine.PassTimes.resetCounts(); se.gendut.klipp.engine.PassTimes.enabled = true }
                    val t0 = android.os.SystemClock.elapsedRealtime()
                    val r = try { runBlocking { se.gendut.klipp.engine.RenderCache.renderRange(ctx, snap, c::uriOf, grades, from, to, out, exp) } }
                        finally { if (count) se.gendut.klipp.engine.PassTimes.enabled = was }
                    val ms = android.os.SystemClock.elapsedRealtime() - t0
                    val passes = if (count) " passes ${se.gendut.klipp.engine.PassTimes.counts().toSortedMap()}" else ""
                    texts(r.fold({ "rendered ${out.path} (${out.length()} bytes) in $ms ms$passes" }, { "failed: ${it.message}" + generateSequence(it.cause) { c -> c.cause }.take(6).joinToString("") { c -> "\n  caused by ${c.javaClass.name}: ${c.message}\n    at " + c.stackTrace.take(6).joinToString("\n    at ") } }))
                }
                else -> error("op is live, resume, all, hold, status, rebuild, chunks, copy or render")
            }
        },
        Tool("gpu_grade", "The preview's GPU grading (GpuGrade): a clip's grade on a test image through the GPU and the CPU, the whole " +
                "chain and each node alone, plus the grade as JSON. reset=true turns a GPU path that switched itself off back on.",
            JSONObject().put("clip", prop("number", "clip id (default: the selection)")).put("reset", prop("boolean", ""))
                .put("grade", prop("object", "a grade as JSON to test instead of the clip's"))) { a ->
            val id = if (a.has("clip")) a.getLong("clip") else st().selected
            val g = a.optJSONObject("grade")?.let { se.gendut.klipp.engine.ClipGrade.fromJson(it) } ?: id?.let { gradesOf?.invoke()?.get(it) }
            texts("clip $id\n" + se.gendut.klipp.engine.GpuGrade.probe(g, se.gendut.klipp.engine.Look.NONE, a.optBoolean("reset")))
        },
        Tool("cut_trace","Edit point diagnostics (CutTrace): configure it (trace, mode 0–3, stab), or read and clear its lines.",
            JSONObject().put("trace", prop("boolean", "turn the trace on/off")).put("mode", prop("number", "0 normal, 1 no edit point layer, 2 layer without takeover, 3 layer marked red"))
                .put("read", prop("boolean", "return the lines collected since the last read and clear them"))
                .put("warm_codec", prop("boolean", "prepare the next playback decoder during drain (default true)"))
                .put("before588", prop("boolean", "diagnostics: the paused landing as before test 588")).put("player_scrub", prop("string", "drag preview: auto, off (stills), on (player)")).put("grabber_colors", prop("boolean", "test: the frame grabber's stills with too strong colours")).put("stall_window", prop("number", "diagnostics: how long before a piece's end (s) a start is moved back (0.5; 0 = never)")).put("only", prop("string", "comma-separated kinds logged without turning the trace on (e.g. pick,firstFrame); empty = none"))
                .put("stab", prop("boolean", "diagnostics: stabilized clips get the edit point layer too"))) { a ->
            if (a.has("warm_codec")) androidx.media3.transformer.KlippPlayerOptions.setWarmCodec(a.getBoolean("warm_codec"))
            if (a.has("stab")) se.gendut.klipp.engine.CutTrace.stabHandoff = a.getBoolean("stab")
            if (a.has("trace") || a.has("mode")) se.gendut.klipp.engine.CutTrace.configure(a.optBoolean("trace", se.gendut.klipp.engine.CutTrace.on), a.optInt("mode", se.gendut.klipp.engine.CutTrace.mode))
            if (a.has("player_scrub")) se.gendut.klipp.engine.CutTrace.playerScrub = a.getString("player_scrub").also { require(it in listOf("auto", "off", "on")) }
            if (a.has("grabber_colors")) se.gendut.klipp.engine.CutTrace.grabberColors = a.getBoolean("grabber_colors")
            if (a.has("stall_window")) se.gendut.klipp.engine.CutSeek.stallWindow = a.optDouble("stall_window", se.gendut.klipp.engine.CutSeek.STALL_WINDOW)
            if (a.has("before588")) se.gendut.klipp.engine.CutTrace.before588 = a.optBoolean("before588")
            if (a.has("only")) se.gendut.klipp.engine.CutTrace.only = a.optString("only").split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet()
            if (a.optBoolean("read")) texts(se.gendut.klipp.engine.CutTrace.drain())
            else texts("trace=${se.gendut.klipp.engine.CutTrace.on} mode=${se.gendut.klipp.engine.CutTrace.mode} stab=${se.gendut.klipp.engine.CutTrace.stabHandoff} warm_codec=${androidx.media3.transformer.KlippPlayerOptions.warmCodec()}")
        },
        Tool("export_status", "The export job: the one running or waiting to be said (id, phase starting/running/saved/failed/cancelled/denied, " +
            "percent, message, reason), the last one ended, whether its foreground service runs, and the notice waiting for the editor.") {
            fun j(x: se.gendut.klipp.engine.ExportJobs.Status?): Any = x?.let {
                JSONObject().put("id", it.id).put("name", it.name).put("phase", it.phase.name.lowercase()).put("percent", it.percent)
                    .put("message", it.message ?: JSONObject.NULL).put("reason", it.reason?.name?.lowercase() ?: JSONObject.NULL)
            } ?: JSONObject.NULL
            val o = onMain {
                val n = se.gendut.klipp.engine.ExportGuard.notice
                JSONObject().put("job", j(se.gendut.klipp.engine.ExportJobs.status)).put("last", j(se.gendut.klipp.engine.ExportJobs.last))
                    .put("service", se.gendut.klipp.engine.ExportService.current != null)
                    .put("watching", se.gendut.klipp.engine.ExportJobs.watching)
                    .put("marked", se.gendut.klipp.engine.ExportGuard.marked ?: JSONObject.NULL)
                    .put("background_held", se.gendut.klipp.engine.BackgroundWork.exporting)
                    .put("notice", n?.let { JSONObject().put("name", it.name).put("saved", it.saved).put("failure", it.failure ?: JSONObject.NULL) } ?: JSONObject.NULL)
            }
            texts(o.toString())
        },
    ) + listOfNotNull(if (!BuildConfig.TEST_HOOKS) null else
        Tool("export_latch", "Test build only (TEST_HOOKS): op=arm holds the next export's copy into Movies halfway (at=copy) or right after its file is published, before the export has noted it (at=published) – until op=release, " +
            "a cancel or seconds (default 60); op=status: idle, armed, held <bytes>, released, cancelled or timed out; op=fail_encode: the next export's encoder fails at 5 %; op=deny_start: the next " +
            "export's foreground start is refused; op=timeout: Android's time limit reached now for the running export service; op=grab_holds (on): freeze frames taken from now on " +
            "come from Android's frame grabber, as when the video chain fails; op=no_hdr_encoder (on): Media3 finds no encoder that keeps HDR, as on a phone whose encoders answer otherwise than the dialog's check; op=fail_first_hold_read (on): every freeze frame's first read from now on is skipped – no job runs, a simulated missing result – so the second read takes it; " +
            "op=hold_short_wait (on, ms, tries): the first `tries` reads of every freeze frame wait only `ms` – a real timeout with the job running (film_test op=holds lists the reads); " +
            "op=hold_stop (ms, reads): the next `reads` (default 1) chain reads' stops are posted `ms` late (0 = at once) – a stop that doesn't come in time; op=cancel_fails (on): every chain read's cancel is reported failed (the job is cancelled all the same) – the reads stay refused until the app restarts; op=hold_start (ms, reads): the first start of the next `reads` (default 1) chain reads is posted `ms` late – a read let through whose job starts after another read's stop began.",
            JSONObject().put("op", prop("string", "arm | release | status | fail_encode | deny_start | timeout | grab_holds | no_hdr_encoder | fail_first_hold_read | hold_short_wait | hold_stop | cancel_fails | hold_start")).put("seconds", prop("number", "how long arm holds at most")).put("at", prop("string", "copy | published")).put("on", prop("boolean", "grab_holds: on or off"))
                .put("ms", prop("number", "hold_short_wait: the wait (ms); hold_stop, hold_start: how late (ms)")).put("reads", prop("number", "hold_stop, hold_start: how many reads")).put("tries", prop("number", "hold_short_wait: how many first reads")), listOf("op")) { a ->
            exportLatch(a)
        },
        // (each test tool behind its own TEST_HOOKS: listOfNotNull's arguments are separate – an if covers only the first)
        if (!BuildConfig.TEST_HOOKS) null else Tool("continuous_audio", "Test build only (TEST_HOOKS): F68's continuous mix, on by default – op=on/off: the exports' sound " +
            "mixed by the continuous core (one voice per clip, one effect chain per track) or the old path; op=preview_on/preview_off: the same for the preview; op=status.",
            JSONObject().put("op", prop("string", "on | off | preview_on | preview_off | status | render")), listOf("op")) { a ->
            continuousAudio(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("frame_probe", "Test build only (TEST_HOOKS): the player's output frame before the screen's scaling. op=arm keeps every frame " +
            "drawn from now on (the last one); op=save writes the last one to diag/probe_<tag>.raw and returns its size, time and format, " +
            "the video views' sizes (SurfaceView: its buffer) and each clip's played file (original or proxy).",
            JSONObject().put("op", prop("string", "arm | save")).put("tag", prop("string", "op=save: file name part")), listOf("op")) { a ->
            frameProbe(a)
        },
        // (each test tool behind its own TEST_HOOKS: listOfNotNull's arguments are separate – an if covers only the first)
        if (!BuildConfig.TEST_HOOKS) null else Tool("stall_test", "Test build only (TEST_HOOKS): the preview's sound stops coming from seconds on, so the player " +
            "stalls: mode seek (until the next seek), keep (until the player is built anew) or off; times: how often in a row.",
            JSONObject().put("mode", prop("string", "seek | keep | off")).put("seconds", prop("number", "")).put("times", prop("number", "default 1")), listOf("mode")) { a ->
            stallTest(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("app_edit", "Test build only (TEST_HOOKS): the app's own edits, as its gestures make them. op=trim (clip, " +
            "edge: in|out, delta s; ripple, or the magnetic trim), speed (clip, percent), ramp (clip, name), group (clips, captions, delta, insert), " +
            "copy (clips), paste (at, insert), delete_track (row), magnetic (on), duck (track, db), unduck (track), fade (clip, edge, seconds), transition_type (transition, effect), undo, redo, app_undo, app_redo (the buttons' history), simple (on), simple_trim (clip, edge, delta), pinned, look_exposure (value), scrub_block (delta s), remove_media (items), link (item, path: a missing file linked as the relink question does).",
            JSONObject().put("op", prop("string", "")).put("clip", prop("number", "")).put("edge", prop("string", "")).put("delta", prop("number", "s")), listOf("op")) { a ->
            appEdit(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("font_import", "Test build only (TEST_HOOKS): imports the font file at path as the caption " +
            "style's font import does, under name (its file name as the picker would give it, e.g. Acme.ttf); returns the name it got.",
            JSONObject().put("path", prop("string", "absolute path")).put("name", prop("string", "display name")), listOf("path", "name")) { a ->
            fontImport(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("save_fault", "Test build only (TEST_HOOKS): storage faults and app deaths at exact points, and the " +
            "project operations to run against them. op=arm (at: PROJECT_FILE | SIDE_FILE | NEW_PROJECT_FILE | KILL_BETWEEN | PACKAGE_WRITE | PACKAGE_RESTORE | " +
            "KILL_IN_PACKAGE | KILL_IN_UNPACK | KILL_IN_IMPORT | KILL_IN_DELETE | CANCEL_AFTER_BACKUP – one hit each), op=clear, op=status; op=save (the open project now: SAVED, SKIPPED or FAILED); op=doc (name, tree: " +
            "a document of that name in a folder the app was granted – created if missing – returns its content uri and size); op=export " +
            "(id, uri, media: a package to that document, as Projects → Export); op=kept (the files kept in the app); op=save_kept (key, uri); " +
            "op=backup (id: to the backup folder); op=backup_folder (tree: the backup folder, a tree the app was granted); op=race (id, ops: e.g. [\"duplicate\",\"delete\"] or [\"open\",\"delete\"] – started at once, " +
            "as quick taps would); op=versions (id); op=files (id: its files on disk with sizes); op=messages (the app's messages since the last call).",
            JSONObject().put("op", prop("string", "arm | clear | status | save | doc | export | kept | save_kept | backup | backup_folder | race | versions | files | messages"))
                .put("at", prop("string", "arm")).put("id", prop("string", "project id")).put("name", prop("string", "doc")).put("tree", prop("string", "doc: tree uri"))
                .put("uri", prop("string", "export, save_kept")).put("media", prop("boolean", "export")).put("key", prop("string", "save_kept"))
                .put("ops", prop("array", "race")).put("stamp", prop("number", "race: restore's version")),
            listOf("op")) { a ->
            saveFault(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("auto_captions", "Test build only (TEST_HOOKS): op=status – the speech language, tier, model and " +
            "whether it is on the phone; op=run (track: audio track index) – the same job as Auto-generate captions for that track, waited for " +
            "(no download: the model must be there); returns its message and the captions on the timeline (start, end, text).",
            JSONObject().put("op", prop("string", "status | run")).put("track", prop("number", "run: audio track index")), listOf("op")) { a ->
            autoCaptions(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("encoder_keys", "Test build only (TEST_HOOKS): extra MediaFormat keys on the next exports' video encoders " +
            "(ints, floats, strings by their JSON type); keys null clears. The encoder's whole format is logged under KlippEnc.",
            JSONObject().put("keys", prop("object", "key → value, or null")).put("media3_rate", prop("boolean", "true: keep Media3's operating rate (compare)")), listOf()) { a ->
            encoderKeys(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("encoder_probe", "Test build only (TEST_HOOKS): the H.264 encoder alone (EncoderProbe) – 1920×1080 pictures from a " +
            "shader into its surface as fast as it takes them, High, VBR, the output counted and thrown away (no file, no sound, no muxer). op=run answers when it is over " +
            "(minutes: let the client wait longer than timeout_s) with pictures in and out, bytes, missing pictures by time (reordering is no gap) and EGL errors; " +
            "op=status: the run going on and the last result; op=cancel ends it (both from another connection).",
            JSONObject().put("op", prop("string", "run | status | cancel")).put("frames", prop("number", "default 45000")).put("start_us", prop("number", "the first picture's time, µs (default 0)"))
                .put("fps", prop("number", "default 25")).put("mbps", prop("number", "default 10")).put("gop_s", prop("number", "seconds between keyframes, default 1"))
                .put("codec", prop("string", "encoder name (default ${se.gendut.klipp.engine.EncoderProbe.QTI}, else the phone's first)"))
                .put("operating_rate", prop("number", "default: as the export; 0 = not set"))
                .put("timeout_s", prop("number", "default 900")).put("stall_s", prop("number", "ends when nothing moves for so long, default 15"))
                .put("min_battery", prop("number", "ends below this percentage unless charging, default 15")), listOf("op")) { a ->
            encoderProbe(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("export_settings", "Test build only (TEST_HOOKS): the open project's saved export settings " +
            "(what the export dialog opens with), as JSON (ExportSettings.toJson's keys). op=get, op=set (settings: the keys to change, the rest kept). " +
            "float: turns the floating point pipeline setting on or off. Always returns the settings and the float setting.",
            JSONObject().put("op", prop("string", "get | set")).put("settings", prop("object", "keys to change (h, fps, codec, mbps, hdr, bits, hlg, dv, audio, …)"))
                .put("float", prop("boolean", "the floating point pipeline setting")), listOf("op")) { a ->
            exportSettings(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("lut_import","Test build only (TEST_HOOKS): imports the .cube files at paths as the LUT picker " +
            "does (LutStore.importAll; a file's name comes from its path here, so import under the same name to replace one); returns the names, " +
            "the LUT generation and each name's cache id (its content).",
            JSONObject().put("paths", JSONObject().put("type", "array").put("items", prop("string", "absolute path"))).put("look", prop("boolean", "the first into the timeline look")), listOf("paths")) { a ->
            lutImport(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("analysis", "Test build only (TEST_HOOKS): starts the clip analyses as their buttons do, for tests " +
            "of what they do when the project changes meanwhile. op=reframe (clip: auto reframe), op=follow_look (clip, at: the persons at that " +
            "time, as the sheet opens), op=follow (the person chosen first, as Follow), op=window (clip, node: track the node's window – turned on " +
            "if off), op=mask (clip: track the layer mask – a default mask if none), op=pin (clip: the video under; title: track the title's corner " +
            "pin – a default pin if none), op=title (at, seconds: a title added, its id), op=status (each analysis: target, progress, message; " +
            "face: where the last face analysis ran and what it cost), op=cancel (stops every analysis), op=compute (mode: auto | cpu – the setting, " +
            "which also forgets a GPU failure; fault: init | run:N | none – a GPU fault injected into the next face analyses; faces: window and " +
            "mask tracking follow faces, for this run of the app; dump: frame numbers whose luma is saved; trace: log each followed frame).",
            JSONObject().put("op", prop("string", "reframe | follow_look | follow | window | mask | pin | title | status | cancel | compute")).put("clip", prop("number", "clip id"))
                .put("mode", prop("string", "compute: auto | cpu")).put("fault", prop("string", "compute: init | run:N | none"))
                .put("title", prop("number", "pin: title clip id")).put("node", prop("number", "window: node id")).put("at", prop("number", "s"))
                .put("seconds", prop("number", "title length")).put("text", prop("string", "title: its text")).put("look", prop("string", "title: its look")), listOf("op")) { a ->
            analysis(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("audio_timing", "Test build only (TEST_HOOKS): checks the audio stream's timing at path as the " +
            "player's check does (AudioTiming.scan: block times against the sample count); returns the report and the time the check took. " +
            "path=cache lists the stand-ins in the cache folder instead.",
            JSONObject().put("path", prop("string", "absolute path")).put("stream", prop("number", "audio stream (0 = the first)"))
                .put("by", prop("string", "android | media3 | both (combined verdict); default android")), listOf("path")) { a ->
            audioTiming(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("speech_audio", "Test build only (TEST_HOOKS): decodes from–to seconds of the file at path as speech " +
            "recognition and beat detection read it (SpeechAudio.decode: 16 kHz mono, after waiting for the timing verdict) and returns the times " +
            "(s, from the range's start) where the level rises above threshold (default 0.1) after quiet_ms (default 150) below it, the verdict and the length.",
            JSONObject().put("path", prop("string", "absolute path")).put("from", prop("number", "s")).put("to", prop("number", "s"))
                .put("threshold", prop("number", "")).put("quiet_ms", prop("number", "")), listOf("path")) { a ->
            speechAudio(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("meter_trace", "Test build only (TEST_HOOKS): op=start records the program mix's 10 ms blocks as " +
            "the audio sink gets them (their timeline time and peak); op=stop ends it and returns the times (µs) where the peak rises above threshold " +
            "(default 0.1) after at least quiet_ms (default 150) below it, and the number of blocks.",
            JSONObject().put("op", prop("string", "start | stop")).put("threshold", prop("number", "")).put("quiet_ms", prop("number", "")), listOf("op")) { a ->
            meterTrace(a)
        },
        if (!BuildConfig.TEST_HOOKS) null else Tool("film_test", "Test build only (TEST_HOOKS): op=unscaled with on=true plays the film unscaled (as before N1: reference 0) " +
            "and rebuilds the player; on=false back to normal. op=preview with short sets the preview size for this session only (0 = full). " +
            "op=proxies with on turns proxies on/off for this session only. op=late with clip and delay_ms forgets the clip's source size and gives it back after the delay. " +
            "op=holds: the freeze frames' pictures (16-bit, how many full/quick) and the values' range of the latest one a player read (below 0 / above 1 = kept), the pictures taken lately (taken), " +
            "the chain's reads (attempts: job started, timed out, stopped, late frames refused) and read files left (temp_files); with clip and explain=true the rule's frames for that freeze frame; " +
            "op=tau_start / tau_stop / tau_read (from, max): the frame rule's trace (every frame into and out of it, with its segment and slot, and each build's plan and items); " +
            "op=timemap: the frame choice on Klipp's item starts (prototype, off by default) – with on=true/false switched (takes effect at the next build: rebuild the player), " +
            "always its status per build (play/export/render: supported or why not, frames mapped, missing, conflicts – failed if any is missing); " +
            "with clip (a freeze-frame clip): its picture's header (flags chain/tone-mapped/proxy/grabber, size) and value range. " +
            "op=look: where the timeline's look is applied in the preview (path NONE/MAIN/SCREEN/RENDERED, the program stack's tag, API level, the GPU path), " +
            "the stretches with an upper layer and those still waiting for their render (RENDERED: shown only rendered).",
            JSONObject().put("op", prop("string", "unscaled | preview | proxies | late | holds | look | lookunit | tau_start | tau_stop | tau_read | timemap")).put("on", prop("boolean", "")).put("short", prop("number", "")).put("clip", prop("number", "op=late"))
                .put("delay_ms", prop("number", "op=late")), listOf("op")) { a ->
            filmTest(a)
        }) }

    private fun holdReport(a: JSONObject): JSONArray {
        val out = JSONObject().put("summary", se.gendut.klipp.engine.FrameHolds.describe().trim())
        // 521: the pictures taken lately – which frame (µs in the file), how it was chosen, how long it took
        out.put("taken", JSONArray(se.gendut.klipp.engine.FrameHolds.takenForTest().map { t ->
            JSONObject().put("name", t.name).put("sec", t.sec).put("pick", t.pick).put("target_us", t.targetUs).put("find_ms", t.findMs)
                .put("reads", t.reads).put("read_ms", t.readMs).put("tries", t.tries).put("chain", t.chain)
        }))
        // 522: every read through the chain – when its job started, whether it timed out with the job running, when
        // it was stopped and its file deleted, late frames refused – and the read files left
        out.put("attempts", JSONArray(se.gendut.klipp.engine.VideoStill.attemptsForTest().map { r ->
            JSONObject().put("id", r.id).put("thread", r.thread).put("name", r.name).put("from_us", r.fromUs).put("wait_ms", r.waitMs).put("created_ms", r.createdMs)
                .put("started_ms", r.startedMs).put("configured", r.configured).put("configured_ms", r.configuredMs).put("drawn", r.drawn.get())
                .put("ended_ms", r.endedMs).put("timed_out", r.timedOut).put("pts_us", r.ptsUs).put("progress_state", r.progressState)
                .put("cleaned_ms", r.cleanedMs).put("temp_left", r.tempLeft).put("late", r.late.get())
                // 523: refused at the gate, let through, the stop confirmed or why not, the frame given up
                .put("refused", r.refused ?: JSONObject.NULL).put("entered_ms", r.enteredMs).put("cancel_ok", r.cancelOk)
                .put("progress_after", r.progressAfter).put("stop_error", r.stopError ?: JSONObject.NULL).put("unconfirmed", r.unconfirmed).put("stop_held_ms", r.stopHeldMs)
                .put("start_rounds", r.startRounds).put("start_blocked", r.startBlocked).put("blocked_by", r.blockedBy ?: JSONObject.NULL).put("start_held_ms", r.startHeldMs)
        }))
        out.put("gate", se.gendut.klipp.engine.VideoStill.gateState()).put("now_ms", android.os.SystemClock.elapsedRealtime())
        out.put("temp_files", se.gendut.klipp.engine.VideoStill.tempFilesForTest(activity ?: error("no activity")))
        if (a.has("clip")) describeHold(a, out)
        return texts(out.toString())
    }

    private fun describeHold(a: JSONObject, out: JSONObject) {
        val c = ctl()
        val track = c.snapshot.sequence?.video?.firstOrNull { t -> t.clips.any { it.id == a.getLong("clip") } } ?: error("no such clip")
        val cl = track.clips.first { it.id == a.getLong("clip") }
        val sec = cl.hold ?: error("not a freeze frame")
        val u = c.uriOf(cl.item) ?: error("no file")
        // (the test builds' prototype: the pick follows the plan's decision, as the plan's own)
        val decision = se.gendut.klipp.engine.CompositionBuilder.previewPlan(c.snapshot, c::uriOf)?.timeMap
        val pick = se.gendut.klipp.engine.HoldPicks.forClip(c.snapshot.fps, track.clips, cl, decision?.prototype == true)
        out.put("pick", pick.toString()).put("pick_tag", pick.tag).put("timemap", decision?.reason ?: JSONObject.NULL)
        // 522: the rule's frames for this freeze frame, relative to its segment's start (beside TauTrace)
        if (pick is se.gendut.klipp.engine.HoldPick.Shown && a.optBoolean("explain", false)) {
            val (inUs, ex) = se.gendut.klipp.engine.FrameHolds.explainForTest(activity ?: error("no activity"), u, sec, pick)
            out.put("rule", JSONObject().put("in_us", inUs).put("slot_rel_us", ex.second)
                .put("chosen_us", (ex.third as? se.gendut.klipp.engine.HoldTarget.ShownRule.Choice.Frame)?.us ?: JSONObject.NULL)
                .put("rows", JSONArray(ex.first.map { r -> JSONArray().put(r.sourceUs).put(r.tauRelUs).put(r.outRelUs ?: JSONObject.NULL) })))
        }
        val full = se.gendut.klipp.engine.FrameHolds.fullFile(u, sec, pick = pick)
        val f = full ?: se.gendut.klipp.engine.FrameHolds.file(u, sec, pick = pick) ?: error("no picture yet")
        val info = f.inputStream().use { se.gendut.klipp.engine.HoldImage.info(it) } ?: error("not a 16-bit freeze frame: ${f.name}")
        val range = f.inputStream().buffered().use { se.gendut.klipp.engine.HoldImage.decode(it, factor = 4) }?.range()
        out.put("file", f.name).put("full", full != null).put("width", info.width).put("height", info.height)
            .put("chain", info.has(se.gendut.klipp.engine.HoldImage.FROM_CHAIN)).put("toneMapped", info.has(se.gendut.klipp.engine.HoldImage.TONE_MAPPED))
            .put("proxy", info.has(se.gendut.klipp.engine.HoldImage.FROM_PROXY)).put("grabber", info.has(se.gendut.klipp.engine.HoldImage.FROM_GRABBER))
            .put("lo", range?.first?.toDouble() ?: JSONObject.NULL).put("hi", range?.second?.toDouble() ?: JSONObject.NULL)
    }

    private fun filmTest(a: JSONObject): JSONArray {
        return when (a.getString("op")) {
            "unscaled" -> {
                se.gendut.klipp.engine.CompositionBuilder.testUnscaledFilm = a.optBoolean("on", false)
                se.gendut.klipp.engine.SourceSizes.touchForTest()
                texts("film unscaled: ${se.gendut.klipp.engine.CompositionBuilder.testUnscaledFilm}")
            }
            // the preview size for this session only (not saved): 0 = full resolution – the export's own chain
            "preview" -> {
                onMain { se.gendut.klipp.engine.VideoPipeline.previewShortForSession(a.optInt("short", 1080)) }
                texts("preview short side (this session): ${se.gendut.klipp.engine.VideoPipeline.previewShort}")
            }
            // proxies for this session only (not saved): the originals played
            "proxies" -> { onMain { se.gendut.klipp.engine.Proxies.switchForSession(a.optBoolean("on", true)) }; texts("proxies (this session): ${se.gendut.klipp.engine.Proxies.enabled}") }
            // a size that comes late: forgotten now (the players rebuilt without it), back after delay_ms as the probe gives it
            "late" -> {
                val delayMs = a.optLong("delay_ms", 4000)
                require(delayMs >= 0) { "negative delay_ms" }
                val c = ctl()
                val cl = c.snapshot.sequence?.video?.flatMap { it.clips }?.firstOrNull { it.id == a.getLong("clip") } ?: error("no such clip")
                val u = c.uriOf(cl.item) ?: error("no file")
                val m = c.snapshot.media.firstOrNull { it.id == cl.item } ?: error("no media")
                se.gendut.klipp.engine.SourceSizes.forgetForTest(u)
                Thread({ Thread.sleep(delayMs); se.gendut.klipp.engine.SourceSizes.probed(u, m.width, m.height) }, "late-size").start()
                texts("size of ${u.lastPathSegment} forgotten; back in $delayMs ms")
            }
            // 522: the frame rule's trace (TauTrace) – start (clears), stop, read lines from a number on
            "tau_start" -> { se.gendut.klipp.engine.TauTrace.start(); texts("tau trace on") }
            // 526: the prototype's switch and status (TimeMap); 527: its test hooks – "inject" {kind: miss|conflict|late,
            // label: play|export|render, frame: n, current} for the label's next prototype run (current: its latest, from
            // now), "invalidate": a label's latest run
            "timemap" -> {
                if (a.has("on")) { if (a.optBoolean("on")) se.gendut.klipp.engine.TimeMap.on() else se.gendut.klipp.engine.TimeMap.off() }
                a.optJSONObject("inject")?.let { j ->
                    val kind = j.getString("kind")
                    require(kind in setOf("miss", "conflict", "late")) { "inject kind: miss, conflict or late" }
                    se.gendut.klipp.engine.TimeMap.inject(se.gendut.klipp.engine.TimeMap.Inject(kind, j.getString("label"), j.optInt("frame", 1), j.optBoolean("current", false)))
                }
                if (a.has("invalidate")) se.gendut.klipp.engine.TimeMap.invalidateLatest(a.getString("invalidate"), "the bridge") ?: error("no run of ${a.getString("invalidate")}")
                texts(se.gendut.klipp.engine.TimeMap.status().toString())
            }
            "tau_stop" -> { se.gendut.klipp.engine.TauTrace.stop(); texts("tau trace off") }
            "tau_read" -> {
                val (lines, next) = se.gendut.klipp.engine.TauTrace.read(a.optInt("from", 0), a.optInt("max", 5000))
                texts(JSONObject().put("next", next).put("lines", JSONArray(lines)).toString())
            }
            // A15-F23: what the freeze frames hold (device check: a clip with super-whites frozen → hi above 1)
            "holds" -> holdReport(a)
            // A15-F32: the look's order in the preview (device check on API 29–32: RENDERED, upper layers without a look)
            // (A/B: whether the look's pass sets texture unit 0 active again after its draw – the video graph's inputs,
            // compositor and finishing passes share one GL context)
            "lookunit" -> { androidx.media3.effect.KlippPrecision.restoreTextureUnit = a.optBoolean("on", true); texts("restoreUnit=${androidx.media3.effect.KlippPrecision.restoreTextureUnit}") }
            "look" -> {
                val c = ctl()
                val snap = c.snapshot
                val grades = gradesOf?.invoke().orEmpty()
                val path = se.gendut.klipp.engine.LookOrder.shown
                val cuts = se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, c::uriOf, transitions = false)
                val chunks = se.gendut.klipp.engine.CompositionBuilder.previewPlan(snap, c::uriOf)
                    ?.let { p -> se.gendut.klipp.engine.RenderCache.chunks(p, { id -> grades[id] }, c::uriOf, snap.fps, se.gendut.klipp.engine.VideoPipeline.renderShortFor(p.width, p.height)) }.orEmpty()
                val windows = se.gendut.klipp.engine.RenderCache.transitionWindows(snap)
                val coverOf = { item: Long -> se.gendut.klipp.engine.CoverSizes.of(c.uriOf(item)) }
                fun spans(l: List<ClosedFloatingPointRange<Double>>) = org.json.JSONArray(l.map { "%.3f–%.3f".format(java.util.Locale.ROOT, it.start, it.endInclusive) })
                texts(JSONObject().put("sdk", android.os.Build.VERSION.SDK_INT)
                    .put("gpuSupported", se.gendut.klipp.engine.GpuGrade.supported).put("gpuBroken", se.gendut.klipp.engine.GpuGrade.broken)
                    .put("path", path.name).put("tag", se.gendut.klipp.engine.LookOrder.tag(path)).put("describe", se.gendut.klipp.engine.LookOrder.describe(path))
                    .put("upperLayersLook", "none").put("stackOnlyRendered", se.gendut.klipp.engine.LookOrder.stackOnlyRendered(path))
                    .put("stacked", spans(cuts?.let { se.gendut.klipp.engine.RenderCache.stackWindows(se.gendut.klipp.engine.RenderCache.covered(it, { id -> grades[id] }, coverOf)) }.orEmpty()))
                    .put("stackedUncovered", spans(cuts?.let { se.gendut.klipp.engine.RenderCache.stackWindows(it) }.orEmpty()))
                    .put("waiting", spans(cuts?.let { se.gendut.klipp.engine.RenderCache.waitingStacks(it, chunks, windows, snap.fps, gradeOf = { id -> grades[id] }, pictureOf = coverOf) }.orEmpty()))
                    .toString())
            }
            else -> error("op is unscaled, preview, proxies, late, holds or look")
        }
    }

    private fun exportLatch(a: JSONObject): JSONArray {
        val l = se.gendut.klipp.engine.ExportLatch
        when (a.getString("op")) {
            "arm" -> l.arm(a.optLong("seconds", 60), a.optString("at", "copy"))
            "release" -> l.release()
            "status" -> Unit
            "fail_encode" -> { se.gendut.klipp.engine.ExportTestPoints.failNextEncode(); return texts("the next export's encoder fails at 5 %") }
            "deny_start" -> { se.gendut.klipp.engine.ExportTestPoints.refuseNextStart(); return texts("the next foreground start is refused") }
            "stall_cancel" -> { androidx.media3.transformer.KlippCancel.stallForTest = a.optLong("ms", 0L); return texts("the next cancelled export's release takes ${a.optLong("ms", 0L)} ms more") }
            "timeout" -> { onMain { se.gendut.klipp.engine.ExportTestPoints.timeout() }; return texts("onTimeout called") }
            "grab_holds" -> { se.gendut.klipp.engine.FrameHolds.grabberForTest = a.optBoolean("on", true); return texts("freeze frames from the frame grabber: ${se.gendut.klipp.engine.FrameHolds.grabberForTest}") }
            "no_hdr_encoder" -> { androidx.media3.transformer.KlippHdrOutput.noHdrEncoderForTest = a.optBoolean("on", true); return texts("no HDR encoder for Media3: ${androidx.media3.transformer.KlippHdrOutput.noHdrEncoderForTest}") }
            "fail_first_hold_read" -> { se.gendut.klipp.engine.FrameHolds.failFirstReadForTest = a.optBoolean("on", true); return texts("every freeze frame's first read is skipped (no job, a simulated missing result): ${se.gendut.klipp.engine.FrameHolds.failFirstReadForTest}") }
            "hold_short_wait" -> {
                se.gendut.klipp.engine.FrameHolds.shortWaitForTest = if (a.optBoolean("on", true)) a.optLong("ms", 40L) to a.optInt("tries", 1) else null
                return texts("freeze frames' first reads wait only: ${se.gendut.klipp.engine.FrameHolds.shortWaitForTest}")
            }
            "hold_stop" -> {
                se.gendut.klipp.engine.VideoStill.holdStopForTest = a.optLong("ms", 0L).coerceAtLeast(0L)
                se.gendut.klipp.engine.VideoStill.holdStopReads.set(a.optInt("reads", 1))
                return texts("the next ${se.gendut.klipp.engine.VideoStill.holdStopReads.get()} chain reads' stops posted late by: ${se.gendut.klipp.engine.VideoStill.holdStopForTest} ms")
            }
            "hold_start" -> {
                se.gendut.klipp.engine.VideoStill.holdStartForTest = a.optLong("ms", 0L).coerceAtLeast(0L)
                se.gendut.klipp.engine.VideoStill.holdStartReads.set(a.optInt("reads", 1))
                return texts("the next ${se.gendut.klipp.engine.VideoStill.holdStartReads.get()} chain reads' first starts posted late by: ${se.gendut.klipp.engine.VideoStill.holdStartForTest} ms")
            }
            "cancel_fails" -> {
                se.gendut.klipp.engine.VideoStill.cancelFailsForTest = a.optBoolean("on", true)
                return texts("chain reads' cancel reported failed: ${se.gendut.klipp.engine.VideoStill.cancelFailsForTest}")
            }
            else -> error("op is arm, release, status, fail_encode, deny_start, timeout, grab_holds, no_hdr_encoder, fail_first_hold_read, hold_short_wait, hold_stop, cancel_fails, stall_cancel or hold_start")
        }
        return texts(l.state)
    }

    private fun stallTest(a: JSONObject): JSONArray {
        val t = se.gendut.klipp.engine.mix.StallTest
        t.times = 0
        t.atUs = (a.optDouble("seconds", 0.0) * 1e6).toLong()
        t.mode = when (a.getString("mode")) { "seek" -> t.SEEK; "keep" -> t.KEEP; else -> t.OFF }
        if (t.mode != t.OFF) t.times = a.optInt("times", 1)
        return texts("stall test: mode ${t.mode} from ${t.atUs / 1000} ms, ${t.times} times")
    }

    private fun encoderKeys(a: JSONObject): JSONArray {
        se.gendut.klipp.engine.EncoderTuning.testKeys = a.optJSONObject("keys")
        if (a.has("media3_rate")) androidx.media3.transformer.DefaultEncoderFactory.klippKeepOperatingRate = a.getBoolean("media3_rate")
        return texts((se.gendut.klipp.engine.EncoderTuning.testKeys?.toString() ?: "none") + " media3_rate=" + androidx.media3.transformer.DefaultEncoderFactory.klippKeepOperatingRate)
    }

    private fun analysis(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val gs = gradeState ?: error("the app isn't showing yet")
        val c = ctl()
        val st = state ?: error("no editor state")
        fun cc(id: Long): ColorClip {
            val clip = gs.clipInfo?.invoke(id) ?: error("clip $id isn't a video clip from a file")
            if (clip.uri == null) error("clip $id: no file")
            return clip
        }
        val at = a.optDouble("at", st.playhead.toDouble()).toFloat()
        when (a.getString("op")) {
            "reframe" -> onMain { AutoReframe.start(ctx, c, a.getLong("clip")) }
            "follow_look" -> onMain { FollowPerson.look(ctx, c, a.getLong("clip"), at) }
            "follow" -> onMain { FollowPerson.follow(ctx, c) }
            "window" -> onMain {
                val id = a.getLong("clip"); val node = a.optInt("node", 1)
                val clip = cc(id)
                val g = gs.of(id)
                val window = g.nodes.firstOrNull { it.id == node }?.win ?: error("no node $node")
                if (!window.on)
                    gs.set(id, g.copy(nodes = g.nodes.map { n -> if (n.id == node) n.copy(win = n.win.copy(shape = 1)) else n }))
                TrackService.start(ctx, gs, clip, node, at)
            }
            "mask" -> onMain {
                val id = a.getLong("clip")
                val clip = cc(id)
                if (clip.hold != null) error("freeze frame")
                val g = gs.of(id)
                if (g.layer?.mask == null) gs.set(id, g.copy(layer = (g.layer ?: se.gendut.klipp.engine.LayerFx()).copy(mask = se.gendut.klipp.engine.LayerMask())))
                MaskTrackService.start(ctx, gs, clip, at)
            }
            "pin" -> onMain {
                val tid = a.getLong("title")
                val title = st.clips.firstOrNull { it.id == tid && it.kind == ClipKind.TITLE } ?: error("no title $tid")
                val clip = cc(a.getLong("clip"))
                if (clip.hold != null) error("freeze frame")
                if (PinTrackService.sharedTime(title, clip) == null) error("no overlap")
                if (gs.pins[tid] == null) gs.setPin(tid, se.gendut.klipp.engine.CornerPin(floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.7f, 0.7f, 0.3f, 0.7f)))
                PinTrackService.start(ctx, gs, title, clip, at)
            }
            "title" -> {
                val done = java.util.concurrent.CompletableFuture<Long>()
                onMain { c.addTitle(a.optString("text", "Pin"), at, a.optString("look", ""), a.optDouble("seconds", 3.0)) { done.complete(it) } }
                return texts(JSONObject().put("title", done.get(10, java.util.concurrent.TimeUnit.SECONDS)).toString())
            }
            "status" -> Unit
            "cancel" -> onMain { AutoReframe.cancel(); FollowPerson.cancel(); TrackService.cancel(); MaskTrackService.cancel(); PinTrackService.cancel() }
            "compute" -> configureFaceCompute(ctx, a)
            else -> error("op: reframe, follow_look, follow, window, mask, pin, title, status, cancel, compute")
        }
        return analysisStatus(gs)
    }

    private fun configureFaceCompute(ctx: android.content.Context, a: JSONObject) {
        val fc = se.gendut.klipp.engine.FaceCompute
        a.optString("mode").takeIf { it.isNotEmpty() }?.let { m -> onMain { fc.setMode(ctx, if (m == "cpu") se.gendut.klipp.engine.FaceCompute.Mode.CPU else se.gendut.klipp.engine.FaceCompute.Mode.AUTO) } }
        a.optString("fault").takeIf { it.isNotEmpty() }?.let { f -> fc.fault = f.takeIf { it != "none" } }
        if (a.has("trace")) fc.trace = a.optBoolean("trace")
        // window and mask tracking follow faces (the setting "Follow: Face", for this run of the app only)
        if (a.has("faces")) onMain { se.gendut.klipp.engine.WindowTracker.faces = a.optBoolean("faces") }
        if (a.has("dump")) fc.dump = a.optString("dump").split(',').mapNotNull { it.trim().toIntOrNull() }.toSet()
    }

    private fun analysisStatus(gs: GradeState): JSONArray {
        return texts(onMain {
            fun o(target: Any?, progress: Float?, message: String?) = JSONObject().put("target", target?.toString() ?: JSONObject.NULL)
                .put("progress", progress?.toDouble() ?: JSONObject.NULL).put("message", message ?: JSONObject.NULL)
            JSONObject().put("reframe", o(AutoReframe.target, AutoReframe.progress, AutoReframe.message))
                .put("follow", o(FollowPerson.choice?.clip, FollowPerson.progress, FollowPerson.message).put("looking", FollowPerson.looking).put("persons", FollowPerson.choice?.boxes?.size ?: 0))
                .put("window", o(TrackService.target, TrackService.progress, TrackService.message))
                .put("mask", o(MaskTrackService.target, MaskTrackService.progress, MaskTrackService.message))
                .put("pin", o(PinTrackService.target, PinTrackService.progress, PinTrackService.message))
                // the open project's corner pins: tracked or not (a result landing in the wrong project shows here)
                .put("pins", JSONObject().also { o -> gs.pins.forEach { (t, pin) -> o.put(t.toString(), pin.track != null) } })
                .put("face", se.gendut.klipp.engine.FaceCompute.let { fc ->
                    JSONObject().put("mode", fc.mode.key).put("gpuFailure", fc.gpuFailure ?: JSONObject.NULL).put("fault", fc.fault ?: JSONObject.NULL)
                        .put("fallbacks", fc.fallbacks).put("last", fc.last?.let { r ->
                            JSONObject().put("path", r.path.name).put("fellBack", r.fellBack ?: JSONObject.NULL).put("initMs", r.initMs)
                                .put("landmarkers", r.landmarkers).put("calls", r.calls).put("callMs", r.callMs).put("frames", r.frames).put("found", r.found)
                                .put("ms", r.ms).put("outcome", r.outcome)
                        } ?: JSONObject.NULL)
                })
        }.toString())
    }

    private fun audioTiming(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        // path "cache": the stand-ins in the cache folder (name and size) – what the timing fix has made
        if (a.getString("path") == "cache") return texts(JSONArray().apply {
            java.io.File(ctx.cacheDir, "streams").listFiles().orEmpty().sortedBy { it.name }.forEach { put(JSONObject().put("name", it.name).put("bytes", it.length()).put("modified", it.lastModified())) }
        }.toString())
        val stream = a.optInt("stream", 0)
        val t0 = android.os.SystemClock.elapsedRealtime()
        // by=both: the app's own verdict from the two readings (AudioStreams.verdict)
        if (a.optString("by") == "both") {
            val u = android.net.Uri.fromFile(java.io.File(a.getString("path")))
            val ra = runCatching { se.gendut.klipp.engine.AudioTiming.scan(ctx, u, stream, se.gendut.klipp.engine.AudioTiming.By.ANDROID) }
            val rm = runCatching { se.gendut.klipp.engine.AudioTiming.scan(ctx, u, stream, se.gendut.klipp.engine.AudioTiming.By.MEDIA3) }
            val v = se.gendut.klipp.engine.AudioStreams.verdict(ra, rm, se.gendut.klipp.engine.AudioStreams.isOgg(ctx, u))
            return texts(JSONObject().put("verdict", v.timing.name).put("derived_ok", v.derivedOk).put("why", v.why).put("ms", android.os.SystemClock.elapsedRealtime() - t0).toString())
        }
        val r = se.gendut.klipp.engine.AudioTiming.scan(ctx, android.net.Uri.fromFile(java.io.File(a.getString("path"))), stream,
            if (a.optString("by") == "media3") se.gendut.klipp.engine.AudioTiming.By.MEDIA3 else se.gendut.klipp.engine.AudioTiming.By.ANDROID)
        return texts(JSONObject().put("verdict", r.verdict.name).put("first_us", r.firstUs).put("worst_us", r.worstUs).put("worst_at_us", r.worstAtUs)
            .put("packets", r.packets).put("block_us", r.blockUs).put("how", r.how).put("ms", android.os.SystemClock.elapsedRealtime() - t0)
            .put("gaps", org.json.JSONArray(r.gaps.map { org.json.JSONArray(listOf(it.first, it.second)) })).toString())
    }

    private fun speechAudio(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val uri = android.net.Uri.fromFile(java.io.File(a.getString("path")))
        val from = a.optDouble("from", 0.0)
        val pcm = runBlocking { se.gendut.klipp.engine.SpeechAudio.decode(ctx, uri, from, a.optDouble("to", 3600.0)) }
        val th = a.optDouble("threshold", 0.1).toFloat()
        val quiet = (a.optLong("quiet_ms", 150) * se.gendut.klipp.engine.SpeechAudio.RATE / 1000).toInt()
        val on = org.json.JSONArray()
        var last = -quiet - 1
        for (i in pcm.indices) if (kotlin.math.abs(pcm[i]) >= th) { if (i - last > quiet) on.put(i.toDouble() / se.gendut.klipp.engine.SpeechAudio.RATE); last = i }
        return texts(JSONObject().put("timing", se.gendut.klipp.engine.AudioStreams.timing(uri)?.name ?: JSONObject.NULL).put("seconds", pcm.size.toDouble() / se.gendut.klipp.engine.SpeechAudio.RATE).put("onsets", on).toString())
    }

    private fun meterTrace(a: JSONObject): JSONArray {
        return when (a.getString("op")) {
            "start" -> { se.gendut.klipp.engine.Meters.trace = ArrayList(); se.gendut.klipp.engine.Meters.traceLog = ArrayList(); texts("tracing") }
            else -> {
                val t = se.gendut.klipp.engine.Meters.trace ?: error("not tracing")
                se.gendut.klipp.engine.Meters.trace = null
                val log = se.gendut.klipp.engine.Meters.traceLog.orEmpty().let { l -> synchronized(l) { l.toList() } }
                se.gendut.klipp.engine.Meters.traceLog = null
                // the arrival order, in runs: blocks (first–last timeline ms), positions (min–max ms), play/pause/flush
                val runs = org.json.JSONArray()
                val t0 = log.firstOrNull()?.get(0) ?: 0L
                var i = 0
                while (i < log.size && runs.length() < 400) {
                    val k = log[i][1].toInt()
                    var j = i
                    var lo = Long.MAX_VALUE; var hi = Long.MIN_VALUE
                    while (j < log.size && log[j][1].toInt() == k && (k == 0 || k == 1)) { lo = minOf(lo, log[j][2]); hi = maxOf(hi, log[j][2]); j++ }
                    if (j == i) j = i + 1
                    val at = (log[i][0] - t0) / 1_000_000
                    runs.put(when (k) {
                        0 -> "$at ms: blocks ${lo / 1000}–${hi / 1000} (${j - i})"
                        1 -> "$at ms: position ${lo / 1000}–${hi / 1000}"
                        2 -> "$at ms: play"; 3 -> "$at ms: pause"; else -> "$at ms: flush"
                    })
                    i = j
                }
                val th = a.optDouble("threshold", 0.1).toFloat()
                val quiet = a.optLong("quiet_ms", 150) * 1000
                val blocks = synchronized(t) { t.sortedBy { it.first } }
                val on = org.json.JSONArray()
                var lastLoud = Long.MIN_VALUE / 2
                for ((time, peak) in blocks) {
                    if (peak >= th) { if (time - lastLoud > quiet) on.put(time); lastLoud = time }
                }
                // (peaks=true: every block's [timeline ms, peak] – the level over time, e.g. a dragged effect's)
                val peaks = if (!a.optBoolean("peaks", false)) null else org.json.JSONArray().also { arr ->
                    for ((time, peak) in blocks) arr.put(org.json.JSONArray().put(time / 1000).put(Math.round(peak * 10000) / 10000.0))
                }
                texts(JSONObject().put("blocks", blocks.size).put("onsets", on).put("peaks", peaks ?: JSONObject.NULL).put("first", blocks.firstOrNull()?.first ?: -1).put("last", blocks.lastOrNull()?.first ?: -1).put("log", runs).toString())
            }
        }
    }

    private fun lutImport(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val ps = a.getJSONArray("paths")
        val uris = (0 until ps.length()).map { android.net.Uri.fromFile(java.io.File(ps.getString(it))) }
        val r = se.gendut.klipp.engine.LutStore.importAll(ctx, uris)
        // look=true: the first one into the timeline look, as the picker does when opened from the Look panel
        if (a.optBoolean("look") && r.names.isNotEmpty()) onMain { timelineLook?.lutName = r.names.first() }
        val ids = JSONObject(); r.names.forEach { ids.put(it, se.gendut.klipp.engine.LutStore.cacheId(it) ?: JSONObject.NULL) }
        return texts(JSONObject().put("names", JSONArray(r.names)).put("failed", r.failed).put("generation", se.gendut.klipp.engine.LutStore.generation).put("cacheIds", ids).toString())
    }

    private fun fontImport(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val got = se.gendut.klipp.engine.Fonts.import(ctx, android.net.Uri.fromFile(java.io.File(a.getString("path"))), a.getString("name"))
        return texts(JSONObject().put("name", got).toString())
    }

    private fun saveDocument(a: JSONObject, ctx: android.content.Context): JSONArray {
        val tree = android.net.Uri.parse(a.getString("tree"))
        val name = a.getString("name")
        val parent = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
        val kids = android.provider.DocumentsContract.buildChildDocumentsUriUsingTree(tree, android.provider.DocumentsContract.getTreeDocumentId(tree))
        var doc: android.net.Uri? = null
        ctx.contentResolver.query(kids, arrayOf(android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID, android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use { cur ->
            while (cur.moveToNext()) if (cur.getString(1) == name) doc = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree, cur.getString(0))
        }
        val d = doc ?: android.provider.DocumentsContract.createDocument(ctx.contentResolver, parent, "application/octet-stream", name) ?: error("could not create")
        val size = ctx.contentResolver.openAssetFileDescriptor(d, "r")?.use { it.length } ?: -1L
        return texts(JSONObject().put("uri", d.toString()).put("size", size).toString())
    }

    private fun projectRace(a: JSONObject, c: ProjectController): JSONArray {
        val id = a.getString("id")
        val ops = a.getJSONArray("ops")
        // Validate the whole request before any of the project operations can start.
        val commands = (0 until ops.length()).map { i ->
            when (ops.getString(i)) {
                "duplicate" -> fun() = c.duplicateProject(id)
                "delete" -> fun() = c.deleteProject(id)
                "open" -> fun() = c.openProject(id)
                "restore" -> {
                    val stamp = a.getLong("stamp")
                    fun() = c.restoreVersion(id, stamp)
                }
                "rename" -> fun() = c.renameProject(id, "renamed in race")
                "new" -> fun() = c.newProject("S396 ny")
                else -> error("ops: duplicate, delete, open, restore, rename, new")
            }
        }
        val before = c.listProjects().map { it.id }.toSet()
        // All launched together, in the order quick taps on the projects page give.
        val jobs = onMain { commands.map { it() } }
        runBlocking { jobs.forEach { it.join() } }
        val added = c.listProjects().filter { it.id !in before }.map { it.id }
        return texts(JSONObject().put("current", c.currentId).put("added", JSONArray(added)).put("still", c.listProjects().any { it.id == id }).toString())
    }

    private fun projectFiles(a: JSONObject, ctx: android.content.Context): JSONArray {
        val id = a.getString("id")
        val dir = java.io.File(ctx.filesDir, "projekt")
        val o = JSONObject()
        for (x in dir.listFiles { x -> x.name.startsWith("$id.") || x.name.startsWith("$id ") }.orEmpty().sortedBy { it.name }) o.put(x.name, x.length())
        val media = java.io.File(ctx.filesDir, "media/$id")
        o.put("media/", if (media.isDirectory) media.list()!!.size else -1)
        return texts(o.toString())
    }

    private fun saveFault(a: JSONObject): JSONArray {
        val f = se.gendut.klipp.engine.SaveFaults
        val c = ctl()
        val ctx = activity ?: error("no activity")
        fun status() = JSONObject().put("armed", JSONArray(f.armed().map { it.name }))
        return when (a.getString("op")) {
            "arm" -> { f.arm(se.gendut.klipp.engine.SaveFaults.At.valueOf(a.getString("at"))); texts(status().toString()) }
            "clear" -> { f.clear(); texts(status().toString()) }
            "status" -> texts(status().toString())
            "save" -> texts(JSONObject().put("outcome", runBlocking { c.save() }.name).put("current", c.currentId).toString())
            "doc" -> saveDocument(a, ctx)
            "export" -> {
                val u = android.net.Uri.parse(a.getString("uri"))
                runBlocking { c.exportProject(a.getString("id"), a.optBoolean("media", false), u).join() }
                val size = ctx.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1L
                texts(JSONObject().put("size", size).put("kept", JSONArray(c.keptPackages().map { it.first })).toString())
            }
            "kept" -> texts(JSONArray(c.keptPackages().map { JSONObject().put("key", it.first).put("name", it.second) }).toString())
            "save_kept" -> {
                val u = android.net.Uri.parse(a.getString("uri"))
                runBlocking { c.saveKept(a.getString("key"), u).join() }
                val size = ctx.contentResolver.openAssetFileDescriptor(u, "r")?.use { it.length } ?: -1L
                texts(JSONObject().put("size", size).put("kept", JSONArray(c.keptPackages().map { it.first })).toString())
            }
            "backup_folder" -> {
                se.gendut.klipp.engine.Backups.setFolder(ctx, android.net.Uri.parse(a.getString("tree")))
                texts(JSONObject().put("folder", se.gendut.klipp.engine.Backups.folder(ctx)?.toString()).toString())
            }
            "backup" -> {
                val id = a.getString("id")
                runBlocking { c.backupProject(id, c.listProjects().firstOrNull { it.id == id }?.name ?: id).join() }
                texts(JSONObject().put("last", se.gendut.klipp.engine.Backups.last(ctx, id)?.toString()).toString())
            }
            "race" -> projectRace(a, c)
            "versions" -> texts(JSONArray(c.versions(a.getString("id")).map { JSONObject().put("stamp", it.stamp).put("clips", it.clips) }).toString())
            "files" -> projectFiles(a, ctx)
            "messages" -> texts(JSONArray(se.gendut.klipp.engine.SaveFaults.messages()).toString())
            else -> error("op: arm, clear, status, save, doc, export, kept, save_kept, backup, race, versions, files, messages")
        }
    }

    private fun autoCaptions(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val choice = AutoCaptionChoice.load(ctx)
        val lang = choice.language; val tier = choice.tier
        val m = choice.model
        val ready = se.gendut.klipp.engine.SpeechModels.ready(ctx, m)
        return when (a.getString("op")) {
            "status" -> texts(JSONObject().put("language", lang).put("tier", tier).put("model", m.name).put("ready", ready).toString())
            "run" -> {
                check(ready) { "model ${m.name} isn't on the phone" }
                val c = ctl()
                onMain { se.gendut.klipp.engine.AutoCaptions.start(ctx, c, m, lang, a.getInt("track"), choice.profile) }
                val t0 = System.currentTimeMillis()
                Thread.sleep(300)
                while (se.gendut.klipp.engine.AutoCaptions.running && System.currentTimeMillis() - t0 < 600_000) Thread.sleep(250)
                val caps = JSONArray()
                c.snapshot.sequence?.captions?.forEach { k -> caps.put(JSONObject().put("track", k.track).put("start", k.start).put("end", k.start + k.duration).put("text", k.text)) }
                texts(JSONObject().put("ms", System.currentTimeMillis() - t0).put("message", se.gendut.klipp.engine.AutoCaptions.message ?: JSONObject.NULL).put("captions", caps).toString())
            }
            else -> error("op: status, run")
        }
    }

    private fun encoderProbe(a: JSONObject): JSONArray {
        val probe = se.gendut.klipp.engine.EncoderProbe
        return when (a.getString("op")) {
            "run" -> texts(probe.encode(activity ?: error("no activity"), se.gendut.klipp.engine.EncoderProbe.Spec(
                frames = a.optInt("frames", 45_000), startUs = a.optLong("start_us", 0L), fps = a.optInt("fps", 25), mbps = a.optDouble("mbps", 10.0),
                gopSec = a.optDouble("gop_s", 1.0).toFloat(), codec = a.optString("codec"),
                operatingRate = if (a.has("operating_rate")) a.getInt("operating_rate") else null,
                timeoutSec = a.optInt("timeout_s", 900), stallSec = a.optInt("stall_s", 15), minBattery = a.optInt("min_battery", 15))).toString())
            "status" -> texts(probe.status().toString())
            "cancel" -> texts(if (probe.cancel()) "asked to end" else "nothing is running")
            else -> error("op: run, status, cancel")
        }
    }

    private fun exportSettings(a: JSONObject): JSONArray {
        val ctx = activity ?: error("no activity")
        val id = ctl().currentId
        val vp = se.gendut.klipp.engine.VideoPipeline
        val op = a.getString("op")
        require(op == "get" || op == "set") { "op: get, set" }
        if (a.has("float")) vp.setHighPrecision(ctx, a.getBoolean("float"))
        if (op == "set") {
            val o = se.gendut.klipp.engine.ExportSettings.load(ctx, id).toJson()
            a.optJSONObject("settings")?.let { s -> s.keys().forEach { k -> o.put(k, s.get(k)) } }
            se.gendut.klipp.engine.ExportSettings.save(ctx, id, se.gendut.klipp.engine.ExportSettings.fromJson(o))
        }
        return texts(JSONObject().put("settings", se.gendut.klipp.engine.ExportSettings.load(ctx, id).toJson()).put("float", vp.highPrecision).toString())
    }

    private fun shownPlanReport(): String {
        return playbackRef?.shownPlan?.let { p ->
            JSONObject().put("layers", org.json.JSONArray(p.layers.map { l ->
                JSONObject().put("name", l.name).put("segs", org.json.JSONArray(l.segs.map { sg ->
                    JSONObject().put("item", sg.src.item).put("clip", sg.clip?.id ?: -1).put("start", sg.start).put("dur", sg.dur).put("cut", sg.cut)
                        .put("srcIn", (sg.src as? se.gendut.klipp.engine.SegSrc.Media)?.srcIn ?: -1.0)
                }))
            })).toString()
        } ?: "none"
    }

    private fun trimForTest(s: EditorState, c: ProjectController, id: Long, d: Float, inEdge: Boolean) {
        if (s.magnetic) {
            s.magTrim(id, inEdge, d)
        } else {
            val o = s.clips.first { it.id == id }
            val change = if (inEdge) o.copy(srcIn = o.srcIn + d, length = o.length - d) else o.copy(length = o.length + d)
            c.trim(o, change, true)
        }
    }

    private suspend fun exposureReport(a: JSONObject): String {
        val g = timelineLook ?: return "done"
        if (a.has("value")) g.exposure.snapTo(a.getDouble("value").toFloat())
        return "exposure ${g.exposure.value}"
    }

    private fun JSONObject.ids(k: String) = optJSONArray(k)?.let { arr -> (0 until arr.length()).map { arr.getLong(it) } }.orEmpty()

    private fun appEdit(a: JSONObject): JSONArray {
        val c = ctl(); val s = st()
        val id = a.optLong("clip")
        var said = "done"
        val job: kotlinx.coroutines.Job? = runBlocking(Dispatchers.Main) {
            val d = a.optDouble("delta", 0.0).toFloat()
            when (a.getString("op")) {
                "trim" -> { trimForTest(s, c, id, d, a.optString("edge") == "in"); null }
                "speed" -> c.setSpeed(id, a.getDouble("percent"))
                "ramp" -> c.speedRamp(id, se.gendut.klipp.engine.SpeedRamp.valueOf(a.getString("name")))
                "group" -> { s.multi = a.ids("clips").toSet(); s.multiCaptions = a.ids("captions").toSet(); s.moveGroup(d, a.optBoolean("insert")); null }
                "copy" -> c.copyClips(a.ids("clips"))
                "paste" -> c.pasteClips(a.getDouble("at"), a.optBoolean("insert"))
                "delete_track" -> { c.deleteTrack(a.getInt("row")); null }
                "magnetic" -> { s.magnetic = a.optBoolean("on", true); null }
                "undo" -> { c.undo(); null }
                "redo" -> { c.redo(); null }
                // the Undo/Redo buttons' own way (the app's history: its own steps and the engine's together)
                "app_undo" -> { s.undo(); null }
                "app_redo" -> { s.redo(); null }
                "simple" -> { s.switchMode(a.optBoolean("on", true)); null }
                "simple_trim" -> { s.clips.firstOrNull { it.id == id }?.let { se.gendut.klipp.SimpleStripModel.trim(s, it, a.optString("edge") == "in", d) }; null }
                "pinned" -> { said = "pinned ${s.magSide.disconnected.sorted()}"; null }
                // the plan the playing composition was built from: which player plays which piece (StackCover)
                "shown_plan" -> { said = shownPlanReport(); null }
                // the player's frames are no scrub receipts for [delta] s (a player that doesn't show the scrub's frame)
                // as if a proxy had just been finished (the layers' items set again, then sought at once)
                "proxy_bump" -> { se.gendut.klipp.engine.Proxies.bumpForTest(); null }
                "scrub_block" -> { playbackRef?.blockReceiptsUntil = android.os.SystemClock.uptimeMillis() + (d * 1000).toLong(); null }
                // the timeline look's exposure as its slider sets it (snapTo), and what it is now
                "look_exposure" -> { said = exposureReport(a); null }
                "remove_media" -> c.deleteMedia(a.ids("items"), emptyList())
                "duck", "unduck" -> {
                    val r = if (a.getString("op") == "duck") c.autoDuck(a.getInt("track"), a.optDouble("db", -12.0)) else c.removeDucking(a.getInt("track"), onlyDucking = true)
                    said = r.fold({ "clips $it" }, { "failed: ${it.message}" }); null
                }
                "fade" -> { c.setFade(id, a.optString("edge") == "in", a.optDouble("seconds", 1.0).toFloat()); null }
                "transition_type" -> { c.setTransitionType(a.getLong("transition"), a.getString("effect"), a.optBoolean("reverse")); null }
                "link" -> c.linkForTest(a.getLong("item"), android.net.Uri.fromFile(java.io.File(a.getString("path"))))
                else -> error("no such op")
            }
        }
        runBlocking { job?.join(); kotlinx.coroutines.delay(700) }
        return texts("$said; magnetic ${s.magnetic}")
    }

    private fun frameProbe(a: JSONObject): JSONArray {
        val p = se.gendut.klipp.engine.FrameProbe
        return when (a.getString("op")) {
            "arm" -> { p.arm(); texts("armed") }
            "save" -> {
                val ctx = activity ?: error("no activity")
                val dirOut = java.io.File(ctx.getExternalFilesDir(null), "diag").apply { mkdirs() }
                val f = p.save(dirOut, a.optString("tag", "frame")) ?: error("no frame drawn since arm")
                val views = JSONArray()
                onMain {
                    fun walk(v: View) {
                        if (v is android.view.SurfaceView || v is android.view.TextureView) {
                            val pos = v.screenPos()
                            val o = JSONObject().put("kind", v.javaClass.simpleName).put("shown", v.isShown).put("x", pos[0]).put("y", pos[1]).put("w", v.width).put("h", v.height)
                            if (v is android.view.SurfaceView) v.holder.surfaceFrame.let { r -> o.put("bufferW", r.width()).put("bufferH", r.height()) }
                            views.put(o)
                        }
                        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                    }
                    walk(window().decorView)
                }
                val c = ctl()
                val clips = JSONArray()
                for (cl in c.snapshot.sequence?.video?.flatMap { it.clips }.orEmpty()) {
                    val u = c.uriOf(cl.item) ?: continue
                    clips.put(JSONObject().put("clip", cl.id).put("proxy", se.gendut.klipp.engine.Proxies.videoUri(u) != u).put("proxyShort", se.gendut.klipp.engine.Proxies.proxyShort(u) ?: JSONObject.NULL))
                }
                texts(JSONObject().put("w", f.w).put("h", f.h).put("ptsUs", f.ptsUs).put("float", f.float).put("frames", p.frames)
                    .put("views", views).put("clips", clips).toString())
            }
            else -> error("op is arm or save")
        }
    }

    private fun continuousAudio(a: JSONObject): JSONArray {
        val c = se.gendut.klipp.engine.mix.ContinuousAudio
        when (a.getString("op")) {
            "on" -> c.export = true
            "off" -> c.export = false
            // (the preview: its player is rebuilt with the continuous mix once its order is ready)
            "preview_on" -> { c.preview = true; onMain { se.gendut.klipp.engine.mix.ContinuousPreview.revision++ } }
            "preview_off" -> { c.preview = false; onMain { se.gendut.klipp.engine.mix.ContinuousPreview.revision++ } }
            "status" -> Unit
            // (step 7's measurement: the whole mix of the open project rendered as the export renders it – its time and size)
            "render" -> {
                val ctl = ctl(); val ctx = activity ?: error("no activity")
                val snap = ctl.snapshot
                val t0 = System.nanoTime()
                val mix = kotlinx.coroutines.runBlocking {
                    se.gendut.klipp.engine.mix.ContinuousExport.render(ctx, snap, ctl::uriOf, 1f, snap.sequence?.sampleRate?.takeIf { it > 0 } ?: 48000, note = {})
                }
                val ms = (System.nanoTime() - t0) / 1_000_000
                val bytes = mix?.file?.length() ?: 0L
                se.gendut.klipp.engine.mix.ContinuousExport.discard(mix)
                return texts(JSONObject().put("ms", ms).put("bytes", bytes).put("frames", mix?.frames ?: 0).toString())
            }
            else -> error("op is on, off, preview_on, preview_off, status or render")
        }
        return texts(JSONObject().put("export", c.export).put("preview", c.preview).put("previewState", se.gendut.klipp.engine.mix.ContinuousPreview.lastState).toString())
    }

    // ------------------------------------------------------------------ screen

    private fun window() = (activity ?: error("the app isn't open")).window

    /** The app's windows, bottom first: the activity, then dialogs, sheets and popups over it. */
    private fun roots(): List<View> = onMain {
        val main = window().decorView
        val all = if (android.os.Build.VERSION.SDK_INT >= 29) android.view.inspector.WindowInspector.getGlobalWindowViews() else listOf(main)
        listOf(main) + all.filter { it !== main && it.isShown && it.width > 0 }
    }

    private fun View.screenPos(): IntArray = IntArray(2).also { getLocationOnScreen(it) }

    private fun shot(scale: Double): JSONObject {
        val w = window()
        val view = onMain { w.decorView }
        val bmp = Bitmap.createBitmap(view.width.coerceAtLeast(1), view.height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val done = CountDownLatch(1)
        var res = PixelCopy.ERROR_UNKNOWN
        PixelCopy.request(w, bmp, { r -> res = r; done.countDown() }, Handler(Looper.getMainLooper()))
        if (!done.await(5, TimeUnit.SECONDS) || res != PixelCopy.SUCCESS) error("the screenshot failed ($res)")
        // the video surfaces lie under the window, which only has holes for them: each one's own picture behind it (the main
        // player and the clip viewer were black)
        val surfaces = onMain {
            val out = ArrayList<Triple<android.view.SurfaceView, Int, Int>>(); val base = view.screenPos()
            fun find(v: View) {
                if (v is android.view.SurfaceView && v.isShown && v.width > 0 && v.height > 0 && v.holder.surface.isValid) v.screenPos().let { p -> out += Triple(v, p[0] - base[0], p[1] - base[1]) }
                if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i))
            }
            find(view); out
        }
        for ((sv, x, y) in surfaces) {
            val pic = Bitmap.createBitmap(sv.width, sv.height, Bitmap.Config.ARGB_8888)
            val got = CountDownLatch(1); var r = PixelCopy.ERROR_UNKNOWN
            // (a surface with no picture yet, or going away: left as the window has it)
            runCatching { PixelCopy.request(sv, pic, { c -> r = c; got.countDown() }, Handler(Looper.getMainLooper())) }.onFailure { got.countDown() }
            if (got.await(2, TimeUnit.SECONDS) && r == PixelCopy.SUCCESS) android.graphics.Canvas(bmp).drawBitmap(pic, x.toFloat(), y.toFloat(),
                android.graphics.Paint().apply { xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OVER) })
        }
        // dialogs and sheets are windows of their own: drawn over it where they are (they hold no video surfaces)
        onMain {
            val base = view.screenPos()
            val canvas = android.graphics.Canvas(bmp)
            for (r in roots().drop(1)) {
                val p = r.screenPos()
                canvas.save(); canvas.translate((p[0] - base[0]).toFloat(), (p[1] - base[1]).toFloat()); r.draw(canvas); canvas.restore()
            }
        }
        val k = scale.coerceIn(0.1, 1.0)
        val small = if (k < 0.999) Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true) else bmp
        val out = ByteArrayOutputStream()
        small.compress(Bitmap.CompressFormat.JPEG, 85, out)
        return JSONObject().put("type", "image").put("mimeType", "image/jpeg").put("data", Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP))
    }

    private class Node(val label: String, val l: Int, val t: Int, val r: Int, val b: Int)

    /** The Compose semantics on screen (unmerged, so every test tag shows). */
    private fun nodes(filter: String): List<Node> = onMain {
        val base = window().decorView.screenPos()
        val out = ArrayList<Node>()
        var dx = 0; var dy = 0
        fun walk(n: SemanticsNode) {
            val c = n.config
            val parts = listOfNotNull(
                c.getOrNull(SemanticsProperties.TestTag)?.let { "#$it" },
                c.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }?.takeIf { it.isNotBlank() }?.let { "\"$it\"" },
                c.getOrNull(SemanticsProperties.EditableText)?.text?.let { "edit:\"$it\"" },
                c.getOrNull(SemanticsProperties.ContentDescription)?.joinToString(" ")?.let { "desc:$it" },
            )
            if (parts.isNotEmpty()) {
                val label = parts.joinToString(" ")
                val bounds = n.boundsInWindow
                if ((filter.isEmpty() || label.contains(filter, ignoreCase = true)) && bounds.width > 0f && bounds.height > 0f)
                    out += Node(label, bounds.left.toInt() + dx, bounds.top.toInt() + dy, bounds.right.toInt() + dx, bounds.bottom.toInt() + dy)
            }
            n.children.forEach(::walk)
        }
        // the topmost window first (a dialog's buttons before what lies under it)
        for (w in roots().reversed()) {
            val p = w.screenPos(); dx = p[0] - base[0]; dy = p[1] - base[1]
            val composes = ArrayList<RootForTest>()
            fun find(v: View) { if (v is RootForTest) composes += v; if (v is ViewGroup) for (i in 0 until v.childCount) find(v.getChildAt(i)) }
            find(w)
            for (r in composes) walk(r.semanticsOwner.unmergedRootSemanticsNode)
        }
        out.take(500)
    }

    /** (x, y) from the arguments, or the middle of the element named by [nodeKey] (exact tag first, then text). */
    private fun point(a: JSONObject, xKey: String, yKey: String, nodeKey: String): Pair<Float, Float> {
        val name = a.optString(nodeKey)
        if (name.isEmpty()) return a.getDouble(xKey).toFloat() to a.getDouble(yKey).toFloat()
        val all = nodes(name)
        val n = all.firstOrNull { it.label.split(' ').first() == "#$name" } ?: all.firstOrNull() ?: error("no element \"$name\" on screen")
        return (n.l + n.r) / 2f to (n.t + n.b) / 2f
    }

    private fun pinch(cx: Float, cy: Float, span1: Float, span2: Float, durMs: Long) {
        val view = roots().last()
        val off = onMain { val b = window().decorView.screenPos(); val p = view.screenPos(); (p[0] - b[0]).toFloat() to (p[1] - b[1]).toFloat() }
        val down = SystemClock.uptimeMillis()
        val props = Array(2) { i -> MotionEvent.PointerProperties().apply { id = i; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        fun send(action: Int, span: Float, count: Int) = onMain {
            val coords = Array(count) { i -> MotionEvent.PointerCoords().apply {
                x = cx + (if (i == 0) -span / 2 else span / 2) - off.first; y = cy - off.second; pressure = 1f; size = 1f } }
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, count, props.copyOf(count), coords, 0, 0, 1f, 1f, 0, 0,
                android.view.InputDevice.SOURCE_TOUCHSCREEN, 0)
            view.dispatchTouchEvent(e).also { e.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, span1, 1)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), span1, 2)
        val steps = (durMs / 16).toInt().coerceAtLeast(1)
        for (i in 1..steps) { Thread.sleep(16); send(MotionEvent.ACTION_MOVE, span1 + (span2 - span1) * i / steps, 2) }
        Thread.sleep(50)
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), span2, 2)
        send(MotionEvent.ACTION_UP, span2, 1)
    }

    /** One finger along [path] (a point every [stepMs]), held [holdMs] at the end; a screenshot before lifting if asked. */
    private fun gesture(path: List<Pair<Float, Float>>, stepMs: Long, holdMs: Long, shotHeld: Boolean, scale: Double = 0.5): JSONObject? {
        // the topmost window gets the finger (a dialog over the app catches touches outside itself too)
        val view = roots().last()
        val off = onMain { val b = window().decorView.screenPos(); val p = view.screenPos(); (p[0] - b[0]).toFloat() to (p[1] - b[1]).toFloat() }
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, x: Float, y: Float) = onMain {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x - off.first, y - off.second, 0)
            e.source = android.view.InputDevice.SOURCE_TOUCHSCREEN
            view.dispatchTouchEvent(e).also { e.recycle() }
        }
        send(MotionEvent.ACTION_DOWN, path.first().first, path.first().second)
        for (p in path.drop(1)) { Thread.sleep(stepMs); send(MotionEvent.ACTION_MOVE, p.first, p.second) }
        if (holdMs > 0) Thread.sleep(holdMs)
        val shot = if (shotHeld) { Thread.sleep(80); shot(scale) } else null
        send(MotionEvent.ACTION_UP, path.last().first, path.last().second)
        return shot
    }
}
