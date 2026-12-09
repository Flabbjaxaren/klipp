package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.ProjectController
import se.gendut.klipp.engine.SpeechModels

/**
 * The sequence's transcript as a view of the edit page (the timeline's other view): the speech on the audio tracks as
 * text, word by word, with the same picture and playhead. Tap a word = the playhead goes there; tap another = the words
 * between are selected; before they are deleted the view says what goes (the range, the tracks and clips, what moves
 * after it, the tracks left as they are, the words of other sources that go and picked ones that stay, the captions that
 * go, are shortened or stay). Pauses and filler words can be removed in one go.
 */
@Composable
fun TranscriptView(controller: ProjectController, state: EditorState, modifier: Modifier = Modifier) {
    val haptics = rememberHaptics()
    val ctx = LocalContext.current
    val ac = AutoCaptions
    var all by remember { mutableStateOf<List<ProjectController.TxWord>?>(null) }
    // re-read after every change of the timeline or the transcripts (deleted words, undo …)
    LaunchedEffect(controller.revision, controller.transcriptRevision) { all = controller.transcriptWords() }
    // every source's words are stored; the view shows the tracks not left out (A15-F27)
    val hidden = controller.hiddenTranscriptTracks
    val text = remember(all, hidden) { all?.let { transcriptLayout(it, hidden) } }
    /** Listen again (another language or quality): the picker instead of the words. */
    var redo by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth().testTag("transcriptView")) {
        val t = text
        val busy = ac.progress
        if (busy != null) {
            Text(ac.phase, color = K.OnSurface, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            androidx.compose.material3.LinearProgressIndicator(progress = { busy }, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp), color = K.Primary)
            PillButton(stringResource(R.string.titleui_cancel), { ac.cancel() }, Modifier.padding(horizontal = 14.dp, vertical = 6.dp), icon = Ic.Close, filled = false)
        } else if (t == null || t.all.isEmpty() || redo) Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(androidx.compose.foundation.rememberScrollState())) {
            // no transcript yet (or listen again, e.g. in another language): pick a language and quality and listen
            // (scrolls, and ends clear of the dock that lies over the page's bottom)
            val pick = rememberSpeechPick()
            Text(stringResource(if (redo) R.string.transcript_redo_hint else R.string.transcript_empty), color = K.OnSurfaceVar, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
            SpeechPicker(pick, "tx", words = true)
            val model = pick.model
            val ready = remember(model, ac.modelRevision, ac.running) { SpeechModels.ready(ctx, model) }
            if (!ready) PillButton(stringResource(R.string.titleui_download_model, ac.downloadBytes(ctx, model, pick.language) / 1_000_000), { haptics.confirm(); ac.downloadForWords(ctx, model, pick.language) },
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("tx:download"), icon = Ic.Download, filled = false)
            else PillButton(stringResource(R.string.transcript_transcribe), { haptics.confirm(); redo = false; ac.transcript(ctx, controller, model, pick.language) },
                Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("tx:start"), icon = Ic.Transcript)
            if (redo) ToggleChip(stringResource(R.string.titleui_cancel), false, { redo = false }, Modifier.padding(horizontal = 14.dp))
            Spacer(Modifier.height(24.dp))
        } else {
            TranscriptPicking(
                t, state,
                onDelete = { words ->
                    state.playing = false
                    // the picked words by identity: of two sources speaking at once, the one picked sets the range
                    controller.extractWords(words)
                },
                // (the shown tracks' takes and fillers; null: every track is shown)
                onPauses = { state.playing = false; controller.removePauses(PAUSE_MIN, PAUSE_KEEP, shownTracks(t)) },
                onFillers = { state.playing = false; controller.removeFillers(shownTracks(t)) },
                onRedo = { redo = true },
                Modifier.weight(1f),
                targeted = controller.snapshot.sequence?.targeted,
                captionTracksCut = controller.snapshot.sequence?.captionTracks?.filter { it.cutByExtract }?.mapTo(HashSet()) { it.id },
                onSource = { id, shown -> controller.showTranscriptTrack(id, shown) },
            )
        }
        ac.message?.let { Text(it, color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp).testTag("tx:msg")) }
    }
}

