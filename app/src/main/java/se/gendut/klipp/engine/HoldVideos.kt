package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import java.io.File

/**
 * A still for live playback with one renderer (see [LiveCuts]): played as video, read on into by the same video renderer.
 * Played as an image the still went to the image renderer: the video renderer was disabled before it and enabled again
 * after it, and the cuts into and out of it came 100–150 ms late (the edit point layer covered the cut after it, not the
 * one before). As video the one renderer reads on through it.
 *
 * - A freeze frame (its picture from FrameHolds: the chain's values in 16 bits, A15-F23) plays the black carrier video
 *   ([LiveCuts.GAP_URI], as an empty stretch does) with the picture drawn over each of its frames ([HoldFrame]) from a
 *   [HoldFrames] file made here: the picture's own half floats as the image renderer would upload them, so the effects
 *   get exactly the values the picture played as an image (and the export) gives them – super-whites, sub-blacks and the
 *   YUV read's colours outside 0..1 included. With version 4 pictures (FrameHolds.VERSION) it was a 10-bit HEVC video
 *   with the headroom mapping, which cut everything outside −0.07..1.09 and needed a 10-bit encoder.
 * - A project picture (Stills: an 8-bit JPEG or PNG) is encoded at the preview's size as H.264, 30 frames a second with a
 *   keyframe every second, a few fixed lengths long and clipped to the still.
 *
 * Only playback uses these; the export and the pre-rendering take the image as before. Made in the background, one at a
 * time; [revision] rises when one is ready (playback then rebuilds).
 */
object HoldVideos {
    private const val FPS = 30
    /** The file lengths (s): a still uses the shortest that covers it and the read-ahead. */
    private val LENGTHS = doubleArrayOf(2.0, 5.0, 10.0, 30.0, 60.0, 180.0, 600.0)

    var revision by mutableIntStateOf(0)
        private set

    /** Videos and frames waiting or being made (the render chip counts them as preparation). */
    var busy by mutableIntStateOf(0)
        private set

    @Volatile private var app: Context? = null
    fun init(context: Context) { app = context.applicationContext }

