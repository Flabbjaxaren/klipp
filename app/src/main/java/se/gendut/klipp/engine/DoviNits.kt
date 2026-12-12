package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.pow

/**
 * The brightness a Dolby Vision clip says it holds, frame by frame - the L1 metadata (darkest, brightest and
 * average of the picture, in nits) in each frame's RPU, and the mastering display's range. The Xiaomi 17 Ultra writes it per
 * frame (a walk from a dark room into the sun rose from 166 to 974 nits). Read from the file; Klipp's own Dolby Vision
 * export works its metadata out again from the edited frames. The RPU's syntax as dovi_tool (quietvoid, MIT) reads it.
 */
object DoviNits {
    /**
     * A clip's brightness at a glance: its brightest frame and the range of its averages, in nits; [every] = 1: every
     * frame read, n: one frame in n (long clips).
     */
    class Summary(val peak: Int, val avgLow: Int, val avgHigh: Int, val masterMax: Int, val frames: Int, val every: Int = 1)

    /**
     * Every frame's L1 (one in n for a clip longer than about 3600 frames; at most 15 s of reading), without decoding.
     * Null when there's no Dolby Vision. Cached. Call off the main thread.
     */
    fun summary(ctx: Context, uri: Uri): Summary? {
        cache["s:$uri"]?.let { return it as? Summary }
        log("Dolby Vision nits of ${uri.lastPathSegment}: reading the frames")
        val r = runCatching { readKeys(ctx, uri) }.onFailure { log("Dolby Vision nits of ${uri.lastPathSegment}: ${it.javaClass.simpleName}: ${it.message}") }.getOrNull()
        cache["s:$uri"] = r ?: NONE
        r?.let { log("Dolby Vision nits of ${uri.lastPathSegment}: peak ${it.peak}, average ${it.avgLow}–${it.avgHigh} (${it.frames} frames, 1 in ${it.every})") }
        return r
    }

