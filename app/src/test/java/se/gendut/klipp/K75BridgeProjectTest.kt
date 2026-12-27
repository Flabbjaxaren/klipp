package se.gendut.klipp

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
}
