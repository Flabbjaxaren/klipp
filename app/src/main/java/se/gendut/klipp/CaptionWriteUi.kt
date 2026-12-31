package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.gestures.BringIntoViewSpec
import androidx.compose.foundation.gestures.LocalBringIntoViewSpec
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.scrollable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.PopupProperties
import kotlinx.coroutines.flow.first

/**
 * Keeps Write in step with the editor: another project starts it over, a clip selected closes it, and a caption that
 * goes away under it (its making undone) leaves Write open on the gap – with the way back it had.
 */
@Composable
internal fun CaptionWriteKeeper(state: EditorState, project: Any?) {
    val w = state.captionWrite
    val ctx = LocalContext.current
    SideEffect { w.seconds = { AppPrefs.captionSeconds(ctx) } }
    state.captionPreview?.let { preview ->
        val current = state.captionToPlay()
        LaunchedEffect(preview, current?.id, project) {
            if (state.captionPreview === preview && (current?.id != preview.id || project != preview.project)) state.playing = false
        }
    }
    LaunchedEffect(project, state.selected, state.selectedCaption, state.editingCaption) {
        if (w.showProject(state, project)) { state.editingCaption = false; return@LaunchedEffect }
        val none = state.selectedCaption == null
        if (state.editingCaption) {
            if (none && (!w.empty || state.selected != null)) { state.editingCaption = false; if (state.selected != null) w.open = false }
            return@LaunchedEffect
        }
        if (!w.open) return@LaunchedEffect
        // turned off by the project being read anew, not by the user
        val gone = w.shown?.let { id -> state.captions.none { it.id == id } } ?: false
        when {
            !none || state.selected != null -> w.open = false
            w.empty -> state.editingCaption = true
            gone -> showGapInWrite(state)
            else -> w.open = false
        }
    }

}

private object NotSeen

/** What [now] gives – and while Write is [leaving], what it gave last. */
@Composable
private inline fun <T> kept(leaving: Boolean, now: @Composable () -> T): T {
    val last = remember { arrayOf<Any?>(NotSeen) }
    if (!leaving || last[0] === NotSeen) last[0] = now()
    @Suppress("UNCHECKED_CAST")
    return last[0] as T
}

/**
 * Write, over the timeline: the caption's text and its times, a new line being typed, or the gap the playhead stands in.
 * Its height is the page's, whatever it shows; the timeline is always at its foot where there is room.
 *
 * Closed, it slides out as it was: whatever is let go of or changed meanwhile (the selection, the new line, the keyboard's
 * way) neither moves nor changes anything in it.
 */
