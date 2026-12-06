package se.gendut.klipp.engine.mix

import se.gendut.klipp.engine.TICKS_PER_SECOND
import java.math.BigInteger
import java.util.IdentityHashMap

/*
 * F68: the timeline's audio as one graph – one voice per logical clip (its transition handles included) with a private
 * clip effect chain, summed per track into ONE track effect chain that sees every timeline frame (a gap is silence fed
 * through it, never a reset), then the track's gain and the master. The old path cut a track into Media3 items, each with
 * fresh clip and track chains, so an echo or a compressor started over at every clip, fade edge and dissolve handle.
 *
 * Order (Klipp-builds/reviews/f68-design.md 2.1): source (stream, channels, speed, resampled to the timeline rate) →
 * clip level × ramps × live level → clip effects → Σ per track → track effects → track volume/automation × master →
 * mix (→ mono fold). The steps' order within a clip and after the track effects is the old path's; three things are
 * deliberate signal changes from it: the track effects get the SUM of the track's clips (the old path ran each piece
 * through its own track chain and summed after), the resampling comes before the effects (they ran at the source's
 * rate), and the signal is float throughout (it was 16-bit, clamped, between the steps).
 *
 * Everything here is sequential and owned by one render thread. A seek is a new session that processes from the
 * timeline's start (without playing it) up to its target: the effects can't copy their state, and an echo's or a
 * modulation's memory isn't bounded by any pre-roll – only a track that holds no state jumps straight there.
 */

/**
 * Where the render buffers come from: one place, so a test can make an allocation fail at any point of a session's
 * making and check that what was made before it is closed.
 */
internal object MixBuffers {
    @Volatile internal var alloc: (Int) -> FloatArray = { FloatArray(it) }
    fun of(frames: Int, channels: Int): FloatArray = alloc(Math.multiplyExact(frames, channels))
}

/** The common audio format of a timeline: interleaved float PCM. */
internal data class TrackFormat(val sampleRate: Int, val channels: Int) {
    init {
        require(sampleRate > 0) { "sample rate" }
        require(channels in 1..8) { "channels" }
    }
}

/** One mapping from timeline ticks to sample frames for every boundary – lengths are never rounded one by one. */
internal object SampleClock {
    private val TPS = BigInteger.valueOf(TICKS_PER_SECOND)

    /** The frame a timeline time [ticks] falls in: floor(ticks · rate / TPS), exact. */
    fun frameAt(ticks: Long, rate: Int): Long {
        require(ticks >= 0) { "negative time" }
        require(rate > 0) { "rate" }
        if (TICKS_PER_SECOND % rate == 0L) return ticks / (TICKS_PER_SECOND / rate)
        return BigInteger.valueOf(ticks).multiply(BigInteger.valueOf(rate.toLong())).divide(TPS).toLong()
    }
}

/**
 * A synchronous effect chain: as many frames out as in, in the format it was made for, in place. [latency]: frames its
 * output lags its input (look-ahead, STFT) – the sessions compensate it. [stateful]: its output depends on earlier input
 * (delay lines, envelopes, filter memory, a modulation's phase); a stateless one can be started anywhere.
 *
 * Created, changed and closed on the render thread only.
 */
internal interface Dsp : AutoCloseable {
    val latency: Int get() = 0
    val stateful: Boolean get() = true
    fun process(samples: FloatArray, frames: Int)
    /** A live parameter change ([LiveChange.Param]): the value it had before, or null if the chain has no such effect or parameter. */
    fun setParam(effect: Int, param: String, value: Float): Float? = null
    override fun close() {}
}

/**
 * Whether audio can be started in the middle – at a seek's target – and be the same as when rendered from the start:
 * a source readable from anywhere and a chain (if any) that holds no state. A stateless chain has no latency (a delay is
 * state). One rule for the plan's claim ([PlannedVoice.needsHistory], [TrackPlan.needsHistory]) and for the voice and the
 * track that are actually opened, which check it against what they got.
 */
internal fun startsAnywhere(sourceRandomAccess: Boolean, dsp: Dsp?): Boolean =
    sourceRandomAccess && (dsp == null || (!dsp.stateful && dsp.latency == 0))

/**
 * A logical clip's own audio, at the timeline rate and format, from the clip's first audible frame (its handles
 * included): frame 0 is the voice's [ClipVoiceFactory.startFrame]. Reads are sequential (each from where the last one
 * ended) unless [randomAccess].
 */
