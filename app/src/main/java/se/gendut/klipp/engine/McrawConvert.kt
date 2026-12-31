package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ArrayBlockingQueue

/**
 * Develops RAW video – a MotionCam .mcraw, a Rawr .rraw or a folder of DNGs, each read through its [RawLib] – into a log
 * clip (10-bit HEVC, BT.2020, limited range) that Klipp then edits like any log clip – S-Log3 / S-Gamut3.Cine by default
 * (OpenDRT's default input: no setting to change), or another log Klipp reads.
 *
 * Per frame, on the GPU: the frame's own black level, the lens shading map (MotionCam doesn't bake it in), the as-shot
 * white balance, a Malvar–He–Cutler demosaic, the camera's ForwardMatrix1 (ColorMatrix1 when there is none, or when it
 * is only a placeholder – see [isPlaceholderForwardMatrix]) to XYZ, Bradford to D65, the output gamut and its log
 * curve. The sensor's clip lands log2(EI/25) stops over 18 % grey (EI from the picker or Auto, as on a log camera);
 * clipped highlights stay neutral. The frames are decoded on other threads while the GPU and the encoder work, and the
 * file's sound is encoded to AAC beside them and muxed in. The file's own size when the encoder takes it.
 */
object McrawConvert {
    /** Stops of the sensor's clip over 18 % grey at [ei] (Klipp's EI terms: EI 800 = 5 stops). */
    fun headroom(ei: Int): Float = kotlin.math.log2(ei / 25f)

    /**
     * "Auto" EI, from the middle frame ([RawMeter]; the picture only). null = the file could not be read. Blocking.
     */
    fun autoEi(ctx: Context, src: Uri): Int? {
        val lib = RawLib.of(ctx, src)?.takeIf { it.available } ?: return null
        val source = lib.openSource(ctx, src) ?: return null
        val h = source.h
        try {
            val info = JSONObject(lib.info(h))
            val c = info.getJSONObject("container")
            val n = info.getJSONArray("frames").length()
            val ff = info.getJSONObject("firstFrame")
            val w = ff.getInt("width"); val hh = ff.getInt("height")
            val buf = ByteBuffer.allocateDirect(w * hh * 2).order(ByteOrder.LITTLE_ENDIAN)
            val meta = lib.decodeTo(h, n / 2, buf)?.let { JSONObject(it) } ?: return null
            val blackMax = (c.optJSONArray("blackLevel")?.let { a -> (0 until a.length()).maxOfOrNull { a.getDouble(it) } } ?: 0.0).toInt() + 1
            val empty = lib.emptyBottomRows(h, blackMax)
            val ch = if (empty >= hh / 20) hh - empty else hh
            val black = meta.optJSONArray("dynamicBlackLevel") ?: c.optJSONArray("blackLevel") ?: JSONArray(listOf(0, 0, 0, 0))
            val white = meta.optDouble("dynamicWhiteLevel", c.optDouble("whiteLevel", 1023.0))
            val pattern = when (c.optString("sensorArrangment", "rggb").lowercase()) { "bggr" -> "BGGR"; "grbg" -> "GRBG"; "gbrg" -> "GBRG"; else -> "RGGB" }
            return RawMeter.ei(buf.asShortBuffer(), w, ch, pattern, List(4) { black.optDouble(it, 0.0) }, white)
        } catch (e: Throwable) {
            return null
        } finally {
            source.close()
        }
    }

    /**
     * [unreadable]: the failure lies in the file itself (not a RAW video Klipp reads, it can't be opened, too many frames
     * can't be read) – developing it again gives the same; a placeholder for it is taken out of the project.
     * [soundLost]: the source has sound, the develop was made without it – why (said at the import, kept with the develop,
     * see [McrawStore.Info.soundLost]); null when the sound is in the file or the source has none.
     * [codecStuck]: not developed because a call in the phone's codec or storage never returned – this develop's, or
     * earlier ones' (refused, see [RawJobs]): nothing to do with the file, so a placeholder for it stays.
     */
    class Result(val uri: Uri?, val summary: String, val log: String, val unreadable: Boolean = false, val soundLost: SoundLoss? = null,
                 val codecStuck: Boolean = false)

    /** A develop not made because a call never returned ([RawJobs.Ended.Stuck] in [what]), or refused ([RawJobs.refusal]). */
    internal fun stuckResult(what: String?): Result =
        if (what == null) Result(null, RawJobs.refusal() ?: se.gendut.klipp.Str.t(se.gendut.klipp.R.string.mcraw_stuck_refused), "", codecStuck = true)
        else Result(null, se.gendut.klipp.Str.t(se.gendut.klipp.R.string.mcraw_stuck, what), "stuck in $what", codecStuck = true)

    /**
     * What a develop has open at its end ([name]), let go by [letGo]: its [stop] (none for a surface or a file) and its
     * [release] or close.
     */
    internal class Open(val name: String, val stop: (() -> Unit)?, val release: () -> Unit)

    /**
     * Lets [open] go, in order, on the develop's own thread – each stop and release a call of its own ([RawJobs.Job.call]):
     * a stop that throws still has its release; a call that never returns leaves the develop stuck right there, and
     * nothing after it is let go (a muxer's file descriptor isn't closed under a muxer that may still write). The errors,
     * by name.
     */
    internal fun letGo(job: RawJobs.Job, open: List<Open>): List<Pair<String, Throwable>> {
        val errors = ArrayList<Pair<String, Throwable>>()
        for (o in open) {
            o.stop?.let { s -> job.call("${o.name}: stop()", block = s)?.let { errors += "${o.name}: stop()" to it } }
            job.call("${o.name}: release()", block = o.release)?.let { errors += "${o.name}: release()" to it }
        }
        return errors
    }

    /**
     * Why a develop is without the sound its source has (A15-F19 – it went in as if the source had none): [reason] one of
     * [SLOW], [FAILED], [LATE]; [detail] the error's own words (for [FAILED]).
     */
    data class SoundLoss(val reason: String, val detail: String? = null) {
        companion object {
            /** The sound wasn't done [SOUND_WAIT_S] after the picture. */
            const val SLOW = "slow"
            /** Reading or encoding it failed (a codec that stopped answering, a sound file that can't be read …). */
            const val FAILED = "failed"
            /** It was ready only after the file had begun without a track for it. */
            const val LATE = "late"
        }
    }

    /**
     * Why the file is without the source's sound, from how the develop's sound ([DevelopSound]) ended: not [done] in time,
     * with a [failure], [encoded] but no track for it ([tracked]), or nothing out of the encoder. Null when it is in the
     * file ([muxed]) or the source turned out to have none (done, no error, nothing encoded).
     */
    internal fun soundLoss(muxed: Boolean, done: Boolean, failure: Throwable?, encoded: Boolean, tracked: Boolean): SoundLoss? = when {
        muxed -> null
        !done -> SoundLoss(SoundLoss.SLOW)
        failure != null -> SoundLoss(SoundLoss.FAILED, failure.message ?: failure.javaClass.simpleName)
        encoded && !tracked -> SoundLoss(SoundLoss.LATE)
        encoded -> SoundLoss(SoundLoss.FAILED, "nothing came out of the sound encoder")
        else -> null
    }

    /** The summary's words for the sound (the develop's log, English like the rest of it). */
    internal fun soundText(muxed: Boolean, lost: SoundLoss?): String = when {
        muxed -> " with sound"
        lost == null -> ", no sound (the source has none)"
        lost.reason == SoundLoss.SLOW -> ", WITHOUT the source's sound (not ready ${SOUND_WAIT_S} s after the picture)"
        lost.reason == SoundLoss.LATE -> ", WITHOUT the source's sound (ready too late for the file)"
        else -> ", WITHOUT the source's sound (${lost.detail ?: "it failed"})"
    }

    /** Not room on the phone for the develop ([need] bytes with a reserve, [free] free) – said before it starts. */
    class NoRoom(val need: Long, val free: Long) : Exception(
        se.gendut.klipp.Str.t(se.gendut.klipp.R.string.mcraw_no_room, need / 1e9, free / 1e9))

    /** A failure that lies in the file itself (see [Result.unreadable]). */
    private class Unreadable(message: String) : Exception(message)

