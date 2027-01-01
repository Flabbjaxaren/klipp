package se.gendut.klipp

import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.asComposeRenderEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import se.gendut.klipp.engine.Layer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import se.gendut.klipp.engine.playable
import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.draw.clipToBounds
import se.gendut.klipp.engine.applyTo
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TitleArt
import se.gendut.klipp.engine.placementOf
import se.gendut.klipp.engine.at
import kotlin.math.min
import kotlin.math.roundToInt
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Still frames from the video for preview and scrubbing. The decoders (MediaMetadataRetriever) are reused
 * per file and everything runs in order on a dedicated thread – a request that has gone stale (the playhead
 * has moved on) is cancelled before it starts, so scrubbing keeps up.
 */
/** What [LivePreview] grades for one clip: the still, its grade and look, and whether a control is being dragged. */
private data class GradeReq(
    val tag: Any, val src: ImageBitmap, val g: se.gendut.klipp.engine.ClipGrade?, val look: se.gendut.klipp.engine.Look,
    val keyNode: Int?, val interacting: Boolean,
    /** The still's source time. */
    val at: Double = 0.0,
    val filmUs: Long = 0L,
    /** Scrubbing: graded small ([SCRUB_GRADE_PX]) – fast enough to keep up with the finger. */
    val scrub: Boolean = false,
    /** The still belonged near the place shown when it was asked for (see [GradedStill.ok]). */
    val near: Boolean = true,
    /** The clip's grade as it is kept ([g] is the same at the still's own time, null when neutral). */
    val own: se.gendut.klipp.engine.ClipGrade? = null,
    /** The file the still is from, with its content generation (see [GradedStill]). */
    val file: String? = null,
)

/**
 * A graded still: the image, its source time, when it was asked for, and what it shows: the clip's grade ([own]) with
 * the timeline look baked into it ([look]; none while the screen draws that over the whole picture), or a
 * node's key ([key]), of which [file]: a relinked clip keeps its id, its grade and its times. (Not the picture it was
 * graded from: that held the source still – up to a 16 MB deep one, outside [Frames]' budget – for as long as the graded
 * one was kept, and nothing read it.)
 */
private class GradedStill(val img: ImageBitmap, val at: Double, val near: Boolean, val askedMs: Long,
                          val own: se.gendut.klipp.engine.ClipGrade?, val look: se.gendut.klipp.engine.Look, val key: Boolean, val file: String?,
                          val sourceWidth: Int, val sourceHeight: Int, val keySample: ImageBitmap?)

/** One draw only. The grade cache never retains the source bitmap. */
private class DrawStill(
    val img: ImageBitmap, val raw: ImageBitmap, val at: Double,
    val layer: se.gendut.klipp.engine.LayerFx?, val keyedAlpha: ImageBitmap? = null,
)

object Frames {
    // kept by size, not count: a 1920 px frame is 8 MB (16 MB in floating point), a scrub frame a fraction of that
    private val cache = LinkedHashMap<String, ImageBitmap>(32, 0.75f, true)
    private const val CACHE_BYTES = 128L shl 20
    private fun bytesOf(img: ImageBitmap): Long = runCatching { img.asAndroidBitmap().allocationByteCount.toLong() }.getOrDefault(img.width.toLong() * img.height * 4)
    private fun put(k: String, img: ImageBitmap) = synchronized(cache) {
        cache[k] = img
        var bytes = cache.values.sumOf { bytesOf(it) }
        val it = cache.entries.iterator()
        while (bytes > CACHE_BYTES && cache.size > 1 && it.hasNext()) {
            val e = it.next()
            if (e.key == k) continue
            bytes -= bytesOf(e.value)
            it.remove()
        }
    }
    /**
     * What is kept of [uri] here goes by its address and content generation: a file replaced under its address is read anew.
     * (Taken before the file is opened: one replaced meanwhile is never kept under the new one's name.)
     */
    private fun fileKey(uri: Uri) = se.gendut.klipp.engine.ScrubFrames.keyOf(uri)
    private val retrievers = object : LinkedHashMap<String, MediaMetadataRetriever>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, MediaMetadataRetriever>?): Boolean {
            if (size > 3) { runCatching { eldest?.value?.release() }; return true }
            return false
        }
    }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frames").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    private val extractors = object : LinkedHashMap<String, android.media.MediaExtractor>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, android.media.MediaExtractor>?): Boolean {
            if (size > 3) { runCatching { eldest?.value?.release() }; return true }
            return false
        }
    }

    /** Pictures (a photo, a logo): the same image at every time, decoded once. */
    private val pictures = object : LinkedHashMap<String, ImageBitmap>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?) = size > 6
    }
    fun cachedPicture(uri: Uri): ImageBitmap? = fileKey(uri).let { k -> synchronized(pictures) { pictures[k] } }
    /** A picture's image at the preview's size (see [se.gendut.klipp.engine.Stills]). */
    suspend fun loadPicture(context: Context, uri: Uri): ImageBitmap? {
        cachedPicture(uri)?.let { return it }
        return withContext(worker) {
            val k = fileKey(uri)
            synchronized(pictures) { pictures[k] } ?: se.gendut.klipp.engine.Stills.thumbnail(context, uri, se.gendut.klipp.engine.Perf.previewWidth())?.asImageBitmap()
                ?.also { synchronized(pictures) { pictures[k] = it } }
        }
    }

    /**
     * The cache's name for a frame. An exact frame goes by its time to the millisecond: the name counted 25ths of a second,
     * so in a 50 or 60 fps clip two frames next to each other had one name – a step of one frame showed the same
     * picture again, and a grade or a tracked window was judged on the frame beside the one asked for. (A frame only
     * roughly placed – not [exact] – may share one within a 25th.)
     */
    fun key(uri: Uri, sec: Double, exact: Boolean) = key(fileKey(uri), sec, exact)
    private fun key(file: String, sec: Double, exact: Boolean) = file + if (exact) "@${Math.round(sec * 1000.0)}e" else "@${(sec * 25).roundToInt()}s"

    /** What the preview's still for a clip is fetched by: the clip, its file, the source time to the millisecond, the kind. */
    data class StillAsk(val clip: Long, val uri: String, val ms: Long, val deep: Boolean)
    fun stillAsk(clip: Long, uri: Uri, sec: Double, deep: Boolean) = StillAsk(clip, uri.toString(), Math.round(sec * 1000.0), deep)
    fun cached(uri: Uri, sec: Double): ImageBitmap? = if (!trusts(uri)) null else synchronized(cache) { cache[key(uri, sec, true)] }
    /** Files whose colours the frame grabber gives otherwise than playback ([StillColor]): its stills don't stand in for them. */
    private val otherColors: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    fun trusts(uri: Uri) = fileKey(uri) !in otherColors
    /** A comparison belongs to the source version requested, even if the URI has since been reused. */
    private fun checkColors(file: String, img: ImageBitmap, like: ImageBitmap) {
        if (file in otherColors) return
        if (runCatching { StillColor.alike(img.asAndroidBitmap(), like.asAndroidBitmap()) }.getOrDefault(true)) return
        otherColors += file
        se.gendut.klipp.CrashReport.note("stills: the frame grabber's colours differ from the file's own – not used for it")
    }
    /** [loadTimed]'s exact still if its colours are right. */
    suspend fun loadAlike(context: Context, uri: Uri, sec: Double, like: ImageBitmap?): Pair<Double, ImageBitmap>? {
        val file = fileKey(uri)
        if (file in otherColors) return null
        return readTimed(context, uri, file, sec, true, 0.0, Double.MAX_VALUE, like)
            ?.takeIf { file == fileKey(uri) && file !in otherColors }
    }
    /** The still through the video chain ([loadDeep]), if it is in the cache. */
    fun cachedDeep(uri: Uri, sec: Double, film: Boolean = false): ImageBitmap? {
        val k = key(uri, sec, true)
        synchronized(cache) { cache[k + "d"] }?.let { return it }
        val hdr = if (film) FilmHdrStill.suffix(true, se.gendut.klipp.engine.Perf.cachedHdr(uri), se.gendut.klipp.engine.MainFrames.hdrMode) else null
        return hdr?.let { synchronized(cache) { cache[k + it] } }
    }

    /**
     * The exact frame through the video chain playback uses (se.gendut.klipp.engine.VideoStill): values below black and
     * above white kept, for the color page's grade preview. null where that isn't possible (HDR, 8-bit chain, no YUV
     * sampling, a failure) – the caller keeps the ordinary still. [film]: the clip is graded through a film node – an HDR
     * file's still is then read too, tone-mapped as the main player does it ([FilmHdrStill]).
     */
    suspend fun loadDeep(context: Context, uri: Uri, sec: Double, outBounds: ClosedFloatingPointRange<Double>? = null, film: Boolean = false): Pair<Double, ImageBitmap>? = (deep(context, uri, sec, outBounds, film) as? Deep.Got)?.let { it.sec to it.img }

    /** What the chain's still gave: the picture, none (the chain can't make one here, or failed), or refused ([Deep.Held]). */
    private sealed interface Deep {
        class Got(val sec: Double, val img: ImageBitmap) : Deep
        object None : Deep
        /** An earlier read's job of the chain's isn't confirmed stopped ([se.gendut.klipp.engine.StopGate]): nothing was read. */
        object Held : Deep
    }

    private suspend fun deep(context: Context, uri: Uri, sec: Double, outBounds: ClosedFloatingPointRange<Double>? = null, film: Boolean = false): Deep {
        val k = key(uri, sec, true) + "d"
        synchronized(cache) { cache[k] }?.let { return Deep.Got(sec, it) }
        if (film) cachedDeep(uri, sec, film = true)?.let { return Deep.Got(sec, it) }
        return withContext(worker) {
            synchronized(cache) { cache[k] }?.let { return@withContext Deep.Got(sec, it) }
            // an HDR file under a film: the chain's still tone-mapped as the main player (null: not that case – as before)
            val playerMode = se.gendut.klipp.engine.MainFrames.hdrMode
            val hdrSuffix = if (!film || android.os.Build.VERSION.SDK_INT < 29) null
                else FilmHdrStill.suffix(true, se.gendut.klipp.engine.Perf.isHdr(context, uri), playerMode)
            if (hdrSuffix != null) {
                val kh = key(uri, sec, true) + hdrSuffix
                synchronized(cache) { cache[kh] }?.let { return@withContext Deep.Got(sec, it) }
                val readAt = if (outBounds == null) sec else
                    runCatching { outFrameTime(sec, outBounds, HoldTarget.media3(context, uri)) }.getOrNull()
                        ?: return@withContext Deep.None
                val f = try {
                    se.gendut.klipp.engine.VideoStill.grabFrame(context, uri, readAt, se.gendut.klipp.engine.Perf.previewWidth(),
                        hdrMode = FilmHdrStill.tone(playerMode))
                } catch (e: se.gendut.klipp.engine.StopGate.Unstopped) {
                    return@withContext Deep.Held
                } ?: return@withContext Deep.None
                val img = runCatching { se.gendut.klipp.engine.VideoStill.toBitmap(f.hi, f.lo, f.width, f.height) }.getOrNull()?.asImageBitmap()
                    ?: return@withContext Deep.None
                put(kh, img)
                return@withContext Deep.Got(sec, img)
            }
            if (!se.gendut.klipp.engine.VideoStill.usable(context, uri)) return@withContext Deep.None
            // The final project frame can be later than the final video sample.
            // A transformer starting beyond that sample ties up the still worker
            // until its timeout. Resolve the file time off the UI thread first.
            val readAt = if (outBounds == null) sec else
                runCatching { outFrameTime(sec, outBounds, HoldTarget.media3(context, uri)) }.getOrNull()
                    ?: return@withContext Deep.None
            val b = try {
                se.gendut.klipp.engine.VideoStill.grab(context, uri, readAt, se.gendut.klipp.engine.Perf.previewWidth())
            } catch (e: se.gendut.klipp.engine.StopGate.Unstopped) {
                return@withContext Deep.Held
            } ?: return@withContext Deep.None
            val img = b.asImageBitmap()
            put(k, img)
            Deep.Got(sec, img)
        }
    }

    /**
     * A frame to grade on the CPU – the LUT and film cards, the scopes at rest, the colour pickers, gallery stills: the
     * still through the video chain playback uses ([loadDeep]), so it has the numbers the monitor grades; the frame
     * grabber's still only where that chain can't make one. Android's frame grabber decodes some files with another
     * YUV matrix than their own: a RAW develop (BT.2020) came out with too little blue, and the LUT cards' OpenDRT made
     * it orange and saturated next to the monitor. None (null) while the chain's reads are held back for a job not
     * confirmed stopped: not the grabber's still in its place.
     */
    suspend fun gradeFrame(context: Context, uri: Uri, sec: Double, exact: Boolean = true): ImageBitmap? = when (val d = deep(context, uri, sec)) {
        is Deep.Got -> d.img
        // (the chain's read refused – a job not confirmed stopped: no other read in its place, review of 522)
        Deep.Held -> null
        Deep.None -> load(context, uri, sec, exact)
    }

    /**
     * Nearest keyframe to [sec] within the clip's part of the source ([lo], [hi]) – so a fast scrub frame never
     * shows material that was trimmed away. null = no keyframe nearby (the exact frame is used instead).
     */
    private fun syncNear(context: Context, uri: Uri, file: String, sec: Double, lo: Double, hi: Double): Double? {
        // if opening fails the object is released (otherwise a native object leaked on every scrub step on a broken file)
        val x = extractors[file] ?: android.media.MediaExtractor().also { e ->
            try {
                e.setSource(context, uri)
                val v = (0 until e.trackCount).firstOrNull { e.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                    ?: error("no video track")
                e.selectTrack(v)
            } catch (t: Throwable) {
                e.release()
                throw t
            }
            extractors[file] = e
        }
        val us = (sec * 1_000_000).toLong()
        x.seekTo(us, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
        val prev = x.sampleTime.takeIf { it >= 0 }?.div(1_000_000.0)
        x.seekTo(us, android.media.MediaExtractor.SEEK_TO_NEXT_SYNC)
        val next = x.sampleTime.takeIf { it >= 0 }?.div(1_000_000.0)
        return pickSync(prev, next, sec, lo, hi)
    }

    /** Of the keyframes before/after [sec]: the nearest one inside the clip ([lo], [hi]) and at most 1 s away. */
    fun pickSync(prev: Double?, next: Double?, sec: Double, lo: Double, hi: Double): Double? =
        listOfNotNull(prev, next).filter { it >= lo - 0.001 && it < hi && kotlin.math.abs(it - sec) < 1.0 }
            .minByOrNull { kotlin.math.abs(it - sec) }

    /**
     * @param exact exact frame (slower) or the nearest keyframe within [lo]–[hi] (fast, for scrubbing)
     */
    suspend fun load(context: Context, uri: Uri, sec: Double, exact: Boolean = true, lo: Double = 0.0, hi: Double = Double.MAX_VALUE): ImageBitmap? =
        loadTimed(context, uri, sec, exact, lo, hi)?.second

    /** Like [load], but with the frame's own source time (a fast scrub frame is the keyframe – not [sec]). */
    suspend fun loadTimed(context: Context, uri: Uri, sec: Double, exact: Boolean = true, lo: Double = 0.0, hi: Double = Double.MAX_VALUE, like: ImageBitmap? = null): Pair<Double, ImageBitmap>? =
        readTimed(context, uri, fileKey(uri), sec, exact, lo, hi, like)

    private suspend fun readTimed(
        context: Context, uri: Uri, file: String, sec: Double, exact: Boolean, lo: Double, hi: Double, like: ImageBitmap?
    ): Pair<Double, ImageBitmap>? {
        val exactKey = key(file, sec, true)
        val hit = synchronized(cache) { cache[exactKey] }
        if (hit != null && like == null) return sec to hit
        return withContext(worker) {
            runCatching {
                if (file != fileKey(uri)) return@runCatching null
                val at = if (exact || hit != null) sec else (runCatching { syncNear(context, uri, file, sec, lo, hi) }.getOrNull() ?: sec)
                val fast = !exact && at != sec
                val k = if (fast) "$file@k${(at * 1000).roundToInt()}" else exactKey
                // Another request may have filled the cache while we waited. Compare either hit off the UI thread.
                val cached = hit ?: synchronized(cache) { cache[k] }
                if (cached != null) {
                    if (like != null) checkColors(file, cached, like)
                    return@runCatching at to cached
                }
                val r = retrievers[file] ?: MediaMetadataRetriever().also { m ->
                    try { m.setSource(context, uri) } catch (t: Throwable) { m.release(); throw t }
                    retrievers[file] = m
                }
                val us = (at * 1_000_000).toLong()
                val opt = if (fast) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
                val px = se.gendut.klipp.engine.Perf.previewWidth()
                // (decoding happens in mediaserver, not on this thread – a performance hint here does nothing)
                // a proxy stored with headroom: its values back (see Headroom)
                val f = se.gendut.klipp.engine.Headroom.fix(uri, if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, opt, px, px) else r.getFrameAtTime(us, opt))
                    ?.let { if (se.gendut.klipp.BuildConfig.TEST_HOOKS && se.gendut.klipp.engine.CutTrace.grabberColors) StillColor.stronger(it) else it }
                val img = f?.asImageBitmap() ?: return@runCatching null
                // (compared before it is kept: from the cache it would be shown at once)
                if (file != fileKey(uri)) return@runCatching null
                if (like != null) checkColors(file, img, like)
                put(k, img)
                at to img
            }.getOrNull()
        }?.takeIf { file == fileKey(uri) }
    }
}

