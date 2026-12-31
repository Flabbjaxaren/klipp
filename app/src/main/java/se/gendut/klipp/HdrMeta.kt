package se.gendut.klipp

import android.content.Context
import android.media.MediaExtractor
import android.net.Uri
import java.nio.ByteBuffer

/**
 * HDR10's static metadata – the mastering display (SMPTE ST 2086) and the light levels (CTA-861.3 MaxCLL,
 * MaxFALL) – read from the file itself: the 'mdcv'/'clli' boxes of an MP4/MOV video track, else the SEI messages
 * (137, 144) of the first HEVC frame. Android's extractor reads neither (only a decoder reports them), so the Clip
 * details had none for a file that has them.
 */
object HdrMeta {
    /** [primaries]: G, B, R and white point x/y in 0.00002 units; luminance in nits. */
    class Static(val primaries: IntArray?, val maxNits: Double?, val minNits: Double?, val maxCll: Int?, val maxFall: Int?) {
        val gamut: String? get() = primaries?.let { p ->
            fun near(from: Int, vararg q: Int) = p.size >= from + q.size &&
                q.indices.all { kotlin.math.abs(p[from + it] - q[it]) <= 50 }
            when {
                near(0, 8500, 39850, 6550, 2300, 35400, 14600) -> "BT.2020"
                near(0, 15000, 30000, 7500, 3000, 32000, 16500) -> "BT.709"
                near(0, 13250, 34500, 7500, 3000, 34000, 16000) ->
                    if (near(6, 15635, 16450)) "Display P3 (DCI-P3 D65)" else "P3"
                else -> null
            }
        }
    }

    /** Blocking. Null when the file has neither. */
    fun read(c: Context, uri: Uri): Static? = runCatching { fromBoxes(c, uri) }.getOrNull() ?: runCatching { fromSei(c, uri) }.getOrNull()

    // (the stream owns the descriptor and closes it once)
    private fun fromBoxes(c: Context, uri: Uri): Static? = c.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
        android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins -> val ch = ins.channel
            // the top-level boxes, to the movie box (at the front or the end)
            var at = 0L; val size = ch.size(); val h = ByteBuffer.allocate(16)
            while (at + 8 <= size) {
                h.clear(); ch.read(h, at); h.flip()
                var len = h.int.toLong() and 0xffffffffL; val type = ByteArray(4).also { h.get(it) }
                if (len == 1L && h.remaining() >= 8) len = h.long
                if (len == 0L) len = size - at
                if (len < 8) return@use null
                if (String(type, Charsets.ISO_8859_1) == "moov") {
                    if (len > 32L shl 20) return@use null
                    val m = ByteBuffer.allocate(len.toInt()); ch.read(m, at); return@use boxes(m.array())
                }
                at += len
            }
            null
        }
    }

    /** Finds 'mdcv' and 'clli' anywhere in [moov]. */
    internal fun boxes(moov: ByteArray): Static? {
        fun find(t: String, payload: Int): Int {
            val k = t.toByteArray(Charsets.ISO_8859_1)
            for (i in 4..moov.size - 4 - payload) {
                if (moov[i] == k[0] && moov[i + 1] == k[1] && moov[i + 2] == k[2] && moov[i + 3] == k[3] && u32(moov, i - 4) >= 8 + payload) return i + 4
            }
            return -1
        }
        val md = find("mdcv", 24); val cl = find("clli", 4)
        if (md < 0 && cl < 0) return null
        return build(if (md >= 0) moov.copyOfRange(md, md + 24) else null, if (cl >= 0) moov.copyOfRange(cl, cl + 4) else null)
    }

    private fun fromSei(c: Context, uri: Uri): Static? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(c, uri, null)
            val t = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(android.media.MediaFormat.KEY_MIME) == "video/hevc" } ?: return null
            ex.selectTrack(t)
            val b = ByteBuffer.allocate(8 shl 20)
            val n = ex.readSampleData(b, 0); if (n <= 0) return null
            return sei(ByteArray(n).also { b.get(it, 0, n) })
        } finally { ex.release() }
    }

    /** The HEVC SEI 137/144 of one access unit (start codes or 4-byte lengths). */
    internal fun sei(au: ByteArray): Static? {
        var md: ByteArray? = null; var cl: ByteArray? = null
        for (nal in nals(au)) {
            if (nal.size < 3 || (nal[0].toInt() shr 1 and 0x3f) != 39) continue
            val r = unescape(nal, 2); var i = 0
            while (i < r.size && !((r[i].toInt() and 0xff) == 0x80 && i == r.size - 1)) {
                var type = 0; while (i < r.size && r[i].toInt() and 0xff == 0xff) { type += 255; i++ }; if (i >= r.size) break; type += r[i++].toInt() and 0xff
                var len = 0; while (i < r.size && r[i].toInt() and 0xff == 0xff) { len += 255; i++ }; if (i >= r.size) break; len += r[i++].toInt() and 0xff
                if (i + len > r.size) break
                if (type == 137 && len >= 24) md = r.copyOfRange(i, i + 24)
                if (type == 144 && len >= 4) cl = r.copyOfRange(i, i + 4)
                i += len
            }
        }
        return if (md == null && cl == null) null else build(md, cl)
    }

    private fun build(md: ByteArray?, cl: ByteArray?) = Static(
        md?.let { m -> IntArray(8) { u16(m, it * 2) } },
        md?.let { u32(it, 16) / 10000.0 }, md?.let { u32(it, 20) / 10000.0 },
        cl?.let { u16(it, 0) }?.takeIf { it > 0 }, cl?.let { u16(it, 2) }?.takeIf { it > 0 })

    private fun nals(au: ByteArray): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        val annexB = au.size > 4 && au[0].toInt() == 0 && au[1].toInt() == 0 && (au[2].toInt() == 1 || (au[2].toInt() == 0 && au[3].toInt() == 1))
        if (annexB) {
            val starts = ArrayList<Int>(); var i = 0
            while (i + 3 <= au.size) { if (au[i].toInt() == 0 && au[i + 1].toInt() == 0 && au[i + 2].toInt() == 1) { starts += i + 3; i += 3 } else i++ }
            for ((k, s) in starts.withIndex()) {
                var e = if (k + 1 < starts.size) starts[k + 1] - 3 else au.size
                while (e > s && au[e - 1].toInt() == 0) e--
                out += au.copyOfRange(s, e)
            }
        } else {
            var i = 0
            while (i + 4 <= au.size) { val l = u32(au, i).toInt(); if (l <= 0 || i + 4 + l > au.size) break; out += au.copyOfRange(i + 4, i + 4 + l); i += 4 + l }
        }
        return out
    }

    private fun unescape(b: ByteArray, from: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream(b.size); var zeros = 0
        for (i in from until b.size) {
            val v = b[i].toInt() and 0xff
            if (zeros >= 2 && v == 3) { zeros = 0; continue }
            o.write(v); zeros = if (v == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    private fun u16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff shl 8) or (b[i + 1].toInt() and 0xff)
    private fun u32(b: ByteArray, i: Int) = ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)
}
