package se.gendut.klipp.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlin.contracts.ExperimentalContracts
import kotlin.contracts.InvocationKind
import kotlin.contracts.contract

/**
 * The project's edit lock: one edit at a time, never half an undo step to disk. It knows which coroutine holds it, so
 * that what belongs to the edit under way – a follow-up found when the timeline is read again – can be done within
 * that edit ([heldHere]) instead of queueing for the lock behind whatever edit was already waiting: a follow-up that
 * came after another edit was joined to that edit's undo step.
 */
class EditLock {
    val mutex = Mutex()
    /** The coroutine holding the lock (its job), null when it is free. */
    @Volatile var holder: Job? = null

    /** The calling coroutine holds the lock – itself, or the coroutine it runs within (withContext). */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun heldHere(): Boolean {
        val h = holder ?: return false
        var j = currentCoroutineContext()[Job]
        while (j != null) {
            if (j === h) return true
            j = j.parent
        }
        return false
    }
}

/** As Mutex.withLock: [action] alone under the lock (not reentrant). */
@OptIn(ExperimentalContracts::class)
suspend inline fun <T> EditLock.withLock(action: () -> T): T {
    contract { callsInPlace(action, InvocationKind.EXACTLY_ONCE) }
    mutex.lock()
    holder = currentCoroutineContext()[Job]
    try {
        return action()
    } finally {
        holder = null
        mutex.unlock()
    }
}
