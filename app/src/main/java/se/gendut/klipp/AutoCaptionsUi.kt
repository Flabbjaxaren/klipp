package se.gendut.klipp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.CaptionProfile
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.WordAligner
import java.io.File

/**
 * What automatic captions are made with: the language, the kind of text (where there is a choice), the quality and the
 * profile – and, folded away, every value of the profile, the exact word edges and the model's file ([files]).
 */
@Composable
internal fun AutoCaptionOptions(choice: AutoCaptionChoice, modelReady: Boolean, onChange: (AutoCaptionChoice) -> Unit, files: @Composable () -> Unit = {}) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val group = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
    Column(Modifier.fillMaxWidth()) {
        DropField(
            stringResource(R.string.transcribe_language), SpeechChoice.LANGUAGES.map { Opt(it, SpeechChoice.label(it), key = it) },
            choice.language, "asr:lang",
        ) { onChange(choice.copy(language = it)) }
        if (choice.canCondense) {
            SectionLabel(stringResource(R.string.autocaps_text))
            ConnectedToggleGroup(
                listOf(stringResource(R.string.autocaps_text_condensed), stringResource(R.string.autocaps_text_verbatim)),
                if (choice.condensed) 0 else 1, { onChange(choice.copy(wantsCondensed = it == 0)) }, group, tag = { "asr:text$it" },
            )
            OptionNote(stringResource(if (choice.condensed) R.string.autocaps_text_condensed_hint else R.string.autocaps_text_verbatim_hint))
        }
        SectionLabel(stringResource(R.string.autocaps_quality))
        ConnectedToggleGroup(
            listOf(stringResource(R.string.transcribe_tier_fast), stringResource(R.string.transcribe_tier_balanced), stringResource(R.string.transcribe_tier_best)).take(choice.tiers),
            choice.tier, { onChange(choice.withTier(it)) }, group, tag = { "asr:tier$it" },
        )
        OptionNote(stringResource(if (modelReady) R.string.titleui_model_ready else R.string.titleui_model_needs_download, choice.model.detail))
        if (choice.tier == 2) OptionNote(stringResource(R.string.transcribe_best_hint))
        DropField(
            stringResource(R.string.autocaps_profile),
            CaptionPreset.entries.map { p -> Opt(p, presetName(p), profileHint(choice.profileOf(p)), key = p.name) },
            choice.preset, "asr:profile",
        ) { onChange(choice.copy(preset = it)) }
        Column(Modifier.padding(horizontal = 14.dp)) {
            FoldRow(stringResource(R.string.autocaps_advanced), "", advanced, "asr:advanced") { advanced = !advanced }
        }
        AnimatedVisibility(advanced, enter = expandVertically() + fadeIn(), exit = shrinkVertically() + fadeOut()) {
            Column(Modifier.fillMaxWidth()) {
                ProfileValues(choice.profile) { onChange(choice.edited(it)) }
                if (choice.language == WordAligner.LANGUAGE) {
                    WordEdgesRow("asr", modelReady)
                    // (one switch for both: the word edges are the same model's)
                    OptionNote(stringResource(R.string.autocaps_edges_shared))
                }
                files()
            }
        }
    }
}

@Composable
private fun OptionNote(text: String) =
    Text(text, color = K.Outline, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 18.dp))

@Composable
private fun presetName(p: CaptionPreset): String = stringResource(when (p) {
    CaptionPreset.TV -> R.string.autocaps_profile_tv
    CaptionPreset.SOCIAL -> R.string.autocaps_profile_social
    CaptionPreset.VERBATIM -> R.string.autocaps_profile_verbatim
    CaptionPreset.CUSTOM -> R.string.autocaps_profile_custom
})

@Composable
private fun profileHint(p: CaptionProfile): String =
    pluralStringResource(R.plurals.autocaps_profile_hint, p.maxLines, p.maxLines, p.maxChars, p.maxCps)

