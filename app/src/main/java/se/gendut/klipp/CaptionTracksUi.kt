package se.gendut.klipp

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The caption track that is edited, wherever captions are (Write, the overview, the style, Auto, the file): the one
 * chosen ([chosen], kept in the editor's state) while it exists, else the first shown with lines, else the first shown,
 * else the first. Choosing a track is an editing choice only – it never shows, hides or exports anything.
 */
fun captionShownTrack(tracks: List<CaptionTrackUi>, chosen: Long?): Long? =
    (tracks.firstOrNull { it.id == chosen } ?: tracks.firstOrNull { it.enabled && it.count > 0 } ?: tracks.firstOrNull { it.enabled } ?: tracks.firstOrNull())?.id

/**
 * The user chose track [id] in a track menu. Write follows when it is open: a new line goes to that track with its text
 * kept (at the nearest free place there), else the track's caption at the playhead shows, or the gap. Refused while a
 * line is being saved or the open caption's text isn't saved.
 */
internal fun selectCaptionTrack(state: EditorState, id: Long) {
    val w = state.captionWrite
    if (!state.captionWriteShown) { state.captionTrack = id; return }
    if (w.saving) return
    val c = state.selectedCaption?.let { s -> state.captions.firstOrNull { it.id == s } }
    if (c != null && c.track == id) { state.captionTrack = id; return }
    if (c != null && w.unfinished == c.id) { state.onNotice?.invoke(Str.t(R.string.caption_write_finish)); return }
    state.captionTrack = id
    val draft = w.draft
    if (c == null && w.empty && draft != null) {
        if (w.track == id) return
        val slot = captionPlaceNear(state.captions, id, draft.start, w.seconds())
        // (Cancel stays on the chosen track: the caption the line was begun from is another track's)
        w.track = id; w.before = null; w.choosing = false
        w.draft = slot
        if (slot.start != draft.start) {
            state.playhead = slot.start
            state.onNotice?.invoke(Str.t(R.string.captiontracks_line_moved))
        }
        return
    }
    state.playing = false
    val here = state.captionInPicture(id, except = w.removing)
    if (here != null) showCaptionInWrite(state, here) else showGapInWrite(state)
}

/** A new caption track named [name], chosen once it is made – unless another project was opened meanwhile. */
internal fun makeCaptionTrack(state: EditorState, backend: PropsBackend, name: String, onMade: (Long) -> Unit = { selectCaptionTrack(state, it) }) {
    val project = state.captionWrite.project
    backend.newCaptionTrack(name) { id -> if (state.captionWrite.project == project) onMade(id) }
}

/**
 * The caption track the sheet edits: the chosen one ([captionShownTrack]) – in simple mode, which has no track picker,
 * the visible one (the chosen – a file just imported – when it is shown with lines, else the first shown with lines, else shown, else as advanced mode would pick).
 */
fun captionEditTrack(state: EditorState, tracks: List<CaptionTrackUi>): Long? =
    if (!state.simple) captionShownTrack(tracks, state.captionTrack)
    else tracks.firstOrNull { it.id == state.captionTrack && it.enabled && it.count > 0 }?.id ?: tracks.firstOrNull { it.enabled && it.count > 0 }?.id ?: tracks.firstOrNull { it.enabled }?.id ?: captionShownTrack(tracks, state.captionTrack)

/** "name · 12 lines", or "name · Empty" – and "Hidden" after it for a track that isn't shown. */
@Composable
fun captionTrackLabel(t: CaptionTrackUi): String =
    t.name + " · " + (if (t.count == 0) stringResource(R.string.captiontracks_empty) else pluralStringResource(R.plurals.captiontracks_lines, t.count, t.count)) +
        if (t.enabled) "" else " · " + stringResource(R.string.captiontracks_hidden)

/** A name for a new track that no track has: "Captions 2", "Captions 3" … */
fun newCaptionTrackName(tracks: List<CaptionTrackUi>, pattern: (Int) -> String): String =
    (tracks.size + 1..tracks.size + 100).map(pattern).first { n -> tracks.none { it.name == n } }

/**
 * The track picker: "Edit caption track → name · lines" as a menu of the tracks and "New track", and Rename beside it.
 * [label] heads it (the write part says where new lines go instead). [madeName]: the name of the track that is made when
 * there is none (the automatic captions have their own).
 */
@Composable
fun CaptionTrackPicker(state: EditorState, backend: PropsBackend, tracks: List<CaptionTrackUi>, current: Long?, label: String = stringResource(R.string.captiontracks_edit), madeName: String? = null) {
    // (simple mode edits the visible track: no picker – see captionEditTrack)
    if (state.simple) return
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CaptionTrackUi?>(null) }
    var managing by remember { mutableStateOf(false) }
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
                    Text(cur?.let { captionTrackLabel(it) } ?: stringResource(R.string.captiontracks_target_new, madeName ?: newName), color = K.OnSurface, fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp))
                }
                DropdownMenu(open, { open = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 240.dp).testTag("capTrackMenu")) {
                    for (t in tracks) {
                        val sel = t.id == current
                        Text(captionTrackLabel(t), color = if (sel) K.PrimarySoft else K.OnSurface, fontSize = 14.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false; selectCaptionTrack(state, t.id) }
                                .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrack:${t.id}"))
                    }
                    Text("+ " + stringResource(R.string.captiontracks_new), color = K.PrimarySoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false; makeCaptionTrack(state, backend, newName) }
                            .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrackNew"))
                    if (tracks.isNotEmpty()) CaptionTracksManageItem { open = false; managing = true }
                }
            }
            if (cur != null) PillButton(stringResource(R.string.captiontracks_rename), { haptics.tick(); renaming = cur }, Modifier.testTag("capTrackRename"), filled = false)
        }
    }
    renaming?.let { t -> RenameTrackDialog(t.name, { renaming = null }) { backend.renameCaptionTrack(t.id, it); renaming = null } }
    if (managing) CaptionTracksDialog(state, backend) { managing = false }
}

