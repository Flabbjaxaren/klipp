package se.gendut.klipp.engine

import kotlin.math.abs
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException

/**
 * Rendered sound effects: noise reduction and speech enhance are worked out ahead, over the clip's whole range, and the
 * clip then plays the result (rust/src/offline.rs). Played live they only know the sound that has passed – the noise
 * reduction spent its first seconds learning the noise at every start and could only shut pauses; rendered they hear
 * the whole range first and clean under the speech too.
 *
 * The rack's effects up to and including the last rendered one ([split]) go into the file (other effects in front of
 * them run there in the engine's DSP, in order); the effects after it play live on the file. A rendered effect on the
 * track (its inserts) is rendered the same way, into each of the track's clips: the file then holds the clip's effects
 * and the track's up to its last rendered one, and the clip plays only the track's effects after that – the track's
 * effects run per clip anyway (a chain per piece – a clip with its fades is one piece, see AudioPlanner and Playback), so the
 * sound is the one the live chain would make (but for a dissolve's cut, where the live chains start over). A clip's range is
 * rendered with a margin (transitions' pre-roll, small trims) once its effects are in place – started when the
 * timeline changes ([ensure]), shown in the effect's card ([statusOf]). Until a file is ready the clip plays the effects
 * live; the export waits for the files ([await]). The files have their own ids ([ID_BASE] and down).
 */
object AudioRenders {
    /** Effects that are rendered. */
    val RENDERED = setOf("denoise", "speech_enhance")

    data class Rendition(val uri: String, val a: Double, val b: Double, val chain: String, val file: File, val id: Long)

    /**
     * [picks]: the channels of [uri]'s audio the clip plays (AudioChannels: one of a camera's microphone tracks); empty =
     * all of it. The rendered file then holds just those – the clip's own sound.
     */
    private data class Job(val uri: Uri, val a: Double, val b: Double, val chain: String, val picks: List<Int> = emptyList(), val layout: ChannelLayout? = null,
                           /** The source's generation when asked for ([SourceIds], F08): the file it renders is of that one. */
                           val gen: Int = SourceIds.gen(uri), val exact: Boolean = false) {
        /** The source as the renditions name it: the file and its generation, the channels when picked, the layout they are folded by. */
        val src: String get() = sourceOf(uri, picks, layout, gen)
        val key: String by lazy {
            // (tenths, except where the file starts exactly at the clip's in point: [remembers])
            val k = "$src@${(if (abs(a * 10 - Math.round(a * 10)) < 1e-6) "%.1f" else "%.4f").format(java.util.Locale.ROOT, a)}-${"%.1f".format(java.util.Locale.ROOT, b)}#$chain"
            MessageDigest.getInstance("SHA-1").digest(k.toByteArray()).joinToString("") { "%02x".format(it) }
        }
    }

    /** Below the reversed files' ids, above the pre-rendered chunks' ([RenderCache]). */
    private const val ID_BASE = -(1L shl 40)
    private const val MARGIN = 1.0
    /** Files kept (the oldest that no clip plays go first). */
    private const val KEEP = 60

    /** Increments when a file is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    /** Per job key: 0…1 while it runs (queued = 0), [FAILED] when it couldn't be made. */
    private val progress = mutableStateMapOf<String, Float>()
    /** Per clip id: the key of the file it needs ([statusOf]). */
    private val clipJobs = mutableStateMapOf<Long, String>()
    const val FAILED = -1f

