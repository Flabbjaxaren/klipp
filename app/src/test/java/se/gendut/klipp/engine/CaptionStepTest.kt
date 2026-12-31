package se.gendut.klipp.engine

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertSame
import org.junit.Test

/** Splitting a caption and swapping two texts are one undo step, all or nothing – also when the screen closes halfway. */
class CaptionStepTest {
    /** Captions and an undo history as the bridge has them: each call a step, a closed group one step. */
    private class Fake : CaptionStepEngine {
        var texts = mapOf(1L to "aa bb cc dd", 2L to "ee ff")
        /** Each step: its id and the texts before it. The first is the user's own, made earlier. */
        val undo = arrayListOf(10L to mapOf(1L to "older"))
        var redoCleared = 0
        var depth = 0
        private var next = 11L
        private var start = 0
        var topFails = false
        var beginFails = false
        var splitFails = false
        var named: Long? = 3L
        var refused: Long? = null
        var throwing = false
        /** Called after the cut, before any text is set. */
        var afterSplit: suspend () -> Unit = {}
        /** Called after each text set. */
        var afterText: suspend () -> Unit = {}

        private fun step(now: Map<Long, String>) { undo += next++ to texts; texts = now }
        private fun no() = Result.failure<Unit>(IllegalStateException("refused"))

        override suspend fun top(): Result<Long?> = if (topFails) Result.failure(IllegalStateException("unread")) else Result.success(undo.lastOrNull()?.first)
        override suspend fun begin(): Result<*> { if (beginFails) return no(); depth++; start = undo.size; return Result.success(Unit) }
        override suspend fun end(): Result<*> {
            depth--
            if (undo.size > start + 1) {
                val merged = undo.last().first to undo[start].second
                while (undo.size > start) undo.removeAt(undo.size - 1)
                undo += merged
            }
            return Result.success(Unit)
        }
        override suspend fun split(id: Long, frame: Long): Result<Long?> {
            if (splitFails) return Result.failure(IllegalStateException("too short"))
            step(texts + (3L to texts.getValue(id)))
            afterSplit()
            return Result.success(named)
        }
        override suspend fun setText(id: Long, text: String): Result<*> {
            if (id == refused) { if (throwing) throw IllegalStateException("thrown"); return no() }
            step(texts + (id to text))
            afterText()
            return Result.success(Unit)
        }
        override suspend fun undo(): Result<*> { texts = undo.removeAt(undo.size - 1).second; return Result.success(Unit) }
        override suspend fun clearRedo() { redoCleared++ }
    }

    private val whole = mapOf(1L to "aa bb cc dd", 2L to "ee ff")
    private val swapped = listOf(1L to "ee ff", 2L to "aa bb cc dd")

    private suspend fun split(f: Fake) = undoStep(f) { splitWithTexts(f, 1, 50, "aa bb" to "cc dd") }
    private suspend fun swap(f: Fake) = undoStep(f) { setTexts(f, swapped) }

    private fun assertUntouched(f: Fake) {
        assertEquals("the texts as before", whole, f.texts)
        assertEquals("only the user's own step", listOf(10L), f.undo.map { it.first })
        assertEquals("the group is closed", 0, f.depth)
    }

    @Test fun uncertainRollbackNeverRetriesUndoOrHidesTheEditingError() = runBlocking {
        for (fault in listOf("top", "missing", "undo", "end")) {
            val f = Fake()
            var reads = 0
            var undos = 0
            var warnings = 0
            val broken = object : UndoStepEngine by f {
                override suspend fun top(): Result<Long?> {
                    if (++reads == 2) {
                        if (fault == "top") error("unreadable")
                        if (fault == "missing") return Result.success(null)
                    }
                    return f.top()
                }
                override suspend fun end(): Result<*> =
                    if (fault == "end") Result.failure<Unit>(IllegalStateException("open group")) else f.end()
                override suspend fun undo(): Result<*> {
                    undos++
                    error("refused")
                }
            }
            val original = IllegalStateException("write failed")
            val result = undoStep(broken, onRollbackUncertain = { warnings++ }) {
                if (fault != "end") f.split(1, 50)
                Result.failure<Unit>(original)
            }
            assertSame(fault, original, result.exceptionOrNull())
            assertEquals(fault, 1, warnings)
            assertEquals(fault, if (fault == "undo") 1 else 0, undos)
            assertEquals(0, f.redoCleared)
        }
    }

