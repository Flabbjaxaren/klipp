package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.inspector.MediaExtractorCompat
import java.io.File
import java.io.RandomAccessFile

/**
 * Raw AC-3 and E-AC-3 files (.ac3, .eac3, .ec3: the sound of a film, as a disc or a film program puts it out). The engine
 * reads AC-3 only inside a container (MP4, Matroska) and refused the bare stream at import. On import the stream is put,
 * frame for frame and unchanged, into a Matroska sound file (.mka) in the project's media folder – the engine and the
 * player both read that – the way a picture is brought into a format they read ([Stills]). Nothing is decoded: the sound
 * is the file's own, and the phone's decoder plays it as it plays AC-3 in a film.
 */
@OptIn(UnstableApi::class)
object RawAc3 {
    private val MIMES = setOf(MediaFormat.MIMETYPE_AUDIO_AC3, MediaFormat.MIMETYPE_AUDIO_EAC3, MediaFormat.MIMETYPE_AUDIO_EAC3_JOC)

    /** Whether [head] (a file's first bytes) starts as a bare AC-3 or E-AC-3 stream (a sync word, or an ID3 tag first). */
    fun sniff(head: ByteArray): Boolean = head.size >= 2 &&
        ((head[0].toInt() and 0xFF) == 0x0B && (head[1].toInt() and 0xFF) == 0x77 ||
            head.size >= 3 && head[0] == 'I'.code.toByte() && head[1] == 'D'.code.toByte() && head[2] == '3'.code.toByte())

    /** Whether the file at [uri] is a bare AC-3/E-AC-3 stream: so it starts, and the player reads one such track from it. */
    fun isRaw(context: Context, uri: Uri): Boolean {
        val head = runCatching { context.contentResolver.openInputStream(uri)?.use { s -> ByteArray(4).also { b -> var k = 0; while (k < 4) { val r = s.read(b, k, 4 - k); if (r < 0) break; k += r } } } }.getOrNull()
            ?: return false
        if (!sniff(head)) return false
        val ex = MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        return try {
            ex.setDataSource(uri, 0)
            ex.trackCount == 1 && ex.getTrackFormat(0).getString(MediaFormat.KEY_MIME) in MIMES
        } catch (_: Exception) {
            false
        } finally {
            runCatching { ex.release() }
        }
    }

