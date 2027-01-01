package se.gendut.klipp.engine

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.ColorInfo
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.transformer.EncoderUtil
import org.json.JSONObject
import se.gendut.klipp.R
import se.gendut.klipp.Str
import kotlin.math.roundToInt

/**
 * Export settings. 0 means "same as the project" where noted. Saved per project (and as the default for new ones).
 *
 * @param height short side of the frame in pixels (720, 1080, 2160 …); the width follows the project's aspect ratio
 * @param fps frame rate; only lower than the project's (Media3 drops frames, it doesn't invent new ones)
 * @param codec video MIME type (H.264, HEVC, AV1 – whatever the phone can encode)
 * @param bitrateMbps video bitrate; 0 = Auto (Standard for the format, see [videoMbps])
 * @param cbr constant bitrate (otherwise variable: better quality per MB)
 * @param keyframeSec seconds between keyframes; 0 = the encoder's choice (1 s)
 * @param highProfile H.264 High / HEVC Main – more efficient than Baseline/Main when the phone supports it
 * @param hdr keep HDR (HLG/PQ, 10-bit HEVC) – only when the sources are HDR and the phone can encode it
 * @param bitDepth bit depth of an SDR file: 8 (the default, also with 10-bit sources), 10 (HEVC/AV1 Main10) or 0 = Auto,
 *   same as the sources (10 if any clip is 10-bit)
 * @param hlg HDR made from the grade: every graded clip ends in OpenDRT, rendered as Rec.2100 HLG (10-bit HEVC) –
 *   see [ClipGrade.hlgReady]
 * @param dolby the HDR file (HLG from the grade, or the clips' own HDR) encoded as Dolby Vision profile 8.4 – an HLG base
 *   layer with dynamic metadata the phone's Dolby Vision encoder makes from the exported frames; plays as HLG where
 *   there is no Dolby Vision. Only on phones with a Dolby Vision encoder (see [EncoderCaps.dolbyVisionSupported])
 */
