package se.gendut.klipp

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import kotlin.math.roundToInt
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.width
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import se.gendut.klipp.engine.CaptionStyle
import se.gendut.klipp.engine.Fonts

/** Selected caption in the timeline (the dock's row): delete, edit, split at the playhead, new. Drag in the lane to move/trim. */
@Composable
internal fun CaptionDock(state: EditorState) {
    val c = state.selectedCaption?.let { id -> state.captions.firstOrNull { it.id == id } }
    // the tags ("cap:…") stay the same whatever the UI language
    DockItems(
        listOf(
            // (delete first, as in a clip's row)
            DockItem(Ic.Delete, stringResource(R.string.captionui_delete), "cap:Ta bort", tint = K.Error, strong = true) {
                val id = c?.id ?: return@DockItem
                state.selectedCaption = null; state.props?.deleteCaption(id)
            },
            DockItem(Ic.Pencil, stringResource(R.string.captionui_edit), "cap:Redigera") {
                // the picture shows what is typed: the playhead into the caption when it stands outside it
                state.captions.firstOrNull { it.id == state.selectedCaption }?.let { c ->
                    if (state.playhead < c.start || state.playhead >= c.end) { state.playing = false; state.playhead = c.start }
                }
                state.editingCaption = true
            },
            DockItem(Ic.Split, stringResource(R.string.captionui_split), "cap:Dela") {
                val cap = c ?: return@DockItem
                // (as a clip's cut: at least a frame on each side – 40 ms was a frame at 25 fps only)
                if (snapFrame(state.playhead).let { it - cap.start <= FRAME / 2 || cap.end - it <= FRAME / 2 }) { state.onNotice?.invoke(Str.t(R.string.captionui_playhead_inside)); return@DockItem }
                state.props?.splitCaption(cap.id, state.playhead)
            },
            DockItem(Ic.Link, stringResource(R.string.capmerge_short), "cap:Slå ihop", desc = stringResource(R.string.capmerge_next)) {
                val cap = c ?: return@DockItem
                val next = captionAfter(cap, state.captions)
                if (next == null) { state.onNotice?.invoke(Str.t(R.string.capmerge_none)); return@DockItem }
                state.props?.mergeCaptions(cap.id, next.id)
            },
            DockItem(Ic.Plus, stringResource(R.string.captionui_new), "cap:Ny") {
                state.props?.addCaption(state.playhead) { id -> state.selectedCaption = id; state.freshCaption = id; state.editingCaption = true }
            },
        ),
        Modifier.testTag("captionBar"),
    )
}

/** Edit the selected caption: its text and times (the track's look is in Add › Captions › Style). */
@Composable
fun CaptionInspector(state: EditorState) {
    val backend = state.props ?: return
    val haptics = rememberHaptics()
    val c = state.selectedCaption?.let { id -> state.captions.firstOrNull { it.id == id } }
    // the caption's track: named in the header and in the style's scope (the style is the track's)
    val trackName = c?.let { cc -> backend.captionTracks.firstOrNull { it.id == cc.track }?.name } ?: stringResource(R.string.captionui_track_unnamed)
    // (pulled down it closes, as Done – the whole sheet moves: see where it is shown)
    Column(Modifier.fillMaxSize().background(K.Bg).testTag("captionInspector")) {
        // the header (with Done) stays in place; what is under it scrolls
        // (the track in the header only when there are several – which one the caption is on matters then)
        SheetHeader(if (c != null && backend.captionTracks.size > 1) stringResource(R.string.captionui_caption_on_track, trackName) else stringResource(R.string.captionui_caption)) { haptics.tick(); state.editingCaption = false }
        if (c == null) {
            Text(stringResource(R.string.captionui_select_caption), color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
            return@Column
        }
        Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState())) {
            val typing = remember { CaptionTyping() }
            CaptionTextField(c, backend, fresh = state.freshCaption == c.id, onFresh = { state.freshCaption = null }, typing = typing)
            CaptionTimes(state, c, backend)
            CaptionMerge(state, c, backend, typing)
            if (!state.typingInPanel) PlacementStrip(Placement(state, PanelTask.CAPTION, captionTrack = c.track),
                Modifier.fillMaxWidth().height(80.dp))
            // (the look is the track's: it is set in Add › Captions › Style, not here)
            // (the page ends clear of undo and redo, which lie over its corner)
            Spacer(Modifier.height(LocalBarSpace.current + 36.dp))
        }
    }
}

/**
 * The caption's start and end, and buttons that set either at the playhead – the timeline's drag without the precision
 * (same engine command, one undo step each; the same limits: at least a frame, never into a neighbor). In a scope of its
 * own: it follows the playhead without recomposing the editor.
 */
