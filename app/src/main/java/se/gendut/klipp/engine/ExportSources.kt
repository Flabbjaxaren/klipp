package se.gendut.klipp.engine

import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import android.content.Context
import android.net.Uri
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * The export's own copies of its sources (F08; the final review's point 1). Every source file the export reads – the
 * pictures and sound it encodes and what is made for it (freeze frames, reversed files, other streams' stand-ins,
 * rendered effects, the mix) – is first copied into the app's own folder, hashed while it is copied, and a copy is
 * accepted only when its hash is the source's accepted identity ([SourceIds]: the hash its generation stands for).
 * The export then reads only the copies, so a source changed while the file is made – also changed and changed back
 * with its size and change time restored – can't reach it: the published file is one whole, verified version of each
 * source.
 *
 * A copy that comes out with another hash is no evidence by itself (the file may have been written while it was read):
 * the source is read again – the same hash twice is a real change (a new generation; the export stops, said), the
 * accepted hash again means the first read caught a passing change (copied once more), anything else means the file
 * keeps changing (the export stops, said; nothing is marked changed).
 *
 * Copies are named by their hash, so what is made of them is found again in the next export of the same content; the
 * job deletes its copies when it ends, and a new job first deletes what an ended one left. Files Klipp made itself
 * (developed RAW, ProRes intermediates, normalized pictures – in its private folders) aren't copied: nothing else writes
 * them.
 */
object ExportSources {
    /** Disk space kept free beside the copies (the export's own file is written too). */
    const val MARGIN_BYTES = 256L shl 20
    private const val BLOCK = 1 shl 20
    /** The copies' change time: fixed, so per-file verdicts keyed by size and time are found again for the same content. */
    private const val FIXED_TIME = 946_684_800_000L

    /** The export's sources as copies: [copies] original → copy; [uriOf] gives the export's addresses. */
    class Frozen internal constructor(val copies: Map<Uri, Uri>, private val files: List<File>) {
        private var released = false
        fun uriOf(base: (Long) -> Uri?): (Long) -> Uri? = { item -> base(item)?.let { copies[it] ?: it } }
        /** Deletes this job's copies (and forgets them as aliases). */
        fun release() {
            synchronized(active) {
                if (released) return
                released = true
                for (c in copies.values) aliases.remove(c.toString())
                for (f in files) { runCatching { f.delete() }; active.remove(f.path) }
            }
        }
    }

    /** The export can't copy its sources: [message] says why (no space, unreadable, changed, kept changing). */
    class Refused(message: String) : IllegalStateException(message)

    /** Exact paths of parts and copies. Hold this lock for ownership changes and sweeps, never for copying or progress. */
    private val active = HashSet<String>()

    /**
     * Deletes what no running job owns: what an ended job left – also one ended by the app's process dying, whose job
     * could not delete its copies (called when the app starts and when a job begins). A job still running in this
     * process (the activity made again under a running export) keeps its files. Returns how many files went.
     */
    fun sweep(c: Context): Int = synchronized(active) {
        var n = 0
        dir(c).listFiles()?.forEach { f ->
            if (f.path !in active && f.delete()) n++
        }
        n
    }

    /** copy address → original (what is chosen per source – channel layouts, names – follows the original). */
    private val aliases = ConcurrentHashMap<String, Uri>()

    /** The original a copy stands for; null when [u] is no copy. */
    fun originalOf(u: Uri): Uri? = aliases[u.toString()]

    /** Tests: [copy] as a copy of [original] (null: forgotten). */
    @androidx.annotation.VisibleForTesting
    internal fun aliasForTest(copy: Uri, original: Uri?) { if (original == null) aliases.remove(copy.toString()) else aliases[copy.toString()] = original }

    fun dir(c: Context): File = File(c.noBackupFilesDir, "export-src")