data class ExportSettings(
    val height: Int = 0,
    val fps: Double = 0.0,
    val codec: String = MimeTypes.VIDEO_H264,
    val bitrateMbps: Float = 0f,
    val cbr: Boolean = false,
    val keyframeSec: Float = 0f,
    val highProfile: Boolean = true,
    val hdr: Boolean = false,
    val audio: Boolean = true,
    val audioKbps: Int = 192,
    val sampleRate: Int = 0,
    val mono: Boolean = false,
    val bitDepth: Int = 8,
    val hlg: Boolean = false,
    /**
     * The bitrate goes to the encoder as chosen, above the range the encoder lists (set by the export when the chosen
     * bitrate is above it; not saved). An encoder that refuses fails at the start and the export runs again capped.
     */
    val uncapped: Boolean = false,
    /**
     * The file's date (the one galleries sort by): false = the first clip's recording date, so the export sits beside
     * that footage; true = the export's own, so it comes first.
     */
    val exportDate: Boolean = false,
    val dolby: Boolean = false,
    /**
     * The sources copied (and verified) before the file is made, and only the copies read ([ExportSources]): a source
     * changed meanwhile can't reach the file. false = read in place (no room for copies): a change is found by size,
     * change time and the content's hash before publishing, but one put back with its old change time is not.
     */
    val copySources: Boolean = true,
    /** Opt-in per project. Only affects floating-point HLG export of HDR sources. */
    val wideGrade: Boolean = false,
    /** Independent opt-in for HDR clips containing a Rec.709 film grade. */
    val wideFilm: Boolean = false,
    /** Opt-in per project: SDR clips' exposure matched to an HDR shot of the same scene beside them ([HlgMatch]). */
    val matchShots: Boolean = false,
    val soundOnly: Boolean = false,
    val soundFormat: SoundFormat = SoundFormat.WAV,
    val mp3Kbps: Int = 256,
) {
    fun toJson(): JSONObject = JSONObject().put("h", height).put("fps", fps).put("codec", codec).put("mbps", bitrateMbps.toDouble())
        .put("cbr", cbr).put("key", keyframeSec.toDouble()).put("high", highProfile).put("hdr", hdr)
        .put("audio", audio).put("akbps", audioKbps).put("sr", sampleRate).put("mono", mono).put("bits", bitDepth).put("hlg", hlg).put("now", exportDate).put("dv", dolby).put("copy", copySources).put("wideGrade", wideGrade).put("wideFilm", wideFilm).put("matchExposure", matchShots)
        .put("soundOnly", soundOnly).put("soundFormat", soundFormat.name).put("mp3Kbps", mp3Kbps)

    /** Output frame size for a [w]×[h] project (even dimensions, as encoders require). */
    fun outputSize(w: Int, h: Int): Pair<Int, Int> {
        if (height <= 0 || w <= 0 || h <= 0) return even(w) to even(h)
        val k = height.toDouble() / minOf(w, h)
        return even((w * k).roundToInt()) to even((h * k).roundToInt())
    }

    /**
     * Bitrate given to the encoder (Mbit/s): the chosen one, or for Auto Klipp's Standard for the file's size,
     * frame rate and codec. Media3's own guess is based on the source file's frame rate – wrong for footage whose file
     * declares a different (or no) frame rate, and in 4K the picture then turned blurry and blocky.
     */
    fun videoMbps(w: Int, h: Int, projectFps: Double): Double {
        if (bitrateMbps > 0f) return bitrateMbps.toDouble()
        val (ow, oh) = outputSize(w, h)
        val f = outputFps(projectFps).takeIf { it > 0.0 } ?: 30.0
        return ExportPresets.mbps(ExportPresets.STANDARD, ow, oh, f, codec)
    }

    /** Output frame rate (never higher than the project's). */
    fun outputFps(projectFps: Double): Double = if (fps <= 0.0) projectFps else minOf(fps, projectFps)

    /** Estimated file size in MB for [seconds] seconds. */
    fun estimateMb(w: Int, h: Int, projectFps: Double, seconds: Double): Double {
        val v = videoMbps(w, h, projectFps)
        val a = if (audio) audioKbps / 1000.0 else 0.0
        return (v + a) * seconds / 8.0
    }

    /** As a project without its own settings starts from them. */
    private fun inherited() = copy(soundOnly = false, wideGrade = false, wideFilm = false, matchShots = false)

    /** SDR in H.264 with Auto bits: the default until 8 bits became it – saved everywhere without being anyone's choice. */
    private val oldDefault: Boolean get() = codec == MimeTypes.VIDEO_H264 && bitDepth == 0 && !hdr && !hlg

    companion object {
        private fun even(v: Int) = (v.coerceAtLeast(2) / 2) * 2
        private val CODECS = setOf(MimeTypes.VIDEO_H264, MimeTypes.VIDEO_H265, MimeTypes.VIDEO_AV1)

        /** In saved settings: saved since 8 bits is the default, so Auto with H.264 is a choice (see [oldDefault]). */
        private const val CHOSEN = "bitsChosen"

        // Old/imported settings can contain numeric strings. "NaN" passes coerceIn but cannot be saved again.
        private fun JSONObject.bounded(key: String, max: Double): Double =
            optDouble(key, 0.0).let { if (it.isNaN()) 0.0 else it.coerceIn(0.0, max) }

        fun fromJson(o: JSONObject?): ExportSettings {
            val d = ExportSettings()
            o ?: return d
            return ExportSettings(
                o.optInt("h", 0).coerceIn(0, 8640), o.bounded("fps", 240.0),
                o.optString("codec").takeIf { it in CODECS } ?: d.codec, o.bounded("mbps", 400.0).toFloat(),
                o.optBoolean("cbr", false), o.bounded("key", 10.0).toFloat(), o.optBoolean("high", true),
                o.optBoolean("hdr", false), o.optBoolean("audio", true), o.optInt("akbps", 192).coerceIn(32, 512),
                o.optInt("sr", 0).coerceIn(0, 192_000), o.optBoolean("mono", false),
                o.optInt("bits", d.bitDepth).let { if (it == 0 || it == 8 || it == 10) it else d.bitDepth },
                o.optBoolean("hlg", false),
                exportDate = o.optBoolean("now", false),
                dolby = o.optBoolean("dv", false),
                copySources = o.optBoolean("copy", true),
                wideGrade = o.optBoolean("wideGrade", false),
                wideFilm = o.optBoolean("wideFilm", false),
                // ("matchShots" was saved as on in every project while that was the default: never anyone's choice)
                matchShots = o.optBoolean("matchExposure", false),
                soundOnly = o.optBoolean("soundOnly", false),
                soundFormat = SoundFormat.entries.find { it.name == o.optString("soundFormat") } ?: SoundFormat.WAV,
                mp3Kbps = o.optInt("mp3Kbps").takeIf { it in SoundFormat.mp3Rates } ?: d.mp3Kbps,
            )
        }

        private fun prefs(c: Context) = c.getSharedPreferences("export", Context.MODE_PRIVATE)

        private fun read(s: String?): JSONObject? = s?.let { runCatching { JSONObject(it) }.getOrNull() }

        /** [o] holds the old default as saved before 8 bits became the default, or imported ([CHOSEN] is missing). */
        private fun unchosen(o: JSONObject?) = o != null && !o.has(CHOSEN) && fromJson(o).oldDefault

        /**
         * Settings for project [projectId] (otherwise the last used, otherwise the defaults). A project's own are as saved;
         * the last used from before 8 bits became the default don't bring the old default to other projects.
         */
        fun load(c: Context, projectId: String?): ExportSettings {
            val p = prefs(c)
            projectId?.let { p.getString("p:$it", null) }?.let { return fromJson(read(it)) }
            val o = read(p.getString("last", null))
            val s = fromJson(o).inherited()
            return if (unchosen(o)) s.copy(bitDepth = ExportSettings().bitDepth) else s
        }

        /**
         * [last]: also the settings projects without their own start from (an imported project's own aren't). An older or
         * imported project still on the old default keeps it, but its exports don't make it the default again.
         */
        fun save(c: Context, projectId: String?, s: ExportSettings, last: Boolean = true) {
            val p = prefs(c)
            val carried = projectId != null && s.oldDefault && (!last || unchosen(read(p.getString("p:$projectId", null))))
            p.edit().apply {
                projectId?.let { putString("p:$it", s.toJson().apply { if (!carried) put(CHOSEN, true) }.toString()) }
                // What changes the image is chosen per project: never inherited from another one.
                if (last || projectId == null) {
                    val next = s.inherited().let { if (carried) it.copy(bitDepth = ExportSettings().bitDepth) else it }
                    putString("last", next.toJson().put(CHOSEN, true).toString())
                }
            }.apply()
        }

        /** Project [projectId]'s own settings go (an import that failed, a project deleted). */
        fun forget(c: Context, projectId: String) { prefs(c).edit().remove("p:$projectId").apply() }

        /**
         * Project [from]'s own settings become [to]'s too (a copy, a version restored as a new project) – not the last
         * used ones: a copy fell back on those, another project's (the alpha.14 review's B09). Nothing when [from] has none.
         * A restored version takes the project's settings as they are now: versions don't keep their own.
         */
        fun copyOwn(c: Context, from: String, to: String) {
            val p = prefs(c)
            val s = p.getString("p:$from", null) ?: return
            p.edit().putString("p:$to", s).apply()
        }
    }
}

