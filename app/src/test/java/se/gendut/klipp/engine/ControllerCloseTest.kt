package se.gendut.klipp.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * The alpha.14 review's R01: a controller closing on the main thread never waits there for the edit lock. A single
 * thread plays the main thread: an edit holds the lock and must come back to that thread to let go of it.
 */
class ControllerCloseTest {
    @Test fun theLockFreeTheSaveIsMadeAtOnce() {
        val lock = EditLock()
        val log = Collections.synchronizedList(ArrayList<String>())
        val job = ControllerClose.close(lock, { log += "save" }, { log += "release" })
        assertNull("done here", job)
        assertEquals(listOf("save", "release"), log)
        assertTrue(!lock.mutex.isLocked)
    }

    @Test fun anEditHoldingTheLockIsNotWaitedForOnTheMainThread() = runBlocking {
        val main = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
        val scope = CoroutineScope(SupervisorJob() + main)
        val lock = EditLock()
        val log = Collections.synchronizedList(ArrayList<String>())
        val inIo = CompletableDeferred<Unit>()
        val letGo = CompletableDeferred<Unit>()
        try {
            // the edit: the lock taken on "main", work on IO, back on "main" to let go
            scope.launch {
                lock.withLock {
                    withContext(Dispatchers.IO) { inIo.complete(Unit); letGo.await() }
                    log += "edit done"
                }
            }
            withTimeout(5000) { inIo.await() }
            // the close, on "main" itself (as onDispose): it must return at once
            val returned = CompletableDeferred<Long>()
            main.executor.execute {
                val t0 = System.nanoTime()
                ControllerClose.close(lock, { log += "save" }, { log += "release" }, later = scope)
                returned.complete((System.nanoTime() - t0) / 1_000_000)
            }
            val ms = withTimeout(5000) { returned.await() }
            assertTrue("the close waited $ms ms on the main thread", ms < 200)
            assertTrue("nothing saved before the edit let go: $log", log.isEmpty())
            letGo.complete(Unit)
            withTimeout(5000) { ControllerClose.awaitPending() }
            assertEquals("the save after the edit, then the release", listOf("edit done", "save", "release"), log.toList())
        } finally {
            main.close()
        }
    }
}
