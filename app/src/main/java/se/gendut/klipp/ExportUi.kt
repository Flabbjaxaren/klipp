package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.HlgRoute.Limit as HlgLimit
import se.gendut.klipp.engine.EncoderCaps
import se.gendut.klipp.engine.ExportPresets
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.SoundFormat
import se.gendut.klipp.engine.SoundOutput
import se.gendut.klipp.engine.Lame
import androidx.media3.common.MimeTypes

/** Short sides to choose from (0 = the project's). */
private val HEIGHTS = listOf(0, 480, 720, 1080, 1440, 2160)
private val EXPORT_FPS = listOf(0.0, 23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0)

/**
 * The export's frame rates below the project's [projectFps] (the project's own is "Project"), with [saved] – the rate the
 * settings hold – among them when it is one the export makes but the list hasn't (an imported setting).
 */
internal fun exportFpsChoices(projectFps: Double, saved: Double): List<Double> {
    fun below(f: Double) = f > 0.0 && f <= projectFps + 0.01 && kotlin.math.abs(f - projectFps) >= 0.001
    val list = EXPORT_FPS.filter(::below)
    return if (below(saved) && list.none { kotlin.math.abs(it - saved) < 0.001 }) (list + saved).sorted() else list
}
private val AUDIO_KBPS = listOf(96, 128, 192, 256, 320)
private val SAMPLE_RATES = listOf(0, 44_100, 48_000)
private val KEYFRAMES = listOf(0f, 0.5f, 1f, 2f, 5f)

/**
 * All export options (also used as the default when a project is created): resolution, frame rate, codec,
 * bitrate (levels or custom), CBR/VBR, keyframes, profile, SDR/HDR and audio.
 *
 * @param hdrPossible the sources are HDR and the phone can encode HDR; [hdrBlocked] = why it still isn't possible (grade).
 *   Keeping HDR is offered only when [caps] can encode the transfer the export keeps ([hdrPq]: PQ, else HLG) – review of
 *   520: a phone with HLG but no PQ encoder offered it for PQ clips and the plan made SDR of it.
 * @param hlgReady HLG can be made (an HDR encoder, no timeline look – see hlgReadyOf)
 */