    private fun readKeys(ctx: Context, uri: Uri): Summary? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, uri, null)
            val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true } ?: return null
            ex.selectTrack(track)
            var buf = ByteBuffer.allocate(8 shl 20)
            var peak = 0f; var lo = Float.MAX_VALUE; var hi = 0f; var master = 0f; var n = 0; var tries = 0
            // every frame's RPU (no decoding, only the samples read); a long clip one frame in [every], at most ~3600 read (about 1 s per 800 on the 17 Ultra)
            val f = ex.getTrackFormat(track)
            val durUs = if (f.containsKey(MediaFormat.KEY_DURATION)) f.getLong(MediaFormat.KEY_DURATION) else 0L
            val fps = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull() ?: runCatching { f.getFloat(MediaFormat.KEY_FRAME_RATE).toDouble() }.getOrNull() ?: 30.0
            val every = kotlin.math.max(1, kotlin.math.ceil(durUs / 1e6 * fps / 3600.0).toInt())
            val until = android.os.SystemClock.elapsedRealtime() + 15_000
            var index = 0
            ex.seekTo(0, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            while (ex.sampleTime >= 0 && android.os.SystemClock.elapsedRealtime() < until) {
                if (index++ % every != 0) { ex.advance(); continue }
                tries++
                val size = try { ex.readSampleData(buf, 0) } catch (e: IllegalArgumentException) { buf = ByteBuffer.allocate(buf.capacity() * 2); index--; tries--; continue }
                if (size < 0) break
                val rpu = rpuIn(buf, size)
                val l1 = rpu?.l1
                if (l1 == null) {
                    if (n == 0 && tries >= 3) {
                        log("Dolby Vision nits of ${uri.lastPathSegment}: no L1 (${ex.getTrackFormat(track).getString(MediaFormat.KEY_MIME)}, " +
                            "units ${nalTypes(buf, size)}, size $size, rpu ${rpu != null}, why ${why})")
                        return null
                    }
                }
                else {
                    n++; master = nits(rpu.srcMaxPq)
                    peak = max(peak, nits(l1[1])); val a = nits(l1[2]); lo = kotlin.math.min(lo, a); hi = max(hi, a)
                }
                ex.advance()
            }
            if (n == 0) { log("Dolby Vision nits of ${uri.lastPathSegment}: nothing read ($tries tries, why $why)"); return null }
            return Summary(peak.toInt(), lo.toInt(), hi.toInt(), master.toInt(), n, every)
        } finally { ex.release() }
    }

    /** One frame's RPU as read: the mastering range (PQ code values) and L1 (PQ), or null without L1. */
    class Rpu(val profile: Int, val srcMinPq: Int, val srcMaxPq: Int, val l1: IntArray?)

    private val cache = ConcurrentHashMap<String, Any>()
    private val NONE = Any()


    @Volatile private var why = ""

    /**
     * The RPU among a sample's NAL units. MediaExtractor hands HEVC samples over with start codes (00 00 01), as the
     * decoder takes them - not with the MP4's 4-byte lengths - so both are read.
     */
    private fun rpuIn(b: ByteBuffer, size: Int): Rpu? {
        val a = ByteArray(size).also { b.position(0); b.get(it, 0, size) }
        for ((s0, e0) in units(a)) {
            if (e0 - s0 > 2 && (a[s0].toInt() shr 1) and 0x3f == 62) {
                val nal = a.copyOfRange(s0, e0)
                return runCatching { parse(nal) }.onFailure { why = "${it.javaClass.simpleName} ${it.message}" }.getOrNull()
                    .also { if (it == null && why.isEmpty()) why = "parse null, rpu ${nal.size} B ${nal.take(8).joinToString("") { x -> "%02x".format(x) }}" }
            }
        }
        return null
    }

    /** The NAL units of a sample: [from, to) of each - start codes, else 4-byte lengths. */
    internal fun units(a: ByteArray): List<Pair<Int, Int>> {
        val n = a.size
        val startCodes = n > 3 && a[0].toInt() == 0 && a[1].toInt() == 0 && (a[2].toInt() == 1 || (a[2].toInt() == 0 && a[3].toInt() == 1))
        val out = ArrayList<Pair<Int, Int>>()
        if (startCodes) {
            var i = 0; var start = -1
            while (i + 2 < n) {
                if (a[i].toInt() == 0 && a[i + 1].toInt() == 0 && a[i + 2].toInt() == 1) {
                    if (start >= 0) { var e = i; while (e > start && a[e - 1].toInt() == 0) e--; out += start to e }
                    start = i + 3; i += 3
                } else i++
            }
            if (start in 0 until n) out += start to n
        } else {
            var p = 0
            while (p + 4 < n) {
                val len = ((a[p].toInt() and 0xff) shl 24) or ((a[p + 1].toInt() and 0xff) shl 16) or ((a[p + 2].toInt() and 0xff) shl 8) or (a[p + 3].toInt() and 0xff)
                if (len <= 0 || p + 4 + len > n) break
                out += (p + 4) to (p + 4 + len); p += 4 + len
            }
        }
        return out
    }

    private fun nalTypes(b: ByteBuffer, size: Int): String {
        val a = ByteArray(size).also { for (i in 0 until size) it[i] = b.get(i) }
        return units(a).take(12).joinToString(",") { ((a[it.first].toInt() shr 1) and 0x3f).toString() }
    }

    /** One RPU NAL unit (its 2-byte header included, emulation prevention bytes still in). */
    fun parse(nal: ByteArray): Rpu? {
        val r = Bits(unescape(nal, 2))
        if (r.u(8) != 0x19) return null
        val type = r.u(6); val fmt = r.u(11)
        if (type != 2) return null
        val profile = r.u(4); r.u(4)
        var denom = 0; var blBits = 10; var noResidual = true; var cdt = 0
        if (r.u(1) == 1) {
            r.u(1); cdt = r.u(2); if (cdt == 0) denom = r.ue()
            r.u(2); r.u(1)
            if (fmt and 0x700 == 0) {
                blBits = r.ue() + 8; r.ue(); r.ue(); r.u(1); r.u(3); r.u(1); noResidual = r.u(1) == 1
            }
        }
        val dm = r.u(1) == 1
        if (r.u(1) == 1) r.ue() else {
            r.ue(); r.ue(); r.ue()
            // (each component's pivot count, then its pivots)
            val pivots = IntArray(3)
            for (c in 0 until 3) { pivots[c] = r.ue() + 2; repeat(pivots[c]) { r.u(blBits) } }
            if (fmt and 0x700 == 0 && !noResidual) return null
            r.ue(); r.ue()
            fun coef() { if (cdt == 0) { r.se(); r.u(denom) } else r.u(32) }
            for (c in 0 until 3) repeat(pivots[c] - 1) {
                when (r.ue()) {
                    0 -> { val order = r.ue(); if (order == 0 && r.u(1) == 1) return null; repeat(order + 2) { coef() } }
                    1 -> { val order = r.u(2); coef(); repeat((order + 1) * 7) { coef() } }
                    else -> return null
                }
            }
        }
        if (!dm) return Rpu(profile, 0, 0, null)
        r.ue(); r.ue(); r.ue()
        r.skip(9 * 16 + 3 * 32 + 9 * 16 + 16 + 16 + 16 + 32 + 5 + 2 + 2 + 2)
        val srcMin = r.u(12); val srcMax = r.u(12); r.u(10)
        val blocks = r.ue()
        if (blocks > 0) r.align()
        var l1: IntArray? = null
        repeat(blocks) {
            val len = r.ue(); val level = r.u(8); val start = r.pos
            if (level == 1) l1 = intArrayOf(r.u(12), r.u(12), r.u(12))
            r.pos = start + len * 8
        }
        return Rpu(profile, srcMin, srcMax, l1)
    }

    /** A 12-bit PQ code value (0…4095) as nits. */
    fun nits(pq: Int): Float {
        val m1 = 2610.0 / 16384; val m2 = 2523.0 / 4096 * 128; val c1 = 3424.0 / 4096; val c2 = 2413.0 / 4096 * 32; val c3 = 2392.0 / 4096 * 32
        val e = (pq / 4095.0).pow(1 / m2)
        return (10000 * (max(e - c1, 0.0) / (c2 - c3 * e)).pow(1 / m1)).toFloat()
    }

    private fun unescape(n: ByteArray, from: Int): ByteArray {
        val o = java.io.ByteArrayOutputStream(n.size); var zeros = 0
        for (i in from until n.size) {
            val c = n[i].toInt() and 0xff
            if (zeros >= 2 && c == 3) { zeros = 0; continue }
            o.write(c); zeros = if (c == 0) zeros + 1 else 0
        }
        return o.toByteArray()
    }

    private class Bits(val b: ByteArray) {
        var pos = 0
        fun u(n: Int): Int { var v = 0; repeat(n) { v = (v shl 1) or ((b[pos shr 3].toInt() shr (7 - (pos and 7))) and 1); pos++ }; return v }
        fun skip(n: Int) { pos += n }
        fun ue(): Int { var z = 0; while (u(1) == 0) z++; return (1 shl z) - 1 + u(z) }
        fun se(): Int { val k = ue(); return if (k and 1 == 1) (k + 1) / 2 else -(k / 2) }
        fun align() { while (pos and 7 != 0) pos++ }
    }

    private fun log(s: String) = runCatching { se.gendut.klipp.CrashReport.note(s) }
}
