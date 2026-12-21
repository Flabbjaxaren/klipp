package se.gendut.klipp.engine.mix

import java.util.concurrent.CancellationException

/*
 * F68 step 6: the preview's continuous mix, fed ahead of the player. Media3 reads PCM from it in order (on its playback
 * thread, never waiting); a feeder thread of its own owns the core's session and renders into a ring ahead of the read
 * point. A session started at a seek starts there with no history (MixCore): its chains are made there, its sources
 * opened there – nothing before it is computed. So:
 *
 * - Three kinds of seek ([Seek]). A new start – the user's: a new place, the end reached, a sound changed while paused –
 *   is a new session at its frame: what was rendered before is never played for it, even where it holds that frame. A
 *   start going on (a pause and play on) goes on with the session only if the user started that session (a [Seek.START]
 *   or a [Seek.ON] that began one) and it holds the frame; otherwise it begins one there. The picture's own seeks (a
 *   composition rebuilt for its picture seeking back to the playhead, a paused frame's picks, Klipp's +1 ms/−1 ms
 *   pairs, a stall's frame on) inside what is rendered just move the read point – the session goes on, its history with
 *   it; outside it they open a session at their frame that no start ever goes on with (a paused pick lands before the
 *   playhead: what it opens holds sound from before it).
 * - What is rendered is kept a while behind the read point ([trailFrames]: the playhead lies behind what the player
 *   read ahead).
 * - The latest seek wins: every new session bumps a generation; the one being made or played for an older one stops at
 *   its next block (its checkCancelled), and nothing rendered for it ever reaches the ring. A burst of seeks is let
 *   settle [settleMs] before a session is opened at all.
 * - Reading never blocks: while a session opens (its decoders seek) or the ring is empty a read gives nothing – the
 *   player buffers.
 * - Closing (the project left, the composition replaced, the player released) stops the feeder: a read after it gives
 *   nothing ever again, and the session and its chains and decoders are closed on the feeder thread.
 *
 * One feeder per plan structure (a new structure is a new feeder); its live controls come from its project's [LiveBus]
 * (keyed by the project's id and load, so one load's drags never reach another's).
 */