/** Bitrate quality levels (Mbit/s), by resolution, frame rate and codec. */
object ExportPresets {
    const val LOW = 0
    const val STANDARD = 1
    const val HIGH = 2
    const val MAX = 3
    private val LABEL_IDS = intArrayOf(R.string.export_quality_low, R.string.export_quality_standard, R.string.export_quality_high, R.string.export_quality_max)
    val LABELS: List<String> get() = LABEL_IDS.map { Str.t(it) }
    private val FACTOR = floatArrayOf(0.45f, 0.75f, 1.2f, 2.4f)

    /**
     * H.264 1080p30 "Standard" ≈ 12 Mbit/s (in line with YouTube's upload recommendations), scaled by
     * pixels per second. HEVC and AV1 reach the same quality at roughly 60 and 50 % respectively.
     */
    fun mbps(level: Int, w: Int, h: Int, fps: Double, codec: String): Double {
        val px = w.toDouble() * h * fps / (1920.0 * 1080 * 30)
        val codecK = when (codec) { MimeTypes.VIDEO_H265, MimeTypes.VIDEO_DOLBY_VISION -> 0.6; MimeTypes.VIDEO_AV1 -> 0.5; else -> 1.0 }
        val v = 16.0 * Math.pow(px, 0.85) * FACTOR[level.coerceIn(0, 3)] * codecK
        return (Math.round(v * 2) / 2.0).coerceIn(0.5, 400.0)
    }
}