@Composable
fun ExportOptions(
    s: ExportSettings, seqW: Int, seqH: Int, projectFps: Double,
    hdrPossible: Boolean, hdrBlocked: String?,
    /** Some clip is 10-bit (null = not known). */
    anyTenBit: Boolean? = null,
    caps: se.gendut.klipp.engine.EncoderInfo = se.gendut.klipp.engine.PhoneEncoders,
    /** The project's length (s): the presets show their estimated size (0 = not shown). */
    seconds: Double = 0.0,
    hlgReady: Boolean = false,
    /** Why HLG can't be made (shown under the choices). */
    hlgWhyNot: String? = null,
    /** What HLG makes of the grades (see hlgSdrNote): some or all clips go in as SDR. */
    hlgSdrNote: String? = null,
    /**
     * The project is Mono: the export is mono whatever [s] says ([ExportSettings.mono] means "also downmix a Stereo
     * project"), so Mono shows as chosen and Stereo can't be picked. The settings themselves are left as they are.
     */
    projectMono: Boolean = false,
    /** [hdrBlocked] is because the timeline has a freeze frame or a picture (not a grade, see ExportPlan.Kind.HDR_STILLS). */
    hdrStills: Boolean = false,
    /** [hdrBlocked] is because of these SDR video clips (not a grade, see ExportPlan.Kind.HDR_SDR_VIDEO). */
    hdrSdrVideo: List<String> = emptyList(),
    /** Keeping HDR keeps PQ (the first HDR clip is PQ): no Dolby Vision 8.4 then (see ExportPlan.Kind.DV_PQ). */
    hdrPq: Boolean = false,
    canGradeWide: Boolean = false,
    canFilmWide: Boolean = false,
    canMatchShots: Boolean = hdrSdrVideo.isNotEmpty(),
    /** The caller's latest choice. Two events can arrive before the next composition. */
    current: () -> ExportSettings = { s },
    onChange: (ExportSettings) -> Unit,
) {
    // the same plan the export itself follows: what is made, what is refused, what to know
    fun planOf(x: ExportSettings) = se.gendut.klipp.engine.ExportPlan.resolve(x, seqW, seqH, projectFps, hdrPossible, anyTenBit, hdrBlocked != null && !hdrStills && hdrSdrVideo.isEmpty(), caps, hlgReady, stills = hdrStills, sdrVideo = hdrSdrVideo, hdrPq = hdrPq)
    val plan = planOf(s)
    val (ow, oh) = s.outputSize(seqW, seqH)
    val outFps = s.outputFps(projectFps)
    val auto = stringResource(R.string.exportui_auto)
    val projects = stringResource(R.string.exportui_project_setting)
    // (asked of the same encoders as the plan: what is offered is what it can make)
    val canHlg = caps.keeps(pq = false) != se.gendut.klipp.engine.Support.NO

    // simple mode: the preset, the resolution and HDR (HLG) when it can be made – the same settings the tabs write;
    // what advanced mode set beyond them is kept and said
    if (LocalSimple.current) {
        val preset = se.gendut.klipp.engine.ExportPreset.of(s, seqW, seqH, projectFps, caps)
        // (only where the card's size is the one made: a 4K project with Best compatibility at its own size showed Good –
        // "Full HD" – as chosen, and the file was 4K)
        val q = SimpleQuality.of(s, preset)?.takeIf { it.apply(s, seqW, seqH, projectFps, caps).outputSize(seqW, seqH) == s.outputSize(seqW, seqH) }
        if (q == null) Note(stringResource(R.string.simple_export_custom))
        ExportIssues(plan) { if (current() == s) onChange(it) }
        for (k in SimpleQuality.entries) {
            val x = k.apply(s, seqW, seqH, projectFps, caps)
            val px = planOf(x)
            val (w2, h2) = x.outputSize(seqW, seqH)
            val size = if (seconds > 0) " · ≈ " + sizeLabel(px.effective.estimateMb(seqW, seqH, projectFps, seconds)) else ""
            QualityCard(stringResource(k.label), stringResource(k.hint, minOf(w2, h2).let { if (it >= 2160) "4K" else if (it == 1080) "Full HD" else "${it}p" }) + size,
                q == k, k == SimpleQuality.GOOD, px.ok, "exp:quality:${k.name}") { onChange(k.apply(current(), seqW, seqH, projectFps, caps)) }
        }
        // (one switch, the whole row: the row and the switch in it were two controls beside each other to a screen reader,
        // the row without a state and the switch without a name)
        if (hlgReady && canHlg) Row(
            Modifier.fillMaxWidth().testTag("exp:simpleHlg")
                .toggleable(value = plan.hlg, role = androidx.compose.ui.semantics.Role.Switch) {
                    val latest = current()
                    onChange(if (!planOf(latest).hlg) latest.copy(hdr = false, hlg = true, codec = MimeTypes.VIDEO_H265) else SimpleQuality.withoutHlg(latest, seqW, seqH, projectFps, caps))
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.simple_export_hlg), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                Text(stringResource(R.string.simple_export_hlg_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
            androidx.compose.material3.Switch(plan.hlg, null,
                colors = androidx.compose.material3.SwitchDefaults.colors(checkedThumbColor = K.OnPrimary, checkedTrackColor = K.Primary))
        }
        if (plan.hdr) Note(stringResource(R.string.simple_export_keep_hdr))
        if (plan.hlg) WideGradeChoices(s, canGradeWide, canFilmWide, canMatchShots, current, onChange)
        if (plan.hlg && hlgSdrNote != null) Note(hlgSdrNote)
        return
    }
    // presets in plain words on top of the tabs: each sets codec, bit depth, bitrate and audio; any other choice = custom.
    // (the two 8-bit ones turn HLG off themselves – ExportPreset.apply – in both modes)
    fun applied(p: se.gendut.klipp.engine.ExportPreset) = p.apply(s, seqW, seqH, projectFps, caps)
    val preset = se.gendut.klipp.engine.ExportPreset.of(s, seqW, seqH, projectFps, caps)
    DropField(stringResource(R.string.exportui_preset), se.gendut.klipp.engine.ExportPreset.entries.map { p ->
        val x = applied(p)
        val px = planOf(x)
        val what = when (p) {
            se.gendut.klipp.engine.ExportPreset.COMPATIBLE -> stringResource(R.string.exportpreset_compatible_hint)
            se.gendut.klipp.engine.ExportPreset.SMALLER -> stringResource(R.string.exportpreset_smaller_hint, codecName(px.effective.codec))
            se.gendut.klipp.engine.ExportPreset.QUALITY -> stringResource(R.string.exportpreset_quality_hint, codecName(px.effective.codec))
            se.gendut.klipp.engine.ExportPreset.CUSTOM -> stringResource(R.string.exportpreset_custom_hint)
        }
        // the estimate is what the preset makes (a "smaller" file only says so when the numbers do)
        val size = if (seconds > 0 && p != se.gendut.klipp.engine.ExportPreset.CUSTOM) " · ≈ " + sizeLabel(px.effective.estimateMb(seqW, seqH, projectFps, seconds)) else ""
        Opt(p, stringResource(when (p) {
            se.gendut.klipp.engine.ExportPreset.COMPATIBLE -> R.string.exportpreset_compatible
            se.gendut.klipp.engine.ExportPreset.SMALLER -> R.string.exportpreset_smaller
            se.gendut.klipp.engine.ExportPreset.QUALITY -> R.string.exportpreset_quality
            se.gendut.klipp.engine.ExportPreset.CUSTOM -> R.string.exportpreset_custom
        }), what + size, enabled = p != se.gendut.klipp.engine.ExportPreset.CUSTOM || preset == p, key = p.name)
    }, preset, "exp:preset") { p -> onChange(p.apply(current(), seqW, seqH, projectFps, caps)) }

    @Composable fun resolution() = DropField(stringResource(R.string.exportui_resolution), HEIGHTS.map { h ->
        val (w2, h2) = s.copy(height = h).outputSize(seqW, seqH)
        // only a size no encoder can make is closed (one the chosen codec can't make is made in another)
        val p2 = planOf(s.copy(height = h))
        Opt(h, if (h == 0) projects else if (h == 2160) "4K" else "${h}p",
            if (!p2.ok) stringResource(R.string.exportui_res_hint_unsupported, w2, h2)
            else if (h > 0 && minOf(w2, h2) > minOf(seqW, seqH)) stringResource(R.string.exportui_res_hint_upscaled, w2, h2)
            else if (p2.effective.codec != s.codec && !p2.tenBit) "${w2}×$h2 · ${codecName(p2.effective.codec)}"
            else "${w2}×$h2",
            enabled = p2.ok || h == s.height, key = "h$h")
    }, s.height, "exp:res") { onChange(current().copy(height = it)) }


    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) }
    ConnectedToggleGroup(
        listOf(stringResource(R.string.exportui_tab_video), stringResource(R.string.exportui_tab_quality), stringResource(R.string.exportui_color), stringResource(R.string.exportui_audio)),
        tab, { tab = it }, Modifier.padding(vertical = 6.dp).fillMaxWidth(), tag = { "expTab:$it" },
    )
    ExportIssues(plan) { if (current() == s) onChange(it) }
    when (tab) {
        0 -> {
    resolution()

    // higher than the project isn't possible (frames aren't invented); same as the project = "Project"
    // (a rate the settings hold that isn't in the list – an imported project's 12 fps, say – is listed too: it showed as
    // "Project" while the export made that rate, F127)
    val fpsOpts = listOf(Opt(0.0, projects, stringResource(R.string.exportui_fps_value, fpsLabel(projectFps)), key = "fps0")) +
        exportFpsChoices(projectFps, s.fps).map { Opt(it, stringResource(R.string.exportui_fps_value, fpsLabel(it)), key = "fps$it") }
    val fpsSel = if (s.fps <= 0.0 || kotlin.math.abs(s.fps - projectFps) < 0.001) 0.0 else fpsOpts.firstOrNull { kotlin.math.abs(it.value - s.fps) < 0.001 }?.value ?: 0.0
    DropField(stringResource(R.string.exportui_frame_rate), fpsOpts, fpsSel, "exp:fps") { onChange(current().copy(fps = it)) }

    DropField(stringResource(R.string.exportui_codec), EncoderCaps.codecs.map { c ->
        Opt(c.mime, c.label.substringBefore(" · "), c.label.substringAfter(" · ", ""), enabled = !(s.hdr || s.hlg) || c.mime == MimeTypes.VIDEO_H265, key = c.mime.substringAfter('/'))
    }, s.codec, "exp:codec") { onChange(current().copy(codec = it)) }

    // bit depth (SDR): Auto follows the sources – 10-bit is encoded as HEVC/AV1 Main10 (H.264 is then swapped for HEVC)
    if (!s.hdr && !s.hlg) {
        // (follows the codec: not remembered)
        val tenCodec = se.gendut.klipp.engine.ExportPlan.tenBitCodec(s.codec, caps)
        val tenHint = when {
            tenCodec == null -> stringResource(R.string.exportui_bits_no_ten)
            s.codec == MimeTypes.VIDEO_H264 -> stringResource(R.string.exportui_bits_h264_hevc)
            else -> stringResource(R.string.exportui_bits_main10)
        }
        DropField(stringResource(R.string.exportui_bit_depth), listOf(
            Opt(0, auto, stringResource(R.string.exportui_bits_auto_hint), key = "b0"),
            Opt(8, stringResource(R.string.exportui_bits_8), stringResource(R.string.exportui_bits_8_hint), key = "b8"),
            Opt(10, stringResource(R.string.exportui_bits_10), tenHint, enabled = tenCodec != null, key = "b10"),
        ), s.bitDepth, "exp:bits") { onChange(current().copy(bitDepth = it)) }
    }

        }
        1 -> {
    // quality: the encoder's choice, four levels by format and codec, or a custom bitrate
    fun mbps(x: ExportSettings, index: Int): Float {
        val (w, h) = x.outputSize(seqW, seqH)
        return ExportPresets.mbps(index, w, h, x.outputFps(projectFps), x.codec).toFloat()
    }
    val levels = ExportPresets.LABELS.indices.map { ExportPresets.mbps(it, ow, oh, outFps, s.codec) }
    val matched = levels.indexOfFirst { s.bitrateMbps > 0f && kotlin.math.abs(s.bitrateMbps - it) < 0.01 }
    // the bitrate that was chosen as a custom one: Custom stays shown only while the settings hold it, also where it is a
    // level's too (a preset picked above changed the bitrate, and Custom stayed – with a slider – over what was Auto)
    var customAt by remember { mutableStateOf(s.bitrateMbps.takeIf { it > 0f && matched < 0 }) }
    val qSel = when { s.bitrateMbps <= 0f -> -1; s.bitrateMbps == customAt -> CUSTOM_Q; matched >= 0 -> matched; else -> CUSTOM_Q }
    // (Auto is worked out for the codec the file gets, not the chosen one: H.264 with 10-bit sources is made as HEVC)
    val autoMbps = ExportPresets.mbps(ExportPresets.STANDARD, ow, oh, outFps, plan.effective.codec)
    DropField(stringResource(R.string.exportui_quality),
        listOf(Opt(-1, auto, stringResource(R.string.exportui_quality_auto_hint, mbpsLabel(autoMbps)), key = "auto")) +
            levels.mapIndexed { i, m -> Opt(i, ExportPresets.LABELS[i], mbpsLabel(m), key = "q$i") } +
            Opt(CUSTOM_Q, stringResource(R.string.exportui_quality_custom), stringResource(R.string.exportui_quality_custom_hint), key = "custom"),
        qSel, "exp:q",
    ) { v ->
        val latest = current()
        when (v) {
            -1 -> { customAt = null; onChange(current().copy(bitrateMbps = 0f)) }
            CUSTOM_Q -> {
                val bitrate = latest.bitrateMbps
                val at = if (bitrate > 0f) bitrate else mbps(latest, ExportPresets.STANDARD)
                customAt = at
                if (at != bitrate) onChange(latest.copy(bitrateMbps = at))
            }
            else -> { customAt = null; onChange(latest.copy(bitrateMbps = mbps(latest, v))) }
        }
    }
    if (qSel == CUSTOM_Q) PropSlider(stringResource(R.string.exportui_mbps_unit), if (s.bitrateMbps > 0f) s.bitrateMbps else levels[ExportPresets.STANDARD].toFloat(), 1f, 300f, levels[ExportPresets.STANDARD].toFloat(),
        { "%.0f".format(it) }, "expBitrate", lane = false) { val at = Math.round(it).toFloat(); customAt = at; onChange(current().copy(bitrateMbps = at)) }
    Chips {
        Choice(stringResource(R.string.exportui_vbr), !s.cbr, true, "exp:vbr") { onChange(current().copy(cbr = false)) }
        Choice(stringResource(R.string.exportui_cbr), s.cbr, true, "exp:cbr") { onChange(current().copy(cbr = true)) }
    }

    val keyAutoHint = stringResource(R.string.exportui_keyframe_auto_hint)
    val keyDenseHint = stringResource(R.string.exportui_keyframe_dense_hint)
    DropField(stringResource(R.string.exportui_keyframes), KEYFRAMES.map { k ->
        Opt(k, if (k == 0f) auto else stringResource(R.string.exportui_keyframe_every, if (k % 1f == 0f) k.toInt().toString() else "%.1f".format(k)),
            if (k == 0f) keyAutoHint else if (k <= 0.5f) keyDenseHint else null, key = "k$k")
    }, s.keyframeSec, "exp:key") { onChange(current().copy(keyframeSec = it)) }
    if (s.codec == MimeTypes.VIDEO_H264 && !s.hdr && !s.hlg) {
        SectionLabel(stringResource(R.string.exportui_profile))
        Chips {
            Choice(stringResource(R.string.exportui_profile_high), s.highProfile, true, "exp:high") { onChange(current().copy(highProfile = true)) }
            Choice(stringResource(R.string.exportui_profile_encoder), !s.highProfile, true, "exp:baseline") { onChange(current().copy(highProfile = false)) }
        }
        // the phone whose ordinary encoder writes 480p with PAL primaries: the other encoder has no High (see SdEncoder)
        val sd = se.gendut.klipp.engine.SdEncoder
        if (sd.affected(android.os.Build.MANUFACTURER, android.os.Build.MODEL, android.os.Build.VERSION.SDK_INT) &&
            minOf(plan.width, plan.height) == 480 && sd.wanted(plan.effective, plan.tenBit, plan.fps))
            Note(stringResource(R.string.exportui_profile_sd_note, stringResource(R.string.exportui_profile_encoder)))
    }

        }
        2 -> {
    // the chips show what will be made (the plan), not a saved choice that can't apply to this project – a saved
    // "keep HDR" showed selected in a project without HDR clips while the file was SDR
    // (keeping HDR keeps the first HDR clip's transfer: the phone must encode that one, not just some HDR)
    val keepsTransfer = caps.keeps(hdrPq) != se.gendut.klipp.engine.Support.NO
    Chips {
        Choice("SDR · Rec.709", !plan.hdr && !plan.hlg, true, "exp:sdr") { onChange(current().copy(hdr = false, hlg = false)) }
        Choice(stringResource(R.string.exportui_hdr_keep), plan.hdr, hdrPossible && hdrBlocked == null && keepsTransfer, "exp:hdr") { onChange(current().copy(hdr = true, hlg = false, codec = MimeTypes.VIDEO_H265)) }
        Choice("HLG · Rec.2100", plan.hlg, hlgReady && canHlg, "exp:hlg") { onChange(current().copy(hdr = false, hlg = true, codec = MimeTypes.VIDEO_H265)) }
    }
    Note(when {
        plan.hlg -> stringResource(R.string.exportui_note_hlg)
        plan.hdr -> stringResource(R.string.exportui_note_hdr)
        hdrBlocked != null -> hdrBlocked
        hdrPossible && !keepsTransfer -> stringResource(if (hdrPq) R.string.exportui_note_hdr_no_pq else R.string.exportui_note_hdr_no_hlg)
        !hdrPossible -> stringResource(R.string.exportui_note_hdr_impossible)
        else -> stringResource(R.string.exportui_note_sdr)
    })
    if (!plan.hlg && hlgWhyNot != null) Note(stringResource(R.string.exportui_hlg_why_not, hlgWhyNot))
    if (plan.hlg) WideGradeChoices(s, canGradeWide, canFilmWide, canMatchShots, current, onChange)
    if (plan.hlg && hlgSdrNote != null) Note(hlgSdrNote)
    // either HDR file as Dolby Vision 8.4, on phones with a Dolby Vision encoder (the same HLG underneath)
    if ((plan.hdr || plan.hlg) && caps.dolbyVision == se.gendut.klipp.engine.Support.YES) {
        SectionLabel(stringResource(R.string.exportui_hdr_format))
        Chips {
            Choice(stringResource(R.string.exportui_hdr_format_hevc), !plan.effective.dolby, true, "exp:hevcHdr") { onChange(current().copy(dolby = false)) }
            Choice(stringResource(R.string.exportui_hdr_format_dv), plan.effective.dolby, !(plan.hdr && hdrPq), "exp:dv") { onChange(current().copy(dolby = true)) }
        }
        if (plan.effective.dolby) Note(stringResource(R.string.exportui_note_dv))
        // (PQ kept: Dolby Vision 8.4 can't be made – said here unless it was asked for, then it is said above the options)
        else if (plan.hdr && hdrPq && plan.warnings.none { it.kind == se.gendut.klipp.engine.ExportPlan.Kind.DV_PQ }) Note(stringResource(R.string.exportplan_dv_pq))
    }

        }
        else -> {
    Chips {
        Choice(stringResource(R.string.exportui_with_audio), s.audio, true, "exp:audio") { onChange(current().copy(audio = true)) }
        Choice(stringResource(R.string.exportui_without_audio), !s.audio, true, "exp:noaudio") { onChange(current().copy(audio = false)) }
    }
    if (s.audio) {
        val aqSpeech = stringResource(R.string.exportui_aq_speech)
        val aqGood = stringResource(R.string.exportui_aq_good)
        val aqStandard = stringResource(R.string.exportui_aq_standard)
        val aqHigh = stringResource(R.string.exportui_aq_high)
        DropField(stringResource(R.string.exportui_audio_quality), AUDIO_KBPS.map { k ->
            Opt(k, stringResource(R.string.exportui_aac, k), when { k <= 96 -> aqSpeech; k <= 128 -> aqGood; k <= 192 -> aqStandard; else -> aqHigh }, key = "a$k")
        }, s.audioKbps, "exp:akbps") { onChange(current().copy(audioKbps = it)) }
        DropField(stringResource(R.string.exportui_sample_rate), SAMPLE_RATES.map { r ->
            Opt(r, if (r == 0) projects else srLabel(r), key = "sr$r")
        }, s.sampleRate, "exp:sr") { onChange(current().copy(sampleRate = it)) }
        Chips {
            Choice(stringResource(R.string.exportui_stereo), !s.mono && !projectMono, !projectMono, "exp:stereo") { onChange(current().copy(mono = false)) }
            Choice(stringResource(R.string.exportui_mono), s.mono || projectMono, !projectMono, "exp:mono") { onChange(current().copy(mono = true)) }
        }
        if (projectMono) Text(stringResource(R.string.exportui_project_mono), color = K.OnSurfaceVar, fontSize = 12.sp,
            modifier = Modifier.padding(horizontal = 16.dp).testTag("exp:projectMono"))
    }
        }
    }
}

