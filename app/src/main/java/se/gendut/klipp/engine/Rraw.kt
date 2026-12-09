package se.gendut.klipp.engine

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap

/**
 * Rawr's RAW video (.rraw, recorded by the Rawr 17U fork, utalpt/rawr) – CinemaDNG's frames (lossless JPEG tiles) in
 * one file with the sound and each frame's levels and white balance, instead of a folder of DNGs. Read by
 * src/main/cpp/rraw_jni.cpp and developed on the GPU like MotionCam RAW (McrawConvert): the header's colour matrices
 * and CFA, each frame's own black, white and as-shot neutral (its META record), the turn the phone was held at.
 * The file has no lens shading maps (none are applied).
 */
internal object Rraw : RawLib {
    private val loadError: Throwable? = runCatching { System.loadLibrary("klipp_raw") }.exceptionOrNull()
    override val available get() = loadError == null

    @JvmStatic private external fun nativeOpen(fd: Int): Long
    @JvmStatic private external fun nativeClose(h: Long)
    @JvmStatic private external fun nativeHeader(h: Long): String
    @JvmStatic private external fun nativeFrames(h: Long): LongArray?
    @JvmStatic private external fun nativeMetas(h: Long): DoubleArray?
    @JvmStatic private external fun nativeDecodeTo(h: Long, index: Int, out: ByteBuffer): String?
    @JvmStatic private external fun nativeAudio(h: Long, t0: LongArray): ShortArray?
    @JvmStatic private external fun nativeAudioBlocks(h: Long): LongArray?

    /** What an open file is: the info JSON (MotionCam's keys), its frames' times and the per-frame levels. */
    private class Open(val info: String, val times: LongArray, val cfa: String, val metas: DoubleArray, val neutral: JSONArray)
    private val open = ConcurrentHashMap<Long, Open>()

    override val heavyFrames get() = true

    override fun openSource(ctx: Context, uri: Uri): RawSource? {
        if (!available) return null
        val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        // (the reader keeps the descriptor: frames are read from it when asked for)
        val h = open(pfd.fd)
        if (h == 0L) { pfd.close(); return null }
        return RawSource(h) { close(h); runCatching { pfd.close() } }
    }

    private fun cfaName(c: Int) = when (c) { 1 -> "grbg"; 2 -> "gbrg"; 3 -> "bggr"; else -> "rggb" }

    private fun open(fd: Int): Long {
        if (!available) return 0
        val h = runCatching { nativeOpen(fd) }.getOrDefault(0L)
        if (h == 0L) return 0
        try {
            val head = JSONObject(nativeHeader(h))
            val cam = head.optJSONObject("camera") ?: JSONObject()
            val fr = nativeFrames(h) ?: error("no frames")
            val n = fr.size / 3
            val times = LongArray(n) { fr[it * 3] }
            val cfa = cfaName(cam.optInt("cfa", 0))
            val container = JSONObject()
                .put("blackLevel", cam.optJSONArray("blackLevelPattern") ?: JSONArray(listOf(0, 0, 0, 0)))
                .put("whiteLevel", cam.optDouble("whiteLevel", 1023.0))
                .put("sensorArrangment", cfa)
                // the turn Rawr recorded (the phone as it was held): Mcraw.rotationOf reads it with orientation 0
                .put("sensorOrientation", head.optInt("rotationDegrees", 0))
            for ((from, to) in listOf("colorMatrix1" to "colorMatrix1", "colorMatrix2" to "colorMatrix2", "forwardMatrix1" to "forwardMatrix1",
                    "forwardMatrix2" to "forwardMatrix2", "calibration1" to "calibrationMatrix1", "calibration2" to "calibrationMatrix2"))
                cam.optJSONArray(from)?.takeIf { it.length() == 9 }?.let { container.put(to, it) }
            val metas = nativeMetas(h) ?: DoubleArray(0)
            val neutral = metaFor(metas, times[0])?.let { JSONArray(listOf(metas[it + 6], metas[it + 7], metas[it + 8])) }
                ?: head.optJSONArray("asShotNeutral") ?: JSONArray(listOf(1, 1, 1))
            val audio = head.optJSONObject("audio")
            val info = JSONObject().put("container", container).put("frames", JSONArray(times.toList()))
                .put("firstFrame", JSONObject().put("width", fr[1]).put("height", fr[2]).put("asShotNeutral", neutral).put("orientation", 0))
                .put("audioRate", audio?.optInt("rate", 0) ?: 0).put("audioChannels", audio?.optInt("channels", 0) ?: 0)
                .put("rraw", JSONObject().put("fps", head.optInt("fps", 30)).put("device", head.optString("device")).put("mode", head.optString("videoMode")))
            open[h] = Open(info.toString(), times, cfa, metas, neutral)
            return h
        } catch (e: Throwable) {
            android.util.Log.e("KlippRraw", "open", e)
            runCatching { nativeClose(h) }
            return 0
        }
    }

    /** The META record (index into [metas], 10 values each) nearest the frame time [ts] (it may come before or after the frame). */
    private fun metaFor(metas: DoubleArray, ts: Long): Int? {
        var best = -1; var bestD = Double.MAX_VALUE
        var i = 0
        while (i + 10 <= metas.size) {
            val d = Math.abs(metas[i] - ts)
            if (d < bestD) { bestD = d; best = i }
            i += 10
        }
        // more than half a frame away (at 24 fps or faster): not this frame's
        return best.takeIf { it >= 0 && bestD < 25e6 }
    }

