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
    /** The mix cache's directory (7b); null: no cache. */
    private val cacheDir: java.io.File? = null,
) {
    constructor(context: Context) : this(context, { ContinuousAudio.preview }, null, MixCache.dir(context))

    /** The background writer filling the ready order's cache (7b): one at a time, stopped when its order goes. */
    private class Writer(val key: String) { @Volatile var stop = false }
    private var writer: Writer? = null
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

    // ---- live controls (F32, design 2.6): one rule, kept after every event (see [heard] and [reconcile])
    /** The drags going on: target → value (a level: in dB, absolute). */
    private val drags = HashMap<Any, Double>()
    /** A value written to the engine: in flight ([serial] null), or done with the edit serial of the snapshot it made. */
    private class Write(val target: Any, val value: Double) { var serial: Long? = null }
    /** The writes not yet seen in a snapshot, in the order they were made (a failed one is dropped). */
    private val writes = ArrayList<Write>()
    /** The latest snapshot's values (target → value) and edit serial. */
    private var seen: Map<Any, Double> = emptyMap()
    private var seenSerial = Long.MIN_VALUE
    /** What the bus overrides now: the change's sequence number, its value and the plan value it was made against. */
    private class Posted(val seq: Long, val value: Double, val base: Double)
    private val posted = HashMap<Any, Posted>()
    private var readyState = "continuous"
    /** The clip whose level is dragged now (one at a time, as [se.gendut.klipp.engine.LiveLevel]). */
    private var levelClip: Long? = null

    /**
     * What the preview plays and why: "off", "preparing", "continuous", "old path: <reason>" (a project the core can't play,
     * known before it plays), or "failed: <error>" (the planning failed: no sound, said – never the old path instead).
     */
    @Volatile var state: String = "off"
        private set(v) {
            field = v; lastState = v
            // (for the screen: the preview's sound said beside "Program")
            android.os.Handler(android.os.Looper.getMainLooper()).post { shown = v }
        }

    companion object {
        /** Bumped when an order is ready or refused: the player is rebuilt (App watches it with the other revisions). */
        var revision by mutableIntStateOf(0)
            internal set
        /** The latest preview's [state] (the test bridge reads it). */
        @Volatile var lastState: String = "off"
            private set
        /** The latest ready order's mix cache (the diagnostics and the test bridge read it). */
        @Volatile internal var lastCache: MixCache.Handle? = null
            internal set
        /** The mix cache said in a line: how much is filled. */
        fun describeCache(): String = lastCache?.let { h ->
            "mix cache ${h.key.take(8)}: ${Math.round(100.0 * h.frontier / h.totalFrames.coerceAtLeast(1))} % filled (${h.frontier / h.format.sampleRate} of ${h.totalFrames / h.format.sampleRate} s)"
        } ?: "mix cache: none"
        /** The latest preview's [state] for the screen (Compose state, set on the main thread). */
        var shown by androidx.compose.runtime.mutableStateOf("off")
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
        // (the ready order is this very audio – a save undone before its plan came, say: nothing to plan, and an order
        // asked meanwhile is dropped)
        val atReady = ready != null && readyKey == key
        // the engine's values as they are now: the live controls follow them (an undo, another device, a write seen)
        seen = valuesOf(s); seenSerial = s.editSerial
        writes.removeAll { w -> w.serial?.let { it <= seenSerial } == true }
        reconcile(interesting())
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
     * clip's id, or a track's [se.gendut.klipp.engine.FxRegistry.trackKey]. [value] null: the drag called off.
     */
    fun liveParam(registryKey: Long, effect: Int, param: String, value: Double?) = synchronized(lock) {
        val t = paramTarget(registryKey, effect, param)
        if (value == null) drags.remove(t) else drags[t] = value
        reconcile(listOf(t))
    }

    /**
     * A clip's level dragged [db] from its own as the engine has it now (the slider, the volume line); null clip or dB:
     * no clip dragged. Kept as the level it makes (the engine's then + [db]): a save seen meanwhile doesn't move it.
     */
    fun liveLevel(clip: Long?, db: Float?) = synchronized(lock) {
        val was = levelClip
        val touched = ArrayList<Any>()
        if (was != null && was != clip) { drags.remove(levelTarget(was)); touched += levelTarget(was) }
        levelClip = if (clip != null && db != null) clip else null
        if (clip != null) {
            val t = levelTarget(clip)
            if (db == null) drags.remove(t) else drags[t] = (seen[t] ?: 0.0) + db
            touched += t
        }
        reconcile(touched)
    }

    /**
     * Effect values are written to the engine (parameters → value, of effect [effect] of [registryKey]'s rack): a drag of
     * them ends, the write waits. The returned callback is the write's result ([se.gendut.klipp.engine.ProjectController.
     * setAudioFxParams]): the edit serial of the snapshot it made, or −1 (nothing written: dropped).
     */
    fun saving(registryKey: Long, effect: Int, values: Map<String, Double>): (Long) -> Unit =
        written(values.map { (prm, v) -> paramTarget(registryKey, effect, prm) to v })

    /**
     * A clip's level is written to the engine, [deltaDb] from its saved level (the slider's space: at the playhead, a
     * keyframe's value there): as [saving], the level it makes held as a drag is – the engine's level + [deltaDb].
     */
    fun levelSaving(clip: Long, deltaDb: Float): (Long) -> Unit = synchronized(lock) {
        val t = levelTarget(clip)
        written(listOf(t to (seen[t] ?: 0.0) + deltaDb))
    }

    private fun written(values: List<Pair<Any, Double>>): (Long) -> Unit = synchronized(lock) {
        val made = values.map { (t, v) -> drags.remove(t); Write(t, v) }
        writes += made
        reconcile(made.map { it.target })
        return { serial ->
            synchronized(lock) {
                // (a write of a load left meanwhile isn't among the writes any more – leaving drops them all)
                if (serial < 0) writes.removeAll(made.toSet()) else made.forEach { it.serial = serial }
                writes.removeAll { w -> w.serial?.let { it <= seenSerial } == true }
                reconcile(made.map { it.target })
            }
        }
    }

    /**
     * The one rule (design 2.6): what is heard for target [t] – the drag going on; else the latest write not seen yet in
     * a snapshot (in flight, or done with a newer edit serial than the latest snapshot's; among done ones the newer
     * serial); else the latest snapshot's value. A write once seen is the snapshot's value: the save's, or an undo's or
     * another edit's made after it.
     */
    private fun heard(t: Any): Double? {
        drags[t]?.let { return it }
        val w = writes.filter { it.target == t }.maxWithOrNull(compareBy<Write>({ it.serial ?: Long.MAX_VALUE }, { writes.indexOf(it) }))
        return w?.value ?: seen[t]
    }

    /** The targets the rule may want an override for now. */
    private fun interesting(): Collection<Any> {
        val out = LinkedHashSet<Any>(posted.keys)
        out.addAll(drags.keys)
        writes.forEach { out.add(it.target) }
        for ((t, v) in seen) { val p = readyValues[t]; if (p == null || !same(p, v)) out.add(t) }
        return out
    }

    /** The override [t] should have against plan values [plan]: what is heard, where it isn't the plan's; null: none. */
    private fun desired(t: Any, plan: Map<Any, Double>): Double? {
        val h = heard(t) ?: return null
        val p = plan[t] ?: return null
        return if (same(h, p)) null else h
    }

    /** The bus overrides exactly what [desired] says for [targets] (against the ready plan). */
    private fun reconcile(targets: Collection<Any>) {
        val b = bus ?: return
        for (t in targets) {
            val d = desired(t, readyValues)
            val cur = posted[t]
            if (d == null) { if (cur != null) { b.post(revertOf(b.project, t)); posted.remove(t) } }
            else {
                val p = readyValues.getValue(t)
                if (cur == null || !same(cur.value, d) || !same(cur.base, p)) {
                    val n = b.post(changeOf(b.project, t, d, p))
                    if (n >= 0) posted[t] = Posted(n, d, p)
                }
            }
        }
    }

    private fun paramTarget(registryKey: Long, effect: Int, param: String): Any {
        val track = registryKey < 0
        return LiveChange.Param("", if (track) -1L - registryKey else registryKey, effect, param, null, track).target
    }
    private fun levelTarget(clip: Long): Any = LiveChange.Level("", clip, null).target

    /** The override of [t] to [value] against plan value [base] (a level: the factor from the plan's level). */
    private fun changeOf(project: String, t: Any, value: Double, base: Double): LiveChange = when (t) {
        is List<*> -> LiveChange.Param(project, t[1] as Long, t[2] as Int, t[3] as String, value.toFloat(), t[0] as Boolean)
        else -> LiveChange.Level(project, (t as Pair<*, *>).second as Long, Math.pow(10.0, (value - base) / 20.0).toFloat())
    }
    private fun revertOf(project: String, t: Any): LiveChange = when (t) {
        is List<*> -> LiveChange.Param(project, t[1] as Long, t[2] as Int, t[3] as String, null, t[0] as Boolean)
        else -> LiveChange.Level(project, (t as Pair<*, *>).second as Long, null)
    }
    private fun baseOf(project: String, t: List<*>, value: Double) =
        LiveChange.Base(project, t[1] as Long, t[2] as Int, t[3] as String, value.toFloat(), t[0] as Boolean)

    /** (tests) writes not seen yet. */
    internal val pendingWrites: Int get() = synchronized(lock) { writes.size }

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
        writer?.stop = true; writer = null; lastCache = null
        token?.let { MixPreview.leave(it) }
        token = null; bus = null; ready = null; readyKey = null; askedKey = null; failedKey = null; asked++
        readyStruct = null; readyValues = emptyMap(); drags.clear(); writes.clear(); posted.clear(); seen = emptyMap()
        seenSerial = Long.MIN_VALUE; levelClip = null; readyState = "continuous"
    }

    /** The mix cache's handle for [plan] of snapshot [s] (7b): its key – the order's audio, the files' identities, the app. */
    private fun cacheFor(plan: ContinuousOrder.Ready, key: String, s: Snapshot, uriOf: (Long) -> Uri?, master: Float, picks: List<String>): MixCache.Handle? {
        val dir = cacheDir ?: return null
        val p = plan.plan
        if (p.tracks.isEmpty() || p.totalFrames == 0L) return null
        val items = s.sequence?.audio.orEmpty().flatMap { t -> t.clips.map { it.item } }.distinct().sorted()
        return MixCache.handle(dir, MixCache.keyOf(cacheKeyParts(key, master, p, items.map { "item $it=" + identity(uriOf(it)) } + picks)), p.format, p.totalFrames)
    }

    /**
     * Everything the cache's file depends on: the order's audio key, the master, the format, this install of the app (its
     * version and when it was installed – a build with other DSP, even of the same version, is another), the files'
     * identities and what the planner resolved each clip to play from (a rendered effect's file, a stand-in, a reversal –
     * ready or not: no process's revision counter is trusted after a restart).
     */
    internal fun cacheKeyParts(key: String, master: Float, p: MixPlan, inputs: List<String>): List<String> {
        val installed = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }.getOrDefault(0L)
        return listOf(key, "master=$master", "fmt=${p.format.sampleRate}/${p.format.channels}/${p.totalFrames}/${p.monoFold}",
            "app=${se.gendut.klipp.BuildConfig.VERSION_CODE}/${se.gendut.klipp.BuildConfig.VERSION_NAME}/$installed") + inputs
    }

    /** A file's identity for the cache's key: its size and when it was changed (a file replaced under the same name). */
    private fun identity(u: Uri?): String {
        if (u == null) return "none"
        return runCatching {
            if (u.scheme == "file") java.io.File(u.path!!).let { "$u:${it.length()}:${it.lastModified()}" }
            else context.contentResolver.query(u, null, null, null, null)?.use { c ->
                if (!c.moveToFirst()) return@use "$u"
                val size = c.getColumnIndex(android.provider.OpenableColumns.SIZE).takeIf { it >= 0 }?.let { c.getLong(it) }
                val mod = c.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 }?.let { c.getLong(it) }
                "$u:$size:$mod"
            } ?: "$u"
        }.getOrDefault("$u")
    }

    /** The ready order's cache is filled in the background (one writer; the one before stopped). */
    private fun fillLocked(h: MixCache.Handle?, plan: MixPlan) {
        if (writer?.key == h?.key && h != null) return
        writer?.stop = true; writer = null
        if (h == null || h.complete) return
        val w = Writer(h.key); writer = w
        // (the writer's own use of the file, taken now – the order may let its own go before the thread starts – and let go
        // by the fill with its reservation, in one step)
        MixCache.retain(h)
        Thread({
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            val t0 = System.nanoTime()
            runCatching { MixCache.fill(h, plan, stopped = { w.stop }, adopt = true) }
                .onFailure { e -> if (e !is java.util.concurrent.CancellationException) se.gendut.klipp.CrashReport.note("mix cache: filling failed – ${e.javaClass.simpleName}: ${e.message}") }
            if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "cache ${h.key.take(8)} filled to ${h.frontier} of ${h.totalFrames} in ${(System.nanoTime() - t0) / 1_000_000} ms${if (w.stop) " (stopped)" else ""}")
        }, "klipp-mix-cache").apply { isDaemon = true; start() }
    }

    /** (tests, the bridge) the ready order's cache: its frontier and length, or null. */
    internal val cacheNow: MixCache.Handle? get() = synchronized(lock) { ready?.currentCache() }

    private fun prepare(n: Long, key: String, struct: String, s: Snapshot, uriOf: (Long) -> Uri?, token: String, master: Float, bus: LiveBus) {
        // (what the planner resolved each clip to play from, with its file's identity: the cache's key has it)
        val picks = java.util.Collections.synchronizedList(ArrayList<String>())
        val result = runCatching {
            planner?.let { return@runCatching it(s, uriOf, master, context) }
            val sp = FrameSnap.snapshot(s.playable(), uriOf)
            val rate = sp.sequence?.sampleRate?.takeIf { it > 0 } ?: 48_000
            val durs = sp.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
            ContinuousPlanner.plan(
                sp, rate, master,
                md = { MediaProbe.length(uriOf(it), durs[it]) },
                // (the preview's resolver, as the old preview's: a file still being checked plays as it is)
                resolve = { p -> CompositionBuilder.playedPick(p, uriOf, strict = false).also { r -> picks += "pick $p=${r?.uri}#${r?.picks}=" + identity(r?.uri) } },
                source = { pick, start, speed, frames, fmt ->
                    val guard = DecodeGuard()
                    ClipAudioSource(MediaPcmDecoder(context, pick.uri, guard), start, speed, pick.picks, fmt, frames, guard)
                },
                chain = { effects, fmt -> NativeDsp.of(effects, fmt) },
                version = 0,
            )
        }
        val handle = (result.getOrNull() as? ContinuousOrder.Ready)?.let { r -> runCatching { cacheFor(r, key, s, uriOf, master, picks.sorted()) }.getOrNull() }
        synchronized(lock) {
            // (a handle this order won't use is let go)
            if (n != asked || token != this.token) { handle?.release(); return }
            // what the core can't play is a decision made before (Unsupported; a reversed clip whose file is still being
            // made is one too, until it is ready); anything else thrown is a failure: said, no sound – not the old path
            val o = result.getOrElse { e ->
                if (e is PreparedSoundMissing) ContinuousOrder.Unsupported("${e.message} (yet)")
                else {
                    writer?.stop = true; writer = null
                    ready = null; readyKey = null; failedKey = key
                    state = "failed: ${e.javaClass.simpleName}: ${e.message}"
                    se.gendut.klipp.CrashReport.note("continuous preview: planning failed – ${e.stackTraceToString().take(1200)}")
                    null
                }
            }
            when (o) {
                null -> {}
                is ContinuousOrder.Unsupported -> { fillLocked(null, MixPlan(TrackFormat(1, 1), 0, emptyList())); ready = null; readyStruct = null; readyKey = key; failedKey = null; state = "old path: ${o.reason}" }
                is ContinuousOrder.Ready -> {
                    version++
                    val plan = MixPlan(o.plan.format, o.plan.totalFrames, o.plan.tracks, o.plan.monoFold, version)
                    val values = valuesOf(s)
                    // the live controls against the new plan: an override the rule no longer wants ends with it (its
                    // change committed – the plan holds it); one it wants is (re)made against the new plan after
                    val targets = interesting() + values.keys.filter { t -> readyValues[t]?.let { !same(it, values.getValue(t)) } ?: false }
                    val ended = posted.filterKeys { desired(it, values) == null }
                    val saved = ended.mapValues { it.value.seq }
                    val old = ready
                    if (old != null && !old.isClosed && readyStruct == struct && old.plan.totalFrames == plan.totalFrames && old.plan.format == plan.format) {
                        // only values changed: the order takes the plan in place (no new address, no rebuild); the sessions
                        // playing on get the new plan's values as their base – a parameter no override holds takes it at
                        // once, an overridden one goes back to it – and the ended overrides are reverted in them
                        val running = ArrayList<LiveChange>()
                        for (t in targets) if (t is List<*>) {
                            val v = values[t] ?: continue
                            val was = readyValues[t]
                            if (was == null || !same(was, v) || t in ended) running += baseOf(bus.project, t, v)
                        }
                        for (t in ended.keys) running += revertOf(bus.project, t)
                        old.swap(plan, handle) { bus.commit(version, saved, running) }
                    } else {
                        // (a new structure: a new order – the sessions of the old one are replaced, not changed)
                        bus.commit(version, saved)
                        val made = MixPreview.prepared(token, ++gen, plan, bus, handle)
                        ready = made
                        // (C1: the sound failing while it plays is said – a decoder or an effect in the feeder; a fresh
                        // feeder after it says continuous again. Only while this order is the ready one)
                        // the generation checked where the state is set (the order's lock taken inside the preview's, as a
                        // plan's publishing takes them): a failure of a feeder replaced meanwhile says nothing
                        made.onFailure = { g, e -> synchronized(lock) {
                            // (and "fresh" never clears a failure of that very feeder, said before it: the feeder sets its
                            // failure before it says it)
                            if (ready === made && made.currentFeederGen() == g && (e != null || made.feederNow?.failed == null))
                                state = if (e == null) readyState else "failed: ${e.javaClass.simpleName}: ${e.message}"
                        } }
                    }
                    ended.keys.forEach { posted.remove(it) }
                    readyKey = key; readyStruct = struct; readyValues = values; failedKey = null
                    reconcile(targets)
                    fillLocked(handle, plan)
                    lastCache = handle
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
