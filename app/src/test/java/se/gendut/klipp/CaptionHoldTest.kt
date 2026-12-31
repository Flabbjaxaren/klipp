package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Write's strip: a finger held still on a block asks for that caption's menu, and the ground under the blocks drags the timeline. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionHoldTest {
    @get:Rule val rule = createComposeRule()

    private val fps = projectFps
    @Before fun rate() { projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val a = UiCaption(1, 2f, 6f, "Nu ska jag gå", 7)
    private val b = UiCaption(2, 7f, 11f, "Vi ses", 7)

    private class Backend : PropsBackend by FakeProps() {
        val log = mutableListOf<String>()
        override fun splitCaption(id: Long, at: Float) { log += "split $id" }
        override fun moveCaption(id: Long, dt: Float) { log += "move $id" }
        override fun trimCaption(id: Long, inEdge: Boolean, dt: Float) { log += "trim $id" }
    }

    private val be = Backend()
    private val held = mutableListOf<Long>()

    /** Write open on [a] with the playhead in it; the strip goes on 84 dp down beside undo and redo. */
    private fun write(vararg caps: UiCaption = arrayOf(a, b), height: Int = 168, editing: Boolean = true, centered: Boolean = false): EditorState {
        val st = EditorState(listOf(Clip(3, "B", ClipKind.VIDEO, 2, 0f, 20f, 0f, 20f, 0))).apply {
            playhead = 3f; magnet = false; markers = emptyList(); hasCaptionLane = true; captions = caps.toList()
            selectedCaption = 1; editingCaption = true; centerPlayhead = centered; props = be
        }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalBarSpace provides 84.dp) {
            Timeline(st, Tool.SELECT, Modifier.fillMaxWidth().height(height.dp),
                Placement(st, PanelTask.CAPTION, captionTrack = 7, captionEditing = editing, flushCaption = {}, onCaptionHold = { held += it }))
        } } }
        rule.waitForIdle()
        return st
    }

    /** 16 dp a second; the captions are 28–88 dp down, the empty ground under them. */
    private fun at(sec: Float, yDp: Float = 58f) = rule.density.density.let { Offset(sec * 16f * it, yDp * it) }
    private fun touch(block: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag("timeline").performTouchInput(block); rule.waitForIdle() }
    private fun TouchInjectionScope.go(from: Offset, to: Offset) { for (i in 1..8) moveTo(from + (to - from) * (i / 8f)) }
    private fun holdStill(ms: Long = 1000) { rule.mainClock.advanceTimeBy(ms); rule.waitForIdle() }

    private fun assertAsBefore(st: EditorState) {
        assertEquals("the open caption stays", 1L, st.selectedCaption)
        assertTrue("Write stays open", st.editingCaption)
        assertEquals("the playhead stays", 3f, st.playhead, 1e-3f)
        assertEquals(emptyList<String>(), be.log)
    }

    @Test fun aFingerHeldStillAsksForThatCaptionsMenu() {
        val st = write()
        touch { down(at(9f)) }
        assertEquals("not at once", emptyList<Long>(), held)
        holdStill()
        assertEquals("before it lifts", listOf(2L), held)
        assertAsBefore(st)
        // what the finger does after that is nothing: no move, no split, no tap
        touch { go(at(9f), at(5f, 120f)); up() }
        assertEquals("once", listOf(2L), held)
        assertAsBefore(st)
        // and the next touch is an ordinary one
        holdStill()
        touch { down(at(9f)); advanceEventTime(30); up() }
        assertEquals(2L, st.selectedCaption)
        assertEquals(listOf(2L), held)
    }

    @Test fun theBlockUnderTheFingerIsMeantNotTheOpenOnesEdge() {
        // (the open caption's edge can be grabbed a bit into the one that follows at once)
        write(a, b.copy(start = 6f))
        touch { down(at(6.3f)) }
        holdStill()
        touch { up() }
        assertEquals(listOf(2L), held)
    }

    @Test fun aFingerThatMovesFirstDragsAsBefore() {
        val st = write()
        touch { down(at(9f)); go(at(9f), at(10f)) }
        holdStill()
        touch { up() }
        assertEquals(emptyList<Long>(), held)
        assertEquals(listOf("move 2"), be.log)
        assertEquals(2L, st.selectedCaption)
    }

    @Test fun aSecondFingerIsNoMenu() {
        val st = write()
        touch { down(0, at(9f)); down(1, at(4f)) }
        holdStill()
        touch { up(1); up(0) }
        assertEquals(emptyList<Long>(), held)
        assertAsBefore(st)
    }

    @Test fun aGapAndALockedStripHaveNoMenu() {
        val st = write(editing = false)
        for (sec in listOf(6.5f, 9f)) {
            touch { down(at(sec)) }
            holdStill()
            touch { up() }
        }
        assertEquals(emptyList<Long>(), held)
        assertEquals(1L, st.selectedCaption)
        assertEquals(emptyList<String>(), be.log)
    }

    @Test fun theGapBesideTheOpenCaptionHasNoMenu() {
        write()
        touch { down(at(6.5f)) }
        holdStill()
        touch { up() }
        assertEquals(emptyList<Long>(), held)
    }

    @Test fun theGroundUnderTheBlocksDragsTheTimeline() {
        val st = write()
        // (a rest before it lifts: nothing runs on)
        touch { down(at(15f, 130f)); go(at(15f, 130f), at(10f, 130f)); advanceEventTime(200); up() }
        assertEquals("5 s to the left", 80f, st.timelineScroll.floatValue / rule.density.density, 3f)
        assertAsBefore(st)
        touch { down(at(10f, 130f)); go(at(10f, 130f), at(20f, 130f)); advanceEventTime(200); up() }
        assertEquals("not past the start", 0f, st.timelineScroll.floatValue, 0f)
        assertAsBefore(st)
    }

    @Test fun underALockedPlayheadTheGroundMovesTheTime() {
        val st = write(centered = true)
        touch { down(at(15f, 130f)); go(at(15f, 130f), at(10f, 130f)); advanceEventTime(200); up() }
        assertEquals(8f, st.playhead, 0.3f)
        assertEquals("on a whole frame", snapFrame(st.playhead), st.playhead, 1e-4f)
        assertEquals(1L, st.selectedCaption)
        assertEquals(emptyList<String>(), be.log)
    }

    @Test fun aThrownTimelineRunsOnAndATouchStopsItWhereItIs() {
        val st = write()
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("timeline").performTouchInput { down(at(18f, 130f)); go(at(18f, 130f), at(8f, 130f)); up() }
        val left = st.timelineScroll.floatValue
        rule.mainClock.advanceTimeBy(100)
        assertTrue("it runs on", st.timelineScroll.floatValue > left)
        rule.onNodeWithTag("timeline").performTouchInput { down(at(10f, 130f)); up() }
        rule.mainClock.advanceTimeBy(100)
        val stopped = st.timelineScroll.floatValue
        rule.mainClock.advanceTimeBy(1000)
        assertEquals("stopped", stopped, st.timelineScroll.floatValue, 0f)
        assertEquals("and the playhead isn't sent there", 3f, st.playhead, 1e-3f)
    }

    @Test fun withoutRoomToSpareOnlyTheCaptionsHaveARow() {
        write()
        rule.onNodeWithTag("placeRow:V1").assertDoesNotExist()
    }

    @Test fun withRoomToSpareTheSoundKeepsItsRow() {
        write(height = 210)
        // (the only clip is a video: its row stands in for the sound's)
        rule.onNodeWithTag("placeRow:V1").assertIsDisplayed()
    }

    @Test fun aScreenReaderReachesTheSameMenu() {
        val st = write()
        val more = rule.onNodeWithTag("placementStrip").fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        assertEquals(Str.t(R.string.write13_gest_caption_actions), more.label)
        rule.runOnUiThread { more.action() }
        assertEquals("the one at the playhead", listOf(1L), held)
        assertAsBefore(st)
    }

    @Test fun theActionsAreForTheCaptionAtThePlayheadOrTheOpenOne() {
        val st = EditorState(emptyList()).apply { captions = listOf(a, b, UiCaption(3, 0f, 20f, "En annan", 8)); selectedCaption = 1 }
        st.playhead = 8f
        assertEquals(2L, captionForActions(st, 7)?.id)
        st.playhead = 6.5f
        assertEquals("in a gap the open one", 1L, captionForActions(st, 7)?.id)
        st.selectedCaption = null
        assertNull(captionForActions(st, 7))
        assertFalse(st.captionLaneOpen)
    }

    @Test fun boundaryHoldTargetsTheCaptionThatStartsHere() {
        val st = write(a, b.copy(start = 6f))
        touch { down(at(6f)) }
        holdStill()
        touch { up() }
        assertEquals(listOf(2L), held)
        assertAsBefore(st)
    }

    @Test fun boundaryHoldDoesNotFollowARetimedCaption() {
        val st = write()
        touch { down(at(9f)) }
        rule.runOnIdle { st.captions = listOf(a, b.copy(start = 10f)) }
        holdStill()
        touch { up() }
        assertTrue(held.isEmpty())
        assertAsBefore(st)
    }
}
