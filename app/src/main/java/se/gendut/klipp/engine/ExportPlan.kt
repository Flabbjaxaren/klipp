package se.gendut.klipp.engine

import androidx.annotation.OptIn
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EncoderUtil

/** What the phone says about something it may encode: yes, no, or it can't tell (never taken as a no). */
enum class Support { YES, NO, UNKNOWN }

/** The phone's encoders as the export plan sees them (a fake one in tests). */
interface EncoderInfo {
    /** The video codecs to offer (MIME types), in order of preference. */
    val codecs: List<String>
    fun size(mime: String, w: Int, h: Int): Support
    fun rate(mime: String, w: Int, h: Int, fps: Double): Support
    /** Main10 (10-bit SDR) with [mime]. */
    fun tenBit(mime: String): Support
    /** True only when a single encoder confirms the size and the Main10 profile used for an alternative. */
    fun supportsMain10Size(mime: String, w: Int, h: Int): Boolean = false
    /** HDR (HLG/PQ, 10-bit HEVC). */
    val hdr: Support
    /** HDR kept as PQ ([pq]) or HLG – checked for the transfer the file gets, not just either (review of 519). */
    fun keeps(pq: Boolean): Support = hdr
    /** Dolby Vision 8.4 (an HLG base layer). */
    val dolbyVision: Support get() = Support.NO
}

/** The real encoders. A phone that reports no encoder at all for a codec can't tell – every phone has some. */
@OptIn(UnstableApi::class)
object PhoneEncoders : EncoderInfo {
    override val codecs: List<String> get() = EncoderCaps.codecs.map { it.mime }

    private fun encoders(mime: String) = runCatching { EncoderUtil.getSupportedEncoders(mime) }.getOrNull()

    override fun size(mime: String, w: Int, h: Int): Support {
        val e = encoders(mime)
        if (e.isNullOrEmpty()) return Support.UNKNOWN
        return runCatching { if (e.any { EncoderUtil.isSizeSupported(it, mime, w, h) }) Support.YES else Support.NO }.getOrDefault(Support.UNKNOWN)
    }

    override fun rate(mime: String, w: Int, h: Int, fps: Double): Support {
        val e = encoders(mime)
        if (e.isNullOrEmpty()) return Support.UNKNOWN
        return runCatching {
            if (e.any { it.getCapabilitiesForType(mime).videoCapabilities?.areSizeAndRateSupported(w, h, fps) == true }) Support.YES else Support.NO
        }.getOrDefault(Support.UNKNOWN)
    }

    override fun tenBit(mime: String): Support {
        if (mime == MimeTypes.VIDEO_H264) return Support.NO
        val e = encoders(mime)
        if (e.isNullOrEmpty()) return Support.UNKNOWN
        return if (VideoPipeline.tenBitProfile(mime) != null) Support.YES else Support.NO
    }

    override fun supportsMain10Size(mime: String, w: Int, h: Int): Boolean = runCatching {
        val (profile, level) = VideoPipeline.tenBitProfile(mime) ?: return false
        encoders(mime)?.any { encoder ->
            EncoderUtil.isSizeSupported(encoder, mime, w, h) &&
                EncoderUtil.findHighestSupportedEncodingLevel(encoder, mime, profile) == level
        } == true
    }.getOrDefault(false)

    override val hdr: Support get() = if (EncoderCaps.hdrSupported) Support.YES else Support.NO
    override fun keeps(pq: Boolean): Support = if (EncoderCaps.keeps(pq)) Support.YES else Support.NO

    override val dolbyVision: Support get() = if (EncoderCaps.dolbyVisionSupported) Support.YES else Support.NO
}

/**
 * What an export will actually make from the chosen [ExportSettings] – the one place the rules live, used by the
 * export dialog (what it shows, whether Export can be pressed) and by the export itself, so the two never judge the
 * same settings differently.
 *
 * - HDR is kept only with HDR sources, an HDR encoder and nothing graded (grading is done in SDR); then HEVC.
 * - Dolby Vision (8.4) is either HDR file – HLG from the grade or the clips' own HDR – given to the phone's Dolby Vision
 *   encoder; a phone without one makes the same file as plain HEVC HLG and says so.
 * - 10-bit SDR (chosen, or Auto with 10-bit sources) is encoded with the chosen codec if it has Main10, otherwise HEVC,
 *   otherwise AV1; with none of them the file is 8-bit.
 * - A size the chosen codec can't make: another codec that can (8-bit SDR only). If no codec can, the export is refused.
 *   "Can't tell" never refuses.
 */