@Composable
internal fun RenameTrackDialog(current: String, onDismiss: () -> Unit, draft: CaptionRename? = null, onSave: (String) -> Unit) {
    // (takes the keyboard at once with the name selected, so typing replaces it – as the other rename dialogs)
    var field by (draft?.field ?: androidx.compose.runtime.saveable.rememberSaveable(stateSaver = androidx.compose.ui.text.input.TextFieldValue.Saver) {
        mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(current, androidx.compose.ui.text.TextRange(0, current.length)))
    })
    LaunchedEffect(draft) { if (draft != null && field.composition != null) field = field.copy(composition = null) }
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

/**
 * The question before track [asked] is deleted: its name and how many lines go with it, as they were when it was asked
 * (the backend deletes only what still matches them).
 */
@Composable
internal fun DeleteCaptionTrackDialog(asked: CaptionTrackUi, onDismiss: () -> Unit, onDelete: () -> Unit) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.captiontracks_delete_title, asked.name)) },
        text = {
            Text(if (asked.count == 0) stringResource(R.string.captiontracks_delete_empty_body)
                else pluralStringResource(R.plurals.captiontracks_delete_body, asked.count, asked.count), modifier = Modifier.testTag("capTrackDeleteBody"))
        },
        confirmButton = { FlatTextButton(onDelete, Modifier.testTag("capTrackDeleteConfirm")) { Text(stringResource(R.string.captiontracks_delete), color = K.Error) } },
        dismissButton = { FlatTextButton(onDismiss, Modifier.testTag("capTrackDeleteCancel")) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/** No track is deleted while Write is saving or holds text that isn't saved: it says why. */
internal fun captionTrackDeletable(state: EditorState): Boolean {
    val w = state.captionWrite
    if (!state.captionWriteShown || (!w.saving && w.unfinished == null && w.draft == null)) return true
    state.onNotice?.invoke(Str.t(R.string.caption_write_finish))
    return false
}

/**
 * A caption track as a row: its name and lines (a tap is [onClick]), and apart from that the eye, which shows or hides
 * it in the picture and the export, and a menu with Rename and Delete. [expanded]: its lines are under it (null: a list
 * without them, no chevron).
 */
@Composable
internal fun CaptionTrackRow(state: EditorState, backend: PropsBackend, t: CaptionTrackUi, chosen: Boolean, expanded: Boolean?, modifier: Modifier = Modifier, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    // (as it was when it was asked about)
    var deleting by remember { mutableStateOf<CaptionTrackUi?>(null) }
    val ink = if (chosen) K.PrimarySoft else K.OnSurface
    val turn by animateFloatAsState(if (expanded == true) 180f else 0f, label = "track")
    val says = expanded?.let { stringResource(if (it) R.string.captiontracks_expanded else R.string.captiontracks_collapsed) }
    Row(
        modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 3.dp).clip(RoundedCornerShape(20.dp)).background(if (chosen) K.PrimaryContainer else K.SurfaceHigh),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 60.dp).clickable { haptics.tick(); onClick() }
                .semantics { selected = chosen; if (says != null) stateDescription = says }.testTag("capTrack:${t.id}")
                .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            if (expanded != null) Icon(Ic.ChevronDown, null, tint = ink, modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = turn })
            Column(Modifier.weight(1f)) {
                Text(t.name, color = ink, fontSize = 16.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text((if (t.count == 0) stringResource(R.string.captiontracks_empty) else pluralStringResource(R.plurals.captiontracks_lines, t.count, t.count)) +
                    if (t.enabled) "" else " · " + stringResource(R.string.captiontracks_hidden),
                    color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        RoundIcon(if (t.enabled) Ic.Eye else Ic.EyeOff, stringResource(if (t.enabled) R.string.captiontracks_hide else R.string.captiontracks_show, t.name),
            tint = if (t.enabled) ink else K.OnSurfaceVar, modifier = Modifier.testTag("capTrackEye:${t.id}")) {
                // Pin the implicit edit target before changing which tracks are visible.
                state.captionTrack = captionEditTrack(state, backend.captionTracks)
                backend.setCaptionTrackVisible(t.id, !t.enabled)
            }
        Box {
            RoundIcon(Ic.MoreVert, stringResource(R.string.captiontracks_more, t.name), tint = ink, modifier = Modifier.testTag("capTrackMore:${t.id}")) { menu = true }
            DropdownMenu(menu, { menu = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 200.dp)) {
                TrackMenuItem(Ic.Pencil, stringResource(R.string.captiontracks_rename), "capTrackRename") {
                    menu = false
                    if (expanded != null) {
                        val w = state.captionWrite
                        w.rename = CaptionRename(w.project, t.id, t.name, fromList = true)
                    } else renaming = true
                }
                TrackMenuItem(Ic.Delete, stringResource(R.string.captiontracks_delete), "capTrackDelete", K.Error) {
                    menu = false
                    if (captionTrackDeletable(state)) deleting = t
                }
            }
        }
    }
    if (renaming) RenameTrackDialog(t.name, { renaming = false }) { backend.renameCaptionTrack(t.id, it); renaming = false }
    deleting?.let { asked ->
        DeleteCaptionTrackDialog(asked, { deleting = null }) {
            deleting = null
            haptics.confirm()
            if (captionTrackDeletable(state)) backend.deleteCaptionTrack(asked.id, asked.name, asked.count)
        }
    }
}

@Composable
private fun TrackMenuItem(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tag: String, tint: androidx.compose.ui.graphics.Color = K.OnSurface, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { haptics.tick(); onClick() }.testTag(tag).padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** "Manage tracks" at the end of a track menu: opens [CaptionTracksDialog] (which the menu's owner shows, outside the menu). */
@Composable
internal fun CaptionTracksManageItem(onClick: () -> Unit) = TrackMenuItem(Ic.Layers, stringResource(R.string.captiontracks_manage), "capTrackManage", onClick = onClick)

/**
 * The caption tracks to manage, over whatever is edited (Write, the style, Auto, the file): choose, show or hide, rename,
 * delete and make them. Write stays open under it and follows the chosen track.
 */
@Composable
internal fun CaptionTracksDialog(state: EditorState, backend: PropsBackend, onDismiss: () -> Unit) {
    val tracks = backend.captionTracks
    val current = if (state.captionWriteShown) captionWriteTrack(state) else captionEditTrack(state, tracks)
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.captiontracks_manage)) },
        text = {
            Column(Modifier.testTag("capTracksDialog")) {
                // a refusal shows in the dialog, not behind it
                MessageHost(inline = true)
                Column(Modifier.weight(1f, fill = false).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
                    if (tracks.isEmpty()) Text(stringResource(R.string.titleui_caps_none), color = K.OnSurfaceVar, fontSize = 13.sp)
                    for (t in tracks) key(t.id) { CaptionTrackRow(state, backend, t, chosen = t.id == current, expanded = null) { selectCaptionTrack(state, t.id) } }
                }
                NewTrackButton(state, backend, tracks, Modifier.padding(top = 8.dp))
            }
        },
        confirmButton = { FlatTextButton(onDismiss, Modifier.testTag("capTracksDone")) { Text(stringResource(R.string.properties_done)) } },
        containerColor = K.SurfaceHigh,
    )
}

