package se.gendut.klipp.engine

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.nio.ByteBuffer

/**
 * A RAW video format developed like MotionCam RAW ([McrawConvert]: levels, lens shading, white balance, demosaic, colour
 * and log curve on the GPU): MotionCam's .mcraw ([McrawLib]), Rawr's .rraw ([Rraw]), Cinematic RAW Studio's .CRAW
 * ([Craw]) and a folder of DNGs ([DngSeq]). Each reads its files into the same shape – the metadata as JSON with
 * MotionCam's keys (container, frames, firstFrame, per-frame levels and white balance), the frames as 16-bit CFA samples,
 * the sound as 16-bit PCM – so one develop, with the same settings, reads them all. Only an RGB-cell .CRAW take (not CFA)
 * keeps its own develop ([CrawImport]).
 */
internal interface RawLib {
    val available: Boolean
    /** Opens [uri] (a file, or a folder of DNGs); null when it can't be read as this format. */
    fun openSource(ctx: Context, uri: Uri): RawSource?
    /** Container metadata, the frame timestamps (ns) and the first frame's metadata, as one JSON object. */
    fun info(h: Long): String
    /** Decodes frame [index] into [out] (16-bit CFA samples); its metadata as JSON, or null on failure. */
    fun decodeTo(h: Long, index: Int, out: ByteBuffer): String?
    /** Padding rows at the bottom of the frame last decoded (all at or under [limit]). */
    fun emptyBottomRows(h: Long, limit: Int): Int = 0
    /** All the sound, interleaved 16-bit, and the time (ns, the frames' clock) of its first sample; null when none. */
    fun audio(h: Long): Pair<ShortArray, Long>?
    /**
     * [audio], ended with an error once [cancelled] says so – where reading the sound runs a codec of its own (a DNG
     * folder's sound file) and the develop has given up on it (A15-F19).
     */
    fun audio(h: Long, cancelled: () -> Boolean): Pair<ShortArray, Long>? = audio(h)
    /** A picker card's preview and what the clip is (blocking). */
    fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb?
    /** Reading a frame costs CPU time of its own (lossless JPEG tiles, a DNG file per frame): more threads read. */
    val heavyFrames: Boolean get() = false

    companion object {
        /** The develop for [uri]; null when it is no RAW video this develop reads (an RGB-cell .CRAW goes to [CrawImport]). */
        fun of(ctx: Context, uri: Uri): RawLib? = when (RawKind.of(ctx, uri)) {
            RawKind.MCRAW -> McrawLib
            RawKind.RRAW -> Rraw
            RawKind.DNG -> DngSeq
            RawKind.CRAW -> Craw.takeIf { it.available && !it.isRgb(ctx, uri) }
            null -> null
        }
    }
}

/** An open RAW source: its handle, closed with what it was read from. */
internal class RawSource(val h: Long, private val onClose: () -> Unit) : AutoCloseable {
    override fun close() = onClose()
}

/** The RAW video the import takes, as the picker's cards name them. */
enum class RawKind(val badge: String) {
    RRAW("RAWR"), MCRAW("MCRAW"), CRAW("CRAW"), DNG("DNG");

    companion object {
        /** By a file's name; a folder of DNGs has no extension and is found by [of]. */
        fun ofName(name: String): RawKind? = when {
            name.endsWith(".mcraw", ignoreCase = true) -> MCRAW
            name.endsWith(".rraw", ignoreCase = true) -> RRAW
            name.endsWith(".craw", ignoreCase = true) -> CRAW
            else -> null
        }

        fun of(ctx: Context, uri: Uri): RawKind? = if (DngSeq.isSeq(ctx, uri)) DNG else ofName(displayName(ctx, uri))

        fun displayName(ctx: Context, uri: Uri): String = runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: uri.lastPathSegment.orEmpty()
    }
}

/** MotionCam .mcraw through [Mcraw] (MotionCam's own decoder library). */
internal object McrawLib : RawLib {
    override val available get() = Mcraw.available
    override fun openSource(ctx: Context, uri: Uri): RawSource? = Mcraw.openSource(ctx, uri)?.let { s -> RawSource(s.h) { s.close() } }
    override fun info(h: Long) = Mcraw.info(h)
    override fun decodeTo(h: Long, index: Int, out: ByteBuffer) = Mcraw.decodeTo(h, index, out)
    override fun emptyBottomRows(h: Long, limit: Int) = Mcraw.emptyBottomRows(h, limit)
    override fun audio(h: Long) = Mcraw.audio(h)
    override fun thumb(ctx: Context, uri: Uri) = Mcraw.thumb(ctx, uri)
}

/** A picker card's preview made from a [RawLib]: the middle frame, each 2×2 block one pixel, white balance, a plain gamma. */
internal object RawThumb {
    fun of(lib: RawLib, ctx: Context, uri: Uri): Mcraw.Thumb? {
        val s = lib.openSource(ctx, uri) ?: return null
        return s.use { src ->
            runCatching {
                val info = org.json.JSONObject(lib.info(src.h))
                val times = info.getJSONArray("frames")
                val n = times.length()
                val ff = info.getJSONObject("firstFrame")
                val w = ff.getInt("width"); val hh = ff.getInt("height")
                val c = info.getJSONObject("container")
                val secs = if (n > 1) (times.getLong(n - 1) - times.getLong(0)) / 1e9 * n / (n - 1) else 0.0
                val fps = if (n > 1 && secs > 0) n / secs else 30.0
                val buf = ByteBuffer.allocateDirect(w * hh * 2).order(java.nio.ByteOrder.nativeOrder())
                val meta = lib.decodeTo(src.h, n / 2, buf)?.let { org.json.JSONObject(it) }
                val bmp = meta?.let { m ->
                    val sb = buf.asShortBuffer()
                    val blk = m.optJSONArray("dynamicBlackLevel") ?: c.optJSONArray("blackLevel")
                    val white = m.optDouble("dynamicWhiteLevel", c.optDouble("whiteLevel", 1023.0))
                    val ns = m.optJSONArray("asShotNeutral")
                    val neutral = DoubleArray(3) { ns?.optDouble(it, 1.0) ?: 1.0 }
                    val pat = c.optString("sensorArrangment", "rggb")
                    val pw = 320; val ph = (pw.toLong() * hh / w).toInt().coerceAtLeast(1)
                    val px = IntArray(pw * ph)
                    val rgb = DoubleArray(3)
                    for (y in 0 until ph) for (x in 0 until pw) {
                        val bx = (x * (w / 2) / pw) * 2; val by = (y * (hh / 2) / ph) * 2
                        rgb.fill(0.0)
                        for (k in 0 until 4) {
                            val black = blk?.optDouble(k, 0.0) ?: 0.0
                            val v = ((sb.get((by + k / 2) * w + bx + k % 2).toInt() and 0xFFFF) - black) / (white - black)
                            when (pat[k]) { 'r' -> rgb[0] += v; 'b' -> rgb[2] += v; else -> rgb[1] += v / 2 }
                        }
                        var col = 0xFF shl 24
                        for (i in 0..2) col = col or ((Math.pow((rgb[i] / neutral[i] * 4).coerceIn(0.0, 1.0), 1 / 2.2) * 255).toInt() shl (16 - 8 * i))
                        px[y * pw + x] = col
                    }
                    android.graphics.Bitmap.createBitmap(px, pw, ph, android.graphics.Bitmap.Config.ARGB_8888)
                }
                Mcraw.Thumb(bmp, w, hh, fps, secs, Mcraw.rotationOf(c, ff))
            }.getOrNull()
        }
    }
}