data class ExportPlan(
    /** The settings the export runs with (codec swapped, HDR off when it can't be kept). */
    val effective: ExportSettings,
    val width: Int,
    val height: Int,
    val fps: Double,
    val tenBit: Boolean,
    val hdr: Boolean,
    val errors: List<Issue>,
    val warnings: List<Issue>,
    /** HLG made from the grades' OpenDRT (10-bit HEVC, BT.2020) – see [ExportSettings.hlg]. */
    val hlg: Boolean = false,
) {
    val ok: Boolean get() = errors.isEmpty()

    /** Something to tell about the plan; [fix] = settings that would avoid it (offered as a button). */
    /** [names]: the clips it is about ([Kind.HDR_SDR_VIDEO]), as shown ([clipList]). */
    data class Issue(val kind: Kind, val codec: String? = null, val other: String? = null, val fix: ExportSettings? = null, val names: String? = null)

    enum class Kind {
        NO_SOUND, SOUND_UNAVAILABLE, WAV_TOO_LARGE,
        /** No codec can make the size (error). */
        SIZE_NONE,
        /** The chosen codec can't make the size, [other] can – the export uses [other]. */
        SIZE_OTHER_CODEC,
        /** The phone doesn't tell whether the size works. */
        SIZE_UNKNOWN,
        /** Larger than the project: frames are scaled up. */
        UPSCALED,
        /** The encoder doesn't list the frame rate at this size (it may pick another). */
        RATE_UNLISTED,
        /** 10-bit wanted, no encoder makes it: the file is 8-bit. */
        TEN_BIT_NONE,
        /** HDR wanted, the phone can't encode it: the file is SDR. */
        HDR_TO_SDR,
        /** HDR wanted, but grading is done in SDR: the file is SDR. */
        HDR_GRADED,
        /**
         * HDR wanted, but the timeline has a freeze frame or a picture: those are SDR (an HDR clip's freeze frame is
         * tone-mapped, see FrameHolds) and are never passed off as HDR – the file is SDR.
         */
        HDR_STILLS,
        /**
         * HDR wanted, but the timeline has SDR video: Media3 can't take SDR video into an HDR export (it stopped with
         * "Video frame processing error") – the file is SDR. [Issue.names] says which clips.
         */
        HDR_SDR_VIDEO,
        /** HLG from OpenDRT wanted, but not every graded clip ends in OpenDRT (or the phone can't encode HDR): SDR. */
        HLG_NOT_READY,
        /** Dolby Vision wanted, the phone has no Dolby Vision encoder: the HDR file is plain HEVC. */
        DV_NONE,
        /**
         * Dolby Vision wanted for an export that keeps HDR as PQ (its first HDR clip is PQ): Dolby Vision 8.4 is HLG
         * underneath, and the phone's encoder silently made a plain HDR10 file – the file is HEVC, and it is said.
         */
        DV_PQ,
    }

    companion object {
        /** Clip names for a message: the first three, then "…". */
        fun clipList(names: List<String>): String = names.take(3).joinToString(", ") + if (names.size > 3) ", …" else ""

        /**
         * @param anyHdr some video clip is HDR; [anyTenBit] some clip is 10-bit (null = not known yet: Auto stays
         *   8-bit in the plan); [graded] some clip or the timeline has a grade
         */
        fun resolve(
            s: ExportSettings, projectW: Int, projectH: Int, projectFps: Double,
            anyHdr: Boolean, anyTenBit: Boolean?, graded: Boolean, caps: EncoderInfo,
            /** Every graded clip ends in OpenDRT and nothing else colors (see [ClipGrade.hlgReady]). */
            hlgReady: Boolean = false,
            /** The timeline shows a freeze frame or a picture (SDR images, see [Kind.HDR_STILLS]). */
            stills: Boolean = false,
            /** The names of the timeline's SDR video clips (see [Kind.HDR_SDR_VIDEO]). */
            sdrVideo: List<String> = emptyList(),
            /** Keeping HDR keeps PQ: the first HDR clip is PQ (see HdrKeep.keepsPq and [Kind.DV_PQ]). */
            hdrPq: Boolean = false,
            hasSound: Boolean = true,
            soundSupported: Boolean = true,
            wavTooLarge: Boolean = false,
        ): ExportPlan {
            if (s.soundOnly) {
                val issues = when {
                    !hasSound -> listOf(Issue(Kind.NO_SOUND))
                    !soundSupported -> listOf(Issue(Kind.SOUND_UNAVAILABLE))
                    wavTooLarge -> listOf(Issue(Kind.WAV_TOO_LARGE))
                    else -> emptyList()
                }
                return ExportPlan(s.copy(audio = true, hdr = false, hlg = false, dolby = false), 0, 0, 0.0, false, false, issues, emptyList())
            }
            val errors = ArrayList<Issue>()
            val warnings = ArrayList<Issue>()
            val (w, h) = s.outputSize(projectW, projectH)
            val fps = s.outputFps(projectFps)
            if (s.height > 0 && minOf(w, h) > minOf(projectW, projectH)) warnings += Issue(Kind.UPSCALED)

            // HLG from the grades' OpenDRT: HEVC Main10, BT.2020 / HLG
            if (s.hlg) {
                if (hlgReady && caps.keeps(pq = false) != Support.NO) {
                    val dv = dolbyVision(s, caps, w, h, warnings)
                    val st = s.copy(hdr = false, dolby = dv, codec = if (dv) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265, bitDepth = 10)
                    checkHdrFormat(st.codec, w, h, fps, caps, errors, warnings)
                    return ExportPlan(st, w, h, fps, tenBit = true, hdr = false, errors, warnings, hlg = true)
                }
                warnings += Issue(Kind.HLG_NOT_READY)
            }
            // HDR
            var hdr = false
            if (s.hdr && anyHdr) {
                when {
                    graded -> warnings += Issue(Kind.HDR_GRADED)
                    stills -> warnings += Issue(Kind.HDR_STILLS)
                    sdrVideo.isNotEmpty() -> warnings += Issue(Kind.HDR_SDR_VIDEO, names = clipList(sdrVideo))
                    // (the transfer the file keeps: a phone may encode HLG but not PQ – Media3 then tone mapped unasked)
                    caps.keeps(hdrPq) == Support.NO -> warnings += Issue(Kind.HDR_TO_SDR)
                    else -> hdr = true
                }
            }
            if (hdr) {
                // the clips' own HDR (e.g. a Dolby Vision recording's HLG base, cut) – as Dolby Vision the encoder makes
                // new dynamic metadata from the exported frames
                val dv = if (s.dolby && hdrPq) { warnings += Issue(Kind.DV_PQ); false } else dolbyVision(s, caps, w, h, warnings)
                val st = s.copy(hlg = false, dolby = dv, codec = if (dv) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265)
                checkHdrFormat(st.codec, w, h, fps, caps, errors, warnings)
                return ExportPlan(st, w, h, fps, tenBit = false, hdr = true, errors, warnings)
            }

            // SDR, 8 or 10 bits
            val wantTen = s.bitDepth == 10 || (s.bitDepth == 0 && anyTenBit == true)
            val tenCodec = if (wantTen) tenBitCodec(s.codec, caps) else null
            if (wantTen && tenCodec == null) warnings += Issue(Kind.TEN_BIT_NONE)
            var st = s.copy(hdr = false, hlg = false, dolby = false, codec = tenCodec ?: s.codec)
            val tenBit = tenCodec != null

            // the size
            when (caps.size(st.codec, w, h)) {
                Support.YES -> Unit
                Support.UNKNOWN -> warnings += Issue(Kind.SIZE_UNKNOWN, st.codec)
                Support.NO -> {
                    val other = if (tenBit) caps.codecs.firstOrNull { candidate ->
                        candidate != st.codec && (candidate == MimeTypes.VIDEO_H265 || candidate == MimeTypes.VIDEO_AV1) &&
                            caps.supportsMain10Size(candidate, w, h)
                    } else sizeCodec(st.codec, w, h, caps)
                    if (other != null) {
                        warnings += Issue(Kind.SIZE_OTHER_CODEC, st.codec, other, fix = s.copy(codec = other))
                        st = st.copy(codec = other)
                    } else {
                        errors += Issue(Kind.SIZE_NONE, st.codec)
                    }
                }
            }
            if (errors.isEmpty() && caps.rate(st.codec, w, h, fps) == Support.NO) warnings += Issue(Kind.RATE_UNLISTED, st.codec)
            return ExportPlan(st, w, h, fps, tenBit, hdr = false, errors, warnings)
        }

        private fun checkHdrFormat(codec: String, w: Int, h: Int, fps: Double, caps: EncoderInfo,
                                   errors: MutableList<Issue>, warnings: MutableList<Issue>) {
            when (caps.size(codec, w, h)) {
                Support.NO -> errors += Issue(Kind.SIZE_NONE, codec)
                Support.UNKNOWN -> warnings += Issue(Kind.SIZE_UNKNOWN, codec)
                Support.YES -> Unit
            }
            if (errors.isEmpty() && caps.rate(codec, w, h, fps) == Support.NO)
                warnings += Issue(Kind.RATE_UNLISTED, codec)
        }

        private fun dolbyVision(s: ExportSettings, caps: EncoderInfo, w: Int, h: Int, warnings: MutableList<Issue>): Boolean {
            if (!s.dolby) return false
            if (caps.dolbyVision == Support.YES && caps.size(MimeTypes.VIDEO_DOLBY_VISION, w, h) != Support.NO) return true
            warnings += Issue(Kind.DV_NONE)
            return false
        }

        /** The codec for 10-bit SDR: [preferred] if it has Main10, otherwise HEVC, otherwise AV1 ("can't tell" counts). */
        fun tenBitCodec(preferred: String, caps: EncoderInfo): String? {
            fun can(m: String) = caps.tenBit(m) == Support.YES
            return when {
                preferred != MimeTypes.VIDEO_H264 && can(preferred) -> preferred
                can(MimeTypes.VIDEO_H265) -> MimeTypes.VIDEO_H265
                can(MimeTypes.VIDEO_AV1) -> MimeTypes.VIDEO_AV1
                else -> null
            }
        }

        /** Another offered codec that can make [w]×[h] (a sure yes first, then "can't tell"); null = none. */
        fun sizeCodec(not: String, w: Int, h: Int, caps: EncoderInfo): String? {
            val others = caps.codecs.filter { it != not }
            return others.firstOrNull { caps.size(it, w, h) == Support.YES } ?: others.firstOrNull { caps.size(it, w, h) == Support.UNKNOWN }
        }
    }
}

