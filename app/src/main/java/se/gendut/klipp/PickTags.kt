package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.CameraLog
import se.gendut.klipp.engine.OpenDrt
import java.util.concurrent.ConcurrentHashMap

/**
 * What the import picker's cards say about a video - the log curve the camera names in the file
 * ([CameraLog]: Sony's and Panasonic's XML, DJI's key, Apple's tag, an Insta360 X6's trailer, a GoPro's settings, a MotionCam export's name), "INSTA360" for a file from Insta360's
 * app that names no colour profile (an exported 360: it may still be I-Log), HLG or PQ (HDR), the bit depth (10-bit and
 * more) and the codec. Read from the file itself - its boxes ([se.gendut.klipp.engine.QtBoxes]), its last bytes and the decoder's
 * format – once per file, in the background, for the cards shown.
 */
object PickTags {
    data class Tags(val log: OpenDrt.Input?, val insta: Boolean, val bits: Int, val codec: String?, val hdr: se.gendut.klipp.engine.VideoHdr.Kind? = null,
                    val dolby: Boolean = false, val xiaomiLog: Boolean = false,
                    /** A MotionCam export naming a curve/gamut pair Klipp doesn't read (see CameraLog.motionCamUnknown). */
                    val motionCamPair: String? = null) {
        /** Log by the file's word: a curve it names, or Xiaomi's log switch (no curve named). */
        val anyLog get() = log != null || xiaomiLog
    }

    private val cache = ConcurrentHashMap<String, Tags>()

    fun cached(uri: Uri): Tags? = cache[uri.toString()]

    /** Blocking – on a background thread; cached. A file that can't be read gets no tags (looked at again next time). */
    fun of(c: Context, uri: Uri): Tags? {
        val k = uri.toString()
        cache[k]?.let { return it }
        val boxes = runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { se.gendut.klipp.engine.QtBoxes.of(it.channel) }
            }
        }.getOrNull()
        val tail = runCatching {
            c.contentResolver.openFileDescriptor(uri, "r")?.let { pfd ->
                android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd).use { ins ->
                    val ch = ins.channel
                    val size = ch.size()
                    val n = minOf(size, CameraLog.INSTA_TAIL.toLong()).toInt()
                    val buf = java.nio.ByteBuffer.allocate(n)
                    ch.position(size - n)
                    while (buf.hasRemaining() && ch.read(buf) >= 0) Unit
                    buf.array().copyOf(buf.position())
                }
            }
        }.getOrNull() ?: return null
        val ex = se.gendut.klipp.engine.VideoHdr.extra(c, uri)
        val log = boxes?.let { CameraLog.detect(it.texts, it.meta) } ?: CameraLog.insta(tail) ?: ex.gopro
            ?: boxes?.let { CameraLog.motionCam(se.gendut.klipp.engine.RawKind.displayName(c, uri), it.meta) }
        val t = Tags(
            log = log,
            // (the camera's own file names its profile - "standard" is no log; an app's export names none)
            insta = log == null && !CameraLog.instaTrailer(tail) && contains(tail, INSTA),
            bits = proResBits(boxes?.video?.firstOrNull()) ?: runCatching { se.gendut.klipp.engine.VideoPipeline.bitDepth(c, uri) }.getOrDefault(8),
            codec = codecName(boxes?.video?.firstOrNull()),
            // HLG / PQ (MotionCam's ProRes in HLG, a phone's HDR video)
            hdr = se.gendut.klipp.engine.VideoHdr.of(c, uri),
        ).copy(dolby = ex.dolby, xiaomiLog = ex.xiaomiLog,
            motionCamPair = if (log == null) boxes?.let { CameraLog.motionCamUnknown(se.gendut.klipp.engine.RawKind.displayName(c, uri), it.meta) } else null)
        cache[k] = t
        CameraLog.remember(uri, log)
        if (log == null && t.xiaomiLog) CameraLog.rememberXiaomi(uri)
        return t
    }

    private val INSTA = "Insta360".toByteArray()

    private fun contains(a: ByteArray, b: ByteArray): Boolean {
        var i = 0
        while (i + b.size <= a.size) {
            var k = 0
            while (k < b.size && a[i + k] == b[k]) k++
            if (k == b.size) return true
            i++
        }
        return false
    }

    /**
     * ProRes' bit depth by its flavour (the phone's decoder doesn't read ProRes, so it can't say): the 422 ones are
     * 10-bit, 4444 and 4444 XQ 12-bit; null = not ProRes.
     */
    fun proResBits(fourcc: String?): Int? = when (fourcc?.lowercase()) {
        "apch", "apcn", "apcs", "apco" -> 10
        "ap4h", "ap4x" -> 12
        else -> null
    }

    /** The codec's name from the track's four-character code (null = not named on the card). */
    fun codecName(fourcc: String?): String? = when (fourcc?.lowercase()?.trim()) {
        null -> null
        "hvc1", "hev1", "dvh1", "dvhe" -> "HEVC"
        "avc1", "avc3" -> "H.264"
        "av01" -> "AV1"
        "vp09" -> "VP9"
        "apv1" -> "APV"
        "cfhd" -> "CineForm"
        else -> if (se.gendut.klipp.engine.ProResPlan.isProRes(fourcc)) "ProRes" else null
    }

    /** The log curve's short name on a card. */
    fun short(i: OpenDrt.Input): String = when (i) {
        OpenDrt.Input.ILOG -> "I-LOG"
        OpenDrt.Input.APPLE -> "APPLE LOG"
        OpenDrt.Input.APPLE2 -> "APPLE LOG 2"
        OpenDrt.Input.MILOG -> "MI-LOG"
        OpenDrt.Input.GPLOG2 -> "GP-LOG2"
        OpenDrt.Input.DLOG -> "D-LOG"
        OpenDrt.Input.DLOG2 -> "D-LOG2"
        OpenDrt.Input.VLOG -> "V-LOG"
        OpenDrt.Input.SLOG3, OpenDrt.Input.SLOG3SG -> "S-LOG3"
        OpenDrt.Input.LOGC3 -> "LOGC3"
        OpenDrt.Input.LOGC4 -> "LOGC4"
        OpenDrt.Input.DI -> "DAVINCI"
        OpenDrt.Input.ACESCCT -> "ACESCCT"
        else -> i.label.uppercase()
    }

    private val LOG = Color(0xFF8E4EC6)
    private val MAKER = Color(0xFF5B5B66)
    private val DEEP = Color(0xFF12A594)
    private val HDR = Color(0xFFD9822B)
    private val WARN = Color(0xFFB3261E)

    /** The card's tags, top left over the preview. */
    @Composable
    fun Row(t: Tags?, modifier: Modifier = Modifier) {
        if (t == null) return
        val items = listOfNotNull(
            t.log?.let { short(it) to LOG } ?: if (t.xiaomiLog) "LOG" to LOG else if (t.insta) "INSTA360" to MAKER
                // a MotionCam pair Klipp doesn't read: said, so the curve is picked by hand
                else if (t.motionCamPair != null) "LOG?" to WARN else null,
            if (t.dolby) "DOLBY VISION" to HDR else t.hdr?.let { it.tag to HDR },
            if (t.bits >= 10) "${t.bits}-BIT" to DEEP else null,
            t.codec?.let { it.uppercase() to K.Bg.copy(alpha = 0.7f) },
        )
        if (items.isEmpty()) return
        Row(modifier.padding(6.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            for ((text, color) in items) Text(text, color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(color).padding(horizontal = 5.dp, vertical = 2.dp).testTag("video:tag:$text"))
        }
    }
}
