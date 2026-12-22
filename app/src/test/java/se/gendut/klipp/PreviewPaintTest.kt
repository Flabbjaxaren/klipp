package se.gendut.klipp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** F25: a forced preview never covers the player's valid frame with black or a raw still. */
class PreviewPaintTest {
    @Test fun aForcedPreviewLeavesThePlayersFrameInSight() {
        // a new look being built in: the player still shows a frame – nothing of the preview's until its stills are graded
        assertFalse(PreviewPaint.draws(allReady = false, force = true, playerShowing = true, hasLastPicture = false))
        // rebuilt, the player without a frame, but a last whole picture: that stands (the not-ready branch draws it)
        assertFalse(PreviewPaint.draws(allReady = false, force = true, playerShowing = false, hasLastPicture = true))
        // nothing else to show at all: what there is
        assertTrue(PreviewPaint.draws(allReady = false, force = true, playerShowing = false, hasLastPicture = false))
        // ready: always
        assertTrue(PreviewPaint.draws(allReady = true, force = false, playerShowing = true, hasLastPicture = false))
        assertFalse(PreviewPaint.draws(allReady = false, force = false, playerShowing = false, hasLastPicture = false))
    }

    /** The player built again while it plays: its last frame stands on the surface – black never goes over it. */
    @Test fun aRebuildWhilePlayingNeverPaintsBlack() {
        assertFalse(PreviewPaint.draws(allReady = false, force = true, playerShowing = false, hasLastPicture = false, playing = true))
        assertTrue(PreviewPaint.draws(allReady = true, force = true, playerShowing = false, hasLastPicture = false, playing = true))
    }

    /** Green screen on a clip that has a mask already is a pass more: the player is built again for it. */
    @Test fun aKeyBesideAMaskIsAnotherStructure() {
        val mask = se.gendut.klipp.engine.LayerFx(mask = se.gendut.klipp.engine.LayerMask())
        fun key(l: se.gendut.klipp.engine.LayerFx) = se.gendut.klipp.engine.LiveGrades.structureKey(mapOf(1L to se.gendut.klipp.engine.ClipGrade(layer = l)))
        org.junit.Assert.assertNotEquals(key(mask), key(mask.copy(key = se.gendut.klipp.engine.ChromaKey())))
    }
}

/** Test 588: what a paused rebuild and a scrub's landing may show. */
class PausedLandingTest {
    /** A clip moved while paused rebuilds the player: its last frame stays on the surface – black never goes over it. */
    @Test fun aPausedRebuildNeverPaintsBlackOverTheHeldFrame() {
        assertFalse(PreviewPaint.draws(allReady = false, force = true, playerShowing = false, hasLastPicture = false, surfaceHeld = true))
        // the finished stills still may (graded, the same place)
        assertTrue(PreviewPaint.draws(allReady = true, force = true, playerShowing = false, hasLastPicture = false, surfaceHeld = true))
        // a surface just attached holds nothing of the player's: what there is
        assertTrue(PreviewPaint.draws(allReady = false, force = true, playerShowing = false, hasLastPicture = false, surfaceHeld = false))
    }

    /** A layer's pick is shown once a new frame is on its surface – not by the pick's word alone, nor before. */
    @Test fun aLayersPickCountsWhenItsFrameIsOnTheSurface() {
        // found, the surface still at the frame from before the scrub: not yet
        assertFalse(PickShown.done(stamp = 100, stampAtStart = 100, found = true, msSinceDone = 50))
        // a new frame there: shown
        assertTrue(PickShown.done(stamp = 200, stampAtStart = 100, found = true, msSinceDone = 0))
        // the slot repeats the picture already there (no new stamp): after a short wait
        assertTrue(PickShown.done(stamp = 100, stampAtStart = 100, found = true, msSinceDone = PickShown.FOUND_MS))
        // given up and sought plainly: that seek's frame, or a longer wait
        assertFalse(PickShown.done(stamp = 100, stampAtStart = 100, found = false, msSinceDone = PickShown.FOUND_MS))
        assertTrue(PickShown.done(stamp = 100, stampAtStart = 100, found = false, msSinceDone = PickShown.FALLBACK_MS))
        // no surface yet (stamp 0) is no frame
        assertFalse(PickShown.done(stamp = 0, stampAtStart = 100, found = true, msSinceDone = 10))
    }
}