/** A dedicated thread for the preview's color grading (GPU or CPU). */
object GradeWorker {
    val dispatcher = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "grade").apply { isDaemon = true } }.asCoroutineDispatcher()
    /** At most ~15 graded preview frames per second while dragging – always the latest request. */
    const val MIN_GAP_MS = 66L
    /** While scrubbing (small stills, a few milliseconds each): up to ~30 a second, so the picture keeps up with the finger. */
    const val SCRUB_GAP_MS = 33L
    @Volatile var lastRun = 0L
    fun <T> hinted(block: () -> T): T = se.gendut.klipp.engine.Perf.gradeHint?.run(block) ?: block()
}

/** Title bitmaps for the preview, at half resolution. Rendered outside the draw phase (see LivePreview). */
private object TitleBitmaps {
    private val cache = object : LinkedHashMap<Triple<TextSnap, Int, Int>, ImageBitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Triple<TextSnap, Int, Int>, ImageBitmap>?) = size > 6
    }
    fun cached(t: TextSnap, w: Int, h: Int): ImageBitmap? = synchronized(cache) { cache[Triple(t, w, h)] }
    fun get(t: TextSnap, w: Int, h: Int): ImageBitmap {
        cached(t, w, h)?.let { return it }
        val img = TitleArt.drawRegion(t, w, h).asImageBitmap()
        synchronized(cache) { cache[Triple(t, w, h)] = img }
        return img
    }
}

/**
 * Preview while dragging a slider or in the image: the program image at the playhead is drawn by the app
 * itself (a still from each video layer + titles), with the clip's live values. Playback gets the real
 * values when the finger is lifted.
 */
@Composable
fun LivePreview(
    controller: ProjectController, state: EditorState, modifier: Modifier = Modifier, gs: GradeState? = null,
    look: se.gendut.klipp.engine.Look = se.gendut.klipp.engine.Look.NONE,
    /** Show even without dragging – e.g. until the player has shown its first frame, or while a new look is being built in. */
    force: Boolean = false,
    /** The player has a frame on screen (a forced preview that isn't ready leaves it in sight rather than cover it with black). */
    playerShowing: Boolean = false,
    /** The player's surface still shows its last frame (a rebuild): an unfinished preview stays off it. */
    surfaceHeld: Boolean = false,
    screenLook: Boolean = false,
    /** The surface goes to a new grade of the same place by itself (see ProgramPlayback.surfaceWaits): no still in between. */
    surfaceWaits: Boolean = false,
) {
    // everything the preview keeps (the graded stills, the last picture, the stills and titles) is the project's whose
    // timeline is shown: the projects page opens another project with the preview in place, and the kept pictures were
    // found by clip id alone – ids start at 1 in every project, so a clip of the new one was shown the old one's graded
    // picture (a copied project: the same clips and times, only the grade differs). Keyed by the project the snapshot was
    // read in, not the one chosen: that changes before the new timeline is there
    ForProject(controller.snapshotProject) { LivePreviewOf(controller, state, modifier, gs, look, force, playerShowing, screenLook, surfaceHeld, surfaceWaits) }
}

/**
 * [content] with everything it remembers belonging to [project]: another project starts it afresh, its kept state
 * forgotten and its effects (a grading still running) cancelled. The same project keeps it as before.
 */
@Composable
internal fun ForProject(project: String, content: @Composable () -> Unit) {
    key(project) { content() }
}

internal object ScrubLanding {
    enum class Action { END, IGNORE, START }

    class Cursor(private var last: Float?) {
        fun playing() { last = null }

        fun sample(ph: Float, playbackHead: Float, pauseSnap: Float, live: Boolean, fps: Double): Action {
            val result = action(ph, last, playbackHead, pauseSnap, live, fps)
            // A slider can outlive the gesture. Leave any step pending until the live preview clears.
            if (!live || ph == pauseSnap) last = ph
            return result
        }
    }

    // Only edits and key inspection invalidate a picture. Decode and cache progress can continue.
    // ([sources]: a file replaced under its own address, SourceIds.revision)
    data class Picture(val revision: Int, val grade: Int?, val shownKey: Pair<Long, Int>?, val sources: Int = 0)

    // A playback tick and the stop can coalesce. Use the loop's actual last write on exit.
    fun action(ph: Float, last: Float?, playbackHead: Float, pauseSnap: Float, live: Boolean, fps: Double) = when {
        live || ph == pauseSnap -> Action.END
        playheadSec(ph, fps) == playheadSec(last ?: playbackHead, fps) -> Action.IGNORE
        else -> Action.START
    }

    fun keepPrevious(complete: Boolean, atomic: Boolean, recorded: Boolean, scrubbing: Boolean, fallback: Boolean) =
        !complete && (atomic || !recorded) && (scrubbing || fallback)

    fun fallbackDelayMs(elapsedMs: Long) = (700L - elapsedMs).coerceAtLeast(0L)

    fun freeze(landing: Boolean, scene: Boolean, holding: Boolean, complete: Boolean, held: Boolean = false) =
        landing && scene && (!holding || !complete || held)

    // Keep ties on the player. Once a still stands, the same sample can follow transforms and titles.
    fun nearer(target: Double, candidate: Double, standing: Double, player: Boolean): Boolean =
        (!player && candidate == standing) || kotlin.math.abs(candidate - target) < kotlin.math.abs(standing - target)
}

/**
 * A kept picture ([scene]) over the whole of this frame, whatever size the monitor had when it was recorded: a layer is
 * drawn at its own size from the corner, so after a change of size (Write closed, a panel, the handle) it stood small over
 * the player's picture, or cropped. Its recorded drawing is scaled – no copy, no new recording – evenly, and cut at its own
 * frame: what a clip has outside the program picture was only held back by the canvas it was recorded for. The two sizes
 * have the same shape but for rounding to whole pixels; that sliver is filled, any other shape gets black sides.
 */
internal fun DrawScope.drawKept(scene: androidx.compose.ui.graphics.layer.GraphicsLayer) {
    val w = scene.size.width.toFloat()
    val h = scene.size.height.toFloat()
    if (w <= 0f || h <= 0f || size.width <= 0f || size.height <= 0f) return
    if (w == size.width && h == size.height) { drawLayer(scene); return }
    val fill = maxOf(size.width / w, size.height / h)
    val sliver = fill + 1f
    val k = if (w * fill - size.width <= sliver && h * fill - size.height <= sliver) fill else min(size.width / w, size.height / h)
    drawRect(Color.Black)
    withTransform({
        translate((size.width - w * k) / 2, (size.height - h * k) / 2)
        scale(k, k, Offset.Zero)
        clipRect(0f, 0f, w, h)
    }) { drawLayer(scene) }
}

private class SceneTime {
    var at = Float.NaN
    var sources: Map<Long, Double> = emptyMap()
    var held = false
}

