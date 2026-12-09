package se.gendut.klipp

import kotlin.math.ceil
import kotlin.math.floor
import se.gendut.klipp.engine.ProjectController.TxWord

/**
 * What deleting a range of transcript words does, said before it is done – the same rule as the engine's
 * transcript.extract (FilmCraft edit::extract): the words' range, widened to whole frames, is cut out of every track that
 * is targeted or sync-locked and not locked, and what comes after on those tracks moves earlier by its length. Other
 * tracks are left as they are. Captions in the range keep their text (the engine shortens a sync-locked caption track's
 * captions, it never edits their words).
 *
 * Several sources at once (A15-F27): the words are picked by identity (the clip they are heard in and their place in its
 * transcript), so of two words that start together the picked one sets the range; the range runs from the picked words'
 * earliest start to their latest end. Every word on a cut track whose middle lies in the range goes with them – another
 * speaker's, the music's sung words, a track the view doesn't show – and [otherWords] lists them; the cut does exactly
 * that (the engine's words_cut is the same rule). A word on a track that is not cut stays.
 */
data class TranscriptCut(
    /** The range cut out (timeline seconds, whole frames). */
    val start: Float,
    val end: Float,
    /** The tracks cut (V1, A1 …) and the clips on them that the range touches. */
    val tracks: List<String>,
    val clips: Int,
    /** Something after the range on the cut tracks: it moves earlier by [length]. */
    val laterMoves: Boolean,
    /** Tracks with clips that are left as they are (not targeted, not sync-locked, or locked): they may fall out of step. */
    val untouched: List<String>,
    /** Captions in the range: their text is not changed. */
    val captions: Int,
    /** Words that were not picked but go too: of other sources on the cut tracks, their middle in the range. */
    val otherWords: List<CutWord> = emptyList(),
) {
    val length get() = end - start
    /** The tracks the [otherWords] are on, in order. */
    val otherTracks get() = otherWords.map { it.track }.distinct()
}

/** A word a cut takes: its text and the track (V1, A2 …) it is heard on. */
data class CutWord(val text: String, val track: String)

/**
 * [targeted]: the engine's targeted tracks (ids, [TrackDef.id]) – a track is cut when it is unlocked and targeted or
 * sync-locked; null: the target rows [targetVideo] / [targetAudio] stand for them.
 */
fun transcriptCut(
    wordStart: Float, wordEnd: Float, frame: Float,
    clips: List<Clip>, trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, captions: List<UiCaption>,
    tracks: List<TrackDef> = DEFAULT_TRACKS, targeted: Set<Long>? = null,
): TranscriptCut {
    val start = floor(wordStart / frame + 1e-4f) * frame
    val end = ceil(wordEnd / frame - 1e-4f) * frame
    val cut = cutRows(trackStates, targetVideo, targetAudio, tracks, targeted)
    val withClips = clips.map { it.track }.distinct().sorted()
    val cutTracks = tracks.indices.filter { cut(it) && it in withClips }
    val hit = clips.filter { it.track in cutTracks && it.start < end - 1e-4f && it.end > start + 1e-4f }
    val later = clips.any { it.track in cutTracks && it.end > end + 1e-4f }
    val untouched = withClips.filter { !cut(it) }.mapNotNull { tracks.getOrNull(it)?.name }
    val caps = captions.count { !it.hidden && it.start < end - 1e-4f && it.end > start + 1e-4f }
    return TranscriptCut(start, end, cutTracks.map { tracks[it].name }, hit.size, later, untouched, caps)
}

/**
 * What deleting the [picked] words cuts: their range (earliest start to latest end, widened to whole frames) on the
 * tracks above, and the [all] words – every source's – that go with them ([TranscriptCut.otherWords]; the same word
 * heard through another clip at once counts as the picked one).
 */
fun transcriptCut(
    picked: List<TxWord>, all: List<TxWord>, frame: Float,
    clips: List<Clip>, trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, captions: List<UiCaption>,
    tracks: List<TrackDef> = DEFAULT_TRACKS, targeted: Set<Long>? = null,
): TranscriptCut {
    val base = transcriptCut(picked.minOf { it.start }.toFloat(), picked.maxOf { it.end }.toFloat(), frame, clips, trackStates, targetVideo, targetAudio, captions, tracks, targeted)
    val cut = cutRows(trackStates, targetVideo, targetAudio, tracks, targeted)
    val keys = picked.mapTo(HashSet()) { it.key }
    val twins = picked.mapTo(HashSet()) { it.twinKey }
    val (s, e) = base.start.toDouble() to base.end.toDouble()
    val others = all.filter { w ->
        val row = rowOf(w, tracks)
        row >= 0 && cut(row) && w.mid >= s - 1e-5 && w.mid < e - 1e-5 && w.key !in keys && w.twinKey !in twins
    }.distinctBy { it.twinKey }.map { CutWord(it.text, tracks[rowOf(it, tracks)].name) }
    return base.copy(otherWords = others)
}

/** Whether a row's track is cut: unlocked, and targeted (the engine's list, else the target rows) or sync-locked. */
private fun cutRows(trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, tracks: List<TrackDef>, targeted: Set<Long>?): (Int) -> Boolean = { i ->
    val t = trackStates.getOrNull(i) ?: TrackState()
    val aimed = if (targeted != null) tracks.getOrNull(i)?.id in targeted else i == targetVideo || i == targetAudio
    !t.locked && (aimed || t.syncLock)
}

/** The timeline row of the audio track a word is heard on (by its id, else by its place among the audio tracks). */
private fun rowOf(w: TxWord, tracks: List<TrackDef>): Int =
    tracks.indexOfFirst { it.id == w.trackId && it.kind == TrackKind.AUDIO }.takeIf { it >= 0 }
        ?: tracks.audioRow(w.track).takeIf { it in tracks.indices && tracks[it].kind == TrackKind.AUDIO } ?: -1
