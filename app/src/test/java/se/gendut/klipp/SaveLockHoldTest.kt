package se.gendut.klipp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.AfterSave
import se.gendut.klipp.engine.EditLock
import se.gendut.klipp.engine.SaveOutcome
import se.gendut.klipp.engine.ThumbFile
import se.gendut.klipp.engine.withLock
import java.util.concurrent.atomic.AtomicInteger

/**
 * A save holds the edit lock only while it writes the project's pair: the projects page's thumbnail (a frame decoded
 * from the first clip, up to over a second for a 4K source) is made after it, off the lock, so an edit made during the
 * save isn't held up by the decode.
 */
class SaveLockHoldTest {
    private val scope = CoroutineScope(Job() + Dispatchers.Default)
    private val after = AfterSave { work -> scope.launch { work() } }

    /** As the controller's save(): the pair written with the lock held, then the thumbnail asked for. */
    private suspend fun save(lock: EditLock, outcome: SaveOutcome, thumb: suspend () -> Unit) = lock.withLock {
        after.saved(outcome, thumb)
        outcome
    }

    @Test fun anEditDuringTheThumbnailIsNotHeldUp() = runBlocking {
        val lock = EditLock()
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        try {
            val saving = scope.launch { save(lock, SaveOutcome.SAVED) { started.complete(Unit); gate.await() } }
            assertNotNull("the thumbnail was made", withTimeoutOrNull(5000) { started.await() })
            var edited = false
            val edit = scope.launch { lock.withLock { edited = true } }
            // the thumbnail is still being made: the edit got the lock all the same
            val done = withTimeoutOrNull(2000) { edit.join(); true }
            assertEquals("the edit waited for the thumbnail", true, done)
            assertTrue(edited)
            assertFalse(lock.mutex.isLocked)
            gate.complete(Unit)
            saving.join()
            after.join()
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun noThumbnailAfterASaveThatWasNotWhole() = runBlocking {
        val lock = EditLock()
        val made = AtomicInteger()
        save(lock, SaveOutcome.FAILED) { made.incrementAndGet() }
        save(lock, SaveOutcome.SKIPPED) { made.incrementAndGet() }
        after.join()
        assertEquals(0, made.get())
        save(lock, SaveOutcome.SAVED) { made.incrementAndGet() }
        after.join()
        assertEquals(1, made.get())
        scope.cancel()
    }

    @Test fun oneThumbnailAtATime() = runBlocking {
        val lock = EditLock()
        val gate = CompletableDeferred<Unit>()
        val made = AtomicInteger()
        try {
            val saves = scope.launch {
                save(lock, SaveOutcome.SAVED) { made.incrementAndGet(); gate.await() }
                // saves while it is still being made start no other one
                save(lock, SaveOutcome.SAVED) { made.incrementAndGet() }
                save(lock, SaveOutcome.SAVED) { made.incrementAndGet() }
            }
            // (the saves are done while the first thumbnail is still being made)
            assertEquals("the saves waited for the thumbnail", true, withTimeoutOrNull(2000) { saves.join(); true })
            gate.complete(Unit)
            after.join()
            assertEquals(1, made.get())
            // once it is done, the next save makes a new one
            save(lock, SaveOutcome.SAVED) { made.incrementAndGet() }
            after.join()
            assertEquals(2, made.get())
        } finally {
            gate.complete(Unit)
            scope.cancel()
        }
    }

    @Test fun aThumbnailThatCouldNotBeMadeLeavesTheOneBefore() {
        val dir = kotlin.io.path.createTempDirectory("thumb").toFile()
        try {
            val project = java.io.File(dir, "p1.fcproj").apply { writeText("{}") }
            val f = java.io.File(dir, "p1.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
            // the encoder fails half way
            runCatching { ThumbFile.write(f, project) { it.write(byteArrayOf(9)); error("compress failed") } }
            assertArrayEquals(byteArrayOf(1, 2, 3), f.readBytes())
            // the encoder makes no image
            assertFalse(ThumbFile.write(f, project) { it.write(byteArrayOf(9)); false })
            assertArrayEquals(byteArrayOf(1, 2, 3), f.readBytes())
            // a new image replaces it whole
            assertTrue(ThumbFile.write(f, project) { it.write(byteArrayOf(4, 5)); true })
            assertArrayEquals(byteArrayOf(4, 5), f.readBytes())
            assertEquals(listOf("p1.fcproj", "p1.jpg"), dir.list()!!.sorted())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun aDeletedProjectGetsNoThumbnailBack() {
        val dir = kotlin.io.path.createTempDirectory("thumb").toFile()
        try {
            val f = java.io.File(dir, "p1.jpg")
            assertFalse(ThumbFile.write(f, java.io.File(dir, "p1.fcproj")) { it.write(byteArrayOf(4, 5)); true })
            assertEquals(emptyList<String>(), dir.list()!!.toList())
        } finally {
            dir.deleteRecursively()
        }
    }
}
