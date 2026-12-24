package se.gendut.klipp.engine

import android.media.MediaCodecInfo
import android.media.metrics.LogSessionId
import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EncoderSelector
import androidx.media3.transformer.EncoderUtil
import androidx.media3.transformer.ExportException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The OnePlus 7 Pro (GM1913) on Android 11, 480p H.264: its ordinary encoder (OMX.qcom.video.encoder.avc) writes BT.470BG
 * primaries and the BT.601 matrix though BT.709 is asked for, and c2.qti.avc.encoder says 709 of a picture made with 601.
 * Android's own software encoder gives the right picture and the right description. It is slower and compresses less well,
 * so it is used only there, only for the user's finished 8-bit SDR file, and only when it can do exactly what was chosen;
 * otherwise, and when it fails, the ordinary encoder makes the file as before.
 */
@OptIn(UnstableApi::class)
internal object SdEncoder {
    const val NAME = "c2.android.avc.encoder"

    /** What the encoder lists for the file about to be made. */
    data class Caps(val sizeAndRate: Boolean, val bitrate: Boolean, val bitrateMode: Boolean, val high: Boolean)

    fun affected(manufacturer: String, model: String, sdk: Int): Boolean =
        manufacturer.equals("OnePlus", ignoreCase = true) && model == "GM1913" && sdk == 30

    /** The kind of file: [fps] = the finished file's frame rate, null for anything but the user's own export. */
    fun wanted(st: ExportSettings, tenBit: Boolean, fps: Double?): Boolean =
        fps != null && fps > 0.0 && fps <= 30.01 && !tenBit && !st.hdr && !st.hlg && !st.dolby && st.codec == MimeTypes.VIDEO_H264

    /** 480p as the encoder gets it (a portrait film is turned to landscape before it), asked for in BT.709 SDR. */
    fun wanted(format: Format): Boolean {
        val color = format.colorInfo ?: return false
        return format.sampleMimeType == MimeTypes.VIDEO_H264 && minOf(format.width, format.height) == 480 &&
            color.colorSpace == C.COLOR_SPACE_BT709 && color.colorTransfer == C.COLOR_TRANSFER_SDR && color.colorRange == C.COLOR_RANGE_LIMITED
    }

    /** What the encoder can't do of what was chosen (for the log), or null: it can do all of it. */
    fun missing(st: ExportSettings, caps: Caps): String? = when {
        !caps.sizeAndRate -> "the size at this frame rate"
        !caps.bitrate -> "${st.bitrateMbps} Mbit/s"
        !caps.bitrateMode -> if (st.cbr) "constant bitrate" else "variable bitrate"
        st.highProfile && !caps.high -> "the High profile"
        else -> null
    }

    /**
     * [e], from a try the software encoder made: may the ordinary encoder do better? Not when a source couldn't be read or
     * decoded (2xxx, 3xxx), the export was cancelled, or the test builds' prototype stopped it.
     */
    fun retryOrdinary(e: Throwable?): Boolean =
        e is ExportException && e.errorCode !in 2000..3999 && ExportAttempts.retryable(Result.failure<Unit>(e))

    /** [base], or a factory that tries the software encoder first where it is needed. [used] is set when it was taken. */
    fun prefer(base: DefaultEncoderFactory, st: ExportSettings, tenBit: Boolean, fps: Double?, used: AtomicBoolean): Codec.EncoderFactory =
        if (fps != null && affected(Build.MANUFACTURER, Build.MODEL, Build.VERSION.SDK_INT) && wanted(st, tenBit, fps)) Factory(base, st, fps, used) else base

    private fun capsOf(info: MediaCodecInfo, w: Int, h: Int, fps: Double, st: ExportSettings): Caps {
        val c = info.getCapabilitiesForType(MimeTypes.VIDEO_H264)
        val mode = if (st.cbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
        return Caps(
            sizeAndRate = c.videoCapabilities?.areSizeAndRateSupported(w, h, fps) == true,
            bitrate = st.bitrateMbps > 0f && c.videoCapabilities?.bitrateRange?.contains((st.bitrateMbps * 1_000_000).toInt()) == true,
            bitrateMode = c.encoderCapabilities?.isBitrateModeSupported(mode) == true,
            high = c.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileHigh },
        )
    }

    private class Factory(
        private val base: DefaultEncoderFactory, private val st: ExportSettings, private val fps: Double, private val used: AtomicBoolean,
    ) : Codec.EncoderFactory by base {
        // (Kotlin's delegation leaves out a Java interface's default methods: without these the settings didn't count)
        override fun audioNeedsEncoding(): Boolean = base.audioNeedsEncoding()
        override fun videoNeedsEncoding(): Boolean = base.videoNeedsEncoding()

        override fun createForVideoEncoding(format: Format, logSessionId: LogSessionId?): Codec =
            software(format, logSessionId) ?: base.createForVideoEncoding(format, logSessionId)

        private fun software(format: Format, logSessionId: LogSessionId?): Codec? {
            if (!wanted(format)) return null
            return try {
                val info = EncoderUtil.getSupportedEncoders(MimeTypes.VIDEO_H264).firstOrNull { it.name == NAME }
                val lacks = if (info == null) "(not on the phone)" else missing(st, capsOf(info, format.width, format.height, fps, st))
                if (lacks != null) {
                    se.gendut.klipp.CrashReport.note("export 480p: $NAME lacks $lacks – the ordinary encoder")
                    return null
                }
                // (no fallback inside it: exactly what was asked for, or the ordinary encoder; the rate is the file's own,
                // not the first source's – its bitrate is counted per frame)
                val factory = base.buildUpon().setVideoEncoderSelector(EncoderSelector { mime -> com.google.common.collect.ImmutableList.copyOf(EncoderUtil.getSupportedEncoders(mime).filter { it.name == NAME }) })
                    .setEnableFallback(false).build().also { it.videoFormatHook = base.videoFormatHook }
                factory.createForVideoEncoding(format.buildUpon().setFrameRate(fps.toFloat()).build(), logSessionId).also { used.set(true) }
            } catch (e: Exception) {
                se.gendut.klipp.CrashReport.note("export 480p: $NAME didn't start (${causesOf(e)}) – the ordinary encoder")
                null
            }
        }
    }
}
