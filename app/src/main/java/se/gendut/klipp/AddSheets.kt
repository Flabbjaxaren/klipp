package se.gendut.klipp

import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.layout.onSizeChanged

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp

/**
 * A sheet's content keeps what is left of an upward scroll or fling to itself: at the end of its list the rest went to
 * the sheet, which tried to go on past its top and never came to rest (a quick throw upwards left the sheet bouncing
 * up and down for good). Downward stays the sheet's: from the top of the content a pull down still closes it.
 */
internal fun Modifier.upwardStaysInside(): Modifier = nestedScroll(object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
    override fun onPostScroll(consumed: androidx.compose.ui.geometry.Offset, available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource) =
        if (available.y < 0f) androidx.compose.ui.geometry.Offset(0f, available.y) else androidx.compose.ui.geometry.Offset.Zero
    override suspend fun onPostFling(consumed: androidx.compose.ui.unit.Velocity, available: androidx.compose.ui.unit.Velocity) =
        if (available.y < 0f) androidx.compose.ui.unit.Velocity(0f, available.y) else androidx.compose.ui.unit.Velocity.Zero
})

/**
 * What the edit page's dock adds, each in a sheet of its own over the edit page: the page stays where it is, and what
 * is made lands on the timeline at the playhead. (Sound is the sound effect sheet with speech as a third tab.)
 */
/** Below this screen height (dp) a tall sheet scrolls as one, its tabs and main button included (landscape). */
const val COMPACT_SHEET_HEIGHT = 480