@Composable
private fun LivePreviewOf(
    controller: ProjectController, state: EditorState, modifier: Modifier, gs: GradeState?,
    look: se.gendut.klipp.engine.Look, force: Boolean, playerShowing: Boolean, screenLook: Boolean, surfaceHeld: Boolean,
    surfaceWaits: Boolean,
) {
    // (gone: the titles follow the playhead again)
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { state.previewCovers = false; state.pictureAt = null } }
    val picture = ScrubLanding.Picture(controller.revision, gs?.revision, gs?.shownKey, se.gendut.klipp.engine.SourceIds.revision)
    // the last image shown at the bottom: shown instead of black until a new clip's first frame is decoded – and the
    // playhead's time then (the titles over it are drawn for that time meanwhile). Only within one drag: forgotten when
    // the preview rests, so a new drag never starts with a picture from an earlier one
    val lastBottom = remember(picture) { arrayOfNulls<ImageBitmap>(1) }
    val lastBottomAt = remember(picture) { floatArrayOf(Float.NaN) }
    val lastBottomClip = remember(picture) { longArrayOf(-1L) }
    // the last whole picture drawn (the clip with the layers over it and its titles), kept for the moment a clip just
    // scrubbed into has no still yet: the bottom picture alone dropped the layers and titles for that moment – a frame of
    // the clip under without its picture-in-picture or title, measured on the vivo scrubbing back over a cut
    val lastScene = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val hasScene = remember(picture) { booleanArrayOf(false) }
    // (as long-lived as the kept scene, which refers to its layers)
    val graphics = androidx.compose.ui.platform.LocalGraphicsContext.current
    val edgeLayers = remember(graphics) { EdgeLayers(graphics) }
    androidx.compose.runtime.DisposableEffect(edgeLayers) { onDispose { edgeLayers.release() } }
    // the moves on a clip's own start or end, as playback and the export have them (planned again only after an edit or
    // another motion blur, and not at all without such a move). Remembered before the returns below: a still missing for a
    // moment while scrubbing must not have them planned again
    val planned = controller.snapshot
    val edgeSegs by remember(planned) { androidx.compose.runtime.derivedStateOf { EdgeStills.segs(planned.playable()) } }
    val scene = remember(picture) { SceneTime() }
    val place = state.landing
    val settling = place != null && place == state.monitorTime() && !state.playing && state.live == null && gs?.live == null
    // Without a recorded scene keep the ordinary still path for this entire seek.
    // Capture once per seek. Even toggling Show Key back must not refreeze the new scene.
    val frozen = remember(place) { scene.takeIf { settling && hasScene[0] } }
    val landing = settling && frozen === scene
    val fallback = settling && state.holdStill
    // the graded stills, kept while the preview is away (remembered before the returns below): when the player is
    // rebuilt after a change (no frame for a moment, see [force]) the last graded still is shown at once instead of the
    // ungraded (log) one while the new grade is worked out – with a film node on the CPU that took a few hundred ms, a
    // visible flash every time a value was changed
    // (with its source time: an older one is only shown for the same frame, or while dragging/scrubbing)
    val retainedGrades = remember(fallback) { mutableStateMapOf<Long, GradedStill>() }
    if (!fallback) SideEffect { scene.held = false }
    // shown while dragging a slider/in the image/a color wheel, scrubbing, or when the player has no frame yet
    state.trimView?.let { SideEffect { if (state.pictureAt != null) state.pictureAt = null }; TrimFrame(controller, it, modifier); return }
    // (hidden, the player is on its way: the stills go on following the finger until its picture takes over)
    val surface = state.playerScrub && !state.hidePlayer && state.scrubbing && !state.playing && state.live == null &&
        gs?.live == null && gs?.shownKey == null
    val live = state.live?.takeUnless { it.isAudio }
    // (composed again when the playhead's frame changes, not for every move of the finger within it)
    val slotFps = controller.snapshot.fps
    val slotNow by remember(state, slotFps) { androidx.compose.runtime.derivedStateOf { Math.round(state.playhead * slotFps) } }
    // The timeline's own decoded picture for the entire pause where the player's would be another one (see
    // pausedPreviewEdge), including after the scrub handoff. Playing and transitions stay on their normal paths.
    val edge = if (surface || state.playing || live != null) null else {
        val snapshot = controller.snapshot
        val fps = snapshot.fps
        val slot = slotNow
        val changing = gs?.live?.first
        remember(snapshot, slot, fps, se.gendut.klipp.engine.Reversals.revision, se.gendut.klipp.engine.CoverSizes.revision, gs?.revision, changing) {
            snapshot.playable().sequence?.let { q ->
                pausedPreviewEdge(q, slot, fps) { k -> visibleTracksFrom(q, k, fps, setOfNotNull(changing), gs?.grades, controller::uriOf) }
            }
        }
    }
    val atCut = edge?.ids
    // The exact picture is for a playhead that stands on the cut. While the finger moves the quick scrub stills and the last
    // picture serve there as everywhere else: a drag over a cut (the magnet holds it there) waited for a full decode, and
    // the player's picture from before the drag showed meanwhile.
    val exactCut = atCut != null && !state.scrubbing
    val inspectingOut = edge != null && edge.slot < slotNow
    // the timeline look as a still has it baked in: none while the screen draws it over the whole composite
    val onScreen = screenLook && !look.isNeutral && gs?.shownKey == null && android.os.Build.VERSION.SDK_INT >= 33
    val layerLook = if (onScreen) se.gendut.klipp.engine.Look.NONE else look
    // (not with a still in sight already, a drag's: it has the new grade, and under it is the one before)
    val leaveSurface = surfaceWaits && !playerShowing && state.landing == null && !state.previewCovers && !hasScene[0]
    if (live == null && !state.scrubbing && !state.holdStill && gs?.live == null && gs?.shownKey == null && (!force || leaveSurface) && atCut == null) {
        // the color page at rest: the still through the video chain is fetched ahead, so a drag starts with it
        if (gs?.active == true && !state.playing) DeepPrefetch(controller, state, gs)
        // (no picture of its own: the titles follow the playhead; the last picture is forgotten)
        SideEffect { state.previewCovers = false; if (state.pictureAt != null) state.pictureAt = null; lastBottom[0] = null; lastBottomAt[0] = Float.NaN; hasScene[0] = false }
        // the player shows the clip's new grade by itself (a film's log input, an undo – no live values, so no still of
        // it is made): a still kept from the grade before is forgotten. Of the same frame, it went over the player's
        // picture at the next rebuild (a finished pre-render swapped in) until the new one was graded – the old log
        // profile for a moment. Only here, with the player in sight: a preview that covers it keeps the old still up
        // until the next is ready. The same for another timeline look, or one moved to or from the screen's effect
        SideEffect {
            retainedGrades.filter { (id, still) -> still.key || still.own != gs?.pictureGrade(id) || still.look != layerLook }
                .keys.forEach { retainedGrades.remove(it) }
        }
        return
    }
    // Keep the child graphics layer alive too: the recorded scene references it.
    // the clip's grade (color page) and the timeline look: on the GPU (AGSL, milliseconds), otherwise on the
    // CPU at half resolution. A dedicated thread: only the latest request waits, nothing queues up.
    // Match ProgramStack: the timeline look belongs to the composite. Keep
    // text and the matte outside the effect and leave key inspection alone.
    val effect = if (onScreen && android.os.Build.VERSION.SDK_INT >= 33)
        remember(look) { se.gendut.klipp.engine.GpuGrade.lookRenderEffect(look).asComposeRenderEffect() } else null
    val composite = if (effect != null) androidx.compose.ui.graphics.rememberGraphicsLayer() else null
    if (gs != null) androidx.compose.runtime.DisposableEffect(gs) { onDispose { gs.stillTimes = emptyMap() } }
    fun keepScene() {
        state.previewCovers = true
        state.pictureAt = scene.at
        if (gs != null && gs.stillTimes != scene.sources) gs.stillTimes = scene.sources
    }
    if (surface) {
        val at = state.overlayTime()
        val times = if (gs?.active == true) controller.snapshot.playable().sequence?.video.orEmpty()
            .filter { it.enabled }.mapNotNull { track ->
                track.clips.firstOrNull { it.enabled && previewContains(at, it.start, it.end) }?.let { clip ->
                    val uri = controller.uriOf(clip.item)?.let { se.gendut.klipp.engine.Proxies.videoUri(it) }
                    clip.id to se.gendut.klipp.engine.FrameSnap.clip(clip, uri).sourceAt(at)
                }
            }.toMap() else emptyMap()
        SideEffect {
            state.previewCovers = false
            hasScene[0] = false
            lastBottom[0] = null
            if (gs != null) gs.stillTimes = times
        }
        return
    }
    if (ScrubLanding.freeze(landing, hasScene[0], fallback, complete = true, held = scene.held)) {
        SideEffect { keepScene() }
        Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) { drawKept(lastScene) }
        return
    }
    val q = controller.snapshot.playable().sequence ?: return
    val ctx = LocalContext.current
    val requested = edge?.let { it.slot / controller.snapshot.fps }
        ?: minOf(state.monitorTime(), lastFrameAt(controller.snapshot) ?: Double.MAX_VALUE)
    // Keep a single scene in flight. Workers may finish on different ticks,
    // but no layer can advance to another request while its peers catch up.
    val atomic = (state.scrubbing || fallback) && live == null && gs?.live == null && q.video.count { it.enabled } > 1
    var pending by remember(picture, atomic, place) { androidx.compose.runtime.mutableStateOf(requested) }
    val revision = picture.takeIf { atomic }
    val batch = pending.takeIf { atomic }
    val t = batch ?: requested
    val graded = if (atomic) remember(batch, picture, fallback) { mutableStateMapOf<Long, GradedStill>() } else retainedGrades
    val w = q.width.coerceAtLeast(2)
    val h = q.height.coerceAtLeast(2)
    val filmEnd = q.duration
    // V1 at the bottom; clips covering the playhead (the selected clip is shown even if the playhead is outside it)
    val stack = if (atCut == null) q.video.filter { it.enabled }.mapNotNull { tr ->
        previewClipAt(tr.clips, t, filmEnd) ?: live?.let { l -> tr.clips.firstOrNull { it.id == l.id } }
    } else q.video.filter { it.enabled }.flatMap { tr -> tr.clips.filter { it.id in atCut } }
    val stackAt = stack.map { c -> c.at(t).copy(kf = emptyMap()).let { if (live != null && it.id == live.id) it.withLive(live) else it } }
    // what can be seen (as playback plays it, StackCover): below the top clip that covers the whole frame opaque, nothing –
    // its still isn't fetched, graded or drawn (a 4K clip under a full-frame one was decoded on every scrub for nothing).
    // Not a clip in a transition right now, nor one being changed live (the slider may be opening it up)
    val keepFrom = coverFrom(q, stackAt, t, setOfNotNull(live?.id, gs?.live?.first), gs?.grades, controller::uriOf)
    // (titles stay whatever lies over them: the preview, as playback, draws them over the whole picture)
    val visible = stack.filterIndexed { i, c -> i >= keepFrom || c.text != null }
    val layers = stackAt.filterIndexedTo(ArrayList<ClipSnap>()) { i, c -> i >= keepFrom || c.text != null }
    // the player (with every layer over it) shows this very frame: the playhead stands at the film's end, which it plays as its last frame
    fun playerHasIt() = playerShowing && !state.scrubbing && !state.holdStill && state.monitorTime() >= filmEnd - 1e-6 && state.layerAtTarget.values.all { it() }
    // latest frame per clip, with its own source time – shown until the next one is decoded (never black in between)
    val frames = remember(if (exactCut) edge else null, fallback, batch, revision) { mutableStateMapOf<Long, Pair<Double, ImageBitmap>>() }
    // the file each clip's still in [frames] is from: linked to another one (or that one replaced), the still is dropped
    val files = remember(frames) { HashMap<Long, String?>() }
    // stills already in the cache (written into frames after composition)
    val hits = HashMap<Long, Pair<Double, ImageBitmap>>()
    // FrameSnap can finish after the gesture, while the playhead stays still.
    val frameRevision = if (atCut != null) se.gendut.klipp.engine.FrameSnap.revision else 0
    // the source time is kept within the clip's in/out (never material that was trimmed away)
    // pictures (a photo, a logo): one image for every time – without it a picture had no still, and while one was in
    // sight the preview never had a whole picture: it stood still on the last one (or an ungraded one) until the finger rested
    val pictures = HashSet<Long>()
    // (at most the clip's last frame – a project frame before its end: 40 ms was a frame at 25 fps only, and at 50 or 60
    // fps the clip's last frames showed one from two frames before)
    fun srcSec(c: ClipSnap) = c.sourceAt(c.start + (t - c.start).coerceIn(0.0, (c.duration - FRAME).coerceAtLeast(0.0)))
    // a clip's still must belong near the place shown: one from far away (a clip covered by a full-frame layer gets no
    // new stills – coming out from under it, its last one was from before the layer, 1.5 s off) was a flash of another
    // moment of the clip under; then the last whole picture stays (stale) until the place's own still is there
    // (a picture is the same at every time)
    fun near(c: ClipSnap, at: Double?) = at != null && (c.id in pictures || kotlin.math.abs(at - srcSec(c)) <= STILL_LAG_S * maxOf(1.0, kotlin.math.abs(c.speed)))
    for (index in layers.indices) {
        val original = layers[index]
        if (original.text != null) continue
        val media = controller.uriOf(original.item)
        val file = media?.let { se.gendut.klipp.engine.ScrubFrames.keyOf(it) }
        if (files.containsKey(original.id) && files[original.id] != file) frames.remove(original.id)
        files[original.id] = file
        if (media == null) continue
        if (se.gendut.klipp.engine.Stills.isStillFile(media)) {
            pictures += original.id
            Frames.cachedPicture(media)?.let { hits[original.id] = 0.0 to it }
            LaunchedEffect(original.id, file, fallback, batch, revision) { Frames.loadPicture(ctx, media)?.let { frames[original.id] = 0.0 to it } }
            continue
        }
        // the proxy when there is one: 1080p with dense keyframes = much faster stills while scrubbing
        val uri = se.gendut.klipp.engine.Proxies.videoUri(media)
        // (the clip as playback reads it: its in point on its own frames, see FrameSnap – the still is playback's frame)
        val c = se.gendut.klipp.engine.FrameSnap.clip(original, uri)
        // Compare in the same source coordinates as the request, including the snapped in point.
        layers[index] = c
        val sec = srcSec(c)
        val lo = c.sourceIn
        val hi = c.sourceIn + c.duration * c.speed
        LaunchedEffect(file) { se.gendut.klipp.engine.ScrubFrames.ensure(ctx, media) }
        // on the color page the still comes through the video chain (super-whites and sub-blacks kept for the grade)
        val deep = gs?.active == true || exactCut
        // (graded through a film node: the grabber's still never stands in for the chain's, see StillOrder – also while
        // a seek is taken for a scrub and settles, when the place is not yet an exact cut)
        val film = se.gendut.klipp.engine.GlStill.wants(gs?.pictureGrade(c.id))
        val grabberFirst = StillOrder.grabberFirst(deep, fallback, film)
        // exact frame from the cache, otherwise (while the finger drags) the low-res scrub frame already in memory
        ((if (deep || film) Frames.cachedDeep(uri, sec, film) else null)?.let { sec to it } ?: (if (!grabberFirst) null else Frames.cached(uri, sec))?.let { sec to it }
            ?: if (state.scrubbing) se.gendut.klipp.engine.ScrubFrames.peek(media, sec, lo, hi, read = true) else null)
            ?.let { hits[c.id] = it }
        // the grabber's still as a last resort: for a film clip never while the place moves or a seek settles (the scrub
        // frame, the chain's still, the last picture or the player's frame stand there), settled only with nothing else
        fun grabberOk() = StillOrder.grabberLast(film, moving = state.scrubbing || state.landing != null,
            hasOther = frames[c.id] != null || hasScene[0])
        // while the finger drags: the scrub frame (low-res, immediate) or the nearest keyframe; the exact frame at full
        // resolution once the playhead has rested for a moment or the finger is lifted
        // (asked again for every frame and every file: by 25ths of a second, two frames of a 50 or 60 fps clip shared one
        // ask and the second kept the first's picture; a proxy that became ready, or a relink, asked nothing new)
        // (and again when a scrub's still is held for want of the player's frame: the exact one is asked anew – the quick
        // small one stayed when the exact load of the scrub had failed)
        LaunchedEffect(Frames.stillAsk(c.id, uri, sec, deep), file, film, edge, exactCut, frameRevision, state.holdStill, fallback, batch, revision) {
            if (state.scrubbing) {
                val quick = se.gendut.klipp.engine.ScrubFrames.load(media, sec, lo, hi)
                if (quick != null) { frames[c.id] = quick; se.gendut.klipp.engine.ScrubFrames.prefetch(media, sec, lo, hi) }
                // (the keyframe read also answers from the grabber's exact cache: not for a film clip – see grabberOk)
                else if (grabberOk()) Frames.loadTimed(ctx, uri, sec, exact = false, lo = lo, hi = hi)?.let { frames[c.id] = it }
                kotlinx.coroutines.delay(120)
                // (the player is on its way behind the stills: no exact decode beside it, unless the stills are to stay)
                if (state.playerScrub) snapshotFlow { state.playerScrub }.first { !it }
                if (state.landing != null && !settling && hasScene[0]) return@LaunchedEffect
            }
            if (deep || film) Frames.cachedDeep(uri, sec, film)?.let { frames[c.id] = sec to it; return@LaunchedEffect }
            if (fallback && deep) {
                val img = Frames.loadDeep(ctx, uri, sec, if (inspectingOut && hi > lo) lo..hi else null, film = film)
                frames[c.id] = img ?: (if (grabberOk()) Frames.loadTimed(ctx, uri, sec, exact = true) else null) ?: return@LaunchedEffect
                return@LaunchedEffect
            }
            // a film's still: the chain's first – what stands meanwhile is the player's frame or the last graded picture;
            // only where the chain can't make one does the ordinary path below follow
            val chainFirst = StillOrder.chainFirst(deep, fallback, film)
            // (an HDR file under a film too: tone-mapped as the player, FilmHdrStill)
            if (chainFirst) Frames.loadDeep(ctx, uri, sec, if (inspectingOut && hi > lo) lo..hi else null, film = film)?.let { frames[c.id] = it; return@LaunchedEffect }
            // (no chain still – HDR, a failure – for a film clip while it moves or settles: the scrub frame if there is one,
            // otherwise what stands stays; the grabber's conversion went dark (HLG) or too saturated under the film)
            if (!grabberOk()) {
                // (nor a scrub frame, a sixth of a second off at most, over the player's own last frame)
                if (frames[c.id] == null && !playerHasIt()) se.gendut.klipp.engine.ScrubFrames.load(media, sec, lo, hi)?.let { frames[c.id] = it }
                return@LaunchedEffect
            }
            // (none over the player's own last frame, see playerHasIt)
            val like = if (playerHasIt()) null else se.gendut.klipp.engine.ScrubFrames.load(media, sec, lo, hi)
            val exact = Frames.loadAlike(ctx, uri, sec, like?.second)
            if (exact != null) frames[c.id] = exact
            // (the grabber's colours are wrong for this file: the scrub frame stays while the finger drags, and for a still
            // that is to stand the video chain makes it – the grabber's only when there is nothing else)
            else if (!state.scrubbing && !deep) {
                (Frames.loadDeep(ctx, uri, sec, film = film) ?: like ?: Frames.loadTimed(ctx, uri, sec, exact = true))?.let { frames[c.id] = it }
                return@LaunchedEffect
            } else if (frames[c.id] == null) (like ?: Frames.loadTimed(ctx, uri, sec, exact = true))?.let { frames[c.id] = it }
            // then the same frame through the video chain (takes a few hundred ms; the ordinary still is shown meanwhile)
            if (deep && !chainFirst) Frames.loadDeep(ctx, uri, sec, if (inspectingOut && hi > lo) lo..hi else null)?.let { frames[c.id] = it }
        }
    }
    val ungraded = HashSet<Long>()
    for (c in layers) if (c.text == null) {
        val (srcTime, src) = hits[c.id] ?: frames[c.id] ?: continue
        // "show key" on the color page: the node's key in grayscale (without the look)
        val keyNode = gs?.shownKey?.takeIf { it.first == c.id }?.second
        // tracked windows: where they are at the shown still's own source time – not the playhead's (during a
        // scrub the image is a keyframe or the previous frame, and the window then landed beside the object)
        val g = gs?.pictureGrade(c.id)?.takeUnless { it.isNeutral && keyNode == null }?.at(srcTime)
        if (g == null && layerLook.isNeutral) { ungraded += c.id; continue }
        val lk = if (keyNode != null) se.gendut.klipp.engine.Look.NONE else layerLook
        val tag = Triple(src, g, if (keyNode != null) keyNode else layerLook)
        // while scrubbing, film is shown with its colors only (the full film on the CPU takes longer than a frame, and
        // every new frame cancelled it – the ungraded log image was shown until the finger was lifted)
        // the same while a slider, wheel or curve is dragged: the CPU's full film runs at 480 px, far below the
        // screen, and every change waited for it. And also while the player has no frame (rebuilt after a change):
        // the CPU's full film came out visibly darker and softer than playback's for those moments (measured on the
        // vivo: 2.6 luma levels below, the film's colors on the GPU 0.2) – a flicker after every change
        val interacting = state.scrubbing || live != null || gs?.live != null
        key(c.id) {
            // one grading at a time per clip, always of the latest request; a grading in progress is never cancelled –
            // with a slow chain (a heavy node chain at full size) and a finger that keeps moving, cancelling meant that
            // nothing was ever shown until the finger stopped
            val filmAt = if (c.hold != null || c.id in pictures) t else c.keyTimeAt(srcTime)
            val filmUs = if (!se.gendut.klipp.engine.GlStill.wants(g)) 0L else
                state.layerFilmUs.values.firstNotNullOfOrNull { it(c.id, filmAt) }
                    ?: se.gendut.klipp.engine.MainFrames.filmUs(filmAt, c.sourceIn, c.speed)
            val req by androidx.compose.runtime.rememberUpdatedState(GradeReq(tag, src, g, lk, keyNode, interacting, srcTime, filmUs, scrub = state.scrubbing, near = near(c, srcTime), own = gs?.pictureGrade(c.id), file = files[c.id]))
            val filmRef = se.gendut.klipp.engine.CompositionBuilder.filmRefOf(controller.uriOf(c.item))
            // (another file: its own film reference, and the old one's grading is of no use any more)
            LaunchedEffect(files[c.id], fallback, batch, revision) {
                var done: GradeReq? = null
                snapshotFlow { req }.distinctUntilChanged().conflate().collect { first ->
                    // the time limit counts from the previous frame: during a drag the latest position is graded every
                    // 66 ms at most instead of on every pointer event (less garbage, no queue); scrubbing, every 33 ms
                    val gap = if (first.scrub) GradeWorker.SCRUB_GAP_MS else GradeWorker.MIN_GAP_MS
                    val wait = if (atomic) 0L else GradeWorker.lastRun + gap - android.os.SystemClock.uptimeMillis()
                    if (wait > 0) kotlinx.coroutines.delay(wait)
                    // the latest request after the wait – not the one that started it: grading the older one put the
                    // picture a wait behind the finger, past the still's lag when scrubbing fast, and it wasn't shown
                    val r = req
                    if (r == done) return@collect
                    done = r
                    val asked = android.os.SystemClock.uptimeMillis()
                    GradeWorker.lastRun = asked
                    val result = kotlinx.coroutines.withContext(GradeWorker.dispatcher) { GradeWorker.hinted {
                        // scrubbing: always at the same small size – the film's programs are made for one size (a new
                        // size rebuilt them), and a full frame through the film took 70–100 ms on the OnePlus (a scrub
                        // still about 10): the picture stood still or showed the ungraded one meanwhile
                        val b = r.src.asAndroidBitmap().let { if (r.scrub) scrubSized(it) else it }
                        val out = se.gendut.klipp.engine.GpuGrade.apply(b, r.g, r.look, r.keyNode, filmColorOnly = true, filmRef = filmRef, filmUs = r.filmUs)?.asImageBitmap() ?: run {
                            var small = android.graphics.Bitmap.createScaledBitmap(b, 480, (480f * b.height / b.width).roundToInt().coerceAtLeast(1), true)
                            if (r.g != null) small = r.g.applyTo(small, r.keyNode, filmRef, r.filmUs)
                            r.look.applyTo(small).asImageBitmap()
                        }
                        // A newer raw frame may be waiting by the time the grade finishes.
                        // Keep only the small colour sample needed to re-key these pixels during a drag.
                        val sample = if (r.own?.layer?.key == null) null else
                            LayerAlpha.tryTwice { LayerAlpha.sample(r.src) } ?: return@hinted null
                        GradedStill(out, r.at, r.near, asked, r.own, r.look, r.keyNode != null, r.file, r.src.width, r.src.height, sample)
                    } }
                    if (result != null) graded[c.id] = result
                }
            }
        }
    }
    // titles are rendered at half resolution on a background thread; the previous image is shown until the new one is ready
    val titles = remember(fallback, batch, revision) { mutableStateMapOf<Long, ImageBitmap>() }
    // (a title whose picture couldn't be drawn: the preview doesn't wait for it)
    val titleFailed = remember { mutableStateMapOf<Long, Boolean>() }
    val halves = HashMap<Long, TextSnap>()
    for (c in layers) {
        val text = c.text ?: continue
        val half = TextSnap(text.text, text.size / 2, text.x?.div(2), text.y?.div(2), text.color, text.name)
        halves[c.id] = half
        LaunchedEffect(c.id, half, w, h, fallback, batch, revision) {
            val img = TitleBitmaps.cached(half, w / 2, h / 2)
                ?: withContext(Dispatchers.Default) { runCatching { TitleBitmaps.get(half, w / 2, h / 2) }.getOrNull() } ?: run { titleFailed[c.id] = true; return@LaunchedEffect }
            titleFailed.remove(c.id)
            titles[c.id] = img
        }
    }
    // a graded still for what is shown: the same frame, or (while a finger moves) the previous one – one frame late is
    // better than an ungraded flash, but another frame's picture is not shown when the player merely has no frame
    val moving = state.scrubbing || live != null || gs?.live != null
    // Freeze the inputs to this draw too. A worker can publish between
    // composition and Canvas.record.
    val samples = if (atomic) frames.toMap() + hits else null
    val results: Map<Long, GradedStill> = if (atomic) graded.toMap() else graded
    fun stillFor(c: ClipSnap) = (samples?.get(c.id) ?: hits[c.id] ?: frames[c.id])?.takeIf { near(c, it.first) }
    // scrubbing fast, the place moves on further than the still's lag while a still is graded: a graded still asked for
    // at most [GRADE_FRESH_MS] ago (of a still near its place then) is the newest there is – shown, never the ungraded one
    val now = android.os.SystemClock.uptimeMillis()
    // (never one of the file the clip had before: its grade and source time are the same after a relink)
    fun gradedFor(c: ClipSnap, at: Double, raw: ImageBitmap): GradedStill? {
        val gr = results[c.id]?.takeIf { it.file == files[c.id] } ?: return null
        if (gr.at != at) {
            // Different preview resolutions are normal. Allow half a pixel of aspect rounding.
            val error = kotlin.math.abs(gr.sourceWidth.toLong() * raw.height - gr.sourceHeight.toLong() * raw.width)
            if (error * 2 > maxOf(gr.sourceWidth, raw.width, gr.sourceHeight, raw.height)) return null
        }
        if (atomic) return gr.takeIf { gr.at == at }
        return gr.takeIf {
            showGraded(moving && !exactCut, state.scrubbing, near(c, gr.at), gr.near, now - gr.askedMs,
                sameFrame = kotlin.math.abs(gr.at - at) < 1e-3)
        }
    }
    // Resolve once. A worker can finish between composition and draw. Windows, tracking,
    // stabilization and the monitor must all use the time of the same visible pixels.
    val selected = HashMap<Long, DrawStill>()
    val shownTimes = HashMap<Long, Double>()
    for (c in layers) {
        if (c.text != null) continue
        val (at, raw) = stillFor(c) ?: continue
        val layer = gs?.pictureGrade(c.id)?.layer
        val gr = if (c.id in ungraded) null else gradedFor(c, at, raw) ?: continue
        val time = gr?.at ?: at
        val alpha = if (layer?.key == null) null else {
            // A key added during grading has no sample yet. Only use matching raw pixels.
            val colors = gr?.keySample ?: raw.takeIf { time == at } ?: continue
            val aspect = if (gr == null) raw.width.toFloat() / raw.height else gr.sourceWidth.toFloat() / gr.sourceHeight
            LayerAlpha.tryTwice { LayerAlpha.of(layer, colors, time, aspect) } ?: continue
        }
        val still = DrawStill(gr?.img ?: raw, raw, time, layer, alpha)
        selected[c.id] = still
        shownTimes[c.id] = still.at
    }
    val bottom = layers.firstOrNull { it.text == null }
    val bottomImg = bottom?.let { selected[it.id]?.img }
    // write after composition, and drop images for clips no longer shown
    SideEffect {
        val ids = layers.mapTo(HashSet()) { it.id }
        // the same image and time are not written again (Pair compares by content – otherwise a new write every composition)
        hits.forEach { (id, p) -> if (frames[id] != p) frames[id] = p }
        ungraded.forEach { graded.remove(it) }
        for (m in listOf(frames, graded, titles)) (m.keys - ids).forEach { m.remove(it) }
        (titleFailed.keys - ids).forEach { titleFailed.remove(it) }
    }
    // until every clip's first graded still is ready, nothing is drawn: the player's frame underneath (already graded)
    // shows through. Otherwise every drag began with a flash of the ungraded (log) still, or black. Forced (a rebuild, a
    // new look): the same while the player has a frame to show – it was covered with black and then the raw still; only
    // with no frame of the player's and no last picture of its own is what there is drawn (never a graded clip's raw still)
    // (and every title's picture: without it the preview stood without its title for the moment it took to draw)
    val sceneTitles = halves.mapValues { (id, half) -> TitleBitmaps.cached(half, w / 2, h / 2) ?: titles[id] }
    val allReady = layers.all { c ->
        if (c.text != null) (!atomic && !fallback && titleFailed[c.id] == true) || sceneTitles[c.id] != null
        else c.id in selected
    }
    // Compare the picture actually drawn (a grade may be one still behind), per visible clip.
    // Reuse the window times as the receipt for the next draw. No extra collection per move.
    var farther = false
    if (allReady && state.scrubbing && (!settling || frozen == null) && live == null && gs?.live == null) {
        for (index in layers.indices) {
            val c = layers[index]
            if (c.text != null || c.hold != null || c.id in pictures) continue
            val candidate = shownTimes[c.id] ?: continue
            val player = !hasScene[0]
            if (player && !near(c, candidate)) {
                farther = true
                break
            }
            val standing = if (player) {
                if (!playerShowing) continue
                val at = state.pictureAt?.let { playheadSec(it) } ?: continue
                if (!previewContains(at, c.start, c.start + c.duration)) continue
                c.sourceAt(at)
            } else scene.sources[c.id] ?: continue
            val goal = if (atomic && requested != t && previewContains(requested, c.start, c.end)) c.sourceAt(requested) else srcSec(c)
            if (!ScrubLanding.nearer(goal, candidate, standing, player)) {
                farther = true
                break
            }
        }
    }
    if (atomic) {
        val latest by androidx.compose.runtime.rememberUpdatedState(requested)
        LaunchedEffect(batch, allReady, requested != t) {
            if (latest == t) return@LaunchedEffect
            // Give the complete scene a draw before changing the target. An
            // unavailable clip must not stall later scenes across a cut.
            if (allReady) androidx.compose.runtime.withFrameNanos { }
            else kotlinx.coroutines.delay(160)
            pending = latest
        }
    }
    // Never paint a partial scene over a surface, including during the exact fallback.
    // (held for the player to catch up with: the next stills go on loading behind the one that stands)
    val held = state.stillHeld && state.scrubbing && !settling && live == null && gs?.live == null && hasScene[0]
    if (held || ScrubLanding.keepPrevious(allReady, atomic, hasScene[0], state.scrubbing, fallback) || farther || ScrubLanding.freeze(landing, hasScene[0], fallback, allReady)) {
        if (hasScene[0]) {
            SideEffect { keepScene() }
            Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) { drawKept(lastScene) }
        } else SideEffect { state.previewCovers = false }
        return
    }
    // (playing or paused: while the surface keeps the player's last frame, only finished stills go over it – a paused
    // rebuild drew black over it for 0.1 s, measured on the vivo after moving a clip)
    val ready = PreviewPaint.draws(allReady, force, playerShowing, hasScene[0], state.playing, surfaceHeld && !se.gendut.klipp.engine.CutTrace.before588)
    // the picture behind the playhead (a clip just scrubbed into, its still not there yet): the last one stays, and the
    // titles over it are drawn for its time – not the player's older frame under the new place's titles
    val behind = !ready || (bottom != null && bottomImg == null)
    // (let go on a clip's end before a gap: the player has only black there – that clip's last picture until the exact one is in)
    // (at the film's very end the player stands on that last frame itself: the scrub's still, a few frames older, went over
    // it for 0.75–0.9 s after the first jump there)
    val hasLast = bottom != null && PreviewPaint.lastStands(state.scrubbing, inspectingOut && lastBottomClip[0] == bottom.id, playerHasIt()) &&
        lastBottom[0] != null && !lastBottomAt[0].isNaN()
    val stale = if (behind && hasLast) lastBottomAt[0] else null
    // A lower layer can advance before an upper layer is ready. If we keep the composite,
    // keep its overlay time and per-layer source times too, including during a forced rebuild.
    val keeping = !ready && hasScene[0] && (hasLast || (force && !playerShowing && bottom != null))
    // (test builds, the cut trace on: what the monitor shows for each place while scrubbing – this picture, the last one, or the player's)
    if (se.gendut.klipp.BuildConfig.TEST_HOOKS && se.gendut.klipp.engine.CutTrace.on) SideEffect {
        se.gendut.klipp.engine.CutTrace.log("live", "t=${"%.4f".format(java.util.Locale.ROOT, t)} scrub=${state.scrubbing} cut=${atCut != null} " +
            "shows=${if (ready && !(bottom != null && bottomImg == null)) "own" else if (keeping || hasLast) "last" else "player"} clip=${bottom?.id} still=${bottom?.let { stillFor(it)?.first }}")
    }
    if (keeping) {
        SideEffect { keepScene() }
        Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) { drawKept(lastScene) }
        return
    }
    SideEffect {
        // A gap ends the previous picture, even while a title is being drawn.
        if (bottom == null) { lastBottom[0] = null; lastBottomAt[0] = Float.NaN }
        else if (bottomImg != null && ready) { lastBottom[0] = bottomImg; lastBottomAt[0] = t.toFloat(); lastBottomClip[0] = bottom.id }
        if (gs != null && gs.stillTimes != shownTimes) gs.stillTimes = shownTimes
        state.previewCovers = ready || hasLast
        val pictureTime = if (atomic && ready) t.toFloat() else stale
        if ((!behind || hasLast) && state.pictureAt != pictureTime) state.pictureAt = pictureTime
    }
    if (!ready) {
        val img = lastBottom[0]
        if (stale != null && img != null) Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) {
            drawRect(Color.Black)
            val s = size.width / w
            val f = min(w.toFloat() / img.width, h.toFloat() / img.height) * s
            val iw = img.width * f; val ih = img.height * f
            drawImage(img, dstOffset = IntOffset(((size.width - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1)))
            drawMatte(se.gendut.klipp.engine.ProjectMatte.value, stale.toDouble())
        }
        return
    }
    val baseTrack = EdgeStills.base(q)
    // (a node's key is inspected where the clip lies, without its move)
    val edgeGeoms = if (edgeSegs.isEmpty()) emptyMap() else layers.filter { it.id != gs?.shownKey?.first }
        .mapNotNull { c -> EdgeStills.geomAt(edgeSegs[c.id], t, planned.fps)?.let { c.id to it } }.toMap()
    val titlesInOrder = layers.asReversed().filter { it.text != null }.sortedBy { it.start }
    Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview").drawWithContent {
        // The quiet period can expire between composition and draw.
        val justSettled = !settling && state.landing != null && state.landing == state.monitorTime() &&
            !state.playing && state.live == null && gs?.live == null
        if (hasScene[0] && (justSettled || fallback && scene.held)) {
            drawKept(lastScene)
        } else {
            lastScene.record { this@drawWithContent.drawContent() }
            drawLayer(lastScene)  // (just recorded, at this very size)
            hasScene[0] = allReady
            scene.at = stale ?: t.toFloat()
            state.stillAt = stale?.toDouble() ?: layers.filter { it.text == null && it.hold == null && it.id !in pictures }
                .mapNotNull { c -> shownTimes[c.id]?.let { c.keyTimeAt(it) } }.maxByOrNull { kotlin.math.abs(it - t) }
            if (state.scrubbing && allReady && se.gendut.klipp.engine.CutTrace.let { it.on || "drag" in it.only }) {
                val shown = bottom?.takeIf { it.hold == null && it.id !in pictures }?.let { c ->
                    shownTimes[c.id]?.let { c.keyTimeAt(it) }
                } ?: t
                se.gendut.klipp.engine.CutTrace.log("drag", "still target=${Math.round(t * projectFps)} shown=${Math.round(shown * projectFps)}")
            }
            scene.sources = shownTimes
            scene.held = fallback && allReady
        }
    }) {
        val s = size.width / w
        fun DrawScope.drawPictures() {
            drawRect(Color.Black)
            if (bottom != null && bottomImg == null) lastBottom[0]?.let { img ->
                val f = min(w.toFloat() / img.width, h.toFloat() / img.height) * s
                val iw = img.width * f; val ih = img.height * f
                drawImage(img, dstOffset = IntOffset(((size.width - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1)))
            }
            var moved = 0
            for (c in layers) {
                if (c.text != null) continue
                val shown = selected[c.id] ?: continue
                val raw = shown.raw
                val img = shown.img
                val stab = gs?.grades?.get(c.id)?.stab?.transform(shown.at, raw.width.toFloat(), raw.height.toFloat())
                val f = min(w.toFloat() / img.width, h.toFloat() / img.height)
                val iw = img.width * f * s
                val ih = img.height * f * s
                val k = (c.scale / 100.0).toFloat()
                // the layer's transparency (green screen, mask, crop) as playback makes it – without it a masked clip showed
                // whole while scrubbing or dragging, and the mask came back when the finger was lifted
                val layerFx = shown.layer
                val onBase = baseTrack?.clips?.any { it.id == c.id } == true
                val blend = layerFx?.blend?.let(::composeBlend)?.takeUnless { onBase }
                val alpha = shown.keyedAlpha ?: layerFx?.takeIf { it.hasAlpha }?.let { LayerAlpha.of(it, raw, shown.at) }
                val opacity = (c.opacity / 100.0).toFloat().coerceIn(0f, 1f)
                val dstOff = IntOffset((-iw / 2).roundToInt(), (-ih / 2).roundToInt())
                val dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1))
                // the clip's picture around the origin (moved on its edge, the opacity and blend mode go around the move instead)
                fun DrawScope.drawPicture(opacity: Float, blend: androidx.compose.ui.graphics.BlendMode?) {
                    val cv = drawContext.canvas.nativeCanvas
                    // Blend the whole masked image, including its opacity, once.
                    if (alpha != null && blend != null) {
                        drawContext.canvas.saveLayer(androidx.compose.ui.geometry.Rect(-iw / 2 - 1, -ih / 2 - 1, iw / 2 + 1, ih / 2 + 1),
                            androidx.compose.ui.graphics.Paint().apply { blendMode = blend; this.alpha = opacity })
                    } else if (alpha != null) cv.saveLayerAlpha(-iw / 2 - 1, -ih / 2 - 1, iw / 2 + 1, ih / 2 + 1, (opacity * 255).roundToInt())
                    val saved = cv.save()
                    if (stab != null) cv.concat(android.graphics.Matrix().apply {
                        // the translation in the still's pixels → drawn size
                        setValues(floatArrayOf(stab.a, stab.b, stab.tx / raw.width * iw, stab.c, stab.d, stab.ty / raw.height * ih, 0f, 0f, 1f))
                    })
                    drawImage(img, dstOffset = dstOff, dstSize = dstSize, alpha = if (alpha != null) 1f else opacity,
                        blendMode = if (alpha == null && blend != null) blend else androidx.compose.ui.graphics.BlendMode.SrcOver)
                    cv.restoreToCount(saved)
                    if (alpha != null) {
                        // (the mask lies in the stabilized frame, as in playback's chain: after the stabilization)
                        // over the whole layer, its edge values carried on past the picture's edge: drawn only over the
                        // picture, the picture's own soft edge pixels (partly covered) kept part of it – a faint line
                        // along a cropped-away edge
                        cv.drawRect(-iw / 2 - 1, -ih / 2 - 1, iw / 2 + 1, ih / 2 + 1, LayerAlpha.paint(alpha, dstOff, dstSize))
                        cv.restore()
                    }
                }
                translate(((c.x ?: (w / 2.0)) * s).toFloat(), ((c.y ?: (h / 2.0)) * s).toFloat()) {
                    rotate(c.rotation.toFloat(), Offset.Zero) {
                        scale(k, k, Offset.Zero) {
                            val g = edgeGeoms[c.id]
                            if (g == null) drawPicture(opacity, blend)
                            else edgeLayers.draw(this, moved++, g, w * s, h * s, opacity, blend) { o, b ->
                                // the lowest layer's cut-away parts are black before its move, as in playback and the export
                                // (LayerFxEffect.FLATTEN): the smear goes out over them. The layers above keep theirs clear
                                if (onBase && alpha != null) drawRect(Color.Black, Offset(dstOff.x.toFloat(), dstOff.y.toFloat()),
                                    androidx.compose.ui.geometry.Size(dstSize.width.toFloat(), dstSize.height.toFloat()), alpha = o)
                                drawPicture(o, b)
                            }
                        }
                    }
                }
            }
        }
        if (composite == null) drawPictures() else {
            composite.renderEffect = effect
            composite.record { drawPictures() }
            drawLayer(composite)
        }
        drawMatte(se.gendut.klipp.engine.ProjectMatte.value, stale?.toDouble() ?: t)
        for (c in titlesInOrder) {
            val text = c.text ?: continue
            val half = halves[c.id]
            val img = sceneTitles[c.id] ?: continue
            // (the picture behind the playhead: the titles of its time – not one of the new place over it)
            val tp = stale?.toDouble() ?: t
            if (stale != null && (tp < c.start - 5e-4 || tp >= c.end - 5e-4)) continue
            // outside the clip: show the title fully in
            val tt = if (tp < c.start - 5e-4 || tp >= c.end - 5e-4) c.start + se.gendut.klipp.engine.TitleMotion.IN else tp.coerceAtLeast(c.start)
            val item = OverlayItem(c.start, c.end, Overlay.Title(text), c)
            // pinned: at half size like the other titles here
            val pin = half?.let { hs -> se.gendut.klipp.engine.pinArtOf(OverlayItem(c.start, c.end, Overlay.Title(hs), c), tt, w / 2, h / 2) }?.let { it to (w / 2) }
                ?: se.gendut.klipp.engine.pinArtOf(item, tt, w, h)?.let { it to w }
            if (pin != null) drawPinned(pin.first.first, pin.first.second, pin.second, placementOf(item, tt, w, h).alpha)
            else drawPlaced(img, placementOf(item, tt, w, h), w / 2, h / 2)
        }
        // captions on top, with the track's style (same drawing as playback and export)
        // (at the timeline's very end: its last frame's captions, as playback shows – lastFrameAt)
        val tc = lastFrameAt(controller.snapshot)?.let { minOf(t, it) } ?: t
        val caps = q.captions.filter { it.text.isNotBlank() && tc >= it.start - 5e-4 && tc < it.start + it.duration - 5e-4 }
        if (caps.isNotEmpty()) drawContext.canvas.nativeCanvas.let { cv ->
            cv.save(); cv.scale(s, s)
            // (several tracks at once: stacked, as in the export)
            val shifts = captionShifts(q)
            for (cap in caps) {
                val st = q.captionTracks.firstOrNull { it.id == cap.track }?.style ?: se.gendut.klipp.engine.CaptionStyle()
                val step = if (st.wordColor != null) se.gendut.klipp.engine.CaptionWords.stepAt(cap.text, cap.start, cap.end, q.wordsFor(cap), st.wordCount, tc) else null
                se.gendut.klipp.engine.OverlayRenderer.drawCaption(cv, step?.text ?: cap.text, st, w, h, step?.word ?: -1, shifts[cap.id] ?: 0f)
            }
            cv.restore()
        }
    }
}

