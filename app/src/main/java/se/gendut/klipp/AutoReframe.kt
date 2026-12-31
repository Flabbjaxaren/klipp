package se.gendut.klipp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.Reframe
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTracker
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * Auto reframe of one clip (see [Reframe]): the face nearest the middle is followed through the clip (face following),
 * then the clip is zoomed to fill the frame and panned so the face stays in the middle.
 */
object AutoReframe {
    var target by mutableStateOf<Long?>(null)
        private set
    var progress by mutableStateOf<Float?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    /** The clip [message] is about: the last reframe's, or the last refused one's. */
    var messageFor by mutableStateOf<Long?>(null)
        private set
    private val scope = kotlinx.coroutines.MainScope()
    /** (internal: tests) */
    internal var job: kotlinx.coroutines.Job? = null

    /** [notify]: the result also as a toast (started from the clip's menu, where the card isn't open). */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(ctx: Context, controller: ProjectController, clipId: Long, notify: ((String) -> Unit)? = null) {
        val (c, _, _) = controller.find(clipId) ?: return
        // (a freeze frame: one picture – nothing to follow; see AnalysisGuard.reframeBlocked)
        AnalysisGuard.reframeBlocked(c.hold)?.let { why -> refuse(why, notify, clipId); return }
        val uri = controller.uriOf(c.item) ?: run { fileMissing(clipId, notify); return }
        // (the project load and the clip as they are now: the keyframes land only there – see applyReframe)
        val epoch = controller.projectEpoch
        val file = controller.sourceFileOf(c.item)
        cancel()
        target = clipId
        messageFor = clipId
        progress = 0f
        message = null
        // Run cleanup even when cancelled before the first dispatch.
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self
            try {
                self.ensureActive()
                val speed = kotlin.math.abs(c.speed).coerceAtLeast(0.01)
                val lo = c.sourceIn; val hi = c.sourceIn + c.duration * speed
                val aspect = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { StabService.aspectOf(ctx, uri) }
                    ?: error(Str.t(R.string.reframe_no_picture))
                val centers = java.util.concurrent.ConcurrentLinkedQueue<Triple<Double, Float, Float>>()
                // the window covers the whole picture: the face nearest its middle is the one followed
                WindowTracker.track(ctx, uri, lo, lo, hi, Window(shape = 2, cx = 0.5f, cy = 0.5f, rx = 0.5f, ry = 0.5f),
                    { p -> scope.launch { if (ours() && self.isActive) progress = p } }, onSample = { s ->
                        val pts = s.pts
                        // (the frame at the clip's end is the next clip's: its face would pull the pan's end)
                        if (s.q > 0f && pts != null && pts.size >= 10 && Reframe.inClip(s.t, hi)) {
                            var x = 0f; var y = 0f
                            for (i in 0 until 5) { x += pts[2 * i]; y += pts[2 * i + 1] }
                            centers += Triple(s.t, x / 5, y / 5)
                        }
                    }, onRestart = { centers.clear() }, forwardOnly = true, face = true)
                self.ensureActive()
                val snapshot = controller.snapshot
                val q = snapshot.sequence ?: return@launch
                val plan = Reframe.plan(centers.toList(), aspect, q.width, q.height, c::keyTimeAt,
                    tolerance = (minOf(q.width, q.height) / 1080.0).coerceIn(0.5, 2.0),
                    anchorEnds = true, projectFps = snapshot.fps)
                    ?: error(Str.t(R.string.reframe_no_face))
                // (another project was opened, or the clip was moved, retimed or relinked meanwhile: the keyframes would not fit it)
                if (!controller.applyReframe(clipId, plan, epoch = epoch, expect = c, file = file)) {
                    if (ours()) {
                        message = Str.t(R.string.analysis_not_kept)
                        notify?.invoke(message!!)
                    }
                    return@launch
                }
                if (ours()) {
                    message = Str.t(R.string.reframe_done, plan.keys.size)
                    notify?.invoke(message!!)
                }
            } catch (e: Throwable) {
                val cancelled = e is kotlinx.coroutines.CancellationException
                if (ours()) {
                    if (cancelled || !self.isActive) {
                        message = Str.t(if (left === self) R.string.analysis_left_project else R.string.masktrack_canceled)
                    } else {
                        message = Str.t(R.string.reframe_failed, e.message ?: e.javaClass.simpleName)
                        notify?.invoke(message!!)
                    }
                }
                if (cancelled) throw e
                self.ensureActive()
            } finally {
                if (ours()) { job = null; progress = null; target = null }
            }
        }
        // (after the assignment: a callback that cancels or starts again meets this job)
        notify?.invoke(Str.t(R.string.reframe_working))
    }

    fun cancel() { job?.cancel() }

    /**
     * A start refused for [why] (a freeze frame). A reframe running on another clip is left to finish: it was stopped
     * here, and its "Stopped" then took the reason's place. While it runs, the reason is only told ([notify]); its card
     * keeps its progress, and its own message comes when it ends.
     */
    internal fun refuse(why: String, notify: ((String) -> Unit)?, clipId: Long) {
        if (job?.isActive != true) {
            job = null; target = null; progress = null
            message = why; messageFor = clipId
        }
        notify?.invoke(why)
    }

    /**
     * A start on [clipId], whose file isn't there: refused as a freeze frame is ([refuse]) – while another clip's
     * reframe runs, its card keeps its own result coming, and this clip's doesn't show that result as its own. Started
     * from the dock ([notify]: a toast), it is said there too (M10: nothing was said – the card isn't open there).
     */
    internal fun fileMissing(clipId: Long, notify: ((String) -> Unit)? = null) = refuse(Str.t(R.string.masktrack_file_missing), notify, clipId)

    /** The reframe stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /** The project is being left: a reframe running for it stops, and the last one's message goes. */
    fun leave() {
        message = null
        job?.let { left = it; cancel() }
    }
}
