package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES30
import android.os.BatteryManager
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import org.json.JSONArray
import org.json.JSONObject
import java.util.BitSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Test builds only (TEST_HOOKS): the phone's H.264 encoder alone – pictures drawn by a shader straight into its input
 * surface, its output counted and thrown away. No player, no Media3, no muxer, no sound, no file. For exports that come
 * out a picture short: if a picture is missing here the encoder (or its input surface) lost it, if none is, it was lost
 * around it. The format is the one the export asks for (Media3's encoder factory with Klipp's operating rate).
 *
 * Every picture is drawn once at its own time; the output is matched to them by time, so reordered output is no gap.
 */
internal object EncoderProbe {
    const val QTI = "c2.qti.avc.encoder"
    private const val W = 1920
    private const val H = 1080
    private const val MAX_FRAMES = 200_000
    private const val LISTED = 100
    private const val EGL_RECORDABLE_ANDROID = 0x3142

    /** [codec] empty: the Qualcomm encoder if the phone has it, else the phone's first. [operatingRate] null: as the export; 0: not set. */
    class Spec(
        val frames: Int = 45_000, val startUs: Long = 0L, val fps: Int = 25, val mbps: Double = 10.0, val gopSec: Float = 1f,
        val codec: String = "", val operatingRate: Int? = null, val timeoutSec: Int = 900, val stallSec: Int = 15, val minBattery: Int = 15,
    ) {
        fun check() {
            require(frames in 1..MAX_FRAMES) { "frames: 1–$MAX_FRAMES" }
            require(startUs in 0..1_000_000_000_000L) { "start_us: 0–1e12" }
            require(fps in 1..240) { "fps: 1–240" }
            require(mbps in 0.1..200.0) { "mbps: 0.1–200" }
            require(gopSec in 0f..60f) { "gop_s: 0–60" }
            require(operatingRate == null || operatingRate >= 0) { "operating_rate: 0 or more" }
            require(timeoutSec in 1..3600) { "timeout_s: 1–3600" }
            require(stallSec in 1..120) { "stall_s: 1–120" }
        }

        /** Picture [k]'s time, µs. */
        fun ptsUs(k: Int): Long = startUs + k * 1_000_000L / fps

        /** The picture at [us]; -1: none has that time. */
        fun indexAt(us: Long): Int {
            val near = Math.floorDiv((us - startUs) * fps, 1_000_000L)
            for (k in near..near + 1) if (k in 0 until frames.toLong() && ptsUs(k.toInt()) == us) return k.toInt()
            return -1
        }
    }

    /** What came out of the encoder. Used by the draining thread alone; [count] and [bytes] may be read by others. */
    private class Tally(val spec: Spec) {
        private val seen = BitSet(spec.frames)
        private val sizes = IntArray(spec.frames)
        /** All bytes out up to and with the picture, and its place in the output. */
        private val bytesAfter = LongArray(spec.frames)
        private val order = IntArray(spec.frames)
        @Volatile var count = 0; private set
        @Volatile var bytes = 0L; private set
        var configBytes = 0L
        var empty = 0
        private var keys = 0
        private var partial = 0
        private var pending = 0
        private var backward = 0
        private var duplicates = 0
        private var foreign = 0
        private val oddTimes = JSONArray()
        private var firstUs = -1L
        private var lastUs = -1L
        private var maxUs = Long.MIN_VALUE
        private var past2G = -1

        fun add(us: Long, size: Int, flags: Int) {
            bytes += size
            pending += size
            if (flags and MediaCodec.BUFFER_FLAG_PARTIAL_FRAME != 0) { partial++; return }
            val whole = pending
            pending = 0
            if (count == 0) firstUs = us
            if (flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) keys++
            if (count > 0 && us < maxUs) backward++
            lastUs = us
            maxUs = maxOf(maxUs, us)
            if (past2G < 0 && bytes > Int.MAX_VALUE) past2G = count
            val k = spec.indexAt(us)
            when {
                k < 0 -> { foreign++; if (oddTimes.length() < LISTED) oddTimes.put(us) }
                seen[k] -> { duplicates++; if (oddTimes.length() < LISTED) oddTimes.put(us) }
                else -> { seen.set(k); sizes[k] = whole; bytesAfter[k] = bytes; order[k] = count }
            }
            count++
        }

