package se.gendut.klipp.engine

import java.util.concurrent.CopyOnWriteArrayList

/**
 * The video chain's reads ([VideoStill.grabFrame]) and the stopping of their jobs (review of 522): a read whose job is
 * being stopped, or could not be confirmed stopped, holds every new read back – the freeze frames' (quick and full), the
 * colour page's – so no new job ever runs beside one that may still be running. A stop is confirmed only when it was
 * done ([stopped]: the job's cancel returned, nothing left of it); a stop that failed ([failed]: cancel threw, the job
 * still reported, its file left) is never confirmed and keeps the reads refused. A stop that comes after its read gave up
 * on it ([late]) and is then done opens the way again ([onReopened]).
 *
 * Pure (no Android): the reads' threads wait here, never the main thread.
 */
internal class StopGate {
    private val lock = Object()
    /** Reads whose job is not confirmed stopped: read id → what is known ("stopping", not stopped in time, why it failed). */
    private val open = LinkedHashMap<Int, String>()
    /** Some read gave up waiting for its stop ([late]) or its stop failed since the gate was last clear. */
    private var held = false
    private val reopened = CopyOnWriteArrayList<() -> Unit>()

    /** Thrown where a read is refused or gives its frame up: a job not confirmed stopped. */
    class Unstopped(message: String) : IllegalStateException(message)

    /**
     * Before read [id] starts its job: waits at most [waitMs] until no other read's job is unconfirmed, then returns
     * (the read may start). Throws [Unstopped] when one still is – the export gets an error instead of waiting on.
     */
    fun enter(id: Int, waitMs: Long, nowMs: () -> Long = { System.nanoTime() / 1_000_000L }) {
        synchronized(lock) {
            val end = nowMs() + waitMs
            while (open.isNotEmpty()) {
                val left = end - nowMs()
                if (left <= 0) throw Unstopped("read $id refused: " + open.entries.joinToString { (k, v) -> "read $k $v" })
                lock.wait(left)
            }
        }
    }

    /** Read [id]'s job is being stopped (its wait ended): new reads wait until it is confirmed. */
    fun stopping(id: Int) = synchronized(lock) { open[id] = "stopping" }

    /**
     * Read [id] gave up waiting for its stop: still unconfirmed, marked so (true). False: it was confirmed meanwhile (the
     * stop came between the wait's end and this) – nothing is held for it.
     */
    fun late(id: Int, why: String): Boolean = synchronized(lock) {
        if (id !in open) return false
        open[id] = why
        held = true
        true
    }

    /** Read [id]'s job is confirmed stopped. Reads held back go on; after a late stop [onReopened]'s listeners are told. */
    fun stopped(id: Int) {
        val tell = synchronized(lock) {
            open.remove(id)
            lock.notifyAll()
            (open.isEmpty() && held).also { if (it) held = false }
        }
        if (tell) for (l in reopened) runCatching { l() }
    }

    /** Read [id]'s stop failed ([why]): never confirmed – new reads stay refused. */
    fun failed(id: Int, why: String) = synchronized(lock) { open[id] = "not stopped: $why"; held = true }

    /** Is a read's job unconfirmed now (a read would wait or be refused)? */
    fun closed(): Boolean = synchronized(lock) { open.isNotEmpty() }

    /** What holds the reads back (empty when nothing does). */
    fun describe(): String = synchronized(lock) { open.entries.joinToString { (k, v) -> "read $k $v" } }

    /** [l] runs (on the confirming thread) when the reads may go on again after a late or failed stop was cleared. */
    fun onReopened(l: () -> Unit) { reopened += l }
}