@Composable
private fun NewTrackButton(state: EditorState, backend: PropsBackend, tracks: List<CaptionTrackUi>, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val name = newCaptionTrackName(tracks) { Str.t(R.string.captiontracks_new_name, it) }
    PillButton(stringResource(R.string.captiontracks_new), { haptics.tick(); makeCaptionTrack(state, backend, name) }, modifier.testTag("capTrackNew"), icon = Ic.Plus, filled = false)
}

/**
 * The captions in the project: every track as a row, the chosen one open with its style (opens the style view,
 * [onStyle]) and its lines – one track open at a time; an empty one says so and offers ways to fill it. Tracks are made
 * above them, searching goes over them. Simple mode has the visible track's lines only.
 */
@Composable
internal fun CaptionsExisting(state: EditorState, backend: PropsBackend, onPart: (CaptionsPart) -> Unit, onEdit: () -> Unit, onStyle: (Long) -> Unit) {
    val haptics = rememberHaptics()
    val tracks = backend.captionTracks
    CaptionRenameHost(state, backend, fromList = true)
    if (tracks.isEmpty()) {
        Text(stringResource(R.string.titleui_caps_none), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        FillButtons(onPart)
        if (!state.simple) NewTrackButton(state, backend, tracks, Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
        return
    }
    val current = captionEditTrack(state, tracks)
    val t = tracks.firstOrNull { it.id == current } ?: return
    val lines = state.captions.filter { it.track == t.id }
    // search and replace: in the chosen track, or in all of them when that is chosen – while something is searched for,
    // the list holds the lines that have it
    val find = state.captionWrite.find
    val several = tracks.size > 1 && !state.simple
    val searched = if (find.allTracks && several) state.captions else lines
    val matches = if (!find.open) emptyList() else
        remember(searched, find.query, find.matchCase, find.wholeWords) { CaptionSearch.matches(searched, find.query, find.matchCase, find.wholeWords) }
    val searching = find.open && find.query.isNotBlank()
    val found = matches.groupBy { it.caption }
    val foundLines = @Composable {
        TrackLines(state, t.id, searched.filter { it.id in found }, onEdit) { c, open ->
            CaptionFoundRow(c, found[c.id].orEmpty(), if (find.allTracks && several) tracks.firstOrNull { it.id == c.track }?.name else null, open)
        }
    }
    val findButton = @Composable { m: Modifier ->
        PillButton(stringResource(R.string.capfind_open), { haptics.tick(); find.open = true }, m.testTag("capFind"), icon = Ic.Search, filled = false)
    }
    if (state.simple) {
        // the other caption tracks stay as they are, said here (edited in advanced mode)
        if (tracks.size > 1) Text(pluralStringResource(R.plurals.simple_captions_other_tracks, tracks.size - 1, tracks.size - 1),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp).testTag("capOtherTracks"))
        TrackStyleRow(backend, t.id, onStyle)
        SectionLabel(stringResource(R.string.captiontracks_list, t.name))
        if (lines.isEmpty()) { EmptyTrack(onPart); return }
        LinesHint(t.enabled)
        if (find.open) CaptionFindPanel(state, backend, find, searched, matches, several) else findButton(Modifier.padding(horizontal = 14.dp, vertical = 6.dp))
        if (searching) foundLines() else TrackLines(state, t.id, lines, onEdit) { c, open -> CaptionRow(c, open) }
        return
    }
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        NewTrackButton(state, backend, tracks)
        if (!find.open && state.captions.isNotEmpty()) findButton(Modifier)
    }
    // (over the tracks: its steps go from track to track, and it stays where it is)
    if (find.open) CaptionFindPanel(state, backend, find, searched, matches, several)
    if (searching) foundLines()
    // the chosen track is open until it is tapped shut; choosing another opens that one instead
    var open by remember(t.id) { mutableStateOf(true) }
    // (the lines over a track go when it is chosen: its row is kept in view)
    var reveal by remember { mutableStateOf<Long?>(null) }
    for (track in tracks) key(track.id) {
        val chosen = track.id == t.id
        val expanded = chosen && open && !searching
        val inView = remember { BringIntoViewRequester() }
        LaunchedEffect(reveal == track.id) {
            if (reveal != track.id) return@LaunchedEffect
            withFrameNanos { }
            runCatching { inView.bringIntoView() }
            reveal = null
        }
        CaptionTrackRow(state, backend, track, chosen, expanded, Modifier.bringIntoViewRequester(inView)) {
            if (!chosen) { selectCaptionTrack(state, track.id); reveal = track.id } else if (!searching) open = !open
        }
        if (expanded) {
            TrackStyleRow(backend, track.id, onStyle)
            if (lines.isEmpty()) EmptyTrack(onPart) else {
                LinesHint(t.enabled)
                TrackLines(state, track.id, lines, onEdit) { c, edit -> CaptionRow(c, edit) }
            }
        }
    }
    // empty tracks: removed on request (undo brings them back)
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
            SpringChip(stringResource(if (vis) R.string.titleui_captions_shown_all else R.string.titleui_captions_hidden_all), vis, {
                state.captionTrack = current
                backend.setCaptionsVisible(!vis)
            }, Modifier.testTag("capAllVisible"))
        }
    }
}

