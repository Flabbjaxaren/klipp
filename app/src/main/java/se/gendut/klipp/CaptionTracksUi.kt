package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The caption track the overview, its list and the style follow: the one chosen ([chosen], kept in the editor's
 * state) while it exists, else the first with lines, else the first. Choosing a track is an editing choice only – it
 * never shows, hides or exports anything.
 */
fun captionShownTrack(tracks: List<CaptionTrackUi>, chosen: Long?): Long? =
    tracks.firstOrNull { it.id == chosen }?.id ?: tracks.firstOrNull { it.count > 0 }?.id ?: tracks.firstOrNull()?.id

/**
 * The caption track the sheet edits: the chosen one ([captionShownTrack]) – in simple mode, which has no track picker,
 * the visible one (shown with lines, else shown, else as advanced mode would pick).
 */
fun captionEditTrack(state: EditorState, tracks: List<CaptionTrackUi>): Long? =
    if (!state.simple) captionShownTrack(tracks, state.captionTrack)
    else tracks.firstOrNull { it.enabled && it.count > 0 }?.id ?: tracks.firstOrNull { it.enabled }?.id ?: captionShownTrack(tracks, state.captionTrack)

/** "name · 12 lines", or "name · Empty". */
@Composable
fun captionTrackLabel(t: CaptionTrackUi): String =
    t.name + " · " + if (t.count == 0) stringResource(R.string.captiontracks_empty) else pluralStringResource(R.plurals.captiontracks_lines, t.count, t.count)

/** A name for a new track that no track has: "Captions 2", "Captions 3" … */
fun newCaptionTrackName(tracks: List<CaptionTrackUi>, pattern: (Int) -> String): String =
    (tracks.size + 1..tracks.size + 100).map(pattern).first { n -> tracks.none { it.name == n } }

/**
 * The track picker: "Edit caption track → name · lines" as a menu of the tracks and "New track", and Rename beside it.
 * [label] heads it (the write part says where new lines go instead).
 */
@Composable
fun CaptionTrackPicker(state: EditorState, backend: PropsBackend, tracks: List<CaptionTrackUi>, current: Long?, label: String = stringResource(R.string.captiontracks_edit)) {
    // (simple mode edits the visible track: no picker – see captionEditTrack)
    if (state.simple) return
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CaptionTrackUi?>(null) }
    val cur = tracks.firstOrNull { it.id == current }
    val newName = newCaptionTrackName(tracks) { Str.t(R.string.captiontracks_new_name, it) }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp, bottom = 4.dp))
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                val shape = RoundedCornerShape(12.dp)
                Row(
                    Modifier.fillMaxWidth().clip(shape).background(K.SurfaceHighest).border(1.dp, if (open) K.Primary else K.OutlineVar, shape)
                        .clickable(onClickLabel = label) { haptics.tick(); open = true }.padding(horizontal = 14.dp, vertical = 10.dp).testTag("capTrackPicker"),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(cur?.let { captionTrackLabel(it) } ?: stringResource(R.string.captiontracks_target_new, newName), color = K.OnSurface, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(open, { open = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 240.dp).testTag("capTrackMenu")) {
                    for (t in tracks) {
                        val sel = t.id == current
                        Text(captionTrackLabel(t), color = if (sel) K.PrimarySoft else K.OnSurface, fontSize = 14.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); state.captionTrack = t.id; open = false }
                                .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrack:${t.id}"))
                    }
                    Text("+ " + stringResource(R.string.captiontracks_new), color = K.PrimarySoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false; backend.newCaptionTrack(newName) { id -> state.captionTrack = id } }
                            .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrackNew"))
                }
            }
            if (cur != null) PillButton(stringResource(R.string.captiontracks_rename), { haptics.tick(); renaming = cur }, Modifier.testTag("capTrackRename"), filled = false)
        }
    }
    renaming?.let { t -> RenameTrackDialog(t.name, { renaming = null }) { backend.renameCaptionTrack(t.id, it); renaming = null } }
}

