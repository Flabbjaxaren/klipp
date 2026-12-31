package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechModels

/**
 * The source clip's transcript, for picking sentences by text in the source monitor. The transcript belongs to the
 * media item, so it is the same one the timeline's text-based editing uses (one transcript, two views).
 */
interface SourceText {
    /** Changes when a transcript changed (the view re-reads the words). */
    val revision: Int
    /** The clip's words in media seconds (empty = not transcribed). */
    suspend fun words(): List<SpeechLine>
    /** Listen to the clip with the chosen model (the model must be downloaded). */
    fun transcribe(context: android.content.Context, pick: SpeechPick)
}

/**
 * Sentences as word index ranges: a sentence ends at a word ending in . ? ! … (closing quotes allowed) or before a
 * pause of at least [PAUSE_SPLIT] seconds (speech without punctuation still gets pickable pieces).
 */
fun sentences(words: List<SpeechLine>): List<IntRange> {
    val out = ArrayList<IntRange>()
    var from = 0
    for (k in words.indices) {
        val t = words[k].text.trimEnd('"', '\'', '”', '’', ')', '»')
        val ends = t.endsWith('.') || t.endsWith('?') || t.endsWith('!') || t.endsWith('…')
        val pause = k + 1 < words.size && words[k + 1].start - words[k].end >= PAUSE_SPLIT
        if (ends || pause || k == words.lastIndex) { out += from..k; from = k + 1 }
    }
    return out
}

/**
 * In and out marks (source seconds; out = the last frame's start, as the scrub bar's marks) for the words [first]..[last]:
 * a little air around the speech, never into the neighboring words, within the clip.
 */
fun sentenceMarks(words: List<SpeechLine>, first: Int, last: Int, duration: Double, frame: Double): Pair<Double, Double> {
    val a = words[first]
    val b = words[last]
    val prevEnd = words.getOrNull(first - 1)?.end ?: 0.0
    val nextStart = words.getOrNull(last + 1)?.start ?: duration
    val inT = maxOf(a.start - LEAD_IN, prevEnd, 0.0).coerceAtMost(a.start)
    val outEnd = minOf(b.end + TAIL_OUT, nextStart, duration).coerceAtLeast(b.end.coerceAtMost(duration))
    val maxT = (duration - frame).coerceAtLeast(0.0)
    val from = inT.coerceIn(0.0, maxT)
    return from to (outEnd - frame).coerceIn(from, maxT)
}

/**
 * Marked sentences ([range], indices into the sentence list) and the [words] they were marked in. The numbers name other
 * sentences in another transcript, so the words go with them: the panel keeps the marks while the text view is away, and
 * a transcript changed meanwhile (as many sentences or more) must not show them on others.
 */
data class SentenceMarks(val range: IntRange, val words: List<SpeechLine>)

private const val PAUSE_SPLIT = 1.2
private const val LEAD_IN = 0.12
private const val TAIL_OUT = 0.2

/**
 * The text view in the source monitor: the clip's sentences with their times. Tap a sentence = it is marked (in/out)
 * and the source jumps there; tap another = the marks stretch to it; tap inside the marked part = clear. Without a
 * transcript: language and quality, then listen.
 */
