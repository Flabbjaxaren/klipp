package se.gendut.klipp.engine.mix

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import se.gendut.klipp.engine.AudioRenders
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.FrameSnap
import se.gendut.klipp.engine.MediaProbe
import se.gendut.klipp.engine.Reversals
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.playable
import java.util.concurrent.Executors

/*
 * F68 step 6: the preview player's continuous mix – its order planned off the main thread (the planner reads the files'
 * lengths), one per project load and audio state. A ready order is published to [MixPreview] and the player is rebuilt
 * with its one `klippmix://` item; until then, and for a project the core can't play, the preview plays the old way and
 * [state] says why (shown before the path is switched on for users).
 *
 * The project's load is its token ("<project id>#<load>"): a project left (another opened, closed, the player released)
 * stops its mix at once and drops its live controls; a new load starts with none.
 */
class ContinuousPreview internal constructor(
    private val context: Context,
    /** The switch (tests set their own). */
    private val enabled: () -> Boolean,
    /** The planner (tests inject failures). */
    private val planner: ((Snapshot, (Long) -> Uri?, Float, Context) -> ContinuousOrder)?,
) {
    constructor(context: Context) : this(context, { ContinuousAudio.preview }, null)
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "klipp-mix-plan").apply { isDaemon = true } }
    /** The order's planning failed (not a project the core can't play): the preview plays no sound, never the old way. */
    private var failedKey: String? = null
    private val lock = Any()
    private var token: String? = null
    private var bus: LiveBus? = null
    private var version = 0L
    private var askedKey: String? = null
    private var asked = 0L
    private var readyKey: String? = null
    private var ready: MixPreview.Entry? = null

    /**
     * What the preview plays and why: "off", "preparing", "continuous", "old path: <reason>" (a project the core can't play,
     * known before it plays), or "failed: <error>" (the planning failed: no sound, said – never the old path instead).
     */
    @Volatile var state: String = "off"
        private set(v) { field = v; lastState = v }

    companion object {
        /** Bumped when an order is ready or refused: the player is rebuilt (App watches it with the other revisions). */
        var revision by mutableIntStateOf(0)
            internal set
        /** The latest preview's [state] (the test bridge reads it). */
        @Volatile var lastState: String = "off"
            private set
    }

    /**
     * The ready mix for snapshot [s] of project load [token], or null (the old path: off, preparing, or refused – see
     * [state]). Called on the main thread at every update; asks for a new order when the audio changed.
     */
    fun update(s: Snapshot, uriOf: (Long) -> Uri?, token: String?, master: Float): ContinuousExport.Mix? = synchronized(lock) {
        if (!enabled() || token == null) { leaveLocked(); state = "off"; return null }
        if (token != this.token) { leaveLocked(); this.token = token; bus = LiveBus(token); version = 0 }
        val key = audioKey(s, uriOf, master)
        if (key != askedKey) {
            askedKey = key
            val n = ++asked
            state = "preparing"
            val b = bus!!
            worker.execute { prepare(n, key, s, uriOf, token, master, b) }
        }
        // (a failed planning: no sound at all rather than the old path)
        if (failedKey == key) return ContinuousExport.Mix(null, null, 0, 0)
        ready?.takeIf { readyKey == key }?.let { e -> ContinuousExport.Mix(e.uri, null, e.plan.totalFrames, e.plan.format.sampleRate) }
    }

    /**
     * Play starts before the playhead [playheadSec] (the composition player can't start just before a picture's or a
     * rendered piece's edge) with the player's seeks to [seeksMs], in this order: the mix plays out silence until the
     * playhead – its effects run from the start as ever, nothing before the playhead is heard. Only these seeks take it.
     */
    fun startBefore(seeksMs: List<Long>, playheadSec: Double) = synchronized(lock) {
        val e = ready ?: return
        e.holdUntil(seeksMs.map { it * 1000 }, SampleClock.frameAt(se.gendut.klipp.engine.secToTicks(playheadSec), e.plan.format.sampleRate))
    }

    /** The project load is left: its mix stops and its live controls are dropped. */
    fun leave() = synchronized(lock) { leaveLocked() }

    /** The project load's live controls (step 6's live controls post here). */
    internal val live: LiveBus? get() = synchronized(lock) { bus }

    private fun leaveLocked() {
        token?.let { MixPreview.leave(it) }
        token = null; bus = null; ready = null; readyKey = null; askedKey = null; failedKey = null; asked++
    }

    private fun prepare(n: Long, key: String, s: Snapshot, uriOf: (Long) -> Uri?, token: String, master: Float, bus: LiveBus) {
        val result = runCatching {
            planner?.let { return@runCatching it(s, uriOf, master, context) }
            val sp = FrameSnap.snapshot(s.playable(), uriOf)
            val rate = sp.sequence?.sampleRate?.takeIf { it > 0 } ?: 48_000
            val durs = sp.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
            ContinuousPlanner.plan(
                sp, rate, master,
                md = { MediaProbe.length(uriOf(it), durs[it]) },
                // (the preview's resolver, as the old preview's: a file still being checked plays as it is)
                resolve = { CompositionBuilder.playedPick(it, uriOf, strict = false) },
                source = { pick, start, speed, frames, fmt ->
                    val guard = DecodeGuard()
                    ClipAudioSource(MediaPcmDecoder(context, pick.uri, guard), start, speed, pick.picks, fmt, frames, guard)
                },
                chain = { effects, fmt -> NativeDsp.of(effects, fmt) },
                version = 0,
            )
        }
        synchronized(lock) {
            if (n != asked || token != this.token) return
            // what the core can't play is a decision made before (Unsupported; a reversed clip whose file is still being
            // made is one too, until it is ready); anything else thrown is a failure: said, no sound – not the old path
            val o = result.getOrElse { e ->
                if (e is PreparedSoundMissing) ContinuousOrder.Unsupported("${e.message} (yet)")
                else {
                    ready = null; readyKey = null; failedKey = key
                    state = "failed: ${e.javaClass.simpleName}: ${e.message}"
                    se.gendut.klipp.CrashReport.note("continuous preview: planning failed – ${e.stackTraceToString().take(1200)}")
                    null
                }
            }
            when (o) {
                null -> {}
                is ContinuousOrder.Unsupported -> { ready = null; readyKey = key; failedKey = null; state = "old path: ${o.reason}" }
                is ContinuousOrder.Ready -> {
                    version++
                    val plan = MixPlan(o.plan.format, o.plan.totalFrames, o.plan.tracks, o.plan.monoFold, version)
                    // (no drag is saved by a rebuild of the preview's own: the bus moves to the new plan, its overrides kept)
                    bus.commit(version, emptyMap())
                    ready = MixPreview.prepared(token, version, plan, bus)
                    readyKey = key; failedKey = null
                    state = if (plan.tracks.isEmpty()) "continuous (no sound)" else "continuous"
                }
            }
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { revision++ }
    }

    /** What the preview's audio depends on: the tracks and clips, the files they play and what is made of them. */
    private fun audioKey(s: Snapshot, uriOf: (Long) -> Uri?, master: Float): String {
        val q = s.sequence ?: return "none"
        val items = q.audio.flatMap { t -> t.clips.map { it.item } }.distinct().sorted()
        return buildString {
            append(q.audio).append('|').append(q.duration).append('|').append(q.sampleRate).append('|').append(master)
            append("|rev").append(Reversals.revision).append('/').append(AudioRenders.revision).append('/').append(AudioStreams.revision)
            for (i in items) append('|').append(i).append('=').append(uriOf(i))
        }
    }

    fun release() {
        leave()
        worker.shutdownNow()
    }
}