internal interface PcmSource : AutoCloseable {
    val randomAccess: Boolean get() = false
    /** [frames] frames from voice frame [at] into [dest] (interleaved; exactly frames × channels samples). */
    fun read(at: Long, frames: Int, dest: FloatArray)
    override fun close() {}
}

/**
 * What a render session knows of the live controls, changed only between blocks ([LiveQueue]): a clip's dragged level,
 * and parameter overrides for the chains, kept so that a chain opened later (a clip further on, a new session's chains)
 * gets them too. A chain overridden remembers the value it had, given back when the override is reverted.
 *
 * Owned by one render thread.
 */
internal class LiveState {
    private val levels = HashMap<Long, Float>()
    private val chains = HashMap<ChainKey, MutableList<Dsp>>()
    /** The overridden parameters per chain: (effect, parameter) → value. */
    private val overrides = HashMap<ChainKey, LinkedHashMap<Pair<Int, String>, Float>>()
    /** Per open chain, the value each overridden parameter had before its first override. */
    private val originals = IdentityHashMap<Dsp, HashMap<Pair<Int, String>, Float>>()
    /**
     * The values this session's plan no longer holds ([LiveChange.Base]: a newer plan of the same structure took over
     * while the session plays): a chain opened later starts from them, a reverted override goes back to them.
     */
    private val bases = HashMap<ChainKey, HashMap<Pair<Int, String>, Float>>()

    // (synchronized: a seek's warm-up runs its tracks on threads of their own – 7a – and their voices and chains open,
    // read their levels and close on those threads; the changes themselves are applied between blocks, never then)

    /** The live level factor of clip [clipId] (1 when nothing is dragged). */
    @Synchronized fun level(clipId: Long): Float = levels[clipId] ?: 1f

    /** A chain opened under [key]: it gets the overrides there are for it first (a failure leaves it unregistered). */
    @Synchronized internal fun register(key: ChainKey, dsp: Dsp) {
        try {
            bases[key]?.forEach { (t, v) -> dsp.setParam(t.first, t.second, v) }
            overrides[key]?.forEach { (t, v) -> set(dsp, t, v) }
        } catch (e: Throwable) {
            originals.remove(dsp)
            throw e
        }
        chains.getOrPut(key) { ArrayList(1) } += dsp
    }

    @Synchronized internal fun unregister(key: ChainKey, dsp: Dsp) {
        chains[key]?.let { it.remove(dsp); if (it.isEmpty()) chains.remove(key) }
        originals.remove(dsp)
    }

    private fun set(dsp: Dsp, t: Pair<Int, String>, value: Float) {
        val before = dsp.setParam(t.first, t.second, value) ?: return
        originals.getOrPut(dsp) { HashMap() }.putIfAbsent(t, before)
    }

    @Synchronized internal fun apply(change: LiveChange) {
        when (change) {
            is LiveChange.Level -> if (change.factor == null) levels.remove(change.clipId) else levels[change.clipId] = change.factor
            is LiveChange.Param -> {
                val k = ChainKey(change.track, change.key)
                val t = change.effect to change.param
                val v = change.value
                if (v != null) {
                    overrides.getOrPut(k) { LinkedHashMap() }[t] = v
                    chains[k]?.forEach { set(it, t, v) }
                } else {
                    overrides[k]?.let { it.remove(t); if (it.isEmpty()) overrides.remove(k) }
                    chains[k]?.forEach { d -> originals[d]?.remove(t)?.let { d.setParam(t.first, t.second, it) } }
                }
            }
            is LiveChange.Base -> {
                val k = ChainKey(change.track, change.key)
                val t = change.effect to change.param
                bases.getOrPut(k) { HashMap() }[t] = change.value
                val overridden = overrides[k]?.containsKey(t) == true
                // (overridden: the value it goes back to when reverted; else the value itself, now)
                chains[k]?.forEach { d ->
                    if (overridden) originals.getOrPut(d) { HashMap() }[t] = change.value
                    else d.setParam(t.first, t.second, change.value)
                }
            }
        }
    }
}

/** Whose chain: a clip's (by its id) or a track's (by its key) – two namespaces, a clip 1 is not a track 1. */
internal data class ChainKey(val track: Boolean, val id: Long)

/**
 * A live control's change (F32): for one clip (or a track's chain: its key), in one project.
 *
 * A value overrides what the plan says until it is reverted (null: open chains get back what they had, chains opened
 * later have the plan's own value) or a plan that holds it is committed ([LiveBus.commit]): an edit that is kept is
 * saved, and the audio gets it as a new plan version, not as a live value.
 */