@Composable
fun CaptionInspector(state: EditorState) {
    val backend = state.props ?: return
    val w = state.captionWrite
    val leaving = state.captionWriteLeaving
    val c = kept(leaving) { state.selectedCaption?.let { id -> state.captions.firstOrNull { it.id == id } } }
    if (w.importing != null && w.importing == captionWriteTrack(state)) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            androidx.compose.material3.CircularProgressIndicator(color = K.Primary)
        }
        return
    }
    val typing = remember(c?.id) { CaptionTyping().also { it.startAt = w.cursorAtStart } }
    androidx.compose.runtime.SideEffect { w.cursorAtStart = null }
    val focus = LocalFocusManager.current
    SideEffect {
        typing.end = { w.switchRequest = null; typing.flush(); typing.leave(focus) }
        // Never split the old text after a refused save, or let Cancel restore a pre-merge value.
        typing.commit = { action ->
            if (!typing.busy && c != null) {
                val sameProject = state.captionEditGuard(backend)
                val expected = typing.current()?.trim().orEmpty().ifBlank { c.text.trim() }
                typing.busy = true
                typing.end()
                backend.afterCaptionEdits {
                    if (sameProject() && state.editingCaption && state.selectedCaption == c.id &&
                        state.captions.any { it.id == c.id && it.text.trim() == expected && it.start == c.start && it.end == c.end }) {
                        action()
                        backend.afterCaptionEdits { typing.busy = false }
                    } else typing.busy = false
                }
            }
        }
    }
    // On its way out: a space typed last is saved now, once, and not as the panel is cleared away; no key reaches the text.
    LaunchedEffect(leaving) { if (leaving) { typing.flush(); focus.clearFocus() } }
    // The IME can move the picker to another row or remove it while the name is being typed.
    // Keep both the dialog and its editable value above those branches, scoped to this project.
    fun rename(id: Long) {
        backend.captionTracks.find { it.id == id }?.let { w.rename = CaptionRename(w.project, id, it.name) }
    }
    CaptionRenameHost(state, backend, fromList = false)
    // What Write is laid out for. On its way out it stays as it was, with the keyboard's room or without.
    val motion = state.writeMotion
    val open = state.captionWriteShown
    val lastRoom = remember { arrayOf(motion.room) }
    val roomNow = if (open) motion.room else lastRoom[0]
    SideEffect { lastRoom[0] = roomNow }
    val keys = roomNow.typing
    // Its parts go with the keyboard only while Write is open in portrait; elsewhere they are where they will stand.
    // (read in layout only)
    val follows = kept(leaving) { open && motion.on }
    // (closed with the keyboard still on its way, its parts stay where they were laid out last)
    val lastWay = remember { FloatArray(1) }
    val lastPlace = remember { IntArray(2) }
    val way: () -> Float = remember(state, motion, follows, keys) { {
        if (!state.captionWriteLeaving) lastWay[0] = if (follows) motion.fraction() else if (keys) 1f else 0f
        lastWay[0]
    } }
    BoxWithConstraints(Modifier.fillMaxSize().background(K.Bg).testTag("captionInspector")) {
        val draft = kept(leaving) { w.draft }
        val track = c?.track ?: if (draft != null) w.track else captionEditTrack(state, backend.captionTracks)
        val ready = c == null || typing.current()?.trim().let { it == null || it == c.text.trim() }
        androidx.compose.runtime.DisposableEffect(w, c?.id, ready, typing.busy) {
            w.unfinished = c?.id?.takeIf { !ready || typing.busy }
            onDispose { w.unfinished = null }
        }
        // The keyboard has been up on this text, and the text hasn't been through the engine since: as the keyboard goes it
        // is saved, and Write is laid out as saved from the first frame – not once more when the engine has answered.
        // One token for each time the keyboard is up: the engine's answer is to that time alone. A late one, come when the
        // keyboard has been up again, would else take the new text for unsaved – and leave it unsaved.
        var handed by remember(c?.id) { mutableStateOf<Any?>(null) }
        LaunchedEffect(keys, c?.id) {
            if (keys) { handed = Any(); return@LaunchedEffect }
            val mine = handed ?: return@LaunchedEffect
            // (refused by the engine it is unsaved, and shown so)
            fun answered(token: Any) = backend.afterCaptionEdits { if (handed === token) handed = null }
            if (typing.busy || c == null) { answered(mine); return@LaunchedEffect }
            if (!ready) typing.flush()
            // (the field keeps the focus: should the keyboard turn round, Cancel goes back to what was saved here)
            typing.begin()
            typing.wanted = false
            val left = typing.current()
            answered(mine)
            // The field is let go of here alone, whether Done, Cancel or Back put the keyboard away, and not before it is
            // wholly down. Up again before that, this is called off with the effect.
            snapshotFlow { motion.away }.first { it }
            if (typing.busy) return@LaunchedEffect
            // (what the keyboard still sent on its way out)
            if (typing.current() != left) {
                val late = Any()
                handed = late
                typing.flush()
                answered(late)
            }
            if (!typing.wanted) typing.leave(focus)
        }
        val unsaved = !keys && !ready && handed == null
        val place = remember(state, backend, c?.id, track, typing, typing.busy, keys, ready, draft, w.asking, w.choosing) {
            Placement(state, PanelTask.CAPTION, captionTrack = track,
                captionEditing = !keys && ready && !typing.busy && draft == null && !w.asking && !w.choosing,
                flushCaption = { typing.end() },
                onCaptionHold = { id ->
                    // (a text that can be saved is saved first: the menu is the same whether something has been typed or not)
                    if (keys && !ready && c != null) leaveTypedCaption(state, backend, typing, c.id) { holdCaption(state, id, saved = true) }
                    else if (!typing.busy) holdCaption(state, id)
                },
                onCaptionTap = when {
                    !keys || w.asking || w.choosing -> null
                    c != null -> ({ id -> switchTypedCaption(state, backend, typing, c.id, id) })
                    w.draft != null -> ({ id -> leaveCaptionDraft(state, id) })
                    else -> null
                },
                onGapTwice = if (w.asking || w.choosing) null else ({ at, touched ->
                    when {
                        c != null && (keys || !ready) -> leaveTypedCaption(state, backend, typing, c.id) { writeInGap(state, it.track, at, touched) }
                        w.empty && w.draft != null -> leaveDraftForGap(state, at, touched)
                        !typing.busy && !w.saving -> writeInGap(state, track, at, touched)
                        else -> {}
                    }
                }))
        }
        val drafting = c == null && w.empty && draft != null
        // A double tap chooses the destination immediately. The IME still owns the
        // geometry and save cycle. A held focus on dismissal must not reopen editing.
        val entering = kept(leaving) { c != null && w.enteringText == c.id }
        // An IME can reverse halfway. Do not insert the tabs or track picker mid-gesture.
        val released = w.keyboard == null && !typing.focused
        val moving = kept(leaving) { follows && motion.moving }
        if (entering && !leaving && !motion.moving && (keys || released)) SideEffect { w.enteringText = null }
        // The head changes halfway, faded out. Until then the one that is leaving isn't pressed: its keys mean something else.
        val headTurns = follows && c != null && !entering && !unsaved
        val typingHead = kept(leaving) { if (c == null) drafting else unsaved || entering || if (follows) motion.headTyped else keys }
        val headLeaves = headTurns && typingHead != keys
        val density = androidx.compose.ui.platform.LocalDensity.current
        val scale = density.fontScale
        // Both layouts are known whichever one is on its way: Write as it stands without the keyboard, and with it. The
        // parts go from one to the other in layout (see WriteMotion).
        val gained = kept(leaving) { if (follows) motion.gained else 0 }
        val whole = constraints.maxHeight
        fun dp(px: Int) = with(density) { px.coerceAtLeast(0).toDp().value }
        // ---- without the keyboard (undo and redo lie over the page's corner, on the timeline's empty part)
        val bar = LocalBarSpace.current.value
        val restPanel = if (keys) whole - gained else whole
        val restHeight = dp(restPanel)
        val restTyping = unsaved || drafting
        // the track, always said and changed in the same place (while a caption's text is typed its room is the text's)
        val choosable = kept(leaving) { if (c != null) !unsaved && !motion.directEntry else w.empty }
        val compact = !restTyping && compactWrite(maxWidth.value, restHeight - bar, scale, state.simple)
        val inline = compact && !state.simple && maxWidth.value >= WRITE_INLINE_WIDTH
        val trackRow = when { !choosable || inline -> 0f; !state.simple -> WRITE_TRACK; backend.captionTracks.size > 1 -> WRITE_TRACK_NAME; else -> 0f }
        val restHead = if (compact || restTyping) WRITE_HEAD_TYPING else WRITE_HEAD
        val rest = if (compact) compactSizes(restHeight, bar, trackRow)
            else writeSizes(restHeight, bar, restHead, trackRow, density)
        val textRest = rest.text.let { if (scale > WRITE_LARGE_TEXT) maxOf(it, WRITE_TEXT_MIN * scale) else it }.dp
        // ---- with it (the page goes on under the keyboard: what is left over it is the panel's)
        val docked = kept(leaving) { if (follows) motion.docked else roomNow.keys }
        val typedPanel = (if (keys) whole else whole + gained) - docked
        // The timeline is one and the same, with the same rows, wherever it stands: only its place changes, and what it has
        // no room for over the keys is under them. Made anew, or its rows given another height, it leapt on the last frame.
        // The text's least room goes before it: on a very low screen it begins further down, and is scrolled up.
        fun px(v: Float) = with(density) { v.dp.roundToPx() }
        // (with large text the head and the track's row are higher too, and are counted in: else they took the text's room)
        val leastBody = px(restBody(trackRow, scale, state.simple))
        val restPx = px(rest.strip)
        val restSeen = stripSeen(restPanel, px(restHeadSeen(restHead, restTyping, scale)), leastBody, restPx)
        val restHidden = restPx - restSeen
        val typedStrip = typedRows(dp(typedPanel), rest)
        val typedPx = px(typedStrip)
        // (over a floating keyboard it stands as without one)
        val floats = follows && keys && roomNow.keys == 0
        val typed = if (floats) typedLayout(dp(whole), dp(restSeen), scale, if (drafting) trackRow else 0f)
            else typedLayout(dp(typedPanel), typedStrip, scale, if (drafting) trackRow else 0f)
        // Whole over the keys, or all of it under them until it is scrolled up: never a part of a row.
        val typedSeen = if (typed.strip) typedPx else 0
        val typedHidden = if (floats) restHidden else typedPx - typedSeen
        // (undo and redo go with it, see WriteMotion.footLift)
        SideEffect { if (open && follows) motion.strip = StripSeen(restSeen, typedSeen) }
        // The parts there is no room for go with the keyboard, and aren't there once it is up.
        val settled = keys && !moving
        // Keep the position below the field clear of a tall keyboard without shrinking the letters.
        val tight = scale > WRITE_LARGE_TEXT && !typed.strip
        val text = remember(textRest, way, typed, keys, tight) { WriteTextRoom(textRest, typed.field.dp, !keys || typed.word, tight, way) }
        // The text typed where the timeline has no room over the keys: it stands right under the head, see WriteParts.
        val home: Any? = if (keys && !typed.strip) c?.id ?: draft else null
        val count = kept(leaving) { remember(state.captions, c, draft, w.track, drafting, keys, moving, scale, way, typed.count) {
            val at = if (c != null) captionPosition(state.captions, c) else draft?.takeIf { drafting }?.let { captionPosition(state.captions, w.track, it) }
            // (a new line has it from the start: its keyboard is on the way. Over the keys it is seen only where it is whole;
            // the arrows in the head go by it all the same, and say it)
            val room = typed.count || drafting && !keys
            at?.let { WriteCount(it, keys || drafting, (keys || drafting || moving) && room, scale > WRITE_LARGE_TEXT, if (drafting) ({ 1f }) else way) }
        } }
        val wide = maxWidth.value >= WRITE_PLUS_WIDTH
        WriteParts(
            // how far over the page's foot the timeline begins, and how much of the page there is left to come
            over = {
                if (!state.captionWriteLeaving) lastPlace[0] =
                    if (follows) writeStripOver(motion.covered(), docked, typedSeen, restSeen, motion.fraction())
                    else if (keys) roomNow.keys + typedSeen else restSeen
                lastPlace[0]
            },
            left = {
                if (!state.captionWriteLeaving) lastPlace[1] = if (follows) motion.rest() else 0
                lastPlace[1]
            },
            hidden = { between(restHidden, typedHidden, way()) },
            low = restHidden > 0 || typedHidden > 0,
            rows = if (typed.strip || floats) 0 else typedPx, way = way,
            home = home, settled = settled,
            head = {
                Box(Modifier.graphicsLayer { alpha = if (headTurns) motion.headSeen(way()) else 1f }.then(if (headLeaves) Modifier.untouched() else Modifier)) { when {
                    c != null && typingHead -> TypingHead(state, c, backend, typing, count?.at, wide, keys, if (keys) typed else null,
                        if (compact || unsaved) WRITE_HEAD_TYPING else WRITE_HEAD, way)
                    c != null || w.empty && draft == null -> WriteHead(stringResource(R.string.caption_write_title), compact = compact, way = way.takeIf { c != null }) {
                        if (inline && !typing.busy) CaptionTrackChip(state, backend, backend.captionTracks, track,
                            Modifier.weight(1.35f), stringResource(R.string.captiontracks_edit), tall = true, onRename = { rename(it) })
                        PlusKey(state)
                        MoreKey(state, c, backend, typing, compact)
                        DoneKey(state)
                    }
                    w.empty -> DraftHead(state, leaving, backend, typing, count?.at, wide, keys, if (keys) typed else null)
                    else -> WriteHead(stringResource(R.string.captionui_caption)) { DoneKey(state) }
                } }
            },
            // (at the ordinary text size, with the picture leaving WRITE_PANEL_MIN, all of it fits: nothing scrolls)
            body = {
                // (it steps aside for a caption's text as the page's rows do, and isn't there once it is away)
                val steps = c != null || drafting && !typed.track
                if (choosable && !inline && !(steps && settled)) Box(if (steps) Modifier.stepAside(way) else Modifier) {
                    WriteTrack(state, backend, track, stringResource(if (c != null) R.string.captiontracks_edit else R.string.captiontracks_target), !typing.busy) { rename(it) }
                }
                when {
                    c != null -> {
                        CaptionTextField(c, backend, fresh = state.freshCaption == c.id, onFresh = { state.freshCaption = null }, typing = typing,
                            keyboard = w.keyboard == c.id, onKeyboard = { w.keyboard = null }, room = text, count = count,
                            inProject = { state.captions.firstOrNull { it.id == c.id }?.text })
                        CaptionTimes(state, c, backend, typing, compact, keys, typed, settled, way)
                    }
                    drafting && draft != null -> DraftBody(state, draft, leaving, text, count, typed, settled, way)
                    w.empty -> GapBody(state, backend, textRest, compact)
                    else -> Text(stringResource(R.string.captionui_select_caption), color = K.OnSurfaceVar, fontSize = 14.sp, modifier = Modifier.padding(16.dp))
                }
            },
            strip = { m ->
                androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides rest.ground.dp) {
                    WriteStrip(state, backend, place, c, typing, m.fillMaxWidth().height(rest.strip.dp))
                }
            },
        )
    }
    if (w.asking) UnsavedDialog(state)
}