@Composable
private fun CaptionTimes(state: EditorState, c: UiCaption, backend: PropsBackend) {
    val haptics = rememberHaptics()
    Text(
        stringResource(R.string.captionui_time, formatTc(c.start), formatTc(c.end)),
        color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("captionTimes"),
    )
    val start = captionEdgeTo(c, state.captions, state.playhead, inEdge = true, minLen = FRAME)
    val end = captionEdgeTo(c, state.captions, state.playhead, inEdge = false, minLen = FRAME)
    // one row: "Set at the playhead: [Start] [End]" (two buttons with the whole phrase each took a row each, and what is
    // said under them ran in under undo and redo on a phone's screen)
    val startSays = stringResource(R.string.captionui_set_start)
    val endSays = stringResource(R.string.captionui_set_end)
    androidx.compose.foundation.layout.FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(stringResource(R.string.captionui_set_at_playhead), color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.align(Alignment.CenterVertically))
        PillButton(stringResource(R.string.captionui_start_short), { haptics.confirm(); backend.trimCaption(c.id, true, start.dt) },
            Modifier.testTag("captionSetStart").semantics { contentDescription = startSays }, filled = false, enabled = start.ok)
        PillButton(stringResource(R.string.captionui_end_short), { haptics.confirm(); backend.trimCaption(c.id, false, end.dt) },
            Modifier.testTag("captionSetEnd").semantics { contentDescription = endSays }, filled = false, enabled = end.ok)
    }
    // why a button can't be used. The playhead on one of the caption's own edges – where opening a caption puts it – is
    // said as that (it read "the playhead is before the caption's start" with the playhead on the start)
    val why = when {
        start.problem == CaptionEdgeProblem.ALREADY_THERE -> listOf(stringResource(R.string.captionui_edge_at_start))
        end.problem == CaptionEdgeProblem.ALREADY_THERE -> listOf(stringResource(R.string.captionui_edge_at_end))
        else -> listOfNotNull(start.problem, end.problem).distinct().map { p ->
            stringResource(when (p) {
                CaptionEdgeProblem.AFTER_END -> R.string.captionui_edge_after_end
                CaptionEdgeProblem.BEFORE_START -> R.string.captionui_edge_before_start
                CaptionEdgeProblem.TOO_SHORT -> R.string.captionui_edge_too_short
                CaptionEdgeProblem.INTO_PREVIOUS -> R.string.captionui_edge_into_previous
                CaptionEdgeProblem.INTO_NEXT -> R.string.captionui_edge_into_next
                CaptionEdgeProblem.ALREADY_THERE -> R.string.captionui_edge_already
            })
        }
    }
    for (w in why) Text(w, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 1.dp).testTag("captionEdgeWhy"))
    // the tip about dragging when nothing else is said there (under a note it ran in beneath undo and redo)
    if (why.isEmpty()) Text(stringResource(R.string.captionui_drag_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp))
}

/** Joins the caption with the one after it on its track, with what it becomes said first; on the last one it says why it can't. */
@Composable
private fun CaptionMerge(state: EditorState, c: UiCaption, backend: PropsBackend, typing: CaptionTyping) {
    val haptics = rememberHaptics()
    val next = captionAfter(c, state.captions)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        PillButton(stringResource(R.string.capmerge_next), {
            next?.let {
                haptics.confirm()
                // (what is still being typed is saved first: saved after, it would take the place of the joined text)
                typing.flush()
                backend.mergeCaptions(c.id, it.id)
            }
        }, Modifier.testTag("captionMerge"), icon = Ic.Link, filled = false, enabled = next != null)
        Text(
            if (next == null) stringResource(R.string.capmerge_none)
            else captionMerged(c, next).let { stringResource(R.string.capmerge_becomes, next.text.replace('\n', ' '), formatTc(it.start), formatTc(it.end)) },
            color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 3, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 4.dp).testTag("captionMergeInfo"),
        )
    }
}

/** What is typed in a [CaptionTextField] and not saved yet: [flush] saves it now – before an edit that changes the text itself. */
internal class CaptionTyping { var flush: () -> Unit = {} }

/**
 * A caption's text – the one editor for it (the caption editor over the timeline and the captions list both use it).
 * Saved by itself once typing pauses for a moment and when the editor closes; the whole editing session is one undo
 * step. An empty text is not saved (a caption is deleted with Delete): it stays in the field with a word why.
 */
