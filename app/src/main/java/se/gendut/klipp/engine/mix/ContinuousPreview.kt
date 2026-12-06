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
class ContinuousPreview(private val context: Context) {
    private val planner = Executors.newSingleThreadExecutor { Thread(it, "klipp-mix-plan").apply { isDaemon = true } }
    private val lock = Any()
    private var token: String? = null
    private var bus: LiveBus? = null
    private var version = 0L
    private var askedKey: String? = null
    private var asked = 0L
    private var readyKey: String? = null
    private var ready: MixPreview.Entry? = null

    /** What the preview plays and why: "off", "preparing", "continuous", or "old path: <reason>". */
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
        if (!ContinuousAudio.preview || token == null) { leaveLocked(); state = "off"; return null }
        if (token != this.token) { leaveLocked(); this.token = token; bus = LiveBus(token); version = 0 }
        val key = audioKey(s, uriOf, master)
        if (key != askedKey) {
            askedKey = key
            val n = ++asked
            state = "preparing"
            val b = bus!!
            planner.execute { prepare(n, key, s, uriOf, token, master, b) }
        }
        ready?.takeIf { readyKey == key }?.let { e -> ContinuousExport.Mix(e.uri, null, e.plan.totalFrames, e.plan.format.sampleRate) }
    }

    /** The project load is left: its mix stops and its live controls are dropped. */
    fun leave() = synchronized(lock) { leaveLocked() }

    /** The project load's live controls (step 6's live controls post here). */
    internal val live: LiveBus? get() = synchronized(lock) { bus }

    private fun leaveLocked() {
        token?.let { MixPreview.leave(it) }
        token = null; bus = null; ready = null; readyKey = null; askedKey = null; asked++
    }

    private fun prepare(n: Long, key: String, s: Snapshot, uriOf: (Long) -> Uri?, token: String, master: Float, bus: LiveBus) {
        val result = runCatching {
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
            val o = result.getOrElse { ContinuousOrder.Unsupported(it.message ?: it.javaClass.simpleName) }
            when (o) {
                is ContinuousOrder.Unsupported -> { ready = null; readyKey = key; state = "old path: ${o.reason}" }
                is ContinuousOrder.Ready -> {
                    version++
                    val plan = MixPlan(o.plan.format, o.plan.totalFrames, o.plan.tracks, o.plan.monoFold, version)
                    // (no drag is saved by a rebuild of the preview's own: the bus moves to the new plan, its overrides kept)
                    bus.commit(version, emptyMap())
                    ready = MixPreview.prepared(token, version, plan, bus)
                    readyKey = key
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
        planner.shutdownNow()
    }
}
