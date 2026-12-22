package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap

/** Which clip of a track the scrub preview shows at a time – above all on a clip's very end. */
class PreviewClipAtTest {
    @Test fun loopPreservesLastSlotAndRejectsIncomingFrameEvenWithRounding() {
        for (fps in listOf(24.0, 25.0, 30000.0 / 1001, 30.0, 60.0, 120.0)) {
            for (slot in listOf(1, 366, 120000)) {
                val boundary = monitorLoopBoundary((slot / fps).toFloat().toDouble(), fps)
                org.junit.Assert.assertTrue(Math.round((slot - 1) * 1e6 / fps) + 1 < boundary)
                org.junit.Assert.assertTrue(Math.round(slot * 1e6 / fps) - 1 >= boundary)
            }
        }
        assertEquals(Long.MAX_VALUE, monitorLoopBoundary(null, 30.0))
    }

    private fun clip(id: Long, start: Double, end: Double) = ClipSnap(id, 1, "c$id", start, end - start, 0.0, 1.0, null)

    /**
     * An upper track's clip ending in the middle of the film (on the cut where the clip under it changes, or anywhere):
     * the frame right after its end is the picture under it – it isn't laid over that (it was: the clip on V2 showed
     * over V1's next clip on the frame after it, paused there).
     */
    @Test fun anUpperClipIsNotShownOnTheFrameAfterItsEnd() {
        val v2 = listOf(clip(1, 30.0, 41.88))
        assertEquals(1L, previewClipAt(v2, 41.84, 50.04)?.id)
        assertNull(previewClipAt(v2, 41.88, 50.04))
        // (the playhead a Float: a hair after or before the end is the same frame)
        assertNull(previewClipAt(v2, 41.880001, 50.04))
        assertNull(previewClipAt(v2, 41.8799995, 50.04))
    }

    /** The main player's picture stands in for the whole one only where no other clip shows with it. */
    @Test fun theSurfaceStandsInOnlyForAClipAloneInThePicture() {
        fun q(vararg tracks: List<ClipSnap>) = SequenceSnap(1080, 1920, 20.0,
            tracks.mapIndexed { i, c -> TrackSnap(i + 1L, "V${i + 1}", false, false, c) }, emptyList())
        val v1 = listOf(clip(1, 0.0, 5.0), clip(2, 5.0, 10.0))
        val two = q(v1, listOf(clip(3, 7.0, 9.0)))
        org.junit.Assert.assertTrue(aloneInPicture(two, 5.0)); org.junit.Assert.assertTrue(aloneInPicture(two, 6.9))
        org.junit.Assert.assertFalse(aloneInPicture(two, 7.0)); org.junit.Assert.assertFalse(aloneInPicture(two, 8.0))
        org.junit.Assert.assertTrue(aloneInPicture(two, 9.0)); org.junit.Assert.assertFalse(aloneInPicture(null, 0.0))
    }

    /** A standing picture gives way 300 ms after the first move, however often it is asked. */
    @Test fun theStandingPictureGivesWayOnceThePlaceIsAnother() {
        val leave = LeaveTime()
        org.junit.Assert.assertFalse(leave.reached(false, 1_000)); org.junit.Assert.assertFalse(leave.reached(false, 9_000))
        org.junit.Assert.assertFalse(leave.reached(true, 10_000))
        // (the scrub over: the picture is still an old one)
        org.junit.Assert.assertFalse(leave.reached(false, 10_200)); org.junit.Assert.assertTrue(leave.reached(false, 10_300))
        org.junit.Assert.assertTrue(leave.reached(true, 10_400))
    }

    /** At the film's end the player stands on its last frame: the clip ending there still shows. */
    @Test fun atTheFilmsEndTheLastClipStillShows() {
        val v1 = listOf(clip(1, 0.0, 10.0), clip(2, 10.0, 50.04))
        assertEquals(2L, previewClipAt(v1, 50.04, 50.04)?.id)
        // on a cut: the next clip, never the one ending there
        assertEquals(2L, previewClipAt(v1, 10.0, 50.04)?.id)
        assertEquals(2L, previewClipAt(v1, 9.9999995, 50.04)?.id)
    }