private const val CUSTOM_Q = 99

/** The dialog shown when tapping Export: file name, all options and an estimate of the file. */
@Composable
fun ExportDialog(
    initial: ExportSettings, defaultName: String, seqW: Int, seqH: Int, projectFps: Double, seconds: Double,
    hdrPossible: Boolean, hdrBlocked: String?,
    anyTenBit: Boolean? = null,
    caps: se.gendut.klipp.engine.EncoderInfo = se.gendut.klipp.engine.PhoneEncoders,
    /** Every graded clip ends in OpenDRT (see [ExportOptions]). */
    hlgReady: Boolean = false,
    hlgWhyNot: String? = null,
    /** What HLG makes of the grades (see hlgSdrNote): some or all clips go in as SDR. */
    hlgSdrNote: String? = null,
    /** The project is Mono (see [ExportOptions]). */
    projectMono: Boolean = false,
    /** HDR is blocked by a freeze frame or a picture (see [ExportOptions]). */
    hdrStills: Boolean = false,
    /** HDR is blocked by these SDR video clips (see [ExportOptions]). */
    hdrSdrVideo: List<String> = emptyList(),
    /** Keeping HDR keeps PQ (see [ExportOptions]). */
    hdrPq: Boolean = false,
    /** The clips' HDR facts are still being worked out: said, and Export can't be pressed yet. */
    hdrChecking: Boolean = false,
    /** Clips whose HDR can't be told (their files couldn't be read): said, and Export can't be pressed. */
    hdrUnknown: List<String> = emptyList(),
    hlgAffected: List<HlgAffected> = emptyList(),
    wideInputs: HlgInputs? = null,
    filmInputs: HlgInputs? = null, bothInputs: HlgInputs? = null,
    canMatchShots: Boolean = hdrSdrVideo.isNotEmpty(),
    hasVideo: Boolean = true,
    hasSound: Boolean = true,
    projectRate: Int = 48000,
    onDismiss: () -> Unit,
    /** Simple mode's *Save and share*: the same export, then the phone's share sheet for the file (null: not offered). */
    onShare: ((ExportSettings, String) -> Unit)? = null,
    onExport: (ExportSettings, String) -> Unit,
) {
    val simple = LocalSimple.current
    var s by remember { mutableStateOf(if (hasVideo) initial else initial.copy(soundOnly = true)) }
    val sound = SoundOutput(s, projectRate, projectMono)
    val supported = remember(sound, s.soundOnly) { !s.soundOnly || sound.supported() }
    var name by remember { mutableStateOf(defaultName) }
    val plan = se.gendut.klipp.engine.ExportPlan.resolve(s, seqW, seqH, projectFps, hdrPossible, anyTenBit, hdrBlocked != null && !hdrStills && hdrSdrVideo.isEmpty(), caps, hlgReady, stills = hdrStills, sdrVideo = hdrSdrVideo, hdrPq = hdrPq, hasSound = hasSound, soundSupported = supported,
        wavTooLarge = s.soundOnly && sound.wavTooLarge(seconds, projectRate))
    val wide = when {
        !plan.hlg -> null
        s.wideGrade && s.wideFilm && bothInputs != null -> bothInputs
        s.wideFilm && filmInputs != null -> filmInputs
        s.wideGrade -> wideInputs
        else -> null
    }
    val affected = wide?.affected ?: hlgAffected
    val currentNote = if (wide == null) hlgSdrNote else wide.note()
    val ow = plan.width
    val oh = plan.height
    // (the export would stop on clips it can't tell HDR or SDR; until the facts are in, nothing is started on half of them)
    val canGo = plan.ok && (s.soundOnly || (!hdrChecking && hdrUnknown.isEmpty()))
    // A second tap can reach a button after a setting changed but before validation ran
    // again. Only launch what this button's plan actually checked.
    val shown = s
    // the estimate and the summary are for what is actually made (the codec may have been swapped)
    val mb = if (s.soundOnly) sound.mb(seconds) else plan.effective.estimateMb(seqW, seqH, projectFps, seconds)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (simple && !s.soundOnly) R.string.simple_save_video else R.string.exportui_title)) },
        text = { androidx.compose.foundation.layout.Column {
            // a low window (a phone on its side): everything scrolls together – the options' own 420 dp scroll area got
            // squeezed to a line between the title, the summary and the buttons, so nothing could be chosen
            val low = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp < 560
            Column(Modifier.testTag("exportDialog").then(if (low) Modifier.verticalScroll(rememberScrollState()) else Modifier)) {
                // the same height on every tab, so the dialog stays where it is when the tab changes; the summary is always in view
                Column(if (low) Modifier else Modifier.weight(1f, fill = false).then(if (simple) Modifier.heightIn(max = 420.dp) else Modifier.height(420.dp)).verticalScroll(rememberScrollState())) {
                    // (simple mode: the file gets the date as its name)
                    Chips {
                        Choice(stringResource(R.string.exportui_tab_video), !s.soundOnly, hasVideo, "exp:video") { s = s.copy(soundOnly = false) }
                        Choice(stringResource(R.string.sound_only), s.soundOnly, true, "exp:soundOnly") { s = s.copy(soundOnly = true) }
                    }
                    if (!simple || s.soundOnly) TextInput(stringResource(R.string.exportui_file_name), name) { name = it.replace(Regex("[\\\\/:*?\"<>|]"), "_").take(80) }
                    ExportPlaceRow(s.soundOnly)
                    // the file's date (galleries sort by it): the first clip's recording date, so the export sits beside
                    // that footage, or the export's own, so it comes first (simple mode: as it is)
                    if (!simple && !s.soundOnly) LabeledChoice(stringResource(R.string.exportui_file_date)) { wide ->
                        ConnectedToggleGroup(listOf(stringResource(R.string.exportui_date_first_clip), stringResource(R.string.exportui_date_export)),
                            if (s.exportDate) 1 else 0, { s = s.copy(exportDate = it == 1) },
                            wide, height = 40.dp, tag = { if (it == 0) "exp:dateFirst" else "exp:dateNow" })
                    }
                    // the sources: copied and verified first (a file changed while the export runs can't reach it), or
                    // read in place (no room for copies – said what that can't see)
                    // (simple mode: only once there was no room for the copies, or when it is already chosen)
                    if (!simple || !s.copySources || se.gendut.klipp.engine.ExportSources.noRoom) LabeledChoice(stringResource(R.string.exportui_sources)) { wide ->
                        ConnectedToggleGroup(listOf(stringResource(R.string.exportui_sources_copy), stringResource(R.string.exportui_sources_direct)),
                            if (s.copySources) 0 else 1, { s = s.copy(copySources = it == 0) },
                            wide, height = 40.dp, tag = { if (it == 0) "exp:srcCopy" else "exp:srcDirect" })
                    }
                    if (!s.copySources) Text(stringResource(R.string.exportui_sources_direct_note), color = K.OnSurfaceVar, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("exp:srcDirectNote"))
                    if (s.soundOnly) SoundOptions(s, projectMono, projectRate, current = { s }) { s = it }
                    else ExportOptions(s, seqW, seqH, projectFps, hdrPossible, hdrBlocked, anyTenBit, caps, seconds, hlgReady, hlgWhyNot, currentNote, projectMono, hdrStills, hdrSdrVideo, hdrPq, canGradeWide = wideInputs != null, canFilmWide = filmInputs != null, canMatchShots = canMatchShots, current = { s }) { s = it }
                }
                if (plan.hlg && !hdrChecking && hdrUnknown.isEmpty() && affected.isNotEmpty())
                    HlgAffectedList(affected)
                if (s.soundOnly) {
                    plan.errors.firstOrNull()?.let { Text(exportIssueText(it, plan), color = K.Error, fontSize = 13.sp,
                        modifier = Modifier.padding(horizontal = 16.dp).testTag("exp:soundError")) }
                } else if (hdrChecking) Text(stringResource(R.string.exportui_hdr_checking), color = K.OnSurfaceVar, fontSize = 12.sp,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).testTag("exp:hdrChecking"))
                else if (hdrUnknown.isNotEmpty()) Text(stringResource(R.string.playback_hdr_unknown, hdrUnknown.joinToString(", ")), color = K.Error, fontSize = 12.sp,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 10.dp).testTag("exp:hdrUnknown"))
                Text(
                    if (s.soundOnly) "${sound.format.name} · ${srLabel(sound.rate)} · ${if (sound.channels == 1) stringResource(R.string.exportui_mono) else stringResource(R.string.exportui_stereo)} · ≈ ${sizeLabel(mb)}"
                    else "${ow}×$oh · ${stringResource(R.string.exportui_fps_value, fpsLabel(plan.fps))} · ${codecName(plan.effective.codec)}" +
                        (if (hdrChecking || hdrUnknown.isNotEmpty()) "" else " · " + plan.colorLabel(hdrPq)) + " · " +
                        (if (s.bitrateMbps > 0f) mbpsLabel(s.bitrateMbps.toDouble()) else stringResource(R.string.exportui_auto_lower)) + " · ≈ ${sizeLabel(mb)}",
                    color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp).testTag("exp:summary"),
                )
                // (in the scrolling column on a low window, so they can always be reached)
                // simple mode: the mockup's two big buttons – to the gallery, or saved and then shared
                if (simple) Column(Modifier.fillMaxWidth().padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    BigButton(stringResource(if (s.soundOnly) R.string.exportui_go else R.string.simple_export_gallery), { if (canGo && s == shown) onExport(shown, name.ifBlank { defaultName }) }, color = K.Primary, textColor = K.OnPrimary,
                        modifier = Modifier.fillMaxWidth().testTag("exp:go"), enabled = canGo)
                    if (onShare != null) BigButton(stringResource(R.string.simple_export_share), { if (canGo && s == shown) onShare(shown, name.ifBlank { defaultName }) },
                        modifier = Modifier.fillMaxWidth().testTag("exp:share"), enabled = canGo)
                    if (!s.soundOnly) Text(stringResource(R.string.simple_export_keep_editing), color = K.OnSurfaceVar, fontSize = 12.sp,
                        modifier = Modifier.align(Alignment.CenterHorizontally))
                }
            }
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        // a plan that can't be made can't be started (the reason is shown above the options)
        confirmButton = {
            // (simple mode: the save buttons are in the dialog; Cancel alone here)
            if (simple) FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.exportui_cancel)) }
            else AccentButton(onClick = { if (canGo && s == shown) onExport(shown, name.ifBlank { defaultName }) }, enabled = canGo, modifier = Modifier.testTag("exp:go")) {
                Text(stringResource(R.string.exportui_go))
            }
        },
        dismissButton = if (simple) null else ({ FlatTextButton(onClick = onDismiss) { Text(stringResource(R.string.exportui_cancel)) } }),
        containerColor = K.SurfaceHigh,
    )
}

