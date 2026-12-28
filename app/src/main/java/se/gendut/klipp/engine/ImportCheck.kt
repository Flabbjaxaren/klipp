package se.gendut.klipp.engine

import android.content.Context
import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo.CodecProfileLevel
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.MediaFormatUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.inspector.MediaExtractorCompat
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.util.concurrent.ConcurrentHashMap

/**
 * Whether a picked file can be used, asked before it is imported. The engine reads more than the phone does, so a file
 * the phone can't decode came in without a word – a black picture or no sound in the preview – and the export then
 * stopped with a bare "Codec exception" or "Asset loader error" (the full test of 2026-12-17: MPEG-2, Motion JPEG, DNxHD,
 * H.264 High 10, HEVC 4:2:2, ALAC). Now such a file is refused at import and the user is told which file and why.
 *
 * - MPEG transport and program streams (.ts, .mts, .m2ts, .mpg …) are refused: the phone's and the player's readings
 *   of when their sound starts differ by up to half a second, so the export's timing check stops them anyway, and the
 *   phone reads .m2ts not at all.
 * - A file the player (Media3) can't read is refused; so is one whose picture has no decoder on the phone, or whose
 *   decoder fails on its first frames (the phone has an H.264 decoder, but not for 10-bit H.264).
 * - A sound-only file whose sound can't be decoded is refused; a film with a picture whose sound can't be decoded comes
 *   in, with a word that its sound must be muted before the export. A lossless sound (ALAC, FLAC) that decodes to
 *   nothing but digital silence from packets that clearly hold sound counts as not decoded: the OnePlus's ALAC decoder
 *   gives silence for ALAC in a MOV (and fails on it in an M4A) – the export came out silent without a word.
 *
 * Files Klipp makes playable itself pass: ProRes and CineForm (converted, see [ProRes]), APV on a phone without an APV
 * decoder (converted when the user allows it, [ProRes.apvAsk]), and Klipp's own files
 * (developed RAW video, placeholders, pictures). Only a definite failure refuses: a decoder that neither fails nor gives
 * a frame within the time allowed lets the file in, as before, and so does one that is only busy – the preview, a proxy
 * or an export can hold the phone's decoders. A refusal is never remembered: picked again, the file is tried again.
 */
@OptIn(UnstableApi::class)
object ImportCheck {
    sealed interface Verdict
    data object Fine : Verdict
    /** Not imported: [why] is said to the user. */
    data class Refused(val why: String) : Verdict
    /** Imported, with [why] said: its sound can't be decoded. */
    data class SoundWarning(val why: String) : Verdict

    /**
     * The kinds of stream (mime, profile, size …) that have decoded in this session: not tried again. Failures aren't kept
     * – one from a decoder that was busy refused every file of its kind until the app was restarted.
     */
    private val decoded: MutableSet<String> = ConcurrentHashMap.newKeySet()

    // ------------------------------------------------------------------ first bytes

    /** An MPEG transport stream (188-byte packets, or 192 with a time code first, as in .m2ts) or program stream. */
    fun mpegStream(head: ByteArray): Boolean {
        fun at(i: Int) = if (i < head.size) head[i].toInt() and 0xFF else -1
        val ts = (at(0) == 0x47 && at(188) == 0x47 && at(376) == 0x47) || (at(4) == 0x47 && at(196) == 0x47 && at(388) == 0x47)
        // a pack header (program stream), or an MPEG-1/2 video sequence header (a raw .m1v/.m2v stream)
        val ps = at(0) == 0 && at(1) == 0 && at(2) == 1 && (at(3) == 0xBA || at(3) == 0xB3)
        return ts || ps
    }

    /** A picture format the engine reads but the phone doesn't show (named so the refusal says "picture"). */
    fun otherPicture(head: ByteArray, name: String): Boolean {
        fun starts(vararg b: Int) = head.size >= b.size && b.indices.all { (head[it].toInt() and 0xFF) == b[it] }
        val ext = name.substringAfterLast('.', "").lowercase()
        return starts(0x76, 0x2F, 0x31, 0x01) || // OpenEXR
            starts('S'.code, 'D'.code, 'P'.code, 'X'.code) || starts('X'.code, 'P'.code, 'D'.code, 'S'.code) || // DPX
            starts('#'.code, '?'.code) || // Radiance HDR
            starts('8'.code, 'B'.code, 'P'.code, 'S'.code) || // PSD
            ext in setOf("tga", "exr", "dpx", "hdr", "psd")
    }