/** The moves on a clip's own start or end (whip, push, zoom …) for the preview's stills: the export's own pieces. */
internal object EdgeStills {
    /** The track of the lowest layer, with only black under it: the last layer of the export's plan. [q] is the playable sequence. */
    fun base(q: SequenceSnap): se.gendut.klipp.engine.TrackSnap? = q.video.firstOrNull { tr -> tr.enabled && tr.clips.any { it.text == null } }

    /**
     * The pieces with such a move, by clip id, of [s] (the playable snapshot). Only the clips that have one are planned, by
     * the export's planner: which edge goes first, the direction and the motion blur are decided there alone. The older
     * fades and the transitions between two clips are not drawn on the stills.
     */
    fun segs(s: se.gendut.klipp.engine.Snapshot): Map<Long, List<se.gendut.klipp.engine.Seg>> {
        val q = s.sequence ?: return emptyMap()
        val tracks = q.video.filter { it.enabled }.mapNotNull { tr ->
            val single = tr.transitions.filter { (it.from == null) != (it.to == null) }
            val ids = single.filter { se.gendut.klipp.engine.TransitionType.of(it.effect).moves }.mapNotNullTo(HashSet()) { it.to ?: it.from }
            val clips = tr.clips.filter { it.id in ids && it.text == null }
            if (clips.isEmpty()) null else tr.copy(clips = clips, transitions = single.filter { (it.to ?: it.from) in ids })
        }
        if (tracks.isEmpty()) return emptyMap()
        val plan = se.gendut.klipp.engine.LayerPlanner.plan(s.copy(sequence = q.copy(video = tracks, captions = emptyList())), transitions = false) { null }
        val out = HashMap<Long, MutableList<se.gendut.klipp.engine.Seg>>()
        for (l in plan?.layers.orEmpty()) for (sg in l.segs) if (sg.fx?.edgeMove == true) sg.clip?.let { out.getOrPut(it.id) { ArrayList() } += sg }
        return out
    }

