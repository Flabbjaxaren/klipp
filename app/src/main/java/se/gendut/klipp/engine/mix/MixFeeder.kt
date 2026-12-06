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
 * - A seek inside what is already rendered just moves the read point: no new session. What is rendered is kept a while
 *   behind the read point too ([trailFrames]: a composition rebuilt for its picture seeks back to the playhead, which
 *   lies behind what the player read ahead) – as long as no live change reached the session since it was rendered.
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
    /** How much of what was read is kept behind the read point for a seek back (frames; 0: none). */
    private val trailFrames: Int = 0,
    /** Told once when the feeder fails (its thread, after [failed] is set; not when closed meanwhile). */
    private val onFailed: (MixFeeder, Throwable) -> Unit = { _, _ -> },
    /** Threads a seek's warm-up may run its tracks on (7a, [MixSession.open]'s `threads`). */
    private val warmThreads: Int = 1,
    /**
     * The order's mix cache now (7b), or null. A seek inside what it holds plays from it at once – when no live control
     * overrides anything – while a session warms up behind on a thread of its own, renders on to where the cache has
     * been played and takes over there, at a block's edge.
     */
    private val cache: () -> MixCache.Handle? = { null },
) : AutoCloseable {
    private val ch = plan.format.channels
    private val lock = Object()

    // ---- state shared with the reader (under [lock])
    private var gen = 0L
    private var target = 0L
    private var seekAt = 0L
    /**
     * The ring: frames [bufStart, bufStart + bufFrames) of generation [gen], from [head] in [ring]; the read point [readAt]
     * lies within – before it the trail (kept up to [trailFrames]), from it what is ahead.
     */
    private val capacity = Math.addExact(Math.addExact(aheadFrames, block), trailFrames)
    private val ring = FloatArray(Math.multiplyExact(capacity, ch))
    private var head = 0
    private var bufStart = 0L
    private var bufFrames = 0
    private var readAt = 0L
    /** Frames before this were rendered before a live change reached the session: no seek lands on them. */
    private var validFrom = 0L
    private var stamp = -1L
    /** The live changes there were when the session now rendering was opened (its warm-up took no other). */
    @Volatile private var openChanges = 0L
    private val bufEnd: Long get() = bufStart + bufFrames
    private val ahead: Int get() = (bufEnd - readAt).toInt()
    private var closed = false
    private var failure: Throwable? = null
    @Volatile private var warmFrame = 0L
    @Volatile private var warmTarget = 0L
    @Volatile private var warmingNow = false

    /** (tests) sessions opened so far, and blocks rendered for a generation that was replaced (never published). */
    @Volatile var sessionsOpened = 0; private set
    /** (tests) seeks played from the cache, and frames a session took over from it; frames where they differed (0). */
    @Volatile var cacheSeeks = 0; private set
    @Volatile var handedOverAt = -1L; private set
    @Volatile var cacheMismatches = 0L; private set

    // ---- the cache's play (7b, under [lock]): the generation playing from it, where the session takes over (frozen when
    // the session is a block from it), the session handed over, a failure of the session behind
    private var cacheGen = -1L
    private var cacheHandle: MixCache.Handle? = null
    private var handoverAt = -1L
    private var handed: MixSession? = null
    private var behindFailure: Throwable? = null
    /** The cache stopped standing for what is heard (a live change, an override, a new plan or cache, a read failing). */
    private var cacheStopped = false

    /** (tests) called before the session behind reads the cache to compare (a seam to remove the file there). */
    @Volatile internal var beforeCompare: ((Long) -> Unit)? = null

    /** (tests) called between a cache block's read and its publishing (a seam to order the handover by). */
    @Volatile internal var beforeCachePublish: ((Long, Int) -> Unit)? = null
    /** (tests) sessions refused as opened from a plan replaced meanwhile, and opened again from the current one. */
    @Volatile var staleReopened = 0; private set
    @Volatile var droppedBlocks = 0; private set

    private val thread = Thread(::loop, "klipp-mix-feeder").apply { isDaemon = true; start() }

    /** The timeline's length in frames. */
    val totalFrames: Long get() = plan.totalFrames

    /** A session is being made (processing from the start up to its target): no sound yet. */
    val warming: Boolean get() = warmingNow || synchronized(lock) {
        // (a cache's play that can give nothing more until the session behind takes over – stopped (its file gone, a live
        // change), or run dry at the frontier (its writer paused or gone, the file cut short): as a warm-up. Then the
        // writer gives way too, and the frontier stays where it is until the handover. While the ring still holds sound
        // it isn't – a writer still filling goes on)
        cacheGen == gen && handed == null && behindFailure == null && !closed &&
            (cacheStopped || (ahead <= 0 && bufEnd < plan.totalFrames && (cacheHandle?.frontier ?: 0L) <= bufEnd))
    }

    /** How far the warm-up has come (0–1; 1 when not warming). */
    val progress: Float get() = if (!warmingNow || warmTarget <= 0) 1f else (warmFrame.toFloat() / warmTarget).coerceIn(0f, 1f)

    /** The feeder's failure, if it failed (the player shows it; the feeder gives nothing after). */
    val failed: Throwable? get() = synchronized(lock) { failure }

    /** Play from timeline frame [frame] (clamped to the timeline): the latest seek wins. */
    fun seek(frame: Long) {
        val f = frame.coerceIn(0, plan.totalFrames)
        synchronized(lock) {
            if (closed) return
            // (inside what is rendered – ahead, or kept behind – and with the live values in force now: just move to it. A
            // live change since the last block was rendered makes none of it what a new session would play)
            val fresh = (live?.changes ?: 0L) == stamp
            if (gen > 0 && fresh && bufFrames > 0 && f >= maxOf(bufStart, validFrom) && f < bufEnd) {
                readAt = f
                trim()
                lock.notifyAll()
                return
            }
            // (the very target the session being made now warms up to – a composition rebuilt meanwhile seeks to where it
            // stands: it goes on, unless a live change came since it was opened – its history would differ from a new one's)
            if (gen > 0 && bufFrames == 0 && f == target && (live?.changes ?: 0L) == openChanges) { lock.notifyAll(); return }
            gen++
            target = f
            seekAt = clock()
            bufStart = f; bufFrames = 0; readAt = f; head = 0; validFrom = f; stamp = -1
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
        if (frame != readAt) {
            if (frame > readAt && frame < bufEnd) readAt = frame else return 0
        }
        val n = minOf(frames, ahead)
        val from = head + (readAt - bufStart).toInt()
        for (k in 0 until n) {
            val src = ((from + k) % capacity) * ch
            System.arraycopy(ring, src, dest, k * ch, ch)
        }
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
                        // (a session behind the cache handed over but not taken before this seek: closed)
                        synchronized(lock) { handed?.also { handed = null }; }?.let { runCatching { it.close() } }
                        synchronized(lock) { cacheGen = -1 }
                        sessionGen = step.g
                        // (7b: inside what the cache holds, with no live control overriding: play it now, warm up behind)
                        val h = cache()
                        if (h != null && step.t < h.frontier && live?.overriding != true) {
                            openChanges = live?.changes ?: 0L
                            synchronized(lock) { cacheGen = step.g; cacheHandle = h; handoverAt = -1; handed = null; behindFailure = null; cacheStopped = false }
                            cacheSeeks++
                            if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "feeder plays gen ${step.g} from the cache (filled to ${h.frontier})")
                            behind(step.g, step.t, h)
                            continue
                        }
                        warmTarget = step.t; warmFrame = 0; warmingNow = true
                        val g = step.g
                        val cancel = { if (synchronized(lock) { closed || gen != g }) throw CancellationException("replaced by a newer seek") }
                        openChanges = live?.changes ?: 0L
                        try {
                            session = openCurrent(step.t, cancel)
                        } catch (e: CancellationException) {
                            // (replaced while warming up: the next seek's turn)
                        } finally {
                            warmingNow = false
                        }
                    }
                    is Step.Render -> {
                        if (session == null && synchronized(lock) { cacheGen == step.g }) {
                            // the cache's play: the session behind took over, or a block from the cache
                            val taken = synchronized(lock) { behindFailure?.let { throw it }; handed?.also { handed = null; cacheGen = -1 } }
                            if (taken != null) { session = taken; continue }
                            val h = synchronized(lock) { cacheHandle }!!
                            // (the cache stands for what is heard only while nothing changed since this play began: a live
                            // change or override, a new plan and cache – then the session behind, which has the change, takes
                            // over where the ring ends; until then nothing more, as in a warm-up)
                            val cur = cache()
                            val stale = (live?.changes ?: 0L) != openChanges || live?.overriding == true || cur !== h
                            val from = synchronized(lock) {
                                if (stale) cacheStopped = true
                                if (handoverAt >= 0 || gen != step.g || cacheStopped) -1L else bufEnd
                            }
                            val n = if (from < 0) 0 else try { h.read(from, minOf(block.toLong(), plan.totalFrames - from).toInt(), buf) } catch (e: java.io.IOException) {
                                // (the file gone or unreadable – cleared by the system, say: the session behind takes over)
                                synchronized(lock) { cacheStopped = true }; 0
                            }
                            if (n > 0) {
                                beforeCachePublish?.invoke(from, n)
                                // (never past a handover the session behind has frozen: published under the same lock it froze it)
                                synchronized(lock) { if (handoverAt < 0 && !cacheStopped) publish(step.g, from, n, buf, live?.changes ?: 0L) }
                            }
                            // (the session about to take over, or the cache not filled further yet: a moment)
                            else synchronized(lock) { if (gen == step.g && handed == null && behindFailure == null && !closed) lock.wait(5) }
                            continue
                        }
                        val s = session ?: continue
                        val at = s.frame
                        val n = minOf(block.toLong(), plan.totalFrames - at).toInt()
                        if (n <= 0) continue
                        // (the live changes the session can have taken by now: read before it renders – see publish)
                        val c = live?.changes ?: 0L
                        try {
                            s.render(at, n, buf)
                        } catch (e: CancellationException) {
                            continue
                        }
                        publish(step.g, at, n, buf, c)
                    }
                }
            }
        } catch (e: Throwable) {
            val said = synchronized(lock) { val open = !closed; if (open) failure = e; lock.notifyAll(); open }
            if (said) runCatching { onFailed(this, e) }
        } finally {
            session?.let { runCatching { it.close() } }
            // (a session handed over and not taken: closed too)
            synchronized(lock) { handed?.also { handed = null } }?.let { runCatching { it.close() } }
        }
    }

    /**
     * The session behind the cache's play (7b), on a thread of its own: warmed up to [t] as any seek's, it renders on –
     * what it renders thrown away, compared with the cache – to where the cache has been played (the ring's end; frozen
     * once it is a block from it) and is handed to the feeder there. A newer seek or the feeder's close stops it; its
     * failure is the feeder's.
     */
    private fun behind(g: Long, t: Long, h: MixCache.Handle) {
        Thread({
            var s: MixSession? = null
            // (a newer seek, the feeder closed – or failed: then nobody would take or close what it hands over)
            val cancel = { if (synchronized(lock) { closed || failure != null || gen != g }) throw CancellationException("replaced by a newer seek") }
            try {
                val ss = openCurrent(t, cancel)
                s = ss
                val buf = FloatArray(block * ch); val ref = FloatArray(block * ch)
                var compare = true
                while (true) {
                    val goal = synchronized(lock) {
                        cancel()
                        if (handoverAt < 0 && bufEnd - ss.frame <= block) handoverAt = bufEnd
                        if (handoverAt >= 0) handoverAt else bufEnd
                    }
                    if (ss.frame >= goal) {
                        if (synchronized(lock) { handoverAt >= 0 && ss.frame == handoverAt }) {
                            synchronized(lock) { cancel(); handed = ss; handedOverAt = ss.frame; lock.notifyAll() }
                            if (se.gendut.klipp.BuildConfig.TEST_HOOKS) android.util.Log.i("KlippMix", "session takes over gen $g at frame ${ss.frame}, $cacheMismatches frames differed")
                            s = null
                            return@Thread
                        }
                        synchronized(lock) { lock.wait(2) }
                        continue
                    }
                    val n = minOf(block.toLong(), goal - ss.frame).toInt()
                    val at = ss.frame
                    ss.render(at, n, buf)
                    // (what the cache gave for these frames: the same, bit for bit – or the cache isn't what it says. A file
                    // gone or cut short meanwhile is a cache miss, not the feeder's failure: nothing more to compare)
                    if (compare) {
                        beforeCompare?.invoke(at)
                        val got = try { h.read(at, n, ref) } catch (e: java.io.IOException) { compare = false; 0 }
                        if (got == n) for (i in 0 until n * ch) if (buf[i] != ref[i]) { cacheMismatches++; break }
                    }
                }
            } catch (e: CancellationException) {
            } catch (e: Throwable) {
                synchronized(lock) { if (gen == g) behindFailure = e; lock.notifyAll() }
            } finally {
                s?.let { runCatching { it.close() } }
            }
        }, "klipp-mix-behind").apply { isDaemon = true; start() }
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
                return MixSession.open(p, t, live, checkCancelled = cancel, maxBlockFrames = block, warmed = { warmFrame = it }, threads = warmThreads)
            } catch (e: StalePlan) {
                staleReopened++
                // (the order not moved on yet – it is in the middle of the swap, or replaced and closing: wait for either)
                if (current() === p) { cancel(); if (++waits > 400) throw e; Thread.sleep(5) }
            }
        }
    }

    /** A rendered block into the ring – only if it is still the latest seek's and follows on from what is there. */
    private fun publish(g: Long, at: Long, n: Int, buf: FloatArray, changes: Long) = synchronized(lock) {
        if (closed || gen != g || at != bufEnd) { droppedBlocks++; return@synchronized }
        // (a live change reached the session after it was opened – during its warm-up or after its first block: it is heard
        // only after the chains' latency, and its history stays in them – nothing this session renders is what a seek would
        // hear any more: a seek opens a session)
        if (changes != stamp) {
            validFrom = if (stamp < 0 && changes == openChanges) maxOf(validFrom, at) else Long.MAX_VALUE
            stamp = changes
        }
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
        bufFrames += n
        lock.notifyAll()
    }
}
