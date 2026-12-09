package se.gendut.klipp.engine

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.Inflater

/**
 * A freeze frame's picture on disk (see [FrameHolds]): the video chain's own code values, as the moving clip carries them
 * through the effects – 16 bits per value over [LO]..[HI], so a camera's super-whites and sub-blacks and the colours a
 * file's YUV gives outside 0..1 (down to −1.15 and up to 2.17, see [LO]) are kept, at far finer steps than 10-bit video
 * (4/65535 ≈ 0.00006 against 1/876). The container is a 16-bit RGBA PNG with a private chunk ([CHUNK]) that
 * holds the mapping and where the values came from; whatever shows it reads it with [decode] – never as an ordinary
 * image, which would see the mapped values (a washed-out picture) – into half floats: the bitmap the chain uploads as a
 * floating-point texture then holds the same values, at the same precision, as the chain's own textures (RGBA16F) hold
 * the moving frame's. Nothing here is 8-bit and nothing is clamped to 0..1.
 *
 * Plain JVM code (no Android classes): the tests run the encoding and decoding as they are.
 */
object HoldImage {
    /**
     * The code values the 16 bits cover: every value the freeze frame's read can be given (A15-F23). The chain samples a
     * file's YUV unclamped ([androidx.media3.effect.KlippYuv]): over every code of 8- and 10-bit video, limited or full
     * range, BT.601/709/2020, that is −1.148 (Y and Cb at 0, BT.2020: −0.073 − 1.881 · 0.571) to 2.168 (both at their
     * top: 1.095 + 1.881 · 0.570; BT.709 2.14). A file kept with headroom ([Headroom]: a proxy, a reversed clip) gives
     * them back ×1.16 − 0.07 – at the very worst −1.40 to 2.45. Version 3 ([FrameHolds.VERSION]) stored −1..2 and cut
     * the brightest saturated blues and the darkest; a picture's header says its own range ([Info]), so one stored over
     * another range is read right.
     */
    const val LO = -1.5f
    const val HI = 2.5f

    /** The private chunk (ancillary, private, not safe to copy: an editor that changes the picture must drop it). */
    const val CHUNK = "klFH"
    private const val FORMAT = 1

    /** Taken through the video chain playback uses (the clip's own matrix, unclamped, floating point). */
    const val FROM_CHAIN = 1
    /** An HDR clip's frame, tone-mapped to SDR the way the preview and an SDR export tone-map it ([Info.toneMap]). */
    const val TONE_MAPPED = 2
    /** From the proxy (a quick picture for the preview – never the export's). */
    const val FROM_PROXY = 4
    /** From Android's frame grabber (8-bit values, clamped): only where the video chain failed. */
    const val FROM_GRABBER = 8

    /**
     * What a stored picture holds: its size, [flags] (FROM_*), the HDR tone mapping ([toneMap], Composition.HDR_MODE_*,
     * with [TONE_MAPPED]) and the values' mapping [lo]..[hi].
     */
    data class Info(val width: Int, val height: Int, val flags: Int = FROM_CHAIN, val toneMap: Int = 0, val lo: Float = LO, val hi: Float = HI) {
        fun has(flag: Int) = flags and flag != 0
    }

    /** The 16-bit sample of code value [v]. */
    fun sample(v: Float, lo: Float = LO, hi: Float = HI): Int {
        val x = ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
        return Math.round(x * 65535f).coerceIn(0, 65535)
    }

    /** The code value of 16-bit sample [u]. */
    fun value(u: Int, lo: Float = LO, hi: Float = HI): Float = lo + u / 65535f * (hi - lo)

    // ------------------------------------------------------------------------------------------- writing

