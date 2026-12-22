package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.CutSeek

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
    @Test fun stoppingOnlyScrubsForAnExternalMove() {
        fun action(ph: Float, last: Float? = null, snap: Float = -1f, live: Boolean = false) =
            ScrubLanding.action(ph, last, 2f, snap, live, 25.0)
        assertEquals(ScrubLanding.Action.IGNORE, action(2f))
        assertEquals(ScrubLanding.Action.START, action(5f))
        assertEquals(ScrubLanding.Action.END, action(2.04f, snap = 2.04f))
        assertEquals(ScrubLanding.Action.END, action(5f, last = 5f, live = true))
        assertEquals(ScrubLanding.Action.IGNORE, action(5f, last = 5f))
    }

    @Test fun liveEditDefersOnlyActualMovesUntilRelease() {
        val cursor = ScrubLanding.Cursor(2f)
        fun sample(ph: Float, live: Boolean) = cursor.sample(ph, 2f, -1f, live, 25.0)
        assertEquals(ScrubLanding.Action.END, sample(2f, true))
        assertEquals(ScrubLanding.Action.IGNORE, sample(2f, false))
        assertEquals(ScrubLanding.Action.END, sample(2f, true))
        assertEquals(ScrubLanding.Action.END, sample(2.04f, true))
        assertEquals(ScrubLanding.Action.START, sample(2.04f, false))
        assertEquals(ScrubLanding.Action.IGNORE, sample(2.04f, false))
    }

    @Test fun exactFallbackDelayCountsFromLanding() {
        assertEquals(700L, ScrubLanding.fallbackDelayMs(0))
        assertEquals(1L, ScrubLanding.fallbackDelayMs(699))
        assertEquals(0L, ScrubLanding.fallbackDelayMs(700))
        assertEquals(0L, ScrubLanding.fallbackDelayMs(2000))
    }

    @Test fun pausedGapSeeksFloorEverySlotAcrossAFullRateCycle() {
        val empty = doubleArrayOf()
        for ((num, den) in listOf(24000 to 1001, 25 to 1, 30000 to 1001, 30 to 1, 50 to 1, 60 to 1)) {
            val fps = num.toDouble() / den
            for (slot in 0..num) {
                val expected = slot * 1000L * den / num
                assertEquals(expected, CutSeek.ms(slot / fps, empty, fps, playing = false))
            }
        }
        val t = 242 / 30.0
        assertEquals(8066L, CutSeek.ms(t, doubleArrayOf(1.0), 30.0, false))
        assertEquals(8067L, CutSeek.ms(t, empty, 30.0, true))
        assertEquals(8068L, CutSeek.ms(t, doubleArrayOf(t), 30.0, false))
    }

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

class ScrubLandingTest {
    @Test fun frozenAndHeldScenesShareOnlyTheSamePicture() {
        val picture = ScrubLanding.Picture(revision = 8, grade = 3, shownKey = null)
        // Background decode and cache updates leave the scene's remember key unchanged.
        fun checkFreeze(current: ScrubLanding.Picture, expected: Boolean) {
            for (held in listOf(false, true)) {
                assertEquals(expected, ScrubLanding.freeze(landing = picture == current, scene = true,
                    holding = held, complete = true, held = held))
            }
        }
        checkFreeze(picture.copy(), true)
        checkFreeze(picture.copy(revision = 9), false)
        checkFreeze(picture.copy(grade = 4), false)
        val key = picture.copy(shownKey = 7L to 1)
        checkFreeze(key, false)
        assertFalse(key == key.copy(shownKey = 7L to 2))
    }

    @Test fun onlyACompleteHeldFallbackCanReplaceTheSceneDuringLanding() {
        assertTrue(ScrubLanding.freeze(landing = true, scene = true, holding = false, complete = true))
        assertTrue(ScrubLanding.freeze(landing = true, scene = true, holding = true, complete = false))
        assertFalse(ScrubLanding.freeze(landing = true, scene = true, holding = true, complete = true))
        assertFalse(ScrubLanding.freeze(landing = true, scene = false, holding = false, complete = false))
        assertFalse(ScrubLanding.freeze(landing = false, scene = true, holding = false, complete = false))
    }

    @Test fun theGridMustImproveOnThePlayerAndNeverBacktrackFromANearerStill() {
        assertFalse(ScrubLanding.nearer(12.0, 10.0, 11.0, player = true))
        assertFalse(ScrubLanding.nearer(11.0, 10.0, 12.0, player = true))
        assertTrue(ScrubLanding.nearer(9.0, 10.0, 11.0, player = true))
        assertFalse(ScrubLanding.nearer(9.0, 5.0, 10.0, player = false))
        assertTrue(ScrubLanding.nearer(9.0, 10.0, 10.0, player = false))
    }

    @Test fun aPickForTheOldSlotDoesNotOpenTheGateBeforeTheNextTick() {
        val layer = LayerLanding()
        layer.picked(0, 11)
        assertTrue(layer.shown(0, 11, 100))
        assertFalse(layer.shown(0, 12, 100))
        assertFalse(layer.shown(1, 11, 100))
        layer.seek(100)
        assertFalse(layer.shown(0, 11, 200))
        layer.picked(0, 12)
        assertTrue(layer.shown(0, 12, 200))
    }

    @Test fun plainSeeksNeedANewPictureOrAFirstFrameForTheRepeatedSample() {
        val layer = LayerLanding()
        layer.seek(100)
        layer.plain(0, 7)
        assertFalse(layer.shown(0, 7, 100))
        assertTrue(layer.shown(0, 7, 200))
        layer.seek(200)
        layer.plain(0, 8)
        layer.first(1)
        assertFalse(layer.shown(0, 8, 200))
        layer.first(0)
        assertTrue(layer.shown(0, 8, 200))
        layer.seek(200)
        layer.plain(0, 9)
        assertFalse(layer.shown(0, 9, 200))
    }

    @Test fun twoPlainSeeksCanShareTheFirstSampleAfterBothPositions() {
        val layer = LayerLanding()
        layer.plain(0, 5)
        assertTrue(layer.repeats(0, 100, 160, 180, 190000))
        assertFalse(layer.repeats(0, 100, 160, 191, 190000))
        assertFalse(layer.repeats(0, 100, 160, 140, 190000))
        layer.seek(100)
        layer.plain(0, 6, repeated = true)
        assertTrue(layer.shown(0, 6, 100))
    }

    @Test fun toleranceReusesAStandingPictureButNeverCancelsAnOutstandingSeek() {
        assertTrue(LayerSync.decide(0, 100, 0, 115, false, true, 0).seekMs == null)
        assertTrue(LayerSync.decide(0, 100, 0, 116, false, true, 0).seekMs == 116L)
        val layer = LayerLanding()
        layer.plain(0, 1)
        layer.plain(0, 2)
        assertTrue(layer.shown(0, 2, 100))
        layer.seek(100)
        layer.plain(0, 3)
        layer.plain(0, 4)
        assertFalse(layer.shown(0, 4, 100))
        assertTrue(layer.shown(0, 4, 200))
    }
}
