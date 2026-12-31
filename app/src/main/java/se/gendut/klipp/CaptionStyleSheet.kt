package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.first
import se.gendut.klipp.engine.CaptionStyle

/*
 * The caption style in its sheet. What the style changes shows in the picture, so the sheet is only as high as the
 * style's controls: a low head (the sheet's tabs and Done on one row), the track with a stepper through its lines, the
 * style's parts as chips and one part at a time under them – and the picture fits itself into the room above.
 */

/** One part of the style: every part fits this (what is more than its main controls scrolls in it). */
internal val CAPTION_STYLE_PART = 152.dp
/** The style under the sheet's head: the track's row, the parts' row and one part. */
internal val CAPTION_STYLE_BODY = 44.dp + 44.dp + CAPTION_STYLE_PART
/** The whole sheet while the style shows: its handle, the head and the style. */
internal val CAPTION_STYLE_SHEET = DOCK_PINNED_HANDLE + 44.dp + CAPTION_STYLE_BODY

/** The lines of a caption track in order, and which of them the playhead is on or goes to. */
internal object CaptionLines {
    private const val EPS = 5e-4f

    fun of(captions: List<UiCaption>, track: Long): List<UiCaption> = captions.filter { it.track == track }.sortedBy { it.start }

    /** The line that shows at [t] (the index in [lines]), or -1 between lines. */
    fun at(lines: List<UiCaption>, t: Float): Int = lines.indexOfFirst { t >= it.start - EPS && t < it.end - EPS }

    /** The first line that starts after [t], or -1. */
    fun next(lines: List<UiCaption>, t: Float): Int = lines.indexOfFirst { it.start > t + EPS }

    /** The line before the one at [t] – between lines, the one that ended last – or -1. */
    fun prev(lines: List<UiCaption>, t: Float): Int = at(lines, t).let { i -> if (i >= 0) i - 1 else lines.indexOfLast { it.start < t - EPS } }

    /** The line "play the line" plays from [t]: the one there, else the next, else the last. */
    fun toPlay(lines: List<UiCaption>, t: Float): UiCaption? = lines.getOrNull(at(lines, t)) ?: lines.getOrNull(next(lines, t)) ?: lines.lastOrNull()
}

/**
 * How wide the captions' tabs are (px), for names [texts] wide in a row with [room] for them: as much air beside every
 * name as there is room for, [least] to [most], and none narrower than [touch]. Where even the least doesn't fit (large
 * text) they have [most], and the row scrolls.
 */
internal fun captionTabWidths(texts: List<Int>, room: Int, least: Int, most: Int, touch: Int): List<Int> {
    fun at(air: Int) = texts.map { maxOf(it + 2 * air, touch) }
    return at((most downTo least).firstOrNull { at(it).sum() <= room } ?: most)
}

/** The largest text of a tab: its line (1.3 of it) is whole in the 44 dp row. Reached at about 2.4 times the usual size. */
private val TAB_TEXT_MOST = 30.dp

/**
 * The captions' head, the same over all five parts: their names on one row (the chosen one on the accent's soft color)
 * and Done, a check. (A title and tabs with icons took a third of the low sheet, and made another panel of it. A low
 * screen has them still, over the parts that scroll as one.)
 *
 * All five are in view on a 360 dp phone, and each has one place: its name is as bold chosen as not (the colors tell),
 * and Write, which has a Done of its own ([onDone] null), leaves the check's place empty.
 */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