    /**
     * Develops [src] into [outFile] (written as .part, renamed when done) at [ei] (≤ 0: Auto, see [autoEi]) into [out]
     * (an [OpenDrt.Input] key). [draft]: half size, each 2×2 CFA block one pixel (no demosaic) – a quick develop for
     * editing; the full one follows (McrawStore). Blocking: call off the main thread.
     *
     * The develop runs on a thread of its own that owns everything it opens ([RawJobs]); this returns when it ends – or
     * as soon as one of its calls hangs past its time, as stuck ([Result.codecStuck]), the thread left where it hangs.
     * With [RawJobs.MAX_STUCK] develops stuck it is refused at once.
     */
    fun convert(ctx: Context, src: Uri, outFile: java.io.File, ei: Int, out: String = OpenDrt.Input.SLOG3.key,
                draft: Boolean = false, high: Boolean = false, progress: (Float) -> Unit): Result {
        if (RawJobs.refusal() != null) return stuckResult(null)
        val outIn = OpenDrt.Input.of(out)
        val ended = RawJobs.run("develop") { job ->
            // the develop runs below the app's own threads (decoding, sound and drawing alike), so the app stays responsive
            // while clips develop – the screen was hard to use during an import
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            // (a develop given up on says nothing more: its progress would stand for the next one's)
            convert0(ctx, src, draft, outFile, ei, outIn, high, job) { p -> if (!job.abandoned) progress(p) }
        }
        return when (ended) {
            is RawJobs.Ended.Done -> ended.value
            // (said in the crash report's trail by RawJobs – no file written here: the storage may be what hangs)
            is RawJobs.Ended.Stuck -> stuckResult(ended.what)
        }
    }

    /**
     * [autoEi] for the develop's file name, on a thread of its own (a native read of the file, which can hang with the
     * storage): the EI (null: it couldn't be measured), or stuck.
     */
    internal fun autoEiJob(ctx: Context, src: Uri): RawJobs.Ended<Int?> =
        RawJobs.run("auto-ei") { job -> job.step("measuring the exposure (native read of the middle frame)"); autoEi(ctx, src) }