/** The track's style by name: opens the style view. */
@Composable
private fun TrackStyleRow(backend: PropsBackend, track: Long, onStyle: (Long) -> Unit) {
    val haptics = rememberHaptics()
    val st = backend.captionStyle(track) ?: return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
            .clickable { haptics.tick(); onStyle(track) }.padding(horizontal = 14.dp, vertical = 12.dp).testTag("capStyle"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(stringResource(R.string.captiontracks_style_row, captionStyleName(st)), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        Icon(Ic.Back, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = 180f })
    }
}

@Composable
private fun EmptyTrack(onPart: (CaptionsPart) -> Unit) {
    Text(stringResource(R.string.captiontracks_empty_track), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("capTrackEmpty"))
    FillButtons(onPart)
}

@Composable
private fun LinesHint(visible: Boolean) =
    Text(stringResource(if (visible) R.string.titleui_captions_hint else R.string.captiontracks_hidden_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))

/**
 * Lines of track [track] (or found from it), each drawn by [row] with what opens it in Write – the same editor as tapping
 * it in the timeline. In pages of [CAPTION_PAGE], the rest behind "Show more": they were cut off after 300 with nothing
 * said (the alpha.14 review's B08). As many show as when a line was opened from here: the list comes back as it was left.
 */
@Composable
private fun TrackLines(state: EditorState, track: Long, list: List<UiCaption>, onEdit: () -> Unit, row: @Composable (UiCaption, () -> Unit) -> Unit) {
    val haptics = rememberHaptics()
    val w = state.captionWrite
    var shown by remember(track) { androidx.compose.runtime.mutableIntStateOf(if (w.listTrack == track) w.listShown else CAPTION_PAGE) }
    for (c in list.take(shown)) key(c.id) {
        row(c) {
            haptics.tick()
            // (from its start, also when the playhead stood further into it; not when an unsaved line shows instead)
            if (openCaptionWrite(state, c.id, keyboard = false, from = CaptionsPart.EXISTING)) state.playhead = c.start
            onEdit()
        }
    }
    if (list.size > shown) PillButton(pluralStringResource(R.plurals.captiontracks_show_more, list.size - shown, minOf(CAPTION_PAGE, list.size - shown), list.size - shown),
        { haptics.tick(); shown += CAPTION_PAGE; w.listTrack = track; w.listShown = shown }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("capShowMore"), filled = false)
}