@Composable
internal fun CaptionTextField(c: UiCaption, backend: PropsBackend, modifier: Modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), tag: String = "captionText",
                              fresh: Boolean = false, onFresh: () -> Unit = {}, typing: CaptionTyping? = null) {
    // [fresh]: a caption just added, holding the placeholder – the field takes the keyboard with the text selected, so
    // typing replaces it (it had to be tapped, and "New caption" deleted by hand)
    var field by remember(c.id) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(c.text, if (fresh) androidx.compose.ui.text.TextRange(0, c.text.length) else androidx.compose.ui.text.TextRange(c.text.length))) }
    val text = field.text
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    if (fresh) LaunchedEffect(c.id) { runCatching { focus.requestFocus() }; onFresh() }
    val pending = remember(c.id) { mutableStateOf<String?>(null) }
    // one editing session: the saves it makes become one undo step (see PropsBackend.setCaptionText)
    val session = remember(c.id) { Any() }
    LaunchedEffect(c.id, c.text) { if (pending.value == null && field.text != c.text) field = androidx.compose.ui.text.input.TextFieldValue(c.text, androidx.compose.ui.text.TextRange(c.text.length)) }
    LaunchedEffect(pending.value) {
        val t = pending.value ?: return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        // (saved meanwhile by [typing])
        if (pending.value != t) return@LaunchedEffect
        backend.setCaptionText(c.id, t, session)
        pending.value = null
    }
    if (typing != null) DisposableEffect(typing, c.id, backend) {
        val id = c.id
        typing.flush = { pending.value?.let { backend.setCaptionText(id, it, session) }; pending.value = null }
        onDispose { typing.flush = {} }
    }
    DisposableEffect(c.id) {
        val id = c.id
        onDispose { pending.value?.let { backend.setCaptionText(id, it, session) } }
    }
    val blank = text.isBlank()
    Column(modifier.fillMaxWidth()) {
        BasicTextField(
            value = field,
            // what is saved: a text with something in it, different from what the caption has
            onValueChange = { field = it; pending.value = if (it.text == c.text || it.text.isBlank()) null else it.text },
            textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                .background(K.SurfaceHigh).padding(14.dp).focusRequester(focus).testTag(tag),
        )
        if (blank) Text(
            stringResource(R.string.captionui_blank_not_saved), color = K.OnSurfaceVar, fontSize = 12.sp,
            modifier = Modifier.padding(top = 4.dp, start = 4.dp).testTag("captionBlank"),
        )
    }
}

private val CAPTION_COLORS = listOf(0xFFFFFFFF, 0xFFFFE07A, 0xFFFFB77C, 0xFF9FE7D2, 0xFFFFD7F0, 0xFF111318)
/** The outline's ready colors: the text's, with the black an outline has from the start. */
private val OUTLINE_COLORS = CAPTION_COLORS.dropLast(1) + 0xFF000000
/** The most words shown at a time that can be chosen (besides the whole caption). */
private const val WORDS_MAX = 10
private val WORD_COLORS = listOf(0xFFFFD400, 0xFF3DF58A, 0xFF4FD8FF, 0xFFFF5FA8, 0xFFFF8A1F)

/**
 * The style's parts, one at a time under their row of chips: the presets, the text (font and size), the colors (text,
 * outline, plate), the placement, the word marking.
 */
enum class CaptionStyleTab(val key: String, @androidx.annotation.StringRes val label: Int) {
    STYLES("styles", R.string.captionstyle_tab_styles), TEXT("text", R.string.captionstyle_tab_text), COLOR("color", R.string.captionstyle_tab_color),
    PLACE("place", R.string.captionstyle_tab_place), WORDS("words", R.string.captionstyle_tab_words),
}

/** The style's parts as a row of chips (the chosen one filled; a dot on the word marking while it is on). */
@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
fun CaptionStyleTabs(st: CaptionStyle, tab: CaptionStyleTab, onTab: (CaptionStyleTab) -> Unit) {
    val haptics = rememberHaptics()
    // (all five in a 360 dp phone's width, in English too – with wider gaps "Words" ran out at the right edge)
    Row(Modifier.fillMaxWidth().height(44.dp).sideScroll().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        for (t in CaptionStyleTab.entries) {
            val on = t == tab
            val label = stringResource(t.label)
            val tag = "capTab:${t.key}"
            val marked = t == CaptionStyleTab.WORDS && st.wordColor != null
            Box(
                Modifier.inViewWhen(on, 12.dp).height(44.dp)
                    .combinedClickable(interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }, indication = null,
                        role = androidx.compose.ui.semantics.Role.Tab, onLongClick = longHelp(label, HelpTexts.of(tag))) { if (!on) haptics.tick(); onTab(t) }
                    .semantics { selected = on }.testTag(tag),
                contentAlignment = Alignment.Center,
            ) {
                Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(if (on) K.Primary else K.SurfaceHigh).padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 13.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1)
                    if (marked) Box(Modifier.padding(start = 6.dp).size(6.dp).clip(androidx.compose.foundation.shape.CircleShape).background(if (on) K.OnPrimary else K.Primary).testTag("capTab:words:on"))
                }
            }
        }
    }
}

/** The name of the preset a track's style is, or "Own". */
@Composable
fun captionStyleName(st: CaptionStyle): String = when (se.gendut.klipp.engine.CaptionPresets.of(st)) {
    se.gendut.klipp.engine.CaptionPresets.Kind.STANDARD -> stringResource(R.string.captionstyle_preset_standard)
    se.gendut.klipp.engine.CaptionPresets.Kind.SOCIAL -> stringResource(R.string.captionstyle_preset_social)
    se.gendut.klipp.engine.CaptionPresets.Kind.PLATE -> stringResource(R.string.captionstyle_preset_plate)
    null -> stringResource(R.string.captionstyle_preset_own)
}