/**
 * Write's three parts: the head, what is under it, and the timeline at the foot. The timeline goes with the keyboard, both
 * ways, and what is between always ends where it begins. All of it is placed in layout: nothing is composed for the way.
 *
 * What the timeline lacks room for, [hidden] px of it, is room to scroll at the end of what is between: scrolled there, the
 * timeline follows it up. Where there is such a part ([low]) the head scrolls too: the timeline can then fill all there is
 * under it, and takes the touches there itself. Where not even that is enough for its [rows] over the keyboard it goes on
 * over the head's foot until they are whole, see [stripTop] ([way]: how far the layout is on its way to the keyboard's).
 *
 * [home]: the text being typed where the timeline has no room over the keys (null: none, or there is room). Its field is
 * the first of what is between, so its place is the scroll's very start. It is put there as the keyboard begins to come,
 * when the layout has [settled], and for each new text – to that place, not "into view": as the text took the focus it was
 * brought into view at the height it has without the keyboard, and when it then shrank on the way the scroll was left
 * past its end. Until the layout has settled nothing is brought into view, therefore; after that the scroll is the user's.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun WriteParts(
    over: () -> Int, left: () -> Int, hidden: () -> Int, low: Boolean, rows: Int, way: () -> Float, home: Any?, settled: Boolean,
    head: @Composable () -> Unit, body: @Composable ColumnScope.() -> Unit, strip: @Composable (Modifier) -> Unit,
) {
    val scroll = rememberScrollState()
    LaunchedEffect(home, settled) {
        if (home == null) return@LaunchedEffect
        // (settled: at once, and always – it also ends a scroll that is still on its way somewhere else)
        if (settled) scroll.scrollTo(0) else if (scroll.value != 0) scroll.animateScrollTo(0)
    }
    val usual = LocalBringIntoViewSpec.current
    Layout(content = {
        Box(Modifier.layoutId("head").scrollable(scroll, Orientation.Vertical, enabled = low, reverseDirection = true)) { head() }
        androidx.compose.runtime.CompositionLocalProvider(LocalBringIntoViewSpec provides if (home != null && !settled) StaysPut else usual) {
            Column(Modifier.layoutId("body").verticalScroll(scroll).roomUnder(hidden)) { body() }
        }
        strip(Modifier.layoutId("strip"))
    }, modifier = Modifier.fillMaxSize()) { parts, c ->
        val wide = Constraints(minWidth = c.maxWidth, maxWidth = c.maxWidth)
        val top = parts.first { it.layoutId == "head" }.measure(wide)
        val foot = parts.first { it.layoutId == "strip" }.measure(wide)
        // (the panel is as high as it will be; the page's foot is still on its way there)
        val at = c.maxHeight - left() - over()
        val middle = parts.first { it.layoutId == "body" }.measure(Constraints.fixed(c.maxWidth, (at - top.height).coerceAtLeast(0)))
        layout(c.maxWidth, c.maxHeight) {
            top.place(0, 0)
            middle.place(0, top.height)
            val lift = stripLift(scroll.value, scroll.maxValue, hidden())
            foot.place(0, stripTop(at, lift, top.height, rows, WRITE_HEAD_LEFT.dp.roundToPx(), way()))
        }
    }
}

/** Nothing is scrolled for what asks to be brought into view. */
@OptIn(ExperimentalFoundationApi::class)
private object StaysPut : BringIntoViewSpec {
    override fun calculateScrollDistance(offset: Float, size: Float, containerSize: Float): Float = 0f
}

// ---------------------------------------------------------------- the head

/**
 * The track Write is on, as a chip after what it is for ([label]). Simple mode has no choice (it edits the visible
 * track): with several tracks the name is said, no more.
 */
@Composable
private fun WriteTrack(state: EditorState, backend: PropsBackend, track: Long?, label: String, enabled: Boolean, onRename: (Long) -> Unit) {
    val tracks = backend.captionTracks
    if (state.simple) {
        if (tracks.size > 1) tracks.firstOrNull { it.id == track }?.let {
            Text(it.name, color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.heightIn(min = WRITE_TRACK_NAME.dp).padding(horizontal = 20.dp).testTag("captionWriteTrackName"))
        }
        return
    }
    Row(Modifier.fillMaxWidth().heightIn(min = WRITE_TRACK.dp).padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        // (away only while a change is on its way: the row keeps its height)
        if (enabled) {
            // (the chip says it too)
            Text(label, color = K.OnSurfaceVar, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false).clearAndSetSemantics {})
            CaptionTrackChip(state, backend, tracks, track, Modifier.weight(1.4f, fill = false), label, onRename = onRename)
        }
    }
}

