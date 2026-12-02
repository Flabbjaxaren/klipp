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

    fun set(file: File, ms: Long) {
        val t = ms / 1000 + EPOCH_1904
        RandomAccessFile(file, "rw").use { f -> walk(f, 0, f.length(), t, 0) }
    }

    /** The boxes in [start, end): the time fields of mvhd / tkhd / mdhd, and down into moov, trak and mdia. */
    private fun walk(f: RandomAccessFile, start: Long, end: Long, t: Long, depth: Int) {
        var pos = start
        while (pos + 8 <= end) {
            f.seek(pos)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            var header = 8L
            if (size == 1L) { size = f.readLong(); header = 16 }
            else if (size == 0L) size = end - pos
            if (size < header || pos + size > end) return
            when (type) {
                "moov", "trak", "mdia" -> if (depth < 4) walk(f, pos + header, pos + size, t, depth + 1)
                "mvhd", "tkhd", "mdhd" -> {
                    f.seek(pos + header)
                    val version = f.readUnsignedByte()
                    f.skipBytes(3)
                    if (version == 1) { f.writeLong(t); f.writeLong(t) } else { f.writeInt(t.toInt()); f.writeInt(t.toInt()) }
                }
            }
            pos += size
        }
    }

    /** The creation time written in an MP4 (mvhd), ms; null if it has none or none worth keeping (0, 1904 or 1970). */
    fun read(file: File): Long? = runCatching {
        RandomAccessFile(file, "r").use { f -> find(f, 0, f.length(), 0) }
    }.getOrNull()

    private fun find(f: RandomAccessFile, start: Long, end: Long, depth: Int): Long? {
        var pos = start
        while (pos + 8 <= end) {
            f.seek(pos)
            var size = f.readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { f.readFully(it) }.toString(Charsets.US_ASCII)
            var header = 8L
            if (size == 1L) { size = f.readLong(); header = 16 }
            else if (size == 0L) size = end - pos
            if (size < header || pos + size > end) return null
            when (type) {
                "moov" -> if (depth < 2) return find(f, pos + header, pos + size, depth + 1)
                "mvhd" -> {
                    f.seek(pos + header)
                    val version = f.readUnsignedByte()
                    f.skipBytes(3)
                    val t = if (version == 1) f.readLong() else f.readInt().toLong() and 0xffffffffL
                    return if (t <= EPOCH_1904) null else (t - EPOCH_1904) * 1000
                }
            }
            pos += size
        }
        return null
    }
}
