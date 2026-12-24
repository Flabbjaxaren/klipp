package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.cancellation.CancellationException
import se.gendut.klipp.R
import se.gendut.klipp.Str
import se.gendut.klipp.engine.QtMeta.setSource

/**
 * Reverse (the engine's reverse). Media3 cannot play backwards, so the clip's source range is turned into a file that
 * runs backwards – once, in the background – and the clip then plays forwards from it ([rewrite], via [playable]):
 *  1. Transformer encodes the range with keyframes only (every frame standalone; 10 bits and HDR are kept)
 *  2. the frames are written in reverse order to a new file (no re-encoding – they are standalone)
 *  3. the audio is decoded and written backwards as WAV – the file's first audio stream, or for an audio clip of
 *     stream k ≥ 1 of an ordinary file that stream alone, in a file of its own (a ProRes intermediate keeps every
 *     stream in its one track, which is reversed whole)
 * File time r corresponds to source time b − r (the range [a, b]). Until the file is ready the clip plays forwards;
 * the export waits for it ([await]). The clips get negative ids for the files (the engine's ids are positive).
 */
@OptIn(UnstableApi::class)
object Reversals {
    /**
     * A reversed range [a, b] of [uri]: the video ([video], id [vid]) and the audio ([audio], id [aid]) – of the audio
     * stream [stream] (0 = the first; a stream k ≥ 1's rendition has no video).
     */
    /** [gen]: the source's generation it was made of ([SourceIds]) – one of an older file is never played (F08). */
    data class Rendition(val uri: String, val a: Double, val b: Double, val video: File?, val audio: File?, val vid: Long, val aid: Long, val stream: Int = 0, val gen: Int = 1)

    /** Increments when a file is ready (playback is then rebuilt). */
    var revision by mutableIntStateOf(0)
        private set

    /** Margin around the clip's range (for the transitions' pre-roll and small trims without a new file). */
    private const val MARGIN = 1.0

