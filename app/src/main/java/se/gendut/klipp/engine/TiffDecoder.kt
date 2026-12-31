package se.gendut.klipp.engine

import java.util.zip.Inflater

/**
 * TIFF pictures, read by Klipp itself: the phone's picture decoder reads no TIFF, so a .tif came in unchanged – the engine
 * reads it, but playback and the export (which show a picture through the phone's decoder) failed on it ("Source error").
 * [Stills.normalize] turns it into a JPEG or PNG like every other picture.
 *
 * Read: classic and BigTIFF, either byte order; the first full-size picture of the file; strips or tiles, samples side by
 * side or in planes; no compression, LZW, Deflate and PackBits, with the horizontal and the floating-point predictor;
 * grey (either way round), RGB, palette and CMYK; 1–16-bit whole numbers, 16-, 32- and 64-bit floats (clamped to 0–1),
 * with transparency (straight or premultiplied). The picture is brought down to [maxSide] on its way in (a box average,
 * a band of rows at a time, so a 300 MB scan is never held whole), and its Orientation tag is handed on for the caller to
 * turn it upright. Not read (said so, in [Unsupported]): JPEG and other compressions, YCbCr, signed samples.
 */
object TiffDecoder {
    /** The file is a TIFF this decoder doesn't read; [what] says which part (shown to the user). */
    class Unsupported(val what: String) : Exception("TIFF: $what")

    /** The file's bytes, read at any place (a file is read a part at a time, never whole). */
    interface Source {
        val size: Long
        fun read(offset: Long, buf: ByteArray, len: Int)
    }

    class Bytes(private val b: ByteArray) : Source {
        override val size: Long get() = b.size.toLong()
        override fun read(offset: Long, buf: ByteArray, len: Int) {
            if (offset < 0 || offset + len > b.size) throw java.io.EOFException("TIFF: read past the end")
            System.arraycopy(b, offset.toInt(), buf, 0, len)
        }
    }

    /** The picture's size and how it is to be turned upright (EXIF/TIFF Orientation 1–8). */
    class Info(val width: Int, val height: Int, val orientation: Int, val alpha: Boolean)

    /** Whether [head] (a file's first bytes) starts as a TIFF (classic or BigTIFF, either byte order). */
    fun sniff(head: ByteArray): Boolean = head.size >= 4 &&
        ((head[0] == 'I'.code.toByte() && head[1] == 'I'.code.toByte() && head[2].toInt() in intArrayOf(42, 43) && head[3].toInt() == 0) ||
            (head[0] == 'M'.code.toByte() && head[1] == 'M'.code.toByte() && head[2].toInt() == 0 && head[3].toInt() in intArrayOf(42, 43)))

    /** Most pixels a TIFF may have (as the engine's still decoder allows). */
    private const val MAX_PIXELS = 1L shl 28
    /** Most bytes a band of rows may take while it is put together (tiles, planes). */
    private const val MAX_BAND = 384L shl 20

    // ------------------------------------------------------------------ the file's structure

    private class Reader(val src: Source) {
        var little = true
        var big = false
        private val one = ByteArray(8)
        fun u(off: Long, n: Int): Long {
            src.read(off, one, n)
            var v = 0L
            for (i in 0 until n) {
                val b = one[if (little) n - 1 - i else i].toLong() and 0xFF
                v = (v shl 8) or b
            }
            return v
        }
    }

    private class Entry(val type: Int, val count: Long, val at: Long)

    private class Ifd(val r: Reader, val tags: Map<Int, Entry>) {
        fun has(tag: Int) = tag in tags
        fun longs(tag: Int, max: Long = 1L shl 24): LongArray? {
            val e = tags[tag] ?: return null
            val size = when (e.type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 16, 17, 18 -> 8; else -> return null }
            if (e.count < 0 || e.count > max) throw Unsupported("tag $tag holds ${e.count} values")
            val n = e.count.toInt()
            // (bytes read once for the whole list: a strip list can hold 100 000 entries)
            val buf = ByteArray(n * size)
            if (n > 0) r.src.read(e.at, buf, buf.size)
            return LongArray(n) { i ->
                var v = 0L
                for (k in 0 until size) {
                    val b = buf[i * size + if (r.little) size - 1 - k else k].toLong() and 0xFF
                    v = (v shl 8) or b
                }
                v
            }
        }
        fun int(tag: Int, default: Int): Int = longs(tag)?.firstOrNull()?.toInt() ?: default
    }

