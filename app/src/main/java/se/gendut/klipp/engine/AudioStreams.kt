package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import se.gendut.klipp.R
import se.gendut.klipp.Str
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * A file's audio streams (Android's extractor: each audio track's channel count, in file order – the engine's
 * audio_stream numbering) and stand-ins: a stream decoded once to 16-bit WAV (lossless for PCM, a decode – not a
 * re-encode – for AAC and others), each block at its own time and silence where the stream has none, frame 0 at the
 * file's 0 and on to the file's end, so its times are the file's. Kept in the cache folder (made again when needed).
 * - Stream k ≥ 1: Media3 plays only a file's first audio track, so a clip of another stream plays its stand-in.
 * - Stream 0, when its timing is off ([AudioTiming]: it starts late or has a gap): Media3 places a file's sound by
 *   counting its samples, so the gap closed up and a late start was lost or stretched the clip (F90/F91); such a
 *   stream plays from its stand-in too. Each file's first stream is checked once (in the background, once a clip of
 *   it is on the timeline – a project opened, a clip placed, a relink – or its sound is analysed; the verdict is
 *   kept), and the export checks again and waits for the stand-in.
 *   Until a stand-in is ready the clip plays no sound (never the file's, known to be off its time), and the timeline's
 *   chip says the sound is being prepared.
 * See [AudioChannels].
 *
 * A reversed clip plays from a reversed file of just its stream (Reversals decodes that audio track by its times); one
 * with rendered effects (denoise …) renders from the file's stream decoded by its times. ProRes intermediates hold
 * every stream in one track and need neither (their sound is not checked here).
 */
object AudioStreams {
    /**
     * Bumped when the stand-ins change (part of their names, so older ones are made again; [sweep] removes them).
     * 2: a stream that starts late, or has a gap, keeps its times however long the gap ([PcmPlacer]).
     * 3: blocks a few ms off the end of what is written follow straight on, priming before the file's 0 and overlaps
     * are cut ([PcmBlocks], as a decoded range): version 2 padded a millisecond-stamped stream with stray silence.
     * 4: silence on to the file's end (a clip past the end of the sound – a file whose sound stops before its picture,
     * or a late stream's – plays silence instead of a clip end the stand-in doesn't reach), and named by the file's size
     * and change time (a file replaced under the same address gets its own).
     * 5: the first stream decoded by the player's reading (Media3's extractor), the times the player plays the file by.
     */
    const val VERSION = 5

    /** Increments when a stand-in is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    private val counts = ConcurrentHashMap<String, List<Int>>()
    private val ready = ConcurrentHashMap<String, File>()
    private val pending = ConcurrentHashMap.newKeySet<String>()
    private val failed = ConcurrentHashMap<String, String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-streams").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    private val checker = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-timing").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** The quick part of a check (the file's identity, a kept verdict): never behind another file's full read. */
    private val looker = Executors.newSingleThreadExecutor { r -> Thread(r, "audio-timing-look").apply { isDaemon = true } }

    /** Messages for the user (a file's sound being prepared, or one that can't be checked); set by the project. */
    @Volatile var onMessage: ((String) -> Unit)? = null

    /** What is being prepared now, for the timeline's chip: a stand-in's percent (−1 = waiting, or a check running). */
    val progress = androidx.compose.runtime.mutableStateMapOf<String, Int>()

    private fun showProgress(k: String, pct: Int) { main.post { progress[k] = pct } }
    private fun hideProgress(k: String) { main.post { progress.remove(k) } }

    /** Each file's size and change time as last read ([identity]): part of a stand-in's and a verdict's key. */
    private val identities = ConcurrentHashMap<String, String>()

    /** The media's names (for messages), by file. */
    private val names = ConcurrentHashMap<String, String>()

    /** Files and streams a message has been given for this run (once each). */
    private val told = ConcurrentHashMap.newKeySet<String>()

    /** The channel counts of [uri]'s audio streams if probed (null = not yet). */
    fun cached(uri: Uri): List<Int>? = counts[uri.toString()]

    /** Probes [uri]'s audio tracks (blocking, a few ms; cached). Files Klipp makes itself (intermediates) need none. */
    fun probe(context: Context, uri: Uri): List<Int>? {
        val k = uri.toString()
        counts[k]?.let { return it }
        probeForTest?.let { f -> return f(uri)?.also { counts[k] = it; byPlayer.remove(k) } }
        // both extractors' audio tracks: Android's misses some streams the player's reads (PCM in a .mov: a OnePlus 7 Pro
        // lists one of two, a OnePlus 12 the second as application/octet-stream) – the stand-ins are then decoded by the
        // extractor that numbered the streams ([streamSrc]), never by another whose numbering differs
        fun read(player: Boolean): List<MediaFormat>? = runCatching {
            val s = Src(context, uri, player)
            try { (0 until s.trackCount).map { s.getTrackFormat(it) }.filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } }
            finally { s.release() }
        }.getOrNull()
        val device = read(player = false)
        val player = read(player = true)
        val usePlayer = numberedByPlayer(device?.size, player?.size) ?: return null
        val formats = if (usePlayer) player!! else device!!
        val r = formats.map { f -> if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2 }
        // (a stream's layout, when its format names it; else its decoder is asked in the background – F15)
        for ((s, f) in formats.withIndex()) if (r[s] > 2 && f.containsKey(MediaFormat.KEY_CHANNEL_MASK))
            ChannelLayouts.fromMask(f.getInteger(MediaFormat.KEY_CHANNEL_MASK), r[s])?.let { ChannelLayouts.learned(uri, s, it) }
        if (usePlayer) byPlayer.add(k) else byPlayer.remove(k)
        counts[k] = r
        ChannelLayouts.probe(context, uri, r)
        return r
    }

    /** The files whose audio streams are numbered by the player's extractor (it reads more of them than Android's). */
    private val byPlayer = ConcurrentHashMap.newKeySet<String>()

    /**
     * Whose audio-track list numbers a file's streams, from how many each extractor lists (null = it can't open the file):
     * Android's as before, the player's only where it reads more streams (or Android's can't open the file); null when
     * neither can read it.
     */
    internal fun numberedByPlayer(device: Int?, player: Int?): Boolean? = when {
        device == null && player == null -> null
        device == null -> true
        player == null -> false
        else -> player > device
    }

    /**
     * The extractor a stream ≥ 1's stand-in is decoded with: the one that numbered the file's streams ([probe]), and only
     * while it still lists as many as it did – a stream is never taken from a list numbered otherwise (another stream's
     * sound under its name).
     */
    private fun streamSrc(c: Context, uri: Uri, stream: Int): Src {
        val k = uri.toString()
        val n = counts[k]?.size ?: throw NoStream("the file's audio can't be read")
        if (stream >= n) throw NoStream("the file has no audio stream ${stream + 1} the phone can read")
        val s = Src(c, uri, player = k in byPlayer)
        val have = try { s.audioTracks().size } catch (e: Throwable) { s.release(); throw e }
        if (have != n) { s.release(); error(streamsChanged(n, have)) }
        return s
    }

    /**
     * The file's audio opened for reading stream [stream] ≥ 1 itself (a reversed clip's range): by the extractor that
     * numbered the streams, as its stand-in is ([streamSrc]). Android's alone missed Dmulti.mov's second PCM stream
     * ("the file has no audio stream 1"). Blocking: probes the file when it isn't yet.
     */
    internal fun openStream(c: Context, uri: Uri, stream: Int): AudioExtractor {
        val n = probe(c, uri)?.size ?: error("the file's audio can't be read")
        if (stream >= n) error("the file has no audio stream ${stream + 1} the phone can read")
        val ex = AudioExtractor.openBy(c, uri, player = uri.toString() in byPlayer)
        val have = try { (0 until ex.trackCount).count { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true } }
            catch (e: Throwable) { ex.release(); throw e }
        if (have != n) { ex.release(); error(streamsChanged(n, have)) }
        return ex
    }

    /** Why a stream can't be decoded: its extractor now lists [have] audio streams, not the [had] they were numbered by. */
    internal fun streamsChanged(had: Int, have: Int) = "the file's audio streams don't match ($had when checked, $have now)"

    /** A stream's key: the address, its generation ([SourceIds], F08) and the stream. */
    private fun key(uri: Uri, stream: Int) = "$uri|${SourceIds.tag(uri)}#$stream"

    /** Stream [stream]'s stand-in when it is ready, else null ([ensure] makes it). */
    fun standIn(uri: Uri, stream: Int): Uri? {
        val k = key(uri, stream)
        val f = ready[k] ?: return null
        // the system may clear the cache folder: a stand-in that is gone is made again ([ensure], [await])
        if (!f.isFile) { ready.remove(k, f); return null }
        return Uri.fromFile(f)
    }

    private fun dir(c: Context) = File(c.cacheDir, "streams").apply { mkdirs() }

    private fun fileFor(c: Context, uri: Uri, stream: Int): File {
        val id = identities[uri.toString()] ?: identity(c, uri).also { identities[uri.toString()] = it }
        val h = MessageDigest.getInstance("SHA-1").digest("$uri|$id|${SourceIds.tag(uri)}|$stream|v$VERSION".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        return File(dir(c), "v$VERSION-$h.wav")
    }

    /**
     * The file's size and change time ("size:time", −1 for what the provider doesn't give): a file replaced under the
     * same address is another file – its verdict and stand-ins are its own.
     */
    internal fun identity(c: Context, uri: Uri): String = cheapIdentity(c, uri) + ":" + SourceIds.tag(uri)

    /**
     * The size and change time; with the content's generation ([identity], F08) a file replaced with the same size and
     * time is another file too – its verdict and stand-ins were keyed by the first two alone.
     */
    private fun cheapIdentity(c: Context, uri: Uri): String {
        if (uri.scheme == "file") { val f = File(uri.path ?: ""); return "${if (f.isFile) f.length() else -1}:${if (f.isFile) f.lastModified() else -1}" }
        var size = -1L
        var time = -1L
        runCatching {
            c.contentResolver.query(uri, null, null, null, null)?.use { cur ->
                if (cur.moveToFirst()) {
                    cur.getColumnIndex(android.provider.OpenableColumns.SIZE).takeIf { it >= 0 && !cur.isNull(it) }?.let { size = cur.getLong(it) }
                    cur.getColumnIndex(android.provider.DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !cur.isNull(it) }?.let { time = cur.getLong(it) }
                }
            }
        }
        if (size < 0) runCatching { c.contentResolver.openFileDescriptor(uri, "r")?.use { size = it.statSize } }
        return "$size:$time"
    }

    @Volatile private var swept = false

    /**
     * Removes the stand-ins of earlier versions and half-made ones (an app that died while writing), once a run, before
     * the first is made (on the worker: nothing else is being written then): they may be large, and nothing uses them.
     */
    private fun sweep(c: Context) {
        if (swept) return
        swept = true
        dir(c).listFiles()?.forEach { if (!it.name.startsWith("v$VERSION-") || it.name.endsWith(".tmp")) it.delete() }
        trim(c, null)
    }

    /** Stand-ins not used for this long are removed (they are made again when a project needs them). */
    internal const val KEEP_MS = 30L * 24 * 3600 * 1000

    /** The stand-ins together are kept under this; past it the ones used longest ago go first. */
    internal const val BUDGET = 8L shl 30

    /** The stand-ins (file#stream) the timeline uses now, by [ensure] – also those still to be made: never removed by [trim]. */
    @Volatile private var inUse: Set<String> = emptySet()

    /** The files whose first stream the timeline plays (by [ensure]): only these get a stand-in when found off their time. */
    @Volatile private var onTimeline: Set<String> = emptySet()

    /**
     * Keeps the cache in bounds (after a stand-in is made, and once a run): stand-ins not used in [KEEP_MS], then – past
     * [BUDGET] – the ones used longest ago. Never one the timeline uses ([inUse], by its name: also one made after the
     * timeline was last looked at), the one just made ([made]), or any while an export runs (it may be reading any of
     * them); one being written is a .tmp, not listed.
     */
    private fun trim(c: Context, made: File?) {
        if (BackgroundWork.exporting) return
        val now = System.currentTimeMillis()
        val keep = inUse.mapNotNull { k -> val i = k.lastIndexOf('#'); runCatching { fileFor(c, Uri.parse(k.substring(0, i)), k.substring(i + 1).toInt()) }.getOrNull() }.toSet() + listOfNotNull(made)
        val files = dir(c).listFiles { f -> f.isFile && f.name.startsWith("v$VERSION-") && f.name.endsWith(".wav") }.orEmpty()
        for (f in chooseToRemove(files.map { Triple(it, it.length(), it.lastModified()) }, keep, now)) {
            if (f.delete()) ready.entries.removeIf { it.value == f }
        }
    }

    /** Which of [files] (file, bytes, last used) [trim] removes: see there. */
    internal fun chooseToRemove(files: List<Triple<File, Long, Long>>, keep: Set<File>, now: Long, keepMs: Long = KEEP_MS, budget: Long = BUDGET): List<File> {
        val out = ArrayList<File>()
        var total = files.sumOf { it.second }
        for ((f, len, used) in files.sortedBy { it.third }) {
            if (f in keep) continue
            if (now - used > keepMs || total > budget) { out += f; total -= len }
        }
        return out
    }

    /** Marks [files] as used now (for [trim]'s age), at most every few hours. */
    private fun touch(files: Collection<File>) {
        val now = System.currentTimeMillis()
        val old = files.filter { now - it.lastModified() > 6 * 3600 * 1000L }
        if (old.isNotEmpty()) worker.execute { for (f in old) runCatching { f.setLastModified(now) } }
    }

    /** The streams ≥ 1 the timeline's audio clips use, by file (uriOf: the file each item decodes). */
    private fun wanted(s: Snapshot, uriOf: (Long) -> Uri?): List<Pair<Uri, Int>> {
        val q = s.sequence ?: return emptyList()
        return q.audio.flatMap { it.clips }.filter { it.audioStream > 0 && it.item >= 0 }
            .mapNotNull { c -> uriOf(c.item)?.takeIf { ProRes.audioSlots(it) == null }?.let { it to c.audioStream } }.distinct()
    }

    /**
     * The files whose first stream the timeline's audio clips play from the file itself (the clip's own sound, not
     * reversed – a reversed clip plays its reversed file), with the media's name; [export]: only what the export plays
     * ([needed]'s rules: enabled clips on tracks that are heard, without ready rendered effects); [derived]: also the
     * clips that play a reversed or rendered file made from it (decoded by the device's times – an uncertain timing
     * concerns them too).
     */
    private fun firsts(s: Snapshot, uriOf: (Long) -> Uri?, export: Boolean = false, master: Float = 1f, derived: Boolean = false, onlyDerived: Boolean = false): List<Need> {
        val q = s.sequence ?: return emptyList()
        val anySolo = q.audio.any { it.solo }
        val out = ArrayList<Need>()
        val byId = s.media.associateBy { it.id }
        for (t in q.audio) {
            if (export && !CompositionBuilder.trackPlays(t, anySolo, master)) continue
            for (c in t.clips) {
                if (c.audioStream != 0 || c.item < 0) continue
                // [derived]: also clips that play a file made from this one by its times (reversed, rendered effects)
                // (a render made from the file: whether or not it is ready yet – it is made from the device's reading,
                // also when it becomes ready only after this check; the file itself plays only while it isn't)
                val renderReady = AudioRenders.rewrite(c, t) !== c
                val viaFile = c.reverse || renderReady || AudioRenders.hasRendered(c, t)
                if (!derived && !onlyDerived && (c.reverse || (export && renderReady))) continue
                // [onlyDerived]: just those
                if (onlyDerived && !viaFile) continue
                if (export && !c.enabled) continue
                val u = uriOf(c.item)?.takeIf { ProRes.audioSlots(it) == null } ?: continue
                if (out.any { it.uri == u }) continue
                val name = byId[c.item]?.name?.takeIf { it.isNotEmpty() } ?: u.lastPathSegment ?: u.toString()
                out += Need(u, 0, name)
            }
        }
        return out.distinctBy { it.uri }
    }

    /**
     * Makes the missing stand-ins in the background (playback): the streams ≥ 1 the clips use, and – once a file's first
     * stream is checked ([check]) and found off its time – that one's.
     */
    fun ensure(context: Context, s: Snapshot, uriOf: (Long) -> Uri?) {
        val c = context.applicationContext
        val used = HashSet<String>()
        for ((u, k) in wanted(s, uriOf)) { revalidate(c, u); start(c, u, k); used += key(u, k) }
        val firsts = firsts(s, uriOf)
        // (also the files played through a reversed or rendered file: checked, and warned of when uncertain)
        val sources = firsts(s, uriOf, derived = true)
        val derived = firsts(s, uriOf, onlyDerived = true).map { it.uri }.toSet()
        onTimeline = firsts.map { it.uri.toString() }.toSet()
        val now = System.currentTimeMillis()
        for (n in sources) {
            names[n.uri.toString()] = n.name
            // (a file replaced under its address: its verdict and stand-in are forgotten, and it is checked again)
            if (timings.containsKey(n.uri.toString())) revalidate(c, n.uri)
            val t = timings[n.uri.toString()]
            when (t?.timing) {
                null -> check(c, n.uri)
                Timing.IRREGULAR -> if (firsts.any { it.uri == n.uri }) { used += key(n.uri, 0); start(c, n.uri, 0) }
                // a file that couldn't be read (a card not mounted yet, a grant not back): tried again now and then
                Timing.FAILED -> if (now - t.at > RETRY_MS) check(c, n.uri, again = true)
                // (said once: the preview plays it as it is, the export stops)
                Timing.UNCERTAIN -> if (told.add("${n.uri}#uncertain")) {
                    val why = t.why
                    main.post { onMessage?.invoke(Str.t(R.string.audio_timing_uncertain, n.name, why)) }
                }
                Timing.REGULAR -> {}
            }
            // reversed or rendered sound of a file the two readings disagree on: placed by the device's reading, not
            // the player's – said once (the export stops)
            if (t != null && t.timing != Timing.FAILED && !t.derivedOk && n.uri in derived && told.add("${n.uri}#derived")) {
                val why = t.why
                main.post { onMessage?.invoke(Str.t(R.string.audio_timing_uncertain_derived, n.name, why)) }
            }
        }
        inUse = used
        touch(used.mapNotNull { ready[it] })
    }

    // ------------------------------------------------------------------ the first stream's timing (F90/F91)

    /**
     * A file's first stream, as checked for its own playback (the player's reading – see [verdict]):
     * - [REGULAR]: verified in time;
     * - [IRREGULAR]: off its time and correctable: plays from its stand-in, decoded by the same reading;
     * - [UNCERTAIN]: can't be confirmed – the player can't read it (only the device can, and finds it in time). The
     *   preview plays the file as it is, with a warning; the export stops and says so (never taken for in time);
     * - [FAILED]: neither could read it.
     * Reversed and rendered sound, placed by the device's reading, is verified separately ([derivedOk]).
     */
    enum class Timing { REGULAR, IRREGULAR, UNCERTAIN, FAILED }

    /** A verdict, for the file as it was ([identity]); [why] says what was found or what went wrong. */
    private class Checked(val identity: String, val timing: Timing, val why: String, val derivedOk: Boolean = true, val keep: Boolean = true, val at: Long = System.currentTimeMillis())

    /** A file that couldn't be checked is checked again (by [ensure]) after this long. */
    private const val RETRY_MS = 30_000L

    /** Tests: a file's stream channel counts (Robolectric's extractor reads no real file). */
    @Volatile internal var probeForTest: ((Uri) -> List<Int>?)? = null

    /** Tests: the player's reading in place of Media3's. */
    @Volatile internal var playerScanForTest: ((Context, Uri) -> AudioTiming.Report)? = null

    /** Tests: the device extractor's reading (Robolectric's extractor reads no real file). */
    @Volatile internal var deviceScanForTest: ((Context, Uri) -> AudioTiming.Report)? = null

    /** Tests: the full reads made (a kept verdict needs none). */
    internal val scansForTest = java.util.concurrent.atomic.AtomicInteger()

    private val timings = ConcurrentHashMap<String, Checked>()
    private val checking = ConcurrentHashMap.newKeySet<String>()
    // Guarded by checking. Remember the exact provisional result that prompted a retry.
    private val rechecks = HashMap<String, Checked>()
    @Volatile internal var publishedForTest: ((Uri) -> Unit)? = null

    /** [uri]'s first stream's verdict, null while it isn't checked yet. */
    fun timing(uri: Uri): Timing? = timings[uri.toString()]?.timing ?: timingForTest?.invoke(uri)

    /** Tests: a verdict for files no check runs for (compositions built without the export's wait). */
    @Volatile internal var timingForTest: ((Uri) -> Timing?)? = null

    /**
     * Checks [uri]'s first stream in the background (a file on the timeline, one analysed; a file checked before has its
     * verdict kept – [TimingStore] – which is looked up at once, never behind another file's full read). [again]: also
     * a file checked this run (the export: it may have changed since; a FAILED one is read again). [name]: the media's.
     */
    fun check(context: Context, uri: Uri, again: Boolean = false, name: String? = null) {
        val k = uri.toString()
        if (name != null) names.putIfAbsent(k, name)
        if (!again && timings.containsKey(k)) return
        val c = context.applicationContext
        synchronized(checking) {
            if (!checking.add(k)) {
                if (again) timings[k]?.takeIf { !it.keep || it.timing == Timing.FAILED }?.let { rechecks[k] = it }
                return
            }
        }
        enqueueCheck(c, uri, k)
    }

    private fun enqueueCheck(c: Context, uri: Uri, k: String) {
        val lookup = Runnable {
            var queued = false
            var interrupted = false
            try {
                val id = identity(c, uri)
                val before = timings[k]
                // the file can't be looked at just now: no verdict (what was known of it stays – it may be back soon)
                if (id.startsWith("-1:")) {
                    // (a verdict not kept isn't used in its place either)
                    if (before == null || before.timing == Timing.FAILED || !before.keep) apply(c, uri, before, Checked(before?.identity ?: id, Timing.FAILED, Str.t(R.string.audio_timing_unreadable), keep = false), stored = true)
                    return@Runnable
                }
                // (a verdict not kept – one reader couldn't open the file – is read again, in this run too)
                val kept = if (before != null && before.keep && before.identity == id && before.timing != Timing.FAILED) before
                    else TimingStore.get(c, "$k|$id")?.let { (t, ok, why) -> Checked(id, t, why, ok) }
                if (kept != null) apply(c, uri, before, kept, stored = true)
                else {
                    // (the chip shows a full read of a file the timeline plays; a kept verdict is instant)
                    if (k in onTimeline) showProgress("$k#check", -1)
                    checker.execute {
                        var cancelled = false
                        try { apply(c, uri, timings[k], judge(c, uri, id), stored = false) }
                        catch (_: InterruptedException) { cancelled = true }
                        finally { done(c, uri, k, cancelled) }
                    }
                    queued = true
                }
            } catch (e: Throwable) {
                interrupted = e is InterruptedException || e is java.util.concurrent.RejectedExecutionException
                se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: ${e.message}")
            } finally {
                if (!queued) done(c, uri, k, interrupted)
            }
        }
        try { looker.execute(lookup) }
        catch (e: java.util.concurrent.RejectedExecutionException) {
            done(c, uri, k, true)
            throw e
        }
    }

    private fun done(c: Context, uri: Uri, k: String, cancelled: Boolean) {
        // Keep waiters blocked through a requested retry, unless this read already replaced its result.
        val retry = synchronized(checking) {
            val asked = rechecks.remove(k)
            val repeat = !cancelled && asked != null && timings[k] === asked
            if (!repeat) checking.remove(k)
            repeat
        }
        if (retry) enqueueCheck(c, uri, k) else hideProgress("$k#check")
    }

    /** A verdict reached ([stored]: one kept from before): kept, and the player told when it changes what it plays. */
    private fun apply(c: Context, uri: Uri, before: Checked?, now: Checked, stored: Boolean) {
        val k = uri.toString()
        // (a verdict on a generation of the file that is no longer the current one: the old file's – not kept, F08)
        if (!now.identity.startsWith("-1:") && !now.identity.endsWith(":" + SourceIds.tag(uri))) return
        if (before != null && before.identity != now.identity) { forget(k); probe(c, uri) }
        identities[k] = now.identity
        timings[k] = now
        publishedForTest?.invoke(uri)
        if (!stored && now.keep && now.timing != Timing.FAILED) TimingStore.put(c, "$k|${now.identity}", now.timing, now.derivedOk, now.why)
        val shown = k in onTimeline
        when (now.timing) {
            Timing.IRREGULAR -> {
                if (!stored) se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: off (${now.why}) – plays from a stand-in")
                // (a file only in the media list gets its stand-in when a clip of it is placed – ensure)
                if (shown) start(c, uri, 0)
            }
            Timing.FAILED -> {
                // (once: it is read again every half minute)
                if (before?.timing != Timing.FAILED || before.why != now.why) se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: not checked (${now.why})")
                val name = names[k] ?: uri.lastPathSegment ?: k
                if (shown && told.add("$k#failed")) main.post { onMessage?.invoke(Str.t(R.string.audio_timing_failed, name, now.why)) }
                // read again later (a card mounted, a grant back) – also while nothing on the timeline changes
                if (shown) main.postDelayed({ if (timings[k] === now && k in onTimeline) check(c, uri, again = true) }, RETRY_MS)
            }
            Timing.UNCERTAIN -> {
                if (!stored) se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: uncertain (${now.why})")
                val name = names[k] ?: uri.lastPathSegment ?: k
                if (shown && told.add("$k#uncertain")) main.post { onMessage?.invoke(Str.t(R.string.audio_timing_uncertain, name, now.why)) }
            }
            Timing.REGULAR -> {}
        }
        // the player plays the file's sound while a check runs: only a verdict that changes what it plays rebuilds it
        // – and only for a file the timeline plays
        if (shown && plays(before?.timing) != plays(now.timing)) main.post { revision++ }
    }

    /** What the player plays for a verdict (see [AudioChannels.played]): the file, its stand-in, or nothing. */
    private fun plays(t: Timing?): Int = when (t) { null, Timing.REGULAR, Timing.UNCERTAIN -> 0; Timing.IRREGULAR -> 1; Timing.FAILED -> 2 }

    /**
     * Checks whether a file used for its streams ≥ 1 changed under its address (its size and change time), at most every
     * [REVALIDATE_MS]: a file replaced there is another file – its stand-ins, stream counts and verdict are forgotten and
     * made again. (The first stream's check does this for its own file, [check]; the export does it at once, [await].)
     */
    private fun revalidate(c: Context, uri: Uri, now: Boolean = false) {
        val k = uri.toString()
        val t = System.currentTimeMillis()
        // (the preview's look waits while an export runs: what the export checked and waited for stays as it was)
        if (!now && BackgroundWork.exporting) return
        if (!now && t - (revalidated[k] ?: 0L) < REVALIDATE_MS) return
        revalidated[k] = t
        val work = {
            val id = runCatching { identity(c, uri) }.getOrNull()
            val old = identities[k]
            // ("-1:…": the file couldn't be looked at just now – not a change)
            if (id != null && !id.startsWith("-1:") && old != null && old != id) {
                se.gendut.klipp.CrashReport.note("audio of ${uri.lastPathSegment}: the file changed – its stand-ins are made again")
                forget(k)
                timings.remove(k)
                identities[k] = id
                probe(c, uri)
                main.post { revision++ }
            } else if (id != null && old == null && !id.startsWith("-1:")) identities.putIfAbsent(k, id)
        }
        if (now) work() else looker.execute { work() }
    }

    private val revalidated = ConcurrentHashMap<String, Long>()
    private const val REVALIDATE_MS = 10_000L

    /**
     * [uri]'s first stream's verdict, waited for (checked again: the file may have changed): for what reads the file's
     * sound itself and must place it as the player plays it – speech recognition, beat detection ([SpeechAudio]). A
     * ProRes intermediate plays as it is ([REGULAR]). Cancellable.
     */
    suspend fun awaitTiming(context: Context, uri: Uri): Timing = withContext(Dispatchers.IO) {
        if (ProRes.audioSlots(uri) != null) return@withContext Timing.REGULAR
        val k = uri.toString()
        check(context, uri, again = true)
        while (checking.contains(k)) delay(50)
        timing(uri) ?: Timing.FAILED
    }

    /** Reads and judges [uri]'s first stream with both extractors ([verdict]). */
    private fun judge(c: Context, uri: Uri, id: String): Checked {
        scansForTest.incrementAndGet()
        val android = runCatching { deviceScanForTest?.invoke(c, uri) ?: AudioTiming.scan(c, uri, 0, AudioTiming.By.ANDROID) }
        val media3 = runCatching { playerScanForTest?.invoke(c, uri) ?: AudioTiming.scan(c, uri, 0, AudioTiming.By.MEDIA3) }
        (android.exceptionOrNull() as? InterruptedException ?: media3.exceptionOrNull() as? InterruptedException)?.let { throw it }
        // a reading that broke off or stopped short (an I/O error, a card going away – not "this extractor reads no such
        // stream"): no verdict now – FAILED, not kept, read again later
        listOf(android, media3).mapNotNull { it.exceptionOrNull() }.firstOrNull { it !is AudioTiming.Unreadable && it !is AudioTiming.CantOpen }
            ?.let { return Checked(id, Timing.FAILED, Str.t(R.string.audio_timing_unreadable) + " (${it.message ?: it.javaClass.simpleName})") }
        // (an error mid-read is taken for the end by both extractors: two readings that end more than a second apart –
        // one stopped short – are no verdict now; a track's own length can't tell, Matroska gives every track the file's)
        val endA = android.getOrNull()?.lastUs?.takeIf { it >= 0 }
        val endM = media3.getOrNull()?.lastUs?.takeIf { it >= 0 }
        if (endA != null && endM != null && Math.abs(endA - endM) > 1_000_000L)
            return Checked(id, Timing.FAILED, Str.t(R.string.audio_timing_unreadable) + " (the readings end at ${endA / 1000} and ${endM / 1000} ms)", keep = false)
        // Ogg: Media3 times the packets by adding their lengths, so its reading is verified only when those add up to where
        // the file's own pages say the sound ends (a granule jump – a gap, a cut stream – shows there)
        val ogg = isOgg(c, uri)
        val player = if (!ogg) media3 else media3.map { r -> r.copy(verified = r.verified && oggAgrees(c, uri, r)) }
        val v = verdict(android, player, deviceEstimates = ogg)
        // (one reader couldn't open the file: the verdict is used, not kept – it may open next time)
        val opened = android.exceptionOrNull() !is AudioTiming.CantOpen && media3.exceptionOrNull() !is AudioTiming.CantOpen
        return Checked(id, v.timing, v.why, v.derivedOk, keep = opened)
    }

    /** Whether [r]'s packets end where [uri]'s last Ogg page says the sound ends (within [AudioTiming.DRIFT_US]). */
    private fun oggAgrees(c: Context, uri: Uri, r: AudioTiming.Report): Boolean = runCatching {
        val head = c.contentResolver.openInputStream(uri)?.use { it.readNBytesCompat(65_536) } ?: return@runCatching false
        val tail = c.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            java.io.FileInputStream(pfd.fileDescriptor).use { fis -> val ch = fis.channel; val n = minOf(65_536L, ch.size()); ch.position(ch.size() - n); val b = ByteBuffer.allocate(n.toInt()); while (b.hasRemaining() && ch.read(b) > 0) {}; b.array() }
        } ?: return@runCatching false
        val end = AudioTiming.oggEndUs(head, tail) ?: return@runCatching false
        // (the last packet may be trimmed – Ogg's end trim: the pages may end up to its length before the packets do,
        // never after them – a gap or a cut start puts the pages' end later)
        val packetsEnd = r.lastUs + Math.round(r.blockUs)
        end <= packetsEnd + AudioTiming.DRIFT_US && end >= packetsEnd - Math.round(r.blockUs) - AudioTiming.DRIFT_US
    }.getOrDefault(false)

    private fun java.io.InputStream.readNBytesCompat(n: Int): ByteArray {
        val b = ByteArray(n); var k = 0
        while (k < n) { val r = read(b, k, n - k); if (r < 0) break; k += r }
        return b.copyOf(k)
    }

    /** Whether [uri] is an Ogg file (Android's Ogg reader estimates the packets' times within a page – [verdict]). */
    internal fun isOgg(c: Context, uri: Uri): Boolean = runCatching {
        c.contentResolver.openInputStream(uri)?.use { i -> val b = ByteArray(4); i.read(b) == 4 && String(b, Charsets.US_ASCII) == "OggS" } ?: false
    }.getOrDefault(false)

    /** A check's result: the verdict for the file's own playback, whether reversed and rendered sound agrees, and why. */
    internal data class Verdict(val timing: Timing, val derivedOk: Boolean, val why: String)

    /**
     * The verdict from the two readings: the player's (Media3's – what the preview and export play, and what the first
     * stream's stand-in and speech analysis are decoded with) and the device's (Android's – what reversed and rendered
     * sound and the waveform are decoded with). Only what is verified counts as in time:
     * - both read it and agree (by their numbers: the start – priming below 0 counts as 0 – and the largest deviation
     *   within [AudioTiming.DRIFT_US], whichever side of a threshold each falls): off its time by either –
     *   [Timing.IRREGULAR] (the stand-in, placed by the times, is right either way); in time – [Timing.REGULAR] when a
     *   reading is verified ([AudioTiming.Report.verified]), else [Timing.UNCERTAIN];
     * - they disagree: [Timing.UNCERTAIN] – the preview plays the file as it is with a warning, the export stops;
     * - only one reads it (the other reads no such stream, or couldn't open the file): its verdict – off its time:
     *   [Timing.IRREGULAR] (its stand-in decoded by that reading); in time and verified: [Timing.REGULAR]; otherwise
     *   [Timing.UNCERTAIN]. Only the device reads it and finds it in time: the player can't confirm it – UNCERTAIN;
     * - neither: [Timing.FAILED].
     * [deviceEstimates]: Android's reading is no reading (its Ogg reader estimates the packets' times within a page – a
     * normal Ogg Opus file came out ±15 ms jittered, 37 ms late, against Media3's exact times): the player's alone
     * decides, and reversed or rendered sound – placed by that estimate – is not verified ([Verdict.derivedOk]).
     */
    internal fun verdict(android: Result<AudioTiming.Report>, media3: Result<AudioTiming.Report>, deviceEstimates: Boolean = false): Verdict {
        val a = android.getOrNull()?.takeUnless { deviceEstimates }
        val m = media3.getOrNull()
        fun ms(us: Long) = "%.0f".format(java.util.Locale.ROOT, us / 1000.0)
        fun said(r: AudioTiming.Report) = "first ${ms(r.firstUs)} ms, worst ${ms(r.worstUs)} ms at ${ms(r.worstAtUs)} ms (${r.how})"
        val off = AudioTiming.Verdict.IRREGULAR
        val derived = !deviceEstimates
        val est = if (deviceEstimates) "; " + Str.t(R.string.audio_timing_why_device_estimates) else ""
        if (a == null && m == null) return Verdict(Timing.FAILED, false, Str.t(R.string.audio_timing_unreadable))
        // off its time, but no reading a stand-in can be decoded from (big-endian or 24-bit PCM): not correctable here
        val fixable = (a?.decodable ?: false) || (m?.decodable ?: false)
        val notFixable = Str.t(R.string.audio_timing_why_player_only)
        if (m == null) return if (a!!.verdict == off) (if (fixable) Verdict(Timing.IRREGULAR, derived, "device: " + said(a)) else Verdict(Timing.UNCERTAIN, derived, notFixable + " – device: " + said(a)))
            else Verdict(Timing.UNCERTAIN, derived, Str.t(R.string.audio_timing_why_player_unreadable) + " – device: " + said(a))
        if (a == null) return when {
            m.verdict == off -> if (fixable) Verdict(Timing.IRREGULAR, derived, "player: " + said(m) + est) else Verdict(Timing.UNCERTAIN, derived, notFixable + " – player: " + said(m) + est)
            m.verified -> Verdict(Timing.REGULAR, derived, "player: " + said(m) + est)
            else -> Verdict(Timing.UNCERTAIN, derived, Str.t(R.string.audio_timing_why_unverified) + " – player: " + said(m) + est)
        }
        val agree = Math.abs(maxOf(a.firstUs, 0) - maxOf(m.firstUs, 0)) <= AudioTiming.DRIFT_US && Math.abs(a.worstUs - m.worstUs) <= AudioTiming.DRIFT_US
        if (!agree) return Verdict(Timing.UNCERTAIN, false, Str.t(R.string.audio_timing_why_disagree) + " – device: ${said(a)}; player: ${said(m)}")
        return when {
            a.verdict == off || m.verdict == off -> if (fixable) Verdict(Timing.IRREGULAR, true, "player: " + said(m)) else Verdict(Timing.UNCERTAIN, true, notFixable + " – player: " + said(m))
            a.verified || m.verified -> Verdict(Timing.REGULAR, true, "player: " + said(m))
            else -> Verdict(Timing.UNCERTAIN, true, Str.t(R.string.audio_timing_why_unverified) + " – player: " + said(m))
        }
    }

    /** What [uri]'s check found (for messages). */
    fun whyOf(uri: Uri): String = timings[uri.toString()]?.why ?: ""

    /** Whether [uri]'s reversed and rendered sound is placed as the player places the file ([Verdict.derivedOk]). */
    fun derivedOk(uri: Uri): Boolean = timings[uri.toString()]?.derivedOk ?: true

    /** A file that changed under its address: what was known of it belongs to the earlier file. */
    private fun forget(k: String) {
        told.removeIf { it.startsWith("$k#") }
        counts.remove(k)
        byPlayer.remove(k)
        ready.keys.removeIf { it.startsWith("$k#") || it.startsWith("$k|") }
        failed.keys.removeIf { it.startsWith("$k#") || it.startsWith("$k|") }
    }

    /** [uri]'s content changed ([SourceIds], F08): its channel counts, timing verdict and stand-ins are the old file's. */
    fun sourceChanged(uri: Uri) {
        val k = uri.toString()
        forget(k)
        timings.remove(k)
        identities.remove(k)
        main.post { revision++ }
    }

    /**
     * The verdicts, kept in the app's files (a project opened again isn't checked again): one line per file as it was
     * (its address, size and change time, and the check's version) – tab separated.
     */
    private object TimingStore {
        private const val NAME = "audio-timing.tsv"
        private const val MAX = 4000
        private var lines: LinkedHashMap<String, Triple<Timing, Boolean, String>>? = null

        @Synchronized private fun load(c: Context): LinkedHashMap<String, Triple<Timing, Boolean, String>> {
            lines?.let { return it }
            val m = LinkedHashMap<String, Triple<Timing, Boolean, String>>()
            runCatching {
                File(c.filesDir, NAME).takeIf { it.isFile }?.forEachLine { l ->
                    // key, verdict, whether reversed/rendered sound agrees (1/0), why
                    val p = l.split('\t')
                    if (p.size >= 4) runCatching { m[p[0]] = Triple(Timing.valueOf(p[1]), p[2] == "1", p[3]) }
                }
            }
            lines = m
            return m
        }

        private fun keyOf(k: String) = "$k|v${AudioTiming.VERSION}"

        @Synchronized fun get(c: Context, k: String): Triple<Timing, Boolean, String>? = load(c)[keyOf(k)]

        @Synchronized fun put(c: Context, k: String, t: Timing, derivedOk: Boolean, why: String) {
            val m = load(c)
            m.remove(keyOf(k))
            m[keyOf(k)] = Triple(t, derivedOk, why.replace('\t', ' ').replace('\n', ' '))
            while (m.size > MAX) m.remove(m.keys.first())
            runCatching {
                val f = File(c.filesDir, NAME)
                val tmp = File(c.filesDir, "$NAME.tmp")
                tmp.writeText(m.entries.joinToString("") { "${it.key}\t${it.value.first}\t${if (it.value.second) 1 else 0}\t${it.value.third}\n" })
                tmp.renameTo(f)
            }
        }

        @Synchronized fun clear() { lines = null }
    }

    /** Speech waits only for the requested microphone. A previous failure is retryable on a new
     * request. Cancellation or timeout stops this waiter, not the shared preview worker. */
    internal suspend fun awaitSpeech(context: Context, uri: Uri, stream: Int, name: String?) {
        val c = context.applicationContext
        val k = withContext(Dispatchers.IO) {
            if (stream > 0) revalidate(c, uri, now = true)
            val id = key(uri, stream)
            if (!pending.contains(id)) failed.remove(id)
            start(c, uri, stream)
            id
        }
        while (pending.contains(k)) delay(200)
        withContext(Dispatchers.IO) {
            if (standIn(uri, stream) == null) {
                val why = failed[k] ?: Str.t(R.string.audio_stream_unreadable)
                throw java.io.IOException(Str.t(R.string.audio_stream_missing_item, stream + 1, name ?: nameOf(uri), why))
            }
        }
    }

    /** Makes stream [k]'s stand-in in the background, unless it is ready, failed or already being made. */
    private fun start(c: Context, u: Uri, k: Int) {
        val key = key(u, k)
        if (standIn(u, k) != null || failed.containsKey(key) || !pending.add(key)) return
        showProgress(key, -1)
        worker.execute { make(c, u, k) }
    }

    /** A stream ≥ 1 the export plays from its stand-in: the file, the stream and the media's name (for the message). */
    internal data class Need(val uri: Uri, val stream: Int, val name: String)

    /**
     * The stand-ins the export actually plays: none without sound ([audio] off, [master] silent), and not for disabled
     * clips, clips on tracks that aren't played (muted, another track soloed, silent – as [CompositionBuilder.trackPlays]),
     * reversed clips (they play their stream's reversed file) or clips whose rendered effects are ready (they play the
     * rendered file). Clips with rendered effects still to be made need theirs: the render is made from it.
     */
    internal fun needed(s: Snapshot, uriOf: (Long) -> Uri?, master: Float = 1f, audio: Boolean = true): List<Need> {
        if (!audio) return emptyList()
        val q = s.sequence ?: return emptyList()
        val anySolo = q.audio.any { it.solo }
        val out = ArrayList<Need>()
        for (t in q.audio) {
            if (!CompositionBuilder.trackPlays(t, anySolo, master)) continue
            for (c in t.clips) {
                if (!c.enabled || c.reverse || c.audioStream <= 0 || c.item < 0) continue
                if (AudioRenders.rewrite(c, t) !== c) continue
                val u = uriOf(c.item)?.takeIf { ProRes.audioSlots(it) == null } ?: continue
                val name = s.media.firstOrNull { it.id == c.item }?.name?.takeIf { it.isNotEmpty() } ?: u.lastPathSegment ?: u.toString()
                out += Need(u, c.audioStream, name)
            }
        }
        return out.distinctBy { key(it.uri, it.stream) }
    }

    /** The export stopped: the timing of these files' sound (the media's name, why) can't be made sure of ([Timing.UNCERTAIN]). */
    class TimingUncertainException(val files: List<Pair<String, String>>) : IllegalStateException(
        Str.t(R.string.audio_timing_uncertain_export, files.joinToString("; ") { (name, why) -> Str.t(R.string.audio_timing_uncertain_item, name, why) })
    )

    /** Stand-ins the export needs that couldn't be made: (the media's name, the stream, why). */
    class MissingStreamsException(val missing: List<Triple<String, Int, String>>) : IllegalStateException(
        // files whose sound neither reader can read (a format the phone doesn't read): space or another try won't help –
        // the clip's sound muted, or no sound, will
        if (missing.isNotEmpty() && missing.all { (_, k, why) -> k < 0 && why == Str.t(R.string.audio_timing_unreadable) })
            Str.t(R.string.audio_unreadable_export, ExportPlan.clipList(missing.map { it.first }.distinct()))
        // (a sound track the phone can't read stays unread whatever space is freed: muting or converting helps)
        else Str.t(if (missing.isNotEmpty() && missing.all { (_, _, why) -> why == Str.t(R.string.audio_stream_unreadable) }) R.string.audio_streams_missing_read else R.string.audio_streams_missing, missing.joinToString("; ") { (name, k, why) ->
            // (stream 0 needs a stand-in only when its timing is off: the sound of the file, put in time; −1: a file
            // whose sound couldn't be checked)
            when {
                k < 0 -> Str.t(R.string.audio_timing_unchecked_item, name, why)
                k == 0 -> Str.t(R.string.audio_timing_item, name, why)
                else -> Str.t(R.string.audio_stream_missing_item, k + 1, name, why)
            }
        })
    )

    /**
     * The export: every stand-in it plays ([needed]), made now. One that can't be made fails the export with the file
     * and stream named ([MissingStreamsException]) – it used to play silent, and the export reported success. A failure
     * from before (the preview's attempt, an earlier export) is tried once more: the space may have been freed since.
     * Each file whose first stream it plays from the file is checked first (again: the file may have changed since the
     * preview's check); one off its time waits for its stand-in like a stream ≥ 1, and one that can't be checked fails
     * the export (it is never taken for in time). Without sound ([audio] off, [master] silent) nothing is waited for.
     * The waits are cancellable (the export's cancel stops them; what is being made goes on for the preview).
     */
    suspend fun await(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, master: Float = 1f, audio: Boolean = true) = withContext(Dispatchers.IO) {
        val c = context.applicationContext
        val firsts = if (audio) firsts(s, uriOf, export = true, master = master) else emptyList()
        // every file whose first stream the export's sound comes from – also through a reversed or rendered file: an
        // uncertain one stops the export whichever way it is played
        val sources = if (audio) firsts(s, uriOf, export = true, master = master, derived = true) else emptyList()
        val derived = if (audio) firsts(s, uriOf, export = true, master = master, onlyDerived = true).map { it.uri }.toSet() else emptySet()
        val need = ArrayList(needed(s, uriOf, master, audio))
        // the others are made in the background for the preview, as before; the export doesn't wait for them
        if (need.isEmpty() && sources.isEmpty()) { ensure(context, s, uriOf); return@withContext }
        if (sources.isNotEmpty()) {
            for (n in sources) { names[n.uri.toString()] = n.name; check(c, n.uri, again = true) }
            // (the timeline's files: a verdict reached now starts the stand-in at once)
            onTimeline = onTimeline + firsts.map { it.uri.toString() }
            while (sources.any { checking.contains(it.uri.toString()) }) delay(100)
            val unchecked = ArrayList<Triple<String, Int, String>>()
            val uncertain = ArrayList<Pair<String, String>>()
            for (n in sources) {
                val t = timings[n.uri.toString()]
                val plays = firsts.any { it.uri == n.uri }
                when (t?.timing) {
                    // (a stand-in only where the file itself plays; a reversed or rendered file is placed by the times already)
                    Timing.IRREGULAR -> if (plays) need += n
                    Timing.REGULAR -> {}
                    // (the player can't confirm the file's own playback; reversed or rendered sound is the device's)
                    Timing.UNCERTAIN -> if (plays) uncertain += n.name to t.why
                    // (also a file played only through its reversed or rendered file: those were placed by a reading not
                    // checked now)
                    else -> unchecked += Triple(n.name, -1, t?.why ?: Str.t(R.string.audio_timing_unreadable))
                }
                // reversed or rendered sound placed by a reading the player's doesn't confirm
                if (t != null && t.timing != Timing.FAILED && !t.derivedOk && n.uri in derived) uncertain += n.name to (Str.t(R.string.audio_timing_why_derived) + " – " + t.why)
            }
            if (unchecked.isNotEmpty()) throw MissingStreamsException(unchecked)
            // sound whose timing can't be made sure of: never exported as if it were in time
            if (uncertain.isNotEmpty()) throw TimingUncertainException(uncertain)
        }
        // the files used for their streams ≥ 1: changed under their address since their stand-ins were made?
        for (u in need.filter { it.stream > 0 }.map { it.uri }.distinct()) revalidate(c, u, now = true)
        // a key this export has made (or seen made) an attempt of its own at: its failure is the answer. One still being
        // made (the preview's) is waited for, and if that fails it is tried once more here
        val tried = HashSet<String>()
        while (true) {
            var waiting = false
            for (n in need) {
                val key = key(n.uri, n.stream)
                if (standIn(n.uri, n.stream) != null) continue
                if (pending.contains(key)) { waiting = true; continue }
                if (failed.containsKey(key)) { if (key in tried) continue; failed.remove(key) }
                tried += key
                waiting = true
                start(c, n.uri, n.stream)
            }
            if (!waiting) break
            delay(200)
        }
        ensure(context, s, uriOf)
        val missing = need.mapNotNull { n -> val key = key(n.uri, n.stream); failed[key]?.takeIf { standIn(n.uri, n.stream) == null }?.let { Triple(n.name, n.stream, it) } }
        if (missing.isNotEmpty()) throw MissingStreamsException(missing)
    }

    private fun make(c: Context, uri: Uri, stream: Int) {
        val key = key(uri, stream)
        try {
            sweep(c)
            // (a stream ≥ 1 needs the device's extractor to know the streams; the first stream is the first audio track)
            if (probe(c, uri) == null && stream > 0) error("the file's audio can't be read")
            val out = fileFor(c, uri, stream)
            val madeFor = identities[uri.toString()]
            if (!out.isFile || out.length() <= 44) {
                // the first stream's sound is being put in time: said once (the clip is silent until then)
                if (stream == 0 && told.add("${uri}#timing")) {
                    val name = names[uri.toString()] ?: uri.lastPathSegment ?: uri.toString()
                    main.post { onMessage?.invoke(Str.t(R.string.audio_timing_preparing, name)) }
                }
                val tmp = File(out.path + ".tmp")
                try {
                    decodeForTest?.invoke(c, uri, stream, tmp) ?: decodeToWav(c, uri, stream, tmp) { pct -> showProgress(key, pct) }
                } catch (e: Throwable) { tmp.delete(); throw e }
                if (!tmp.renameTo(out)) error("the stand-in couldn't be saved")
            }
            // (the file changed under its address while this was made: this stand-in is the earlier file's)
            if (identities[uri.toString()] != madeFor) throw FileChanged()
            ready[key] = out
            MediaProbe.probe(c, Uri.fromFile(out))
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: stand-in ready (${out.length() / 1000} kB)")
            main.post { revision++ }
            trim(c, out)
        } catch (e: FileChanged) {
            // not a failure: the new file's stand-in is made when the timeline asks again
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: the file changed while its sound was prepared")
            main.post { revision++ }
        } catch (e: Throwable) {
            failed[key] = whyNot(e)
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: ${e.message ?: e}")
            if (stream == 0 && told.add("$key#failed")) {
                val name = names[uri.toString()] ?: uri.lastPathSegment ?: uri.toString()
                main.post { onMessage?.invoke(Str.t(R.string.audio_timing_prep_failed, name, failed[key] ?: "")) }
            }
        } finally {
            pending.remove(key)
            hideProgress(key)
        }
    }

    /**
     * Why a stand-in couldn't be made, for the message: in the user's words where it is known (too long for a WAV, the
     * storage full), else what the decoder or the file said.
     */
    internal fun whyNot(e: Throwable): String = when {
        e is StandInException -> e.message ?: ""
        e.message == PcmPlacer.TOO_LONG -> Str.t(R.string.audio_standin_too_long, "%.1f".format(PcmPlacer.MAX_DATA / (2.0 * 2 * 48_000 * 3600)))
        generateSequence(e) { it.cause }.take(6).any { it.message?.contains("ENOSPC") == true } -> Str.t(R.string.audio_standin_full)
        e is NoStream -> Str.t(R.string.audio_stream_unreadable)
        else -> e.message ?: e.javaClass.simpleName
    }

    /** The file changed under its address while its stand-in was made ([make]). */
    private class FileChanged : Exception("the file changed while its sound was prepared")

    /** The phone doesn't list, or can't read, this sound track of the file. */
    internal class NoStream(message: String) : Exception(message)

    /** A stand-in that can't be made, said in the user's words (too long for a WAV, too little space). */
    class StandInException(message: String) : java.io.IOException(message)

    /**
     * Whether a stand-in of [bytes] can be made with [free] bytes of space: null if so, else why not (a WAV holds at
     * most 4 GB of sound – [PcmPlacer.MAX_DATA]; some space is left over for everything else).
     */
    internal fun room(bytes: Long, free: Long, hoursPerWav: Double): String? = when {
        bytes > PcmPlacer.MAX_DATA -> Str.t(R.string.audio_standin_too_long, "%.1f".format(hoursPerWav))
        free < bytes + SPARE -> Str.t(R.string.audio_standin_no_space, (bytes + SPARE) / 1_000_000, free / 1_000_000)
        else -> null
    }

    /** Space left over after a stand-in. */
    private const val SPARE = 64L * 1_000_000

    /** Whether the phone has any decoder for [mime] (one that is only busy is another matter: trying again helps). */
    internal fun hasDecoder(mime: String): Boolean = runCatching {
        android.media.MediaCodecList(android.media.MediaCodecList.ALL_CODECS).codecInfos.any { !it.isEncoder && it.supportedTypes.any { t -> t.equals(mime, ignoreCase = true) } }
    }.getOrDefault(true)

    internal fun checkedWavFrames(fileUs: Long, rate: Int, channels: Int, free: Long): Long {
        // WAV stores blockAlign in 16 bits and byteRate in 32 bits (both unsigned).
        if (rate <= 0 || channels !in 1..32767 || rate.toLong() * 2 * channels > 0xFFFF_FFFFL)
            throw NoStream("unsupported PCM format: $rate Hz, $channels channels")

        val frameBytes = 2L * channels
        val maxFrames = PcmPlacer.MAX_DATA / frameBytes
        val us = fileUs.coerceAtLeast(0L)
        // Bound the duration before multiplying, even for broken container metadata.
        val fits = us <= maxFrames * 1_000_000L / rate
        val frames = if (fits) (us * rate + 999_999L) / 1_000_000L else 0L
        val bytes = if (fits) frames * frameBytes else PcmPlacer.MAX_DATA + 1

        room(bytes, free,
            PcmPlacer.MAX_DATA / (2.0 * channels * rate * 3600))
            ?.let { throw StandInException(it) }
        return frames
    }

    /** Audio track [stream] (counted among the audio tracks) decoded into a 16-bit WAV that starts at the file's time 0. */
    private fun decodeToWav(c: Context, uri: Uri, stream: Int, out: File, onProgress: (Int) -> Unit = {}) {
        // the first stream by the player's reading (Media3's: the times it plays the file by, F90/F91), the device's when
        // the player can't read it; a stream ≥ 1 by the extractor whose order numbered the streams ([streamSrc])
        val ex = if (stream == 0) playerSrc(c, uri) ?: Src(c, uri, player = false) else streamSrc(c, uri, stream)
        var dec: MediaDecoder? = null
        try {
            val track = ex.audioTrack(stream) ?: throw NoStream("the file has no audio stream ${stream + 1}")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            // uncompressed: read in the input's encoding whatever the decoder says (24-bit, big-endian – PcmSamples.RawPassthrough)
            val rawIn = if (fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) PcmSamples.RawPassthrough(fmt) else null
            var said: Int? = null
            val mime = fmt.getString(MediaFormat.KEY_MIME)!!
            val codec = try { MediaDecoder.audio(mime) } catch (e: Exception) { throw if (hasDecoder(mime)) e else NoStream("no decoder for $mime") }
            dec = codec
            // every channel of the stream (a decoder may otherwise fold 6 down to 2, and a clip's channel pick then misses)
            if (android.os.Build.VERSION.SDK_INT >= 32) fmt.setInteger(MediaFormat.KEY_MAX_OUTPUT_CHANNEL_COUNT, (if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2).coerceIn(1, 8))
            codec.configure(fmt, null, null, 0)
            codec.start()
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            // the file's length (its longest track): the stand-in reaches it, so a clip anywhere in the file has its part
            // (picture and sound tracks only – a long metadata track isn't the file's length; the player's probe when the
            // container gives none, as Matroska often doesn't)
            val fileUs = maxOf(
                (0 until ex.trackCount).maxOf { i -> ex.getTrackFormat(i).let { f -> val m = f.getString(MediaFormat.KEY_MIME) ?: ""
                    if ((m.startsWith("audio/") || m.startsWith("video/")) && f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L } },
                ((MediaProbe.cached(uri) ?: MediaProbe.probe(c, uri))?.duration ?: 0.0).let { (it * 1_000_000).toLong() },
            )
            // too long for a WAV, or too little space: said before anything is written
            fun checkedFrames(r: Int, ch: Int) = checkedWavFrames(fileUs, r, ch, out.parentFile?.usableSpace ?: Long.MAX_VALUE)
            var targetFrames = checkedFrames(rate, channels)
            var lastPct = -1
            var float = false
            val info = MediaCodec.BufferInfo()
            val feed = CodecInput(codec)
            var inDone = false
            var idle = 0
            RandomAccessFile(out, "rw").use { raf ->
                raf.setLength(0)
                raf.write(ByteArray(44))
                val os = java.io.BufferedOutputStream(java.io.FileOutputStream(raf.fd), 1 shl 16)
                val placer = PcmPlacer(os)
                while (idle < 1000) {
                    if (!inDone) {
                        val i = codec.dequeueInputBuffer(10_000)
                        if (i >= 0) {
                            val n = ex.readSampleData(feed.buffer(i), 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { val t = ex.sampleTime; rawIn?.queued(t, n); feed.queue(i, n, t, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { idle++; continue }
                    idle = 0
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        val nextRate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        val nextChannels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        if (nextRate != rate || nextChannels != channels) {
                            // One WAV header describes every frame, including silence already inserted.
                            if (placer.written > 0) throw NoStream("the sound's format changes in the middle")
                            targetFrames = checkedFrames(nextRate, nextChannels)
                            rate = nextRate
                            channels = nextChannels
                        }
                        float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        said = if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
                        continue
                    }
                    if (o < 0) continue
                    val ob = codec.getOutputBuffer(o)!!
                    if (info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val how = rawIn?.encodingOf(info.presentationTimeUs, info.size, channels, said)
                        val pcm: ByteArray = if (how != null) {
                            // (16-bit little-endian as it is; anything else converted – the stand-in is 16-bit)
                            if (how.encoding == android.media.AudioFormat.ENCODING_PCM_16BIT && how.order == ByteOrder.LITTLE_ENDIAN) ByteArray(info.size).also { ob.get(it) }
                            else PcmSamples.to16(PcmSamples.floats(ob.order(how.order), info.size, how.encoding))
                        } else if (float) {
                            val fb = ob.order(ByteOrder.nativeOrder()).asFloatBuffer()
                            val s = ByteArray(fb.remaining() * 2)
                            var k = 0
                            while (fb.hasRemaining()) { val v = (fb.get().coerceIn(-1f, 1f) * 32767f).toInt(); s[k++] = v.toByte(); s[k++] = (v shr 8).toByte() }
                            s
                        } else ByteArray(info.size).also { ob.get(it) }
                        placer.put(info.presentationTimeUs, rate, 2 * channels, pcm)
                        if (fileUs > 0) { val pct = (info.presentationTimeUs * 100 / fileUs).toInt().coerceIn(0, 99); if (pct != lastPct) { lastPct = pct; onProgress(pct) } }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                if (idle >= 1000) error("the decoder stopped")
                placer.padTo(targetFrames, 2 * channels)
                os.flush()
                val h = placer.header(rate, channels)
                raf.seek(0)
                raf.write(h)
            }
        } finally {
            runCatching { dec?.stop() }; runCatching { dec?.release() }
            ex.release()
        }
    }

    /**
     * The player's extractor for the first stream's stand-in, when it reads a stream the decode can take (not raw PCM
     * other than 16-bit little-endian or float – Media3 marks big-endian in a key of its own); else null (and released).
     */
    private fun playerSrc(c: Context, uri: Uri): Src? {
        val s = runCatching { Src(c, uri, player = true) }.getOrNull() ?: return null
        val t = runCatching { s.audioTrack(0) }.getOrNull()
        val f = t?.let { runCatching { s.getTrackFormat(it) }.getOrNull() }
        val raw = f?.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW
        val enc = if (f != null && f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null
        val bigEndian = f != null && f.containsKey("exo-pcm-encoding-int") && f.getInteger("exo-pcm-encoding-int") >= 0x10000000
        val ok = f != null && (!raw || (!bigEndian && (enc == null || enc == android.media.AudioFormat.ENCODING_PCM_16BIT || enc == android.media.AudioFormat.ENCODING_PCM_FLOAT)))
        if (!ok) { s.release(); return null }
        return s
    }

    /** What a stand-in is decoded from: the player's extractor (Media3's) or the device's (Android's), one interface. */
    @androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
    private class Src(c: Context, uri: Uri, player: Boolean) {
        private val a: MediaExtractor? = if (player) null else MediaExtractor().also { e -> try { e.setSource(c, uri) } catch (t: Throwable) { e.release(); throw t } }
        private val m = if (!player) null else androidx.media3.inspector.MediaExtractorCompat(se.gendut.klipp.engine.PlayerExtractors.factory(),
            androidx.media3.datasource.DefaultDataSource.Factory(c)).also { e -> try { e.setDataSource(uri, 0) } catch (t: Throwable) { e.release(); throw t } }
        val trackCount: Int get() = a?.trackCount ?: m!!.trackCount
        fun getTrackFormat(i: Int): MediaFormat = a?.getTrackFormat(i) ?: m!!.getTrackFormat(i)
        fun selectTrack(i: Int) { if (a != null) a.selectTrack(i) else m!!.selectTrack(i) }
        fun readSampleData(b: ByteBuffer, off: Int): Int = a?.readSampleData(b, off) ?: m!!.readSampleData(b, off)
        val sampleTime: Long get() = a?.sampleTime ?: m!!.sampleTime
        fun advance(): Boolean = a?.advance() ?: m!!.advance()
        fun release() { a?.release(); m?.release() }
        /** The [stream]th audio track's index, null when there is none. */
        fun audioTrack(stream: Int): Int? = audioTracks().getOrNull(stream)
        /** The audio tracks' indices, in file order (the streams' numbering). */
        fun audioTracks(): List<Int> = (0 until trackCount).filter { getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
    }

    /**
     * Writes the decoded blocks of one stream where they belong in the file's time, frame 0 at the file's 0, by the
     * rule a decoded range follows too ([PcmBlocks], [Reversals.RangePlacer]): silence up to a block that starts later
     * than the end of what is written (a stream that starts after the file, a gap in it), however long that is; the
     * first block strictly at its own time, its frames before the file's 0 cut (decoder priming); after it, a block
     * within [PcmBlocks.SLACK_US] of the end straight on (millisecond-rounded times), and one further before the end
     * with the frames already written cut (an overlap, a repeated block). The silence used to be one write of at most
     * 16 MiB per block and a gap of an hour or more got none; then any time more than a frame after the end was
     * silence, which put stray frames of it between the blocks of a stream stamped in whole milliseconds (crackle),
     * and a priming block or an overlap was written on, delaying the rest of the stream. One that would reach past
     * what a WAV can hold (4 GB of samples) is an error before anything of it is written – also for a nonsense time –
     * and the stand-in then fails, as one that can't be decoded does.
     */
    internal class PcmPlacer(sink: java.io.OutputStream) : PcmBlocks(sink) {
        /** Block [pcm] (16-bit samples, [frameBytes] a frame) at [ptsUs] in the file's time, [rate] frames a second. */
        fun put(ptsUs: Long, rate: Int, frameBytes: Int, pcm: ByteArray) {
            val n = (pcm.size / frameBytes).toLong()
            val limit = MAX_DATA / frameBytes
            // checked (and an hour before the file's 0 at most) before the multiplication, which a nonsense time would overflow
            if (ptsUs > limit * 1_000_000 / rate) error(TOO_LONG)
            val own = Math.floorDiv(maxOf(ptsUs, -3_600_000_000L) * rate, 1_000_000L)
            val (at, skip) = place(own, n, rate) ?: return
            if (at + (n - skip) > limit) error(TOO_LONG)
            write(at, pcm, skip, n - skip, frameBytes)
        }

        /** Silence on to frame [frames] (the file's end), when the stream stops before it. */
        fun padTo(frames: Long, frameBytes: Int) { if (frames > written) silence(frames - written, frameBytes) }

        /** The WAV header for what was written, as 16-bit samples of [channels] channels at [rate]. */
        fun header(rate: Int, channels: Int): ByteArray = wavHeader(rate, channels, written)

        companion object {
            /** A 16-bit PCM WAV header for [frames] sample frames of [channels] channels at [rate]. */
            fun wavHeader(rate: Int, channels: Int, frames: Long): ByteArray {
                val data = frames * 2 * channels
                // the sizes are 32 bits: a longer stream's header would wrap and the stand-in play cut short
                if (data > MAX_DATA) error(TOO_LONG)
                val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
                h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
                h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(rate).putInt(rate * 2 * channels).putShort((2 * channels).toShort()).putShort(16)
                h.put("data".toByteArray()).putInt(data.toInt())
                return h.array()
            }

            /** The most sample bytes a WAV can hold: its RIFF size (the data and 36 bytes of header) is 32 bits. */
            internal const val MAX_DATA = 0xFFFFFFFFL - 36
            internal const val TOO_LONG = "the stream reaches past what a WAV stand-in can hold (4 GB)"
        }
    }

    /** The media's name for [uri] (as the timeline gave it), else the address's last part – for messages. */
    fun nameOf(uri: Uri): String = names[uri.toString()] ?: uri.lastPathSegment ?: uri.toString()

    /** Tests: replaces the decode of a stream into its stand-in (a decoder or disk that fails, then works). */
    @Volatile internal var decodeForTest: ((Context, Uri, Int, File) -> Unit)? = null

    internal fun putForTest(uri: Uri, channelCounts: List<Int>, standIns: Map<Int, File> = emptyMap()) {
        counts[uri.toString()] = channelCounts
        for ((k, f) in standIns) ready[key(uri, k)] = f
    }

    internal fun clearForTest() {
        // (a check or stand-in still running from the last test finishes first)
        val t0 = System.currentTimeMillis()
        while ((checking.isNotEmpty() || pending.isNotEmpty()) && System.currentTimeMillis() - t0 < 5000) Thread.sleep(10)
        scansForTest.set(0); onTimeline = emptySet(); revalidated.clear(); timingForTest = null
        counts.clear(); byPlayer.clear(); ready.clear(); failed.clear(); pending.clear(); decodeForTest = null; swept = false
        publishedForTest = null; timings.clear(); synchronized(checking) { checking.clear(); rechecks.clear() }; identities.clear(); names.clear(); told.clear(); inUse = emptySet(); TimingStore.clear()
    }
}
