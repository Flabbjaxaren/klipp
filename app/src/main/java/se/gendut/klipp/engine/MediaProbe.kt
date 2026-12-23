package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.media3.inspector.MediaExtractorCompat
import java.util.concurrent.ConcurrentHashMap
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * File durations and start times according to Media3 – the same file reader that playback and export use.
 *
 * The engine (FilmCraft) reads files with its own demuxers, and the two don't always agree: video and audio
 * tracks of different lengths, edit lists in camera files (e.g. Samsung's APV), frame rate as 29.97 or 30.
 * When the app computed player positions from the engine's values, it produced errors that Media3 rejected (clip
 * end past the file's length, start before zero). So Media3 decides: everything that goes to the player, and the
 * limits on how far a clip can be trimmed, is computed from these values.
 */
object MediaProbe {
    /**
     * [duration] = longest track (s), [videoStart] = time of the first frame (s), [fps] = the video's frame rate as its
     * frames are timed (see [rateOf]), else as the file states it.
     */
    data class Info(val duration: Double, val videoStart: Double?, val fps: Double?)

    private val cache = ConcurrentHashMap<String, Info>()

    /**
     * Files that could not be read, with when (elapsedRealtime): they are not read again for [RETRY_MS]. It used to be a
     * set that was never emptied – one passing error from a document provider left the file on the engine's lengths and
     * rates for as long as the app ran. Now it is read again a while later, or at once when it is linked anew ([forget]).
     */
    private val failed = ConcurrentHashMap<String, Long>()
    private const val RETRY_MS = 30_000L

    /** One lock per file: callers that ask for the same file at the same time share one read of it (see [probe]). */
    private val locks = ConcurrentHashMap<String, Any>()

    /** What reads a file (the tests count the reads). */
    internal var reader: (Context, Uri) -> Info? = ::read

    /** Already probed (immediate, for building playback on the main thread). */
    fun cached(uri: Uri?): Info? = uri?.let { cache[it.toString()] }

    /**
     * Probe the file (a few milliseconds, not on the main thread). null if it can't be read.
     *
     * Each refresh right after an import or a project open started its own probe of the same new files, and the reads
     * all found the cache empty, so the file was opened once per refresh (by several extractors each time). Now a
     * second caller waits for the read already running and takes its result.
     */
    fun probe(context: Context, uri: Uri): Info? {
        val key = uri.toString()
        cache[key]?.let { return it }
        synchronized(locks.computeIfAbsent(key) { Any() }) {
            cache[key]?.let { return it }
            if (failed[key]?.let { android.os.SystemClock.elapsedRealtime() - it < RETRY_MS } == true) return null
            // (the source's generation when the read began: a read of a file replaced meanwhile isn't kept – F08)
            val gen = SourceIds.gen(uri)
            val info = runCatching { reader(context, uri) }.getOrNull()
            if (info != null && SourceIds.gen(uri) == gen) { cache[key] = info; failed.remove(key) } else if (info == null) failed[key] = android.os.SystemClock.elapsedRealtime()
            return info
        }
    }

    /** The file is linked anew (relinked, found again, imported): a read that failed before is tried again at once. */
    fun forget(uri: Uri) { failed.remove(uri.toString()) }

    /** [uri]'s content changed ([SourceIds], F08): what was probed of it is the old file's. */
    fun sourceChanged(uri: Uri) { cache.remove(uri.toString()); failed.remove(uri.toString()) }

    /**
     * The files of [media] that need a probe and that no probe is reading yet: the file or its proxy not probed, and
     * its key added to [inFlight] here (the caller removes it when its probe has ended – also when it was cancelled).
     * Without that, every refresh while the first probe ran found the same files missing and started another.
     */
    internal fun <M> todo(media: List<Pair<M, Uri>>, inFlight: MutableSet<String>, proxyOf: (Uri) -> Uri): List<Pair<M, Uri>> =
        media.filter { (_, u) -> (cached(u) == null || (proxyOf(u) != u && cached(proxyOf(u)) == null)) && inFlight.add(u.toString()) }

    private fun read(context: Context, uri: Uri): Info? =
        runCatching {
            val ex = MediaExtractorCompat(se.gendut.klipp.engine.PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
            try {
                ex.setDataSource(uri, 0)
                var dur = 0L
                var video = -1
                var fps: Double? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if (f.containsKey(MediaFormat.KEY_DURATION)) dur = maxOf(dur, f.getLong(MediaFormat.KEY_DURATION))
                    if (video < 0 && f.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                        video = i
                        fps = WindowTracker.frameRate(f).takeIf { f.containsKey(MediaFormat.KEY_FRAME_RATE) }
                    }
                }
                var start: Double? = null
                if (video >= 0) {
                    ex.selectTrack(video)
                    ex.seekTo(0, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
                    start = ex.sampleTime.takeIf { it >= 0 }?.div(1e6)
                }
                // the frames' own times over the first two seconds: the rate they are actually at
                if (video >= 0) measuredRate(context, uri)?.let { fps = it }
                if (dur <= 0) null else Info(dur / 1e6, start, fps)
            } finally {
                ex.release()
            }
        }.getOrNull()

    /**
     * The length that applies to a file: Media3's when available. If the engine's is shorter, that one is used (the
     * engine doesn't allow clips past its own length anyway). [engine] = the engine's length.
     */
    fun length(uri: Uri?, engine: Double?): Double? {
        val m = cached(uri)?.duration
        return when {
            m == null -> engine
            engine == null || engine <= 0.0 -> m
            else -> minOf(m, engine)
        }
    }

    private const val MEASURE_FRAMES = 600

    /**
     * The video's frame times from the platform's extractor – it steps through the sample table without reading the
     * samples (Media3's reads each one: two seconds of 4K APV is 250 MB).
     */
    private fun measuredRate(context: Context, uri: Uri): Double? = runCatching {
        val ex = android.media.MediaExtractor()
        try {
            ex.setSource(context, uri)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return@runCatching null
            ex.selectTrack(track)
            val times = ArrayList<Long>()
            // (in decoding order: with B-frames a later frame comes before earlier ones – a few more are read past the
            // two seconds so the frames up to there are all in, see rateInDecodingOrder)
            var extra = -1
            while (times.size < MEASURE_FRAMES + REORDER) {
                val t = ex.sampleTime.takeIf { it >= 0 } ?: break
                times += t
                if (extra < 0 && t - times.first() > 2_000_000L) extra = 0
                if (extra >= 0 && ++extra > REORDER) break
                if (!ex.advance()) break
            }
            rateInDecodingOrder(times)
        } finally {
            ex.release()
        }
    }.getOrNull()
    private val STANDARD = doubleArrayOf(23.976, 24.0, 25.0, 29.97, 30.0, 48.0, 50.0, 59.94, 60.0, 90.0, 100.0, 119.88, 120.0, 240.0)

    /** Frames read past the measured stretch: deeper than any B-frame reordering. */
    private const val REORDER = 16

    /**
     * [rateOf] for frame times in decoding order that end anywhere: only the frames up to the earliest time among the
     * last [REORDER] read count – all earlier frames are in by then. Cut off in decoding order, a file with B-frames
     * (x264's) ended on a frame ahead of the ones not read yet: 25 fps measured as 24.
     */
    fun rateInDecodingOrder(times: List<Long>): Double? {
        if (times.size <= REORDER + 8) return rateOf(times)
        val cut = times.takeLast(REORDER).min()
        return rateOf(times.filter { it <= cut })
    }

    /**
     * A video's frame rate from its frames' times (in decoding order, any order): frames over the time they span, read as
     * the nearest standard rate within half a percent. The file's own statement can be wrong – a phone's 100 fps file
     * whose frames alternate 8.3 and 11.7 ms apart said (and was read as) 120. Null with too few frames.
     */
    fun rateOf(times: List<Long>): Double? {
        if (times.size < 8) return null
        val s = times.sorted()
        val span = s.last() - s.first()
        if (span <= 0) return null
        val r = (s.size - 1) * 1e6 / span
        return STANDARD.minBy { kotlin.math.abs(it - r) }.takeIf { kotlin.math.abs(it - r) <= it * 0.005 }
            ?: (Math.round(r * 1000) / 1000.0)
    }

    /** A clip's frame rate: measured from its file when probed, else [engine]'s. */
    fun frameRate(uri: Uri?, engine: Double): Double = cached(uri)?.fps?.takeIf { it > 0.0 } ?: engine

    /**
     * The rate to show and to judge a file by: measured when probed, else the engine's – but not one no camera has. The
     * engine takes the shortest step between a file's frames in the order they are stored; in files with B-frames from
     * Android's own writer that is 9 ticks of 90,000: 10,000 fps in the media list, and a proxy for every 1080p clip.
     */
    fun shownRate(uri: Uri?, m: MediaInfo): Double? = plausible(frameRate(uri, m.fps))

    fun plausible(fps: Double): Double? = fps.takeIf { it > 0.0 && it <= 1000.0 }

    /**
     * The rate a source's frames are stepped, shown and marked at – the source monitor and the marks it stores
     * (FrameTime.sourceMarkTicks) both ask here, so the frame shown is the frame stored: [m]'s [frameRate] (asked anew
     * each time – a probe can finish while the source is open); null for a file without picture.
     */
    fun markRate(uri: Uri?, m: MediaInfo): Double? = if (m.hasVideo) frameRate(uri, m.fps) else null

    /** For tests. */
    internal fun put(uri: Uri, info: Info) { cache[uri.toString()] = info }

    /** For tests: nothing probed or failed, the real reader. */
    internal fun clearForTest() { cache.clear(); failed.clear(); reader = ::read }
}