internal class MixFeeder(
    private val plan: MixPlan,
    private val live: LiveBus? = null,
    /** How far ahead of the read point the ring is kept (frames). */
    private val aheadFrames: Int = plan.format.sampleRate,
    /** A seek is let settle this long before its session is opened (a newer one replaces it meanwhile). */
    private val settleMs: Long = 40,
    private val block: Int = 1024,
    private val clock: () -> Long = System::nanoTime,
    /**
     * The plan a new session is opened from: its order's current one (a saved value moves the order to a new plan of
     * the same structure – [MixPreview.Entry.swap]; [plan] gives the structure: length and format).
     */
    private val current: () -> MixPlan = { plan },
    /** How much of what was read is kept behind the read point for a seek back (frames; 0: none). */
    private val trailFrames: Int = 0,
    /** Told once when the feeder fails (its thread, after [failed] is set; not when closed meanwhile). */
    private val onFailed: (MixFeeder, Throwable) -> Unit = { _, _ -> },
    /** The tracks' level meters, fed as the player reads the PCM (the preview's: [se.gendut.klipp.engine.Meters]). */
    private val meter: TrackMeter? = null,
) : AutoCloseable {
    private val ch = plan.format.channels
    private val lock = Object()

    // ---- state shared with the reader (under [lock])
    private var gen = 0L
    private var target = 0L
    private var seekAt = 0L
    /** The session now was begun by the user's start (a start going on may go on with it). */
    private var started = false
    /**
     * The ring: frames [bufStart, bufStart + bufFrames) of generation [gen], from [head] in [ring]; the read point [readAt]
     * lies within – before it the trail (kept up to [trailFrames]), from it what is ahead.
     */
    private val capacity = Math.addExact(Math.addExact(aheadFrames, block), trailFrames)
    private val ring = FloatArray(Math.multiplyExact(capacity, ch))
    private var peaks: MeterHistory? = null
    private var head = 0
    private var bufStart = 0L
    private var bufFrames = 0
    private var readAt = 0L
    private val bufEnd: Long get() = bufStart + bufFrames
    private val ahead: Int get() = (bufEnd - readAt).toInt()
    private var closed = false
    private var failure: Throwable? = null

    /** (tests) sessions opened so far, and blocks rendered for a generation that was replaced (never published). */
    @Volatile var sessionsOpened = 0; private set
    /** (tests) sessions refused as opened from a plan replaced meanwhile, and opened again from the current one. */
    @Volatile var staleReopened = 0; private set
    @Volatile var droppedBlocks = 0; private set

    private val thread = Thread(::loop, "klipp-mix-feeder").apply { isDaemon = true; start() }

    /** The timeline's length in frames. */
    val totalFrames: Long get() = plan.totalFrames

    /** The feeder's failure, if it failed (the player shows it; the feeder gives nothing after). */
    val failed: Throwable? get() = synchronized(lock) { failure }

    /** What a seek is (see the class's notes). */
    enum class Seek {
        /** The picture's own: inside what is rendered the session goes on; outside it, one no start goes on with. */
        PICTURE,
        /** A start going on (a pause and play on): with the session the user started, where it holds the frame. */
        ON,
        /** The user's new start: a new session at the frame, with no history, whatever is rendered. */
        START,
    }

    /** Play from timeline frame [frame] (clamped to the timeline), a seek of kind [kind]: the latest seek wins. */
    fun seek(frame: Long, kind: Seek = Seek.PICTURE) {
        val f = frame.coerceIn(0, plan.totalFrames)
        synchronized(lock) {
            if (closed) return
            // (inside what is rendered – ahead, kept behind, or its very end: the session goes on – for the picture's
            // seek, and for a start going on with a session the user started)
            val inside = gen > 0 && f >= bufStart && f <= bufEnd
            if (inside && (kind == Seek.PICTURE || (kind == Seek.ON && started))) {
                readAt = f
                trim()
                lock.notifyAll()
                return
            }
            // (a session opened at this very frame, nothing of it read yet, is what a new one would be: it goes on – a
            // start's seeks arriving twice, a composition rebuilt meanwhile seeking where it stands – and is the
            // user's from now if a start says so)
            if (gen > 0 && f == target && readAt == target) {
                if (kind != Seek.PICTURE) started = true
                lock.notifyAll(); return
            }
            gen++
            peaks = null
            target = f
            started = kind != Seek.PICTURE
            seekAt = clock()
            bufStart = f; bufFrames = 0; readAt = f; head = 0
            lock.notifyAll()
        }
    }

    /**
     * Nothing is ready to be read where the player reads (a session being opened – its decoders seeking – or one
     * falling behind): the player buffers for the mix, not for its picture. The stall watch waits then: its seek on
     * would only start the mix over.
     */
    val waiting: Boolean get() = synchronized(lock) { gen > 0 && !closed && failure == null && ahead <= 0 && bufEnd < plan.totalFrames }

    /**
     * Up to [frames] frames from timeline frame [frame] into [dest] – only what is rendered for the latest seek, read in
     * order from it; never waits. 0: nothing ready yet (a session opening, an empty ring, a read not at the read point);
     * −1: the timeline ended or the feeder is closed or failed.
     */
    fun read(frame: Long, frames: Int, dest: FloatArray): Int = synchronized(lock) {
        if (closed || failure != null) return -1
        if (gen == 0L) return 0
        if (frame >= plan.totalFrames) return -1
        if (frame != readAt) {
            if (frame > readAt && frame < bufEnd) readAt = frame else return 0
        }
        val n = minOf(frames, ahead)
        val from = head + (readAt - bufStart).toInt()
        for (k in 0 until n) {
            val src = ((from + k) % capacity) * ch
            System.arraycopy(ring, src, dest, k * ch, ch)
        }
        // A sink flush clears the meters. Re-reading buffered PCM must
        // restore the levels too, even when no session renders again.
        if (n > 0) peaks?.emit(readAt, readAt + n)
        readAt += n
        trim()
        lock.notifyAll()
        n
    }

    /** Frames rendered ahead of the read point now. */
    val buffered: Int get() = synchronized(lock) { ahead }

    /** Keeps at most [trailFrames] behind the read point. */
    private fun trim() {
        val excess = (readAt - bufStart - trailFrames).toInt()
        if (excess > 0) drop(excess)
    }

    private fun drop(n: Int) {
        head = (head + n) % capacity
        bufStart += n
        bufFrames -= n
    }

    /**
     * Stops the feeder: from now on a read gives nothing (at once, whatever the feeder thread is doing). It doesn't wait
     * – it is called on the main thread and Media3's playback thread: the feeder thread closes the session and everything
     * it holds when its current step returns (a decoder or effect call it is inside isn't interrupted).
     */
    override fun close() {
        synchronized(lock) {
            if (closed) return
            closed = true
            bufFrames = 0; readAt = bufStart
            lock.notifyAll()
        }
    }

    /** Closed: nothing it holds is to be heard any more. */
    val isClosed: Boolean get() = synchronized(lock) { closed }

    /** (tests) the feeder thread has ended (after [close]: the session and everything it held are closed). */
    val ended: Boolean get() = !thread.isAlive

    /** (tests) waits up to [ms] for the feeder thread to end. */
    internal fun awaitEnded(ms: Long): Boolean { thread.join(ms); return !thread.isAlive }

    // ---- the feeder thread: the only one that makes, uses and closes sessions

    private sealed class Step {
        object Stop : Step()
        object Settle : Step()
        class Open(val g: Long, val t: Long) : Step()
        class Render(val g: Long) : Step()
    }

    /** What the feeder does next (waits under the lock until there is something). */
    private fun next(sessionGen: Long): Step = synchronized(lock) {
        while (!closed && (gen == 0L || (gen == sessionGen && (ahead >= aheadFrames || bufEnd >= plan.totalFrames)))) lock.wait()
        when {
            closed -> Step.Stop
            gen != sessionGen -> {
                // (a new seek: let it settle – a newer one replaces it meanwhile)
                val wait = settleMs - (clock() - seekAt) / 1_000_000
                if (wait > 0) { lock.wait(wait); Step.Settle } else Step.Open(gen, target)
            }
            else -> Step.Render(gen)
        }
    }

    private fun loop() {
        var session: MixSession? = null
        var sessionGen = -1L
        var history: MeterHistory? = null
        val buf = FloatArray(block * ch)
        try {
            while (true) {
                when (val step = next(sessionGen)) {
                    Step.Stop -> return
                    Step.Settle -> {}
                    is Step.Open -> {
                        if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "feeder opens gen ${step.g} at frame ${step.t}")
                        session?.let { runCatching { it.close() } }
                        session = null
                        sessionGen = step.g
                        val g = step.g
                        val cancel = { if (synchronized(lock) { closed || gen != g }) throw CancellationException("replaced by a newer seek") }
                        try {
                            val opened = openCurrent(step.t, cancel)
                            session = opened.first
                            history = opened.second
                        } catch (e: CancellationException) {
                            // (replaced while opening: the next seek's turn)
                        }
                    }
                    is Step.Render -> {
                        val s = session ?: continue
                        val at = s.frame
                        val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                        if (n <= 0) continue
                        try {
                            s.render(at, n, buf)
                        } catch (e: CancellationException) {
                            continue
                        }
                        publish(step.g, at, n, buf, history)
                    }
                }
            }
        } catch (e: Throwable) {
            val said = synchronized(lock) { val open = !closed; if (open) failure = e; lock.notifyAll(); open }
            if (said) runCatching { onFailed(this, e) }
        } finally {
            session?.let { runCatching { it.close() } }
        }
    }

    /**
     * A session at [t] from the order's current plan. A plan replaced between reading it and opening the session (the
     * live controls committed to the new one meanwhile) is refused ([StalePlan]) – opened again from the current plan.
     */
    private fun openCurrent(t: Long, cancel: () -> Unit): Pair<MixSession, MeterHistory?> {
        var waits = 0
        while (true) {
            val p = current()
            try {
                sessionsOpened++
                val history = meter?.let { MeterHistory(p, capacity, block, it) }
                return MixSession.open(p, t, live, checkCancelled = cancel, maxBlockFrames = block, meter = history) to history
            } catch (e: StalePlan) {
                staleReopened++
                // (the order not moved on yet – it is in the middle of the swap, or replaced and closing: wait for either)
                if (current() === p) { cancel(); if (++waits > 400) throw e; Thread.sleep(5) }
            }
        }
    }

    /** A rendered block into the ring – only if it is still the latest seek's and follows on from what is there. */
    private fun publish(g: Long, at: Long, n: Int, buf: FloatArray, history: MeterHistory?) = synchronized(lock) {
        if (closed || gen != g || at != bufEnd) { droppedBlocks++; return@synchronized }
        // (room: the oldest of the trail goes – never what is ahead)
        val over = bufFrames + n - capacity
        if (over > 0) {
            if (over > readAt - bufStart) { droppedBlocks++; return@synchronized }
            drop(over)
        }
        for (k in 0 until n) {
            val dst = ((head + bufFrames + k) % capacity) * ch
            System.arraycopy(buf, k * ch, ring, dst, ch)
        }
        peaks = history
        bufFrames += n
        lock.notifyAll()
    }
}

