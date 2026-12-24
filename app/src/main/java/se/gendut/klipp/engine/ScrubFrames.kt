package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.media.Image
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Scrub frames: small images (long side [SIZE] px, [PER_SEC] per second) from each clip, decoded once in the
 * background (hardware decoder, sequentially – no seeks) and stored as JPEG in the app's cache.
 *
 * While the finger drags, a low-res image is shown straight
 * from the cache – never black, no waiting for the decoder – and the exact full-resolution frame when the finger
 * rests or lifts. Without a cache (yet) the nearest keyframe is used as before.
 */
object ScrubFrames {
    const val SIZE = 640
    const val PER_SEC = 6
    /** Files longer than this aren't built (it takes too long; keyframes will have to do). */
    private const val MAX_SEC = 30 * 60
    private const val MAX_DISK = 400L * 1024 * 1024

    private var root: File? = null
    /** Per file: time (ms) → exists on disk. */
    private val index = ConcurrentHashMap<String, ConcurrentSkipListMap<Long, Boolean>>()
    private val done = ConcurrentHashMap.newKeySet<String>()
    /**
     * Files that could not be built (HDR without a proxy, too long, broken): the key is the source + the decoded file,
     * so they are retried only once a proxy exists – not on every scrub.
     */
    private val skipped = ConcurrentHashMap.newKeySet<String>()
    /** Playback is running: building waits (the decoder is needed for the picture being played). */
    @Volatile var paused = false
    private fun waits() = paused || BackgroundWork.previewFirst
    /** Ends a decode that is to go on later ([build]). */
    private class LetGo : Exception()
    private val building = ConcurrentHashMap<String, Job>()
    /** Scrub frames whose file couldn't be read (missing, damaged). */
    private val unreadable = ConcurrentHashMap.newKeySet<String>()
    private val memory = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 32
    }
    private val builder = Executors.newSingleThreadExecutor { r -> Thread(r, "scrub-build").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }.asCoroutineDispatcher()
    private val reader = Executors.newSingleThreadExecutor { r -> Thread(r, "scrub-read").apply { isDaemon = true } }.asCoroutineDispatcher()
    /** Prefetching on its own thread: the frame under the finger (reader) never waits behind it. */
    private val prefetcher = Executors.newSingleThreadExecutor { r -> Thread(r, "scrub-prefetch").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }.asCoroutineDispatcher()
    private val scope = CoroutineScope(SupervisorJob())

    /**
     * The folder name of [key]'s frames. It was the key's String.hashCode and length, which two addresses can share:
     * the second file was shown the first one's frames (or its build filled the first one's folder with its own).
     */
    internal fun dirName(key: String) = PREFIX + CacheNames.id(key)
    private const val PREFIX = "s2_"
    private fun dirOf(key: String) = File(root, dirName(key))

    /**
     * What [media]'s frames are kept under, on disk and in memory: its address and generation. Building and looking up
     * must ask the same way: the lookup went by the address alone, found nothing, and every scrub waited for the decoder.
     */
    internal fun keyOf(media: Uri) = media.toString() + "|" + SourceIds.tag(media)

    /** The file in a folder that names whose frames they are (written before the first frame). */
    private const val KEY_FILE = "key"

    fun init(context: Context) {
        if (root != null) return
        root = File(context.cacheDir, "scrub").apply { mkdirs() }
        // (on the builder thread: every build and index read waits behind it)
        scope.launch(builder) { sweep(); trim() }
    }

    /** Uses [dir] as the cache (tests: each has its own cache folder) and forgets what was read from the one before. */
    internal fun useRoot(dir: File) { root = dir; index.clear(); done.clear() }

    /** Whether [key]'s frames are all built (read from the folder by [indexOf]). */
    internal fun isDone(key: String) = key in done

    /** Drop earlier sizes and the original hash-code folders. */
    internal fun sweep() {
        root?.listFiles()?.forEach { if (it.isDirectory && !it.name.startsWith(PREFIX)) it.deleteRecursively() }
    }

    /** Delete old files' frames when the cache gets too big (least recently used first). */
    private fun trim() {
        val dirs = root?.listFiles()?.filter { it.isDirectory } ?: return
        var total = dirs.sumOf { d -> d.listFiles()?.sumOf { it.length() } ?: 0L }
        for (d in dirs.sortedBy { it.lastModified() }) {
            if (total <= MAX_DISK) break
            total -= d.listFiles()?.sumOf { it.length() } ?: 0L
            d.deleteRecursively()
        }
    }

    internal fun indexOf(key: String): ConcurrentSkipListMap<Long, Boolean> = index.getOrPut(key) {
        ConcurrentSkipListMap<Long, Boolean>().also { m ->
            val d = dirOf(key)
            if (!d.exists()) return@also
            // a folder that doesn't say it is this key's (another key's, or not readable) is emptied and built again
            if (runCatching { File(d, KEY_FILE).readText() }.getOrNull() != key) { d.deleteRecursively(); return@also }
            d.listFiles()?.forEach { f -> f.nameWithoutExtension.toLongOrNull()?.let { m[it] = true } }
            if (File(d, "klar").exists()) done += key
        }
    }

    /**
     * Build the scrub frames for [media] in the background if they don't already exist (one file at a time, lowest
     * priority). Decodes from the proxy when there is one (light 1080p), otherwise the original.
     */
    fun ensure(context: Context, media: Uri) {
        init(context)
        // (with the source's generation, F08: frames of an older file are never shown for the new one)
        val key = keyOf(media)
        if (key in done || building.containsKey(key)) return
        val attempt = key + "|" + Proxies.videoUri(media)
        if (attempt in skipped) return
        building[key] = scope.launch(builder) {
            try {
                // the directory is read here (background thread), not on the caller's thread
                indexOf(key)
                if (key !in done && !build(context, media, key)) skipped += attempt
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                skipped += attempt
            } finally {
                building.remove(key)
            }
        }
    }

    /** Builds the scrub frames; false = the file can't be built (then keyframes will have to do). */
    private suspend fun build(context: Context, media: Uri, key: String): Boolean {
        if (key in done) return true
        val src = Proxies.videoUri(media)
        val v = WindowTracker.open(context, src)
        try {
            // HDR (PQ/HLG) would look washed out without tone mapping – keyframes will have to do there
            if (Perf.hdrFormat(v.format)) return false
            val durUs = if (v.format.containsKey(android.media.MediaFormat.KEY_DURATION)) v.format.getLong(android.media.MediaFormat.KEY_DURATION) else -1L
            val dur = if (durUs > 0) durUs / 1e6 else return false
            if (dur > MAX_SEC) return false
            // (read first: a folder that isn't this key's is emptied before this build writes into it)
            val m = indexOf(key)
            val d = dirOf(key).apply { mkdirs(); setLastModified(System.currentTimeMillis()) }
            // whose frames these are, before the first one: a build stopped halfway is still recognised as this key's
            val kf = File(d, KEY_FILE)
            if (!kf.exists()) kf.writeText(key)
            val step = 1.0 / PER_SEC
            val yuv = Yuv.of(v.format)
            var next = 0.0
            // during playback building waits (the decoder and CPU are needed for the picture being played) – without its
            // decoder: it waited in the middle of a frame and kept one through the whole playback, and the phone took one
            // back from the players (F0928). Then on from the frame it had come to
            var from = 0.0
            while (true) {
                while (waits()) kotlinx.coroutines.delay(200)
                try {
                    WindowTracker.decode(v, from, dur) { pts, img ->
                        if (waits()) throw LetGo()
                        from = pts
                        if (pts + 1e-4 < next) return@decode
                        next = (Math.floor(pts / step + 1e-6) + 1) * step
                        val ms = Math.round(pts * 1e6) / 1000 // FilmGl seeds with truncated milliseconds
                        if (m.containsKey(ms)) return@decode
                        val bmp = Headroom.fix(src, small(img, v.rotation, yuv)) ?: return@decode
                        val f = File(d, "$ms.jpg")
                        val tmp = File(d, "$ms.tmp")
                        tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
                        bmp.recycle()
                        if (tmp.renameTo(f)) m[ms] = true
                    }
                    break
                } catch (_: LetGo) {
                }
            }
            File(d, "klar").createNewFile()
            done += key
            return true
        } finally {
            v.ex.release()
        }
    }

    /** YUV → RGB conversion per the file's color standard and range (BT.709/BT.601/BT.2020, limited/full). */
    internal class Yuv(val full: Boolean, val rv: Float, val gu: Float, val gv: Float, val bu: Float) {
        companion object {
            fun of(f: android.media.MediaFormat): Yuv {
                val full = f.containsKey(android.media.MediaFormat.KEY_COLOR_RANGE) && f.getInteger(android.media.MediaFormat.KEY_COLOR_RANGE) == android.media.MediaFormat.COLOR_RANGE_FULL
                val std = if (f.containsKey(android.media.MediaFormat.KEY_COLOR_STANDARD)) f.getInteger(android.media.MediaFormat.KEY_COLOR_STANDARD) else -1
                val bt601 = std == android.media.MediaFormat.COLOR_STANDARD_BT601_NTSC || std == android.media.MediaFormat.COLOR_STANDARD_BT601_PAL
                // the Kr/Kb coefficients, scaled for the range (limited: 224/255 for chroma)
                val (kr, kb) = when {
                    bt601 -> 0.299f to 0.114f
                    std == android.media.MediaFormat.COLOR_STANDARD_BT2020 -> 0.2627f to 0.0593f
                    else -> 0.2126f to 0.0722f
                }
                val kg = 1f - kr - kb
                val c = if (full) 1f else 255f / 224f
                return Yuv(full, 2f * (1f - kr) * c, 2f * (1f - kb) * kb / kg * c, 2f * (1f - kr) * kr / kg * c, 2f * (1f - kb) * c)
            }
        }
    }

    // Each output pixel integrates its own footprint, including fractional edge samples.
    // In a 4:2:0 plane one sample spans two luma pixels in each direction.
    private class Axis(offset: Int, extent: Int, count: Int, scale: Int) {
        val first = IntArray(count)
        val weights = Array(count) { i ->
            val start = (offset + i.toDouble() * extent / count) / scale
            val end = (offset + (i + 1.0) * extent / count) / scale
            first[i] = start.toInt()
            FloatArray(Math.ceil(end).toInt() - first[i]) { j ->
                val x = first[i] + j
                ((minOf(x + 1.0, end) - maxOf(x.toDouble(), start)) / (end - start)).toFloat()
            }
        }
    }

    private class Samples(plane: Image.Plane, val x: Axis, val y: Axis) {
        private val data = plane.buffer
        private val base = data.position()
        private val row = plane.rowStride
        private val step = plane.pixelStride

        fun at(i: Int, j: Int): Float {
            val wx = x.weights[i]
            val wy = y.weights[j]
            var offset = base + y.first[j] * row + x.first[i] * step
            var sum = 0f
            for (v in wy) {
                var line = 0f
                for (u in wx.indices) line += wx[u] * (data.get(offset + u * step).toInt() and 255)
                sum += line * v
                offset += row
            }
            return sum
        }
    }

    internal fun small(img: Image, rotation: Int, yuv: Yuv = Yuv(false, 1.793f, 0.213f, 0.533f, 2.112f)): Bitmap? {
        if (img.format != ImageFormat.YUV_420_888) return null
        val crop = img.cropRect
        val w = crop.width(); val h = crop.height()
        if (w < 2 || h < 2) return null
        val sc = SIZE.toFloat() / maxOf(w, h)
        val ow = (w * sc).roundToInt().coerceAtLeast(1)
        val oh = (h * sc).roundToInt().coerceAtLeast(1)
        val planes = img.planes
        val y = Samples(planes[0], Axis(crop.left, w, ow, 1), Axis(crop.top, h, oh, 1))
        val cx = Axis(crop.left, w, ow, 2)
        val cy = Axis(crop.top, h, oh, 2)
        val u = Samples(planes[1], cx, cy)
        val v = Samples(planes[2], cx, cy)
        val px = IntArray(ow * oh)
        for (oy in 0 until oh) {
            for (ox in 0 until ow) {
                val yy = y.at(ox, oy)
                val cu = u.at(ox, oy) - 128
                val cv = v.at(ox, oy) - 128
                val l = if (yuv.full) yy else 1.164f * (yy - 16)
                val r = (l + yuv.rv * cv).roundToInt().coerceIn(0, 255)
                val g = (l - yuv.gu * cu - yuv.gv * cv).roundToInt().coerceIn(0, 255)
                val b = (l + yuv.bu * cu).roundToInt().coerceIn(0, 255)
                px[oy * ow + ox] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        val bmp = Bitmap.createBitmap(px, ow, oh, Bitmap.Config.ARGB_8888)
        if (rotation % 360 == 0) return bmp
        val m = android.graphics.Matrix().apply { postRotate(rotation.toFloat()) }
        return Bitmap.createBitmap(bmp, 0, 0, ow, oh, m, true).also { if (it !== bmp) bmp.recycle() }
    }

    /** Time (s) of the nearest scrub frame within [lo]–[hi] and at most [maxGap] s from [sec]. */
    fun nearestTime(media: Uri, sec: Double, lo: Double = 0.0, hi: Double = Double.MAX_VALUE, maxGap: Double = 0.5): Double? =
        nearest(keyOf(media), sec, lo, hi, maxGap)

    // (by the key: each lookup asks for it once – the file replaced halfway must not put its frame under the old one's name)
    private fun nearest(key: String, sec: Double, lo: Double, hi: Double, maxGap: Double = 0.5): Double? {
        val m = index[key] ?: return null
        val ms = (sec * 1000).toLong()
        val cands = listOfNotNull(m.floorKey(ms), m.ceilingKey(ms)).map { it / 1000.0 }
            .filter { it >= lo - 0.001 && it < hi && abs(it - sec) <= maxGap }
        return cands.minByOrNull { abs(it - sec) }
    }

    /**
     * The scrub frame if it's already in memory (immediate, for the composition) – or, with [read], read from disk right
     * here when it isn't (a small JPEG, a few milliseconds): the first frame of a clip the finger has just scrubbed into.
     * Without it the clip before's picture stayed for a moment under the titles of the new place.
     */
    fun peek(media: Uri, sec: Double, lo: Double = 0.0, hi: Double = Double.MAX_VALUE, read: Boolean = false): Pair<Double, ImageBitmap>? {
        val key = keyOf(media)
        val t = nearest(key, sec, lo, hi) ?: return null
        val k = "$key@${(t * 1000).roundToInt()}"
        synchronized(memory) { memory[k] }?.let { return t to it }
        if (!read || k in unreadable) return null
        val f = File(dirOf(key), "${(t * 1000).roundToInt()}.jpg")
        // (a file that can't be read is tried once, not at every frame drawn)
        val b = runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull()?.asImageBitmap() ?: run { unreadable += k; return null }
        synchronized(memory) { memory[k] = b }
        return t to b
    }

    /** The scrub frame nearest [sec] (from memory or disk, a few milliseconds). */
    suspend fun load(media: Uri, sec: Double, lo: Double = 0.0, hi: Double = Double.MAX_VALUE): Pair<Double, ImageBitmap>? {
        val key = keyOf(media)
        val t = nearest(key, sec, lo, hi) ?: return null
        val k = "$key@${(t * 1000).roundToInt()}"
        synchronized(memory) { memory[k] }?.let { return t to it }
        return withContext(reader) {
            val f = File(dirOf(key), "${(t * 1000).roundToInt()}.jpg")
            val b = runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull()?.asImageBitmap() ?: return@withContext null
            synchronized(memory) { memory[k] = b }
            t to b
        }
    }

    /** Preload the frames around [sec] into memory (scrubbing usually continues in the same direction). */
    private var prefetchJob: Job? = null

    fun prefetch(media: Uri, sec: Double, lo: Double, hi: Double) {
        // only the latest: the previous finger position's prefetch must not be queued ahead of the frame needed now
        prefetchJob?.cancel()
        val key = keyOf(media)
        prefetchJob = scope.launch(prefetcher) {
            for (i in -3..6) {
                if (!isActive) return@launch
                val s = sec + i / PER_SEC.toDouble()
                if (s < lo || s >= hi) continue
                val t = nearest(key, s, lo, hi, 0.2) ?: continue
                val k = "$key@${(t * 1000).roundToInt()}"
                if (synchronized(memory) { memory.containsKey(k) }) continue
                val f = File(dirOf(key), "${(t * 1000).roundToInt()}.jpg")
                runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull()?.let { b -> synchronized(memory) { memory[k] = b.asImageBitmap() } }
            }
        }
    }
}