@Composable
private fun RenameTrackDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    // (takes the keyboard at once with the name selected, so typing replaces it – as the other rename dialogs)
    var field by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(current, androidx.compose.ui.text.TextRange(0, current.length))) }
    val text = field.text
    val requester = remember { androidx.compose.ui.focus.FocusRequester() }
    androidx.compose.runtime.LaunchedEffect(Unit) { runCatching { requester.requestFocus() } }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.captiontracks_rename_title)) },
        text = {
            BasicTextField(field, { field = it }, singleLine = true, textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
                modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(K.SurfaceHighest).padding(14.dp).focusRequester(requester).testTag("capTrackName"))
        },
        confirmButton = { FlatTextButton({ if (text.isNotBlank()) onSave(text.trim()) }, Modifier.testTag("capTrackNameSave")) { Text(stringResource(R.string.captiontracks_save)) } },
        dismissButton = { FlatTextButton(onDismiss) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/** "Show this track in the picture and the export" – this track only (the others keep theirs). */
@Composable
fun CaptionTrackVisible(backend: PropsBackend, t: CaptionTrackUi) {
    Row(
        Modifier.fillMaxWidth().clickable { backend.setCaptionTrackVisible(t.id, !t.enabled) }.padding(horizontal = 16.dp, vertical = 8.dp).testTag("capTrackVisible"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.captiontracks_visible), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.captiontracks_visible_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
        }
        Switch(t.enabled, { backend.setCaptionTrackVisible(t.id, it) }, colors = SwitchDefaults.colors(checkedThumbColor = K.OnPrimary, checkedTrackColor = K.Primary))
    }
}

/**
 * The captions in the project: the track being edited (picker, rename), whether it is shown, its style (opens the
 * style view, [onStyle]) and its lines – an empty track says so and offers ways to fill it. Empty tracks can be
 * removed (one undo step), never automatically. The switch for all tracks stays apart, at the end.
 */
@Composable
internal fun CaptionsExisting(state: EditorState, backend: PropsBackend, onPart: (CaptionsPart) -> Unit, onEdit: () -> Unit, onStyle: (Long) -> Unit) {
    val haptics = rememberHaptics()
    val tracks = backend.captionTracks
    if (tracks.isEmpty()) {
        Text(stringResource(R.string.titleui_caps_none), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        FillButtons(onPart)
        return
    }
    val current = captionEditTrack(state, tracks)
    val t = tracks.firstOrNull { it.id == current } ?: return
    CaptionTrackPicker(state, backend, tracks, current)
    if (!state.simple) CaptionTrackVisible(backend, t)
    // simple mode: the other caption tracks stay as they are, said here (edited in advanced mode)
    if (state.simple && tracks.size > 1) Text(pluralStringResource(R.plurals.simple_captions_other_tracks, tracks.size - 1, tracks.size - 1),
        color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("capOtherTracks"))
    // the style: its name, opens the style view
    val st = backend.captionStyle(t.id)
    if (st != null) Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
            .clickable { haptics.tick(); onStyle(t.id) }.padding(horizontal = 14.dp, vertical = 12.dp).testTag("capStyle"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.captiontracks_style_row, captionStyleName(st)), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Icon(Ic.Back, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = 180f })
    }
    // the lines on this track (a row opens the caption editor – the same one as tapping it in the timeline)
    val lines = state.captions.filter { it.track == t.id }
    SectionLabel(stringResource(R.string.captiontracks_list, t.name))
    if (lines.isEmpty()) {
        Text(stringResource(R.string.captiontracks_empty_track), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("capTrackEmpty"))
        FillButtons(onPart)
    } else {
        Text(stringResource(R.string.titleui_captions_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
        // (in pages of [CAPTION_PAGE]: the rest behind "Show more" – they were cut off after 300 with nothing said, and a
        // long transcript's later lines couldn't be reached from here, the alpha.14 review's B08)
        var shown by remember(t.id) { androidx.compose.runtime.mutableIntStateOf(CAPTION_PAGE) }
        for (c in lines.take(shown)) key(c.id) {
            ListRow(formatTc(c.start), c.text.replace('\n', ' '), "caption:row:${c.id}") {
                haptics.tick(); state.playing = false; state.playhead = c.start
                state.clearSelection(); state.selectedCaption = c.id; state.editingCaption = true
                onEdit()
            }
        }
        if (lines.size > shown) PillButton(pluralStringResource(R.plurals.captiontracks_show_more, lines.size - shown, minOf(CAPTION_PAGE, lines.size - shown), lines.size - shown),
            { haptics.tick(); shown += CAPTION_PAGE }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("capShowMore"), filled = false)
    }
    // empty tracks: removed on request (undo brings them back)
    // (simple mode: the tracks are advanced mode's – none removed, none shown or hidden all at once from here)
    if (state.simple) return
    val empty = tracks.filter { it.count == 0 }
    val toaster = LocalToaster.current
    if (empty.isNotEmpty()) PillButton(pluralStringResource(R.plurals.captiontracks_remove_empty, empty.size, empty.size), {
        haptics.tick()
        backend.deleteCaptionTracks(empty.map { it.id })
        toaster?.show(Str.p(R.plurals.captiontracks_removed, empty.size, empty.size))
    }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("capRemoveEmpty"), icon = Ic.Delete, filled = false)
    // all tracks at once (apart from the track above)
    if (tracks.size > 1) {
        val vis = backend.captionsVisible
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
            SpringChip(stringResource(if (vis) R.string.titleui_captions_shown_all else R.string.titleui_captions_hidden_all), vis, { backend.setCaptionsVisible(!vis) }, Modifier.testTag("capAllVisible"))
        }
    }
}

