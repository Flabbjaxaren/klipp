package se.gendut.klipp

import android.graphics.Rect
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.TextureView
import android.widget.FrameLayout
import java.lang.reflect.InvocationTargetException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertThrows
import se.gendut.klipp.engine.FrameProbe
import android.net.Uri
import android.os.Looper
import androidx.activity.ComponentActivity
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.ExportService
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.NodeCache
import se.gendut.klipp.engine.PassTimes
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.VideoPipeline
import java.io.File
import java.time.Duration
import java.util.concurrent.TimeUnit

/** The bridge's render diagnostics on a film whose media have files: what is made, copied, counted and said when it fails. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75MediaTransformerShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class K90BridgeRenderTest {
    private val fx = ProjectCoverageFixture()
    private val bridge = K75BridgeCalls()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fx).around(bridge)

    private lateinit var dir: File
    private var before: File? = null
    private val diag get() = File(fx.context.getExternalFilesDir(null), "diag")

    @Before fun setUp() {
        K75MediaPlatform.reset(); FrameSnap.clearForTest()
        RenderCache.init(fx.context)
        before = RenderCache.dirForTest
        dir = File(fx.context.cacheDir, "k90-render").apply { deleteRecursively(); mkdirs() }
        RenderCache.dirForTest = dir
        fx.engine.answer("media.relink") { JSONObject() }
        fx.engine.answer("transcript.forget") { JSONObject() }
        val media = JSONArray((1L..2L).map { item ->
            val f = File(fx.context.filesDir, "k90-$item-${System.nanoTime()}.mp4").apply { writeBytes(K75MediaMovie.video(List(250) { it * 40_000L }).bytes()) }
            Perf.hdrForTest(Uri.fromFile(f), false)
            k75Json("item" to item, "uri" to Uri.fromFile(f).toString())
        })
        fx.k75Open("film", media)
        McpBridge.attach(fx.state, AppUi(), fx.controller)
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
    }

    @After fun tearDown() {
        PassTimes.enabled = false; PassTimes.resetCounts()
        RenderCache.progress = null
        NodeCache.progress.remove(100L)
        RenderCache.clear()
        RenderCache.dirForTest = before
        FrameSnap.clearForTest(); K75MediaPlatform.reset()
        dir.deleteRecursively()
    }

    private fun ok(name: String, vararg args: Pair<String, Any?>) = bridge.remote(name, *args) { fx.run { } }.also { assertFalse(it.text, it.error) }

    /** The encoder's file for a second of film: the frame past its end too, as for a part of a longer timeline. */
    private fun second(t: K75MediaTransformerShadow) { t.path.writeBytes(K75MediaMovie.video(List(26) { it * 40_000L }).bytes()); t.complete() }

    @Test fun aStretchIsRenderedToTheDiagnosticsFolder() {
        val counted = ArrayList<Boolean>()
        K75MediaPlatform.onTransform = { t -> counted += PassTimes.enabled; PassTimes.record("node", 1.0); second(t) }
        PassTimes.record("film", 1.0)
        for ((name, mode) in listOf("part" to "chunk", "whole" to "export")) {
            counted.clear()
            val out = File(diag, "$name.mp4")
            val said = ok("render_diag", "op" to "render", "a" to 1.0, "b" to 2.0, "name" to name, "passes" to true, "mode" to mode).text
            assertTrue(said, said.startsWith("rendered ${out.path} (${out.length()} bytes) in "))
            assertTrue("only this render's stages: $said", said.endsWith(" ms passes {node=1}"))
            assertEquals("the asked second, without the frame after it", List(25) { it * 40_000L }, K75MediaMovie.of(out).times("video"))
            assertEquals(listOf(true), counted)
            assertFalse("counting ends with the render", PassTimes.enabled)
        }
        // unasked: nothing is counted, and it has a name of its own
        counted.clear()
        val plain = ok("render_diag", "op" to "render", "a" to 1.0, "b" to 2.0).text
        assertTrue(plain, plain.startsWith("rendered ${File(diag, "range.mp4").path} ") && plain.endsWith(" ms"))
        assertEquals(listOf(false), counted)
    }

    @Test fun aFailedRenderSaysItsCausesAndLeavesNoFile() {
        K75MediaPlatform.onTransform = { t -> t.path.writeText("half"); t.fail("the encoder is busy") }
        val said = ok("render_diag", "op" to "render", "a" to 1.0, "b" to 2.0, "name" to "broken", "passes" to true).text
        assertTrue(said, said.startsWith("failed: "))
        assertTrue(said, said.contains("\n  caused by java.lang.IllegalStateException: the encoder is busy\n    at "))
        assertFalse(File(diag, "broken.mp4").exists() || File(diag, "broken.mp4.tmp").exists())
        assertFalse(PassTimes.enabled)
    }

    @Test fun thePartsThatAreReadyAreListedAndCopied() {
        val c = fx.controller
        val snap = c.snapshot
        // (the clips' first frames read once, so the parts' names stay as they are)
        K75MediaPlatform.offMain { runBlocking { FrameSnap.await(fx.context, snap, c::uriOf) } }
        val plan = CompositionBuilder.previewPlan(snap, c::uriOf)!!
        val parts = RenderCache.chunks(plan, { null }, c::uriOf, snap.fps, VideoPipeline.renderShortFor(plan.width, plan.height))
        assertEquals(listOf(0.0, 2.0), parts.map { it.a })
        val film = K75MediaMovie.video(List(75) { it * 40_000L }).bytes()
        File(dir, "${parts[1].hash}.mp4").writeBytes(film)
        val lines = ok("render_diag", "op" to "chunks").text.lines()
        assertEquals(listOf("0.0000–2.0000 ready=false", "2.0000–5.0000 ready=true"), lines.map { it.substringBefore(" heavy") })
        assertEquals(parts.map { it.hash.take(12) }, lines.map { it.substringAfterLast(' ') })
        // the earlier copies go, the new one is the part's own film, and the cache keeps its file
        diag.mkdirs()
        val old = File(diag, "chunk_000.0000.mp4").apply { writeText("old") }
        val copy = File(ok("render_diag", "op" to "copy").text)
        assertEquals(File(diag, "chunk_002.0000.mp4"), copy)
        assertTrue(copy.readBytes().contentEquals(film))
        assertFalse(old.exists())
        assertTrue(RenderCache.isReady(parts[1]))
        // with a grade tried in diagnostics the part is another picture: the file made without it doesn't count
        val tried = k75Json("101" to ClipGrade(listOf(GradeNode(1, contrast = 1.4f))).toJson())
        assertTrue(ok("render_diag", "op" to "chunks", "grades" to tried).text.lines().none { "ready=true" in it })
    }

    @Test fun aProjectWaitingForItsFirstClipHasNoParts() {
        ok("projects", "op" to "new", "name" to "Mono", "first_clip" to true)
        assertNull(fx.controller.snapshot.sequence)
        assertEquals("", ok("render_diag", "op" to "chunks").text)
        assertEquals("", ok("render_diag", "op" to "copy").text)
    }

    @Test fun whatIsBeingMadeIsTold() {
        assertTrue(ok("render_diag", "op" to "status").json.isNull("render"))
        RenderCache.progress = 0.5f
        NodeCache.progress[100L] = 40
        val s = ok("render_diag", "op" to "status").json
        assertEquals(0.5, s.getDouble("render"), 0.0)
        assertEquals(40, s.getJSONObject("nodeCache").getInt("100"))
        McpBridge.gradeState = GradeState()
        assertEquals(Str.t(R.string.nodecache_status_caching, 40), ok("grade", "op" to "get", "clip" to 100).json.getString("nodeCache"))
        assertTrue("the other clip has none", ok("grade", "op" to "get", "clip" to 101).json.isNull("nodeCache"))
    }

    private class ProbeSurfaceView(context: android.content.Context) : SurfaceView(context) {
        override fun getHolder(): SurfaceHolder {
            val base = super.getHolder()
            return object : SurfaceHolder by base {
                override fun getSurfaceFrame() = Rect(0, 0, 320, 180)
            }
        }
    }

    private fun probeField(name: String) =
        FrameProbe::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun probe(vararg args: Pair<String, Any?>): String =
        (K75BridgeCalls.function("frameProbe", JSONObject::class.java)
            .invoke(McpBridge, k75Json(*args)) as JSONArray).getJSONObject(0).getString("text")

    private fun probeError(vararg args: Pair<String, Any?>): String? =
        assertThrows(InvocationTargetException::class.java) { probe(*args) }.cause?.message

    private fun isolated(block: () -> Unit) {
        val fields = listOf("armed", "last", "frames").map { probeField(it) }
        val values = fields.map { it.get(null) }
        val activity = McpBridge.activity
        try {
            block()
        } finally {
            fields.zip(values).forEach { (field, value) -> field.set(null, value) }
            McpBridge.activity = activity
        }
    }

    @Test fun frameProbeRegistrationFollowsTestFlag() = isolated {
        val reply = bridge.remote("frame_probe", "op" to "arm") { fx.run { } }
        assertEquals(reply.text, !BuildConfig.TEST_HOOKS, reply.error)
        if (BuildConfig.TEST_HOOKS) assertEquals("armed", reply.text)
    }

    @Test fun frameProbeRejectsWrongOperationActivityAndFrame() = isolated {
        assertEquals("op is arm or save", probeError("op" to "status"))

        probe("op" to "arm")
        McpBridge.activity = null
        assertEquals("no activity", probeError("op" to "save"))
        assertTrue(FrameProbe.armed)

        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
        assertEquals("no frame drawn since arm", probeError("op" to "save"))
        assertFalse(FrameProbe.armed)
    }

    @Test fun frameProbeArmResetsState() = isolated {
        probeField("last").set(null, FrameProbe.Frame(1, 1, 1L, false, ByteBuffer.allocate(4)))
        probeField("frames").set(null, 7)
        FrameProbe.armed = false

        assertEquals("armed", probe("op" to "arm"))

        assertTrue(FrameProbe.armed)
        assertNull(probeField("last").get(null))
        assertEquals(0, FrameProbe.frames)
    }

    @Test fun frameProbeSavesFileViewsAndClips() = isolated {
        val controller = Robolectric.buildActivity(ComponentActivity::class.java).setup()
        val tag = "k90-${System.nanoTime()}"
        val file = File(diag, "probe_$tag.raw")
        try {
            val activity = controller.get()
            val inner = FrameLayout(activity).apply {
                addView(ProbeSurfaceView(activity), FrameLayout.LayoutParams(160, 90))
                addView(TextureView(activity), FrameLayout.LayoutParams(120, 68))
            }
            activity.setContentView(FrameLayout(activity).apply {
                addView(inner, FrameLayout.LayoutParams(200, 100))
            })
            shadowOf(Looper.getMainLooper()).idle()
            McpBridge.activity = activity

            probe("op" to "arm")
            val pixels = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
            val data = ByteBuffer.wrap(pixels.copyOf()).apply { position(3) }
            probeField("last").set(null, FrameProbe.Frame(2, 1, 1234L, false, data))
            probeField("frames").set(null, 3)

            val json = JSONObject(probe("op" to "save", "tag" to tag))

            assertFalse(FrameProbe.armed)
            assertEquals(2, json.getInt("w"))
            assertEquals(1, json.getInt("h"))
            assertEquals(1234L, json.getLong("ptsUs"))
            assertFalse(json.getBoolean("float"))
            assertEquals(3, json.getInt("frames"))

            assertEquals(3, data.position())
            val bytes = file.readBytes()
            assertEquals(32, bytes.size)
            assertEquals("KPRB", String(bytes, 0, 4))
            val head = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(2, head.getInt(4))
            assertEquals(1, head.getInt(8))
            assertEquals(0, head.getInt(12))
            assertEquals(1234L, head.getLong(16))
            assertEquals(pixels.toList(), bytes.drop(24))

            val views = json.getJSONArray("views")
            val byKind = (0 until views.length()).map { views.getJSONObject(it) }
                .associateBy { it.getString("kind") }
            assertEquals(2, views.length())
            val surface = byKind.getValue("ProbeSurfaceView")
            val texture = byKind.getValue("TextureView")
            assertEquals(160, surface.getInt("w"))
            assertEquals(90, surface.getInt("h"))
            assertEquals(320, surface.getInt("bufferW"))
            assertEquals(180, surface.getInt("bufferH"))
            assertEquals(120, texture.getInt("w"))
            assertEquals(68, texture.getInt("h"))
            assertFalse(texture.has("bufferW"))
            listOf(surface, texture).forEach {
                assertTrue(it.getBoolean("shown"))
                assertTrue(it.has("x") && it.has("y"))
            }

            val expected = fx.controller.snapshot.sequence?.video?.flatMap { it.clips }.orEmpty()
            val clips = json.getJSONArray("clips")
            assertTrue(expected.isNotEmpty())
            assertEquals(expected.size, clips.length())
            expected.forEachIndexed { i, clip ->
                val saved = clips.getJSONObject(i)
                assertEquals(clip.id.toString(), saved.get("clip").toString())
                assertFalse(saved.getBoolean("proxy"))
                assertTrue(saved.has("proxyShort") && saved.isNull("proxyShort"))
            }
        } finally {
            file.delete()
            controller.pause().stop().destroy()
        }
    }
}