/** What one part of the caption style shows. The style applies to the whole caption track: every line looks the same. */
@Composable
fun CaptionStyleContent(
    backend: PropsBackend, track: Long, tab: CaptionStyleTab,
    /** The platform last fitted to (marked in the fit menu when none is shown over the picture), and a new one chosen. */
    fitZone: String? = null, onFitZone: (String) -> Unit = {},
) {
    val haptics = rememberHaptics()
    val st = backend.captionStyle(track) ?: CaptionStyle()
    val set: (Map<String, Any>) -> Unit = { kv -> haptics.tick(); backend.setCaptionStyle(track, kv) }
    when (tab) {
        CaptionStyleTab.STYLES -> CaptionPresetCards(st) { kind ->
            haptics.tick()
            if (kind == null) backend.setCaptionStyle(track, mapOf("restoreOwn" to true)) else backend.setCaptionStyle(track, mapOf("preset" to kind.name))
        }
        CaptionStyleTab.TEXT -> CaptionTextPart(st, set)
        CaptionStyleTab.COLOR -> CaptionColorPart(st, set)
        CaptionStyleTab.PLACE -> CaptionPlacement(backend, track, st, fitZone, onFitZone, set)
        CaptionStyleTab.WORDS -> CaptionWordsPart(backend, track, st, set)
    }
}

/** A setting's name in a part of the caption style. */
@Composable
private fun PartLabel(text: String, modifier: Modifier = Modifier) {
    Text(text, color = K.OnSurfaceVar, fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = modifier)
}

/** A choice in a part of the caption style: a pill, filled when chosen. */
@Composable
private fun StyleChip(label: String, on: Boolean, tag: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.height(36.dp).widthIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(if (on) K.Primary else K.SurfaceHigh)
            .clickable(role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick).semantics { selected = on }.padding(horizontal = 12.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 12.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1) }
}

/**
 * Keeps the item of a sideways row that is [active] in view by moving that row only ([scroll] is the row's). Asked to
 * come into view (inViewWhen), an item takes every scrolling container around it along: the style's part went down with
 * its row of word counts, and opened with its first control half out of sight.
 */
@Composable
internal fun Modifier.inRowViewWhen(active: Boolean, scroll: androidx.compose.foundation.ScrollState, air: androidx.compose.ui.unit.Dp): Modifier {
    // where the item is in the row's content: its left and right edge
    var span by remember { mutableStateOf<Pair<Float, Float>?>(null) }
    val airPx = with(androidx.compose.ui.platform.LocalDensity.current) { air.toPx() }
    androidx.compose.runtime.LaunchedEffect(active, span, scroll.viewportSize) {
        val (left, right) = span ?: return@LaunchedEffect
        if (!active || scroll.viewportSize == 0) return@LaunchedEffect
        val to = when {
            left - airPx < scroll.value -> left - airPx
            right + airPx > scroll.value + scroll.viewportSize -> right + airPx - scroll.viewportSize
            else -> return@LaunchedEffect
        }
        scroll.animateScrollTo(to.roundToInt().coerceIn(0, scroll.maxValue))
    }
    return onPlaced { c -> val x = c.positionInParent().x; (x to x + c.size.width).let { if (span != it) span = it } }
}

/** A choice of a few as one control: the chosen one raised. [items]: a name, or an icon with its name for a screen reader. */
@Composable
private fun Segmented(items: List<Pair<String, androidx.compose.ui.graphics.vector.ImageVector?>>, chosen: Int, tag: (Int) -> String, onSelect: (Int) -> Unit) {
    val haptics = rememberHaptics()
    Row(Modifier.height(34.dp).clip(RoundedCornerShape(17.dp)).background(K.SurfaceHigh).padding(3.dp)) {
        for ((i, item) in items.withIndex()) {
            val on = i == chosen
            Box(
                Modifier.height(28.dp).widthIn(min = 44.dp).clip(RoundedCornerShape(14.dp)).background(if (on) K.SurfaceHighest else Color.Transparent)
                    .clickable(role = androidx.compose.ui.semantics.Role.RadioButton, onClickLabel = item.first) { if (!on) haptics.tick(); onSelect(i) }
                    .semantics { selected = on }.padding(horizontal = 13.dp).testTag(tag(i)),
                contentAlignment = Alignment.Center,
            ) {
                val icon = item.second
                if (icon != null) Icon(icon, item.first, tint = if (on) K.OnSurface else K.OnSurfaceVar, modifier = Modifier.size(18.dp))
                else Text(item.first, color = if (on) K.OnSurface else K.OnSurfaceVar, fontSize = 12.5.sp, fontWeight = if (on) FontWeight.Bold else FontWeight.SemiBold, maxLines = 1)
            }
        }
    }
}