    private fun ifd(r: Reader, at: Long): Pair<Ifd, Long> {
        val countSize = if (r.big) 8 else 2
        val entrySize = if (r.big) 20 else 12
        val n = r.u(at, countSize)
        if (n <= 0 || n > 4096) throw Unsupported("a damaged directory")
        val tags = HashMap<Int, Entry>()
        for (i in 0 until n.toInt()) {
            val e = at + countSize + i.toLong() * entrySize
            val tag = r.u(e, 2).toInt()
            val type = r.u(e + 2, 2).toInt()
            val count = r.u(e + 4, if (r.big) 8 else 4)
            val valueAt = e + if (r.big) 12 else 8
            val unit = when (type) { 1, 2, 6, 7 -> 1; 3, 8 -> 2; 4, 9, 11 -> 4; 5, 10, 12, 16, 17, 18 -> 8; else -> 0 }
            val inline = if (r.big) 8 else 4
            val where = if (unit.toLong() * count <= inline) valueAt else r.u(valueAt, if (r.big) 8 else 4)
            tags[tag] = Entry(type, count, where)
        }
        val next = r.u(at + countSize + n * entrySize, if (r.big) 8 else 4)
        return Ifd(r, tags) to next
    }

    /** The first picture's directory that isn't a reduced copy (a thumbnail before the picture). */
    private fun open(src: Source): Ifd {
        val r = Reader(src)
        val head = ByteArray(minOf(16L, src.size.coerceAtLeast(0L)).toInt())
        src.read(0, head, head.size)
        if (!sniff(head)) throw Unsupported("not a TIFF file")
        r.little = head[0] == 'I'.code.toByte()
        r.big = r.u(2, 2) == 43L
        var at = if (r.big) r.u(8, 8) else r.u(4, 4)
        var first: Ifd? = null
        var hops = 0
        while (at in 8 until src.size && hops++ < 16) {
            val (d, next) = ifd(r, at)
            if (first == null) first = d
            if (d.int(254, 0) and 1 == 0) return d
            at = next
        }
        return first ?: throw Unsupported("no picture in the file")
    }

    /** Whether the TIFF is a DNG (a camera raw): its first directory carries the DNG version tag. */
    fun isDng(src: Source): Boolean = runCatching {
        val r = Reader(src)
        val head = ByteArray(minOf(16L, src.size.coerceAtLeast(0L)).toInt())
        src.read(0, head, head.size)
        r.little = head[0] == 'I'.code.toByte()
        r.big = r.u(2, 2) == 43L
        ifd(r, if (r.big) r.u(8, 8) else r.u(4, 4)).first.has(50706)
    }.getOrDefault(false)

    /** The picture's size, Orientation and whether it has transparency, read from its headers alone. */
    fun info(src: Source): Info {
        val d = open(src)
        return Info(d.int(256, 0), d.int(257, 0), d.int(274, 1).takeIf { it in 1..8 } ?: 1, alphaSample(d).first >= 0)
    }

    /**
     * The extra sample that is transparency: its index among the samples (-1 for none) and whether the colour is
     * premultiplied by it. A single extra sample marked "unspecified" is taken as straight transparency too (some
     * programs write RGBA so).
     */
    private fun alphaSample(d: Ifd): Pair<Int, Boolean> {
        val photo = d.int(262, if (d.has(320)) 3 else 1)
        val spp = d.int(277, 1)
        val colour = when (photo) { 0, 1, 3 -> 1; 5 -> 4; else -> 3 }
        val extra = d.longs(338) ?: return -1 to false
        val k = extra.indexOfFirst { it == 1L || it == 2L }.takeIf { it >= 0 } ?: if (extra.size == 1 && extra[0] == 0L && spp == colour + 1) 0 else -1
        return if (k >= 0 && colour + k < spp) (colour + k) to (extra[k] == 1L) else -1 to false
    }

    // ------------------------------------------------------------------ decoding