/** What is searched for in the captions, and where the search stands (kept while the sheet is open and while a line opened from it is in Write). */
internal class CaptionFind {
    var open by mutableStateOf(false)
    var query by mutableStateOf("")
    var with by mutableStateOf("")
    var matchCase by mutableStateOf(false)
    var wholeWords by mutableStateOf(false)
    var allTracks by mutableStateOf(false)
    var cursor by mutableStateOf<CaptionCursor?>(null)
    /** A replacement is on its way to the engine: the next one waits for the texts it leaves. */
    var busy by mutableStateOf(false)

    /** Nothing searched for (the sheet opened anew). */
    fun reset() { open = false; query = ""; with = ""; matchCase = false; wholeWords = false; allTracks = false; cursor = null; busy = false }
}

/** A caption's text on one line with its matches marked; [current] stronger. */
private fun markedText(text: String, ms: List<CaptionMatch>, current: CaptionMatch? = null) = androidx.compose.ui.text.buildAnnotatedString {
    // (a line break shown as a space: the same length, so the matches stay in place)
    append(text.replace('\n', ' '))
    for (m in ms) if (m.end <= text.length) addStyle(
        if (m == current) androidx.compose.ui.text.SpanStyle(color = K.OnPrimary, background = K.Primary, fontWeight = FontWeight.Bold)
        else androidx.compose.ui.text.SpanStyle(color = K.PrimarySoft, fontWeight = FontWeight.Bold), m.start, m.end)
}