/** The presets as cards that show their look, and "Own" when the track has (or kept) a look of its own. */
@Composable
private fun CaptionPresetCards(st: CaptionStyle, onPick: (se.gendut.klipp.engine.CaptionPresets.Kind?) -> Unit) {
    val now = se.gendut.klipp.engine.CaptionPresets.of(st)
    // (side by side in one row: all four in view in the low sheet)
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        PresetCard(stringResource(R.string.captionstyle_preset_standard), now == se.gendut.klipp.engine.CaptionPresets.Kind.STANDARD, "capPreset:standard",
            { onPick(se.gendut.klipp.engine.CaptionPresets.Kind.STANDARD) }) {
            Text("Aa", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(horizontal = 8.dp, vertical = 2.dp))
        }
        PresetCard(stringResource(R.string.captionstyle_preset_social), now == se.gendut.klipp.engine.CaptionPresets.Kind.SOCIAL, "capPreset:social",
            { onPick(se.gendut.klipp.engine.CaptionPresets.Kind.SOCIAL) }) {
            Row {
                Text("AA ", color = Color.White, fontSize = 20.sp, fontWeight = FontWeight.Black)
                Text("AA", color = Color(0xFFFFD400), fontSize = 20.sp, fontWeight = FontWeight.Black)
            }
        }
        PresetCard(stringResource(R.string.captionstyle_preset_plate), now == se.gendut.klipp.engine.CaptionPresets.Kind.PLATE, "capPreset:plate",
            { onPick(se.gendut.klipp.engine.CaptionPresets.Kind.PLATE) }) {
            Text("Aa", color = Color(0xFF111318), fontSize = 18.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.clip(RoundedCornerShape(6.dp)).background(Color.White).padding(horizontal = 8.dp, vertical = 2.dp))
        }
        // the track's own look: the current one, or the one kept when a preset was chosen
        if (now == null || st.savedLook != null) PresetCard(stringResource(R.string.captionstyle_preset_own), now == null, "capPreset:own",
            { if (now != null) onPick(null) }) {
            Text("Aa", color = Color(st.color), fontSize = 18.sp)
        }
    }
    Text(stringResource(R.string.captionstyle_presets_hint), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 6.dp).testTag("capPresetsHint"))
}

@Composable
private fun androidx.compose.foundation.layout.RowScope.PresetCard(label: String, on: Boolean, tag: String, onClick: () -> Unit, sample: @Composable () -> Unit) {
    val shape = RoundedCornerShape(16.dp)
    Column(
        Modifier.weight(1f).clip(shape).background(if (on) K.Primary else Color.Transparent)
            .border(1.dp, if (on) K.Primary else K.OutlineVar, shape)
            .clickable(onClickLabel = label, onClick = onClick).padding(6.dp).testTag(tag)
            .semantics { this.selected = on },
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(Modifier.height(54.dp).fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Color(0xFF55606C)), contentAlignment = Alignment.Center) { sample() }
        Text(label, color = if (on) K.OnPrimary else K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1,
            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp, start = 2.dp, end = 2.dp))
    }
}

/**
 * The text: its font – the chosen one first in a row, every font and Import behind "All" – and its size.
 */