/** What the phone's encoders support (read once). */
@OptIn(UnstableApi::class)
object EncoderCaps {
    /** [label] is "name · hint" (callers split on " · "); resolved at use so it follows the app language. */
    data class Codec(val mime: String, @androidx.annotation.StringRes private val labelRes: Int) {
        val label: String get() = Str.t(labelRes)
    }
    private val KNOWN = listOf(
        Codec(MimeTypes.VIDEO_H264, R.string.export_codec_h264),
        Codec(MimeTypes.VIDEO_H265, R.string.export_codec_hevc),
        Codec(MimeTypes.VIDEO_AV1, R.string.export_codec_av1),
    )

    val codecs: List<Codec> by lazy {
        val supported = runCatching { EncoderUtil.getSupportedMimeTypes() }.getOrDefault(emptySet())
        KNOWN.filter { it.mime in supported }.ifEmpty { KNOWN.take(1) }
    }

    /** Can any encoder for [mime] handle [w]×[h]? */
    fun sizeSupported(mime: String, w: Int, h: Int): Boolean = runCatching {
        EncoderUtil.getSupportedEncoders(mime).any { EncoderUtil.isSizeSupported(it, mime, w, h) }
    }.getOrDefault(false)

    /** The highest bitrate (Mbit/s) the phone's first encoder for [mime] lists – Media3 caps the bitrate there. null = unknown. */
    fun maxMbps(mime: String): Double? = runCatching {
        EncoderUtil.getSupportedEncoders(mime).firstOrNull()?.let { EncoderUtil.getSupportedBitrateRange(it, mime).upper / 1e6 }
    }.getOrNull()

    /**
     * Can the phone encode Dolby Vision 8.4 – an encoder for video/dolby-vision that takes an HLG (BT.2020) input?
     * Phones that record Dolby Vision have one (e.g. c2.qti.dv.encoder).
     */
    val dolbyVisionSupported: Boolean by lazy {
        // Android's muxer writes the Dolby Vision configuration from Android 13
        if (android.os.Build.VERSION.SDK_INT < 33) return@lazy false
        runCatching {
            val ci = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(C.COLOR_TRANSFER_HLG).build()
            EncoderUtil.getSupportedEncodersForHdrEditing(MimeTypes.VIDEO_DOLBY_VISION, ci).isNotEmpty()
        }.getOrDefault(false)
    }

    /** Can the phone encode HDR (HLG or PQ, 10-bit) with HEVC? */
    val hdrSupported: Boolean get() = hlgSupported || pqSupported

