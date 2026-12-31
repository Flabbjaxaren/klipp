package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createComposeRule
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

/** Fades, crossfades, transition edges and volume lines by touch: their limits, and drags that are called off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75TimelineTransitionVolumeTest : K75TimelineBase() {
    @get:Rule override val rule = createComposeRule()

    private class Levels(val fades: FakeProps = FakeProps()) : PropsBackend by fades {
        val cuts = mutableListOf<Triple<Long, Boolean, Float?>>()
        override fun setTransition(id: Long, edgeIn: Boolean, seconds: Float?) {
            cuts += Triple(id, edgeIn, seconds)
            fades.setTransition(id, edgeIn, seconds)
        }
        data class Move(val mt: Long, val to: Float, val db: Double)
        data class Line(val keys: List<Pair<Long, Double>>, val db: Double)

        val added = mutableListOf<Float>()
        val moves = mutableListOf<Move>()
        val lines = mutableListOf<Line>()
        val deleted = mutableListOf<Long>()
        val untouched get() = added.isEmpty() && moves.isEmpty() && lines.isEmpty() && deleted.isEmpty()
        override fun addLevelKey(id: Long, at: Float) { added += at }
        override fun moveLevelKey(id: Long, mt: Long, to: Float, db: Double) { moves += Move(mt, to, db) }
        override fun setLevelLine(id: Long, keys: List<Pair<Long, Double>>, db: Double) { lines += Line(keys, db) }
        override fun deleteLevelKey(id: Long, mt: Long) { deleted += mt }
    }

    private val back = Levels()
    private val log get() = back.fades.log
    private val calledOff = listOf(K75TimelineEnd.SECOND_FINGER, K75TimelineEnd.SYSTEM_CANCEL)

    private fun assertLogged(what: String, seconds: Float) {
        val last = log.lastOrNull().orEmpty()
        assertTrue("$log", last.startsWith("$what "))
        assertEquals(last, seconds, last.removePrefix("$what ").toFloat(), 0.05f)
    }

    // ------------------------------------------------------------------ fades

    @Test fun aFadeOutFromTheEndsDot() {
        show(state(clip(1, V1, 0f, 8f)) { props = back; selected = 1 })
        drag(at(8f, inset = -9f, part = 0.12f), -2f * pps)
        assertLogged("onesided ut", 2f)
        assertPlace(1, 0f, 8f)
    }

    @Test fun aFadeLeavesATenthOfTheClip() {
        show(state(clip(1, V1, 2f, 5f)) { props = back; selected = 1 })
        drag(at(2f, inset = 9f, part = 0.12f), 9f * pps)
        assertLogged("onesided in", 4.5f)
    }

    @Test fun aCrossfadeIsNoLongerThanTheShorterClipHolds() {
        show(state(clip(1, V1, 0f, 8f), clip(2, V1, 8f, 2f)) { props = back; selected = 1 })
        drag(at(8f, inset = -9f, part = 0.12f), 5f * pps)
        // nine tenths of the two second clip on each side of the cut
        assertLogged("fade ut", 3.6f)
    }

    @Test fun aCrossfadeDraggedBackIntoItsClipBecomesAFade() {
        show(state(clip(1, V1, 0f, 8f), clip(2, V1, 8f, 6f)) {
            props = back; selected = 1
            transitions = listOf(UiTransition(9, V1, 7f, 9f, 0, 8f, from = 1, to = 2))
        })
        drag(at(8f, inset = -3f, part = 0.12f), -3f * pps)
        assertLogged("onesided ut", 2f)
    }

    @Test fun aSoundsFadeAcrossTheCutIsACrossfade() {
        show(state(clip(1, V1, 0f, 12f), clip(11, A1, 0f, 6f), clip(12, A1, 6f, 6f)) { props = back; selected = 12 })
        drag(at(6f, "A1", inset = 9f, part = 0.15f), -1.5f * pps)
        assertLogged("fade in", 3f)
    }

    @Test fun aFadeOutOfTheFilmOrCalledOffIsNone() {
        show(state(clip(1, V1, 2f, 8f)) { props = back; selected = 1 })
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        drag(at(10f, inset = -9f, part = 0.12f), 3f * pps)
        assertTrue("no clip there to cross into: $log", log.isEmpty())
        for (end in calledOff) drag(at(10f, inset = -9f, part = 0.12f), -2f * pps, end = end)
        assertTrue("$log", log.isEmpty())
        // (and the dot still works after them)
        drag(at(10f, inset = -9f, part = 0.12f), -1f * pps)
        assertLogged("onesided ut", 1f)
    }

    // ------------------------------------------------------------------ transitions' edges

    @Test fun aFadesOwnEdgeSetsItsLength() {
        show(state(clip(1, V1, 0f, 8f)) {
            props = back
            transitions = listOf(UiTransition(8, V1, 0f, 2f, -1, 0f, to = 1), UiTransition(9, V1, 6f, 8f, 1, 8f, from = 1))
        })
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
        drag(at(2f), 2f * pps)
        assertLogged("resize 8", 4f)
        drag(at(6f), 1f * pps)
        assertLogged("resize 9", 1f)
        drag(at(6f), 4f * pps)
        assertEquals("dragged past the clip's end: gone", "remove 9", log.last())
    }

    @Test fun aCrossfadesLeftEdgeGrowsBothWays() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)) {
            props = back
            transitions = listOf(UiTransition(7, V1, 5f, 7f, 0, 6f, from = 1, to = 2))
        })
        drag(at(5f), -2f * pps)
        assertLogged("resize 7", 6f)
        val had = log.size
        for (end in calledOff) drag(at(5f), -2f * pps, end = end)
        assertEquals("$log", had, log.size)
    }

    @Test fun aTapOnATransitionSelectsItAndASecondLetsGo() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)) {
            props = back; selected = 2
            transitions = listOf(UiTransition(7, V1, 5f, 7f, 0, 6f, from = 1, to = 2))
        })
        tap(at(6f))
        assertEquals(7L, st.selectedTransition)
        assertNull(st.selected)
        tap(at(6f))
        assertNull(st.selectedTransition)
    }

    // ------------------------------------------------------------------ volume lines

    private fun key(sec: Float, db: Double) = UiKf(sec, (sec * 100).toLong(), "Linear", listOf(db))

    /** A1's clip 11 (0–10 s) with [level] and its lines open. */
    private fun volume(level: ClipLevel = ClipLevel(0f), init: EditorState.() -> Unit = {}) =
        show(state(clip(11, A1, 0f, 10f)) { props = back; volLines = true; playhead = 1f; clipLevels = mapOf(11L to level); init() })

    /** On A1's line at [sec], where [db] is drawn. */
    private fun onLine(sec: Float, db: Float): Offset {
        val top = y("A1", 0f) + 3f * dp
        val (bt, bb) = volBandOf(y("A1", 1f) - y("A1", 0f) - 6f * dp, dp)
        return Offset(x(sec), top + bb - ClipLevel.pos(db) * (bb - bt))
    }

    @Test fun theLevelStopsAtTheScalesEnds() {
        volume()
        drag(onLine(5f, 0f), 0f, 250f * dp, wait = 250)
        assertEquals(Levels.Line(emptyList(), -60.0), back.lines.single())
        drag(onLine(5f, 0f), 0f, -200f * dp)
        assertEquals(Levels.Line(emptyList(), 15.0), back.lines.last())
        assertPlace(11, 0f, 10f)
    }

    @Test fun onlyTheKeyframesBesideTheFingerMove() {
        volume(ClipLevel(0f, listOf(key(3f, 0.0), key(6f, 0.0), key(9f, 0.0))))
        drag(onLine(4.5f, 0f), 0f, 250f * dp, wait = 250)
        assertEquals(listOf(300L, 600L), back.lines.last().keys.map { it.first })
        // before the first keyframe there is only that one to move
        drag(onLine(1f, 0f), 0f, 250f * dp, wait = 250)
        assertEquals(listOf(300L), back.lines.last().keys.map { it.first })
        assertEquals(-60.0, back.lines.last().keys.single().second, 0.01)
    }

    @Test fun aKeyframeStopsAFrameFromItsNeighboursAndInTheClip() {
        volume(ClipLevel(0f, listOf(key(3f, 0.0), key(7f, 0.0))))
        drag(onLine(3f, 0f), 7f * pps)
        assertEquals(300L, back.moves.last().mt)
        assertEquals(7f - FRAME, back.moves.last().to, 1e-3f)
        assertEquals("sideways: the level stays", 0.0, back.moves.last().db, 0.01)
        drag(onLine(3f, 0f), -6f * pps)
        assertEquals(0f, back.moves.last().to, 1e-3f)
        drag(onLine(7f, 0f), 7f * pps)
        assertEquals(700L, back.moves.last().mt)
        assertEquals(10f - FRAME, back.moves.last().to, 1e-3f)
        drag(onLine(7f, 0f), -7f * pps)
        assertEquals(3f + FRAME, back.moves.last().to, 1e-3f)
    }

    @Test fun aLevelIsHeardInTheDragAndDroppedWhenItIsCalledOff() {
        volume()
        for (end in calledOff) {
            drag(onLine(5f, 0f), 0f, 60f * dp, wait = 250, end = K75TimelineEnd.HOLD)
            assertTrue("quieter at the playhead", checkNotNull(st.liveLevelDelta) < -1f)
            assertEquals(11L, st.liveLevelClip)
            val finger = onLine(5f, -10f)
            lanes.performTouchInput { finish(end, finger) }
            rule.waitForIdle()
            assertNull("$end", st.liveLevelDelta)
            assertNull("$end", st.liveLevelClip)
        }
        assertTrue(back.untouched)
    }

    @Test fun aKeyframeCalledOffStays() {
        volume(ClipLevel(0f, listOf(key(3f, 0.0))))
        for (end in calledOff) drag(onLine(3f, 0f), 3f * pps, end = end)
        assertTrue(back.untouched)
    }

    @Test fun nothingIsHeardWithThePlayheadOutsideTheClip() {
        volume { playhead = 15f }
        drag(onLine(5f, 0f), 0f, 60f * dp, wait = 250, end = K75TimelineEnd.HOLD)
        assertNull(st.liveLevelDelta)
        assertNotNull("(the drag is on)", st.liveLevelClip)
        lift()
        assertEquals(1, back.lines.size)
    }

    @Test fun aLockedTracksLineTakesNoTouch() {
        volume { setTrackFlag(A1, "locked", true) }
        unchanged("locked") {
            tap(onLine(5f, 0f))
            drag(onLine(5f, 0f), -3f * pps)
        }
        assertTrue(back.untouched)
        assertEquals(1, notices.size)
    }

    /** X positions of pixels in the dB text's colour. */
    private fun tipXs(): List<Int> {
        val bitmap = lanes.captureToImage().asAndroidBitmap()
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return buildList {
            for (i in pixels.indices) if (pixels[i] == 0xFFD8F5EC.toInt()) add(i % bitmap.width)
        }
    }

    private fun zoom(pxPerSecond: Float) {
        rule.runOnIdle { st.timelineZoom.floatValue = pxPerSecond }
        rule.waitForIdle()
    }

    @Test @Config(qualifiers = "sv-w140dp-h891dp-xxhdpi")
    fun theLevelTipIsDrawnInANarrowTimeline() {
        volume()
        val width = lanes.fetchSemanticsNode().size.width
        assertEquals(72f * dp, width.toFloat(), 1f)
        zoom(20f * dp)
        assertTrue(x(2.5f) > 0f && x(2.5f) < width)
        assertTrue(tipXs().isEmpty())

        drag(onLine(2.5f, 0f), 0f, 250f * dp, wait = 250, end = K75TimelineEnd.HOLD)
        assertEquals(-60f, checkNotNull(st.liveLevelDelta), .01f)
        assertTrue(tipXs().isNotEmpty())

        lanes.performTouchInput { cancel() }
        rule.waitForIdle()
        assertTrue(tipXs().isEmpty())
        assertNull(st.liveLevelDelta)
        assertNull(st.liveLevelClip)
        assertTrue(back.untouched)
    }

    @Test fun theLevelTipStaysInsideAtBothEnds() {
        volume()
        val width = lanes.fetchSemanticsNode().size.width
        zoom(width / 10f)
        for ((sec, dy) in listOf(1f to -200f, 9f to 250f)) {
            assertTrue(x(sec) > 0f && x(sec) < width)
            assertTrue(tipXs().isEmpty())

            drag(onLine(sec, 0f), 0f, dy * dp, wait = 250, end = K75TimelineEnd.HOLD)
            val gain = checkNotNull(st.liveLevelDelta)
            assertEquals(if (dy < 0) 15f else -60f, gain, .01f)
            val xs = tipXs()
            assertTrue(xs.isNotEmpty())
            assertTrue(xs.all { it >= 4f * dp && it < width - 4f * dp })
            assertTrue(xs.all { if (sec < 5f) it < width / 2 else it > width / 2 })

            lanes.performTouchInput { cancel() }
            rule.waitForIdle()
            assertTrue(tipXs().isEmpty())
            assertNull(st.liveLevelDelta)
            assertNull(st.liveLevelClip)
        }
        assertTrue(back.untouched)
    }

    private fun zoomOut() {
        rule.runOnIdle { st.timelineZoom.floatValue = 22f * dp }
        settle()
    }

    private fun faded(init: EditorState.() -> Unit = {}) {
        show(state(clip(1, V1, 2f, 8f)) {
            props = back; selected = 1
            transitions = listOf(
                UiTransition(8, V1, 2f, 4f, -1, 2f, to = 1),
                UiTransition(9, V1, 8f, 10f, 1, 10f, from = 1))
            init()
        })
        zoomOut()
    }

    private fun pullIn(end: K75TimelineEnd = K75TimelineEnd.UP) =
        drag(at(4f, inset = 9f, part = 0.12f), -3f * pps, end = end)

    private fun pullOut(end: K75TimelineEnd = K75TimelineEnd.UP) =
        drag(at(8f, inset = -9f, part = 0.12f), 3f * pps, end = end)

    private fun assertGone(edgeIn: Boolean) {
        assertEquals(listOf(Triple(1L, edgeIn, null as Float?)), back.cuts)
        assertEquals("$log", 1, log.size)
    }

    @Test fun aFadeInPulledAwayGoesAlone() {
        faded()
        pullIn()
        assertGone(true)
        assertPlace(1, 2f, 8f)
    }

    @Test fun aFadeOutPulledAwayGoesAlone() {
        faded()
        pullOut()
        assertGone(false)
        assertPlace(1, 2f, 8f)
    }

    @Test fun anEmptyEdgeLeavesTheOtherFade() {
        show(state(clip(1, V1, 2f, 8f)) {
            props = back; selected = 1
            transitions = listOf(UiTransition(9, V1, 8f, 10f, 1, 10f, from = 1))
        })
        zoomOut()
        drag(at(2f, inset = 9f, part = 0.12f), -1.5f * pps)
        assertTrue("$log", log.isEmpty())
        assertTrue(back.cuts.isEmpty())
    }

    @Test fun aCalledOffPullKeepsBothFades() {
        faded()
        for (end in calledOff) {
            pullIn(end)
            pullOut(end)
        }
        assertTrue("$log", log.isEmpty())
        assertTrue(back.cuts.isEmpty())
        pullIn()
        assertGone(true)
    }

    private fun assertUntouched() {
        assertTrue("$log", log.isEmpty())
        assertTrue(back.cuts.isEmpty())
    }

    private fun edge() = at(4f, inset = -3f, part = 0.7f)

    private fun holdAndChange(from: Offset, change: () -> Unit) {
        drag(from, -pps, end = K75TimelineEnd.HOLD)
        rule.runOnIdle { change() }
        settle()
        lift()
    }

    private fun dot() = at(4f, inset = 9f, part = 0.12f)
    private fun lock() { st.setTrackFlag(V1, "locked", true) }

    @Test fun aLockedFadeInStays() {
        faded { setTrackFlag(V1, "locked", true) }
        pullIn()
        assertUntouched()
    }

    @Test fun aLockedFadeOutStays() {
        faded { setTrackFlag(V1, "locked", true) }
        pullOut()
        assertUntouched()
    }

    @Test fun aLockedTransitionCannotBeResized() {
        faded { setTrackFlag(V1, "locked", true) }
        drag(edge(), -1f * pps)
        assertUntouched()
    }

    @Test fun aHeldResizeCommitsWhenNothingChanges() {
        faded()
        holdAndChange(edge()) {}
        assertTrue("$log", log.isNotEmpty())
    }

    @Test fun lockingDuringAResizeCancelsIt() {
        faded()
        holdAndChange(edge()) { lock() }
        assertUntouched()
    }

    @Test fun lockingDuringAFadePullCancelsIt() {
        faded()
        holdAndChange(dot()) { lock() }
        assertUntouched()
    }

    @Test fun removingTheTransitionDuringAResizeCancelsIt() {
        faded()
        holdAndChange(edge()) { st.transitions = st.transitions.filterNot { it.id == 8L } }
        assertUntouched()
    }

    @Test fun removingTheClipDuringAFadePullCancelsIt() {
        faded()
        holdAndChange(dot()) { st.applyEngine(emptyList(), false, false) }
        assertUntouched()
    }

    @Test fun aHeldFadeCommitsWhenNothingChanges() {
        faded()
        holdAndChange(dot()) {}
        assertLogged("onesided in", 1f)
    }

    @Test fun removingTheTransitionDuringAFadePullCancelsIt() {
        faded()
        holdAndChange(dot()) { st.transitions = emptyList() }
        assertUntouched()
    }

    @Test fun aLinkedClipAsksOnlyForTheGrabbedEdge() {
        show(state(clip(1, V1, 2f, 8f, link = 5), clip(11, A1, 2f, 8f, link = 5)) {
            props = back; selected = 1
            transitions = listOf(UiTransition(9, V1, 8f, 10f, 1, 10f, from = 1))
        })
        zoomOut()
        pullOut()
        assertGone(false)
        assertPlace(11, 2f, 8f)
    }

    @Test fun aCrossfadeDraggedForwardIntoItsClipBecomesAFadeIn() {
        show(state(clip(1, V1, 0f, 6f), clip(2, V1, 6f, 6f)) {
            props = back; selected = 2
            transitions = listOf(UiTransition(9, V1, 5f, 7f, 0, 6f, from = 1, to = 2))
        })
        drag(at(6f, inset = 3f, part = 0.12f), 3f * pps)
        assertLogged("onesided in", 2f)
        assertTrue(back.cuts.isEmpty())
    }

    @Test fun aFadeInNeverCrossesAGap() {
        show(state(clip(1, V1, 0f, 4f), clip(2, V1, 5f, 5f)) { props = back; selected = 2 })
        zoomOut()
        drag(at(5f, inset = 9f, part = 0.12f), -3f * pps)
        assertTrue("$log", log.isEmpty())
        assertTrue(back.cuts.isEmpty())
        drag(at(5f, inset = 9f, part = 0.12f), 1f * pps)
        assertLogged("onesided in", 1f)
    }

    @Test fun changingTheClipDuringAResizeCancelsIt() {
        faded()
        holdAndChange(edge()) { st.applyEngine(listOf(c(1).copy(start = 3f)), false, false) }
        assertUntouched()
    }

    @Test fun aChangedTransitionCannotBeOverwrittenByAnEarlierDrag() {
        faded()
        holdAndChange(dot()) { st.transitions = st.transitions.map { it.copy(reverse = true) } }
        assertUntouched()
    }

    @Test fun aFadePullCannotCommitOverAPendingRemoval() {
        faded()
        holdAndChange(dot()) { st.removing += 1L }
        assertUntouched()
    }

    private fun pullAcross(fps: Double, gap: Float) {
        val old = projectFps
        try {
            projectFps = fps
            show(state(clip(1, V1, 0f, 4f), clip(2, V1, 4f + gap, 4f)) { props = back; selected = 1 })
            zoomOut()
            drag(at(4f, inset = -9f, part = 0.12f), pps)
        } finally { projectFps = old }
    }

    @Test fun anEmptyFrameAtSixtyIsNotACrossfade() {
        pullAcross(60.0, 1f / 60)
        assertUntouched()
    }

    @Test fun aSliverAtTwentyFourLetsTheHandleCross() {
        pullAcross(24.0, 0.0205f)
        assertLogged("fade ut", 2f)
    }

    @Test fun anExactCutAtSixtyLetsTheHandleCross() {
        pullAcross(60.0, 0f)
        assertLogged("fade ut", 2f)
    }
}
