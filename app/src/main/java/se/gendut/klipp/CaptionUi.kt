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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.focus.onFocusChanged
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
                state.selectedCaption?.let { openCaptionWrite(state, it, keyboard = false) }
            },
            DockItem(Ic.Split, stringResource(R.string.captionui_split), "cap:Dela") {
                val cap = c ?: return@DockItem
                if (!captionCanSplit(cap.text)) { state.onNotice?.invoke(Str.t(R.string.capgesture_split_word)); return@DockItem }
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
                // (nothing is in the project until its text is: Write takes it, see CaptionWriteModel.kt)
                captionPlus(state)
            },
        ),
        Modifier.testTag("captionBar"),
    )
}

/**
 * What is typed in a [CaptionTextField] and not saved yet: [flush] saves it now – before an edit that changes the text
 * itself; [cancel] puts the text back as it was when the field took the keyboard; [drop] forgets it (the caption goes).
 */
internal class CaptionTyping {
    var cursor: () -> androidx.compose.ui.text.input.TextFieldValue? = { null }
    var startAt: Long? = null
    var current by mutableStateOf<() -> String?>({ null })
    var flush: () -> Unit = {}
    var cancel: () -> Unit = {}
    var drop: () -> Unit = {}
    var splitting by mutableStateOf(false)
    private var committing by mutableStateOf(false)
    var busy: Boolean
        get() = committing || splitting
        set(value) { committing = value }
    /** The field has the focus, and with it the keyboard. */
    var focused by mutableStateOf(false)
    /** The field has been tapped, or something in it selected, since the keyboard began to leave: the focus stays. */
    var wanted = false
    /** What is in the field now is what Cancel goes back to from here on, and what is typed next is an undo step of its own. */
    var begin: () -> Unit = {}
    /** Lets go of the field, once. */
    fun leave(focus: androidx.compose.ui.focus.FocusManager) {
        if (!focused) return
        focused = false
        focus.clearFocus()
    }
    /**
     * Done and Cancel: a keyboard that is [up] is only put away, as Back does it, and the field is let go of when it is
     * wholly down (see CaptionInspector). Let go of while it was up, some keyboards came up once more on their way out.
     */
    fun close(focus: androidx.compose.ui.focus.FocusManager, keyboard: androidx.compose.ui.platform.SoftwareKeyboardController?, up: Boolean) {
        if (focused && up && keyboard != null) keyboard.hide() else leave(focus)
    }
    var end: () -> Unit = {}
    var commit: (() -> Unit) -> Unit = { it() }
}

/**
 * A caption's text – the one editor for it (the caption editor over the timeline and the captions list both use it).
 * Saved by itself once typing pauses for a moment and when the editor closes; the whole editing session is one undo
 * step. An empty text is not saved (a caption is deleted with Delete): it stays in the field with a word why.
 */