    private fun close(h: Long) { open.remove(h); runCatching { nativeClose(h) } }
    override fun info(h: Long): String = open[h]?.info ?: error("RRAW not open")

    override fun decodeTo(h: Long, index: Int, out: ByteBuffer): String? {
        val o = open[h] ?: return null
        val err = runCatching { nativeDecodeTo(h, index, out) }.getOrElse { it.message ?: "decode" }
        if (err != null) { android.util.Log.e("KlippRraw", "frame $index: $err"); return null }
        val m = JSONObject()
        metaFor(o.metas, o.times[index])?.let { i ->
            val mm = o.metas
            // META gives black as R, Gr, Gb, B; the develop wants the CFA's own order (2x2, row by row)
            val byColour = mapOf("r" to mm[i + 1], "gr" to mm[i + 2], "gb" to mm[i + 3], "b" to mm[i + 4])
            val order = when (o.cfa) {
                "bggr" -> listOf("b", "gb", "gr", "r")
                "grbg" -> listOf("gr", "r", "b", "gb")
                "gbrg" -> listOf("gb", "b", "r", "gr")
                else -> listOf("r", "gr", "gb", "b")
            }
            m.put("dynamicBlackLevel", JSONArray(order.map { byColour.getValue(it) }))
            m.put("dynamicWhiteLevel", mm[i + 5])
            if (mm[i + 6] > 0 && mm[i + 7] > 0 && mm[i + 8] > 0) m.put("asShotNeutral", JSONArray(listOf(mm[i + 6], mm[i + 7], mm[i + 8])))
            m.put("iso", mm[i + 9].toInt())
        }
        if (!m.has("asShotNeutral")) m.put("asShotNeutral", o.neutral)
        return m.toString()
    }

    override fun audio(h: Long): Pair<ShortArray, Long>? {
        val t0 = LongArray(1)
        val pcm = runCatching { nativeAudio(h, t0) }.getOrNull() ?: return null
        if (pcm.isEmpty()) return null
        // the AUDI blocks where their times put them (a block the recorder dropped leaves its silence, A15-F18)
        val info = open[h]?.info?.let { JSONObject(it) } ?: return pcm to t0[0]
        val blocks = runCatching { nativeAudioBlocks(h) }.getOrNull() ?: return pcm to t0[0]
        return RawSound.place(pcm, blocks, info.optInt("audioRate"), info.optInt("audioChannels")) to t0[0]
    }

    /** A picker card's preview (the middle frame, each 2×2 block one pixel, white balance and a plain gamma) and what the clip is. */
    override fun thumb(ctx: Context, uri: Uri): Mcraw.Thumb? {
        val pfd = runCatching { ctx.contentResolver.openFileDescriptor(uri, "r") }.getOrNull() ?: return null
        try {
            val h = open(pfd.fd)
            if (h == 0L) return null
            try {
                val info = JSONObject(info(h))
                val times = info.getJSONArray("frames")
                val n = times.length()
                val ff = info.getJSONObject("firstFrame")
                val w = ff.getInt("width"); val hh = ff.getInt("height")
                val c = info.getJSONObject("container")
                val secs = if (n > 1) (times.getLong(n - 1) - times.getLong(0)) / 1e9 * n / (n - 1) else 0.0
                val fps = if (n > 1 && secs > 0) n / secs else info.getJSONObject("rraw").optDouble("fps", 30.0)
                val buf = ByteBuffer.allocateDirect(w * hh * 2).order(ByteOrder.nativeOrder())
                val meta = decodeTo(h, n / 2, buf)?.let { JSONObject(it) }
                var bmp: Bitmap? = null
                if (meta != null) {
                    val sb = buf.asShortBuffer()
                    val blk = meta.optJSONArray("dynamicBlackLevel") ?: c.getJSONArray("blackLevel")
                    val white = meta.optDouble("dynamicWhiteLevel", c.optDouble("whiteLevel", 1023.0))
                    val ns = meta.optJSONArray("asShotNeutral")
                    val neutral = DoubleArray(3) { ns?.optDouble(it, 1.0) ?: 1.0 }
                    val pat = c.optString("sensorArrangment", "rggb")
                    val pw = 320; val ph = (pw.toLong() * hh / w).toInt().coerceAtLeast(1)
                    val px = IntArray(pw * ph)
                    val rgb = DoubleArray(3)
                    for (y in 0 until ph) for (x in 0 until pw) {
                        val bx = (x * (w / 2) / pw) * 2; val by = (y * (hh / 2) / ph) * 2
                        rgb.fill(0.0)
                        for (k in 0 until 4) {
                            val black = blk.optDouble(k, 0.0)
                            val v = ((sb.get((by + k / 2) * w + bx + k % 2).toInt() and 0xFFFF) - black) / (white - black)
                            when (pat[k]) { 'r' -> rgb[0] += v; 'b' -> rgb[2] += v; else -> rgb[1] += v / 2 }
                        }
                        var col = 0xFF shl 24
                        for (i in 0..2) {
                            val l = (rgb[i] / neutral[i] * 4).coerceIn(0.0, 1.0)
                            col = col or ((Math.pow(l, 1 / 2.2) * 255).toInt() shl (16 - 8 * i))
                        }
                        px[y * pw + x] = col
                    }
                    bmp = Bitmap.createBitmap(px, pw, ph, Bitmap.Config.ARGB_8888)
                }
                val rot = Mcraw.rotationOf(c, ff)
                return Mcraw.Thumb(bmp, w, hh, fps, secs, rot)
            } finally { close(h) }
        } catch (_: Throwable) {
            return null
        } finally { pfd.close() }
    }
}