@Composable
fun SourceTextView(
    item: Long,
    duration: Double,
    frame: Double,
    text: SourceText,
    pos: Double,
    modifier: Modifier,
    /** The marked sentences and the words they were marked in, kept by the panel so it can clear them after an edit. */
    selection: SentenceMarks?,
    onSelect: (SentenceMarks?) -> Unit,
    onMarks: (Double, Double) -> Unit,
    onSeek: (Double) -> Unit,
) {
    val haptics = rememberHaptics()
    val ctx = LocalContext.current
    val ac = AutoCaptions
    var words by remember(item) { mutableStateOf<List<SpeechLine>?>(null) }
    val marks by rememberUpdatedState(selection)
    LaunchedEffect(item, text.revision) {
        val now = text.words()
        // (the marked sentences are numbers into the words they were marked in: in others they name other sentences – also
        // when the transcript changed while this view was away – the in and out points stay, they are times)
        if (marks?.let { it.words != now } == true) onSelect(null)
        words = now
    }
    val ws = words
    val parts = remember(ws) { ws?.let { sentences(it) }.orEmpty() }
    // (only in the words they were marked in – before the effect above has cleared them; within the list, as reading a
    // sentence that is no longer crashed)
    val shown = remember(selection, ws, parts) {
        selection?.takeIf { it.words == ws }?.range?.takeIf { !it.isEmpty() && it.first >= 0 && it.last < parts.size }
    }
    var redo by remember(item) { mutableStateOf(false) }
    Column(modifier.background(K.Deep).testTag("sourceText")) {
        // which transcript this is: the source clip's (the sequence's is the edit page's other view)
        Text(stringResource(R.string.transcript_source_title), color = K.OnSurfaceVar, fontSize = 12.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.SemiBold,
            modifier = Modifier.padding(start = 16.dp, top = 6.dp).testTag("sourceText:title"))
        val busy = ac.progress
        when {
            // this clip being transcribed, or a model downloading (the download button below starts it)
            busy != null && (ac.item == item || ac.downloading) -> Column(Modifier.padding(16.dp)) {
                Text(ac.phase, color = K.OnSurface, fontSize = 13.sp)
                androidx.compose.material3.LinearProgressIndicator(progress = { busy }, Modifier.fillMaxWidth().padding(vertical = 8.dp), color = K.Primary)
                SpeechCancelButton()
            }
            ws == null -> {}
            ws.isEmpty() || redo -> Column(Modifier.verticalScroll(rememberScrollState()).padding(vertical = 8.dp)) {
                Text(stringResource(if (redo) R.string.transcript_redo_hint else R.string.source_text_empty), color = K.OnSurfaceVar, fontSize = 13.sp,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                // the last run's result ("No speech found" …) right under the hint, where it is seen
                ac.message?.let { Text(it, color = K.OnSurface, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp).testTag("src:message")) }
                val pick = rememberSpeechPick()
                SpeechPicker(pick, "src", words = true)
                val model = pick.model
                val ready = remember(model, ac.modelRevision, ac.running) { SpeechModels.ready(ctx, model) }
                when {
                    // the media panel's job and the timeline's share the one recognizer
                    ac.running -> Text(if (busy != null) stringResource(R.string.source_transcribing_other) else ac.phase, color = K.OnSurfaceVar, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp))
                    !ready -> PillButton(stringResource(R.string.titleui_download_model, ac.downloadBytes(ctx, model, pick.language) / 1_000_000), { haptics.confirm(); ac.downloadForWords(ctx, model, pick.language) },
                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("src:download"), icon = Ic.Download, filled = false)
                    else -> PillButton(stringResource(R.string.transcript_transcribe), { haptics.confirm(); redo = false; onSelect(null); text.transcribe(ctx, pick) },
                        Modifier.padding(horizontal = 14.dp, vertical = 6.dp).testTag("src:transcribe"), icon = Ic.Transcript)
                }
                if (redo) ToggleChip(stringResource(R.string.titleui_cancel), false, { redo = false }, Modifier.padding(horizontal = 14.dp))
            }
            else -> {
                Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 4.dp, top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    val sel = shown
                    Text(
                        if (sel == null) stringResource(R.string.source_text_hint)
                        else stringResource(R.string.source_text_selected, durText(ws[parts[sel.last].last].end - ws[parts[sel.first].first].start)),
                        color = if (sel == null) K.Outline else K.Primary, fontSize = 11.sp, modifier = Modifier.weight(1f),
                    )
                    FlatTextButton({ haptics.tick(); redo = true }, Modifier.testTag("src:redo")) {
                        Text(stringResource(R.string.transcript_redo), fontSize = 12.sp)
                    }
                }
                val list = rememberLazyListState()
                LazyColumn(Modifier.fillMaxWidth(), state = list) {
                    itemsIndexed(parts, key = { _, r -> r.first }) { si, r ->
                        val a = ws[r.first]; val b = ws[r.last]
                        val marked = shown != null && si in shown
                        val playing = pos >= a.start && pos < b.end
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).clip(RoundedCornerShape(10.dp))
                                .background(if (marked) K.PrimaryContainer else Color.Transparent)
                                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {
                                    haptics.tick()
                                    val sel = shown
                                    // tap = mark this sentence; another = stretch the marks to it; inside the marks = clear
                                    val next = when {
                                        sel != null && si in sel -> null
                                        sel == null -> si..si
                                        else -> minOf(sel.first, si)..maxOf(sel.last, si)
                                    }
                                    onSelect(next?.let { SentenceMarks(it, ws) })
                                    if (next != null) {
                                        val (i, o) = sentenceMarks(ws, parts[next.first].first, parts[next.last].last, duration, frame)
                                        onMarks(i, o)
                                        onSeek(i)
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                .testTag("src:s$si"),
                        ) {
                            Text(formatTc(a.start.toFloat()).substring(3, 8), color = if (marked) K.PrimarySoft else K.Outline, fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace, modifier = Modifier.width(48.dp).padding(top = 3.dp))
                            Text(
                                (r.first..r.last).joinToString(" ") { ws[it].text }, fontSize = 15.sp, lineHeight = 21.sp,
                                color = if (marked || playing) K.OnSurface else K.OnSurfaceVar,
                                fontWeight = if (playing) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}
