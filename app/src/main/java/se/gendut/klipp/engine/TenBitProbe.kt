package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLExt
import android.opengl.GLES20
import android.view.Surface

/**
 * Whether the phone's HEVC encoder really makes video from 10-bit pictures drawn by the GPU. The lists don't tell: the
 * Galaxy S22 Ultra's encoder lists Main10, takes the surface and the first pictures – and never gives one back (every
 * 10-bit export stood for ten seconds and was then made in 8-bit, after the dialog had said 10). So a few small pictures
 * are encoded, once per phone and system version, in the background; the answer is kept.
 */
internal object TenBitProbe {
    private const val KEY = "ten_bit_encodes"
    private const val W = 1280
    private const val H = 720
    private const val FRAMES = 12
    private const val WAIT_MS = 2500L

    enum class Answer { WORKS, STUCK, UNKNOWN }

    /** null: not known yet (or it couldn't be told). */
    @Volatile var works: Boolean? = null
        private set

    /** The try-out going on (or the last one). */
    private var running: Thread? = null

    /**
     * Reads the kept answer, or finds it out on a thread of its own; [changed] when a new one is there. One try-out at a
     * time: two would take the encoder from each other, and a taken encoder tells nothing.
     */
    @Synchronized fun start(c: Context, changed: () -> Unit) {
        val p = c.getSharedPreferences("klipp", Context.MODE_PRIVATE)
        val now = android.os.Build.FINGERPRINT
        parse(p.getString(KEY, null), now)?.let { works = it; return }
        if (works != null || running?.isAlive == true) return
        running = Thread({
            val a = decide({ encodes(true) }, { encodes(false) })
            if (a == Answer.UNKNOWN) return@Thread
            works = a == Answer.WORKS
            p.edit().putString(KEY, kept(works == true, now)).apply()
            if (a == Answer.STUCK) se.gendut.klipp.CrashReport.note("10-bit encoding gives no picture on this phone – 8-bit")
            changed()
        }, "TenBitProbe").apply { isDaemon = true; priority = Thread.MIN_PRIORITY; start() }
    }

    /** Device tests: waits up to [ms] for a try-out going on; the answer (null: still not known). Not on the main thread. */
    @androidx.annotation.VisibleForTesting fun await(ms: Long): Boolean? {
        synchronized(this) { running }?.join(ms)
        return works
    }

    fun kept(works: Boolean, system: String) = (if (works) "1|" else "0|") + system

    /** The kept answer, if it was found on this [system] version (an update can mend the encoder). */
    fun parse(s: String?, system: String): Boolean? = when (s) {
        kept(true, system) -> true
        kept(false, system) -> false
        else -> null
    }

    /**
     * [ten] and [eight]: whether the encode gave pictures (null: it couldn't be started – busy, no such encoder). Stuck only
     * when 8 bits work at the same moment: an encoder taken by something else says nothing about 10 bits.
     */
    fun decide(ten: () -> Boolean?, eight: () -> Boolean?): Answer = when (ten()) {
        true -> Answer.WORKS
        null -> Answer.UNKNOWN
        false -> if (eight() == true) Answer.STUCK else Answer.UNKNOWN
    }

    /** A few pictures through the encoder: true – they came out, false – none in time, null – it couldn't be tried. */
    private fun encodes(tenBit: Boolean): Boolean? {
        val codec = runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_HEVC) }.getOrNull() ?: return null
        var surface: Surface? = null
        try {
            surface = try {
                codec.configure(EncoderLevel.add(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, W, H).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, 4_000_000)
                    setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                    setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                    setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
                    if (tenBit) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                }, codec), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.createInputSurface().also { codec.start() }
            } catch (e: Exception) { return null }
            // (drawn on a thread of its own: a stuck encoder keeps the swap waiting until it is released)
            val s = surface ?: return null
            Thread({ runCatching { draw(s, tenBit) } }, "TenBitProbeDraw").apply { isDaemon = true }.start()
            val info = MediaCodec.BufferInfo()
            val until = android.os.SystemClock.elapsedRealtime() + WAIT_MS
            while (android.os.SystemClock.elapsedRealtime() < until) {
                val i = codec.dequeueOutputBuffer(info, 50_000)
                if (i < 0) continue
                val picture = info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0
                codec.releaseOutputBuffer(i, false)
                if (picture) return true
            }
            return false
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { codec.release() }
            runCatching { surface?.release() }
        }
    }

    private fun draw(surface: Surface, tenBit: Boolean) {
        val d = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        if (!EGL14.eglInitialize(d, v, 0, v, 1)) return
        val b = if (tenBit) 10 else 8
        val cfg = arrayOfNulls<EGLConfig>(1)
        EGL14.eglChooseConfig(d, intArrayOf(EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGL14.EGL_RED_SIZE, b, EGL14.EGL_GREEN_SIZE, b,
            EGL14.EGL_BLUE_SIZE, b, EGL14.EGL_ALPHA_SIZE, if (tenBit) 2 else 8, EGL14.EGL_NONE), 0, cfg, 0, 1, v, 0)
        val c = cfg[0] ?: return
        val ctx = EGL14.eglCreateContext(d, c, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        val out = EGL14.eglCreateWindowSurface(d, c, surface, intArrayOf(EGL14.EGL_NONE), 0)
        try {
            if (!EGL14.eglMakeCurrent(d, out, out, ctx)) return
            for (k in 0 until FRAMES) {
                GLES20.glClearColor(k / FRAMES.toFloat(), 0.4f, 0.6f, 1f)
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
                EGLExt.eglPresentationTimeANDROID(d, out, k * 33_333_333L)
                if (!EGL14.eglSwapBuffers(d, out)) return
            }
        } finally {
            // (the display itself is shared with the app: never terminated here)
            EGL14.eglMakeCurrent(d, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(d, out); EGL14.eglDestroyContext(d, ctx); EGL14.eglReleaseThread()
        }
    }
}
