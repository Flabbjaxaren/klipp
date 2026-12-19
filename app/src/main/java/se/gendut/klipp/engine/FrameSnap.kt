package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * A video clip's in point on its file's own frames: the in point the timeline has (a split at the playhead, a trim) lies
 * anywhere between two source frames, and a camera file's frames seldom sit on the timeline's slots. With the first
 * frame a few milliseconds after the in point every frame's time fell just after a slot, so by the rule (SourceSampler:
 * a frame shows from the first slot at or after it) each showed one slot late – and since a clip's first frame is shown
 * from its first slot, the second slot had none of its own: after every cut the first picture stood for two slots and
 * the clip's last source frame was never shown, in playback, the pre-render and the export alike.
 *
 * Here the clip's in point is moved to the time of the first frame the clip reads (from the file's sample table, no
 * decoding): its frames then lie on the slots, one per slot from the first to the last. The clip itself changes (a
 * copy of the timeline for playing and rendering), so everything that maps timeline time to source time – the plan and
 * its pieces, the clocks of stabilization and tracked windows, the stills – follows the same line.
 *
 * The times are read in the background ([ensure]; [revision] rises when new ones arrive, the player then rebuilds) or
 * awaited ([await]: renders and the export never run without them).
 */
object FrameSnap {
    @Volatile private var app: Context? = null
    fun init(context: Context) { app = context.applicationContext }

    /** Rises when frame times were read that a timeline asked for ([ensure]). */
    var revision by mutableIntStateOf(0)
        private set

    /** A clip is read this much before its in point (Playback's VIDEO_LEAD_US): the first frame it gets is at or after that. */
    private const val LEAD_US = 1_000L
    private const val NONE = Long.MIN_VALUE

    /**
     * "uri|generation|in point µs" → the first frame's time (µs), [NONE] when it was read and couldn't be (the file can't
     * be opened, has no video, or no frame there). The file's generation ([SourceIds.tag]): a file changed under the same
     * address is read again – an answer belongs to the content it was read from.
     */
    private val cache = ConcurrentHashMap<String, Long>()
    private val pending = ConcurrentHashMap.newKeySet<String>()

    private fun key(uri: Uri, inUs: Long) = "$uri|${SourceIds.tag(uri)}|$inUs"
    private fun us(sec: Double) = Math.round(sec * 1e6)

    /** What is known of the first frame for an in point: read ([At]), read and failed ([Failed]), or not read yet ([NotRead]). */
    sealed interface Answer {
        data class At(val us: Long) : Answer
        data object Failed : Answer
        data object NotRead : Answer
    }

    /** The answer for in point [inUs] (µs) in [uri] (its current generation), as playback and the export use it. */
    fun answer(uri: Uri, inUs: Long): Answer = when (val v = cache[key(uri, inUs)]) {
        null -> Answer.NotRead
        NONE -> Answer.Failed
        else -> Answer.At(v)
    }

    /**
     * The in point (µs) a clip with in point [inUs] in [uri] plays from – the same answer [clip] gives playback and the
     * export: the first frame's time, or [inUs] itself when it couldn't be read. Not read yet: read now, as [await] does,
     * and kept for them. [nearUs]: an in point computed another way (a freeze frame's, from its time and the pieces before
     * it) may lie that many µs off the clip's own (both round the same tick time): an answer read for one of those is
     * that clip's and is taken. Not on the main thread.
     */
    fun inPointUs(context: Context, uri: Uri, inUs: Long, nearUs: Long = 0L): Long {
        val known = (sequenceOf(0L) + (1..nearUs).asSequence().flatMap { sequenceOf(it, -it) })
            .map { d -> answer(uri, inUs + d) }.firstOrNull { it !is Answer.NotRead }
        val a = known ?: run { read(context.applicationContext, uri, inUs); answer(uri, inUs) }
        return (a as? Answer.At)?.us ?: inUs
    }

    /** Tests: how a file's first frame at an in point is read (null: none). */
    @androidx.annotation.VisibleForTesting
    internal var probe: (Context, Uri, Long) -> Long? = { c, u, t -> firstFrameUs(c, u, t) }

