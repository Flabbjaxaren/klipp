package se.gendut.klipp

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.media3.transformer.KlippPlayerOptions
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
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CutSeek
import se.gendut.klipp.engine.CutTrace
import se.gendut.klipp.engine.ExportGuard
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.Qualifier
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Whisper
import se.gendut.klipp.engine.Window
import java.util.concurrent.CountDownLatch

/** The bridge's grade tool and its diagnostics: what they change, what they answer and what they refuse. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class K75BridgeDiagnosticsTest {
    @get:Rule val bridge = K75BridgeCalls()

    private val app: Application = RuntimeEnvironment.getApplication()
    private val state by lazy { EditorState(emptyList()) }
    private val grades by lazy { GradeState() }
    private val startService = ExportJobs.startService
    private val watching = ExportJobs.watching
    private val warmCodec = KlippPlayerOptions.warmCodec()

    @Before fun setUp() {
        Str.init(app)
        McpBridge.attach(state, AppUi(), null)
        McpBridge.gradeState = grades
        McpBridge.gradesOf = { grades.grades.toMap() }
        CutTrace.drain()
        ExportGuard.notice = null
    }

    @After fun tearDown() {
        ExportJobs.cancel(ExportJobs.Reason.USER)
        ExportJobs.status?.let { ExportJobs.ack(it.id) }
        ExportJobs.startService = startService
        ExportJobs.watching = watching
        ExportGuard.notice = null
        CutTrace.configure(false, 0)
        CutTrace.stabHandoff = false
        CutTrace.playerScrub = "auto"
        CutTrace.grabberColors = false
        CutTrace.before588 = false
        CutTrace.only = emptySet()
        CutTrace.drain()
        CutSeek.stallWindow = CutSeek.STALL_WINDOW
        KlippPlayerOptions.setWarmCodec(warmCodec)
        Whisper.rawDtw = false
        StabService.message = null
    }

    private fun failure(name: String, vararg args: Pair<String, Any?>) = bridge.tool(name, *args).also { assertTrue(it.text, it.error) }.text

    // ---------------------------------------------------------------- grade

    private val graded = ClipGrade(listOf(
        GradeNode(1, "Primär", lift = Wheel(0.1f, -0.05f, 0.02f), contrast = 1.25f, sat = 0.8f, temp = 0.15f, lut = "Blekt", lutMix = 0.4f),
        GradeNode(2, "Ansikte", enabled = false, mix = 0.6f, blur = 0.3f, pixelate = 0.2f, cache = true,
            qual = Qualifier(on = true, hue = 20f, hueWidth = 40f, invert = true), win = Window(shape = 1, cx = 0.4f, cy = 0.6f, rx = 0.2f, ry = 0.25f)),
    ))

    @Test fun aGradeSetThroughTheBridgeIsTheClipsGradeAndOneUndoStep() {
        val steps = ArrayList<Pair<() -> Unit, () -> Unit>>()
        grades.history = { _, undo, redo -> steps += undo to redo }
        val r = bridge.tool("grade", "op" to "set", "clip" to 100, "grade" to JSONObject(graded.toJson().toString()))
        assertFalse(r.text, r.error)
        assertEquals(graded, grades.of(100))
        val got = bridge.tool("grade", "op" to "get", "clip" to 100).json
        assertEquals(100L, got.getLong("clip"))
        assertEquals("what get returns can be set again", graded, ClipGrade.fromJson(got.getJSONObject("grade")))
        assertTrue(got.isNull("nodeCache"))
        assertEquals(1, steps.size)
        steps.single().first()
        assertFalse("undone", 100L in grades.grades)
        steps.single().second()
        assertEquals(graded, grades.of(100))
    }

    @Test fun anEmptyGradeIsNeutralAndABadRequestChangesNothing() {
        grades.set(100, graded)
        grades.set(101, graded)
        bridge.tool("grade", "op" to "set", "clip" to 100, "grade" to JSONObject())
        assertFalse(100L in grades.grades)
        assertEquals("the other clip keeps its own", graded, grades.of(101))
        assertTrue(failure("grade", "op" to "set", "clip" to 101).startsWith("JSONException"))
        assertTrue(failure("grade", "op" to "set", "grade" to JSONObject()).startsWith("JSONException"))
        assertTrue(failure("grade", "clip" to 101).startsWith("JSONException"))
        assertEquals("IllegalStateException: op is get, set, stabilize or status", failure("grade", "op" to "erase", "clip" to 101))
        assertEquals(graded, grades.of(101))
    }

    @Test fun stabilizingNeedsTheAppAndAVideoClipWithItsFile() {
        assertEquals("IllegalStateException: no activity", failure("grade", "op" to "stabilize", "clip" to 100))
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
        assertEquals("IllegalStateException: clip 100 isn't a video clip from a file", failure("grade", "op" to "stabilize", "clip" to 100))
        val asked = ArrayList<Long>()
        grades.clipInfo = { id -> asked += id; ColorClip(id, "Beach", 0f, 2f, null, 1.0, 0) }
        assertEquals("stabilizing 100", bridge.tool("grade", "op" to "stabilize", "clip" to 100, "strength" to 0.3).text)
        assertEquals(listOf(100L), asked)
        // the clip's file is gone: said in the status, and nothing is analysed
        val s = bridge.tool("grade", "op" to "status").json
        assertEquals(Str.t(R.string.colortools_clip_file_missing), s.getString("message"))
        assertTrue(s.isNull("progress"))
        assertNull(grades.of(100).stab)
    }

    @Test fun theGpuProbeTakesTheNamedClipTheSelectionOrAGradeOfItsOwn() {
        grades.set(100, graded)
        state.selected = 101
        assertTrue(bridge.tool("gpu_grade", "clip" to 100).text.startsWith("clip 100\ngpu grade: off"))
        assertTrue(bridge.tool("gpu_grade").text.startsWith("clip 101\ngpu grade: off"))
        assertTrue(bridge.tool("gpu_grade", "grade" to JSONObject(graded.toJson().toString()), "reset" to true).text.startsWith("clip 101\ngpu grade: off"))
        state.selected = null
        assertTrue(bridge.tool("gpu_grade").text.startsWith("clip null\n"))
        assertEquals("a grade to try is never saved", setOf(100L), grades.grades.keys.toSet())
    }

    // ---------------------------------------------------------------- traces and threads

    @Test fun theCutTraceIsConfiguredReadAndEmptied() {
        val r = bridge.tool("cut_trace", "trace" to true, "mode" to 9, "stab" to true, "warm_codec" to false, "player_scrub" to "on",
            "grabber_colors" to true, "stall_window" to 0.25, "before588" to true, "only" to " pick, ,firstFrame,")
        assertEquals("trace=true mode=3 stab=true warm_codec=false", r.text)
        assertTrue(CutTrace.on && CutTrace.stabHandoff && CutTrace.grabberColors && CutTrace.before588)
        assertEquals("on", CutTrace.playerScrub)
        assertEquals(0.25, CutSeek.stallWindow, 0.0)
        assertEquals(setOf("pick", "firstFrame"), CutTrace.only)
        CutTrace.log("pick", "frame 12")
        val lines = bridge.tool("cut_trace", "read" to true).text.trim().lines()
        assertEquals(listOf("config trace=true mode=3", "pick frame 12"), lines.map { it.substringAfter(' ') })
        assertEquals("read once", "", bridge.tool("cut_trace", "read" to true).text)
        // one value at a time leaves the other as it was
        assertTrue(bridge.tool("cut_trace", "mode" to 1).text.startsWith("trace=true mode=1"))
        assertTrue(bridge.tool("cut_trace", "trace" to false).text.startsWith("trace=false mode=1"))
        bridge.tool("cut_trace", "read" to true)
        CutTrace.log("vis", "not asked for")
        CutTrace.log("firstFrame", "asked for")
        assertEquals(listOf("firstFrame asked for"), bridge.tool("cut_trace", "read" to true).text.trim().lines().map { it.substringAfter(' ') })
        bridge.tool("cut_trace", "only" to "")
        assertEquals(emptySet<String>(), CutTrace.only)
    }

    @Test fun anUnknownScrubModeIsRefused() {
        bridge.tool("cut_trace", "player_scrub" to "off")
        assertTrue(failure("cut_trace", "player_scrub" to "sometimes").startsWith("IllegalArgumentException"))
        assertEquals("off", CutTrace.playerScrub)
    }

    @Test fun rawWordTimesAreSwitchedOnlyWhenAsked() {
        assertEquals("raw DTW: true", bridge.tool("speech_raw", "on" to true).text)
        assertEquals("asking doesn't switch", "raw DTW: true", bridge.tool("speech_raw").text)
        assertTrue(Whisper.rawDtw)
        assertEquals("raw DTW: false", bridge.tool("speech_raw", "on" to false).text)
        assertFalse(Whisper.rawDtw)
    }

    @Test fun aHangingThreadIsFoundByAPartOfItsName() {
        val inside = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val t = Thread({ inside.countDown(); gate.await() }, "K75 hanging worker").apply { isDaemon = true; start() }
        try {
            inside.await()
            val found = bridge.tool("threads", "name" to "k75 HANGING").text
            assertTrue(found, found.startsWith("K75 hanging worker ("))
            assertFalse("no other thread", found.contains("\n\n"))
            assertTrue(bridge.tool("threads").text.contains("K75 hanging worker ("))
        } finally {
            gate.countDown()
            t.join()
        }
        assertEquals("", bridge.tool("threads", "name" to "K75 hanging worker").text)
        assertEquals(CrashReport.trail().joinToString("\n"), bridge.tool("logs").text)
    }

    // ---------------------------------------------------------------- the export

    @Test fun theExportStatusFollowsTheJobFromStartToItsEnd() {
        ExportJobs.watching = true
        ExportJobs.startService = { _, _, _ -> throw IllegalStateException("not allowed now") }
        assertFalse(ExportJobs.start(app, "Refused") { _, _ -> error("never run") })
        var o = bridge.tool("export_status").json
        var job = o.getJSONObject("job")
        assertEquals(listOf("Refused", "denied", "not allowed now"), listOf("name", "phase", "message").map { job.getString(it) })
        assertTrue(job.isNull("reason"))
        assertEquals(job.getLong("id"), o.getJSONObject("last").getLong("id"))
        assertFalse(o.getBoolean("service"))
        assertTrue(o.getBoolean("watching"))
        ExportJobs.ack(job.getLong("id"))
        assertTrue("said and gone", bridge.tool("export_status").json.isNull("job"))

        ExportJobs.startService = { _, _, _ -> }
        assertTrue(ExportJobs.start(app, "Film") { _, _ -> error("never run") })
        o = bridge.tool("export_status").json
        assertEquals("starting", o.getJSONObject("job").getString("phase"))
        assertEquals("the last one ended is still the refused one", "Refused", o.getJSONObject("last").getString("name"))
        ExportJobs.cancel(ExportJobs.Reason.TIMEOUT)
        job = bridge.tool("export_status").json.getJSONObject("job")
        assertEquals(listOf("Film", "cancelled", "timeout"), listOf("name", "phase", "reason").map { job.getString(it) })
        assertEquals(0, job.getInt("percent"))
    }

    @Test fun aNoticeWaitingForTheEditorIsToldWithItsFailure() {
        assertTrue(bridge.tool("export_status").json.isNull("notice"))
        ExportGuard.notice = ExportGuard.Notice("Film", saved = false, failure = "out of space")
        var n = bridge.tool("export_status").json.getJSONObject("notice")
        assertEquals("out of space", n.getString("failure"))
        assertFalse(n.getBoolean("saved"))
        ExportGuard.notice = ExportGuard.Notice("Film 2", saved = true)
        n = bridge.tool("export_status").json.getJSONObject("notice")
        assertEquals("Film 2", n.getString("name"))
        assertTrue(n.getBoolean("saved") && n.isNull("failure"))
    }

    // ---------------------------------------------------------------- the editor's own state

    @Test fun anEditorThatWasReplacedCannotTakeTheNewOneAway() {
        val next = EditorState(emptyList()).apply { selected = 7 }
        McpBridge.attach(next, AppUi(), null)
        McpBridge.detach(state)
        assertEquals(7L, bridge.tool("app_state").json.getLong("selected"))
        McpBridge.detach(next)
        assertEquals("IllegalStateException: the app isn't showing yet", failure("app_state"))
        assertNull(McpBridge.gradeState)
    }

    @Test fun selectingAGroupWithoutItsListsSelectsNothing() {
        state.selected = 5
        state.multi = setOf(5)
        assertEquals("selected clips [], captions []", bridge.tool("select", "clips" to JSONArray()).text)
        assertNull(state.selected)
        assertEquals(emptySet<Long>(), state.multi)
        assertTrue(failure("select", "clips" to JSONArray(listOf("first"))).startsWith("JSONException"))
    }
}
