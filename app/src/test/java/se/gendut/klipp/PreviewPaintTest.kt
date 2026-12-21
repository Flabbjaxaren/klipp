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