/** Use the resolved plan, including encoder and preset fallbacks. HDR keep uses implicit Main10. */
internal fun se.gendut.klipp.engine.ExportPlan.colorLabel(pq: Boolean): String = when {
    hlg || (hdr && !pq) -> "HDR HLG · 10-bit"
    hdr -> "HDR10 (PQ) · 10-bit"
    tenBit -> "SDR Rec.709 · 10-bit"
    else -> "SDR Rec.709 · 8-bit"
}

@Composable
private fun WideGradeChoices(s: ExportSettings, grade: Boolean, film: Boolean, sdrVideo: Boolean, current: () -> ExportSettings, onChange: (ExportSettings) -> Unit) {
    if (sdrVideo) WideChoice("exp:matchShots", s.matchShots, R.string.hlg_match, R.string.hlg_match_hint) {
        val latest = current()
        onChange(latest.copy(matchShots = !latest.matchShots))
    }
    if (grade) WideChoice("exp:wideGrade", s.wideGrade, R.string.hlg_wide_grade, R.string.hlg_wide_hint) {
        val latest = current()
        onChange(latest.copy(wideGrade = !latest.wideGrade))
    }
    if (film) WideChoice("exp:wideFilm", s.wideFilm, R.string.hlg_wide_film, R.string.hlg_wide_film_hint) {
        val latest = current()
        onChange(latest.copy(wideFilm = !latest.wideFilm))
    }
}