    private val ready = CopyOnWriteArrayList<Rendition>()
    private val pending = ConcurrentHashMap<String, Unit>()
    private val failed = ConcurrentHashMap<String, String>()
    /** Engine media item → file (set by [ensure]; [rewrite] only has the clips). */
    private val itemUris = ConcurrentHashMap<Long, String>()
    private val main = Handler(Looper.getMainLooper())
    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "reversals").apply { isDaemon = true; priority = Thread.MIN_PRIORITY } }
    @Volatile private var dir: File? = null
    /** Messages to the user (start, errors). */
    @Volatile var onMessage: ((String) -> Unit)? = null

    private fun dir(c: Context): File = dir ?: File(c.filesDir, "reversed").let { if (VideoPipeline.curveTag.isEmpty()) it else File(it, VideoPipeline.curveTag) }.apply { mkdirs() }.also { dir = it; load(it) }

    fun init(context: Context) { dir(context.applicationContext) }

    /** A reversed clip's files: the video for [vid], the audio for [aid]. */
    fun uriOf(id: Long): Uri? {
        if (id >= 0) return null
        val r = ready.firstOrNull { it.vid == id || it.aid == id } ?: return null
        return (if (r.vid == id) r.video else r.audio)?.let { Uri.fromFile(it) }
    }

    /**
     * The source time in the original file for time [t] in the file [item] plays: from a reversed file (negative id) b − t,
     * otherwise [t] (tracked windows, stabilization and mask keyframes are in the original's time).
     */
    fun originalTime(item: Long, t: Double): Double {
        if (item >= 0) return t
        val r = ready.firstOrNull { it.vid == item || it.aid == item } ?: return t
        return r.b - t
    }

    /** The source range a clip plays (counted forwards): [s0, s1]. */
    private fun rangeOf(c: ClipSnap): Pair<Double, Double> {
        val s0 = c.sourceIn
        return s0 to s0 + c.duration * kotlin.math.abs(c.speed)
    }

    private fun covering(uri: String, s0: Double, s1: Double, audio: Boolean, stream: Int = 0): Rendition? {
        val gen = SourceIds.gen(Uri.parse(uri))
        return ready.firstOrNull { it.uri == uri && it.gen == gen && it.a <= s0 + 1e-3 && it.b >= s1 - 1e-3 && (if (audio) it.audio != null && it.stream == stream else it.video != null) }
    }

    /**
     * The audio stream whose reversed file a clip of [uri] plays: its own for an audio clip (another stream's would be
     * the wrong microphone), 0 for a video clip and for a ProRes intermediate (whose one audio track holds every stream,
     * picked from later – [AudioChannels.resolve]).
     */
    private fun streamFor(uri: String, c: ClipSnap, audio: Boolean): Int =
        if (!audio || c.audioStream <= 0 || ProRes.audioSlots(Uri.parse(uri)) != null) 0 else c.audioStream

    /**
     * A reversed clip as a forward clip from the reversed file (when ready), otherwise unchanged. [audio] = the clip is
     * on an audio track (then the audio file).
     */
    fun rewrite(c: ClipSnap, audio: Boolean): ClipSnap {
        if (!c.reverse || c.hold != null || c.text != null) return c
        val uri = itemUris[c.item] ?: return c
        val (s0, s1) = rangeOf(c)
        val r = covering(uri, s0, s1, audio, streamFor(uri, c, audio)) ?: return c
        return c.copy(item = if (audio) r.aid else r.vid, sourceIn = (r.b - s1).coerceAtLeast(0.0), speed = kotlin.math.abs(c.speed), reverse = false,
            reversedFile = true, layoutItem = c.layoutItem ?: c.item)
    }

    /** Whether any reversed files exist (otherwise [playable] need not look). */
    val any: Boolean get() = ready.isNotEmpty()

    /**
     * A range to reverse: of the audio stream [stream] and, when [video], the video too (an audio-only job of a stream
     * k ≥ 1 leaves the video to the first stream's job). The first stream's key is as it always was (its files stay).
     */
    /**
     * [needsAudio]: a reversed sound clip asks for this range – the job isn't done by a reversed picture alone (one made
     * when the file's sound couldn't be read, AC-3 in Matroska before [AudioExtractor], held no sound, and the clip's
     * reversed sound was then never made).
     */
    internal data class Job(val uri: Uri, val a: Double, val b: Double, val stream: Int = 0, val video: Boolean = true, val needsAudio: Boolean = false,
                            /** The source's generation when the job was asked for: what it makes is of that file. */
                            val gen: Int = SourceIds.gen(uri)) {
        val key get() = "$uri|g$gen@${"%.1f".format(java.util.Locale.ROOT, a)}-${"%.1f".format(java.util.Locale.ROOT, b)}" + if (stream > 0) "#a$stream" else ""
    }

    /** The index of the [stream]-th audio track among a file's tracks ([mimes] in file order), null = there is none. */
    internal fun audioTrackIndex(mimes: List<String?>, stream: Int): Int? =
        mimes.withIndex().filter { it.value?.startsWith("audio/") == true }.getOrNull(stream)?.index

    /** The ranges missing for the timeline's reversed clips. */
    private fun jobsOf(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, skipPending: Boolean = true): List<Job> {
        val q = s.sequence ?: return emptyList()
        val out = LinkedHashMap<String, Job>()
        for ((audio, tracks) in listOf(false to q.video, true to q.audio)) for (t in tracks) for (c in t.clips) {
            if (!c.reverse || c.hold != null || c.text != null) continue
            val uri = uriOf(c.item) ?: continue
            itemUris[c.item] = uri.toString()
            val (s0, s1) = rangeOf(c)
            val stream = streamFor(uri.toString(), c, audio)
            if (covering(uri.toString(), s0, s1, audio, stream) != null) continue
            // rounded to tenths (same file for the same clip) with margin, within the file
            val len = MediaProbe.probe(context, uri)?.duration?.takeIf { it > 0 }
            val a = (Math.floor((s0 - MARGIN) * 10) / 10).coerceAtLeast(0.0)
            val b = (Math.ceil((s1 + MARGIN) * 10) / 10).let { if (len != null) it.coerceAtMost(len) else it }
            val j = Job(uri, a, maxOf(b, s1), stream, video = stream == 0, needsAudio = audio)
            // a range (of the same stream) already in progress that covers the clip is enough (a sound clip's: it must make the sound too)
            val covers = out.values.firstOrNull { it.uri == uri && it.stream == stream && it.a <= s0 && it.b >= s1 }
            if (covers != null) { if (audio && !covers.needsAudio) out[covers.key] = covers.copy(needsAudio = true); continue }
            if (skipPending && pendingCovers(uri.toString(), stream, s0, s1)) continue
            out[j.key] = out[j.key]?.let { if (audio) it.copy(needsAudio = true) else it } ?: j
        }
        return out.values.toList()
    }

    private val pendingRanges = ConcurrentHashMap<String, Job>()
    private fun pendingCovers(uri: String, stream: Int, s0: Double, s1: Double) =
        pendingRanges.values.any { it.uri.toString() == uri && it.gen == SourceIds.gen(it.uri) && it.stream == stream && it.a <= s0 && it.b >= s1 }

    /** Create the missing reversed files, in the background (playback). */
    fun ensure(context: Context, s: Snapshot, uriOf: (Long) -> Uri?) {
        val app = context.applicationContext
        dir(app)
        if (s.sequence?.let { q -> (q.video + q.audio).any { t -> t.clips.any { it.reverse && it.hold == null } } } != true) return
        worker.execute {
            for (j in jobsOf(app, s, uriOf)) {
                if (failed.containsKey(j.key) || pending.putIfAbsent(j.key, Unit) != null) continue
                pendingRanges[j.key] = j
                worker.execute { run(app, j) }
            }
        }
    }

    /**
     * All reversed files (the export): missing ones are created now. Error = the export aborts with the error.
     * Cancelling lets go at once: the job already running on the jobs' thread goes on in the background (its file is
     * kept for the preview), the ones this call would have run after it are left.
     */
    suspend fun await(context: Context, s: Snapshot, uriOf: (Long) -> Uri?) = withContext(Dispatchers.IO) {
        // nothing reversed: nothing to wait for (not even a job of another timeline still on the jobs' thread)
        if (s.sequence?.let { q -> (q.video + q.audio).any { t -> t.clips.any { it.reverse && it.hold == null && it.text == null } } } != true) return@withContext
        val app = context.applicationContext
        dir(app)
        val done = CompletableDeferred<Unit>()
        val stop = AtomicBoolean()
        // on the same thread as the background jobs: a job already running finishes first
        worker.execute {
            try {
                // including those waiting in the queue (they run here and now; the queue then finds them done)
                if (!stop.get()) for (j in jobsOf(app, s, uriOf, skipPending = false)) {
                    if (stop.get()) break
                    pending[j.key] = Unit
                    pendingRanges[j.key] = j
                    if (!run(app, j)) error(failed[j.key] ?: "reverse failed")
                }
                done.complete(Unit)
            } catch (e: Throwable) { done.completeExceptionally(e) }
        }
        // waited for without holding a thread, so the export's cancel ends the wait (a blocking wait outlived it)
        try { done.await() } catch (e: CancellationException) { stop.set(true); throw e }
    }

    private fun name(j: Job): String = MessageDigest.getInstance("SHA-1").digest(j.key.toByteArray()).joinToString("") { "%02x".format(it) }

    /** One job (on the worker thread). true = done. */
    private fun run(c: Context, j: Job): Boolean {
        val d = dir(c)
        try {
            // a stream k ≥ 1's job is done only by that stream's file (the first stream's, made for the same range just
            // before, is another microphone)
            val done = if (j.video) {
                // (a sound clip's job: its sound must be there too – not only a reversed picture made without it)
                val pic = covering(j.uri.toString(), j.a, j.b, false) != null
                val snd = covering(j.uri.toString(), j.a, j.b, true) != null
                if (j.needsAudio) snd else pic || snd
            } else covering(j.uri.toString(), j.a, j.b, true, j.stream) != null
            if (done) return true
            se.gendut.klipp.CrashReport.note("reverse starting: ${j.uri.lastPathSegment} ${"%.1f".format(j.a)}–${"%.1f".format(j.b)} s")
            main.post { onMessage?.invoke(Str.t(R.string.reversals_preparing)) }
            val base = name(j)
            val hasVideo = j.video && trackOf(c, j.uri, "video/") != null
            // a stream k ≥ 1 that isn't there fails in decodePcm (said, never another stream's sound)
            val hasAudio = j.stream > 0 || trackOf(c, j.uri, "audio/") != null
            // SDR kept with headroom (super-whites, see Headroom); HDR kept as HDR
            val headroom = Headroom.active && !(Perf.isHdr(c, j.uri) == true && EncoderCaps.hdrSupported)
            val video = if (hasVideo) File(d, base + if (headroom) Headroom.SUFFIX else ".mp4").also { if (!it.exists()) reverseVideo(c, j, it, headroom) } else null
            val audio = if (hasAudio) File(d, "$base.wav").also { if (!it.exists()) reverseAudio(c, j, it) } else null
            if (video == null && audio == null) error("no video or audio in the file")
            add(Rendition(j.uri.toString(), j.a, j.b, video, audio, 0, 0, j.stream, j.gen))
            video?.let { MediaProbe.probe(c, Uri.fromFile(it)) }
            save(d)
            se.gendut.klipp.CrashReport.note("reverse done: ${j.uri.lastPathSegment}")
            main.post { revision++ }
            return true
        } catch (e: Throwable) {
            val m = e.message ?: e.javaClass.simpleName
            failed[j.key] = m
            se.gendut.klipp.CrashReport.note("reverse error: $m")
            main.post { onMessage?.invoke(Str.t(R.string.reversals_failed, m)) }
            return false
        } finally {
            pending.remove(j.key)
            pendingRanges.remove(j.key)
        }
    }

    /** Add with own ids (negative, stable during the run: the list only grows). */
    private fun add(r: Rendition) = synchronized(ready) {
        val n = ready.size
        ready += r.copy(vid = -(2L * n + 2), aid = -(2L * n + 3))
    }

    private fun trackOf(c: Context, uri: Uri, prefix: String): Int? {
        if (prefix == "audio/") {
            // (also what only the player's extractor reads – AC-3 in Matroska; else such a clip's reversed sound was
            // never made, and the preview waited for it)
            val ex = AudioExtractor.open(c, uri)
            try {
                for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
                return null
            } finally { ex.release() }
        }
        val ex = MediaExtractor()
        try {
            ex.setSource(c, uri)
            for (i in 0 until ex.trackCount) if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith(prefix) == true) return i
            return null
        } finally { ex.release() }
    }

    // ------------------------------------------------------------------ video

    private fun reverseVideo(c: Context, j: Job, out: File, headroom: Boolean) {
        val intra = File(out.path + ".intra.mp4")
        try {
            // first with keyframes only; for an encoder that still makes inter frames: every frame as a keyframe
            var ok = false
            for (interval in floatArrayOf(0f, 0.001f)) {
                intra.delete()
                transcodeIntra(c, j, intra, interval, headroom)
                if (remuxReversed(intra, File(out.path + ".tmp"), j.b - j.a)) { ok = true; break }
            }
            if (!ok) error("the encoder does not produce keyframes only")
            if (!File(out.path + ".tmp").renameTo(out)) error("could not save the file")
        } finally {
            intra.delete()
            File(out.path + ".tmp").delete()
        }
    }

    /** The range with keyframes only, full resolution (10 bits and HDR kept when the phone can). */
    private fun transcodeIntra(c: Context, j: Job, out: File, interval: Float, headroom: Boolean) {
        val hdr = Perf.isHdr(c, j.uri) == true
        val keepHdr = hdr && EncoderCaps.hdrSupported
        val ten = if (keepHdr || VideoPipeline.bitDepth(c, j.uri) >= 10) VideoPipeline.tenBitProfile(MimeTypes.VIDEO_H265) else null
        val mime = if (ten != null || keepHdr) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val codec = Perf.codec(c, j.uri)
        // keyframes only need more data for the same quality: ~2.5 × the source's, within reasonable limits
        val px = (codec?.width ?: 1920).toLong() * (codec?.height ?: 1080)
        val floor = (40_000_000.0 * px / (1920.0 * 1080.0)).toLong()
        val bitrate = maxOf(floor, (codec?.bitrate ?: 0L) * 5 / 2).coerceIn(20_000_000L, 200_000_000L).toInt()
        val vs = VideoEncoderSettings.Builder().setBitrate(bitrate).setiFrameIntervalSeconds(interval)
        if (ten != null && !keepHdr) vs.setEncodingProfileLevel(ten.first, ten.second)
        val enc = DefaultEncoderFactory.Builder(c).setRequestedVideoEncoderSettings(vs.build()).setEnableFallback(true).build()
        val item = EditedMediaItem.Builder(
            MediaItem.Builder().setUri(j.uri).setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(Math.round(j.a * 1000)).setEndPositionMs(Math.round(j.b * 1000)).build(),
            ).build(),
        ).setRemoveAudio(true)
            .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(if (headroom && !keepHdr) Headroom.encodeEffect() else null))).build()
        val comp = Composition.Builder(EditedMediaItemSequence.Builder(setOf(androidx.media3.common.C.TRACK_TYPE_VIDEO)).addItem(item).build())
            .setHdrMode(if (keepHdr) Composition.HDR_MODE_KEEP_HDR else VideoPipeline.toneMapMode(hdr, false))
            .build()
        val done = CountDownLatch(1)
        var err: ExportException? = null
        // kept, so that a transcode that takes too long can be stopped (on the main thread, where it was built)
        val running = java.util.concurrent.atomic.AtomicReference<Transformer?>()
        val boosts = java.util.concurrent.atomic.AtomicReference<Perf.Boost?>()
        main.post {
            // Snapdragon: the encoding threads on the big cores (see Perf.Boost)
            boosts.set(Perf.Boost(c))
            val t = Transformer.Builder(c)
                .setAssetLoaderFactory(Perf.assetLoaderFactory(c))
                .setVideoMimeType(mime)
                .setEncoderFactory(enc)
                .setVideoFrameProcessorFactory(VideoPipeline.processorFactory(ten != null))
                .addListener(object : Transformer.Listener {
                    override fun onCompleted(composition: Composition, exportResult: ExportResult) { boosts.getAndSet(null)?.close(); done.countDown() }
                    override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) { boosts.getAndSet(null)?.close(); err = exportException; done.countDown() }
                })
                .build()
            running.set(t)
            runCatching { t.start(comp, out.absolutePath) }.onFailure { e -> boosts.getAndSet(null)?.close(); err = ExportException.createForUnexpected(Exception(e)); done.countDown() }
        }
        if (!done.await(30, TimeUnit.MINUTES)) {
            // stopped before the file is given up (the caller deletes it): left running, it held the encoder and kept
            // writing, and the next try of the same range started a second one beside it
            val cancelled = CountDownLatch(1)
            main.post {
                runCatching { running.getAndSet(null)?.cancel() }
                runCatching { boosts.getAndSet(null)?.close() }
                cancelled.countDown()
            }
            cancelled.await(5, TimeUnit.SECONDS)
            error("took too long")
        }
        err?.let { throw IllegalStateException("${it.errorCodeName} ${it.message}", it) }
    }

    /** Where frame [i] of [times] (rising, µs) begins in the reversed file of length [end]; [frame]: the last one's length. */
    internal fun reversedStart(times: List<Long>, i: Int, frame: Long, end: Long): Long = end - (times.getOrNull(i + 1) ?: (times[i] + frame))

    /**
     * The frames in reverse order (file time r ↔ source time b − r). false = the file has inter frames (cannot be
     * reversed without decoding).
     */
    internal fun remuxReversed(input: File, out: File, span: Double): Boolean {
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ex.setDataSource(input.path)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: error("no video in the intermediate file")
            ex.selectTrack(track)
            val format = ex.getTrackFormat(track)
            val times = ArrayList<Long>()
            var maxSize = 0
            while (true) {
                val t = ex.sampleTime
                if (t < 0) break
                if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC == 0) return false
                times += t
                maxSize = maxOf(maxSize, ex.sampleSize.toInt())
                ex.advance()
            }
            if (times.isEmpty()) error("the intermediate file is empty")
            times.sort()
            // one frame's duration (median) – the last frame ends at the range's end
            val frame = if (times.size > 1) times.zipWithNext { a, b -> b - a }.sorted()[(times.size - 1) / 2] else 33_333L
            val end = Math.round(span * 1_000_000)
            val m = MediaMuxer(out.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
            if (format.containsKey(MediaFormat.KEY_ROTATION)) m.setOrientationHint(format.getInteger(MediaFormat.KEY_ROTATION))
            val outTrack = m.addTrack(format)
            m.start()
            val buf = ByteBuffer.allocateDirect(maxSize.coerceAtLeast(1))
            val info = MediaCodec.BufferInfo()
            var last = -1L
            for (i in times.indices.reversed()) {
                val t = times[i]
                ex.seekTo(t, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
                if (ex.sampleTime != t) error("could not read the frame at ${t / 1000} ms")
                buf.clear()
                val size = ex.readSampleData(buf, 0)
                // the frame was shown until the next one (a phone's frames aren't evenly spaced: with one length for all, the
                // picture drifted from its sound) → reversed: [end − next, end − t)
                val pts = reversedStart(times, i, frame, end).coerceAtLeast(last + 1)
                // a video shorter than the range (the audio track runs longer): the muxer moves the first frame to 0,
                // which would slide the whole file forward – the first frame is held from 0 instead
                if (last < 0 && pts > 0) {
                    info.set(0, size, 0L, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    m.writeSampleData(outTrack, buf, info)
                }
                info.set(0, size, pts, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                m.writeSampleData(outTrack, buf, info)
                last = pts
            }
            m.stop()
            return true
        } finally {
            runCatching { muxer?.release() }
            ex.release()
        }
    }

    // ------------------------------------------------------------------ audio

    /** The audio in [a, b] backwards as WAV (16 bits). */
    private fun reverseAudio(c: Context, j: Job, out: File) {
        val raw = File(out.path + ".raw")
        val tmp = File(out.path + ".tmp")
        try {
            val (rate, channels) = decodePcm(c, j, raw)
            writeReversedWav(raw, tmp, rate, channels)
            if (!tmp.renameTo(out)) error("could not save the audio")
        } finally {
            raw.delete(); tmp.delete()
        }
    }

    /** What [decodePcmRange] decoded: its rate, channels and the decoder's channel mask (0 = not said). */
    internal data class Decoded(val rate: Int, val channels: Int, val mask: Int)

    /** [decodePcm] for others (the rendered sound effects): [float32] – 32-bit float samples, nothing clipped (F14). */
    internal fun decodePcmRange(c: Context, uri: Uri, a: Double, b: Double, raw: File, float32: Boolean = false): Decoded {
        var mask = 0
        val (rate, ch) = decodePcm(c, Job(uri, a, b), raw, float32) { mask = it }
        return Decoded(rate, ch, mask)
    }

    /** Decode [a, b) of the job's audio stream to raw 16-bit (or [float32]) PCM in [raw]; returns (sample rate, channels). */
    private fun decodePcm(c: Context, j: Job, raw: File, float32: Boolean = false, onMask: (Int) -> Unit = {}): Pair<Int, Int> {
        // (Android's extractor, or the player's for what Android doesn't read – AC-3 in Matroska; a stream k ≥ 1 by the
        // extractor that numbered the file's streams – Android's may list fewer of them)
        val ex = if (j.stream > 0) AudioStreams.openStream(c, j.uri, j.stream) else AudioExtractor.open(c, j.uri)
        var dec: MediaDecoder? = null
        try {
            val track = audioTrackIndex((0 until ex.trackCount).map { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME) }, j.stream)
                ?: error("the file has no audio stream ${j.stream}")
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            // uncompressed (24-bit, big-endian …): read in the input's encoding whatever the decoder says, as playback and the
            // export do – a 24-bit WAV played right but came out as noise backwards or with a rendered effect
            val rawIn = if (fmt.getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_RAW) PcmSamples.RawPassthrough(fmt) else null
            val codec = MediaDecoder.audio(fmt.getString(MediaFormat.KEY_MIME)!!).also { dec = it }
            codec.configure(fmt, null, null, 0)
            codec.start()
            val a = Math.round(j.a * 1_000_000); val b = Math.round(j.b * 1_000_000)
            ex.seekTo(a, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            // (read into a buffer of ours, copied into the decoder's when queued – see CodecInput)
            val feed = CodecInput(codec)
            val io = object : PcmDecoder {
                override fun dequeueInputBuffer(timeoutUs: Long) = codec.dequeueInputBuffer(timeoutUs)
                override fun inputBuffer(index: Int): ByteBuffer = feed.buffer(index)
                override fun queueInputBuffer(index: Int, size: Int, timeUs: Long, flags: Int) = feed.queue(index, size, timeUs, flags)
                override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long) = codec.dequeueOutputBuffer(info, timeoutUs)
                override fun outputFormat(): Triple<Int, Int, Boolean> {
                    val f = codec.outputFormat
                    return Triple(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        f.containsKey(MediaFormat.KEY_PCM_ENCODING) && f.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_FLOAT)
                }
                override fun outputMask(): Int = codec.outputFormat.let { f -> if (f.containsKey(MediaFormat.KEY_CHANNEL_MASK)) f.getInteger(MediaFormat.KEY_CHANNEL_MASK) else 0 }
                override fun outputEncoding(): Int? = codec.outputFormat.let { f -> if (f.containsKey(MediaFormat.KEY_PCM_ENCODING)) f.getInteger(MediaFormat.KEY_PCM_ENCODING) else null }
                override fun outputBuffer(index: Int): ByteBuffer = codec.getOutputBuffer(index)!!
                override fun releaseOutputBuffer(index: Int) = codec.releaseOutputBuffer(index, false)
            }
            val src = object : PcmSource {
                override fun readSampleData(buf: ByteBuffer) = ex.readSampleData(buf, 0)
                override val sampleTime get() = ex.sampleTime
                override fun advance() { ex.advance() }
            }
            return raw.outputStream().buffered(1 shl 16).use { os ->
                drainPcm(io, src, a, b, fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE), fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT), os, float32 = float32, rawIn = rawIn, onMask = onMask)
            }
        } finally {
            runCatching { dec?.stop() }; runCatching { dec?.release() }
            ex.release()
        }
    }

    /** The decoder as [drainPcm] uses it (the phone's MediaCodec; a stand-in in tests). */
    internal interface PcmDecoder {
        fun dequeueInputBuffer(timeoutUs: Long): Int
        fun inputBuffer(index: Int): ByteBuffer
        fun queueInputBuffer(index: Int, size: Int, timeUs: Long, flags: Int)
        fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int
        /** (sample rate, channels, float samples) – asked after [MediaCodec.INFO_OUTPUT_FORMAT_CHANGED]. */
        fun outputFormat(): Triple<Int, Int, Boolean>
        /** The output's channel mask (Android's AudioFormat bits; 0 = not said) – asked with [outputFormat]. */
        fun outputMask(): Int = 0
        /** The output's PCM encoding as the decoder says it (null = not said) – asked with [outputFormat]. */
        fun outputEncoding(): Int? = null
        fun outputBuffer(index: Int): ByteBuffer
        fun releaseOutputBuffer(index: Int)
    }

    /** The compressed samples as [drainPcm] reads them (the phone's MediaExtractor; a stand-in in tests). */
    internal interface PcmSource {
        fun readSampleData(buf: ByteBuffer): Int
        val sampleTime: Long
        fun advance()
    }

    /**
     * Decodes the source's samples from [a] (µs, the source already sought there) up to [b] through [codec] into [os]
     * as 16-bit PCM; returns (sample rate, channels).
     */
    internal fun drainPcm(
        codec: PcmDecoder, ex: PcmSource, a: Long, b: Long, rate0: Int, channels0: Int, os: java.io.OutputStream,
        now: () -> Long = System::nanoTime, stallNs: Long = STALL_NS,
        /**
         * 32-bit float out (little-endian) – the rendered effects' input: nothing clipped, values past full scale kept
         * (the alpha.15 review's F14); else 16 bits (a reversed file: the source's own samples).
         */
        float32: Boolean = false,
        /** Uncompressed input read in its own encoding, whatever the decoder says; null = as the decoder says. */
        rawIn: PcmSamples.RawPassthrough? = null,
        /** The decoder's channel mask when it says it (the rendered effects fold more than two channels by it – F15). */
        onMask: (Int) -> Unit = {},
    ): Pair<Int, Int> {
        var rate = rate0
        var channels = channels0
        var float = false
        var said: Int? = null
        val info = MediaCodec.BufferInfo()
        var inDone = false
        // the last time the decoder took a sample or gave something back: a decoder that stops doing either (one that
        // never says the end of its output, or holds every buffer) ends the decode with an error – before, this loop
        // spun for good and held the jobs' thread, and every later reverse, rendered effect and export behind it
        var moved = now()
        val placer = RangePlacer(os, a, b)
        while (true) {
            if (now() - moved > stallNs) error("the audio decoder stalled")
            if (!inDone) {
                val i = codec.dequeueInputBuffer(10_000)
                if (i >= 0) {
                    moved = now()
                    val ib = codec.inputBuffer(i)
                    val n = ex.readSampleData(ib)
                    if (n < 0 || ex.sampleTime > b) { codec.queueInputBuffer(i, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                    else { val t = ex.sampleTime; rawIn?.queued(t, n); codec.queueInputBuffer(i, n, t, 0); ex.advance() }
                }
            }
            val o = codec.dequeueOutputBuffer(info, 10_000)
            if (o >= 0 || o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) moved = now()
            if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                val (r, ch, fl) = codec.outputFormat()
                rate = r; channels = ch; float = fl
                said = codec.outputEncoding()
                onMask(codec.outputMask())
                continue
            }
            if (o < 0) continue
            val ob = codec.outputBuffer(o)
            if (info.size > 0) {
                ob.position(info.offset); ob.limit(info.offset + info.size)
                val how = rawIn?.encodingOf(info.presentationTimeUs, info.size, channels, said)
                val pcm: ByteArray = if (how != null) {
                    // (16-bit little-endian to 16 bits: the source's own bytes)
                    if (!float32 && how.encoding == android.media.AudioFormat.ENCODING_PCM_16BIT && how.order == ByteOrder.LITTLE_ENDIAN) ByteArray(info.size).also { ob.get(it) }
                    else {
                        val f = PcmSamples.floats(ob.order(how.order), info.size, how.encoding)
                        if (float32) ByteBuffer.allocate(f.size * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asFloatBuffer().put(f) }.array() else PcmSamples.to16(f)
                    }
                } else if (float32) {
                    val o = ByteBuffer.allocate(if (float) info.size else info.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    if (float) { val fb = ob.order(ByteOrder.nativeOrder()).asFloatBuffer(); while (fb.hasRemaining()) o.putFloat(fb.get()) }
                    else { val sb = ob.order(ByteOrder.nativeOrder()).asShortBuffer(); while (sb.hasRemaining()) o.putFloat(sb.get() / 32768f) }
                    o.array()
                // 16 bits out (float is rescaled)
                } else if (float) {
                    val fb = ob.order(ByteOrder.nativeOrder()).asFloatBuffer()
                    val s = ByteArray(fb.remaining() * 2)
                    var k = 0
                    while (fb.hasRemaining()) { val v = (fb.get().coerceIn(-1f, 1f) * 32767f).toInt(); s[k++] = v.toByte(); s[k++] = (v shr 8).toByte() }
                    s
                } else ByteArray(info.size).also { ob.get(it) }
                placer.put(info.presentationTimeUs, rate, (if (float32) 4 else 2) * channels, pcm)
            }
            codec.releaseOutputBuffer(o)
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        placer.finish(rate, (if (float32) 4 else 2) * channels)
        return rate to channels
    }

    /**
     * Writes the decoded blocks of the range [a, b) (µs) where they belong in the range's time, frame 0 at [a], by the
     * rule a stream's stand-in follows too ([PcmBlocks]): silence where a block starts later than the end of what is
     * written (a stream that starts late, a gap in it), the frames before [a] and those already written cut away (an
     * overlap), nothing at or past [b], and at the end silence up to the range's full length. The blocks used to be
     * written back to back, so a late stream or a gap was squeezed out of the time and a reversed clip's sound landed
     * early (or the rendered effects' sound did). The first block that reaches into the range is placed strictly at
     * its own time; once it is written, a block within [PcmBlocks.SLACK_US] of the end follows straight on (times are
     * rounded, often to whole milliseconds). A range that a WAV can't hold (4 GB of samples) is an error before
     * anything is written.
     */
    internal class RangePlacer(sink: java.io.OutputStream, private val a: Long, private val b: Long) : PcmBlocks(sink) {
        /** The range's length in frames at [rate]; refused when its samples would not fit a WAV. */
        private fun frames(rate: Int, frameBytes: Int): Long {
            val n = maxOf(0L, b - a) * rate / 1_000_000
            if (n > AudioStreams.PcmPlacer.MAX_DATA / frameBytes) error(AudioStreams.PcmPlacer.TOO_LONG)
            return n
        }

        /** Block [pcm] (16-bit samples, [frameBytes] a frame) at [ptsUs] in the file's time, [rate] frames a second. */
        fun put(ptsUs: Long, rate: Int, frameBytes: Int, pcm: ByteArray) {
            val end = frames(rate, frameBytes)
            val n = (pcm.size / frameBytes).toLong()
            // kept within the range (and an hour before it) before the multiplication, which a nonsense time would overflow
            val d = (ptsUs - a).coerceIn(-(b - a) - 3_600_000_000L, b - a)
            val (at, skip) = place(Math.floorDiv(d * rate, 1_000_000L), n, rate) ?: return
            if (at >= end) return
            write(at, pcm, skip, minOf(n - skip, end - at), frameBytes)
        }

        /** Silence up to the range's full length (a stream that ends before [b]). */
        fun finish(rate: Int, frameBytes: Int) {
            val end = frames(rate, frameBytes)
            if (end > written) silence(end - written, frameBytes)
        }
    }

    /** How long the decoder may go without taking a sample or giving one back before it counts as stuck. */
    internal const val STALL_NS = 15_000_000_000L

    /** [raw] (16-bit PCM) backwards as WAV, in chunks (memory suffices for long clips). */
    internal fun writeReversedWav(raw: File, out: File, rate: Int, channels: Int) {
        val frameBytes = 2 * channels
        val total = raw.length() / frameBytes * frameBytes
        RandomAccessFile(raw, "r").use { inp ->
            out.outputStream().buffered(1 shl 16).use { os ->
                // (refused when the sizes would wrap: a WAV holds at most 4 GB of samples)
                os.write(AudioStreams.PcmPlacer.wavHeader(rate, channels, total / frameBytes))
                val chunk = (1 shl 16) / frameBytes * frameBytes
                val buf = ByteArray(chunk)
                val rev = ByteArray(chunk)
                var end = total
                while (end > 0) {
                    val n = minOf(chunk.toLong(), end).toInt()
                    inp.seek(end - n)
                    inp.readFully(buf, 0, n)
                    // the sample frames (all channels together) in reverse order
                    val frames = n / frameBytes
                    for (f in 0 until frames) System.arraycopy(buf, f * frameBytes, rev, (frames - 1 - f) * frameBytes, frameBytes)
                    os.write(rev, 0, n)
                    end -= n
                }
            }
        }
    }

    // ------------------------------------------------------------------ index on disk

    /**
     * Bumped when reversed files come out differently: the old ones are then made anew. 7: each of a source's generation
     * ([SourceIds], F08) – the ones before can't tell what file they were made of.
     */
    private const val INDEX = "index7.json"

    private fun index(d: File) = File(d, INDEX)

    private fun save(d: File) = synchronized(ready) {
        runCatching {
            val a = JSONArray()
            for (r in ready) a.put(JSONObject().put("uri", r.uri).put("a", r.a).put("b", r.b).put("video", r.video?.name ?: JSONObject.NULL).put("audio", r.audio?.name ?: JSONObject.NULL).put("stream", r.stream).put("gen", r.gen))
            index(d).writeText(a.toString())
        }
    }

    private fun load(d: File) = synchronized(ready) {
        if (ready.isNotEmpty()) return@synchronized
        if (d.list()?.any { it.startsWith("index") && it != INDEX } == true) d.listFiles()?.forEach { it.delete() }
        runCatching {
            val a = JSONArray(index(d).readText())
            for (i in 0 until a.length()) {
                val o = a.getJSONObject(i)
                val v = o.optString("video").takeIf { !o.isNull("video") && it.isNotEmpty() }?.let { File(d, it) }?.takeIf { it.exists() }
                val w = o.optString("audio").takeIf { !o.isNull("audio") && it.isNotEmpty() }?.let { File(d, it) }?.takeIf { it.exists() }
                if (v == null && w == null) continue
                // an index from before streams were kept: every file is of the first stream
                add(Rendition(o.getString("uri"), o.getDouble("a"), o.getDouble("b"), v, w, 0, 0, o.optInt("stream", 0), o.optInt("gen", 1)))
            }
        }
    }

    /** For tests: a finished range and the item's file. */
    internal fun putForTest(item: Long, uri: String, a: Double, b: Double, video: File?, audio: File?, stream: Int = 0) {
        itemUris[item] = uri
        add(Rendition(uri, a, b, video, audio, 0, 0, stream))
    }

    internal fun clearForTest() { synchronized(ready) { ready.clear() }; itemUris.clear() }

    /** For tests: [r] on the jobs' thread (to hold it busy). */
    internal fun runOnWorkerForTest(r: Runnable) = worker.execute(r)
}