/** Write's timeline, and over it the menu of the caption held there. */
@Composable
private fun WriteStrip(state: EditorState, backend: PropsBackend, place: Placement, c: UiCaption?, typing: CaptionTyping, modifier: Modifier) {
    val w = state.captionWrite
    Box(modifier) {
        PlacementStrip(place, Modifier.fillMaxSize())
        val held = w.menu?.let { id -> state.captions.firstOrNull { it.id == id } }
        LaunchedEffect(w.menu, held == null) { if (held == null) w.menu = null }
        if (held != null) DropdownMenu(true, { w.menu = null }, containerColor = K.SurfaceHighest,
            // (over the keyboard it leaves the focus where it is, or the keyboard would go)
            properties = PopupProperties(focusable = !state.typingInPanel),
            modifier = Modifier.widthIn(min = 260.dp, max = 340.dp).testTag("captionHoldMenu")) {
            // (which one it is about: it need not be the one shown above)
            Column(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) {
                Text(held.text.replace('\n', ' '), color = K.OnSurface, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("captionHoldText"))
                Text(formatTc(held.start) + " – " + formatTc(held.end), color = K.OnSurfaceVar, fontSize = 12.sp)
            }
            CaptionMenu(state, held, c, backend, typing) { w.menu = null }
        }
    }
}

