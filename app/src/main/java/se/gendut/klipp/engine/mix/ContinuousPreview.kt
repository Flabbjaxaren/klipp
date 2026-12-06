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
    /**
     * A drag let go and being saved: the change saved ([seq]) and, once the engine has it, the edit serial of the
     * snapshot its write made ([written]). Until a plan from a snapshot at or after that serial plays, the drag stays an
     * override (the plan before it doesn't hold the save); from then on that plan's value is the truth – the save's, or
     * an undo's or another edit's that came after it – and the drag is settled.
     */
    private class Saving(var seq: Long, val change: LiveChange) { var written: Long? = null }
    /** Per target, the change overriding it now (what a save saves). */
    private val lastChange = HashMap<Any, LiveChange>()
    private val savings = HashMap<Any, Saving>()
    private var readyState = "continuous"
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
        // (the ready order is this very audio – a save undone before its plan came, say: nothing to plan, an order
        // asked meanwhile is dropped, and the saves this snapshot has are settled against it)
        val atReady = ready != null && readyKey == key
        if (atReady) settleInPlace(s.editSerial)
        if (key != askedKey) {
            askedKey = key
            val n = ++asked
            if (atReady) state = readyState
            else {
                if (!valuesOnly) state = "preparing"
                val b = bus!!
                worker.execute { prepare(n, key, struct, s, uriOf, token, master, b) }
            }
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
        post(b, LiveChange.Param(b.project, if (track) -1L - registryKey else registryKey, effect, param, value?.toFloat(), track))
    }

    /** A clip's level dragged [db] from its own (the slider, the volume line); null clip or dB: no clip dragged. */
    fun liveLevel(clip: Long?, db: Float?) = synchronized(lock) {
        val b = bus ?: return
        val was = levelClip
        if (was != null && was != clip) post(b, LiveChange.Level(b.project, was, null))
        levelClip = if (clip != null && db != null) clip else null
        if (clip == null) return
        post(b, LiveChange.Level(b.project, clip, db?.let { Math.pow(10.0, it / 20.0).toFloat() }))
    }

    /**
     * Posts [c] and keeps the books. A drag called off while a save of that target waits for its plan goes back to the
     * saved drag, not to the plan before it: the save's change is posted again (and stays the save's) – until its plan
     * settles it, the saved value is what a drag is called off to.
     */
    private fun post(b: LiveBus, c: LiveChange) {
        val sv = savings[c.target]
        val change = if (c.reverts && sv != null) sv.change else c
        val n = b.post(change)
        if (n < 0) return
        if (change.reverts) { overriding.remove(c.target); lastChange.remove(c.target) }
        else { overriding[c.target] = n; lastChange[c.target] = change; if (change === sv?.change) sv.seq = n }
    }

    /**
     * Dragged values are being saved (parameters [params] of effect [effect] of [registryKey]'s rack): each is the change
     * overriding it now. The returned callback is the save's write (the engine's edit serial after it, see
     * [se.gendut.klipp.engine.ProjectController.setAudioFxParams]): the first plan from a snapshot at or after it settles
     * the drag – commits that very change (design 2.6); a newer drag stays an override. Null: no drag to save.
     */
    fun saving(registryKey: Long, effect: Int, params: Collection<String>): ((Long) -> Unit)? = synchronized(lock) {
        val track = registryKey < 0
        val key = if (track) -1L - registryKey else registryKey
        savingOf(params.map { LiveChange.Param("", key, effect, it, null, track).target })
    }

    /** A clip's dragged level is being saved: as [saving]. */
    fun levelSaving(clip: Long): ((Long) -> Unit)? = synchronized(lock) { savingOf(listOf(LiveChange.Level("", clip, null).target)) }

    private fun savingOf(targets: List<Any>): ((Long) -> Unit)? {
        val made = targets.mapNotNull { t -> overriding[t]?.let { n -> Saving(n, lastChange.getValue(t)).also { savings[t] = it } } }
        if (made.isEmpty()) return null
        return { serial -> synchronized(lock) {
            if (serial >= 0) made.forEach { it.written = serial }
            else {
                // (nothing was written – the write failed or changed nothing: the drag ends at what the engine has, the
                // plan's value, as the slider shows it after the reread)
                val b = bus
                for (sv in made) {
                    val t = savings.entries.firstOrNull { it.value === sv }?.key ?: continue
                    savings.remove(t)
                    if (b != null && overriding[t] == sv.seq) post(b, revertOf(sv.change))
                }
            }
        } }
    }

    private fun revertOf(c: LiveChange): LiveChange = when (c) {
        is LiveChange.Param -> c.copy(value = null)
        is LiveChange.Level -> c.copy(factor = null)
        is LiveChange.Base -> c
    }

    /** (tests) saves not settled yet. */
    internal val savesPending: Int get() = synchronized(lock) { savings.size }

    /** The saves written at or before edit serial [serial]: a plan from a snapshot at [serial] has them (or what came after). */
    private fun settledAt(serial: Long): Map<Any, Saving> = savings.filterValues { sv -> sv.written?.let { it <= serial } == true }

    /**
     * What settling [settled] against a plan holding [values] gives the sessions playing on (their order goes on):
     * each parameter's value as their base, and the revert of a drag no newer one replaced – the chain then sits at the
     * plan's value. (A newer drag stays: its revert goes back to the base.)
     */
    private fun settleChanges(settled: Map<Any, Saving>, values: Map<Any, Double>, project: String): List<LiveChange> {
        val out = ArrayList<LiveChange>()
        for ((t, sv) in settled) {
            val newer = overriding[t] != sv.seq
            when {
                t is List<*> -> {
                    val (track, key, eff, prm) = t
                    values[t]?.let { out += LiveChange.Base(project, key as Long, eff as Int, prm as String, it.toFloat(), track as Boolean) }
                    if (!newer) out += LiveChange.Param(project, key as Long, eff as Int, prm as String, null, track as Boolean)
                }
                t is Pair<*, *> && !newer -> out += LiveChange.Level(project, t.second as Long, null)
            }
        }
        return out
    }

    private fun settledDone(settled: Map<Any, Saving>) {
        for ((t, sv) in settled) { savings.remove(t); if (overriding[t] == sv.seq) { overriding.remove(t); lastChange.remove(t) } }
    }

    /** Saves the ready order already holds (the snapshot at [serial] is its audio): settled with no new plan. */
    private fun settleInPlace(serial: Long) {
        val b = bus ?: return
        val settled = settledAt(serial)
        if (settled.isEmpty()) return
        b.settle(settled.mapValues { it.value.seq }, settleChanges(settled, readyValues, b.project))
        settledDone(settled)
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
        readyStruct = null; readyValues = emptyMap(); overriding.clear(); savings.clear(); lastChange.clear(); levelClip = null; readyState = "continuous"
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
                    // the saves this plan settles: those written at or before its snapshot (by the save's own write –
                    // the plan holds the save, or an undo or edit after it; a plan from before the write doesn't)
                    val settled = settledAt(s.editSerial)
                    val saved = settled.mapValues { it.value.seq }
                    val old = ready
                    if (old != null && !old.isClosed && readyStruct == struct && old.plan.totalFrames == plan.totalFrames && old.plan.format == plan.format) {
                        // only values changed: the order takes the plan in place (no new address, no rebuild); the
                        // session playing on gets the new plan's values as its base – a parameter no drag holds takes it
                        // at once (an undo, a toggle, another device: as the old path's chains get the engine's values),
                        // a dragged one goes back to it when reverted – and the settled drags end
                        val running = ArrayList<LiveChange>()
                        for ((t, v) in values) {
                            if (t !is List<*> || t in settled) continue
                            val was = readyValues[t]
                            if (was != null && same(was, v)) continue
                            running += LiveChange.Base(bus.project, t[1] as Long, t[2] as Int, t[3] as String, v.toFloat(), t[0] as Boolean)
                        }
                        running += settleChanges(settled, values, bus.project)
                        old.swap(plan) { bus.commit(version, saved, running) }
                    } else {
                        // (a new structure: a new order – the sessions of the old one are replaced, not changed)
                        bus.commit(version, saved)
                        ready = MixPreview.prepared(token, ++gen, plan, bus)
                    }
                    settledDone(settled)
                    readyKey = key; readyStruct = struct; readyValues = values; failedKey = null
                    readyState = if (plan.tracks.isEmpty()) "continuous (no sound)" else "continuous"
                    state = readyState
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
