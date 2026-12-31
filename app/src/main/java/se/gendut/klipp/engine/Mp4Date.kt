package se.gendut.klipp.engine

import java.io.File
import java.io.RandomAccessFile

/**
 * Sets an MP4's creation and modification times (mvhd, and each track's tkhd and mdhd). Android's media scanner takes
 * the file's date – what galleries sort by – from them. Only those time fields are rewritten, in place; nothing moves.
 */
internal object Mp4Date {
    /** Seconds from 1904-01-01 (the MP4 epoch) to 1970-01-01. */
    private const val EPOCH_1904 = 2_082_844_800L

    private const val UINT_MAX = 0xffff_ffffL

    fun set(file: File, ms: Long) {
        if (ms < -EPOCH_1904 * 1000) return
        val t = ms / 1000 + EPOCH_1904
        RandomAccessFile(file, "rw").use { f -> walk(f, 0, f.length(), t, 0) }
    }

    private class Box(val type: String, val body: Long, val end: Long)

    /** Check sizes against the enclosing box before adding offsets, even for 64-bit sizes. */
    private fun header(f: RandomAccessFile, pos: Long, end: Long): Box? {
        val remaining = end - pos
        if (remaining < 8) return null
        f.seek(pos)
        val short = f.readInt().toLong() and UINT_MAX
        val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
        val size = when (short) {
            0L -> remaining
            1L -> if (remaining >= 16) f.readLong() else return null
            else -> short
        }
        val body = f.filePointer
        if (size < body - pos || size > remaining) return null
        return Box(type, body, pos + size)
    }

    /** Position at creation time only if both timestamps fit. Null for unknown or incomplete layouts. */
    private fun wideTimes(f: RandomAccessFile, box: Box): Boolean? {
        val bytes = box.end - box.body
        if (bytes < 12) return null
        f.seek(box.body)
        return when (f.readInt() ushr 24) { // version and flags
            0 -> false
            1 -> if (bytes >= 20) true else null
            else -> null
        }
    }

    private fun walk(f: RandomAccessFile, start: Long, end: Long, t: Long, depth: Int) {
        var pos = start
        while (pos < end) {
            val box = header(f, pos, end) ?: return
            pos = box.end
            when (box.type) {
                "moov", "trak", "mdia" -> if (depth < 4) walk(f, box.body, box.end, t, depth + 1)
                "mvhd", "tkhd", "mdhd" -> when (wideTimes(f, box)) {
                    true -> { f.writeLong(t); f.writeLong(t) }
                    false -> if (t <= UINT_MAX) { f.writeInt(t.toInt()); f.writeInt(t.toInt()) }
                    null -> continue
                }
            }
        }
    }

    /** The creation time written in an MP4 (mvhd), ms; null if it has none or none worth keeping (0, 1904 or 1970). */
    fun read(file: File): Long? = runCatching {
        RandomAccessFile(file, "r").use { f -> find(f, 0, f.length(), 0) }
    }.getOrNull()

    private fun find(f: RandomAccessFile, start: Long, end: Long, depth: Int): Long? {
        var pos = start
        while (pos < end) {
            val box = header(f, pos, end) ?: return null
            pos = box.end
            when (box.type) {
                "moov" -> if (depth < 2) return find(f, box.body, box.end, depth + 1)
                "mvhd" -> {
                    val wide = wideTimes(f, box) ?: continue
                    val t = if (wide) f.readLong() else f.readInt().toLong() and UINT_MAX
                    if (t <= EPOCH_1904 || t > Long.MAX_VALUE / 1000 + EPOCH_1904) return null
                    return (t - EPOCH_1904) * 1000
                }
            }
        }
        return null
    }
}