    private fun convert0(ctx: Context, src: Uri, draft: Boolean, outFile: java.io.File, ei0: Int, outIn: OpenDrt.Input,
                         high: Boolean, job: RawJobs.Job, progress: (Float) -> Unit): Result {
        val tCall = System.nanoTime()
        val log = StringBuilder()
        // (the sound thread writes here too)
        fun line(s: String) { synchronized(log) { log.append(s).append('\n') } }
        job.step("opening the RAW video")
        val lib = RawLib.of(ctx, src) ?: return Result(null, "Not a RAW video Klipp develops (MCRAW, RRAW or a DNG folder)", "", unreadable = true)
        if (!lib.available) return Result(null, "RAW library not loaded", "")
        val name = runCatching {
            ctx.contentResolver.query(src, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: "mcraw"
        val source = lib.openSource(ctx, src) ?: return Result(null, "Could not open it as RAW video (MCRAW, RRAW or a DNG folder)", "", unreadable = true)
        val h = source.h
        // (a part file of this develop's own: one stuck with its muxer on a part file must never share it with the next
        // develop of the same file and settings)
        val part = java.io.File(outFile.path + "." + job.id + ".part")
        try {
            job.step("reading the RAW video's details and its middle frame (native)")
            val info = JSONObject(lib.info(h))
            val c = info.getJSONObject("container")
            val frames = info.getJSONArray("frames")
            val n = frames.length()
            val ff = info.getJSONObject("firstFrame")
            val w = ff.getInt("width"); val hh = ff.getInt("height")
            val t0ns = frames.getLong(0)
            val fps = if (n > 1) (n - 1) / ((frames.getLong(n - 1) - t0ns) / 1e9) else 30.0
            line("convert: $name  ${w}x$hh  $n frames  ${"%.3f".format(fps)} fps")
            // the phone's orientation while shooting: the file is tagged to be turned (the pixels stay as the sensor gives
            // them), see Mcraw.rotationOf
            val rotation = Mcraw.rotationOf(c, ff)
            if (rotation != 0) line("rotation: $rotation° (orientation ${ff.optInt("orientation")}, sensor ${c.optInt("sensorOrientation", 90)})")

            // MotionCam pads the frame's buffer below the picture (4096×3072 holding a 4096×2560 picture): those rows,
            // all at the black level with no noise, are left out – the clip is the picture's own height
            val blackMax = (c.optJSONArray("blackLevel")?.let { a -> (0 until a.length()).maxOfOrNull { a.getDouble(it) } } ?: 0.0).toInt() + 1
            val probeBuf = ByteBuffer.allocateDirect(w * hh * 2)
            info.optJSONObject("dng")?.let { d -> line("DNG folder: ${d.optInt("missing")} of $n frames missing in the recording (repeated), ${d.optInt("bits")}-bit, ${d.optDouble("frameRate")} fps tag") }
            val empty = if (lib.decodeTo(h, n / 2, probeBuf) != null) lib.emptyBottomRows(h, blackMax) else 0
            val ch = if (empty >= hh / 20) ((hh - empty) / 16 * 16).coerceAtLeast(16) else hh
            if (ch != hh) line("picture height: $ch of $hh (the rest is padding)")

            // the encoder's size: the picture's own, else the largest of the same shape it takes
            val (ow, oh, codecName) = (if (draft) pickSize(w / 2, ch / 2, fps) else pickSize(w, ch, fps)) ?: return Result(null, "No HEVC 10-bit encoder for this size", log.toString())
            line("encoder: $codecName  ${ow}x$oh")
            // Standard: 0.25 bit a pixel; High: 1.6 times that (cleaner gradients, bigger files) up to the encoder's own top
            val standard = (ow.toLong() * oh * fps * 0.25).toLong().coerceIn(20_000_000L, 400_000_000L)
            val top = ((EncoderCaps.maxMbps(MediaFormat.MIMETYPE_VIDEO_HEVC) ?: 160.0) * 1e6).toLong()
            val bitrate = (if (high) maxOf(standard, minOf((standard * 1.6).toLong(), top)) else standard).toInt()
            line("bitrate: ${bitrate / 1_000_000} Mb/s")
            // room for the develop before it starts (F09: a long 4K take needs gigabytes – the encoder ran until the disk
            // was full): its size from the rate and length, a tenth more and a reserve, or said
            val roomNeed = Math.round(bitrate / 8.0 * (n / fps.coerceAtLeast(1.0)) * 1.1) + (200L shl 20)
            val roomFree = outFile.parentFile?.usableSpace ?: Long.MAX_VALUE
            if (roomFree < roomNeed) throw NoRoom(roomNeed, roomFree)

            val tAuto = System.nanoTime()
            job.step("measuring the exposure (native read of the middle frame)")
            val ei = ei0.takeIf { it > 0 } ?: autoEi(ctx, src) ?: 800
            if (ei0 <= 0) line("auto EI: $ei in ${ms(System.nanoTime() - tAuto)} ms")
            line("developed at EI $ei (sensor clip ${"%.1f".format(headroom(ei))} stops over 18 % grey)")
            val cfa = c.optString("sensorArrangment", "rggb")
            if (arr(c, "forwardMatrix1")?.let { isPlaceholderForwardMatrix(it) } == true) line("forwardMatrix1 is the sRGB placeholder: colorMatrix1 used")
            val camToOut = colorMatrix(c, ff, outIn.gamut)
            line("cfa $cfa  camera → ${outIn.label}: ${camToOut.joinToString { "%.4f".format(it) }}")

            // prepared first, nothing of it started: the buffers, the sound, the readers. The output file is opened and the
            // threads are started right at the try below, whose finally lets them go – memory running out on a buffer here
            // left the sound reading and the file open
            job.step("preparing the frame buffers")
            // the sound: AAC, encoded on its own thread while the frames are developed (it took 2-4 s before them), through
            // a handle of its own on the source (DevelopSound: never this one, closed when the develop ends). The muxer
            // needs its format to start, which the encoder gives at once; the samples are written at the end.
            val rate = info.optInt("audioRate"); val channels = info.optInt("audioChannels")
            val sound = soundFor(lib, ctx, src, rate, channels, t0ns)
            // (the sound is in the file only when its track was added and its samples written – the summary says so)
            var soundMuxed = false
            // (the source has sound but the file is made without it: why – said, and kept with the develop)
            var soundLost: SoundLoss? = null
            // where the time goes, per stage (for optimizing): decode on the reader thread; on this one the
            // wait for a decoded frame, the upload and draw (texture upload is a CPU copy), the swap (blocks when the
            // encoder has no free input buffer or the GPU is behind) and the drain to the muxer
            val tDecode = java.util.concurrent.atomic.AtomicLong(0)
            var tWait = 0L; var tDraw = 0L; var tSwap = 0L; var tDrain = 0L; var uploadNs = 0L
            val bytes = w * hh * 2
            // decoded frames, in order, from READERS threads, each with its own handle on the file: thread t
            // decodes frames t, t + READERS, … into its own queue, and the frames are taken from the queues in turn.
            // One decode thread was the limit (13 ms a frame, 21-27 ms with other work running). Buffers: each thread
            // holds at most one queued and one being decoded, plus the one being drawn.
            class Frame(val index: Int, val buf: ByteBuffer, val meta: JSONObject?)
            val READERS = readerCount(draft, lib.heavyFrames)
            val nBuf = READERS * 2 + 1
            val free = ArrayBlockingQueue<ByteBuffer>(nBuf).apply { repeat(nBuf) { add(ByteBuffer.allocateDirect(bytes).order(ByteOrder.LITTLE_ENDIAN)) } }
            val readyQ = List(READERS) { ArrayBlockingQueue<Frame>(1) }
            val stop = java.util.concurrent.atomic.AtomicBoolean(false)
            val readers = List(READERS) { t ->
                Thread {
                    runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                    val rs = lib.openSource(ctx, src)
                    val rh = rs?.h ?: 0L
                    try {
                        var i = t
                        while (i < n) {
                            if (stop.get()) break
                            val b = free.take()
                            val td = System.nanoTime()
                            val m = if (rh != 0L) lib.decodeTo(rh, i, b) else null
                            tDecode.addAndGet(System.nanoTime() - td)
                            readyQ[t].put(Frame(i, b, m?.let { JSONObject(it) }))
                            i += READERS
                        }
                    } catch (_: InterruptedException) {
                    } catch (e: Throwable) {
                        android.util.Log.e("KlippMcraw", "reader", e)
                    } finally { rs?.close() }
                }.apply { this.name = "mcraw-read-$t" }
            }
            // a develop given up on as stuck (its own thread left where it hangs): its readers and its sound are told to stop
            // – a flag and an interrupt, nothing closed – and let their own handles and codec go as they end
            job.onAbandon { stop.set(true); readers.forEach { it.interrupt() }; sound?.stop() }
            // the readers told to stop (once the frames are all read, or on the way out): a reader still in a native read
            // after its wait goes on with its own handle and counts as stuck until it returns (RawJobs.linger)
            var readersStopped = false
            fun stopReaders() {
                if (readersStopped) return
                readersStopped = true
                stop.set(true)
                readers.forEach { it.interrupt() }
                job.step("waiting for the frame readers")
                readers.forEach { joinThrough(it, 2000) }
                readers.filter { it.isAlive }.forEach {
                    line("${it.name}: still reading after 2 s – left with its own handle")
                    RawJobs.linger(job, it, "${it.name} (a native read of the RAW file, on its own handle)")
                }
            }

            var encoded = 0
            var failed = 0
            // (what is open until the normal end lets it go: a failure on the way – a stalled read, the encoder stopping,
            // the GPU – released none of them, F119)
            var openCodec: MediaCodec? = null
            var openSurface: android.view.Surface? = null
            var openMuxer: MediaMuxer? = null
            job.step("creating the output file")
            part.parentFile?.mkdirs()
            val outPfd = android.os.ParcelFileDescriptor.open(part, android.os.ParcelFileDescriptor.MODE_CREATE or
                android.os.ParcelFileDescriptor.MODE_TRUNCATE or android.os.ParcelFileDescriptor.MODE_READ_WRITE)
            val tStart = System.nanoTime()
            try {
                line("before the frames: ${ms(tStart - tCall)} ms (open, picture height, EI, colour, buffers, output file)")
                // (a thread that couldn't be started isn't alive: the waits in the finally pass it by)
                sound?.start()
                readers.forEach { it.start() }
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, ow, oh).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
                    setFloat(MediaFormat.KEY_FRAME_RATE, fps.toFloat())
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    // log picture in BT.2020 primaries. The transfer must be given: left out, the Qualcomm encoder tagged
                    // the file PQ (ST 2084) and Klipp took it for HDR (no EI, tone-mapped preview). S-Log3 has no tag of
                    // its own, so SDR video, as the clips Klipp edits as log. Limited range: the encoder writes limited
                    // codes from the surface whatever the range asked for (it tagged them full).
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                }
                job.step("starting the video encoder ($codecName)")
                val codec = MediaCodec.createByCodecName(codecName)
                openCodec = codec
                codec.configure(EncoderLevel.add(format, codec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val inputSurface = codec.createInputSurface()
                openSurface = inputSurface
                codec.start()
                job.step("starting the muxer")
                val muxer = MediaMuxer(outPfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                openMuxer = muxer
                if (rotation != 0) muxer.setOrientationHint(rotation)
                var track = -1
                var audioTrack = -1
                val info2 = MediaCodec.BufferInfo()
                var outFrames = 0
                var lastVideoUs = -1L
                fun drain(end: Boolean) {
                    // (at the end: the encoder's end of stream – waited for without a limit, the import hung for good when
                    // none came)
                    // Every frame given back is enough: the phone's HEVC encoder now and then gives no end of stream
                    // although all frames are out (seen on a 4K develop while another encoder was busy)
                    var quiet = 0
                    while (true) {
                        val i = codec.dequeueOutputBuffer(info2, if (end) 10_000 else 0)
                        if (i >= 0 || i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) quiet = 0
                        when {
                            i == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                if (!end) return
                                quiet++
                                if (outFrames >= encoded && quiet > 20) {
                                    line("end of stream: all $outFrames frames out, no end flag from the encoder")
                                    return
                                }
                                // the encoder stopped with frames still in it (with several 4K files decoding beside it):
                                // no develop – a clip shorter than its .mcraw would go in unnoticed; it is developed again
                                if (quiet >= 500) error("the encoder stopped after $outFrames of $encoded frames")
                            }
                            i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                track = muxer.addTrack(codec.outputFormat)
                                // the sound's format: it comes once the file's sound is decoded (a long DNG sequence's
                                // FLAC takes a while – F118: after 10 s the video went on without it, silently). Waited
                                // for until the sound thread ends (it completes it, with null when there is none), at most
                                // SOUND_WAIT_S
                                job.step("waiting for the sound's format", SOUND_WAIT_S * 1000 + RawJobs.stepMs)
                                audioTrack = sound?.format(SOUND_WAIT_S)?.let { f ->
                                    runCatching { muxer.addTrack(f) }.onFailure { line("sound: its track couldn't be added – $it") }.getOrNull()
                                } ?: -1
                                if (sound != null && audioTrack < 0 && !sound.done) line("sound: no format after $SOUND_WAIT_S s – the video without it")
                                muxer.start()
                            }
                            i >= 0 -> {
                                check(info2.flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME == 0) { "the encoder gave a partial frame" }
                                if (info2.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info2.size = 0
                                if (info2.size > 0 && track >= 0) {
                                    val ob = checkNotNull(codec.getOutputBuffer(i)) { "the encoder gave no buffer for a picture" }
                                    ob.position(info2.offset); ob.limit(info2.offset + info2.size)
                                    muxer.writeSampleData(track, ob, info2); outFrames++
                                    lastVideoUs = maxOf(lastVideoUs, info2.presentationTimeUs)
                                }
                                codec.releaseOutputBuffer(i, false)
                                if (info2.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                                    check(end) { "the encoder ended its stream early, after $outFrames frames" }
                                    return
                                }
                            }
                        }
                    }
                }

                var lastPts = Long.MIN_VALUE
                var stepped = 0
                val frameNs = (1e9 / fps).toLong().coerceAtLeast(1L)
                job.step("setting up the GPU")
                val gl = Gl(inputSurface, w, hh, ch, ow, oh)
                try {
                    gl.setup(cfa, c, camToOut, headroom(ei), draft, outIn.oetf)
                    for (k in 0 until n) {
                        var t = System.nanoTime()
                        // (each part of a frame a step of its own: a hang is named where it is – the readers' native read,
                        // the swap into the encoder's surface, the muxer's write)
                        job.step("frame $k of $n: waiting for its read")
                        val f = readyQ[k % READERS].poll(20, java.util.concurrent.TimeUnit.SECONDS) ?: error("reading the frames stopped at $k")
                        var t2 = System.nanoTime(); tWait += t2 - t; t = t2
                        if (f.meta == null) { failed++; free.put(f.buf); continue }
                        job.step("frame $k of $n: drawing it into the encoder's surface (eglSwapBuffers)")
                        gl.drawFrame(f.buf, f.meta, c)
                        free.put(f.buf)
                        t2 = System.nanoTime(); tDraw += t2 - t; t = t2
                        // the frame's time, always after the one before: the encoder drops a frame whose time doesn't
                        // move on (a file's clock stepping back or repeating)
                        var pts = frames.getLong(f.index) - t0ns
                        if (lastPts != Long.MIN_VALUE && pts <= lastPts) { pts = lastPts + frameNs; stepped++ }
                        lastPts = pts
                        gl.present(pts)
                        t2 = System.nanoTime(); tSwap += t2 - t; t = t2
                        encoded++
                        job.step("frame $k of $n: the encoder's output into the muxer")
                        drain(false)
                        tDrain += System.nanoTime() - t
                        if (k % 4 == 0) progress(k / n.toFloat())
                    }
                } finally {
                    uploadNs = gl.tUpload
                    job.call("EGL: release()") { gl.release() }?.let { line("EGL release: $it") }
                }
                // every frame read: the readers go before the encoder's end (one hanging there would leave them waiting)
                stopReaders()
                if (Thread.interrupted()) throw InterruptedException("interrupted while waiting for the frame readers")
                if (stepped > 0) line("frame times: $stepped did not move on – each put one frame after the one before")
                val tEnd = System.nanoTime()
                job.call("video encoder: signalEndOfInputStream()") { codec.signalEndOfInputStream() }?.let { throw it }
                job.step("video encoder: its last frames")
                drain(true)
                // Count only frames submitted to the encoder. Unreadable source frames are handled separately.
                check(outFrames == encoded) { "the encoder stopped after $outFrames of $encoded frames" }
                line("end of stream: ${ms(System.nanoTime() - tEnd)} ms")
                // (each a call of its own: one that hangs leaves the develop stuck there, nothing let go under it; a stop
                // that throws still has its release)
                openCodec = null
                letGo(job, listOf(Open("video encoder", codec::stop, codec::release))).forEach { (what, e) -> line("$what: $e") }
                val tJoin = System.nanoTime()
                // at most SOUND_WAIT_S: the sound not done by then is left out (said, see soundLoss) – the join had no
                // limit, and a stalled sound encoder held the develop for good (A15-F19). A sound given up on is told to
                // stop and ends by itself, on its own handle and encoder.
                job.step("waiting for the sound", SOUND_WAIT_S * 1000 + RawJobs.stepMs)
                val snd = sound?.await(SOUND_WAIT_S * 1000L)
                when {
                    sound == null -> Unit
                    !sound.inTime -> line("sound: not done after $SOUND_WAIT_S s – the video without it")
                    sound.failure != null -> line("sound: failed – ${sound.failure}")
                    else -> line("sound: encoded in ${sound.ms} ms beside the frames (waited ${ms(System.nanoTime() - tJoin)} ms at the end)")
                }
                if (snd != null) line("sound: ${snd.samples.size} AAC frames, starts at ${"%.3f".format(snd.offsetUs / 1e6)} s")
                job.step("writing the sound into the file")
                if (snd != null && audioTrack >= 0 && track >= 0) { for ((data, bi) in snd.samples) muxer.writeSampleData(audioTrack, ByteBuffer.wrap(data), bi); soundMuxed = snd.samples.isNotEmpty() }
                else if (snd != null) line("sound: encoded but not in the file (no track for it)")
                soundLost = sound?.let { soundLoss(muxed = soundMuxed, done = it.inTime, failure = it.failure, encoded = snd != null, tracked = audioTrack >= 0) }
                // the muxer's stop writes the file's index: an error there is no develop – after its release
                // (where the picture ends, said outright: Android's muxer takes the last frame's length from the one before, and a
                // folder with a single DNG became a video 0 s long – its clip was missing from the export without a word)
                if (track >= 0 && lastVideoUs >= 0) runCatching {
                    muxer.writeSampleData(track, ByteBuffer.allocateDirect(0), MediaCodec.BufferInfo().apply { set(0, 0, videoEndUs(lastVideoUs, fps), MediaCodec.BUFFER_FLAG_END_OF_STREAM) })
                }.onFailure { line("the video's end couldn't be written – $it") }
                val muxErr = if (track >= 0) job.call("muxer: stop()") { muxer.stop() } else null
                openMuxer = null
                letGo(job, listOf(Open("muxer", null, muxer::release))).forEach { (what, e) -> line("$what: $e") }
                muxErr?.let { throw it }
            } finally {
                // (told first: it winds down while the rest is let go; one that ended in time is not touched by it)
                sound?.stop()
                // what is still open after a failure on the way, let go on this thread – the same calls, each with its time
                // (one that hangs leaves the develop stuck, and what comes after it stays open: never closed under it)
                letGo(job, listOfNotNull(
                    openCodec?.let { c -> Open("video encoder", c::stop, c::release) },
                    openSurface?.let { s -> Open("encoder surface", null, s::release) },
                    openMuxer?.let { m -> Open("muxer", null, m::release) },
                )).forEach { (what, e) -> line("$what: $e") }
                openCodec = null; openSurface = null; openMuxer = null
                // (each on its own: an error in one never leaves out the next, nor takes the place of the develop's own)
                runCatching { stopReaders() }.onFailure { line("frame readers: $it") }
                // (the sound reads its own handle and encodes with its own codec – nothing here is closed under it. Waited
                // for like the readers: a develop that failed early returned while its sound still held both; one still
                // running after its grace counts as stuck)
                runCatching {
                    if (sound?.end(job) == false) line("sound: still running after its stop – left with its own handle and codec")
                }.onFailure { line("sound: $it") }
                job.call("output file: close()") { outPfd.close() }?.let { line("output file close: $it") }
            }
            val secs = (System.nanoTime() - tStart) / 1e9
            val per = encoded.coerceAtLeast(1) * 1e6
            line("per frame (ms): decode ${"%.1f".format(tDecode.get() / per)} (each, on $READERS threads) · wait ${"%.1f".format(tWait / per)} · " +
                "upload+draw ${"%.1f".format(tDraw / per)} (upload ${"%.1f".format(uploadNs / per)}) · swap ${"%.1f".format(tSwap / per)} · drain ${"%.1f".format(tDrain / per)}")
            line("total with the steps before: ${"%.1f".format((System.nanoTime() - tCall) / 1e9)} s")
            // frames that couldn't be read are left out (the frame before holds there – the clip's length stays): a few
            // are said; many, or all, are no develop (F115: any number went in as a good develop). Checked once the
            // encoder and the muxer are closed – the part file goes with the failure
            if (failed > 0 && (encoded == 0 || failed * 10 > n)) throw Unreadable("$failed of $n frames couldn't be read")
            // a develop given up on as stuck puts nothing in place, whatever came back since (its caller was told)
            if (!job.publish()) { runCatching { part.delete() }; return stuckResult(job.what) }
            job.step("putting the file in place")
            if (!part.renameTo(outFile)) error("could not write ${outFile.name}")
            progress(1f)
            line("encoded $encoded frames (failed $failed) in ${"%.1f".format(secs)} s → ${"%.1f".format(encoded / secs)} fps (${"%.2f".format(encoded / secs / fps)}× real time)")
            val summary = "Converted $encoded frames in ${"%.1f".format(secs)} s (${"%.1f".format(encoded / secs)} fps, ${"%.2f".format(encoded / secs / fps)}× real time)" +
                (if (failed > 0) " – $failed unreadable frame${if (failed == 1) "" else "s"} left out (the frame before holds)" else "") + "\n" +
                outFile.name + " – " + "${ow}×$oh 10-bit HEVC${soundText(soundMuxed, soundLost)}. In Klipp: input ${outIn.label}, developed at EI $ei."
            appendLog(ctx, summary, log)
            return Result(Uri.fromFile(outFile), summary, log.toString(), soundLost = soundLost)
        } catch (e: Throwable) {
            line("error: $e")
            appendLog(ctx, "Conversion failed: ${e.message}", log)
            runCatching { part.delete() }
            // (a container whose details don't parse is the file's too; an encoder or a write that failed is not)
            return Result(null, "Conversion failed: ${e.message}", log.toString(), unreadable = e is Unreadable || e is org.json.JSONException)
        } finally {
            job.call("RAW source: close() (native)") { source.close() }
        }
    }

    private fun ms(ns: Long) = ns / 1_000_000

    /**
     * Threads decoding the frames (each with its own handle). Two for the full develop of a .mcraw (its GPU side is the
     * limit, ~15 ms a frame); three for the quick one, which waited for the decode (16 ms a frame each), and for the
     * formats whose frames take longer to read ([RawLib.heavyFrames]: lossless JPEG tiles, a DNG file a frame).
     */
    private fun readerCount(draft: Boolean, heavy: Boolean) = if (draft || heavy) 3 else 2

    /**
     * Every develop adds its log to Android/data/<app>/files/mcraw_log.txt (newest last, kept under ~1 MB), so a series
     * of imports can be timed afterwards.
     */
    private fun appendLog(ctx: Context, summary: String, log: StringBuilder) = runCatching {
        val f = java.io.File(ctx.getExternalFilesDir(null), "mcraw_log.txt")
        if (f.length() > 1_000_000) f.writeText(f.readText().takeLast(500_000))
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())
        f.appendText("=== $stamp\n$summary\n$log\n")
    }

    /**
     * How long the video waits at its first frame for the sound's format (the sound thread ends sooner when there is none),
     * and for the sound once the picture is done.
     */
    internal const val SOUND_WAIT_S = 180L

    internal class Sound(val format: MediaFormat, val samples: List<Pair<ByteArray, MediaCodec.BufferInfo>>, val offsetUs: Long)

    /**
     * The develop's sound ([DevelopSound], not started): [src]'s sound as AAC, read through a handle of its own on [src]
     * ([RawLib.openSource]) – never the develop's own, which is closed when the develop ends whether the sound is done or
     * not (A15-F19). Null when the source has none ([rate], [channels]).
     */
    internal fun soundFor(lib: RawLib, ctx: Context, src: Uri, rate: Int, channels: Int, t0ns: Long): DevelopSound<MediaFormat, Sound>? {
        if (rate <= 0 || channels <= 0) return null
        return DevelopSound("mcraw-sound", { lib.openSource(ctx, src) }) { h, stop, onFormat ->
            runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
            encodeAudio(lib, h, rate, channels, t0ns, stop, onFormat)
        }
    }

    /**
     * The file's sound as AAC (256 kb/s), timed against the first frame ([t0ns], the frames' clock). Sound before the
     * first frame is left out; when the clocks don't match (more than 2 s apart) it starts with the picture. Null when
     * the file has none. [cancelled]: the develop gave up on it – the read (where it runs a codec) and the encoder stop.
     */
    private fun encodeAudio(lib: RawLib, h: Long, rate: Int, channels: Int, t0ns: Long, cancelled: () -> Boolean = { false }, onFormat: (MediaFormat) -> Unit = {}): Sound? {
        if (rate <= 0 || channels <= 0) return null
        val (pcm, startNs) = lib.audio(h, cancelled) ?: return null
        if (cancelled()) error("stopped")
        var offsetUs = (startNs - t0ns) / 1000
        if (kotlin.math.abs(offsetUs) > 2_000_000) offsetUs = 0
        var first = 0 // first sample frame to use
        if (offsetUs < 0) { first = (-offsetUs * rate / 1_000_000).toInt(); offsetUs = 0 }
        val frames = pcm.size / channels
        if (first >= frames) return null
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 256_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        val out = ArrayList<Pair<ByteArray, MediaCodec.BufferInfo>>()
        var outFormat: MediaFormat? = null
        var pos = first
        val bi = MediaCodec.BufferInfo()
        // (released whatever happens – a configure or start that throws too, and a stop() that throws, A15-F19)
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
            // (an encoder that stops answering, or the develop giving up on the sound, ends it with an error, A15-F19)
            CodecLoop.run(
                dequeueIn = { codec.dequeueInputBuffer(10_000) },
                input = { ii ->
                    val ib = codec.getInputBuffer(ii)!!.order(ByteOrder.LITTLE_ENDIAN)
                    val n = minOf(frames - pos, ib.capacity() / (2 * channels))
                    check(n > 0 || pos == frames) { "AAC input holds no sample frame" }
                    val pts = offsetUs + (pos - first).toLong() * 1_000_000 / rate
                    if (n <= 0) {
                        codec.queueInputBuffer(ii, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); true
                    } else {
                        ib.clear(); ib.asShortBuffer().put(pcm, pos * channels, n * channels)
                        codec.queueInputBuffer(ii, 0, n * channels * 2, pts, 0); pos += n; false
                    }
                },
                dequeueOut = { codec.dequeueOutputBuffer(bi, 10_000) },
                output = { oi ->
                    if (bi.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && bi.size > 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        val data = ByteArray(bi.size); ob.position(bi.offset); ob.get(data)
                        out += data to MediaCodec.BufferInfo().apply { set(0, bi.size, bi.presentationTimeUs, bi.flags) }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                },
                onFormat = { outFormat = codec.outputFormat; onFormat(codec.outputFormat) },
                cancelled = cancelled,
            )
        } finally { CodecLoop.close(codec) }
        return outFormat?.let { Sound(it, out, offsetUs) }
    }

    /** The encoder and size: HEVC Main10 with surface input, the file's size or the largest of the same shape. */
    internal fun pickSize(w: Int, h: Int, fps: Double): Triple<Int, Int, String>? {
        val infos = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } && !ci.isSoftwareOnly &&
                ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
        }
        for (ci in infos) {
            val vc = ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).videoCapabilities ?: continue
            for ((tw, th, exact) in sizeCandidates(w, h)) {
                if (!vc.isSizeSupported(tw, th)) continue
                if (exact || vc.areSizeAndRateSupported(tw, th, fps) || vc.isSizeSupported(tw, th)) return Triple(tw, th, ci.name)
            }
        }
        return null
    }

    /**
     * The sizes tried for a [w]×[h] develop, largest first: the exact size (even sides – rounded down to 16 lines a
     * half-size 3840×2160 develop was 1920×1072, and a project made from it 3840×2144), then on 16-pixel sides, then
     * 256 pixels narrower each time, down to [MIN_WIDTH]. (F116: it stopped below 1280 – a half-size develop of a 1920
     * source, 960 wide, or a narrower source got no size, so no develop.)
     */
    internal fun sizeCandidates(w: Int, h: Int): List<Triple<Int, Int, Boolean>> {
        if (w <= 0 || h <= 0) return emptyList()
        val out = ArrayList<Triple<Int, Int, Boolean>>()
        var tw = w
        while (tw >= minOf(MIN_WIDTH, w)) {
            out += Triple(tw / 2 * 2, ((tw.toLong() * h / w).toInt()) / 2 * 2, true)
            out += Triple(tw / 16 * 16, ((tw.toLong() * h / w) / 16 * 16).toInt(), false)
            tw -= 256
        }
        return out.filter { it.first > 0 && it.second > 0 }.distinct()
    }

    /** The narrowest develop tried (an encoder takes smaller sizes, but no one films RAW below it). */
    private const val MIN_WIDTH = 320

    // ---- colour ----

    private fun arr(o: JSONObject, key: String): FloatArray? = o.optJSONArray(key)?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }

    /**
     * 3×3 row-major: white-balanced camera RGB → the linear output gamut ([outToXyz], S-Gamut3.Cine by default; D65),
     * from the file's ForwardMatrix1, ColorMatrix1 and the first frame's as-shot neutral (see [cameraToOut]).
     */
    internal fun colorMatrix(c: JSONObject, ff: JSONObject, outToXyz: FloatArray = OpenDrt.M.SGAMUT3CINE_TO_XYZ): FloatArray =
        cameraToOut(arr(c, "forwardMatrix1"), arr(c, "colorMatrix1"), arr(ff, "asShotNeutral"), outToXyz)

    /**
     * 3×3 row-major: white-balanced camera RGB → the linear output gamut ([outToXyz]; D65). With a real forward matrix
     * [fm] (white-balanced camera → XYZ D50, DNG's ForwardMatrix1): it, then Bradford D50 → D65. Without one – or with
     * the sRGB placeholder some phones write ([isPlaceholderForwardMatrix]) – the colour matrix [cm] (XYZ → camera, DNG's
     * ColorMatrix1) inverted, the [neutral] (as-shot, camera RGB) as the white, Bradford from that white to D65. The rows
     * are then scaled so the camera's neutral stays neutral in a gamut with another white (ACES AP1).
     */
    internal fun cameraToOut(fm: FloatArray?, cm: FloatArray?, neutral: FloatArray?, outToXyz: FloatArray): FloatArray {
        val m = cameraToOut0(fm, cm, neutral, outToXyz)
        val sums = FloatArray(3) { r -> m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2] }
        if (sums.any { it <= 1e-6f }) return m
        return FloatArray(9) { i -> m[i] * sums[1] / sums[i / 3] }
    }

    private fun cameraToOut0(fm: FloatArray?, cm: FloatArray?, neutral: FloatArray?, outToXyz: FloatArray): FloatArray {
        val xyzToOut = inv(outToXyz)
        if (fm != null && fm.size == 9 && fm.any { it != 0f } && !isPlaceholderForwardMatrix(fm)) return mul(xyzToOut, mul(BRADFORD_D50_D65, fm))
        // no (real) forward matrix: XYZ = inverse(ColorMatrix1) · neutral for the white, adapted to D65 and scaled so
        // the neutral maps to Y = 1
        val camToXyz = cm?.takeIf { it.size == 9 && kotlin.math.abs(det(it)) > 1e-9f }?.let { inv(it) } ?: return mul(xyzToOut, OpenDrt.M.REC2020_TO_XYZ)
        val n = neutral?.takeIf { it.size >= 3 && it.all { v -> v > 0f } } ?: floatArrayOf(1f, 1f, 1f)
        val m = mul(camToXyz, floatArrayOf(n[0], 0f, 0f, 0f, n[1], 0f, 0f, 0f, n[2]))
        val white = FloatArray(3) { r -> m[r * 3] + m[r * 3 + 1] + m[r * 3 + 2] }
        val adapted = if (white.all { it > 1e-6f }) mul(bradford(white, D65), m) else m
        val y = adapted[3] + adapted[4] + adapted[5]
        if (y <= 1e-6f) return mul(xyzToOut, OpenDrt.M.REC2020_TO_XYZ)
        return mul(xyzToOut, FloatArray(9) { adapted[it] / y })
    }

    /**
     * The forward matrix is only sRGB → XYZ D50 (Bradford), what some phones write instead of a calibration (the
     * OnePlus 12 does): it says the white-balanced camera already is sRGB – no colour correction at all, wrong colours –
     * while their colour matrices are calibrated. Such a forward matrix is ignored and the colour matrix used, as DNG
     * does without one. Compared with its rows scaled so (1, 1, 1) maps to D50, as DNG normalizes forward matrices.
     */
    internal fun isPlaceholderForwardMatrix(fm: FloatArray): Boolean {
        if (fm.size != 9) return false
        for (r in 0 until 3) {
            val s = fm[r * 3] + fm[r * 3 + 1] + fm[r * 3 + 2]
            if (kotlin.math.abs(s) < 1e-6f) return false
            for (k in 0 until 3) if (kotlin.math.abs(fm[r * 3 + k] * D50[r] / s - SRGB_TO_XYZ_D50[r * 3 + k]) >= 0.03f) return false
        }
        return true
    }

    /** sRGB → XYZ D50 (Bradford-adapted), the placeholder forward matrix. */
    private val SRGB_TO_XYZ_D50 = floatArrayOf(
        0.4360747f, 0.3850649f, 0.1430804f,
        0.2225045f, 0.7168786f, 0.0606169f,
        0.0139322f, 0.0971045f, 0.7141733f)
    private val D50 = floatArrayOf(0.9642f, 1f, 0.8249f)
    private val D65 = floatArrayOf(0.95047f, 1f, 1.08883f)
    private val BRADFORD_D50_D65 = floatArrayOf(
        0.9555766f, -0.0230393f, 0.0631636f,
        -0.0282895f, 1.0099416f, 0.0210077f,
        0.0122982f, -0.0204830f, 1.3299098f)
    private val BRADFORD = floatArrayOf(
        0.8951f, 0.2664f, -0.1614f,
        -0.7502f, 1.7135f, 0.0367f,
        0.0389f, -0.0685f, 1.0296f)

    /** Bradford chromatic adaptation (XYZ → XYZ) from the white [src] to the white [dst] (XYZ). */
    private fun bradford(src: FloatArray, dst: FloatArray): FloatArray {
        fun lms(v: FloatArray) = FloatArray(3) { r -> BRADFORD[r * 3] * v[0] + BRADFORD[r * 3 + 1] * v[1] + BRADFORD[r * 3 + 2] * v[2] }
        val s = lms(src); val d = lms(dst)
        val scale = floatArrayOf(d[0] / s[0], 0f, 0f, 0f, d[1] / s[1], 0f, 0f, 0f, d[2] / s[2])
        return mul(inv(BRADFORD), mul(scale, BRADFORD))
    }

    private fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> val r = i / 3; val k = i % 3; a[r * 3] * b[k] + a[r * 3 + 1] * b[3 + k] + a[r * 3 + 2] * b[6 + k] }

    private fun det(m: FloatArray) = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])

    private fun inv(m: FloatArray): FloatArray {
        val a = m[0]; val b = m[1]; val c = m[2]; val d = m[3]; val e = m[4]; val f = m[5]; val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return floatArrayOf((e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det)
    }

    // ---- GPU ----
    /** [h] the frame's rows (texture), [ch] the rows with picture (from the top), [ow] × [oh] the output (10-bit, the encoder's surface). */
    internal class Gl(surface: android.view.Surface, val w: Int, val h: Int, val ch: Int, val ow: Int, val oh: Int) {
        val display: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private var context: EGLContext? = null
        private var eglSurface: EGLSurface? = null
        var program = 0
        // three raw and shading textures in turn, so a frame's upload doesn't wait for the GPU to finish drawing the one
        // before from the same texture
        val rawTexs = IntArray(3)
        val shadeTexs = IntArray(3)
        val shadeWs = IntArray(3); val shadeHs = IntArray(3)
        var slot = 0
        /** Time spent in the raw upload (glTexSubImage2D, a CPU copy), for the log. */
        var tUpload = 0L
        var curveTex = 0
        // the CFA: colour (0 R, 1 G, 2 B) and shading-map channel (0 R, 1 G even, 2 G odd, 3 B) at each 2×2 position
        val colorAt = IntArray(4); val shadeAt = IntArray(4)

        init {
            // (a set-up that fails half-way lets go what it has: the develop has no Gl to release then)
            try { open(surface) } catch (e: Throwable) { runCatching { release() }; throw e }
        }

        private fun open(surface: android.view.Surface) {
            val v = IntArray(2); EGL14.eglInitialize(display, v, 0, v, 1)
            val attrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 10, EGL14.EGL_GREEN_SIZE, 10, EGL14.EGL_BLUE_SIZE, 10, EGL14.EGL_ALPHA_SIZE, 2,
                EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
            val cfgs = arrayOfNulls<EGLConfig>(1); val num = IntArray(1)
            check(EGL14.eglChooseConfig(display, attrs, 0, cfgs, 0, 1, num, 0) && num[0] > 0) { "no 10-bit EGL config" }
            context = EGL14.eglCreateContext(display, cfgs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            eglSurface = EGL14.eglCreateWindowSurface(display, cfgs[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, eglSurface, eglSurface, context)) { "eglMakeCurrent failed" }
        }

        /** [tf]: the output curve ([OpenDrt.Input.oetf]); S-Log3 (8) is computed in the shader, any other from a table. */
        fun setup(cfa: String, c: JSONObject, camToOut: FloatArray, headroom: Float, draft: Boolean, tf: Int = 8) {
            val pattern = when (cfa.lowercase()) { "bggr" -> "BGGR"; "grbg" -> "GRBG"; "gbrg" -> "GBRG"; else -> "RGGB" }
            var greens = 0
            for (p in 0 until 4) when (pattern[p]) {
                'R' -> { colorAt[p] = 0; shadeAt[p] = 0 }
                'B' -> { colorAt[p] = 2; shadeAt[p] = 3 }
                else -> { colorAt[p] = 1; shadeAt[p] = 1 + greens; greens++ }
            }
            program = link(VS, FS)
            GLES30.glUseProgram(program)
            GLES30.glGenTextures(3, rawTexs, 0); GLES30.glGenTextures(3, shadeTexs, 0)
            // only the picture's rows are uploaded (the padding below it is never read: the shader clamps to [size])
            for (t in rawTexs) {
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, t)
                GLES30.glTexStorage2D(GLES30.GL_TEXTURE_2D, 1, GLES30.GL_R16UI, w, ch)
                nearest()
            }
            GLES30.glUniform1i(loc("raw"), 0)
            GLES30.glUniform1i(loc("shade"), 1)
            GLES30.glUniform4i(loc("colorAt"), colorAt[0], colorAt[1], colorAt[2], colorAt[3])
            GLES30.glUniform4i(loc("shadeAt"), shadeAt[0], shadeAt[1], shadeAt[2], shadeAt[3])
            GLES30.glUniform2i(loc("size"), w, ch)
            GLES30.glUniform2i(loc("full"), w, h)
            GLES30.glUniform2f(loc("scale"), w / ow.toFloat(), ch / oh.toFloat())
            GLES30.glUniform1i(loc("draft"), if (draft) 1 else 0)
            GLES30.glUniformMatrix3fv(loc("camToOut"), 1, true, camToOut, 0)
            GLES30.glUniform1f(loc("expo"), 0.18f * Math.pow(2.0, headroom.toDouble()).toFloat())
            // the output curve as a table over log2(x + 2^-14) from -14 to +8 (x up to ~256 × linear), read with texelFetch
            GLES30.glUniform1i(loc("useCurve"), if (tf == 8) 0 else 1)
            GLES30.glUniform1i(loc("curve"), 2)
            if (tf != 8) {
                val t2 = IntArray(1); GLES30.glGenTextures(1, t2, 0); curveTex = t2[0]
                val data = ByteBuffer.allocateDirect(CURVE_N * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until CURVE_N) {
                    val x = Math.pow(2.0, -14.0 + 22.0 * i / (CURVE_N - 1)) - Math.pow(2.0, -14.0)
                    data.put(OpenDrt.encode(x.toFloat(), tf).coerceIn(0f, 1f))
                }
                data.position(0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, curveTex)
                GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_R32F, CURVE_N, 1, 0, GLES30.GL_RED, GLES30.GL_FLOAT, data)
                nearest()
                GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            }
            GLES30.glViewport(0, 0, ow, oh)
        }

        private fun nearest() {
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }

        private fun loc(n: String) = GLES30.glGetUniformLocation(program, n)

        fun drawFrame(buf: ByteBuffer, meta: JSONObject, c: JSONObject) {
            slot = (slot + 1) % 3
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, rawTexs[slot])
            buf.position(0)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 2)
            val tu = System.nanoTime()
            GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, w, ch, GLES30.GL_RED_INTEGER, GLES30.GL_UNSIGNED_SHORT, buf)
            tUpload += System.nanoTime() - tu

            // levels: the frame's own black and white when it has them
            val black = meta.optJSONArray("dynamicBlackLevel") ?: c.optJSONArray("blackLevel") ?: JSONArray(listOf(0, 0, 0, 0))
            val bl = FloatArray(4) { black.optDouble(it.coerceAtMost(black.length() - 1), 0.0).toFloat() }
            val white = meta.optDouble("dynamicWhiteLevel", c.optDouble("whiteLevel", 1023.0)).toFloat()
            // black levels are given in the CFA's own order (as in the DNG): position p
            GLES30.glUniform4f(loc("black"), bl[0], bl[1], bl[2], bl[3])
            GLES30.glUniform1f(loc("white"), white)
            // white balance per colour from the as-shot neutral (green = 1)
            val ns = meta.optJSONArray("asShotNeutral")
            val neutral = FloatArray(3) { ns?.optDouble(it)?.toFloat() ?: Float.NaN }
            if (neutral.any { !it.isFinite() || it <= 0f }) neutral.fill(1f)
            val gains = FloatArray(3) { neutral[1] / neutral[it].coerceAtLeast(1e-4f) }
            GLES30.glUniform3f(loc("wb"), gains[0], gains[1], gains[2])
            GLES30.glUniform1f(loc("clipAt"), gains.min())

            // lens shading map: four channels R, G even, G odd, B on a coarse grid
            val lsm = meta.optJSONArray("lensShadingMap")
            val count = lsm?.optJSONArray(0)?.length() ?: 0
            if (lsm != null && lsm.length() == 4 && count > 0 && lsm.optJSONArray(1)?.length() == count &&
                lsm.optJSONArray(2)?.length() == count && lsm.optJSONArray(3)?.length() == count) {
                val gw = meta.optInt("lensShadingMapWidth", 0)
                val gh = meta.optInt("lensShadingMapHeight", 0)
                val (sw, sh) = if (gw > 0 && gh > 0 && gw.toLong() * gh == count.toLong()) gw to gh else gridOf(count, w / h.toFloat())
                val data = ByteBuffer.allocateDirect(sw * sh * 4 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
                for (i in 0 until sw * sh) for (ch in 0 until 4) data.put(lsm.getJSONArray(ch).optDouble(i, 1.0).toFloat())
                data.position(0)
                GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, shadeTexs[slot])
                if (sw != shadeWs[slot] || sh != shadeHs[slot]) {
                    GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, sw, sh, 0, GLES30.GL_RGBA, GLES30.GL_FLOAT, null)
                    nearest(); shadeWs[slot] = sw; shadeHs[slot] = sh
                }
                GLES30.glTexSubImage2D(GLES30.GL_TEXTURE_2D, 0, 0, 0, sw, sh, GLES30.GL_RGBA, GLES30.GL_FLOAT, data)
                GLES30.glUniform1i(loc("useShade"), 1)
                GLES30.glUniform2i(loc("grid"), sw, sh)
                // a map over another area than the stored frame (Rawr's .rraw, #22): where the frame lies in it, its size
                val so = meta.optJSONArray("lensShadingMapOrigin"); val ss = meta.optJSONArray("lensShadingMapSpan")
                GLES30.glUniform2f(loc("shadeOrigin"), so?.optDouble(0, 0.0)?.toFloat() ?: 0f, so?.optDouble(1, 0.0)?.toFloat() ?: 0f)
                GLES30.glUniform2f(loc("shadeSpan"), ss?.optDouble(0, 0.0)?.toFloat() ?: 0f, ss?.optDouble(1, 0.0)?.toFloat() ?: 0f)
            } else GLES30.glUniform1i(loc("useShade"), 0)

            GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        }

        /** Grid size of [count] points whose shape is closest to the picture's. */
        private fun gridOf(count: Int, aspect: Float): Pair<Int, Int> {
            var best = count to 1
            var err = Float.MAX_VALUE
            for (gh in 1..count) if (count % gh == 0) {
                val gw = count / gh
                val e = kotlin.math.abs(gw / gh.toFloat() - aspect)
                if (e < err) { err = e; best = gw to gh }
            }
            return best
        }

        fun present(ptsNs: Long) {
            EGLExt.eglPresentationTimeANDROID(display, eglSurface, ptsNs)
            EGL14.eglSwapBuffers(display, eglSurface)
        }

        fun release() {
            EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            eglSurface?.let { EGL14.eglDestroySurface(display, it) }
            context?.let { EGL14.eglDestroyContext(display, it) }
            EGL14.eglTerminate(display)
        }

        private fun link(vs: String, fs: String): Int {
            fun shader(type: Int, src: String): Int {
                val s = GLES30.glCreateShader(type)
                GLES30.glShaderSource(s, src); GLES30.glCompileShader(s)
                val ok = IntArray(1); GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
                check(ok[0] != 0) { "shader: " + GLES30.glGetShaderInfoLog(s) }
                return s
            }
            val p = GLES30.glCreateProgram()
            GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, vs))
            GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, fs))
            GLES30.glLinkProgram(p)
            val ok = IntArray(1); GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
            check(ok[0] != 0) { "link: " + GLES30.glGetProgramInfoLog(p) }
            return p
        }
    }

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    // one triangle over the whole frame; y flipped so the first row of the RAW is the top of the picture
    private const val VS = """#version 300 es
out vec2 pos;
void main() {
    vec2 v = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
    pos = vec2(v.x, 1.0 - v.y);
    gl_Position = vec4(v * 2.0 - 1.0, 0.0, 1.0);
}"""

    private const val CURVE_N = 4096

    private const val FS = """#version 300 es
precision highp float;
precision highp int;
precision highp usampler2D;
uniform usampler2D raw;
uniform highp sampler2D shade;
uniform ivec4 colorAt;
uniform ivec4 shadeAt;
uniform ivec2 size;   // the picture (rows from the top)
uniform ivec2 full;   // the whole frame: the lens shading map covers it
uniform vec2 shadeOrigin;   // the stored frame's place in the area the map covers (a .rraw's crop; 0: the frame's own)
uniform vec2 shadeSpan;     // and that area's size (0: the whole frame)
uniform ivec2 grid;
uniform int useShade;
uniform int draft;
uniform vec2 scale;
uniform vec4 black;
uniform float white;
uniform vec3 wb;
uniform float clipAt;
uniform mat3 camToOut;
uniform float expo;
uniform highp sampler2D curve;
uniform int useCurve;
in vec2 pos;
out vec4 color;

int at(ivec4 v, int i) { return i == 0 ? v.x : i == 1 ? v.y : i == 2 ? v.z : v.w; }
float atf(vec4 v, int i) { return i == 0 ? v.x : i == 1 ? v.y : i == 2 ? v.z : v.w; }

// the lens shading gains of the four map channels at pixel p (bilinear on the grid); 1 without a map
vec4 shading4(ivec2 p) {
    if (useShade == 0) return vec4(1.0);
    vec2 sp = shadeSpan.x > 0.0 ? shadeSpan : vec2(full);
    vec2 g = (vec2(p) + shadeOrigin + 0.5) / sp * vec2(grid - 1);
    ivec2 g0 = clamp(ivec2(floor(g)), ivec2(0), grid - 1);
    ivec2 g1 = min(g0 + 1, grid - 1);
    vec2 f = g - vec2(g0);
    vec4 a = texelFetch(shade, g0, 0), b = texelFetch(shade, ivec2(g1.x, g0.y), 0);
    vec4 c = texelFetch(shade, ivec2(g0.x, g1.y), 0), d = texelFetch(shade, g1, 0);
    return mix(mix(a, b, f.x), mix(c, d, f.x), f.y);
}

int colorOf(ivec2 p) { return at(colorAt, (p.y & 1) * 2 + (p.x & 1)); }

// white-balanced, shading-corrected value at p (0..1 = black..clip before the white balance); the shading map is
// smooth, so the centre's gains [sh] serve the 5×5 around it
float value(ivec2 p, vec4 sh) {
    p = clamp(p, ivec2(0), size - 1);
    int k = (p.y & 1) * 2 + (p.x & 1);
    int col = at(colorAt, k);
    float bl = atf(black, k);
    float v = (float(texelFetch(raw, p, 0).r) - bl) / (white - bl);
    v = clamp(v, 0.0, 1.0) * atf(sh, at(shadeAt, k));
    return v * (col == 0 ? wb.r : col == 1 ? wb.g : wb.b);
}

float slog3(float x) {
    return x >= 0.01125 ? (420.0 + log((x + 0.01) / 0.19) / log(10.0) * 261.5) / 1023.0
                        : (x * (171.2102946929 - 95.0) / 0.01125 + 95.0) / 1023.0;
}

// any other output curve: the table (see Gl.setup), linear between its entries
float fromTable(float x) {
    float t = clamp((log2(x + 0.00006103515625) + 14.0) / 22.0, 0.0, 1.0) * 4095.0;
    int i = int(floor(t));
    float a = texelFetch(curve, ivec2(i, 0), 0).r;
    float b = texelFetch(curve, ivec2(min(i + 1, 4095), 0), 0).r;
    return mix(a, b, t - float(i));
}

vec3 encodeOut(vec3 lin) {
    if (useCurve == 1) return vec3(fromTable(lin.r), fromTable(lin.g), fromTable(lin.b));
    return vec3(slog3(lin.r), slog3(lin.g), slog3(lin.b));
}

void main() {
    ivec2 p = ivec2(pos * vec2(size));
    if (scale != vec2(1.0)) p = ivec2((floor(pos * vec2(size) / scale) + 0.5) * scale);
    p = clamp(p, ivec2(0), size - 1);
    vec4 sh = shading4(p);
    vec3 rgb;
    if (draft == 1) {
        // draft (half size): each 2×2 CFA block is one pixel, no demosaic
        ivec2 q = (p / 2) * 2;
        vec3 s3 = vec3(0.0);
        vec3 n3 = vec3(0.0);
        for (int k = 0; k < 4; k++) {
            ivec2 o = q + ivec2(k & 1, k >> 1);
            int oc = colorOf(o);
            float v = value(o, sh);
            if (oc == 0) { s3.r += v; n3.r += 1.0; } else if (oc == 1) { s3.g += v; n3.g += 1.0; } else { s3.b += v; n3.b += 1.0; }
        }
        rgb = s3 / max(n3, vec3(1.0));
    } else {
        // Malvar–He–Cutler demosaic (gradient-corrected bilinear, 5×5)
        float c  = value(p, sh);
        float h1 = value(p + ivec2(-1, 0), sh) + value(p + ivec2(1, 0), sh);
        float v1 = value(p + ivec2(0, -1), sh) + value(p + ivec2(0, 1), sh);
        float h2 = value(p + ivec2(-2, 0), sh) + value(p + ivec2(2, 0), sh);
        float v2 = value(p + ivec2(0, -2), sh) + value(p + ivec2(0, 2), sh);
        float dg = value(p + ivec2(-1, -1), sh) + value(p + ivec2(1, -1), sh) + value(p + ivec2(-1, 1), sh) + value(p + ivec2(1, 1), sh);
        int cc = colorOf(p);
        if (cc == 1) {
            // green site: the colour beside it and the colour above/below it
            float sideC = (5.0 * c + 4.0 * h1 - h2 + 0.5 * v2 - dg) / 8.0;
            float vertC = (5.0 * c + 4.0 * v1 - v2 + 0.5 * h2 - dg) / 8.0;
            int side = colorOf(p + ivec2(1, 0));
            rgb = side == 0 ? vec3(sideC, c, vertC) : vec3(vertC, c, sideC);
        } else {
            float g = (4.0 * c + 2.0 * (h1 + v1) - (h2 + v2)) / 8.0;
            float other = (6.0 * c + 2.0 * dg - 1.5 * (h2 + v2)) / 8.0;
            rgb = cc == 0 ? vec3(c, g, other) : vec3(other, g, c);
        }
    }
    rgb = max(rgb, vec3(0.0));
    // clipped highlights stay neutral: no channel above the clip of the least-gained colour (with the lens shading
    // gain at this point, which lifts the clip towards the corners)
    rgb = min(rgb, vec3(clipAt * atf(sh, 1)));
    vec3 lin = max(camToOut * rgb, vec3(0.0)) * expo;
    color = vec4(encodeOut(lin), 1.0);
}"""
}

/** Where a developed video ends (µs): one frame after its last one ([lastUs]), whatever rate it has. */
internal fun videoEndUs(lastUs: Long, fps: Double): Long = lastUs + Math.round(1_000_000.0 / (fps.takeIf { it.isFinite() && it >= 1.0 } ?: 25.0))