    private fun track(id: Long, vararg clips: ClipSnap) =
        TrackSnap(id, "V$id", false, false, clips.toList())

    private fun sequence(vararg video: TrackSnap) =
        SequenceSnap(1080, 1920, 16 + 16.0 / 30, video.toList(), emptyList())

    @Test fun incomingFrameIsIndependentOfTheOutgoingTrack() {
        for (fps in listOf(24000.0 / 1001, 24.0, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)) {
            val slot = Math.round(11.3 * fps)
            val cut = slot / fps
            for (shift in listOf(-0.001, 0.0, 0.001)) {
                val a = clip(1, 0.0, cut + shift)
                val b = clip(2, cut + shift, 16.0).copy(item = 2L, sourceIn = 1.25, speed = 0.5)
                for (q in listOf(sequence(track(1, a, b)), sequence(track(1, b), track(2, a)),
                    sequence(track(1, a), track(2, b)), sequence(track(1, b)))) {
                    assertNull(pausedPreviewEdge(q, slot - 1, fps))
                    // (the cut a hair after the frame's time: the player's frame lies before it, and the clip's own picture is held)
                    assertEquals(if (shift > 0) PausedEdge(slot, setOf(2L)) else null, pausedPreviewEdge(q, slot, fps))
                    assertNull(pausedPreviewEdge(q, slot + 1, fps))
                }
            }
        }
    }

    @Test fun onlyTheExactEmptyEdgeHoldsThePreviousFrame() {
        val a = clip(1, 0.0, 11.3)
        val b = clip(2, 11.3, 16.0)
        val gap = sequence(track(1, clip(2, 340.0 / 30, 16.0)), track(2, a))
        val last = PausedEdge(338, setOf(1L))
        assertEquals(last, pausedPreviewEdge(gap, 339, 30.0))
        assertEquals(false, hasPreviewVideo(gap, 11.3))
        assertNull(pausedPreviewEdge(gap, 340, 30.0))
        assertEquals(last, pausedPreviewEdge(sequence(track(1, b).copy(enabled = false), track(2, a)), 339, 30.0))
        assertEquals(last, pausedPreviewEdge(sequence(track(1, a, b.copy(enabled = false))), 339, 30.0))
        assertNull(pausedPreviewEdge(sequence(track(1, a)), 0, 30.0))
        assertNull(pausedPreviewEdge(sequence(track(1, a.copy(enabled = false))), 339, 30.0))
        assertNull(pausedPreviewEdge(sequence(track(1, a).copy(enabled = false)), 339, 30.0))
    }

    @Test fun aContinuingClipTitleOrCaptionPreventsTheHold() {
        val a = track(2, clip(1, 0.0, 11.3))
        for (id in listOf(1L, 3L)) {
            val b = track(id, clip(2, 6.0, 12.0))
            assertNull(pausedPreviewEdge(sequence(a, b), 339, 30.0))
            val title = clip(3, 11.3, 13.0).copy(text = se.gendut.klipp.engine.TextSnap("Title", 24.0, null, null))
            assertNull(pausedPreviewEdge(sequence(a, track(id, title)), 339, 30.0))
        }
        val cap = se.gendut.klipp.engine.CaptionSnap(5, 11.3, 1.0, "Caption")
        assertNull(pausedPreviewEdge(sequence(a).copy(captions = listOf(cap)), 339, 30.0))
    }

