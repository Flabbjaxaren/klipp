package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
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

/** The touch gestures: knife swipe (and taking it back), no drag-out delete, edge trims, long-press lift, slim lanes, scrub speeds, timecodes. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class GesturesTest {
    @get:Rule
    val rule = createComposeRule()
    private val dir = "build/shots"

    /** Second and height in dp below the ruler (V3 0, V2 40, V1 80, A1 132 …). pps = 16 dp/s. */
    private fun pt(sec: Float, yDp: Float): Offset {
        val d = rule.density.density
        return Offset(sec * 16f * d, (28f + yDp) * d)
    }
    private val v1 = 80f + 26f

    private fun timeline(st: EditorState, tool: Tool = Tool.SELECT) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { Timeline(st, tool, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
    }

    @Test fun quickSwipeDownCutsTheClip() {
        val st = EditorState()
        timeline(st)
        // the second A003 (13–22 s on V1): a quick swipe down at 18 s
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(18f, v1 - 10f)
            down(from)
            for (i in 1..4) moveTo(Offset(from.x, from.y + 12f * density * i))
            up()
        }
        rule.waitForIdle()
        val parts = st.clips.filter { it.track == 2 && it.name == "A003_intervju" && it.start >= 13f }.sortedBy { it.start }
        assertEquals(2, parts.size)
        assertEquals(18f, parts[1].start, 0.05f)
        assertEquals("only that clip is cut", 5, st.clips.count { it.track == 2 })
    }

    @Test fun aSwipeDownTakenBackBeforeLettingGoCutsNothing() {
        val st = EditorState()
        timeline(st)
        val n = st.clips.size
        // the second A003 (13–22 s on V1): swiped down at 18 s, then back up to where it went down, and let go
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(18f, v1 - 10f)
            down(from)
            for (i in 1..4) moveTo(Offset(from.x, from.y + 12f * density * i))
            for (i in 3 downTo 0) moveTo(Offset(from.x, from.y + 12f * density * i))
            up()
        }
        rule.waitForIdle()
        assertEquals("not cut", n, st.clips.size)
        assertEquals(0, st.undoCount)
        // down, back up, and down again: it cuts
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(18f, v1 - 10f)
            down(from)
            for (i in 1..4) moveTo(Offset(from.x, from.y + 12f * density * i))
            for (i in 3 downTo 0) moveTo(Offset(from.x, from.y + 12f * density * i))
            for (i in 1..4) moveTo(Offset(from.x, from.y + 12f * density * i))
            up()
        }
        rule.waitForIdle()
        val parts = st.clips.filter { it.track == 2 && it.name == "A003_intervju" && it.start >= 13f }.sortedBy { it.start }
        assertEquals(2, parts.size)
        assertEquals(18f, parts[1].start, 0.05f)
    }

    @Test fun slowVerticalDragStillMovesBetweenTracks() {
        val st = EditorState()
        timeline(st)
        // B-roll (8–13 s on V1): rest a moment (shorter than a long press), then drag down slowly onto A? no – up to V2
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(10.5f, v1)
            down(from)
            advanceEventTime(250)
            for (i in 1..12) moveTo(Offset(from.x, from.y - 40f * density * i / 12))
            up()
        }
        rule.waitForIdle()
        assertEquals("moved to V2, not cut", 1, st.clips.first { it.id == 2L }.track)
        assertEquals(1, st.clips.count { it.name == "B-roll_hamn" })
    }

    @Test fun draggingAClipUpOutOfTheTimelineDeletesNothing() {
        val st = EditorState()
        timeline(st)
        val n = st.clips.size
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(10.5f, v1)
            down(from)
            advanceEventTime(250)
            // up past the ruler (above the tracks), and flung up hard
            for (i in 1..14) moveTo(Offset(from.x, from.y - (v1 + 40f) * density * i / 14))
            up()
        }
        rule.waitForIdle()
        // (taken up, a clip goes to a track over the others – deleting is the Delete button)
        assertNotNull("B-roll kept", st.clips.firstOrNull { it.id == 2L })
        assertEquals(n, st.clips.size)
    }

    @Test fun anyEdgeTrimsWithoutSelectingFirst() {
        val st = EditorState()
        timeline(st)
        assertNull(st.selected)
        // B-roll's right edge (13 s), grabbed just inside, dragged 2 s left
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(12.75f, v1)
            down(from)
            for (i in 1..12) moveTo(Offset(from.x - 2f * 16f * density * i / 12, from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(3f, st.clips.first { it.id == 2L }.length, 0.05f)
    }

    /** An edge goes as far as a single frame – it stopped half a second short, however far in the clip was zoomed. */
    @Test fun anEdgeTrimsDownToAFrame() {
        val st = EditorState()
        timeline(st)
        // B-roll (8–13 s): its right edge pulled 6 s left, past its start
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(12.75f, v1)
            down(from)
            for (i in 1..24) moveTo(Offset(from.x - 6f * 16f * density * i / 24, from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(FRAME, st.clips.first { it.id == 2L }.length, 0.005f)
    }

    /** Zoomed out, a small clip is taken hold of wherever the finger lands on it: it moves, selected or not, never trims. */
    @Test fun aSmallClipMovesAndNeverTrims() {
        for (selected in listOf(false, true)) for (at in listOf(8.1f, 9f, 9.9f)) {
            // 2 s = 32 dp
            val st = EditorState(listOf(Clip(1, "A", ClipKind.VIDEO, 2, 8f, 2f, 1f, 10f, 0)))
            st.magnetic = false
            if (selected) st.selected = 1L
            shown.value = st
            if (!set) { set = true; rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { shown.value?.let { s -> androidx.compose.runtime.key(s) { Timeline(s, Tool.SELECT, Modifier.fillMaxSize()) } } } } } }
            rule.waitForIdle()
            val y = v1Middle()
            rule.onNodeWithTag("timeline").performTouchInput {
                val from = Offset(pt(at, 0f).x, y); down(from); advanceEventTime(250)
                for (i in 1..12) moveTo(Offset(from.x + 4f * 16f * density * i / 12, from.y))
                up()
            }
            rule.waitForIdle()
            val c = st.clips.single()
            assertEquals("length, $selected $at", 2f, c.length, 1e-3f)
            assertEquals("moved, $selected $at", 12f, c.start, 0.6f)
        }
    }
    /** (empty tracks are slim: V1 isn't where [v1] says) */
    private fun v1Middle() = rule.onNodeWithTag("trackHeader:V1").getBoundsInRoot().let { (it.top + it.bottom).value / 2 * rule.density.density } -
        rule.onNodeWithTag("timeline").getBoundsInRoot().top.value * rule.density.density
    private val shown = androidx.compose.runtime.mutableStateOf<EditorState?>(null)
    private var set = false

    /** A selected clip's edge reaches out over the clip beside it only as far as that clip has an edge of its own. */
    @Test fun aSmallClipBesideTheSelectedOneIsTakenHoldOf() {
        val st = EditorState(listOf(Clip(1, "A", ClipKind.VIDEO, 2, 0f, 8f, 0f, 20f, 0), Clip(2, "B", ClipKind.VIDEO, 2, 8f, 2f, 1f, 10f, 0)))
        st.magnetic = false
        st.selected = 1L
        timeline(st)
        val y = v1Middle()
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = Offset(pt(8.3f, 0f).x, y); down(from); advanceEventTime(250)
            for (i in 1..12) moveTo(Offset(from.x + 5f * 16f * density * i / 12, from.y))
            up()
        }
        rule.waitForIdle()
        assertEquals(8f, st.clips.first { it.id == 1L }.length, 1e-3f)
        assertEquals(2f, st.clips.first { it.id == 2L }.length, 1e-3f)
        assertEquals(13f, st.clips.first { it.id == 2L }.start, 0.6f)
    }

    @Test fun tapOnAnEdgeSelectsTheClip() {
        val st = EditorState()
        timeline(st)
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(8.3f, v1)); up() }
        rule.waitForIdle()
        assertEquals(2L, st.selected)
    }

    @Test fun holdingAClipLiftsItForAFreeMove() {
        val st = EditorState()
        timeline(st)
        rule.onNodeWithTag("timeline").performTouchInput {
            val from = pt(10.5f, v1)
            down(from)
            advanceEventTime(700) // long press: the clip lifts
            // straight down fast – would be a cut without the hold
            for (i in 1..4) moveTo(Offset(from.x, from.y + 13f * density * i))
            up()
        }
        rule.waitForIdle()
        assertEquals("not cut", 1, st.clips.count { it.name == "B-roll_hamn" })
    }

    @Test fun emptyTracksBecomeSlimLanes() {
        val clips = listOf(
            Clip(1, "A", ClipKind.VIDEO, 2, 0f, 5f, 0f, 10f, 0),
            Clip(2, "A", ClipKind.AUDIO, 3, 0f, 5f, 0f, 10f, 0),
        )
        val st = EditorState(clips)
        timeline(st)
        val v2 = rule.onNodeWithTag("trackHeader:V2").getBoundsInRoot()
        val v1h = rule.onNodeWithTag("trackHeader:V1").getBoundsInRoot()
        assertEquals("slim V2", 16f, (v2.bottom - v2.top).value, 0.6f)
        assertEquals("V1 full", 52f, (v1h.bottom - v1h.top).value, 0.6f)
        rule.onRoot().captureRoboImage("$dir/41_smala_spar.png")
    }

    @Test fun scrubTiersHalveTheSpeedFurtherDown() {
        val t = ScrubTiers(deadPx = 30f, stepPx = 50f)
        t.start(0f, 0f, 10.0)
        assertEquals(11.0, t.at(100f, 0f, 0.01), 1e-9)
        // into tier 1 (½): re-anchored, nothing jumps
        assertEquals(11.0, t.at(100f, 31f, 0.01), 1e-9)
        assertEquals(1, t.tier)
        assertTrue(t.changed)
        assertEquals(11.5, t.at(200f, 31f, 0.01), 1e-9)
        // further down: ¼, then ⅛
        t.at(200f, 81f, 0.01); assertEquals(2, t.tier)
        assertEquals(11.75, t.at(300f, 81f, 0.01), 1e-9)
        t.at(300f, 131f, 0.01); assertEquals(3, t.tier)
        // back up a little past the boundary: hysteresis keeps the tier, further up it returns
        t.at(300f, 125f, 0.01); assertEquals(3, t.tier)
        t.at(300f, 100f, 0.01); assertEquals(2, t.tier)
        assertFalse(t.changed.also { t.at(300f, 100f, 0.01) } && t.changed)
        assertEquals("¼×", ScrubTiers.label(2))
    }

    @Test fun typedTimecodes() {
        val before = projectFps
        projectFps = 25.0
        try {
            assertEquals(15.48f, parseTimecode("1512", 0f)!!, 1e-4f)
            assertEquals(1.48f, parseTimecode("1:12", 0f)!!, 1e-4f)
            assertEquals(60f, parseTimecode("1.00.00", 0f)!!, 1e-4f)
            assertEquals(3661f, parseTimecode("01:01:01:00", 0f)!!, 1e-3f)
            assertEquals(12f, parseTimecode("+200", 10f)!!, 1e-4f)
            assertEquals(9f, parseTimecode("-1:00", 10f)!!, 1e-4f)
            assertEquals(0f, parseTimecode("-100", 0.5f)!!, 1e-4f)
            assertNull(parseTimecode("", 0f))
            assertNull(parseTimecode("abc", 0f))
            assertNull(parseTimecode("1:2:3:4:5", 0f))
        } finally {
            projectFps = before
        }
    }

    @Test fun whisperWordsBecomeWordsWithMediaTimes() {
        val json = """[{"t0":0,"t1":400,"text":" Hej"},{"t0":400,"t1":450,"text":","},{"t0":500,"t1":900,"text":" där"},{"t0":900,"t1":950,"text":" "}]"""
        val w = se.gendut.klipp.engine.SpeechText.words(json, 10.0)
        assertEquals(listOf("Hej,", "där"), w.map { it.text })
        assertEquals(10.0, w[0].start, 1e-9)
        assertEquals(10.45, w[0].end, 1e-9)
        assertEquals(10.5, w[1].start, 1e-9)
    }

    @Test fun holdOneFingerOnThePictureAndTapBesideItStepsFrames() {
        val st = EditorState()
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        val start = st.playhead
        rule.onNodeWithTag("monitorArea").performTouchInput {
            down(0, center)
            advanceEventTime(500)
            down(1, Offset(center.x + 120f * density, center.y))
            up(1)
            advanceEventTime(200)
            down(1, Offset(center.x + 120f * density, center.y))
            up(1)
            up(0)
        }
        rule.waitForIdle()
        assertEquals("two frames forward", start + 2 * FRAME, st.playhead, 1e-3f)
        assertEquals("no undo", 0, st.undoCount)
    }

    @Test fun draggingOnThePictureScrubs() {
        val st = EditorState()
        rule.setContent { KlippTheme { KlippApp(st, AppUi()) } }
        rule.waitForIdle()
        val start = st.playhead
        rule.onNodeWithTag("monitorArea").performTouchInput {
            val from = Offset(width * 0.2f, height * 0.3f)
            down(from)
            for (i in 1..10) moveTo(Offset(from.x + width * 0.5f * i / 10, from.y))
            up()
        }
        rule.waitForIdle()
        // the whole width = 6 s at full speed: half the width ≈ 3 s (minus the touch slop)
        assertTrue("scrubbed forward: ${st.playhead}", st.playhead - start in 2.6f..3.05f)
    }

    @Test fun keyframeZoomKeepsThePointUnderTheFingers() {
        val v = KfView()
        assertFalse(v.zoomed)
        v.zoomAround(0.5f, 4f)
        assertEquals(0.375f, v.a, 1e-5f); assertEquals(0.625f, v.b, 1e-5f)
        // zoom around a point near the start: it stays at the same place on screen, the view stays inside the clip
        v.reset(); v.zoomAround(0.1f, 10f)
        assertEquals(0.09f, v.a, 1e-5f); assertEquals(0.19f, v.b, 1e-5f)
        v.pan(-1f)
        assertEquals(0f, v.a, 1e-6f); assertEquals(0.1f, v.b, 1e-5f)
        // never more than 50×, never outside the clip
        v.zoomAround(0.05f, 1000f); assertEquals(KfView.MIN_SPAN, v.b - v.a, 1e-5f)
        v.show(0.9f); assertTrue(0.9f in v.a..v.b)
        v.reset(); assertFalse(v.zoomed)
    }
}
