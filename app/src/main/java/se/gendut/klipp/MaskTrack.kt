package se.gendut.klipp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey
import se.gendut.klipp.engine.WindowTracker

/**
 * Tracking for the layer mask: the mask follows an object through the clip and the track becomes keyframes (position
 * and size, as few as needed – see [MaskKey.fromTrack]) that can then be edited by hand. Same tracker as the windows
 * ([WindowTracker]); while it runs, the mask follows along in the image and the playhead follows the frame being tracked.
 */
object MaskTrackService {
    var progress by mutableStateOf<Float?>(null)
        private set
    /** The clip being tracked right now. */
    var target by mutableStateOf<Long?>(null)
        private set
    var message by mutableStateOf<String?>(null)
    /** The clip that [message] refers to. */
    var lastClip by mutableStateOf<Long?>(null)
        private set
    /** [message] reports a finished track (its keyframes): hidden again once they are gone (undo, cleared). */
    var done by mutableStateOf(false)
        private set
    private val scope = kotlinx.coroutines.MainScope()
    private var job by mutableStateOf<kotlinx.coroutines.Job?>(null)

    /**
     * Track the mask in clip [c] from the frame at [playhead] (timeline seconds) forward and backward through the whole
     * clip. The mask as it appears at the playhead is the starting point. [follow] moves the playhead to the frame being tracked.
     */
    @OptIn(kotlinx.coroutines.DelicateCoroutinesApi::class)
    fun start(ctx: Context, gs: GradeState, c: ColorClip, playhead: Float, follow: ((Float) -> Unit)? = null) {
        lastClip = c.id
        val uri = c.uri ?: run { message = Str.t(R.string.masktrack_file_missing); return }
        if (c.hold != null) { message = Str.t(R.string.masktrack_freeze_frame); return }
        val mask0 = gs.shown(c.id)?.layer?.mask ?: return
        cancel()
        val lo = c.srcIn
        val hi = c.srcIn + (c.end - c.start) * kotlin.math.abs(c.speed)
        val ref = c.srcAt(playhead).coerceIn(lo, hi)
        val base = mask0.at(ref)
        // (the mask lies on the stabilized picture, the tracker looks at the file: there and back again – see MaskOnStab)
        val stab = gs.of(c.id).stab?.takeIf { it.path.size > 0 }
        target = c.id
        lastClip = c.id
        progress = 0f
        message = null
        done = false
        val samples = java.util.concurrent.ConcurrentLinkedQueue<WindowTracker.Sample>()
        val fwd = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        val bwd = java.util.concurrent.atomic.AtomicReference<Double?>(null)
        // keyframes from a (partial) track, applied to the mask as it is now (shape and feather may have changed)
        fun withTrack(track: se.gendut.klipp.engine.WindowTrack): LayerMask? {
            // A late drag may still show the old mask after it was removed from the saved layer.
            if (gs.of(c.id).layer?.mask == null) return null
            val cur = gs.shown(c.id)?.layer?.mask ?: return null
            return cur.replaceKeys(lo, hi, MaskKey.fromTrack(track.withSmooth(SMOOTH), base, lo, hi))
        }
        val sized = WindowTracker.followSize
        var onStab: se.gendut.klipp.engine.MaskOnStab? = null
        // (the project's grades the mask is in: the track – and its preview, and the playhead following it – only there,
        // on this clip; see GradeState.stillSame)
        val session = gs.session
        // Even cancellation before the first dispatch must run the cleanup.
        job = scope.launch(start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            // (this job: a later one replaces it – what it says at its end or late is said only while it is still the job, F108)
            val self = coroutineContext.job
            fun ours() = job === self
            var previewToken: Int? = null
            // progress in the image: the mask follows the track so far, a few times per second
            val ticker = launch {
                var lastF: Double? = null
                var stall = 0
                while (true) {
                    kotlinx.coroutines.delay(200)
                    val sorted = samples.toList().sortedBy { it.t }
                    if (sorted.isEmpty()) continue
                    val part = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { runCatching { WindowTracker.merge(sorted).let { onStab?.shown(it, sized) ?: it } }.getOrNull() }
                    if (!gs.stillSame(session, c)) continue
                    part?.let { withTrack(it) }?.let { m ->
                        if (gs.publishLive(session, c) { g -> g.layer?.let { l -> g.copy(layer = l.copy(mask = m)) } })
                            previewToken = gs.liveToken
                    }
                    // forward first, then backward (forward counts as done once it has stalled a couple of times)
                    val f = fwd.get(); val b = bwd.get()
                    stall = if (f == lastF) stall + 1 else 0
                    lastF = f
                    (if (f != null && stall < 2) f else b ?: f)?.let { t -> follow?.invoke(c.timelineAt(t)) }
                }
            }
            try {
                coroutineContext.ensureActive()
                val t0 = System.nanoTime()
                if (stab != null) onStab = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val aspect = StabService.aspectOf(ctx, uri) ?: (16f / 9f)
                    stab.zoom(aspect)
                    se.gendut.klipp.engine.MaskOnStab(stab, aspect, base.cx, base.cy, ref)
                }
                val at = onStab
                val zoomed = at?.scaleAtRef ?: 1f
                val win = se.gendut.klipp.engine.Window(
                    shape = if (base.shape == LayerMask.RECT) 2 else 1, cx = at?.srcX ?: base.cx, cy = at?.srcY ?: base.cy,
                    rx = (base.w / 2 / zoomed).coerceIn(0.01f, 0.5f), ry = (base.h / 2 / zoomed).coerceIn(0.01f, 0.5f),
                )
                val track = WindowTracker.track(ctx, uri, ref, lo, hi, win, { p -> scope.launch { if (ours() && self.isActive) progress = p } },
                    onSample = { smp ->
                        samples += smp
                        if (smp.t >= ref) fwd.set(smp.t) else bwd.set(smp.t)
                    }, onRestart = { samples.clear(); fwd.set(null); bwd.set(null) }).let { at?.shown(it, sized) ?: it }
                ticker.cancel()
                coroutineContext.ensureActive()
                // (another project's clip with the same number, or another clip under it after an Undo: not this one's track)
                if (!gs.stillSame(session, c)) { message = Str.t(R.string.analysis_not_kept); return@launch }
                val m = withTrack(track) ?: return@launch
                // one undo step for the whole track
                gs.publish(session, c) { g -> g.layer?.let { l -> g.copy(layer = l.copy(mask = m)) } }
                follow?.invoke(playhead)
                val secs = (System.nanoTime() - t0) / 1e9
                val n = m.keys.count { it.t >= lo - 1e-6 && it.t <= hi + 1e-6 }
                done = true
                message = Str.p(R.plurals.masktrack_done, n, track.end - track.t0, secs, n) +
                    (if (track.weak > 0) " · " + Str.p(R.plurals.masktrack_weak_frames, track.weak, track.weak) else "")
            } catch (e: kotlinx.coroutines.CancellationException) {
                if (ours()) message = Str.t(if (left === coroutineContext.job) R.string.analysis_left_project else R.string.masktrack_canceled)
                throw e
            } catch (e: Throwable) {
                if (ours()) message = Str.t(R.string.masktrack_failed, e.message ?: e.javaClass.simpleName)
            } finally {
                ticker.cancel()
                // An edit that began after our last preview owns its own timeout.
                if (previewToken == gs.liveToken)
                    scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { gs.endLive() }
                if (ours()) { job = null; progress = null; target = null }
            }
        }
    }

    fun cancel() { job?.cancel() }

    /** A delayed tap belongs to the run the button showed, even after a restart on the same clip. */
    internal fun cancelAction(): () -> Unit {
        val shown = job
        return { if (job === shown) shown?.cancel() }
    }

    /** The tracking stopped by [leave] (its message says why). */
    private var left: kotlinx.coroutines.Job? = null

    /** The project is being left: a tracking running for it stops, and the last one's message (of a clip number) goes. */
    fun leave() {
        message = null
        done = false
        lastClip = null
        job?.let { left = it; it.cancel() }
    }

    /** Tracking smoothing (same as the windows' default). */
    private const val SMOOTH = 0.3f
}

/** Timeline time (s) for source time [src] in the clip (inverse of srcAt; clamped to the clip). */
fun ColorClip.timelineAt(src: Double): Float {
    if (hold != null) return start
    val rel = (src - srcIn) / kotlin.math.abs(speed).coerceAtLeast(1e-6)
    return (if (reverse) end - rel else start + rel).toFloat().coerceIn(start, end)
}