internal sealed class LiveChange {
    abstract val project: String
    /** What the change is for: a later change for the same target replaces it (the key of [LiveBus.commit]). */
    abstract val target: Any
    /** Clip [clipId]'s dragged level factor; null: reverted (the plan's level). */
    data class Level(override val project: String, val clipId: Long, val factor: Float?) : LiveChange() {
        override val target: Any get() = "level" to clipId
    }
    /** A parameter of effect [effect] in clip [key]'s chain, or track [key]'s if [track]; null: reverted. */
    data class Param(
        override val project: String, val key: Long, val effect: Int, val param: String, val value: Float?, val track: Boolean = false,
    ) : LiveChange() {
        override val target: Any get() = listOf(track, key, effect, param)
    }
    /**
     * The value a newer plan of the same structure holds for a parameter, given to the sessions playing when it took
     * over ([LiveBus.commit]'s `toRunning`): their base from then on – an override reverted goes back to it, a chain
     * opened later starts from it, a parameter not overridden takes it at once. Never posted: sessions opened from the
     * newer plan have it as their plan's.
     */
    data class Base(
        override val project: String, val key: Long, val effect: Int, val param: String, val value: Float, val track: Boolean = false,
    ) : LiveChange() {
        override val target: Any get() = listOf("base", track, key, effect, param)
    }
    internal val reverts: Boolean get() = when (this) { is Level -> factor == null; is Param -> value == null; is Base -> false }
}

/**
 * A project's live controls (one per open project): the UI posts to it from any thread; every render session of the
 * project has its own [LiveQueue] from it, so an old and a new session (a seek) never take each other's changes. A
 * session's queue starts with the overrides in force, so a session opened during a drag has the dragged values.
 *
 * The version contract between the live overrides and the plans sessions are made from:
 * - Each change gets a sequence number when posted ([post]); a later change for a target has a higher one.
 * - The bus is at a plan version ([planVersion], 0 at first). A session can only be opened from a plan of that version
 *   ([MixPlan.version]): one of an older plan – opened between a save and the switch – or of a plan not committed yet
 *   is refused ([StalePlan]), so no session ever has neither the override nor the saved value.
 * - [commit] moves the bus to a newer plan and says which edits that plan holds: per target, the sequence number of the
 *   change whose value was saved. The override of a target goes only if it is that change or an older one; a newer
 *   change (dragged on while the save was written) stays an override of the new plan.
 */
internal class LiveBus(val project: String) {
    private val lock = Any()
    private class Posted(val change: LiveChange, val seq: Long)
    private val current = LinkedHashMap<Any, Posted>()
    private val queues = ArrayList<LiveQueue>()
    private var seq = 0L
    private var version = 0L

    /** Some live control overrides the plan now (a drag, a write not seen yet): the mix cache isn't what is heard. */
    val overriding: Boolean get() = synchronized(lock) { current.isNotEmpty() }

    /** Rises whenever the sessions playing get a change (a post, a commit's [commit] `toRunning`): what they rendered before may differ. */
    @Volatile var changes = 0L; private set

    /** The plan version sessions are opened from now. */
    val planVersion: Long get() = synchronized(lock) { version }

    /**
     * A change, to every session of the project: its sequence number ([commit] names saved changes by it). A change
     * for another project is ignored (−1).
     */
    fun post(change: LiveChange): Long {
        require(change !is LiveChange.Base) { "a base goes to the running sessions with a commit or a settling" }
        if (change.project != project) return -1
        synchronized(lock) {
            val n = ++seq
            current.remove(change.target)
            if (!change.reverts) current[change.target] = Posted(change, n)
            for (q in queues) q.offer(change)
            changes++
            return n
        }
    }

    /**
     * Plan [newVersion] is the one sessions are opened from now, and it holds the edits in [saved] (target → the sequence
     * number of the change it saved). Sessions opened from here on start without those overrides; a newer change of
     * the same target, and every other override – a drag going on elsewhere – stays. Sessions already running keep the
     * values they have until they are replaced – except for [toRunning]: changes given to the sessions subscribed now
     * only, in the same locked step (no session opened between them and the version's move misses them) – a newer plan
     * of the same structure taking over a playing order: its values as their [LiveChange.Base], and the reverts of the
     * overrides it ends. Never kept for sessions opened later.
     */
    fun commit(newVersion: Long, saved: Map<Any, Long>, toRunning: List<LiveChange> = emptyList()) {
        synchronized(lock) {
            require(newVersion > version) { "plan $newVersion isn't newer than $version" }
            settleLocked(saved, toRunning)
            version = newVersion
        }
    }