    /**
     * Per transfer – an export is checked for the one it writes ([keeps]): a phone that can encode HLG but not PQ passed
     * [hdrSupported], and Media3 then fell back from keeping HDR to tone mapping without a word (review of 519).
     */
    val hlgSupported: Boolean by lazy { encodes(C.COLOR_TRANSFER_HLG) }
    val pqSupported: Boolean by lazy { encodes(C.COLOR_TRANSFER_ST2084) }

    /** Can the phone keep HDR as PQ ([pq]) or HLG with HEVC? */
    fun keeps(pq: Boolean): Boolean = if (pq) pqSupported else hlgSupported

    private fun encodes(transfer: Int): Boolean = runCatching {
        val ci = ColorInfo.Builder().setColorSpace(C.COLOR_SPACE_BT2020).setColorRange(C.COLOR_RANGE_LIMITED).setColorTransfer(transfer).build()
        EncoderUtil.getSupportedEncodersForHdrEditing(MimeTypes.VIDEO_H265, ci).isNotEmpty()
    }.getOrDefault(false)
}

/**
 * The timeline's frame rate: at most one frame per slot of [fps] frames a second, its timestamp moved to the slot (at most
 * half a frame from the source time) – the rule is [FrameGrid]. Gives the export a constant frame rate even from
 * variable-frame-rate clips; playback's main player gets it too, so it shows the frames the export has.
 *
 * Each item is a stream of its own: the export rebuilds its effect chain for every item (the effects differ) and so starts
 * over; in playback the chain may run on across items, so [startsUs] (the items' starts on the timeline, µs) start it
 * over there. A seek (flush) starts it over as well.
 *
 * Media3's own FrameDropEffect.createDefaultFrameDropEffect keeps the frame closest to the target spacing from the
 * previous one, so 30 → 24 or 25 → 24 drops almost nothing at all.
 */
