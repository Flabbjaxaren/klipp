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
    /** The ready order's structure (its audio without the effects' values) and its values (target → value). */
    private var readyStruct: String? = null
    private var readyValues: Map<Any, Double> = emptyMap()
    /** The structures asked for, one per order: a new one is a new address (the player rebuilt). */
    private var gen = 0L

    // ---- live controls (F32, design 2.6)
    /** Per target, the sequence number of the change overriding it now (none once reverted or saved). */
    private val overriding = HashMap<Any, Long>()
    /** A dragged value being saved: the change saved and the value written. A plan holding that value commits it. */
    private class Saving(val seq: Long, val value: Double)
    private val savings = HashMap<Any, Saving>()
    /** The clip whose level is dragged now (one at a time, as [se.gendut.klipp.engine.LiveLevel]). */
    private var levelClip: Long? = null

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
        val key = audioKey(s, uriOf, master, values = true)
        val struct = audioKey(s, uriOf, master, values = false)
        // (only effects' values changed: the ready order plays on – the live controls have the values – while the new
        // plan is made, and takes it in place)
        val valuesOnly = ready != null && readyStruct == struct
        if (key != askedKey) {
            askedKey = key
            val n = ++asked
            if (!valuesOnly) state = "preparing"
            val b = bus!!
            worker.execute { prepare(n, key, struct, s, uriOf, token, master, b) }
        }
        // (a failed planning: no sound at all rather than the old path)
        if (failedKey == key) return ContinuousExport.Mix(null, null, 0, 0)
        ready?.takeIf { readyKey == key || valuesOnly }?.let { e -> ContinuousExport.Mix(e.uri, null, e.plan.totalFrames, e.plan.format.sampleRate) }
    }

    /**
     * A live control dragged (an effect's slider, a clip's or a track's rack): [registryKey] is the old path's key – a
     * clip's id, or a track's [se.gendut.klipp.engine.FxRegistry.trackKey]. [value] null: the drag called off – open
     * chains get back what they had, chains opened later the plan's value.
     */
    fun liveParam(registryKey: Long, effect: Int, param: String, value: Double?) = synchronized(lock) {
        val b = bus ?: return
        val track = registryKey < 0
        val c = LiveChange.Param(b.project, if (track) -1L - registryKey else registryKey, effect, param, value?.toFloat(), track)
        posted(c, b.post(c))
    }

    /** A clip's level dragged [db] from its own (the slider, the volume line); null clip or dB: no clip dragged. */
    fun liveLevel(clip: Long?, db: Float?) = synchronized(lock) {
        val b = bus ?: return
        val was = levelClip
        if (was != null && was != clip) { val c = LiveChange.Level(b.project, was, null); posted(c, b.post(c)) }
        levelClip = if (clip != null && db != null) clip else null
        if (clip == null) return
        val c = LiveChange.Level(b.project, clip, db?.let { Math.pow(10.0, it / 20.0).toFloat() })
        posted(c, b.post(c))
    }

    private fun posted(c: LiveChange, n: Long) { if (n < 0) return; if (c.reverts) overriding.remove(c.target) else overriding[c.target] = n }

    /**
     * Dragged values are saved ([values]: param → value written, of effect [effect] of [registryKey]'s rack): each is
     * the change overriding it now – the plan that holds the value commits that very change (design 2.6), a newer drag
     * stays an override.
     */
    fun saving(registryKey: Long, effect: Int, values: Map<String, Double>) = synchronized(lock) {
        val track = registryKey < 0
        val key = if (track) -1L - registryKey else registryKey
        for ((prm, v) in values) {
            val t = LiveChange.Param("", key, effect, prm, null, track).target
            overriding[t]?.let { savings[t] = Saving(it, v) }
        }
    }

    /** A clip's dragged level is saved as [db] (its level): the plan holding it commits the drag. */
    fun levelSaving(clip: Long, db: Float) = synchronized(lock) {
        val t = LiveChange.Level("", clip, null).target
        overriding[t]?.let { savings[t] = Saving(it, db.toDouble()) }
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
        readyStruct = null; readyValues = emptyMap(); overriding.clear(); savings.clear(); levelClip = null
    }

    private fun prepare(n: Long, key: String, struct: String, s: Snapshot, uriOf: (Long) -> Uri?, token: String, master: Float, bus: LiveBus) {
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
                is ContinuousOrder.Unsupported -> { ready = null; readyStruct = null; readyKey = key; failedKey = null; state = "old path: ${o.reason}" }
                is ContinuousOrder.Ready -> {
                    version++
                    val plan = MixPlan(o.plan.format, o.plan.totalFrames, o.plan.tracks, o.plan.monoFold, version)
                    val values = valuesOf(s)
                    // the drags this plan saved: each saving whose value the plan holds – its very change (a saving the
                    // engine hasn't written into the snapshot yet waits for the next plan)
                    val saved = HashMap<Any, Long>()
                    for ((t, sv) in savings.entries.toList()) {
                        val v = values[t] ?: continue
                        if (same(v, sv.value)) { saved[t] = sv.seq; savings.remove(t) }
                    }
                    val old = ready
                    if (old != null && !old.isClosed && readyStruct == struct && old.plan.totalFrames == plan.totalFrames && old.plan.format == plan.format) {
                        // only values changed: the order takes the plan in place (no new address, no rebuild). A value
                        // changed with no live control dragging it (undo, a toggle, another device) is posted to the
                        // playing session and committed with the plan – as the old path's chains get the engine's values
                        for ((t, v) in values) {
                            if (t in saved || overriding[t] != null || t !is List<*>) continue
                            val was = readyValues[t]
                            if (was != null && same(was, v)) continue
                            val c = LiveChange.Param(bus.project, t[1] as Long, t[2] as Int, t[3] as String, v.toFloat(), t[0] as Boolean)
                            saved[t] = bus.post(c)
                        }
                        old.swap(plan) { bus.commit(version, saved) }
                    } else {
                        bus.commit(version, saved)
                        ready = MixPreview.prepared(token, ++gen, plan, bus)
                    }
                    // (a saved change no longer overrides; a newer drag of the same target does)
                    for ((t, upTo) in saved) overriding[t]?.let { if (it <= upTo) overriding.remove(t) }
                    readyKey = key; readyStruct = struct; readyValues = values; failedKey = null
                    state = if (plan.tracks.isEmpty()) "continuous (no sound)" else "continuous"
                }
            }
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { revision++ }
    }

    /**
     * What the preview's audio depends on: the tracks and clips, the files they play and what is made of them; without
     * [values], its structure – the effects' values left out (as the old path's player key leaves them out: they change
     * live in the chains).
     */
    private fun audioKey(s: Snapshot, uriOf: (Long) -> Uri?, master: Float, values: Boolean): String {
        val q = s.sequence ?: return "none"
        val items = q.audio.flatMap { t -> t.clips.map { it.item } }.distinct().sorted()
        val audio = if (values) q.audio else q.audio.map { t ->
            t.copy(afx = t.afx.map { it.copy(params = emptyMap()) }, clips = t.clips.map { c -> c.copy(afx = c.afx.map { it.copy(params = emptyMap()) }) })
        }
        return buildString {
            append(audio).append('|').append(q.duration).append('|').append(q.sampleRate).append('|').append(master)
            append("|rev").append(Reversals.revision).append('/').append(AudioRenders.revision).append('/').append(AudioStreams.revision)
            for (i in items) append('|').append(i).append('=').append(uriOf(i))
        }
    }

    /** The live controls' targets and their values in [s]: the effects' parameters (clips' and tracks') and clip levels. */
    private fun valuesOf(s: Snapshot): Map<Any, Double> {
        val m = HashMap<Any, Double>()
        for (t in s.sequence?.audio.orEmpty()) {
            for (e in t.afx) for ((k, v) in e.params) m[LiveChange.Param("", t.id, e.index, k, null, true).target] = v
            for (c in t.clips) {
                for (e in c.afx) for ((k, v) in e.params) m[LiveChange.Param("", c.id, e.index, k, null, false).target] = v
                m[LiveChange.Level("", c.id, null).target] = c.levelDb.toDouble()
            }
        }
        return m
    }

    private fun same(a: Double, b: Double) = kotlin.math.abs(a - b) <= 1e-6 * maxOf(1.0, kotlin.math.abs(a), kotlin.math.abs(b))

    fun release() {
        leave()
        worker.shutdownNow()
    }
}
