package se.gendut.klipp

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import se.gendut.klipp.engine.EditLock
import se.gendut.klipp.engine.oneStep
import se.gendut.klipp.engine.withLock

/**
 * Several steps as one undo step (simple mode's ducking switch: a step per sound track) are made under the edit lock
 * from the group's start to its end. Opened outside the lock with each step locked on its own, an edit waiting for the
 * lock got in between two steps and became part of the group's undo step, and a save there wrote half of it to disk.
 */
class EditBatchTest {
    /** An undo step: its name and what it is made of (a merged group: every step made while it was open). */
    data class Step(val label: String, val parts: List<String>)

    /** The bridge's undo groups: they nest, and the outermost end merges every step made since its start, whoever made it. */
    class GroupLog {
        val undo = ArrayList<Step>()
        var depth = 0
        private var start = 0
        val calls = ArrayList<String>()

        @Synchronized fun begin() { calls += "begin"; if (depth == 0) start = undo.size; depth++ }
        @Synchronized fun step(name: String) { calls += name; undo += Step(name, listOf(name)) }
        @Synchronized fun end(label: String) {
            calls += "end"
            if (depth == 0) return
            depth--
            if (depth > 0 || undo.size <= start) return
            val merged = Step(label, undo.subList(start, undo.size).flatMap { it.parts })
            while (undo.size > start) undo.removeAt(undo.size - 1)
            undo += merged
        }
        /** What a save writes: every step made so far, an open group's too. */
        @Synchronized fun saved(): List<String> = undo.flatMap { it.parts }
    }

    private val scope = CoroutineScope(Job() + Dispatchers.Default)

    /**
     * Ducking on two tracks as one step; after the first track's step it waits on [gate] (the first track's long
     * transcript read or ducking run, while other edits queue for the lock – they then came before the second track).
     */
    private fun duck(lock: EditLock, log: GroupLog, started: CompletableDeferred<Unit>, gate: CompletableDeferred<Unit>) = scope.async {
        lock.oneStep({ log.begin() }, { log.end("Duck music") }) {
            for (t in listOf(1, 2)) {
                log.step("track $t")
                if (t == 1) { started.complete(Unit); gate.await() }
            }
        }
    }

    @Test fun aForeignEditQueuedDuringTheFirstTrackLandsAfterTheGroup() = runBlocking {
        val lock = EditLock()
        val log = GroupLog()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val batch = duck(lock, log, started, gate)
        started.await()
        // a sound tapped in the same sheet, an Undo, an edit over the bridge: it waits for the lock
        val foreign = scope.async { lock.withLock { log.step("foreign") } }
        delay(100)
        gate.complete(Unit)
        batch.await()
        foreign.await()
        assertEquals(listOf("begin", "track 1", "track 2", "end", "foreign"), log.calls)
        assertEquals(listOf(Step("Duck music", listOf("track 1", "track 2")), Step("foreign", listOf("foreign"))), log.undo)
        assertEquals(0, log.depth)
        assertFalse(lock.mutex.isLocked)
    }

    @Test fun noSaveSeesHalfTheGroup() = runBlocking {
        val lock = EditLock()
        val log = GroupLog()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val batch = duck(lock, log, started, gate)
        started.await()
        // the autosave a track's refresh scheduled (no delay once an older change has waited long enough)
        val save = scope.async { lock.withLock { log.saved() } }
        delay(100)
        gate.complete(Unit)
        batch.await()
        assertEquals(listOf("track 1", "track 2"), save.await())
    }

    @Test fun cancellationClosesTheGroupAndReleasesTheLock() = runBlocking {
        val lock = EditLock()
        val log = GroupLog()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val batch = scope.launch {
            lock.oneStep({ log.begin() }, { log.end("Duck music") }) {
                log.step("track 1")
                started.complete(Unit)
                gate.await()
                log.step("track 2")
            }
        }
        started.await()
        batch.cancelAndJoin()
        assertEquals(0, log.depth)
        assertFalse(lock.mutex.isLocked)
        assertFalse(lock.heldHere())
        // the next edit is a step of its own
        lock.withLock { log.step("next") }
        assertEquals(listOf(Step("Duck music", listOf("track 1")), Step("next", listOf("next"))), log.undo)
    }
}