/** Every value of the profile. */
@Composable
private fun ProfileValues(p: CaptionProfile, onEdit: (CaptionProfile) -> Unit) {
    val tv = CaptionProfile.TV
    // (shown as it is kept: in whole steps)
    @Composable fun whole(label: Int, value: Int, r: IntRange, def: Int, tag: String, set: (Int) -> CaptionProfile) =
        PropSlider(stringResource(label), value.toFloat(), r.first.toFloat(), r.last.toFloat(), def.toFloat(), { "%.0f".format(it) }, tag, lane = false) { onEdit(set(Math.round(it))) }
    @Composable fun real(label: Int, value: Double, r: ClosedFloatingPointRange<Double>, def: Double, step: Double, format: String, tag: String, set: (Double) -> CaptionProfile) =
        PropSlider(stringResource(label), value.toFloat(), r.start.toFloat(), r.endInclusive.toFloat(), def.toFloat(),
            { format.format(stepped(it.toDouble(), step)) }, tag, lane = false) { onEdit(set(stepped(it.toDouble(), step))) }

    whole(R.string.autocaps_max_chars, p.maxChars, CaptionLimits.CHARS, tv.maxChars, "asrChars") { p.copy(maxChars = it) }
    whole(R.string.autocaps_max_lines, p.maxLines, CaptionLimits.LINES, tv.maxLines, "asrLines") { p.copy(maxLines = it) }
    SwitchLine(stringResource(R.string.autocaps_balance), stringResource(R.string.autocaps_balance_hint), p.balance, "asr:balance") { onEdit(p.copy(balance = it)) }
    real(R.string.autocaps_target_cps, p.targetCps, CaptionLimits.TARGET_CPS, tv.targetCps, 0.5, "%.1f", "asrTargetCps") { p.copy(targetCps = it) }
    real(R.string.autocaps_max_cps, p.maxCps, CaptionLimits.MAX_CPS, tv.maxCps, 0.5, "%.1f", "asrMaxCps") { p.copy(maxCps = it) }
    real(R.string.autocaps_min_seconds, p.minSeconds, CaptionLimits.MIN_SECONDS, tv.minSeconds, 0.1, "%.1f s", "asrMinSeconds") { p.copy(minSeconds = it) }
    real(R.string.autocaps_max_seconds, p.maxSeconds, CaptionLimits.MAX_SECONDS, tv.maxSeconds, 0.5, "%.1f s", "asrMaxSeconds") { p.copy(maxSeconds = it) }
    whole(R.string.autocaps_gap, p.gapFrames, CaptionLimits.GAP, tv.gapFrames, "asrGap") { p.copy(gapFrames = it) }
    real(R.string.autocaps_pause, p.pause, CaptionLimits.PAUSE, tv.pause, 0.05, "%.2f s", "asrPause") { p.copy(pause = it) }
    real(R.string.autocaps_long_pause, p.longPause, CaptionLimits.LONG_PAUSE, tv.longPause, 0.05, "%.2f s", "asrLongPause") { p.copy(longPause = it) }
    real(R.string.autocaps_extension, p.extension, CaptionLimits.EXTENSION, tv.extension, 0.1, "%.1f s", "asrExtension") { p.copy(extension = it) }
    SwitchLine(stringResource(R.string.autocaps_snap), stringResource(R.string.autocaps_snap_hint), p.snap, "asr:snap") { onEdit(p.copy(snap = it)) }
    if (p.snap) real(R.string.autocaps_snap_seconds, p.snapSeconds, CaptionLimits.SNAP, tv.snapSeconds, 0.02, "%.2f s", "asrSnapSeconds") { p.copy(snapSeconds = it) }
}

/** Whether a download of [m] was stopped partway (it goes on from there). */
internal fun hasPartial(ctx: android.content.Context, m: SpeechModel): Boolean =
    !SpeechModels.ready(ctx, m) && listOf(".part", ".source", ".source.part").any { File(SpeechModels.file(ctx, m).path + it).length() > 0 }