        /** Every picture out exactly once at its own time. */
        fun whole() = count == spec.frames && seen.cardinality() == spec.frames && duplicates == 0 && foreign == 0

        fun into(o: JSONObject) {
            val gaps = JSONArray()
            var k = seen.nextClearBit(0)
            var runs = 0
            while (k < spec.frames) {
                val next = seen.nextSetBit(k).let { if (it < 0) spec.frames else it }
                runs++
                if (gaps.length() < LISTED) gaps.put(JSONObject().put("frame", k).put("count", next - k).put("pts_us", spec.ptsUs(k))
                    .put("before", if (k > 0) near(k - 1) else JSONObject.NULL).put("after", if (next < spec.frames) near(next) else JSONObject.NULL))
                k = seen.nextClearBit(next)
            }
            o.put("frames_out", count).put("bytes", bytes).put("config_bytes", configBytes).put("keyframes", keys)
                .put("mbps", if (count > 0) Math.round(bytes * 8.0 * spec.fps / count / 1000.0) / 1000.0 else 0.0)
                .put("missing", spec.frames - seen.cardinality()).put("gap_runs", runs).put("gaps", gaps)
                .put("duplicates", duplicates).put("foreign_pts", foreign).put("odd_pts", oddTimes)
                .put("pts_backward", backward).put("empty_buffers", empty).put("partial_buffers", partial)
                .put("first_pts_us", firstUs).put("last_pts_us", lastUs).put("max_pts_us", if (count > 0) maxUs else -1L)
                .put("expected_last_pts_us", spec.ptsUs(spec.frames - 1))
                // (the picture, in output order, that took the bytes past 2^31 – 1; -1: they never got there)
                .put("past_2g_at_output", past2G)
        }

        private fun near(k: Int) = JSONObject().put("frame", k).put("size", sizes[k]).put("output", order[k]).put("bytes_after", bytesAfter[k])
    }

    private class Run(val spec: Spec) {
        val t0: Long = SystemClock.elapsedRealtime()
        val tally = Tally(spec)
        @Volatile var cancelled = false
        /** The drawing must end (the encoder is going away). */
        @Volatile var stop = false
        @Volatile var swapped = 0
        @Volatile var eosSent = false
        /** The first thing that went wrong while drawing. */
        @Volatile var drawError: String? = null
        /** Opened when the output has ended: the window is kept until then, so that its going can't cost a queued picture. */
        val drained = CountDownLatch(1)
    }

    private val busy = AtomicBoolean(false)
    @Volatile private var run: Run? = null
    @Volatile private var last: JSONObject? = null

    /** Asks the run going on to end; false: none is. */
    fun cancel(): Boolean = run?.let { it.cancelled = true; true } ?: false

    /** The run going on and the last one's result (kept for a caller that lost its connection). */
    fun status(): JSONObject = JSONObject().put("running", run?.let {
        JSONObject().put("frames", it.spec.frames).put("drawn", it.swapped).put("frames_out", it.tally.count).put("bytes", it.tally.bytes)
            .put("ms", SystemClock.elapsedRealtime() - it.t0)
    } ?: JSONObject.NULL).put("last", last ?: JSONObject.NULL)

    /** Encodes and counts; returns when all is over and let go (minutes for a long film). Never on the main thread. */
    fun encode(context: Context, spec: Spec): JSONObject {
        check(se.gendut.klipp.BuildConfig.TEST_HOOKS) { "test builds only" }
        check(Looper.myLooper() != Looper.getMainLooper()) { "not on the main thread" }
        spec.check()
        check(!BackgroundWork.exporting) { "an export is running" }
        check(busy.compareAndSet(false, true)) { "a probe is already running" }
        try {
            last = null
            val r = Run(spec)
            run = r
            return encode(context.applicationContext, r).also { last = it }
        } finally {
            run = null
            busy.set(false)
        }
    }

