package se.gendut.klipp

import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.runtime.key
import androidx.compose.runtime.snapshotFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.ClipSnap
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
    /** Scrubbing: graded small ([SCRUB_GRADE_PX]) – fast enough to keep up with the finger. */
    val scrub: Boolean = false,
    /** The still belonged near the place shown when it was asked for (see [GradedStill.ok]). */
    val near: Boolean = true,
)

/**
 * A graded still: the image, its source time, and when it was asked for. (Not what it was graded from: that held the
 * source still – up to a 16 MB deep one, outside [Frames]' budget – for as long as the graded one was kept, and nothing
 * read it.)
 */
private class GradedStill(val img: ImageBitmap, val at: Double, val near: Boolean, val askedMs: Long)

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
    private val retrievers = object : LinkedHashMap<Uri, MediaMetadataRetriever>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, MediaMetadataRetriever>?): Boolean {
            if (size > 3) { runCatching { eldest?.value?.release() }; return true }
            return false
        }
    }
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "frames").apply { isDaemon = true } }
        .asCoroutineDispatcher()

    private val extractors = object : LinkedHashMap<Uri, android.media.MediaExtractor>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, android.media.MediaExtractor>?): Boolean {
            if (size > 3) { runCatching { eldest?.value?.release() }; return true }
            return false
        }
    }

    /** Pictures (a photo, a logo): the same image at every time, decoded once. */
    private val pictures = object : LinkedHashMap<Uri, ImageBitmap>(4, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Uri, ImageBitmap>?) = size > 6
    }
    fun cachedPicture(uri: Uri): ImageBitmap? = synchronized(pictures) { pictures[uri] }
    /** A picture's image at the preview's size (see [se.gendut.klipp.engine.Stills]). */
    suspend fun loadPicture(context: Context, uri: Uri): ImageBitmap? {
        cachedPicture(uri)?.let { return it }
        return withContext(worker) {
            cachedPicture(uri) ?: se.gendut.klipp.engine.Stills.thumbnail(context, uri, se.gendut.klipp.engine.Perf.previewWidth())?.asImageBitmap()
                ?.also { synchronized(pictures) { pictures[uri] = it } }
        }
    }

    /**
     * The cache's name for a frame. An exact frame goes by its time to the millisecond: the name counted 25ths of a second,
     * so in a 50 or 60 fps clip two frames next to each other had one name – a step of one frame showed the same
     * picture again, and a grade or a tracked window was judged on the frame beside the one asked for. (A frame only
     * roughly placed – not [exact] – may share one within a 25th.)
     */
    fun key(uri: Uri, sec: Double, exact: Boolean) = if (exact) "$uri@${Math.round(sec * 1000.0)}e" else "$uri@${(sec * 25).roundToInt()}s"

    /** What the preview's still for a clip is fetched by: the clip, its file, the source time to the millisecond, the kind. */
    data class StillAsk(val clip: Long, val uri: String, val ms: Long, val deep: Boolean)
    fun stillAsk(clip: Long, uri: Uri, sec: Double, deep: Boolean) = StillAsk(clip, uri.toString(), Math.round(sec * 1000.0), deep)
    fun cached(uri: Uri, sec: Double): ImageBitmap? = synchronized(cache) { cache[key(uri, sec, true)] }
    /** The still through the video chain ([loadDeep]), if it is in the cache. */
    fun cachedDeep(uri: Uri, sec: Double): ImageBitmap? = synchronized(cache) { cache[key(uri, sec, true) + "d"] }

    /**
     * The exact frame through the video chain playback uses (se.gendut.klipp.engine.VideoStill): values below black and
     * above white kept, for the color page's grade preview. null where that isn't possible (HDR, 8-bit chain, no YUV
     * sampling, a failure) – the caller keeps the ordinary still.
     */
    suspend fun loadDeep(context: Context, uri: Uri, sec: Double): Pair<Double, ImageBitmap>? = (deep(context, uri, sec) as? Deep.Got)?.let { it.sec to it.img }

    /** What the chain's still gave: the picture, none (the chain can't make one here, or failed), or refused ([Deep.Held]). */
    private sealed interface Deep {
        class Got(val sec: Double, val img: ImageBitmap) : Deep
        object None : Deep
        /** An earlier read's job of the chain's isn't confirmed stopped ([se.gendut.klipp.engine.StopGate]): nothing was read. */
        object Held : Deep
    }

    private suspend fun deep(context: Context, uri: Uri, sec: Double): Deep {
        val k = key(uri, sec, true) + "d"
        synchronized(cache) { cache[k] }?.let { return Deep.Got(sec, it) }
        return withContext(worker) {
            synchronized(cache) { cache[k] }?.let { return@withContext Deep.Got(sec, it) }
            if (!se.gendut.klipp.engine.VideoStill.usable(context, uri)) return@withContext Deep.None
            val b = try {
                se.gendut.klipp.engine.VideoStill.grab(context, uri, sec, se.gendut.klipp.engine.Perf.previewWidth())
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
    private fun syncNear(context: Context, uri: Uri, sec: Double, lo: Double, hi: Double): Double? {
        // if opening fails the object is released (otherwise a native object leaked on every scrub step on a broken file)
        val x = extractors[uri] ?: android.media.MediaExtractor().also { e ->
            try {
                e.setSource(context, uri)
                val v = (0 until e.trackCount).firstOrNull { e.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true }
                    ?: error("no video track")
                e.selectTrack(v)
            } catch (t: Throwable) {
                e.release()
                throw t
            }
            extractors[uri] = e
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
    suspend fun loadTimed(context: Context, uri: Uri, sec: Double, exact: Boolean = true, lo: Double = 0.0, hi: Double = Double.MAX_VALUE): Pair<Double, ImageBitmap>? {
        synchronized(cache) { cache[key(uri, sec, true)] }?.let { return sec to it }
        return withContext(worker) {
            runCatching {
                val at = if (exact) sec else (runCatching { syncNear(context, uri, sec, lo, hi) }.getOrNull() ?: sec)
                val fast = !exact && at != sec
                val k = if (fast) "$uri@k${(at * 1000).roundToInt()}" else key(uri, sec, true)
                synchronized(cache) { cache[k] }?.let { return@runCatching at to it }
                val r = retrievers[uri] ?: MediaMetadataRetriever().also { m ->
                    try { m.setSource(context, uri) } catch (t: Throwable) { m.release(); throw t }
                    retrievers[uri] = m
                }
                val us = (at * 1_000_000).toLong()
                val opt = if (fast) MediaMetadataRetriever.OPTION_CLOSEST_SYNC else MediaMetadataRetriever.OPTION_CLOSEST
                val px = se.gendut.klipp.engine.Perf.previewWidth()
                // (decoding happens in mediaserver, not on this thread – a performance hint here does nothing)
                // a proxy stored with headroom: its values back (see Headroom)
                val f = se.gendut.klipp.engine.Headroom.fix(uri, if (android.os.Build.VERSION.SDK_INT >= 27) r.getScaledFrameAtTime(us, opt, px, px) else r.getFrameAtTime(us, opt))
                val img = f?.asImageBitmap() ?: return@runCatching null
                put(k, img)
                at to img
            }.getOrNull()
        }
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
) {
    // everything the preview keeps (the graded stills, the last picture, the stills and titles) is the project's whose
    // timeline is shown: the projects page opens another project with the preview in place, and the kept pictures were
    // found by clip id alone – ids start at 1 in every project, so a clip of the new one was shown the old one's graded
    // picture (a copied project: the same clips and times, only the grade differs). Keyed by the project the snapshot was
    // read in, not the one chosen: that changes before the new timeline is there
    ForProject(controller.snapshotProject) { LivePreviewOf(controller, state, modifier, gs, look, force, playerShowing) }
}

/**
 * [content] with everything it remembers belonging to [project]: another project starts it afresh, its kept state
 * forgotten and its effects (a grading still running) cancelled. The same project keeps it as before.
 */
@Composable
internal fun ForProject(project: String, content: @Composable () -> Unit) {
    key(project) { content() }
}

@Composable
private fun LivePreviewOf(
    controller: ProjectController, state: EditorState, modifier: Modifier, gs: GradeState?,
    look: se.gendut.klipp.engine.Look, force: Boolean, playerShowing: Boolean,
) {
    // the graded stills, kept while the preview is away (remembered before the returns below): when the player is
    // rebuilt after a change (no frame for a moment, see [force]) the last graded still is shown at once instead of the
    // ungraded (log) one while the new grade is worked out – with a film node on the CPU that took a few hundred ms, a
    // visible flash every time a value was changed
    // (with its source time: an older one is only shown for the same frame, or while dragging/scrubbing)
    val graded = remember { mutableStateMapOf<Long, GradedStill>() }
    // (gone: the titles follow the playhead again)
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { state.pictureAt = null } }
    // the last image shown at the bottom: shown instead of black until a new clip's first frame is decoded – and the
    // playhead's time then (the titles over it are drawn for that time meanwhile). Only within one drag: forgotten when
    // the preview rests, so a new drag never starts with a picture from an earlier one
    val lastBottom = remember { arrayOfNulls<ImageBitmap>(1) }
    val lastBottomAt = remember { floatArrayOf(Float.NaN) }
    // the last whole picture drawn (the clip with the layers over it and its titles), kept for the moment a clip just
    // scrubbed into has no still yet: the bottom picture alone dropped the layers and titles for that moment – a frame of
    // the clip under without its picture-in-picture or title, measured on the vivo scrubbing back over a cut
    val lastScene = androidx.compose.ui.graphics.rememberGraphicsLayer()
    val hasScene = remember { booleanArrayOf(false) }
    // shown while dragging a slider/in the image/a color wheel, scrubbing, or when the player has no frame yet
    state.trimView?.let { SideEffect { if (state.pictureAt != null) state.pictureAt = null }; TrimFrame(controller, it, modifier); return }
    val live = state.live?.takeUnless { it.isAudio }
    if (live == null && !state.scrubbing && gs?.live == null && gs?.shownKey == null && !force) {
        // the color page at rest: the still through the video chain is fetched ahead, so a drag starts with it
        if (gs?.active == true && !state.playing) DeepPrefetch(controller, state)
        // (no picture of its own: the titles follow the playhead; the last picture is forgotten)
        SideEffect { if (state.pictureAt != null) state.pictureAt = null; lastBottom[0] = null; lastBottomAt[0] = Float.NaN; hasScene[0] = false }
        return
    }
    val q = controller.snapshot.playable().sequence ?: return
    val ctx = LocalContext.current
    val t = state.playhead.toDouble()
    val w = q.width.coerceAtLeast(2)
    val h = q.height.coerceAtLeast(2)
    val filmEnd = q.video.flatMap { it.clips }.maxOfOrNull { it.end } ?: 0.0
    // V1 at the bottom; clips covering the playhead (the selected clip is shown even if the playhead is outside it)
    val layers = q.video.filter { it.enabled }.mapNotNull { tr ->
        previewClipAt(tr.clips, t, filmEnd) ?: live?.let { l -> tr.clips.firstOrNull { it.id == l.id } }
    }.map { c -> c.at(t).copy(kf = emptyMap()).let { if (live != null && it.id == live.id) it.withLive(live) else it } }
    // latest frame per clip, with its own source time – shown until the next one is decoded (never black in between)
    val frames = remember { mutableStateMapOf<Long, Pair<Double, ImageBitmap>>() }
    // stills already in the cache (written into frames after composition)
    val hits = HashMap<Long, Pair<Double, ImageBitmap>>()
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
    for (c in layers) if (c.text == null) {
        val media = controller.uriOf(c.item) ?: continue
        if (se.gendut.klipp.engine.Stills.isStillFile(media)) {
            pictures += c.id
            Frames.cachedPicture(media)?.let { hits[c.id] = 0.0 to it }
            LaunchedEffect(media) { Frames.loadPicture(ctx, media)?.let { frames[c.id] = 0.0 to it } }
            continue
        }
        // the proxy when there is one: 1080p with dense keyframes = much faster stills while scrubbing
        val uri = se.gendut.klipp.engine.Proxies.videoUri(media)
        // (the clip as playback reads it: its in point on its own frames, see FrameSnap – the still is playback's frame)
        @Suppress("NAME_SHADOWING") val c = se.gendut.klipp.engine.FrameSnap.clip(c, uri)
        val sec = srcSec(c)
        val lo = c.sourceIn
        val hi = c.sourceIn + c.duration * c.speed
        LaunchedEffect(media) { se.gendut.klipp.engine.ScrubFrames.ensure(ctx, media) }
        // on the color page the still comes through the video chain (super-whites and sub-blacks kept for the grade)
        val deep = gs?.active == true
        // exact frame from the cache, otherwise (while the finger drags) the low-res scrub frame already in memory
        ((if (deep) Frames.cachedDeep(uri, sec) else null)?.let { sec to it } ?: Frames.cached(uri, sec)?.let { sec to it }
            ?: if (state.scrubbing) se.gendut.klipp.engine.ScrubFrames.peek(media, sec, lo, hi, read = true) else null)
            ?.let { hits[c.id] = it }
        // while the finger drags: the scrub frame (low-res, immediate) or the nearest keyframe; the exact frame at full
        // resolution once the playhead has rested for a moment or the finger is lifted
        // (asked again for every frame and every file: by 25ths of a second, two frames of a 50 or 60 fps clip shared one
        // ask and the second kept the first's picture; a proxy that became ready, or a relink, asked nothing new)
        LaunchedEffect(Frames.stillAsk(c.id, uri, sec, deep)) {
            if (state.scrubbing) {
                val quick = se.gendut.klipp.engine.ScrubFrames.load(media, sec, lo, hi)
                if (quick != null) { frames[c.id] = quick; se.gendut.klipp.engine.ScrubFrames.prefetch(media, sec, lo, hi) }
                else Frames.loadTimed(ctx, uri, sec, exact = false, lo = lo, hi = hi)?.let { frames[c.id] = it }
                kotlinx.coroutines.delay(120)
            }
            if (deep) Frames.cachedDeep(uri, sec)?.let { frames[c.id] = sec to it; return@LaunchedEffect }
            Frames.loadTimed(ctx, uri, sec, exact = true)?.let { frames[c.id] = it }
            // then the same frame through the video chain (takes a few hundred ms; the ordinary still is shown meanwhile)
            if (deep) Frames.loadDeep(ctx, uri, sec)?.let { frames[c.id] = it }
        }
    }
    // the clip's grade (color page) and the timeline look: on the GPU (AGSL, milliseconds), otherwise on the
    // CPU at half resolution. A dedicated thread: only the latest request waits, nothing queues up.
    val ungraded = HashSet<Long>()
    val shownTimes = HashMap<Long, Double>()
    // the preview goes away: the window is drawn for the playhead again
    if (gs != null) androidx.compose.runtime.DisposableEffect(gs) { onDispose { gs.stillTimes = emptyMap() } }
    for (c in layers) if (c.text == null) {
        val (srcTime, src) = hits[c.id] ?: frames[c.id] ?: continue
        shownTimes[c.id] = srcTime
        // "show key" on the color page: the node's key in grayscale (without the look)
        val keyNode = gs?.shownKey?.takeIf { it.first == c.id }?.second
        // tracked windows: where they are at the shown still's own source time – not the playhead's (during a
        // scrub the image is a keyframe or the previous frame, and the window then landed beside the object)
        val g = gs?.pictureGrade(c.id)?.takeUnless { it.isNeutral && keyNode == null }?.at(srcTime)
        if (g == null && look.isNeutral) { ungraded += c.id; continue }
        val lk = if (keyNode != null) se.gendut.klipp.engine.Look.NONE else look
        val tag = Triple(src, g, if (keyNode != null) keyNode else look)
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
            val req by androidx.compose.runtime.rememberUpdatedState(GradeReq(tag, src, g, lk, keyNode, interacting, srcTime, scrub = state.scrubbing, near = near(c, srcTime)))
            val filmRef = se.gendut.klipp.engine.CompositionBuilder.filmRefOf(controller.uriOf(c.item))
            LaunchedEffect(Unit) {
                var done: GradeReq? = null
                snapshotFlow { req }.distinctUntilChanged().conflate().collect { first ->
                    // the time limit counts from the previous frame: during a drag the latest position is graded every
                    // 66 ms at most instead of on every pointer event (less garbage, no queue); scrubbing, every 33 ms
                    val gap = if (first.scrub) GradeWorker.SCRUB_GAP_MS else GradeWorker.MIN_GAP_MS
                    val wait = GradeWorker.lastRun + gap - android.os.SystemClock.uptimeMillis()
                    if (wait > 0) kotlinx.coroutines.delay(wait)
                    // the latest request after the wait – not the one that started it: grading the older one put the
                    // picture a wait behind the finger, past the still's lag when scrubbing fast, and it wasn't shown
                    val r = req
                    if (r == done) return@collect
                    done = r
                    val asked = android.os.SystemClock.uptimeMillis()
                    GradeWorker.lastRun = asked
                    val out = kotlinx.coroutines.withContext(GradeWorker.dispatcher) { GradeWorker.hinted {
                        // scrubbing: always at the same small size – the film's programs are made for one size (a new
                        // size rebuilt them), and a full frame through the film took 70–100 ms on the OnePlus (a scrub
                        // still about 10): the picture stood still or showed the ungraded one meanwhile
                        val b = r.src.asAndroidBitmap().let { if (r.scrub) scrubSized(it) else it }
                        se.gendut.klipp.engine.GpuGrade.apply(b, r.g, r.look, r.keyNode, filmColorOnly = true, filmRef = filmRef)?.asImageBitmap() ?: run {
                            var small = android.graphics.Bitmap.createScaledBitmap(b, 480, (480f * b.height / b.width).roundToInt().coerceAtLeast(1), true)
                            if (r.g != null) small = r.g.applyTo(small, r.keyNode, filmRef)
                            r.look.applyTo(small).asImageBitmap()
                        }
                    } }
                    graded[c.id] = GradedStill(out, r.at, r.near, asked)
                }
            }
        }
    }
    // titles are rendered at half resolution on a background thread; the previous image is shown until the new one is ready
    val titles = remember { mutableStateMapOf<Long, ImageBitmap>() }
    // (a title whose picture couldn't be drawn: the preview doesn't wait for it)
    val titleFailed = remember { mutableStateMapOf<Long, Boolean>() }
    val halves = HashMap<Long, TextSnap>()
    for (c in layers) {
        val text = c.text ?: continue
        val half = TextSnap(text.text, text.size / 2, text.x?.div(2), text.y?.div(2), text.color, text.name)
        halves[c.id] = half
        LaunchedEffect(c.id, half, w, h) {
            val img = TitleBitmaps.cached(half, w / 2, h / 2)
                ?: withContext(Dispatchers.Default) { runCatching { TitleBitmaps.get(half, w / 2, h / 2) }.getOrNull() } ?: run { titleFailed[c.id] = true; return@LaunchedEffect }
            titleFailed.remove(c.id)
            titles[c.id] = img
        }
    }
    // a graded still for what is shown: the same frame, or (while a finger moves) the previous one – one frame late is
    // better than an ungraded flash, but another frame's picture is not shown when the player merely has no frame
    val moving = state.scrubbing || live != null || gs?.live != null
    fun stillFor(c: ClipSnap) = (hits[c.id] ?: frames[c.id])?.takeIf { near(c, it.first) }
    // scrubbing fast, the place moves on further than the still's lag while a still is graded: a graded still asked for
    // at most [GRADE_FRESH_MS] ago (of a still near its place then) is the newest there is – shown, never the ungraded one
    val now = android.os.SystemClock.uptimeMillis()
    fun gradedFor(c: ClipSnap): ImageBitmap? = graded[c.id]?.takeIf { gr ->
        showGraded(moving, state.scrubbing, near(c, gr.at), gr.near, now - gr.askedMs,
            sameFrame = (hits[c.id] ?: frames[c.id])?.first?.let { at -> kotlin.math.abs(gr.at - at) < 1e-3 } == true)
    }?.img
    val bottom = layers.firstOrNull { it.text == null }
    // (only a picture as it is shown: graded, or a clip without a grade – the last picture is shown when the next isn't
    // ready, and an ungraded one there was a flash of the ungraded clip at the start of every scrub)
    val bottomImg = bottom?.let { b -> stillFor(b)?.let { gradedFor(b) ?: it.second.takeIf { b.id in ungraded } } }
    // write after composition, and drop images for clips no longer shown
    SideEffect {
        if (bottomImg != null) { lastBottom[0] = bottomImg; lastBottomAt[0] = t.toFloat() }
        // (no clip under the playhead – a gap: the picture before it isn't brought back on the other side)
        else if (bottom == null) { lastBottom[0] = null; lastBottomAt[0] = Float.NaN }
        val ids = layers.mapTo(HashSet()) { it.id }
        // the same image and time are not written again (Pair compares by content – otherwise a new write every composition)
        hits.forEach { (id, p) -> if (frames[id] != p) frames[id] = p }
        if (gs != null && gs.stillTimes != shownTimes) gs.stillTimes = HashMap(shownTimes)
        ungraded.forEach { graded.remove(it) }
        for (m in listOf(frames, graded, titles)) (m.keys - ids).forEach { m.remove(it) }
        (titleFailed.keys - ids).forEach { titleFailed.remove(it) }
    }
    // until every clip's first graded still is ready, nothing is drawn: the player's frame underneath (already graded)
    // shows through. Otherwise every drag began with a flash of the ungraded (log) still, or black. Forced (a rebuild, a
    // new look): the same while the player has a frame to show – it was covered with black and then the raw still; only
    // with no frame of the player's and no last picture of its own is what there is drawn (never a graded clip's raw still)
    // (and every title's picture: without it the preview stood without its title for the moment it took to draw)
    val allReady = layers.all { c ->
        if (c.text != null) titleFailed[c.id] == true || (halves[c.id]?.let { TitleBitmaps.cached(it, w / 2, h / 2) } ?: titles[c.id]) != null
        else if (c.id in ungraded) stillFor(c) != null else stillFor(c) != null && gradedFor(c) != null
    }
    val ready = PreviewPaint.draws(allReady, force, playerShowing, hasScene[0])
    // the picture behind the playhead (a clip just scrubbed into, its still not there yet): the last one stays, and the
    // titles over it are drawn for its time – not the player's older frame under the new place's titles
    val behind = !ready || (bottom != null && bottomImg == null)
    val hasLast = state.scrubbing && lastBottom[0] != null && !lastBottomAt[0].isNaN()
    val stale = if (behind && hasLast) lastBottomAt[0] else null
    SideEffect {
        // nothing of its own in sight (behind, no last picture): the player's picture shows – its time is kept as it is
        state.previewCovers = ready || hasLast
        if ((!behind || hasLast) && state.pictureAt != stale) state.pictureAt = stale
    }
    if (!ready) {
        val img = lastBottom[0]
        // (forced with no frame of the player's: the last whole picture stands until the new one is graded)
        if ((stale != null || (force && !playerShowing)) && hasScene[0]) Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) {
            drawRect(Color.Black)
            drawLayer(lastScene)
        } else if (stale != null && img != null) Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview")) {
            drawRect(Color.Black)
            val s = size.width / w
            val f = min(w.toFloat() / img.width, h.toFloat() / img.height) * s
            val iw = img.width * f; val ih = img.height * f
            drawImage(img, dstOffset = IntOffset(((size.width - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1)))
            drawMatte(se.gendut.klipp.engine.ProjectMatte.value, stale.toDouble())
        }
        return
    }
    Canvas(modifier.fillMaxSize().clipToBounds().testTag("livepreview").drawWithContent {
        lastScene.record { this@drawWithContent.drawContent() }
        drawLayer(lastScene)
        hasScene[0] = true
    }) {
        drawRect(Color.Black)
        val s = size.width / w
        if (bottom != null && bottomImg == null) lastBottom[0]?.let { img ->
            val f = min(w.toFloat() / img.width, h.toFloat() / img.height) * s
            val iw = img.width * f; val ih = img.height * f
            drawImage(img, dstOffset = IntOffset(((size.width - iw) / 2).roundToInt(), ((size.height - ih) / 2).roundToInt()), dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1)))
        }
        // the project's matte: over the pictures, under the titles and captions (as in the export) – drawn here too, so
        // it never flashes away while this picture stands in for the player's
        val matte = se.gendut.klipp.engine.ProjectMatte.value
        val matteAt = (stale ?: t.toFloat()).toDouble()
        var matteDrawn = matte == null
        for (c in layers) {
            val text = c.text
            if (text != null) {
                if (!matteDrawn) { drawMatte(matte, matteAt); matteDrawn = true }
                val half = halves[c.id]
                val img = half?.let { TitleBitmaps.cached(it, w / 2, h / 2) } ?: titles[c.id] ?: continue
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
                continue
            }
            val shown = stillFor(c) ?: continue
            val raw = shown.second
            // stabilized clip: the same correction as playback, for the still's source time
            val stab = gs?.grades?.get(c.id)?.stab?.transform(shown.first, raw.width.toFloat(), raw.height.toFloat())
            // the graded image; if it belongs to an older still (the next one is being graded right now) it is shown
            // anyway – better one frame late than an ungraded flash. A clip with a grade or a look is never drawn raw
            // (a forced preview drew its log still until the grade was there)
            val img = gradedFor(c) ?: raw.takeIf { c.id in ungraded } ?: continue
            val f = min(w.toFloat() / img.width, h.toFloat() / img.height)
            val iw = img.width * f * s
            val ih = img.height * f * s
            val k = (c.scale / 100.0).toFloat()
            // the layer's transparency (green screen, mask, crop) as playback makes it – without it a masked clip showed
            // whole while scrubbing or dragging, and the mask came back when the finger was lifted
            val alpha = gs?.pictureGrade(c.id)?.layer?.takeIf { it.hasAlpha }?.let { LayerAlpha.of(it, raw, shown.first) }
            val opacity = (c.opacity / 100.0).toFloat().coerceIn(0f, 1f)
            val dstOff = IntOffset((-iw / 2).roundToInt(), (-ih / 2).roundToInt())
            val dstSize = IntSize(iw.roundToInt().coerceAtLeast(1), ih.roundToInt().coerceAtLeast(1))
            translate(((c.x ?: (w / 2.0)) * s).toFloat(), ((c.y ?: (h / 2.0)) * s).toFloat()) {
                rotate(c.rotation.toFloat(), Offset.Zero) {
                    scale(k, k, Offset.Zero) {
                        val cv = drawContext.canvas.nativeCanvas
                        if (alpha != null) cv.saveLayerAlpha(-iw / 2 - 1, -ih / 2 - 1, iw / 2 + 1, ih / 2 + 1, (opacity * 255).roundToInt())
                        val saved = cv.save()
                        if (stab != null) cv.concat(android.graphics.Matrix().apply {
                            // the translation in the still's pixels → drawn size
                            setValues(floatArrayOf(stab.a, stab.b, stab.tx / raw.width * iw, stab.c, stab.d, stab.ty / raw.height * ih, 0f, 0f, 1f))
                        })
                        drawImage(img, dstOffset = dstOff, dstSize = dstSize, alpha = if (alpha != null) 1f else opacity)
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
                }
            }
        }
        if (!matteDrawn) drawMatte(matte, matteAt)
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
                val step = if (st.wordColor != null) se.gendut.klipp.engine.CaptionWords.stepAt(cap.text, cap.start, cap.end, q.words, st.wordCount, tc) else null
                se.gendut.klipp.engine.OverlayRenderer.drawCaption(cv, step?.text ?: cap.text, st, w, h, step?.word ?: -1, shifts[cap.id] ?: 0f)
            }
            cv.restore()
        }
    }
}

