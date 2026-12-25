package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * What a source address holds, as caches and jobs go by it (the alpha.15 review's F08). An address (a content:// URI)
 * is no promise that the bytes behind it stay the same: a file replaced under the same name keeps its address, and
 * proxies, waveforms, scrub and freeze frames, reversed and rendered sound, develops, node caches, pre-renders, stand-ins
 * and probes made of the old file were played as the new one's – while the export read the new file.
 *
 * Per address a record: size and change time (cheap signals), the SHA-256 of all its bytes (the proof), and a
 * generation that goes up whenever the content is found changed. Every cache that keeps something made of a source keys
 * it with [tag] (the generation), so a job started on an older generation writes under a key nobody asks for again – it
 * can never be shown as current – and memory caches are told to forget ([onChanged]).
 *
 * When it is checked ([validate]): on import, project open and relink – the cheap signals at once, then the whole
 * content hashed in the background, one file at a time; the size and time being the same is no proof, so the hash is
 * made again at each of these. On return to the app: the cheap signals. The export waits for its sources to be hashed
 * ([verified]) and checks them again before it counts as saved ([changedSince]) – it never mixes an old and a new file.
 * A source that can't be read (removed, its permission gone, a provider that gives no size) keeps its record and
 * generation until it can be read again; its content then decides.
 *
 * Caches made before records existed carry no generation in their keys: they are made again (the only safe way –
 * nothing tells what file they were made of).
 */
/**
 * The export's sources watched while the file is made ([SourceIds], F08): their size and change time every [periodMs];
 * the first that changed is kept ([changed]). Cheap (no reading of the content); stopped by [stop].
 */
class SourceWatch(private val c: Context, sources: Collection<Uri>, periodMs: Long = 2000) {
    private val list = sources.toList()
    private val start = list.associateWith { SourceIds.cheapNow(c, it) }
    @Volatile private var first: Uri? = null
    private val timer = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "source-watch").apply { isDaemon = true } }
    init {
        if (list.isNotEmpty()) timer.scheduleWithFixedDelay({ look() }, periodMs, periodMs, java.util.concurrent.TimeUnit.MILLISECONDS)
    }
    /** One look now (also run by the timer). */
    fun look() {
        if (first != null) return
        // (a moment the file can't be read is no evidence of a change – the check after the export reads it again)
        for (u in list) SourceIds.cheapNow(c, u)?.let { now -> if (start[u] != null && now != start[u]) { first = u; return } }
    }
    fun changed(): Uri? { look(); return first }
    fun stop() { timer.shutdownNow() }
}

/**
 * A project's stamps: per media item, the address and content generation its transcript and analyses were made of
 * (saved with the project's links). [stale]: the addresses whose content is now another generation – found while
 * another project was open, or just before the app died with this project unsaved.
 */
internal object SourceStamps {
    /** The items whose file was linked in place of another, stopped before the old one's data was dropped (stamped −1). */
    fun replaced(uris: Map<Long, Uri>, stamps: Map<Long, Pair<String, Int>>): List<Long> =
        stamps.filter { (item, st) -> st.second < 0 && uris[item]?.toString() == st.first }.keys.toList()

    /**
     * [genOf]: the generation known for an address now, null when this phone has no record of it (a moved project,
     * cleared data) – no evidence either way: that stamp is dropped (the next save stamps what is known then).
     * A stamp of another address (relinked, found elsewhere) says nothing about the item's file now.
     */
    fun stale(uris: Map<Long, Uri>, stamps: MutableMap<Long, Pair<String, Int>>, genOf: (Uri) -> Int?): Set<Uri> {
        val out = LinkedHashSet<Uri>()
        for ((item, u) in uris) {
            val st = stamps[item]?.takeIf { it.first == u.toString() } ?: continue
            // (a file linked in place of another: that item's own business, not its file's – see [replaced])
            if (st.second < 0) continue
            val now = genOf(u)
            if (now == null) { stamps.remove(item); continue }
            if (now != st.second) out += u
        }
        return out
    }
}

