package se.gendut.klipp

import android.content.Context
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.assertAllClosed
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.pass
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.*

/** Run the diagnostic actions against a real controller and synthetic frames, without opening a socket. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class K90BridgeAnalysisTest {
    private lateinit var stage: TrackCoverageStage
    private val context get() = org.robolectric.RuntimeEnvironment.getApplication()
    @get:Rule(order = 1) val bridge = K75BridgeCalls()
    private val gs = GradeState()
    private val source = ColorClip(100, "Beach", 0f, 2f, TrackCoverageStage.newFile(), 0.0, 0, item = 1)
    private val oldWorks = ReflectionHelpers.getStaticField<Boolean?>(FaceLandmarks::class.java, "works")
    private val oldLast = FaceCompute.last
    private val oldFaces = WindowTracker.faces
    private val oldMode = FaceCompute.mode
    private val oldFault = FaceCompute.fault
    private val oldTrace = FaceCompute.trace
    private val oldDump = FaceCompute.dump
    private val prefs get() = context.getSharedPreferences("klipp", Context.MODE_PRIVATE)
    private var modePref: String? = null
    private var failurePref: String? = null

    @Before fun open() {
        modePref = prefs.getString("faceCompute", null)
        failurePref = prefs.getString("faceGpuFailed", null)
        TrackCoverageStage.reset(context)
        WindowTracker.faces = false
        film { t -> listOf(box(0.3 + 0.2 * t, 0.5)) }
        stage = TrackCoverageStage(clips = arrayOf(StageClip(100)))
        stage.link(1, source.uri)
        stage.state.playhead = 1f
        McpBridge.activity = Robolectric.buildActivity(ComponentActivity::class.java).get()
        McpBridge.attach(stage.state, AppUi(), stage.controller)
        McpBridge.gradeState = gs
        gs.clipInfo = { requested -> source.takeIf { it.id == requested } }
    }

    @After fun close() {
        try {
            Film.open.countDown()
            TrackService.leave()
            MaskTrackService.leave()
            PinTrackService.leave()
            AutoReframe.leave()
            FollowPerson.leave()
            until("tracking released") { AutoReframe.target == null && TrackService.target == null && MaskTrackService.target == null && PinTrackService.target == null }
            pass(1000)
            assertAllClosed()
        } finally {
            TrackService.message = null
            MaskTrackService.message = null
            PinTrackService.message = null
            WindowTracker.faces = oldFaces
            FaceCompute.fault = oldFault
            FaceCompute.trace = oldTrace
            FaceCompute.dump = oldDump
            ReflectionHelpers.setStaticField(FaceLandmarks::class.java, "works", oldWorks)
            ReflectionHelpers.getStaticField<androidx.compose.runtime.MutableState<FaceCompute.Report?>>(
                FaceCompute::class.java, "last\$delegate"
            ).value = oldLast
            FaceCompute.setMode(context, oldMode)
            prefs.edit().putString("faceCompute", modePref).putString("faceGpuFailed", failurePref).apply()
            FaceCompute.init(context)
            if (::stage.isInitialized) stage.close()
            Film.reset()
        }
    }

    private fun call(op: String, vararg args: Pair<String, Any?>): JSONObject {
        val a = k75Json("op" to op, "clip" to 100L, *args)
        val reply = K75BridgeCalls.function("analysis", JSONObject::class.java).invoke(McpBridge, a) as JSONArray
        return JSONObject(reply.getJSONObject(0).getString("text"))
    }

    private fun title(at: Double = 0.5): Long {
        val title = Clip(998L, "Sign", ClipKind.TITLE, 0, at.toFloat(), 1f, 0f, 2f, 0)
        stage.state.applyEngine(stage.state.clips + title, false, false)
        return title.id
    }

    private fun complete(key: String) {
        until("finished $key") { call("status").getJSONObject(key).isNull("target") }
        val finished = call("status").getJSONObject(key)
        assertTrue(finished.isNull("progress"))
        assertFalse(finished.isNull("message"))
        assertAllClosed()
    }

    @Test fun trackedWindowOnlyChangesTheRequestedNode() {
        val other = GradeNode(1, contrast = 1.2f)
        gs.set(100, ClipGrade(nodes = listOf(other, GradeNode(2))))
        val start = call("window", "node" to 2).getJSONObject("window")
        assertEquals((100L to 2).toString(), start.getString("target"))
        assertEquals(0.0, start.getDouble("progress"), 0.0)
        complete("window")
        assertEquals(other, gs.of(100).nodes.first())
        val win = gs.of(100).nodes.last().win
        assertTrue(win.on)
        assertNotNull(win.track)
    }

    @Test fun existingWindowKeepsItsShape() {
        val win = Window(shape = 2, rx = 0.12f, ry = 0.14f)
        gs.set(100, ClipGrade(nodes = listOf(GradeNode(1, win = win))))
        call("window", "at" to 1.0)
        complete("window")
        val result = gs.of(100).nodes.single().win
        assertNotNull(result.track)
        assertEquals(win, result.copy(track = null))
    }

    @Test fun trackingBuildsAMaskForAPlainClip() {
        assertNull(gs.of(100).layer)
        val start = call("mask").getJSONObject("mask")
        assertEquals("100", start.getString("target"))
        complete("mask")
        val keys = gs.of(100).layer!!.mask!!.keys
        assertTrue(keys.isNotEmpty() && keys.all { it.tracked })
    }

    @Test fun existingMaskKeepsItsLookAndFollowsBothWays() {
        val mask = LayerMask(cx = 0.5f, cy = 0.5f, w = 0.2f, h = 0.3f, invert = true)
        gs.set(100, ClipGrade(layer = LayerFx(mask = mask)))
        call("mask")
        complete("mask")
        val result = gs.of(100).layer!!.mask!!
        assertTrue(result.invert)
        assertEquals(0.3f, result.at(0.0).cx, 0.02f)
        assertEquals(0.7f, result.at(2.0).cx, 0.02f)
    }

    @Test fun cancelledMaskKeepsTheOriginalAndReleasesItsDecoder() {
        val mask = LayerMask(invert = true)
        gs.set(100, ClipGrade(layer = LayerFx(mask = mask)))
        Film.gateAt = 36
        call("mask")
        until("decoder paused") { Film.reached.count == 0L }
        call("cancel")
        Film.open.countDown()
        complete("mask")
        assertEquals(mask, gs.of(100).layer!!.mask)
        assertFalse(MaskTrackService.done)
    }

    @Test fun pinStatusIsFalseUntilAllFourCornersHaveLanded() {
        val id = title()
        film { t -> listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (x, y) ->
            box(0.5 + x * 0.14 + 0.1 * (t - 1), 0.5 + y * 0.14)
        } }
        val started = call("pin", "title" to id)
        assertEquals(id.toString(), started.getJSONObject("pin").getString("target"))
        assertFalse(started.getJSONObject("pins").getBoolean(id.toString()))
        complete("pin")
        assertTrue(call("status").getJSONObject("pins").getBoolean(id.toString()))
        assertEquals(100L, gs.pins.getValue(id).track!!.clip)
    }

    @Test fun cancellingARetrackDoesNotReplaceExistingCorners() {
        val id = title()
        val pin = CornerPin(floatArrayOf(0.2f, 0.2f, 0.6f, 0.2f, 0.6f, 0.6f, 0.2f, 0.6f))
        gs.setPin(id, pin)
        Film.gateAt = 36
        call("pin", "title" to id)
        until("first corner started") { Film.reached.count == 0L }
        call("cancel")
        Film.open.countDown()
        complete("pin")
        assertSame(pin, gs.pins[id])
        assertFalse(call("status").getJSONObject("pins").getBoolean(id.toString()))
    }

    @Test fun invalidRequestsAreReportedWithoutStartingJobs() {
        val id = title(3.0)
        fun refused(reason: String, op: String, vararg args: Pair<String, Any?>) {
            val failure = runCatching { call(op, *args) }.exceptionOrNull()
            assertTrue(reason, generateSequence(failure) { it.cause }.any { it.message?.contains(reason) == true })
        }
        refused("no overlap", "pin", "title" to id)
        refused("no node", "window", "node" to 9)
        refused("op:", "unknown")
        refused("isn't a video clip", "mask", "clip" to 404L)
        assertTrue(stage.keys().isEmpty() && stage.undoSteps().isEmpty())
        assertTrue(gs.grades.isEmpty() && gs.pins.isEmpty())
        for (key in listOf("window", "mask", "pin")) assertTrue(call("status").getJSONObject(key).isNull("target"))
    }

    @Test fun followingThePersonFromTheBridgeWritesTheTrackedMotion() {
        val walk = { t: Double -> 0.55 + 0.1 * t }
        film { t -> listOf(box(0.2, 0.5, 0.06, 0.3), box(walk(t), 0.5, 0.06, 0.3)) }
        call("follow_look", "at" to 0.0)
        until("found persons") { !FollowPerson.looking }
        val found = call("status").getJSONObject("follow")
        assertEquals(2, found.getInt("persons"))
        assertEquals("100", found.getString("target"))
        assertTrue(stage.keys().isEmpty() && stage.undoSteps().isEmpty())
        call("follow")
        until("follow finished") { FollowPerson.progress == null }
        stage.assertFramed("walking person", 100, face = walk)
        assertEquals(listOf(Str.t(R.string.followperson_title)), stage.undoSteps())
        val result = call("status").getJSONObject("follow")
        assertEquals(Str.t(R.string.followperson_done, stage.keys().size), result.getString("message"))
    }

    @Test fun automaticReframingReportsTheCpuRunAndWritesOneStep() {
        call("compute", "mode" to "cpu")
        assertTrue(stage.keys().isEmpty() && stage.undoSteps().isEmpty())
        call("reframe")
        until("framed") { AutoReframe.target == null }
        stage.assertFramed("face", 100) { t -> 0.3 + 0.2 * t }
        assertEquals(listOf(Str.t(R.string.reframe_undo)), stage.undoSteps())
        val result = call("status")
        assertEquals(Str.t(R.string.reframe_done, stage.keys().size), result.getJSONObject("reframe").getString("message"))
        val stats = result.getJSONObject("face").getJSONObject("last")
        assertEquals("CPU", stats.getString("path"))
        assertTrue(stats.isNull("fellBack"))
        assertEquals("done", stats.getString("outcome"))
        assertTrue(stats.getInt("found") in 1..stats.getInt("frames"))
    }

    @Test fun diagnosticComputeSettingsRoundTrip() {
        val result = call("compute", "mode" to "cpu", "fault" to "run:3", "faces" to true)
        assertEquals("cpu", result.getJSONObject("face").getString("mode"))
        assertEquals("run:3", result.getJSONObject("face").getString("fault"))
        assertTrue(WindowTracker.faces)
        val cleared = call("compute", "mode" to "auto", "fault" to "none")
        assertEquals("auto", cleared.getJSONObject("face").getString("mode"))
        assertTrue(cleared.getJSONObject("face").isNull("fault"))
        assertTrue(WindowTracker.faces)
    }
}
