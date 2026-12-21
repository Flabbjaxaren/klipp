package se.gendut.klipp.engine

import androidx.media3.common.C
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.extractor.HevcConfig
import java.io.File
import java.io.RandomAccessFile

/** Validate our single-video-track HEVC MP4 after muxing and before publishing.
 * Only sample descriptions are read. Do not scan media payloads for box names. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal object HdrOutputCheck {
    private data class Box(val type: String, val start: Long, val end: Long)

    private fun RandomAccessFile.children(start: Long, end: Long) = sequence {
        var pos = start
        while (pos < end) {
            require(end - pos >= 8)
            seek(pos)
            val size = readInt().toLong() and 0xffffffffL
            val type = ByteArray(4).also { readFully(it) }.toString(Charsets.US_ASCII)
            val length = when (size) {
                0L -> end - pos
                1L -> readLong()
                else -> size
            }
            require(length in (filePointer - pos)..(end - pos))
            pos += length
            yield(Box(type, filePointer, pos))
        }
    }

    private fun RandomAccessFile.payload(box: Box): ByteArray {
        require(box.end - box.start in 1..1_048_576)
        seek(box.start)
        return ByteArray((box.end - box.start).toInt()).also { readFully(it) }
    }

    fun verify(file: File, pq: Boolean, dolby: Boolean) {
        RandomAccessFile(file, "r").use { f ->
            var parents = sequenceOf(Box("file", 0, f.length()))
            for (name in listOf("moov", "trak", "mdia", "minf", "stbl", "stsd")) {
                parents = parents.flatMap { f.children(it.start, it.end) }.filter { it.type == name }
            }
            val entry = parents.flatMap { f.children(it.start + 8, it.end) }
                .single { it.type in setOf("hvc1", "hev1", "dvh1", "dvhe") }
            val extensions = f.children(entry.start + 78, entry.end).toList()
            val config = f.payload(extensions.single { it.type == "hvcC" })
            val stream = HevcConfig.parse(ParsableByteArray(config))
            check(stream.bitdepthLuma == 10 && stream.bitdepthChroma == 10) { "HEVC depth" }
            val transfer = if (pq) C.COLOR_TRANSFER_ST2084 else C.COLOR_TRANSFER_HLG
            // Some muxers write colour only in the SPS or only in the container.
            // If both declare it, a player choosing either must see the same signal.
            val colr = extensions.filter { it.type == "colr" }.map { f.payload(it) }
                .filter { it.size >= 4 && String(it, 0, 4, Charsets.US_ASCII) in setOf("nclc", "nclx") }
            for (bytes in colr) {
                val data = ParsableByteArray(bytes)
                data.skipBytes(4)
                check(data.readUnsignedShort() == 9) { "MP4 primaries" }
                check(data.readUnsignedShort() == if (pq) 16 else 18) { "MP4 transfer" }
                check(data.readUnsignedShort() == 9) { "MP4 matrix" }
                if (bytes[3] == 'x'.code.toByte()) {
                    val full = data.readUnsignedByte() and 128 != 0
                    check(stream.colorRange == -1 || full == (stream.colorRange == C.COLOR_RANGE_FULL)) { "MP4 range" }
                }
            }
            check(stream.colorTransfer == transfer || (colr.isNotEmpty() && stream.colorTransfer == -1)) { "HEVC transfer" }
            check(stream.colorSpace == C.COLOR_SPACE_BT2020 || (colr.isNotEmpty() && stream.colorSpace == -1)) { "HEVC primaries" }
            val dv = extensions.filter { it.type == "dvvC" || it.type == "dvcC" || it.type == "dvwC" }
            if (dolby) {
                val d = f.payload(dv.single())
                // Profile 8, HLG compatibility 4, RPU and base layer present, no enhancement layer.
                check(!pq && d.size >= 5 && (d[2].toInt() and 255) shr 1 == 8 &&
                    d[3].toInt() and 7 == 5 && (d[4].toInt() and 240) == 64) { "Dolby Vision 8.4" }
            } else check(dv.isEmpty() && !entry.type.startsWith("dv")) { "Unexpected Dolby Vision" }
        }
    }
}