    /**
     * Decodes the picture at most [maxSide] on its long side (as it is stored: [Info.orientation] is not applied), handing
     * each finished row to [row] as straight-alpha ARGB, top row first.
     */
    fun decode(src: Source, maxSide: Int, row: (y: Int, argb: IntArray) -> Unit): Info {
        val d = open(src)
        val w = d.int(256, 0)
        val h = d.int(257, 0)
        if (w <= 0 || h <= 0) throw Unsupported("a picture without a size")
        if (w.toLong() * h > MAX_PIXELS) throw Unsupported("a picture of $w × $h pixels is too large")
        val compression = d.int(259, 1)
        if (compression !in intArrayOf(1, 5, 8, 32946, 32773)) throw Unsupported(when (compression) {
            6, 7 -> "JPEG compression"; 2, 3, 4 -> "fax compression"; 34712 -> "JPEG 2000 compression"; 50000 -> "Zstandard compression"; else -> "compression $compression" })
        val photo = d.int(262, if (d.has(320)) 3 else 1)
        if (photo !in intArrayOf(0, 1, 2, 3, 5)) throw Unsupported(when (photo) { 6 -> "YCbCr colour"; 8 -> "Lab colour"; 32844, 32845 -> "LogLuv colour"; else -> "colour model $photo" })
        if (photo == 5 && d.int(332, 1) != 1) throw Unsupported("a separated picture that isn't CMYK")
        val spp = d.int(277, 1)
        if (spp !in 1..16) throw Unsupported("$spp samples per pixel")
        val bitsAll = d.longs(258) ?: longArrayOf(1)
        val bits = bitsAll[0].toInt()
        if (bitsAll.any { it.toInt() != bits }) throw Unsupported("samples of different depths")
        val format = d.longs(339)?.firstOrNull()?.toInt() ?: 1
        when (format) {
            1 -> if (bits !in intArrayOf(1, 2, 4, 8, 16, 32)) throw Unsupported("$bits-bit samples")
            3 -> if (bits !in intArrayOf(16, 32, 64)) throw Unsupported("$bits-bit floating-point samples")
            else -> throw Unsupported(if (format == 2) "signed samples" else "sample format $format")
        }
        val colour = when (photo) { 0, 1, 3 -> 1; 5 -> 4; else -> 3 }
        if (spp < colour) throw Unsupported("$spp samples for colour model $photo")
        if (photo == 3 && (bits > 8 || format != 1)) throw Unsupported("a $bits-bit palette")
        val predictor = d.int(317, 1)
        if (predictor == 2 && bits < 8) throw Unsupported("the horizontal predictor on $bits-bit samples")
        if (predictor == 3 && format != 3) throw Unsupported("the floating-point predictor on whole numbers")
        if (predictor !in 1..3) throw Unsupported("predictor $predictor")
        val planar = if (spp > 1 && d.int(284, 1) == 2) 2 else 1
        val (alpha, premultiplied) = alphaSample(d)
        val map = if (photo == 3) (d.longs(320, 3L * 256) ?: throw Unsupported("a palette picture without its palette")) else null
        if (map != null && map.size < 3 * (1 shl bits)) throw Unsupported("a short palette")
        val tiled = d.has(322)
        val cw = if (tiled) d.int(322, 0) else w
        val ch = if (tiled) d.int(323, 0) else d.longs(278)?.firstOrNull()?.coerceIn(1L, h.toLong())?.toInt() ?: h
        if (cw <= 0 || ch <= 0) throw Unsupported("tiles without a size")
        val offsets = d.longs(if (tiled) 324 else 273) ?: throw Unsupported("no picture data")
        val counts = d.longs(if (tiled) 325 else 279)
        val across = (w + cw - 1) / cw
        val down = (h + ch - 1) / ch
        val perPlane = across * down
        if (offsets.size < perPlane * (if (planar == 2) spp else 1)) throw Unsupported("missing picture data")
        val info = Info(w, h, d.int(274, 1).takeIf { it in 1..8 } ?: 1, alpha >= 0)

        val conv = Convert(photo, spp, bits, format, alpha, premultiplied, map, d.r.little)
        val scaler = Scaler(w, h, maxSide, row)
        // samples in a chunk's row, and its bytes
        val chunkSpp = if (planar == 2) 1 else spp
        val rowBytes = ((cw.toLong() * chunkSpp * bits + 7) / 8).toInt()
        val direct = !tiled && planar == 1
        if (direct) {
            // strips of whole rows: each row converted and passed on as it comes out of its strip
            val argb = IntArray(w)
            for (s in 0 until down) {
                val y0 = s * ch
                val rows = minOf(ch, h - y0)
                chunk(src, offsets[s], counts?.getOrNull(s), compression, rowBytes, rows, predictor, bits, chunkSpp, cw, d.r.little) { r, bytes ->
                    conv.row(bytes, 0, w, argb)
                    scaler.add(y0 + r, argb)
                }
            }
        } else {
            // tiles, or samples in planes: a band of rows is put together (8-bit samples) and passed on once whole
            val bandBytes = w.toLong() * ch * spp
            if (bandBytes > MAX_BAND) throw Unsupported("tiles or planes too large to put together")
            val band = ByteArray(w * ch * spp)
            val argb = IntArray(w)
            for (ty in 0 until down) {
                val y0 = ty * ch
                val rows = minOf(ch, h - y0)
                for (p in 0 until (if (planar == 2) spp else 1)) for (tx in 0 until across) {
                    val i = p * perPlane + ty * across + tx
                    val x0 = tx * cw
                    val cols = minOf(cw, w - x0)
                    val tileRows = if (tiled) ch else rows
                    chunk(src, offsets[i], counts?.getOrNull(i), compression, rowBytes, tileRows, predictor, bits, chunkSpp, cw, d.r.little) { r, bytes ->
                        if (r < rows) conv.toBand(band, w, bytes, r, x0, cols, if (planar == 2) p else -1)
                    }
                }
                for (r in 0 until rows) {
                    conv.bandRow(band, r, argb)
                    scaler.add(y0 + r, argb)
                }
            }
        }
        scaler.finish()
        return info
    }