@Composable
private fun AddSheet(
    title: String, tag: String, onDismiss: () -> Unit,
    /** Whether the sheet may close now (not while a voice-over records). */
    canClose: () -> Boolean = { true },
    /** Tall sheets scroll; a short one (the voice-over) keeps the picture in view above it. */
    tall: Boolean = true,
    /** The part shown changes what is in the picture: the sheet takes its smaller state (see [DockSheet]). */
    low: Boolean = false,
    /** Above the content, not scrolled with it (the sheet's tabs). */
    top: (@Composable ColumnScope.() -> Unit)? = null,
    /** Below the content, always in view (the sheet's main action). */
    bottom: (@Composable ColumnScope.() -> Unit)? = null,
    /** The content's scroll (a sheet that shows different views keeps one per view). */
    scroll: androidx.compose.foundation.ScrollState? = null,
    /**
     * The sheet pinned to this height, its content's own (see [DockSheet]): the content then lays itself out in it –
     * no scrolling column around it.
     */
    pinned: androidx.compose.ui.unit.Dp? = null,
    /** In place of the title and [top]: the sheet's own, lower head (the caption style: its tabs and Done on one row). */
    head: (@Composable ColumnScope.(close: () -> Unit) -> Unit)? = null,
    onClosing: () -> Unit = {},
    /** A phone held sideways: over the timeline on the right, from [timelineLeft] (see [DockSheet]). */
    overTimeline: Boolean = false,
    timelineLeft: Float? = null,
    placement: Placement? = null,
    panel: CaptionPanel? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    DockSheet(tag, onDismiss, canClose, tall, low, pinned, onClosing, overTimeline, timelineLeft, placement, panel) { close ->
        // a low screen (landscape): everything scrolls as one – the tabs and the button kept in view would leave the
        // content a sliver, and with the keyboard up the field being typed in no room at all
        val compact = tall && LocalConfiguration.current.screenHeightDp < COMPACT_SHEET_HEIGHT
        val ownScroll = rememberScrollState()
        val sc = scroll ?: ownScroll
        Box(Modifier.fillMaxWidth().then(if (tall) Modifier.weight(1f) else Modifier).upwardStaysInside()) {
            if (compact) Column(Modifier.fillMaxSize().verticalScroll(sc)) {
                if (head != null) head(close) else { SheetHeader(title) { close() }; top?.invoke(this) }
                content()
                bottom?.invoke(this)
                Spacer(Modifier.height(16.dp))
            } else Column((if (tall) Modifier.fillMaxHeight() else Modifier).fillMaxWidth()) {
                if (head != null) head(close) else { SheetHeader(title) { close() }; top?.invoke(this) }
                if (pinned != null) Column(if (tall) Modifier.weight(1f) else Modifier) { content() }
                else Column(if (tall) Modifier.weight(1f).verticalScroll(sc) else Modifier) {
                    content()
                    Spacer(Modifier.height(24.dp))
                }
                bottom?.invoke(this)
            }
            // a message (an action refused, an error) shows here, over the sheet – not behind it
            MessageHost(Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
        }
    }
}

/** A voice-over: the timeline plays from the playhead while it records; the sheet stays low so the picture shows. */
@Composable
internal fun VoiceSheet(vo: VoiceOverUi, editor: EditorState? = null, onDismiss: () -> Unit) {
    // (closable during the countdown – which closing calls off – not while it records: Stop places the take, R05)
    AddSheet(stringResource(R.string.panels_voice_over), "voiceSheet", { if (vo.phase > 0) vo.onStop(); onDismiss() }, canClose = { vo.phase >= 0 }, tall = false,
        placement = editor?.let { Placement(it, PanelTask.VOICE, audioIndex = vo.track, recording = vo.phase != 0, voice = vo) }) {
        // Countdown and recording keep the height measured before starting. Long lists of
        // recovered takes scroll instead of pushing the start/stop control off the screen.
        val density = androidx.compose.ui.platform.LocalDensity.current
        val config = LocalConfiguration.current
        val max = (config.screenHeightDp.dp * 0.44f).coerceAtLeast(116.dp)
        var idleHeight by remember(config.screenHeightDp, config.screenWidthDp) { mutableStateOf(0) }
        val fixed = if (vo.phase != 0 && idleHeight > 0) Modifier.height(with(density) { idleHeight.toDp() }) else Modifier
        val scroll = rememberScrollState()
        androidx.compose.runtime.LaunchedEffect(vo.phase) { if (vo.phase != 0) scroll.scrollTo(0) }
        Column(fixed.heightIn(max = max).onSizeChanged { if (vo.phase == 0) idleHeight = it.height }
            .verticalScroll(scroll)) { VoiceOverCard(vo) }
    }
}

/**
 * A title: its text first, then its look and how it comes in, added at the playhead (the button always in view);
 * the titles already on the timeline in a tab of their own.
 */
@Composable
internal fun TitleSheet(state: EditorState, onDismiss: () -> Unit) {
    val backend = state.props ?: return
    var tab by remember { mutableStateOf(0) }
    var timing by remember { mutableStateOf(false) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    val list = tab == 1 && state.clips.any { it.kind == ClipKind.TITLE }
    AddSheet(
        stringResource(if (state.simple) R.string.simple_text else R.string.design_add_title), "titleSheet", onDismiss, low = timing && !list,
        placement = if (timing && !list) Placement(state, PanelTask.TITLE) else null,
        top = {
            // simple mode: captions from the speech are text too (the mockup's Text sheet) – the captions sheet
            if (state.simple && !timing) SimpleCaptionsEntry { onDismiss(); state.onAddAction?.invoke(AddAction.CAPTIONS) }
            if (!timing || list) TitleTabs(state, tab) { tab = it; timing = false }
        },
        bottom = if (list) null else ({
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PlacementToggle(timing) { focus.clearFocus(); timing = !timing }
                Box(Modifier.weight(1f)) {
                    if (state.simple) SimpleTitleAddButton(state, backend, onDismiss) else TitleAddButton(state, backend, onDismiss)
                }
            }
        }),
    ) {
        // simple mode: the mockup's text, style cards and length (SimpleText.kt)
        if (list) TitlesOnTimeline(state, onDismiss) else if (state.simple) SimpleTitleNew(state, timing) else TitleNew(state, timing)
    }
}

/** Simple mode's way from Text to captions made from what is said (the captions sheet, as advanced mode's Captions). */
@Composable
private fun SimpleCaptionsEntry(onClick: () -> Unit) {
    val haptics = rememberHaptics()
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp).clip(RoundedCornerShape(16.dp))
            .border(1.dp, K.Outline.copy(alpha = 0.5f), RoundedCornerShape(16.dp))
            .clickable(role = Role.Button) { haptics.press(); onClick() }.padding(12.dp).testTag("simple:captions"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Ic.Subs, null, tint = K.PrimarySoft, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.simple_captions_from_speech), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.simple_captions_hint), color = K.OnSurfaceVar, fontSize = 12.sp)
        }
    }
}