/** Imports through the bridge that are stopped or can't be read, and what it tells of running jobs. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class K90BridgeJobsTest {
    private val fx = ProjectCoverageFixture()
    private val bridge = K75BridgeCalls()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(fx).around(bridge)

    private val app = RuntimeEnvironment.getApplication()
    private val watching = ExportJobs.watching

    @Before fun setUp() {
        fx.openFilm()
        McpBridge.attach(fx.state, AppUi(), fx.controller)
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
    }

    @After fun tearDown() {
        ExportJobs.cancel(ExportJobs.Reason.USER)
        ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.watching = watching
        ExportGuard.notice = null
        ExportGuard.end(app)
        StabService.leave()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun aCancelledPackageImportAddsNothing() {
        val file = File(fx.context.cacheDir, "k90.klipp")
        bridge.remote("projects", "op" to "export_package", "id" to "film", "path" to file.path, "media" to false) { fx.run { } }
        assertTrue(file.length() > 0)
        // (the export saved the open project first)
        val had = fx.dir.list().orEmpty().toSet()
        fx.messages.clear()
        // (the controller gets its turn only after the cancel)
        val turn = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        val r = bridge.remote("projects", "op" to "import_package", "path" to file.path, "cancel_ms" to 1) { if (System.nanoTime() > turn) fx.run { } }.json
        assertTrue(r.getBoolean("cancelled"))
        assertEquals(0, r.getJSONArray("added").length())
        assertEquals(had, fx.dir.list().orEmpty().toSet())
        assertEquals("film", fx.controller.currentId)
        // the same package goes in when it is let through: nothing of the cancelled one stands in its way
        val whole = bridge.remote("projects", "op" to "import_package", "path" to file.path) { fx.run { } }.json
        assertFalse(whole.getBoolean("cancelled"))
        assertEquals(1, whole.getJSONArray("added").length())
    }

    @Test fun aRawVideoThatCannotBeReadDoesNotStopTheFilesBesideIt() {
        fx.messages.clear()
        val paths = JSONArray(listOf("k90-gone.mcraw", "k90-gone.mp4").map { File(fx.context.cacheDir, it).path })
        val r = bridge.remote("import_files", "paths" to paths)
        assertFalse(r.text, r.error)
        assertEquals("importing 2 files (MotionCam developed first; see mcraw_log.txt)", r.text)
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (fx.messages.isEmpty() || McrawStore.importing) {
            check(System.nanoTime() < end) { "the import didn't end: ${fx.messages}, importing ${McrawStore.importing}" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(250))
            fx.run { }
            Thread.sleep(2)
        }
        idle()
        assertEquals("the other file got its turn, and is told missing", 1, fx.messages.size)
        assertFalse("proxies and renders aren't held any more", McrawStore.busy)
        assertEquals(0, fx.engine.calls("file.import").size)
        assertEquals(2, fx.controller.snapshot.media.size)
    }

    @Test fun anExportInItsServiceIsToldUntilTheServiceStops() {
        ExportJobs.watching = true
        assertTrue(ExportJobs.start(app, "Film") { _, _ -> awaitCancellation() })
        val intent = shadowOf(app).nextStartedService
        val service = Robolectric.buildService(ExportService::class.java, intent).create()
        try {
            service.get().onStartCommand(intent, 0, 1)
            idle()
            val o = bridge.tool("export_status").json
            assertEquals("running", o.getJSONObject("job").getString("phase"))
            assertEquals("Film", o.getString("marked"))
            assertTrue(o.getBoolean("service") && o.getBoolean("background_held"))
        } finally {
            service.destroy()
        }
        idle()
        val o = bridge.tool("export_status").json
        assertEquals(listOf("cancelled", "service_stopped"), listOf("phase", "reason").map { o.getJSONObject("job").getString(it) })
        assertTrue(o.isNull("marked"))
        assertFalse(o.getBoolean("service") || o.getBoolean("background_held"))
    }

    @Test fun aStabilizationIsToldWhileItRunsAndWhenItFails() {
        val gs = GradeState()
        gs.clipInfo = { id -> ColorClip(id, "Beach", 0f, 2f, Uri.fromFile(File(fx.context.cacheDir, "k90-gone.mp4")), 1.0, 0) }
        McpBridge.gradeState = gs
        assertEquals("stabilizing 100", bridge.tool("grade", "op" to "stabilize", "clip" to 100).text)
        val running = bridge.tool("grade", "op" to "status").json
        assertEquals(100L, running.getLong("clip"))
        assertEquals(0.0, running.getDouble("progress"), 0.0)
        assertTrue(running.isNull("message"))
        K75MediaPlatform.until("the analysis is over") { StabService.target == null }
        val over = bridge.tool("grade", "op" to "status").json
        assertTrue(over.isNull("clip") && over.isNull("progress"))
        assertTrue(over.getString("message"), over.getString("message").startsWith(Str.t(R.string.colortools_stab_failed, "")))
        assertNull(gs.of(100).stab)
    }

    @Test fun aClosedEditorTakesItsGradesAndItsLookAlong() {
        McpBridge.gradesOf = { mapOf(100L to ClipGrade(listOf(GradeNode(1, sat = 0f)))) }
        McpBridge.timelineLook = ColorGrade()
        McpBridge.detach(fx.state)
        assertNull(McpBridge.gradesOf)
        assertNull(McpBridge.timelineLook)
        assertTrue(bridge.tool("timeline").error)
        // the next editor, before its grades are there: the probe has nothing to grade with, and says whose it is
        McpBridge.attach(fx.state, AppUi(), fx.controller)
        fx.state.selected = 101
        assertTrue(bridge.tool("gpu_grade").text.startsWith("clip 101\n"))
    }

    @Test fun aLooseFileAmongTheMediaFoldersIsListedWithoutContents() {
        val loose = File(fx.context.filesDir, "media/k90-loose.bin").apply { parentFile!!.mkdirs(); writeBytes(ByteArray(5)) }
        val media = bridge.tool("projects", "op" to "files").json.getJSONArray("media")
        val o = (0 until media.length()).map { media.getJSONObject(it) }.single { it.getString("dir") == loose.name }
        assertEquals(0, o.getInt("files"))
        assertEquals(5L, o.getLong("bytes"))
    }
}
