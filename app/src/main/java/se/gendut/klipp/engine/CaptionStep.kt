package se.gendut.klipp.engine

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

/** Engine operations shared by edits that must be undone together. */
internal interface UndoStepEngine {
    /** The latest undo step's id, null when there is none. A failure: it couldn't be read. */
    suspend fun top(): Result<Long?>
    suspend fun begin(): Result<*>
    suspend fun end(): Result<*>
    suspend fun undo(): Result<*>
    suspend fun clearRedo()
}

internal interface CaptionStepEngine : UndoStepEngine {
    /** The id of the new right part; null when the engine named none. */
    suspend fun split(id: Long, frame: Long): Result<Long?>
    suspend fun setText(id: Long, text: String): Result<*>
}

/**
 * [action] under the lock and, once the lock is taken, to its end: a screen closed in the middle doesn't stop it. (An
 * edit still waiting for the lock is dropped as before.)
 */
internal suspend fun <T> EditLock.toTheEnd(action: suspend () -> T): T = withLock {
    withContext(NonCancellable) {
        // (this coroutine isn't a child of the one that took the lock: named as the holder, or heldHere() would say no)
        holder = currentCoroutineContext()[Job]
        action()
    }
}

/**
 * Groups the calls [edit] makes into one undo step and tries to roll them back on failure. Nothing is begun
 * when the undo history can't be read – there would be no telling whether a step is this edit's or the user's last one.
 * [onRollbackUncertain] warns when the edit may still be present. Never retry an uncertain Undo.
 * Call it within [toTheEnd].
 */
internal suspend fun <T> undoStep(
    engine: UndoStepEngine, onRollbackUncertain: () -> Unit = {}, edit: suspend () -> Result<T>,
): Result<T> {
    val top = engine.top().getOrElse { return Result.failure(it) }
    engine.begin().exceptionOrNull()?.let { return Result.failure(it) }
    val result = try { edit() } catch (e: Throwable) { Result.failure(e) }
    val ended = try { engine.end() } catch (e: Throwable) { Result.failure<Unit>(e) }
    val error = result.exceptionOrNull() ?: ended.exceptionOrNull() ?: return result
    // (the closed group is one step: one undo takes it all back, and never more than that)
    val now = runCatching { engine.top().getOrThrow() }
    val latest = now.getOrNull()
    when {
        now.isFailure -> onRollbackUncertain()
        latest == top -> if (ended.isFailure) onRollbackUncertain()
        latest == null -> onRollbackUncertain()
        runCatching { engine.undo().getOrThrow() }.isSuccess -> engine.clearRedo()
        else -> onRollbackUncertain()
    }
    return Result.failure(error)
}

/** Caption [id] in two at [frame], each part with its own of [texts]. The right part's id. Call it within [undoStep]. */
internal suspend fun splitWithTexts(engine: CaptionStepEngine, id: Long, frame: Long, texts: Pair<String, String>): Result<Long> {
    val right = engine.split(id, frame).getOrElse { return Result.failure(it) }
    // (cut, but no telling which the new part is: both would keep the whole text)
    if (right == null || right <= 0 || right == id) return Result.failure(IllegalStateException())
    return setTexts(engine, listOf(id to texts.first, right to texts.second)).map { right }
}

/** Each caption's new text, until one is refused. Call it within [undoStep]. */
internal suspend fun setTexts(engine: CaptionStepEngine, texts: List<Pair<Long, String>>): Result<Unit> {
    for ((id, text) in texts) engine.setText(id, text).exceptionOrNull()?.let { return Result.failure(it) }
    return Result.success(Unit)
}
