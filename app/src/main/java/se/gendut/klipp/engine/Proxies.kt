package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import org.json.JSONObject
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File

/**
 * Proxy files ("optimized media" / cache): heavy files (4K, high frame rate, HDR) are re-encoded in the background
 * into a lighter file with dense keyframes – with the phone's hardware encoder, several times faster than realtime.
 * Playback, scrubbing and preview use the proxy; export always uses the original. Stored in the app's files and
 * reused across projects.
 *
 * Resolution, quality and bit depth are chosen in Settings. 10-bit proxies are HEVC Main10 and go through the
 * floating-point video chain (VideoPipeline) – Auto: 10-bit when the original is 10-bit (or HDR), otherwise 8 (H.264).
 * Each proxy carries its "signature" (resolution-quality-bitdepth): if the settings change it is redone in the
 * background, and the old one is used until the new one is done.
 */
@OptIn(UnstableApi::class)
object Proxies {
    /** Default proxy short side. */
    const val SHORT_SIDE = 1080
    val SIZES = listOf(720, 1080, 1440, 2160)
    /** Quality levels: bitrate factor relative to "Normal" (1080p H.264 12 Mbit/s). */
    private val QUALITY_LABEL_IDS = intArrayOf(R.string.proxies_quality_low, R.string.proxies_quality_normal, R.string.proxies_quality_high, R.string.proxies_quality_very_high)
    val QUALITY_LABELS: List<String> get() = QUALITY_LABEL_IDS.map { Str.t(it) }
    /** English quality names for diagnostics. */
    private val QUALITY_NAMES = listOf("Low", "Normal", "High", "Very high")
    private val QUALITY_FACTOR = floatArrayOf(0.5f, 1f, 2f, 4f)

    /** Use the proxy for playback (saved). */
    var enabled by mutableStateOf(true)
        private set
    /** Proxy short side (pixels). */
    var shortSide by mutableIntStateOf(SHORT_SIDE)
        private set
    /** 0 Low, 1 Normal, 2 High, 3 Very high. */
    var quality by mutableIntStateOf(1)
        private set
    /** 0 = Auto (same as the original), 8 or 10. */
    var bitDepth by mutableIntStateOf(0)
        private set
    /** Incremented when a proxy is done (playback then switches to it). */
    var revision by mutableIntStateOf(0)
        private set
    /** Test runs (bridge): as if a proxy had just been finished – every player's items are set again. */
    fun bumpForTest() { revision++ }
    /** Running/queued: source → percent (−1 = queued). */
    val progress = mutableStateMapOf<String, Int>()
    /** Sources whose transcode failed (not retried in this session). */
    private val failed = HashSet<String>()
    /** HDR sources where the first tone mapping failed – the next attempt uses the other one (VideoPipeline.toneMapMode). */
    private val glTried = HashSet<String>()

    /**
     * A finished proxy and its signature (resolution-quality-bitdepth, an HDR source's tone mapping and colour version).
     * [madeTone]: the tone mapping an HDR proxy was actually made with (Composition.HDR_MODE_*; null: SDR, or not known –
     * made before it was kept) – the other one when the asked one failed on the phone. The signature keeps the asked
     * one, so such a proxy is not made again and again for the difference.
     */
    class Entry(val file: File, val sig: String, val madeTone: Int? = null)

    /** Finished proxy files. Also read from background threads (scrub frames, tracking) – hence thread-safe. */
    private val ready = java.util.concurrent.ConcurrentHashMap<String, Entry>()
    /** Sources already probed (main thread): need no proxy, or probing is in progress – not again. */
    private val checked = HashSet<String>()

    /** A proxy to make: its format ([short], [quality], [depth], headroom) fixed when queued, as its [sig] says. */
    private class Job(val uri: Uri, val hdr: Boolean, val depth: Int, val short: Int, val sig: String, val quality: Int, val tone: Int? = null)

    /** The queued jobs' signatures (tests). */
    internal fun queuedSigs(): List<String> = queue.map { it.sig }