    /**
     * Writes the picture: [row] fills one row's samples (RGBA, 0..65535, 4 per pixel), top row first. The rows are
     * compressed as they come – only one row is held at a time (a 4K frame in floats is 64 MB).
     */
    fun write(out: OutputStream, info: Info, row: (y: Int, dst: IntArray) -> Unit) {
        val w = info.width; val h = info.height
        require(w > 0 && h > 0) { "no picture" }
        out.write(SIGNATURE)
        chunk(out, "IHDR", ByteBuffer.allocate(13).order(ByteOrder.BIG_ENDIAN).putInt(w).putInt(h)
            .put(16).put(6).put(0).put(0).put(0).array())
        chunk(out, CHUNK, ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .put(FORMAT.toByte()).put(info.flags.toByte()).put(info.toneMap.toByte()).put(0).putFloat(info.lo).putFloat(info.hi).array())
        val stride = w * 8
        val samples = IntArray(w * 4)
        val line = ByteArray(stride + 1)
        val deflater = Deflater(Deflater.BEST_SPEED)
        val idat = ByteArrayOutputStream(1 shl 16)
        val buf = ByteArray(1 shl 16)
        fun drain(finish: Boolean) {
            while (true) {
                val n = deflater.deflate(buf)
                if (n > 0) idat.write(buf, 0, n)
                if (idat.size() >= 1 shl 16) { chunk(out, "IDAT", idat.toByteArray()); idat.reset() }
                if (n == 0 && (if (finish) deflater.finished() else deflater.needsInput())) break
            }
        }
        try {
            for (y in 0 until h) {
                row(y, samples)
                // filter "Sub" (1): each byte less the byte one pixel (8 bytes) before – a picture's high bytes repeat
                line[0] = 1
                for (i in 0 until w * 4) {
                    val u = samples[i].coerceIn(0, 65535)
                    line[1 + i * 2] = (u ushr 8).toByte()
                    line[2 + i * 2] = u.toByte()
                }
                for (i in stride downTo 9) line[i] = (line[i] - line[i - 8]).toByte()
                deflater.setInput(line)
                drain(false)
            }
            deflater.finish()
            drain(true)
            if (idat.size() > 0) chunk(out, "IDAT", idat.toByteArray())
        } finally {
            deflater.end()
        }
        chunk(out, "IEND", ByteArray(0))
        out.flush()
    }

    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun chunk(out: OutputStream, type: String, data: ByteArray) {
        val t = type.toByteArray(Charsets.US_ASCII)
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(data.size).array())
        out.write(t)
        out.write(data)
        val crc = CRC32().apply { update(t); update(data) }
        out.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(crc.value.toInt()).array())
    }

    // ------------------------------------------------------------------------------------------- reading

    /** The picture's [Info], or null if [bytes] is not such a picture (any other image: an ordinary decoder reads it). */
    fun info(bytes: ByteArray, length: Int = bytes.size): Info? {
        if (length < 8 + 25 || (0 until 8).any { bytes[it] != SIGNATURE[it] }) return null
        var p = 8
        var w = 0; var h = 0; var ok = false
        while (p + 8 <= length) {
            val len = readInt(bytes, p)
            val type = String(bytes, p + 4, 4, Charsets.US_ASCII)
            val d = p + 8
            if (len < 0 || d + len > length) return null
            when (type) {
                "IHDR" -> {
                    w = readInt(bytes, d); h = readInt(bytes, d + 4)
                    // 16 bits, RGBA, not interlaced
                    ok = len >= 13 && bytes[d + 8].toInt() == 16 && bytes[d + 9].toInt() == 6 && bytes[d + 12].toInt() == 0
                }
                CHUNK -> {
                    if (!ok || len < 12 || bytes[d].toInt() != FORMAT || w <= 0 || h <= 0) return null
                    val b = ByteBuffer.wrap(bytes, d + 4, 8).order(ByteOrder.BIG_ENDIAN)
                    val lo = b.float; val hi = b.float
                    if (!(hi > lo)) return null
                    return Info(w, h, bytes[d + 1].toInt() and 255, bytes[d + 2].toInt() and 255, lo, hi)
                }
                "IDAT", "IEND" -> return null
            }
            p = d + len + 4
        }
        return null
    }

    /** [info] of a file's first bytes. */
    fun info(input: InputStream): Info? {
        val head = ByteArray(256)
        var n = 0
        while (n < head.size) { val r = input.read(head, n, head.size - n); if (r <= 0) break; n += r }
        return info(head, n)
    }

    private fun readInt(b: ByteArray, p: Int): Int =
        ((b[p].toInt() and 255) shl 24) or ((b[p + 1].toInt() and 255) shl 16) or ((b[p + 2].toInt() and 255) shl 8) or (b[p + 3].toInt() and 255)

    /**
     * A decoded picture: RGBA half floats in the layout of an RGBA_F16 bitmap (native byte order, premultiplied – a
     * freeze frame is opaque), top row first.
     */
    class Halves(val info: Info, val width: Int, val height: Int, val data: ByteBuffer) {
        /** Value of channel [c] at [x], [y] (tests and diagnostics). */
        fun at(x: Int, y: Int, c: Int): Float = fromHalf(data.getShort(((y * width + x) * 4 + c) * 2))

        /** The lowest and highest colour value (diagnostics: values beyond 0..1 kept?). */
        fun range(): Pair<Float, Float> {
            var lo = Float.MAX_VALUE; var hi = -Float.MAX_VALUE
            for (i in 0 until width * height) for (c in 0 until 3) {
                val v = fromHalf(data.getShort((i * 4 + c) * 2))
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            return lo to hi
        }
    }

    /**
     * The picture in [bytes] as half floats, every [factor]×[factor] pixels averaged into one (the preview needs no more
     * than its own size; the export reads it whole). Null if it isn't such a picture.
     */
    fun decode(bytes: ByteArray, length: Int = bytes.size, factor: Int = 1): Halves? =
        if (info(bytes, length) == null) null else decode(java.io.ByteArrayInputStream(bytes, 0, length), factor)

    /**
     * [decode] from a stream – a file is never held whole: only the output, two rows and a piece of compressed data at a
     * time. Null if it isn't such a picture; a picture cut off or damaged is an error (never half a picture).
     */
    fun decode(input: InputStream, factor: Int = 1): Halves? {
        val din = java.io.DataInputStream(input)
        val sig = ByteArray(8)
        if (!readFully(din, sig) || !sig.contentEquals(SIGNATURE)) return null
        // the header chunks, up to the first IDAT
        var w = 0; var h = 0; var ok = false
        var info: Info? = null
        var len: Int
        while (true) {
            len = runCatching { din.readInt() }.getOrElse { return null }
            val t = ByteArray(4)
            if (len < 0 || !readFully(din, t)) return null
            val type = String(t, Charsets.US_ASCII)
            if (type == "IDAT") break
            if (type == "IEND") return null
            if (len > 1 shl 20) return null
            val d = ByteArray(len)
            if (!readFully(din, d) || !readFully(din, ByteArray(4))) return null
            when (type) {
                "IHDR" -> if (len >= 13) {
                    val b = ByteBuffer.wrap(d).order(ByteOrder.BIG_ENDIAN)
                    w = b.getInt(0); h = b.getInt(4)
                    ok = d[8].toInt() == 16 && d[9].toInt() == 6 && d[12].toInt() == 0
                }
                CHUNK -> if (ok && len >= 12 && d[0].toInt() == FORMAT && w > 0 && h > 0) {
                    val b = ByteBuffer.wrap(d, 4, 8).order(ByteOrder.BIG_ENDIAN)
                    val lo = b.float; val hi = b.float
                    if (hi > lo) info = Info(w, h, d[1].toInt() and 255, d[2].toInt() and 255, lo, hi)
                }
            }
        }
        val i0 = info ?: return null
        val f = factor.coerceAtLeast(1)
        val ow = (w + f - 1) / f; val oh = (h + f - 1) / f
        val out = ByteBuffer.allocateDirect(ow * oh * 8).order(ByteOrder.nativeOrder())
        val stride = w * 8
        val line = ByteArray(stride + 1)
        var prev = ByteArray(stride)
        var cur = ByteArray(stride)
        // sums of f×f pixels per output pixel: colour times alpha (premultiplied, as the bitmap is), alpha
        val acc = FloatArray(ow * 4)
        var y = 0
        fun row(filter: Int) {
            unfilter(filter, cur, prev, 8)
            for (x in 0 until w) {
                val o = (x / f) * 4
                val i = x * 8
                val a = (((cur[i + 6].toInt() and 255) shl 8) or (cur[i + 7].toInt() and 255)) / 65535f
                for (c in 0 until 3) {
                    val u = ((cur[i + c * 2].toInt() and 255) shl 8) or (cur[i + c * 2 + 1].toInt() and 255)
                    acc[o + c] += value(u, i0.lo, i0.hi) * a
                }
                acc[o + 3] += a
            }
            if ((y + 1) % f == 0 || y == h - 1) {
                val rows = (y % f) + 1
                val oy = y / f
                for (ox in 0 until ow) {
                    val cols = if (ox < ow - 1 || w % f == 0) f else w % f
                    val n = (rows * cols).toFloat()
                    val base = (oy * ow + ox) * 8
                    for (c in 0 until 4) out.putShort(base + c * 2, toHalf(acc[ox * 4 + c] / n))
                }
                java.util.Arrays.fill(acc, 0f)
            }
            val t = prev; prev = cur; cur = t
            y++
        }
        val inflater = Inflater()
        val buf = ByteArray(1 shl 16)
        try {
            var pos = 0
            var type = "IDAT"
            while (y < h) {
                if (type == "IDAT") {
                    var left = len
                    while (left > 0) {
                        val n = din.read(buf, 0, minOf(buf.size, left))
                        if (n <= 0) error("damaged freeze frame: cut off")
                        left -= n
                        inflater.setInput(buf, 0, n)
                        while (y < h) {
                            val k = inflater.inflate(line, pos, line.size - pos)
                            if (k == 0) {
                                if (inflater.needsInput() || inflater.finished()) break
                                if (inflater.needsDictionary()) error("damaged freeze frame")
                                continue
                            }
                            pos += k
                            if (pos == line.size) { System.arraycopy(line, 1, cur, 0, stride); row(line[0].toInt()); pos = 0 }
                        }
                    }
                } else if (type == "IEND") break
                else if (din.skipBytes(len) != len) error("damaged freeze frame: cut off")
                if (y >= h) break
                if (!readFully(din, ByteArray(4))) error("damaged freeze frame: cut off")
                len = runCatching { din.readInt() }.getOrElse { error("damaged freeze frame: cut off") }
                val t = ByteArray(4)
                if (len < 0 || !readFully(din, t)) error("damaged freeze frame")
                type = String(t, Charsets.US_ASCII)
            }
            if (y < h) error("damaged freeze frame: $y of $h rows")
        } finally {
            inflater.end()
        }
        out.rewind()
        return Halves(i0, ow, oh, out)
    }

    private fun readFully(input: InputStream, b: ByteArray): Boolean {
        var n = 0
        while (n < b.size) { val r = input.read(b, n, b.size - n); if (r <= 0) return false; n += r }
        return true
    }

    /** PNG's row filters undone in place ([bpp] bytes per pixel). */
    private fun unfilter(type: Int, cur: ByteArray, prev: ByteArray, bpp: Int) {
        when (type) {
            0 -> Unit
            1 -> for (i in bpp until cur.size) cur[i] = (cur[i] + cur[i - bpp]).toByte()
            2 -> for (i in cur.indices) cur[i] = (cur[i] + prev[i]).toByte()
            3 -> for (i in cur.indices) {
                val left = if (i >= bpp) cur[i - bpp].toInt() and 255 else 0
                cur[i] = (cur[i] + ((left + (prev[i].toInt() and 255)) ushr 1)).toByte()
            }
            4 -> for (i in cur.indices) {
                val a = if (i >= bpp) cur[i - bpp].toInt() and 255 else 0
                val b = prev[i].toInt() and 255
                val c = if (i >= bpp) prev[i - bpp].toInt() and 255 else 0
                val pa = Math.abs(b - c); val pb = Math.abs(a - c); val pc = Math.abs(a + b - 2 * c)
                val pr = if (pa <= pb && pa <= pc) a else if (pb <= pc) b else c
                cur[i] = (cur[i] + pr).toByte()
            }
            else -> error("damaged freeze frame: filter $type")
        }
    }

    // ------------------------------------------------------------------------------------------- half floats

    /** [f] as a half float's 16 bits (round to nearest even – as the GPU stores a float in an RGBA16F texture). */
    fun toHalf(f: Float): Short {
        val bits = java.lang.Float.floatToRawIntBits(f)
        val sign = (bits ushr 16) and 0x8000
        val exp = (bits ushr 23) and 0xff
        val mant = bits and 0x7fffff
        if (exp == 0xff) return (sign or 0x7c00 or (if (mant != 0) 0x200 else 0)).toShort()
        val e = exp - 127 + 15
        if (e >= 0x1f) return (sign or 0x7c00).toShort()
        if (e <= 0) {
            if (e < -10) return sign.toShort()
            val m = mant or 0x800000
            val shift = 14 - e
            var h = m ushr shift
            val rem = m and ((1 shl shift) - 1)
            val half = 1 shl (shift - 1)
            if (rem > half || (rem == half && (h and 1) != 0)) h++
            return (sign or h).toShort()
        }
        var h = (e shl 10) or (mant ushr 13)
        val rem = mant and 0x1fff
        if (rem > 0x1000 || (rem == 0x1000 && (h and 1) != 0)) h++
        return (sign or h).toShort()
    }

    /** The float of a half float's 16 bits. */
    fun fromHalf(h: Short): Float {
        val b = h.toInt() and 0xffff
        val sign = b and 0x8000
        val exp = (b ushr 10) and 0x1f
        val mant = b and 0x3ff
        return when (exp) {
            0 -> (if (sign != 0) -1f else 1f) * mant / (1 shl 24).toFloat()
            0x1f -> java.lang.Float.intBitsToFloat((sign shl 16) or 0x7f800000 or (mant shl 13))
            else -> java.lang.Float.intBitsToFloat((sign shl 16) or ((exp - 15 + 127) shl 23) or (mant shl 13))
        }
    }

    /** [v] as the chain's floating-point textures hold it (RGBA16F). */
    fun asTexture(v: Float): Float = fromHalf(toHalf(v))
}