    /** A file of Klipp's own (its private folders): nothing else writes it – not copied. */
    fun appOwned(c: Context, u: Uri): Boolean {
        if (u.scheme != "file") return false
        val p = runCatching { File(u.path ?: return false).canonicalPath }.getOrNull() ?: return false
        return listOfNotNull(c.filesDir, c.cacheDir, c.noBackupFilesDir, c.dataDir).any { d ->
            runCatching { d.canonicalPath }.getOrNull()?.let { p.startsWith("$it/") } == true
        }
    }

    // ------------------------------------------------------------------ test seams

    /** Tests: the source's bytes (null = the real reader). */
    internal var openForTest: ((Uri) -> InputStream?)? = null
    /** Tests: called after each block of a copy (to change the source while it is read). */
    internal var afterBlockForTest: ((Uri, Int) -> Unit)? = null
    /** Tests: free space (null = the file system's). */
    internal var freeForTest: (() -> Long)? = null

    private fun open(c: Context, u: Uri): InputStream? =
        openForTest?.invoke(u) ?: runCatching { c.contentResolver.openInputStream(u) }.getOrNull()

    /** The latest export had no room for its copies: simple mode then offers to read the files in place, as the message says. */
    var noRoom by androidx.compose.runtime.mutableStateOf(false)
        private set
    internal fun setNoRoomForTest(on: Boolean) { noRoom = on }

    /** Keep the snapshot generation for originals. Only new reads need a baseline. */
    internal fun expectedGenerations(known: Map<Uri, Int>, reads: List<Uri>): Map<Uri, Int> =
        reads.associateWith { known[it] ?: SourceIds.gen(it) }

