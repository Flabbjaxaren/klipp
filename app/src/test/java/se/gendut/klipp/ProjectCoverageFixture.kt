package se.gendut.klipp

import android.content.Context
import android.system.Os
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.DisposableHandle
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import org.junit.rules.ExternalResource
import org.robolectric.RuntimeEnvironment
import org.robolectric.shadows.ShadowSystemClock
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.ChannelLayouts
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.McrawStore
import se.gendut.klipp.engine.ProRes
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.ProjectFit
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.SaveFaults
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.SourceIds
import java.io.File
import java.time.Duration
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.resume

/**
 * The test's own thread as the controller's main thread, with a clock that only moves when the test says so. Work done on
 * the engine's thread or for the disk is waited for as it comes back; a delay (the autosave's) never passes by itself.
 */
@OptIn(InternalCoroutinesApi::class)
class ProjectCoverageDispatcher : CoroutineDispatcher(), Delay {
    private class Timer(val at: Long, val sleeper: Boolean, val active: () -> Boolean, val fire: () -> Unit)

    private val queue = LinkedBlockingQueue<Runnable>()
    private val timers = CopyOnWriteArrayList<Timer>()
    private var now = 0L

    override fun dispatch(context: CoroutineContext, block: Runnable) { queue.put(block) }

    override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) {
        timers += Timer(now + timeMillis, true, { continuation.isActive }) { continuation.resume(Unit) }
    }

    override fun invokeOnTimeout(timeMillis: Long, block: Runnable, context: CoroutineContext): DisposableHandle {
        val t = Timer(now + timeMillis, false, { true }) { block.run() }
        timers += t
        return DisposableHandle { timers -= t }
    }

    /** Runs what is queued until every job in [root] is done or asleep on this clock. */
    fun settle(root: Job) {
        val limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            val next = queue.poll()
            if (next != null) { next.run(); continue }
            val asleep = timers.count { it.sleeper && it.active() }
            val left = root.children.filter { !it.isCompleted }.toList()
            if (left.size <= asleep && queue.isEmpty()) return
            check(System.nanoTime() < limit) { "still working after 30 s: $left" }
            queue.poll(5, TimeUnit.MILLISECONDS)?.run()
        }
    }

    fun advance(ms: Long, root: Job) {
        settle(root)
        val end = now + ms
        while (true) {
            val t = timers.filter { it.active() && it.at <= end }.minByOrNull { it.at } ?: break
            timers -= t
            pass(t.at - now)
            t.fire()
            settle(root)
        }
        pass(end - now)
    }

    private fun pass(ms: Long) {
        if (ms <= 0) return
        now += ms
        ShadowSystemClock.advanceBy(Duration.ofMillis(ms))
    }
}

/**
 * The real ProjectController and Engine over [ProjectCoverageMemoryEngine], with the project's files in the test's own
 * folder. A test class using it needs `@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])`.
 *
 * [run] makes changes and waits for them; [advance] lets time pass (autosaves); [restart] is a process death: nothing is
 * saved on the way out, and the next controller only has the files. After each test everything global that a controller
 * sets is put back, and a coroutine that crashed, a command the test engine doesn't know or an engine left open fails it.
 */
class ProjectCoverageFixture : ExternalResource() {
    val context: Context get() = RuntimeEnvironment.getApplication()
    val dir: File get() = File(context.filesDir, "projekt")
    val messages = CopyOnWriteArrayList<String>()
    lateinit var state: EditorState
        private set
    lateinit var controller: ProjectController
        private set
    /** The memory engine behind [controller]. */
    lateinit var engine: ProjectCoverageMemoryEngine
        private set

    private val crashes = CopyOnWriteArrayList<Throwable>()
    private val engines = ArrayList<ProjectCoverageMemoryEngine>()
    private var dispatcher = ProjectCoverageDispatcher()
    private var root: Job = SupervisorJob()
    private var closed = true
    private var putBack: () -> Unit = {}

    override fun before() {
        Str.init(context)
        ProjectCoverageEngines.reset()
        val env = listOf("TMPDIR", "HOME").associateWith { n -> runCatching { Os.getenv(n) }.getOrNull() ?: System.getenv(n) }
        val fps = projectFps
        val fill = ProjectFit.fill
        val faults = SaveFaults.enabled
        val reversals = Reversals.onMessage
        val streams = AudioStreams.onMessage
        val proRes = ProRes.onMessage
        val proResChange = ProRes.onChange
        val unknown = ChannelLayouts.onUnknown
        val project = SourceIds.onProjectSource
        val relink = McrawStore.relink
        val has = McrawStore.has
        val remove = McrawStore.remove
        val kick = McrawStore.kick
        putBack = {
            for ((n, v) in env) runCatching { if (v != null) Os.setenv(n, v, true) else Os.unsetenv(n) }
            projectFps = fps
            ProjectFit.fill = fill
            SaveFaults.clear()
            SaveFaults.enabled = faults
            Reversals.onMessage = reversals
            AudioStreams.onMessage = streams
            ProRes.onMessage = proRes
            ProRes.onChange = proResChange
            ChannelLayouts.onUnknown = unknown
            SourceIds.onProjectSource = project
            McrawStore.relink = relink
            McrawStore.has = has
            McrawStore.remove = remove
            McrawStore.kick = kick
        }
        ProjectFit.fill = false
        SaveFaults.enabled = true
        SaveFaults.clear()
        start()
    }