    private fun encode(context: Context, r: Run): JSONObject {
        val spec = r.spec
        val out = JSONObject()
        var codec: MediaCodec? = null
        var surface: Surface? = null
        var drawer: Thread? = null
        var ended = false
        var why: String? = null
        // (no wake lock – the app has no permission for one: the screen must be on during a run)
        try {
            stopReason(context, spec)?.let { error(it) }
            val c = create(spec.codec)
            codec = c
            val format = format(c, spec)
            out.put("codec", c.name).put("asked", format.toString())
            c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val s = c.createInputSurface()
            surface = s
            c.start()
            // (drawn on a thread of its own: a stuck encoder keeps the swap waiting until the encoder is released)
            drawer = Thread({ draw(c, s, r) }, "EncoderProbeDraw").apply { isDaemon = true; start() }
            val info = MediaCodec.BufferInfo()
            val until = r.t0 + spec.timeoutSec * 1000L
            var moved = SystemClock.elapsedRealtime()
            var swapped = 0
            var looked = moved
            while (!ended && why == null) {
                val i = c.dequeueOutputBuffer(info, 10_000)
                val now = SystemClock.elapsedRealtime()
                if (i >= 0) {
                    val flags = info.flags
                    if (flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) r.tally.configBytes += info.size
                    else if (info.size > 0) r.tally.add(info.presentationTimeUs, info.size, flags)
                    else if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM == 0) r.tally.empty++
                    c.releaseOutputBuffer(i, false)
                    if (flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) ended = true
                    moved = now
                } else if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    out.put("output_format", c.outputFormat.toString())
                    moved = now
                }
                if (r.swapped != swapped) { swapped = r.swapped; moved = now }
                if (ended) break
                if (now - looked >= 5000) { looked = now; why = stopReason(context, spec) }
                if (r.cancelled) why = "cancelled"
                else if (now > until) why = "timeout after ${spec.timeoutSec} s"
                else if (now - moved > spec.stallSec * 1000L) why = "stalled: nothing in or out for ${spec.stallSec} s (end of stream sent: ${r.eosSent})"
            }
        } catch (e: Exception) {
            why = "${e.javaClass.simpleName}: ${e.message}" + ((e as? MediaCodec.CodecException)?.let { " (${it.diagnosticInfo})" } ?: "")
        } finally {
            val ms = SystemClock.elapsedRealtime() - r.t0
            out.put("ms", ms).put("fps", if (ms > 0) Math.round(r.tally.count * 10_000.0 / ms) / 10.0 else 0.0)
            out.put("released", release(r, codec, surface, drawer, ended))
        }
        r.tally.into(out)
        return out.put("ok", ended && why == null && r.drawError == null && r.tally.whole())
            .put("frames", spec.frames).put("frames_drawn", r.swapped).put("start_us", spec.startUs)
            .put("eos_sent", r.eosSent).put("eos_out", ended)
            .put("stopped", why ?: JSONObject.NULL).put("draw_error", r.drawError ?: JSONObject.NULL)
    }

    /** Lets everything go, in every case; true if it all went (false: the codec service or the driver hangs). */
    private fun release(r: Run, codec: MediaCodec?, surface: Surface?, drawer: Thread?, ended: Boolean): Boolean {
        if (!ended) r.stop = true
        r.drained.countDown()
        // ended: the window goes before the encoder. Stopped: a swap can be waiting for the encoder – that goes first
        drawer?.join(if (ended) 5000 else 500)
        r.stop = true
        val end = Thread({
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }, "EncoderProbeRelease").apply { isDaemon = true; start() }
        end.join(10_000)
        drawer?.join(5000)
        runCatching { surface?.release() }
        return !end.isAlive && drawer?.isAlive != true
    }

    /** Why the phone shouldn't go on: flat battery (not charging) or too hot. */
    private fun stopReason(context: Context, spec: Spec): String? {
        val b = context.getSystemService(BatteryManager::class.java)
        val level = b?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        if (b != null && level in 0 until spec.minBattery && !b.isCharging) return "battery at $level %"
        val heat = context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        return if (heat >= PowerManager.THERMAL_STATUS_SEVERE) "too hot (thermal status $heat)" else null
    }

    private fun create(name: String): MediaCodec {
        if (name.isNotEmpty()) return MediaCodec.createByCodecName(name)
        val qti = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { it.isEncoder && it.name == QTI }
        return if (qti) MediaCodec.createByCodecName(QTI) else MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    }

    /** The keys the export's encoder gets (DefaultEncoderFactory): High at its highest level, VBR, best effort, no word on B-frames. */
    private fun format(codec: MediaCodec, spec: Spec): MediaFormat {
        val mime = MediaFormat.MIMETYPE_VIDEO_AVC
        val caps = codec.codecInfo.getCapabilitiesForType(mime)
        val high = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
        val level = EncoderLevel.highest(caps.profileLevels.map { it.profile to it.level }, high) ?: error("${codec.name} doesn't list H.264 High")
        val vbr = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        check(caps.encoderCapabilities?.isBitrateModeSupported(vbr) == true) { "${codec.name} doesn't list VBR" }
        val rate = spec.operatingRate ?: androidx.media3.transformer.DefaultEncoderFactory.klippOperatingRate(Int.MAX_VALUE,
            runCatching { caps.videoCapabilities?.getSupportedFrameRatesFor(W, H)?.upper }.getOrNull() ?: Double.NaN, spec.fps)
        return MediaFormat.createVideoFormat(mime, W, H).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, (spec.mbps * 1_000_000).toInt())
            setInteger(MediaFormat.KEY_BITRATE_MODE, vbr)
            setInteger(MediaFormat.KEY_FRAME_RATE, spec.fps)
            setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, spec.gopSec)
            setInteger(MediaFormat.KEY_PROFILE, high)
            setInteger(MediaFormat.KEY_LEVEL, level)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            if (rate > 0) setInteger(MediaFormat.KEY_OPERATING_RATE, rate)
        }
    }

    // ------------------------------------------------------------------ the drawing thread

    /** Draws every picture, then ends the stream – also after an error, so that what was drawn is still counted. */
    private fun draw(codec: MediaCodec, surface: Surface, r: Run) {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
        var win: EGLSurface = EGL14.EGL_NO_SURFACE
        try {
            try {
                val v = IntArray(2)
                egl(EGL14.eglInitialize(d, v, 0, v, 1), "eglInitialize")
                val cfg = arrayOfNulls<EGLConfig>(1)
                egl(EGL14.eglChooseConfig(d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGLExt.EGL_OPENGL_ES3_BIT_KHR, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE),
                    0, cfg, 0, 1, v, 0) && v[0] > 0, "eglChooseConfig")
                ctx = EGL14.eglCreateContext(d, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
                egl(ctx != EGL14.EGL_NO_CONTEXT, "eglCreateContext")
                // (the swap interval is left at 1: at 0 the surface may throw away pictures the encoder hasn't taken)
                win = EGL14.eglCreateWindowSurface(d, cfg[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
                egl(win != EGL14.EGL_NO_SURFACE, "eglCreateWindowSurface")
                egl(EGL14.eglMakeCurrent(d, win, win, ctx), "eglMakeCurrent")
                val p = program()
                GLES30.glUseProgram(p)
                GLES30.glViewport(0, 0, W, H)
                val frame = GLES30.glGetUniformLocation(p, "uFrame")
                for (k in 0 until r.spec.frames) {
                    if (r.stop) return
                    GLES30.glUniform1i(frame, k)
                    GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
                    if (k % 250 == 0) gl("picture $k")
                    egl(EGLExt.eglPresentationTimeANDROID(d, win, r.spec.ptsUs(k) * 1000L), "eglPresentationTimeANDROID, picture $k")
                    egl(EGL14.eglSwapBuffers(d, win), "eglSwapBuffers, picture $k")
                    r.swapped = k + 1
                }
                gl("the last picture")
            } catch (e: Exception) {
                // (once the encoder is being released a failed swap is expected)
                if (!r.stop) r.drawError = e.message ?: e.javaClass.simpleName
            }
            if (r.stop) return
            try {
                codec.signalEndOfInputStream()
                r.eosSent = true
            } catch (e: Exception) {
                if (!r.stop && r.drawError == null) r.drawError = "signalEndOfInputStream: ${e.message}"
            }
            // (longer than any run: release() opens it in every case)
            r.drained.await(r.spec.timeoutSec + 60L, TimeUnit.SECONDS)
        } finally {
            // (the display itself is shared with the app: never terminated here; the context takes the program with it)
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            if (win != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(d, win)
            if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(d, ctx)
            EGL14.eglReleaseThread()
        }
    }

    private fun egl(ok: Boolean, what: String) { if (!ok) error("$what: EGL error 0x${Integer.toHexString(EGL14.eglGetError())}") }

    private fun gl(what: String) { GLES30.glGetError().let { if (it != GLES30.GL_NO_ERROR) error("$what: GL error 0x${Integer.toHexString(it)}") } }

    private fun program(): Int {
        fun shader(type: Int, src: String): Int {
            val s = GLES30.glCreateShader(type)
            GLES30.glShaderSource(s, src)
            GLES30.glCompileShader(s)
            val ok = IntArray(1)
            GLES30.glGetShaderiv(s, GLES30.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "shader: ${GLES30.glGetShaderInfoLog(s)}" }
            return s
        }
        val p = GLES30.glCreateProgram()
        GLES30.glAttachShader(p, shader(GLES30.GL_VERTEX_SHADER, VERTEX))
        GLES30.glAttachShader(p, shader(GLES30.GL_FRAGMENT_SHADER, FRAGMENT))
        GLES30.glLinkProgram(p)
        val ok = IntArray(1)
        GLES30.glGetProgramiv(p, GLES30.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "program: ${GLES30.glGetProgramInfoLog(p)}" }
        return p
    }

    private const val VERTEX = """#version 300 es
void main() {
    vec2 p = vec2(gl_VertexID == 1 ? 3.0 : -1.0, gl_VertexID == 2 ? 3.0 : -1.0);
    gl_Position = vec4(p, 0.0, 1.0);
}
"""

    /**
     * A drifting pattern of blocks with grain on top, new in every picture and stronger and weaker over ten seconds (at 25
     * fps), so that the encoder has enough to do to reach its bitrate. Whole-number hashes: the same picture for the same
     * number every time. The number itself stands in 18 black and white squares at the bottom, so no two are alike.
     */
    private const val FRAGMENT = """#version 300 es
precision highp float;
precision highp int;
uniform int uFrame;
out vec4 color;
uint hash(uvec3 v) {
    uint h = v.x * 1597334677u ^ v.y * 3812015801u ^ v.z * 2798796415u;
    h = (h ^ (h >> 16)) * 2246822519u;
    h = (h ^ (h >> 13)) * 3266489917u;
    return h ^ (h >> 16);
}
vec3 rgb(uint h) { return vec3(float(h & 255u), float((h >> 8) & 255u), float((h >> 16) & 255u)) / 255.0; }
void main() {
    ivec2 p = ivec2(gl_FragCoord.xy);
    if (p.y < 64 && p.x < 18 * 64) {
        color = vec4(vec3(float((uFrame >> (p.x / 64)) & 1)), 1.0);
        return;
    }
    ivec2 far = p + ivec2(uFrame * 2, uFrame);
    ivec2 close = p + ivec2(uFrame * 5, uFrame * 3);
    vec3 c = 0.6 * rgb(hash(uvec3(uint(far.x) / 96u, uint(far.y) / 96u, 1u))) + 0.25 * rgb(hash(uvec3(uint(close.x) / 12u, uint(close.y) / 12u, 2u)));
    float wave = abs(float(uFrame % 250) / 125.0 - 1.0);
    vec3 grain = rgb(hash(uvec3(uint(p.x) / 2u, uint(p.y) / 2u, uint(uFrame) + 3u))) - 0.5;
    color = vec4(clamp(c + 0.08 + grain * mix(0.04, 0.3, wave), 0.0, 1.0), 1.0);
}
"""
}