internal fun CaptionStyleHead(part: CaptionsPart, onPart: (CaptionsPart) -> Unit, onDone: (() -> Unit)?) {
    val haptics = rememberHaptics()
    // (as large as the user has set text, up to what a whole line of has room in the row)
    val size = with(LocalDensity.current) { if (12.5.sp.toPx() > TAB_TEXT_MOST.toPx()) TAB_TEXT_MOST.toSp() else 12.5.sp }
    Row(Modifier.fillMaxWidth().height(WRITE_TABS).padding(start = 6.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        BoxWithConstraints(Modifier.weight(1f)) {
          val room = constraints.maxWidth
          Layout(modifier = Modifier.sideScroll(), content = {
            for ((p, label, tag) in listOf(
                Triple(CaptionsPart.EXISTING, stringResource(R.string.titleui_caps_existing_short), "capsPart:existing"),
                Triple(CaptionsPart.WRITE, stringResource(R.string.titleui_caps_write), "capsPart:write"),
                Triple(CaptionsPart.SPEECH, stringResource(R.string.titleui_caps_from_speech), "capsPart:speech"),
                Triple(CaptionsPart.STYLE, stringResource(R.string.captionstyle_title), "capsPart:style"),
                Triple(CaptionsPart.FILE, stringResource(R.string.titleui_caps_file), "capsPart:file"),
            )) {
                val on = p == part
                Box(
                    Modifier.inViewWhen(on, 8.dp).height(44.dp)
                        .combinedClickable(interactionSource = remember { MutableInteractionSource() }, indication = null, role = Role.Tab,
                            onLongClick = longHelp(label, HelpTexts.of(tag))) { if (!on) haptics.tick(); onPart(p) }
                        .semantics { selected = on }.testTag(tag),
                    contentAlignment = Alignment.Center,
                ) {
                    // (34 dp high; with large text as high as its line)
                    Box(Modifier.fillMaxWidth().padding(horizontal = 1.dp).heightIn(min = 34.dp).clip(RoundedCornerShape(22.dp)).background(if (on) K.PrimaryContainer else Color.Transparent),
                        contentAlignment = Alignment.Center) {
                        Text(label, color = if (on) K.PrimarySoft else K.OnSurfaceVar, fontSize = size, lineHeight = 1.3.em, fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center, maxLines = 1, softWrap = false, modifier = Modifier.fillMaxWidth())
                    }
                }
            }
          }) { tabs, _ ->
            val high = WRITE_TABS.roundToPx()
            val wide = captionTabWidths(tabs.map { it.maxIntrinsicWidth(high) }, room, 3.dp.roundToPx(), 12.dp.roundToPx(), 44.dp.roundToPx())
            val placed = tabs.mapIndexed { i, t -> t.measure(Constraints.fixed(wide[i], high)) }
            layout(wide.sum(), high) {
                var x = 0
                for (t in placed) { t.placeRelative(x, 0); x += t.width }
            }
          }
        }
        if (onDone == null) { Spacer(Modifier.width(48.dp)); return@Row }
        val src = remember { MutableInteractionSource() }
        val done = stringResource(R.string.properties_done)
        Box(
            Modifier.size(48.dp, 44.dp).clickable(interactionSource = src, indication = null, role = Role.Button, onClick = onDone)
                .semantics { contentDescription = done }.testTag("sheet:done"),
            contentAlignment = Alignment.Center,
        ) {
            Box(Modifier.pressPop(src, 0.9f).size(36.dp).clip(CircleShape).background(K.SurfaceHighest), contentAlignment = Alignment.Center) {
                Icon(Ic.Check, null, tint = K.OnSurface, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * The track being edited, as a chip (the style's, and Write's): its menu has the tracks ("name · lines", and which are
 * hidden), a new track and Rename. With no track yet it says which one is made.
 * (Simple mode edits the visible track: no chip – see captionEditTrack.)
 */
@Composable
internal fun CaptionTrackChip(state: EditorState, backend: PropsBackend, tracks: List<CaptionTrackUi>, current: Long?, modifier: Modifier = Modifier, label: String = stringResource(R.string.captionstyle_applies_to), tall: Boolean = false, onRename: ((Long) -> Unit)? = null) {
    if (state.simple) return
    val cur = tracks.firstOrNull { it.id == current }
    val haptics = rememberHaptics()
    var open by remember { mutableStateOf(false) }
    var managing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf<CaptionTrackUi?>(null) }
    val newName = newCaptionTrackName(tracks) { Str.t(R.string.captiontracks_new_name, it) }
    val name = cur?.name ?: stringResource(R.string.captiontracks_target_new, newName)
    val hidden = cur != null && !cur.enabled
    val says = "$label: $name" + if (hidden) ", " + stringResource(R.string.captiontracks_hidden) else ""
    Box(modifier) {
        val shape = RoundedCornerShape(17.dp)
        Box(
            Modifier.height(if (tall) 48.dp else 44.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClickLabel = label, role = Role.DropdownList) { haptics.tick(); open = true }
                .semantics { contentDescription = says }.testTag("capTrackPicker"),
            contentAlignment = Alignment.Center,
        ) {
            Row(Modifier.height(34.dp).clip(shape).border(1.dp, if (open) K.Primary else K.Outline, shape).padding(start = 12.dp, end = 10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                if (hidden) Icon(Ic.EyeOff, null, tint = K.OnSurfaceVar, modifier = Modifier.size(14.dp))
                Text(name, color = K.OnSurface, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Icon(Ic.ChevronDown, null, tint = K.OnSurface, modifier = Modifier.size(14.dp))
            }
        }
        DropdownMenu(open, { open = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 240.dp).testTag("capTrackMenu")) {
            Text(label, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            for (t in tracks) {
                val sel = t.id == current
                Text(captionTrackLabel(t), color = if (sel) K.PrimarySoft else K.OnSurface, fontSize = 14.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                    modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false; selectCaptionTrack(state, t.id) }
                        .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrack:${t.id}"))
            }
            Text("+ " + stringResource(R.string.captiontracks_new), color = K.PrimarySoft, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false; makeCaptionTrack(state, backend, newName) }
                    .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrackNew"))
            if (cur != null) Text(stringResource(R.string.captiontracks_rename), color = K.OnSurface, fontSize = 14.sp,
                modifier = Modifier.fillMaxWidth().clickable { haptics.tick(); open = false
                    if (onRename != null) onRename(cur.id) else renaming = cur }
                    .padding(horizontal = 16.dp, vertical = 12.dp).testTag("capTrackRename"))
            if (tracks.isNotEmpty()) CaptionTracksManageItem {
                open = false
                if (state.captionWriteShown && state.captionWrite.draft == null) {
                    if (state.captionWrite.unfinished == null) state.captionWrite.back = CaptionsPart.EXISTING
                    closeCaptionWrite(state)
                } else managing = true
            }
        }
    }
    if (managing) CaptionTracksDialog(state, backend) { managing = false }
    renaming?.let { t -> RenameTrackDialog(t.name, { renaming = null }) { backend.renameCaptionTrack(t.id, it); renaming = null } }
}

/**
 * Through the track's lines, so a line shows in the picture while its style is set (the transport lies under the sheet
 * when the picture is tall): the line before and the next one – the playhead goes to the line's start – and "play the
 * line", which plays it to its end and goes back to its start. Between them which line of how many the playhead is on.
 */
@Composable
internal fun CaptionLineStepper(state: EditorState, track: Long, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val lines = remember(state.captions, track) { CaptionLines.of(state.captions, track) }
    val at by remember(lines) { derivedStateOf { CaptionLines.at(lines, state.playhead) } }
    val prev by remember(lines) { derivedStateOf { CaptionLines.prev(lines, state.playhead) } }
    val next by remember(lines) { derivedStateOf { CaptionLines.next(lines, state.playhead) } }
    // the line being played by the button here (not by the transport): it stops at the line's end
    var playing by remember { mutableStateOf<UiCaption?>(null) }
    fun go(i: Int) {
        val c = lines.getOrNull(i) ?: return
        haptics.tick()
        playing = null
        state.playing = false
        state.playhead = c.start
    }
    LaunchedEffect(playing) {
        val c = playing ?: return@LaunchedEffect
        // until the line is out, the playing is stopped (the transport, the project's end), or the playhead is taken elsewhere
        snapshotFlow { !state.playing || state.playhead >= c.end - FRAME / 2f || state.playhead < c.start - FRAME }.first { it }
        if (state.playhead >= c.end - FRAME) { state.playing = false; state.playhead = c.start }
        playing = null
    }
    // (the style left while its line plays: it doesn't play on under the sheet)
    val playingNow = androidx.compose.runtime.rememberUpdatedState(playing)
    DisposableEffect(Unit) { onDispose { if (playingNow.value != null) state.playing = false } }
    Box(modifier.height(44.dp), contentAlignment = Alignment.Center) {
        Box(Modifier.matchParentSize().padding(vertical = 5.dp).clip(RoundedCornerShape(17.dp)).background(K.SurfaceHigh))
        Row(verticalAlignment = Alignment.CenterVertically) {
            StepButton(Ic.Back, stringResource(R.string.captionstyle_line_prev), "capLine:prev", enabled = prev >= 0) { go(prev) }
            val on = state.playing
            Box(
                Modifier.size(40.dp, 44.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = lines.isNotEmpty(), role = Role.Button) {
                    haptics.tick()
                    if (state.playing) { playing = null; state.playing = false }
                    else CaptionLines.toPlay(lines, state.playhead)?.let { c -> state.playhead = c.start; state.playing = true; playing = c }
                }.semantics { contentDescription = Str.t(if (on) R.string.captionstyle_line_stop else R.string.captionstyle_line_play); if (lines.isEmpty()) disabled() }.testTag("capLine:play"),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(34.dp).graphicsLayer { alpha = if (lines.isEmpty()) 0.4f else 1f }.clip(CircleShape).background(K.Primary), contentAlignment = Alignment.Center) {
                    Icon(if (on) Ic.Pause else Ic.Play, null, tint = K.OnPrimary, modifier = Modifier.size(16.dp))
                }
            }
            Text(
                when {
                    lines.isEmpty() -> stringResource(R.string.captiontracks_empty)
                    at >= 0 -> stringResource(R.string.captionstyle_line_of, at + 1, lines.size)
                    else -> stringResource(R.string.captionstyle_line_none, lines.size)
                },
                color = K.OnSurfaceVar, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false,
                modifier = Modifier.padding(start = 6.dp).testTag("capLine:count"),
            )
            StepButton(Ic.Back, stringResource(R.string.captionstyle_line_next), "capLine:next", enabled = next >= 0, flip = true) { go(next) }
        }
    }
}

@Composable
private fun StepButton(icon: ImageVector, desc: String, tag: String, enabled: Boolean, flip: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier.size(40.dp, 44.dp).clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics { contentDescription = desc; if (!enabled) disabled() }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (enabled) K.OnSurface else K.Outline.copy(alpha = 0.5f), modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = if (flip) 180f else 0f }) }
}

/** The plate's ready colors; any other one is behind the last swatch. */
private val PLATE_COLORS = listOf(0x000000, 0xFFFFFF, 0xFFD43B, 0xFF5A5F, 0x4DABF7)
/** How opaque the half-transparent plate is (Standard's), and from where a plate counts as solid. */
private const val PLATE_SEMI = 0xBF
private const val PLATE_SOLID_FROM = 250

/** The style values for the plate's two properties, each leaving the other as it is. */
internal object CaptionPlate {
    /** [rgb] on the plate, which shows: as transparent as it was (a plate that couldn't be seen at all: half-transparent). */
    fun color(st: CaptionStyle, rgb: Int): Map<String, Any> = values(rgb, (st.backgroundColor ushr 24).let { if (it == 0) PLATE_SEMI else it })

    /** The plate solid or half-transparent, in the color it has. */
    fun solid(st: CaptionStyle, on: Boolean): Map<String, Any> = values(st.backgroundColor, if (on) 0xFF else PLATE_SEMI)

    private fun values(rgb: Int, alpha: Int): Map<String, Any> =
        mapOf("background" to true, "backgroundColor" to CaptionStyle.hex((rgb and 0xFFFFFF) or (alpha shl 24)))
}

/**
 * The plate behind the text: none, half-transparent or solid, and its color – a ready one or any (the app's color picker
 * with its hex code). [edit] gets a change to apply on the latest style for each choice: one undo step.
 */
@Composable
internal fun CaptionPlatePart(st: CaptionStyle, edit: ((CaptionStyle) -> Map<String, Any>) -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    val rgb = st.backgroundColor and 0xFFFFFF
    val solid = (st.backgroundColor ushr 24) >= PLATE_SOLID_FROM
    Text(stringResource(R.string.captionui_background), color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1,
        overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 10.dp))
    Row(Modifier.sideScroll().padding(horizontal = 12.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        PlateChip(stringResource(R.string.captionui_bg_none), !st.background, "capPlate:none") { edit { mapOf("background" to false) } }
        PlateChip(stringResource(R.string.captionui_bg_semi), st.background && !solid, "capPlate:semi") { edit { CaptionPlate.solid(it, false) } }
        PlateChip(stringResource(R.string.captionui_bg_solid), st.background && solid, "capPlate:solid") { edit { CaptionPlate.solid(it, true) } }
    }
    Row(Modifier.fillMaxWidth().sideScroll().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        for (c in PLATE_COLORS) PlateSwatch(c, st.background && c == rgb, stringResource(R.string.caption_plate_color_value, "#" + Hsv.hex(c)), "capPlateColor:%06x".format(c)) { edit { CaptionPlate.color(it, c) } }
        // the last one: the user's own color, shown in it when the plate has one
        val own = st.background && rgb !in PLATE_COLORS
        val label = stringResource(R.string.caption_plate_color_own)
        PlateSwatch(if (own) rgb else null, own, if (own) "$label: #${Hsv.hex(rgb)}" else label, "capPlateColor:own") { picking = true }
    }
    if (picking) PlateColorDialog(rgb, { picking = false }) { value -> picking = false; edit { CaptionPlate.color(it, value) } }
}

@Composable
private fun PlateChip(label: String, on: Boolean, tag: String, onClick: () -> Unit) {
    Box(
        Modifier.height(36.dp).widthIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (on) K.Primary else K.SurfaceHigh)
            .clickable(role = Role.RadioButton, onClick = onClick).semantics { selected = on }.padding(horizontal = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 12.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1) }
}

/** A color of the plate, ringed when chosen; [rgb] null: the way to any color, with a plus. */
@Composable
private fun PlateSwatch(rgb: Int?, on: Boolean, desc: String, tag: String, onClick: () -> Unit) {
    Box(
        Modifier.size(38.dp).clip(CircleShape).then(if (on) Modifier.border(2.dp, K.Primary, CircleShape).padding(4.dp) else Modifier)
            .clip(CircleShape).background(if (rgb == null) Color.Transparent else Color(rgb or (0xFF shl 24))).border(1.dp, K.Outline.copy(alpha = 0.7f), CircleShape)
            .clickable(role = Role.RadioButton, onClick = onClick).semantics { selected = on; contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { if (rgb == null) Icon(Ic.Plus, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp)) }
}

/** Any color for the plate: set when it is confirmed, nothing changed when the dialog is left. */
@Composable
private fun PlateColorDialog(rgb: Int, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var picked by rememberSaveable { mutableStateOf(rgb) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.caption_plate_color_own)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ColorPicker(picked, "capPlateColor:picker", onLive = { picked = it }) { picked = it }
            }
        },
        confirmButton = { FlatTextButton({ onPick(picked) }, Modifier.testTag("capPlateColor:pick")) { Text(stringResource(R.string.properties_done)) } },
        dismissButton = { FlatTextButton(onDismiss, Modifier.testTag("capPlateColor:cancel")) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * What scrolls in a part of the style stays in the part: the rest of a scroll or a fling in it never moves the sheet
 * (a flick back up to the part's top pulled the sheet down, and closed it). A part with nothing to scroll leaves the
 * drag to the sheet.
 */
internal fun Modifier.scrollStaysInside(scroll: androidx.compose.foundation.ScrollState): Modifier = nestedScroll(object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
    override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource) =
        if (scroll.maxValue > 0) androidx.compose.ui.geometry.Offset(0f, available.y) else androidx.compose.ui.geometry.Offset.Zero
    override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity, available: androidx.compose.ui.unit.Velocity) =
        if (scroll.maxValue > 0) androidx.compose.ui.unit.Velocity(0f, available.y) else androidx.compose.ui.unit.Velocity.Zero
})