    @Test fun oneFrameClipIntoAudioTailUsesExactlyOnePreviousProjectFrame() {
        for (fps in listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)) {
            for (id in 1L..3L) for (shift in listOf(-0.001, 0.0, 0.001)) {
                val a = clip(1, 338 / fps + shift, 339 / fps + shift).copy(sourceIn = 1.25, speed = 0.5)
                val q = sequence(track(id, a)).copy(audio = listOf(track(4, clip(5, 0.0, 16.0))))
                assertEquals(PausedEdge(338, setOf(1L)), pausedPreviewEdge(q, 339, fps))
                assertNull(pausedPreviewEdge(q, 340, fps))
            }
        }
    }

    /** Test 593: the last frame on the film's end, nothing from the slot after it on – while dragging as at rest. */
    @Test fun pastTheFilmNothingShows() {
        for (fps in listOf(24.0, 25.0, 30000.0 / 1001, 30.0, 60.0)) {
            val end = Math.round(16.8 * fps) / fps
            assertEquals(false, pastFilm(end, end - 1 / fps, fps))
            assertEquals(false, pastFilm(end, end, fps))
            assertEquals(true, pastFilm(end, end + 1 / fps, fps))
            assertEquals(true, pastFilm(end, end + 2.4, fps))
        }
        assertEquals(false, pastFilm(null, 3.0, 30.0))
    }

    /** Test 590: an edge or a transition under a clip that covers the frame is not looked at; a visible one still is. */
    @Test fun whatACoveringClipHidesDecidesNothing() {
        val off = track(1, clip(1, 0.0, 11.3), clip(2, 11.3004, 16.0))
        val top = track(2, clip(3, 10.0, 15.0))
        assertNull(pausedPreviewEdge(sequence(off, top), 339, 30.0) { 1 })
        // seen again on the slot itself, or only on the one before (the covering clip ends here): the edge counts
        assertEquals(PausedEdge(339, setOf(2L, 3L)), pausedPreviewEdge(sequence(off, top), 339, 30.0) { if (it == 339L) 0 else 1 })
        // a dissolve under the covering clip doesn't keep the late clip above from its own picture
        val dissolve = track(1, clip(1, 0.0, 11.3), clip(2, 11.3, 16.0)).copy(transitions = listOf(TransitionSnap(5, "dissolve", 11.1, 0.4, 1, 2)))
        val late = track(2, clip(3, 10.0, 11.3004), clip(4, 11.3004, 16.0))
        assertNull(pausedPreviewEdge(sequence(dissolve, late), 339, 30.0))
        assertEquals(PausedEdge(339, setOf(4L)), pausedPreviewEdge(sequence(dissolve, late), 339, 30.0) { 1 })
        // (a title under the covering clip is drawn over it all the same)
        val title = clip(6, 0.0, 11.3).copy(text = se.gendut.klipp.engine.TextSnap("Title", 24.0, null, null))
        assertEquals(PausedEdge(338, setOf(6L, 3L)), pausedPreviewEdge(sequence(track(1, title), track(2, clip(3, 5.0, 11.3))), 339, 30.0) { if (it < 339) 1 else 0 })
        // out into nothing: the last frame's own clips, those that were seen
        assertEquals(PausedEdge(338, setOf(3L)), pausedPreviewEdge(sequence(track(1, clip(1, 0.0, 11.3)), track(2, clip(3, 5.0, 11.3))), 339, 30.0) { if (it < 339) 1 else 0 })
    }

    @Test fun continuingLayerRemainsAndTransitionsKeepTheirOwnRenderer() {
        val base = track(1, clip(1, 0.0, 11.3), clip(2, 11.3, 16.0))
        val top = track(2, clip(3, 10.0, 15.0))
        assertNull(pausedPreviewEdge(sequence(base, top), 339, 30.0))
        val off = track(1, clip(1, 0.0, 11.3), clip(2, 11.3004, 16.0))
        assertEquals(PausedEdge(339, setOf(2L, 3L)), pausedPreviewEdge(sequence(off, top), 339, 30.0))
        // the clip above ends a hair after the frame's time: the player still shows it
        assertEquals(PausedEdge(339, setOf(2L)), pausedPreviewEdge(sequence(base, track(2, clip(3, 10.0, 11.3004))), 339, 30.0))
        val transition = TransitionSnap(5, "dissolve", 11.1, 0.4, 1, 2)
        assertNull(pausedPreviewEdge(sequence(base.copy(transitions = listOf(transition)), top), 339, 30.0))
    }

    @Test fun everyTrackAgreesOnGapsAndTheProjectsLastFrame() {
        val c = clip(7, 1.0, 3.0)
        for (index in 0..2) {
            val tracks = List(3) { i -> if (i == index) track(i + 1L, c) else track(i + 1L) }
            val q = sequence(*tracks.toTypedArray())
            for ((time, visible) in listOf(0.0 to false, 1.0 to true, 2.96 to true, 3.0 to false, 4.0 to false)) {
                assertEquals(visible, hasPreviewVideo(q, time))
                assertEquals(visible, previewClipAt(tracks[index].clips, time, q.duration) != null)
            }
            assertEquals(true, hasPreviewVideo(q.copy(duration = 3.0), 3.0))
            assertEquals(false, hasPreviewVideo(q.copy(video = listOf(tracks[index].copy(enabled = false))), 2.0))
            assertEquals(false, hasPreviewVideo(q.copy(video = listOf(track(1, c.copy(enabled = false)))), 2.0))
        }
    }

    @Test fun visibleLayerAndMainPlayerAgreeAtFractionalFrameBoundaries() {
        for (fps in listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0)) {
            val cut = 339.0 / fps
            val a = clip(1, 0.0, cut)
            val b = clip(2, cut, cut + 2.0)
            val layer = se.gendut.klipp.engine.Layer("base", listOf(a,b).map {
                se.gendut.klipp.engine.Seg(it.start, it.duration, se.gendut.klipp.engine.srcOf(it), it)
            })
            for (slot in 338L..340L) {
                val at = playheadSec((slot / fps).toFloat(), fps)
                val expected = if (slot < 339) 1L else 2L
                assertEquals(expected, layer.at(at)?.clip?.id)
                assertEquals(expected, previewClipAt(listOf(a,b), at, b.end)?.id)
                assertEquals(slot < 339, previewContains(at, a.start, a.end))
                assertEquals(slot >= 339, previewContains(at, b.start, b.end))
            }
        }
    }

    @Test fun noBlackMaskInsideACutThatThePlayerTreatsAsContinuous() {
        for (fps in listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)) {
            val at = 137 / fps
            val a = clip(1, 0.0, at - 0.0004)
            val b = clip(2, at + 0.0004, at + 1.0)
            for (q in listOf(sequence(track(1, a, b)), sequence(track(2, a), track(1, b)), sequence(track(1, a), track(3, b)))) {
                assertEquals(PausedEdge(137, setOf(2L)), pausedPreviewEdge(q, 137, fps))
                assertEquals(true, hasPreviewVideo(q, at.toFloat().toDouble()))
            }
            assertEquals(false, hasPreviewVideo(sequence(track(1, a)), at))
            assertEquals(false, hasPreviewVideo(sequence(track(1, b)), at))
            assertEquals(false, hasPreviewVideo(sequence(track(1, a), track(2, b).copy(enabled = false)), at))
            assertEquals(false, hasPreviewVideo(sequence(track(1, a, b.copy(enabled = false))), at))
            assertEquals(false, hasPreviewVideo(sequence(track(1, a, clip(2, at + 1 / fps, at + 1))), at))
        }
    }

    @Test fun outFrameUsesAnExistingVideoSampleEvenWhenAudioExtendsPastIt() {
        val samples = HoldTarget.Samples { _, _ ->
            HoldTarget.Read(longArrayOf(0L, 966667L, 1000000L, 1033333L), 0L, true)
        }
        assertEquals(1.033333, outFrameTime(1.065, 0.0..1.1, samples)!!, 1e-9)
        assertEquals(1.0, outFrameTime(1.0003, 0.0..1.1, samples)!!, 1e-9)
        assertEquals(1.033333, outFrameTime(1.012, 0.0..1.1, samples)!!, 1e-9)
        assertNull(outFrameTime(1.065, 1.04..1.1, samples))
        assertNull(outFrameTime(1.012, 0.0..1.033333, samples))
    }
}
