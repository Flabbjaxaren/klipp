package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ColorSpace
import android.net.Uri
import android.opengl.GLES20
import android.os.Handler
import android.os.Looper
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.KlippPrecision
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.Transformer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A still for the color page's preview taken through the video chain playback uses – the file's own YUV matrix without
 * clamping ([androidx.media3.effect.KlippYuv]), floating-point textures, a proxy's headroom brought back – instead of
 * MediaMetadataRetriever's 8-bit picture, which cuts a camera's super-whites and sub-blacks. The grade preview then
 * shows what the nodes do to them while a control is dragged, as playback and the export do.
 *
 * The result is an RGBA_F16 bitmap in extended sRGB: the chain's code values as they are, below 0 and above 1 included.
 * Only for SDR files on a phone whose chain carries such values (floating point on, YUV sampling passed its check);
 * otherwise null and the caller takes MediaMetadataRetriever's still.
 *
 * Freeze frames ([FrameHolds]) take the frame itself ([grabFrame]: the 16-bit values, never a bitmap of them) on every
 * phone and for HDR clips too (tone-mapped as the preview and an SDR export tone-map them): whatever the chain carries
 * on the phone, the freeze frame then carries the same.
 */
@OptIn(UnstableApi::class)
object VideoStill {
    /**
     * The code values the read covers (16 bits over this range) – the freeze frames' range ([HoldImage.LO]): every value
     * a file's YUV gives outside 0..1 (a saturated red's R ≈ 1.8, its G and B below −0.2; Y and Cb at their tops 2.17).
     */
    private const val LO = HoldImage.LO
    private const val HI = HoldImage.HI
    private const val WAIT_MS = 5000L

    private val main by lazy { Handler(Looper.getMainLooper()) }

    /** Can this file's still come through the video chain (and carry values beyond black and white)? Not on the main thread. */
    fun usable(context: Context, uri: Uri): Boolean =
        android.os.Build.VERSION.SDK_INT >= 29 && KlippPrecision.highPrecision && KlippPrecision.sdrYuv && Perf.isHdr(context, uri) == false

    /**
     * The frame at [sec] of [uri], fitted within [box]×[box] pixels (never enlarged). Blocks the calling thread (never the
     * main thread) until it is read; null if the chain failed or took too long. Throws [StopGate.Unstopped] as [grabFrame] does.
     */
    fun grab(context: Context, uri: Uri, sec: Double, box: Int, waitMs: Long = WAIT_MS): Bitmap? =
        grabFrame(context, uri, sec, box, waitMs)?.let { toBitmap(it.hi, it.lo, it.width, it.height) }

    /**
     * A frame as the read gives it: each value's 16 bits over [LO]..[HI] as two byte planes (high and low byte, RGBA,
     * OpenGL's rows bottom up). [sample] gives the values top row first.
     */
    class Frame(val width: Int, val height: Int, val hi: ByteBuffer, val lo: ByteBuffer,
                /** The frame's time in the file (µs): the read's start plus the time Media3 gave it in the clipped read; −1 not known. */
                val ptsUs: Long = -1L) {
        /** Channel [c]'s 16-bit sample at [x], [y] (top row first) – [HoldImage]'s sample for the same value. */
        fun sample(x: Int, y: Int, c: Int): Int {
            val i = ((height - 1 - y) * width + x) * 4 + c
            return ((hi.get(i).toInt() and 255) shl 8) or (lo.get(i).toInt() and 255)
        }
    }

    /** Every read's job, stopped before a next read starts one ([StopGate]). */
    private val gate = StopGate()

    /** Is a read's job unconfirmed stopped now (reads wait, then are refused)? */
    fun stopUnconfirmed(): Boolean = gate.closed()

    /** What holds the reads back, for the bridge and the log (empty: nothing). */
    fun gateState(): String = gate.describe()

    /** [l] runs when reads may go on again after a stop that came late was confirmed (not on the main thread's terms: any thread). */
    fun onReopened(l: () -> Unit) = gate.onReopened(l)

