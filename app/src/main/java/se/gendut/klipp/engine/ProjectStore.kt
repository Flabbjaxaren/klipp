package se.gendut.klipp.engine

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The saved projects' files, changed one operation at a time: deleting a project, copying it, restoring one of its
 * versions, opening and renaming it. A delete reads which projects still link a media folder and then removes the
 * folder; a copy or a restored version written in between linked a folder that was then gone (its media lost), and a
 * project opened in between had its files deleted under it. The delete – whether it may go ahead, what is linked, the
 * removal – now runs whole under one lock, and the others do their reading and writing under the same lock.
 *
 * A new project is published whole or not at all, under the lock: a failed write removes what it made before the lock
 * is let go (another operation never sees half a project), and a cancellation waits for the write (two small files)
 * instead of stopping it halfway. Every way a project is made takes its id from [reserve].
 */
internal class ProjectStore(private val projectDir: File, private val mediaRoot: File,
                            /** The open project's id: taken, also before its first save. */
                            private val openId: () -> String? = { null }) {
    @PublishedApi internal val lock = Mutex()

    /** (tests: runs inside [create] between reading what the new project is made from and writing it) */
    @Volatile internal var pauseForTest: (suspend () -> Unit)? = null

    /** [block] alone among the project file operations (open, rename). */
    suspend inline fun <T> exclusive(block: () -> T): T = lock.withLock { block() }

    /**
     * A new project from an existing one's files (a copy, a restored version): [read] what it is made from – null when
     * there is nothing (the save failed, and that was said) – and [write] it, with no delete between the two. A [write]
     * that fails is undone ([undo]: only the files this operation made) while the lock is still held; a cancellation
     * lets the write finish – the whole project stays – and is thrown after.
     */
    suspend inline fun <T : Any> create(read: () -> T?, crossinline write: suspend (T) -> Unit, crossinline undo: () -> Unit): T? = lock.withLock {
        val v = read() ?: return@withLock null
        pauseForTest?.invoke()
        publish({ write(v) }, undo)
        v
    }

    /** [write] whole or undone ([undo]), as in [create] – for a project made outside the lock first (an import). */
    suspend inline fun publish(crossinline write: suspend () -> Unit, crossinline undo: () -> Unit) {
        withContext(NonCancellable) {
            try {
                write()
            } catch (e: Throwable) {
                runCatching { undo() }
                throw e
            }
        }
    }

    private val reserved = HashSet<String>()

    /** (tests: the clock new ids are taken from) */
    @Volatile internal var clockForTest: (() -> Long)? = null

    /**
     * A new project's id, held for the caller until [release]: none that a project's files (its versions, leftovers),
     * thumbnail or media folder have, that [inUse] says is taken (the open project, not saved yet) or that another
     * operation holds while it makes its project. Copies, restored versions, imports and new projects all take theirs
     * here: the time alone, picked by each on its own, could give two of them the same id.
     */
    fun reserve(inUse: (String) -> Boolean = { false }): String = synchronized(reserved) {
        var t = clockForTest?.invoke() ?: System.currentTimeMillis()
        val names = projectDir.list().orEmpty()
        val open = openId()
        fun taken(id: String) = id in reserved || id == open || inUse(id) || File(mediaRoot, id).exists() || File(File(projectDir, "versions"), id).exists() ||
            names.any { it.startsWith("$id.") || it.startsWith("$id (") }
        while (taken("p$t")) t++
        "p$t".also { reserved += it }
    }

    fun release(id: String) { synchronized(reserved) { reserved -= id } }

    /**
     * Deletes project [id]'s files – unless [mayDelete] says no (it is open), told under the lock, so a project opened
     * meanwhile is never deleted. [before] runs first (a thumbnail being written); [open] is the open project's links.
     * Its own media folder (an imported package's files), and the folders of deleted projects only it still linked,
     * go when no project – nor the open one, nor a version – links them. False when it wasn't deleted.
     */
    suspend fun delete(id: String, mayDelete: () -> Boolean, open: () -> Collection<String>, isSchemaBackup: (String) -> Boolean,
                       before: suspend () -> Unit = {}): Boolean = lock.withLock {
        if (!mayDelete()) return@withLock false
        before()
        val links = open()
        withContext(Dispatchers.IO) { deleteFiles(id, links, isSchemaBackup) }
        true
    }

    private fun deleteFiles(id: String, open: Collection<String>, isSchemaBackup: (String) -> Boolean) {
        // (read before its files go: the folders of deleted projects only this one still linked)
        val left = runCatching {
            MediaRefs.foldersLeftTo(id, projectDir, mediaRoot, { Uri.fromFile(it).toString() }, { File(projectDir, "$it.fcproj").exists() })
        }.getOrDefault(emptyList())
        for (ext in listOf("fcproj", "fcproj.prev", "media.json", "media.json.bak", "jpg")) File(projectDir, "$id.$ext").delete()
        projectDir.listFiles { f -> f.name.startsWith("$id.fcproj.unpaired-") }?.forEach { it.delete() }
        // (side files kept under rescue names: they would keep the deleted project's media in use)
        projectDir.listFiles { f -> f.name.startsWith("$id.media.json") && f.name.contains(".rescued-") }?.forEach { it.delete() }
        projectDir.listFiles { f -> f.name.startsWith("$id (") && isSchemaBackup(f.name) }?.forEach { it.delete() }
        File(File(projectDir, "versions"), id).deleteRecursively()
        // media unpacked from an imported package: removed with it, unless a project (a copy of it) may still use them
        val dir = File(mediaRoot, id)
        if (dir.exists() && !MediaRefs.keepsFolder(projectDir, Uri.fromFile(dir).toString(), open)) dir.deleteRecursively()
        // and a deleted project's folder kept for this one (a copy of an imported project): now no project may use it
        for (d in left) if (!MediaRefs.keepsFolder(projectDir, Uri.fromFile(d).toString(), open)) d.deleteRecursively()
    }
}