    /**
     * One strip or tile ([rows] rows of [rowBytes] bytes, compressed as [compression]) read and inflated a part at a time,
     * each whole row – the predictor undone – handed to [out] with its number.
     */
    private fun chunk(src: Source, at: Long, count: Long?, compression: Int, rowBytes: Int, rows: Int, predictor: Int, bits: Int, spp: Int, width: Int,
                      little: Boolean, out: (Int, ByteArray) -> Unit) {
        val size = (count ?: (if (compression == 1) rowBytes.toLong() * rows else src.size - at)).coerceAtMost(src.size - at)
        if (at < 0 || size < 0) throw Unsupported("damaged picture data")
        val sink = Rows(rowBytes, rows) { r, b ->
            when (predictor) {
                2 -> undoHorizontal(b, bits, spp, width, little)
                3 -> undoFloat(b, bits, spp, width, little)
            }
            out(r, b)
        }
        val input = Chunked(src, at, size)
        when (compression) {
            1 -> while (!sink.full) { val n = input.next() ?: break; sink.write(n.first, 0, n.second) }
            32773 -> packBits(input, sink)
            5 -> lzw(input, sink)
            8, 32946 -> inflate(input, sink)
        }
        // (a short strip – a damaged or truncated file – leaves its last rows black rather than failing the picture)
        sink.pad()
    }

    /** A strip's or tile's compressed bytes, read 256 KB at a time. */
    private class Chunked(private val src: Source, private var at: Long, private var left: Long) {
        private val buf = ByteArray(256 * 1024)
        fun next(): Pair<ByteArray, Int>? {
            if (left <= 0) return null
            val n = minOf(left, buf.size.toLong()).toInt()
            src.read(at, buf, n)
            at += n; left -= n
            return buf to n
        }
    }

    /** Collects inflated bytes into rows. */
    private class Rows(private val rowBytes: Int, private val rows: Int, private val out: (Int, ByteArray) -> Unit) {
        private var cur = ByteArray(rowBytes)
        private var fill = 0
        private var r = 0
        val full get() = r >= rows
        fun write(b: ByteArray, off: Int, len: Int) {
            var o = off
            var n = len
            while (n > 0 && !full) {
                val k = minOf(n, rowBytes - fill)
                System.arraycopy(b, o, cur, fill, k)
                fill += k; o += k; n -= k
                if (fill == rowBytes) flush()
            }
        }
        fun put(v: Int) {
            if (full) return
            cur[fill++] = v.toByte()
            if (fill == rowBytes) flush()
        }
        private fun flush() {
            out(r++, cur)
            cur = ByteArray(rowBytes)
            fill = 0
        }
        fun pad() { while (!full) { java.util.Arrays.fill(cur, fill, rowBytes, 0); fill = rowBytes; flush() } }
    }

