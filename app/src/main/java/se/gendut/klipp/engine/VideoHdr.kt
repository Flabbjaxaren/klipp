package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.util.concurrent.ConcurrentHashMap

/**
 * A video's HDR transfer, HLG or PQ (null = SDR or not said) – from the phone's extractor, else from the
 * file's own colour box (QuickTime / MP4 `colr`, nclx or nclc: transfer 18 = HLG, 16 = PQ), which a MOV the phone
 * can't read still has (MotionCam's ProRes in HLG). Read once per file, cached.
 */
object VideoHdr {
    enum class Kind(val tag: String) { HLG("HLG"), PQ("PQ") }

    private val cache = ConcurrentHashMap<String, Any>()
    private object None

    /**
     * Blocking – off the main thread. Kept per file content ([SourceIds.tag]: a file replaced under the same name is read
     * again); "SDR" only kept when the file could be read – a moment it couldn't is no answer.
     */
    fun of(context: Context, uri: Uri): Kind? {
        val k = "$uri|${SourceIds.tag(uri)}"
        cache[k]?.let { return it as? Kind }
        val (read, kind) = fromExtractor(context, uri)
        val parts = if (kind != null) emptyList() else ends(context, uri)
        val r = kind ?: parts.firstNotNullOfOrNull { colr(it) }
        if (r != null || read || parts.isNotEmpty()) cache[k] = r ?: None
        return r
    }

    /** [of] has an answer kept for [uri] as it is now (HDR or SDR) – false: not asked yet, or the file couldn't be read. */
    fun known(uri: Uri): Boolean = cache.containsKey("$uri|${SourceIds.tag(uri)}")

    private fun kindOf(transfer: Int): Kind? = when (transfer) {
        MediaFormat.COLOR_TRANSFER_HLG -> Kind.HLG
        MediaFormat.COLOR_TRANSFER_ST2084 -> Kind.PQ
        else -> null
    }

