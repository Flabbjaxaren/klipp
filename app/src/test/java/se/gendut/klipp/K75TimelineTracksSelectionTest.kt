package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap

/** Track headers and menus, selection by tap and box, zoom, scrolling and the ruler. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TimelineTracksSelectionTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()

    private val calledOff = listOf(K75TimelineEnd.SECOND_FINGER, K75TimelineEnd.SYSTEM_CANCEL)

    private fun click(tag: String) { rule.onNodeWithTag(tag, useUnmergedTree = true).performClick(); rule.waitForIdle() }
    private fun menu(track: String) { rule.onNodeWithTag("trackHeader:$track").performTouchInput { longClick() }; rule.waitForIdle() }
    private fun gone(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true).assertDoesNotExist()
    private fun there(tag: String) { rule.onNodeWithTag(tag, useUnmergedTree = true).assertExists() }

    private fun film(init: EditorState.() -> Unit = {}) =
        state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(11, A1, 0f, 8f)) { init() }

    // ------------------------------------------------------------------ track headers and menus

    @Test fun theHeadersButtonsTurnATrackOffAndOn() {
        show(film())
        click("trackToggle:V1")
        assertFalse(st.trackStates[V1].enabled)
        click("trackToggle:V1")
        assertTrue(st.trackStates[V1].enabled)
        click("trackToggle:A1")
        assertTrue(st.trackStates[A1].muted)
        assertFalse("only that track", st.trackStates[A2].muted)
        click("trackToggle:A1")
        assertFalse(st.trackStates[A1].muted)
    }

    @Test fun aSoundTracksMenuHasSoloAndSyncLock() {
        show(film())
        menu("A1")
        gone("trackFlag:A1:enabled")
        click("trackFlag:A1:solo")
        assertTrue(st.trackStates[A1].solo)
        click("trackFlag:A1:syncLock")
        assertFalse(st.trackStates[A1].syncLock)
        click("trackFlag:A1:solo")
        assertFalse(st.trackStates[A1].solo)
        assertTrue("the picture track is as it was", st.trackStates[V1] == TrackState())
    }

    @Test fun aPictureTracksMenuHidesItAndHasNoSolo() {
        show(film())
        menu("V1")
        gone("trackFlag:V1:solo")
        gone("trackFlag:V1:muted")
        click("trackFlag:V1:enabled")
        assertFalse(st.trackStates[V1].enabled)
        click("trackFlag:V1:syncLock")
        assertFalse(st.trackStates[V1].syncLock)
    }

    @Test fun aTrackIsAddedFromTheMenu() {
        show(film())
        menu("A1")
        click("trackAdd:A1")
        assertEquals(4, st.tracks.audioCount)
        gone("trackMenu:A1")
        menu("V1")
        click("trackAdd:V1")
        assertEquals(4, st.tracks.videoCount)
        assertEquals("the clips are still on V1", "V1", st.tracks[c(1).track].name)
        assertEquals("A1", st.tracks[c(11).track].name)
    }

    @Test fun noMoreTracksThanTheLimit() {
        show(film())
        rule.runOnIdle { while (st.tracks.canAddVideo) st.addTrack(TrackKind.VIDEO) }
        rule.waitForIdle()
        assertEquals(MAX_VIDEO_TRACKS, st.tracks.videoCount)
        rule.onNodeWithTag("addTrack:video").assertIsNotEnabled()
        menu("V1")
        rule.onNodeWithTag("trackAdd:V1").assertIsNotEnabled()
    }

    @Test fun anEmptyTrackIsDeletedAfterAQuestion() {
        show(film())
        menu("V3")
        click("trackDelete:V3")
        assertEquals("asked first", 3, st.tracks.videoCount)
        rule.onNodeWithText(Str.t(R.string.titleui_cancel)).performClick()
        rule.waitForIdle()
        assertEquals(3, st.tracks.videoCount)
        gone("deleteTrackConfirm")
        menu("V3")
        click("trackDelete:V3")
        click("deleteTrackConfirm")
        assertEquals(2, st.tracks.videoCount)
        assertEquals("V1", st.tracks[c(1).track].name)
        gone("deleteTrackConfirm")
    }

    @Test fun aTrackWithClipsCantBeDeleted() {
        show(film())
        menu("V1")
        rule.onNodeWithTag("trackDelete:V1").assertIsNotEnabled()
    }

    @Test fun aTapOnAHeaderTargetsItsTrack() {
        show(film())
        fun tapHeader(name: String) {
            rule.onNodeWithTag("trackHeader:$name").performTouchInput { down(Offset(width * 0.2f, height / 2f)); up(); advanceEventTime(600) }
            rule.mainClock.advanceTimeBy(600)
            rule.waitForIdle()
        }
        tapHeader("V2")
        assertEquals(V2, st.targetVideo)
        tapHeader("A2")
        assertEquals(A2, st.targetAudio)
        assertEquals("the other kind keeps its own", V2, st.targetVideo)
        // with an engine it is told, and answers with the target itself
        val told = mutableListOf<Int>()
        rule.runOnIdle { st.onTargetTrack = { told += it } }
        tapHeader("V1")
        tapHeader("A1")
        assertEquals(listOf(V1, A1), told)
        assertEquals(V2, st.targetVideo)
    }

    @Test fun simpleModeHasBadgesInsteadOfMenus() {
        show(film {
            simple = true
            trackStates = trackStates.mapIndexed { i, t -> if (i == A1) t.copy(afx = listOf(AfxSnap(0, "denoise", true, emptyMap()))) else t }
        })
        there("storylineBadge")
        gone("addTrack:video")
        menu("V1")
        gone("trackMenu:V1")
        gone("trackBadge:A2")
        click("trackBadge:A1")
        there("badgeDialog")
        click("badge:close")
        gone("badgeDialog")
        rule.runOnIdle { st.switchMode(false) }
        rule.waitForIdle()
        gone("trackBadge:A1")
        gone("storylineBadge")
        there("addTrack:video")
    }

    // ------------------------------------------------------------------ taps

    @Test fun aTapInAGroupTakesOutOrPutsIn() {
        show(film { multi = setOf(1, 2) })
        tap(at(6f, "A1"))
        assertEquals(setOf(1L, 2L, 11L), st.multi)
        tap(at(6f))
        assertEquals(setOf(1L, 11L), st.multi)
        // an edge is the clip too
        tap(at(0f, inset = 4f))
        assertTrue(st.multi.isEmpty())
        assertEquals("one left: selected by itself", 11L, st.selected)
    }

    @Test fun aTapSelectsAndLetsGo() {
        show(film())
        tap(at(6f))
        assertEquals(2L, st.selected)
        tap(at(6f))
        assertNull(st.selected)
        tap(at(8f, inset = -4f))
        assertEquals("its edge selects it", 2L, st.selected)
        tap(at(8f, inset = -4f))
        assertEquals("but doesn't let go of it", 2L, st.selected)
        tap(at(12f))
        assertNull(st.selected)
    }

    @Test fun aTapOnACompoundClipSelectsAllOfIt() {
        show(state(clip(1, V1, 0f, 4f).copy(group = 5), clip(2, V2, 1f, 4f).copy(group = 5), clip(3, V1, 6f, 4f)))
        tap(at(2f))
        assertEquals(setOf(1L, 2L), st.multi)
        tap(at(12f))
        assertTrue(st.multi.isEmpty())
    }

    @Test fun theRazorCutsAtThePlayheadWhenNearIt() {
        show(film { playhead = 5.5f }, Tool.RAZOR)
        val before = st.clips
        tap(at(5.9f))
        assertPlace(2, 4f, 1.5f, 1e-3f)
        assertEquals(1, st.clips.count { it.track == V1 && it.start == 5.5f })
        assertOneStep(before)
        rule.runOnIdle { st.setTrackFlag(V1, "locked", true) }
        unchanged("locked") { tap(at(2f)) }
        assertEquals(1, notices.size)
    }

    @Test fun theRazorDraggedSidewaysPans() {
        show(film(), Tool.RAZOR)
        unchanged("sideways") { drag(at(6f), -4f * pps) }
        assertTrue(st.timelineScroll.floatValue > 2f * pps)
        assertNull(st.selected)
    }

    // ------------------------------------------------------------------ the selection box

    @Test fun aBoxAddsToWhatIsSelected() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V2, 0f, 4f)) { selected = 3 })
        lasso(at(12f), at(5f, part = 0.2f))
        assertEquals(setOf(2L, 3L), st.multi)
        // over nothing: all is let go
        lasso(at(14f), at(11f, part = 0.2f))
        assertTrue(st.multi.isEmpty())
        assertNull(st.selected)
    }

    @Test fun aBoxCalledOffKeepsTheSelection() {
        show(film { selected = 11 })
        for (end in calledOff) {
            lasso(at(12f), at(1f, part = 0.2f), end = end)
            assertEquals("$end", 11L, st.selected)
            assertTrue("$end", st.multi.isEmpty())
        }
    }

    @Test fun aBoxReachesIntoTheCaptions() {
        show(film {
            hasCaptionLane = true
            captions = listOf(UiCaption(50, 1f, 3f, "ett"), UiCaption(51, 10f, 12f, "två"))
        })
        val lane = Offset(x(2f), y("V3", 0f) - 15f * dp)
        // from the empty track over the clips: only the caption
        lasso(at(6f, "V3", part = 0.5f), lane)
        assertEquals(50L, st.selectedCaption)
        assertTrue(st.multiCaptions.isEmpty())
        tap(at(16f))
        assertNull(st.selectedCaption)
        // over the storyline as well: a group of both
        lasso(at(9f), lane)
        assertEquals(setOf(50L), st.multiCaptions)
        assertEquals(setOf(1L, 2L), st.multi)
        assertNull(st.selectedCaption)
    }

    @Test fun aBoxHeldAtTheEdgeScrollsToClipsOutOfView() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 26f, 4f)))
        val width = lanes.fetchSemanticsNode().size.width.toFloat()
        lasso(at(6f), Offset(width - 2f * dp, y("V1", 0.2f)), rest = 1500)
        assertTrue("scrolled", st.timelineScroll.floatValue > 5f * pps)
        assertTrue("not past the film's end", st.timelineScroll.floatValue <= 30f * pps - width + 45f * dp)
        assertEquals(2L, st.selected)
    }

    // ------------------------------------------------------------------ zoom

    /** Two fingers [from] dp apart to [to] dp apart, their middle at [mid] dp and moved [pan] dp. */
    private fun pinch(from: Float, to: Float, mid: Float = 170f, pan: Float = 0f) {
        val row = y("V1")
        lanes.performTouchInput {
            down(0, Offset((mid - from / 2) * density, row))
            down(1, Offset((mid + from / 2) * density, row))
            for (i in 1..10) {
                val half = (from + (to - from) * i / 10) / 2
                val m = mid + pan * i / 10
                updatePointerTo(0, Offset((m - half) * density, row))
                updatePointerTo(1, Offset((m + half) * density, row))
                move()
            }
            up(1); up(0)
        }
        rule.waitForIdle()
    }

    private fun long(init: EditorState.() -> Unit = {}) = state(clip(1, V1, 0f, 40f)) { init() }

    @Test fun aPinchKeepsTheTimeUnderTheFingers() {
        show(long())
        val was = pps
        unchanged("zoom") { pinch(60f, 120f) }
        assertEquals("twice as wide", was * 2, pps, was * 0.03f)
        assertEquals(170f * dp / was, (170f * dp + st.timelineScroll.floatValue) / pps, 0.05f)
        assertNull("a pinch on a clip doesn't select it", st.selected)
    }

    @Test fun fingersOnTopOfEachOtherDontZoom() {
        show(long())
        val was = pps
        pinch(8f, 34f)
        assertEquals(was, pps, 0.01f)
    }

    @Test fun theZoomHasTwoEnds() {
        show(long())
        repeat(4) { pinch(60f, 300f) }
        assertEquals(400f * dp, pps, 0.5f)
        repeat(5) { pinch(300f, 50f) }
        assertEquals(2f * dp, pps, 0.01f)
        assertEquals(0f, st.timelineScroll.floatValue, 0.5f)
    }

    @Test fun aCentredPlayheadStaysInAPinchAndGoesWithTwoFingers() {
        show(long { centerPlayhead = true; playhead = 10f })
        val was = pps
        pinch(60f, 120f)
        assertEquals(was * 2, pps, was * 0.03f)
        assertEquals(10f, st.playhead, 0.03f)
        pinch(100f, 100f, pan = -64f)
        assertEquals("64 dp at 32 dp a second", 12f, st.playhead, 0.08f)
        assertEquals("left on a whole frame", snapFrame(st.playhead), st.playhead, 1e-4f)
    }

    // ------------------------------------------------------------------ the ruler, the overview and scrolling

    private fun ruler(sec: Float) = Offset(x(sec), 14f * dp)

    @Test fun aTapOnTheRulerGoesToAFrameOrAMarker() {
        show(long { markers = listOf(8.4f); playing = true })
        tap(ruler(5.013f))
        assertEquals(5f, st.playhead, 1e-3f)
        assertFalse(st.playing)
        rule.runOnIdle { st.magnet = true }
        tap(ruler(8f))
        assertEquals(8.4f, st.playhead, 1e-3f)
    }

    @Test fun theFingerFurtherDownScrubsSlower() {
        show(long())
        val from = ruler(4f)
        lanes.performTouchInput {
            down(from)
            moveTo(from + Offset(0f, 100f * density))
            for (i in 1..12) moveTo(from + Offset(128f * density * i / 12, 100f * density))
        }
        rule.waitForIdle()
        assertTrue(st.scrubFinger)
        assertEquals("eight seconds of finger at a quarter", 6f, st.playhead, 0.2f)
        lift()
        assertFalse(st.scrubFinger)
        assertEquals(snapFrame(st.playhead), st.playhead, 1e-4f)
    }

    @Test fun playbackGoesOnAfterAScrub() {
        show(long { playing = true })
        drag(ruler(4f), 4f * pps, end = K75TimelineEnd.HOLD)
        assertFalse("held meanwhile", st.playing)
        assertEquals(8f, st.playhead, 0.2f)
        lift()
        assertTrue(st.playing)
    }

    @Test fun aCentredTimelineIsDraggedUnderThePlayhead() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 26f, 4f)) { centerPlayhead = true; playhead = 12f; markers = listOf(14.2f); magnet = true })
        drag(at(12f), -2f * pps)
        assertEquals("caught by the marker", 14.2f, st.playhead, 0.03f)
        assertEquals(0f, st.timelineScroll.floatValue, 0f)
    }

    @Test fun theOverviewGoesWhereItIsTouched() {
        show(long { playing = true })
        val width = lanes.fetchSemanticsNode().size.width
        rule.onNodeWithTag("minimap").performTouchInput { down(Offset(this.width - 1f, height / 2f)) }
        settle()
        assertFalse(st.playing)
        assertEquals("the end in the middle", 40f * pps - width / 2f, st.timelineScroll.floatValue, 1.5f * pps)
        rule.onNodeWithTag("minimap").performTouchInput { moveTo(Offset(1f, height / 2f)); up() }
        settle()
        assertEquals(0f, st.timelineScroll.floatValue, 0.5f)
    }

    @Test fun aLowTimelineScrollsUpAndDown() {
        show(film(), heightDp = 200)
        val top = y("V1", 0f)
        drag(at(16f), 0f, -60f * dp)
        assertEquals("dragged on the lanes", top - 60f * dp, y("V1", 0f), 3f)
        drag(at(16f), 0f, 150f * dp)
        assertEquals("no further than its top", top, y("V1", 0f), 1f)
        rule.onNodeWithTag("trackHeader:V1").performTouchInput {
            down(center)
            for (i in 1..10) moveTo(center + Offset(0f, -7f * density * i))
            up()
        }
        rule.waitForIdle()
        assertTrue("dragged on the headers", y("V1", 0f) < top - 30f * dp)
        assertEquals("no track was chosen or changed", TrackState(), st.trackStates[V1])
    }

    // ------------------------------------------------------------------ what is drawn

    // Read every probe from the same frame while the finger is still down.
    private fun gesturePixels(first: Offset, second: Offset): List<Int> {
        val image = lanes.captureToImage().asAndroidBitmap()
        return listOf(first, second).map { image.getPixel(it.x.toInt(), it.y.toInt()) }
    }

    private fun cancelledDrag(from: Offset, to: Offset, longPress: Boolean, during: () -> Unit) {
        rule.mainClock.autoAdvance = false
        try {
            lanes.performTouchInput { down(from) }
            try {
                if (longPress) rule.mainClock.advanceTimeBy(900)
                lanes.performTouchInput {
                    for (i in 1..12) moveTo(from + (to - from) * (i / 12f))
                }
                rule.mainClock.advanceTimeBy(96)
                rule.waitForIdle()
                during()
            } finally {
                lanes.performTouchInput { cancel() }
            }
        } finally {
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
        }
    }

    private fun razorAcrossTracks(start: String, end: String) {
        show(film(), Tool.RAZOR)
        val original = st.clips
        tap(at(6f))
        assertEquals(1, st.undoCount)
        val video = at(2f, "V1", part = 0.8f)
        val audio = at(2f, "A1", part = 0.8f)
        val red = 0xFFFF6B6B.toInt()
        unchanged("cancelled razor") {
            assertFalse(red in gesturePixels(video, audio))
            cancelledDrag(at(2f, start), at(2f, end), longPress = false) {
                assertEquals(listOf(red, red), gesturePixels(video, audio))
            }
            assertFalse(red in gesturePixels(video, audio))
        }
        assertOneStep(original)
    }

    @Test fun aRazorDraggedDownShowsRedUntilCancelled() = razorAcrossTracks("V1", "A1")

    @Test fun aRazorDraggedUpShowsRedUntilCancelled() = razorAcrossTracks("A1", "V1")

    private fun releaseRazor(start: String, end: String) {
        show(film(), Tool.RAZOR)
        val before = st.clips
        drag(at(2f, start), 0f, y(end) - y(start))
        assertPlace(1, 0f, 2f)
        assertPlace(11, 0f, 2f)
        assertEquals(5, st.clips.size)
        assertEquals(setOf(V1, A1), st.clips.filter { kotlin.math.abs(it.start - 2f) < 0.01f }.map { it.track }.toSet())
        assertOneStep(before)
    }

    @Test fun aDownwardCutIsOneUndoStep() = releaseRazor("V1", "A1")

    @Test fun anUpwardCutIsOneUndoStep() = releaseRazor("A1", "V1")

    @Test fun selectionBoxOverEmptyTrackShowsUntilCancelled() = checkBox(false)

    @Test fun selectionBoxDraggedDownAndRightAlsoDisappears() = checkBox(true)

    private fun checkBox(down: Boolean) {
        show(film { selected = 11 })
        val inside = at(11f, part = 0.5f)
        val outside = at(9f, part = 0.5f)
        unchanged("selection box") {
            val before = gesturePixels(inside, outside)
            val left = at(10f, part = 0.2f)
            val right = at(12f, part = 0.8f)
            cancelledDrag(if (down) left else right, if (down) right else left, longPress = true) {
                val live = gesturePixels(inside, outside)
                assertTrue("box fill", before[0] != live[0])
                assertEquals("outside", before[1], live[1])
            }
            assertEquals(before, gesturePixels(inside, outside))
            assertEquals(11L, st.selected)
            assertTrue(st.multi.isEmpty())
        }
    }

    private fun picture(): IntArray {
        rule.waitForIdle()
        val b = lanes.captureToImage().asAndroidBitmap()
        return IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }
    }

    /** [change] shows in the timeline's picture, and [undo] gives the first one back. */
    private fun shows(what: String, change: () -> Unit, undo: () -> Unit) {
        val before = picture()
        rule.runOnIdle(change)
        assertFalse("$what isn't seen", before.contentEquals(picture()))
        rule.runOnIdle(undo)
        assertTrue("$what stays", before.contentEquals(picture()))
    }

    @Test fun whatATrackHoldsIsSeen() {
        show(film { playhead = 6f })
        shows("a track's volume curve", { st.trackVolKf = listOf(listOf(1f to -12f, 5f to 3f, 7f to -40f)) }, { st.trackVolKf = emptyList() })
        shows("a marker", { st.markers = listOf(3f) }, { st.markers = emptyList() })
        shows("a crossfade", { st.transitions = listOf(UiTransition(7, V1, 3f, 5f, 0, 4f, from = 1, to = 2)) }, { st.transitions = emptyList() })
        shows("fades", { st.transitions = listOf(UiTransition(8, V1, 0f, 2f, -1, 0f, to = 1), UiTransition(9, V1, 6f, 8f, 1, 8f, from = 2)) }, { st.transitions = emptyList() })
        shows("captions", { st.captions = listOf(UiCaption(50, 1f, 3f, "ett"), UiCaption(51, 4f, 6f, "två", hidden = true)); st.hasCaptionLane = true },
            { st.captions = emptyList(); st.hasCaptionLane = false })
        shows("the playhead's place", { st.playhead = 9f }, { st.playhead = 6f })
    }

    @Test fun gapClipsAndConnectionsAreSeenOnlyWhenMagnetic() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 8f, 4f), clip(3, V2, 1f, 2f)))
        shows("the storyline", { st.magnetic = true }, { st.magnetic = false })
        rule.runOnIdle { st.magnetic = true }
        shows("a chosen gap", { st.selectedGap = MGap(4f, 8f) }, { st.selectedGap = null })
    }

    @Test fun clipsThatAreOffOrLabelledAreMarked() {
        show(state(clip(1, V1, 0f, 5f).copy(enabled = false), clip(2, V1, 5f, 5f).copy(label = ClipLabel.TEAL), clip(3, V1, 10f, 5f)))
        there("clipOff:1")
        there("clipLabel:2:TEAL")
        there("clip:3")
        rule.runOnIdle { st.toggleEnabled(listOf(1L)); st.setLabel(listOf(2L), null) }
        rule.waitForIdle()
        gone("clipOff:1")
        gone("clipLabel:2:TEAL")
        there("clip:1")
        there("clip:2")
    }
}
