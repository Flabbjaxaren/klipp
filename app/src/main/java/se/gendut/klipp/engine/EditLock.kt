package se.gendut.klipp.engine

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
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

/**
 * Several steps as one undo step, with the lock held from the group's start to its end: [begin] opens the engine's
 * group, [block] makes the steps and [end] closes the group, even on cancellation. [block] runs with the lock held, so
 * it calls the controller's bodies that expect that, never its public edits – they take the lock themselves and would
 * wait for ever (it isn't reentrant). Simple mode's ducking switch opened its group outside the lock and locked each
 * sound track's step on its own: an edit waiting for the lock (a sound tapped in the same sheet, an Undo) got in
 * between two tracks and became part of the ducking's undo step, and an autosave there wrote half of it to disk.
 */
suspend fun <T> EditLock.oneStep(begin: suspend () -> Unit, end: suspend () -> Unit, block: suspend () -> T): T = withLock {
    // (opened in full once the lock is taken: a group the engine opened but that was never closed took in every later step)
    withContext(NonCancellable) { begin() }
    try {
        block()
    } finally {
        withContext(NonCancellable) { end() }
    }
}