@Composable
private fun WideChoice(tag: String, checked: Boolean, title: Int, hint: Int, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag)
        .toggleable(value = checked, role = androidx.compose.ui.semantics.Role.Switch, onValueChange = change)
        .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(stringResource(title), color = K.OnSurface, fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        androidx.compose.material3.Switch(checked = checked, onCheckedChange = null)
    }
    Note(stringResource(hint))
}

@Composable
private fun HlgAffectedList(clips: List<HlgAffected>) {
    var open by remember(clips) { mutableStateOf(false) }
    FlatTextButton(onClick = { open = true }, modifier = Modifier.testTag("exp:affected")) {
        Text(stringResource(R.string.hlg_affected, clips.size), fontSize = 13.sp)
    }
    if (!open) return
    AlertDialog(
        onDismissRequest = { open = false },
        title = { Text(stringResource(R.string.hlg_affected_title)) },
        text = {
            androidx.compose.foundation.lazy.LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(clips.size) { i ->
                    val clip = clips[i]
                    val ms = Math.round(clip.start * 1000).coerceAtLeast(0)
                    val time = "%02d:%02d:%02d.%03d".format(java.util.Locale.ROOT,
                        ms / 3600000, ms / 60000 % 60, ms / 1000 % 60, ms % 1000)
                    Column(Modifier.fillMaxWidth().testTag("exp:affected:${clip.id}")) {
                        Text("$time · ${clip.name}", color = K.OnSurface, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        val reason = when (clip.reason) {
                            HlgLimit.BEFORE_DRT -> R.string.hlg_reason_render
                            HlgLimit.DEPTH -> R.string.hlg_reason_depth
                            HlgLimit.FILM -> R.string.hlg_reason_film
                            HlgLimit.LUT -> R.string.hlg_reason_lut
                            HlgLimit.HSL -> R.string.hlg_reason_hsl
                            HlgLimit.DRT -> R.string.hlg_reason_drt
                        }
                        Text(stringResource(reason), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 18.sp)
                    }
                }
            }
        },
        confirmButton = {
            FlatTextButton(onClick = { open = false }, modifier = Modifier.testTag("exp:affectedClose")) {
                Text(stringResource(R.string.simple_badge_close))
            }
        },
        containerColor = K.SurfaceHigh,
    )
}