    @Test fun aSplitGivesEachPartItsWordsAsOneStep() = runBlocking {
        val f = Fake()
        assertEquals(3L, split(f).getOrThrow())
        assertEquals(mapOf(1L to "aa bb", 2L to "ee ff", 3L to "cc dd"), f.texts)
        assertEquals("one step more", 2, f.undo.size)
        f.undo()
        assertUntouched(f)
    }

    @Test fun aSplitWithoutTheNewPartsIdIsTakenBack() = runBlocking {
        for (id in listOf(null, 0L, 1L)) {
            val f = Fake().apply { named = id }
            assertTrue("$id", split(f).isFailure)
            assertUntouched(f)
            assertEquals("the half edit can't be redone", 1, f.redoCleared)
        }
    }

    @Test fun aRefusedOrThrownTextTakesTheSplitBack() = runBlocking {
        for (part in listOf(1L, 3L)) for (thrown in listOf(false, true)) {
            val f = Fake().apply { refused = part; throwing = thrown }
            assertEquals(if (thrown) "thrown" else "refused", split(f).exceptionOrNull()?.message)
            assertUntouched(f)
        }
    }

    @Test fun aRefusedSplitLeavesTheUsersLastStep() = runBlocking {
        val f = Fake().apply { splitFails = true }
        assertEquals("too short", split(f).exceptionOrNull()?.message)
        assertUntouched(f)
        assertEquals("nothing was undone", 0, f.redoCleared)
    }

    @Test fun nothingIsBegunWhenItCouldntBeTakenBack() = runBlocking {
        for (f in listOf(Fake().apply { topFails = true }, Fake().apply { beginFails = true })) {
            assertTrue(split(f).isFailure)
            assertUntouched(f)
        }
    }

    @Test fun aSwapIsOneStepAndTakenBackWhenTheSecondTextIsRefused() = runBlocking {
        val f = Fake()
        assertTrue(swap(f).isSuccess)
        assertEquals(swapped.toMap(), f.texts)
        assertEquals(2, f.undo.size)
        val g = Fake().apply { refused = 2 }
        assertTrue(swap(g).isFailure)
        assertUntouched(g)
    }

    /** [edit] with its coroutine cancelled at its first pause: it is still done in full, and the lock let go. */
    private fun cancelledHalfway(f: Fake, pause: (suspend () -> Unit) -> Unit, edit: suspend () -> Unit) = runBlocking {
        val lock = EditLock()
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        var held = false
        pause { started.complete(Unit); gate.await() }
        val job = CoroutineScope(Job() + Dispatchers.Default).launch { lock.toTheEnd { edit(); held = lock.heldHere() } }
        started.await()
        job.cancel()
        gate.complete(Unit)
        job.join()
        assertTrue("a follow-up is made within the edit", held)
        assertFalse(lock.mutex.isLocked)
        assertEquals(0, f.depth)
        assertEquals("one step", 2, f.undo.size)
    }

    @Test fun aScreenClosedHalfwayLeavesNoHalfSplit() {
        val f = Fake()
        cancelledHalfway(f, { f.afterSplit = it }) { split(f) }
        assertEquals(mapOf(1L to "aa bb", 2L to "ee ff", 3L to "cc dd"), f.texts)
    }

    @Test fun aScreenClosedHalfwayLeavesNoHalfSwap() {
        val f = Fake()
        cancelledHalfway(f, { f.afterText = it }) { swap(f) }
        assertEquals(swapped.toMap(), f.texts)
    }

    @Test fun anEditCancelledInTheQueueIsNeverBegun() = runBlocking {
        val lock = EditLock()
        val f = Fake()
        lock.withLock {
            CoroutineScope(Job() + Dispatchers.Unconfined).launch { lock.toTheEnd { split(f) } }.cancelAndJoin()
        }
        assertUntouched(f)
        assertFalse(lock.mutex.isLocked)
    }
}