    /**
     * Rises with every format change and every [clear]: a probe or request begun before posts nothing (F104: one begun
     * before a clear queued its proxies after it – made again right after they were deleted).
     */
    private var formatGen = 0
    /** Rises with every [clear] only: a request (signed when it posts – a format change doesn't drop it) begun before posts nothing. */
    private var clearGen = 0

    /**
     * The jobs not yet done are made again in the current format: the running one is stopped (its half file goes), the
     * queued ones are probed and signed anew. They kept the format they were queued in – their file was named for it,
     * the encoder was given the new quality – and the new format came only after another make, or not at all.
     */
    private fun restartPending(context: Context) {
        formatGen++
        val pending = (listOfNotNull(runningJob) + queue).map { it.uri }
        if (pending.isNotEmpty()) se.gendut.klipp.CrashReport.note("proxy format changed: ${pending.size} remade (${runningJob?.uri?.lastPathSegment ?: "none"} stopped)")
        cancelRunning()?.let { j -> File(fileFor(context, j.uri, j.sig).path + ".tmp").delete() }
        queue.clear()
        pending.forEach { progress.remove(key(it)) }
        checked.clear()
        ensure(context, lastMedia)
        // (one asked for directly – a MotionCam develop – isn't in the media list: asked for again)
        val listed = lastMedia.mapTo(HashSet()) { key(it.first) }
        pending.filter { key(it) !in listed }.forEach { request(context, it) }
    }

    private val queue = ArrayDeque<Job>()
    private var running: Transformer? = null
    /** The job [running] makes (put back in the queue if an export stops it, see BackgroundWork). */
    private var runningJob: Job? = null
    private var runningBoost: Perf.Boost? = null
    private var app: Context? = null
    private val main = Handler(Looper.getMainLooper())
    /** The latest list passed to [ensure] (to redo the proxies when the settings change). */
    private var lastMedia: List<Pair<Uri, MediaInfo>> = emptyList()

    private fun dir(c: Context) = File(c.filesDir, "proxies").apply { mkdirs() }
    private fun index(c: Context) = File(dir(c), "index.json")
    /** The source's address and generation ([SourceIds], F08): a proxy of an older file is never found for the new one. */
    private fun key(u: Uri) = u.toString() + "|" + SourceIds.tag(u)
    private fun fileFor(c: Context, u: Uri, sig: String) = File(dir(c), fileName(key(u), sig))

