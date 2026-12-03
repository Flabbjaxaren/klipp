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
import java.io.File
import java.security.MessageDigest

/**
 * Freeze frames (the engine's frame hold): the held frame as an image on disk. Media3 cannot stop a video, so playback
 * and export show the image instead for the whole clip.
 *
 * The frame is taken through the video chain playback uses ([VideoStill]: the file's own YUV matrix), so it has the
 * clip's colours – Android's frame grabber decoded some files otherwise (a RAW develop in BT.2020 came out with too
 * little blue); the grabber only where the chain can't (HDR, a phone without it). Two images: a quick one at the
 * preview's size from the proxy, made first so playback has the freeze frame within a moment (it was a black gap until
 * the full-resolution image was done), and the one from the original at full resolution, which takes its place and is
 * what the export uses ([await]). Both are made in the background ([ensure]).
 */
object FrameHolds {
    /** Increments when an image is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    /** The image's longest side (like 4K – larger would just cost memory). */
    private const val MAX_SIDE = 4096

    private val pending = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frame-holds").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    /** The quick images, apart from the full ones (one waiting for a 4K frame doesn't hold the next quick one up). */
    private val quickWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frame-holds-quick").apply { isDaemon = true } }
    private const val QUICK_WAIT_MS = 8000L
    private const val FULL_WAIT_MS = 30_000L
    @Volatile private var dir: File? = null

    private fun dir(c: Context): File = dir ?: File(c.filesDir, "holds").apply { mkdirs() }.also { dir = it }

    // (v2: through the video chain – images made before from the frame grabber are made again)
    private fun key(uri: Uri, sec: Double): String =
        MessageDigest.getInstance("SHA-1").digest("v2|$uri@${Math.round(sec * 1000)}".toByteArray()).joinToString("") { "%02x".format(it) }

    fun init(context: Context) { dir(context.applicationContext) }