/**
 * A selection of words: the word tapped first ([anchor]) and the one tapped last ([end]), indices into the words of
 * [text] – the text it was made in, and only there ([rangeIn]): in any other the indices name other words.
 */
internal class WordPick(val text: ProjectController.TxText, val anchor: Int, val end: Int? = null) {
    /** The selected indices in [now]; null when [now] is not the text the selection was made in. */
    fun rangeIn(now: ProjectController.TxText): IntRange? {
        if (now !== text) return null
        val b = end ?: anchor
        return (minOf(anchor, b)..maxOf(anchor, b)).takeIf { it.first >= 0 && it.last < now.words.size }
    }
}

/**
 * The words and their selection: the word tapped first and the one tapped last; a tap in the selection clears it, a
 * delete sends the selected words. The selection belongs to the words it was made in (A15-F27 review): when they change
 * under it – a Redo or an Undo, a finished transcription, a track shown or left out – it is gone in the same frame. (It
 * was cleared a frame later: that frame read the old indices in the new words – with fewer words the view crashed, with
 * as many its summary and its Delete named other words.)
 */
@Composable
internal fun TranscriptPicking(
    t: ProjectController.TxText, state: EditorState,
    onDelete: (List<ProjectController.TxWord>) -> Unit, onPauses: () -> Unit, onFillers: () -> Unit, onRedo: () -> Unit,
    modifier: Modifier = Modifier,
    targeted: Set<Long>? = null,
    captionTracksCut: Set<Long>? = null,
    onSource: (Long, Boolean) -> Unit = { _, _ -> },
) {
    var pick by remember { mutableStateOf<WordPick?>(null) }
    val sel = pick?.rangeIn(t)
    TranscriptWords(
        t, state, sel,
        onWord = { k ->
            // tap = select this word; a second tap elsewhere extends; a tap in the selection clears it
            pick = when {
                sel != null && k in sel && sel.count() > 1 -> WordPick(t, k)
                sel != null && k in sel -> null
                sel == null -> WordPick(t, k)
                else -> pick?.let { WordPick(t, it.anchor, k) }
            }
        },
        onDeselect = { pick = null },
        onDelete = { r -> onDelete(t.words.slice(r)); pick = null },
        onPauses = onPauses, onFillers = onFillers, onRedo = onRedo,
        modifier = modifier,
        targeted = targeted,
        captionTracksCut = captionTracksCut,
        onSource = { id, shown -> pick = null; onSource(id, shown) },
    )
}

/**
 * The words with their tools – made to leave room for the text when the monitor takes most of the page (a phone held
 * upright showed one line of it): the tools are one row (the removals in a menu, with what they do), the hint is shown
 * until a word has been tapped once (then behind the bulb), a selection is one line (what goes and where; tap it for all
 * of it), and the text follows the word being spoken – until the text is scrolled by hand, and again after a word is tapped.
 */