/** The codec's short name ("H.264", "HEVC", "AV1"). */
fun codecName(mime: String): String = EncoderCaps.codecs.firstOrNull { it.mime == mime }?.label?.substringBefore(" ·") ?: when (mime) {
    MimeTypes.VIDEO_H265 -> "HEVC"
    MimeTypes.VIDEO_AV1 -> "AV1"
    MimeTypes.VIDEO_DOLBY_VISION -> "Dolby Vision 8.4"
    else -> "H.264"
}

/** What an issue of an export plan means, in words (also the export's error message). */
fun exportIssueText(i: se.gendut.klipp.engine.ExportPlan.Issue, plan: se.gendut.klipp.engine.ExportPlan): String {
    val w = plan.width
    val h = plan.height
    val c = i.codec?.let(::codecName).orEmpty()
    return when (i.kind) {
        se.gendut.klipp.engine.ExportPlan.Kind.WAV_TOO_LARGE -> Str.t(R.string.sound_large)
        se.gendut.klipp.engine.ExportPlan.Kind.NO_SOUND -> Str.t(R.string.sound_empty)
        se.gendut.klipp.engine.ExportPlan.Kind.SOUND_UNAVAILABLE -> Str.t(R.string.sound_unsupported)
        se.gendut.klipp.engine.ExportPlan.Kind.SIZE_NONE -> Str.t(R.string.exportplan_size_none, w, h)
        se.gendut.klipp.engine.ExportPlan.Kind.SIZE_OTHER_CODEC -> Str.t(R.string.exportplan_size_other, c, w, h, i.other?.let(::codecName).orEmpty())
        se.gendut.klipp.engine.ExportPlan.Kind.SIZE_UNKNOWN -> Str.t(R.string.exportplan_size_unknown, c, w, h)
        se.gendut.klipp.engine.ExportPlan.Kind.UPSCALED -> Str.t(R.string.exportui_note_upscaled)
        se.gendut.klipp.engine.ExportPlan.Kind.RATE_UNLISTED -> Str.t(R.string.exportplan_rate_unlisted, c, fpsLabel(plan.fps))
        se.gendut.klipp.engine.ExportPlan.Kind.TEN_BIT_NONE -> Str.t(R.string.exportplan_ten_none)
        se.gendut.klipp.engine.ExportPlan.Kind.HDR_TO_SDR -> Str.t(R.string.exportplan_hdr_sdr)
        se.gendut.klipp.engine.ExportPlan.Kind.HDR_GRADED -> Str.t(R.string.app_hdr_blocked)
        se.gendut.klipp.engine.ExportPlan.Kind.HDR_STILLS -> Str.t(R.string.app_hdr_blocked_stills)
        se.gendut.klipp.engine.ExportPlan.Kind.HDR_SDR_VIDEO -> Str.t(R.string.app_hdr_blocked_sdr_video, i.names.orEmpty())
        se.gendut.klipp.engine.ExportPlan.Kind.HLG_NOT_READY -> Str.t(R.string.exportplan_hlg_not_ready)
        se.gendut.klipp.engine.ExportPlan.Kind.DV_NONE -> Str.t(R.string.exportplan_dv_none)
        se.gendut.klipp.engine.ExportPlan.Kind.DV_PQ -> Str.t(R.string.exportplan_dv_pq)
    }
}