    override fun after() {
        try {
            kill()
        } finally {
            putBack()
        }
        val left = ProjectCoverageEngines.alive
        ProjectCoverageEngines.reset()
        val wrong = crashes.map { "crashed: ${it.stackTraceToString()}" } + engines.flatMap { it.gaps } + if (left > 0) listOf("$left engines left open") else emptyList()
        if (wrong.isNotEmpty()) throw AssertionError(wrong.joinToString("\n"))
    }

    private fun start() {
        dispatcher = ProjectCoverageDispatcher()
        root = SupervisorJob()
        state = EditorState(emptyList())
        controller = ProjectController(context, state, CoroutineScope(root + dispatcher + CoroutineExceptionHandler { _, e -> crashes += e })) { messages += it }
        engine = checkNotNull(ProjectCoverageEngines.latest) { "Engine's native functions weren't shadowed: is ProjectCoverageEngineShadow in the test's @Config?" }
        engines += engine
        closed = false
    }

    private fun kill() {
        if (closed) return
        closed = true
        root.cancel()
        dispatcher.settle(root)
        controller.close()
    }

    /** The process dies as it stands, and the app starts again. */
    fun restart() {
        kill()
        messages.clear()
        start()
    }

    /** The controller closed by the app itself; [finish] waits for what it left to do. */
    fun close(finish: () -> Unit) {
        closed = true
        controller.close()
        finish()
        root.cancel()
        dispatcher.settle(root)
    }

    /** [block]'s changes, done when it returns (an autosave they asked for still waits for [advance]). */
    fun run(block: ProjectController.() -> Unit) {
        controller.block()
        dispatcher.settle(root)
    }

    /** A suspending call on the controller, and its answer. */
    fun <T> call(block: suspend ProjectController.() -> T): T {
        var r: Result<T>? = null
        CoroutineScope(root + dispatcher).launch { r = runCatching { controller.block() } }
        dispatcher.settle(root)
        return checkNotNull(r).getOrThrow()
    }

    fun advance(ms: Long) = dispatcher.advance(ms, root)

    // ---------------------------------------------------------------- the project's files

    fun project(id: String) = File(dir, "$id.fcproj")
    fun side(id: String) = File(dir, "$id.media.json")

    /** Project [id] on disk as an earlier run left it: [ProjectCoverageFilm], or what [change] makes of it. */
    fun write(id: String, name: String = id, media: JSONArray = JSONArray(), change: (JSONObject) -> Unit = {}) {
        dir.mkdirs()
        project(id).writeText(ProjectCoverageFilm.file(ProjectCoverageFilm.content().also(change)))
        side(id).writeText(JSONObject().put("media", media).put("extra", JSONObject()).put("meta", JSONObject().put("name", name)).toString())
    }

    /** [ProjectCoverageFilm] written as "film" and opened, with no message left from it. */
    fun openFilm() {
        write("film", "Filmen")
        run { openProject("film") }
        check(controller.currentId == "film" && controller.snapshot.sequence != null) { "the film didn't open: $messages" }
        messages.clear()
    }

    /** Where clip [id] starts in the project file on disk (s); null when it isn't in it. */
    fun savedStart(project: String, id: Long): Double? {
        val q = JSONObject(project(project).readText()).getJSONObject(ProjectCoverageFilm.CONTENT).getJSONObject("sequence")
        for (kind in listOf("video", "audio")) for (t in 0 until q.getJSONArray(kind).length()) {
            val clips = q.getJSONArray(kind).getJSONObject(t).getJSONArray("clips")
            for (i in 0 until clips.length()) if (clips.getJSONObject(i).getLong("id") == id) return clips.getJSONObject(i).getDouble("start")
        }
        return null
    }

    // ---------------------------------------------------------------- the timeline as it is now

    val seq: SequenceSnap get() = checkNotNull(controller.snapshot.sequence)
    val steps: Int get() = controller.snapshot.undoIds.size
    fun ui(id: Long): Clip = state.clips.first { it.id == id }
    fun has(id: Long): Boolean = state.clips.any { it.id == id }
    fun clip(id: Long): ClipSnap = (seq.video + seq.audio).flatMap { it.clips }.first { it.id == id }
    fun caption(id: Long): UiCaption = state.captions.first { it.id == id }

    /** [block] is one undo step: taken back whole by one Undo and made again by one Redo. */
    fun oneStep(block: ProjectController.() -> Unit) {
        val before = seq
        val had = steps
        run(block)
        check(steps == had + 1) { "${steps - had} undo steps instead of one: ${engine.labels}, $messages" }
        val after = seq
        run { undo() }
        check(seq == before) { "undo didn't take all of it back:\n$before\n$seq" }
        run { redo() }
        check(seq == after) { "redo didn't make all of it again:\n$after\n$seq" }
    }

    /** [block] is refused: the timeline and its undo and redo steps are as before, and [message] is said. */
    fun refused(message: String, block: ProjectController.() -> Unit) {
        val before = seq
        val had = controller.snapshot.undoIds
        messages.clear()
        run(block)
        check(seq == before) { "half an edit was left:\n$before\n$seq" }
        check(controller.snapshot.undoIds == had && !controller.snapshot.canRedo) { "a step was left: ${engine.labels}" }
        check(messages.toList() == listOf(message)) { "said $messages, not $message" }
    }
}
