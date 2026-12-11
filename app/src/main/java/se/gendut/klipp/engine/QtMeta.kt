package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * QuickTime files Android's own reader gives up on because of their metadata (#21).
 *
 * Blackmagic Camera (2.1, on an iPhone) writes text fields with no text at all – project, title, director, camera
 * operator – in the movie's metadata ('moov' → 'meta' → 'keys' / 'ilst'). Android's MP4 reader (MediaExtractor,
 * MediaMetadataRetriever, MediaStore) rejects the whole file at such a field: no length, no thumbnail, no tracks.
 * Klipp's engine and Media3 read their own way and aren't affected; the Android readers Klipp uses (probes, thumbnails,
 * freeze frames, sound stand-ins …) are.
 *
 * [setSource] gives those readers the file with that metadata box rebuilt without the empty fields (the same length,
 * the rest a 'free' box), read through a [MediaDataSource]: the file on the phone isn't changed, and the project keeps
 * the original's address. A file without such fields is opened exactly as before.
 *
 * Found and first fixed by utalpt in Klipp Lab (QtFix17u: the box rebuilt in place, served through a provider); here
 * the same rebuild, given to Android's readers only.
 */
object QtMeta {
    /** The rebuilt metadata box: where it starts in the file and its new bytes (the same length as the original). */
    class Patch(val at: Long, val bytes: ByteArray)

    private val NONE = Patch(-1, ByteArray(0))
    private val patches = ConcurrentHashMap<String, Patch>()

    /** Opens [uri] in [ex] – through [patchFor]'s rebuilt metadata when Android can't read the file as it is. */
    fun MediaExtractor.setSource(c: Context, uri: Uri) {
        val p = patchFor(c, uri)
        if (p == null) setDataSource(c, uri, null) else setDataSource(Source(c, uri, p))
    }

    /** Opens [uri] in a retriever – see [setSource]. */
    fun MediaMetadataRetriever.setSource(c: Context, uri: Uri) {
        val p = patchFor(c, uri)
        if (p == null) setDataSource(c, uri) else setDataSource(Source(c, uri, p))
    }

