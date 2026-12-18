package se.gendut.klipp.engine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * An export that keeps HDR (HDR · keep, Dolby Vision): what the app adds to the picture itself in SDR made HDR.
 *
 * - Titles and captions (SDR pictures) are drawn into the chain's linear BT.2020 light at the signal's reference white
 *   ([white], [matrix]; Media3's side: KlippSdrOverlay). Before, the export stopped at once: Media3 took them for Ultra HDR
 *   pictures and wanted a gain map.
 * - Empty stretches (between clips, a layer's, a title after the last clip) are a short black HDR video ([black]) clipped
 *   to each – the blank image (SDR) stopped the export partway ("configured for HDR output, but received SDR input").
 *
 * [white]: where SDR white goes, BT.2408's 203 cd/m² – in HLG at 75 % of the signal, in PQ at 203 cd/m² (the chain's linear
 * light is 1 = 1000 cd/m² for PQ too: Media3 scales PQ's EOTF by 10 on the way in and back on the way out).
 */
class HdrKeep(val pq: Boolean, val black: File?, val blackSec: Double) {
    val white: Float get() = if (pq) PQ_WHITE else HLG_WHITE

    /** The longest piece of the black file one item takes (it starts at [BLACK_IN_S], room left at the end). */
    val pieceSec: Double get() = blackSec - BLACK_IN_S - 1.0

    companion object {
        /** HLG: the signal 0.75 back to linear light, as Media3's shaders do (BT.2100's inverse OETF, 1 = the signal's top). */
        val HLG_WHITE: Float = run {
            val a = 0.17883277; val b = 0.28466892; val c = 0.55991073
            ((b + kotlin.math.exp((0.75 - c) / a)) / 12.0).toFloat()
        }
        /** PQ: 203 cd/m² in the chain's linear light, 1 = 1000 cd/m² (scaleHdrLuminance; 0.0203 made titles 20 cd/m²). */
        const val PQ_WHITE = 0.203f

        /** Where an item starts reading the black file (seconds): a frame there, and 1 ms before it for the lead. */
        const val BLACK_IN_S = 1.0
        /** The black file's length (seconds); longer stretches take several pieces. */
        const val BLACK_LENGTH_S = 20.0
        private const val W = 640
        private const val H = 360
        /** MediaCodecInfo.CodecCapabilities.COLOR_FormatYUVP010 (named from Android 13; HDR encoders before take it too). */
        private const val P010 = 54

        /** Linear BT.709 → BT.2020 (ITU-R BT.2087), scaled to [white]; column-major for GL, alpha unchanged. */
        fun matrix(white: Float): FloatArray = floatArrayOf(
            0.6274f * white, 0.0691f * white, 0.0164f * white, 0f,
            0.3293f * white, 0.9195f * white, 0.0880f * white, 0f,
            0.0433f * white, 0.0114f * white, 0.8956f * white, 0f,
            0f, 0f, 0f, 1f,
        )

        /**
         * Blocking (probes, may encode). The export keeps HDR in the transfer of its first HDR clip (the bottom track's first,
         * else any track's) – Media3 keeps the first input's; the black file in that transfer at the export's frame rate.
         */
        fun forExport(context: Context, s: Snapshot, uriOf: (Long) -> Uri?, fps: Double): HdrKeep {
            val pq = keepsPq(context, s, uriOf)
            val rate = Math.round(fps.takeIf { it.isFinite() && it >= 1.0 } ?: 30.0).toInt().coerceIn(1, 240)
            val f = black(context, pq, rate)
            se.gendut.klipp.CrashReport.note("export: keeps HDR in ${if (pq) "PQ" else "HLG"}; black for empty stretches ${if (f != null) "made" else "NOT made"}")
            return HdrKeep(pq, f, BLACK_LENGTH_S)
        }

        /**
         * Blocking (probes). An export that keeps HDR keeps PQ: the first HDR clip (the bottom seen track's first, else any
         * seen track's; disabled clips left out) is PQ – Media3 keeps the first input's transfer.
         */
        fun keepsPq(context: Context, s: Snapshot, uriOf: (Long) -> Uri?): Boolean {
            // (the tracks and clips the picture is made of: a hidden track's or a disabled clip's file isn't an input)
            val clips = s.visibleVideo().sequence?.video.orEmpty().withIndex().flatMap { (i, t) -> t.clips.filter { it.text == null }.map { i to it } }
                .sortedWith(compareBy({ it.first }, { it.second.start })).map { it.second }
            val kind = clips.asSequence().mapNotNull { uriOf(it.item) }.distinct()
                .mapNotNull { runCatching { VideoHdr.of(context, it) }.getOrNull() }.firstOrNull()
            return kind == VideoHdr.Kind.PQ
        }

        /** The black file (made once per transfer and frame rate, kept in the cache); null when the phone can't make it. */
        @Synchronized
        fun black(context: Context, pq: Boolean, rate: Int): File? {
            val out = File(context.cacheDir, "hdr_black_v1_${if (pq) "pq" else "hlg"}_$rate.mp4")
            if (out.length() > 0L) return out
            val tmp = File(out.path + ".part")
            return runCatching { encode(tmp, pq, rate); if (!tmp.renameTo(out)) error("rename") ; out }
                .onFailure { se.gendut.klipp.CrashReport.note("export: HDR black not made: ${it.javaClass.simpleName}: ${it.message}"); tmp.delete() }
                .getOrNull()
        }

        /** An HEVC Main 10 encoder that takes P010. */
        private fun encoder(): String? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { ci ->
            ci.isEncoder && ci.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } && runCatching {
                val caps = ci.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC)
                caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 } && P010 in caps.colorFormats
            }.getOrDefault(false)
        }?.name

        private fun encode(file: File, pq: Boolean, rate: Int) {
            val name = encoder() ?: error("no HEVC Main 10 encoder taking P010")
            val frames = Math.ceil(BLACK_LENGTH_S * rate).toInt()
            val f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, W, H).apply {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_FORMAT, P010)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, if (pq) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, rate)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            val codec = MediaCodec.createByCodecName(name)
            var muxer: MediaMuxer? = null
            var muxing = false
            try {
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                val m = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4).also { muxer = it }
                var track = -1
                var sent = 0
                var inputDone = false
                var written = 0
                val info = MediaCodec.BufferInfo()
                val deadline = System.nanoTime() + 60_000_000_000L
                while (true) {
                    check(System.nanoTime() < deadline) { "timed out after $written frames" }
                    if (!inputDone) {
                        val i = codec.dequeueInputBuffer(5_000)
                        if (i >= 0) {
                            val pts = sent * 1_000_000L / rate
                            if (sent >= frames) {
                                codec.queueInputBuffer(i, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                codec.queueInputBuffer(i, 0, fillBlack(codec, i), pts, 0); sent++
                            }
                        }
                    }
                    val o = codec.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        track = m.addTrack(codec.outputFormat); m.start(); muxing = true
                    } else if (o >= 0) {
                        val buf = codec.getOutputBuffer(o)
                        if (buf != null && info.size > 0 && muxing && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            buf.position(info.offset); buf.limit(info.offset + info.size); m.writeSampleData(track, buf, info); written++
                        }
                        codec.releaseOutputBuffer(o, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
                check(written >= frames) { "$written of $frames frames" }
                m.stop(); muxing = false
                se.gendut.klipp.CrashReport.note("export: HDR black made ($name, ${if (pq) "PQ" else "HLG"}, $frames frames at $rate)")
            } finally {
                runCatching { codec.stop() }; runCatching { codec.release() }
                runCatching { if (muxing) muxer?.stop() }; runCatching { muxer?.release() }
            }
        }

        /** One black P010 frame (limited range: Y 64, Cb and Cr 512, in a sample's top 10 bits) into input buffer [i]; its size. */
        private fun fillBlack(c: MediaCodec, i: Int): Int {
            val y = sample(64); val uv = sample(512)
            val img = c.getInputImage(i)
            if (img != null) {
                val p = img.planes
                rows(p[0].buffer, p[0].rowStride, p[0].pixelStride, W, H, y)
                // Cb and Cr: interleaved (one buffer each, overlapping) or planar – every sample the same, row by row
                rows(p[1].buffer, p[1].rowStride, p[1].pixelStride, W / 2, H / 2, uv)
                rows(p[2].buffer, p[2].rowStride, p[2].pixelStride, W / 2, H / 2, uv)
                return c.getInputBuffer(i)?.capacity() ?: (W * H * 3)
            }
            // no image: packed P010 (Y rows, then Cb Cr interleaved)
            val b = c.getInputBuffer(i) ?: error("no input buffer")
            b.clear(); b.order(ByteOrder.LITTLE_ENDIAN)
            repeat(W * H) { b.putShort(y) }
            repeat(W * H / 2) { b.putShort(uv) }
            return b.position()
        }

        private fun sample(v: Int): Short = (v shl 6).toShort()

        /** [w]×[h] samples of value [v] (16 bits, little-endian) into [b], [pixelStride] bytes apart, [rowStride] a row. */
        private fun rows(b: ByteBuffer, rowStride: Int, pixelStride: Int, w: Int, h: Int, v: Short) {
            val lo = (v.toInt() and 0xff).toByte(); val hi = (v.toInt() shr 8 and 0xff).toByte()
            // one row's bytes: every sample at its stride, the bytes between (the other plane's samples) the same value too
            val len = (w - 1) * pixelStride + 2
            val row = ByteArray(len) { k -> if (k % 2 == 0) lo else hi }
            for (r in 0 until h) {
                val at = r * rowStride
                if (at >= b.capacity()) break
                val n = minOf(len, b.capacity() - at)
                b.position(at); b.put(row, 0, n)
            }
            b.rewind()
        }
    }
}
