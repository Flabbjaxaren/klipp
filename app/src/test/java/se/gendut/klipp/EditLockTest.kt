package se.gendut.klipp

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.EditLock
import se.gendut.klipp.engine.FillStep
import se.gendut.klipp.engine.withLock

/**
 * The edit lock knows which coroutine holds it, so a follow-up to an edit (new clips filling the frame) is done within
 * that edit instead of queueing behind the next one – and which undo step such a follow-up joins.
 */
class EditLockTest {
    private suspend fun early(lock: EditLock): Int { lock.withLock { return 1 } }

    @Test fun theLockKnowsItsHolder() = runBlocking {
        val lock = EditLock()
        assertFalse(lock.heldHere())
        lock.withLock {
            assertTrue(lock.heldHere())
            // still the same edit on another thread
            withContext(Dispatchers.Default) { assertTrue(lock.heldHere()) }
            // a coroutine of its own – the app's follow-up jobs are launched like this – does not hold it
            val other = CoroutineScope(Job() + Dispatchers.Default).async { lock.heldHere() }
            assertFalse(other.await())
        }
        assertFalse(lock.heldHere())
    }

    @Test fun theLockIsReleasedHoweverTheBlockEnds() = runBlocking {
        val lock = EditLock()
        assertEquals(1, early(lock))
        assertFalse(lock.mutex.isLocked)
        runCatching { lock.withLock { error("an edit that failed") } }
        assertFalse(lock.mutex.isLocked)
        assertFalse(lock.heldHere())
        // one at a time: a second edit waits for the first
        val order = ArrayList<String>()
        val scope = CoroutineScope(Job() + Dispatchers.Default)
        lock.withLock {
            val waiting = scope.async { lock.withLock { synchronized(order) { order += "second" } } }
            kotlinx.coroutines.delay(50)
            synchronized(order) { order += "first" }
            waiting
        }.await()
        assertEquals(listOf("first", "second"), order)
    }

    @Test fun anAutomaticFillJoinsTheStepThatAddedTheClipsOnlyWhileItIsTheLatest() {
        assertTrue(FillStep.joins(adding = 7, latest = 7))
        // another edit got in between: joined to "the latest" the fill became a part of that edit
        assertFalse(FillStep.joins(adding = 7, latest = 8))
        assertFalse(FillStep.joins(adding = null, latest = 8))
        assertFalse(FillStep.joins(adding = 7, latest = null))
    }
}