    /**
     * The move at [t], null when there is none. A clip that starts a hair after its first frame's own time is shown on that
     * frame ([pausedPreviewEdge]): its move is then at its beginning. Farther outside the clip (it is shown there while one
     * of its values is dragged) it lies still.
     */
    fun geomAt(segs: List<se.gendut.klipp.engine.Seg>?, t: Double, fps: Double): se.gendut.klipp.engine.Geom? {
        val sg = segs?.firstOrNull { previewContains(t, it.start, it.end) }
            ?: segs?.firstOrNull { it.fx?.incoming == true && t < it.start && it.start - t <= 0.5 / fps.coerceAtLeast(1.0) + 1e-6 }
            ?: return null
        return sg.geomAt(t.coerceAtLeast(sg.start))?.takeUnless { it.identity }
    }
}

/**
 * Draws a still with the move on its clip's edge, as UpperLayers' drawGeom does for a layer's video: the same shader on
 * Android 13 and later, before that only the move, scale and turn. The layers and the shader are made when first needed.
 */
private class EdgeLayers(private val context: androidx.compose.ui.graphics.GraphicsContext) {
    private val layers = ArrayList<androidx.compose.ui.graphics.layer.GraphicsLayer>()
    // (in a wrapper: Android 10 looks up the class of a value typed RuntimeShader, see UpperLayers)
    private val shader: Lazy<TransitionBlurApi33>? = if (android.os.Build.VERSION.SDK_INT >= 33) lazy(LazyThreadSafetyMode.NONE) { TransitionBlurApi33() } else null