/** A caption in the list: when it shows, and its text under. */
@Composable
private fun CaptionRow(c: UiCaption, onClick: () -> Unit) = CaptionRowFrame(c, onClick) {
    Text(c.text.replace('\n', ' '), color = K.OnSurface, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
}

/** A line found by the search: as a row of the list, whole, with what was found marked – and its track when several are searched. */
@Composable
private fun CaptionFoundRow(c: UiCaption, ms: List<CaptionMatch>, track: String?, onClick: () -> Unit) = CaptionRowFrame(c, onClick) {
    Text(markedText(c.text, ms), color = K.OnSurface, fontSize = 15.sp)
    if (track != null) Text(track, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun CaptionRowFrame(c: UiCaption, onClick: () -> Unit, text: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).testTag("caption:row:${c.id}").padding(horizontal = 6.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(formatTc(c.start) + " – " + formatTc(c.end), color = K.PrimarySoft, fontSize = 12.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        text()
    }
}

/**
 * Search and replace in the captions: the words, how they are matched, the current match (the steps select its caption and
 * put the playhead on it) and Replace for it or for all of them – each one undo step. Only texts change.
 */
@Composable
private fun CaptionFindPanel(state: EditorState, backend: PropsBackend, find: CaptionFind, lines: List<UiCaption>, matches: List<CaptionMatch>, several: Boolean) {
    val haptics = rememberHaptics()
    val toaster = LocalToaster.current
    val i = CaptionSearch.currentIndex(lines, matches, find.cursor)
    val cur = matches.getOrNull(i)
    val line = cur?.let { m -> lines.firstOrNull { it.id == m.caption } }
    fun step(by: Int) {
        val m = matches.getOrNull((i + by).mod(matches.size.coerceAtLeast(1))) ?: return
        val c = lines.firstOrNull { it.id == m.caption } ?: return
        haptics.tick()
        find.cursor = CaptionCursor(m.caption, m.start)
        state.playing = false; state.playhead = c.start
        state.clearSelection(); state.selectedCaption = c.id
        // (all tracks searched: the one the line is on is the one edited)
        state.captionTrack = c.track
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh).padding(12.dp).testTag("capFindPanel"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.capfind_open), color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            FindKey(Ic.Close, stringResource(R.string.capfind_close), "capFind:close") { haptics.tick(); find.open = false }
        }
        FindField(find.query, stringResource(R.string.capfind_query), "capFind:query") { find.query = it; find.cursor = null }
        FindField(find.with, stringResource(R.string.capfind_with), "capFind:with") { find.with = it }
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FindChoice(stringResource(R.string.capfind_case), find.matchCase, "capFind:case") { find.matchCase = !find.matchCase }
            FindChoice(stringResource(R.string.capfind_words), find.wholeWords, "capFind:words") { find.wholeWords = !find.wholeWords }
            if (several) FindChoice(stringResource(R.string.capfind_all_tracks), find.allTracks, "capFind:allTracks") { find.allTracks = !find.allTracks }
        }
        if (find.query.isBlank()) return@Column
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (line == null) stringResource(R.string.capfind_none) else stringResource(R.string.capfind_of, i + 1, matches.size, formatTc(line.start)),
                color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.weight(1f).testTag("capFind:count"))
            FindKey(Ic.KfPrev, stringResource(R.string.capfind_prev), "capFind:prev", matches.isNotEmpty()) { step(-1) }
            FindKey(Ic.KfNext, stringResource(R.string.capfind_next), "capFind:next", matches.isNotEmpty()) { step(1) }
        }
        if (cur == null || line == null) return@Column
        Text(markedText(line.text, matches.filter { it.caption == line.id }, cur), color = K.OnSurface, fontSize = 15.sp, modifier = Modifier.testTag("capFind:line"))
        val one = CaptionSearch.plan(lines, listOf(cur), find.with)
        val all = remember(lines, matches, find.with) { CaptionSearch.plan(lines, matches, find.with) }
        val with = find.with
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            PillButton(stringResource(R.string.capfind_one), {
                find.busy = true
                backend.replaceCaptionTexts(one.edits) { ok ->
                    find.busy = false
                    // on to the next one, past what was just put in
                    if (ok) find.cursor = CaptionCursor(cur.caption, cur.start + with.length)
                }
            }, Modifier.testTag("capFind:one"), enabled = !find.busy && one.edits.isNotEmpty())
            PillButton(stringResource(R.string.capfind_all, all.count), {
                find.busy = true
                backend.replaceCaptionTexts(all.edits) { ok ->
                    find.busy = false
                    if (ok) { find.cursor = null; toaster?.show(Str.p(R.plurals.capfind_done, all.count, all.count)) }
                }
            }, Modifier.testTag("capFind:all"), enabled = !find.busy && all.edits.isNotEmpty())
        }
        if (all.blank > 0) Text(pluralStringResource(R.plurals.capfind_blank, all.blank, all.blank), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("capFind:blank"))
    }
}

