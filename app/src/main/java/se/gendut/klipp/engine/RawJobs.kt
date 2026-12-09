package se.gendut.klipp.engine

import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicInteger

/**
 * RAW develops ([McrawConvert]) and the calls in them that can block for good (A15-F19, the review's point 3): a
 * MediaCodec's stop() or release(), a MediaMuxer's stop() or release(), eglSwapBuffers on the encoder's surface, a native
 * read of the RAW file (MCRAW, DNG) or a file close on storage that doesn't answer. None of them can be interrupted, and
 * a timeout around one doesn't stop it – the call goes on, and so does everything that was to come after it.
 *
 * So every develop runs on a thread of its own ([run]) that owns what it opens: its source handle, its encoder and the
 * encoder's surface, its EGL context, its muxer and the output file's descriptor. Only that thread ever calls on them, one
 * after the other, and it lets them go itself. The develop names each step and how long it may take ([Job.step],
 * [Job.call]); a step that runs past its time makes the develop **stuck**: the caller gets that as its final state
 * ([Ended.Stuck], with the call it hangs in) at once, and the thread is left where it hangs with everything it holds –
 * nothing is closed under a call that may still use it, nothing is closed twice. Should the call return after all, the
 * thread goes on, lets its own things go and publishes nothing ([Job.publish]); only then does it stop counting.
 * Threads a develop started beside it (the frame readers, the sound) are told to stop; one still running after a grace
 * time ([linger]) counts as stuck too, holding its own handle and codec until it returns.
 *
 * A stuck develop holds no lock, executor or flag the next develop, the export or the screen waits on (McrawStore's
 * import, Develop again and the full develops each wait on [run], which returns). Stuck threads are bounded: with
 * [MAX_STUCK] develops stuck, new develops are refused with a message ([refusal]) – each would most likely hang the same
 * way (a codec instance or the storage gone), and only a restart of the app gives the phone's codecs back.
 */
internal object RawJobs {
    /** Develops stuck at once before new ones are refused. */
    const val MAX_STUCK = 2

    /** How long a step of a develop may take (a frame waits at most 20 s for its read, then a draw and an encode). */
    @Volatile internal var stepMs = 60_000L
    /** How long one of the calls that end a develop may take (a codec's or muxer's stop/release, a close). */
    @Volatile internal var callMs = 30_000L
    /** How long a reader or the sound may go on after it was told to stop. */
    @Volatile internal var graceMs = 30_000L
    /** How often the caller looks at the develop's step. */
    @Volatile internal var tickMs = 250L
    /** The clock (ms). */
    internal var now: () -> Long = { System.nanoTime() / 1_000_000 }
    /** Where it is said (the crash report's trail; tests). */
    internal var note: (String) -> Unit = { se.gendut.klipp.CrashReport.note(it) }

    /** One develop on its own thread: what it is doing ([what]) and by when its next step is due. */
    class Job internal constructor(val name: String, val id: Int) {
        @Volatile var what: String = "starting"
            private set
        @Volatile internal var deadline = 0L
        private val state = AtomicInteger(RUNNING)

        /** The caller gave up on it (stuck): it publishes nothing, whatever it still does. */
        val abandoned: Boolean get() = state.get() == ABANDONED

        /** The develop is at [what], which may take [withinMs]; past that it is stuck in it. */
        fun step(what: String, withinMs: Long = stepMs) {
            this.what = what
            deadline = now() + withinMs
        }

        /**
         * A call that may block for good ([what]: the codec's stop(), a close …), given [withinMs]. Its error is returned,
         * not thrown – the next call (a release after a stop that threw) still comes.
         */
        fun call(what: String, withinMs: Long = callMs, block: () -> Unit): Throwable? {
            step(what, withinMs)
            val e = runCatching(block).exceptionOrNull()
            step("after $what")
            return e
        }

        /**
         * The develop may put its result in place (rename the file, say it is done): true once, and never after the caller
         * gave up on it (a file renamed into place for a develop the caller was told is stuck). Should putting it in place
         * hang in turn, the caller is told stuck all the same – the file may then still appear, a whole develop no one
         * was told of (a later import of the same file and settings finds it).
         */
        fun publish(): Boolean = state.compareAndSet(RUNNING, PUBLISHING)

        internal fun abandon(): Boolean = state.compareAndSet(RUNNING, ABANDONED)

        private val onAbandon = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

