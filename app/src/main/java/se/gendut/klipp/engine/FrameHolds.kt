package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.security.MessageDigest
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Freeze frames (the engine's frame hold): the held frame as a picture on disk. Media3 cannot stop a video, so playback
 * and export show the picture instead for the whole clip.
 *
 * The picture holds the frame as the moving clip reaches the effects (A15-F23): taken through the video chain playback
 * and the export use ([VideoStill]: the file's own YUV matrix, unclamped, floating point – also an HDR clip's, tone-mapped
 * as the preview and an SDR export tone-map it) and stored with 16 bits per value over −1.5..2.5 ([HoldImage]): super-whites,
 * sub-blacks and saturated colours outside 0..1 are kept, at finer steps than 10-bit video. The players read it back
 * into half floats ([HoldDecoders]), the same values at the same precision as the chain's textures hold the moving
 * frame's. Android's frame grabber (8 bits, clamped) only where the chain gives no frame, and the picture says so.
 *
 * Two pictures: a quick one at the preview's size – from the proxy when there is one – made first so playback has the
 * freeze frame within a moment, and the one from the original at full resolution, which takes its place. The export
 * and the pre-render read only the original's ([fullFile], [await]); one the original can't give stops the export with
 * a message instead of passing the proxy's off as it. Both are made in the background ([ensure]), saved through a part
 * file (a reader never sees half a picture).
 *
 * Memory: a frame is written row by row as it is read (the chain's read is two byte planes – 32 MB for 4K – never a
 * floating-point bitmap); one full picture is made at a time.
 *
 * A picture is made for the way the composition that shows it brings the clip to the effects ([colourOf]): the chain's
 * decoding (floating point, the unclamped YUV read) and, for an HDR clip, the tone mapping that composition runs – the
 * preview's after its first path failed on the phone, the export's fallback attempt. Every caller passes its
 * composition's HDR mode ([file], [fullFile], [ensure], [await]): a picture made one way is never shown for another.
 */
object FrameHolds {
    /** Increments when a picture is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    /** The picture's longest side (like 4K – larger would just cost memory). */
    private const val MAX_SIDE = 4096

    /**
     * The pictures' version, in their names: 3 = the chain's values in 16 bits over −1..2, 4 = over −1.5..2.5 (every
     * value the chain's read gives, see [HoldImage.LO]; 3 cut the brightest saturated blues), 5 = keyed by the decoding
     * and the tone mapping they were made with ([colourOf]; 4 always assumed the first tone mapping), and played live
     * from the picture's own values ([HoldVideos]; 4's videos cut them to −0.07..1.09), 6 = a file's last frame (a
     * transition's handle past a clip's end) read through the chain ([chainFrame]) – 5 took it from Android's frame
     * grabber, 8 bits and the phone's tone mapping; 7 = that frame read up to the time and only from a whole read (6
     * re-read from 1–3 nominal frames earlier and could take an earlier frame after a failed read). Pictures of earlier versions (8-bit PNG made from a clamped copy, a
     * range that cut values, a key without the decoding, a grabbed last frame) and their videos are deleted when the
     * app starts ([clean]) and made again when a timeline needs them.
     */
    internal const val VERSION = 7
    internal const val PREFIX = "h${VERSION}_"
    private const val PART = ".part"

    private val pending = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frame-holds").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** The quick pictures, apart from the full ones (one waiting for a 4K frame doesn't hold the next quick one up). */
    private val quickWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frame-holds-quick").apply { isDaemon = true } }
    private const val QUICK_WAIT_MS = 8000L
    private const val FULL_WAIT_MS = 30_000L
    @Volatile private var dir: File? = null
    private val cleaned = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun dir(c: Context): File = dir ?: File(c.filesDir, "holds").apply { mkdirs() }.also { dir = it }

    fun init(context: Context) {
        val d = File(context.applicationContext.filesDir, "holds").apply { mkdirs() }
        dir = d
        // (once a process: a picture being saved would lose its part file)
        if (cleaned.compareAndSet(false, true)) runCatching { clean(d) }
    }

    /** Pictures of older versions and their videos, and what an interrupted save left. */
    internal fun clean(d: File) {
        d.listFiles()?.forEach { f -> if (!f.name.startsWith(PREFIX) || f.name.endsWith(PART) || f.name.endsWith(".tmp")) f.delete() }
    }

    /** Composition.HDR_MODE_KEEP_HDR: no tone mapping in the composition (an SDR timeline, or every HDR clip from its proxy). */
    private const val KEEP = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR

    /**
     * Klipp's own mode, not Media3's: the HLG export's freeze frame of an ungraded HDR clip – its HLG signal as it is, as
     * the clip itself goes into that export (KlippHlgPass), not tone mapped to SDR and widened back. Its picture holds
     * HLG code values; the export adds no SDR → HLG conversion to it.
     */
    const val HLG = -2

    /**
     * A picture's key: the file (with its generation, F08), the frame's time (ms) and how a composition with [hdrMode]
     * brings the clip to the effects ([colourOf]).
     */
    internal fun key(uri: Uri, sec: Double, hdrMode: Int = KEEP): String =
        // (with the source's generation, F08: a freeze frame of an older file is never shown for the new one)
        MessageDigest.getInstance("SHA-1").digest(("v$VERSION|$uri|${SourceIds.tag(uri)}@${Math.round(sec * 1000)}|" + colourOf(uri, hdrMode)).toByteArray())
            .joinToString("") { "%02x".format(it) }

    /**
     * What a freeze frame of [uri] holds besides the file and the time – whatever changes its values before the effects
     * (A15-F23): the chain's precision (floating-point or 8-bit textures), its YUV read (the file's own matrix unclamped,
     * super-whites and sub-blacks kept – or the driver's), and for an HDR clip the tone mapping of a composition with
     * [hdrMode] ([toneFor]). In the picture's key and in every pre-rendered part made with it (RenderCache.stillKey): a
     * picture made another way is made again, never shown as this one.
     */
    fun colourOf(uri: Uri, hdrMode: Int = KEEP): String =
        "c" + (if (androidx.media3.effect.KlippPrecision.highPrecision) "f" else "8") + (if (androidx.media3.effect.KlippPrecision.sdrYuv) "y" else "") +
            (toneOf(uri, hdrMode)?.let { if (hdrMode == HLG) "|hlg" else "|tm$it" } ?: "")

    /**
     * The tone mapping an HDR clip's freeze frame is made with in a composition with [hdrMode]: the composition's own when
     * it tone-maps (the first path, or the other one after it failed – the preview's hdrCodecFailed, the export's
     * fallback attempt); one that keeps HDR (the preview's HDR clips all from their proxies) shows it tone-mapped the
     * first way.
     */
    fun toneFor(hdrMode: Int): Int = when (hdrMode) {
        androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL,
        androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC -> hdrMode
        else -> VideoPipeline.toneMapMode(true, false)
    }

    /** The tone mapping [uri]'s picture is made with in a composition with [hdrMode] (null: SDR, or not known yet). */
    private fun toneOf(uri: Uri, hdrMode: Int): Int? = if (Perf.cachedHdr(uri) == true) toneFor(hdrMode) else null

    private fun fullName(k: String) = "$PREFIX$k.png"
    private fun quickName(k: String) = "$PREFIX$k.q.png"
    private fun ready(f: File) = f.exists() && f.length() > 0

    internal fun fullFor(uri: Uri, sec: Double, hdrMode: Int = KEEP): File? = dir?.let { File(it, fullName(key(uri, sec, hdrMode))) }
    internal fun quickFor(uri: Uri, sec: Double, hdrMode: Int = KEEP): File? = dir?.let { File(it, quickName(key(uri, sec, hdrMode))) }

    private val sizes = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** The picture's short side (for the preview's downscaling and the film's sizes). */
    fun shortSide(f: File): Int? = sizes.getOrPut(f.path) {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth > 0 && o.outHeight > 0) minOf(o.outWidth, o.outHeight) else 0
    }.takeIf { it > 0 }

    /**
     * The picture for [uri] at [sec] for playback in a composition with [hdrMode]: the full one, else the quick one
     * meanwhile (null: none yet).
     */
    fun file(uri: Uri, sec: Double, hdrMode: Int = KEEP): File? {
        val d = dir ?: return null
        val k = key(uri, sec, hdrMode)
        return File(d, fullName(k)).takeIf(::ready) ?: File(d, quickName(k)).takeIf(::ready)
    }

    /**
     * The export's and the pre-render's picture in a composition with [hdrMode]: only the one from the original at full
     * size (null: not made yet).
     */
    fun fullFile(uri: Uri, sec: Double, hdrMode: Int = KEEP): File? {
        val d = dir ?: return null
        return File(d, fullName(key(uri, sec, hdrMode))).takeIf(::ready)
    }

    /** The quick picture's longest side (the preview plays at most this size). */
    private const val QUICK_SIDE = 1920

    /**
     * Full pictures that could not be taken from the original: not tried again by [ensure] (a failure used to bump
     * [revision] as well: playback was rebuilt, asked again, failed again – with APV originals about 70 times a second
     * until Android killed the app for "too many binders"). The export's [await] tries again.
     */
    private val failed: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** Quick pictures tried, by key and source (a proxy that comes later is tried too). */
    private val quickTried: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** The proxy of [uri], if there is one (tests replace it). */
    internal var proxyOf: (Uri) -> Uri? = { u -> Proxies.videoUri(u).takeIf { it != u } }

    /** Make the missing pictures for a composition with [hdrMode], in the background. */
    fun ensure(context: Context, holds: Collection<Pair<Uri, Double>>, hdrMode: Int = KEEP) {
        val app = context.applicationContext
        val d = dir(app)
        for ((uri, sec) in holds) {
            val k = key(uri, sec, hdrMode)
            val full = File(d, fullName(k))
            // (the quick one is no longer read: this is called before playback builds again)
            if (ready(full)) { dropQuick(d, k); continue }
            val proxy = proxyOf(uri)
            // first a quick one (the proxy, the preview's size), so playback has the freeze frame at once
            val quick = File(d, quickName(k))
            if (!ready(quick) && quickTried.add("$k|${proxy ?: uri}")) quickWorker.execute {
                val ok = runCatching { extractQuick(app, proxy ?: uri, proxy != null, sec, quick, hdrMode) }
                    .onFailure { se.gendut.klipp.CrashReport.note("freeze frame (quick): ${it.message}") }.isSuccess
                if (ok && !ready(full)) main.post { revision++ }
            }
            if (k in failed) continue
            synchronized(pending) { if (!pending.add(k)) continue }
            worker.execute {
                val ok = runCatching { extractFull(app, uri, sec, full, hdrMode) }
                    .onFailure { if (failed.add(k)) se.gendut.klipp.CrashReport.note("freeze frame: ${it.message}") }
                    .isSuccess
                synchronized(pending) { pending.remove(k) }
                if (ok) main.post { revision++ }
            }
        }
    }

    /**
     * All full pictures for a composition with [hdrMode] (the export – each attempt with its own tone mapping –, the
     * pre-render): missing ones are taken from the original now. One the original can't give is an error – never the
     * proxy's picture in its place.
     */
    suspend fun await(context: Context, holds: Collection<Pair<Uri, Double>>, hdrMode: Int = KEEP) = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val d = dir(app)
        for ((uri, sec) in holds) {
            val k = key(uri, sec, hdrMode)
            val f = File(d, fullName(k))
            if (ready(f)) continue
            try {
                extractFull(app, uri, sec, f, hdrMode)
                failed.remove(k)
            } catch (e: Exception) {
                se.gendut.klipp.CrashReport.note("freeze frame for the export: ${uri.lastPathSegment} at $sec s (${e.message})")
                throw IllegalStateException(Str.t(R.string.holds_original_failed, uri.lastPathSegment ?: uri.toString(), sec), e)
            }
        }
    }

    /** The quick picture of key [k] and the videos made of it (the full one has taken its place). */
    private fun dropQuick(d: File, k: String) {
        val base = "$PREFIX$k.q"
        d.listFiles { f -> f.name.startsWith(base) }?.forEach { it.delete() }
    }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockOf(out: File): Any = locks.getOrPut(out.path) { Any() }

    /** The full picture: from the original only, at full size (an HDR clip tone-mapped as a composition with [hdrMode] does). */
    private fun extractFull(c: Context, uri: Uri, sec: Double, out: File, hdrMode: Int) = synchronized(lockOf(out)) {
        // the background extraction and a render's/the export's await can ask for the same picture at once
        if (ready(out)) return@synchronized
        store(take(c, uri, sec, MAX_SIDE, FULL_WAIT_MS, hdrMode), out)
    }

    /** The quick picture: from [source] (the proxy when [fromProxy], marked so), at the preview's size. */
    private fun extractQuick(c: Context, source: Uri, fromProxy: Boolean, sec: Double, out: File, hdrMode: Int) = synchronized(lockOf(out)) {
        if (ready(out)) return@synchronized
        val p = take(c, source, sec, QUICK_SIDE, QUICK_WAIT_MS, hdrMode)
        store(if (fromProxy) p.marked(HoldImage.FROM_PROXY) else p, out)
    }

    /**
     * The freeze frames in a timeline: (file, source time) – freeze-frame clips and the transitions' padding where a clip's
     * file runs out (first/last frame, see LayerPlanner.handleSegs).
     */
    fun holdsOf(s: Snapshot, uriOf: (Long) -> Uri?): List<Pair<Uri, Double>> {
        val q = s.sequence ?: return emptyList()
        val holds = q.video.flatMap { it.clips }.mapNotNull { c -> c.hold?.let { h -> uriOf(c.item)?.let { it to h } } }
        // same lengths as playback's plan (Playback.buildPlayable)
        val durs = s.media.associate { it.id to it.duration.takeIf { d -> d > 0 } }
        val plan = runCatching { LayerPlanner.plan(s) { MediaProbe.length(uriOf(it), durs[it]) } }.getOrNull()
        val handles = LayerPlanner.stillsOf(plan).mapNotNull { (item, sec) -> uriOf(item)?.let { it to sec } }
        return (holds + handles).distinct()
    }

    // ------------------------------------------------------------------------------------------- taking and storing

    /** A frame taken, before it is stored: what it holds ([info]) and its rows' 16-bit samples ([HoldImage.write]). */
    internal class Picture(val info: HoldImage.Info, val release: () -> Unit = {}, val rows: (y: Int, dst: IntArray) -> Unit) {
        fun marked(flag: Int) = Picture(info.copy(flags = info.flags or flag), release, rows)
    }

    /** The chain's read ([VideoStill.Frame]) as a picture: its samples as they are (same 16 bits over the same range). */
    internal fun pictureOf(f: VideoStill.Frame, flags: Int = HoldImage.FROM_CHAIN, toneMap: Int = 0): Picture =
        Picture(HoldImage.Info(f.width, f.height, flags, toneMap)) { y, dst ->
            for (x in 0 until f.width) {
                for (c in 0 until 3) dst[x * 4 + c] = f.sample(x, y, c)
                // (a decoded video frame is opaque)
                dst[x * 4 + 3] = 65535
            }
        }

    /** Android's frame grabber's picture (8 bits, clamped – only where the chain gave no frame). */
    private fun pictureOf(b: Bitmap, flags: Int): Picture {
        val px = IntArray(b.width)
        return Picture(HoldImage.Info(b.width, b.height, flags or HoldImage.FROM_GRABBER), release = { b.recycle() }) { y, dst ->
            b.getPixels(px, 0, b.width, 0, y, b.width, 1)
            for (x in 0 until b.width) {
                val p = px[x]
                dst[x * 4] = HoldImage.sample(((p shr 16) and 255) / 255f)
                dst[x * 4 + 1] = HoldImage.sample(((p shr 8) and 255) / 255f)
                dst[x * 4 + 2] = HoldImage.sample((p and 255) / 255f)
                dst[x * 4 + 3] = ((p ushr 24) and 255) * 257
            }
        }
    }

    /**
     * Where frames come from (tests replace it): null = [take]'s own way. Its last argument is the HDR mode of the
     * composition the picture is made for (see [toneFor]).
     */
    internal var taker: ((Context, Uri, Double, Int, Long, Int) -> Picture)? = null

    /** Test builds (the bridge): pictures taken from now on come from Android's frame grabber, as when the chain fails. */
    @Volatile var grabberForTest = false
    /** Test builds: freeze frames read only the second way (the last frame up to the time, [chainFrame]) – to compare it with the first. */
    @Volatile var upToForTest = false

    /**
     * The frame at [sec] (closest, as the player shows it), at most [side] pixels: through the video chain ([VideoStill],
     * waiting at most [waitMs]) – an HDR file tone-mapped as a composition with [hdrMode] does it ([toneFor]) – else
     * Android's frame grabber.
     */
    private fun take(c: Context, uri: Uri, sec: Double, side: Int, waitMs: Long, hdrMode: Int): Picture {
        taker?.let { return it(c, uri, sec, side, waitMs, hdrMode) }
        val hdr = Perf.isHdr(c, uri) == true
        // (HLG: the HDR file decoded as HDR – the GPU's tone mapping path, which the marker then skips)
        val hlg = hdr && hdrMode == HLG
        val tone = if (hlg) androidx.media3.transformer.Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL else if (hdr) toneFor(hdrMode) else KEEP
        val read = { upTo: Boolean -> VideoStill.grabFrame(c, uri, sec, side, waitMs, tone, hlg = hlg, upTo = upTo) }
        (if (grabberForTest) null else if (upToForTest) read(true) else chainFrame(read))?.let { f ->
            return pictureOf(f, HoldImage.FROM_CHAIN or (if (hdr && !hlg) HoldImage.TONE_MAPPED else 0), if (hdr && !hlg) tone else 0)
        }
        se.gendut.klipp.CrashReport.note("freeze frame: no frame from the video chain for ${uri.lastPathSegment} at $sec s – Android's frame grabber (8 bits)")
        val r = MediaMetadataRetriever()
        try {
            r.setSource(c, uri)
            var bmp = Headroom.fix(uri, r.getFrameAtTime((sec * 1_000_000).toLong(), MediaMetadataRetriever.OPTION_CLOSEST)) ?: error("no frame at $sec s")
            val longest = maxOf(bmp.width, bmp.height)
            if (longest > side) {
                val k = side.toFloat() / longest
                bmp = Bitmap.createScaledBitmap(bmp, Math.round(bmp.width * k), Math.round(bmp.height * k), true)
            }
            if (bmp.config != Bitmap.Config.ARGB_8888) bmp = bmp.copy(Bitmap.Config.ARGB_8888, false)
            // (an HDR file's frame: tone-mapped by Android; the HLG export's picture holds HLG code values: BT.2408)
            if (hlg) bmp = SdrHlg.bitmap(bmp)
            return pictureOf(bmp, if (hdr) HoldImage.TONE_MAPPED else 0)
        } finally {
            r.release()
        }
    }

    /**
     * The chain's frame for a freeze picture: the first frame from the time on (1 ms early, as playback), else the last
     * frame before the time + 1 ms ([VideoStill.grabFrame] upTo: the same 1 ms). A transition's handle past a clip's end holds the file's last frame (Layers: the
     * file's length less 1 ms), which starts before the time asked: the first read finds no frame there, and the picture
     * used to come from Android's frame grabber (8 bits, the phone's tone mapping) – in the HLG export a dissolve out of
     * an HDR clip dimmed by up to a fifth of the signal (measured 2026-12-18, test 518). The second read goes through
     * the frames up to the time and is taken only when it got to the end, so a read cut short (a timeout, an error) is
     * no frame, never an earlier one (review of 518: 518 read again from 1–3 nominal frames earlier and took what came).
     */
    internal fun chainFrame(read: (upTo: Boolean) -> VideoStill.Frame?): VideoStill.Frame? = read(false) ?: read(true)

    /**
     * Stores [p] in [out]: written to a part file of its own (two extractions of the same picture shared one temporary
     * file once, and the second's rename failed) and renamed when whole.
     */
    internal fun store(p: Picture, out: File) {
        val part = File.createTempFile(out.name, PART, out.parentFile)
        try {
            part.outputStream().buffered(1 shl 16).use { HoldImage.write(it, p.info, p.rows) }
            if (!part.renameTo(out) && !ready(out)) error("could not save the freeze frame")
        } finally {
            part.delete()
            p.release()
        }
    }

    /** [store] for the chain's read [f]. */
    internal fun storeChain(f: VideoStill.Frame, out: File, flags: Int = HoldImage.FROM_CHAIN, toneMap: Int = 0) = store(pictureOf(f, flags, toneMap), out)

    /** For the playback summary: how many pictures there are, and the latest one read. */
    fun describe(): String {
        val files = dir?.listFiles().orEmpty()
        val full = files.count { it.name.startsWith(PREFIX) && it.name.endsWith(".png") && !it.name.endsWith(".q.png") }
        val quick = files.count { it.name.startsWith(PREFIX) && it.name.endsWith(".q.png") }
        val range = HoldBitmaps.lastRange?.let { (lo, hi) -> ", the latest read %.3f…%.3f".format(java.util.Locale.ROOT, lo, hi) } ?: ""
        return "freeze frames: $full full, $quick quick (v$VERSION: 16-bit values over ${HoldImage.LO}…${HoldImage.HI}, read in half floats$range)\n"
    }
}
