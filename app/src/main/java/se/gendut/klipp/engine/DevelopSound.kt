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
     * The develop [job] is done with the sound (told to [stop]): a sound still running after the grace time counts as
     * stuck for that develop ([RawJobs.linger]) until it ends – in a native read or its codec's stop/release, with its own
     * handle and codec, which it lets go itself if it ever returns.
     */
    internal fun lingerAs(job: RawJobs.Job) = RawJobs.linger(job, thread, "the sound (${thread.name}: its own handle and codec)")

    /** Waits at most [ms] for the thread to end (tests, diagnostics); true when it has. */
    internal fun join(ms: Long): Boolean { thread.join(ms); return !thread.isAlive }
}