@Composable
internal fun CaptionTextField(c: UiCaption, backend: PropsBackend, modifier: Modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp), tag: String = "captionText",
                              fresh: Boolean = false, onFresh: () -> Unit = {}, typing: CaptionTyping? = null,
                              /** The field takes the keyboard now, the cursor after the text (asked for once: [onKeyboard]). */
                              keyboard: Boolean = false, onKeyboard: () -> Unit = {},
                              /** The whole's room in Write, the word about an empty text in it (null: as high as the text, within limits). */
                              room: WriteTextRoom? = null,
                              /** Which of the track's texts it is, shown with the text while the keyboard is up. */
                              count: WriteCount? = null,
                              /** The caption's text in the project right now, also before [c] has been composed with it (null: it is gone). */
                              inProject: () -> String? = { c.text }) {
    // (the text's own height and the word's under it, for [room]: known from the layout, read in the layout)
    val textPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val wordPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val linePx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // [fresh]: a caption just added, holding the placeholder – the field takes the keyboard with the text selected, so
    // typing replaces it (it had to be tapped, and "New caption" deleted by hand)
    // Keep BasicTextField and its IME connection mounted across line changes. Edits,
    // undo sessions and delayed saves belong only to this line and its current cut.
    val line = remember(c.id, c.start, c.end) { Any() }
    var field by remember(line) { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(c.text, if (fresh) androidx.compose.ui.text.TextRange(0, c.text.length) else if (typing?.startAt == c.id) androidx.compose.ui.text.TextRange.Zero else androidx.compose.ui.text.TextRange(c.text.length))) }
    val text = field.text
    val focus = remember { androidx.compose.ui.focus.FocusRequester() }
    if (fresh) LaunchedEffect(c.id) { runCatching { focus.requestFocus() }; onFresh() }
    if (keyboard) LaunchedEffect(c.id) { runCatching { focus.requestFocus() }; onKeyboard() }
    val pending = remember(line) { mutableStateOf<String?>(null) }
    val now by androidx.compose.runtime.rememberUpdatedState(c.text)
    // the text as the typing began, and the last one sent to the engine since (it may not have come back in [c] yet)
    val asWas = remember(line) { arrayOf(c.text) }
    val sent = remember(line) { arrayOfNulls<String>(1) }
    val focused = remember { booleanArrayOf(false) }
    // one editing session: the saves it makes become one undo step (see PropsBackend.setCaptionText)
    var session by remember(line) { mutableStateOf(Any()) }
    // The latest save the engine hasn't answered. Until it has, what comes back in [c] may be an earlier save's text, or the
    // one from before: the field keeps what was typed.
    val waiting = remember(line) { mutableStateOf<Any?>(null) }
    // the project's text as the latest save was refused: the field keeps the typed one until the project has another
    val refusedAt = remember(line) { arrayOfNulls<String>(1) }
    val project by androidx.compose.runtime.rememberUpdatedState(inProject)
    // Cancel has put the text back, and the keyboard hasn't been told yet: what it sends until then is of the text cancelled.
    val cancelled = remember(line) { booleanArrayOf(false) }
    androidx.compose.runtime.SideEffect { cancelled[0] = false }
    val touches = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    if (typing != null) LaunchedEffect(touches, typing) {
        touches.interactions.collect { if (it is androidx.compose.foundation.interaction.PressInteraction.Release) typing.wanted = true }
    }
    fun begin() {
        // (the last time's save still on its way: that text is what this time begins with)
        if (waiting.value == null) sent[0] = null
        asWas[0] = sent[0] ?: project() ?: now
        session = Any()
    }
    fun save(value: String) {
        val mine = Any()
        sent[0] = value
        waiting.value = mine
        backend.setCaptionText(c.id, value, session)
        backend.afterCaptionEdits {
            if (waiting.value === mine) {
                refusedAt[0] = inProject()?.takeIf { it != asSaved(value) }
                waiting.value = null
            }
        }
    }
    LaunchedEffect(line, c.text, waiting.value) {
        if (waiting.value != null || pending.value != null || c.text == refusedAt[0]) return@LaunchedEffect
        refusedAt[0] = null
        // (the field's own save: what was typed since, or emptied, stays)
        val own = sent[0]?.let { asSaved(it) } == c.text && asSaved(field.text) != c.text
        sent[0] = null
        if (!own && field.text != c.text) field = androidx.compose.ui.text.input.TextFieldValue(c.text, androidx.compose.ui.text.TextRange(c.text.length))
    }
    LaunchedEffect(line, pending.value) {
        val t = pending.value ?: return@LaunchedEffect
        kotlinx.coroutines.delay(700)
        // (saved meanwhile by [typing])
        if (pending.value != t) return@LaunchedEffect
        save(t)
        pending.value = null
    }
    if (typing != null) DisposableEffect(typing, line, backend) {
        typing.focused = focused[0]
        typing.cursor = { field }
        typing.startAt = null
        typing.current = { field.text }
        typing.flush = {
            val value = field.text
            // (a save on its way is the text the caption will have)
            val latest = sent[0].takeIf { waiting.value != null } ?: now
            if (value.isBlank()) field = androidx.compose.ui.text.input.TextFieldValue(latest)
            else if (pending.value != null || value.trim() != latest.trim()) save(value)
            pending.value = null
        }
        typing.begin = { begin() }
        typing.drop = { pending.value = null }
        typing.cancel = {
            pending.value = null
            val was = asWas[0]
            val back = androidx.compose.ui.text.input.TextFieldValue(was, androidx.compose.ui.text.TextRange(was.length))
            // (the same value composes nothing, and there is nothing to guard)
            if (field != back) { field = back; cancelled[0] = true }
            // (saved in a pause meanwhile: put back in the same session, so the typing is still one undo step)
            if ((sent[0] ?: now) != was) save(was)
        }
        onDispose { typing.cursor = { null }; typing.current = { null }; typing.flush = {}; typing.begin = {}; typing.drop = {}; typing.cancel = {} }
    }
    DisposableEffect(line) {
        val id = c.id
        onDispose { pending.value?.let { backend.setCaptionText(id, it, session) } }
    }
    val blank = text.isBlank()
    // (the box that is seen, as long as there is a text: the field's own bounds are those within its padding)
    Column(modifier.testTag("${tag}Box").fillMaxWidth()) {
        WriteCounted(count) { beside -> BasicTextField(
            value = field, readOnly = typing?.busy == true && !typing.splitting, onTextLayout = { textPx.intValue = it.ownHeight(); linePx.intValue = it.lineHeight() },
            // what is saved: a text with something in it, different from what the caption has
            onValueChange = {
                if (typing?.splitting != true && !cancelled[0]) {
                    // (a word held or tapped twice is no press that is let go of: the new selection tells of it)
                    if (it.text == field.text && !it.selection.collapsed && it.selection != field.selection) typing?.wanted = true
                    field = it
                    pending.value = if (it.text == (sent[0] ?: c.text) || it.text.isBlank()) null else it.text
                }
            },
            interactionSource = touches,
            textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
            modifier = Modifier.fillMaxWidth().then(if (room != null) Modifier.writeField(room, 60.dp, 88.dp, { textPx.intValue }, { linePx.intValue }, { wordPx.intValue }) else Modifier.heightIn(min = 60.dp, max = 88.dp)).clip(RoundedCornerShape(14.dp))
                .background(K.SurfaceHigh).padding(start = 14.dp, end = 14.dp + beside)
                .then(if (room != null) Modifier.paddingBetween(WRITE_FIELD_AIR, WRITE_FIELD_AIR, room.padding, room.padding, room.f) else Modifier.padding(vertical = 14.dp)).focusRequester(focus)
                .onFocusChanged {
                    if (it.isFocused && !focused[0]) begin()
                    focused[0] = it.isFocused
                    typing?.focused = it.isFocused
                }.testTag(tag),
        ) }
        if (blank && room?.word != false) {
            DisposableEffect(Unit) { onDispose { wordPx.intValue = 0 } }
            Text(
                stringResource(R.string.captionui_blank_not_saved), color = K.OnSurfaceVar, fontSize = 12.sp,
                modifier = Modifier.onSizeChanged { wordPx.intValue = it.height }.padding(top = 4.dp, start = 4.dp).testTag("captionBlank"),
            )
        }
    }
}

