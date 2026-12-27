package se.gendut.klipp

import android.content.Context
import android.net.Uri
import android.os.Looper
import android.system.Os
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.robolectric.Shadows.shadowOf
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.ProjectFit
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.SourceIds
import se.gendut.klipp.engine.TICKS_PER_SECOND
import java.time.Duration
import kotlin.math.abs

/** A clip as the engine tells of it. */
internal class StageClip(
    val id: Long, val item: Long = 1, val start: Double = 0.0, val duration: Double = 2.0, val sourceIn: Double = 0.0,
    val speed: Double = 1.0, val reverse: Boolean = false, val hold: Double? = null,
)

/**
 * What a [ProjectController] sets for the whole app, as it was when this was made (the same as [ProjectCoverageFixture]
 * keeps, less the save faults, which are not touched here).
 */
internal class ControllerGlobals {
    private val env = listOf("TMPDIR", "HOME").associateWith { n -> runCatching { Os.getenv(n) }.getOrNull() ?: System.getenv(n) }
    private val fps = projectFps
    private val fill = ProjectFit.fill
    private val reversals = Reversals.onMessage
    private val streams = AudioStreams.onMessage
    private val proRes = ProRes.onMessage
    private val proResChange = ProRes.onChange
    private val unknown = ChannelLayouts.onUnknown
    private val source = SourceIds.onProjectSource
    private val relink = McrawStore.relink
    private val has = McrawStore.has
    private val remove = McrawStore.remove
    private val kick = McrawStore.kick

    fun putBack() {
        for ((n, v) in env) runCatching { if (v != null) Os.setenv(n, v, true) else Os.unsetenv(n) }
        projectFps = fps
        ProjectFit.fill = fill
        Reversals.onMessage = reversals
        AudioStreams.onMessage = streams
        ProRes.onMessage = proRes
        ProRes.onChange = proResChange
        ChannelLayouts.onUnknown = unknown
        SourceIds.onProjectSource = source
        McrawStore.relink = relink
        McrawStore.has = has
        McrawStore.remove = remove
        McrawStore.kick = kick
    }

    companion object {
        /** All of it but the environment as it is now, by name. */
        fun now(): Map<String, Any?> = mapOf(
            "projectFps" to projectFps, "ProjectFit.fill" to ProjectFit.fill,
            "Reversals.onMessage" to Reversals.onMessage, "AudioStreams.onMessage" to AudioStreams.onMessage,
            "ProRes.onMessage" to ProRes.onMessage, "ProRes.onChange" to ProRes.onChange,
            "ChannelLayouts.onUnknown" to ChannelLayouts.onUnknown, "SourceIds.onProjectSource" to SourceIds.onProjectSource,
            "McrawStore.relink" to McrawStore.relink, "McrawStore.has" to McrawStore.has,
            "McrawStore.remove" to McrawStore.remove, "McrawStore.kick" to McrawStore.kick,
        )
    }
}

/**
 * A real [ProjectController] over a stand-in engine that notes its commands, with the synthetic film ([Film]) as its
 * media: the analyses run as in the app – their own scopes and threads – and what they ask of the engine is read back.
 */
internal class TrackCoverageStage(private val fps: Double = 30.0, private val width: Int = 1080, private val height: Int = 1920, vararg clips: StageClip) {
    // (first: before the controller sets its own)
    private val globals = ControllerGlobals()
    private var closed = false
    val ctx: Context = ApplicationProvider.getApplicationContext()
    val state = EditorState(emptyList())
    private val work = SupervisorJob()
    private val scope = CoroutineScope(work + Dispatchers.Main)
    val controller: ProjectController

