package se.gendut.klipp.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A project controller closing (its screen gone): the last save, then the engine released – never waited for on the main
 * thread. The close ran `runBlocking { save() }` on the main thread; an edit holding the lock that had to come back to
 * the main thread to let go of it could not, and the thread stood still until the timeout – then the engine was released
 * under that edit (the alpha.14 review's R01). With the lock free the save was still made there, all of it (it runs
 * non-cancellable: the 2 s timeout cut nothing), and an edit holding the lock past 10 s had the engine released under it
 * – its next call failed and it was never saved (the alpha.15 review's F02).
 *
 * Now: nothing to save – released at once (with the lock free; else once the edit lets go). A save – made and the engine
 * released in [later], after the edit holding the lock (if any) lets go, however long that takes; the next controller
 * reads the project only after them ([awaitPending]) – never a project file older than the last edit.
 */
internal object ControllerClose {
    /** Where a close is finished (the process's, not a screen's: it outlives the one closing). */
    val later: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The close still being finished, if any. */
    @Volatile var pending: Job? = null
        private set

    /**
     * [save] (null: nothing to save; it runs with [lock] held) and then [release]. Returns the job finishing it, or null
     * when it was done here (nothing to save and the lock free).
     */
    fun close(lock: EditLock, save: (suspend () -> Unit)?, release: () -> Unit, later: CoroutineScope = this.later): Job? {
        if (save == null && lock.mutex.tryLock()) {
            try { release() } finally { lock.mutex.unlock() }
            return null
        }
        val job = later.launch {
            withContext(NonCancellable) {
                try {
                    lock.withLock { if (save != null) runCatching { save() } }
                } finally {
                    release()
                }
            }
        }
        pending = job
        return job
    }

    /** Waits (at most [timeoutMs]) for a close still being finished – before a project is read from disk. */
    suspend fun awaitPending(timeoutMs: Long = 10_000) {
        pending?.let { j -> withTimeoutOrNull(timeoutMs) { j.join() } }
    }
}