@Composable
private fun WriteHead(title: String, compact: Boolean = false,
                      /** Its least height without the keyboard, and the way to the one with it (null: it has only the one). */
                      least: Float = if (compact) WRITE_HEAD_TYPING else WRITE_HEAD, way: (() -> Float)? = null,
                      keys: @Composable RowScope.() -> Unit) {
    Row(Modifier.fillMaxWidth().then(if (way != null) Modifier.leastBetween(least.dp, WRITE_HEAD_TYPING.dp, way) else Modifier.heightIn(min = least.dp)).padding(start = 20.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Column(Modifier.weight(1f)) {
            Text(title, color = K.OnSurface, fontSize = if (compact) 21.sp else 28.sp, lineHeight = 34.sp, fontFamily = Type.Heavy, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        keys()
    }
}

/** A key in the head: [accent] = the main one, [icon] = shown instead of the [label], which is then said. */
@Composable
private fun HeadKey(label: String, tag: String, enabled: Boolean = true, accent: Boolean = false, icon: ImageVector? = null, onClick: () -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val bg = if (accent && enabled) K.Primary else K.SurfaceHighest
    val fg = when { !enabled -> K.OnSurfaceVar.copy(alpha = 0.5f); accent -> K.OnPrimary; else -> K.OnSurface }
    Box(
        Modifier.pressPop(src, 0.9f).heightIn(min = 48.dp).clip(RoundedCornerShape(24.dp)).background(bg)
            .clickable(interactionSource = src, indication = null, enabled = enabled, role = Role.Button) { haptics.tick(); onClick() }
            .padding(horizontal = 14.dp).testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) Icon(icon, label, tint = fg, modifier = Modifier.size(24.dp))
        else Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

/** Done with the captions: to the timeline, also when Write was opened from the captions sheet (Back and the tabs go there). */
@Composable
private fun DoneKey(state: EditorState) = HeadKey(stringResource(R.string.properties_done), "sheet:done") { closeCaptionWrite(state, toTimeline = true) }

/** Plus, with the choice of Before and After under it where the playhead has no room. */
@Composable
private fun PlusKey(state: EditorState) {
    val w = state.captionWrite
    Box {
        RoundIcon(Ic.Plus, stringResource(R.string.caption_write_new), tint = K.PrimarySoft,
            modifier = Modifier.clip(CircleShape).background(K.PrimaryContainer).testTag("captionWritePlus")) { captionPlus(state) }
        DropdownMenu(w.choosing, { w.choosing = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 260.dp)) {
            val track = captionWriteTrack(state)
            val p = captionPlaces(state.captions, track, state.playhead, w.seconds())
            Text(stringResource(R.string.caption_write_occupied), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            PlaceChoices(p) { startCaptionDraft(state, it, track) }
        }
    }
}

/** Before and After, each with its times – or that there is no room there. */
@Composable
internal fun ColumnScope.PlaceChoices(p: CaptionPlaces, onPick: (CaptionSlot) -> Unit) {
    val before = p.before
    val after = p.after
    MenuRow(Ic.KfPrev, stringResource(R.string.caption_write_before), placeTimes(before), "captionPlaceBefore", before != null) { before?.let(onPick) }
    MenuRow(Ic.KfNext, stringResource(R.string.caption_write_after), placeTimes(after), "captionPlaceAfter", after != null) { after?.let(onPick) }
}

@Composable
private fun placeTimes(s: CaptionSlot?): String =
    if (s == null) stringResource(R.string.caption_write_no_room_there) else formatTc(s.start) + " – " + formatTc(s.end)

/**
 * What more can be done with the caption shown, and how Write's gestures work (in a gap, that alone). While a text is typed
 * it begins with what had no room over the [keys]: [add] = plus, [typed] = what is seen there (null: nothing is missing).
 */
@Composable
private fun MoreKey(state: EditorState, c: UiCaption?, backend: PropsBackend, typing: CaptionTyping, compact: Boolean,
                    keys: Boolean = false, typed: TypedLayout? = null, addOn: Boolean = true, add: (() -> Unit)? = null) {
    var open by remember { mutableStateOf(false) }
    // (the menu over the keys doesn't take the focus, which would put the keyboard away: the touch that closes it goes
    // through to what is under it, and on this very key it would open it again)
    var cursor by remember(c?.id) { mutableStateOf<TextFieldValue?>(null) }
    var closed by remember { mutableStateOf<Long?>(null) }
    val toaster = LocalToaster.current
    Box {
        RoundIcon(Ic.More, stringResource(R.string.caption_write_more),
            modifier = Modifier.clip(CircleShape).background(K.SurfaceHighest).testTag("captionWriteMore")) {
            cursor = typing.cursor()
            open = closed?.let { android.os.SystemClock.uptimeMillis() - it > MENU_SAME_TOUCH_MS } ?: true
            closed = null
        }
        DropdownMenu(open, { open = false; if (keys) closed = android.os.SystemClock.uptimeMillis() }, containerColor = K.SurfaceHighest,
            properties = PopupProperties(focusable = !keys), modifier = Modifier.widthIn(min = 260.dp, max = 340.dp)) {
            if (add != null) MenuRow(Ic.Plus, stringResource(R.string.caption_write_new_after), null, "captionMenuNew", addOn) { open = false; add() }
            if (keys && c != null) MenuRow(Ic.Razor, stringResource(R.string.caption_caret_split), null,
                "captionSplitCursor", !typing.busy) {
                open = false
                splitAtCursor(state, backend, typing, c.id, cursor)
            }
            if (typed?.tools == false && c != null) {
                val start = captionEdgeTo(c, state.captions, state.playhead, inEdge = true, minLen = FRAME)
                val end = captionEdgeTo(c, state.captions, state.playhead, inEdge = false, minLen = FRAME)
                val why = captionKeysWhy(c, start.problem, end.problem)?.takeIf { it != R.string.capgesture_split_word }?.let { stringResource(it) }
                MenuRow(Ic.MarkIn, stringResource(R.string.captionui_set_start), if (start.ok) formatTc(state.playhead) else why ?: formatTc(c.start), "captionMenuSetStart", start.ok) {
                    open = false; typing.commit { backend.trimCaption(c.id, true, start.dt) }
                }
                MenuRow(Ic.MarkOut, stringResource(R.string.captionui_set_end), if (end.ok) formatTc(state.playhead) else why ?: formatTc(c.end), "captionMenuSetEnd", end.ok) {
                    open = false; typing.commit { backend.trimCaption(c.id, false, end.dt) }
                }
            }
            if (typed?.strip == false) MenuRow(Ic.Magnet, stringResource(R.string.app_magnetic_snapping),
                stringResource(if (state.writeMagnet) R.string.titleui_on else R.string.titleui_off), "captionMenuMagnet") { open = false; toggleWriteSnapping(state, toaster) }
            if (compact && c != null && !playheadInOther(state, c)) {
                val start = captionEdgeTo(c, state.captions, state.playhead, inEdge = true, minLen = FRAME)
                val end = captionEdgeTo(c, state.captions, state.playhead, inEdge = false, minLen = FRAME)
                captionKeysWhy(c, start.problem, end.problem)?.let {
                    Text(stringResource(it), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }
            if (c != null) CaptionMenu(state, c, c, backend, typing) { open = false }
            val title = stringResource(R.string.caption_write_help)
            val body = stringResource(R.string.caption_write_help_body)
            MenuRow(Ic.Bulb, title, null, "captionWriteHelp") { open = false; Help.shown = title to body }
        }
    }
}

/**
 * What can be done with [c]: from the head's menu it is the caption shown, from a hold in the timeline any caption there –
 * [shown] (null: a gap) then stays shown. A row that can't be used says why.
 */
@Composable
private fun CaptionMenu(state: EditorState, c: UiCaption, shown: UiCaption?, backend: PropsBackend, typing: CaptionTyping, close: () -> Unit) {
    val haptics = rememberHaptics()
    // (what is still being typed is saved first: saved after, it would take the place of a joined text)
    fun act(action: () -> Unit) { close(); haptics.confirm(); if (shown != null) typing.commit(action) else action() }
    val previous = captionBefore(c, state.captions)
    val next = captionAfter(c, state.captions)
    MenuRow(Ic.Pencil, stringResource(R.string.captionui_edit), null, "captionMenuEdit") { close(); openCaptionWrite(state, c.id, keyboard = true) }
    val words = captionCanSplit(c.text)
    val inside = captionHolds(c, state.playhead)
    MenuRow(Ic.Razor, stringResource(R.string.captionui_split),
        when { !words -> stringResource(R.string.capgesture_split_word); !inside -> stringResource(R.string.captionui_playhead_inside); else -> formatTc(state.playhead) },
        "captionMenuSplit", words && inside) {
        val at = state.playhead
        state.playing = false
        act { splitInWrite(state, backend, c, at) }
    }
    MenuRow(Ic.Link, stringResource(R.string.caption_write_merge_previous),
        if (previous == null) stringResource(R.string.caption_write_merge_previous_none) else mergeInfo(previous, c, previous),
        "captionMergePrevious", previous != null) { previous?.let { act { mergeInWrite(state, backend, it, c) } } }
    MenuRow(Ic.Link, stringResource(R.string.capmerge_next),
        if (next == null) stringResource(R.string.capmerge_none) else mergeInfo(c, next, next),
        "captionMerge", next != null, infoTag = "captionMergeInfo") { next?.let { act { mergeInWrite(state, backend, c, it) } } }
    if (next != null && c.text != next.text) MenuRow(Ic.Loop, stringResource(R.string.caption_write_swap), next.text, "captionSwap") {
        act {
            val sameContext = state.captionSwapGuard(backend, c, next)
            val phSent = state.playhead
            backend.swapCaptionTexts(c, next) { ok ->
                if (ok && sameContext() && !state.playing && state.playhead == phSent && state.editingCaption && state.selectedCaption == c.id) {
                    state.captions.firstOrNull { it.id == next.id && it.track == c.track }
                        ?.let { showCaptionInWrite(state, it) }
                }
            }
        }
    }
    val room = canDuplicateCaption(state, c)
    MenuRow(Ic.Copy, stringResource(R.string.caption_write_duplicate), if (room) null else stringResource(R.string.caption_write_duplicate_none), "captionDuplicate", room) {
        act { backend.duplicateCaption(c.id) }
    }
    MenuRow(Ic.Delete, stringResource(R.string.captionui_delete), null, "captionWriteDelete", tint = K.Error) {
        close()
        haptics.confirm()
        // (nothing typed is saved into what is deleted; Write stays, on the gap it leaves)
        if (shown?.id == c.id) typing.drop()
        deleteInWrite(state, backend, c)
    }
}

/** What [first] and [second] become joined; [other] = the one of them that is named. */
@Composable
private fun mergeInfo(first: UiCaption, second: UiCaption, other: UiCaption): String =
    captionMerged(first, second).let { stringResource(R.string.capmerge_becomes, other.text.replace('\n', ' '), formatTc(it.start), formatTc(it.end)) }

@Composable
private fun MenuRow(icon: ImageVector, label: String, info: String?, tag: String, enabled: Boolean = true, tint: Color = K.OnSurface, infoTag: String = "$tag:info", onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .testTag(tag).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        val color = if (enabled) tint else K.Outline
        Icon(icon, null, tint = color, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(label, color = color, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            if (info != null) Text(info, color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag(infoTag))
        }
    }
}

/** A touch that closed the menu is let go of within this time (ms). */
private const val MENU_SAME_TOUCH_MS = 300L

/** A text cut has an explicit word boundary, independent of the playhead. */
internal fun splitAtCursor(state: EditorState, backend: PropsBackend, typing: CaptionTyping, id: Long, cursor: TextFieldValue?) {
    if (typing.busy) return
    val gap = cursor?.takeIf { it.selection.collapsed && it.text == typing.current() }
        ?.let { captionCaretGap(it.text, it.selection.start) }
    if (gap == null) {
        state.onNotice?.invoke(Str.t(R.string.caption_caret_invalid))
        return
    }
    leaveTypedCaption(state, backend, typing, id) { saved ->
        val w = state.captionWrite
        val project = w.project
        val token = Any()
        w.switchRequest = token
        typing.splitting = true
        backend.splitAtCaptionCaret(saved, gap) { right ->
            typing.splitting = false
            if (w.switchRequest !== token) return@splitAtCaptionCaret
            w.switchRequest = null
            if (right == null || w.project != project || !state.typingInPanel ||
                state.captionInWrite()?.id != id) return@splitAtCaptionCaret
            val line = state.captions.firstOrNull { it.id == right && it.track == saved.track } ?: return@splitAtCaptionCaret
            w.cursorAtStart = right
            goToCaption(state, line)
        }
    }
}


private fun EditorState.captionInWrite(): UiCaption? =
    if (!captionWriteShown) null else captions.firstOrNull { it.id == selectedCaption }

/**
 * Leaves the text of caption [from] for what [then] does with the saved caption. The one way from a text to another, to a
 * new line and to a menu: the same input connection is kept, and the line is never left before its exact edit has been
 * accepted. An empty text stays. Whatever the user does meanwhile (a play, a drag, Done, another text) calls it off.
 */
internal fun leaveTypedCaption(state: EditorState, backend: PropsBackend, typing: CaptionTyping, from: Long, then: (UiCaption) -> Unit) {
    state.captionWrite.switchRequest = null
    if (typing.busy || state.captionInWrite()?.id != from) return
    val current = typing.current() ?: return
    if (current.isBlank()) {
        state.onNotice?.invoke(Str.t(R.string.caption_write_blank))
        return
    }
    val project = state.captionWrite.project
    val keys = state.typingInPanel
    val request = Any()
    state.captionWrite.switchRequest = request
    state.playing = false
    typing.flush()
    backend.afterCaptionEdits {
        if (state.captionWrite.switchRequest !== request) return@afterCaptionEdits
        state.captionWrite.switchRequest = null
        val saved = state.captionInWrite()
        // (a keyboard put away meanwhile was the user's: it isn't brought up again)
        if (state.captionWrite.project != project || saved?.id != from || typing.current() != current || typing.busy || state.typingInPanel != keys) return@afterCaptionEdits
        if (saved.text.trim() != asSaved(current).trim()) {
            state.onNotice?.invoke(Str.t(R.string.caption_write_finish))
            return@afterCaptionEdits
        }
        then(saved)
    }
}

/** From the text of caption [from] to that of [to] on the same track. */
internal fun switchTypedCaption(state: EditorState, backend: PropsBackend, typing: CaptionTyping, from: Long, to: Long) {
    if (from == to) { state.captionWrite.switchRequest = null; return }
    leaveTypedCaption(state, backend, typing, from) { saved ->
        state.captions.firstOrNull { it.track == saved.track && it.id == to }?.let { goToCaption(state, it) }
    }
}

/**
 * The head while a text is typed, a saved one's and a new one's alike: × (the text as it was), the texts before and after
 * on the track, plus where there is room for it ([wide]), more, and Done. [title] is said, not shown: the field is it.
 */
@Composable
private fun TypedHead(
    title: String, restore: String, at: CaptionPosition?, wide: Boolean, busy: Boolean, addOn: Boolean, doneOn: Boolean,
    least: Float, way: () -> Float,
    onRestore: () -> Unit, onGo: (UiCaption) -> Unit, onAdd: () -> Unit, onDone: () -> Unit, more: @Composable () -> Unit,
) {
    // (a row of keys: with the ordinary gap between them they have 320 dp, plus 360)
    Row(Modifier.fillMaxWidth().leastBetween(least.dp, WRITE_HEAD_TYPING.dp, way).padding(horizontal = 12.dp).semantics { paneTitle = title }.testTag("captionTypedHead"),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
        RoundIcon(Ic.Close, restore, enabled = !busy, modifier = Modifier.clip(CircleShape).background(K.SurfaceHighest).testTag("captionCancel")) { onRestore() }
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            StepKey(Ic.KfPrev, stringResource(R.string.caption_write_go_previous), "captionPrev", at, at?.previous.takeIf { !busy },
                RoundedCornerShape(topStart = 23.dp, bottomStart = 23.dp, topEnd = 6.dp, bottomEnd = 6.dp), onGo)
            StepKey(Ic.KfNext, stringResource(R.string.caption_write_go_next), "captionNext", at, at?.next.takeIf { !busy },
                RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 23.dp, bottomEnd = 23.dp), onGo)
        }
        if (wide) RoundIcon(Ic.Plus, stringResource(R.string.caption_write_new_after), enabled = addOn, tint = K.PrimarySoft,
            modifier = Modifier.clip(CircleShape).background(K.PrimaryContainer).testTag("captionNewAfter")) { onAdd() }
        more()
        HeadKey(stringResource(R.string.properties_done), "captionDone", enabled = doneOn, accent = true,
            icon = Ic.Check.takeIf { androidx.compose.ui.platform.LocalDensity.current.fontScale > WRITE_DONE_WORD }) { onDone() }
    }
}

/** An arrow of the pair, to [to]; dimmed at the end of the track (null). It says where on the track one is. */
@Composable
private fun StepKey(icon: ImageVector, label: String, tag: String, at: CaptionPosition?, to: UiCaption?, shape: RoundedCornerShape, onGo: (UiCaption) -> Unit) {
    val haptics = rememberHaptics()
    val src = remember { MutableInteractionSource() }
    val place = at?.let { stringResource(R.string.caption_write_position, it.number, it.total) }
    Box(
        Modifier.size(48.dp).pressPop(src, 0.9f).clip(shape).background(K.SurfaceHighest)
            .clickable(interactionSource = src, indication = null, enabled = to != null, role = Role.Button) { haptics.tick(); to?.let(onGo) }
            .semantics { contentDescription = label; if (place != null) stateDescription = place }.testTag(tag),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (to != null) K.OnSurface else K.OnSurfaceVar.copy(alpha = 0.5f), modifier = Modifier.size(24.dp)) }
}

/** The keyboard is up on a caption's text. Nothing in the head but × and Done lets the keyboard go. */
@Composable
private fun TypingHead(state: EditorState, c: UiCaption, backend: PropsBackend, typing: CaptionTyping, at: CaptionPosition?, wide: Boolean,
                       keys: Boolean, typed: TypedLayout?, least: Float, way: () -> Float) {
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    fun close() { state.captionWrite.switchRequest = null; typing.close(focus, keyboard, up = state.writeMotion.keyboard.let { it.up || it.seen }) }
    val add = { leaveTypedCaption(state, backend, typing, c.id) { writeCaptionAfter(state, it.end, it.track, it.id) } }
    TypedHead(stringResource(R.string.caption_write_edit), stringResource(R.string.caption_write_restore), at, wide,
        busy = typing.busy, addOn = !typing.busy, doneOn = true, least = least, way = way,
        onRestore = { typing.cancel(); close() },
        onGo = { switchTypedCaption(state, backend, typing, c.id, it.id) },
        onAdd = add,
        onDone = {
            state.captionWrite.switchRequest = null
            if (typing.current()?.isBlank() == true) state.onNotice?.invoke(Str.t(R.string.caption_write_blank))
            else { typing.flush(); typing.begin(); close() }
        },
    ) { MoreKey(state, c, backend, typing, compact = false, keys = keys, typed = typed, addOn = !typing.busy, add = add.takeIf { !wide }) }
}

/** A new line: nothing is saved until it is left for another text, for another new one, or with Done. */
@Composable
private fun DraftHead(state: EditorState, leaving: Boolean, backend: PropsBackend, typing: CaptionTyping, at: CaptionPosition?, wide: Boolean, keys: Boolean, typed: TypedLayout?) {
    val w = state.captionWrite
    val ready = kept(leaving) { state.captionDraft.isNotBlank() && !w.saving }
    val add = { finishCaptionDraft(state, next = true) }
    TypedHead(stringResource(R.string.caption_write_new), stringResource(R.string.caption_write_drop_new), at, wide,
        busy = w.saving, addOn = ready, doneOn = ready, least = WRITE_HEAD_TYPING, way = { 0f },
        onRestore = { cancelCaptionDraft(state) },
        onGo = { leaveCaptionDraft(state, it.id) },
        onAdd = add,
        onDone = { finishCaptionDraft(state, next = false) },
    ) { MoreKey(state, null, backend, typing, compact = false, keys = keys, typed = typed, addOn = ready, add = add.takeIf { !wide }) }
}

// ---------------------------------------------------------------- what it shows

/** The playhead stands in another caption on [c]'s track. */
private fun playheadInOther(state: EditorState, c: UiCaption): Boolean =
    state.captionInPicture(c.track, except = c.id) != null

/**
 * The caption's start and end as keys that set either at the playhead, and Split between them – the timeline's drag
 * without the precision (the same engine commands, one undo step each; the same limits: at least a frame, never into a
 * neighbor). In a scope of its own: it follows the playhead without recomposing the editor. [compact]: Write is low without
 * the keyboard; [keys]: it is up; [way]: how far the layout is on its way to that. [typed]: whether the row has room there –
 * else it steps aside on the way, is gone when the layout has [settled], and its keys are in the menu.
 */
@Composable
private fun CaptionTimes(state: EditorState, c: UiCaption, backend: PropsBackend, typing: CaptionTyping, compact: Boolean, keys: Boolean, typed: TypedLayout, settled: Boolean, way: () -> Float) {
    val haptics = rememberHaptics()
    val start = captionEdgeTo(c, state.captions, state.playhead, inEdge = true, minLen = FRAME)
    val end = captionEdgeTo(c, state.captions, state.playhead, inEdge = false, minLen = FRAME)
    val split = captionCanSplit(c.text) && captionHolds(c, state.playhead)
    if (typed.tools || !settled) CaptionEdgeKeys(c.start, c.end, (if (typed.tools) Modifier else Modifier.stepAside(way)).testTag("captionTimes"), compact = compact, noted = true, way = way,
        onStart = if (start.ok) ({ haptics.confirm(); typing.commit { backend.trimCaption(c.id, true, start.dt) } }) else null,
        onSplit = if (split) ({
            haptics.confirm()
            val at = state.playhead
            state.playing = false
            typing.commit { splitInWrite(state, backend, c, at) }
        }) else null,
        onEnd = if (end.ok) ({ haptics.confirm(); typing.commit { backend.trimCaption(c.id, false, end.dt) } }) else null)
    // The playhead has been moved into another caption: the line is left as air, with neither tip nor reason. The one being
    // edited isn't let go by itself – its end is set with the playhead outside it –, a tap on the other one opens that.
    // (low, the reasons are in the menu: the line is there with the keyboard only, and goes with it)
    val air = !compact && !keys && typing.current()?.trim() == c.text.trim() && playheadInOther(state, c)
    WriteNote(tip = !compact && !air, keys = keys, room = !compact, way = way) {
        if (!air && (if (keys) typed.note else !compact)) captionKeysWhy(c, start.problem, end.problem)?.let { Text(stringResource(it), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.testTag("captionEdgeWhy")) }
    }
}

/**
 * Why a key can't be used, in one sentence – the line under the keys keeps its height: the one that says where the
 * playhead must go comes first. On one of the caption's own edges, where opening a caption puts the playhead, nothing is
 * wrong and nothing is said.
 */
private fun captionKeysWhy(c: UiCaption, start: CaptionEdgeProblem?, end: CaptionEdgeProblem?): Int? = when {
    !captionCanSplit(c.text) -> R.string.capgesture_split_word
    start == CaptionEdgeProblem.ALREADY_THERE || end == CaptionEdgeProblem.ALREADY_THERE -> null
    start == CaptionEdgeProblem.AFTER_END -> R.string.captionui_edge_after_end
    end == CaptionEdgeProblem.BEFORE_START -> R.string.captionui_edge_before_start
    start == CaptionEdgeProblem.INTO_PREVIOUS -> R.string.captionui_edge_into_previous
    end == CaptionEdgeProblem.INTO_NEXT -> R.string.captionui_edge_into_next
    start != null || end != null -> R.string.captionui_edge_too_short
    else -> null
}

/** The tip about Write's gestures, read once in the app (reset with the others in Settings). */
internal const val WRITE_TIP = "captionWrite"

/**
 * The line under the keys, as high whatever it says; over it, until it has been read, the [tip] about the gestures. With
 * the keyboard up ([keys]) there is no tip, and the line is as low as it can be. Without [room] it has none of its own.
 * What is there only without the keyboard comes in along [way], never whole at once: see [noteRoom].
 */
@Composable
private fun WriteNote(tip: Boolean, keys: Boolean, room: Boolean, way: () -> Float, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var unread by remember(TipsState.revision) { mutableStateOf(!AppPrefs.tipSeen(ctx, WRITE_TIP)) }
    // (with large text its room is larger too: what it says comes and goes during playback, its height must not)
    val scale = androidx.compose.ui.platform.LocalDensity.current.fontScale
    val least = when { !room -> 0f; scale > WRITE_LARGE_TEXT -> WRITE_TIP_HEIGHT * scale + WRITE_RULER_GAP; else -> WRITE_NOTE }
    val showTip = tip && unread && !keys
    // (the tip is higher than the line's own room: it takes the difference from the air under it, so the height is the same)
    val under = when { !room -> 0f; showTip -> WRITE_NOTE - WRITE_TIP_HEIGHT; else -> WRITE_RULER_GAP }
    val typed = remember { IntArray(1) }
    Box(Modifier.fillMaxWidth().noteRoom(least.dp, under.dp, room, keys, typed, way).padding(horizontal = 16.dp), contentAlignment = Alignment.CenterStart) {
        if (!showTip) content()
        if (showTip) Row(
            Modifier.stepAside(way).fillMaxWidth().heightIn(min = WRITE_TIP_HEIGHT.dp).clip(RoundedCornerShape(16.dp)).background(K.SurfaceHighest).padding(start = 12.dp).testTag("captionWriteTip"),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(Ic.Bulb, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp))
            Text(stringResource(R.string.caption_write_gestures), color = K.OnSurface, fontSize = 12.sp, lineHeight = 15.sp, modifier = Modifier.weight(1f))
            FlatTextButton({ AppPrefs.setTipSeen(ctx, WRITE_TIP); unread = false }, Modifier.testTag("captionWriteTipDone")) {
                Text(stringResource(R.string.tip_done), fontSize = 13.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/**
 * Set start, Split and Set end as one joined row; a key without an action is dimmed. [noted]: [WriteNote] is under them.
 * [way]: how far the layout is on its way to the keyboard's.
 */
@Composable
private fun CaptionEdgeKeys(start: Float?, end: Float?, modifier: Modifier = Modifier, compact: Boolean = false, noted: Boolean = false, way: () -> Float = { 0f }, onStart: (() -> Unit)? = null, onSplit: (() -> Unit)? = null, onEnd: (() -> Unit)? = null) {
    val over = when { compact -> 2.dp; noted -> with(androidx.compose.ui.platform.LocalDensity.current) { writeKeysTop() }; else -> 6.dp }
    val under = when { compact -> 2.dp; noted -> WRITE_GAP.dp; else -> 6.dp }
    Row(modifier.fillMaxWidth().leastBetween(if (compact) WRITE_COMPACT_KEYS.dp else 0.dp, 0.dp, way)
        .padding(horizontal = 16.dp).paddingBetween(over, under, 6.dp, 6.dp, way), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        EdgeKey(stringResource(R.string.caption_write_set_start), start?.let { formatTc(it) }, stringResource(R.string.captionui_set_start), "captionSetStart",
            RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 6.dp, bottomEnd = 6.dp), onStart)
        EdgeKey(stringResource(R.string.captionui_split), null, stringResource(R.string.captionui_split), "captionWriteSplit", RoundedCornerShape(6.dp), onSplit, accent = true)
        EdgeKey(stringResource(R.string.caption_write_set_end), end?.let { formatTc(it) }, stringResource(R.string.captionui_set_end), "captionSetEnd",
            RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp), onEnd)
    }
}

@Composable
private fun RowScope.EdgeKey(label: String, time: String?, says: String, tag: String, shape: RoundedCornerShape, onClick: (() -> Unit)?, accent: Boolean = false) {
    val src = remember { MutableInteractionSource() }
    val on = onClick != null
    val fg = when { !on -> K.OnSurfaceVar.copy(alpha = 0.6f); accent -> K.OnPrimary; else -> K.OnSurface }
    Column(
        Modifier.weight(1f).pressPop(src, 0.95f).heightIn(min = 48.dp).clip(shape).background(if (accent && on) K.Primary else K.SurfaceHigh)
            .clickable(interactionSource = src, indication = null, enabled = on, role = Role.Button) { onClick?.invoke() }
            .semantics { contentDescription = if (time == null) says else "$says, $time" }.testTag(tag).padding(horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        if (accent) Icon(Ic.Razor, null, tint = fg, modifier = Modifier.size(18.dp))
        // (with the icon over it, the inherited 24 sp made the keys higher than 48 dp at 130 % text)
        Text(label, color = fg, fontSize = 13.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
        if (time != null) androidx.compose.foundation.text.BasicText(time, modifier = Modifier.fillMaxWidth(),
            style = TextStyle(color = fg, fontSize = 11.sp, fontFamily = FontFamily.Monospace, textAlign = TextAlign.Center),
            maxLines = 1, softWrap = false, autoSize = androidx.compose.foundation.text.TextAutoSize.StepBased(7.sp, 11.sp, 0.5.sp))
    }
}

/**
 * The new line at [slot]: its field has the keyboard from the start, its times are said and can be changed once it is saved.
 * [typed], [settled]: see [CaptionTimes]. [leaving]: the text has been saved or thrown away, and is still seen on the way out.
 */
@Composable
private fun DraftBody(state: EditorState, slot: CaptionSlot, leaving: Boolean, room: WriteTextRoom, count: WriteCount?, typed: TypedLayout, settled: Boolean, way: () -> Float) {
    val linePx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    // (the text's own height, and while there is none the hint's in its place, which is a little higher)
    val textPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val hintPx = remember { androidx.compose.runtime.mutableIntStateOf(0) }
    val w = state.captionWrite
    val text = kept(leaving) { state.captionDraft }
    val focus = remember { FocusRequester() }
    LaunchedEffect(slot) { runCatching { focus.requestFocus() } }
    // (the draft's text is the editor's: emptied when the line is saved, and there again when it is come back to)
    var field by remember { mutableStateOf(TextFieldValue(state.captionDraft, TextRange(state.captionDraft.length))) }
    val shown = if (field.text == text) field else TextFieldValue(text, TextRange(text.length))
    val shape = RoundedCornerShape(14.dp)
    Box(Modifier.padding(horizontal = 16.dp, vertical = 6.dp)) { WriteCounted(count) { beside -> BasicTextField(
        shown, { if (!w.saving && !state.captionWriteLeaving) { field = it; state.captionDraft = it.text } }, onTextLayout = { textPx.intValue = it.ownHeight(); linePx.intValue = it.lineHeight() },
        textStyle = TextStyle(color = K.OnSurface, fontSize = 16.sp, fontFamily = Type.Plain), cursorBrush = SolidColor(K.Primary),
        modifier = Modifier.fillMaxWidth().writeField(room, 52.dp, 132.dp, { if (text.isEmpty()) maxOf(textPx.intValue, hintPx.intValue) else textPx.intValue }, { linePx.intValue }).clip(shape)
            .background(K.SurfaceHigh).border(1.5.dp, K.Primary, shape).padding(start = 14.dp, end = 14.dp + beside)
            .paddingBetween(WRITE_FIELD_AIR, WRITE_FIELD_AIR, room.padding, room.padding, room.f).focusRequester(focus).testTag("captionDraftText"),
        decorationBox = { inner ->
            Box {
                if (text.isEmpty()) Text(stringResource(R.string.titleui_caps_write_placeholder), color = K.OnSurfaceVar.copy(alpha = 0.6f), fontSize = 16.sp,
                    onTextLayout = { hintPx.intValue = it.ownHeight() })
                inner()
            }
        },
    ) } }
    if (typed.tools || !settled) CaptionEdgeKeys(slot.start, slot.end, if (typed.tools) Modifier else Modifier.stepAside(way))
    if (typed.note || !settled) Text(stringResource(R.string.caption_write_draft_hint, "%.2f".format(slot.length)), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp,
        modifier = (if (typed.note) Modifier else Modifier.stepAside(way)).padding(horizontal = 16.dp, vertical = 2.dp).testTag("captionDraftHint"))
}

/** The playhead in a gap: add a caption there – or why it can't go there, and where it can. */
@Composable
private fun GapBody(state: EditorState, backend: PropsBackend, height: Dp, compact: Boolean) {
    val w = state.captionWrite
    val tracks = backend.captionTracks
    LaunchedEffect(w.removing, state.captions) {
        if (state.captions.none { it.id == w.removing }) w.removing = null
    }
    val track = captionEditTrack(state, tracks)
    // the playhead moved into a caption: that one is shown (once it stands still)
    val here = if (track == null) null else state.captionInPicture(track, except = w.removing)
    // (not while Write slides away)
    LaunchedEffect(here?.id, state.playing, state.scrubbing) {
        if (here != null && !state.playing && !state.scrubbing && state.editingCaption) showCaptionInWrite(state, here)
    }
    val p = captionPlaces(state.captions, track, state.playhead, w.seconds())
    // (no room here: the box asks where, as + does – the choices in the panel pushed the timeline down)
    // (nor on a frame a caption reaches into but isn't seen on: none is opened there, see [captionInPicture])
    val unseen = p.here.problem == CaptionSlotProblem.INSIDE_CAPTION && here == null && w.removing == null
    val elsewhere = (p.here.problem == CaptionSlotProblem.NO_ROOM || unseen) && (p.before != null || p.after != null)
    val usable = p.here.ok || elsewhere
    Box(
        Modifier.padding(horizontal = 16.dp, vertical = 6.dp).fillMaxWidth().height(height)
            .clip(RoundedCornerShape(14.dp)).background(K.SurfaceHigh)
            .clickable(enabled = usable, role = Role.Button) { captionPlus(state) }.testTag("captionAddHere").padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (compact && !usable) Text(stringResource(if (p.here.problem == CaptionSlotProblem.INSIDE_CAPTION)
            R.string.titleui_caps_write_inside else R.string.titleui_caps_write_no_room), color = K.OnSurfaceVar, fontSize = 13.sp, lineHeight = 16.sp)
        else Text("+ " + stringResource(if (elsewhere) R.string.caption_write_add_near else R.string.caption_write_add_here),
            color = if (usable) K.PrimarySoft else K.Outline, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
    }
    // (nothing is typed in a gap: it stands as without the keyboard, also while that is on its way out)
    CaptionEdgeKeys(null, null, compact = compact, noted = true)
    if (compact) return
    WriteNote(tip = false, keys = false, room = true, way = { 0f }) {
        Text(stringResource(when (p.here.problem) {
            null -> R.string.caption_write_gap_hint
            CaptionSlotProblem.INSIDE_CAPTION -> R.string.titleui_caps_write_inside
            CaptionSlotProblem.NO_ROOM -> R.string.titleui_caps_write_no_room
        }), color = K.OnSurfaceVar, fontSize = 12.sp, lineHeight = 16.sp, modifier = Modifier.testTag("captionGapHint"))
    }
}

/** Leaving with a new line that isn't saved: save it, throw it away, or go on writing. */
@Composable
private fun UnsavedDialog(state: EditorState) {
    val w = state.captionWrite
    AlertDialog(
        onDismissRequest = { w.asking = false },
        title = { Text(stringResource(R.string.caption_write_unsaved_title)) },
        text = { Text(stringResource(R.string.caption_write_unsaved_body)) },
        confirmButton = {
            FlatTextButton({ w.asking = false; finishCaptionDraft(state, next = false, close = true) }, Modifier.testTag("captionUnsavedSave")) { Text(stringResource(R.string.captiontracks_save)) }
        },
        dismissButton = {
            Row {
                FlatTextButton({ if (!w.saving) { state.captionDraft = ""; closeCaptionWrite(state) } }, Modifier.testTag("captionUnsavedDiscard")) {
                    Text(stringResource(R.string.caption_write_discard), color = K.Error)
                }
                FlatTextButton({ w.asking = false }, Modifier.testTag("captionUnsavedStay")) { Text(stringResource(R.string.caption_write_stay)) }
            }
        },
        containerColor = K.SurfaceHigh,
    )
}

@Composable
internal fun CaptionRenameHost(state: EditorState, backend: PropsBackend, fromList: Boolean) {
    val w = state.captionWrite
    w.rename?.takeIf { it.fromList == fromList }?.let { draft ->
        val track = backend.captionTracks.find { it.id == draft.id }
        // The controller keeps its last snapshot while loading. An empty list here is authoritative.
        if (draft.project != w.project || track == null) SideEffect { if (w.rename === draft) w.rename = null }
        else androidx.compose.runtime.key(draft) {
            RenameTrackDialog(track.name, { if (w.rename === draft) w.rename = null }, draft) { name ->
                draft.save(w, backend, name)
            }
        }
    }
}