    // ------------------------------------------------------------------ the check

    /** Checks the file [uri] (named [name]) before import. */
    fun check(context: Context, uri: Uri, name: String): Verdict {
        val head = runCatching { context.contentResolver.openInputStream(uri)?.use { s -> readHead(s, 1024) } }.getOrNull()
            ?: return Fine // (not readable now: the import itself says so)
        if (mpegStream(head)) return Refused(Str.t(R.string.import_mpeg_stream, name))
        // ProRes and CineForm: converted for the phone after the import
        if (runCatching { ProRes.probe(context, uri) }.getOrDefault(false)) return Fine
        // APV on a phone without an APV decoder: comes in, and the user is asked whether a playable copy is made (the
        // probe above put it on the question) – refused before, with no way to use the file
        if (ProRes.isApvSource(uri)) return Fine
        val ex = MediaExtractorCompat(PlayerExtractors.factory(), androidx.media3.datasource.DefaultDataSource.Factory(context))
        try {
            try {
                ex.setDataSource(uri, 0)
            } catch (e: Exception) {
                if (otherPicture(head, name)) return Refused(Str.t(R.string.import_picture_unsupported, name))
                // (the phone's own reader as a second opinion: what it reads is left as before)
                if (deviceReads(context, uri)) return Fine
                se.gendut.klipp.CrashReport.note("import check: $name unreadable by the player (${e.javaClass.simpleName}: ${e.message})")
                return Refused(Str.t(R.string.import_unreadable_file, name))
            }
            val formats = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
            val video = formats.indexOfFirst { it.mime().startsWith("video/") }
            val audio = formats.indices.filter { formats[it].mime().startsWith("audio/") }
            if (video < 0) {
                // a picture track the player doesn't know (DNxHD in a MOV): seen by the file's own boxes
                val boxes = runCatching { context.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                    java.io.FileInputStream(pfd.fileDescriptor).channel.let { QtBoxes.of(it) } } }.getOrNull()
                boxes?.video?.firstOrNull()?.let { fourcc ->
                    return Refused(Str.t(R.string.import_video_undecodable, name, fourccName(fourcc)))
                }
                if (audio.isEmpty()) return Refused(Str.t(if (otherPicture(head, name)) R.string.import_picture_unsupported else R.string.import_unreadable_file, name))
            } else {
                val f = formats[video]
                if (videoDecodes(context, ex, video, f) == false) {
                    se.gendut.klipp.CrashReport.note("import check: $name refused, video ${f.mime()} profile ${f.int(MediaFormat.KEY_PROFILE)}")
                    return Refused(Str.t(R.string.import_video_undecodable, name, videoName(f)))
                }
            }
            val bad = audio.filter { audioDecodes(ex, it, formats[it]) == false }
            if (bad.isEmpty()) return Fine
            val what = audioName(formats[bad.first()])
            se.gendut.klipp.CrashReport.note("import check: $name sound ${formats[bad.first()].mime()} undecodable (${bad.size} of ${audio.size})")
            return if (video < 0 && bad.size == audio.size) Refused(Str.t(R.string.import_sound_undecodable, name, what))
            else SoundWarning(Str.t(R.string.import_sound_warning, name, what))
        } catch (e: Exception) {
            // (a check that fails in itself refuses nothing)
            se.gendut.klipp.CrashReport.note("import check: $name not checked (${e.javaClass.simpleName}: ${e.message})")
            return Fine
        } finally {
            runCatching { ex.release() }
        }
    }

    private fun readHead(s: java.io.InputStream, n: Int): ByteArray {
        val b = ByteArray(n)
        var k = 0
        while (k < n) { val r = s.read(b, k, n - k); if (r < 0) break; k += r }
        return b.copyOf(k)
    }

    private fun deviceReads(context: Context, uri: Uri): Boolean = runCatching {
        val x = android.media.MediaExtractor()
        try {
            x.setDataSource(context, uri, null)
            x.trackCount > 0
        } finally { x.release() }
    }.getOrDefault(false)

    private fun MediaFormat.mime() = getString(MediaFormat.KEY_MIME).orEmpty()

    /** The codec string the player read ("hvc1.4.10.L120.B0"): names the profile when the format has no profile key. */
    private const val KEY_CODECS = "codecs-string"

    /** The decoder's set-up data (csd-0, csd-1) as a short hash: two streams of one type can differ only there. */
    private fun csd(f: MediaFormat): Int = (0..2).fold(17) { h, i ->
        val b = if (f.containsKey("csd-$i")) f.getByteBuffer("csd-$i") else null
        31 * h + (b?.let { val d = it.duplicate(); d.rewind(); val a = ByteArray(d.remaining()); d.get(a); a.contentHashCode() } ?: 0)
    }
    private fun MediaFormat.int(k: String): Int? = if (containsKey(k)) runCatching { getInteger(k) }.getOrNull() else null

    // ------------------------------------------------------------------ trial decodes

    /**
     * Whether the picture decodes: the decoders the player would pick (in its order, falling back as it does when one
     * can't be set up) given the first frames, to a surface as in playback. true = a frame came out; false = no decoder,
     * or the one that took the stream failed; null = not known: neither within the time allowed, or a decoder that could
     * have taken it was busy (what a fallback says of the stream then doesn't count against it).
     */
    private fun videoDecodes(context: Context, ex: MediaExtractorCompat, track: Int, f: MediaFormat): Boolean? {
        val key = listOf("v", f.mime(), f.int(MediaFormat.KEY_PROFILE), f.int(MediaFormat.KEY_LEVEL), f.int(MediaFormat.KEY_WIDTH), f.int(MediaFormat.KEY_HEIGHT),
            f.int(MediaFormat.KEY_COLOR_TRANSFER), f.getString(KEY_CODECS), csd(f)).joinToString("|")
        if (key in decoded) return true
        val format = MediaFormatUtil.createFormatFromMediaFormat(f)
        val listed = try {
            MediaCodecUtil.getDecoderInfosSoftMatch(MediaCodecSelector.DEFAULT, format, false, false)
        } catch (e: MediaCodecUtil.DecoderQueryException) {
            // (the phone's list couldn't be read: not the same as no decoder)
            return null
        }
        if (listed.isEmpty()) return false
        val infos = MediaCodecUtil.getDecoderInfosSortedByFormatSupport(context, listed, format)
        val st = SurfaceTexture(false)
        val surface = Surface(st)
        var busy = false
        try {
            for (info in infos.take(3)) {
                // (the phone lists it: one that can't be made now is no word on the stream)
                val codec = try { MediaCodec.createByCodecName(info.name) } catch (e: Exception) {
                    se.gendut.klipp.CrashReport.note("import check: ${info.name} not to be had (${e.javaClass.simpleName}: ${e.message})")
                    busy = true
                    continue
                }
                try {
                    val fmt = MediaFormat().apply {
                        for (k in f.keys) when (f.getValueTypeForKey(k)) {
                            MediaFormat.TYPE_INTEGER -> setInteger(k, f.getInteger(k))
                            MediaFormat.TYPE_LONG -> setLong(k, f.getLong(k))
                            MediaFormat.TYPE_FLOAT -> setFloat(k, f.getFloat(k))
                            MediaFormat.TYPE_STRING -> setString(k, f.getString(k))
                            MediaFormat.TYPE_BYTE_BUFFER -> setByteBuffer(k, f.getByteBuffer(k))
                            MediaFormat.TYPE_NULL -> {}
                        }
                        setString(MediaFormat.KEY_MIME, info.codecMimeType)
                    }
                    try {
                        codec.configure(fmt, surface, null, 0)
                        codec.start()
                    } catch (e: Exception) {
                        // (set up failed: the player tries the next decoder too)
                        if (CodecLoss.busy(e)) busy = true
                        continue
                    }
                    val r = trial(codec, ex, track, video = true, lossless = false)
                    se.gendut.klipp.CrashReport.note("import check: ${info.name} on ${f.mime()} → $r")
                    if (r == true) decoded += key
                    return if (r == false && busy) null else r
                } finally {
                    runCatching { codec.release() }
                }
            }
            return if (busy) null else false
        } finally {
            surface.release()
            st.release()
        }
    }

    /** Whether the sound track decodes, with the decoder the app's own sound reading takes (by type); null as in [videoDecodes]. */
    private fun audioDecodes(ex: MediaExtractorCompat, track: Int, f: MediaFormat): Boolean? {
        val key = listOf("a", f.mime(), f.int(MediaFormat.KEY_PROFILE), f.int(MediaFormat.KEY_SAMPLE_RATE), f.int(MediaFormat.KEY_CHANNEL_COUNT),
            f.int(MediaFormat.KEY_PCM_ENCODING), csd(f)).joinToString("|")
        if (key in decoded) return true
        val codec = try { MediaDecoder.audio(f.mime()) } catch (e: Exception) {
            return if (AudioStreams.hasDecoder(f.mime())) null else false
        }
        try {
            try {
                codec.configure(f, null, null, 0)
                codec.start()
            } catch (e: Exception) {
                return if (CodecLoss.busy(e)) null else false
            }
            val r = trial(codec, ex, track, video = false, lossless = f.mime() in LOSSLESS)
            se.gendut.klipp.CrashReport.note("import check: ${codec.name} on ${f.mime()} → $r")
            if (r == true) decoded += key
            return r
        } finally {
            runCatching { codec.release() }
        }
    }

    private val LOSSLESS = setOf("audio/alac", MediaFormat.MIMETYPE_AUDIO_FLAC)

    /**
     * Feeds the track's first samples until decoded output comes: true, false on a codec error, null on time or when the
     * phone took the decoder back ([CodecLoss.busy]). A
     * [lossless] sound is decoded further, ~[LOSSLESS_BLOCKS] blocks: nothing but zeros out of packets averaging more
     * than [SILENT_PACKET] bytes – digital silence packs into a few bytes a packet in a lossless codec – is false.
     */
    private fun trial(codec: MediaCodec, ex: MediaExtractorCompat, track: Int, video: Boolean, lossless: Boolean): Boolean? =
        trial(MediaDecoder.Device(codec), ex, track, video, lossless)

    private fun trial(codec: MediaDecoder, ex: MediaExtractorCompat, track: Int, video: Boolean, lossless: Boolean): Boolean? {
        for (i in 0 until ex.trackCount) ex.unselectTrack(i)
        ex.selectTrack(track)
        ex.seekTo(0, MediaExtractorCompat.SEEK_TO_PREVIOUS_SYNC)
        val feed = CodecInput(codec)
        val info = MediaCodec.BufferInfo()
        val until = System.nanoTime() + 3_000_000_000L
        var fed = 0
        var ended = false
        var inBytes = 0L
        var blocks = 0
        var sound = false
        try {
            while (System.nanoTime() < until) {
                if (!ended) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val n = if (fed >= 120 || ex.sampleTrackIndex < 0) -1 else ex.readSampleData(feed.buffer(i), 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); ended = true }
                        else {
                            val key = ex.sampleFlags and android.media.MediaExtractor.SAMPLE_FLAG_SYNC != 0
                            feed.queue(i, n, ex.sampleTime, if (key) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                            ex.advance(); fed++; inBytes += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    val got = if (video) info.size > 0 || !eos else info.size > 0
                    if (lossless && info.size > 0) {
                        blocks++
                        val b = codec.getOutputBuffer(o)
                        if (b != null && !sound) for (k in info.offset until info.offset + info.size) if (b.get(k).toInt() != 0) { sound = true; break }
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (got && (!lossless || sound)) return true
                    if (lossless && (blocks >= LOSSLESS_BLOCKS || eos) && blocks > 0) return silentVerdict(inBytes, fed)
                    if (eos) return null
                }
            }
            return if (lossless && blocks > 0) silentVerdict(inBytes, fed) else null
        } catch (e: IllegalStateException) { // (a CodecException is one)
            return if (CodecLoss.busy(e)) null else false
        }
    }

    private const val LOSSLESS_BLOCKS = 12
    private const val SILENT_PACKET = 256

    /** Only zeros came out: a decoder that gives silence for sound (false), or a file that starts silent (true). */
    internal fun silentVerdict(inBytes: Long, packets: Int): Boolean = packets == 0 || inBytes / packets <= SILENT_PACKET

    // ------------------------------------------------------------------ names in the messages

    internal fun videoName(f: MediaFormat): String {
        val p = f.int(MediaFormat.KEY_PROFILE)
        return when (val m = f.mime()) {
            MediaFormat.MIMETYPE_VIDEO_AVC -> "H.264" + when (p) {
                CodecProfileLevel.AVCProfileHigh10 -> " High 10"
                CodecProfileLevel.AVCProfileHigh422 -> " 4:2:2"
                CodecProfileLevel.AVCProfileHigh444 -> " 4:4:4"
                else -> ""
            }
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC" + when {
                p == null -> if (hevcRange(f.getString(KEY_CODECS))) " 4:2:2/4:4:4" else ""
                p in intArrayOf(CodecProfileLevel.HEVCProfileMain, CodecProfileLevel.HEVCProfileMain10, CodecProfileLevel.HEVCProfileMain10HDR10,
                    CodecProfileLevel.HEVCProfileMain10HDR10Plus, CodecProfileLevel.HEVCProfileMainStill) -> ""
                else -> " 4:2:2/4:4:4"
            }
            MediaFormat.MIMETYPE_VIDEO_MPEG2 -> "MPEG-2"
            MediaFormat.MIMETYPE_VIDEO_MPEG4 -> "MPEG-4"
            MediaFormat.MIMETYPE_VIDEO_H263 -> "H.263"
            "video/mjpeg", "video/x-motion-jpeg" -> "Motion JPEG"
            MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> "Dolby Vision"
            MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
            MediaFormat.MIMETYPE_VIDEO_VP9 -> "VP9"
            MediaFormat.MIMETYPE_VIDEO_VP8 -> "VP8"
            "video/apv" -> "APV"
            else -> m.removePrefix("video/").removePrefix("x-").uppercase()
        }
    }

    /** An HEVC codec string of the range extensions profile (4: 4:2:2 / 4:4:4, 12-bit): "hvc1.4.10.L120.B0". */
    internal fun hevcRange(codecs: String?): Boolean =
        codecs != null && Regex("""^(hvc1|hev1)\.[A-Ca-c]?(\d+)\.""").find(codecs)?.groupValues?.get(2)?.toIntOrNull()?.let { it >= 4 } == true

    internal fun audioName(f: MediaFormat): String = when (val m = f.mime().lowercase()) {
        "audio/alac" -> "ALAC"
        MediaFormat.MIMETYPE_AUDIO_MPEG -> "MP3"
        "audio/mpeg-l2" -> "MP2"
        "audio/mpeg-l1" -> "MP1"
        MediaFormat.MIMETYPE_AUDIO_AC3 -> "AC-3"
        MediaFormat.MIMETYPE_AUDIO_EAC3, MediaFormat.MIMETYPE_AUDIO_EAC3_JOC -> "E-AC-3"
        MediaFormat.MIMETYPE_AUDIO_AC4 -> "AC-4"
        "audio/vnd.dts", "audio/vnd.dts.hd", "audio/vnd.dts.uhd" -> "DTS"
        "audio/true-hd" -> "Dolby TrueHD"
        MediaFormat.MIMETYPE_AUDIO_FLAC -> "FLAC"
        MediaFormat.MIMETYPE_AUDIO_OPUS -> "Opus"
        MediaFormat.MIMETYPE_AUDIO_VORBIS -> "Vorbis"
        MediaFormat.MIMETYPE_AUDIO_AAC -> "AAC"
        MediaFormat.MIMETYPE_AUDIO_RAW -> "PCM"
        else -> m.removePrefix("audio/").removePrefix("x-").uppercase()
    }

    /** A picture track's four-character code as a name (the player knows no decoder for it). */
    internal fun fourccName(fourcc: String): String = when (fourcc.lowercase().trim()) {
        "avdn" -> "DNxHD"
        "avdh" -> "DNxHR"
        "mjpa", "mjpb", "jpeg", "mjpg" -> "Motion JPEG"
        "dvc ", "dvcp", "dvpp", "dv5p", "dv5n", "dvhp", "dvh5", "dvh6", "dvh3", "dvhq" -> "DV"
        "mx3p", "mx4p", "mx5p", "mx3n", "mx4n", "mx5n", "xdvc", "xd5c", "xd5b" -> "MPEG-2"
        "r210", "v210", "2vuy", "raw " -> "uncompressed video"
        else -> se.gendut.klipp.PickTags.codecName(fourcc) ?: fourcc.trim()
    }
}