/**
 * "2 of 3" with the text being typed. [typed]: its room beside the text is taken; [shown]: it is there, also as it goes
 * out with the keyboard. [large]: the text is too large to share its box, it has a line of its own under it. [way]: how
 * far the layout is on its way to the keyboard's, read in layout and drawing.
 */
internal class WriteCount(val at: CaptionPosition, val typed: Boolean, val shown: Boolean, val large: Boolean, val way: () -> Float)

/** [field] with its [count]; it is given how much of its end the count takes. The field is the same one whatever the count is. */
@Composable
internal fun WriteCounted(count: WriteCount?, field: @Composable (beside: androidx.compose.ui.unit.Dp) -> Unit) {
    val style = TextStyle(color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, fontFamily = Type.Plain)
    val text = if (count == null) "" else stringResource(R.string.caption_write_position, count.at.number, count.at.total)
    val measurer = androidx.compose.ui.text.rememberTextMeasurer()
    val beside = if (count == null || !count.typed || count.large) 0.dp
        else with(androidx.compose.ui.platform.LocalDensity.current) { measurer.measure(text, style, maxLines = 1).size.width.toDp() } + 8.dp
    @Composable
    fun Said(modifier: Modifier) {
        val says = stringResource(R.string.caption_write_position_says, count!!.at.number, count.at.total)
        androidx.compose.foundation.text.BasicText(text, modifier.testTag("captionPosition")
            .semantics { contentDescription = says; liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite }, style, maxLines = 1, softWrap = false)
    }
    Column {
        Box {
            field(beside)
            if (count != null && count.shown && !count.large)
                Said(Modifier.align(Alignment.BottomEnd).graphicsLayer { alpha = count.way() }.padding(end = 13.dp, bottom = 11.dp))
        }
        if (count != null && count.shown && count.large)
            Box(Modifier.align(Alignment.End).stepAside({ 1f - count.way() })) { Said(Modifier.padding(end = 6.dp)) }
    }
}

