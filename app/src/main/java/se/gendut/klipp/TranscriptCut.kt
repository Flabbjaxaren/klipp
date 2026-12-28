package se.gendut.klipp

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.round
import se.gendut.klipp.engine.ProjectController.TxWord

/**
 * What deleting a range of transcript words does, said before it is done – the same rule as the engine's
 * transcript.extract (FilmCraft edit::extract): the words' range, widened to whole frames, is cut out of every track that
 * is targeted or sync-locked and not locked, and what comes after on those tracks moves earlier by its length. Other
 * tracks are left as they are. On every unlocked, sync-locked caption track (all the app makes, shown or hidden) a caption
 * wholly in the range goes and one across it is shortened, its text unchanged; a caption track that is locked or not
 * sync-locked is left as it is.
 *
 * Several sources at once (A15-F27): the words are picked by identity (the clip they are heard in and their place in its
 * transcript), so of two words that start together the picked one sets the range; the range runs from the picked words'
 * earliest start to their latest end. Every word on a cut track whose middle lies in the range goes with them – another
 * speaker's, the music's sung words, a track the view doesn't show – and [otherWords] lists them; the cut does exactly
 * that (the engine's words_cut is the same rule, and its transcript.extract lists the same words: [gone]). A word on a
 * track that is not cut stays – a picked one too ([keptWords]).
 *
 * The same word heard on two tracks at once – one clip copied to two tracks, or two microphones that heard the same words
 * at the same times – is one word in the view (a visual de-duplication, [transcriptLayout]) but two words to cut, one on
 * each track: the one on the other track is named with the words that go when its track is cut ([otherWords]), and with
 * the picked words that stay when it isn't ([keptWords]: the word is still heard there).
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
    /** Captions across the range's edge on the caption tracks that are cut: shortened, their text is not changed. */
    val captions: Int,
    /** Words that were not picked but go too: of other sources on the cut tracks, their middle in the range. */
    val otherWords: List<CutWord> = emptyList(),
    /** Captions wholly in the range on the caption tracks that are cut: they go. */
    val captionsGone: Int = 0,
    /** Captions in the range on caption tracks that are not cut (locked, or not sync-locked): they stay where they are. */
    val captionsKept: Int = 0,
    /** Picked words on a track that is not cut: they stay. */
    val keptWords: List<CutWord> = emptyList(),
    /** Every word the cut takes, by identity (clip, index in its transcript): the picked ones and all others. */
    val gone: List<Pair<Long, Int>> = emptyList(),
) {
    val length get() = end - start
    /** The tracks the [otherWords] are on, in order. */
    val otherTracks get() = otherWords.map { it.track }.distinct()
    /** The tracks the [keptWords] are on, in order. */
    val keptTracks get() = keptWords.map { it.track }.distinct()
}

/** A word a cut takes (or leaves): its text and the track (V1, A2 …) it is heard on. */
data class CutWord(val text: String, val track: String)

/**
 * [targeted]: the engine's targeted tracks (ids, [TrackDef.id]) – a track is cut when it is unlocked and targeted or
 * sync-locked; null: the target rows [targetVideo] / [targetAudio] stand for them. [captionTracksCut]: the caption tracks
 * (ids, [UiCaption.track]) the cut shortens – unlocked and sync-locked; null: all of them (the app makes no other).
 */
fun transcriptCut(
    wordStart: Float, wordEnd: Float, frame: Float,
    clips: List<Clip>, trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, captions: List<UiCaption>,
    tracks: List<TrackDef> = DEFAULT_TRACKS, targeted: Set<Long>? = null, captionTracksCut: Set<Long>? = null,
): TranscriptCut {
    val (start, end) = cutRange(wordStart.toDouble(), wordEnd.toDouble(), frame)
    return cutOf(start.toFloat(), end.toFloat(), clips, trackStates, targetVideo, targetAudio, captions, tracks, targeted, captionTracksCut)
}

/**
 * The words' range widened to whole frames as the engine widens it (its snap_outward): at least one frame. Counted in
 * Double: as Floats a word ending on a frame an hour in ended up a hair after it, and the summary took a frame more than
 * the cut – with a word there that stayed.
 */
private fun cutRange(wordStart: Double, wordEnd: Double, frame: Float): Pair<Double, Double> {
    val fps = rateOf(frame)
    val first = floor(wordStart * fps + 1e-4)
    val last = maxOf(ceil(wordEnd * fps - 1e-4), first + 1)
    return first / fps to last / fps
}

