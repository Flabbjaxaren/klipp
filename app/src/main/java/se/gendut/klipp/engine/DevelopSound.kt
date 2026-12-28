package se.gendut.klipp.engine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The RAW develop's sound ([McrawConvert]): read from the source and encoded on a thread of its own while the frames are
 * developed (A15-F19).
 *
 * It reads through a handle of its own ([open]) and closes it itself when it ends. The develop waits for it only so long
 * ([format], [await]), then goes on without it and closes what is its own: the source the frames came from, the video
 * encoder, the muxer. The sound used to read the develop's own handle – one still busy when the develop gave up on it (a
 * decoder that stopped answering, a long read in the native library) went on reading a handle closed under it. Now what
 * it still does then is on what is its own: it is told to stop ([stop]) and lets its codec and its handle go as it ends.
 *
 * [work]: the sound from the open handle – told when to stop, and where to give its format as soon as the encoder has
 * it; null when the source has none. Whatever it throws is kept ([failure]): the develop says why it is without sound.
 */
internal class DevelopSound<F : Any, S : Any>(
    name: String,
    private val open: () -> RawSource?,
    private val work: (h: Long, stop: () -> Boolean, onFormat: (F) -> Unit) -> S?,
) {
    private val stopping = AtomicBoolean(false)
    private val format = CompletableFuture<F?>()
    private val sound = CompletableFuture<S?>()

    /** What ended it with an error (null: none, or not ended yet). Set before [done]. */
    @Volatile var failure: Throwable? = null
        private set

    /** How long it took (ms), once [done]. */
    @Volatile var ms = 0L
        private set

    private val thread = Thread({
        val t0 = System.nanoTime()
        var got: S? = null
        try {
            val source = open() ?: error("the source could not be opened for its sound")
            // (closed here, by the thread that read it – whatever the develop has closed meanwhile)
            got = source.use { s -> work(s.h, stopping::get) { f -> format.complete(f) } }
        } catch (e: Throwable) {
            failure = e
        } finally {
            ms = (System.nanoTime() - t0) / 1_000_000
            format.complete(null)
            sound.complete(got)
        }
    }, name).apply { isDaemon = true }

    fun start(): DevelopSound<F, S> = apply { thread.start() }

    /** The sound's format, waited for at most [seconds]; null: none (no sound, an error) or not given in time. */
    fun format(seconds: Long): F? = runCatching { format.get(seconds, TimeUnit.SECONDS) }.getOrNull()

    /** The sound has ended (with a sound, with none, or with an error) – maybe only after the develop gave up on it. */
    val done: Boolean get() = sound.isDone

    /**
     * The sound ended within [await]'s wait – what the develop goes by. (Not [done]: a sound that ends a moment after the
     * wait ran out is done by the time it is asked, but its result was never taken – it is a sound not ready in time,
     * not a source without sound.)
     */
    @Volatile var inTime = false
        private set

    /**
     * The sound, waited for at most [ms]; null when there is none or it doesn't end by then – it is then told to stop and
     * ends by itself, letting what is its own go.
     */
    fun await(ms: Long): S? {
        val s = runCatching { sound.get(ms, TimeUnit.MILLISECONDS) }
        if (s.isFailure) { stop(); return null }
        inTime = true
        return s.getOrNull()
    }

    /** The develop is done with the sound (it ended, or was given up on): a sound still running stops at its next round. */
    fun stop() = stopping.set(true)

    /**
     * The develop [job] is done with the sound: told to [stop] and waited for a moment, as the frame readers are, so a
     * develop that has ended (a failed one too) has let its sound's handle and codec go. True when it has ended. One still
     * running then (in a native read or its codec's stop/release) goes on by itself and counts as stuck for that develop
     * after the grace time ([RawJobs.linger]), until it ends – it lets its own handle and codec go if it ever returns.
     */
    internal fun end(job: RawJobs.Job): Boolean {
        stop()
        job.step("waiting for the sound to end")
        if (join(END_WAIT_MS)) return true
        RawJobs.linger(job, thread, "the sound (${thread.name}: its own handle and codec)")
        return false
    }

    /** Waits at most [ms] for the thread to end; true when it has. */
    internal fun join(ms: Long): Boolean { joinThrough(thread, ms); return !thread.isAlive }

    private companion object {
        /** How long [end] waits for a sound told to stop (as long as for a frame reader). */
        const val END_WAIT_MS = 2_000L
    }
}

/**
 * Waits at most [ms] for [t] to end. An interrupt doesn't cut the wait short – what [t] holds would still be open when the
 * develop goes on, and what is let go after the wait never would be: it is set again once the wait is over.
 */
internal fun joinThrough(t: Thread, ms: Long) {
    val until = System.nanoTime() + ms * 1_000_000
    var interrupted = false
    while (t.isAlive) {
        val left = (until - System.nanoTime()) / 1_000_000
        if (left <= 0) break
        try { t.join(left) } catch (_: InterruptedException) { interrupted = true }
    }
    if (interrupted) Thread.currentThread().interrupt()
}