    /** [uri]'s metadata box without its empty fields, or null when the file has none (read once per file and run). */
    fun patchFor(c: Context, uri: Uri): Patch? {
        val key = "$uri|${SourceIds.tag(uri)}"
        patches[key]?.let { return it.takeIf { p -> p !== NONE } }
        val p = runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.use { pfd -> FileInputStream(pfd.fileDescriptor).channel.use { scan(it) } }
        }.getOrNull()
        patches[key] = p ?: NONE
        if (p != null) se.gendut.klipp.CrashReport.note("QuickTime metadata with empty fields in ${uri.lastPathSegment}: Android's readers get it without them")
        return p
    }

    /** The movie box's own 'meta', rebuilt without empty fields – null when there is none to leave out. */
    internal fun scan(ch: FileChannel): Patch? {
        val size = ch.size()
        var pos = 0L
        while (pos + 8 <= size) {
            val (len, head, type) = header(ch, pos, size) ?: return null
            if (type == "moov") {
                // its children by their headers only: a large movie box isn't read whole
                var p = pos + head
                val end = pos + len
                while (p + 8 <= end) {
                    val (cl, _, ct) = header(ch, p, end) ?: return null
                    if (ct == "meta") {
                        if (cl > 1L shl 20) return null
                        val b = read(ch, p, cl.toInt()) ?: return null
                        return rebuildMeta(b)?.let { Patch(p, it) }
                    }
                    p += cl
                }
                return null
            }
            pos += len
        }
        return null
    }

    /** A box's length, header length and type at [at] (a 64-bit length read; 0 = to [end]); null when it doesn't fit. */
    private fun header(ch: FileChannel, at: Long, end: Long): Triple<Long, Int, String>? {
        val h = read(ch, at, 16, min = 8) ?: return null
        var len = u32(h, 0).toLong() and 0xffffffffL
        val type = tag(h, 4)
        var head = 8
        if (len == 1L) { if (h.size < 16) return null; len = ByteBuffer.wrap(h, 8, 8).long; head = 16 } else if (len == 0L) len = end - at
        if (len < head || at + len > end) return null
        return Triple(len, head, type)
    }

    /**
     * [meta] with the 'ilst' entries whose value is empty left out, padded back to its length with a 'free' box; null if
     * it has none (or no room for the 'free' box's header).
     */
    internal fun rebuildMeta(meta: ByteArray): ByteArray? {
        if (meta.size < 16) return null
        // QuickTime's 'meta' holds its boxes directly; the ISO one starts with a version and flags
        var p = if (tag(meta, 12) == "hdlr") 8 else 12
        val out = java.io.ByteArrayOutputStream()
        out.write(meta, 8, p - 8)
        var dropped = 0
        while (p + 8 <= meta.size) {
            val len = u32(meta, p); if (len < 8 || p + len > meta.size) return null
            if (tag(meta, p + 4) == "ilst") {
                val kept = java.io.ByteArrayOutputStream()
                var q = p + 8
                while (q + 8 <= p + len) {
                    val el = u32(meta, q); if (el < 8 || q + el > p + len) return null
                    // an entry's value: its 'data' box (size, 'data', type, locale, then the value) – 16 bytes is no value
                    val empty = el >= 24 && tag(meta, q + 12) == "data" && u32(meta, q + 8) <= 16
                    if (empty) dropped++ else kept.write(meta, q, el)
                    q += el
                }
                val k = kept.toByteArray()
                out.write(be(8 + k.size)); out.write("ilst".toByteArray()); out.write(k)
            } else out.write(meta, p, len)
            p += len
        }
        if (dropped == 0) return null
        val body = out.toByteArray()
        val pad = meta.size - 8 - body.size
        if (pad < 8) return null
        return ByteBuffer.allocate(meta.size).put(be(8 + body.size)).put("meta".toByteArray()).put(body)
            .put(be(pad)).put("free".toByteArray()).array()
    }

    /** The file as Android's readers get it: read as it is, the rebuilt box where it meets the read. */
    private class Source(c: Context, uri: Uri, private val patch: Patch) : MediaDataSource() {
        private val pfd: ParcelFileDescriptor = c.contentResolver.openFileDescriptor(uri, "r") ?: throw java.io.FileNotFoundException(uri.toString())
        private val ch: FileChannel = FileInputStream(pfd.fileDescriptor).channel
        private val size = ch.size()

        override fun getSize() = size

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, n: Int): Int {
            if (position >= size) return -1
            val bb = ByteBuffer.wrap(buffer, offset, minOf(n.toLong(), size - position).toInt())
            var got = 0
            while (bb.hasRemaining()) { val r = ch.read(bb, position + got); if (r <= 0) break; got += r }
            val from = maxOf(position, patch.at); val to = minOf(position + got, patch.at + patch.bytes.size)
            if (from < to) System.arraycopy(patch.bytes, (from - patch.at).toInt(), buffer, offset + (from - position).toInt(), (to - from).toInt())
            return if (got == 0) -1 else got
        }

        override fun close() { runCatching { ch.close() }; runCatching { pfd.close() } }
    }

    private fun read(ch: FileChannel, at: Long, n: Int, min: Int = n): ByteArray? {
        val bb = ByteBuffer.allocate(n).order(ByteOrder.BIG_ENDIAN)
        var got = 0
        while (got < n) { val r = ch.read(bb, at + got); if (r <= 0) break; got += r }
        return if (got >= min) bb.array().copyOf(got) else null
    }

    private fun u32(b: ByteArray, p: Int) = ((b[p].toInt() and 0xff) shl 24) or ((b[p + 1].toInt() and 0xff) shl 16) or
        ((b[p + 2].toInt() and 0xff) shl 8) or (b[p + 3].toInt() and 0xff)
    private fun tag(b: ByteArray, p: Int) = if (p + 4 <= b.size) String(b, p, 4, Charsets.ISO_8859_1) else ""
    private fun be(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
}