@Composable
private fun FindField(value: String, label: String, tag: String, onValue: (String) -> Unit) {
    BasicTextField(
        value, onValue, singleLine = true, textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(K.SurfaceHighest).padding(14.dp)
            .semantics { contentDescription = label }.testTag(tag),
        decorationBox = { inner ->
            androidx.compose.foundation.layout.Box {
                if (value.isEmpty()) Text(label, color = K.OnSurfaceVar, fontSize = 16.sp, maxLines = 1, modifier = Modifier.clearAndSetSemantics {})
                inner()
            }
        },
    )
}

@Composable
private fun FindChoice(label: String, on: Boolean, tag: String, onClick: () -> Unit) =
    SpringChip(label, on, onClick, Modifier.semantics { selected = on }.testTag(tag))

@Composable
private fun FindKey(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, tag: String, enabled: Boolean = true, onClick: () -> Unit) {
    androidx.compose.foundation.layout.Box(
        Modifier.size(48.dp).clip(androidx.compose.foundation.shape.CircleShape)
            .clickable(enabled = enabled, role = androidx.compose.ui.semantics.Role.Button, onClick = onClick).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, tint = if (enabled) K.OnSurface else K.Outline, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun FillButtons(onPart: (CaptionsPart) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PillButton(stringResource(R.string.titleui_caps_from_speech), { onPart(CaptionsPart.SPEECH) }, icon = Ic.Subs, filled = false)
        PillButton(stringResource(R.string.titleui_caps_write), { onPart(CaptionsPart.WRITE) }, icon = Ic.Text, filled = false)
        PillButton(stringResource(R.string.titleui_caps_file_import), { onPart(CaptionsPart.FILE) }, icon = Ic.Download, filled = false)
    }
}

/**
 * The captions sheet's Style tab: the track it applies to (a chip – the overview follows the same track) with a
 * stepper through its lines, the style's parts as chips, and one part at a time under them – in a height of its own,
 * so the sheet stays low and the picture in view above it (see CaptionStyleSheet.kt).
 */
@Composable
internal fun CaptionsStylePart(state: EditorState, backend: PropsBackend, onPart: (CaptionsPart) -> Unit) {
    val tracks = backend.captionTracks
    if (tracks.isEmpty()) {
        Text(stringResource(R.string.titleui_caps_none), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        FillButtons(onPart)
        return
    }
    val current = captionEditTrack(state, tracks) ?: return
    val st = backend.captionStyle(current) ?: se.gendut.klipp.engine.CaptionStyle()
    var tab by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(CaptionStyleTab.STYLES) }
    // the placement shows: the caption under the playhead is moved in the picture too (CaptionPlaceOverlay)
    val placing = tab == CaptionStyleTab.PLACE
    androidx.compose.runtime.DisposableEffect(placing, current) {
        if (placing) state.captionPlacing = current
        onDispose { if (state.captionPlacing == current) state.captionPlacing = null }
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        androidx.compose.foundation.layout.Box(Modifier.weight(1f).padding(end = 8.dp)) { CaptionTrackChip(state, backend, tracks, current) }
        CaptionLineStepper(state, current)
    }
    CaptionStyleTabs(st, tab) { tab = it }
    // (each part keeps its own place)
    val scroll = key(tab) { androidx.compose.foundation.rememberScrollState() }
    // (a sheet raised over the ruler: its room is the part's)
    val more = ((state.pinnedSheet ?: 0f) - CAPTION_STYLE_SHEET.value).coerceAtLeast(0f).dp
    androidx.compose.runtime.CompositionLocalProvider(LocalSliderInset provides 12.dp) {
        Column(Modifier.fillMaxWidth().height(CAPTION_STYLE_PART + more).scrollStaysInside(scroll).fadingEdges(scroll, length = 12.dp).verticalScroll(scroll).padding(top = 2.dp).testTag("capStylePart")) {
            CaptionStyleContent(backend, current, tab, state.captionFitZone) { state.captionFitZone = it }
        }
    }
}

/** Caption rows shown at a time in a track's list (the rest behind "Show more"). */
internal const val CAPTION_PAGE = 300