    private fun packBits(input: Chunked, sink: Rows) {
        var pending = 0 // literal bytes still to copy
        var repeat = -1 // bytes of a run still to write (the run byte next)
        while (!sink.full) {
            val (b, n) = input.next() ?: return
            var i = 0
            while (i < n && !sink.full) {
                val v = b[i++].toInt()
                when {
                    pending > 0 -> { sink.put(v); pending-- }
                    repeat > 0 -> { for (k in 0 until repeat) sink.put(v); repeat = -1 }
                    v >= 0 -> pending = v + 1
                    v != -128 -> repeat = 1 - v
                }
            }
        }
    }

    /** TIFF's LZW (most significant bit first, the code width growing one code early). */
    private fun lzw(input: Chunked, sink: Rows) {
        val prefix = IntArray(4096)
        val suffix = ByteArray(4096)
        val length = IntArray(4096)
        val first = ByteArray(4096)
        for (i in 0 until 256) { suffix[i] = i.toByte(); length[i] = 1; first[i] = i.toByte(); prefix[i] = -1 }
        val stack = ByteArray(4096)
        var next = 258
        var width = 9
        var old = -1
        var acc = 0L
        var accBits = 0
        var started = false
        fun emit(code: Int) {
            var c = code
            var n = length[code]
            val total = n
            while (n > 0) { stack[--n] = suffix[c]; c = prefix[c] }
            for (k in 0 until total) sink.put(stack[k].toInt())
        }
        while (!sink.full) {
            val (b, n) = input.next() ?: return
            if (!started) {
                started = true
                // an old-style (least significant bit first) stream starts with 0x00 0x01
                if (n >= 2 && b[0].toInt() == 0 && b[1].toInt() and 1 == 1) throw Unsupported("old-style LZW")
            }
            var i = 0
            while (i < n && !sink.full) {
                acc = (acc shl 8) or (b[i++].toLong() and 0xFF)
                accBits += 8
                while (accBits >= width && !sink.full) {
                    val code = ((acc ushr (accBits - width)) and ((1L shl width) - 1)).toInt()
                    accBits -= width
                    when {
                        code == 256 -> { next = 258; width = 9; old = -1 }
                        code == 257 -> return
                        old == -1 -> {
                            if (code > 255) throw Unsupported("damaged LZW data")
                            emit(code); old = code
                        }
                        else -> {
                            val add: Byte
                            if (code < next) { emit(code); add = first[code] }
                            else if (code == next) { add = first[old]; emit(old); sink.put(add.toInt()) }
                            else throw Unsupported("damaged LZW data")
                            if (next < 4096) {
                                prefix[next] = old; suffix[next] = add; length[next] = length[old] + 1; first[next] = first[old]
                                next++
                            }
                            old = code
                        }
                    }
                    if (next + 1 >= (1 shl width) && width < 12) width++
                }
            }
        }
    }

    private fun inflate(input: Chunked, sink: Rows) {
        val inf = Inflater()
        val out = ByteArray(64 * 1024)
        try {
            while (!sink.full) {
                if (inf.needsInput()) { val (b, n) = input.next() ?: return; inf.setInput(b, 0, n) }
                val k = try { inf.inflate(out) } catch (e: java.util.zip.DataFormatException) { throw Unsupported("damaged Deflate data") }
                if (k > 0) sink.write(out, 0, k)
                if (inf.finished()) return
                if (k == 0 && inf.needsDictionary()) throw Unsupported("damaged Deflate data")
            }
        } finally { inf.end() }
    }

    /** Undoes the horizontal predictor (2): each sample was stored as its difference from the one to its left. */
    internal fun undoHorizontal(b: ByteArray, bits: Int, spp: Int, width: Int, little: Boolean) {
        when (bits) {
            8 -> for (i in spp until width * spp) b[i] = (b[i] + b[i - spp]).toByte()
            16 -> for (i in spp until width * spp) {
                val v = get16(b, i, little) + get16(b, i - spp, little)
                put16(b, i, v, little)
            }
            32 -> for (i in spp until width * spp) {
                val v = get32(b, i, little) + get32(b, i - spp, little)
                put32(b, i, v, little)
            }
            else -> throw Unsupported("the horizontal predictor on $bits-bit samples")
        }
    }