/** The frame rate whose frame is [frame] long, exact for whole rates and theirs × 1000/1001 (a Float's error grows with the time). */
private fun rateOf(frame: Float): Double {
    val r = 1.0 / frame
    return listOf(round(r), round(r * 1.001) / 1.001).firstOrNull { abs(it - r) < r * 1e-6 } ?: r
}

/** [transcriptCut] for the range [start]–[end], already whole frames. */
private fun cutOf(
    start: Float, end: Float,
    clips: List<Clip>, trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, captions: List<UiCaption>,
    tracks: List<TrackDef>, targeted: Set<Long>?, captionTracksCut: Set<Long>?,
): TranscriptCut {
    val cut = cutRows(trackStates, targetVideo, targetAudio, tracks, targeted)
    val withClips = clips.map { it.track }.distinct().sorted()
    val cutTracks = tracks.indices.filter { cut(it) && it in withClips }
    val hit = clips.filter { it.track in cutTracks && it.start < end - 1e-4f && it.end > start + 1e-4f }
    val later = clips.any { it.track in cutTracks && it.end > end + 1e-4f }
    val untouched = withClips.filter { !cut(it) }.mapNotNull { tracks.getOrNull(it)?.name }
    // (hidden ones too: the engine cuts a caption track whether it is shown or not)
    val inRange = captions.filter { it.start < end - 1e-4f && it.end > start + 1e-4f }
    val (cutCaps, keptCaps) = inRange.partition { captionTracksCut == null || it.track in captionTracksCut }
    val (capsGone, capsShort) = cutCaps.partition { it.start >= start - 1e-4f && it.end <= end + 1e-4f }
    return TranscriptCut(start, end, cutTracks.map { tracks[it].name }, hit.size, later, untouched, capsShort.size,
        captionsGone = capsGone.size, captionsKept = keptCaps.size)
}

/**
 * What deleting the [picked] words cuts: their range (earliest start to latest end, widened to whole frames) on the
 * tracks above, and the [all] words – every source's – that go with them ([TranscriptCut.otherWords]: every one, each on
 * its own track, the same word heard on another track too), the picked words that stay ([TranscriptCut.keptWords]: on a
 * track that isn't cut, or heard on one) and every word that goes by identity ([TranscriptCut.gone]).
 */
fun transcriptCut(
    picked: List<TxWord>, all: List<TxWord>, frame: Float,
    clips: List<Clip>, trackStates: List<TrackState>, targetVideo: Int, targetAudio: Int, captions: List<UiCaption>,
    tracks: List<TrackDef> = DEFAULT_TRACKS, targeted: Set<Long>? = null, captionTracksCut: Set<Long>? = null,
): TranscriptCut {
    val (s, e) = cutRange(picked.minOf { it.start }, picked.maxOf { it.end }, frame)
    val base = cutOf(s.toFloat(), e.toFloat(), clips, trackStates, targetVideo, targetAudio, captions, tracks, targeted, captionTracksCut)
    val cut = cutRows(trackStates, targetVideo, targetAudio, tracks, targeted)
    val cutsWord = { w: TxWord -> rowOf(w, tracks).let { it >= 0 && cut(it) } }
    // every word on a cut track whose middle lies in the range: what the engine's cut takes
    val gone = all.filter { w -> cutsWord(w) && w.mid >= s - 1e-5 && w.mid < e - 1e-5 }
    val keys = picked.mapTo(HashSet()) { it.key }
    val name = { w: TxWord -> tracks.getOrNull(rowOf(w, tracks))?.name ?: "A${w.track + 1}" }
    // every word that goes and wasn't picked, each on its own track – also the same word heard on another track (a second
    // microphone, a copy of the clip): the view shows it once, the cut takes it there too (A15-F27 review: it was left out)
    val others = gone.filter { w -> w.key !in keys }.map { CutWord(it.text, name(it)) }
    // the picked words on a track the cut doesn't reach, and the same words heard on such a track: they are still heard
    val twins = picked.mapTo(HashSet()) { it.twinKey }
    val kept = (picked.filterNot(cutsWord) + all.filter { w -> w.key !in keys && w.twinKey in twins && !cutsWord(w) }).map { CutWord(it.text, name(it)) }
    return base.copy(otherWords = others, keptWords = kept, gone = gone.map { it.clip to it.index })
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