    private val ready = CopyOnWriteArrayList<Rendition>()
    private val queued = ConcurrentHashMap<String, Unit>()
    private val failed = ConcurrentHashMap<String, String>()
    /**
     * When each [failed] job failed: the preview tries one again after [RETRY_MS], an export always once more – a failure
     * can pass (a file offline for a moment, storage full, a busy decoder), and was kept for the whole process (the
     * alpha.15 review's F33: the export then played the effect live, the weaker way, without a word).
     */
    private val failedAt = ConcurrentHashMap<String, Long>()
    private const val RETRY_MS = 60_000L
    private fun mayTry(key: String) = failedAt[key]?.let { android.os.SystemClock.elapsedRealtime() - it >= RETRY_MS } ?: true
    /** Item → file (set by [ensure]; [rewrite] only has the clips). */
    private val itemUris = ConcurrentHashMap<Long, String>()
    /** Counts the projects opened ([forgetProject]). */
    @Volatile private var projects = 0
    @Volatile private var previewScan = 0L
    /** Clip → source, for the clips that play some channels or another stream of their file (see [Job.picks]). */
    private class PickedSource(
        c: ClipSnap, private val file: Uri, private val layout: Uri,
        private val decoded: Uri, private val decodedGen: Int, val src: String,
    ) {
        private val item = c.item
        private val layoutItem = c.layoutItem
        private val stream = c.audioStream
        private val channels = c.sourceChannels.toList()
        private val fileGen = SourceIds.gen(file)
        private val layoutGen = SourceIds.gen(layout)

        fun matches(c: ClipSnap) = item == c.item && layoutItem == c.layoutItem &&
            stream == c.audioStream && channels == c.sourceChannels &&
            decodedGen == SourceIds.gen(decoded) && (file == decoded || fileGen == SourceIds.gen(file)) &&
            (layout == file || layoutGen == SourceIds.gen(layout))
    }
    private val clipSources = ConcurrentHashMap<Long, PickedSource>()

    // The export asks which streams it needs before jobsOf has seen the latest channel edit.
    // The whole file's render is not evidence that another microphone has been rendered.
    private fun defaultSource(c: ClipSnap): String? {
        if (c.audioStream != 0 || c.sourceChannels.isNotEmpty()) return null
        return itemUris[c.item]?.let { sourceOf(Uri.parse(it), emptyList()) }
    }