/** [text] as the engine keeps it (its set_caption: line ends only). */
internal fun asSaved(text: String) = text.replace("\r\n", "\n")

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
        CaptionStyleTab.COLOR -> CaptionColorPart(st) { change ->
            haptics.tick()
            backend.editCaptionStyle(track, change)
        }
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
    val toaster = LocalToaster.current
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
                    .clickable { haptics.tick(); fontPicker.openPicker(arrayOf("font/*", "application/x-font-ttf", "application/x-font-otf", "application/octet-stream", "*/*"), toaster) }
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
private fun CaptionColorPart(st: CaptionStyle, edit: ((CaptionStyle) -> Map<String, Any>) -> Unit) {
    var mode by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableIntStateOf(0) }
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp)) {
        Segmented(listOf(stringResource(R.string.captionstyle_color_text) to null, stringResource(R.string.captionui_outline) to null, stringResource(R.string.captionstyle_color_plate) to null),
            mode, { "capColor:" + listOf("text", "outline", "plate")[it] }) { mode = it }
    }
    when (mode) {
        0 -> ColorRow(st.color, CAPTION_COLORS, "capTextColor") { rgb -> edit { mapOf("color" to CaptionStyle.hex(rgb)) } }
        1 -> {
            ColorRow(st.outlineColor, OUTLINE_COLORS, "capOutlineColor") { rgb -> edit { mapOf("outlineColor" to CaptionStyle.hex(rgb)) } }
            val off = stringResource(R.string.captionui_off)
            PropSlider(stringResource(R.string.captionstyle_outline_width), st.outline, 0f, 12f, 0f, { if (it < 0.05f) off else "%.1f".format(it) }, "capOutline", lane = false) { value -> edit { mapOf("outline" to value.toDouble()) } }
        }
        else -> CaptionPlatePart(st, edit)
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
    // (one switch for a screen reader, as [SwitchRow])
    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp).toggleable(on, role = androidx.compose.ui.semantics.Role.Switch) { set(mapOf("wordColor" to if (it) "#ffd400ff" else "")) }
        .padding(horizontal = 12.dp).testTag("cap:markWord"), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.captionstyle_mark_word), color = K.OnSurface, fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.captionstyle_mark_word_hint), color = K.OnSurfaceVar, fontSize = 11.sp, lineHeight = 14.sp)
        }
        androidx.compose.material3.Switch(on, null, modifier = Modifier.height(32.dp),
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
    val toaster = LocalToaster.current
    val fontPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { withContext(Dispatchers.IO) { Fonts.import(ctx, uri) } }
                .onSuccess { onPick(it) }
                .onFailure { android.widget.Toast.makeText(ctx, Str.t(R.string.captionui_font_error, it.message.toString()), android.widget.Toast.LENGTH_LONG).show() }
        }
    }
    FontGrid(current, { haptics.tick(); onPick(it) }) { haptics.tick(); fontPicker.openPicker(arrayOf("*/*"), toaster) }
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