    /**
     * Undoes the floating-point predictor (3): the row's bytes were differenced byte by byte, and laid out as planes of
     * byte significance (most significant first, whatever the file's byte order); put back as the file's own order.
     */
    internal fun undoFloat(b: ByteArray, bits: Int, spp: Int, width: Int, little: Boolean) {
        val bytes = bits / 8
        val n = width * spp
        val total = n * bytes
        for (i in spp until total) b[i] = (b[i] + b[i - spp]).toByte()
        val tmp = b.copyOf(total)
        for (s in 0 until n) for (k in 0 until bytes) {
            val v = tmp[k * n + s]
            b[s * bytes + if (little) bytes - 1 - k else k] = v
        }
    }

    private fun get16(b: ByteArray, i: Int, little: Boolean): Int {
        val a = b[2 * i].toInt() and 0xFF; val c = b[2 * i + 1].toInt() and 0xFF
        return if (little) a or (c shl 8) else (a shl 8) or c
    }
    private fun put16(b: ByteArray, i: Int, v: Int, little: Boolean) {
        if (little) { b[2 * i] = v.toByte(); b[2 * i + 1] = (v shr 8).toByte() } else { b[2 * i] = (v shr 8).toByte(); b[2 * i + 1] = v.toByte() }
    }
    private fun get32(b: ByteArray, i: Int, little: Boolean): Int {
        var v = 0
        for (k in 0 until 4) v = v or ((b[4 * i + k].toInt() and 0xFF) shl (if (little) 8 * k else 24 - 8 * k))
        return v
    }
    private fun put32(b: ByteArray, i: Int, v: Int, little: Boolean) {
        for (k in 0 until 4) b[4 * i + k] = (v ushr (if (little) 8 * k else 24 - 8 * k)).toByte()
    }

    /** Samples of a row to 8-bit values, and 8-bit values to ARGB by the colour model. */
    private class Convert(val photo: Int, val spp: Int, val bits: Int, val format: Int, val alpha: Int, val premultiplied: Boolean,
                          map: LongArray?, val little: Boolean) {
        private val palette: IntArray? = map?.let { m ->
            val n = 1 shl bits
            IntArray(n) { i -> (0xFF shl 24) or ((m[i].toInt() ushr 8) shl 16) or ((m[n + i].toInt() ushr 8) shl 8) or (m[2 * n + i].toInt() ushr 8) }
        }
        private val px = IntArray(spp)

        /** Sample [i] of a row (counted from the row's start) as 0–255 (a palette index as it is). */
        fun sample(b: ByteArray, i: Int): Int = when {
            format == 3 -> {
                val f = when (bits) {
                    16 -> half(get16(b, i, little))
                    32 -> Float.fromBits(get32(b, i, little))
                    else -> {
                        var v = 0L
                        for (k in 0 until 8) v = v or ((b[8 * i + k].toLong() and 0xFF) shl (if (little) 8 * k else 56 - 8 * k))
                        Double.fromBits(v).toFloat()
                    }
                }
                if (f.isNaN()) 0 else (f.coerceIn(0f, 1f) * 255f + 0.5f).toInt()
            }
            bits == 8 -> b[i].toInt() and 0xFF
            bits == 16 -> (get16(b, i, little) * 255 + 32767) / 65535
            bits == 32 -> ((get32(b, i, little).toLong() and 0xFFFFFFFFL) * 255 / 0xFFFFFFFFL).toInt()
            else -> {
                val bit = i * bits
                val v = ((b[bit / 8].toInt() and 0xFF) shr (8 - bits - bit % 8)) and ((1 shl bits) - 1)
                if (photo == 3) v else v * 255 / ((1 shl bits) - 1)
            }
        }

        fun row(b: ByteArray, x0: Int, cols: Int, out: IntArray) {
            for (x in 0 until cols) {
                for (s in 0 until spp) px[s] = sample(b, x * spp + s)
                out[x0 + x] = argb(px)
            }
        }

        /** A tile's row (or a plane's: only its sample, [plane]) into the band ([w] wide), at row [r] and column [x0]. */
        fun toBand(band: ByteArray, w: Int, b: ByteArray, r: Int, x0: Int, cols: Int, plane: Int) {
            val base = (r * w + x0) * spp
            if (plane < 0) for (x in 0 until cols) for (s in 0 until spp) band[base + x * spp + s] = sample(b, x * spp + s).toByte()
            else for (x in 0 until cols) band[base + x * spp + plane] = sample(b, x).toByte()
        }

        fun bandRow(band: ByteArray, r: Int, out: IntArray) {
            val w = out.size
            val base = r * w * spp
            for (x in 0 until w) {
                for (s in 0 until spp) px[s] = band[base + x * spp + s].toInt() and 0xFF
                out[x] = argb(px)
            }
        }

        private fun argb(p: IntArray): Int {
            val a = if (alpha >= 0) p[alpha] else 255
            val rgb = when (photo) {
                0 -> { val g = 255 - p[0]; (g shl 16) or (g shl 8) or g }
                1 -> { val g = p[0]; (g shl 16) or (g shl 8) or g }
                3 -> palette!![p[0].coerceAtMost(palette.size - 1)] and 0xFFFFFF
                5 -> {
                    val k = 255 - p[3]
                    val r = (255 - p[0]) * k / 255; val g = (255 - p[1]) * k / 255; val bl = (255 - p[2]) * k / 255
                    (r shl 16) or (g shl 8) or bl
                }
                else -> (p[0] shl 16) or (p[1] shl 8) or p[2]
            }
            if (premultiplied && a in 1..254) {
                val r = minOf(255, ((rgb shr 16) and 0xFF) * 255 / a)
                val g = minOf(255, ((rgb shr 8) and 0xFF) * 255 / a)
                val bl = minOf(255, (rgb and 0xFF) * 255 / a)
                return (a shl 24) or (r shl 16) or (g shl 8) or bl
            }
            return (a shl 24) or rgb
        }

        private fun half(h: Int): Float {
            val s = (h shr 15) and 1
            val e = (h shr 10) and 0x1F
            val m = h and 0x3FF
            val v = when (e) {
                0 -> m / 1024f * 6.1035156e-5f
                31 -> if (m == 0) Float.POSITIVE_INFINITY else Float.NaN
                else -> (1f + m / 1024f) * Math.scalb(1f, e - 15)
            }
            return if (s == 1) -v else v
        }
    }