    /** The [index]th moving picture of this frame, in the clip's own frame [w]×[h] around [scope]'s origin. */
    fun draw(scope: DrawScope, index: Int, g: se.gendut.klipp.engine.Geom, w: Float, h: Float, opacity: Float, blend: androidx.compose.ui.graphics.BlendMode?,
             picture: DrawScope.(Float, androidx.compose.ui.graphics.BlendMode?) -> Unit) = with(scope) {
        if (shader != null && android.os.Build.VERSION.SDK_INT >= 33) {
            val pw = w.roundToInt().coerceAtLeast(1)
            val ph = h.roundToInt().coerceAtLeast(1)
            while (layers.size <= index) layers += context.createGraphicsLayer()
            val layer = layers[index]
            layer.record(IntSize(pw, ph)) { translate(pw / 2f, ph / 2f) { picture(1f, null) } }
            layer.renderEffect = shader.value.effect(pw.toFloat(), ph.toFloat(), g)
            layer.alpha = opacity
            layer.blendMode = blend ?: androidx.compose.ui.graphics.BlendMode.SrcOver
            translate(-pw / 2f, -ph / 2f) { drawLayer(layer) }
        } else withTransform({
            // (nothing outside the clip's own frame, as in the export)
            clipRect(-w / 2, -h / 2, w / 2, h / 2)
            translate(g.dx * w, g.dy * h)
            rotate(Math.toDegrees(g.turn.toDouble()).toFloat(), Offset.Zero)
            scale(g.scale, g.scale, Offset.Zero)
        }) { picture(opacity, blend) }
    }

    fun release() {
        layers.forEach { context.releaseGraphicsLayer(it) }
        layers.clear()
    }
}

/** Fetches the video-chain stills ([Frames.loadDeep]) of the clips under a resting playhead (the color page). */
@Composable
private fun DeepPrefetch(controller: ProjectController, state: EditorState, gs: GradeState) {
    val q = controller.snapshot.playable().sequence ?: return
    val ctx = LocalContext.current
    val t = minOf(state.monitorTime(), lastFrameAt(controller.snapshot) ?: Double.MAX_VALUE)
    val here = q.video.filter { it.enabled }.mapNotNull { tr -> tr.clips.firstOrNull { it.text == null && previewContains(t, it.start, it.end) } }
    // (only what can be seen: under a full-frame clip nothing is fetched – the same rule as the stills, coverFrom)
    val from = coverFrom(q, here.map { it.at(t).copy(kf = emptyMap()) }, t, setOfNotNull(state.live?.id, gs.live?.first), gs.grades, controller::uriOf)
    for (c in here.drop(from)) {
        val media = controller.uriOf(c.item) ?: continue
        val uri = se.gendut.klipp.engine.Proxies.videoUri(media)
        val sec = se.gendut.klipp.engine.FrameSnap.clip(c, uri).let { sc -> sc.sourceAt(sc.start + (t - sc.start).coerceIn(0.0, (sc.duration - FRAME).coerceAtLeast(0.0))) }
        // (asked again for every frame: by 25ths of a second, two frames of a 50 or 60 fps clip shared one ask)
        LaunchedEffect(c.id, uri, Math.round(sec * 1000.0)) {
            // only once the playhead has rested a moment (not for every frame stepped past)
            kotlinx.coroutines.delay(400)
            Frames.loadDeep(ctx, uri, sec)
        }
    }
}