    private fun settleLocked(saved: Map<Any, Long>, toRunning: List<LiveChange>) {
        for (c in toRunning) if (c.project == project) for (q in queues) q.offer(c)
        if (toRunning.isNotEmpty()) changes++
        for ((target, upTo) in saved) {
            val p = current[target] ?: continue
            if (p.seq <= upTo) current.remove(target)
        }
    }

    internal fun subscribe(planVersion: Long): LiveQueue = synchronized(lock) {
        if (planVersion != version) throw StalePlan(planVersion, version)
        LiveQueue().also { q -> current.values.forEach { q.offer(it.change) }; queues += q }
    }

    internal fun unsubscribe(q: LiveQueue) = synchronized(lock) { queues.remove(q); Unit }

    /** (tests: sessions subscribed) */
    internal val sessions: Int get() = synchronized(lock) { queues.size }
}

/** A session opened from a plan that isn't the one the live controls are at: the caller takes the current plan. */
internal class StalePlan(val plan: Long, val live: Long) : IllegalStateException("plan $plan, but the live controls are at plan $live")

/**
 * One render session's live changes: filled by its [LiveBus] from any thread, taken by the render thread between blocks
 * – never applied in the middle of one, each exactly once.
 *
 * When it is heard: a change taken before output frame p acts on what its stage processes next, which – the chains'
 * latencies made up for by processing ahead – is ahead of p. With a clip chain of latency Lc and a track chain of Lt:
 * a level change (before the clip chain) is heard from p + Lc + Lt. A chain's parameter is heard from p + Lt (clip
 * chain) or p (track chain) at the earliest – for one that acts at the chain's output – and up to that chain's own
 * latency later for one that acts at its input (p + Lc + Lt, p + Lt). Never before p; not sample-exact.
 */
internal class LiveQueue internal constructor() {
    // (the latest change per target, in the order of their last change: a session that doesn't render – paused – holds
    // one per target, not every step of a drag; the latest is all a block would have kept anyway)
    private var waitingChanges = LinkedHashMap<Any, LiveChange>()

    internal fun offer(change: LiveChange) {
        synchronized(this) {
            waitingChanges.remove(change.target)
            waitingChanges[change.target] = change
        }
    }

    /** (tests: changes waiting) */
    internal val waiting: Int get() = synchronized(this) { waitingChanges.size }

    internal fun drain(into: LiveState) {
        val taken = synchronized(this) {
            if (waitingChanges.isEmpty()) return
            waitingChanges.also { waitingChanges = LinkedHashMap() }
        }
        for (c in taken.values) into.apply(c)
    }
}

/**
 * One logical clip as planned: where it sounds on the timeline ([startFrame] until [endFrame], exclusive, its
 * transition handles included). [needsHistory]: its voice can't be started anywhere but at its start (a clip chain with
 * state, or a source that is read in order).
 */
internal interface ClipVoiceFactory {
    val clipId: Long
    val startFrame: Long
    val endFrame: Long
    val needsHistory: Boolean
    fun open(format: TrackFormat, live: LiveState, maxBlockFrames: Int): ClipVoice
}

/**
 * A logical clip's voice: [source] × [gain] (the clip's level, ramps and fades at a timeline frame – the live level
 * factor is applied here too) → its own [dsp]. One chain for the clip's whole audible range: a dissolve's handle is
 * the same voice, never a chain of its own. Its effects' tails end with the voice, as before (and in the engine).
 *
 * The output of frame v is the chain's output once input v + latency went in: the first latency frames are fed at
 * the start and their output dropped.
 */