        /**
         * What to tell the threads this develop started (its frame readers, its sound) when it is given up on: a signal
         * only – a flag, an interrupt – never a close: each of them lets its own things go as it ends. Run by the caller
         * that gives up (it must not block).
         */
        fun onAbandon(signal: () -> Unit) { onAbandon += signal }

        internal fun signalAbandon() { onAbandon.forEach { runCatching(it) } }

        private companion object {
            const val RUNNING = 0
            const val PUBLISHING = 1
            const val ABANDONED = 2
        }
    }

    /** How a develop ended for its caller. */
    sealed class Ended<out T> {
        class Done<T>(val value: T) : Ended<T>()
        /** Stuck in [what] (left as it is, counted until it returns). */
        class Stuck(val what: String) : Ended<Nothing>()
    }

    /** A thread stuck in [what] for [job] since [since] (ms). */
    class Entry(val job: Job, val thread: String, val what: String, val since: Long)

    private val stuck = ConcurrentHashMap<Thread, Entry>()
    private val ids = AtomicInteger()

    /** Develops with a thread stuck now (the limit counts these). */
    val stuckJobs: Int get() = stuck.values.mapTo(HashSet()) { it.job }.size

    /** Threads stuck now (a develop's own, its readers, its sound). */
    val stuckThreads: Int get() = stuck.size

    /** What is stuck now (diagnostics). */
    fun stuckNow(): List<Entry> = stuck.values.toList()

    /** Why no develop may start now ([MAX_STUCK] develops stuck), or null. */
    fun refusal(): String? = if (stuckJobs >= MAX_STUCK) se.gendut.klipp.Str.t(se.gendut.klipp.R.string.mcraw_stuck_refused) else null

    /**
     * Runs [work] on a thread of its own and waits for it: its result, or [Ended.Stuck] as soon as a step runs past its
     * time – the thread is then left as it is (see the class). [work]'s error is thrown here.
     */
    fun <T> run(name: String, work: (Job) -> T): Ended<T> {
        val job = Job(name, ids.incrementAndGet()).apply { step("starting") }
        val out = CompletableFuture<T>()
        val t = Thread({
            try { out.complete(work(job)) } catch (e: Throwable) { out.completeExceptionally(e) }
        }, "raw-$name-${job.id}").apply { isDaemon = true }
        t.start()
        while (true) {
            try {
                return Ended.Done(out.get(tickMs, TimeUnit.MILLISECONDS))
            } catch (e: ExecutionException) {
                throw e.cause ?: e
            } catch (_: TimeoutException) {
            }
            // past its step's time: stuck – the thread is left in the call (a timeout here doesn't stop it, so nothing is
            // counted as stopped and nothing of it is let go). (A develop that ended just now is taken as ended.)
            if (now() > job.deadline && !out.isDone) {
                val what = job.what
                job.abandon()
                quarantine(job, t, what)
                // its readers and sound are told to stop (they hold their own handles and let them go themselves)
                job.signalAbandon()
                return Ended.Stuck(what)
            }
        }
    }

    /**
     * A thread [job] started beside it ([what]: a frame reader, the sound), told to stop: still running after [graceMs],
     * it counts as stuck until it ends. It holds its own handle and codec – nothing of it is closed from here.
     */
    fun linger(job: Job, t: Thread, what: String) {
        if (!t.isAlive) return
        Thread({
            t.join(graceMs)
            if (t.isAlive) quarantine(job, t, what)
        }, "raw-linger-${ids.incrementAndGet()}").apply { isDaemon = true }.start()
    }

    /** [t] is stuck in [what]: counted, said, and watched until it ends (it may never). */
    private fun quarantine(job: Job, t: Thread, what: String) {
        val since = now()
        stuck[t] = Entry(job, t.name, what, since)
        note("RAW develop ${job.name}: stuck in $what – the thread and what it holds are left as they are ($stuckJobs stuck)")
        Thread({
            t.join()
            stuck.remove(t)
            note("RAW develop ${job.name}: $what returned after ${(now() - since) / 1000} s – what it held is let go by its own thread")
        }, "raw-stuck-${ids.incrementAndGet()}").apply { isDaemon = true }.start()
    }

    /** Tests: nothing counted (threads still hanging keep their watchers, which find nothing to remove). */
    internal fun resetForTest() {
        stuck.clear()
        stepMs = 60_000L; callMs = 30_000L; graceMs = 30_000L; tickMs = 250L
        now = { System.nanoTime() / 1_000_000 }
        note = { se.gendut.klipp.CrashReport.note(it) }
    }
}