    /** Tests: forget every answer. */
    @androidx.annotation.VisibleForTesting
    internal fun clearForTest() { cache.clear(); pending.clear() }

    /** The clips whose in point is moved: moving pictures read forwards from a file. */
    private fun applies(c: ClipSnap) = c.text == null && c.hold == null && !c.reverse && c.speed > 0.0

    /** [c] with its in point on its first frame in [uri] (the file its picture is read from) – unchanged while that isn't known. */
    fun clip(c: ClipSnap, uri: Uri?): ClipSnap {
        if (uri == null || !applies(c)) return c
        val t = (answer(uri, us(c.sourceIn)) as? Answer.At)?.us ?: return c
        val sec = t / 1e6
        return if (sec == c.sourceIn) c else c.copy(sourceIn = sec)
    }

    /** The timeline with every video clip's in point on its first frame ([videoUriOf]: the file a clip's picture is read from). */
    fun snapshot(s: Snapshot, videoUriOf: (Long) -> Uri?): Snapshot {
        val q = s.sequence ?: return s
        var changed = false
        val video = q.video.map { t ->
            var any = false
            val clips = t.clips.map { c -> clip(c, videoUriOf(c.item)).also { if (it !== c) any = true } }
            if (any) { changed = true; t.copy(clips = clips) } else t
        }
        return if (changed) s.copy(sequence = q.copy(video = video)) else s
    }

    private fun wanted(s: Snapshot, videoUriOf: (Long) -> Uri?): List<Pair<Uri, Long>> =
        s.sequence?.video.orEmpty().flatMap { it.clips }.filter(::applies).mapNotNull { c -> videoUriOf(c.item)?.let { it to us(c.sourceIn) } }
            .filter { (u, t) -> !cache.containsKey(key(u, t)) }.distinct()

    /** Read the frame times [s] needs in the background; [revision] rises when they are in. */
    fun ensure(context: Context, s: Snapshot, videoUriOf: (Long) -> Uri?) {
        val todo = wanted(s, videoUriOf).filter { (u, t) -> pending.add(key(u, t)) }
        if (todo.isEmpty()) return
        val c = context.applicationContext
        Thread({
            for ((u, t) in todo) { read(c, u, t); pending.remove(key(u, t)) }
            android.os.Handler(android.os.Looper.getMainLooper()).post { revision++ }
        }, "frame-snap").apply { isDaemon = true }.start()
    }

    /** Read the frame times [s] needs now (renders, the export). */
    suspend fun await(context: Context, s: Snapshot, videoUriOf: (Long) -> Uri?) {
        val todo = wanted(s, videoUriOf)
        if (todo.isEmpty()) return
        withContext(Dispatchers.IO) { for ((u, t) in todo) read(context.applicationContext, u, t) }
    }

    private fun read(context: Context, uri: Uri, inUs: Long) {
        val v = runCatching { probe(context, uri, inUs) }.getOrNull()
        cache[key(uri, inUs)] = v ?: NONE
    }

    /**
     * The time (µs) of the first video frame a clip with in point [inUs] reads from [uri]: the earliest frame at or after
     * the in point less the read-ahead. Null when the file has none there or can't be read.
     */
    fun firstFrameUs(context: Context, uri: Uri, inUs: Long): Long? {
        val ex = android.media.MediaExtractor()
        try {
            ex.setSource(context, uri)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
            ex.selectTrack(track)
            val from = (inUs - LEAD_US).coerceAtLeast(0L)
            ex.seekTo(from, android.media.MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            return firstAtOrAfter(generateSequence { ex.sampleTime.takeIf { it >= 0 }?.also { ex.advance() } }, from)
        } finally {
            ex.release()
        }
    }

    /**
     * The earliest of [times] (a file's frame times in decoding order, from a keyframe) at or after [fromUs]. With
     * B-frames a later sample can carry an earlier time: read on a little past the first hit ([REORDER] samples).
     */
    fun firstAtOrAfter(times: Sequence<Long>, fromUs: Long): Long? {
        var best = NONE
        var after = 0
        for (t in times) {
            if (t >= fromUs && (best == NONE || t < best)) best = t
            if (best != NONE && ++after > REORDER) break
        }
        return best.takeIf { it != NONE }
    }

    private const val REORDER = 16
}