@Composable
internal fun TranscriptWords(
    t: ProjectController.TxText, state: EditorState, sel: IntRange?,
    onWord: (Int) -> Unit, onDeselect: () -> Unit, onDelete: (IntRange) -> Unit,
    onPauses: () -> Unit, onFillers: () -> Unit, onRedo: () -> Unit,
    modifier: Modifier = Modifier,
    /** The engine's targeted tracks (ids): what a cut reaches, with the sync-locked ones. null: the target rows. */
    targeted: Set<Long>? = null,
    /** The caption tracks (ids) a cut shortens: unlocked and sync-locked. null: all of them. */
    captionTracksCut: Set<Long>? = null,
    /** A track's words shown or left out ([ProjectController.TxText.sources]). */
    onSource: (Long, Boolean) -> Unit = { _, _ -> },
) {
    val haptics = rememberHaptics()
    val ctx = LocalContext.current
    var hintSeen by remember { mutableStateOf(runCatching { AppPrefs.tipSeen(ctx, HINT_KEY) }.getOrDefault(false)) }
    var showHint by remember { mutableStateOf(false) }
    Column(modifier.fillMaxWidth()) {
        if (sel != null) {
            // what the delete does, in one line before it is done – all of it when tapped: the picked words' range on the
            // tracks it reaches, and the words of other sources it takes with them (A15-F27)
            val cut = transcriptCut(t.words.slice(sel), t.all, FRAME,
                state.clips, state.trackStates, state.targetVideo, state.targetAudio, state.captions, state.tracks, targeted, captionTracksCut)
            // none of the picked words would go (their tracks are locked, or neither targeted nor sync-locked): the delete
            // would cut the other tracks only – not offered
            // (counted by identity: the same word heard on a track that isn't cut stays, the picked one can still go)
            val noneGo = cut.gone.toHashSet().let { gone -> t.words.slice(sel).none { it.key in gone } }
            var open by remember { mutableStateOf(false) }
            Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clip(RoundedCornerShape(12.dp)).clickable { haptics.tick(); open = !open }.padding(horizontal = 4.dp, vertical = 8.dp)
                    .testTag("tx:sel:summary"), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (cut.tracks.isEmpty()) stringResource(R.string.transcript_sel_nothing)
                        else stringResource(R.string.transcript_sel_summary, "%.1f".format(cut.length),
                            // (more than three tracks: how many – the names are in the details)
                            if (cut.tracks.size > 3) pluralStringResource(R.plurals.transcript_sel_tracks, cut.tracks.size, cut.tracks.size) else cut.tracks.joinToString(" · ")) +
                            // words of other sources that go too, and where
                            (if (cut.tracks.isEmpty() || cut.otherWords.isEmpty()) ""
                            else " · " + pluralStringResource(R.plurals.transcript_sel_others, cut.otherWords.size, cut.otherWords.size, cut.otherTracks.joinToString(" · "))) +
                            // picked words that stay: their track is not cut
                            (if (cut.tracks.isEmpty() || cut.keptWords.isEmpty()) ""
                            else " · " + pluralStringResource(R.plurals.transcript_sel_kept, cut.keptWords.size, cut.keptWords.size, cut.keptTracks.joinToString(" · "))),
                        color = if (cut.tracks.isEmpty() || cut.keptWords.isNotEmpty()) K.Error else K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                    )
                    Icon(Ic.ChevronDown, null, tint = K.OnSurfaceVar, modifier = Modifier.size(18.dp).graphicsLayer { rotationZ = if (open) 180f else 0f })
                }
                PillButton(pluralStringResource(R.plurals.transcript_delete_words, sel.count(), sel.count()), {
                    haptics.heavy(); onDelete(sel)
                }, Modifier.testTag("tx:delete"), icon = Ic.Delete, enabled = cut.tracks.isNotEmpty() && !noneGo)
                RoundIcon(Ic.Close, stringResource(R.string.app_deselect), modifier = Modifier.size(40.dp).testTag("tx:deselect")) { onDeselect() }
            }
            if (open) TranscriptCutInfo(cut)
        } else Row(Modifier.fillMaxWidth().padding(start = 14.dp, end = 4.dp, top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
            // the removals: a menu that says what they do (they act on the whole sequence)
            var menu by remember { mutableStateOf(false) }
            Box {
                PillButton(stringResource(R.string.transcript_remove_menu), { haptics.tick(); menu = true }, Modifier.testTag("tx:remove"), icon = Ic.Delete, filled = false)
                DropdownMenu(menu, { menu = false }, containerColor = K.SurfaceHighest, modifier = Modifier.widthIn(min = 240.dp, max = 320.dp).testTag("tx:removeMenu")) {
                    for ((label, tag, act) in listOf(
                        Triple(R.string.transcript_remove_pauses, "tx:pauses", onPauses),
                        Triple(R.string.transcript_remove_fillers, "tx:fillers", onFillers),
                    )) Text(stringResource(label), color = K.OnSurface, fontSize = 14.sp,
                        modifier = Modifier.fillMaxWidth().clickable { haptics.confirm(); menu = false; act() }.padding(horizontal = 16.dp, vertical = 12.dp).testTag(tag))
                    Text(stringResource(R.string.transcript_bulk_scope), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                }
            }
            Spacer(Modifier.weight(1f))
            // the captions are made in the captions' own flow (it reuses this transcript)
            state.onAddAction?.let { add ->
                RoundIcon(Ic.Subs, stringResource(R.string.transcript_make_captions), modifier = Modifier.size(44.dp).testTag("tx:captions")) { add(AddAction.CAPTIONS) }
            }
            RoundIcon(Ic.Transcript, stringResource(R.string.transcript_redo), modifier = Modifier.size(44.dp).testTag("tx:redo")) { onRedo() }
            RoundIcon(Ic.Bulb, stringResource(R.string.transcript_help), tint = if (showHint) K.Primary else K.OnSurface,
                modifier = Modifier.size(44.dp).testTag("tx:help")) { showHint = !showHint }
        }
        if (!hintSeen || showHint)
            Text(stringResource(R.string.transcript_hint), color = K.Outline, fontSize = 11.sp, lineHeight = 15.sp, modifier = Modifier.padding(horizontal = 16.dp).testTag("tx:hint"))
        // several tracks with words (music with sung words, two speakers, a camera's two microphones): which are shown –
        // the words of all of them stay stored, and a cut still says what it takes of a track left out
        if (t.sources.size > 1) FlowRow(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 2.dp).testTag("tx:sources"),
            horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.transcript_sources), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.align(Alignment.CenterVertically))
            for (s in t.sources) {
                val name = state.tracks.firstOrNull { it.id == s.trackId }?.name ?: "A${s.track + 1}"
                ToggleChip(name, s.shown, { haptics.tick(); onSource(s.trackId, !s.shown) }, Modifier.testTag("tx:source:$name"))
            }
        }

        val list = rememberLazyListState()
        // the word being spoken at the playhead (the text is in reading order – each source's paragraphs – not in time
        // order, and several sources can speak at once: the first one found)
        val now = state.playhead.toDouble()
        val current = remember(t, now) { t.words.indexOfFirst { now >= it.start && now < it.end } }
        // following the spoken word: off when the text is dragged by hand (scrolling by code is no drag), on again when a
        // word is tapped
        var follow by remember { mutableStateOf(true) }
        val dragged by list.interactionSource.collectIsDraggedAsState()
        LaunchedEffect(dragged) { if (dragged) follow = false }
        var listBox by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
        var wordBox by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
        val para = remember(t, current) { if (current < 0) -1 else t.paragraphs.indexOfFirst { current in it } }
        LaunchedEffect(para, follow) {
            if (!follow || para < 0) return@LaunchedEffect
            // its paragraph not laid out (far off): there first
            if (list.layoutInfo.visibleItemsInfo.none { it.index == para }) list.scrollToItem(para)
        }
        LaunchedEffect(wordBox, follow) {
            val b = wordBox ?: return@LaunchedEffect
            val h = listBox?.size?.height?.toFloat() ?: return@LaunchedEffect
            if (!follow) return@LaunchedEffect
            // kept in the upper part of the text: a line of what comes after stays in sight
            val margin = b.height * 1.2f
            if (b.top < 0f || b.bottom > h - margin) list.animateScrollBy(b.top - h * 0.25f)
        }
        LazyColumn(Modifier.fillMaxWidth().weight(1f).padding(top = 4.dp).onGloballyPositioned { listBox = it }.testTag("tx:words"), state = list) {
            itemsIndexed(t.paragraphs, key = { _, r -> r.first }) { _, r ->
                FlowRow(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
                    for (k in r) {
                        val w = t.words[k]
                        val selected = sel != null && k in sel
                        val isNow = k == current
                        Text(
                            w.text, fontSize = 17.sp, lineHeight = 26.sp,
                            color = when { selected -> K.PrimarySoft; isNow -> K.Primary; else -> K.OnSurface },
                            fontWeight = if (isNow) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(end = 3.dp, bottom = 2.dp).clip(RoundedCornerShape(6.dp))
                                .background(if (selected) K.PrimaryContainer else androidx.compose.ui.graphics.Color.Transparent)
                                .then(if (isNow) Modifier.onGloballyPositioned { c -> wordBox = listBox?.takeIf { it.isAttached }?.localBoundingBoxOf(c) } else Modifier)
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    haptics.tick()
                                    state.playing = false
                                    state.playhead = w.start.toFloat()
                                    follow = true
                                    if (!hintSeen) { hintSeen = true; runCatching { AppPrefs.setTipSeen(ctx, HINT_KEY) } }
                                    onWord(k)
                                }
                                .padding(horizontal = 3.dp, vertical = 1.dp)
                                .testTag("tx:w$k"),
                        )
                    }
                }
            }
            item { Spacer(Modifier.width(1.dp).padding(bottom = 24.dp)) }
        }
    }
}

