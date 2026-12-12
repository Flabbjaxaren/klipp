package se.gendut.klipp

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.RawKind

/**
 * Everything a video file says about itself, for the import's ⓘ: the file, the device that made it, the picture (codec,
 * size, rate, bit depth, colour, HDR and its brightness – HDR10's mastering and light levels, Dolby Vision's own nits),
 * the sound and the log curve Klipp found; for RAW video its own metadata (sensor, levels, colour filter, ISO …).
 * After Klipp Lab's Clip details by Paulo Gonçalves (utalpt).
 */
object ClipSpecs {
    class Section(val title: String, val rows: List<Pair<String, String>>)

    private fun t(id: Int, vararg a: Any) = Str.t(id, *a)

    /** A RAW video's details (MCRAW, RRAW, a DNG folder, CRAW) from its own metadata – Android reads none of them. Null when [uri] is no RAW video Klipp develops. Blocking. */
    fun raw(c: Context, uri: Uri): List<Section>? {
        val kind = runCatching { RawKind.of(c, uri) }.getOrNull() ?: return null
        val lib = se.gendut.klipp.engine.RawLib.of(c, uri) ?: return null
        if (!lib.available) return null
        val src = runCatching { lib.openSource(c, uri) }.getOrNull() ?: return null
        return try {
            val info = org.json.JSONObject(lib.info(src.h))
            val ct = info.optJSONObject("container") ?: org.json.JSONObject()
            val ff = info.optJSONObject("firstFrame") ?: org.json.JSONObject()
            val frames = info.optJSONArray("frames")
            val n = frames?.length() ?: 0
            val span = if (n > 1) (frames!!.getLong(n - 1) - frames.getLong(0)) / 1e9 else 0.0
            val fps = if (n > 1 && span > 0) (n - 1) / span else 0.0
            val name = runCatching { RawKind.displayName(c, uri) }.getOrNull() ?: uri.lastPathSegment.orEmpty()
            val size = runCatching { c.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } }.getOrNull() ?: 0L
            val out = ArrayList<Section>()
            out += Section(t(R.string.clipspecs_sec_file), listOfNotNull(
                t(R.string.clipspecs_name) to name,
                t(R.string.clipspecs_kind) to when (kind) {
                    RawKind.MCRAW -> "MotionCam RAW (.mcraw)"
                    RawKind.RRAW -> "Rawr RAW (.rraw)"
                    RawKind.DNG -> t(R.string.clipspecs_dng_seq)
                    RawKind.CRAW -> "Cinematic RAW Studio (.CRAW)"
                },
                if (size > 0) t(R.string.clipspecs_size) to mb(size) else null,
                if (span > 0) t(R.string.clipspecs_duration) to "%.2f s".format(span + if (fps > 0) 1 / fps else 0.0) else null,
                if (size > 0 && span > 0) t(R.string.clipspecs_data_rate) to mbps((size * 8 / span).toLong()) else null,
            ))
            val w = ff.optInt("width"); val h = ff.optInt("height")
            val white = ct.optDouble("whiteLevel", Double.NaN)
            val black = ct.optJSONArray("blackLevel")?.let { a -> (0 until a.length()).joinToString(" / ") { "%.0f".format(a.optDouble(it)) } }
            val bits = if (white.isNaN() || white <= 0) null else kotlin.math.ceil(kotlin.math.ln(white + 1) / kotlin.math.ln(2.0)).toInt()
            out += Section(t(R.string.clipspecs_sec_video), listOfNotNull(
                if (w > 0 && h > 0) t(R.string.clipspecs_size) to t(R.string.clipspecs_sensor_size, "$w × $h") else null,
                if (fps > 0) t(R.string.clipspecs_frame_rate) to "%.2f fps".format(fps) else null,
                if (n > 0) t(R.string.clipspecs_frames) to "$n" else null,
                bits?.let { t(R.string.clipspecs_bit_depth) to t(R.string.clipspecs_white_level, it, "%.0f".format(white)) },
                black?.let { t(R.string.clipspecs_black_level) to it },
                ct.optString("sensorArrangment").takeIf { it.isNotEmpty() }?.let { t(R.string.clipspecs_colour_filter) to it.uppercase() },
                ff.optJSONArray("asShotNeutral")?.let { a -> t(R.string.clipspecs_as_shot) to (0 until a.length()).joinToString(" / ") { "%.3f".format(a.optDouble(it)) } },
                ff.optDouble("iso", Double.NaN).takeIf { !it.isNaN() }?.let { t(R.string.clipspecs_iso) to "%.0f".format(it) },
                ff.optDouble("exposureTime", Double.NaN).takeIf { !it.isNaN() && it > 0 }?.let { t(R.string.clipspecs_shutter) to "1/%.0f s".format(1e9 / it) },
                ct.optInt("sensorOrientation", -1).takeIf { it >= 0 }?.let { t(R.string.clipspecs_sensor_orientation) to "$it°" },
            ))
            info.optJSONObject("dng")?.let { d ->
                out += Section(t(R.string.clipspecs_sec_dng), listOfNotNull(
                    t(R.string.clipspecs_frames_missing) to t(R.string.clipspecs_frames_missing_value, d.optInt("missing")),
                    d.optDouble("frameRate", Double.NaN).takeIf { !it.isNaN() }?.let { t(R.string.clipspecs_frame_rate_tagged) to "%.2f fps".format(it) },
                ))
            }
            val aRate = info.optInt("audioRate"); val aCh = info.optInt("audioChannels")
            out += Section(t(R.string.clipspecs_sec_audio), if (aRate > 0 && aCh > 0) listOf(t(R.string.clipspecs_codec) to t(R.string.clipspecs_pcm16),
                t(R.string.clipspecs_channels) to channels(aCh), t(R.string.clipspecs_sample_rate) to "%.1f kHz".format(aRate / 1000.0))
                else listOf(t(R.string.clipspecs_sound) to t(R.string.clipspecs_no_sound)))
            // whatever else the file says in a word or a number (camera, lens, app …), under the file's own names
            val known = setOf("width", "height", "asShotNeutral", "iso", "exposureTime", "orientation", "blackLevel", "whiteLevel",
                "sensorArrangment", "dynamicBlackLevel", "dynamicWhiteLevel", "lensShadingMapWidth", "lensShadingMapHeight", "timestamp",
                "sensorOrientation", "cameraSessionId", "metadataSchemaVersion")
            val more = (ct.keys().asSequence().map { it to ct.opt(it) } + ff.keys().asSequence().map { it to ff.opt(it) })
                .filter { (k, v) -> k !in known && (v is String || v is Number || v is Boolean) && v.toString().isNotBlank() && v.toString().length <= 60 }
                .distinctBy { it.first }.take(16).map { (k, v) ->
                    k to (if (v is Double && v != kotlin.math.floor(v)) "%.4f".format(v).trimEnd('0').trimEnd('.') else v.toString()) }.toList()
            if (more.isNotEmpty()) out += Section(t(R.string.clipspecs_sec_more), more)
            out
        } catch (e: Exception) {
            CrashReport.note("RAW details of ${uri.lastPathSegment}: ${e.message}"); null
        } finally { runCatching { src.close() } }
    }

    /** Blocking – on a background thread. */
    fun of(c: Context, uri: Uri): List<Section> {
        val out = ArrayList<Section>()
        val name = runCatching { RawKind.displayName(c, uri) }.getOrNull() ?: uri.lastPathSegment.orEmpty()
        val size = runCatching {
            c.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }.getOrNull() ?: 0L
        val mmr = MediaMetadataRetriever()
        val md = HashMap<Int, String>()
        runCatching {
            // (through QtMeta: a file Android's reader gives up on as it is – Blackmagic Camera's empty metadata fields)
            with(se.gendut.klipp.engine.QtMeta) { mmr.setSource(c, uri) }
            for (k in intArrayOf(MediaMetadataRetriever.METADATA_KEY_DURATION, MediaMetadataRetriever.METADATA_KEY_BITRATE, MediaMetadataRetriever.METADATA_KEY_DATE,
                MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE, MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION, MediaMetadataRetriever.METADATA_KEY_LOCATION,
                MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT))
                mmr.extractMetadata(k)?.let { md[k] = it }
        }
        runCatching { mmr.release() }
        val durS = md[MediaMetadataRetriever.METADATA_KEY_DURATION]?.toLongOrNull()?.let { it / 1000.0 }
        out += Section(t(R.string.clipspecs_sec_file), listOfNotNull(
            t(R.string.clipspecs_name) to name,
            if (size > 0) t(R.string.clipspecs_size) to mb(size) else null,
            durS?.let { t(R.string.clipspecs_duration) to "%.2f s".format(it) },
            md[MediaMetadataRetriever.METADATA_KEY_BITRATE]?.toLongOrNull()?.let { t(R.string.clipspecs_overall_rate) to mbps(it) },
            // (QuickTime's zero date, 1904-01-01, is no date: the file left it unset)
            md[MediaMetadataRetriever.METADATA_KEY_DATE]?.takeIf { !it.startsWith("1904") && !it.startsWith("1970") }?.let { t(R.string.clipspecs_recorded) to date(it) },
            md[MediaMetadataRetriever.METADATA_KEY_LOCATION]?.let { t(R.string.clipspecs_location) to it },
        ))
        val boxes = runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { se.gendut.klipp.engine.QtBoxes.of(it.channel) }
            }
        }.getOrNull()
        val meta = boxes?.meta.orEmpty()
        fun metaEnding(vararg ends: String) = meta.entries.firstOrNull { e -> ends.any { e.key.lowercase().endsWith(it) } }?.value?.trim()?.takeIf { it.isNotEmpty() }
        val device = listOfNotNull(metaEnding("marketname"), metaEnding("make"), metaEnding("model")).distinct()
        val software = metaEnding("software")
        if (device.isNotEmpty() || software != null) out += Section(t(R.string.clipspecs_sec_device), listOfNotNull(
            if (device.isNotEmpty()) t(R.string.clipspecs_made_by) to device.joinToString(" · ") else null,
            software?.let { t(R.string.clipspecs_software) to it },
        ))
        val tags = runCatching { PickTags.of(c, uri) }.getOrNull()
        val ex = MediaExtractor()
        try {
            with(se.gendut.klipp.engine.QtMeta) { ex.setSource(c, uri) }
            val fs = (0 until ex.trackCount).map { ex.getTrackFormat(it) }
            fun mimeOf(f: MediaFormat) = f.getString(MediaFormat.KEY_MIME).orEmpty()
            // a Dolby Vision file shows twice to Android (the Dolby Vision track and its HEVC base layer): one Video section
            val dv = fs.firstOrNull { mimeOf(it) == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION }
            val base = if (dv != null) fs.firstOrNull { mimeOf(it) == MediaFormat.MIMETYPE_VIDEO_HEVC } else null
            // the picture before the sound, whatever order the file keeps its tracks in
            for (f in fs.sortedBy { if (mimeOf(it).startsWith("video/")) 0 else 1 }) {
                val mime = mimeOf(f)
                if (f === base) continue
                if (mime.startsWith("video/")) out += Section(t(R.string.clipspecs_sec_video), video(f, mime, tags, md, durS, base).let { rows ->
                    // HDR10's mastering and light levels from the file itself when Android's extractor gave none
                    if (rows.any { it.first == t(R.string.clipspecs_mastering) || it.first == "MaxCLL" } || tags?.hdr == null) rows
                    else rows + (HdrMeta.read(c, uri)?.let { h -> listOfNotNull(
                        h.maxNits?.let { t(R.string.clipspecs_mastering) to t(R.string.clipspecs_nits, "%.4f – %.0f".format(h.minNits ?: 0.0, it)) },
                        h.gamut?.let { t(R.string.clipspecs_mastering_primaries) to it },
                        h.maxCll?.let { "MaxCLL" to t(R.string.clipspecs_nits, "$it") },
                        h.maxFall?.let { "MaxFALL" to t(R.string.clipspecs_nits, "$it") },
                    ) } ?: emptyList())
                })
                else if (mime.startsWith("audio/")) out += Section(t(R.string.clipspecs_sec_audio), audio(f, mime))
            }
        } catch (_: Exception) {
        } finally { runCatching { ex.release() } }
        val log = tags?.log
        if (log != null || tags?.insta == true || tags?.xiaomiLog == true || tags?.motionCamPair != null) out += Section(t(R.string.clipspecs_sec_log), listOfNotNull(
            tags?.motionCamPair?.let { "MotionCam" to t(R.string.clipspecs_motioncam_pair, it) },
            log?.let { t(R.string.clipspecs_curve) to it.label },
            if (tags?.insta == true && log == null) "Insta360" to t(R.string.clipspecs_insta_log) else null,
            if (tags?.xiaomiLog == true && log == null) "Xiaomi Log" to t(R.string.clipspecs_xiaomi_reads, se.gendut.klipp.engine.CameraLog.xiaomiInput.label) else null,
        ))
        if (tags?.dolby == true) se.gendut.klipp.engine.DoviNits.summary(c, uri)?.let { s ->
            out += Section(t(R.string.clipspecs_sec_dv), listOf(
                t(R.string.clipspecs_brightest) to t(R.string.clipspecs_nits, "${s.peak}"),
                t(R.string.clipspecs_averages) to t(R.string.clipspecs_nits, if (s.avgLow == s.avgHigh) "${s.avgLow}" else "${s.avgLow}–${s.avgHigh}"),
                t(R.string.clipspecs_mastering) to t(R.string.clipspecs_nits, "${s.masterMax}"),
                t(R.string.clipspecs_read_from) to if (s.every == 1) t(R.string.clipspecs_all_frames, s.frames) else t(R.string.clipspecs_some_frames, s.frames, s.every),
            ))
        }
        return out
    }

    /** "20261208T111552.000Z" → "2026-12-08 11:15:52 UTC". */
    internal fun date(d: String): String = Regex("""(\d{4})(\d{2})(\d{2})T(\d{2})(\d{2})(\d{2})(?:\.\d+)?(Z?)""").matchEntire(d.trim())
        ?.destructured?.let { (y, mo, da, h, mi, se, z) -> "$y-$mo-$da $h:$mi:$se" + if (z == "Z") " UTC" else "" } ?: d

    private fun channels(n: Int) = when (n) { 1 -> t(R.string.clipspecs_mono); 2 -> t(R.string.clipspecs_stereo); else -> "$n" }

    private fun video(f: MediaFormat, mime: String, tags: PickTags.Tags?, md: Map<Int, String>, durS: Double?, base: MediaFormat? = null): List<Pair<String, String>> {
        val r = ArrayList<Pair<String, String>>()
        val dolby = mime == MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION
        r += t(R.string.clipspecs_codec) to (when (mime) {
            MediaFormat.MIMETYPE_VIDEO_HEVC -> "HEVC (H.265)"
            MediaFormat.MIMETYPE_VIDEO_AVC -> "AVC (H.264)"
            MediaFormat.MIMETYPE_VIDEO_DOLBY_VISION -> t(R.string.clipspecs_hevc_dv)
            "video/apv" -> "APV"
            MediaFormat.MIMETYPE_VIDEO_AV1 -> "AV1"
            else -> tags?.codec ?: mime.removePrefix("video/")
        })
        if (dolby && f.containsKey(MediaFormat.KEY_PROFILE)) {
            val p = DV_PROFILES[f.getInteger(MediaFormat.KEY_PROFILE)] ?: "?"
            // profile 8's compatibility follows the base layer's transfer: 8.1 HDR10 (PQ), 8.2 SDR, 8.4 HLG
            val tr = (base ?: f).int(MediaFormat.KEY_COLOR_TRANSFER)
            r += t(R.string.clipspecs_dv_profile) to if (p != "8") p else when (tr) {
                MediaFormat.COLOR_TRANSFER_HLG -> t(R.string.clipspecs_dv_hlg); MediaFormat.COLOR_TRANSFER_ST2084 -> t(R.string.clipspecs_dv_hdr10)
                MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> t(R.string.clipspecs_dv_sdr); else -> "8" }
        }
        if (base != null) r += t(R.string.clipspecs_base_layer) to ("HEVC" + (base.int(MediaFormat.KEY_PROFILE)?.let { HEVC_PROFILES[it] }?.let { " $it" } ?: ""))
        else if (mime == MediaFormat.MIMETYPE_VIDEO_HEVC && f.containsKey(MediaFormat.KEY_PROFILE)) HEVC_PROFILES[f.getInteger(MediaFormat.KEY_PROFILE)]?.let { r += t(R.string.clipspecs_profile) to it }
        val w = f.int(MediaFormat.KEY_WIDTH); val h = f.int(MediaFormat.KEY_HEIGHT)
        if (w != null && h != null) r += t(R.string.clipspecs_size) to "$w × $h"
        md[MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION]?.takeIf { it != "0" }?.let { r += t(R.string.clipspecs_rotation) to "$it°" }
        val frames = md[MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT]?.toIntOrNull()
        val fps = f.num(MediaFormat.KEY_FRAME_RATE) ?: if (frames != null && durS != null && durS > 0) frames / durS else null
        fps?.let { r += t(R.string.clipspecs_frame_rate) to "%.2f fps".format(it) }
        md[MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE]?.toDoubleOrNull()?.takeIf { it > 0 && (fps == null || kotlin.math.abs(it - fps) > 0.5) }
            ?.let { r += t(R.string.clipspecs_captured_at) to "%.0f fps".format(it) }
        frames?.let { r += t(R.string.clipspecs_frames) to "$it" }
        tags?.bits?.let { r += t(R.string.clipspecs_bit_depth) to t(R.string.clipspecs_bits, it) }
        f.int(MediaFormat.KEY_BIT_RATE)?.let { r += t(R.string.clipspecs_bit_rate) to mbps(it.toLong()) }
        f.int(MediaFormat.KEY_COLOR_STANDARD)?.let { r += t(R.string.clipspecs_primaries) to (when (it) { MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"; MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
            MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"; else -> "$it" }) }
        f.int(MediaFormat.KEY_COLOR_TRANSFER)?.let { r += t(R.string.clipspecs_transfer) to (when (it) { MediaFormat.COLOR_TRANSFER_SDR_VIDEO -> "SDR (BT.709)"; MediaFormat.COLOR_TRANSFER_HLG -> "HLG"
            MediaFormat.COLOR_TRANSFER_ST2084 -> "PQ (ST 2084)"; MediaFormat.COLOR_TRANSFER_LINEAR -> "Linear"
            0 -> if (tags?.xiaomiLog == true) t(R.string.clipspecs_xiaomi_not_marked) else t(R.string.clipspecs_not_marked)
            else -> if (tags?.xiaomiLog == true) t(R.string.clipspecs_xiaomi_nonstandard, it) else t(R.string.clipspecs_nonstandard, it) }) }
        f.int(MediaFormat.KEY_COLOR_RANGE)?.let { r += t(R.string.clipspecs_range) to t(if (it == MediaFormat.COLOR_RANGE_FULL) R.string.clipspecs_range_full else R.string.clipspecs_range_limited) }
        val hdr = buildList {
            if (tags?.dolby == true || dolby) add("Dolby Vision")
            tags?.hdr?.let { add(it.tag) }
        }
        if (hdr.isNotEmpty()) r += t(R.string.clipspecs_hdr) to hdr.distinct().joinToString(" · ")
        // HDR10's static metadata (ST 2086 mastering display, CTA-861.3 light levels), where Android reads it
        runCatching { f.getByteBuffer(MediaFormat.KEY_HDR_STATIC_INFO) }.getOrNull()?.let { b ->
            b.order(java.nio.ByteOrder.LITTLE_ENDIAN)
            if (b.remaining() >= 25 && b.get(0).toInt() == 0) {
                val maxL = b.getShort(17).toInt() and 0xffff; val minL = (b.getShort(19).toInt() and 0xffff) / 10000.0
                val cll = b.getShort(21).toInt() and 0xffff; val fall = b.getShort(23).toInt() and 0xffff
                if (maxL > 0) r += t(R.string.clipspecs_mastering) to t(R.string.clipspecs_nits, "%.4f – %d".format(minL, maxL))
                if (cll > 0) r += "MaxCLL" to t(R.string.clipspecs_nits, "$cll")
                if (fall > 0) r += "MaxFALL" to t(R.string.clipspecs_nits, "$fall")
            }
        }
        return r
    }

    private fun audio(f: MediaFormat, mime: String): List<Pair<String, String>> = listOfNotNull(
        t(R.string.clipspecs_codec) to (when (mime) { MediaFormat.MIMETYPE_AUDIO_AAC -> "AAC"; "audio/raw" -> "PCM"; MediaFormat.MIMETYPE_AUDIO_OPUS -> "Opus"
            MediaFormat.MIMETYPE_AUDIO_AC3 -> "AC-3"; MediaFormat.MIMETYPE_AUDIO_EAC3 -> "E-AC-3"; else -> mime.removePrefix("audio/") }),
        f.int(MediaFormat.KEY_CHANNEL_COUNT)?.let { t(R.string.clipspecs_channels) to channels(it) },
        f.int(MediaFormat.KEY_SAMPLE_RATE)?.let { t(R.string.clipspecs_sample_rate) to "%.1f kHz".format(it / 1000.0) },
        f.int(MediaFormat.KEY_BIT_RATE)?.let { t(R.string.clipspecs_bit_rate) to "${it / 1000} kb/s" },
    )

    private fun MediaFormat.int(k: String): Int? = if (containsKey(k)) runCatching { getInteger(k) }.getOrNull() else null
    private fun MediaFormat.num(k: String): Double? = if (!containsKey(k)) null else
        runCatching { getInteger(k).toDouble() }.getOrNull() ?: runCatching { getFloat(k).toDouble() }.getOrNull()
    private fun mb(b: Long) = if (b >= 1L shl 30) "%.2f GB".format(b / 1073741824.0) else "%.1f MB".format(b / 1048576.0)
    private fun mbps(bps: Long) = if (bps >= 1_000_000_000L) "%.2f Gbit/s".format(bps / 1e9) else "%.1f Mbit/s".format(bps / 1e6)

    private val DV_PROFILES = mapOf(1 to "0", 2 to "1", 4 to "2", 8 to "3", 0x10 to "4", 0x20 to "5", 0x40 to "6", 0x80 to "7", 0x100 to "8", 0x200 to "9", 0x400 to "10")
    private val HEVC_PROFILES = mapOf(1 to "Main", 2 to "Main 10", 4 to "Main Still", 4096 to "Main 10 HDR10", 8192 to "Main 10 HDR10+")
}

/** The import's ⓘ: [uri]'s details, read when the dialog opens. */
@Composable
fun ClipSpecsDialog(uri: Uri, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val specs by produceState<List<ClipSpecs.Section>?>(null, uri) {
        value = withContext(Dispatchers.IO) { ClipSpecs.raw(ctx, uri) ?: ClipSpecs.of(ctx, uri) }
    }
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = K.SurfaceHigh,
        title = { Text(stringResource(R.string.clipspecs_title), color = K.OnSurface) },
        text = {
            Column(Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).testTag("clipSpecs")) {
                val s = specs
                if (s == null) Text(stringResource(R.string.clipspecs_reading), color = K.OnSurfaceVar, fontSize = 13.sp)
                else for (sec in s) {
                    Text(sec.title, color = K.Primary, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
                    for ((k, v) in sec.rows) Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(k, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.width(120.dp))
                        Text(v, color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = { FlatTextButton(onClose, Modifier.testTag("clipSpecs:close")) { Text(stringResource(R.string.clipspecs_close)) } },
    )
}
