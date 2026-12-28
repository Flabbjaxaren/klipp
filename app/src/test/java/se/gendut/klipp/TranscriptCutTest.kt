package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ProjectController.TxWord

/** What deleting transcript words cuts, said before (TranscriptCut.kt) – the engine's rule: targeted or sync-locked, unlocked tracks. */
class TranscriptCutTest {
    private val f = 0.04f
    // tracks by index: 0 V3, 1 V2, 2 V1, 3 A1, 4 A2, 5 A3
    private fun clip(id: Long, track: Int, start: Float, len: Float) = Clip(id, "c$id", if (track <= 2) ClipKind.VIDEO else ClipKind.AUDIO, track, start, len, 0f, len, 0)
    private val clips = listOf(clip(1, 2, 0f, 10f), clip(2, 3, 0f, 10f), clip(3, 1, 2f, 3f), clip(4, 4, 12f, 2f))

    @Test fun targetedAndSyncLockedTracksAreCutAndTheRestMovesEarlier() {
        // V1 and A1 targeted, everything sync-locked (the default)
        val c = transcriptCut(3.01f, 4.49f, f, clips, List(6) { TrackState() }, 2, 3, emptyList())
        assertEquals(3.0f, c.start, 1e-4f)
        assertEquals(4.52f, c.end, 1e-4f)
        assertEquals(listOf("V2", "V1", "A1", "A2"), c.tracks)
        // V2's clip (2–5 s), V1's and A1's: three clips touched; A2's clip after it moves earlier
        assertEquals(3, c.clips)
        assertTrue(c.laterMoves)
        assertTrue(c.untouched.isEmpty())
    }

    @Test fun tracksNeitherTargetedNorSyncLockedOrLockedStay() {
        val states = List(6) { i -> when (i) { 1 -> TrackState(syncLock = false); 4 -> TrackState(locked = true); else -> TrackState() } }
        val c = transcriptCut(3f, 4f, f, clips, states, 2, 3, emptyList())
        assertEquals(listOf("V1", "A1"), c.tracks)
        assertEquals(listOf("V2", "A2"), c.untouched)
        assertEquals(2, c.clips)
    }

    @Test fun nothingTargetedNorSyncLockedCutsNothing() {
        val c = transcriptCut(3f, 4f, f, clips, List(6) { TrackState(syncLock = false) }, -1, -1, emptyList())
        assertTrue(c.tracks.isEmpty())
        assertEquals(0, c.clips)
        assertFalse(c.laterMoves)
    }

    /**
     * The captions as the engine's extract treats them: on an unlocked, sync-locked caption track – shown or hidden – one
     * wholly in the range goes and one across its edge is shortened (its text unchanged); a locked or not sync-locked caption
     * track keeps its captions where they are. (The summary counted every shown caption in the range as one that keeps its
     * text, and left out a hidden track's.)
     */
    @Test fun captionsInTheRangeGoAreShortenedOrStayAsTheEngineCutsThem() {
        val caps = listOf(UiCaption(1, 2.5f, 3.5f, "a", track = 7), UiCaption(2, 5f, 6f, "b", track = 7), UiCaption(3, 3.2f, 3.4f, "hidden", track = 8, hidden = true),
            UiCaption(4, 3.0f, 4.0f, "whole", track = 7), UiCaption(5, 3.5f, 3.8f, "locked", track = 9))
        val c = transcriptCut(3f, 4f, f, clips, List(6) { TrackState() }, 2, 3, caps, captionTracksCut = setOf(7L, 8L))
        assertEquals(1, c.captions)
        assertEquals(2, c.captionsGone)
        assertEquals(1, c.captionsKept)
        // a bridge that doesn't say: every caption track is cut (the app makes no other)
        val all = transcriptCut(3f, 4f, f, clips, List(6) { TrackState() }, 2, 3, caps)
        assertEquals(listOf(1, 3, 0), listOf(all.captions, all.captionsGone, all.captionsKept))
    }

    private val rows = trackRows(3, 3, listOf(1L, 2L, 3L), listOf(11L, 12L, 13L))
    private fun word(text: String, s: Double, e: Double, track: Int, index: Int = 0) =
        TxWord(0, text, s, e, clip = track + 1L, index = index, item = track + 1L, track = track, trackId = 11L + track)
    private val long = (0..1).map { k -> Clip(k + 1L, "c$k", ClipKind.AUDIO, rows.audioRow(k), 0f, 4000f, 0f, 4000f, 0) }

    /**
     * An hour in, a word ending on a frame (3600.12 s = frame 90003 at 25 fps): the cut ends there and leaves the word that
     * begins there. (Counted as Floats the summary ended a frame later and named that word as one that goes.)
     */
    @Test fun aWordEndingOnAFrameAnHourInIsCutThereAndNotAFrameLater() {
        val last = word("sista", 3599.5, 3600.12, 0)
        val next = word("nästa", 3600.12, 3600.14, 1)
        val c = transcriptCut(listOf(last), listOf(last, next), f, long, List(rows.size) { TrackState() }, -1, -1, emptyList(), rows)
        assertEquals(90003, Math.round(c.end / f.toDouble()).toInt())
        assertEquals(emptyList<CutWord>(), c.otherWords)
        assertEquals(listOf(last.key), c.gone)
    }

    /** A word without any length on a frame: the engine cuts that frame, and so says the summary (Delete was dimmed). */
    @Test fun aWordWithoutLengthOnAFrameTakesThatFrame() {
        val w = word("å", 1.0, 1.0, 0)
        val c = transcriptCut(listOf(w), listOf(w), f, long, List(rows.size) { TrackState() }, -1, -1, emptyList(), rows)
        assertEquals(1.0f, c.start, 1e-4f)
        assertEquals(1.04f, c.end, 1e-4f)
        assertEquals(listOf(w.key), c.gone)
    }
}
