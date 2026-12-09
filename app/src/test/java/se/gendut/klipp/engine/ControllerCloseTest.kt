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
    @Test fun theLockFreeTheSaveIsMadeThenTheRelease() = runBlocking {
        val lock = EditLock()
        val log = Collections.synchronizedList(ArrayList<String>())
        ControllerClose.close(lock, { log += "save" }, { log += "release" }, later = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        withTimeout(5000) { ControllerClose.awaitPending() }
        assertEquals(listOf("save", "release"), log.toList())
        assertTrue(!lock.mutex.isLocked)
    }

    @Test fun nothingToSaveIsReleasedAtOnce() {
        val log = Collections.synchronizedList(ArrayList<String>())
        assertNull(ControllerClose.close(EditLock(), null, { log += "release" }))
        assertEquals(listOf("release"), log.toList())
    }

    /**
     * The alpha.15 review's F02: with the lock free the save was made on the main thread, all of it – it runs
     * non-cancellable, so the 2 s timeout cut nothing – and the main thread waited for it.
     */
    @Test fun aLongSaveIsNotWaitedForOnTheMainThreadEitherWithTheLockFree() = runBlocking {
        val lock = EditLock()
        val log = Collections.synchronizedList(ArrayList<String>())
        val t0 = System.nanoTime()
        ControllerClose.close(lock, { withContext(kotlinx.coroutines.NonCancellable) { Thread.sleep(3000) }; log += "save" }, { log += "release" },
            later = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue("the close waited $ms ms", ms < 200)
        withTimeout(10_000) { ControllerClose.awaitPending() }
        assertEquals(listOf("save", "release"), log.toList())
    }

    /**
     * F02: an edit holding the lock past the wait's 10 s had the engine released under it (its next call failed, it was
     * never saved). The save and the release wait for the edit, however long it takes.
     */
    @Test fun anEditHeldLongIsNotReleasedUnder() = runBlocking {
        val lock = EditLock()
        val log = Collections.synchronizedList(ArrayList<String>())
        val held = CompletableDeferred<Unit>()
        val edit = CoroutineScope(Dispatchers.Default).launch { lock.withLock { held.complete(Unit); Thread.sleep(10_500); log += "edit done" } }
        held.await()
        ControllerClose.close(lock, { log += "save" }, { log += "release" }, later = CoroutineScope(SupervisorJob() + Dispatchers.Default))
        edit.join()
        withTimeout(5000) { ControllerClose.pending?.join() }
        assertEquals(listOf("edit done", "save", "release"), log.toList())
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
