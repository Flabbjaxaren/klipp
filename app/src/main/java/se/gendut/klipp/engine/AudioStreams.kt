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

/**
 * A file's audio streams (Android's extractor: each audio track's channel count, in file order – the engine's
 * audio_stream numbering) and stand-ins: a stream decoded once to 16-bit WAV (lossless for PCM, a decode – not a
 * re-encode – for AAC and others), each block at its own time and silence where the stream has none, frame 0 at the
 * file's 0 and on to the file's end, so its times are the file's. Kept in the cache folder (made again when needed).
 * - Stream k ≥ 1: Media3 plays only a file's first audio track, so a clip of another stream plays its stand-in.
 * - Stream 0, when its timing is off ([AudioTiming]: it starts late or has a gap): Media3 places a file's sound by
 *   counting its samples, so the gap closed up and a late start was lost or stretched the clip (F90/F91); such a
 *   stream plays from its stand-in too. Each file's first stream is checked once (in the background, at import, when
 *   a project opens, after a relink; the verdict is kept), and the export checks again and waits for the stand-in.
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
     */
    const val VERSION = 4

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
        val r = runCatching {
            val ex = MediaExtractor()
            try {
                ex.setDataSource(context, uri, null)
                (0 until ex.trackCount).map { ex.getTrackFormat(it) }.filter { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                    .map { f -> if (f.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) f.getInteger(MediaFormat.KEY_CHANNEL_COUNT) else 2 }
            } finally { ex.release() }
        }.getOrNull() ?: return null
        counts[k] = r
        return r
    }

    private fun key(uri: Uri, stream: Int) = "$uri#$stream"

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
        val h = MessageDigest.getInstance("SHA-1").digest("$uri|$id|$stream|v$VERSION".toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
        return File(dir(c), "v$VERSION-$h.wav")
    }

    /**
     * The file's size and change time ("size:time", −1 for what the provider doesn't give): a file replaced under the
     * same address is another file – its verdict and stand-ins are its own.
     */
    internal fun identity(c: Context, uri: Uri): String {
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
     * ([needed]'s rules: enabled clips on tracks that are heard, without ready rendered effects).
     */
    private fun firsts(s: Snapshot, uriOf: (Long) -> Uri?, export: Boolean = false, master: Float = 1f): List<Need> {
        val q = s.sequence ?: return emptyList()
        val anySolo = q.audio.any { it.solo }
        val out = ArrayList<Need>()
        val byId = s.media.associateBy { it.id }
        for (t in q.audio) {
            if (export && !CompositionBuilder.trackPlays(t, anySolo, master)) continue
            for (c in t.clips) {
                if (c.audioStream != 0 || c.item < 0 || c.reverse) continue
                if (export && (!c.enabled || AudioRenders.rewrite(c, t) !== c)) continue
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
        for ((u, k) in wanted(s, uriOf)) { start(c, u, k); used += key(u, k) }
        val firsts = firsts(s, uriOf)
        onTimeline = firsts.map { it.uri.toString() }.toSet()
        val now = System.currentTimeMillis()
        for (n in firsts) {
            names[n.uri.toString()] = n.name
            val t = timings[n.uri.toString()]
            when (t?.timing) {
                null -> check(c, n.uri)
                Timing.IRREGULAR -> { used += key(n.uri, 0); start(c, n.uri, 0) }
                // a file that couldn't be read (a card not mounted yet, a grant not back): tried again now and then
                Timing.FAILED -> if (now - t.at > RETRY_MS) check(c, n.uri, again = true)
                Timing.REGULAR -> {}
            }
        }
        inUse = used
        touch(used.mapNotNull { ready[it] })
    }

    // ------------------------------------------------------------------ the first stream's timing (F90/F91)

    /** A file's first stream: plays from the file ([REGULAR]), from its stand-in ([IRREGULAR]), or couldn't be checked. */
    enum class Timing { REGULAR, IRREGULAR, FAILED }

    /** A verdict, for the file as it was ([identity]); [why] says what was found or what went wrong. */
    private class Checked(val identity: String, val timing: Timing, val why: String, val at: Long = System.currentTimeMillis())

    /** A file that couldn't be checked is checked again (by [ensure]) after this long. */
    private const val RETRY_MS = 30_000L

    /** Tests: the device extractor's reading (Robolectric's extractor reads no real file). */
    @Volatile internal var deviceScanForTest: ((Context, Uri) -> AudioTiming.Report)? = null

    /** Tests: the full reads made (a kept verdict needs none). */
    internal val scansForTest = java.util.concurrent.atomic.AtomicInteger()

    private val timings = ConcurrentHashMap<String, Checked>()
    private val checking = ConcurrentHashMap.newKeySet<String>()

    /** [uri]'s first stream's verdict, null while it isn't checked yet. */
    fun timing(uri: Uri): Timing? = timings[uri.toString()]?.timing

    /**
     * Checks [uri]'s first stream in the background (import, project open, relink; a file checked before has its
     * verdict kept – [TimingStore] – which is looked up at once, never behind another file's full read). [again]: also
     * a file checked this run (the export: it may have changed since; a FAILED one is read again). [name]: the media's.
     */
    fun check(context: Context, uri: Uri, again: Boolean = false, name: String? = null) {
        val k = uri.toString()
        if (name != null) names.putIfAbsent(k, name)
        if (!again && timings.containsKey(k)) return
        if (!checking.add(k)) return
        val c = context.applicationContext
        looker.execute {
            var queued = false
            try {
                val id = identity(c, uri)
                val before = timings[k]
                val kept = if (before != null && before.identity == id && before.timing != Timing.FAILED) before
                    else TimingStore.get(c, "$k|$id")?.let { (t, why) -> Checked(id, t, why) }
                if (kept != null) apply(c, uri, before, kept, stored = true)
                else {
                    queued = true
                    // (the chip shows a full read of a file the timeline plays; a kept verdict is instant)
                    if (k in onTimeline) showProgress("$k#check", -1)
                    checker.execute {
                        try { apply(c, uri, timings[k], judge(c, uri, id), stored = false) } catch (e: InterruptedException) { } finally { done(k) }
                    }
                }
            } catch (e: Throwable) {
                se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: ${e.message}")
            } finally {
                if (!queued) done(k)
            }
        }
    }

    private fun done(k: String) { checking.remove(k); hideProgress("$k#check") }

    /** A verdict reached ([stored]: one kept from before): kept, and the player told when it changes what it plays. */
    private fun apply(c: Context, uri: Uri, before: Checked?, now: Checked, stored: Boolean) {
        val k = uri.toString()
        if (before != null && before.identity != now.identity) { forget(k); probe(c, uri) }
        identities[k] = now.identity
        timings[k] = now
        if (!stored && now.timing != Timing.FAILED) TimingStore.put(c, "$k|${now.identity}", now.timing, now.why)
        val shown = k in onTimeline
        when (now.timing) {
            Timing.IRREGULAR -> {
                if (!stored) se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: off (${now.why}) – plays from a stand-in")
                // (a file only in the media list gets its stand-in when a clip of it is placed – ensure)
                if (shown) start(c, uri, 0)
            }
            Timing.FAILED -> {
                se.gendut.klipp.CrashReport.note("audio timing of ${uri.lastPathSegment}: not checked (${now.why})")
                val name = names[k] ?: uri.lastPathSegment ?: k
                if (shown && told.add("$k#failed")) main.post { onMessage?.invoke(Str.t(R.string.audio_timing_failed, name, now.why)) }
                // read again later (a card mounted, a grant back) – also while nothing on the timeline changes
                if (shown) main.postDelayed({ if (timings[k] === now && k in onTimeline) check(c, uri, again = true) }, RETRY_MS)
            }
            Timing.REGULAR -> {}
        }
        // the player plays the file's sound while a check runs: only a verdict that takes it away (or gives it back)
        // rebuilds it – and only for a file the timeline plays
        if (shown && before?.timing != now.timing && (now.timing != Timing.REGULAR || before != null)) main.post { revision++ }
    }

    /** Reads and judges [uri]'s first stream with both extractors ([verdict]). */
    private fun judge(c: Context, uri: Uri, id: String): Checked {
        scansForTest.incrementAndGet()
        val android = runCatching { deviceScanForTest?.invoke(c, uri) ?: AudioTiming.scan(c, uri, 0, AudioTiming.By.ANDROID) }
        // Media3's reading (it reads the whole file, picture too) only where it can change the verdict: the device's
        // extractor can't read the stream, or finds it off its time (then both must agree – [verdict])
        val media3 = if (android.getOrNull()?.verdict == AudioTiming.Verdict.REGULAR) Result.failure(NotRead())
            else runCatching { AudioTiming.scan(c, uri, 0, AudioTiming.By.MEDIA3) }
        (android.exceptionOrNull() as? InterruptedException ?: media3.exceptionOrNull() as? InterruptedException)?.let { throw it }
        val (t, why) = verdict(android, media3)
        return Checked(id, t, why)
    }

    /**
     * The verdict from the two extractors' reports: the device's (which the stand-in is decoded with) and Media3's (the
     * player's own reading of the file).
     * - Both read it: off its time ([Timing.IRREGULAR]) only when both say so and agree on where (the start – priming
     *   below 0 counts as 0 – and the largest deviation, within [AudioTiming.DRIFT_US]). When they disagree (an edit
     *   list one of them reads differently), the stand-in – placed by the device's times – could be no better than the
     *   file, or worse: the file plays as it always has, and the disagreement is noted.
     * - Only the device's reads it (or Media3's wasn't needed, [judge]): its verdict. Only Media3's (some PCM the device
     *   can't read): in time as far as can be done – no stand-in can be decoded, so the file plays as it always has.
     * - Neither: [Timing.FAILED] – never counted as in time.
     */
    internal fun verdict(android: Result<AudioTiming.Report>, media3: Result<AudioTiming.Report>): Pair<Timing, String> {
        val a = android.getOrNull()
        val m = media3.getOrNull()
        fun ms(us: Long) = "%.0f".format(java.util.Locale.ROOT, us / 1000.0)
        fun said(r: AudioTiming.Report) = "first ${ms(r.firstUs)} ms, worst ${ms(r.worstUs)} ms at ${ms(r.worstAtUs)} ms (${r.how})"
        if (a == null && m == null) return Timing.FAILED to Str.t(R.string.audio_timing_unreadable)
        // only the device's extractor read it (Media3's reading not needed, or it failed): its verdict
        if (m == null) return (if (a!!.verdict == AudioTiming.Verdict.IRREGULAR) Timing.IRREGULAR else Timing.REGULAR) to said(a)
        // only Media3 reads it (24-bit big-endian PCM …): a stand-in – decoded by the device – can't be made, so the file
        // plays as it always has, whatever Media3 finds
        if (a == null) return Timing.REGULAR to (if (m.verdict == AudioTiming.Verdict.IRREGULAR) "not put in time: only the player reads it – ${said(m)}" else said(m))
        val offA = a.verdict == AudioTiming.Verdict.IRREGULAR
        val offM = m.verdict == AudioTiming.Verdict.IRREGULAR
        if (!offA && !offM) return Timing.REGULAR to said(m)
        val agree = offA && offM && Math.abs(maxOf(a.firstUs, 0) - maxOf(m.firstUs, 0)) <= AudioTiming.DRIFT_US &&
            Math.abs(a.worstUs - m.worstUs) <= AudioTiming.DRIFT_US
        return if (agree) Timing.IRREGULAR to said(a) else Timing.REGULAR to "the extractors disagree – device: ${said(a)}; player: ${said(m)}"
    }

    /** Media3's reading wasn't needed ([judge]). */
    private class NotRead : Exception("not read")

    /** A file that changed under its address: what was known of it belongs to the earlier file. */
    private fun forget(k: String) {
        counts.remove(k)
        ready.keys.removeIf { it.startsWith("$k#") }
        failed.keys.removeIf { it.startsWith("$k#") }
    }

    /**
     * The verdicts, kept in the app's files (a project opened again isn't checked again): one line per file as it was
     * (its address, size and change time, and the check's version) – tab separated.
     */
    private object TimingStore {
        private const val NAME = "audio-timing.tsv"
        private const val MAX = 4000
        private var lines: LinkedHashMap<String, Pair<Timing, String>>? = null

        @Synchronized private fun load(c: Context): LinkedHashMap<String, Pair<Timing, String>> {
            lines?.let { return it }
            val m = LinkedHashMap<String, Pair<Timing, String>>()
            runCatching {
                File(c.filesDir, NAME).takeIf { it.isFile }?.forEachLine { l ->
                    val p = l.split('\t')
                    if (p.size >= 3) runCatching { m[p[0]] = Timing.valueOf(p[1]) to p[2] }
                }
            }
            lines = m
            return m
        }

        private fun keyOf(k: String) = "$k|v${AudioTiming.VERSION}"

        @Synchronized fun get(c: Context, k: String): Pair<Timing, String>? = load(c)[keyOf(k)]

        @Synchronized fun put(c: Context, k: String, t: Timing, why: String) {
            val m = load(c)
            m.remove(keyOf(k))
            m[keyOf(k)] = t to why.replace('\t', ' ').replace('\n', ' ')
            while (m.size > MAX) m.remove(m.keys.first())
            runCatching {
                val f = File(c.filesDir, NAME)
                val tmp = File(c.filesDir, "$NAME.tmp")
                tmp.writeText(m.entries.joinToString("") { "${it.key}\t${it.value.first}\t${it.value.second}\n" })
                tmp.renameTo(f)
            }
        }

        @Synchronized fun clear() { lines = null }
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

    /** Stand-ins the export needs that couldn't be made: (the media's name, the stream, why). */
    class MissingStreamsException(val missing: List<Triple<String, Int, String>>) : IllegalStateException(
        Str.t(R.string.audio_streams_missing, missing.joinToString("; ") { (name, k, why) ->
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
        val need = ArrayList(needed(s, uriOf, master, audio))
        // the others are made in the background for the preview, as before; the export doesn't wait for them
        if (need.isEmpty() && firsts.isEmpty()) { ensure(context, s, uriOf); return@withContext }
        if (firsts.isNotEmpty()) {
            for (n in firsts) { names[n.uri.toString()] = n.name; check(c, n.uri, again = true) }
            // (the timeline's files: a verdict reached now starts the stand-in at once)
            onTimeline = onTimeline + firsts.map { it.uri.toString() }
            while (firsts.any { checking.contains(it.uri.toString()) }) delay(100)
            val unchecked = ArrayList<Triple<String, Int, String>>()
            for (n in firsts) when (timing(n.uri)) {
                Timing.IRREGULAR -> need += n
                Timing.REGULAR -> {}
                else -> unchecked += Triple(n.name, -1, timings[n.uri.toString()]?.why ?: Str.t(R.string.audio_timing_unreadable))
            }
            if (unchecked.isNotEmpty()) throw MissingStreamsException(unchecked)
        }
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
            if (identities[uri.toString()] != madeFor) error("the file changed while its sound was prepared")
            ready[key] = out
            MediaProbe.probe(c, Uri.fromFile(out))
            se.gendut.klipp.CrashReport.note("audio stream $stream of ${uri.lastPathSegment}: stand-in ready (${out.length() / 1000} kB)")
            main.post { revision++ }
            trim(c, out)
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
        e.message?.contains("ENOSPC") == true -> Str.t(R.string.audio_standin_full)
        else -> e.message ?: e.javaClass.simpleName
    }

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

    /** Audio track [stream] (counted among the audio tracks) decoded into a 16-bit WAV that starts at the file's time 0. */
    private fun decodeToWav(c: Context, uri: Uri, stream: Int, out: File, onProgress: (Int) -> Unit = {}) {
        val ex = MediaExtractor()
        var dec: MediaCodec? = null
        try {
            ex.setDataSource(c, uri, null)
            val track = (0 until ex.trackCount).filter { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                .getOrNull(stream) ?: error("the file has no audio stream $stream")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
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
            room(fileUs * rate / 1_000_000L * 2 * channels, out.parentFile?.usableSpace ?: Long.MAX_VALUE, PcmPlacer.MAX_DATA / (2.0 * channels * rate * 3600))?.let { throw StandInException(it) }
            var lastPct = -1
            var float = false
            val info = MediaCodec.BufferInfo()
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
                            val n = ex.readSampleData(codec.getInputBuffer(i)!!, 0)
                            if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 10_000)
                    if (o == MediaCodec.INFO_TRY_AGAIN_LATER) { idle++; continue }
                    idle = 0
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val f = codec.outputFormat
                        rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        float = f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT
                        continue
                    }
                    if (o < 0) continue
                    val ob = codec.getOutputBuffer(o)!!
                    if (info.size > 0) {
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        val pcm: ByteArray = if (float) {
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
                placer.padTo(Math.floorDiv(fileUs * rate + 999_999L, 1_000_000L).coerceAtMost(PcmPlacer.MAX_DATA / (2 * channels)), 2 * channels)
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
        scansForTest.set(0); onTimeline = emptySet()
        counts.clear(); ready.clear(); failed.clear(); pending.clear(); decodeForTest = null; swept = false
        timings.clear(); checking.clear(); identities.clear(); names.clear(); told.clear(); inUse = emptySet(); TimingStore.clear()
    }
}