/** Removes the chosen model's file, or a stopped download, after a question. */
@Composable
internal fun CaptionModelFile(model: SpeechModel, ready: Boolean, partial: Boolean, onDeleted: () -> Unit) {
    if (!ready && !partial) return
    val ctx = LocalContext.current
    val haptics = rememberHaptics()
    var ask by remember(model) { mutableStateOf(false) }
    PillButton(stringResource(if (ready) R.string.autocaps_model_delete else R.string.autocaps_model_discard), { ask = true },
        Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("asr:delete"), icon = Ic.Delete, filled = false, enabled = !AutoCaptions.running)
    if (ask) androidx.compose.material3.AlertDialog(
        onDismissRequest = { ask = false },
        title = { Text(stringResource(R.string.autocaps_model_delete_title, model.title)) },
        // (the word-for-word models are text-based editing's too)
        text = { Text(stringResource(if (model.condensed) R.string.autocaps_model_delete_body else R.string.autocaps_model_delete_body_shared)) },
        confirmButton = {
            FlatTextButton({
                ask = false
                if (!AutoCaptions.running) { haptics.confirm(); SpeechModels.delete(ctx, model); onDeleted() }
            }, Modifier.testTag("asr:deleteConfirm")) { Text(stringResource(R.string.autocaps_model_delete_confirm)) }
        },
        dismissButton = { FlatTextButton({ ask = false }) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * The track the automatic captions go to: the one edited ([captionEditTrack]); null = a new one is made. Simple mode has
 * no track menu: a hidden track (advanced mode's) isn't filled there, the captions wouldn't be seen.
 */
internal fun autoCaptionTarget(state: EditorState, tracks: List<CaptionTrackUi>): Long? =
    captionEditTrack(state, tracks)?.takeIf { id -> !state.simple || tracks.any { it.id == id && it.enabled } }

/** What is asked about before a run takes the place of a track's captions: the track and its lines as they were asked about. */
internal data class AutoReplace(val project: Any?, val track: Long, val name: String, val count: Int, val lines: List<UiCaption>) {
    companion object {
        /** null: nothing on the track (or no track) – nothing to ask. */
        fun of(state: EditorState, tracks: List<CaptionTrackUi>, track: Long?): AutoReplace? {
            val t = tracks.firstOrNull { it.id == track } ?: return null
            if (t.count == 0) return null
            return AutoReplace(state.captionWrite.project, t.id, t.name, t.count, state.captions.filter { it.track == t.id })
        }
    }
}

/**
 * Replace was pressed for [asked]: true when the track still has just those lines. Otherwise nothing is replaced and it is
 * said; [again] gets what to ask about instead (null: the track or its lines are gone, or it is another project's).
 */
internal fun autoReplaceStands(state: EditorState, tracks: List<CaptionTrackUi>, asked: AutoReplace, again: (AutoReplace?) -> Unit): Boolean {
    val now = AutoReplace.of(state, tracks, asked.track)?.takeIf { it.project == asked.project }
    if (now == asked) return true
    state.onNotice?.invoke(Str.t(R.string.capfind_changed))
    again(now)
    return false
}

/** Asks before [asked]'s captions are replaced. [onNew]: put them on a new track instead (simple mode, without a track menu). */
@Composable
internal fun AutoReplaceDialog(asked: AutoReplace, onDismiss: () -> Unit, onNew: (() -> Unit)?, onReplace: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.titleui_replace_auto_title)) },
        text = { Column { Text(stringResource(R.string.titleui_replace_auto_body, asked.count, asked.name))
            // a message (an action refused, an error) shows in the dialog, not behind it
            MessageHost(inline = true)
        } },
        confirmButton = { FlatTextButton(onReplace, Modifier.testTag("asr:replace")) { Text(stringResource(R.string.titleui_replace)) } },
        dismissButton = {
            Row {
                if (onNew != null) FlatTextButton(onNew, Modifier.testTag("asr:newTrack")) { Text(stringResource(R.string.captiontracks_new)) }
                FlatTextButton(onDismiss) { Text(stringResource(R.string.titleui_cancel)) }
            }
        },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * How the last run came out, in one line, and steps through the captions worth a look: the playhead goes to each and
 * it is selected; the pencil opens it. Shown while the captions it is about are in the project.
 */
@Composable
internal fun CaptionReviewRow(state: EditorState, backend: PropsBackend, from: CaptionsPart, onEdit: () -> Unit) {
    if (AutoCaptions.running) return
    val report = AutoCaptions.report ?: return
    val autoName = stringResource(R.string.transcribe_track_name)
    // (the track the run filled, whatever it is called)
    val reported = AutoCaptions.reportTrack
    if (reported != null && reported != captionEditTrack(state, backend.captionTracks)) return
    val tracks = reported?.let { listOf(it) } ?: backend.captionTracks.filter { it.name == autoName }.map { it.id }
    val review = remember(report, state.captions, tracks) { captionReview(report, state.captions.filter { it.track in tracks }) } ?: return
    CaptionReviewLine(state, review, from, onEdit)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CaptionReviewLine(state: EditorState, review: CaptionReview, from: CaptionsPart = CaptionsPart.SPEECH, onEdit: () -> Unit) {
    val haptics = rememberHaptics()
    fun show(c: UiCaption) {
        state.playing = false; state.playhead = c.start
        state.clearSelection(); state.selectedCaption = c.id
        // (the list under it shows the track the caption is on)
        state.captionTrack = c.track
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).testTag("asr:review")) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(pluralStringResource(R.plurals.autocaps_review_total, review.total, review.total), color = K.OnSurfaceVar, fontSize = 12.sp)
            Text(pluralStringResource(R.plurals.autocaps_review_fine, review.fine, review.fine), color = K.OnSurfaceVar, fontSize = 12.sp)
            if (review.toReview.isNotEmpty()) Text(pluralStringResource(R.plurals.autocaps_review_check, review.toReview.size, review.toReview.size),
                color = K.PrimarySoft, fontSize = 12.sp, modifier = Modifier.testTag("asr:reviewCount"))
            Text(stringResource(R.string.autocaps_review_cps, review.averageCps), color = K.OnSurfaceVar, fontSize = 12.sp)
        }
        if (review.toReview.isEmpty()) return@Column
        val i = review.toReview.indexOfFirst { it.id == state.selectedCaption }
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoundIcon(Ic.KfPrev, stringResource(R.string.autocaps_review_prev), modifier = Modifier.testTag("asr:reviewPrev")) {
                reviewStep(review.toReview, state.selectedCaption, state.playhead, -1)?.let(::show)
            }
            Text(if (i >= 0) stringResource(R.string.captionstyle_line_of, i + 1, review.toReview.size) else stringResource(R.string.captionstyle_line_none, review.toReview.size),
                color = K.OnSurface, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp).testTag("asr:reviewAt"))
            RoundIcon(Ic.KfNext, stringResource(R.string.autocaps_review_next), modifier = Modifier.testTag("asr:reviewNext")) {
                reviewStep(review.toReview, state.selectedCaption, state.playhead, 1)?.let(::show)
            }
            if (i >= 0) RoundIcon(Ic.Pencil, stringResource(R.string.autocaps_review_edit), modifier = Modifier.testTag("asr:reviewEdit")) {
                haptics.tick()
                show(review.toReview[i])
                // (Done in Write comes back here, to the next one to check)
                openCaptionWrite(state, review.toReview[i].id, keyboard = false, from = from)
                onEdit()
            }
        }
    }
}