/** The plan's errors (red, with a way out when there is one) and what to know (muted), above the options. */
@Composable
private fun ExportIssues(plan: se.gendut.klipp.engine.ExportPlan, onFix: (ExportSettings) -> Unit) {
    if (plan.errors.isEmpty() && plan.warnings.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).testTag("exp:issues"), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (i in plan.errors + plan.warnings) {
            val error = i in plan.errors
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(exportIssueText(i, plan), color = if (error) K.Error else K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp).testTag("exp:issue:${i.kind.name}"))
                i.fix?.let { f ->
                    FlatTextButton(onClick = { onFix(f) }, modifier = Modifier.testTag("exp:fix")) {
                        Text(stringResource(R.string.exportplan_fix, codecName(f.codec)), fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

/** 44100 → "44.1 kHz" ("44,1 kHz" in Swedish), 48000 → "48 kHz". */
fun srLabel(r: Int): String = (if (r % 1000 == 0) "${r / 1000}" else "%.1f".format(r / 1000.0)) + " kHz"

fun mbpsLabel(m: Double): String = Str.t(R.string.exportui_mbps_value, if (m < 10) "%.1f".format(m) else "%.0f".format(m))

private fun sizeLabel(mb: Double): String = if (mb >= 1000) "%.1f GB".format(mb / 1000) else "%.0f MB".format(mb.coerceAtLeast(1.0))

@Composable
private fun Chips(content: @Composable () -> Unit) {
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() }
}

@Composable
private fun Note(text: String) {
    Text(text, color = K.OnSurfaceVar, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
}

/** One choice (the chosen one has the accent's container; disabled = grayed out, can't be tapped). */
@Composable
private fun Choice(label: String, on: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Text(
        label,
        color = when { on -> K.OnPrimary; !enabled -> K.Outline; else -> K.OnSurface },
        fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
        modifier = Modifier.clip(RoundedCornerShape(if (on) 20.dp else 10.dp))
            .background(if (on) K.Primary else K.SurfaceHighest)
            .clickable(enabled = enabled) { haptics.tick(); onClick() }
            .padding(horizontal = 14.dp, vertical = 10.dp)
            .semantics { selected = on }
            .testTag(tag),
    )
}

/**
 * Simple mode's two qualities (the mockup's Save sheet), each an export preset at a size: *Good* – the compatible
 * preset at Full HD, a file of a size to share; *Best* – the quality preset at 4K (or the project's own size when it is
 * smaller: nothing is blown up).
 */
enum class SimpleQuality(val label: Int, val hint: Int) {
    GOOD(R.string.simple_export_good, R.string.simple_export_good_hint),
    BEST(R.string.simple_export_best, R.string.simple_export_best_hint);

    fun apply(s: ExportSettings, seqW: Int, seqH: Int, fps: Double, caps: se.gendut.klipp.engine.EncoderInfo): ExportSettings = when (this) {
        // (the size first: a preset's bitrate is for the size it is made at)
        // (a project smaller than Full HD: its own size – nothing is blown up)
        GOOD -> se.gendut.klipp.engine.ExportPreset.COMPATIBLE.apply(s.copy(height = if (minOf(seqW, seqH) > 1080) 1080 else 0), seqW, seqH, fps, caps)
        BEST -> se.gendut.klipp.engine.ExportPreset.QUALITY.apply(s.copy(height = if (minOf(seqW, seqH) >= 2160) 2160 else 0), seqW, seqH, fps, caps)
    }

    companion object {
        /** The quality [s] is (null: neither – a preset or size set in advanced mode). */
        fun of(s: ExportSettings, preset: se.gendut.klipp.engine.ExportPreset): SimpleQuality? = when {
            preset == se.gendut.klipp.engine.ExportPreset.COMPATIBLE && (s.height == 1080 || s.height == 0) -> GOOD
            preset == se.gendut.klipp.engine.ExportPreset.QUALITY && (s.height == 2160 || s.height == 0) -> BEST
            else -> null
        }

        /**
         * [s] with simple mode's HLG switch turned off. HLG took the codec to HEVC: where all else is Good's, its codec
         * comes back too – Good, HLG on and off again left an HEVC file and no quality chosen.
         */
        fun withoutHlg(s: ExportSettings, seqW: Int, seqH: Int, fps: Double, caps: se.gendut.klipp.engine.EncoderInfo): ExportSettings {
            val off = s.copy(hdr = false, hlg = false)
            val good = GOOD.apply(off, seqW, seqH, fps, caps)
            return if (off.copy(codec = good.codec) == good) good else off
        }
    }
}

/** A quality as a card with a radio: its name, what it makes, and Recommended on Good. */
@Composable
private fun QualityCard(label: String, hint: String, on: Boolean, recommended: Boolean, enabled: Boolean, tag: String, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp).clip(RoundedCornerShape(16.dp)).background(K.SurfaceHighest)
            .border(2.dp, if (on) K.Primary else androidx.compose.ui.graphics.Color.Transparent, RoundedCornerShape(16.dp))
            .selectable(on, enabled = enabled, role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .padding(14.dp).testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        androidx.compose.material3.RadioButton(on, null, enabled = enabled,
            colors = androidx.compose.material3.RadioButtonDefaults.colors(selectedColor = K.Primary))
        Column(Modifier.weight(1f).padding(start = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                if (recommended) Text(stringResource(R.string.simple_export_recommended), color = K.OnPrimary, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(start = 8.dp).clip(RoundedCornerShape(6.dp)).background(K.Primary).padding(horizontal = 6.dp, vertical = 2.dp))
            }
            Text(hint, color = K.OnSurfaceVar, fontSize = 12.sp)
        }
    }
}

/** Where the file is saved: Movies/Klipp or a folder chosen with the phone's folder picker (kept for every project). */
@Composable
private fun ExportPlaceRow(sound: Boolean) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val tree = se.gendut.klipp.engine.ExportPlace.load(ctx)
    val failed = stringResource(R.string.exportui_place_failed)
    val toaster = LocalToaster.current
    val pick = androidx.activity.compose.rememberLauncherForActivityResult(androidx.activity.result.contract.ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) runCatching { se.gendut.klipp.engine.ExportPlace.choose(ctx, uri) }.onFailure { toaster?.show(failed) }
    }
    val label = androidx.compose.runtime.key(tree) {
        androidx.compose.runtime.produceState(se.gendut.klipp.engine.ExportPlace.label(ctx, tree), tree) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                se.gendut.klipp.engine.ExportPlace.resolveLabel(ctx.applicationContext, tree)
            }
        }.value
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("exp:place")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.exportui_place), color = K.OnSurfaceVar, fontSize = 12.sp)
                Text(if (sound && tree == null) stringResource(R.string.sound_place) else label, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.testTag("exp:placeName"))
            }
            // (a phone without a folder picker: said – the button did nothing)
            FlatTextButton(onClick = { pick.openPicker(tree, toaster) }, modifier = Modifier.testTag("exp:placeChange")) { Text(stringResource(R.string.exportui_place_change)) }
        }
        if (tree != null) FlatTextButton(onClick = { se.gendut.klipp.engine.ExportPlace.choose(ctx, null) }, modifier = Modifier.testTag("exp:placeReset")) {
            Text(stringResource(if (sound) R.string.sound_reset else R.string.exportui_place_reset), fontSize = 13.sp)
        }
    }
}

