package se.gendut.klipp

import java.lang.reflect.InvocationTargetException
import org.junit.Assert.assertThrows
import se.gendut.klipp.engine.VideoPipeline
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.json.JSONException
import org.robolectric.RuntimeEnvironment
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HoldPicks
import se.gendut.klipp.engine.VideoStill
import java.util.UUID
import kotlin.io.path.createTempDirectory
import se.gendut.klipp.engine.LutStore
import se.gendut.klipp.engine.Fonts
import androidx.activity.ComponentActivity
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.TICKS_PER_SECOND
import se.gendut.klipp.engine.TimeMap
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.SourceSizes
import se.gendut.klipp.engine.speechCoverageUntil
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.WordAligner
import se.gendut.klipp.engine.speechCoverageSparse
import se.gendut.klipp.engine.SpeechCoverageWhisper
import se.gendut.klipp.engine.speechCoverageJson
import se.gendut.klipp.engine.speechCoverageTiming
import se.gendut.klipp.engine.AudioTiming
import se.gendut.klipp.engine.speechCoverageForgetAudio
import java.io.File

/** The bridge's tools against the real ProjectController and its files: reading, editing, switching projects, packages. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K75BridgeProjectTest {
    private val fx = ProjectCoverageFixture()
    private val bridge = K75BridgeCalls()
    // (the bridge lets go of the editor before the controller is closed)
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fx).around(bridge)

    private lateinit var ui: AppUi

    @Before fun setUp() {
        fx.openFilm()
        ui = AppUi()
        McpBridge.attach(fx.state, ui, fx.controller)
    }

    @After fun tearDown() {
        RenderCache.hold = false
        RenderCache.halted = false
        RenderCache.renderAll = false
    }

    private fun call(name: String, vararg args: Pair<String, Any?>): K75BridgeReply = bridge.remote(name, *args) { fx.run { } }
    private fun ok(name: String, vararg args: Pair<String, Any?>) = call(name, *args).also { assertFalse(it.text, it.error) }
    private fun failure(name: String, vararg args: Pair<String, Any?>) = call(name, *args).also { assertTrue(it.text, it.error) }.text
    private fun showApp() { McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get() }
    private fun JSONArray.objects() = (0 until length()).map { getJSONObject(it) }
    private fun projects() = JSONArray(ok("projects", "op" to "list").text).objects().associateBy { it.getString("id") }
    private fun videoIds() = fx.seq.video.flatMap { t -> t.clips.map { it.id } }

    // ---------------------------------------------------------------- reading

    @Test fun theTimelineComesWithItsMediaOnlyWhenAsked() {
        val plain = ok("timeline").json
        assertFalse(plain.has("media") || plain.has("bins"))
        val v1 = plain.getJSONObject("sequence").getJSONArray("video").getJSONObject(0)
        assertEquals(listOf(100L, 101L), v1.getJSONArray("clips").objects().map { it.getLong("id") })
        val whole = ok("timeline", "media" to true).json
        assertEquals(listOf("beach.mp4", "forest.mp4"), whole.getJSONArray("media").objects().map { it.getString("name") })
        assertEquals(0, whole.getJSONArray("bins").length())
        // an engine that can't be read: its own words, not an empty timeline
        fx.engine.snapshotError = "state is damaged"
        assertEquals("state is damaged", ok("timeline").json.getString("error"))
        fx.engine.snapshotError = null
    }

    @Test fun commandsAreFoundByIdOrLabel() {
        val list = JSONArray(listOf(k75Json("id" to "timeline.razor", "label" to "Add Edit", "params" to "time, clip"), "no command",
            k75Json("id" to "edit.undo", "label" to "Undo")))
        fx.engine.answer("command.list") { JSONObject().put("commands", list) }
        assertEquals("timeline.razor – Add Edit  time, clip\nedit.undo – Undo  \n", ok("engine_commands").text)
        assertEquals("timeline.razor – Add Edit  time, clip\n", ok("engine_commands", "filter" to "ADD ed").text)
        assertEquals("edit.undo – Undo  \n", ok("engine_commands", "filter" to "Edit.U").text)
        assertEquals("no command matches \"paint\"", ok("engine_commands", "filter" to "Paint").text)
        fx.engine.answer("command.list") { JSONObject().put("value", list) }
        assertEquals("a bare list is read too", "edit.undo – Undo  \n", ok("engine_commands", "filter" to "undo").text)
        fx.engine.answer("command.list") { JSONObject().put("note", "empty") }
        assertEquals("""{"note":"empty"}""", ok("engine_commands").text)
        fx.engine.refuse("command.list", "busy")
        assertTrue(failure("engine_commands").endsWith("Exception: busy"))
    }

    @Test fun theAppStateIsTheEditorsOwn() {
        fx.state.playhead = 1.5f
        fx.state.selected = 100
        fx.state.multi = setOf(100, 101)
        fx.state.inspecting = true
        fx.state.scrubbing = true
        runBlocking { ui.page.snapTo(1.6f) }
        var o = ok("app_state").json
        assertEquals("audio", o.getString("mode"))
        assertEquals(1.5, o.getDouble("playhead"), 0.0)
        assertEquals(5.0, o.getDouble("projectEnd"), 1e-6)
        assertEquals(100L, o.getLong("selected"))
        assertEquals("[100,101]", o.getJSONArray("multi").toString())
        assertTrue(o.getBoolean("inspecting") && o.getBoolean("scrubbing"))
        assertFalse(o.getBoolean("playing") || o.getBoolean("holdStill"))
        assertTrue(o.isNull("trim"))
        // an edge being dragged: the monitor's frame, and the neighbour's beside it
        fx.state.trimView = TrimView(1, 2.25, pair = TrimView(2, 1.0), ending = true)
        val trim = ok("app_state").json.getJSONObject("trim")
        assertEquals(2.25, trim.getDouble("sec"), 0.0)
        assertTrue(trim.getBoolean("ending"))
        assertEquals(2L, trim.getJSONObject("pair").getLong("item"))
        fx.state.trimView = TrimView(1, 2.25)
        runBlocking { ui.page.snapTo(5f) }
        o = ok("app_state").json
        assertTrue(o.getJSONObject("trim").isNull("pair"))
        assertFalse("a page that is no mode has no name", o.has("mode"))
    }

    // ---------------------------------------------------------------- editing

    @Test fun anEngineCommandIsOneUndoStepIsShownAndIsSaved() {
        val steps = fx.steps
        ok("engine_exec", "command" to "clip.rename", "params" to k75Json("clip" to 100, "name" to "Strand"))
        assertEquals(steps + 1, fx.steps)
        assertEquals("Strand", fx.clip(100).name)
        ok("engine_exec", "command" to "markers.add", "params" to k75Json("time" to 2 * TICKS_PER_SECOND))
        assertEquals(1, fx.seq.markers.size)
        assertFalse("not on disk yet", "Strand" in fx.project("film").readText())
        fx.advance(60_000)
        assertTrue("saved by itself", "Strand" in fx.project("film").readText())
        ok("engine_exec", "command" to "edit.undo")
        ok("engine_exec", "command" to "edit.undo", "params" to null)
        assertEquals("Beach", fx.clip(100).name)
        assertEquals(0, fx.seq.markers.size)
        assertEquals(steps, fx.steps)
    }

    @Test fun aRippleDeleteMovesTheLaterClipOnTheTimelineToo() {
        ok("engine_exec", "command" to "edit.rippleDelete", "params" to k75Json("clips" to JSONArray(listOf(100, 110))))
        assertEquals(listOf(101L), videoIds())
        assertFalse(fx.has(100))
        assertEquals(0f, fx.ui(101).start, 1e-4f)
        assertEquals(3.0, ok("app_state").json.getDouble("projectEnd"), 1e-6)
    }

    @Test fun aRefusedCommandSaysWhyAndLeavesTheProjectAsItWas() {
        val before = fx.seq
        val steps = fx.steps
        fx.engine.refuse("edit.clear", "track V1 is locked")
        assertTrue(failure("engine_exec", "command" to "edit.clear", "params" to k75Json("clips" to JSONArray(listOf(100)))).endsWith("track V1 is locked"))
        assertTrue(failure("engine_exec", "command" to "clip.rename", "params" to k75Json("clip" to 999, "name" to "x")).endsWith("clip 999 not found"))
        assertTrue(failure("engine_exec", "params" to JSONObject()).startsWith("JSONException"))
        assertEquals(before, fx.seq)
        assertEquals(steps, fx.steps)
        // and the next one is let through
        ok("engine_exec", "command" to "timeline.trim", "params" to k75Json("clip" to 101, "edge" to "out", "mode" to "regular", "delta" to -TICKS_PER_SECOND))
        assertEquals(2.0, fx.clip(101).duration, 1e-6)
        assertEquals("its sound follows", 2.0, fx.clip(111).duration, 1e-6)
    }

    @Test fun thePlayheadAndTheModeAreSet() {
        fx.state.playing = true
        assertEquals("playhead at 2.5 s", ok("set_playhead", "seconds" to 2.5).text)
        assertEquals(2.5f, fx.state.playhead, 0f)
        assertFalse("it stops first", fx.state.playing)
        assertTrue(failure("set_playhead").startsWith("JSONException"))
        for ((k, m) in listOf("edit", "COLOR", "Audio").withIndex()) {
            assertEquals("mode ${m.lowercase()}", ok("set_mode", "mode" to m).text)
            assertEquals(k.toFloat(), ui.page.value, 0f)
        }
        assertEquals("IllegalArgumentException: mode is one of [edit, color, audio]", failure("set_mode", "mode" to "text"))
        assertEquals(2f, ui.page.value, 0f)
        assertEquals(2.5f, fx.state.playhead, 0f)
    }

    @Test fun clipsAreSelectedAloneAsAGroupAndNotAtAll() {
        assertEquals("selected 100", ok("select", "clip" to 100, "inspect" to true).text)
        assertEquals(100L, fx.state.selected)
        assertTrue(fx.state.inspecting)
        ok("select", "clip" to 101)
        assertFalse("Properties only when asked for", fx.state.inspecting)
        assertEquals("selected clips [100, 101], captions [400]", ok("select", "clips" to JSONArray(listOf(100, 101)), "captions" to JSONArray(listOf(400))).text)
        assertTrue(fx.state.multi.containsAll(listOf(100L, 101L)))
        assertEquals(setOf(400L), fx.state.multiCaptions)
        assertNull(fx.state.selected)
        ok("select", "captions" to JSONArray(listOf(401)))
        assertEquals("a lone caption is an ordinary selection", 401L, fx.state.selectedCaption)
        assertTrue(fx.state.multi.isEmpty() && fx.state.multiCaptions.isEmpty())
        ok("select", "clip" to 100)
        fx.state.multi = setOf(100, 101)
        assertEquals("selected null", ok("select", "clip" to null, "inspect" to true).text)
        assertNull(fx.state.selected)
        assertTrue(fx.state.multi.isEmpty())
        assertFalse("nothing to show Properties of", fx.state.inspecting)
    }

    // ---------------------------------------------------------------- projects

    @Test fun openingAnotherProjectSavesTheOneThatIsLeft() {
        fx.write("two", "Andra")
        val before = projects()
        assertEquals("Filmen", before.getValue("film").getString("name"))
        assertTrue(before.getValue("film").getBoolean("current"))
        assertEquals("Andra", before.getValue("two").getString("name"))
        assertFalse(before.getValue("two").getBoolean("current"))
        ok("engine_exec", "command" to "clip.rename", "params" to k75Json("clip" to 100, "name" to "Strand"))
        val o = ok("projects", "op" to "open", "id" to "two").json
        assertTrue(o.getBoolean("opened"))
        assertEquals("two", o.getString("current"))
        assertEquals("Beach", fx.clip(100).name)
        assertTrue(projects().getValue("two").getBoolean("current"))
        ok("projects", "op" to "open", "id" to "film")
        assertEquals("the edit was saved on the way out", "Strand", fx.clip(100).name)
    }

    @Test fun aProjectThatCannotBeOpenedLeavesTheOpenOne() {
        val missing = ok("projects", "op" to "open", "id" to "gone").json
        assertFalse(missing.getBoolean("opened"))
        assertEquals("film", missing.getString("current"))
        assertEquals(listOf(Str.t(R.string.projectcontroller_project_missing)), fx.messages.toList())
        fx.write("bad")
        fx.project("bad").writeText("not a project")
        fx.messages.clear()
        val damaged = ok("projects", "op" to "open", "id" to "bad").json
        assertFalse(damaged.getBoolean("opened"))
        assertEquals("film", fx.controller.currentId)
        assertEquals(listOf(100L, 101L), videoIds())
        assertTrue(fx.messages.toString(), fx.messages.any { ProjectCoverageFilm.DAMAGED in it })
        assertEquals("the damaged file is left as it is", "not a project", fx.project("bad").readText())
    }

    @Test fun aNewProjectHasTheAskedFormatOrWaitsForItsFirstClip() {
        val first = ok("projects", "op" to "new", "name" to "Stående", "width" to 1080, "height" to 1920, "fps" to 30).json.getString("current")
        assertNotEquals("film", first)
        assertEquals(listOf(1080, 1920), listOf(fx.seq.width, fx.seq.height))
        assertEquals(30.0, fx.controller.snapshot.fps, 0.0)
        assertEquals(emptyList<Long>(), videoIds())
        assertTrue(fx.project(first).exists())
        assertEquals("Stående", projects().getValue(first).getString("name"))
        val second = ok("projects", "op" to "new", "name" to "Mono", "first_clip" to true).json.getString("current")
        assertNotEquals(first, second)
        assertNull("no sequence before its first clip", fx.controller.snapshot.sequence)
        ok("projects", "op" to "new")
        assertEquals("the usual format", listOf(1920, 1080), listOf(fx.seq.width, fx.seq.height))
        assertEquals(25.0, fx.controller.snapshot.fps, 0.0)
        assertTrue(projects().keys.containsAll(listOf("film", first, second)))
    }

    @Test fun aPackageIsWrittenAndComesBackAsAProjectOfItsOwn() {
        val file = File(fx.context.cacheDir, "k75.klipp")
        ok("engine_exec", "command" to "clip.rename", "params" to k75Json("clip" to 100, "name" to "Strand"))
        val out = ok("projects", "op" to "export_package", "id" to "film", "path" to file.path, "media" to false).json
        assertTrue(fx.messages.toString(), out.getBoolean("exists"))
        assertEquals(file.length(), out.getLong("size"))
        val r = ok("projects", "op" to "import_package", "path" to file.path).json
        assertFalse(r.getBoolean("cancelled"))
        val added = r.getJSONArray("added").objects().single()
        assertEquals(Str.t(R.string.projectcontroller_imported_name, "Filmen"), added.getString("name"))
        assertEquals("the open project stays open", "film", fx.controller.currentId)
        assertTrue(ok("projects", "op" to "open", "id" to added.getString("id")).json.getBoolean("opened"))
        assertEquals(listOf(100L, 101L), videoIds())
        assertEquals("what wasn't saved yet went with it", "Strand", fx.clip(100).name)
    }

    @Test fun aFileThatIsNoPackageAddsNothing() {
        val had = projects().keys
        val file = File(fx.context.cacheDir, "k75-bad.klipp").apply { writeText("not a zip") }
        fx.messages.clear()
        for (path in listOf(file.path, file.path + ".missing")) {
            assertEquals(path, 0, ok("projects", "op" to "import_package", "path" to path).json.getJSONArray("added").length())
        }
        assertEquals("each is said", 2, fx.messages.size)
        assertEquals(had, projects().keys)
        val sides = fx.dir.list().orEmpty().filter { it.endsWith(".media.json") }.map { it.removeSuffix(".media.json") }.toSet()
        assertEquals("no side file left behind", had, sides)
        // a project that doesn't exist makes no package either
        val none = File(fx.context.cacheDir, "k75-none.klipp")
        assertFalse(ok("projects", "op" to "export_package", "id" to "gone", "path" to none.path, "media" to false).json.getBoolean("exists"))
    }

    @Test fun theProjectFilesAreListedAndUnknownOperationsRefused() {
        assertEquals("IllegalStateException: no activity", failure("projects", "op" to "files"))
        assertEquals("IllegalStateException: op is list, open, new, export_package, import_package or files", failure("projects", "op" to "erase"))
        assertTrue(failure("projects").startsWith("JSONException"))
        assertTrue(failure("projects", "op" to "open").startsWith("JSONException"))
        assertTrue(failure("projects", "op" to "export_package", "id" to "film").startsWith("JSONException"))
        showApp()
        File(fx.context.filesDir, "media/k75/inner").mkdirs()
        File(fx.context.filesDir, "media/k75/a.bin").writeBytes(ByteArray(3))
        File(fx.context.filesDir, "media/k75/inner/b.bin").writeBytes(ByteArray(4))
        val o = ok("projects", "op" to "files").json
        val listed = o.getJSONArray("projekt").let { a -> (0 until a.length()).map { a.getString(it) } }
        assertTrue(listed.containsAll(listOf("film.fcproj", "film.media.json")))
        assertEquals(listed.sorted(), listed)
        assertTrue(o.getJSONObject("age_s").getLong("film.fcproj") >= 0)
        val media = o.getJSONArray("media").objects().single { it.getString("dir") == "k75" }
        assertEquals("the files of its folders too", 7L, media.getLong("bytes"))
        assertEquals(2, media.getInt("files"))
        assertTrue(o.has("versions") && o.has("free"))
    }

    // ---------------------------------------------------------------- import and rendering

    @Test fun importingNothingOrAMissingFileChangesNothing() {
        val media = fx.controller.snapshot.media
        fx.messages.clear()
        assertEquals("importing 0 files", ok("import_files", "paths" to JSONArray()).text)
        fx.run { }
        assertEquals(emptyList<String>(), fx.messages.toList())
        assertEquals("importing 1 files", ok("import_files", "paths" to JSONArray(listOf(File(fx.context.cacheDir, "k75-gone.mp4").path))).text)
        fx.run { }
        assertEquals("the missing file is told", 1, fx.messages.size)
        assertEquals("IllegalStateException: no activity", failure("import_files", "paths" to JSONArray(listOf("/k75/clip.MCRAW"))))
        assertTrue(failure("import_files").startsWith("JSONException"))
        assertEquals(media, fx.controller.snapshot.media)
        assertEquals(0, fx.engine.calls("file.import").size)
    }

    @Test fun renderingIsHeldAskedForAndLetGo() {
        assertEquals("IllegalStateException: no activity", failure("render_diag", "op" to "status"))
        showApp()
        assertEquals("rendering held, renders kept", ok("render_diag", "op" to "hold").text)
        assertTrue(RenderCache.hold)
        assertTrue(ok("render_diag", "op" to "status").json.getBoolean("hold"))
        assertEquals("rendering resumed", ok("render_diag", "op" to "resume").text)
        val idle = ok("render_diag", "op" to "status").json
        assertFalse(idle.getBoolean("hold"))
        assertTrue(idle.has("proxies") && idle.has("nodeCache"))
        RenderCache.halted = true
        ok("render_diag", "op" to "all")
        assertTrue("asked for again after a stop", RenderCache.renderAll && !RenderCache.halted)
        var revision = RenderCache.revision
        assertEquals("rebuild asked", ok("render_diag", "op" to "rebuild").text)
        assertEquals(revision + 1, RenderCache.revision)
        revision = RenderCache.revision
        ok("render_diag", "op" to "live")
        assertTrue(RenderCache.hold && !RenderCache.renderAll)
        assertTrue("the player lets go of the deleted renders", RenderCache.revision > revision)
        assertTrue(failure("render_diag", "op" to "paint").startsWith("IllegalStateException: op is live, resume"))
        assertTrue(failure("render_diag").startsWith("IllegalStateException: op is live, resume"))
        assertTrue("a render needs its range", failure("render_diag", "op" to "render", "a" to 0).startsWith("JSONException"))
    }

    @Test fun copyingRendersClearsOnlyTheEarlierCopies() {
        showApp()
        val dir = File(fx.context.getExternalFilesDir(null), "diag").apply { mkdirs() }
        val (chunk, join, own) = listOf("chunk_0000.0000.mp4", "join_0000.0000.mp4", "own.mp4").map { n -> File(dir, n).apply { writeText("x") } }
        assertEquals("nothing is rendered", "", ok("render_diag", "op" to "copy").text)
        assertFalse(chunk.exists() || join.exists())
        assertTrue(own.exists())
    }

    @Test fun gradesTriedInDiagnosticsAreNotTheProjects() {
        showApp()
        val gs = GradeState()
        gs.set(100, ClipGrade(listOf(GradeNode(1, contrast = 1.3f))))
        McpBridge.gradeState = gs
        McpBridge.gradesOf = { gs.grades.toMap() }
        val had = gs.grades.toMap()
        val steps = fx.steps
        val tried = k75Json("100" to ClipGrade(listOf(GradeNode(1, sat = 0f))).toJson(), "101" to JSONObject(), "first" to JSONObject())
        val lines = ok("render_diag", "op" to "chunks", "grades" to tried).text.lines().filter { it.isNotEmpty() }
        val chunk = Regex("""\d+\.\d{4}–\d+\.\d{4} ready=false heavy=(true|false) \S+""")
        assertEquals("nothing is rendered", emptyList<String>(), lines.filterNot { chunk.matches(it) })
        assertEquals(had, gs.grades.toMap())
        assertEquals("nothing was added to undo", steps, fx.steps)
    }

    private fun analysis(vararg args: Pair<String, Any?>): JSONArray =
        K75BridgeCalls.function("analysis", JSONObject::class.java)
            .invoke(McpBridge, k75Json(*args)) as JSONArray

    private fun withGrades(block: (GradeState) -> Unit) {
        showApp()
        val old = McpBridge.gradeState
        val gs = GradeState()
        gs.history = { label, _, _ -> analysisSteps.add(label) }
        McpBridge.gradeState = gs
        try { block(gs) } finally { McpBridge.gradeState = old }
    }

    private fun addClip(id: Long, kind: ClipKind) {
        fx.state.applyEngine(fx.state.clips + Clip(id, "T", kind, 0, 0f, 2f, 0f, 2f, 0), false, false)
    }

    private val analysisSteps = mutableListOf<String>()

    private fun snapshot(gs: GradeState) =
        listOf(gs.revision, gs.grades.toMap(), gs.pins.toMap(), analysisSteps.toList())

    private fun rejects(gs: GradeState, message: String, vararg args: Pair<String, Any?>) {
        val before = snapshot(gs)
        val thrown = runCatching { analysis(*args) }.exceptionOrNull()
        val messages = generateSequence(thrown) { it.cause }.mapNotNull { it.message }.toList()
        assertTrue(messages.toString(), messages.any { message in it })
        assertEquals(before, snapshot(gs))
    }

    private fun source(
        gs: GradeState,
        uri: android.net.Uri? = android.net.Uri.parse("file:///unused"),
        start: Float = 0f,
        end: Float = 2f,
        hold: Double? = null,
    ) {
        gs.clipInfo = { id -> ColorClip(id, "V", start, end, uri, 0.0, 0, hold = hold) }
    }

    @Test fun windowRejectsMissingFile() = withGrades { gs ->
        source(gs, uri = null)
        rejects(gs, "no file", "op" to "window", "clip" to 100L)
    }

    @Test fun maskRejectsMissingFile() = withGrades { gs ->
        source(gs, uri = null)
        rejects(gs, "no file", "op" to "mask", "clip" to 100L)
    }

    @Test fun pinRejectsMissingFile() = withGrades { gs ->
        addClip(998L, ClipKind.TITLE)
        source(gs, uri = null)
        rejects(gs, "no file", "op" to "pin", "title" to 998L, "clip" to 100L)
    }

    @Test fun maskRejectsFreezeFrame() = withGrades { gs ->
        source(gs, hold = 0.5)
        rejects(gs, "freeze frame", "op" to "mask", "clip" to 100L)
    }

    @Test fun pinRejectsFreezeFrame() = withGrades { gs ->
        addClip(998L, ClipKind.TITLE)
        source(gs, hold = 0.5)
        rejects(gs, "freeze frame", "op" to "pin", "title" to 998L, "clip" to 100L)
    }

    @Test fun pinRejectsSeparateTimes() = withGrades { gs ->
        addClip(998L, ClipKind.TITLE)
        source(gs, start = 3f, end = 4f)
        rejects(gs, "no overlap", "op" to "pin", "title" to 998L, "clip" to 100L)
    }

    @Test fun pinRejectsTouchingTimes() = withGrades { gs ->
        addClip(998L, ClipKind.TITLE)
        source(gs, start = 2f, end = 3f)
        rejects(gs, "no overlap", "op" to "pin", "title" to 998L, "clip" to 100L)
    }

    @Test fun windowWithInvalidClipWritesNothing() = withGrades { gs ->
        rejects(gs, "isn't a video clip", "op" to "window", "clip" to 12345L)
    }

    @Test fun maskWithInvalidClipWritesNothing() = withGrades { gs ->
        rejects(gs, "isn't a video clip", "op" to "mask", "clip" to 12345L)
    }

    @Test fun pinWithInvalidClipWritesNothing() = withGrades { gs ->
        addClip(998L, ClipKind.TITLE)
        rejects(gs, "isn't a video clip", "op" to "pin", "title" to 998L, "clip" to 12345L)
    }

    // The title is validated before its source clip.
    @Test fun pinRejectsVideoAsTitle() = withGrades { gs ->
        addClip(997L, ClipKind.VIDEO)
        rejects(gs, "no title 997", "op" to "pin", "title" to 997L, "clip" to 12345L)
    }

    @Test fun createdTitleIsOnTheTimelineAndCanBeUndone() = withGrades {
        val reply = bridge.onWorker({ fx.run {} }) {
            analysis("op" to "title", "text" to "Sign", "at" to 0.4, "seconds" to 1.0)
        }
        val id = JSONObject(reply.getJSONObject(0).getString("text")).getLong("title")
        assertEquals(0.4, fx.clip(id).start, 1e-6)
        assertEquals(1.0, fx.clip(id).duration, 1e-6)
        assertEquals("Sign", fx.state.clips.single { it.id == id }.name)
        fx.run { undo() }
        assertFalse(fx.has(id))
    }

    @Test fun statusReportsUntrackedPin() = withGrades { gs ->
        gs.setPin(998L, se.gendut.klipp.engine.CornerPin(
            floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.7f, 0.7f, 0.3f, 0.7f)))
        val before = snapshot(gs)
        val status = JSONObject(analysis("op" to "status").getJSONObject(0).getString("text"))
        assertFalse(status.getJSONObject("pins").getBoolean("998"))
        assertEquals(before, snapshot(gs))
    }

    // Leave the persisted compute mode untouched.
    @Test fun computeSetsAndClearsTestHooks() = withGrades { _ ->
        val compute = se.gendut.klipp.engine.FaceCompute
        val tracker = se.gendut.klipp.engine.WindowTracker
        val oldFault = compute.fault
        val oldTrace = compute.trace
        val oldDump = compute.dump
        val oldFaces = tracker.faces
        try {
            analysis("op" to "compute", "trace" to true, "dump" to "1, 3,x",
                "fault" to "run:2", "faces" to true)
            assertTrue(compute.trace)
            assertEquals(setOf(1, 3), compute.dump)
            assertEquals("run:2", compute.fault)
            assertTrue(tracker.faces)

            analysis("op" to "compute", "trace" to false, "dump" to "none",
                "fault" to "none", "faces" to false)
            assertFalse(compute.trace)
            assertTrue(compute.dump.isEmpty())
            assertNull(compute.fault)
            assertFalse(tracker.faces)
        } finally {
            compute.fault = oldFault
            compute.trace = oldTrace
            compute.dump = oldDump
            tracker.faces = oldFaces
        }
    }

    @Test fun aMissingWindowNodeCannotChangeTheGradeOrReportSuccess() = withGrades { gs ->
        gs.clipInfo = { id -> ColorClip(id, "V", 0f, 1f, android.net.Uri.parse("file:///unused"), 0.0, 0) }
        rejects(gs, "no node 42", "op" to "window", "clip" to 100L, "node" to 42)
    }

    private fun film(vararg args: Pair<String, Any?>): JSONArray = try {
        K75BridgeCalls.function("filmTest", JSONObject::class.java).invoke(McpBridge, k75Json(*args)) as JSONArray
    } catch (e: java.lang.reflect.InvocationTargetException) {
        throw e.targetException
    }

    private fun filmText(vararg args: Pair<String, Any?>) = film(*args).getJSONObject(0).getString("text")
    private fun filmJson(vararg args: Pair<String, Any?>) = JSONObject(filmText(*args))

    private fun withPreview(block: () -> Unit) {
        val old = VideoPipeline.previewShort
        try { block() } finally { VideoPipeline.previewShortForSession(old) }
    }

    private fun withProxies(block: () -> Unit) {
        val old = se.gendut.klipp.engine.Proxies.enabled
        try { block() } finally { se.gendut.klipp.engine.Proxies.switchForSession(old) }
    }

    private fun withUnscaled(block: () -> Unit) {
        val old = CompositionBuilder.testUnscaledFilm
        try { block() } finally {
            CompositionBuilder.testUnscaledFilm = old
            se.gendut.klipp.engine.SourceSizes.touchForTest()
        }
    }

    @Test fun previewValidSizesAreApplied() = withPreview {
        for (size in listOf(720, 1080, 1440, 0)) {
            assertEquals("preview short side (this session): $size", filmText("op" to "preview", "short" to size))
            assertEquals(size, VideoPipeline.previewShort)
        }
    }

    @Test fun previewInvalidSizeFallsBackTo1080() = withPreview {
        filmText("op" to "preview", "short" to 720)
        assertEquals("preview short side (this session): 1080", filmText("op" to "preview", "short" to 999))
        assertEquals(1080, VideoPipeline.previewShort)
    }

    @Test fun previewMissingSizeFallsBackTo1080() = withPreview {
        filmText("op" to "preview", "short" to 720)
        assertEquals("preview short side (this session): 1080", filmText("op" to "preview"))
        assertEquals(1080, VideoPipeline.previewShort)
    }

    @Test fun proxiesSwitchOffAndOnBumpsRevision() = withProxies {
        val proxies = se.gendut.klipp.engine.Proxies
        val before = proxies.revision
        assertEquals("proxies (this session): false", filmText("op" to "proxies", "on" to false))
        assertFalse(proxies.enabled)
        assertTrue(proxies.revision > before)
        val mid = proxies.revision
        assertEquals("proxies (this session): true", filmText("op" to "proxies", "on" to true))
        assertTrue(proxies.enabled)
        assertTrue(proxies.revision > mid)
    }

    @Test fun proxiesDefaultIsOnAndRevisionIncreases() = withProxies {
        val proxies = se.gendut.klipp.engine.Proxies
        proxies.switchForSession(false)
        val before = proxies.revision
        assertEquals("proxies (this session): true", filmText("op" to "proxies"))
        assertTrue(proxies.enabled)
        assertTrue(proxies.revision > before)
    }

    @Test fun unscaledOnBumpsSourceSizesRevision() = withUnscaled {
        val before = se.gendut.klipp.engine.SourceSizes.revision
        assertEquals("film unscaled: true", filmText("op" to "unscaled", "on" to true))
        assertTrue(CompositionBuilder.testUnscaledFilm)
        assertTrue(se.gendut.klipp.engine.SourceSizes.revision > before)
    }

    @Test fun unscaledDefaultIsOffAndRevisionIncreases() = withUnscaled {
        CompositionBuilder.testUnscaledFilm = true
        val before = se.gendut.klipp.engine.SourceSizes.revision
        assertEquals("film unscaled: false", filmText("op" to "unscaled"))
        assertFalse(CompositionBuilder.testUnscaledFilm)
        assertTrue(se.gendut.klipp.engine.SourceSizes.revision > before)
    }

    @Test fun lateNegativeDelayIsRejectedBeforeInvalidation() {
        val revision = se.gendut.klipp.engine.SourceSizes.revision
        val clip = videoIds().first()
        assertThrows(IllegalArgumentException::class.java) {
            filmText("op" to "late", "clip" to clip, "delay_ms" to -1L)
        }
        assertEquals(revision, se.gendut.klipp.engine.SourceSizes.revision)
    }

    @Test fun lateMissingClipIsRejectedBeforeInvalidation() {
        val revision = se.gendut.klipp.engine.SourceSizes.revision
        assertThrows(IllegalStateException::class.java) {
            filmText("op" to "late", "clip" to Long.MAX_VALUE, "delay_ms" to 10L)
        }
        assertEquals(revision, se.gendut.klipp.engine.SourceSizes.revision)
    }

    private fun withTrace(vararg lines: String, block: () -> Unit) {
        film("op" to "tau_start")
        try {
            lines.forEach(se.gendut.klipp.engine.TauTrace::log)
            block()
        } finally {
            se.gendut.klipp.engine.TauTrace.start() // release the test log
            film("op" to "tau_stop")
        }
    }

    @Test fun tauReadHugeMaxFromOffsetDoesNotOverflow() = withTrace("a", "b", "c") {
        val r = filmJson("op" to "tau_read", "from" to 1, "max" to Int.MAX_VALUE)
        val lines = r.getJSONArray("lines")
        assertEquals("b", lines.getString(0))
        assertEquals("c", lines.getString(1))
        assertEquals(2, lines.length())
        assertEquals(3, r.getInt("next"))
    }

    @Test fun tauReadNegativeMaxReadsNothing() = withTrace("a", "b") {
        for (max in listOf(-1, Int.MIN_VALUE)) {
            val r = filmJson("op" to "tau_read", "from" to 1, "max" to max)
            assertEquals(0, r.getJSONArray("lines").length())
            assertEquals(1, r.getInt("next"))
        }
    }

    @Test fun tauReadNegativeFromAfterDroppedLinesStartsAtOldestKept() = withTrace() {
        repeat(400_001) { se.gendut.klipp.engine.TauTrace.log(if (it == 40_000) "first kept" else "x") }
        val r = filmJson("op" to "tau_read", "from" to Int.MIN_VALUE, "max" to 1)
        assertEquals("first kept", r.getJSONArray("lines").getString(0))
        assertEquals(40_001, r.getInt("next"))
    }

    // Missing clip: no background thread even on the old path.
    @Test fun lateRejectsNegativeDelayBeforeLookingForClip() {
        val e = org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            film("op" to "late", "clip" to -1L, "delay_ms" to -1L)
        }
        assertTrue(e.message.orEmpty(), e.message.orEmpty().contains("delay_ms"))
    }

    @Test fun tauReadPastEndStaysEmpty() = withTrace("a") {
        for (max in listOf(-1, 10, Int.MAX_VALUE)) {
            val r = filmJson("op" to "tau_read", "from" to 100, "max" to max)
            assertEquals(0, r.getJSONArray("lines").length())
            assertEquals(100, r.getInt("next"))
        }
    }

    @Test fun holdsWithoutClipReportsState() {
        showApp()
        val r = filmJson("op" to "holds")
        assertTrue(r.has("gate"))
        assertTrue(r.has("now_ms"))
        assertTrue(r.has("temp_files"))
    }

    @Test fun lookReportsPathAndSpans() {
        val r = filmJson("op" to "look")
        assertEquals(35, r.getInt("sdk"))
        assertEquals("none", r.getString("upperLayersLook"))
        assertTrue(r.has("path"))
        r.getJSONArray("stacked")
        r.getJSONArray("waiting")
    }

    private fun mapped(block: () -> Unit) {
        try {
            assertTrue(filmJson("op" to "timemap", "on" to true).getBoolean("enabled"))
            block()
        } finally {
            TimeMap.off()
        }
    }

    private fun runMap(label: String) = checkNotNull(TimeMap.run(label, false, TimeMap.Decision(true, "test")))

    @Test fun anExportMissOnlyAffectsTheRequestedFrameAndLabel() = mapped {
        val hook = k75Json("kind" to "miss", "label" to "export", "frame" to 2)
        val armed = filmJson("op" to "timemap", "inject" to hook)
        assertFalse(armed.isNull("inject_pending"))
        val other = runMap("render")
        repeat(2) { other.exportFrame() }
        val export = runMap("export")
        export.exportFrame()
        assertTrue(export.active)
        export.exportFrame()
        assertTrue(TimeMap.isInvalidAttempt(export.publishable()))
        assertTrue(other.active)
        val result = filmJson("op" to "timemap")
        assertTrue(result.isNull("inject_pending"))
        val runs = result.getJSONArray("runs")
        assertEquals("valid", runs.getJSONObject(0).getString("state"))
        assertEquals("invalid", runs.getJSONObject(1).getString("state"))
        assertTrue(runs.getJSONObject(1).getString("invalid").contains("frame 2"))
    }

    @Test fun conflictOnCurrentRenderCountsFromTheNextFrame() = mapped {
        val run = runMap("render")
        repeat(3) { run.exportFrame() }
        val hook = k75Json("kind" to "conflict", "label" to "render", "current" to true)
        filmJson("op" to "timemap", "inject" to hook)
        assertTrue(run.active)
        run.exportFrame()
        assertTrue(run.invalid.orEmpty().contains("two offsets"))
        assertTrue(run.invalid.orEmpty().contains("frame 4"))
        assertTrue(TimeMap.isInvalidAttempt(run.publishable()))
    }

    @Test fun aLateFailureStopsPublicationAfterTheLastFrame() = mapped {
        filmJson("op" to "timemap", "inject" to k75Json("kind" to "late", "label" to "export"))
        val run = runMap("export")
        repeat(4) { run.exportFrame() }
        assertTrue(run.active)
        assertTrue(TimeMap.isInvalidAttempt(run.publishable()))
        assertFalse(run.active)
        assertFalse(filmJson("op" to "timemap").isNull("baseline_after"))
    }

    @Test fun invalidatingOnlyTheLatestRunThenSwitchingOffClearsPendingHooks() = mapped {
        val old = runMap("render")
        val latest = runMap("render")
        filmJson("op" to "timemap", "invalidate" to "render")
        assertTrue(old.active)
        assertTrue(TimeMap.isInvalidAttempt(latest.publishable()))
        filmJson("op" to "timemap", "inject" to k75Json("kind" to "miss", "label" to "export"))
        val cleared = filmJson("op" to "timemap", "on" to false)
        assertFalse(cleared.getBoolean("enabled"))
        assertEquals(0, cleared.getJSONArray("runs").length())
        assertTrue(cleared.isNull("inject_pending"))
        assertTrue(cleared.isNull("baseline_after"))
    }

    @Test fun holdProbeRejectsANonEmptyFileWithTheWrongFormat() {
        holdProbeOpen()
        val full = holdProbeFiles().second
        holdProbeOwned += full
        full.writeText("a corrupt frame")
        holdProbeError("not a 16-bit freeze frame: ${full.name}", 100L)
    }

    @Test fun aHeaderAloneCannotProvideBrightnessExtremes() {
        holdProbeOpen()
        val full = holdProbeFiles().second
        holdProbeStore(full, 0.75f, HoldImage.FROM_CHAIN)
        val data = full.readBytes()
        val head = (33..data.size).first { HoldImage.info(data, it) != null }
        full.writeBytes(data.copyOf(head))
        val r = holdProbeRead()
        assertEquals(8, r.getInt("width"))
        assertEquals(4, r.getInt("height"))
        assertTrue(r.has("lo") && r.isNull("lo"))
        assertTrue(r.has("hi") && r.isNull("hi"))
    }

    private fun mixMeasurement(): JSONObject {
        showApp()
        val dir = File(fx.context.cacheDir, "continuous")
        val before = dir.list().orEmpty().toSet()
        try {
            return bridge.onWorker({ fx.run {} }) {
                val method = K75BridgeCalls.function("continuousAudio", JSONObject::class.java)
                val response = method.invoke(McpBridge, k75Json("op" to "render")) as JSONArray
                JSONObject(response.getJSONObject(0).getString("text"))
            }.also { assertTrue(it.getLong("ms") >= 0L) }
        } finally {
            assertEquals("no leftover mix or part", before, dir.list().orEmpty().toSet())
        }
    }

    private fun noMix() {
        val result = mixMeasurement()
        assertEquals(0L, result.getLong("bytes"))
        assertEquals(0L, result.getLong("frames"))
    }

    @Test fun emptyProjectDiagnosticsNeverReturnThePreviousFilmsClips() = withCaptionProbe {
        val old = videoIds().first()
        assertTrue(fx.seq.captions.isNotEmpty())
        fx.run { newProject("Empty") }
        assertNull(fx.controller.snapshot.sequence)
        for (op in listOf("late", "holds")) {
            val error = assertThrows(IllegalStateException::class.java) {
                filmText("op" to op, "clip" to old, "delay_ms" to 0)
            }
            assertEquals(op, "no such clip", error.message)
        }
        val report = runCaptionProbe()
        assertEquals(Str.t(R.string.transcribe_no_sequence), report.getString("message"))
        assertEquals(0, report.getJSONArray("captions").length())
        assertTrue(fx.engine.calls("captions.import").isEmpty())
    }

    @Test fun appEditReportsPinnedIdsInOrderAndIgnoresTrimOfAMissingClip() {
        val before = fx.seq
        val steps = fx.steps
        val ids = videoIds().sorted()
        assertEquals(listOf(100L, 101L), ids)
        fx.state.magSide = MagSide(disconnected = ids.reversed().toSet())
        assertEquals("pinned [100, 101]; magnetic ${fx.state.magnetic}", edit("op" to "pinned"))
        edit("op" to "simple_trim", "clip" to Long.MAX_VALUE, "edge" to "in", "delta" to 0.5)
        assertEquals(before, fx.seq)
        assertEquals(steps, fx.steps)
        assertEquals(ids.toSet(), fx.state.magSide.disconnected)
    }

    @Test fun emptyProjectDoesNotProduceAMix() {
        fx.run { newProject("Empty") }
        noMix()
    }

    @Test fun silentTimelineDoesNotProduceAMix() {
        fx.write("silent") { it.getJSONObject("sequence").put("audio", JSONArray()) }
        fx.run { openProject("silent") }
        assertTrue(fx.seq.audio.all { it.clips.isEmpty() })
        assertTrue(fx.seq.duration > 0)
        noMix()
    }

    private fun withSound(block: () -> Unit) {
        desk = K75ControllerDesk(fx)
        val uri = android.net.Uri.fromFile(se.gendut.klipp.engine.speechCoverageWav(
            File(fx.context.filesDir, "mix.wav"), 48000, 48000 * 6, 2
        ) { _, channel -> if (channel == 0) 0.25f else -0.5f })
        val links = JSONArray().put(k75Json("item" to 1, "uri" to uri.toString())).put(k75Json("item" to 2, "uri" to uri.toString()))
        fx.write("sound", media = links)
        fx.run { openProject("sound") }
        val saved = AudioStreams.timingForTest
        val native = se.gendut.klipp.engine.SpeechCoverageNative
        val decoder = native.decoder
        val count = native.decoders.get()
        try {
            AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR }
            block()
        } finally {
            AudioStreams.timingForTest = saved
            native.decoder = decoder
            native.decoders.set(count)
        }
    }

    @Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, se.gendut.klipp.engine.SpeechCoverageDecoders::class])
    @Test fun measuredMixCountsStereoSampleFramesAndDiscardsTheWav() {
        withSound {
            // PCM passthrough verifies the mix contract independently of device codecs.
            se.gendut.klipp.engine.SpeechCoverageNative.decoder = {
                se.gendut.klipp.engine.SpeechCoverageDecoder(android.media.MediaFormat.createAudioFormat("audio/raw", 48000, 2))
            }
            val result = mixMeasurement()
            val frames = Math.round(fx.seq.duration * fx.seq.sampleRate)
            assertTrue(frames > 0)
            assertEquals(frames, result.getLong("frames"))
            assertEquals(44L + frames * 8, result.getLong("bytes"))
        }
    }

    @Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, se.gendut.klipp.engine.SpeechCoverageDecoders::class])
    @Test fun measuredMixPropagatesDecoderFailureAndLeavesNoTemporaryFile() {
        withSound {
            val failure = IllegalStateException("controlled decoder failure")
            se.gendut.klipp.engine.SpeechCoverageNative.decoder = { throw failure }
            val thrown = org.junit.Assert.assertThrows(Exception::class.java) { mixMeasurement() }
            assertTrue(thrown.toString(), generateSequence<Throwable>(thrown) { it.cause }.any { it === failure })
        }
    }

    @Test fun timemapRejectsUnknownInjectKind() {
        org.junit.Assert.assertThrows(IllegalArgumentException::class.java) {
            film("op" to "timemap", "inject" to JSONObject().put("kind", "bogus"))
        }
    }

    @Test fun timemapInvalidateWithoutRunFails() {
        val e = org.junit.Assert.assertThrows(IllegalStateException::class.java) {
            film("op" to "timemap", "invalidate" to "no-such-run")
        }
        assertEquals("no run of no-such-run", e.message)
    }

    @Test fun timemapStatusOnlyReads() {
        val before = filmText("op" to "timemap")
        assertEquals(before, filmText("op" to "timemap"))
    }

    private fun edit(vararg args: Pair<String, Any?>): String {
        val a = k75Json(*args)
        val reply = bridge.onWorker({ fx.run { } }) {
            (K75BridgeCalls.function("appEdit", JSONObject::class.java).invoke(McpBridge, a) as JSONArray).getJSONObject(0).getString("text")
        }
        fx.run { }
        return reply
    }

    @Test fun appEditIsRegisteredAndReportsErrors() {
        if (BuildConfig.TEST_HOOKS) {
            assertTrue(ok("app_edit", "op" to "pinned").text.contains("pinned ["))
        } else {
            failure("app_edit", "op" to "pinned")
        }
        val e = org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
            edit("op" to "nonsense")
        }
        val cause = (e.cause as java.lang.reflect.InvocationTargetException).targetException
        assertEquals("no such op", cause.message)
    }

    @Test fun appEditSpeedAndBothHistories() {
        val id = videoIds().first()
        val speed = fx.clip(id).speed
        val length = fx.clip(id).duration

        edit("op" to "speed", "clip" to id, "percent" to speed * 200)
        assertEquals(speed * 2, fx.clip(id).speed, 1e-6)
        assertEquals(length / 2, fx.clip(id).duration, 1e-3)

        edit("op" to "undo")
        assertEquals(speed, fx.clip(id).speed, 1e-6)
        edit("op" to "redo")
        assertEquals(speed * 2, fx.clip(id).speed, 1e-6)
        edit("op" to "app_undo")
        assertEquals(speed, fx.clip(id).speed, 1e-6)
        edit("op" to "app_redo")
        assertEquals(speed * 2, fx.clip(id).speed, 1e-6)
    }

    @Test fun appEditTrimsBothEdgesAndMagnetically() {
        val id = videoIds().first()
        assertTrue(edit("op" to "magnetic", "on" to false).contains("magnetic false"))
        val length = fx.clip(id).duration
        val sourceIn = fx.clip(id).sourceIn

        edit("op" to "trim", "clip" to id, "edge" to "in", "delta" to 0.2)
        assertEquals(length - 0.2, fx.clip(id).duration, 1e-3)
        assertTrue(fx.clip(id).sourceIn > sourceIn)

        edit("op" to "trim", "clip" to id, "edge" to "out", "delta" to -0.2)
        assertEquals(length - 0.4, fx.clip(id).duration, 1e-3)

        assertTrue(edit("op" to "magnetic", "on" to true).contains("magnetic true"))
        edit("op" to "trim", "clip" to id, "edge" to "out", "delta" to -0.2)
        assertEquals(length - 0.6, fx.clip(id).duration, 1e-3)
    }

    @Test fun appEditCopiesPastesFadesAndMovesAGroup() {
        val id = videoIds().first()
        edit("op" to "magnetic", "on" to false)
        val before = videoIds().toSet()
        val end = fx.seq.video.flatMap { it.clips }.maxOf { it.start + it.duration }

        edit("op" to "copy", "clips" to JSONArray(listOf(id)))
        edit("op" to "paste", "at" to end + 1)
        val pasted = (videoIds().toSet() - before).single()
        assertEquals(end + 1, fx.clip(pasted).start, 1e-3)

        val transitions = fx.state.transitions.size
        edit("op" to "fade", "clip" to pasted, "edge" to "in", "seconds" to 0.4)
        assertEquals(transitions + 1, fx.state.transitions.size)

        val start = fx.clip(pasted).start
        edit("op" to "group", "clips" to JSONArray(listOf(pasted)), "delta" to 3)
        assertEquals(start + 3, fx.clip(pasted).start, 1e-3)
    }

    @Test fun appEditShownPlanAndSimpleTrim() {
        val id = videoIds().first()
        assertTrue(edit("op" to "shown_plan").contains("none"))
        edit("op" to "simple", "on" to true)
        val length = fx.clip(id).duration
        edit("op" to "simple_trim", "clip" to id, "edge" to "out", "delta" to -0.2)
        assertEquals(length - 0.2, fx.clip(id).duration, 1e-3)
    }

    private fun appEditVideo() = fx.seq.video.flatMap { it.clips }.sortedBy { it.start }

    private fun appEditCause(vararg args: Pair<String, Any?>): Throwable {
        val e = org.junit.Assert.assertThrows(java.util.concurrent.ExecutionException::class.java) {
            edit(*args)
        }
        return (e.cause as java.lang.reflect.InvocationTargetException).targetException
    }

    @Test fun appEditDeletesEmptyUpperTrack() {
        val tracks = fx.seq.video.size
        val clips = appEditVideo().map { it.id }
        edit("op" to "delete_track", "row" to 0)
        assertEquals(tracks - 1, fx.seq.video.size)
        assertEquals(clips, appEditVideo().map { it.id })
    }

    @Test fun appEditProtectsOccupiedTrack() {
        val tracks = fx.seq.video.size
        edit("op" to "delete_track", "row" to 1)
        assertEquals(tracks, fx.seq.video.size)
        assertEquals(listOf(100L, 101L), videoIds())
    }

    @Test fun appEditRampsAndRejectsUnknownRamp() {
        val before = fx.state.clips.toList()
        val bad = appEditCause("op" to "ramp", "clip" to 100, "name" to "nonsense")
        assertTrue(bad is IllegalArgumentException)
        assertEquals(before, fx.state.clips.toList())

        val ramp = se.gendut.klipp.engine.SpeedRamp.entries.first()
        edit("op" to "ramp", "clip" to 100, "name" to ramp.name)
        val next = fx.clip(101).start
        val made = appEditVideo().filter { it.id != 101L }
        assertEquals(
            se.gendut.klipp.engine.SpeedRamp.plan(ramp, 0.0, 2.0, 1.0).speeds,
            made.map { Math.round(it.speed * 100).toInt() },
        )
        assertEquals(2.0, made.sumOf { it.duration * it.speed }, 1e-3)
        assertEquals(next, made.last().let { it.start + it.duration }, 1e-3)
    }

    @Test fun appEditChangesTransitionType() {
        fx.run { addCutTransition(101, "cross_dissolve", 0.8f) }
        val old = fx.state.transitions.single()

        edit("op" to "transition_type", "transition" to old.id, "effect" to "push", "reverse" to true)

        val new = fx.state.transitions.single()
        assertEquals(old.from, new.from)
        assertEquals(old.to, new.to)
        assertEquals(old.cut, new.cut, 0f)
        assertEquals("push", new.effect)
        assertTrue(new.reverse)
        assertEquals(old.start, new.start, 0f)
        assertEquals(old.end, new.end, 0f)
    }

    @Test fun appEditExposureNeedsLookAndKeepsItsValue() {
        val before = McpBridge.timelineLook
        try {
            McpBridge.timelineLook = null
            assertTrue(edit("op" to "look_exposure", "value" to 0.5).startsWith("done;"))
            val look = ColorGrade()
            McpBridge.timelineLook = look
            assertTrue(edit("op" to "look_exposure", "value" to 0.5).startsWith("exposure 0.5;"))
            assertEquals(0.5f, look.exposure.value, 0f)
            assertTrue(edit("op" to "look_exposure").startsWith("exposure 0.5;"))
        } finally {
            McpBridge.timelineLook = before
        }
    }

    @Test fun appEditDuckAndUnduckOnEmptyTrack() {
        val before = fx.state.clips.toList()
        assertTrue(edit("op" to "duck", "track" to 1).startsWith("failed:"))
        val reply = edit("op" to "unduck", "track" to 1)
        assertTrue(reply, reply.startsWith("clips 0;"))
        assertEquals(before, fx.state.clips.toList())
    }

    @Test fun appEditGroupWithoutListsMovesNothing() {
        val before = fx.state.clips.toList()
        edit("op" to "group", "delta" to 3)
        assertEquals(before, fx.state.clips.toList())
    }

    private fun probeControl(name: String, vararg args: Pair<String, Any?>): String {
        val reply = K75BridgeCalls.function(name, JSONObject::class.java)
            .invoke(McpBridge, k75Json(*args)) as JSONArray
        return reply.getJSONObject(0).get("text") as String
    }

    private fun probeControlFailure(name: String, vararg args: Pair<String, Any?>): String =
        assertThrows(InvocationTargetException::class.java) { probeControl(name, *args) }
            .targetException.message.orEmpty()

    private fun probeControlKeepingFloat(block: (Boolean) -> Unit) {
        showApp()
        val ctx = McpBridge.activity!!
        val before = VideoPipeline.highPrecision
        try {
            block(before)
        } finally {
            VideoPipeline.setHighPrecision(ctx, before)
        }
    }

    @Test fun probeControlCaptionStatusAndRefusedRun() {
        showApp()
        val status = JSONObject(probeControl("autoCaptions", "op" to "status"))
        for (key in listOf("language", "tier", "model", "ready")) assertTrue(key, status.has(key))
        // Guard: never start a real job if a model happens to be there
        assertFalse(status.getBoolean("ready"))

        val message = probeControlFailure("autoCaptions", "op" to "run", "track" to 0)
        assertTrue(message, message.contains("isn't on the phone"))
        assertEquals("op: status, run", probeControlFailure("autoCaptions", "op" to "wrong"))
    }

    @Test fun encoderProbeCannotStartFromTheUiEvenWithAnOperatingRate() {
        showApp()
        val refusal = if (BuildConfig.TEST_HOOKS) "not on the main thread" else "test builds only"
        assertEquals(refusal, probeControlFailure("encoderProbe", "op" to "run"))
        assertEquals(refusal, probeControlFailure("encoderProbe", "op" to "run", "operating_rate" to 30))
        assertTrue(JSONObject(probeControl("encoderProbe", "op" to "status")).isNull("running"))
    }

    @Test fun lateProbeCannotForgetTheSizeOfUnlinkedMedia() {
        holdProbeOpen(linked = false)
        val before = SourceSizes.revision
        val error = assertThrows(IllegalStateException::class.java) {
            filmText("op" to "late", "clip" to 100L, "delay_ms" to 0)
        }
        assertEquals("no file", error.message)
        assertEquals(before, SourceSizes.revision)
    }

    @Test fun lateProbeReplacesAStaleSizeWithTheLinkedClipsShortSide() {
        holdProbeOpen()
        val media = fx.controller.snapshot.media.single { it.id == fx.clip(100L).item }
        val uri = checkNotNull(fx.controller.uriOf(media.id))
        val expected = minOf(media.width, media.height)
        assertTrue(expected > 1)
        SourceSizes.forgetForTest(uri)
        SourceSizes.probed(uri, 1, 1)
        assertEquals(1, SourceSizes.short(uri))
        try {
            assertEquals("size of ${uri.lastPathSegment} forgotten; back in 0 ms",
                filmText("op" to "late", "clip" to 100L, "delay_ms" to 0))
            speechCoverageUntil("the clip size to return") { SourceSizes.short(uri) == expected }
        } finally {
            SourceSizes.forgetForTest(uri)
        }
    }

    private fun withCaptionProbe(afterStop: () -> Unit = {}, block: () -> Unit) {
        showApp()
        val ctx = fx.context
        val before = AutoCaptionChoice.load(ctx)
        val choice = AutoCaptionChoice("sv", wantsCondensed = false, verbatimTier = 0)
        val model = choice.model
        val file = SpeechModels.file(ctx, model)
        check(!file.exists() && !AutoCaptions.running)
        val align = WordAligner.enabled(ctx)
        val message = AutoCaptions.message
        try {
            choice.save(ctx)
            WordAligner.setEnabled(ctx, false)
            speechCoverageSparse(file, model.pack?.installedBytes ?: model.bytes)
            val status = JSONObject(probeControl("autoCaptions", "op" to "status"))
            assertTrue(status.getBoolean("ready"))
            assertEquals(model.name, status.getString("model"))
            block()
        } finally {
            try {
                AutoCaptions.cancel()
                speechCoverageUntil("end of caption probe") { !AutoCaptions.running }
                AutoCaptions.leave()
            } finally {
                AutoCaptions.message = message
                before.save(ctx)
                WordAligner.setEnabled(ctx, align)
                file.delete()
                afterStop()
            }
        }
    }

    private fun runCaptionProbe() = bridge.onWorker({ fx.run {} }) {
        JSONObject(probeControl("autoCaptions", "op" to "run", "track" to 0))
    }

    @Test fun captionProbeWithoutAudioReportsTheReasonAndKeepsExistingLines() = withCaptionProbe {
        fx.write("silent") { it.getJSONObject("sequence").put("audio", JSONArray()) }
        fx.run { openProject("silent") }
        val original = fx.seq.captions
        assertTrue(original.isNotEmpty())
        val result = runCaptionProbe()
        assertEquals(Str.t(R.string.transcribe_no_audio, 1), result.getString("message"))
        val lines = result.getJSONArray("captions").objects()
        assertEquals(original.size, lines.size)
        original.zip(lines).forEach { (line, json) ->
            assertEquals(line.track, json.getLong("track"))
            assertEquals(line.text, json.getString("text"))
            assertEquals(line.start, json.getDouble("start"), 1e-6)
            assertEquals(line.start + line.duration, json.getDouble("end"), 1e-6)
        }
        assertEquals(original, fx.seq.captions)
        assertTrue(fx.engine.calls("captions.import").isEmpty())
    }

    @Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, SpeechCoverageWhisper::class,
        se.gendut.klipp.engine.SpeechCoverageDecoders::class])
    @Test fun captionProbeImportsSpeechWithoutUpdatingTheEditingTranscript() = withCaptionProbe(afterStop = {
        speechCoverageForgetAudio()
        se.gendut.klipp.engine.SpeechCoverageNative.reset()
    }) {
        val native = se.gendut.klipp.engine.SpeechCoverageNative
        native.reset()
        // Both source clips start at 1 s. The first word must not survive the trim.
        native.transcribe = {
            speechCoverageJson(Triple(300, 600, " Före."), Triple(1300, 1600, " Hej"), Triple(1700, 1900, " Sverige."))
        }
        AudioStreams.probeForTest = { listOf(1) }
        speechCoverageTiming(AudioTiming.Verdict.REGULAR)
        var srt = ""
        withSound {
            desk.answer("captions.import") { p, content ->
                srt = File(p.getString("path")).readText()
                val q = content.getJSONObject("sequence")
                q.getJSONArray("captionTracks").put(k75Json("id" to 900, "name" to p.getString("name"), "enabled" to true))
                JSONObject().put("track", 900).put("captions", 1)
            }
            val report = runCaptionProbe()
            assertTrue(report.toString(), native.asked.isNotEmpty())
            assertEquals(report.toString(), 1, fx.engine.calls("captions.import").size)
            assertFalse(srt, srt.contains("Före"))
            assertTrue(srt, srt.contains("Hej Sverige"))
            val starts = srt.lineSequence().filter { " --> " in it }.map { it.substringBefore(" --> ") }.toList()
            assertEquals(srt, 2, starts.size)
            assertTrue(srt, starts[0].startsWith("00:00:00,") && starts[1].startsWith("00:00:02,"))
            assertTrue(fx.engine.calls("transcript.set").isEmpty())
            assertTrue(fx.engine.calls("transcript.delete").isEmpty())
            assertEquals(listOf(native.handle), native.freed.toList())
        }
    }

    @Test fun probeControlEncoderWithoutRun() {
        McpBridge.activity = null
        assertTrue(JSONObject(probeControl("encoderProbe", "op" to "status")).isNull("running"))
        assertEquals("nothing is running", probeControl("encoderProbe", "op" to "cancel"))
        assertEquals("no activity", probeControlFailure("encoderProbe", "op" to "run"))
        assertEquals("op: run, status, cancel", probeControlFailure("encoderProbe", "op" to "wrong"))
    }

    @Test fun probeControlRefusesWithoutActivity() {
        McpBridge.activity = null
        assertEquals("no activity", probeControlFailure("autoCaptions", "op" to "status"))
        assertEquals("no activity", probeControlFailure("exportSettings", "op" to "get"))
    }

    @Test fun probeControlWrongExportOpKeepsFloat() = probeControlKeepingFloat { before ->
        val result = runCatching {
            probeControl("exportSettings", "op" to "wrong", "float" to !before)
        }
        assertEquals(before, VideoPipeline.highPrecision)
        val error = result.exceptionOrNull() as InvocationTargetException?
        assertEquals("op: get, set", error?.targetException?.message)
    }

    @Test fun probeControlMissingExportOpKeepsFloat() = probeControlKeepingFloat { before ->
        val result = runCatching { probeControl("exportSettings", "float" to !before) }
        assertEquals(before, VideoPipeline.highPrecision)
        assertTrue(result.isFailure)
    }

    @Test fun probeControlGetStillSetsFloat() = probeControlKeepingFloat { before ->
        for (wanted in listOf(!before, before)) {
            val reply = JSONObject(probeControl("exportSettings", "op" to "get", "float" to wanted))
            assertEquals(wanted, reply.getBoolean("float"))
            assertEquals(wanted, VideoPipeline.highPrecision)
            assertTrue(reply.has("settings"))
        }
    }

    @Test fun probeControlPartialSetKeepsTheRest() = probeControlKeepingFloat { float ->
        fun settings(op: String, change: JSONObject? = null): JSONObject {
            val args = mutableListOf<Pair<String, Any?>>("op" to op)
            if (change != null) args.add("settings" to change)
            return JSONObject(probeControl("exportSettings", *args.toTypedArray()))
                .getJSONObject("settings")
        }

        // A baseline that differs from the change
        val before = settings("set", JSONObject().put("h", 1080).put("fps", 25).put("audio", true))
        val after = settings("set", JSONObject().put("h", 720).put("fps", 30).put("audio", false))

        assertEquals(720, after.getInt("h"))
        assertEquals(30, after.getInt("fps"))
        assertFalse(after.getBoolean("audio"))
        val names = before.keys().asSequence().toSet()
        assertEquals(names, after.keys().asSequence().toSet())
        for (key in names - setOf("h", "fps", "audio")) {
            assertEquals(key, before.get(key).toString(), after.get(key).toString())
        }
        assertEquals(after.toString(), settings("get").toString())
        assertEquals(float, VideoPipeline.highPrecision)
    }

    @Test fun probeControlRegistration() {
        showApp()
        for ((tool, op) in listOf("export_settings" to "get", "encoder_probe" to "status", "auto_captions" to "status")) {
            val result = call(tool, "op" to op)
            assertEquals(tool, !BuildConfig.TEST_HOOKS, result.error)
            if (BuildConfig.TEST_HOOKS) assertTrue(tool, result.json.length() > 0)
        }
    }

    private val holdProbeOwned = mutableListOf<File>()
    private lateinit var desk: K75ControllerDesk

    @After fun holdProbeCleanup() {
        holdProbeOwned.forEach { it.delete() }
        holdProbeOwned.clear()
        if (::desk.isInitialized) desk.close()
    }

    private fun holdProbeOpen(name: String = "hold", linked: Boolean = true) {
        desk = K75ControllerDesk(fx)
        desk.put("beach.mp4", byteArrayOf(1))
        desk.put("forest.mp4", byteArrayOf(2))
        val media = if (linked) {
            desk.links(1L to desk.uri("beach.mp4"), 2L to desk.uri("forest.mp4"))
        } else {
            desk.links(2L to desk.uri("forest.mp4"))
        }
        fx.write(name, media = media) {
            K75ControllerDesk.clips(it, "video", 0).getJSONObject(0).put("hold", 1.25)
        }
        fx.run { openProject(name) }
        assertEquals(name, fx.controller.currentId)
        FrameHolds.init(RuntimeEnvironment.getApplication())
        showApp()
    }

    private fun holdProbeRead(clip: Any = 100L) = filmJson("op" to "holds", "clip" to clip)

    private fun holdProbeFiles(): Pair<File, File> {
        val c = fx.controller
        val track = c.snapshot.sequence!!.video.first { t -> t.clips.any { it.id == 100L } }
        val cl = track.clips.first { it.id == 100L }
        val u = c.uriOf(cl.item)!!
        assertEquals(desk.uri("beach.mp4").toString(), u.toString())
        val prototype = CompositionBuilder.previewPlan(c.snapshot, c::uriOf)?.timeMap?.prototype == true
        val pick = HoldPicks.forClip(c.snapshot.fps, track.clips, cl, prototype)
        val quick = FrameHolds.quickFor(u, cl.hold!!, pick = pick)!!
        val full = FrameHolds.fullFor(u, cl.hold!!, pick = pick)!!
        assertFalse(quick.exists())
        assertFalse(full.exists())
        return quick to full
    }

    private fun holdProbeStore(out: File, level: Float, flags: Int) {
        val w = 8
        val h = 4
        val hi = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val lo = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
        val sample = HoldImage.sample(level)
        for (i in 0 until w * h * 4) {
            hi.put(i, (sample ushr 8).toByte())
            lo.put(i, sample.toByte())
        }
        holdProbeOwned += out
        FrameHolds.storeChain(VideoStill.Frame(w, h, hi, lo), out, flags)
        assertTrue(out.isFile)
    }

    private fun holdProbeError(message: String, clip: Long) {
        val e = assertThrows(IllegalStateException::class.java) { holdProbeRead(clip) }
        assertEquals(message, e.message)
    }

    @Test fun holdProbeRejectsBadClips() {
        holdProbeOpen()
        holdProbeError("no such clip", 999L)
        holdProbeError("not a freeze frame", 101L)
        assertThrows(JSONException::class.java) { holdProbeRead("abc") }
    }

    @Test fun holdProbeReportsMissingMedia() {
        holdProbeOpen("holdless", linked = false)
        holdProbeError("no file", 100L)
    }

    @Test fun holdProbeReportsMissingPicture() {
        holdProbeOpen()
        holdProbeFiles()
        holdProbeError("no picture yet", 100L)
    }

    @Test fun holdProbePrefersFullAfterProxy() {
        holdProbeOpen()
        val (quick, full) = holdProbeFiles()

        holdProbeStore(quick, 0.25f, HoldImage.FROM_CHAIN or HoldImage.FROM_PROXY)
        val first = holdProbeRead()
        holdProbeCheck(first, quick, isFull = false)

        holdProbeStore(full, 0.75f, HoldImage.FROM_CHAIN)
        val second = holdProbeRead()
        holdProbeCheck(second, full, isFull = true)

        assertTrue(second.getDouble("lo") > first.getDouble("hi"))
        assertNotEquals(first.getString("file"), second.getString("file"))
    }

    private fun holdProbeCheck(r: JSONObject, file: File, isFull: Boolean) {
        assertEquals(file.name, r.getString("file"))
        assertEquals(isFull, r.getBoolean("full"))
        assertEquals(!isFull, r.getBoolean("proxy"))
        assertTrue(r.getBoolean("chain"))
        assertFalse(r.getBoolean("toneMapped"))
        assertFalse(r.getBoolean("grabber"))
        assertEquals(8, r.getInt("width"))
        assertEquals(4, r.getInt("height"))
        assertEquals(if (isFull) 0.75 else 0.25, r.getDouble("lo"), 0.002)
        assertEquals(r.getDouble("lo"), r.getDouble("hi"), 0.0)
    }

    private fun fault(vararg args: Pair<String, Any?>): String {
        val a = k75Json(*args)
        val reply = bridge.onWorker({ fx.run { } }) {
            (K75BridgeCalls.function("saveFault", JSONObject::class.java).invoke(McpBridge, a) as JSONArray)
                .getJSONObject(0).getString("text")
        }
        fx.run { }
        return reply
    }

    private fun faultError(vararg args: Pair<String, Any?>): Throwable {
        val e = assertThrows(java.util.concurrent.ExecutionException::class.java) { fault(*args) }
        return (e.cause as InvocationTargetException).targetException
    }

    private fun withFaults(block: () -> Unit) {
        val faults = se.gendut.klipp.engine.SaveFaults
        val was = faults.enabled
        faults.enabled = true
        faults.clear()
        try {
            showApp()
            block()
        } finally {
            faults.clear()
            faults.enabled = was
        }
    }

    private fun nameOf(id: String) = fx.controller.listProjects().firstOrNull { it.id == id }?.name

    @Test fun saveFaultIsRegisteredOnlyWithTestHooks() = withFaults {
        val reply = call("save_fault", "op" to "status")
        assertEquals(reply.text, !BuildConfig.TEST_HOOKS, reply.error)
    }

    @Test fun saveFaultArmsReportsAndClears() = withFaults {
        fun armed(text: String) = JSONObject(text).getJSONArray("armed")
        assertEquals("PROJECT_FILE", armed(fault("op" to "arm", "at" to "PROJECT_FILE")).getString(0))
        assertEquals(1, armed(fault("op" to "status")).length())
        assertEquals(0, armed(fault("op" to "clear")).length())
    }

    @Test fun saveFaultSavesTheOpenProject() = withFaults {
        val o = JSONObject(fault("op" to "save"))
        assertEquals("film", o.getString("current"))
        assertTrue(o.toString(), o.getString("outcome") in listOf("SAVED", "SKIPPED"))
    }

    @Test fun saveFaultListsFilesVersionsAndKept() = withFaults {
        val files = JSONObject(fault("op" to "files", "id" to "film"))
        assertEquals(fx.project("film").length(), files.getLong("film.fcproj"))
        assertEquals(fx.side("film").length(), files.getLong("film.media.json"))
        assertEquals(-1, JSONObject(fault("op" to "files", "id" to "absent")).getInt("media/"))
        assertTrue(files.toString(), files.keys().asSequence().any { it.startsWith("film.") })
        assertEquals(fx.controller.versions("film").size,
            JSONArray(fault("op" to "versions", "id" to "film")).length())
        assertEquals(fx.controller.keptPackages().size, JSONArray(fault("op" to "kept")).length())
    }

    @Test fun saveFaultRunsAValidRace() = withFaults {
        fx.write("p", "Before")
        val o = JSONObject(fault("op" to "race", "id" to "p", "ops" to JSONArray(listOf("rename"))))
        assertTrue(o.getBoolean("still"))
        assertEquals(0, o.getJSONArray("added").length())
        assertEquals("renamed in race", nameOf("p"))
    }

    @Test fun saveFaultRejectsTheWholeRaceForAnUnknownOp() = withFaults {
        fx.write("p", "Before")
        val error = faultError("op" to "race", "id" to "p",
            "ops" to JSONArray(listOf("rename", "bogus")))
        assertTrue(error.toString(), error is IllegalStateException)
        fx.run { }
        assertEquals("Before", nameOf("p"))
    }

    @Test fun saveFaultRejectsTheWholeRaceForAMissingStamp() = withFaults {
        fx.write("p", "Before")
        val error = faultError("op" to "race", "id" to "p",
            "ops" to JSONArray(listOf("rename", "restore")))
        assertTrue(error.toString(), error is JSONException)
        fx.run { }
        assertEquals("Before", nameOf("p"))
    }

    @Test fun saveFaultReportsBadInput() = withFaults {
        assertTrue(faultError("op" to "bogus") is IllegalStateException)
        assertTrue(faultError() is JSONException)
        assertTrue(faultError("op" to "arm", "at" to "bogus") is IllegalArgumentException)
        McpBridge.activity = null
        assertEquals("no activity", faultError("op" to "status").message)
    }

    @Test fun saveFaultOpensAndCopiesAnExistingProject() = withFaults {
        fx.write("p", "Before")
        val o = JSONObject(fault("op" to "race", "id" to "p", "ops" to JSONArray(listOf("open", "duplicate"))))
        assertTrue(o.getBoolean("still"))
        val added = o.getJSONArray("added")
        assertEquals(1, added.length())
        assertTrue(fx.project(added.getString(0)).isFile)
        assertEquals("p", o.getString("current"))
        assertEquals("Before", nameOf("p"))
    }

    @Test fun saveFaultNewDoesNotReplaceTheExistingFilm() = withFaults {
        val o = JSONObject(fault("op" to "race", "id" to "film", "ops" to JSONArray(listOf("new"))))
        assertTrue(o.getBoolean("still"))
        assertEquals(1, o.getJSONArray("added").length())
        assertEquals(o.getJSONArray("added").getString(0), o.getString("current"))
        assertEquals("Filmen", nameOf("film"))
    }

    @Test fun saveFaultRestoresAnEarlierCutAlongsideTheOriginal() = withFaults {
        fx.call { save() }
        val versions = JSONArray(fault("op" to "versions", "id" to "film"))
        val v = versions.getJSONObject(0)
        assertEquals(4, v.getInt("clips"))
        fx.run { remove(101, false) }
        fx.call { save() }
        val result = JSONObject(fault("op" to "race", "id" to "film", "stamp" to v.getLong("stamp"),
            "ops" to JSONArray(listOf("restore"))))
        val copy = result.getJSONArray("added").getString(0)
        assertNotEquals("film", copy)
        assertNull(fx.savedStart("film", 101))
        assertTrue(fx.savedStart(copy, 101) != null)
    }

    @Test fun saveFaultRefusesToDeleteTheOpenTestProject() = withFaults {
        val o = JSONObject(fault("op" to "race", "id" to "film", "ops" to JSONArray(listOf("delete"))))
        assertTrue(o.getBoolean("still"))
        assertTrue(fx.project("film").isFile)
        assertEquals("film", o.getString("current"))
    }

    @Test fun saveFaultReadsMessagesOnce() = withFaults {
        val f = se.gendut.klipp.engine.SaveFaults
        f.messages()
        f.heard("saved")
        f.heard("updated")
        assertEquals(listOf("saved", "updated"),
            JSONArray(fault("op" to "messages")).let { listOf(it.getString(0), it.getString(1)) })
        assertEquals(0, JSONArray(fault("op" to "messages")).length())
    }

    private fun withLuts(block: (File) -> Unit) {
        val tmp = createTempDirectory("k90db").toFile()
        showApp()
        val previous = McpBridge.timelineLook
        K90LookupLuts.open(RuntimeEnvironment.getApplication())
        try { block(tmp) } finally {
            McpBridge.timelineLook = previous
            K90LookupLuts.close()
            tmp.deleteRecursively()
        }
    }

    private fun lut(dir: File, name: String, text: String) =
        File(dir, "$name.cube").apply { writeText(text) }.absolutePath

    private fun importLuts(vararg paths: String, look: Boolean = false): JSONObject {
        val r = JSONObject(probeControl("lutImport",
            "paths" to JSONArray(paths.toList()), "look" to look))
        K90LookupLuts.idle()
        return r
    }

    private fun names(r: JSONObject) =
        r.getJSONArray("names").let { a -> List(a.length()) { a.getString(it) } }

    @Test fun lutImportEmptyBrokenAndMixed() = withLuts { tmp ->
        val empty = importLuts()
        assertEquals(emptyList<String>(), names(empty))
        assertEquals(0, empty.getInt("failed"))

        val broken = importLuts(lut(tmp, "Trasig", "LUT_3D_SIZE 2\n0 0"),
            lut(tmp, "Tom", ""))
        assertEquals(emptyList<String>(), names(broken))
        assertEquals(2, broken.getInt("failed"))

        val mixed = importLuts(
            lut(tmp, "A", K90LookupLuts.cube(1f)),
            lut(tmp, "Fel", "nej"),
            lut(tmp, "B", K90LookupLuts.cube(.5f)))
        assertEquals(listOf("A", "B"), names(mixed))
        assertEquals(1, mixed.getInt("failed"))
        assertEquals(LutStore.generation.toString(), mixed.get("generation").toString())
    }

    @Test fun lutReimportKeepsIdAndReplacementChangesIt() = withLuts { tmp ->
        val path = lut(tmp, "A", K90LookupLuts.cube(1f))
        val before = LutStore.generation
        val first = importLuts(path)
        assertTrue(LutStore.generation > before)
        val id = first.getJSONObject("cacheIds").getString("A")

        val same = importLuts(path)
        assertEquals(listOf("A"), names(same))
        assertEquals(id, same.getJSONObject("cacheIds").getString("A"))

        val mid = LutStore.generation
        lut(tmp, "A", K90LookupLuts.cube(.5f))
        val replaced = importLuts(path)
        assertEquals(listOf("A"), names(replaced))
        assertNotEquals(id, replaced.getJSONObject("cacheIds").getString("A"))
        assertTrue(LutStore.generation > mid)
    }

    @Test fun lutLongNamesStayApart() = withLuts { tmp ->
        val long = "x".repeat(200)
        val a = names(importLuts(lut(tmp, "${long}a", K90LookupLuts.cube(1f)))).single()
        val b = names(importLuts(lut(tmp, "${long}b", K90LookupLuts.cube(.5f)))).single()
        assertNotEquals(a, b)
    }

    @Test fun lutImportSetsLookOnlyWhenAsked() = withLuts { tmp ->
        val look = ColorGrade()
        McpBridge.timelineLook = look
        val old = look.lutName
        val path = lut(tmp, "A", K90LookupLuts.cube(1f))
        importLuts(path)
        assertEquals(old, look.lutName)
        importLuts(path, look = true)
        assertEquals("A", look.lutName)
        importLuts(lut(tmp, "Bad", "invalid"), look = true)
        assertEquals("A", look.lutName)
        McpBridge.timelineLook = null
        assertEquals(listOf("A"), names(importLuts(path, look = true)))
    }

    @Test fun fontImportUsesDisplayNameAndRepeats() {
        showApp()
        val tmp = createTempDirectory("k90db").toFile()
        val name = "K90db-" + UUID.randomUUID().toString().take(8)
        try {
            val font = File(tmp, "annat.bin")
            RuntimeEnvironment.getApplication().assets.open("fonts/Anton/Regular.ttf")
                .use { i -> font.outputStream().use { i.copyTo(it) } }
            repeat(2) {
                val r = JSONObject(probeControl("fontImport",
                    "path" to font.absolutePath, "name" to "$name.woff"))
                assertEquals(name, r.getString("name"))
            }
            assertEquals(1, Fonts.custom.count { it == name })
        } finally {
            Fonts.custom.remove(name)
            File(fx.context.filesDir, "fonts/$name.ttf").delete()
            tmp.deleteRecursively()
        }
    }

    @Test fun importsNeedActivity() {
        McpBridge.activity = null
        assertEquals("no activity",
            probeControlFailure("lutImport", "paths" to JSONArray()))
        assertEquals("no activity",
            probeControlFailure("fontImport", "path" to "/finns/inte", "name" to "a.ttf"))
    }

    @Test fun importRegistration() = withLuts { _ ->
        val lutReply = call("lut_import", "paths" to JSONArray())
        assertEquals(lutReply.text, !BuildConfig.TEST_HOOKS, lutReply.error)
        val fontReply = call("font_import")
        assertTrue(fontReply.text, fontReply.error)
        assertEquals(fontReply.text, !BuildConfig.TEST_HOOKS, fontReply.text.contains("no tool font_import"))
        if (BuildConfig.TEST_HOOKS) assertTrue(fontReply.text, fontReply.text.contains("path"))
    }

    @Test fun speechAudioRegistration() {
        val previous = McpBridge.activity
        try {
            McpBridge.activity = null
            val error = failure("speech_audio", "path" to "test.wav")
            assertEquals("IllegalStateException: " + if (BuildConfig.TEST_HOOKS) "no activity" else "no tool speech_audio", error)
        } finally { McpBridge.activity = previous }
    }
}