    /**
     * [grab] without the bitmap: the frame's 16-bit values ([Frame]). [hdrMode]: how an HDR file is brought to SDR
     * (Composition.HDR_MODE_*, as the preview and an SDR export do it); KEEP_HDR for SDR files.
     *
     * Throws [StopGate.Unstopped] – no frame, and the caller tries nothing else (review of 522) – when an earlier read's job is not
     * confirmed stopped within [GATE_WAIT_MS] (this read then starts no job), or when this read's own job could not be
     * confirmed stopped ([CLEANUP_WAIT_MS], or its cancel failed): a frame read beside a job that may still run is not
     * handed out.
     */
    fun grabFrame(context: Context, uri: Uri, sec: Double, box: Int, waitMs: Long = WAIT_MS,
                  hdrMode: Int = androidx.media3.transformer.Composition.HDR_MODE_KEEP_HDR,
                  /** The HLG export's picture: the frame as HLG code values – an HDR file's signal as it is (hdrMode on the GPU), an SDR one through BT.2408 (KlippHlgPass). */
                  hlg: Boolean = false,
                  /**
                   * Where the read starts (µs in the file; null: 1 ms before [sec], as playback's items). A freeze frame
                   * starts it just after the frame before the one it wants ([FrameHolds.targetOf]), so the first frame
                   * read is that one; its time is then checked ([Frame.ptsUs]).
                   */
                  startUs: Long? = null, videoExpansion: Boolean = false): Frame? {
        check(Looper.myLooper() != Looper.getMainLooper())
        val app = context.applicationContext
        // (one per round at the gate: a round whose start found a stop unconfirmed started nothing – the next gets its own)
        val latchRef = java.util.concurrent.atomic.AtomicReference(CountDownLatch(1))
        // the read's result is taken under [lock] and the read closed with it: a frame the chain hands over after the wait
        // (a late callback of a read that took too long) is never this read's result – nor a later one's
        val lock = Any()
        var open = true
        var result: Frame? = null
        var transformer: Transformer? = null
        // (a file of its own: a freeze frame and the colour page's still may be read at the same time)
        val out = File.createTempFile("still", ".mp4", File(app.cacheDir, "videostill").apply { mkdirs() })
        val (from, endUs) = window(sec, startUs)
        val attempt = Attempt(nextAttempt.incrementAndGet(), uri.lastPathSegment ?: "", from, waitMs, android.os.SystemClock.elapsedRealtime(), Thread.currentThread().id)
        noteAttempt(attempt)
        val capture = Capture(box, from, attempt) { b ->
            synchronized(lock) { if (open) { result = b; latchRef.get().countDown() } else attempt.late.incrementAndGet() }
        }
        // set on the main thread before the round's latch is counted down: this round's start found a stop unconfirmed
        var blocked = false
        val start = Runnable {
            // (the wait already ended – the main thread was busy that long: no job is started for a read that gave up)
            if (!synchronized(lock) { open }) return@Runnable
            val latch = latchRef.get()
            runCatching {
                val item = EditedMediaItem.Builder(
                    MediaItem.Builder().setUri(uri).setClippingConfiguration(
                        MediaItem.ClippingConfiguration.Builder().setStartPositionUs(from).setEndPositionUs(endUs).build(),
                    ).build(),
                ).setRemoveAudio(true)
                    // the proxy's headroom back first (as playback), the read, then a small picture for the encoder
                    // (whose output is thrown away)
                    .setEffects(androidx.media3.transformer.Effects(emptyList(), listOfNotNull(
                        Headroom.decodeFor(uri),
                        if (videoExpansion) androidx.media3.effect.KlippHlgPass(SdrHlg.Video) else if (hlg) androidx.media3.effect.KlippHlgPass(GradeNodeEffect(GradeNode(Int.MIN_VALUE + 1, sdrToHlg = true).params())) else null,
                        capture, androidx.media3.effect.Presentation.createForHeight(144),
                    )))
                    .build()
                val t = Transformer.Builder(app)
                    .setAssetLoaderFactory(Perf.assetLoaderFactory(app))
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setVideoFrameProcessorFactory(VideoPipeline.processorFactory(false))
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) { latch.countDown() }
                        override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                            se.gendut.klipp.CrashReport.note("video still: ${exportException.errorCodeName}")
                            latch.countDown()
                        }
                    })
                    .build()
                // the start decided under the gate's lock, together with the start itself (review of 523): a stop that came
                // after this read was let through and before here is seen – nothing is started beside it
                val began = gate.startIfClear(attempt.id) {
                    transformer = t
                    t.start(Composition.Builder(EditedMediaItemSequence.Builder(setOf(androidx.media3.common.C.TRACK_TYPE_VIDEO)).addItem(item).build())
                        .setHdrMode(hdrMode).build(), out.absolutePath)
                    attempt.startedMs = android.os.SystemClock.elapsedRealtime()
                }
                if (!began) {
                    attempt.startBlocked++
                    attempt.blockedBy = gate.describe()
                    blocked = true
                    latch.countDown()
                }
            }.onFailure { se.gendut.klipp.CrashReport.note("video still: ${it.message}"); latch.countDown() }
        }
        // no job of this read's while an earlier one's is being stopped or could not be confirmed stopped – checked when the
        // read is let through and again, atomically, when its job starts (a stop between the two sends it back to the gate)
        var done = false
        try {
            gate.admit(attempt.id, GATE_WAIT_MS) {
                if (attempt.enteredMs < 0) attempt.enteredMs = android.os.SystemClock.elapsedRealtime()
                attempt.startRounds++
                blocked = false
                val latch = CountDownLatch(1).also { latchRef.set(it) }
                val holdMs = holdStartForTest.takeIf { it > 0 && attempt.startRounds == 1 && holdStartReads.getAndUpdate { n -> if (n > 0) n - 1 else 0 } > 0 }
                holdMs?.let { attempt.startHeldMs = it; main.postDelayed(start, it) } ?: main.post(start)
                done = latch.await(waitMs, TimeUnit.MILLISECONDS)
                !(done && blocked)
            }
        } catch (e: StopGate.Unstopped) {
            attempt.refused = e.message
            synchronized(lock) { open = false }
            out.delete()
            se.gendut.klipp.CrashReport.note("video still: ${e.message}")
            throw e
        }
        val got = synchronized(lock) { open = false; result }
        attempt.endedMs = android.os.SystemClock.elapsedRealtime()
        attempt.timedOut = !done
        attempt.ptsUs = got?.ptsUs ?: -1L
        // read (or failed, or too slow): the rest of the clip is not needed. The job is stopped and its file deleted before
        // this returns – Transformer.cancel() returns once the job is released – so a next read (a freeze frame's second
        // try) never runs beside it. (Before, both were only posted: the second try could start while the first ran on.)
        // Confirmed only when cancel returned, the job reports none running and the file is gone (review of 522: a
        // failed cancel, or a stop that doesn't come, is no stop) – until then every new read is held back ([gate]).
        gate.stopping(attempt.id)
        val cleaned = CountDownLatch(1)
        val stop = Runnable {
            var why: String? = null
            try {
                transformer?.let { tr -> attempt.progressState = runCatching { tr.getProgress(androidx.media3.transformer.ProgressHolder()) }.getOrDefault(-1) }
                try {
                    transformer?.cancel()
                    if (cancelFailsForTest) error("cancel failed (test)")
                    attempt.cancelOk = true
                } catch (t: Throwable) {
                    why = "cancel: ${t.javaClass.simpleName}: ${t.message}"
                }
                // (after cancel: none running, or the job still reports one)
                val after = transformer?.let { tr -> runCatching { tr.getProgress(androidx.media3.transformer.ProgressHolder()) }.getOrDefault(-1) }
                    ?: Transformer.PROGRESS_STATE_NOT_STARTED
                attempt.progressAfter = after
                if (why == null && after != Transformer.PROGRESS_STATE_NOT_STARTED) why = "still running after cancel (progress state $after)"
            } catch (t: Throwable) {
                if (why == null) why = "${t.javaClass.simpleName}: ${t.message}"
            } finally {
                out.delete()
                attempt.tempLeft = out.exists()
                if (why == null && attempt.tempLeft) why = "its file is left"
                attempt.stopError = why
                attempt.cleanedMs = android.os.SystemClock.elapsedRealtime()
                if (why == null) gate.stopped(attempt.id) else { gate.failed(attempt.id, why); se.gendut.klipp.CrashReport.note("video still: read ${attempt.id} not stopped: $why") }
                cleaned.countDown()
            }
        }
        val holdMs = holdStopForTest.takeIf { it > 0 && holdStopReads.getAndUpdate { n -> if (n > 0) n - 1 else 0 } > 0 }
        holdMs?.let { attempt.stopHeldMs = it; main.postDelayed(stop, it) } ?: main.post(stop)
        if (!done) se.gendut.klipp.CrashReport.note("video still: took longer than $waitMs ms")
        if (!cleaned.await(CLEANUP_WAIT_MS, TimeUnit.MILLISECONDS) && gate.late(attempt.id, "not stopped within $CLEANUP_WAIT_MS ms")) {
            attempt.unconfirmed = true
            se.gendut.klipp.CrashReport.note("video still: read ${attempt.id} not stopped within $CLEANUP_WAIT_MS ms – its frame not taken, reads held back")
            throw StopGate.Unstopped("read ${attempt.id} not stopped within $CLEANUP_WAIT_MS ms")
        }
        attempt.stopError?.let { attempt.unconfirmed = true; throw StopGate.Unstopped("read ${attempt.id} not stopped: $it") }
        return got
    }

    /** How long a read waits for its job to be stopped and its file deleted (the main thread does it). */
    private const val CLEANUP_WAIT_MS = 5_000L
    /** How long a read waits for an earlier read's job to be confirmed stopped before it is refused (the export then fails). */
    private const val GATE_WAIT_MS = 5_000L

    /**
     * Test builds (the bridge): the stops of the next [holdStopReads] reads are posted this many ms late (0: at once) – a
     * stop that doesn't come in time.
     */
    /** Test builds (the bridge): the first start of the next [holdStartReads] reads is posted this many ms late (0: at once). */
    @Volatile var holdStartForTest = 0L
    val holdStartReads = java.util.concurrent.atomic.AtomicInteger()

    @Volatile var holdStopForTest = 0L
    val holdStopReads = java.util.concurrent.atomic.AtomicInteger()
    /** Test builds (the bridge): every read's cancel is reported failed (the job is cancelled all the same). */
    @Volatile var cancelFailsForTest = false

    /**
     * One read through the chain, for tests and the bridge: when it was asked for ([createdMs]), its job started
     * ([startedMs]: Transformer.start returned) and the wait ended ([endedMs], [timedOut]); whether the chain had been set up
     * ([configured]) and drawn frames ([drawn]) by then – a read that timed out with its job running; the job's progress
     * state when it was stopped ([progressState], Transformer.PROGRESS_STATE_*; −1 none); when it was stopped and its file
     * deleted ([cleanedMs], [tempLeft]); frames the chain handed over after the wait ([late]: never taken).
     */
    class Attempt(val id: Int, val name: String, val fromUs: Long, val waitMs: Long, val createdMs: Long,
                  /** The thread that asked (a picture's tries run one after the other on one thread). */
                  val thread: Long = -1L) {
        @Volatile var startedMs = -1L
        @Volatile var endedMs = -1L
        @Volatile var timedOut = false
        @Volatile var ptsUs = -1L
        @Volatile var configured = false
        @Volatile var configuredMs = -1L
        val drawn = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var progressState = -1
        @Volatile var cleanedMs = -1L
        @Volatile var tempLeft = false
        val late = java.util.concurrent.atomic.AtomicInteger()
        /** Refused before its job started (an earlier read's job not confirmed stopped): why. */
        @Volatile var refused: String? = null
        /** When it was let through (−1: refused, or not yet). */
        @Volatile var enteredMs = -1L
        /** Rounds at the gate (review of 523): 1 normally; one more each time its start found a stop unconfirmed. */
        @Volatile var startRounds = 0
        /** How often its start found a stop unconfirmed and started nothing, and what held it the last time. */
        @Volatile var startBlocked = 0
        @Volatile var blockedBy: String? = null
        /** Test builds: its first start was posted this many ms late (0: not). */
        @Volatile var startHeldMs = 0L
        /** Its cancel returned (false: threw, or not called yet). */
        @Volatile var cancelOk = false
        /** The job's progress state after the cancel (Transformer.PROGRESS_STATE_*; −1 not known). */
        @Volatile var progressAfter = -1
        /** Why its stop isn't confirmed (null: confirmed, or not stopped yet). */
        @Volatile var stopError: String? = null
        /** It gave up its frame: its stop wasn't confirmed (in time, or at all). */
        @Volatile var unconfirmed = false
        /** Test builds: its stop was posted this many ms late ([holdStopForTest]; 0: at once). */
        @Volatile var stopHeldMs = 0L
    }

    private val nextAttempt = java.util.concurrent.atomic.AtomicInteger()
    private val attempts = java.util.concurrent.ConcurrentLinkedDeque<Attempt>()
    private fun noteAttempt(a: Attempt) { attempts.addLast(a); while (attempts.size > 64) attempts.pollFirst() }

    /** The latest reads (test builds' bridge). */
    fun attemptsForTest(): List<Attempt> = attempts.toList()

    /** The read files still in the cache folder (test builds' bridge: none once every read has returned). */
    fun tempFilesForTest(context: Context): Int = File(context.applicationContext.cacheDir, "videostill").listFiles()?.size ?: 0

    /**
     * The read's span of the file (µs, clipping start and end): from [startUs] (null: 1 ms before [sec], as playback's
     * items) for 300 ms; the first frame read is the one taken. Which frame a freeze frame holds is decided before the read,
     * from the file's frame times ([HoldTarget]) – the read only fetches it.
     */
    internal fun window(sec: Double, startUs: Long? = null): Pair<Long, Long> {
        val from = (startUs ?: (Math.round(sec * 1e6) - 1000)).coerceAtLeast(0)
        return from to from + 300_000
    }

    /**
     * Reads the first frame it gets (fitted within [box]) as 16-bit values ([Frame], its time in the file: [fromUs], where
     * the clipped read starts, plus the time Media3 gives it – Media3 counts a clipped item's frames from its start);
     * passes every frame on unchanged.
     */
    private class Capture(private val box: Int, private val fromUs: Long, private val attempt: Attempt, private val onRead: (Frame?) -> Unit) : GlEffect {
        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram = Program(box, fromUs, attempt, onRead, useHdr)

        private class Program(private val box: Int, private val fromUs: Long, private val attempt: Attempt, private val onRead: (Frame?) -> Unit, useHdr: Boolean) : BaseGlShaderProgram(useHdr, 1) {
            private val copy = program(COPY)
            // built before any use() (see GlProgram build is current)
            private val encode = program(ENCODE)
            private var w = 0
            private var h = 0
            private var done = false

            private fun program(frag: String) = GlProgram(TetraShaders.VERTEX, frag).apply {
                setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
            }

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                w = inputWidth; h = inputHeight
                if (!attempt.configured) { attempt.configured = true; attempt.configuredMs = android.os.SystemClock.elapsedRealtime() }
                return Size(inputWidth, inputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                attempt.drawn.incrementAndGet()
                try {
                    if (!done && w > 0 && h > 0) {
                        done = true
                        onRead(runCatching { read(inputTexId, fromUs + presentationTimeUs) }.onFailure { se.gendut.klipp.CrashReport.note("video still read: ${it.message}") }.getOrNull())
                    }
                    copy.use()
                    copy.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    copy.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (e: Exception) {
                    throw VideoFrameProcessingException(e, presentationTimeUs)
                }
            }

            /**
             * The frame at the output size into an 8-bit buffer twice – the high and the low byte of each value's 16 bits
             * over [LO]..[HI] (readable on every GPU, unlike floating-point buffers).
             */
            private fun read(tex: Int, ptsUs: Long): Frame {
                val k = minOf(1.0, box.toDouble() / maxOf(w, h))
                val ow = maxOf(1, Math.round(w * k).toInt()); val oh = maxOf(1, Math.round(h * k).toInt())
                val prevFbo = IntArray(1); GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                val prevVp = IntArray(4); GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevVp, 0)
                val t = IntArray(1); val f = IntArray(1)
                GLES20.glGenTextures(1, t, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, ow, oh, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glGenFramebuffers(1, f, 0)
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
                GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
                GLES20.glViewport(0, 0, ow, oh)
                // the source is sampled linearly (Media3's textures): a fair average when the frame is halved
                val bytes = Array(2) { part ->
                    encode.use()
                    encode.setSamplerTexIdUniform("uTexSampler", tex, 0)
                    encode.setFloatUniform("uPart", part.toFloat())
                    encode.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    ByteBuffer.allocateDirect(ow * oh * 4).order(ByteOrder.nativeOrder()).also { b ->
                        GLES20.glReadPixels(0, 0, ow, oh, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, b)
                    }
                }
                GlUtil.checkGlError()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                GLES20.glViewport(prevVp[0], prevVp[1], prevVp[2], prevVp[3])
                GLES20.glDeleteFramebuffers(1, f, 0)
                GLES20.glDeleteTextures(1, t, 0)
                return Frame(ow, oh, bytes[0], bytes[1], ptsUs)
            }

            override fun release() {
                super.release()
                try { copy.delete(); encode.delete() } catch (e: Exception) { throw VideoFrameProcessingException(e) }
            }
        }
    }

    /**
     * The two byte planes (GL's rows bottom up) as an RGBA_F16 bitmap in extended sRGB, top row first.
     * (HalfFloat: the halves are written as their raw 16 bits with putShort on purpose – that is the bitmap's layout;
     * lint reads it as a half widened to another type.)
     */
    @android.annotation.SuppressLint("HalfFloat")
    internal fun toBitmap(hi: ByteBuffer, lo: ByteBuffer, w: Int, h: Int): Bitmap {
        val px = ByteBuffer.allocateDirect(w * h * 8).order(ByteOrder.nativeOrder())
        val one = android.util.Half.toHalf(1f)
        for (y in 0 until h) {
            val row = (h - 1 - y) * w * 4
            for (x in 0 until w) {
                val i = row + x * 4
                for (c in 0..2) px.putShort(android.util.Half.toHalf(value(hi.get(i + c), lo.get(i + c))))
                px.putShort(one)
            }
        }
        px.rewind()
        return Bitmap.createBitmap(w, h, Bitmap.Config.RGBA_F16, true, ColorSpace.get(ColorSpace.Named.EXTENDED_SRGB)).apply { copyPixelsFromBuffer(px) }
    }

    /** A value from its high and low byte. */
    internal fun value(hi: Byte, lo: Byte): Float =
        LO + ((hi.toInt() and 255) * 256 + (lo.toInt() and 255)) / 65535f * (HI - LO)

    private const val COPY = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
  gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
}
"""

    /** Each value's 16 bits over LO..HI: the high byte (uPart 0) or the low one (uPart 1). */
    private val ENCODE = """#version 100
precision highp float;
uniform sampler2D uTexSampler;
uniform float uPart;
varying vec2 vTexSamplingCoord;
void main() {
  vec3 c = texture2D(uTexSampler, vTexSamplingCoord).rgb;
  vec3 u = floor(clamp((c - ($LO)) / (${HI - LO}), 0.0, 1.0) * 65535.0 + 0.5);
  vec3 hi = floor(u / 256.0);
  vec3 v = uPart < 0.5 ? hi : u - hi * 256.0;
  gl_FragColor = vec4(v / 255.0, 1.0);
}
"""
}