@Composable
private fun CaptionTextPart(st: CaptionStyle, set: (Map<String, Any>) -> Unit) {
    val haptics = rememberHaptics()
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { withContext(Dispatchers.IO) { Fonts.import(ctx, uri) } }
                .onSuccess { set(mapOf("font" to it)) }
                .onFailure { android.widget.Toast.makeText(ctx, Str.t(R.string.captionui_font_error, it.message.toString()), android.widget.Toast.LENGTH_LONG).show() }
        }
    }
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    val all = Fonts.all
    Row(Modifier.fillMaxWidth().height(30.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        PartLabel(stringResource(R.string.captionui_font), Modifier.weight(1f))
        val shape = RoundedCornerShape(15.dp)
        Box(
            Modifier.height(30.dp).clip(shape).background(if (open) K.SurfaceHighest else Color.Transparent).border(1.dp, K.Outline, shape)
                .clickable { haptics.tick(); open = !open }.padding(horizontal = 12.dp).testTag("font:all"),
            contentAlignment = Alignment.Center,
        ) { Text(stringResource(if (open) R.string.captionui_fonts_fewer else R.string.captionui_fonts_all, all.size), color = K.OnSurface, fontSize = 12.sp, fontWeight = FontWeight.Bold, maxLines = 1) }
    }
    if (!open) {
        val scroll = rememberScrollState()
        // (a new choice moves to the front: the row follows it there)
        LaunchedEffect(st.font) { scroll.animateScrollTo(0) }
        Row(Modifier.sideScroll(scroll).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            // the chosen font first, then the rest in order
            for (name in listOf(st.font) + all.filter { it != st.font }) FontName(name, st.font == name) { set(mapOf("font" to name)) }
        }
    } else {
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            for (name in all) FontName(name, st.font == name) { set(mapOf("font" to name)) }
            Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                    .clickable { haptics.tick(); fontPicker.launch(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream", "*/*")) }
                    .padding(horizontal = 14.dp).testTag("font:import"),
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.captionui_import), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
        }
    }
    Spacer(Modifier.height(4.dp))
    PropSlider(stringResource(R.string.captionui_size), st.size, 16f, 160f, 54f, { "%.0f px".format(it) }, "capSize", lane = false) { set(mapOf("size" to it.toDouble())) }
}

/** The colors, one of them at a time: the text's, the outline's (with its thickness) and the plate behind the text. */
@Composable
private fun CaptionColorPart(st: CaptionStyle, set: (Map<String, Any>) -> Unit) {
    var mode by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Segmented(listOf(stringResource(R.string.captionstyle_color_text) to null, stringResource(R.string.captionui_outline) to null, stringResource(R.string.captionstyle_color_plate) to null),
            mode, { "capColor:" + listOf("text", "outline", "plate")[it] }) { mode = it }
    }
    when (mode) {
        0 -> ColorRow(st.color, CAPTION_COLORS, "capTextColor") { set(mapOf("color" to CaptionStyle.hex(it))) }
        1 -> {
            ColorRow(st.outlineColor, OUTLINE_COLORS, "capOutlineColor") { set(mapOf("outlineColor" to CaptionStyle.hex(it))) }
            val off = stringResource(R.string.captionui_off)
            PropSlider(stringResource(R.string.captionstyle_outline_width), st.outline, 0f, 12f, 0f, { if (it < 0.05f) off else "%.1f".format(it) }, "capOutline", lane = false) { set(mapOf("outline" to it.toDouble())) }
        }
        else -> CaptionPlatePart(st, set)
    }
}

/** One color of a row: a round swatch, ringed when chosen. */
@Composable
private fun Swatch(color: Color, on: Boolean, size: androidx.compose.ui.unit.Dp, tag: String, desc: String? = null, onClick: () -> Unit, content: @Composable () -> Unit = {}) {
    Box(
        Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape)
            .then(if (on) Modifier.border(2.dp, K.Primary, androidx.compose.foundation.shape.CircleShape).padding(4.dp) else Modifier)
            .clip(androidx.compose.foundation.shape.CircleShape).background(color).border(1.dp, K.Outline.copy(alpha = 0.7f), androidx.compose.foundation.shape.CircleShape)
            .clickable(role = androidx.compose.ui.semantics.Role.RadioButton, onClick = onClick)
            .semantics { selected = on; if (desc != null) contentDescription = desc }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { content() }
}

/**
 * A color: the ready ones in a row and, last, any color (the picker, in a dialog) – it shows the color itself when it
 * is none of the ready ones.
 */
@Composable
private fun ColorRow(current: Int, colors: List<Long>, tag: String, onPick: (Int) -> Unit) {
    var picking by remember { mutableStateOf(false) }
    val rgb = current and 0xFFFFFF
    val ready = (current ushr 24) != 0 && colors.any { (it.toInt() and 0xFFFFFF) == rgb }
    Row(Modifier.fillMaxWidth().sideScroll().padding(horizontal = 12.dp, vertical = 5.dp), horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        for (c in colors) {
            val on = (current ushr 24) != 0 && (c.toInt() and 0xFFFFFF) == rgb
            Swatch(Color(c), on, 38.dp, "$tag:%06x".format(c.toInt() and 0xFFFFFF), onClick = { onPick(c.toInt()) })
        }
        val own = stringResource(R.string.captionstyle_own_color)
        Swatch(if (ready) Color.Transparent else Color(rgb or (0xFF shl 24)), !ready, 38.dp, "$tag:own", own, onClick = { picking = true }) {
            // (on a light color of the user's own the plus is dark)
            val light = !ready && (0.299f * ((rgb shr 16) and 255) + 0.587f * ((rgb shr 8) and 255) + 0.114f * (rgb and 255)) > 150f
            Icon(Ic.Plus, null, tint = if (ready) K.OnSurfaceVar else if (light) Color(0xFF111318) else Color.White, modifier = Modifier.size(18.dp))
        }
    }
    if (picking) OwnColorDialog(rgb, tag, { picking = false }) { picking = false; onPick(it or (0xFF shl 24)) }
}

/** Any color for the captions: the app's color picker in a dialog; the color is set when it is confirmed (one undo step). */
@Composable
private fun OwnColorDialog(rgb: Int, tag: String, onDismiss: () -> Unit, onPick: (Int) -> Unit) {
    var picked by remember { androidx.compose.runtime.mutableIntStateOf(rgb) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.captionstyle_own_color)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                ColorPicker(picked, "$tag:picker", onLive = { picked = it }) { picked = it }
            }
        },
        confirmButton = { FlatTextButton({ onPick(picked) }, Modifier.testTag("$tag:pick")) { Text(stringResource(R.string.properties_done)) } },
        dismissButton = { FlatTextButton(onDismiss) { Text(stringResource(R.string.titleui_cancel)) } },
        containerColor = K.SurfaceHigh,
    )
}

/**
 * Where the track's captions sit: top, middle, below the middle or bottom; the alignment and "fit to a safe area" for a
 * platform; the line width; and the height or the distance from the edge – which the picture sets too: while this part
 * shows, the caption under the playhead is dragged there (see CaptionPlaceOverlay).
 */