/**
 * The frame at the clip edge being trimmed (whole frame, fitted), fast keyframe first and then exact. With a neighbor
 * at the edit point: two frames side by side – the outgoing clip's last frame and the incoming clip's first.
 */
@Composable
private fun TrimFrame(controller: ProjectController, v: TrimView, modifier: Modifier) {
    val main = trimImage(controller, v)
    val pair = v.pair?.let { trimImage(controller, it) }
    Canvas(modifier.fillMaxSize().clipToBounds().testTag(if (v.pair != null) "trimframe2" else "trimframe")) {
        drawRect(Color.Black)
        fun fit(i: ImageBitmap?, x0: Float, w: Float) {
            i ?: return
            val f = min(w / i.width, size.height / i.height)
            val iw = (i.width * f).roundToInt().coerceAtLeast(1)
            val ih = (i.height * f).roundToInt().coerceAtLeast(1)
            drawImage(i, dstOffset = IntOffset((x0 + (w - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw, ih))
        }
        if (v.pair == null) { fit(main, 0f, size.width); return@Canvas }
        val half = size.width / 2f
        val gap = 2.dp.toPx()
        val (left, right) = if (v.pairLeft) pair to main else main to pair
        fit(left, 0f, half - gap)
        fit(right, half + gap, half - gap)
        // the edit point between the two frames
        drawRect(K.Primary, Offset(half - gap / 2, 0f), androidx.compose.ui.geometry.Size(gap, size.height))
    }
}

/** One trim frame: the cached image right away, then a fast keyframe and the exact frame. */
@Composable
private fun trimImage(controller: ProjectController, v: TrimView): ImageBitmap? {
    val ctx = LocalContext.current
    // Keep the last frame during a trim or a proxy switch, but never across a relink,
    // a source replacement at the same address, or a new visit to this project.
    // The lookup tables are not Compose state. Observe their revisions, including
    // while the source still has no playable intermediate.
    controller.revision
    se.gendut.klipp.engine.ProRes.revision
    val visit = controller.snapshotEpoch
    val media = controller.uriOf(v.item) ?: return null
    val original = controller.originalUriOf(v.item) ?: media
    val revision = se.gendut.klipp.engine.SourceIds.revision
    val source = remember(original, revision) { se.gendut.klipp.engine.ScrubFrames.keyOf(original) }
    val proxyRevision = se.gendut.klipp.engine.Proxies.revision
    val uri = se.gendut.klipp.engine.Proxies.videoUri(media)
    val file = remember(uri, revision, proxyRevision) { se.gendut.klipp.engine.ScrubFrames.keyOf(uri) }
    var img by remember(visit, v.item, source) { androidx.compose.runtime.mutableStateOf<ImageBitmap?>(null) }
    // the time of the frame meant (the lookup takes the nearest frame); asked again for every frame – it went by 25ths of
    // a second, so at 50 or 60 fps a step of one frame often kept the frame before
    val at = se.gendut.klipp.sourceFrameTime(v.sec, v.ending, controller.snapshot.media.firstOrNull { it.id == v.item }?.fps)
    Frames.cached(uri, at)?.let { if (img !== it) img = it }
    LaunchedEffect(visit, v.item, source, media, file, Math.round(at * 1000.0)) {
        // (the scrub frame there: the file's own colours, for the grabber's to be compared with – and instead of them)
        val like = se.gendut.klipp.engine.ScrubFrames.load(media, at)?.second
        if (Frames.trusts(uri)) Frames.load(ctx, uri, at, exact = false)?.let { img = it } else like?.let { img = it }
        kotlinx.coroutines.delay(90)
        (Frames.loadAlike(ctx, uri, at, like) ?: Frames.loadDeep(ctx, uri, at))?.let { img = it.second }
    }
    return img
}

private fun ClipSnap.withLive(p: ClipProps): ClipSnap = copy(
    x = p.x?.toDouble() ?: x, y = p.y?.toDouble() ?: y, scale = p.scale.toDouble(), rotation = p.rotation.toDouble(), opacity = p.opacity.toDouble(),
    text = text?.copy(
        text = p.title ?: text.text, size = p.textSize.toDouble(),
        color = listOf(((p.textColor shr 16) and 255) / 255f, ((p.textColor shr 8) and 255) / 255f, (p.textColor and 255) / 255f, text.color.getOrElse(3) { 1f }),
        name = p.titleLook.ifEmpty { text.name },
    ),
)

/** The captions' stacking for a sequence, kept for the last one (each preview frame asks). */
private var shiftsFor: Pair<se.gendut.klipp.engine.SequenceSnap, Map<Long, Float>>? = null
private fun captionShifts(q: se.gendut.klipp.engine.SequenceSnap): Map<Long, Float> =
    shiftsFor?.takeIf { it.first === q }?.second
        ?: se.gendut.klipp.engine.CaptionStack.shifts(q.captions, q.captionTracks, q.width, q.height).also { shiftsFor = q to it }

/**
 * A layer's transparency (green screen, mask, crop – [se.gendut.klipp.engine.LayerFx.apply], the shader's math) for a
 * still, as a small image whose alpha is drawn over the still (DstIn). Computed at most 480 px wide (a few ms); the
 * last few are kept, so a still that is shown again (the player paused, a slider that moves) costs nothing.
 */
internal object LayerAlpha {
    private const val MAX_W = 480
    private val cache = object : java.util.LinkedHashMap<Any, ImageBitmap>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Any, ImageBitmap>?) = size > 6
    }

    private fun atTime(fx: se.gendut.klipp.engine.LayerFx, src: Double) =
        fx.copy(mask = fx.mask?.atFor(src, src), crop = fx.crop?.atFor(src, src))

    internal fun tryTwice(makeImage: () -> ImageBitmap?): ImageBitmap? {
        repeat(2) {
            try {
                makeImage()?.let { return it }
            } catch (e: RuntimeException) {
                if (e is kotlinx.coroutines.CancellationException) throw e
            }
        }
        CrashReport.note("preview: no key image after two attempts")
        return null
    }

    /** Same sampling as [make], without keeping a full resolution or hardware-backed source. */
    fun sample(raw: ImageBitmap): ImageBitmap {
        val width = raw.width.coerceAtMost(MAX_W)
        val height = (width.toFloat() * raw.height / raw.width).roundToInt().coerceAtLeast(1)
        val original = raw.asAndroidBitmap()
        val readable = if (original.config == android.graphics.Bitmap.Config.HARDWARE)
            original.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else original
        val small = android.graphics.Bitmap.createScaledBitmap(readable, width, height, true)
        return (if (small === original) small.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else small).asImageBitmap()
    }

    fun of(fx: se.gendut.klipp.engine.LayerFx, raw: ImageBitmap, src: Double, aspect: Float = raw.width.toFloat() / raw.height): ImageBitmap? {
        val at = atTime(fx, src)
        val key = if (at.key != null) Triple(at, raw, aspect) else Pair(at, aspect)
        synchronized(cache) { cache[key] }?.let { return it }
        val out = runCatching { make(at, raw, aspect) }.getOrNull() ?: return null
        synchronized(cache) { cache[key] = out }
        return out
    }

    /**
     * The paint that keeps of a layer what [alpha] keeps (DST_IN), the alpha image lying at [off] in size [size], its edge
     * values going on outside it (clamped) – so a picture's soft edge pixels go where its edge is cut away and stay where
     * it isn't.
     */
    fun paint(alpha: ImageBitmap, off: IntOffset, size: IntSize): android.graphics.Paint {
        val b = alpha.asAndroidBitmap()
        val shader = android.graphics.BitmapShader(b, android.graphics.Shader.TileMode.CLAMP, android.graphics.Shader.TileMode.CLAMP).apply {
            setLocalMatrix(android.graphics.Matrix().apply {
                setRectToRect(android.graphics.RectF(0f, 0f, b.width.toFloat(), b.height.toFloat()),
                    android.graphics.RectF(off.x.toFloat(), off.y.toFloat(), (off.x + size.width).toFloat(), (off.y + size.height).toFloat()),
                    android.graphics.Matrix.ScaleToFit.FILL)
            })
        }
        return android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
            this.shader = shader
            xfermode = android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_IN)
        }
    }

    internal fun make(fx: se.gendut.klipp.engine.LayerFx, raw: ImageBitmap, aspect: Float = raw.width.toFloat() / raw.height): ImageBitmap {
        val aw = raw.width.coerceAtMost(MAX_W).coerceAtLeast(1)
        val ah = (aw.toFloat() * raw.height / raw.width).roundToInt().coerceAtLeast(1)
        val colors = if (fx.key != null) {
            val b = raw.asAndroidBitmap().let { if (it.config == android.graphics.Bitmap.Config.HARDWARE) it.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else it }
            val small = android.graphics.Bitmap.createScaledBitmap(b, aw, ah, true)
            IntArray(aw * ah).also { small.getPixels(it, 0, aw, 0, 0, aw, ah) }
        } else null
        val px = IntArray(aw * ah)
        val rgb = FloatArray(3)
        for (y in 0 until ah) {
            val fy = (y + 0.5f) / ah
            for (x in 0 until aw) {
                val i = y * aw + x
                colors?.get(i)?.let { c -> rgb[0] = ((c shr 16) and 255) / 255f; rgb[1] = ((c shr 8) and 255) / 255f; rgb[2] = (c and 255) / 255f }
                val a = fx.apply(rgb, (x + 0.5f) / aw, fy, aspect)
                px[i] = ((a.coerceIn(0f, 1f) * 255f).roundToInt() shl 24)
            }
        }
        return android.graphics.Bitmap.createBitmap(px, aw, ah, android.graphics.Bitmap.Config.ARGB_8888).asImageBitmap()
    }
}

internal fun EditorState.overlayTime(): Double =
    pictureAt?.let { if (playing) it.toDouble() else playheadSec(it) } ?: monitorTime()

internal fun previewContains(t: Double, start: Double, end: Double): Boolean =
    // Round the timestamp itself. Subtracting half a microsecond from
    // 41.88 can leave 41.8799995 on the wrong side in binary floating point.
    Math.round(t * 1e6).let { us -> us >= Math.round(start * 1e6) && us < Math.round(end * 1e6) }

/** Whether [t] lies past a film of [duration] (s): from the slot after its end on – on the end itself its last frame shows. */
internal fun pastFilm(duration: Double?, t: Double, fps: Double): Boolean =
    duration != null && Math.round(t * fps.coerceAtLeast(1.0)) > Math.round(duration * fps.coerceAtLeast(1.0))

internal fun hasPreviewVideo(q: SequenceSnap, t: Double): Boolean {
    // The mask sits above the player. A fractional seam in the edit list
    // must not paint over a continuous cut. Require pictures on both sides
    // so a lone out, a leading gap or a disabled neighbour stays empty.
    var previousEnd = Double.NEGATIVE_INFINITY
    var nextStart = Double.POSITIVE_INFINITY
    for (track in q.video) if (track.enabled) {
        for (c in track.clips) {
            if (!c.enabled || c.text != null || c.duration <= 0.0) continue
            if (previewContains(t, c.start, c.end)) return true
            if (kotlin.math.abs(t - q.duration) <= Layer.EDGE && kotlin.math.abs(c.end - q.duration) <= Layer.EDGE) return true
            if (c.end <= t + Layer.EDGE) previousEnd = maxOf(previousEnd, c.end)
            if (c.start > t) nextStart = minOf(nextStart, c.start)
        }
    }
    return nextStart <= previousEnd + se.gendut.klipp.engine.LiveCuts.VIDEO_GAP_EPSILON_S
}

/**
 * The clip of a track the preview shows at [t]: the one covering it (a frame's float time a hair early still counts).
 * On a clip's very end it counts only at the film's end ([filmEnd]), where the player stands on the last frame – on a
 * clip ending anywhere else that frame is the next picture's: a clip on an upper track lay over the clip under it for
 * the frame after its end (and a title over the next clip's picture).
 */