/** Fetches the video-chain stills ([Frames.loadDeep]) of the clips under a resting playhead (the color page). */
@Composable
private fun DeepPrefetch(controller: ProjectController, state: EditorState) {
    val q = controller.snapshot.playable().sequence ?: return
    val ctx = LocalContext.current
    val t = state.playhead.toDouble()
    for (tr in q.video.filter { it.enabled }) {
        val c = tr.clips.firstOrNull { it.text == null && t >= it.start - 5e-4 && t < it.end - 5e-4 } ?: continue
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
    val uri = controller.uriOf(v.item)?.let { se.gendut.klipp.engine.Proxies.videoUri(it) } ?: return null
    var img by remember(v.item) { androidx.compose.runtime.mutableStateOf<ImageBitmap?>(null) }
    // the time of the frame meant (the lookup takes the nearest frame); asked again for every frame – it went by 25ths of
    // a second, so at 50 or 60 fps a step of one frame often kept the frame before
    val at = se.gendut.klipp.sourceFrameTime(v.sec, v.ending, controller.snapshot.media.firstOrNull { it.id == v.item }?.fps)
    Frames.cached(uri, at)?.let { if (img !== it) img = it }
    LaunchedEffect(uri, Math.round(at * 1000.0)) {
        Frames.load(ctx, uri, at, exact = false)?.let { img = it }
        kotlinx.coroutines.delay(90)
        Frames.load(ctx, uri, at, exact = true)?.let { img = it }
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

    fun of(fx: se.gendut.klipp.engine.LayerFx, raw: ImageBitmap, src: Double): ImageBitmap? {
        // the mask and crop as they are at the still's own time (keyframes, tracking); the key reads the still's colors
        val at = fx.copy(mask = fx.mask?.atFor(src, src), crop = fx.crop?.atFor(src, src))
        val key = if (at.key != null) Triple(at, raw, Unit) else Pair(at, raw.width.toFloat() / raw.height)
        synchronized(cache) { cache[key] }?.let { return it }
        val out = runCatching { make(at, raw) }.getOrNull() ?: return null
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

    internal fun make(fx: se.gendut.klipp.engine.LayerFx, raw: ImageBitmap): ImageBitmap {
        val aw = raw.width.coerceAtMost(MAX_W).coerceAtLeast(1)
        val ah = (aw.toFloat() * raw.height / raw.width).roundToInt().coerceAtLeast(1)
        val aspect = raw.width.toFloat() / raw.height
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

/**
 * The clip of a track the preview shows at [t]: the one covering it (a frame's float time a hair early still counts).
 * On a clip's very end it counts only at the film's end ([filmEnd]), where the player stands on the last frame – on a
 * clip ending anywhere else that frame is the next picture's: a clip on an upper track lay over the clip under it for
 * the frame after its end (and a title over the next clip's picture).
 */
internal fun previewClipAt(clips: List<se.gendut.klipp.engine.ClipSnap>, t: Double, filmEnd: Double): se.gendut.klipp.engine.ClipSnap? =
    clips.firstOrNull { t >= it.start - 5e-4 && t < it.end - 5e-4 }
        ?: clips.firstOrNull { t >= it.start - 5e-4 && t < it.end + 5e-4 && t >= filmEnd - 5e-4 }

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

/** When the preview draws its own picture over the player's (see LivePreview). */
internal object PreviewPaint {
    /**
     * Whether the preview draws its stills: when every clip's (graded) still is ready – or, forced (a rebuild, a new
     * look), when there is nothing else to show: no frame of the player's and no last whole picture of its own. A forced
     * preview drew regardless, black and then the raw still over the player's valid frame.
     */
    fun draws(allReady: Boolean, force: Boolean, playerShowing: Boolean, hasLastPicture: Boolean): Boolean =
        allReady || (force && !playerShowing && !hasLastPicture)
}
