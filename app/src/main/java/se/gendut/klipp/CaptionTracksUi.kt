package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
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
 * the visible one (the chosen – a file just imported – when it is shown with lines, else the first shown with lines, else shown, else as advanced mode would pick).
 */
fun captionEditTrack(state: EditorState, tracks: List<CaptionTrackUi>): Long? =
    if (!state.simple) captionShownTrack(tracks, state.captionTrack)
    else tracks.firstOrNull { it.id == state.captionTrack && it.enabled && it.count > 0 }?.id ?: tracks.firstOrNull { it.enabled && it.count > 0 }?.id ?: tracks.firstOrNull { it.enabled }?.id ?: captionShownTrack(tracks, state.captionTrack)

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
internal fun RenameTrackDialog(current: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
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
        // search and replace: in this track, or in all of them when chosen – while something is searched for, the list
        // holds the lines that have it
        val find = androidx.compose.runtime.saveable.rememberSaveable(saver = CaptionFind.Saver) { CaptionFind() }
        val several = tracks.size > 1 && !state.simple
        val searched = if (find.allTracks && several) state.captions else lines
        val matches = if (!find.open) emptyList() else
            remember(searched, find.query, find.matchCase, find.wholeWords) { CaptionSearch.matches(searched, find.query, find.matchCase, find.wholeWords) }
        if (find.open) CaptionFindPanel(state, backend, find, searched, matches, several)
        else PillButton(stringResource(R.string.capfind_open), { haptics.tick(); find.open = true },
            Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("capFind"), icon = Ic.Search, filled = false)
        val searching = find.open && find.query.isNotBlank()
        val found = matches.groupBy { it.caption }
        val list = if (searching) searched.filter { it.id in found } else lines
        for (c in list.take(shown)) key(c.id) {
            val open = {
                haptics.tick(); state.playing = false; state.playhead = c.start
                state.clearSelection(); state.selectedCaption = c.id; state.editingCaption = true
                onEdit()
            }
            if (searching) CaptionFoundRow(c, found[c.id].orEmpty(), if (find.allTracks && several) tracks.firstOrNull { it.id == c.track }?.name else null, open)
            else ListRow(formatTc(c.start), c.text.replace('\n', ' '), "caption:row:${c.id}", open)
        }
        if (list.size > shown) PillButton(pluralStringResource(R.plurals.captiontracks_show_more, list.size - shown, minOf(CAPTION_PAGE, list.size - shown), list.size - shown),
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

/** What is searched for in the captions, and where the search stands (kept while the sheet is open, also when the phone is turned). */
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

    companion object {
        val Saver = androidx.compose.runtime.saveable.listSaver<CaptionFind, Any>(
            save = { listOf(it.open, it.query, it.with, it.matchCase, it.wholeWords, it.allTracks) },
            restore = { l ->
                CaptionFind().apply {
                    open = l[0] as Boolean; query = l[1] as String; with = l[2] as String
                    matchCase = l[3] as Boolean; wholeWords = l[4] as Boolean; allTracks = l[5] as Boolean
                }
            },
        )
    }
}

/** A caption's text on one line with its matches marked; [current] stronger. */
private fun markedText(text: String, ms: List<CaptionMatch>, current: CaptionMatch? = null) = androidx.compose.ui.text.buildAnnotatedString {
    // (a line break shown as a space: the same length, so the matches stay in place)
    append(text.replace('\n', ' '))
    for (m in ms) if (m.end <= text.length) addStyle(
        if (m == current) androidx.compose.ui.text.SpanStyle(color = K.OnPrimary, background = K.Primary, fontWeight = FontWeight.Bold)
        else androidx.compose.ui.text.SpanStyle(color = K.PrimarySoft, fontWeight = FontWeight.Bold), m.start, m.end)
}

/** A line found by the search: as a row of the list, whole, with what was found marked – and its track when several are searched. */
@Composable
private fun CaptionFoundRow(c: UiCaption, ms: List<CaptionMatch>, track: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp).clip(RoundedCornerShape(14.dp))
            .clickable(onClick = onClick).testTag("caption:row:${c.id}").padding(horizontal = 6.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(formatTc(c.start), color = K.OnSurfaceVar, fontSize = 12.sp, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, maxLines = 1, softWrap = false,
            modifier = Modifier.widthIn(min = 96.dp).padding(end = 10.dp))
        Column(Modifier.weight(1f)) {
            Text(markedText(c.text, ms), color = K.OnSurface, fontSize = 14.sp)
            if (track != null) Text(track, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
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
    androidx.compose.runtime.CompositionLocalProvider(LocalSliderInset provides 12.dp) {
        Column(Modifier.fillMaxWidth().height(CAPTION_STYLE_PART).scrollStaysInside(scroll).fadingEdges(scroll, length = 12.dp).verticalScroll(scroll).padding(top = 2.dp).testTag("capStylePart")) {
            CaptionStyleContent(backend, current, tab, state.captionFitZone) { state.captionFitZone = it }
        }
    }
}

/** Caption rows shown at a time in a track's list (the rest behind "Show more"). */
internal const val CAPTION_PAGE = 300