/**
 * One history per session. A replaced render can only write its own history.
 * The feeder lock publishes it together with the PCM. Leave room for the
 * render in flight and the master look-ahead (bounded in MixSession.open)
 * so the writer cannot lap the oldest readable PCM, even before publish.
 */
private class MeterHistory(plan: MixPlan, capacity: Int, renderBlock: Int, val output: TrackMeter) : TrackMeter {
    private val rate = plan.format.sampleRate
    private val block = (rate / 100).coerceAtLeast(1)
    private val lead = if (plan.master == null) 0 else rate * 10
    private val slots = (capacity + renderBlock + lead) / block + 3
    private val tracks = plan.tracks.map { it.meter }.filter { it >= 0 }.distinct().toIntArray()
    private val stamps = Array(tracks.size) { LongArray(slots) { -1 } }
    private val levels = Array(tracks.size) { FloatArray(slots) }

    override fun report(track: Int, timeUs: Long, peak: Float) {
        val i = tracks.indexOf(track)
        if (i < 0) return
        val slot = ((timeUs * rate + 500_000L) / 1_000_000L / block % slots).toInt()
        levels[i][slot] = peak
        stamps[i][slot] = timeUs
    }

    // Only completed meter blocks in (from, until]. This also handles a
    // restart halfway through a block and partial reads of the same block.
    fun emit(from: Long, until: Long) {
        for (index in (from / block) until (until / block)) {
            val slot = (index % slots).toInt()
            val us = index * block * 1_000_000L / rate
            for (i in tracks.indices) {
                if (stamps[i][slot] == us) output.report(tracks[i], us, levels[i][slot])
            }
        }
    }
}