@Composable
private fun FillButtons(onPart: (CaptionsPart) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(stringResource(R.string.titleui_caps_from_speech), { onPart(CaptionsPart.SPEECH) }, icon = Ic.Subs, filled = false)
        PillButton(stringResource(R.string.titleui_caps_write), { onPart(CaptionsPart.WRITE) }, icon = Ic.Text, filled = false)
    }
}

/**
 * The captions sheet's Style tab: the track it applies to (the same picker – the overview follows the same track), the
 * presets as cards, then Look, Placement and Word marking – one of them open at a time (no tabs inside the tab, no
 * long list of open controls). The picture stays in view above the sheet.
 */
@Composable
internal fun CaptionsStylePart(state: EditorState, backend: PropsBackend, onPart: (CaptionsPart) -> Unit) {
    val haptics = rememberHaptics()
    val tracks = backend.captionTracks
    if (tracks.isEmpty()) {
        Text(stringResource(R.string.titleui_caps_none), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        FillButtons(onPart)
        return
    }
    val current = captionEditTrack(state, tracks) ?: return
    CaptionTrackPicker(state, backend, tracks, current, stringResource(R.string.captionstyle_applies_to))
    val st = backend.captionStyle(current) ?: se.gendut.klipp.engine.CaptionStyle()
    CaptionStyleContent(backend, current, CaptionStyleTab.STYLES)
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    for ((tab, label, icon) in listOf(
        Triple(CaptionStyleTab.LOOK, R.string.captionstyle_tab_look, Ic.Text),
        Triple(CaptionStyleTab.PLACE, R.string.captionstyle_tab_place, Ic.Center),
        Triple(CaptionStyleTab.WORDS, R.string.captionstyle_tab_words, Ic.Subs),
    )) {
        val on = open == tab.name
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).clip(RoundedCornerShape(14.dp)).background(if (on) K.SurfaceHighest else K.SurfaceHigh)
                .clickable { haptics.tick(); open = if (on) null else tab.name }.padding(horizontal = 14.dp, vertical = 12.dp).testTag("capSection:${tab.name.lowercase()}"),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(icon, null, tint = if (on) K.PrimarySoft else K.OnSurfaceVar, modifier = Modifier.size(20.dp))
            Text(stringResource(label), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 12.dp))
            if (tab == CaptionStyleTab.WORDS && st.wordColor != null) androidx.compose.foundation.layout.Box(Modifier.padding(end = 8.dp).size(8.dp).clip(androidx.compose.foundation.shape.CircleShape).background(K.Primary))
            Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = if (on) 180f else 0f })
        }
        androidx.compose.animation.AnimatedVisibility(on) { Column { CaptionStyleContent(backend, current, tab) } }
    }
}

/** Caption rows shown at a time in a track's list (the rest behind "Show more"). */
internal const val CAPTION_PAGE = 300