    /** (could the file be read, the transfer it says) */
    private fun fromExtractor(context: Context, uri: Uri): Pair<Boolean, Kind?> = runCatching {
        val ex = MediaExtractor()
        try {
            with(QtMeta) { ex.setSource(context, uri) }
            val f = (0 until ex.trackCount).map { ex.getTrackFormat(it) }.firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true }
            // (no track at all: nothing was read – a file that isn't there, or isn't a media file)
            (ex.trackCount > 0) to (if (f != null && f.containsKey(MediaFormat.KEY_COLOR_TRANSFER)) kindOf(f.getInteger(MediaFormat.KEY_COLOR_TRANSFER)) else null)
        } finally {
            ex.release()
        }
    }.getOrDefault(false to null)

    /** What a file's boxes say besides the colour: a Dolby Vision configuration, Xiaomi's log switch. */
    data class Extra(val dolby: Boolean, val xiaomiLog: Boolean, val gopro: OpenDrt.Input? = null)

    /** Blocking – the file's first and last 256 kB (the moov is at one end); cached with the rest. */
    fun extra(context: Context, uri: Uri): Extra {
        val k = "extra:$uri|${SourceIds.tag(uri)}"
        (cache[k] as? Extra)?.let { return it }
        val parts = ends(context, uri)
        // (the file's own bytes: a box that doesn't add up reads as nothing, never as an error)
        val e = Extra(
            dolby = parts.any { b -> DV.any { find(b, it) >= 0 } },
            xiaomiLog = parts.any { b -> runCatching { mdtaValue(b, "com.xiaomi.record_log") }.getOrNull() == 1 },
            // a GoPro's colour profile in its GPMF box (GP-Log2)
            gopro = parts.firstNotNullOfOrNull { b -> runCatching { CameraLog.gopro(b) }.getOrNull() },
        )
        // (a file that couldn't be read is read again next time)
        if (parts.isNotEmpty()) cache[k] = e
        return e
    }

    // (the Dolby Vision configuration boxes: dvcC up to profile 7, dvvC for 8 and 9, dvwC for 10 and later)
    private val DV = listOf("dvcC", "dvvC", "dvwC").map { it.toByteArray(Charsets.US_ASCII) }

    /**
     * The parts of the file its description is in: the top-level `moov` box, found by walking the top-level boxes (a
     * phone's moov can sit far from either end – Xiaomi puts its own metadata after it), at most 8 MB; else the first
     * and last 256 kB.
     */
    private fun ends(context: Context, uri: Uri): List<ByteArray> = runCatching {
        // (the stream owns the descriptor and closes it once)
        context.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins -> val ch = ins.channel
                val size = ch.size()
                fun read(at: Long, len: Int): ByteArray {
                    val b = java.nio.ByteBuffer.allocate(len)
                    ch.position(at)
                    while (b.hasRemaining() && ch.read(b) >= 0) Unit
                    return b.array().copyOf(b.position())
                }
                var pos = 0L
                var guard = 0
                while (pos + 8 <= size && guard++ < 10_000) {
                    val h = read(pos, 16)
                    if (h.size < 8) break
                    var len = u32(h, 0)
                    val type = String(h, 4, 4, Charsets.US_ASCII)
                    if (len == 1L && h.size >= 16) len = (u32(h, 8) shl 32) or u32(h, 12)
                    else if (len == 0L) len = size - pos
                    if (len < 8) break
                    if (type == "moov" && len <= 8L * 1024 * 1024) return@use listOf(read(pos, len.toInt()))
                    pos += len
                }
                val n = minOf(size, 256L * 1024).toInt()
                if (size > n) listOf(read(0, n), read(size - n, n)) else listOf(read(0, n))
            }
        }
    }.getOrNull() ?: emptyList()

    private fun find(a: ByteArray, b: ByteArray, from: Int = 0): Int {
        var i = from
        while (i + b.size <= a.size) {
            var k = 0
            while (k < b.size && a[i + k] == b[k]) k++
            if (k == b.size) return i
            i++
        }
        return -1
    }

    private fun u32(b: ByteArray, i: Int): Long =
        ((b[i].toLong() and 0xff) shl 24) or ((b[i + 1].toLong() and 0xff) shl 16) or ((b[i + 2].toLong() and 0xff) shl 8) or (b[i + 3].toLong() and 0xff)

    /**
     * A QuickTime metadata item's whole-number value by its key (`keys` + `ilst` in the moov's meta): the key's 1-based
     * index names its ilst item, whose `data` holds the value (Xiaomi writes com.xiaomi.record_log = 1 for a log
     * recording, as a binary integer). Null when it isn't there.
     */
    fun mdtaValue(b: ByteArray, key: String): Int? {
        val keys = find(b, "keys".toByteArray(Charsets.US_ASCII))
        if (keys < 4) return null
        val keysEnd = keys - 4 + u32(b, keys - 4).toInt()
        // (a box too short for its own header, or longer than what was read: not read further)
        if (keysEnd > b.size || keys + 12 > b.size || keysEnd < keys + 12) return null
        val count = u32(b, keys + 8).toInt()
        var pos = keys + 12
        var index = -1
        for (n in 1..count) {
            if (pos + 8 > keysEnd) return null
            val len = u32(b, pos).toInt()
            if (len < 8 || pos + len > keysEnd) return null
            if (String(b, pos + 8, len - 8, Charsets.UTF_8) == key) { index = n; break }
            pos += len
        }
        if (index < 0) return null
        val ilst = find(b, "ilst".toByteArray(Charsets.US_ASCII), keysEnd - 4)
        if (ilst < 4) return null
        val ilstEnd = minOf(b.size, ilst - 4 + u32(b, ilst - 4).toInt())
        pos = ilst + 4
        while (pos + 8 <= ilstEnd) {
            val len = u32(b, pos).toInt()
            if (len < 8 || pos + len > ilstEnd) return null
            if (u32(b, pos + 4).toInt() == index) {
                // its data box: size, "data", type (4), locale (4), the value (big-endian, 1–4 bytes)
                val d = pos + 8
                if (d + 16 > pos + len || String(b, d + 4, 4, Charsets.US_ASCII) != "data") return null
                var v = 0
                for (i in d + 16 until minOf(d + u32(b, d).toInt(), d + 20)) v = (v shl 8) or (b[i].toInt() and 0xff)
                return v
            }
            pos += len
        }
        return null
    }

    /** The transfer in the first `colr` box of [b] with an nclx / nclc colour (type, primaries, transfer, matrix). */
    fun colr(b: ByteArray): Kind? {
        var i = 0
        while (i + 14 <= b.size) {
            if (b[i] == 'c'.code.toByte() && b[i + 1] == 'o'.code.toByte() && b[i + 2] == 'l'.code.toByte() && b[i + 3] == 'r'.code.toByte()) {
                val t = String(b, i + 4, 4, Charsets.US_ASCII)
                if (t == "nclx" || t == "nclc") {
                    val transfer = ((b[i + 10].toInt() and 0xff) shl 8) or (b[i + 11].toInt() and 0xff)
                    return when (transfer) { 18 -> Kind.HLG; 16 -> Kind.PQ; else -> null }
                }
            }
            i++
        }
        return null
    }
}