    private val main = Handler(Looper.getMainLooper())
    private val queue = ArrayDeque<Job>()
    private val pending = HashSet<String>()
    private val failed = HashSet<String>()
    /** The job being made (a Transformer for a picture's video, a freeze frame's frame on [frameWorker]). */
    private var running: Any? = null
    private val frameWorker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "hold-frames").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }

    /** [factor] > 0: a freeze frame's frame ([HoldFrames], the picture read at that factor); 0: a picture's video. */
    private data class Job(val still: File, val length: Double, val short: Int, val out: File, val factor: Int = 0)

    fun lengthFor(sec: Double): Double? = LENGTHS.firstOrNull { it >= sec + 0.5 }

    /** A project picture's video. */
    internal fun outFor(still: File, length: Double, short: Int): File = File(still.parentFile, "${still.nameWithoutExtension}_v${length.toInt()}s_$short.mp4")

    /** A freeze frame's picture (FrameHolds), not a project picture. */
    private fun isHold(still: File): Boolean = still.name.startsWith(FrameHolds.PREFIX) && still.parentFile?.name == "holds"

    /** The factor a freeze frame's picture is read at for the preview (as the preview's image decoder reads it, see [HoldFrames]). */
    private fun factorOf(still: File): Int = HoldFrames.factorFor(FrameHolds.shortSide(still) ?: 0, VideoPipeline.previewShort)

    /** A freeze frame's frame for the preview as it is now. */
    internal fun frameFor(still: File): File = HoldFrames.fileFor(still, factorOf(still))

    /**
     * The size the still plays at: a freeze frame's the size of its frame (the picture read at the preview's factor, as
     * the image renderer would have it); a picture's video the preview's short side, never above the image's – at full
     * resolution (short side 0) the image's own (it crashed the app – a short side of 0 isn't a size).
     */
    fun shortFor(still: File): Int =
        if (isHold(still)) FrameHolds.shortSide(still)?.let { HoldFrames.shortAt(it, factorOf(still)) } ?: shortFor(VideoPipeline.previewShort, null)
        else shortFor(VideoPipeline.previewShort, FrameHolds.shortSide(still))

    internal fun shortFor(preview: Int, image: Int?): Int = when {
        preview <= 0 -> image ?: 1080
        image == null -> preview
        else -> minOf(preview, image)
    }.coerceAtLeast(2)

    /**
     * What a still of [sec] from [still] plays as, if it is ready: a freeze frame's frame ([HoldFrames], played over the
     * carrier – [carrierOf], [mediaLength], [frameEffect]) or a picture's video.
     */
    fun file(still: File, sec: Double): File? {
        val len = lengthFor(sec) ?: return null
        val f = if (isHold(still)) frameFor(still).takeIf { len <= LiveCuts.GAP_LENGTH_S } else outFor(still, len, shortFor(still))
        return f?.takeIf { it.exists() && it.length() > 0 }
    }

    /** The file the item of [played] ([file]) reads: the carrier for a freeze frame's frame, the video itself for a picture's. */
    fun carrierOf(played: File): Uri = if (HoldFrames.isFrame(played)) LiveCuts.GAP_URI else Uri.fromFile(played)

    /** The length of the file the item of [played] reads (seconds), for a still of [sec]. */
    fun mediaLength(played: File, sec: Double): Double? = if (HoldFrames.isFrame(played)) LiveCuts.GAP_LENGTH_S else lengthFor(sec)

    /** The effect that draws a freeze frame's picture over the carrier (first, after the pre-roll drop); null for a picture's video. */
    fun frameEffect(played: File): androidx.media3.common.Effect? = if (HoldFrames.isFrame(played)) HoldFrame(played) else null

    internal var failureRevision by mutableIntStateOf(0)
        private set

    /** Main thread. Whether the layer can still expect this missing video to arrive. */
    internal fun canPrepare(still: File, sec: Double): Boolean {
        val len = lengthFor(sec) ?: return false
        val out = if (isHold(still)) {
            if (len > LiveCuts.GAP_LENGTH_S) return false
            frameFor(still)
        } else outFor(still, len, shortFor(still))
        return out.path !in failed
    }

    /** Makes what a still of [sec] from [still] plays as ([file]) in the background if it isn't there. */
    fun ensure(still: File, sec: Double) {
        val len = lengthFor(sec) ?: return
        val hold = isHold(still)
        if (hold && len > LiveCuts.GAP_LENGTH_S) return
        val factor = if (hold) factorOf(still) else 0
        val short = shortFor(still)
        val out = if (hold) HoldFrames.fileFor(still, factor) else outFor(still, len, short)
        if (out.exists() && out.length() > 0) return
        val app = app ?: return
        main.post {
            if (out.path in pending || out.path in failed) return@post
            pending += out.path
            busy = pending.size
            queue.addLast(Job(still, len, short, out, factor))
            if (running == null) next(app)
        }
    }

    private fun next(c: Context) {
        val job = queue.removeFirstOrNull() ?: return
        // whatever goes wrong making one, the app goes on (the still then plays as an image)
        runCatching { if (job.factor > 0) startFrame(c, job) else start(c, job) }.onFailure {
            se.gendut.klipp.CrashReport.note("freeze frame video: ${it.message}")
            finished(c, job, false)
        }
    }

    /** [job] is over ([ok]: its file is there): the next one. */
    private fun finished(c: Context, job: Job, ok: Boolean) {
        running = null
        pending -= job.out.path
        busy = pending.size
        if (ok) revision++ else if (failed.add(job.out.path)) failureRevision++
        next(c)
    }

    /** A freeze frame's frame: the picture read at the job's factor, written as it is (a moment, on [frameWorker]). */
    private fun startFrame(c: Context, job: Job) {
        running = job
        frameWorker.execute {
            val ok = runCatching { HoldFrames.write(job.still, job.factor, job.out) }
                .onFailure { se.gendut.klipp.CrashReport.note("freeze frame's frame: ${it.message}") }.isSuccess
            main.post { finished(c, job, ok) }
        }
    }

    /** A picture's video. */
    private fun start(c: Context, job: Job) {
        val tmp = File(job.out.path + ".tmp")
        tmp.delete()
        // a still: the bitrate only buys the keyframes' quality, the frames between cost nothing
        val bitrate = (16_000_000.0 * (job.short / 1080.0) * (job.short / 1080.0)).toInt().coerceAtLeast(2_000_000)
        val enc = DefaultEncoderFactory.Builder(c)
            .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).setiFrameIntervalSeconds(1f).build())
            .setEnableFallback(true)
            .build()
        val item = EditedMediaItem.Builder(
            MediaItem.Builder().setUri(Uri.fromFile(job.still)).setImageDurationMs(Math.round(job.length * 1000)).build(),
        )
            .setFrameRate(FPS)
            .setEffects(androidx.media3.transformer.Effects(emptyList(), listOf(androidx.media3.effect.Presentation.createForShortSide(job.short))))
            .build()
        val comp = Composition.Builder(EditedMediaItemSequence.Builder(setOf(androidx.media3.common.C.TRACK_TYPE_VIDEO)).addItem(item).build()).build()
        fun done(ok: Boolean) {
            val saved = ok && tmp.renameTo(job.out)
            if (!saved) tmp.delete()
            finished(c, job, saved)
        }
        val t = Transformer.Builder(c)
            .setAssetLoaderFactory(Perf.assetLoaderFactory(c))
            .setVideoMimeType(MimeTypes.VIDEO_H264)
            .setEncoderFactory(enc)
            // floating point in the chain
            .setVideoFrameProcessorFactory(VideoPipeline.processorFactory(false))
            .addListener(object : Transformer.Listener {
                override fun onCompleted(composition: Composition, exportResult: ExportResult) = done(true)
                override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                    se.gendut.klipp.CrashReport.note("freeze frame video: ${exportException.errorCodeName} ${exportException.message}")
                    done(false)
                }
            })
            .build()
        running = t
        runCatching { t.start(comp, tmp.absolutePath) }.onFailure { done(false) }
    }

    /** Whether a freeze frame from [uri] (original) at [sec] in source time, chosen by [pick], [dur] long, plays as video now. */
    fun playable(uri: Uri?, sec: Double, pick: HoldPick, dur: Double): Boolean {
        if (!LiveCuts.oneRenderer || uri == null || Perf.cachedHdr(uri) == true) return false
        val still = FrameHolds.file(uri, sec, pick = pick) ?: return false
        return file(still, dur) != null
    }
}