/** [label] and its choices on one row – or, where they wouldn't be read whole (a narrow window, large text), one over the other. */
@Composable
private fun LabeledChoice(label: String, choices: @Composable (Modifier) -> Unit) {
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        val text = @Composable { Text(label, color = K.OnSurfaceVar, fontSize = 13.sp) }
        if (maxWidth / androidx.compose.ui.platform.LocalDensity.current.fontScale < 260.dp)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) { text(); choices(Modifier.fillMaxWidth()) }
        else Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) { text(); choices(Modifier.weight(1f)) }
    }
}

@Composable
private fun SoundOptions(s: ExportSettings, projectMono: Boolean, projectRate: Int, current: () -> ExportSettings, change: (ExportSettings) -> Unit) {
    SectionLabel(stringResource(R.string.sound_format))
    Chips {
        for (f in SoundFormat.entries) {
            val enabled = f != SoundFormat.MP3 || Lame.available
            Choice(if (f == SoundFormat.AAC) "AAC · .m4a" else f.name, enabled && s.soundFormat == f, enabled, "exp:${f.ext}") {
                change(current().copy(soundFormat = f))
            }
        }
    }
    if (!Lame.available) Note(stringResource(R.string.sound_no_lame))
    when (s.soundFormat) {
        SoundFormat.WAV -> Note(stringResource(R.string.sound_pcm))
        SoundFormat.MP3 -> DropField(stringResource(R.string.exportui_audio_quality), SoundFormat.mp3Rates.map { k ->
            Opt(k, "$k kbps · CBR", key = "mp3$k")
        }, s.mp3Kbps, "exp:mp3kbps") { change(current().copy(mp3Kbps = it)) }
        SoundFormat.AAC -> DropField(stringResource(R.string.exportui_audio_quality), AUDIO_KBPS.map { k ->
            Opt(k, stringResource(R.string.exportui_aac, k), key = "a$k")
        }, s.audioKbps, "exp:akbps") { change(current().copy(audioKbps = it)) }
    }
    val project = stringResource(R.string.exportui_project_setting)
    DropField(stringResource(R.string.exportui_sample_rate), SAMPLE_RATES.map { r ->
        Opt(r, if (r == 0) "$project · ${srLabel(projectRate)}" else srLabel(r), key = "sr$r")
    }, s.sampleRate, "exp:sr") { change(current().copy(sampleRate = it)) }
    Chips {
        Choice(stringResource(R.string.exportui_stereo), !s.mono && !projectMono, !projectMono, "exp:stereo") { change(current().copy(mono = false)) }
        Choice(stringResource(R.string.exportui_mono), s.mono || projectMono, !projectMono, "exp:mono") { change(current().copy(mono = true)) }
    }
    if (projectMono) Text(stringResource(R.string.exportui_project_mono), color = K.OnSurfaceVar, fontSize = 12.sp,
        modifier = Modifier.padding(horizontal = 16.dp).testTag("exp:projectMono"))
}