    private fun sourceOf(uri: Uri, picks: List<Int>, layout: ChannelLayout? = null, gen: Int = SourceIds.gen(uri)) = uri.toString() + "|g$gen" +
        (if (picks.isEmpty()) "" else "#ch" + picks.joinToString(",")) +
        // (a stream of more than two channels is folded by its layout: another layout, another file – F15)
        (if (layout != null && (picks.isEmpty() || picks.size > 2)) "#L" + layout.code else "")
    /** The job keys the timeline wants now (older queued jobs are dropped when their turn comes). */
    @Volatile private var wanted: Set<String> = emptySet()
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "afx-render").apply { isDaemon = true; priority = Thread.MIN_PRIORITY + 1 } }
    @Volatile private var dir: File? = null
    private var nextJob = 1L

    private fun dir(c: Context): File = dir ?: run {
        val v = runCatching { Engine.nativeAfxVersion() }.getOrDefault(0)
        // the app's part of the version: the decoded range keeps the source's time ([Reversals.RangePlacer], since 2),
        // and blocks whose times are a few ms off follow straight on (since 3), but not the first one (since 4)
        // (5: the decoded range and the rendered file are 32-bit float, nothing clipped – F14)
        val name = "afx-v$v-d5"
        // files from an earlier version come out differently: away with them
        c.filesDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("afx-v") && it.name != name }?.forEach { it.deleteRecursively() }
        File(c.filesDir, name).apply { mkdirs() }.also { dir = it; load(it) }
    }

    fun init(context: Context) { worker.execute { runCatching { dir(context.applicationContext) } } }

    fun uriOf(id: Long): Uri? {
        if (id > ID_BASE) return null
        return ready.firstOrNull { it.id == id }?.file?.takeIf { it.exists() }?.let { Uri.fromFile(it) }
    }

    val any: Boolean get() = ready.isNotEmpty()

    /**
     * What a clip's file holds and what it plays after it: [pre] (rendered, in order), the clip's effects after it
     * ([rest]) and the track's ([trackRest], null = the track's whole rack, unchanged).
     */
    data class Split(val pre: List<AfxSnap>, val rest: List<AfxSnap>, val trackRest: List<AfxSnap>?)

    /** In a rendered chain the track's effects are numbered after the clip's (a number names an effect in a chain). */
    internal const val TRACK_INDEX = 1000

    /**
     * The rendered part of a clip's sound (the effects that are on, up to and including the last rendered one – the
     * track's rack after the clip's) and the rest.
     */
    fun split(afx: List<AfxSnap>, track: List<AfxSnap> = emptyList()): Split? {
        val lastTrack = track.indexOfLast { it.on && it.id in RENDERED }
        if (lastTrack >= 0) return Split(
            afx.filter { it.on } + track.subList(0, lastTrack + 1).filter { it.on }.map { it.copy(index = TRACK_INDEX + it.index) },
            emptyList(), track.subList(lastTrack + 1, track.size),
        )
        val last = afx.indexOfLast { it.on && it.id in RENDERED }
        if (last < 0) return null
        return Split(afx.subList(0, last + 1).filter { it.on }, afx.subList(last + 1, afx.size), null)
    }

    /** The clip has a rendered effect, its own or its track's ([track]). */
    fun hasRendered(c: ClipSnap, track: TrackSnap? = null): Boolean =
        c.afx.any { it.on && it.id in RENDERED } || track?.afx?.any { it.on && it.id in RENDERED } == true

    /** An effect that plays what came before again: a file with it holds nothing from before the clip's own start. */
    private fun remembers(e: AfxSnap) = e.on && (e.id == "delay" || e.id == "studio_reverb")

    /**
     * [split]'s part in the file of a clip at [speed]. The file is in the source's time and is sped up when it plays: an
     * echo's time is given in that time, so it is heard as set, as before the file was made (at 2× it came after half
     * the time. The engine's longest is 2 s.)
     */
    internal fun timed(pre: List<AfxSnap>, speed: Double): List<AfxSnap> {
        val sp = abs(speed)
        if (abs(sp - 1.0) < 1e-6 || sp <= 0.0) return pre
        return pre.map { e -> if (e.id != "delay") e else e.copy(params = e.params + ("delay" to ((e.params["delay"] ?: 1.0) * sp).coerceAtMost(2.0))) }
    }

    private fun rangeOf(c: ClipSnap): Pair<Double, Double> = c.sourceIn to c.sourceIn + c.duration * kotlin.math.abs(c.speed)

    /**
     * The stretch of the source clip [c] is heard from: its own, and what its crossfades on [track] play before its start
     * and after its end – as far as the file goes ([len] s; null = not known: its own stretch only). A file made for the
     * clip's own stretch has a second to spare on each side; trimmed into that second, the clip still got the file and its
     * crossfade ended where the file did, though the original has more.
     */
    internal fun heardOf(c: ClipSnap, track: TrackSnap?, len: Double?): Pair<Double, Double> {
        val (s0, s1) = rangeOf(c)
        val (pre, post) = handles(c, track)
        if (len == null || pre <= 0.0 && post <= 0.0) return s0 to s1
        val sp = kotlin.math.abs(c.speed)
        return minOf(s0, (s0 - pre * sp).coerceAtLeast(0.0)) to maxOf(s1, minOf(s1 + post * sp, len))
    }

    /** How far (s of the timeline) [c]'s crossfades reach before its start and after its end. */
    private fun handles(c: ClipSnap, track: TrackSnap?): Pair<Double, Double> {
        val x = track?.transitions.orEmpty().filter { it.from != null && it.to != null }
        return (x.filter { it.to == c.id }.maxOfOrNull { c.start - it.start } ?: 0.0).coerceAtLeast(0.0) to
            (x.filter { it.from == c.id }.maxOfOrNull { it.end - (c.start + c.duration) } ?: 0.0).coerceAtLeast(0.0)
    }

    /** [exact]: the file must start where the clip does ([remembers]): one from earlier echoes what was cut away before it. */
    private fun covering(uri: String, chain: String, s0: Double, s1: Double, exact: Boolean = false): Rendition? =
        ready.firstOrNull { it.uri == uri && it.chain == chain && it.a <= s0 + 1e-3 && (!exact || it.a >= s0 - 1e-3) && it.b >= s1 - 1e-3 && it.file.exists() }

    /**
     * An audio clip (on [track]) as it plays: from its rendered file (when ready) with the rest of its effects – and of
     * the track's, when the track's are in the file – otherwise unchanged.
     */
    fun rewrite(c: ClipSnap, track: TrackSnap? = null): ClipSnap {
        if (c.reverse || c.hold != null || c.text != null) return c
        val sp = split(c.afx, track?.afx.orEmpty()) ?: return c
        val picked = clipSources[c.id]?.takeIf { it.matches(c) }
        val uri = picked?.src ?: defaultSource(c) ?: return c
        val (s0, s1) = heardOf(c, track, MediaProbe.length(Uri.parse(uri.substringBefore("|g")), null))
        val r = timed(sp.pre, c.speed).let { covering(uri, AfxSnap.chainJson(it), s0, s1, it.any(::remembers)) } ?: return c
        // a file of picked channels is the clip's own sound: nothing more to pick from it
        return if (picked != null) c.copy(item = r.id, sourceIn = (c.sourceIn - r.a).coerceAtLeast(0.0), afx = sp.rest, audioStream = 0, sourceChannels = emptyList(), layoutItem = null, trackAfx = sp.trackRest)
        else c.copy(item = r.id, sourceIn = (c.sourceIn - r.a).coerceAtLeast(0.0), afx = sp.rest, layoutItem = c.layoutItem ?: c.item, trackAfx = sp.trackRest)
    }

    /**
     * The effect card's line for [clip]: null = nothing rendered for it, 0…1 = being worked out, 1 = ready, [FAILED].
     */
    fun statusOf(clip: Long): Float? {
        val key = clipJobs[clip] ?: return null
        return progress[key] ?: 1f
    }

    /**
     * The track's rendered effect's card line: over all its clips – [FAILED] if one failed, else the least worked out
     * (1 = all ready), null = none of its clips rendered.
     */
    fun statusOfTrack(t: TrackSnap): Float? {
        val all = t.clips.mapNotNull { statusOf(it.id) }
        if (all.isEmpty()) return null
        return if (all.any { it == FAILED }) FAILED else all.min()
    }

    /**
     * The files the timeline's clips need and don't have (the clip's id with each). [moved]: told when a clip that has its
     * file was known by another source, or none, until now – what was planned before this played another file for it (the
     * item and clip numbers are each project's own: another project's sound), or its effects live.
     */
    private fun jobsOf(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, project: Int, moved: () -> Unit = {}): List<Pair<Long, Job?>> {
        val q = s.sequence ?: return emptyList()
        val out = ArrayList<Pair<Long, Job?>>()
        for (t in q.audio) for (c0 in t.clips) {
            if (!c0.enabled || !hasRendered(c0, t)) continue
            // a reversed clip renders its reversed file (once that exists)
            val c = if (c0.reverse) Reversals.rewrite(c0, true) else c0
            if (c.reverse || c.hold != null || c.text != null) continue
            val pre = timed(split(c.afx, t.afx)?.pre ?: continue, c.speed)
            val file = uriOf(c.item) ?: continue
            // the clip's own stream and channels (a camera's microphone track): rendered from just those
            val layout = c.layoutItem?.let(uriOf) ?: file
            val pick = AudioChannels.resolve(file, layout, c.audioStream, c.sourceChannels) ?: continue
            val uri = pick.uri
            val before = clipSources[c0.id]?.takeIf { it.matches(c) }?.src ?: defaultSource(c)
            val gen = SourceIds.gen(uri)
            val src = sourceOf(uri, pick.picks, pick.layout, gen)
            synchronized(itemUris) {
                // (another project was opened meanwhile: its numbers stand for other files, see [forgetProject])
                if (project != projects) return@synchronized
                if (c.audioStream == 0 && c.sourceChannels.isEmpty() && pick.picks.isEmpty() && uri == file && pick.layout == null) {
                    itemUris[c.item] = uri.toString()
                    clipSources.remove(c0.id)
                } else clipSources[c0.id] = PickedSource(c, file, layout, uri, gen, src)
            }
            val chain = AfxSnap.chainJson(pre)
            val len = MediaProbe.probe(context, uri)?.duration?.takeIf { it > 0 }
            val (s0, s1) = heardOf(c, t, len)
            val exact = pre.any(::remembers)
            if (covering(src, chain, s0, s1, exact) != null) { if (before != src) moved(); out += c0.id to null; continue }
            val a = if (exact) s0 else (Math.floor((s0 - MARGIN) * 10) / 10).coerceAtLeast(0.0)
            val b = (Math.ceil((s1 + MARGIN) * 10) / 10).let { if (len != null) it.coerceAtMost(len) else it }
            out += c0.id to Job(uri, a, maxOf(b, s1), chain, pick.picks, pick.layout, gen, exact = exact)
        }
        return out
    }

    /** Works out the missing files in the background (playback; the cards show the progress). */
    fun ensure(context: Context, s: Snapshot, uriOf: (Long) -> Uri?) {
        // Removing the final effect needs no worker job, but must supersede a scan already
        // resolving files, including its queued card update. Export has its own await path.
        val (project, scan) = synchronized(itemUris) {
            previewScan++
            projects to previewScan
        }
        val app = context.applicationContext
        if (s.sequence?.audio?.any { t -> t.clips.any { it.enabled && hasRendered(it, t) } } != true) {
            main.post { if (scan == previewScan) clipJobs.clear() }
            synchronized(itemUris) { if (scan == previewScan) wanted = emptySet() }
            return
        }
        worker.execute {
            // (another project was opened while it waited: its numbers stand for other files)
            if (scan != previewScan) return@execute
            dir(app)
            var moved = false
            val jobs = runCatching { jobsOf(app, s, uriOf, project) { moved = true } }.getOrDefault(emptyList())
            // jobsOf may already have resolved a cached source. Even a superseding scan
            // sees the new binding, so it cannot rediscover this change for playback.
            if (moved) main.post { if (project == projects) revision++ }
            val requested = jobs.mapNotNull { it.second?.key }.toSet()
            synchronized(itemUris) {
                if (scan != previewScan) return@execute
                wanted = requested
            }
            val keys = jobs.associate { (clip, j) -> clip to (j?.key ?: READY) }
            val fresh = jobs.mapNotNull { it.second }.distinctBy { it.key }.filter { mayTry(it.key) && queued.putIfAbsent(it.key, Unit) == null }
            main.post {
                if (scan != previewScan) return@post
                clipJobs.keys.retainAll(keys.keys)
                clipJobs.putAll(keys)
                for (j in fresh) if (progress[j.key] == null) progress[j.key] = 0f
                for (k in keys.values) failed[k]?.let { progress[k] = FAILED }
            }
            // The same content key can be needed in the new project too. run checks wanted
            // on the worker before decoding and always releases the queue entry in finally.
            for (j in fresh) worker.execute { run(app, j) }
        }
    }

    /** A clip whose file is there (any key that no job has). */
    private const val READY = "ready"

    /**
     * The export: missing files are made now. One that can't be made plays its effects live (as before). Cancelling
     * lets go at once: the job already running goes on in the background (its file is kept), the ones this call would
     * have run after it are left.
     */
    suspend fun await(context: Context, s: Snapshot, uriOf: (Long) -> Uri?): Boolean = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (s.sequence?.audio?.any { t -> t.clips.any { it.enabled && hasRendered(it, t) } } != true) return@withContext true
        val project = projects
        val done = CompletableDeferred<Boolean>()
        val stop = AtomicBoolean()
        worker.execute {
            var complete = true
            try {
                if (!stop.get()) {
                    dir(app)
                    for (j in jobsOf(app, s, uriOf, project).mapNotNull { it.second }.distinctBy { it.key }) {
                        if (stop.get()) break
                        // a failed one is tried once more (the export would otherwise play the effect live)
                        queued[j.key] = Unit
                        run(app, j, force = true)
                        if (failed.containsKey(j.key)) complete = false
                    }
                }
            } catch (_: Throwable) {
                complete = false
            } finally { done.complete(complete) }
        }
        // waited for without holding a thread, so the export's cancel ends the wait (a blocking wait outlived it)
        try { done.await() } catch (e: CancellationException) { stop.set(true); throw e }
    }

    /** One job (on the worker). */
    private fun run(c: Context, j: Job, force: Boolean = false) {
        val d = dir(c)
        val out = File(d, j.key + ".wav")
        val raw = File(d, j.key + ".raw")
        val job = synchronized(this) { nextJob++ }
        var poll: java.util.concurrent.ScheduledFuture<*>? = null
        try {
            if (!force && j.key !in wanted) { main.post { progress.remove(j.key) }; return }
            if (covering(j.src, j.chain, j.a, j.b, exact = j.exact) != null) {
                failed.remove(j.key)
                failedAt.remove(j.key)
                main.post { progress[j.key] = 1f }
                return
            }
            attempts.incrementAndGet()
            failed.remove(j.key)
            se.gendut.klipp.CrashReport.note("afx render: ${j.uri.lastPathSegment} ${"%.1f".format(j.a)}–${"%.1f".format(j.b)} s")
            main.post { progress[j.key] = 0.02f }
            if (!out.exists()) {
                // (the bridge must take float input: one older than its version 4 would read it as 16 bits)
                if (runCatching { Engine.nativeAfxVersion() }.getOrDefault(0) < 4) error("the engine bridge is older than the app's rendered effects")
                val d = Reversals.decodePcmRange(c, j.uri, j.a, j.b, raw, float32 = true)
                val rate = d.rate; val all = d.channels
                // just the clip's channels (the renderer takes mono or stereo; a whole stream of more channels folded down)
                val channels = when {
                    // (more than two picked: that stream of several, folded down – F04)
                    j.picks.size > 2 -> { pickChannels(raw, all, j.picks, 4); Downmix.rawToStereo(raw, j.layout?.takeIf { it.count == j.picks.size } ?: ChannelLayouts.assumed(j.picks.size)); 2 }
                    j.picks.isNotEmpty() -> { pickChannels(raw, all, j.picks, 4); j.picks.size }
                    // (by where the channels play: the user's layout, the decoder's mask, else the file's or the usual – F15)
                    all > 2 -> { Downmix.rawToStereo(raw, ChannelLayouts.resolve(all, d.mask, j.layout)); 2 }
                    else -> all
                }
                // decoding is the first fifth
                main.post { progress[j.key] = 0.2f }
                poll = ticker.scheduleWithFixedDelay({
                    val p = runCatching { Engine.nativeAfxProgress(job) }.getOrDefault(0f)
                    main.post { if (progress[j.key] != null) progress[j.key] = 0.2f + 0.8f * p }
                }, 150, 150, java.util.concurrent.TimeUnit.MILLISECONDS)
                val err = Engine.nativeAfxRender(j.chain, raw.path, rate, channels, out.path, job)
                if (err != null) error(err)
            }
            add(Rendition(j.src, j.a, j.b, j.chain, out, idOf(j.key)))
            MediaProbe.probe(c, Uri.fromFile(out))
            trim(d)
            save(d)
            failedAt.remove(j.key)
            main.post { progress.remove(j.key); revision++ }
        } catch (e: Throwable) {
            val m = e.message ?: e.javaClass.simpleName
            failed[j.key] = m
            failedAt[j.key] = android.os.SystemClock.elapsedRealtime()
            out.delete()
            se.gendut.klipp.CrashReport.note("afx render error: $m")
            main.post { progress[j.key] = FAILED }
        } finally {
            poll?.cancel(false)
            raw.delete()
            queued.remove(j.key)
        }
    }

    /** Keeps only [picks] of raw PCM ([sampleBytes] a sample: 2 = 16-bit, 4 = float) with [channels] channels, in place. */
    internal fun pickChannels(raw: File, channels: Int, picks: List<Int>, sampleBytes: Int = 2) {
        val tmp = File(raw.path + ".pick")
        val inFrame = sampleBytes * channels
        val outFrame = sampleBytes * picks.size
        val at = picks.map { it.coerceIn(0, channels - 1) * sampleBytes }
        raw.inputStream().buffered(1 shl 16).use { ins ->
            tmp.outputStream().buffered(1 shl 16).use { os ->
                val f = ByteArray(inFrame)
                val o = ByteArray(outFrame)
                while (true) {
                    var n = 0
                    while (n < inFrame) { val r = ins.read(f, n, inFrame - n); if (r < 0) break; n += r }
                    if (n < inFrame) break
                    for ((k, b) in at.withIndex()) System.arraycopy(f, b, o, sampleBytes * k, sampleBytes)
                    os.write(o)
                }
            }
        }
        if (!tmp.renameTo(raw)) { tmp.delete(); error("could not keep the clip's channels") }
    }

    private val ticker = java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "afx-progress").apply { isDaemon = true } }

    private fun idOf(key: String): Long = ID_BASE - key.take(9).toLong(16)

    private fun add(r: Rendition) = synchronized(ready) {
        ready.removeAll { it.id == r.id }
        ready += r
    }

    /** Another project is opened: what its item and clip numbers stood for in the last one is not its files. */
    fun forgetProject() = synchronized(itemUris) {
        projects++
        previewScan++
        itemUris.clear()
        clipSources.clear()
        wanted = emptySet()
        val opened = projects
        if (Looper.myLooper() == Looper.getMainLooper()) clipJobs.clear()
        else main.post { if (opened == projects) clipJobs.clear() }
    }

    /** Beyond [KEEP] files the oldest that no clip on the timeline plays are deleted. */
    private fun trim(d: File) = synchronized(ready) {
        if (ready.size <= KEEP) return@synchronized
        val used = HashSet<Long>()
        // (an item's address as the files name it, with its generation: compared bare it matched none, and a file being
        // played could be the one deleted)
        for (uri in itemUris.values.map { sourceOf(Uri.parse(it), emptyList()) } + clipSources.values.map { it.src }) ready.filter { it.uri == uri }.forEach { used += it.id }
        for (r in ready.toList()) {
            if (ready.size <= KEEP) break
            if (r.id in used) continue
            ready.remove(r)
            r.file.delete()
        }
    }

    // ------------------------------------------------------------------ index on disk

    private fun index(d: File) = File(d, "index.json")

    private fun save(d: File) = synchronized(ready) {
        runCatching {
            val a = JSONArray()
            for (r in ready) a.put(JSONObject().put("uri", r.uri).put("a", r.a).put("b", r.b).put("chain", r.chain).put("file", r.file.name))
            index(d).writeText(a.toString())
        }
    }

    private fun load(d: File) = synchronized(ready) {
        if (ready.isNotEmpty()) return@synchronized
        runCatching {
            val a = JSONArray(index(d).readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val f = File(d, o.getString("file")).takeIf { it.exists() } ?: continue
                add(Rendition(o.getString("uri"), o.getDouble("a"), o.getDouble("b"), o.getString("chain"), f, idOf(f.nameWithoutExtension)))
            }
        }
        // half-written files from a run that was stopped
        d.listFiles()?.filter { it.name.endsWith(".raw") || it.name.endsWith(".part") }?.forEach { it.delete() }
    }

    /** For tests: a finished file for [item]'s source. */
    internal fun putForTest(item: Long, uri: String, a: Double, b: Double, chain: String, file: File): Long {
        itemUris[item] = uri
        val id = idOf(MessageDigest.getInstance("SHA-1").digest("$uri$a$b$chain".toByteArray()).joinToString("") { "%02x".format(it) })
        add(Rendition(sourceOf(Uri.parse(uri), emptyList()), a, b, chain, file, id))
        return id
    }

    internal fun trimForTest(d: File) = trim(d)

    /** Renders started (for tests). */
    internal val attempts = java.util.concurrent.atomic.AtomicInteger()

    internal fun clearForTest() { synchronized(ready) { ready.clear() }; itemUris.clear(); clipSources.clear() }

    /** For tests: [r] on the jobs' thread (to hold it busy). */
    internal fun runOnWorkerForTest(r: Runnable) = worker.execute(r)
}
