package se.gendut.klipp.engine.mix

import java.util.concurrent.CancellationException

/*
 * F68 step 6: the preview's continuous mix, fed ahead of the player. Media3 reads PCM from it in order (on its playback
 * thread, never waiting); a feeder thread of its own owns the core's session and renders into a ring ahead of the read
 * point. A seek is a new session that processes from the timeline's start (MixCore's guarantee) – seconds, in a long
 * project with effects – so:
 *
 * - The latest seek wins: every seek bumps a generation; the session being made or played for an older one stops at its
 *   next block (its checkCancelled), and nothing rendered for it ever reaches the ring. A burst of seeks (a scrub that
 *   rests, Klipp's +1 ms/−1 ms pairs, paused picks) is let settle [settleMs] before a session is opened at all.
 * - A seek inside what is already rendered just moves the read point: no new session.
 * - Reading never blocks: while a session warms up (or the ring is empty) a read gives nothing, and [warming] and
 *   [progress] say so – the player buffers, and the UI can show how far the warm-up has come.
 * - Closing (the project left, the composition replaced, the player released) stops the feeder: a read after it gives
 *   nothing ever again, and the session and its chains and decoders are closed on the feeder thread.
 *
 * One feeder per plan (a new plan – a saved edit – is a new feeder); its live controls come from its project's [LiveBus]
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
) : AutoCloseable {
    private val ch = plan.format.channels
    private val lock = Object()

    // ---- state shared with the reader (under [lock])
    private var gen = 0L
    private var target = 0L
    private var seekAt = 0L
    /** The ring: frames [ringStart, ringStart + ringFrames) of generation [gen], from [head] in [ring]. */
    private val ring = FloatArray(Math.multiplyExact(Math.addExact(aheadFrames, block), ch))
    private val capacity = aheadFrames + block
    private var head = 0
    private var ringStart = 0L
    private var ringFrames = 0
    private var closed = false
    private var failure: Throwable? = null
    @Volatile private var warmFrame = 0L
    @Volatile private var warmTarget = 0L
    @Volatile private var warmingNow = false

    /** (tests) sessions opened so far, and blocks rendered for a generation that was replaced (never published). */
    @Volatile var sessionsOpened = 0; private set
    /** (tests) sessions refused as opened from a plan replaced meanwhile, and opened again from the current one. */
    @Volatile var staleReopened = 0; private set
    @Volatile var droppedBlocks = 0; private set

    private val thread = Thread(::loop, "klipp-mix-feeder").apply { isDaemon = true; start() }

    /** The timeline's length in frames. */
    val totalFrames: Long get() = plan.totalFrames

    /** A session is being made (processing from the start up to its target): no sound yet. */
    val warming: Boolean get() = warmingNow

    /** How far the warm-up has come (0–1; 1 when not warming). */
    val progress: Float get() = if (!warmingNow || warmTarget <= 0) 1f else (warmFrame.toFloat() / warmTarget).coerceIn(0f, 1f)

    /** The feeder's failure, if it failed (the player shows it; the feeder gives nothing after). */
    val failed: Throwable? get() = synchronized(lock) { failure }

    /** Play from timeline frame [frame] (clamped to the timeline): the latest seek wins. */
    fun seek(frame: Long) {
        val f = frame.coerceIn(0, plan.totalFrames)
        synchronized(lock) {
            if (closed) return
            // (inside what is rendered for the current target: just move on to it)
            if (gen > 0 && ringFrames > 0 && f >= ringStart && f < ringStart + ringFrames) {
                drop((f - ringStart).toInt())
                lock.notifyAll()
                return
            }
            gen++
            target = f
            seekAt = clock()
            ringStart = f; ringFrames = 0; head = 0
            lock.notifyAll()
        }
    }

    /**
     * Up to [frames] frames from timeline frame [frame] into [dest] – only what is rendered for the latest seek, read in
     * order from it; never waits. 0: nothing ready yet (a warm-up, an empty ring, a read not at the read point); −1: the
     * timeline ended or the feeder is closed or failed.
     */
    fun read(frame: Long, frames: Int, dest: FloatArray): Int = synchronized(lock) {
        if (closed || failure != null) return -1
        if (gen == 0L) return 0
        if (frame >= plan.totalFrames) return -1
        if (frame != ringStart) {
            if (frame > ringStart && frame < ringStart + ringFrames) drop((frame - ringStart).toInt()) else return 0
        }
        val n = minOf(frames, ringFrames)
        for (k in 0 until n) {
            val src = ((head + k) % capacity) * ch
            System.arraycopy(ring, src, dest, k * ch, ch)
        }
        drop(n)
        lock.notifyAll()
        n
    }

    /** Frames rendered ahead of the read point now. */
    val buffered: Int get() = synchronized(lock) { ringFrames }

    private fun drop(n: Int) {
        head = (head + n) % capacity
        ringStart += n
        ringFrames -= n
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
            ringFrames = 0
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
        while (!closed && (gen == 0L || (gen == sessionGen && (ringFrames >= aheadFrames || ringStart + ringFrames >= plan.totalFrames)))) lock.wait()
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
                        warmTarget = step.t; warmFrame = 0; warmingNow = true
                        val g = step.g
                        val cancel = { if (synchronized(lock) { closed || gen != g }) throw CancellationException("replaced by a newer seek") }
                        try {
                            session = openCurrent(step.t, cancel)
                        } catch (e: CancellationException) {
                            // (replaced while warming up: the next seek's turn)
                        } finally {
                            warmingNow = false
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
                        publish(step.g, at, n, buf)
                    }
                }
            }
        } catch (e: Throwable) {
            synchronized(lock) { if (!closed) failure = e; lock.notifyAll() }
        } finally {
            session?.let { runCatching { it.close() } }
        }
    }

    /**
     * A session at [t] from the order's current plan. A plan replaced between reading it and opening the session (the
     * live controls committed to the new one meanwhile) is refused ([StalePlan]) – opened again from the current plan.
     */
    private fun openCurrent(t: Long, cancel: () -> Unit): MixSession {
        var waits = 0
        while (true) {
            val p = current()
            try {
                sessionsOpened++
                return MixSession.open(p, t, live, checkCancelled = cancel, maxBlockFrames = block, warmed = { warmFrame = it })
            } catch (e: StalePlan) {
                staleReopened++
                // (the order not moved on yet – it is in the middle of the swap, or replaced and closing: wait for either)
                if (current() === p) { cancel(); if (++waits > 400) throw e; Thread.sleep(5) }
            }
        }
    }

    /** A rendered block into the ring – only if it is still the latest seek's and follows on from what is there. */
    private fun publish(g: Long, at: Long, n: Int, buf: FloatArray) = synchronized(lock) {
        if (closed || gen != g || at != ringStart + ringFrames) { droppedBlocks++; return@synchronized }
        for (k in 0 until n) {
            val dst = ((head + ringFrames + k) % capacity) * ch
            System.arraycopy(buf, k * ch, ring, dst, ch)
        }
        ringFrames += n
        lock.notifyAll()
    }
}