/** A source changed while an export read it: the file was not published. */
class SourceChangedException(message: String) : IllegalStateException(message)

object SourceIds {
    /** [size]/[modified] −1 when the provider doesn't say; [sha256] null until hashed. */
    data class Record(val size: Long, val modified: Long, val sha256: String?, val gen: Int)

    private val records = ConcurrentHashMap<String, Record>()
    /** Increases when a source's content was found changed (playback is planned again). */
    var revision by mutableIntStateOf(0)
        private set

    /** Told (off the main thread) of each address whose content changed. Memory caches register here. */
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<(Uri) -> Unit>()
    fun onChanged(l: (Uri) -> Unit) { listeners += l }
    /** The open project's handler (one at a time: the latest controller's). */
    @Volatile var onProjectSource: ((Uri) -> Unit)? = null

    /** Changes told to the open project ([onProjectSource]) and not yet dealt with there, per address. */
    private val handling = ConcurrentHashMap<String, Int>()

    /** The project has dealt with a change of [u] it was told of ([onProjectSource]). */
    fun handled(u: Uri) { handling.computeIfPresent(u.toString()) { _, n -> (n - 1).takeIf { it > 0 } } }

    /** A change of [u] is still being dealt with by the open project (its transcript and analyses being dropped). */
    fun beingHandled(u: Uri): Boolean = handling.containsKey(u.toString())

    @Volatile private var file: File? = null
    @Volatile private var loaded = false

    /** The tag a cache keys what it made of [uri] with: its generation (1 for an address not seen yet). */
    fun tag(uri: Uri): String = "g" + gen(uri)
    fun gen(uri: Uri): Int = records[uri.toString()]?.gen ?: 1

    fun record(uri: Uri): Record? = records[uri.toString()]

    // ------------------------------------------------------------------ checking

    /** What [cheap] reads: (size, change time), −1 for what isn't said; null when the source can't be opened. */
    internal var cheapForTest: ((Uri) -> Pair<Long, Long>?)? = null
    /** Tests: the content's hash (null = can't be read). */
    internal var hashForTest: ((Uri) -> String?)? = null

    /** The cheap signals as they are now (size, change time); null when the source can't be opened. */
    fun cheapNow(c: Context, uri: Uri): Pair<Long, Long>? = cheap(c, uri)

