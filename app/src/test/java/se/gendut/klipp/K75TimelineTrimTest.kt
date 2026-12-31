package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Clip edges, cuts, slips and moves in the ordinary timeline: how far they go, what stops them, what calls them off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TimelineTrimTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()

    private val calledOff = listOf(K75TimelineEnd.SECOND_FINGER, K75TimelineEnd.SYSTEM_CANCEL)

    private fun dragEnd(id: Long, sec: Float, end: K75TimelineEnd = K75TimelineEnd.UP) = drag(at(c(id).end, trackOf(id), inset = -4f), sec * pps, end = end)
    private fun dragStart(id: Long, sec: Float, end: K75TimelineEnd = K75TimelineEnd.UP) = drag(at(c(id).start, trackOf(id), inset = 4f), sec * pps, end = end)
    private fun trackOf(id: Long) = st.tracks[c(id).track].name
    private fun widthDp(id: Long) = rule.onNodeWithTag("clip:$id", useUnmergedTree = true).fetchSemanticsNode().size.width / dp

    // ------------------------------------------------------------------ how far an edge goes

    @Test fun anEndStopsAtTheNextClip() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 8f, 6f)))
        val before = st.clips
        dragEnd(1, 5f)
        assertPlace(1, 0f, 8f)
        assertPlace(2, 8f, 6f)
        assertEquals("the dragged clip is selected", 1L, st.selected)
        assertOneStep(before)
    }

    @Test fun anEndStopsWhereTheFileEnds() {
        show(state(clip(1, V1, 0f, 6f, srcIn = 5f, srcLen = 12f)))
        dragEnd(1, 4f)
        assertPlace(1, 0f, 7f)
    }

    @Test fun aReversedClipsEndReadsBackToItsSourceIn() {
        show(state(clip(1, V1, 0f, 6f, srcIn = 2f).copy(reverse = true)))
        dragEnd(1, 6f)
        assertPlace(1, 0f, 8f)
    }

    @Test fun aClipKeepsAtLeastOneFrame() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 8f, 6f)))
        dragEnd(1, -9f)
        assertPlace(1, 0f, FRAME, 1e-3f)
        dragStart(2, 9f)
        assertPlace(2, 14f - FRAME, FRAME, 1e-3f)
    }

    @Test fun aStartStopsWhereTheFileBegins() {
        show(state(clip(1, V1, 4f, 6f, srcIn = 0.5f)))
        dragStart(1, -3f)
        assertPlace(1, 3.5f, 6.5f)
        assertEquals("the material stays where it lies", 0f, c(1).srcIn, 0.03f)
    }

    @Test fun aStartStopsAtTheClipBefore() {
        show(state(clip(1, V1, 0f, 3f), clip(2, V1, 5f, 6f)))
        dragStart(2, -4f)
        assertPlace(2, 3f, 8f)
        assertPlace(1, 0f, 3f)
    }

    @Test fun aReversedClipsStartReadsWhatIsAfterItsSourceOut() {
        show(state(clip(1, V1, 4f, 6f, srcIn = 5f, srcLen = 12f).copy(reverse = true)))
        dragStart(1, -3f)
        assertPlace(1, 3f, 7f)
    }

    @Test fun aFreezeFrameNeedsNoMaterial() {
        show(state(clip(1, V1, 4f, 6f, srcIn = 1f, srcLen = 2f).copy(hold = true, holdAt = 1f)))
        dragStart(1, -7f)
        assertPlace(1, 0f, 10f)
        dragEnd(1, 5f)
        assertPlace(1, 0f, 15f)
    }

    // ------------------------------------------------------------------ ripple and the magnet

    @Test fun rippleMovesWhatFollowsWithTheEnd() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f), clip(3, V2, 7f, 3f)), Tool.RIPPLE)
        val before = st.clips
        dragEnd(1, 2f)
        assertPlace(1, 0f, 8f)
        assertPlace(2, 8f, 6f)
        assertPlace(3, 7f, 3f)
        assertOneStep(before)
    }

    @Test fun rippleKeepsTheClipInPlaceWhenItsStartIsCut() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)), Tool.RIPPLE)
        dragStart(1, 2f)
        assertPlace(1, 0f, 4f)
        assertEquals("the first two seconds are cut", 7f, c(1).srcIn, 0.03f)
        assertPlace(2, 4f, 6f)
    }

    @Test fun theMagnetCatchesAMarkerAndLeavesItWhenOff() {
        show(state(clip(1, V1, 0f, 6f)) { markers = listOf(4.5f); magnet = true })
        dragEnd(1, -1.3f)
        assertPlace(1, 0f, 4.5f, 1e-3f)
        rule.runOnIdle { st.undo(); st.magnet = false }
        rule.waitForIdle()
        dragEnd(1, -1.3f)
        assertPlace(1, 0f, 4.7f)
    }

    @Test fun theMagnetCatchesAStart() {
        show(state(clip(1, V1, 4f, 6f)) { markers = listOf(6f); magnet = true })
        dragStart(1, 1.7f)
        assertPlace(1, 6f, 4f, 1e-3f)
    }

    // ------------------------------------------------------------------ the frames beside the edge, and the linked sound

    @Test fun theMonitorShowsBothSidesOfTheEdge() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)))
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        dragEnd(1, -2f, K75TimelineEnd.HOLD)
        val out = checkNotNull(st.trimView)
        assertEquals(1L, out.item)
        assertEquals("the last frame before the edge", 5.0 + 4.0 - 0.04, out.sec, 0.03)
        assertEquals("the next clip's first frame beside it", 2L, out.pair?.item)
        assertEquals(5.0, out.pair!!.sec, 0.03)
        lift()
        assertNull(st.trimView)
        rule.runOnIdle { st.undo(); st.selected = 2 }
        rule.waitForIdle()

        dragStart(2, 1f, K75TimelineEnd.HOLD)
        val into = checkNotNull(st.trimView)
        assertEquals(2L, into.item)
        assertEquals(6.0, into.sec, 0.03)
        assertEquals(1L, into.pair?.item)
        assertEquals(5.0 + 6.0 - 0.04, into.pair!!.sec, 0.03)
        assertTrue(into.pairLeft)
        lift()
        assertNull(st.trimView)
    }

    @Test fun linkedSoundIsTrimmedInTheDragAndGoesBackWhenItIsCalledOff() {
        show(state(clip(1, V1, 0f, 6f, link = 7), clip(11, A1, 0f, 6f, link = 7)))
        val wide = widthDp(11)
        val finger = at(4f)
        for (end in calledOff) {
            unchanged("$end") {
                dragEnd(1, -2f, K75TimelineEnd.HOLD)
                assertEquals("the sound is shown shorter", wide - 32f, widthDp(11), 3f)
                lanes.performTouchInput { finish(end, finger) }
                rule.waitForIdle()
                assertEquals("$end: the sound as it was", wide, widthDp(11), 1f)
            }
            unchanged("$end, start") {
                dragStart(1, 2f, K75TimelineEnd.HOLD)
                assertEquals(wide - 32f, widthDp(11), 3f)
                lanes.performTouchInput { finish(end, finger) }
                rule.waitForIdle()
                assertEquals(wide, widthDp(11), 1f)
            }
        }
    }

    // ------------------------------------------------------------------ nothing done

    @Test fun anEdgeBackWhereItWasIsNoEdit() {
        show(state(clip(1, V1, 0f, 6f)))
        val home = at(6f, inset = -4f)
        unchanged("out and back") {
            dragEnd(1, -2f, K75TimelineEnd.HOLD)
            assertNotNull("the edge's frame shows meanwhile", st.trimView)
            lanes.performTouchInput { moveTo(home); up() }
            rule.waitForIdle()
        }
        assertNull(st.trimView)
    }

    @Test fun edgesAndMovesCalledOffChangeNothing() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 8f, 6f)))
        for (end in calledOff) {
            unchanged("$end: end") { dragEnd(1, -2f, end) }
            unchanged("$end: start") { dragStart(2, 2f, end) }
            unchanged("$end: move") { drag(at(11f), 3f * pps, end = end) }
            assertNull("$end: no edge frame left", st.trimView)
        }
        // (and the next drag is an ordinary one)
        dragEnd(1, -2f)
        assertPlace(1, 0f, 4f)
    }

    @Test fun aLockedTrackSaysSoAndTheFingerPans() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 12f)) { setTrackFlag(V1, "locked", true) })
        unchanged("edge") { dragEnd(1, -3f) }
        assertTrue("the timeline went with the finger", st.timelineScroll.floatValue > pps)
        assertEquals(listOf(Str.t(R.string.timeline_track_locked)), notices)
        unchanged("move") { drag(at(12f), -2f * pps) }
        assertEquals(2, notices.size)
        assertNull("nothing was selected", st.selected)
    }

    // ------------------------------------------------------------------ the trim tool

    @Test fun aSlipStopsAtTheFilesEndsAndTakesTheSoundAlong() {
        show(state(clip(1, V1, 2f, 8f, srcIn = 2f, srcLen = 13f, link = 7), clip(11, A1, 2f, 8f, srcIn = 2f, srcLen = 13f, link = 7)), Tool.TRIM)
        drag(at(6f), 5f * pps)
        assertEquals("right = earlier, to the file's start", 0f, c(1).srcIn, 1e-3f)
        assertEquals(0f, c(11).srcIn, 1e-3f)
        assertPlace(1, 2f, 8f)
        drag(at(6f), -9f * pps)
        assertEquals("left = later, to the file's end", 5f, c(1).srcIn, 1e-3f)
        assertEquals(2, st.undoCount)
        unchanged("already at the end") { drag(at(6f), -3f * pps) }
    }

    @Test fun aSlipShowsItsFrameAndIsCalledOff() {
        show(state(clip(1, V1, 2f, 8f)), Tool.TRIM)
        val finger = at(8f)
        for (end in calledOff) unchanged("$end") {
            drag(at(6f), 2f * pps, end = K75TimelineEnd.HOLD)
            assertEquals("the clip's first frame, two seconds earlier", 3.0, st.trimView!!.sec, 0.03)
            lanes.performTouchInput { finish(end, finger) }
            rule.waitForIdle()
            assertNull(st.trimView)
        }
    }

    @Test fun aRollStopsWhereEitherClipHasNoMore() {
        show(state(clip(1, V1, 0f, 6f, srcIn = 5f, srcLen = 13f), clip(2, V1, 6f, 6f, srcIn = 1f)), Tool.TRIM)
        val before = st.clips
        drag(at(6f), -4f * pps)
        assertPlace(1, 0f, 5f)
        assertPlace(2, 5f, 7f)
        assertEquals(0f, c(2).srcIn, 0.03f)
        assertOneStep(before)
        drag(at(6f), 5f * pps)
        assertPlace(1, 0f, 8f)
        assertPlace(2, 8f, 4f)
    }

    @Test fun aRollCatchesAMarkerAndShowsBothFrames() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)) { markers = listOf(8f); magnet = true }, Tool.TRIM)
        drag(at(6f), 1.7f * pps, end = K75TimelineEnd.HOLD)
        val v = checkNotNull(st.trimView)
        assertEquals(2L, v.item)
        assertEquals(7.0, v.sec, 0.03)
        assertEquals(1L, v.pair?.item)
        assertTrue(v.pairLeft)
        lift()
        assertPlace(1, 0f, 8f, 1e-3f)
        assertPlace(2, 8f, 4f, 1e-3f)
    }

    @Test fun aRollIsCalledOffOrRefused() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)), Tool.TRIM)
        for (end in calledOff) {
            unchanged("$end") { drag(at(6f), 2f * pps, end = end) }
            assertNull(st.trimView)
        }
        rule.runOnIdle { st.setTrackFlag(V1, "locked", true) }
        unchanged("locked cut") { drag(at(6f), -2f * pps) }
        unchanged("locked slip") { drag(at(11f), -2f * pps) }
        assertEquals(List(2) { Str.t(R.string.timeline_track_locked) }, notices)
    }

    // ------------------------------------------------------------------ moves

    @Test fun aClipMovesToTheTrackUnderTheFinger() {
        show(state(clip(1, V1, 2f, 6f), clip(2, V2, 14f, 5f)))
        val before = st.clips
        drag(at(5f), 2f * pps, y("V2", 0.5f) - y("V1"), wait = 250)
        assertPlace(1, 4f, 6f)
        assertEquals(V2, c(1).track)
        assertOneStep(before)
    }

    @Test fun aSoundNeverLandsAmongThePictures() {
        show(state(clip(1, V1, 0f, 6f), clip(11, A1, 2f, 6f)))
        drag(at(5f, "A1"), 3f * pps, y("V1", 0.2f) - y("A1"), wait = 250)
        assertEquals(A1, c(11).track)
        assertPlace(11, 5f, 6f)
    }

    @Test fun aMoveStopsAtTheFilmsStart() {
        show(state(clip(1, V1, 3f, 6f)))
        drag(at(6f), -5f * pps)
        assertPlace(1, 0f, 6f)
    }

    @Test fun aClipDroppedOverAnotherGoesAfterIt() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 8f, 6f)))
        drag(at(11f), -6f * pps)
        assertPlace(1, 0f, 6f)
        assertPlace(2, 6f, 6f)
    }

    @Test fun aCompoundClipMovesWholeWithoutATapFirst() {
        show(state(clip(1, V1, 2f, 5f).copy(group = 9), clip(2, V2, 3f, 4f).copy(group = 9), clip(3, V1, 16f, 3f)))
        val before = st.clips
        drag(at(4.5f), 3f * pps)
        assertPlace(1, 5f, 5f)
        assertPlace(2, 6f, 4f)
        assertPlace(3, 16f, 3f)
        assertEquals(setOf(1L, 2L), st.multi)
        assertOneStep(before)
    }

    @Test fun aCompoundClipWithALockedPartStays() {
        show(state(clip(1, V1, 2f, 5f).copy(group = 9), clip(2, V2, 3f, 4f).copy(group = 9)) { setTrackFlag(V2, "locked", true) })
        unchanged("part of it locked") { drag(at(4.5f), 3f * pps) }
        assertEquals(1, notices.size)
    }

    @Test fun aGroupStopsWhenItsFirstClipIsAtTheStart() {
        show(state(clip(1, V1, 1f, 5f), clip(2, V2, 6f, 5f)) { multi = setOf(1, 2) })
        drag(at(8.5f, "V2"), -5f * pps)
        assertPlace(1, 0f, 5f)
        assertPlace(2, 5f, 5f)
    }

    @Test fun aGroupCalledOffGoesBack() {
        show(state(clip(1, V1, 1f, 5f), clip(2, V2, 6f, 5f)) { multi = setOf(1, 2) })
        for (end in calledOff) unchanged("$end") { drag(at(3.5f), 4f * pps, end = end) }
        assertEquals("still selected", setOf(1L, 2L), st.multi)
    }

    @Test fun selectedCaptionsStopTheGroupAtTheirNeighbour() {
        show(state(clip(1, V1, 1f, 5f)) {
            hasCaptionLane = true
            captions = listOf(UiCaption(50, 2f, 3f, "ett"), UiCaption(51, 5f, 6f, "två"))
            multi = setOf(1); multiCaptions = setOf(50)
        })
        drag(at(3.5f), 6f * pps)
        assertPlace(1, 3f, 5f)
        assertEquals(listOf(4f, 5f), st.captions.map { it.start })
    }

    private fun captionGroup(first: Float = 1f, init: EditorState.() -> Unit = {}) {
        show(state(clip(1, V1, first, 3f), clip(2, V2, 7f, 3f)) {
            hasCaptionLane = true
            captions = listOf(UiCaption(50, 5f, 7f, "ett"))
            multi = setOf(1, 2)
            multiCaptions = setOf(50)
            init()
        })
    }

    private fun dragText(seconds: Float, end: K75TimelineEnd = K75TimelineEnd.UP) =
        drag(at(6f, "V3", part = 0f).copy(y = y("V3", 0f) - 15f * dp), seconds * pps, end = end)

    private fun previewStart(id: Long): Float {
        val left = rule.onNodeWithTag("clip:$id", useUnmergedTree = true).fetchSemanticsNode().positionInRoot.x
        return (left - lanes.fetchSemanticsNode().positionInRoot.x - x(0f)) / pps
    }

    @Test fun captionGroupPreviewAndDropStopAtTheEarliestClip() {
        captionGroup()
        dragText(-4f, K75TimelineEnd.HOLD)
        assertEquals(4f, st.playhead, 0.02f)
        assertEquals(0f, previewStart(1), 0.08f)
        assertEquals(6f, previewStart(2), 0.08f)
        assertPlace(1, 1f, 3f)
        assertPlace(2, 7f, 3f)
        lift()
        assertPlace(1, 0f, 3f)
        assertPlace(2, 6f, 3f)
        assertEquals(4f, st.captions.single().start, 0.02f)
        assertEquals(st.captions.single().start, st.playhead, 0.02f)
    }

    @Test fun captionGroupAtZeroKeepsTheOriginalPlayheadOnRelease() {
        captionGroup(0f) { playhead = 2f }
        unchanged("left at zero") { dragText(-2f) }
        assertEquals(5f, st.captions.single().start, 0f)
        assertEquals(2f, st.playhead, 0f)
    }

    @Test fun captionGroupLockedClipDoesNotSetTheLimit() {
        captionGroup { setTrackFlag(V1, "locked", true) }
        dragText(-3f)
        assertPlace(1, 1f, 3f)
        assertPlace(2, 4f, 3f)
        assertEquals(2f, st.captions.single().start, 0.02f)
        assertEquals(2f, st.playhead, 0.02f)
        assertTrue(notices.isNotEmpty())
    }

    @Test fun captionGroupCancelledRestoresThePictureAndAllTracks() {
        captionGroup { playhead = 2f }
        for (end in calledOff) {
            unchanged("$end") { dragText(3f, end) }
            assertEquals(2f, st.playhead, 0f)
            assertEquals(5f, st.captions.single().start, 0f)
            assertEquals(7f, previewStart(2), 0.08f)
        }
    }

    @Test fun captionGroupOnlyTextsStopAtTheirOwnNeighbour() {
        captionGroup {
            multi = emptySet()
            captions = captions + listOf(UiCaption(51, 9f, 10f, "två"), UiCaption(52, 11f, 12f, "tre"))
            multiCaptions = setOf(50, 51)
        }
        dragText(4f)
        assertEquals(listOf(6f, 10f, 11f), st.captions.map { it.start })
        assertPlace(1, 1f, 3f)
        assertEquals(6f, st.playhead, 0.02f)
    }

    @Test fun captionGroupSnapByStart() {
        captionGroup { magnet = true; markers = listOf(8f) }
        dragText(2.8f)
        assertPlace(1, 4f, 3f)
        assertEquals(8f, st.captions.single().start, 0.02f)
    }

    @Test fun captionGroupSnapByEnd() {
        captionGroup { magnet = true; markers = listOf(10f) }
        dragText(3.2f)
        assertPlace(2, 10f, 3f)
        assertEquals(10f, st.captions.single().end, 0.02f)
    }

    @Test fun captionGroupMagneticMoveToFirstBoundary() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V1, 8f, 3f)) {
            magnetic = true
            hasCaptionLane = true
            captions = listOf(UiCaption(50, 5f, 7f, "text"))
            multi = setOf(2, 3)
            multiCaptions = setOf(50)
        })
        dragText(-5f, K75TimelineEnd.HOLD)
        assertEquals(1f, st.playhead, 0.02f)
        assertEquals(4f, previewStart(3), 0.08f)
        lift()
        assertPlace(2, 0f, 4f)
        assertPlace(3, 4f, 3f)
        assertPlace(1, 7f, 4f)
        assertEquals(1f, st.captions.single().start, 0.02f)
        assertEquals(1f, st.playhead, 0.02f)
    }
}