internal fun previewClipAt(clips: List<se.gendut.klipp.engine.ClipSnap>, t: Double, filmEnd: Double): se.gendut.klipp.engine.ClipSnap? =
    clips.firstOrNull { previewContains(t, it.start, it.end) }
        ?: clips.firstOrNull { kotlin.math.abs(t - filmEnd) <= Layer.EDGE && kotlin.math.abs(it.end - filmEnd) <= Layer.EDGE }

/** Same first-sample rule as the video chain, with the last sample as
 * fallback at EOF. Never pick a sample outside the source trim. */
internal fun outFrameTime(sec: Double, bounds: ClosedFloatingPointRange<Double>, samples: HoldTarget.Samples): Double? {
    val us = Math.round(sec * 1e6)
    val sample = HoldTarget.find(HoldPick.From, us, 0L, 0L, samples).us
    if (sample < Math.round(bounds.start * 1e6) || sample >= Math.round(bounds.endInclusive * 1e6)) return null
    return sample / 1e6
}

internal data class PausedEdge(val slot: Long, val ids: Set<Long>)

/**
 * The incoming composition wins on every track. On a clip's start the player shows it itself (measured on both phones,
 * SDR, HDR and film) – except where a clip starts or ends a hair after the frame's own time: there the frame lies in the
 * sliver before the cut, and the player stood black, or on the clip before. Only at an exact video out
 * into empty space, inspect the previous project frame without seeking back.
 * Keep transitions on their own renderer and resolve playable media by id.
 * [visibleFrom]: the track (its index in the sequence) from which up anything can be seen on a slot – an edge or a
 * transition under a clip that covers the frame is nobody's business ([visibleTracksFrom]).
 */
internal fun pausedPreviewEdge(q: SequenceSnap, slot: Long, fps: Double, visibleFrom: (Long) -> Int = { 0 }): PausedEdge? {
    if (slot <= 0 || !fps.isFinite() || fps < 1.0) return null
    fun frame(t: Double) = Math.round(t * fps)
    var incoming = false
    var outgoing = false
    var occupied = false
    // a boundary on this frame, but after its time (2 µs: the player's own rounding)
    var late = false
    fun after(t: Double) = t - slot / fps > 2e-6
    // (what starts here is seen on this slot, what ends here on the one before)
    val here = visibleFrom(slot)
    val before = visibleFrom(slot - 1)
    for ((i, tr) in q.video.withIndex()) if (tr.enabled && i >= minOf(here, before)) {
        if (i >= here && tr.transitions.any { slot >= frame(it.start) && slot < frame(it.end) }) return null
        for (c in tr.clips) if (c.enabled) {
            val start = frame(c.start)
            val end = frame(c.end)
            if (i >= here && start <= slot && slot < end) {
                occupied = true
                if (start == slot && c.text == null) { incoming = true; if (after(c.start)) late = true }
            }
            if (i >= before && end == slot && start < end && c.text == null) { outgoing = true; if (after(c.end)) late = true }
        }
    }
    val display = when {
        incoming && late -> slot
        occupied || !outgoing -> return null
        q.captions.any { frame(it.start) <= slot && slot < frame(it.end) } -> return null
        else -> slot - 1
    }
    val ids = LinkedHashSet<Long>()
    val shown = if (display == slot) here else before
    for ((i, tr) in q.video.withIndex()) if (tr.enabled) {
        if (i >= shown && display != slot && tr.transitions.any { display >= frame(it.start) && display < frame(it.end) }) return null
        // (a title is drawn over every picture, whatever track it is on: never covered)
        tr.clips.firstOrNull { it.enabled && frame(it.start) <= display && display < frame(it.end) }
            ?.let { if (i >= shown || it.text != null) ids.add(it.id) }
    }
    return PausedEdge(display, ids)
}

/**
 * The lowest track (its index in [q]) that can be seen on [slot]: the topmost one whose clip there covers the frame
 * ([coverFrom]), 0 when none does. The clips are taken by the slots their edges round to, as [pausedPreviewEdge] takes them.
 */
internal fun visibleTracksFrom(q: SequenceSnap, slot: Long, fps: Double, liveIds: Set<Long>, grades: Map<Long, se.gendut.klipp.engine.ClipGrade>?,
                               uriOf: (Long) -> android.net.Uri?): Int {
    val t = slot / fps
    val on = q.video.withIndex().filter { it.value.enabled }.mapNotNull { (i, tr) ->
        tr.clips.firstOrNull { it.enabled && Math.round(it.start * fps) <= slot && slot < Math.round((it.start + it.duration) * fps) }?.let { i to it }
    }
    if (on.isEmpty()) return 0
    val k = coverFrom(q, on.map { it.second.at(t).copy(kf = emptyMap()) }, t, liveIds, grades, uriOf)
    return if (k == 0) 0 else on[k].first
}

/**
 * Where what can be seen begins in [stackAt] (the clips at [t], bottom track first, with their values at [t]): the top
 * clip covering the whole frame opaque ([se.gendut.klipp.engine.StackCover.coversAt], as playback leaves out what it
 * covers) – nothing under it is fetched, graded or drawn. 0 when none covers. Not a clip in a transition or fade at [t],
 * nor one of [liveIds] (being changed – its motion in EditorState.live, its crop/mask/key in GradeState.live: the drag may
 * be opening it up while the saved grade still covers); without [grades] (stabilization, mask unknown) none.
 * Reads [se.gendut.klipp.engine.CoverSizes.revision]: a size becoming known recomposes.
 */
internal fun coverFrom(q: SequenceSnap, stackAt: List<ClipSnap>, t: Double, liveIds: Set<Long>, grades: Map<Long, se.gendut.klipp.engine.ClipGrade>?,
                       uriOf: (Long) -> android.net.Uri?): Int {
    se.gendut.klipp.engine.CoverSizes.revision
    if (grades == null) return 0
    val inTransition = q.video.filter { it.enabled }.flatMap { tr ->
        tr.transitions.filter { x -> t >= x.start - 1e-6 && t <= x.end + 1e-6 }.flatMap { listOfNotNull(it.from, it.to) }
    }.toSet()
    return stackAt.indices.reversed().firstOrNull { i ->
        val c = stackAt[i]
        c.id !in inTransition && c.id !in liveIds &&
            se.gendut.klipp.engine.StackCover.coversAt(c, q.width, q.height, se.gendut.klipp.engine.CoverSizes.of(uriOf(c.item)), grades[c.id])
    } ?: 0
}

/** How far (source seconds, at normal speed) a clip's still may be from the place shown while scrubbing. */
private const val STILL_LAG_S = 0.3

/** How long after it was asked for a graded still is shown while scrubbing, wherever the playhead has gone since. */
private const val GRADE_FRESH_MS = 250L

/**
 * Whether a clip's graded still is shown: for its own frame always; while a finger moves, one of a still near the place
 * shown ([nearNow]), and while scrubbing also the newest one asked for at most [GRADE_FRESH_MS] ago ([ageMs]) of a still
 * that was near its place then ([nearThen]) – scrubbing fast, the place moved on further than the still's lag while it
 * was graded, and the ungraded still was shown instead.
 */
internal fun showGraded(moving: Boolean, scrubbing: Boolean, nearNow: Boolean, nearThen: Boolean, ageMs: Long, sameFrame: Boolean): Boolean =
    sameFrame || (moving && (nearNow || (scrubbing && nearThen && ageMs <= GRADE_FRESH_MS)))

/** The long side stills are graded at while scrubbing. */
internal const val SCRUB_GRADE_PX = 640

/** [b] at [SCRUB_GRADE_PX] on its long side (a scrub frame scaled up too: one size for every still of a scrub). */
internal fun scrubSized(b: android.graphics.Bitmap): android.graphics.Bitmap {
    val long = maxOf(b.width, b.height)
    if (long == SCRUB_GRADE_PX) return b
    val src = if (b.config == android.graphics.Bitmap.Config.HARDWARE) b.copy(android.graphics.Bitmap.Config.ARGB_8888, false) else b
    val k = SCRUB_GRADE_PX.toFloat() / long
    return android.graphics.Bitmap.createScaledBitmap(src, (src.width * k).roundToInt().coerceAtLeast(1), (src.height * k).roundToInt().coerceAtLeast(1), true)
}

/**
 * Which still the paused preview may show before the video chain's own ([Frames.loadDeep]) is read. Android's frame
 * grabber decodes some files with another YUV matrix or its own conversion (vivo: BT.2020 material, see [StillColor]);
 * on log material the mean-chroma check lets that through, and a film node then makes it wildly saturated. On the
 * timeline's last frame with nothing after it ([pausedPreviewEdge]) the monitor's own still is what is shown, and the
 * grabber's stood a few hundred ms before the chain's replaced it – the flash on the vivo. A clip graded through a film
 * therefore waits for the chain's still (the player's frame or the last graded picture stands meanwhile); the grabber's
 * comes only where the chain makes none.
 * Not only on an exact cut: a seek taken for a scrub (a programmatic move, RealMode) is no exact cut until it settles,
 * and the grabber's cached still at the last frame stood 0.2–1.1 s under the film (OnePlus 12, test after 611). HLG has
 * no scrub frames and no chain still: the grabber's Android conversion flickered dark under the film on every seek.
 */
internal object StillOrder {
    /** Whether the grabber's still may stand in (from the cache, or while the chain's is read). */
    fun grabberFirst(deep: Boolean, fallback: Boolean, film: Boolean): Boolean = !film && !(deep && fallback)

    /** Whether the chain's still is read before anything else of the ordinary path. */
    fun chainFirst(deep: Boolean, fallback: Boolean, film: Boolean): Boolean = film || (deep && fallback)

    /**
     * Whether the grabber's still may be read at all, as the last resort. For a film clip never while the place moves
     * or a seek settles ([moving]: scrubbing, or a landing not yet done) – the scrub frame, the chain's still, the last
     * picture or the player's frame stand instead; settled, only when nothing else of the clip is there ([hasOther]).
     */
    fun grabberLast(film: Boolean, moving: Boolean, hasOther: Boolean): Boolean = !film || (!moving && !hasOther)
}

/**
 * A film clip's still of an HDR file (no proxy): [Frames.loadDeep] gave none (VideoStill.usable is SDR only), and at the
 * timeline's end the grabber's Android tone mapping stood under the film – chroma 67 → 51 and a brightness change for
 * ~0.7 s on the vivo (HLG chart, after 611). The chain then reads the frame tone-mapped as the main player
 * ([se.gendut.klipp.engine.MainFrames.hdrMode], as freeze frames do: FrameHolds.toneFor), cached under its own key – a
 * clip without a film and every SDR file keep their stills exactly as before.
 */
internal object FilmHdrStill {
    /** The composition HDR mode the still is read with for a player in [playerMode]. */
    fun tone(playerMode: Int): Int = se.gendut.klipp.engine.FrameHolds.toneFor(playerMode)

    /** The cache key's suffix of such a still, or null where it isn't one: no film, an SDR file or one not yet known. */
    fun suffix(film: Boolean, hdr: Boolean?, playerMode: Int): String? = if (film && hdr == true) "dh" + tone(playerMode) + se.gendut.klipp.engine.VideoPipeline.sampleTag else null
}

/** When the preview draws its own picture over the player's (see LivePreview). */
internal object PreviewPaint {
    /**
     * Whether the last picture stands in for one not ready yet: while scrubbing, and let go on a clip's end ([clipEnd]) –
     * where the player has only the gap's black, not where it shows that very frame ([playerHasIt], the film's end).
     */
    fun lastStands(scrubbing: Boolean, clipEnd: Boolean, playerHasIt: Boolean): Boolean = scrubbing || (clipEnd && !playerHasIt)

    /**
     * Whether the preview draws its stills: when every clip's (graded) still is ready – or, forced (a rebuild, a new
     * look), when there is nothing else to show: no frame of the player's and no last whole picture of its own. A forced
     * preview drew regardless, black and then the raw still over the player's valid frame.
     * [playing]: the player is being built again in the middle of playback (a mask, a node) – its last frame still stands
     * on the surface until the new one's first: only a finished still goes over it, never black (a blink of 0.15 s).
     * [surfaceHeld]: the same paused – a rebuild (a clip moved, a pre-render ready) keeps the surface's last frame, and
     * black went over it for 0.1 s (measured on the vivo).
     */
    fun draws(allReady: Boolean, force: Boolean, playerShowing: Boolean, hasLastPicture: Boolean, playing: Boolean = false, surfaceHeld: Boolean = false): Boolean =
        allReady || (force && !playerShowing && !hasLastPicture && !playing && !surfaceHeld)
}
