package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.SplitTails
import se.gendut.klipp.engine.TrackSnap

/**
 * A clip cut in two by an edit – not only the razor: an insert or an overwrite in its middle, a removed stretch – keeps
 * its grade, key and the rest on both pieces. The piece after the cut has a new id; it is found from the timeline
 * before and after the edit.
 */
class SplitTailsTest {
    private fun clip(id: Long, item: Long, start: Double, dur: Double, srcIn: Double, speed: Double = 1.0, reverse: Boolean = false, hold: Double? = null) =
        ClipSnap(id, item, "c$id", start, dur, srcIn, speed, null, reverse = reverse, hold = hold)
    private fun track(id: Long, vararg c: ClipSnap) = TrackSnap(id, "V$id", false, false, c.toList())

    @Test fun anInsertInTheMiddleOfAClip() {
        // clip 1: 2–5 s on the timeline (file 10–13 s); a half-second clip inserted at 3.5: the tail (id 9) moves on
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 2.0, 1.5, 10.0), clip(8, 3, 3.5, 0.5, 0.0), clip(9, 7, 4.0, 1.5, 11.5)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun anOverwriteInTheMiddleLeavesTwoEnds() {
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 2.0, 1.0, 10.0), clip(8, 3, 3.0, 1.0, 0.0), clip(9, 7, 4.0, 1.0, 12.0)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun theSameFileFromTheSourceOnceMoreIsAClipOfItsOwn() {
        // the file's 10.5–11.5 s inserted after the clip, which is whole as before: not a piece of it
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0), clip(8, 7, 5.0, 1.0, 10.5)))
        assertEquals(emptyMap<Long, Long>(), SplitTails.of(before, after, listOf(8L)))
        // and inserted into its middle: the tail is the clip's piece, the inserted clip is not
        val cut = listOf(track(1, clip(1, 7, 2.0, 1.0, 10.0), clip(8, 7, 3.0, 1.0, 10.5), clip(9, 7, 4.0, 2.0, 11.0)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, cut, listOf(8L, 9L)))
    }

    @Test fun aPartOfTheTailsOwnStretchInsertedIsNotThePiece() {
        // the file's 12–12.5 s inserted at the cut (3.0): it lies in the stretch the tail holds – the tail carries on where the clip ends
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 2.0, 1.0, 10.0), clip(8, 7, 3.0, 0.5, 12.0), clip(9, 7, 3.5, 2.0, 11.0)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun stretchesRemovedFromInsideAClipLeaveAllItsPieces() {
        // the file's 12–13 and 15–16 s removed and closed up (pauses): the pieces after each keep the clip's data
        val before = listOf(track(1, clip(1, 7, 0.0, 10.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 0.0, 2.0, 10.0), clip(8, 7, 2.0, 2.0, 13.0), clip(9, 7, 4.0, 4.0, 16.0)))
        assertEquals(mapOf(8L to 1L, 9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun aReversedClipsPieceHoldsTheEarlierPartOfTheFile() {
        // reversed: the clip's start plays the file's end – cut at 3.0, the head keeps 11–13, the tail 10–11
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0, reverse = true)))
        val after = listOf(track(1, clip(1, 7, 2.0, 2.0, 11.0, reverse = true), clip(8, 3, 4.0, 1.0, 0.0), clip(9, 7, 5.0, 1.0, 10.0, reverse = true)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun twoClipsOfOneFileOnATrackEachKeepTheirOwnPiece() {
        // the same stretch of the file twice (a clip and its copy), both cut by a range removed across the edit point
        val before = listOf(track(1, clip(1, 7, 0.0, 4.0, 10.0), clip(2, 7, 4.0, 4.0, 10.0)))
        val after = listOf(track(1, clip(1, 7, 0.0, 1.0, 10.0), clip(8, 7, 1.0, 1.0, 13.0), clip(2, 7, 2.0, 2.0, 10.0), clip(9, 7, 4.0, 1.0, 13.0)))
        // (both clips could have left either piece by the file's times: each piece follows what is left of its own clip)
        assertEquals(mapOf(8L to 1L, 9L to 2L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun speedDirectionTrackAndFileMustBeTheClips() {
        val before = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0, speed = 0.5)), track(2))
        fun got(piece: ClipSnap, onTrack: Long = 1) = SplitTails.of(before,
            listOf(track(1, *listOfNotNull(clip(1, 7, 2.0, 1.0, 10.0, speed = 0.5), piece.takeIf { onTrack == 1L }).toTypedArray()), track(2, *listOfNotNull(piece.takeIf { onTrack == 2L }).toTypedArray())), listOf(9L))
        assertEquals(mapOf(9L to 1L), got(clip(9, 7, 3.0, 2.0, 10.5, speed = 0.5)))
        assertEquals("another speed", emptyMap<Long, Long>(), got(clip(9, 7, 3.0, 1.0, 10.5, speed = 1.0)))
        assertEquals("the other direction", emptyMap<Long, Long>(), got(clip(9, 7, 3.0, 2.0, 10.5, speed = 0.5, reverse = true)))
        assertEquals("another file", emptyMap<Long, Long>(), got(clip(9, 8, 3.0, 2.0, 10.5, speed = 0.5)))
        assertEquals("another track", emptyMap<Long, Long>(), got(clip(9, 7, 3.0, 2.0, 10.5, speed = 0.5), onTrack = 2))
        assertEquals("outside the clip's stretch of the file", emptyMap<Long, Long>(), got(clip(9, 7, 3.0, 2.0, 11.0, speed = 0.5)))
    }

    @Test fun aHeldFramesPieces() {
        // a freeze frame (the file's 12 s held for 4 s) cut in two by an insert
        val before = listOf(track(1, clip(1, 7, 2.0, 4.0, 12.0, hold = 12.0)))
        val after = listOf(track(1, clip(1, 7, 2.0, 1.0, 12.0, hold = 12.0), clip(8, 3, 3.0, 1.0, 0.0), clip(9, 7, 4.0, 3.0, 12.0, hold = 12.0)))
        assertEquals(mapOf(9L to 1L), SplitTails.of(before, after, listOf(8L, 9L)))
    }

    @Test fun nothingNewNothingFound() {
        val t = listOf(track(1, clip(1, 7, 2.0, 3.0, 10.0)))
        assertEquals(emptyMap<Long, Long>(), SplitTails.of(t, t, emptyList()))
    }
}