    /** The stream at [uri] written into [out] as a Matroska sound file, frame for frame. */
    fun remux(context: Context, uri: Uri, out: File) {
        val ex = MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            ex.setDataSource(uri, 0)
            val f = ex.getTrackFormat(0)
            val mime = f.getString(MediaFormat.KEY_MIME)
            require(ex.trackCount == 1 && mime in MIMES) { "not an AC-3 stream" }
            ex.selectTrack(0)
            val part = File(out.path + ".part")
            try {
                RandomAccessFile(part, "rw").use { raf ->
                    raf.setLength(0)
                    val w = MkaWriter(raf, if (mime == MediaFormat.MIMETYPE_AUDIO_AC3) "A_AC3" else "A_EAC3",
                        f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    var buf = java.nio.ByteBuffer.allocate(64 * 1024)
                    var last = -1L
                    var step = 0L
                    while (ex.sampleTrackIndex >= 0) {
                        val size = ex.sampleSize.toInt()
                        if (size > buf.capacity()) buf = java.nio.ByteBuffer.allocate(size)
                        buf.clear()
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) break
                        val t = ex.sampleTime
                        if (last >= 0) step = t - last
                        last = t
                        w.add(t, buf.array(), n)
                        if (!ex.advance()) break
                    }
                    check(last >= 0) { "no sound in the file" }
                    w.finish(last + step)
                }
                check(part.renameTo(out)) { "Cannot write the sound file" }
            } catch (e: Throwable) {
                part.delete()
                throw e
            }
        } finally {
            runCatching { ex.release() }
        }
    }

    /**
     * A Matroska file of one sound track, written front to back: header, seek index (to the info, the track and the cue
     * list, so players can seek), clusters of about a second, the cue list (one cue per cluster); sizes, the cue list's
     * place and the duration are filled in at the end. Times in milliseconds (the default time scale).
     */
    internal class MkaWriter(private val raf: RandomAccessFile, codec: String, rate: Int, channels: Int) {
        private val segmentSizeAt: Long
        private val segmentStart: Long
        private val cuesSeekAt: Long
        private val durationAt: Long
        private val cluster = java.io.ByteArrayOutputStream()
        private var clusterMs = -1L
        private val cues = ArrayList<Pair<Long, Long>>()

        init {
            raf.write(el(0x1A45DFA3, uint(0x4286, 1) + uint(0x42F7, 1) + uint(0x42F2, 4) + uint(0x42F3, 8) + str(0x4282, "matroska") +
                uint(0x4287, 4) + uint(0x4285, 2)))
            raf.write(id(0x18538067))
            segmentSizeAt = raf.filePointer
            raf.write(byteArrayOf(0x01, 0, 0, 0, 0, 0, 0, 0))
            segmentStart = raf.filePointer
            // the seek index: info, tracks and cues, each place in 8 bytes (the cues' is filled in at the end)
            fun seek(target: Int, at: Long) = el(0x4DBB, el(0x53AB, id(target)) + byteArrayOf(0x53, 0xAC.toByte(), 0x88.toByte()) + be(at, 8))
            val head = 4 + 1 + 3 * 21
            val info = el(0x1549A966, uint(0x2AD7B1, 1_000_000) + byteArrayOf(0x44, 0x89.toByte(), 0x88.toByte()) + be(0, 8) +
                str(0x4D80, "Klipp") + str(0x5741, "Klipp"))
            val tracks = el(0x1654AE6B, el(0xAE, uint(0xD7, 1) + uint(0x73C5, 1) + uint(0x83, 2) + uint(0x9C, 0) + str(0x86, codec) +
                str(0x22B59C, "und") + el(0xE1, byteArrayOf(0xB5.toByte(), 0x88.toByte()) + be(java.lang.Double.doubleToLongBits(rate.toDouble()), 8) + uint(0x9F, channels.toLong()))))
            val seekHead = el(0x114D9B74, seek(0x1549A966, head.toLong()) + seek(0x1654AE6B, (head + info.size).toLong()) + seek(0x1C53BB6B, 0))
            check(seekHead.size == head)
            val seekAt = raf.filePointer
            raf.write(seekHead)
            cuesSeekAt = seekAt + head - 8
            val infoAt = raf.filePointer
            raf.write(info)
            durationAt = infoAt + 4 + 1 + 7 + 3
            raf.write(tracks)
        }

        /** A frame of [len] bytes at [timeUs]. */
        fun add(timeUs: Long, data: ByteArray, len: Int) {
            val ms = (timeUs + 500) / 1000
            if (clusterMs < 0 || ms - clusterMs >= 1000) {
                flush()
                clusterMs = ms
                cluster.write(uint(0xE7, ms))
            }
            val rel = (ms - clusterMs).toInt()
            val body = byteArrayOf(0x81.toByte(), (rel shr 8).toByte(), rel.toByte(), 0x80.toByte())
            cluster.write(id(0xA3))
            cluster.write(size((body.size + len).toLong()))
            cluster.write(body)
            cluster.write(data, 0, len)
        }

        private fun flush() {
            if (cluster.size() == 0) return
            cues += clusterMs to (raf.filePointer - segmentStart)
            raf.write(id(0x1F43B675))
            raf.write(size(cluster.size().toLong()))
            raf.write(cluster.toByteArray())
            cluster.reset()
        }

        /** Writes the last cluster and the cue list, and fills in the sizes, the cues' place and the duration ([endUs]). */
        fun finish(endUs: Long) {
            flush()
            val cuesAt = raf.filePointer - segmentStart
            val points = java.io.ByteArrayOutputStream()
            for ((ms, at) in cues) points.write(el(0xBB, uint(0xB3, ms) + el(0xB7, uint(0xF7, 1) + uint(0xF1, at))))
            raf.write(el(0x1C53BB6B, points.toByteArray()))
            val end = raf.filePointer
            raf.seek(segmentSizeAt); raf.write(byteArrayOf(0x01) + be(end - segmentStart, 7))
            raf.seek(cuesSeekAt); raf.write(be(cuesAt, 8))
            raf.seek(durationAt); raf.write(be(java.lang.Double.doubleToLongBits(endUs / 1000.0), 8))
            raf.seek(end)
        }

        companion object {
            fun id(v: Int): ByteArray {
                val n = when { v > 0xFFFFFF -> 4; v > 0xFFFF -> 3; v > 0xFF -> 2; else -> 1 }
                return be(v.toLong(), n)
            }
            fun be(v: Long, n: Int) = ByteArray(n) { i -> (v ushr (8 * (n - 1 - i))).toByte() }
            fun size(n: Long): ByteArray {
                var len = 1
                while (len < 8 && n >= (1L shl (7 * len)) - 1) len++
                val b = be(n, len)
                b[0] = (b[0].toInt() or (0x80 ushr (len - 1))).toByte()
                return b
            }
            fun el(i: Int, body: ByteArray) = id(i) + size(body.size.toLong()) + body
            fun uint(i: Int, v: Long): ByteArray {
                var n = 1
                while (n < 8 && (v ushr (8 * n)) != 0L) n++
                return el(i, be(v, n))
            }
            fun uint(i: Int, v: Int) = uint(i, v.toLong())
            fun str(i: Int, s: String) = el(i, s.toByteArray(Charsets.US_ASCII))
        }
    }
}
