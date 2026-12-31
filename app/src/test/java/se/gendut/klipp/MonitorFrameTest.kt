package se.gendut.klipp

import android.graphics.Color
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.CutTrace

/** A finger moves the playhead several times within one frame: the monitor works once per frame, and misses none. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30], qualifiers = "sv-w411dp-h891dp-mdpi", shadows = [ProjectCoverageEngineShadow::class, K90PhotoDecoderShadow::class, K90PhotoImageInfoShadow::class])
class MonitorFrameTest {
    // (the fixture puts projectFps back)
    @get:Rule(order = 0) val p = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val stage by lazy { K75LayersStage(rule, p) }

    @After fun traceOff() { CutTrace.only = emptySet(); CutTrace.drain() }

    @Test fun theTimeIsTheSameAsBefore() {
        val s = p.state
        for (fps in listOf(24000 / 1001.0, 25.0, 50.0, 60000 / 1001.0)) {
            projectFps = fps
            s.playing = false
            for (k in 0..400) {
                s.playhead = k * 0.0173f
                assertEquals(playheadSec(s.playhead, fps), s.monitorTime(), 0.0)
            }
            // playback keeps the clock's own time
            s.playing = true
            s.playhead = 1.2345f
            assertEquals(1.2345f.toDouble(), s.monitorTime(), 0.0)
        }
        s.playing = false
    }

    @Test fun readersAreToldOncePerFrame() {
        projectFps = 25.0
        val s = p.state
        s.playing = false
        s.scrubbing = true
        s.playhead = 1f
        val composed = ArrayList<Double>()
        val placed = ArrayList<Double>()
        rule.setContent {
            val t = s.monitorTime()
            SideEffect { composed.add(t) }
            Box(Modifier.size(10.dp).graphicsLayer { placed.add(s.monitorTime()) })
        }
        fun go(vararg places: Float) { for (ph in places) { rule.runOnIdle { s.playhead = ph }; rule.waitForIdle() } }
        rule.waitForIdle()
        composed.clear(); placed.clear()
        go(1.004f, 1.008f, 1.012f, 1.016f)
        assertEquals("composed within the frame", emptyList<Double>(), composed)
        assertEquals("layers within the frame", emptyList<Double>(), placed)
        // every frame passed is told, there and back
        go(1.024f, 1.035f, 1.05f, 1.064f, 1.09f, 1.05f)
        assertEquals(listOf(1.04, 1.08, 1.04), composed)
        assertEquals(listOf(1.04, 1.08, 1.04), placed.filterIndexed { i, t -> i == 0 || placed[i - 1] != t })
    }

    /** The case measured on the vivo: a whip on the edge of a turned clip at half size. */
    @Test fun aMovingEdgeIsDrawnOncePerFrame() {
        whip()
        // (compared with standing still: should taking the picture draw the scene, it does so in both)
        assertEquals("moves within the frame draw nothing", drawn(1.6f, 1.6f, 1.6f, 1.6f), drawn(1.604f, 1.608f, 1.612f, 1.616f))
        assertEquals("each new frame is drawn", listOf("41", "42", "43"), drawn(1.64f, 1.68f, 1.72f).distinct() - "40")
    }

    /** The player is on its way behind the still (it took up to 460 ms on the vivo): the still doesn't freeze meanwhile. */
    @Test fun theStillFollowsTheFingerUntilThePlayerIsShown() {
        whip()
        p.state.hidePlayer = true
        p.state.playerScrub = true
        assertEquals(listOf("41", "42", "43"), drawn(1.64f, 1.68f, 1.72f).distinct() - "40")
        assertTrue(p.state.previewCovers)
        p.state.hidePlayer = false
        stage.frames(6)
        assertFalse("the player's picture", stage.shown("livepreview"))
        assertFalse(p.state.previewCovers)
    }

    /** Held for the player to catch up with, the still stands; let go, it follows the finger again. */
    @Test fun aHeldStillStandsUntilItIsLetGo() {
        whip()
        p.state.hidePlayer = true
        p.state.playerScrub = true
        p.state.stillHeld = true
        stage.frames(6)
        val at = p.state.stillAt
        assertEquals("no new scene", emptyList<String>(), drawn(1.64f, 1.68f).distinct() - "40")
        assertTrue(p.state.previewCovers)
        assertTrue("the still in sight", stage.shown("livepreview"))
        assertEquals("its own frame still", at, p.state.stillAt)
        p.state.stillHeld = false
        assertEquals(listOf("43"), drawn(1.72f).distinct() - "42")
    }

    private fun whip() {
        stage.open(mapOf(1L to stage.plain(Color.RED)), listOf(stage.clip(100, 1, 0.0, 4.0, "scale" to 50.0, "rotation" to 22.0))) { q ->
            q.getJSONArray("video").getJSONObject(0).put("transitions", JSONArray(listOf(JSONObject().put("id", 1).put("effect", "whip")
                .put("start", 0.0).put("duration", 2.0).put("from", JSONObject.NULL).put("to", 100).put("reverse", false))))
        }
        stage.show { LivePreview(p.controller, p.state) }
        p.state.scrubbing = true
        p.state.playhead = 1.6f
        stage.untilColor(Color.RED)
        stage.frames(20)
        CutTrace.only = setOf("drag")
    }

    /** The frames the scene was drawn for, a picture of the monitor taken at each place. */
    private fun drawn(vararg places: Float): List<String> {
        CutTrace.drain()
        for (ph in places) { p.state.playhead = ph; stage.frames(6); stage.shot() }
        return CutTrace.drain().lines().filter { "still target=" in it }.map { it.substringAfter("target=").substringBefore(' ') }
    }
}
