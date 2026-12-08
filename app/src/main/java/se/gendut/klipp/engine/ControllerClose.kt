package se.gendut.klipp.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A project controller closing (its screen gone): the last save, then the engine released – without waiting on the main
 * thread for the edit lock (the alpha.14 review's R01). The close ran `runBlocking { save() }` on the main thread; an
 * edit holding the lock that had to come back to the main thread to let go of it could not, and the thread stood still
 * until the timeout – then the engine was released under that edit.
 *
 * The lock free (almost always): the save is made here and now, as before – nothing holds what it waits for. The lock
 * held: nothing waits here; the save and the release run once the edit lets go ([later]), and the next controller reads
 * the project only after them ([awaitPending]) – never a project file older than the last edit.
 */
internal object ControllerClose {
    /** Where a close that couldn't be made at once is finished (the process's, not a screen's: it outlives the one closing). */
    val later: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    /** The close still being finished, if any. */
    @Volatile var pending: Job? = null
        private set

    /**
     * [save] (null: nothing to save; it runs with [lock] held) and then [release]. Returns the job finishing it when the
     * lock was held, null when it was done here.
     */
    fun close(lock: EditLock, save: (suspend () -> Unit)?, release: () -> Unit, later: CoroutineScope = this.later): Job? {
        if (lock.mutex.tryLock()) {
            try {
                if (save != null) runCatching { runBlocking { withTimeoutOrNull(2000) { save() } } }
            } finally {
                lock.mutex.unlock()
            }
            release()
            return null
        }
        val job = later.launch {
            withContext(NonCancellable) {
                try {
                    withTimeoutOrNull(10_000) { lock.withLock { if (save != null) runCatching { save() } } }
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