    private val sizes = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** The image's short side (for the preview's downscaling). */
    fun shortSide(f: File): Int? = sizes.getOrPut(f.path) {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(f.path, o)
        if (o.outWidth > 0 && o.outHeight > 0) minOf(o.outWidth, o.outHeight) else 0
    }.takeIf { it > 0 }

    /** The image for [uri] at [sec] for playback: the full one, else the quick one, if ready (otherwise null). */
    fun file(uri: Uri, sec: Double): File? {
        val d = dir ?: return null
        val k = key(uri, sec)
        return File(d, "$k.png").takeIf { it.exists() && it.length() > 0 } ?: File(d, "$k.q.png").takeIf { it.exists() && it.length() > 0 }
    }

    /** The quick image's longest side (the preview plays at most this size). */
    private const val QUICK_SIDE = 1920

    /**
     * Images that could not be extracted: key → whether the proxy was tried too. Tried again only once a proxy exists that
     * wasn't tried. (A failure used to bump [revision] as well: playback was rebuilt, asked again, failed again – with APV
     * originals, which MediaMetadataRetriever can't decode, about 70 times a second until Android killed the app for "too
     * many binders"; the whip between two whole APV clips showed without its freeze frames meanwhile.)
     */
    private val failed = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /** Extract the missing images, in the background. */
    fun ensure(context: Context, holds: Collection<Pair<Uri, Double>>) {
        val app = context.applicationContext
        val d = dir(app)
        for ((uri, sec) in holds) {
            val k = key(uri, sec)
            if (File(d, "$k.png").exists()) continue
            val proxy = Proxies.videoUri(uri).takeIf { it != uri }
            val triedProxy = failed[k]
            if (triedProxy != null && (triedProxy || proxy == null)) continue
            synchronized(pending) { if (!pending.add(k)) continue }
            // first a quick one (the proxy, the preview's size), so playback has the freeze frame at once
            val quick = File(d, "$k.q.png")
            if (!quick.exists()) quickWorker.execute {
                val ok = runCatching { synchronized(lockOf(quick)) { if (!quick.exists()) extract(app, proxy ?: uri, sec, quick, QUICK_SIDE, QUICK_WAIT_MS) } }
                    .onFailure { se.gendut.klipp.CrashReport.note("freeze frame (quick): ${it.message}") }.isSuccess
                if (ok && !File(d, "$k.png").exists()) main.post { revision++ }
            }
            worker.execute {
                val ok = runCatching { extractAny(app, uri, proxy, sec, File(d, "$k.png")) }
                    .onFailure { if (failed.put(k, proxy != null) == null) se.gendut.klipp.CrashReport.note("freeze frame: ${it.message}") }
                    .isSuccess
                if (ok) { failed.remove(k); quick.delete() }
                synchronized(pending) { pending.remove(k) }
                if (ok) main.post { revision++ }
            }
        }
    }

    /** All images (the export): missing ones are extracted now. */
    suspend fun await(context: Context, holds: Collection<Pair<Uri, Double>>) = withContext(Dispatchers.IO) {
        val d = dir(context.applicationContext)
        for ((uri, sec) in holds) {
            val f = File(d, key(uri, sec) + ".png")
            if (!f.exists() || f.length() == 0L) extractAny(context.applicationContext, uri, Proxies.videoUri(uri).takeIf { it != uri }, sec, f)
        }
    }

    /**
     * From the original, or else from its proxy: MediaMetadataRetriever can't decode every codec the players can (APV) –
     * the proxy (HEVC, same timing) then gives the frame at the proxy's size.
     */
    private fun extractAny(c: Context, uri: Uri, proxy: Uri?, sec: Double, out: File) = synchronized(lockOf(out)) {
        // the background extraction and a render's/the export's await can ask for the same image at once
        if (out.exists() && out.length() > 0) return@synchronized
        try {
            extract(c, uri, sec, out)
        } catch (e: Exception) {
            if (proxy == null) throw e
            se.gendut.klipp.CrashReport.note("freeze frame from the proxy: ${uri.lastPathSegment} at $sec s (${e.message})")
            extract(c, proxy, sec, out)
        }
    }

    private val locks = java.util.concurrent.ConcurrentHashMap<String, Any>()
    private fun lockOf(out: File): Any = locks.getOrPut(out.path) { Any() }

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

    /**
     * The frame at [sec] (closest, as the player shows it), at most [side] pixels → PNG: through the video chain when it
     * can ([VideoStill], waiting at most [waitMs]), else Android's frame grabber.
     */
    private fun extract(c: Context, uri: Uri, sec: Double, out: File, side: Int = MAX_SIDE, waitMs: Long = FULL_WAIT_MS) {
        val chain = if (VideoStill.usable(c, uri)) VideoStill.grab(c, uri, sec, side, waitMs)?.let { f ->
            // (the chain's extended-range floats in 8 bits, as the image is read by playback)
            f.copy(Bitmap.Config.ARGB_8888, false).also { if (it !== f) f.recycle() }
        } else null
        if (chain != null) { save(chain, out); return }
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(c, uri)
            var bmp = Headroom.fix(uri, r.getFrameAtTime((sec * 1_000_000).toLong(), MediaMetadataRetriever.OPTION_CLOSEST)) ?: error("no frame at $sec s")
            val longest = maxOf(bmp.width, bmp.height)
            if (longest > side) {
                val k = side.toFloat() / longest
                bmp = Bitmap.createScaledBitmap(bmp, Math.round(bmp.width * k), Math.round(bmp.height * k), true)
            }
            save(bmp, out)
        } finally {
            r.release()
        }
    }

    private fun save(bmp: Bitmap, out: File) {
        // a temporary file of its own: two extractions of the same image shared one, and the second's rename failed
        // ("could not save the freeze frame" – it took the app down from a transition's automatic pre-render)
        val tmp = File.createTempFile(out.name, ".tmp", out.parentFile)
        try {
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!tmp.renameTo(out) && !(out.exists() && out.length() > 0)) error("could not save the freeze frame")
        } finally {
            tmp.delete()
        }
    }
}