    /**
     * A proxy's file name for source [key] at [sig]: named by a SHA-256 of the source's address. It was the address's
     * String.hashCode and length, and two addresses of the same length can share those (as "Aa" and "BB" do): the
     * second proxy was written over the first and both sources played one video. Files named the old way are still
     * found through the index, which keeps each file's path.
     */
    internal fun fileName(key: String, sig: String): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).joinToString("") { "%02x".format(it) }.take(32)
        return "p_" + h + "_" + sig + (if (headroomOf(sig)) Headroom.SUFFIX else ".mp4")
    }

    /**
     * The index's entries with no file of their own: two sources the old names gave one file. Neither can be trusted –
     * the file holds one of them – so both are made again.
     */
    internal fun shared(entries: Map<String, File>): Set<String> =
        entries.entries.groupBy { it.value.absolutePath }.values.filter { it.size > 1 }.flatten().mapTo(HashSet()) { it.key }

    /** The signature of proxy files from older versions (1080p, 12 Mbit/s H.264, 8-bit). */
    private const val LEGACY_SIG = "1080-1-8"

    /**
     * An HDR proxy's colour handling: raise it when the tone mapping or the chain's colour math a proxy is made with
     * changes – every HDR proxy made before is then made again (in the background, the old one used meanwhile). SDR
     * proxies are not touched by it.
     */
    const val HDR_COLOUR_VERSION = 1

    /**
     * "short-quality-depth", with "h" when the proxy keeps super-whites and sub-blacks ([Headroom]); an HDR source's
     * proxy also "~" + the tone mapping asked for ([tone], Composition.HDR_MODE_*) and [HDR_COLOUR_VERSION]: a proxy made
     * with another tone mapping setting, or before a change of the colour handling, is made again – the preview showed
     * it tone mapped the old way while the export went the new one.
     */
    fun sig(short: Int, quality: Int, depth: Int, headroom: Boolean = Headroom.active, tone: Int? = null) =
        "$short-$quality-$depth" + (if (headroom) "h" else "") + (tone?.let { "~" + toneName(it) + "c" + HDR_COLOUR_VERSION + VideoPipeline.curveTag } ?: "")

    private fun toneName(t: Int) = when (t) {
        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL -> "gl"
        Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC -> "mc"
        else -> "t$t"
    }

    /** The signature's proxy keeps super-whites and sub-blacks ([Headroom]). */
    internal fun headroomOf(sig: String) = sig.substringBefore('~').endsWith("h")

    /** The tone mapping an HDR source's proxy is asked to be made with: the setting's first path. */
    private fun askedTone(hdr: Boolean): Int? = if (hdr) VideoPipeline.toneMapMode(true, false) else null

    private fun prefs(c: Context) = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
        val c = app!!
        // an export goes first, and a preview short of codecs: the job under way stops (done again afterwards), nothing
        // new starts meanwhile
        BackgroundWork.listen { on -> if (on) stopHeld() else next() }
        val p = prefs(c)
        enabled = p.getBoolean("proxies", true)
        shortSide = p.getInt("proxyShort", SHORT_SIDE).takeIf { it in SIZES } ?: SHORT_SIDE
        quality = p.getInt("proxyQuality", 1).coerceIn(0, 3)
        bitDepth = p.getInt("proxyBits", 0).let { if (it == 8 || it == 10) it else 0 }
        runCatching {
            val o = JSONObject(index(c).readText())
            for (k in o.keys()) {
                // older index: just the path
                val e = o.optJSONObject(k)
                val f = File(e?.optString("f") ?: o.getString(k))
                val sg = e?.optString("s")?.ifBlank { null } ?: LEGACY_SIG
                val made = e?.takeIf { it.has("t") }?.optInt("t")
                if (f.exists() && f.length() > 0) ready[k] = Entry(f, sg, made)
            }
            // a file two sources shared (old names): dropped, both made again
            for (k in shared(ready.mapValues { it.value.file })) ready.remove(k)?.file?.delete()
        }
    }

    /** Test builds: proxies on/off for this session only (not saved). */
    fun switchForSession(on: Boolean) { enabled = on; revision++ }

    fun switch(on: Boolean) {
        enabled = on
        app?.let { prefs(it).edit().putBoolean("proxies", on).apply() }
        revision++
    }

    /** New proxy settings: files with a different signature are redone in the background (the old ones are used meanwhile). */
    fun setFormat(context: Context, short: Int = shortSide, quality: Int = this.quality, bits: Int = bitDepth) {
        shortSide = short.takeIf { it in SIZES } ?: SHORT_SIDE
        this.quality = quality.coerceIn(0, 3)
        bitDepth = if (bits == 8 || bits == 10) bits else 0
        prefs(context).edit().putInt("proxyShort", shortSide).putInt("proxyQuality", this.quality).putInt("proxyBits", bitDepth).apply()
        failed.clear()
        restartPending(context)
    }

    /**
     * The HDR tone mapping setting changed (VideoPipeline.setHdrToneMap): HDR proxies made the other way are made again
     * in the background, each first with the new setting's path (the session's failed paths forgotten).
     */
    fun toneMappingChanged(context: Context) {
        glTried.clear()
        restartPending(context)
    }

    /** The decoding changed ([SdrYuvCheck]): proxies with/without headroom are redone in the background. */
    fun decodingChanged(context: Context) {
        restartPending(context)
    }

    // A still lookup can ask videoUri directly, even without observing revision.
    // Pin the table only if something actually finishes during a gesture.
    private var dragging = false
    @Volatile private var pinned: Map<String, Entry>? = null
    internal fun scrub(active: Boolean) {
        dragging = active
        if (active) return
        val old = pinned ?: return
        pinned = null
        val used = ready.values.mapTo(HashSet()) { it.file }
        old.values.forEach { if (it.file !in used) it.file.delete() }
        revision++
    }

    // Do not display a proxy with the previous curve while its replacement is being made.
    // Keep it indexed so normal replacement can reclaim its file.
    private fun usable(uri: Uri): Entry? = (pinned ?: ready)[key(uri)]?.takeIf { e ->
        '~' !in e.sig || e.sig.endsWith("c" + HDR_COLOUR_VERSION + VideoPipeline.curveTag)
    }

    fun hasProxy(uri: Uri): Boolean = usable(uri) != null

    /** Its proxy is queued or being made. */
    fun isPending(uri: Uri): Boolean = progress.containsKey(key(uri))

    /** The file playback should use for the picture. */
    fun videoUri(uri: Uri): Uri = if (enabled) usable(uri)?.let { Uri.fromFile(it.file) } ?: uri else uri

    /** The proxy's short side (pixels) for a source, if there is one (older proxies: 1080). */
    fun proxyShort(uri: Uri): Int? = usable(uri)?.sig?.substringBefore('-')?.toIntOrNull()

    /**
     * Does the file need a proxy? Larger than the proxy short side, high frame rate above 720p, HDR – or a heavy codec
     * ([heavy]: APV/ProRes, no hardware decoder, very high bitrate) at any resolution.
     */
    fun needs(m: MediaInfo, hdr: Boolean = false, heavy: Boolean = false, short: Int = SHORT_SIDE, fps: Double = m.fps): Boolean {
        // (a picture has no proxy: it is a file of Klipp's own at most 4096 px – see Stills)
        if (!m.hasVideo || m.still) return false
        if (heavy) return true
        if (m.width <= 0 || m.height <= 0) return false
        val s = minOf(m.width, m.height)
        return s > short || ((MediaProbe.plausible(fps) ?: 0.0) > 50 && m.width * m.height > 1280 * 720) || (hdr && s >= 720)
    }

    /** The proxy bit depth for a source per the setting (Auto: same as the original; 10 only if some encoder supports Main10). */
    private fun depthFor(context: Context, u: Uri, hdr: Boolean): Int {
        val want = when (bitDepth) { 8 -> 8; 10 -> 10; else -> if (hdr || VideoPipeline.bitDepth(context, u) >= 10) 10 else 8 }
        return if (want == 10 && VideoPipeline.tenBitProfile(MimeTypes.VIDEO_H265) == null) 8 else want
    }

    /**
     * Queue files that need a proxy (those that already exist with the right signature or are in progress are skipped).
     * The files are probed (HDR? bit depth?) on a background thread – never on the main thread.
     */
    fun ensure(context: Context, media: List<Pair<Uri, MediaInfo>>) {
        init(context)
        lastMedia = media
        val todo = media.filter { (u, m) -> val k = key(u); !progress.containsKey(k) && k !in failed && k !in checked && m.hasVideo && !m.still }
        if (todo.isEmpty()) return
        // marked right away: every edit calls ensure – otherwise the same files were probed over and over
        todo.forEach { (u, _) -> checked += key(u) }
        val short = shortSide; val q = quality
        val gen = formatGen
        val begun = dropSerial
        Thread({
            // (a project just imported: thirty files looked at in a row while the first blend mode was tried held its
            // picture back – they wait for it, ten seconds in all at most)
            var patience = PROBE_WAIT_MS
            val picked = todo.mapNotNull { (u, m) ->
                while (BackgroundWork.previewFirst && patience > 0) {
                    val from = android.os.SystemClock.elapsedRealtime()
                    Thread.sleep(minOf(40L, patience))
                    patience -= android.os.SystemClock.elapsedRealtime() - from
                }
                val hdr = Perf.isHdr(context, u) == true
                val codec = Perf.codec(context, u)
                if (codec != null) se.gendut.klipp.CrashReport.note("media ${u.lastPathSegment}: ${codec.mime} ${codec.bitrate?.div(1_000_000)} Mbit/s hw=${codec.hardware} ${VideoPipeline.bitDepth(context, u)}-bit")
                if (!needs(m, hdr, Perf.heavy(codec), short, MediaProbe.probe(context, u)?.fps ?: m.fps)) return@mapNotNull null
                val depth = depthFor(context, u, hdr)
                val target = minOf(short, minOf(m.width, m.height).takeIf { it > 0 } ?: short)
                val tone = askedTone(hdr)
                val sg = sig(short, q, depth, tone = tone)
                if (ready[key(u)]?.sig == sg) null else Job(u, hdr, depth, target, sg, q, tone)
            }
            main.post {
                // (probed for a format that has changed since: the new format's probe queues them)
                if (gen != formatGen) return@post
                for (j in picked) {
                    val k = key(j.uri)
                    if (droppedSince(j.uri, begun)) continue
                    if (ready[k]?.sig == j.sig || progress.containsKey(k) || k in failed) continue
                    progress[k] = -1
                    queue.addLast(j)
                }
                next()
            }
        }, "proxy-probe").apply { isDaemon = true }.start()
    }

    private const val PROBE_WAIT_MS = 10_000L

    /**
     * A file known to need a proxy (a MotionCam develop: 4K, 60 fps, 10-bit) is queued now, without waiting for its
     * media info – a relinked file's info can still be empty when [ensure] runs, and it was then marked as checked and
     * never got a proxy (playback used the 4K original and froze). HDR is asked as [ensure] asks it (Perf.isHdr) and
     * the proxy signed the same way – tone mapping and colour version in its signature, the path used kept with it;
     * until the review of 518 a requested file was always taken as SDR.
     */
    fun request(context: Context, u: Uri) {
        init(context)
        val k = key(u)
        val gen = clearGen
        val format = formatGen
        val begun = dropSerial
        Thread({
            val hdr = Perf.isHdr(context, u) == true
            val depth = depthFor(context, u, hdr)
            main.post {
                if (gen != clearGen || droppedSince(u, begun)) return@post
                // (the format changed while the file was looked at: its depth is worked out again)
                if (format != formatGen) { request(context, u); return@post }
                // (signed on the main thread: the format then, not the one when the thread began)
                val tone = askedTone(hdr)
                val sg = sig(shortSide, quality, depth, tone = tone)
                checked += k
                failed.remove(k)
                if (ready[k]?.sig == sg || progress.containsKey(k)) return@post
                progress[k] = -1
                queue.addLast(Job(u, hdr, depth, shortSide, sg, quality, tone))
                next()
            }
        }, "proxy-request").apply { isDaemon = true }.start()
    }

    /**
     * Proxies wait while MotionCam develops run in the background (they share the file reads, the GPU and the encoder:
     * the develops' decode went from 13 to 21-27 ms a frame with proxies made beside them).
     */
    @Volatile private var held = false
    fun hold(on: Boolean) { held = on; if (!on) main.post { next() } }

    /** Proxy bitrate (bit/s): Normal = 12 Mbit/s at 1080p (H.264), HEVC ≈ 70 %. */
    fun bitrate(short: Int, quality: Int, hevc: Boolean): Int {
        val px = (short.toDouble() / 1080.0).let { it * it }
        val v = 12_000_000.0 * px * QUALITY_FACTOR[quality.coerceIn(0, 3)] * (if (hevc) 0.7 else 1.0)
        return v.toInt().coerceIn(2_000_000, 400_000_000)
    }

    /** Tests: only these sources' proxies are made, the others wait in the queue (null, as in the app: all). */
    private var only: Set<Uri>? = null

    /**
     * Tests (main thread): only [uris]' proxies are made until this is called with null. Another source's job under way
     * goes back first in the queue, as for an export; no job is dropped and no finished file touched.
     */
    internal fun onlyForTest(uris: Set<Uri>?) {
        only = uris
        if (uris != null && runningJob?.let { it.uri !in uris } == true) stopHeld("a test")
        next()
    }

    /** Tests (main thread): where [uri]'s proxy is and what the queue waits for. */
    internal fun waitForTest(uri: Uri): String =
        "${statusOf(uri)}; running ${runningJob?.uri?.lastPathSegment ?: "none"}, place in queue ${queue.indexOfFirst { it.uri == uri }} of ${queue.size}, " +
            "held by export ${BackgroundWork.exporting}, preview ${BackgroundWork.previewFirst}, RAW $held"

    private fun releaseRunning() {
        val boost = runningBoost
        running = null; runningJob = null; runningBoost = null
        boost?.close()
    }

    private fun cancelRunning(): Job? {
        val t = running
        val job = runningJob
        // Detach first. A listener called by cancel must not touch the next job's file.
        releaseRunning()
        t?.let { runCatching { it.cancel() } }
        return job
    }

    private fun stopHeld(why: String = if (BackgroundWork.exporting) "the export" else "the preview") {
        val job = cancelRunning() ?: return
        val c = app
        if (c != null) File(fileFor(c, job.uri, job.sig).path + ".tmp").delete()
        progress[key(job.uri)] = -1
        queue.addFirst(job)
        se.gendut.klipp.CrashReport.note("proxy stopped for $why: ${job.uri.lastPathSegment}")
    }

    private fun next() {
        val c = app ?: return
        if (running != null || BackgroundWork.held || held) return
        // no proxy for a MotionCam quick develop (half size, light enough to play itself) or placeholder: its full
        // develop replaces it in a moment and gets its own. One was started as the hold ended, just before the draft was
        // swapped out, and ran beside the full develop's first playback (a crash in the phone's codec followed)
        var job: Job
        do {
            val o = only
            job = (if (o == null) queue.removeFirstOrNull() else queue.firstOrNull { it.uri in o }?.also { queue.remove(it) }) ?: return
            if (McrawStore.isDraft(c, job.uri) || Placeholder.isPlaceholder(job.uri)) progress.remove(key(job.uri)) else break
        } while (true)
        val u = job.uri
        val k = key(u)
        val out = fileFor(c, u, job.sig)
        val tmp = File(out.path + ".tmp")
        tmp.delete()
        val ten = if (job.depth == 10) VideoPipeline.tenBitProfile(MimeTypes.VIDEO_H265) else null
        val mime = if (ten != null) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val vs = VideoEncoderSettings.Builder()
            .setBitrate(bitrate(job.short, job.quality, ten != null))
            // dense keyframes: every seek (scrub) decodes at most half a second
            .setiFrameIntervalSeconds(0.5f)
        if (ten != null) vs.setEncodingProfileLevel(ten.first, ten.second)
        val enc = DefaultEncoderFactory.Builder(c)
            .setRequestedVideoEncoderSettings(vs.build())
            .setEnableFallback(true)
            .build()
        val item = EditedMediaItem.Builder(MediaItem.fromUri(u))
            .setRemoveAudio(true) // audio plays from the original
            .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(androidx.media3.effect.Presentation.createForShortSide(job.short),
                if (headroomOf(job.sig)) Headroom.encodeEffect() else null)))
            .build()
        // (an HDR source: the asked path, or the other one after it failed here – kept with the proxy, see Entry.madeTone)
        val hdrMode = VideoPipeline.toneMapMode(job.hdr, k in glTried)
        val comp = Composition.Builder(EditedMediaItemSequence.Builder(setOf(androidx.media3.common.C.TRACK_TYPE_VIDEO)).addItem(item).build())
            .setHdrMode(hdrMode)
            .build()
        progress[k] = 0
        se.gendut.klipp.CrashReport.note("proxy starting: ${u.lastPathSegment} hdr=${job.hdr} ${job.short}p ${job.depth}-bit ${mime.substringAfter('/')} quality ${job.quality} (${job.sig})")
        // Snapdragon: the encoding threads on the big cores (see Perf.Boost)
        val boost = Perf.Boost(c)
        val t = Transformer.Builder(c)
            .setAssetLoaderFactory(Perf.assetLoaderFactory(c))
            .setVideoMimeType(mime)
            .setEncoderFactory(enc)
            // floating point in the chain; 10-bit: RGBA_1010102 into the encoder
            .setVideoFrameProcessorFactory(VideoPipeline.processorFactory(ten != null))
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                    if (runningBoost !== boost) return
                    releaseRunning()
                    if (tmp.renameTo(out)) {
                        se.gendut.klipp.CrashReport.note("proxy done: ${u.lastPathSegment} (${job.sig}) ${out.length() shr 20} MB")
                        if (dragging && pinned == null) pinned = ready.toMap()
                        val old = ready[k]
                        ready[k] = Entry(out, job.sig, hdrMode.takeIf { job.hdr })
                        // (the old file only if no other source's entry points at it)
                        if (old != null && pinned?.get(k) !== old && old.file != out && ready.values.none { it.file == old.file }) old.file.delete()
                        save(c)
                        if (!dragging) revision++
                    } else failed += k
                    progress.remove(k)
                    next()
                }

                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    if (runningBoost !== boost) return
                    releaseRunning()
                    se.gendut.klipp.CrashReport.note("proxy error: ${exportException.errorCodeName} ${exportException.message}")
                    tmp.delete()
                    if (job.hdr && k !in glTried) {
                        // HDR: once more with the other tone mapping
                        glTried += k
                        queue.addFirst(job)
                        progress[k] = -1
                        next()
                        return
                    }
                    if (job.depth == 10) {
                        // 10-bit didn't work on the phone: 8-bit (H.264)
                        val j8 = Job(u, job.hdr, 8, job.short, sig(job.sig.substringBefore('-').toInt(), job.quality, 8, headroomOf(job.sig), job.tone), job.quality, job.tone)
                        queue.addFirst(j8)
                        progress[k] = -1
                        next()
                        return
                    }
                    failed += k
                    progress.remove(k)
                    next()
                }
            })
            .build()
        running = t; runningJob = job; runningBoost = boost
        runCatching { t.start(comp, tmp.absolutePath) }.onFailure {
            if (runningBoost !== boost) return
            cancelRunning()
            tmp.delete()
            failed += k; progress.remove(k); next(); return
        }
        val holder = ProgressHolder()
        main.post(object : Runnable {
            override fun run() {
                if (running !== t) return
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) progress[k] = holder.progress
                main.postDelayed(this, 500)
            }
        })
    }

    private fun save(c: Context) {
        runCatching {
            val o = JSONObject()
            ready.forEach { (k, e) -> o.put(k, JSONObject().put("f", e.file.absolutePath).put("s", e.sig).apply { e.madeTone?.let { put("t", it) } }) }
            index(c).writeText(o.toString())
        }
    }

    /** Total size of the proxy files (bytes). */
    fun size(context: Context): Long = dir(context).listFiles()?.filter { it.name.endsWith(".mp4") }?.sumOf { it.length() } ?: 0L

    /** Delete all proxy files (they are recreated when needed). */
    fun clear(context: Context) {
        formatGen++; clearGen++
        cancelRunning()
        queue.clear(); progress.clear(); failed.clear(); checked.clear()
        pinned = null
        ready.clear()
        dir(context).listFiles()?.forEach { it.delete() }
        revision++
    }

    /** Rises with every [clearFor]; [dropped]: the sources it cleared, with its value then (main thread). */
    private var dropSerial = 0
    private val dropped = HashMap<String, Int>()

    /** [u]'s proxy was cleared after a probe or request begun at [begun]: that one queues nothing. */
    private fun droppedSince(u: Uri, begun: Int) = (dropped[u.toString()] ?: 0) > begun

    private val GEN_TAG = Regex("""\|g\d+$""")

    /** The source address a [key] was made from (an older index's key is the address alone). */
    internal fun addressOf(key: String): String = key.replace(GEN_TAG, "")

    /** The size of the finished proxies of [sources] (addresses), any generation. */
    internal fun sizeOf(context: Context, sources: Set<String>): Long {
        init(context)
        return ready.filterKeys { addressOf(it) in sources }.values.map { it.file }.distinct().sumOf { it.length() }
    }

    /**
     * Clears the proxies of [sources] (addresses) only – one project's ([ProjectCaches]): finished ones, the one being
     * made, the queued ones and probes under way. Every other source's proxy, queued job and probe is left as it is.
     * Main thread. A file is deleted only when it lies in the proxy folder and no other source's entry points at it; one
     * that can't be deleted keeps its entry. The bytes freed.
     */
    internal suspend fun clearFor(context: Context, sources: Set<String>): Long {
        init(context)
        fun mine(k: String) = addressOf(k) in sources
        dropSerial++
        for (s in sources) dropped[s] = dropSerial
        runningJob?.takeIf { it.uri.toString() in sources }?.let { j ->
            cancelRunning()
            File(fileFor(context, j.uri, j.sig).path + ".tmp").delete()
        }
        queue.removeAll { it.uri.toString() in sources }
        progress.keys.toList().filter { mine(it) }.forEach { progress.remove(it) }
        failed.removeAll { mine(it) }; checked.removeAll { mine(it) }; glTried.removeAll { mine(it) }
        val gone = HashMap<String, Entry>()
        for (k in ready.keys.toList()) if (mine(k)) ready.remove(k)?.let { gone[k] = it }
        // (a proxy pinned for a drag under way: its file goes too, its source then plays the original)
        val older = pinned?.filterKeys { mine(it) }?.values?.map { it.file }.orEmpty()
        pinned = pinned?.filterKeys { !mine(it) }
        val others = (ready.values + pinned?.values.orEmpty()).mapTo(HashSet()) { it.file.absolutePath }
        // the players leave the files before they go
        if (gone.isNotEmpty() || older.isNotEmpty()) revision++
        var freed = 0L
        val left = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            val home = dir(context).canonicalFile
            for (f in (gone.values.map { it.file } + older).distinct()) {
                if (f.absolutePath in others || runCatching { f.canonicalFile.parentFile }.getOrNull() != home) continue
                val n = f.length()
                if (f.delete()) freed += n
            }
            gone.filterValues { it.file.exists() }
        }
        for ((k, e) in left) ready.putIfAbsent(k, e)
        save(context)
        if (left.isNotEmpty()) revision++
        next()
        return freed
    }

    /** Tests: [uri]'s finished proxy is [file] at [sig] (null: it has none). */
    internal fun putReadyForTest(uri: Uri, file: File, sig: String?, madeTone: Int? = null) {
        if (sig == null) ready.remove(key(uri)) else ready[key(uri)] = Entry(file, sig, madeTone)
    }

    /** Tests: the signature [ensure] signs an [hdr] source's proxy with now (the format and tone mapping set). */
    internal fun sigForTest(hdr: Boolean, depth: Int): String = sig(shortSide, quality, depth, tone = askedTone(hdr))

    /** Tests: [uri]'s finished proxy's entry. */
    internal fun entryForTest(uri: Uri): Entry? = ready[key(uri)]

    /** Tests: the index written as now. */
    internal fun saveForTest(context: Context) = save(context)

    /** Proxy status for a file, for diagnostics. */
    fun statusOf(uri: Uri): String {
        val k = key(uri)
        val e = usable(uri)
        return when {
            progress[k]?.let { it >= 0 } == true -> "creating ${progress[k]} %" + (e?.let { " (previous in use: ${it.sig})" } ?: "")
            progress.containsKey(k) -> "queued" + (e?.let { " (previous in use: ${it.sig})" } ?: "")
            e != null -> (if (enabled) "in use" else "ready but disabled") + " (${e.sig.replace('-', ' ')})" +
                (e.madeTone?.let { m -> if (e.sig.contains("~" + toneName(m))) "" else " – made with ${toneName(m)} tone mapping (the asked one failed)" } ?: "")
            k in failed -> "failed (see the trace report)"
            else -> "none (not needed)"
        }
    }

    fun describe(): String {
        val busy = progress.entries.firstOrNull { it.value >= 0 }
        return "proxy: ${if (enabled) "on" else "off"} ${shortSide}p ${QUALITY_NAMES[quality]} ${if (bitDepth == 0) "Auto" else "$bitDepth-bit"}, ${ready.size} ready" +
            (if (progress.isNotEmpty()) ", ${progress.size} in progress" + (busy?.let { " (${it.value} %)" } ?: "") else "") +
            (if (failed.isNotEmpty()) ", ${failed.size} failed" else "") + "\n"
    }
}