    /**
     * Copies [sources] (the ones that aren't Klipp's own) for one export. [known]: the generations the project was made
     * against – a source whose generation moved (or whose change is still being dealt with) stops the export, as the
     * in-place check did. [progress]: 0..100 by bytes. Throws [Refused] (or [SourceChangedException]) with the reason;
     * cancellation deletes what was copied.
     */
    suspend fun freeze(c: Context, sources: List<Uri>, known: Map<Uri, Int>, job: String, progress: (Int) -> Unit = {}): Frozen {
        val d = dir(c).apply { mkdirs() }
        val todo = sources.distinct().filter { !appOwned(c, it) }
        if (todo.isEmpty()) return Frozen(emptyMap(), emptyList())
        // what an ended job left (not a running one's); then this job's parts are its own
        sweep(c)
        // A single provider read decides both availability and size. Unknown lengths count as zero.
        var required = MARGIN_BYTES
        var overflow = false
        for (u in todo) {
            val size = SourceIds.cheapNow(c, u)?.first
                ?: throw Refused(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(u)))
            if (size > Long.MAX_VALUE - required) {
                required = Long.MAX_VALUE
                overflow = true
            } else required += size.coerceAtLeast(0L)
        }
        val free = freeForTest?.invoke() ?: runCatching { android.os.StatFs(d.path).availableBytes }.getOrDefault(Long.MAX_VALUE)
        noRoom = overflow || required > free
        if (noRoom) throw Refused(Str.t(R.string.export_sources_no_space, gb(required), gb(free)))
        val total = required - MARGIN_BYTES
        val copies = LinkedHashMap<Uri, Uri>()
        val files = ArrayList<File>()
        val frozen = Frozen(copies, files)
        var done = 0L
        try {
            for ((i, u) in todo.withIndex()) {
                // Read the generation and hash from the same immutable record.
                val expected = known[u]
                val record = SourceIds.record(u)
                if (expected != null && ((record?.gen ?: 1) != expected || SourceIds.beingHandled(u))) throw SourceChangedException(Str.t(R.string.playback_source_changed_before, SourceIds.nameOf(u)))
                val accepted = record?.sha256
                val part = File(d, "$job-$i.part")
                synchronized(active) { check(active.add(part.path)) }
                try {
                    var h = copyHashing(c, u, part) { n -> done += n; progress(pct(done, total)) }
                    if (h == null || h != accepted) {
                        // read again before deciding: a copy made while the file was written isn't evidence of a change
                        val again = hashOnly(c, u)
                        when {
                            again == null || h == null && again != accepted -> throw Refused(Str.t(R.string.playback_source_unreadable, SourceIds.nameOf(u)))
                            accepted != null && again == accepted -> {
                                h = copyHashing(c, u, part) {}
                                if (h != accepted) throw Refused(Str.t(R.string.export_sources_unstable, SourceIds.nameOf(u)))
                            }
                            again == h -> {
                                // the same content read twice: what the file holds now (a new generation when it isn't the
                                // accepted one – the project then deals with it, and this export stops)
                                val g = SourceIds.accept(c, u, h)
                                if (expected != null && g != expected) throw SourceChangedException(Str.t(R.string.playback_source_changed_before, SourceIds.nameOf(u)))
                            }
                            else -> throw Refused(Str.t(R.string.export_sources_unstable, SourceIds.nameOf(u)))
                        }
                    }
                    // Jobs may overlap, even for the same source. Only reuse the name after release.
                    val stem = h.take(16)
                    val name = safe(SourceIds.nameOf(u))
                    synchronized(active) {
                        val copy = generateSequence(0) { it + 1 }
                            .map { n -> File(d, stem + (if (n == 0) "" else "-$n") + "-" + name) }
                            .first { f -> f.path !in active && !f.exists() && aliases[Uri.fromFile(f).toString()] == null }
                        if (!part.renameTo(copy)) throw Refused(Str.t(R.string.export_sources_unreadable_copy, SourceIds.nameOf(u)))
                        active += copy.path
                        files += copy
                        copy.setLastModified(FIXED_TIME)
                        val cu = Uri.fromFile(copy)
                        aliases[cu.toString()] = u
                        copies[u] = cu
                    }
                } finally {
                    synchronized(active) { runCatching { part.delete() }; active.remove(part.path) }
                }
            }
            progress(100)
            currentCoroutineContext().ensureActive()
        } catch (e: Throwable) {
            frozen.release()
            throw e
        }
        return frozen
    }

    /** Copies [u] into [to] and returns the copy's SHA-256 (hex); null when it can't be read. */
    private suspend fun copyHashing(c: Context, u: Uri, to: File, step: (Long) -> Unit): String? {
        val md = MessageDigest.getInstance("SHA-256")
        val input = open(c, u) ?: return null
        try {
            input.use { inp ->
                java.io.FileOutputStream(to).use { out ->
                    val buf = ByteArray(BLOCK)
                    var block = 0
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = inp.read(buf)
                        if (n < 0) break
                        md.update(buf, 0, n)
                        out.write(buf, 0, n)
                        step(n.toLong())
                        afterBlockForTest?.invoke(u, block++)
                    }
                    out.fd.sync()
                }
            }
        } catch (e: java.io.IOException) {
            to.delete()
            // (no space while copying: said as such)
            if (outOfSpace(e))
                throw Refused(Str.t(R.string.export_sources_no_space_during, SourceIds.nameOf(u)))
            return null
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun hashOnly(c: Context, u: Uri): String? {
        val md = MessageDigest.getInstance("SHA-256")
        val input = open(c, u) ?: return null
        return runCatching {
            input.use { inp ->
                val buf = ByteArray(BLOCK)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = inp.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrElse { if (it is kotlinx.coroutines.CancellationException) throw it else null }
    }

    private fun pct(done: Long, total: Long) = if (total <= 0) 0 else Math.round(done * 100.0 / total).toInt().coerceIn(0, 100)
    private fun gb(b: Long) = "%.1f GB".format(java.util.Locale.ROOT, b / 1e9)
    private fun safe(n: String) = n.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(60).ifEmpty { "source" }
}

/** Whether [e] – or what caused it – is a full disk: said in words, not as the system's "write failed: ENOSPC". */
internal fun outOfSpace(e: Throwable?): Boolean =
    generateSequence(e) { it.cause }.take(6).any { it.message?.contains("ENOSPC") == true || it.message?.contains("No space", ignoreCase = true) == true }