internal class ClipVoice(
    val clipId: Long,
    val startFrame: Long,
    val endFrame: Long,
    private val format: TrackFormat,
    private val source: PcmSource,
    private val gain: (Long) -> Float,
    private val dsp: Dsp?,
    private val live: LiveState,
    maxBlockFrames: Int,
) : AutoCloseable {
    private val length = endFrame - startFrame
    private val latency = dsp?.latency ?: 0
    private val buf = MixBuffers.of(maxOf(maxBlockFrames, 1), format.channels)
    /** The next output frame (voice-relative); null until the first render. */
    private var nextOut: Long? = null
    private var closed = false

    init {
        require(length > 0) { "empty voice" }
        require(latency >= 0)
        dsp?.let { live.register(ChainKey(false, clipId), it) }
    }

    /** [frames] frames of the voice from timeline frame [timelineFrame] (within the voice) into [dest]. */
    fun render(timelineFrame: Long, frames: Int, dest: FloatArray) {
        check(!closed) { "voice closed" }
        val v = timelineFrame - startFrame
        require(v >= 0 && v + frames <= length) { "outside the voice" }
        val expected = nextOut
        if (expected == null) {
            // (the plan said this voice starts anywhere: checked against the source and the chain it really got)
            if (v != 0L) check(startsAnywhere(source.randomAccess, dsp)) { "voice $clipId needs its history: planned as starting anywhere, but its source or chain can't" }
            if (latency > 0) feed(v, latency, null)
        } else require(v == expected) { "voices are rendered in order" }
        feed(v + latency, frames, dest)
        nextOut = v + frames
    }

    /** Input frames [from, from + frames) (voice-relative) through the chain; their output into [dest] (null: dropped). */
    private fun feed(from: Long, frames: Int, dest: FloatArray?) {
        var done = 0
        while (done < frames) {
            val n = minOf(frames - done, buf.size / format.channels)
            val at = from + done
            val audible = (length - at).coerceIn(0L, n.toLong()).toInt()
            val ch = format.channels
            if (audible > 0) source.read(at, audible, buf)
            java.util.Arrays.fill(buf, audible * ch, n * ch, 0f)
            val lv = live.level(clipId)
            for (f in 0 until audible) {
                val g = gain(startFrame + at + f) * lv
                for (c in 0 until ch) buf[f * ch + c] *= g
            }
            dsp?.process(buf, n)
            if (dest != null) System.arraycopy(buf, 0, dest, done * ch, n * ch)
            done += n
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        dsp?.let { d -> live.unregister(ChainKey(false, clipId), d); runCatching { d.close() }.onFailure { failure = it } }
        runCatching { source.close() }.onFailure { e -> failure?.addSuppressed(e) ?: run { failure = e } }
        failure?.let { throw it }
    }
}

/** A track as planned: its logical clips, its effect chain (made per session; null: none) and its gain after it. */
internal class TrackPlan(
    val key: Long,
    val voices: List<ClipVoiceFactory>,
    val dsp: (() -> Dsp)?,
    /** Track volume / automation × master at a timeline frame (applied after the track's effects). */
    val postGain: (Long) -> Float,
    /** Whether the chain made by [dsp] holds state (false only for a chain known to be stateless, latency 0 – checked when opened). */
    val dspStateful: Boolean = true,
) {
    init {
        require(voices.map { it.clipId }.distinct().size == voices.size) { "one voice per logical clip, not per piece" }
        require(voices.all { it.startFrame >= 0 && it.endFrame > it.startFrame }) { "voice range" }
    }

    /** Whether the track must be processed from the timeline's start to be right at a later frame. */
    val needsHistory: Boolean get() = (dsp != null && dspStateful) || voices.any { it.needsHistory }
}

/**
 * One track's audio, rendered in order: every frame goes through the SAME track chain – a gap is silence fed through
 * it, so an echo rings on through gaps and the clips after. Voices are opened when they start and closed when they
 * end (a long project never holds all its decoders). After a failure the session can't be used again.
 */
internal class TrackSession(
    private val format: TrackFormat,
    private val plan: TrackPlan,
    private val live: LiveState,
    private val checkCancelled: () -> Unit,
    private val maxBlockFrames: Int,
    /** The first frame rendered: 0, or later only for a track with no history ([TrackPlan.needsHistory] false). */
    internal val start: Long = 0,
) : AutoCloseable {
    init {
        // (everything that can be checked before the chain exists is: a failure after it is made must close it)
        require(maxBlockFrames > 0)
        require(start >= 0)
        require(start == 0L || !plan.needsHistory) { "a track with history starts at the timeline's start" }
    }

    private val pending = plan.voices.sortedBy { it.startFrame }
    private val active = LinkedHashMap<Long, ClipVoice>()
    private val mix = MixBuffers.of(maxBlockFrames, format.channels)
    private val scratch = MixBuffers.of(maxBlockFrames, format.channels)
    private var nextFactory = 0
    private var position = start
    private var primed = false
    private var closed = false
    private var failed = false

    /** (tests: how many voices were open at once, at most) */
    var mostOpen = 0
        private set

    // The chain last: made after every buffer, and closed (once) if anything after its making fails – the caller never
    // gets an object to close then.
    private val dsp: Dsp?
    private val latency: Int

    init {
        val d = plan.dsp?.invoke()
        try {
            val l = d?.latency ?: 0
            require(l >= 0) { "latency" }
            // (the plan said this track holds no state: checked against the chain it really got)
            if (start > 0 && d != null) check(startsAnywhere(true, d)) { "track ${plan.key}'s chain holds state: planned as stateless" }
            d?.let { live.register(ChainKey(true, plan.key), it) }
            dsp = d
            latency = l
        } catch (e: Throwable) {
            if (d != null) runCatching { d.close() }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }

    /** Exactly [frames] frames from timeline frame [timelineFrame], the next in order, into [dest]. */
    fun render(timelineFrame: Long, frames: Int, dest: FloatArray) {
        check(!closed && !failed) { "track session closed or failed" }
        require(timelineFrame == position) { "not in order: a seek is a new session" }
        require(frames in 1..maxBlockFrames)
        require(dest.size >= frames * format.channels)
        try {
            if (!primed) {
                primed = true
                // (the chain's look-ahead: its first output frames are for input before the start)
                var done = 0
                while (done < latency) {
                    val n = minOf(latency - done, maxBlockFrames)
                    input(position + done, n)
                    dsp!!.process(mix, n)
                    done += n
                }
            }
            input(position + latency, frames)
            dsp?.process(mix, frames)
            val ch = format.channels
            for (f in 0 until frames) {
                val g = plan.postGain(position + f)
                check(g.isFinite()) { "track gain" }
                for (c in 0 until ch) dest[f * ch + c] = mix[f * ch + c] * g
            }
            position += frames
        } catch (e: Throwable) {
            failed = true
            throw e
        }
    }

    /** The voices' sum for input frames [from, from + frames) into [mix]. */
    private fun input(from: Long, frames: Int) {
        checkCancelled()
        val until = from + frames
        val ch = format.channels
        java.util.Arrays.fill(mix, 0, frames * ch, 0f)
        while (nextFactory < pending.size && pending[nextFactory].startFrame < until) {
            val factory = pending[nextFactory++]
            if (factory.endFrame <= from) continue // (wholly before a jumped-to start)
            val voice = factory.open(format, live, maxBlockFrames)
            try {
                check(voice.clipId == factory.clipId && voice.startFrame == factory.startFrame && voice.endFrame == factory.endFrame) { "voice doesn't match its plan" }
            } catch (e: Throwable) {
                runCatching { voice.close() }.onFailure { e.addSuppressed(it) }
                throw e
            }
            active[voice.clipId] = voice
            mostOpen = maxOf(mostOpen, active.size)
        }
        for (voice in active.values) {
            checkCancelled()
            val a = maxOf(from, voice.startFrame)
            val b = minOf(until, voice.endFrame)
            if (b <= a) continue
            val n = (b - a).toInt()
            voice.render(a, n, scratch)
            val off = ((a - from) * ch).toInt()
            for (i in 0 until n * ch) mix[off + i] += scratch[i]
        }
        val it = active.values.iterator()
        while (it.hasNext()) {
            val v = it.next()
            if (v.endFrame <= until) { it.remove(); v.close() }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        fun one(r: AutoCloseable) { try { r.close() } catch (e: Throwable) { failure?.addSuppressed(e) ?: run { failure = e } } }
        active.values.forEach(::one)
        active.clear()
        dsp?.let { live.unregister(ChainKey(true, plan.key), it); one(it) }
        failure?.let { throw it }
    }
}

/** An immutable render order: the format, the timeline's exact length in frames, its tracks, and a mono project's fold. */
internal class MixPlan(
    val format: TrackFormat,
    val totalFrames: Long,
    val tracks: List<TrackPlan>,
    val monoFold: Boolean = false,
    /** Which plan of the project this is: sessions with live controls must be of the version their [LiveBus] is at. */
    val version: Long = 0,
) {
    init {
        require(totalFrames >= 0)
        require(tracks.map { it.key }.distinct().size == tracks.size) { "one plan per track" }
    }
}

/**
 * The whole mix of a [MixPlan], from frame [at] on, in order, exactly [MixPlan.totalFrames] frames in all. Opening at a
 * later frame processes each track with history from the start up to it without output; a track with no history jumps
 * there. [live]: the project's live controls (none for an export, which renders its frozen order) – the session takes
 * its changes from a queue of its own.
 *
 * What a seek guarantees: for a frozen plan and a fixed set of parameters – the plan's values with the overrides in
 * force when the session opens, as if they had held from the timeline's start – the audio from [at] on is the same as
 * that part of a render from the start with those same parameters. It does NOT replay a history of interactive
 * changes: a drag that happened at some point of an earlier session is, in the new one, a value that held all along
 * (its earlier echoes, say, sound with the dragged value), so a seek during or after a drag may differ from what that
 * earlier session played. A committed edit is part of the plan and is replayed exactly.
 */
/**
 * Brings [tracks] from their start to [at], what they render thrown away (a seek's warm-up). On up to [threads] threads
 * (7a): each track on one, its own buffer – they share nothing but the session's live state, which is synchronized, and
 * take no live change meanwhile. The first failure (or cancellation) stops the others at their next block and is thrown
 * once they have stopped; the caller closes the tracks.
 */
private fun warmUp(
    tracks: List<TrackSession>, at: Long, block: Int, channels: Int, threads: Int,
    checkCancelled: () -> Unit, warmed: (Long) -> Unit,
) {
    if (tracks.isEmpty()) return
    val total = tracks.sumOf { at - it.start }.coerceAtLeast(1)
    val done = java.util.concurrent.atomic.AtomicLong()
    fun report(n: Int) { warmed(at * done.addAndGet(n.toLong()) / total) }
    fun run(t: TrackSession, stop: () -> Unit) {
        val discard = MixBuffers.of(block, channels)
        var f = t.start
        while (f < at) {
            stop()
            val n = minOf(block.toLong(), at - f).toInt()
            t.render(f, n, discard)
            f += n
            report(n)
        }
    }
    if (threads <= 1 || tracks.size == 1) { for (t in tracks) run(t) {}; return }
    val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>()
    val stop = { if (failure.get() != null) throw java.util.concurrent.CancellationException("another track failed") }
    // (the caller's thread takes the first track; the pool the others, as many at once as there are threads)
    val pool = MixWarm.pool(threads)
    val futures = tracks.drop(1).map { t -> pool.submit { try { run(t, stop) } catch (e: Throwable) { failure.compareAndSet(null, e) } } }
    try { run(tracks[0], stop) } catch (e: Throwable) { failure.compareAndSet(null, e) }
    for (fu in futures) {
        while (true) {
            try { fu.get(); break } catch (e: InterruptedException) { failure.compareAndSet(null, e) } catch (e: java.util.concurrent.ExecutionException) { failure.compareAndSet(null, e.cause ?: e); break }
        }
    }
    // (checked once more: a cancellation while the others finished)
    failure.get()?.let { throw it }
    checkCancelled()
}

/** The warm-up's threads (7a): daemons, shared by every session, as many as the most a warm-up asked for. */
internal object MixWarm {
    private var executor: java.util.concurrent.ThreadPoolExecutor? = null
    @Synchronized fun pool(threads: Int): java.util.concurrent.ExecutorService {
        val e = executor
        if (e != null && e.maximumPoolSize >= threads - 1) return e
        val n = maxOf(1, threads - 1)
        return java.util.concurrent.ThreadPoolExecutor(n, n, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue()) { r ->
            Thread(r, "klipp-mix-warm").apply { isDaemon = true }
        }.also { it.allowCoreThreadTimeOut(true); executor = it }   // (the smaller one isn't shut: a warm-up may be handing it work; its threads end idle)
    }
}

internal class MixSession private constructor(
    private val plan: MixPlan,
    private val bus: LiveBus?,
    private val queue: LiveQueue?,
    private val checkCancelled: () -> Unit,
    private val maxBlockFrames: Int,
    private val live: LiveState,
    private val tracks: List<TrackSession>,
    private var position: Long,
    /** A track's block (made in [open], inside its recovery: the constructor itself can't fail). */
    private val tmp: FloatArray,
) : AutoCloseable {
    private var closed = false
    private var failed = false

    val frame: Long get() = position

    /** (tests: live changes waiting for the next block) */
    internal val liveWaiting: Int get() = queue?.waiting ?: 0

    companion object {
        fun open(
            plan: MixPlan, at: Long = 0, live: LiveBus? = null,
            checkCancelled: () -> Unit = {}, maxBlockFrames: Int = 1024,
            /** The warm-up's progress: the frame it has reached (towards [at]; with several tracks, their share done). */
            warmed: (Long) -> Unit = {},
            /**
             * Threads the warm-up may run its tracks on (7a). The tracks are independent until they are summed, and the
             * live changes are taken once before it (none during it): each track's state at [at] – and so everything
             * rendered after – is the same as warmed one after another.
             */
            threads: Int = 1,
        ): MixSession {
            require(at in 0..plan.totalFrames) { "outside the timeline" }
            require(maxBlockFrames > 0)
            val state = LiveState()
            val queue = live?.subscribe(plan.version)
            val opened = ArrayList<TrackSession>()
            // Everything from the subscription on – the tracks, their warm-up, the session itself – is undone if any of
            // it fails: the caller gets a session to close, or nothing left open.
            try {
                // (taken before the chains exist: the overrides are kept and given to each chain as it opens)
                queue?.drain(state)
                for (t in plan.tracks) {
                    val start = if (t.needsHistory) 0L else at
                    opened += TrackSession(plan.format, t, state, checkCancelled, maxBlockFrames, start)
                }
                warmUp(opened.filter { it.start < at }, at, maxBlockFrames, plan.format.channels, threads, checkCancelled, warmed)
                val tmp = MixBuffers.of(maxBlockFrames, plan.format.channels)
                return MixSession(plan, live, queue, checkCancelled, maxBlockFrames, state, opened, at, tmp)
            } catch (e: Throwable) {
                for (s in opened) runCatching { s.close() }.onFailure { e.addSuppressed(it) }
                queue?.let { live.unsubscribe(it) }
                throw e
            }
        }
    }

    /** The next [frames] frames (from [timelineFrame], which must be [frame]) into [dest]. */
    fun render(timelineFrame: Long, frames: Int, dest: FloatArray) {
        check(!closed && !failed) { "mix session closed or failed" }
        require(timelineFrame == position) { "not in order: a seek is a new session" }
        require(frames in 1..maxBlockFrames)
        require(position + frames <= plan.totalFrames) { "past the timeline's end" }
        val ch = plan.format.channels
        try {
            checkCancelled()
            // (live changes only between blocks: never half a block with the old value)
            queue?.drain(live)
            java.util.Arrays.fill(dest, 0, frames * ch, 0f)
            for (t in tracks) {
                t.render(position, frames, tmp)
                for (i in 0 until frames * ch) dest[i] += tmp[i]
            }
            if (plan.monoFold && ch == 2) for (f in 0 until frames) {
                val m = 0.5f * (dest[2 * f] + dest[2 * f + 1])
                dest[2 * f] = m; dest[2 * f + 1] = m
            }
            position += frames
        } catch (e: Throwable) {
            failed = true
            throw e
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        queue?.let { bus?.unsubscribe(it) }
        var failure: Throwable? = null
        for (t in tracks) try { t.close() } catch (e: Throwable) { failure?.addSuppressed(e) ?: run { failure = e } }
        failure?.let { throw it }
    }
}

/**
 * The new audio path (F68). Off: the old path everywhere. The export's continuous mix (step 5) can be switched on only in
 * test builds, by the test bridge (TEST_HOOKS) – for its verification; the preview isn't integrated (see the design).
 */
object ContinuousAudio {
    @Volatile var export = false
        set(v) { require(!v || se.gendut.klipp.BuildConfig.TEST_HOOKS) { "the continuous mix is for test builds only" }; field = v }
    /** The preview's continuous mix (step 6) – test builds only; the preview player is rebuilt when it changes. */
    @Volatile var preview = false
        set(v) { require(!v || se.gendut.klipp.BuildConfig.TEST_HOOKS) { "the continuous mix is for test builds only" }; field = v }
}

/** A [ClipVoiceFactory] from its parts: a source opened per voice, the clip's gain, and its chain (null: none). */
internal class PlannedVoice(
    override val clipId: Long,
    override val startFrame: Long,
    override val endFrame: Long,
    private val source: () -> PcmSource,
    private val gain: (Long) -> Float = { 1f },
    private val dsp: (() -> Dsp)? = null,
    /** The source can be read from anywhere (decoded already, or seekable to the sample). */
    private val sourceRandomAccess: Boolean = false,
    /** Whether the chain made by [dsp] holds state (false: stateless, latency 0 – checked when the voice starts midway). */
    private val dspStateful: Boolean = true,
) : ClipVoiceFactory {
    // ([startsAnywhere] on what the plan says; the voice checks it on what it gets)
    override val needsHistory: Boolean get() = !(sourceRandomAccess && (dsp == null || !dspStateful))

    override fun open(format: TrackFormat, live: LiveState, maxBlockFrames: Int): ClipVoice {
        val s = source()
        val d = try { dsp?.invoke() } catch (e: Throwable) { runCatching { s.close() }.onFailure { e.addSuppressed(it) }; throw e }
        return try {
            ClipVoice(clipId, startFrame, endFrame, format, s, gain, d, live, maxBlockFrames)
        } catch (e: Throwable) {
            runCatching { d?.close() }.onFailure { e.addSuppressed(it) }
            runCatching { s.close() }.onFailure { e.addSuppressed(it) }
            throw e
        }
    }
}