/**
 * The export's presets in plain words. Each one only sets choices the export already has (codec, bit depth, bitrate
 * level, audio quality) on top of the current settings – resolution and frame rate stay as chosen – and goes through
 * [ExportPlan] like any choice. Settings that match no preset are "custom".
 */
enum class ExportPreset {
    /** H.264, 8-bit, the standard bitrate: plays everywhere. */
    COMPATIBLE,
    /** HEVC where the phone has it (same quality in about 60 % of the bitrate), the low bitrate, 8-bit. */
    SMALLER,
    /** HEVC where the phone has it, the highest bitrate level, bit depth following the sources. */
    QUALITY,
    CUSTOM;

    /** These settings with the preset applied for a [w]×[h] project at [fps] (unchanged for [CUSTOM]). */
    fun apply(s: ExportSettings, w: Int, h: Int, fps: Double, caps: EncoderInfo): ExportSettings {
        val hevc = if (MimeTypes.VIDEO_H265 in caps.codecs) MimeTypes.VIDEO_H265 else MimeTypes.VIDEO_H264
        val (ow, oh) = s.outputSize(w, h)
        val f = s.outputFps(fps).takeIf { it > 0.0 } ?: 30.0
        fun mbps(level: Int, codec: String) = ExportPresets.mbps(level, ow, oh, f, codec).toFloat()
        val base = s.copy(hdr = false, cbr = false, keyframeSec = 0f, highProfile = true, audio = true)
        return when (this) {
            // the two 8-bit ones make SDR: HLG is 10-bit HEVC, so a saved HLG choice is turned off (with it on, they
            // would make an HLG file – not one that plays everywhere); HLG on with them is custom
            COMPATIBLE -> base.copy(codec = MimeTypes.VIDEO_H264, bitDepth = 8, bitrateMbps = 0f, audioKbps = 192, hlg = false)
            SMALLER -> base.copy(codec = hevc, bitDepth = 8, bitrateMbps = mbps(ExportPresets.LOW, hevc), audioKbps = 128, hlg = false)
            QUALITY -> base.copy(codec = hevc, bitDepth = 0, bitrateMbps = mbps(ExportPresets.MAX, hevc), audioKbps = 320)
            CUSTOM -> s
        }
    }

    companion object {
        /** The preset these settings are (CUSTOM when a single choice differs from every preset). */
        fun of(s: ExportSettings, w: Int, h: Int, fps: Double, caps: EncoderInfo): ExportPreset =
            entries.firstOrNull { it != CUSTOM && it.apply(s, w, h, fps, caps) == s } ?: CUSTOM
    }
}

/** Preflight and Copy first must see the same tracks as the sound mixer, at the original sequence length. */
internal fun soundExportSnapshot(s: Snapshot, master: Float): Snapshot {
    val q = s.sequence ?: return s
    val solo = q.audio.any { it.solo }
    return s.copy(sequence = q.copy(video = emptyList(), audio = q.audio.filter { CompositionBuilder.trackPlays(it, solo, master) }))
}