    /**
     * Rows of [w] × [h] brought down to at most [maxSide] on the long side (as [Stills.normalize] sizes a picture): each
     * output pixel the average of the input pixels that fall in it, weighted by their opacity (clear pixels lend no
     * colour); rows passed on to [out] as they are finished.
     */
    internal class Scaler(private val w: Int, private val h: Int, maxSide: Int, private val out: (Int, IntArray) -> Unit) {
        val outW: Int
        val outH: Int
        init {
            val long = maxOf(w, h)
            if (long > maxSide) {
                val k = maxSide.toDouble() / long
                outW = (w * k).toInt().coerceAtLeast(1); outH = (h * k).toInt().coerceAtLeast(1)
            } else { outW = w; outH = h }
        }
        private val same = outW == w && outH == h
        private val colOf = IntArray(w) { (it.toLong() * outW / w).toInt() }
        private val sa = LongArray(if (same) 0 else outW)
        private val sr = LongArray(sa.size); private val sg = LongArray(sa.size); private val sb = LongArray(sa.size)
        private val n = IntArray(sa.size)
        private var cur = 0
        private val line = IntArray(outW)

        fun add(y: Int, argb: IntArray) {
            if (same) { out(y, argb); return }
            val oy = (y.toLong() * outH / h).toInt()
            while (cur < oy) flush()
            for (x in 0 until w) {
                val p = argb[x]
                val a = (p ushr 24).toLong()
                val o = colOf[x]
                sa[o] += a; sr[o] += a * ((p shr 16) and 0xFF); sg[o] += a * ((p shr 8) and 0xFF); sb[o] += a * (p and 0xFF); n[o]++
            }
        }

        private fun flush() {
            for (x in 0 until outW) {
                val c = n[x]
                val a = sa[x]
                line[x] = if (c == 0 || a == 0L) 0 else
                    (((a + c / 2) / c).toInt() shl 24) or (((sr[x] + a / 2) / a).toInt() shl 16) or (((sg[x] + a / 2) / a).toInt() shl 8) or ((sb[x] + a / 2) / a).toInt()
                sa[x] = 0; sr[x] = 0; sg[x] = 0; sb[x] = 0; n[x] = 0
            }
            out(cur++, line)
        }

        fun finish() { if (!same) while (cur < outH) flush() }
    }
}