    init {
        Film.snapshot = project(clips.toList())
        controller = try {
            ProjectController(ctx, state, scope) {}
        } catch (e: Throwable) {
            work.cancel()
            globals.putBack()
            throw e
        }
        // (a stage that never got ready is never handed to the test that would close it)
        try {
            for (c in clips) link(c.item, newFile())
            read()
        } catch (e: Throwable) {
            runCatching { close() }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    private fun project(clips: List<StageClip>): String {
        val list = JSONArray()
        for (c in clips) list.put(JSONObject().put("id", c.id).put("item", c.item).put("name", "clip ${c.id}").put("start", c.start)
            .put("duration", c.duration).put("sourceIn", c.sourceIn).put("speed", c.speed).put("reverse", c.reverse).apply { c.hold?.let { put("hold", it) } })
        fun track(id: Long, name: String, on: JSONArray) = JSONArray().put(JSONObject().put("id", id).put("name", name).put("clips", on))
        return JSONObject().put("fps", fps).put("playhead", 0.0).put("media", JSONArray()).put("sequence", JSONObject()
            .put("width", width).put("height", height).put("duration", clips.maxOfOrNull { it.start + it.duration } ?: 0.0)
            .put("video", track(10, "V1", list)).put("audio", track(20, "A1", JSONArray()))).toString()
    }

    /** The timeline as another edit left it. */
    fun edit(vararg clips: StageClip) { Film.snapshot = project(clips.toList()); read() }

    private fun read() {
        val job = scope.launch { controller.refresh(force = true) }
        until("the project is read") { job.isCompleted }
    }

    /** The file media item [item] plays; null = none. */
    fun link(item: Long, file: Uri?) {
        val uris = ReflectionHelpers.getField<MutableMap<Long, Uri>>(controller, "uris")
        if (file == null) uris.remove(item) else uris[item] = file
    }

    /** Another project was opened: its clips have the same numbers. */
    fun anotherProject() = ReflectionHelpers.setField(controller, "projectEpoch", controller.projectEpoch + 1)

    /** Closed once; what the controller set for the whole app is put back last, when nothing of its work can set it again. */
    fun close() {
        if (closed) return
        closed = true
        try {
            work.cancel()
            until("the controller's work ends") { work.isCompleted }
        } finally {
            try { controller.engine.close() } finally { globals.putBack() }
        }
    }

    // ------------------------------------------------------------------ what the engine was asked

    private fun commands(id: String) = synchronized(Film.commands) { Film.commands.filter { it[0] == id }.map { JSONObject(it[1]) } }
    private fun set(param: String) = commands("effects.setParam").filter { it.getString("param") == param }

    /** Clips whose motion was changed. */
    fun changed(): Set<Long> = commands("effects.setParam").map { it.getLong("clip") }.toSet()
    fun undoSteps(): List<String> = commands("klipp.endGroup").map { it.getString("label") }
    fun scales(): List<Double> = set("scale").map { it.getDouble("value") }
    /** The position's keyframes: (timeline seconds, x, y). */
    fun keys(): List<Triple<Double, Double, Double>> = set("position").map {
        assertTrue(it.getBoolean("keyframe"))
        val v = it.getJSONArray("value")
        Triple(it.getLong("time").toDouble() / TICKS_PER_SECOND, v.getDouble(0), v.getDouble(1))
    }

    /**
     * The picture the clip ends up with, all through it: it fills a portrait frame's width with no edge in sight, and
     * what is at [face] (fraction of the clip's width at a source time) stands in the frame's middle within [within] px.
     */
    fun assertFramed(name: String, clip: Long, within: Double = 45.0, face: (Double) -> Double) {
        val c = controller.find(clip)!!.first
        val scale = scales().single()
        assertEquals("$name: filled", 100.0 * height / (width * 9.0 / 16), scale, 0.01)
        val shown = width * scale / 100
        val keys = keys()
        assertTrue("$name: ${keys.size} keys", keys.size >= 2)
        assertTrue("$name: in time order", keys.zipWithNext().all { (a, b) -> a.first < b.first })
        for ((a, b) in keys.zipWithNext()) for (i in 0..8) {
            val t = a.first + (b.first - a.first) * i / 8
            val x = a.second + (b.second - a.second) * i / 8
            assertEquals("$name: the face at $t", width / 2.0, x + shown * (face(c.sourceAt(t)) - 0.5), within)
            assertTrue("$name: an edge shows at $t", x - shown / 2 <= 0.5 && x + shown / 2 >= width - 0.5)
            assertEquals("$name: the filled axis stands still", height / 2.0, a.third, 1e-3)
        }
    }

    companion object {
        private var files = 0
        /** A file no test has read before (stills and sizes are kept by address). */
        fun newFile(): Uri = Uri.parse("content://media/film/${++files}")

        fun reset(ctx: Context) {
            Film.reset()
            FaceCompute.setMode(ctx, FaceCompute.Mode.AUTO)
        }

        /** Runs the main thread's work until [done]; the work on other threads is waited for, never slept for. */
        fun until(what: String, done: () -> Boolean) {
            val main = shadowOf(Looper.getMainLooper())
            val end = System.nanoTime() + 30_000_000_000L
            while (true) {
                main.idle()
                if (done()) return
                if (System.nanoTime() > end) throw AssertionError("never came: $what")
                Thread.yield()
            }
        }

        /** The main thread's clock goes on by [ms]. */
        fun pass(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

        /** Every reader, decoder, picture and tracker opened has been let go. */
        fun assertAllClosed() {
            until("the file and its decoder let go") { Film.extractors.get() == 0 && Film.codecs.get() == 0 && Film.trackers.get() == 0 }
            assertEquals("pictures left open", 0, Film.images.get())
        }

        /** A light rectangle, [halfW] × [halfH] to each side of ([x], [y]). */
        fun box(x: Double, y: Double, halfW: Double = 0.05, halfH: Double = 0.09) = doubleArrayOf(x, y, halfW, halfH)

        /** What is in the picture at each source time. */
        fun film(at: (Double) -> List<DoubleArray>) {
            val fps = Film.fps
            Film.scene = TrackCoverageShadows.Scene { f -> at(f.toDouble() / fps).toTypedArray() }
        }

        fun near(a: Double, b: Double, by: Double) = abs(a - b) <= by
    }
}