/** The transcript hint is shown until a word has been tapped once. */
private const val HINT_KEY = "transcript_hint"

/** What a delete of the selected words does: the range, what is cut and what moves, what stays as it is. */
@Composable
internal fun TranscriptCutInfo(cut: TranscriptCut) {
    Column(Modifier.padding(horizontal = 14.dp, vertical = 4.dp).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(K.SurfaceHigh).padding(12.dp).testTag("tx:cut")) {
        Text(stringResource(R.string.transcript_cut_range, formatTc(cut.start), formatTc(cut.end), "%.1f".format(cut.length)),
            color = K.OnSurface, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.testTag("tx:cut:range"))
        if (cut.tracks.isEmpty()) Text(stringResource(R.string.transcript_cut_nothing), color = K.Error, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:none"))
        else Text(pluralStringResource(R.plurals.transcript_cut_tracks, cut.clips, cut.tracks.joinToString(", "), cut.clips), color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:tracks"))
        if (cut.tracks.isNotEmpty()) Text(if (cut.laterMoves) stringResource(R.string.transcript_cut_later_moves, "%.1f".format(cut.length)) else stringResource(R.string.transcript_cut_nothing_after),
            color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:later"))
        if (cut.tracks.isNotEmpty() && cut.otherWords.isNotEmpty()) Text(stringResource(R.string.transcript_cut_others,
            cut.otherWords.take(OTHERS_SHOWN).joinToString(", ") { "${it.text} (${it.track})" } + if (cut.otherWords.size > OTHERS_SHOWN) " …" else ""),
            color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:others"))
        if (cut.tracks.isNotEmpty() && cut.keptWords.isNotEmpty()) Text(stringResource(R.string.transcript_cut_kept,
            cut.keptWords.take(OTHERS_SHOWN).joinToString(", ") { "${it.text} (${it.track})" } + if (cut.keptWords.size > OTHERS_SHOWN) " …" else ""),
            color = K.Error, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:kept"))
        if (cut.untouched.isNotEmpty()) Text(stringResource(R.string.transcript_cut_untouched, cut.untouched.joinToString(", ")), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:untouched"))
        // the captions: wholly in the range they go, across its edge they are shortened (their text stays as it is), on a
        // locked or not sync-locked caption track they stay where they are
        if (cut.captionsGone > 0) Text(pluralStringResource(R.plurals.transcript_cut_captions_gone, cut.captionsGone, cut.captionsGone), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:captionsGone"))
        if (cut.captions > 0) Text(pluralStringResource(R.plurals.transcript_cut_captions, cut.captions, cut.captions), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:captions"))
        if (cut.captionsKept > 0) Text(pluralStringResource(R.plurals.transcript_cut_captions_kept, cut.captionsKept, cut.captionsKept), color = K.OnSurfaceVar, fontSize = 12.sp, modifier = Modifier.testTag("tx:cut:captionsKept"))
    }
}

/** The other sources' words a cut takes (and the picked ones it leaves) that its details name (the rest is "…"). */
private const val OTHERS_SHOWN = 8

/** The audio tracks whose words the view shows, for the removals; null: all of them (none left out). */
private fun shownTracks(t: ProjectController.TxText): List<Long>? =
    if (t.sources.all { it.shown }) null else t.sources.filter { it.shown }.map { it.trackId }

/** Pauses longer than this (s) are removed … */
private const val PAUSE_MIN = 0.8
/** … keeping this much (s) on each side, so speech isn't clipped. */
private const val PAUSE_KEEP = 0.15