@OptIn(UnstableApi::class)
class FrameRateEffect(
    val fps: Double, val startsUs: LongArray = LongArray(0),
    /** Per segment (see [Streams]): its source frame time on the timeline. */
    val nominalUs: LongArray = LongArray(0),
    /** Playback (see [Streams]). */
    val itemEnds: Boolean = true,
    /**
     * Where the composition's time 0 lies on the timeline (µs): a render of a part (a pre-rendered chunk) has its slots
     * on the timeline's grid, not counted from its own start – a chunk starting between two slots (a 25 fps timeline
     * changed to 60) got a grid of its own, offset, and a frame more than its slots.
     */
    val originUs: Long = 0L,
    /** See [Streams]. */
    val cutAtStart: Boolean = false,
    /** Playback: the paused player's frame for the playhead's slot (see PausedPick). */
    val pick: PausedPick? = null,
    /** See [Streams]. */
    val cutsUs: LongArray = LongArray(0),
    /** Which build the rule runs in (play, export, render) – for [TauTrace] only. */
    val traceLabel: String = "",
    /**
     * Test builds' prototype (TimeMap, off by default: null), playback: each frame is CHOSEN at its canonical time, from
     * its item's own mapping reported by the renderer; its timestamp in and the output rule stay as they are. A frame of
     * a prototype run without its mapping, and every frame after it, is not passed on (the run is invalid).
     */
    val timeMap: TimeMap.Run? = null,
) : androidx.media3.effect.GlEffect, androidx.media3.effect.KlippPrecision.FrameOwner {
    // Each composition creates its own instance. Export and cache renders
    // have no receipt, even while the viewer is seeking.
    @Volatile internal var receipt: androidx.media3.effect.KlippPrecision.FrameReceipt? = null
    override fun receiptFor(output: android.view.Surface): androidx.media3.effect.KlippPrecision.FrameReceipt? {
        val pending = receipt ?: return null
        return if (output === FrameHook.monitor) pending else null
    }

    // The frames passed on only to end their item (Streams.endOnly), by their time out, until the last stage asks.
    private val endOnly: MutableSet<Long> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    override fun takeEndOnly(ptsUs: Long): Boolean = endOnly.remove(ptsUs)

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): androidx.media3.effect.GlShaderProgram =
        Program(Streams(fps, startsUs, originUs, nominalUs, itemEnds && startsUs.isNotEmpty(), cutAtStart, cutsUs), pick, traceLabel, originUs, timeMap, endOnly)

    /**
     * Frames that aren't needed are handed back at once – as Media3's own frame dropping does: the input texture is
     * released to the stage before and the next frame is asked for (the frame never reaches the output, so this stage
     * holds nothing). The others pass through unchanged (only the timestamp changes).
     */
    private class Program(private val rule: Streams, private val pick: PausedPick?, private val label: String = "", private val originUs: Long = 0L,
                          private val timeMap: TimeMap.Run? = null, private val endOnly: MutableSet<Long>) : androidx.media3.effect.PassthroughShaderProgram() {
        override fun queueInputFrame(gl: androidx.media3.common.GlObjectsProvider, tex: androidx.media3.common.GlTextureInfo, presentationTimeUs: Long) {
            // (the prototype: the time the frame is chosen at – its own unless the run maps; a prototype run's frame without
            // its mapping makes the run invalid, and none of its frames is passed on from then: handed back as dropped)
            val choice = if (timeMap == null || !timeMap.prototype) presentationTimeUs else timeMap.take(presentationTimeUs) ?: run {
                if (TauTrace.on) TauTrace.log("rate $label in=$presentationTimeUs dropped: run invalid")
                inputListener.onInputFrameProcessed(tex)
                inputListener.onReadyToAcceptInputFrame()
                return
            }
            val ruled = rule.next(presentationTimeUs, choice)
            // a paused seek: the rule runs over every frame, only the slot's frame is shown (at its own presented time);
            // a held frame goes back without the next one asked for (the seek's flush asks again)
            val out = if (pick == null || !pick.active) ruled else when (pick.onFrame(presentationTimeUs, ruled)) {
                PausedPick.SHOW -> ruled ?: presentationTimeUs
                PausedPick.HOLD -> { inputListener.onInputFrameProcessed(tex); return }
                else -> null
            }
            // (diagnostics: every frame's time into and out of the rule, the cut trace)
            if (CutTrace.on) CutTrace.log("rate", "in=$presentationTimeUs out=${out ?: "drop"}")
            // (test builds: the same with the rule's segment and slot – read after it decided)
            if (TauTrace.on) TauTrace.log("rate $label in=$presentationTimeUs c=$choice origin=$originUs seg=${rule.segForTrace} segStart=${rule.segStartForTrace} slot=${rule.slotForTrace} ruled=${ruled ?: "drop"} out=${out ?: "drop"}")
            if (out == null) {
                inputListener.onInputFrameProcessed(tex)
                inputListener.onReadyToAcceptInputFrame()
                return
            }
            // (a paused seek's pick shows the frame it chose, whatever the rule calls it)
            if (rule.endOnly && (pick == null || !pick.active)) endOnly.add(out)
            super.queueInputFrame(gl, tex, out)
        }

        override fun signalEndOfCurrentInputStream() {
            if (CutTrace.on) CutTrace.log("rate", "end of the input stream")
            super.signalEndOfCurrentInputStream()
        }

        override fun flush() {
            rule.reset()
            endOnly.clear()
            pick?.onFlush()
            // (the prototype: every frame queued before the flush is dropped by it – their entries go, a new generation)
            timeMap?.takeIf { it.prototype }?.let { m -> m.onChainFlush(); if (TauTrace.on) TauTrace.log("map ${m.label}#${m.id} flush rule") }
            super.flush()
        }
    }

    /**
     * The rule over items (pure, for tests): a frame's new time (µs), or null when it is dropped. With item edges
     * ([startsUs], playback) an item's last frames are kept at or after their own time (FrameGrid.nearEnd); the export
     * passes none.
     */
    class Streams(
        fps: Double, private val startsUs: LongArray, private val originUs: Long = 0L,
        /** Each segment's source frame time on the timeline (µs, 0: not known): [0] before the first start, [i + 1] from startsUs[i]. */
        private val nominalUs: LongArray = LongArray(0),
        /** Playback: an item's last frames are kept for Media3's end of item (FrameGrid.nearEnd); the export doesn't need it. */
        private val itemEnds: Boolean = startsUs.isNotEmpty(),
        /** A pre-rolled part cut into a segment at the composition's start: that segment isn't pinned (SourceSampler). */
        private val cutAtStart: Boolean = false,
        /** Segment starts (composition µs) that are cuts, not a clip's own start – not pinned either (a live clip after a pre-rendered piece). */
        private val cutsUs: LongArray = LongArray(0),
    ) {
        private val grid = FrameGrid(fps)
        private val sampler = SourceSampler(fps)
        private var seg = Int.MIN_VALUE
        private var prevIn = Long.MIN_VALUE
        private var lastOut = Long.MIN_VALUE

        /**
         * The last frame given a time is there for Media3's end of item only: the rule shows it on no slot (the export
         * drops it), and its time lies within the read-ahead of the next item's start, whose first frame has the slot.
         */
        var endOnly = false
            private set

        fun reset() { sampler.reset(); seg = Int.MIN_VALUE; prevIn = Long.MIN_VALUE; lastOut = Long.MIN_VALUE; endOnly = false }

        /** [TauTrace]: the segment the last frame was counted in (−1 before the first start), its start (µs), and its slot. */
        val segForTrace: Int get() = seg
        val segStartForTrace: Long get() = if (seg < 0) 0L else startsUs[seg]
        val slotForTrace: Long get() = sampler.lastCForTrace

        /**
         * [cUs]: the time the frame is CHOSEN at – its own ([tUs]) unless the prototype gives its canonical time (TimeMap):
         * the segment and the slot follow it; the frame's own time still decides an item's last frames (kept at or after
         * it, for Media3's end of the item).
         */
        fun next(tUs: Long, cUs: Long = tUs): Long? {
            // the segment the frame belongs to (its first frame is read up to LEAD early); a new one starts a new stream
            var i = -1
            while (i + 1 < startsUs.size && cUs >= startsUs[i + 1] - FrameGrid.LEAD_US) i++
            if (i != seg) {
                val fresh = seg != Int.MIN_VALUE
                sampler.startSegment((if (i < 0) 0L else startsUs[i]) + originUs, nominalUs.getOrElse(i + 1) { 0L },
                    if (i + 1 < startsUs.size) startsUs[i + 1] + originUs else Long.MAX_VALUE, pinFirst = !(cutAtStart && i < 0) && !(i >= 0 && startsUs[i] in cutsUs))
                // (after a seek the stream picks up inside its segment: no frame before it – see SourceSampler)
                if (fresh) prevIn = Long.MIN_VALUE
                seg = i
            }
            val step = if (prevIn != Long.MIN_VALUE && tUs > prevIn) tUs - prevIn else 0L
            prevIn = tUs
            val end = if (i + 1 < startsUs.size) startsUs[i + 1] else Long.MAX_VALUE
            val out = sampler.next(cUs + originUs)?.let { it - originUs }
            val at = if (itemEnds && step > 0 && FrameGrid.nearEnd(tUs, end, step)) FrameGrid.lastFrameAt(tUs, out, end, lastOut, grid.stepUs, originUs) else out
            endOnly = out == null && at != null && at >= end - FrameGrid.LEAD_US
            if (at != null) lastOut = at
            return at
        }
    }

    companion object {
        /** The times (µs) of [timesUs] that are kept – same rule as the effect, for tests. */
        fun keep(timesUs: List<Long>, fps: Double): List<Long> = FrameGrid.keep(timesUs, fps)
    }
}