@Composable
private fun CaptionPlacement(backend: PropsBackend, track: Long, st: CaptionStyle, fitZone: String?, onFitZone: (String) -> Unit, set: (Map<String, Any>) -> Unit) {
    val haptics = rememberHaptics()
    val place = when { st.centerY != null -> "under"; else -> st.anchor }
    Row(Modifier.fillMaxWidth().sideScroll().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, l) in listOf("top" to R.string.captionstyle_place_top, "middle" to R.string.captionstyle_place_middle,
            "under" to R.string.captionstyle_place_under, "bottom" to R.string.captionstyle_place_bottom)) {
            StyleChip(stringResource(l), place == k, "capPlace:$k") { set(mapOf("placement" to k)) }
        }
    }
    Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        val aligns = listOf("left" to Ic.AlignLeft, "center" to Ic.AlignCenter, "right" to Ic.AlignRight)
        Segmented(listOf(stringResource(R.string.captionui_left) to Ic.AlignLeft, stringResource(R.string.captionui_center) to Ic.AlignCenter, stringResource(R.string.captionui_right) to Ic.AlignRight),
            aligns.indexOfFirst { it.first == st.align }.let { if (it < 0) 1 else it }, { "capAlign:${aligns[it].first}" }) { set(mapOf("align" to aligns[it].first)) }
        Spacer(Modifier.weight(1f).widthIn(min = 8.dp))
        // fit to a platform's safe area (a portrait sequence only): the platform is chosen as it is done – the one shown
        // over the picture is marked
        if (backend.portrait) Box(Modifier.weight(3f, fill = false)) {
            var open by remember { mutableStateOf(false) }
            val shape = RoundedCornerShape(17.dp)
            val label = stringResource(R.string.captionstyle_fit)
            Box(
                Modifier.height(34.dp).clip(shape).border(1.dp, if (open) K.Primary else K.Outline, shape)
                    .clickable(role = androidx.compose.ui.semantics.Role.Button) { haptics.tick(); open = true }.padding(horizontal = 12.dp).testTag("capFit"),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.foundation.text.BasicText(label, color = { K.OnSurface }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    style = TextStyle(fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, fontFamily = Type.Plain),
                    autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(9.sp, 12.5.sp, 0.5.sp))
            }
            val shown = LocalSafeZone.current
            val toaster = LocalToaster.current
            androidx.compose.material3.DropdownMenu(open, { open = false }, containerColor = K.SurfaceHighest, modifier = Modifier.width(280.dp).testTag("capFitMenu")) {
                Text(label, color = K.OnSurface, fontSize = 15.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                Text(stringResource(R.string.captionstyle_fit_hint), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                for (p in se.gendut.klipp.engine.SafeZones.Platform.entries) {
                    // (marked: the platform shown over the picture, else the one last fitted to – its area is the one outlined)
                    val sel = (shown?.key ?: fitZone) == p.key
                    Text(stringResource(p.label), color = if (sel) K.PrimarySoft else K.OnSurface, fontSize = 14.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Normal,
                        modifier = Modifier.fillMaxWidth().semantics { selected = sel }.clickable {
                            haptics.confirm()
                            open = false
                            onFitZone(p.key)
                            // (done whether or not there is somewhere to say it)
                            val msg = backend.fitCaptionsToSafeArea(track, p.key)
                            toaster?.show(msg)
                        }.padding(horizontal = 16.dp, vertical = 12.dp).testTag("capFitFor:${p.key}"))
                }
            }
        }
    }
    PropSlider(stringResource(R.string.captionstyle_line_width), (st.wrapWidth ?: 0.9f) * 100f, 20f, 90f, 90f, { "%.0f %%".format(it) }, "capWrap", lane = false) {
        set(mapOf("wrapWidth" to if (it >= 89.5f) -1f else it / 100f))
    }
    if (st.centerY != null) PropSlider(stringResource(R.string.captionstyle_height), st.centerY * 100f, CaptionDrag.CENTER_MIN * 100f, CaptionDrag.CENTER_MAX * 100f, 60f, { "%.0f %%".format(it) }, "capHeight", lane = false) {
        set(mapOf("centerY" to it / 100f))
    } else if (st.anchor != "middle") PropSlider(stringResource(R.string.captionui_margin), st.margin * 100f, 0f, 45f, 8f, { "%.0f %%".format(it) }, "capMargin", lane = false) {
        set(mapOf("margin" to (it / 100.0)))
    }
}

/**
 * The word marking: the word being spoken in a color of its own (and larger), and how many words show at a time –
 * the whole caption, or one to [WORDS_MAX].
 */
