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

    /** Projects being packed (a backup, a package export), how many times each – see [hold]. */
    private val held = HashMap<String, Int>()

    /**
     * [id]'s files and media stay until [unhold]: a delete refuses it meanwhile ([delete] false, [isHeld] true). Taken
     * under the store's lock – a delete already under way is waited for, and the packing then finds no project. A
     * backup read the project's pair under the edit lock, but opened its media later with nothing to stop a delete of
     * the project in between (the alpha.14 review's R03).
     */
    suspend fun hold(id: String) = lock.withLock { synchronized(held) { held[id] = (held[id] ?: 0) + 1 } }

    fun unhold(id: String) { synchronized(held) { val n = (held[id] ?: 1) - 1; if (n <= 0) held.remove(id) else held[id] = n } }

    fun isHeld(id: String): Boolean = synchronized(held) { id in held }

    /**
     * Deletes project [id]'s files – unless [mayDelete] says no (it is open), told under the lock, so a project opened
     * meanwhile is never deleted. [before] runs first (a thumbnail being written); [open] is the open project's links.
     * Its own media folder (an imported package's files), and the folders of deleted projects only it still linked,
     * go when no project – nor the open one, nor a version – links them. False when it wasn't deleted.
     */
    suspend fun delete(id: String, mayDelete: () -> Boolean, open: () -> Collection<String>, isSchemaBackup: (String) -> Boolean,
                       before: suspend () -> Unit = {}): Boolean = lock.withLock {
        if (!mayDelete() || isHeld(id)) return@withLock false
        before()
        val links = open()
        withContext(Dispatchers.IO) { deleteFiles(id, links, isSchemaBackup) }
    }

    /**
     * What a process death, or a last link gone without a delete, left behind in the projects' files; how many
     * leftovers went. A new project (a copy, a restored version, an import) whose app died between its side file and
     * its project file left the side file alone: nothing lists it, and the media folders it linked – an imported
     * project's – were kept for good, also once that project and every copy of it were deleted. Such a project goes as
     * a deleted one does ([delete]: its side files, its own media folder and the folders it alone still kept), under
     * the lock – no copy, restore or import is then between its two files. Then each media folder whose project is gone
     * and that no project links any more goes.
     *
     * Never an id that is open, held ([reserve]: an import unpacking) or has versions – by any part of the sweep: an id
     * whose versions are left is a delete that didn't finish, and its side files and folder stay with them. Nor one
     * whose project file is there in any form (being replaced, set aside), nor one changed within [minAge] (a new
     * project's first save, which doesn't take the lock). [open] is the open project's links – read, as the open id,
     * once the lock is held: the sweep is started inside an open's lock, and waits for it.
     */
    suspend fun sweepLeftovers(open: () -> Collection<String>, minAge: Long = LEFTOVER_AGE): Int = lock.withLock {
        // (on the caller's thread, as [delete] reads them: the open project's state is the main thread's)
        val openNow = openId()
        val links = open()
        withContext(Dispatchers.IO) {
            val now = System.currentTimeMillis()
            // a delete a death cut short (its marker still there – M9): finished now, whatever is left of it (versions,
            // the .prev, the media folder: a sweep never touched an id with those). Deletes and sweeps hold the same
            // lock, so the marker is no delete running now; an id open or held is still left alone
            var finished = 0
            for (n in projectDir.list().orEmpty()) if (n.endsWith(DELETING)) {
                val id = n.removeSuffix(DELETING)
                if (id == openNow || synchronized(reserved) { id in reserved } || isHeld(id)) continue
                if (deleteFiles(id, links) { false }) finished++
            }
            val all = projectDir.list().orEmpty().toSet()
            val versions = File(projectDir, "versions")
            fun untouchable(id: String) = id == openNow || synchronized(reserved) { id in reserved } || File(versions, id).exists()
            // a write's temporary file ("p1.fcproj.tmp", "p1.fcproj123.tmp", "p1.media.json123.tmp") is no project file:
            // the death that left a side file alone almost always came while the project file was being written, and
            // its temporary file stayed too – counted as the project file, it kept everything. Past [minAge] no write
            // is behind one, and it goes with the rest
            fun free(id: String) = !untouchable(id) && all.filter { it.startsWith("$id.") }.all { now - File(projectDir, it).lastModified() > minAge }
            val names = all.filterNot { it.endsWith(".tmp") }.toSet()
            val orphans = names.mapNotNull { n -> SIDE.matchEntire(n)?.groupValues?.get(1) }.toSet().filter { id ->
                names.none { it.startsWith("$id.fcproj") } && free(id)
            }
            val cleared = orphans.count { id -> deleteFiles(id, links) { false } }
            // (temporary files of ids nothing else is left of now: a death mid-write)
            val kept = projectDir.list().orEmpty().filterNot { it.endsWith(".tmp") }
            for (n in all) if (n.endsWith(".tmp")) {
                val id = n.substringBefore('.')
                if (kept.none { it.startsWith("$id.") } && free(id)) File(projectDir, n).delete()
            }
            // a media folder whose project is gone, kept for a copy that linked it, and that the copy no longer links (its
            // clips removed, its versions pruned): nothing deletes it otherwise. Read once for all the folders; when
            // a side file can't be read, none goes
            val left = projectDir.list().orEmpty().toSet()
            val inv = MediaRefs.collect(projectDir) + links
            val unused = if (!inv.complete) emptyList() else mediaRoot.listFiles { f -> f.isDirectory }.orEmpty().filter { d ->
                val id = d.name
                left.none { it.startsWith("$id.") } && !untouchable(id) && now - d.lastModified() > minAge &&
                    !inv.mayUseUnder(Uri.fromFile(d).toString())
            }
            for (d in unused) d.deleteRecursively()
            finished + cleared + unused.size
        }
    }

    private fun deleteFiles(id: String, open: Collection<String>, isSchemaBackup: (String) -> Boolean): Boolean {
        // Never interpret the versions or media root itself as a project.
        if (id.isBlank() || id == "." || id == ".." || File(id).name != id) return false
        // (marked first, unmarked last: a death in between leaves the marker, and the next sweep finishes the delete)
        val marker = File(projectDir, "$id$DELETING")
        val created = try { marker.createNewFile() } catch (_: java.io.IOException) { return false }
        if (!created && !marker.isFile) return false
        // (read before its files go: the folders of deleted projects only this one still linked)
        val left = runCatching {
            MediaRefs.foldersLeftTo(id, projectDir, mediaRoot, { Uri.fromFile(it).toString() }, { File(projectDir, "$it.fcproj").exists() })
        }.getOrDefault(emptyList())
        // Keep every recovery file and media link if the primary could not be removed.
        // An existing marker belongs to an interrupted delete and must survive for retry.
        val primary = File(projectDir, "$id.fcproj")
        if (primary.exists() && (!primary.isFile || !primary.delete())) {
            if (created) marker.delete()
            return false
        }
        for (ext in listOf("fcproj.prev", "media.json", "media.json.bak", "jpg")) File(projectDir, "$id.$ext").delete()
        projectDir.listFiles { f -> f.name.startsWith("$id.fcproj.unpaired-") }?.forEach { it.delete() }
        // (test build: the app dying here, as the memory killer can – the project's files gone, its versions and media not)
        SaveFaults.killIf(SaveFaults.At.KILL_IN_DELETE)
        // (side files kept under rescue names: they would keep the deleted project's media in use)
        projectDir.listFiles { f -> f.name.startsWith("$id.media.json") && f.name.contains(".rescued-") }?.forEach { it.delete() }
        projectDir.listFiles { f -> f.name.startsWith("$id (") && isSchemaBackup(f.name) }?.forEach { it.delete() }
        File(File(projectDir, "versions"), id).deleteRecursively()
        // media unpacked from an imported package: removed with it, unless a project (a copy of it) may still use them
        val dir = File(mediaRoot, id)
        if (dir.exists() && !MediaRefs.keepsFolder(projectDir, Uri.fromFile(dir).toString(), open)) dir.deleteRecursively()
        // and a deleted project's folder kept for this one (a copy of an imported project): now no project may use it
        for (d in left) if (!MediaRefs.keepsFolder(projectDir, Uri.fromFile(d).toString(), open)) d.deleteRecursively()
        marker.delete()
        return true
    }
}

/** A project's delete in progress ("p123.deleting"): see [ProjectStore.sweepLeftovers]. */
private const val DELETING = ".deleting"


/** How old a leftover must be before [ProjectStore.sweepLeftovers] takes it: older than any save or copy in progress. */
internal const val LEFTOVER_AGE = 10 * 60_000L

/** A project's side file or its backup ("p123.media.json", "p123.media.json.bak"): the id. */
private val SIDE = Regex("""(p\d+)\.media\.json(\.bak)?""")
