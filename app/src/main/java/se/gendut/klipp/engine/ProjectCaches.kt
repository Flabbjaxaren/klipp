package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import java.io.File

/**
 * One project's generated caches (F0664): its proxies, pre-rendered pieces and node caches, cleared without touching
 * another project's. The caches are shared by all projects and named by hashes, so whose a file is, is told by what it
 * was made from: each cache keeps the source address of its files, and a file is the project's when it was made from a
 * source that only this project links – no other project, none of their versions, backups or rescued side files, nor
 * the open project's unsaved links. Media two projects share keeps its caches, and so does a file whose source isn't
 * known. When any side file can't be read nothing is cleared: what it links can't be told.
 *
 * Never cleared here: the media itself, and what a project links as its media – RAW develops,
 * pictures, voice-overs, an imported package's files. A develop is generated, but the timeline plays that very file and
 * its RAW video may be gone. The proxies and renders made from a develop are cleared as any others.
 */
internal object ProjectCaches {
    /** The project open now: its id and its links (also those not saved yet). */
    class Open(val id: String, val links: Collection<String>)

    /** The addresses only project [id] links, and how many of its addresses are shared (or may be); null: can't be told. */
    class Owned(val only: Set<String>, val shared: Int)

    /** Whether side file [f] is project [id]'s: its own, its backup, a rescued one or a version's. */
    private fun isOf(id: String, f: File) = f.name.startsWith("$id.media.json") ||
        (f.parentFile?.name == id && f.parentFile?.parentFile?.name == "versions")

    /** Reads the projects' side files: off the main thread. */
    fun owned(projectDir: File, id: String, open: Open?, io: PairIo = DiskPairIo): Owned? {
        val mine = MediaRefs.collect(projectDir, io) { MediaRefs.isSideFile(it) && isOf(id, it) } +
            open?.takeIf { it.id == id }?.links.orEmpty()
        val others = MediaRefs.collect(projectDir, io) { MediaRefs.isSideFile(it) && !isOf(id, it) } +
            open?.takeIf { it.id != id }?.links.orEmpty()
        if (!mine.complete || !others.complete) return null
        val only = mine.uris.filterTo(HashSet()) { !others.mayUse(it) }
        return Owned(only, mine.uris.size - only.size)
    }

    /** [only] as the caches name them: a ProRes source's proxies and renders are made from its intermediate. */
    private fun asPlayed(c: Context, only: Set<String>): Set<String> {
        ProRes.init(c)
        return only + only.mapNotNull { u -> ProRes.playable(Uri.parse(u))?.toString() }
    }

    /** What clearing project [id]'s caches would free; null when it can't be told. Main thread. */
    suspend fun use(c: Context, projectDir: File, id: String, open: () -> Open?): se.gendut.klipp.ProjectCacheUse? {
        val now = open()
        RenderCache.init(c); NodeCache.init(c); Proxies.init(c)
        return withContext(Dispatchers.IO) {
            val o = owned(projectDir, id, now) ?: return@withContext null
            val s = asPlayed(c, o.only)
            se.gendut.klipp.ProjectCacheUse(Proxies.sizeOf(c, s), RenderCache.sizeOf(s), NodeCache.sizeOf(c, s), o.shared)
        }
    }

    /**
     * Clears project [id]'s caches; the bytes freed, or null when whose they are can't be told (nothing is cleared then).
     * Main thread, with no project opened, saved, copied or deleted meanwhile (the caller holds the project store's and
     * the edit lock). Finished whole even when the caller is cancelled: an index never names files that are gone.
     */
    suspend fun clear(c: Context, projectDir: File, id: String, open: () -> Open?): Long? = withContext(NonCancellable) {
        RenderCache.init(c); NodeCache.init(c); Proxies.init(c)
        val before = open()
        val o = withContext(Dispatchers.IO) { owned(projectDir, id, before) } ?: return@withContext null
        // (a file linked by the open project while the side files were read counts too)
        val now = open()
        val only = if (now == null || now.id == id) o.only else o.only - now.links.toSet()
        val s = asPlayed(c, only)
        if (s.isEmpty()) return@withContext 0L
        // the renders first: they read the proxies
        if (now?.id == id) RenderCache.stopForClear()
        val renders = withContext(Dispatchers.IO) { RenderCache.clearFor(s) }
        val freed = renders + NodeCache.clearFor(c, s) + Proxies.clearFor(c, s)
        RenderCache.clearedFor()
        se.gendut.klipp.CrashReport.note("project caches cleared: ${only.size} sources, ${o.shared} shared kept, ${freed shr 20} MB")
        freed
    }
}
