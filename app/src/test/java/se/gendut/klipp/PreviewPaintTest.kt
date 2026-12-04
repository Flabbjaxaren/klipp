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
}