    private fun cheap(c: Context, uri: Uri): Pair<Long, Long>? {
        cheapForTest?.let { return it(uri) }
        if (uri.scheme == "file") { val f = File(uri.path ?: return null); return if (f.isFile) f.length() to f.lastModified() else null }
        var size = -1L
        var time = -1L
        val opened = runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                size = pfd.statSize
                // the file's own change time when the provider hands a real file
                runCatching { android.system.Os.fstat(pfd.fileDescriptor) }.getOrNull()?.let { st -> if (st.st_mtime > 0) time = st.st_mtime * 1000 }
            } != null
        }.getOrDefault(false)
        if (!opened) return null
        if (time < 0) runCatching {
            c.contentResolver.query(uri, arrayOf(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cur ->
                if (cur.moveToFirst() && !cur.isNull(0)) time = cur.getLong(0)
            }
        }
        return size to time
    }

    /** The SHA-256 of all of [uri]'s bytes (blocking, cancellable by [stop]); null when it can't be read. */
    private fun hash(c: Context, uri: Uri, stop: AtomicBoolean): String? {
        hashForTest?.let { return it(uri) }
        return runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(1 shl 20)
            val input = if (uri.scheme == "file") File(uri.path!!).inputStream() else c.contentResolver.openInputStream(uri) ?: return null
            input.use { ins -> while (true) { if (stop.get()) return null; val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
            md.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "source-ids").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** Hashes asked for and not done: per address, its waiters (one hash per address at a time). */
    private val hashing = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val stop = AtomicBoolean()

    /**
     * Checks [uris]: the cheap signals now (a changed size or time is a new generation at once); with [full], the whole
     * content hashed in the background too (a different hash is a new generation). Blocking for the cheap part – call
     * off the main thread.
     */
    fun validate(c: Context, uris: Collection<Uri>, full: Boolean, minAgeMs: Long = 0) {
        load(c)
        val now = android.os.SystemClock.elapsedRealtime()
        for (u in uris.distinct()) {
            checkCheap(c, u)
            // ([minAgeMs]: on return to the app, a source hashed less than that ago isn't read again yet)
            if (full && (minAgeMs <= 0 || hashedAt[u.toString()]?.let { now - it >= minAgeMs } != false)) hashLater(c, u)
        }
    }

    /** When each address was last hashed in full (this run). */
    private val hashedAt = ConcurrentHashMap<String, Long>()

    /** The cheap signals: a record made for an address not seen yet; a changed size or time – a new generation. */
    internal fun checkCheap(c: Context, u: Uri): Boolean? {
        val k = u.toString()
        val now = cheap(c, u) ?: return null
        val was = records[k]
        when {
            was == null -> { records[k] = Record(now.first, now.second, null, 1); save() }
            // (−1: the provider doesn't say – no evidence either way; the hash decides)
            (now.first >= 0 && was.size >= 0 && now.first != was.size) || (now.second >= 0 && was.modified >= 0 && now.second != was.modified) -> {
                changed(u, Record(now.first, now.second, null, was.gen + 1))
                return true
            }
            now.first != was.size || now.second != was.modified -> { records[k] = was.copy(size = now.first, modified = now.second); save() }
        }
        return false
    }

    /** Hashes [u] in the background (once at a time per address); the waiter completes true when it was read. */
    private fun hashLater(c: Context, u: Uri): CompletableDeferred<Boolean> {
        val k = u.toString()
        hashing[k]?.let { return it }
        val done = CompletableDeferred<Boolean>()
        hashing.putIfAbsent(k, done)?.let { return it }
        worker.execute {
            val read = try {
                val h = hash(c, u, stop)
                if (h != null) adopt(u, h)
                if (h != null) hashedAt[k] = android.os.SystemClock.elapsedRealtime()
                h != null
            } catch (e: Throwable) {
                false
            }
            // Removed before the waiter goes on: its next check must read the source again, not get this answer.
            hashing.remove(k, done)
            done.complete(read)
        }
        return done
    }

    private fun changed(u: Uri, r: Record) {
        records[u.toString()] = r
        save()
        se.gendut.klipp.CrashReport.note("source changed: ${u.lastPathSegment} → generation ${r.gen}")
        // what the memory caches know of the address is the old file's (the disk caches key by the generation)
        runCatching { MediaProbe.sourceChanged(u) }
        runCatching { SourceSizes.sourceChanged(u) }
        runCatching { CoverSizes.sourceChanged(u) }
        runCatching { AudioStreams.sourceChanged(u) }
        runCatching { ChannelLayouts.sourceChanged(u) }
        appContext?.let { c -> runCatching { ProRes.sourceChanged(c, u) } }
        for (l in listeners) runCatching { l(u) }
        onProjectSource?.let { f ->
            // (being dealt with until the project says it is: an export ordered meanwhile could take the old words in)
            handling.merge(u.toString(), 1, Int::plus)
            runCatching { f(u) }.onFailure { handled(u) }
        }
        main.post { revision++ }
    }

    @Volatile private var appContext: Context? = null

    private val main by lazy { android.os.Handler(android.os.Looper.getMainLooper()) }

    /**
     * The export's sources, hashed now (waits for hashes under way; each source read in full): their generations, or
     * null for a source that can't be read. Cancellable.
     */
    suspend fun verified(c: Context, uris: Collection<Uri>): Map<Uri, Int>? {
        load(c)
        val out = HashMap<Uri, Int>()
        for (u in uris.distinct()) {
            checkCheap(c, u) ?: return null
            // (a hash already under way may have begun before a change: a fresh one is asked after it)
            hashing[u.toString()]?.await()
            if (!hashLater(c, u).await()) return null
            out[u] = gen(u)
        }
        return out
    }

    /**
     * After an export: the first source whose content is no longer what [before] says (second = false), or that couldn't
     * be read to tell (second = true – no evidence of a change: nothing is dropped, but the file can't be vouched for).
     */
    suspend fun afterExport(c: Context, before: Map<Uri, Int>): Pair<Uri, Boolean>? {
        for ((u, g) in before) {
            if (checkCheap(c, u) == null) return u to true
            hashing[u.toString()]?.await()
            if (!hashLater(c, u).await()) return u to true
            if (gen(u) != g) return u to false
        }
        return null
    }

    /** After an export: the sources whose content is no longer what [before] says (each hashed again in full). */
    suspend fun changedSince(c: Context, before: Map<Uri, Int>): List<Uri> {
        val out = ArrayList<Uri>()
        for ((u, g) in before) {
            if (checkCheap(c, u) == null) { out += u; continue }
            hashing[u.toString()]?.await()
            if (!hashLater(c, u).await() || gen(u) != g) out += u
        }
        return out
    }

    /** The content hash [h] read from [u] (in full, twice alike when the export copies it): its generation now. */
    private fun adopt(u: Uri, h: String): Int {
        val k = u.toString()
        val was = records[k]
        return when {
            was == null -> { records[k] = Record(-1, -1, h, 1); save(); 1 }
            was.sha256 == null -> { records[k] = was.copy(sha256 = h); save(); was.gen }
            was.sha256 != h -> { changed(u, was.copy(sha256 = h, gen = was.gen + 1)); was.gen + 1 }
            else -> was.gen
        }
    }

    /** [ExportSources]: [u]'s whole content read as [h] (twice alike) – its generation now (a new one if it changed). */
    fun accept(c: Context, u: Uri, h: String): Int { load(c); return synchronized(this) { adopt(u, h) } }

    /** A source's name for messages (its last path part; an export's copy is named as its original). */
    fun nameOf(u: Uri): String = ExportSources.originalOf(u)?.let { return nameOf(it) } ?: u.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: u.toString()

    // ------------------------------------------------------------------ on disk

    /** The records read from disk (once per run) – before [record] and [gen] are asked about a project just opened. */
    fun ensureLoaded(c: Context) = load(c)

    private fun load(c: Context) {
        appContext = c.applicationContext
        if (loaded) return
        synchronized(this) {
            if (loaded) return
            val f = File(c.filesDir, "source-ids.json").also { file = it }
            runCatching {
                val o = JSONObject(f.readText())
                for (k in o.keys()) o.optJSONObject(k)?.let { r ->
                    records.putIfAbsent(k, Record(r.optLong("size", -1), r.optLong("time", -1), r.optString("sha").takeIf { it.isNotEmpty() }, r.optInt("gen", 1)))
                }
            }
            loaded = true
        }
    }

    private fun save() {
        val f = file ?: return
        val o = JSONObject()
        for ((k, r) in records) o.put(k, JSONObject().put("size", r.size).put("time", r.modified).put("sha", r.sha256 ?: "").put("gen", r.gen))
        runCatching {
            val tmp = File(f.path + ".part")
            tmp.writeText(o.toString())
            if (!tmp.renameTo(f)) tmp.delete()
        }
    }

    /** Tests: start empty (and with [dir] as the place the records are kept). */
    internal fun resetForTest(dir: File? = null) {
        records.clear(); hashing.clear(); listeners.clear()
        file = dir?.let { File(it, "source-ids.json") }; loaded = dir == null
        cheapForTest = null; hashForTest = null
    }

    /** Tests: read the records again from disk (a restart). */
    internal fun reloadForTest(c: Context) { records.clear(); loaded = false; load(c) }
}
