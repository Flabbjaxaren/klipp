package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.math.abs

/** Scrubbing follows the finger, not the frame grid (test 575); let go, the playhead stands on a whole frame. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ScrubTimelineTest {
    @get:Rule
    val rule = createComposeRule()

    private fun scrub(center: Boolean) {
        val st = EditorState().apply { playhead = 5f; magnet = false; centerPlayhead = center }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val seen = mutableListOf<Float>()
        val line = rule.onNodeWithTag("timeline")
        // well past the drag's start, then a pixel at a time: less than a frame each
        line.performTouchInput { down(Offset(width / 2f, 10f * density)); moveBy(Offset(-40f * density, 0f)) }
        repeat(12) { line.performTouchInput { moveBy(Offset(-1f, 0f)) }; rule.runOnIdle { seen += st.playhead } }
        val steps = seen.zipWithNext { a, b -> abs(b - a) }
        assertTrue("every pixel moves the playhead: $steps", steps.all { it > 0f })
        assertTrue("evenly, never a whole frame at once: $steps", steps.max() < 1.5f * steps.min() && steps.max() < 0.9 / projectFps)
        line.performTouchInput { advanceEventTime(200); up() }
        rule.waitForIdle()
        assertEquals("let go: a whole frame", snapFrame(st.playhead), st.playhead, 0f)
        // (under a locked playhead the timeline may glide on first, as a fling does)
        if (!center) assertEquals("the frame it was let go on", snapFrame(seen.last()), st.playhead, 1.01f / projectFps.toFloat())
    }

    /** Two fingers down in the middle of a scrub, or a tap that stops the last glide: still a whole frame in the end. */
    @Test fun anInterruptedScrubStillEndsOnAWholeFrame() {
        val st = EditorState().apply { playhead = 5f; magnet = false }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, Tool.SELECT, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        val line = rule.onNodeWithTag("timeline")
        fun dragOff() {
            line.performTouchInput { down(Offset(width / 2f, 10f * density)); moveBy(Offset(-40f * density, 0f)) }
            for (i in 1..20) { line.performTouchInput { moveBy(Offset(-1f, 0f)) }; rule.waitForIdle(); if (kotlin.math.abs(st.playhead - snapFrame(st.playhead)) > 0.004f) break }
            assertTrue("between two frames", st.playhead != snapFrame(st.playhead))
        }
        dragOff()
        line.performTouchInput { down(1, Offset(width / 4f, 60f * density)); up(1); up(0) }
        rule.waitForIdle()
        assertEquals("two fingers", snapFrame(st.playhead), st.playhead, 0f)
        dragOff()
        rule.mainClock.autoAdvance = false
        line.performTouchInput { advanceEventTime(200); up() }
        rule.mainClock.advanceTimeByFrame(); rule.mainClock.advanceTimeByFrame()
        line.performTouchInput { down(Offset(width / 2f, 300f * density)); advanceEventTime(30); up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals("a tap in the glide", snapFrame(st.playhead), st.playhead, 0f)
    }

    @Test fun theRulerFollowsTheFinger() = scrub(center = false)
    @Test fun theTimelineUnderALockedPlayheadFollowsTheFinger() = scrub(center = true)

    /** A glide to the film's end never swings past it, where the monitor is black; one that goes there on purpose may. */
    @Test fun aGlideStopsAtTheFilmsEnd() {
        org.junit.Assert.assertEquals(6f, glideLimit(1.76f, 5.96f, 6f), 0f)
        org.junit.Assert.assertEquals(9f, glideLimit(1f, 9f, 6f), 0f)
        org.junit.Assert.assertEquals(8f, glideLimit(8f, 2f, 6f), 0f)
    }
}