@Composable
private fun CaptionWordsPart(backend: PropsBackend, track: Long, st: CaptionStyle, set: (Map<String, Any>) -> Unit) {
    val sequence = (backend as? se.gendut.klipp.engine.ProjectController)?.snapshot?.sequence
    val hasWords = remember(sequence, track) {
        sequence == null || sequence.words.isNotEmpty() || sequence.captions.any { it.track == track && sequence.captionWords.at(it) != null }
    }
    val on = st.wordColor != null
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).clickable(role = androidx.compose.ui.semantics.Role.Switch) { set(mapOf("wordColor" to if (on) "" else "#ffd400ff")) }
        .padding(horizontal = 12.dp).testTag("cap:markWord"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.captionstyle_mark_word), color = K.OnSurface, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.captionstyle_mark_word_hint), color = K.OnSurfaceVar, fontSize = 11.sp, lineHeight = 14.sp)
        }
        androidx.compose.material3.Switch(on, { set(mapOf("wordColor" to if (it) "#ffd400ff" else "")) }, modifier = Modifier.height(32.dp),
            colors = androidx.compose.material3.SwitchDefaults.colors(checkedThumbColor = K.OnPrimary, checkedTrackColor = K.Primary))
    }
    if (on && !hasWords) Text(stringResource(R.string.captionstyle_no_word_times), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp).testTag("cap:noWordTimes"))
    if (on) Row(Modifier.fillMaxWidth().height(38.dp).padding(start = 12.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        PartLabel(stringResource(R.string.captionstyle_word_color), Modifier.weight(1f))
        for (c in WORD_COLORS) {
            val sel = (st.wordColor!! and 0xFFFFFF) == (c.toInt() and 0xFFFFFF)
            // (a cell is pressed, the dot is smaller)
            Box(Modifier.size(38.dp).clip(androidx.compose.foundation.shape.CircleShape).clickable(role = androidx.compose.ui.semantics.Role.RadioButton) { set(mapOf("wordColor" to CaptionStyle.hex(c.toInt()))) }
                .semantics { selected = sel }.testTag("capWordColor:%06x".format(c.toInt() and 0xFFFFFF)), contentAlignment = Alignment.Center) {
                Box(Modifier.size(30.dp).then(if (sel) Modifier.border(2.dp, K.Primary, androidx.compose.foundation.shape.CircleShape).padding(4.dp) else Modifier)
                    .clip(androidx.compose.foundation.shape.CircleShape).background(Color(c)))
            }
        }
    }
    val label = stringResource(R.string.captionui_words_on_screen)
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        // (a long press on the name: what it does, as on a slider's)
        PartLabel(label, Modifier.helpOnLongPress(label, HelpTexts.of("capWords")).padding(end = 10.dp))
        val counts = androidx.compose.foundation.rememberScrollState()
        Row(Modifier.weight(1f).sideScroll(counts).padding(end = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (n in 0..WORDS_MAX) {
                val sel = st.wordCount == n || (n == WORDS_MAX && st.wordCount > WORDS_MAX)
                StyleChip(if (n == 0) stringResource(R.string.captionui_words_all) else "$n", sel, "capWords:$n", Modifier.inRowViewWhen(sel, counts, 12.dp)) { set(mapOf("wordCount" to n)) }
            }
        }
    }
    Text(stringResource(R.string.captionstyle_words_hint), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 12.dp))
    if (on) {
        Spacer(Modifier.height(4.dp))
        PropSlider(stringResource(R.string.captionui_word_zoom), st.wordZoom * 100f, 100f, 200f, 100f, { "%.0f %%".format(it) }, "capZoom", lane = false) { set(mapOf("wordZoom" to (it / 100f))) }
    }
}

/** Font picker for titles (stored in the title's template string). */
@Composable
fun TitleFontRow(current: String, onPick: (String) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val haptics = rememberHaptics()
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { withContext(Dispatchers.IO) { Fonts.import(ctx, uri) } }
                .onSuccess { onPick(it) }
                .onFailure { android.widget.Toast.makeText(ctx, Str.t(R.string.captionui_font_error, it.message.toString()), android.widget.Toast.LENGTH_LONG).show() }
        }
    }
    FontGrid(current, { haptics.tick(); onPick(it) }) { haptics.tick(); fontPicker.launch(arrayOf("*/*")) }
}

/**
 * Every font as a grid of names, each written in its own font; folded it shows the chosen one and its neighbors in a
 * row. Import last.
 */
@Composable
fun FontGrid(current: String, onPick: (String) -> Unit, onImport: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    val all = Fonts.all
    Row(Modifier.fillMaxWidth().padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SectionLabel(stringResource(R.string.captionui_font)) }
        SpringChip(stringResource(if (open) R.string.captionui_fonts_fewer else R.string.captionui_fonts_all, all.size), open, { open = !open },
            Modifier.testTag("font:all"))
    }
    if (!open) {
        val scroll = rememberScrollState()
        // (a new choice moves to the front: the row follows it there)
        LaunchedEffect(current) { scroll.animateScrollTo(0) }
        Row(Modifier.sideScroll(scroll).padding(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // the chosen font first, then the rest in order
            for (name in listOf(current) + all.filter { it != current }) FontName(name, current == name) { onPick(name) }
        }
    } else {
        androidx.compose.foundation.layout.FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for (name in all) FontName(name, current == name) { onPick(name) }
            Box(
                Modifier.height(44.dp).clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
                    .clickable { onImport() }.padding(horizontal = 14.dp).testTag("font:import"),
                contentAlignment = Alignment.Center,
            ) { Text(stringResource(R.string.captionui_import), color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
        }
    }
}

@Composable
private fun FontName(name: String, selected: Boolean, onClick: () -> Unit) {
    val tf = remember(name) { androidx.compose.ui.text.font.FontFamily(Fonts.typeface(name)) }
    Box(
        Modifier.height(44.dp).clip(RoundedCornerShape(if (selected) 18.dp else 12.dp))
            .background(if (selected) K.Primary else K.SurfaceHigh).clickable(onClick = onClick)
            .padding(horizontal = 14.dp).testTag("font:$name"),
        contentAlignment = Alignment.Center,
    ) { Text(Str.name(name), fontFamily = tf, fontSize = 17.sp, color = if (selected) K.OnPrimary else K.OnSurface, maxLines = 1) }
}