/**
 * Captions, in three parts: made from the speech, written by hand (or a file imported), and those in the project
 * (their track, style and list). Writing has its add button below, always in view.
 */
@Composable
internal fun CaptionsSheet(state: EditorState, onDismiss: () -> Unit) {
    val backend = state.props ?: return
    val write = state.captionWrite
    val panel = state.captionPanel
    // (back from Write: the part it was opened from, its search and scroll as they were left)
    var part by remember { mutableStateOf(write.openSheet() ?: firstCaptionsPart(state)) }
    // over the editor the Write tab is Write itself, over the timeline with the picture in view; where the edit page isn't
    // under the sheet, the sheet writes on its own
    val hosted = LocalPlacementHost.current
    val go: (CaptionsPart) -> Unit = { p ->
        if (p == CaptionsPart.WRITE && hosted) {
            openCaptionWriteHere(state, part)
            onDismiss()
        } else {
            panel.turn(part, p)
            part = p
        }
    }
    androidx.compose.runtime.SideEffect { panel.part = part }
    // (Write's own way in is run by the edit page it lies in)
    androidx.compose.runtime.LaunchedEffect(panel, panel.turns) { if (!panel.joined) panel.run() }
    // the style shows in the picture's captions: the sheet is as high as the style's controls only, with a low head (its
    // tabs and Done on one row), and the picture fits itself into the room above it – a portrait picture's captions,
    // at its bottom, were under the sheet
    val style = part == CaptionsPart.STYLE && backend.captionTracks.isNotEmpty()
    // (a low screen: the sheet takes all of it, as every tall sheet there – nothing to fit the picture above)
    val lowScreen = LocalConfiguration.current.screenHeightDp < COMPACT_SHEET_HEIGHT
    // (higher where it would else lie over a part of the timeline's ruler, see [stylePlace])
    val styleHigh = if (style) state.stylePlace?.invoke()?.sheet ?: CAPTION_STYLE_SHEET else null
    val pin = styleHigh.takeIf { !lowScreen }
    androidx.compose.runtime.DisposableEffect(pin) {
        if (pin != null) state.pinnedSheet = pin.value
        onDispose { state.pinnedSheet = null }
    }
    // a phone held sideways: the style lies over the timeline on the right – over the picture on the left, where the
    // other parts lie, what it changes couldn't be seen
    val sideways = LocalConfiguration.current.let { it.screenWidthDp > it.screenHeightDp }
    val over = (style || part == CaptionsPart.WRITE) && sideways
    androidx.compose.runtime.DisposableEffect(over) {
        state.sheetOverTimeline = over
        onDispose { state.sheetOverTimeline = false }
    }
    AddSheet(
        stringResource(R.string.design_add_captions), "captionsSheet", onDismiss,
        // (no captions to style yet: the smaller state, as before)
        low = part == CaptionsPart.WRITE || (part == CaptionsPart.STYLE && !style),
        placement = if (part == CaptionsPart.WRITE) Placement(state, PanelTask.CAPTION,
            captionTrack = captionEditTrack(state, backend.captionTracks)) else null,
        top = { CaptionTabs(state, part, go) },
        scroll = write.scroll(part),
        bottom = if (part == CaptionsPart.WRITE) ({ CaptionWriteButton(state, backend) }) else null,
        pinned = styleHigh,
        // (the same row of tabs over every part, as over Write: only what is under it changes)
        head = if (style || !lowScreen) ({ close -> CaptionStyleHead(part, go, close) }) else null,
        // (the picture goes back to its height as the sheet starts to leave, not after it has gone)
        onClosing = { state.pinnedSheet = null; state.sheetOverTimeline = false },
        overTimeline = over, timelineLeft = if (over) state.timelineLeftPx else null,
        panel = panel,
    ) {
        Column(Modifier.fillMaxWidth().turning(panel)) { CaptionsPartContent(state, backend, part, go, onDismiss) }
    }
}
