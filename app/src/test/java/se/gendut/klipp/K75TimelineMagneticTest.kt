package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The magnetic timeline by touch: storyline clips, connected clips, gap clips and Position mode. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TimelineMagneticTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()

    private val calledOff = listOf(K75TimelineEnd.SECOND_FINGER, K75TimelineEnd.SYSTEM_CANCEL)

    /** V1: 1 (0–4), 2 (4–8), 3 (8–14); V2: 10 (5–8), connected to 2. */
    private fun story(init: EditorState.() -> Unit = {}) =
        state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V1, 8f, 6f), clip(10, V2, 5f, 3f)) { magnetic = true; init() }

    /** V1: 1 (0–4), a gap clip, 2 (7–11). */
    private fun withGap(init: EditorState.() -> Unit = {}) =
        state(clip(1, V1, 0f, 4f), clip(2, V1, 7f, 4f)) { magnetic = true; init() }

    private fun storyline() = st.clips.filter { it.track == st.tracks.v1Row }.sortedBy { it.start }.map { it.start to it.length }

    private fun assertStoryline(vararg want: Pair<Float, Float>) {
        val got = storyline()
        assertEquals("clips on V1: $got", want.size, got.size)
        for ((w, g) in want.zip(got)) {
            assertEquals("starts in $got", w.first, g.first, 0.03f)
            assertEquals("lengths in $got", w.second, g.second, 0.03f)
        }
    }

    // ------------------------------------------------------------------ trims

    @Test fun aShorterEndClosesUpAndTakesConnectedClipsAlong() {
        show(story())
        val before = st.clips
        drag(at(4f, inset = -4f), -2f * pps)
        assertStoryline(0f to 2f, 2f to 4f, 6f to 6f)
        assertPlace(10, 3f, 3f)
        assertOneStep(before)
    }

    @Test fun aLongerEndMakesRoom() {
        show(story())
        drag(at(4f, inset = -4f), 2f * pps)
        assertStoryline(0f to 6f, 6f to 4f, 10f to 6f)
        assertPlace(10, 7f, 3f)
    }

    @Test fun aCutStartLeavesTheConnectedClipOnItsFrame() {
        show(story())
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        drag(at(4f, inset = 4f), 1f * pps)
        assertStoryline(0f to 4f, 4f to 3f, 7f to 6f)
        assertEquals(6f, c(2).srcIn, 0.03f)
        assertPlace(10, 4f, 3f)
    }

    @Test fun connectedClipsStayWhenThePillIsPressedInTheDrag() {
        show(story())
        drag(at(4f, inset = -4f), -2f * pps, end = K75TimelineEnd.HOLD)
        rule.runOnIdle { st.keepConnected = true }
        rule.waitForIdle()
        lift()
        assertStoryline(0f to 2f, 2f to 4f, 6f to 6f)
        assertPlace(10, 5f, 3f)
        assertFalse("only for that drag", st.keepConnected)
    }

    @Test fun aConnectedClipIsTrimmedAlone() {
        show(story())
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        drag(at(8f, "V2", inset = -4f), -1f * pps)
        assertPlace(10, 5f, 2f)
        assertStoryline(0f to 4f, 4f to 4f, 8f to 6f)
        rule.runOnIdle { st.undo() }
        rule.waitForIdle()
        drag(at(5f, "V2", inset = 4f), 1f * pps)
        assertPlace(10, 6f, 2f)
        assertStoryline(0f to 4f, 4f to 4f, 8f to 6f)
    }

    @Test fun positionTrimsLeaveAGapOrGoOverTheNeighbour() {
        show(story { positionMode = true }, Tool.POSITION)
        val before = st.clips
        drag(at(4f, inset = -4f), -2f * pps)
        assertStoryline(0f to 2f, 4f to 4f, 8f to 6f)
        assertOneStep(before)
        drag(at(4f, inset = -4f), 2f * pps)
        assertStoryline(0f to 6f, 6f to 2f, 8f to 6f)
        assertEquals("the neighbour lost its first two seconds", 7f, c(2).srcIn, 0.03f)
    }

    @Test fun positionTrimsOfAStart() {
        show(story { positionMode = true }, Tool.POSITION)
        val before = st.clips
        drag(at(8f, inset = 4f), 2f * pps)
        assertStoryline(0f to 4f, 4f to 4f, 10f to 4f)
        assertOneStep(before)
        drag(at(8f, inset = 4f), -2f * pps)
        assertStoryline(0f to 4f, 4f to 2f, 6f to 8f)
    }

    // ------------------------------------------------------------------ moves

    @Test fun aStorylineClipMovedToTheFrontPushesTheOthers() {
        show(story())
        val before = st.clips
        drag(at(11f), -8f * pps)
        assertPlace(3, 0f, 6f)
        assertPlace(1, 6f, 4f)
        assertPlace(2, 10f, 4f)
        assertPlace(10, 11f, 3f)
        assertOneStep(before)
    }

    @Test fun aStorylineClipLetGoNearItsOwnPlaceStays() {
        show(story())
        unchanged("one second") { drag(at(11f), 1f * pps) }
    }

    @Test fun aStorylineClipLiftedToATrackBecomesConnected() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V1, 8f, 6f)) { magnetic = true; targetVideo = V2 })
        drag(at(6f), 0f, y("V2", 0.5f) - y("V1"), wait = 250)
        assertEquals(V2, c(2).track)
        assertPlace(2, 4f, 4f)
        assertStoryline(0f to 4f, 4f to 6f)
        assertTrue(st.isConnected(2))
    }

    @Test fun aConnectedClipDroppedOnTheStorylineIsPutIn() {
        show(story())
        drag(at(6.5f, "V2", part = 0.5f), -0.8f * pps, y("V1") - y("V2", 0.5f), wait = 250)
        assertPlace(10, 4f, 3f)
        assertPlace(2, 7f, 4f)
        assertPlace(3, 11f, 6f)
        assertFalse(st.isConnected(10))
    }

    @Test fun aConnectedClipMovesOverTheStorylineAlone() {
        show(story())
        drag(at(6.5f, "V2"), 5f * pps)
        assertPlace(10, 10f, 3f)
        assertStoryline(0f to 4f, 4f to 4f, 8f to 6f)
    }

    @Test fun aPositionMoveOverwritesAndLeavesAGap() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V1, 8f, 6f)) { magnetic = true; positionMode = true }, Tool.POSITION)
        val before = st.clips
        drag(at(6f), 5f * pps)
        assertStoryline(0f to 4f, 8f to 1f, 9f to 4f, 13f to 1f)
        assertPlace(2, 9f, 4f)
        assertOneStep(before)
    }

    @Test fun aGroupGoesAsABlockWithItsCaptions() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f, 4f), clip(3, V1, 8f, 6f)) {
            magnetic = true; multi = setOf(1, 2)
            hasCaptionLane = true
            captions = listOf(UiCaption(50, 1f, 2f, "ett"), UiCaption(51, 9f, 10f, "två"))
        })
        drag(at(2f), 16f * pps)
        assertPlace(3, 0f, 6f)
        assertPlace(1, 6f, 4f)
        assertPlace(2, 10f, 4f)
        assertEquals("the captions stay on their clips", mapOf(50L to 7f, 51L to 1f), st.captions.associate { it.id to it.start })
    }

    @Test fun movesAndTrimsCalledOffChangeNothing() {
        show(story())
        for (end in calledOff) {
            unchanged("$end: move") { drag(at(11f), -8f * pps, end = end) }
            unchanged("$end: end") { drag(at(4f, inset = -4f), -2f * pps, end = end) }
            unchanged("$end: start") { drag(at(4f, inset = 4f), 2f * pps, end = end) }
            assertNull(st.trimView)
        }
    }

    @Test fun aLockedStorylineIsLeftAlone() {
        show(story { setTrackFlag(V1, "locked", true) })
        unchanged("trim") { drag(at(4f, inset = -4f), -2f * pps) }
        unchanged("move") { drag(at(11f), -4f * pps) }
        assertEquals(2, notices.size)
        // a connected clip can't be put into it either
        rule.runOnIdle { st.timelineScroll.floatValue = 0f }
        unchanged("into it") { drag(at(6.5f, "V2", part = 0.5f), 0f, y("V1") - y("V2", 0.5f), wait = 250) }
        assertEquals(3, notices.size)
    }

    // ------------------------------------------------------------------ gap clips

    @Test fun aTapSelectsAGapOnlyWhenMagnetic() {
        show(withGap())
        tap(at(5.5f))
        assertEquals(MGap(4f, 7f), st.selectedGap)
        tap(at(5.5f, "V3", part = 0.5f))
        assertNull("beside the storyline: nothing is selected", st.selectedGap)
        rule.runOnIdle { st.magnetic = false }
        tap(at(5.5f))
        assertNull(st.selectedGap)
    }

    @Test fun aGapsEndMovesWhatFollows() {
        show(withGap())
        val before = st.clips
        tap(at(5.5f))
        drag(at(7f, inset = -4f), -2f * pps)
        assertStoryline(0f to 4f, 5f to 4f)
        assertNull(st.selectedGap)
        assertOneStep(before)
    }

    @Test fun aGapsStartDraggedOutMakesItLonger() {
        show(withGap())
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        tap(at(5.5f))
        drag(at(4f, inset = 4f), -1f * pps)
        assertStoryline(0f to 4f, 8f to 4f)
    }

    @Test fun aGapDraggedToNothingCloses() {
        show(withGap())
        tap(at(5.5f))
        drag(at(7f, inset = -4f), -5f * pps)
        assertStoryline(0f to 4f, 4f to 4f)
    }

    @Test fun aGapInPositionModeOnlyGrowsOverItsNeighbour() {
        show(withGap { positionMode = true }, Tool.POSITION)
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        tap(at(5.5f))
        unchanged("shorter") { drag(at(7f, inset = -4f), -2f * pps) }
        tap(at(5.5f))
        drag(at(7f, inset = -4f), 1f * pps)
        assertStoryline(0f to 4f, 8f to 3f)
    }

    @Test fun aGapEdgeCalledOffOrTappedIsNoEdit() {
        show(withGap())
        tap(at(5.5f))
        for (end in calledOff) unchanged("$end") { drag(at(7f, inset = -4f), -2f * pps, end = end) }
        assertNotNull("still selected", st.selectedGap)
        unchanged("tap on the edge") { tap(at(7f, inset = -4f)) }
        assertNotNull(st.selectedGap)
    }

    @Test fun aGapBeforeALockedClipStays() {
        show(withGap { setTrackFlag(V1, "locked", true) })
        tap(at(5.5f))
        unchanged("locked") { drag(at(7f, inset = -4f), -2f * pps) }
        assertEquals(1, notices.size)
    }

    // ------------------------------------------------------------------ transitions chosen with the clips

    @Test fun theBoxTakesTransitionsAndATapLetsOneGo() {
        show(state(clip(1, V1, 0f, 5f), clip(2, V1, 5f, 5f)) {
            magnetic = true; props = FakeProps()
            transitions = listOf(UiTransition(7, V1, 4f, 6f, 0, 5f, from = 1, to = 2))
        })
        lasso(at(13f), at(3f, part = 0.3f))
        assertEquals(setOf(1L, 2L), st.multi)
        assertEquals(setOf(7L), st.multiTransitions)
        tap(at(5f))
        assertTrue("taken out", st.multiTransitions.isEmpty())
        assertEquals("the clips are still selected", setOf(1L, 2L), st.multi)
        tap(at(5f))
        assertEquals(setOf(7L), st.multiTransitions)
        assertNull(st.selectedTransition)
    }

    @Test fun theBoxLeavesTransitionsOutOnTheOrdinaryTimeline() {
        show(state(clip(1, V1, 0f, 5f), clip(2, V1, 5f, 5f)) {
            transitions = listOf(UiTransition(7, V1, 4f, 6f, 0, 5f, from = 1, to = 2))
        })
        lasso(at(13f), at(3f, part = 0.3f))
        assertEquals(setOf(1L, 2L), st.multi)
        assertTrue(st.multiTransitions.isEmpty())
    }

    @Test fun theSystemTakingAHeldClipPutsItBack() {
        show(story())
        val from = at(11f)
        unchanged("held, then taken") {
            rule.mainClock.autoAdvance = false
            lanes.performTouchInput { down(from) }
            rule.mainClock.advanceTimeBy(900)
            assertEquals("held still, it is lifted and selected", 3L, st.selected)
            lanes.performTouchInput { cancel() }
            rule.mainClock.autoAdvance = true
            rule.waitForIdle()
        }
    }
}
