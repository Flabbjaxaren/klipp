package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import org.json.JSONObject
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap

/**
 * Cinematic RAW Studio's .CRAW developed as MotionCam RAW is ([McrawConvert] on the GPU: the RAW tab's EI, log and quick
 * import, a placeholder at once, the same speed) instead of [CrawImport]'s develop on the CPU with its own settings.
 * The frames are decompressed by matthew777777's decoder (third_party/craw, Apache-2.0), see the Craw_ functions in
 * src/main/cpp/craw_jni.cpp. The picture is turned as the phone was held (its accelerometer). RGB-cell takes are not
 * CFA ([isRgb]): those stay on [CrawImport]. After utalpt's Klipp Lab.
 */
internal object Craw : RawLib {
    private val loadError: Throwable? = runCatching { System.loadLibrary("klipp_craw") }.exceptionOrNull()
    override val available get() = loadError == null
    override val heavyFrames get() = true

    @JvmStatic private external fun nativeOpen(fd: Int): Long
    @JvmStatic private external fun nativeClose(h: Long)
    @JvmStatic private external fun nativeInfo(h: Long): String?
    @JvmStatic private external fun nativeDecodeTo(h: Long, index: Int, out: ByteBuffer): String?
    @JvmStatic private external fun nativeAudio(h: Long): ShortArray?

    override fun openSource(ctx: Context, uri: Uri): RawSource? {
        if (!available) return null
        val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        val h = runCatching { nativeOpen(pfd.fd) }.getOrDefault(0L)
        if (h == 0L) { pfd.close(); return null }
        return RawSource(h) { runCatching { nativeClose(h) }; runCatching { pfd.close() } }
    }

    override fun info(h: Long): String = nativeInfo(h) ?: error("CRAW metadata could not be read")
    override fun decodeTo(h: Long, index: Int, out: ByteBuffer): String? = runCatching { nativeDecodeTo(h, index, out) }.getOrNull()

    override fun audio(h: Long): Pair<ShortArray, Long>? {
        val pcm = runCatching { nativeAudio(h) }.getOrNull() ?: return null
        // (the sound starts with the first frame)
        val t0 = runCatching { JSONObject(info(h)).getJSONArray("frames").getLong(0) }.getOrDefault(0L)
        return pcm to t0
    }

    override fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb? = RawThumb.of(this, ctx, uri)

    private val rgb = ConcurrentHashMap<String, Boolean>()

    /** An RGB-cell take (or one that can't be read here): developed by [CrawImport] instead. Remembered per file. */
    fun isRgb(ctx: Context, uri: Uri): Boolean = rgb.getOrPut(uri.toString()) {
        val s = openSource(ctx, uri) ?: return@getOrPut true
        s.use { runCatching { JSONObject(info(it.h)).optBoolean("rgb", true) }.getOrDefault(true) }
    }
}
