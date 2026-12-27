package se.gendut.klipp

import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.KfEase

/**
 * Editing keyframes with the fingers: the lane, the zoom bar and the value graph. The clip lies at 2–12 s and every
 * control is 900 px wide, so a second is 90 px; the graph is 450 px high and shows 94–146 for the values 100, 140, 120.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75PropsKeyframeUiTest {
    @get:Rule val rule = createComposeRule()

    private var fps = 25.0
    @Before fun rate() { fps = projectFps; projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private fun key(t: Float, vararg v: Double, interp: String = "Linear") = UiKf(t, Math.round(t * 100.0), interp, v.toList())

    private var keys by mutableStateOf(listOf(key(4f, 100.0), key(7f, 140.0), key(10f, 120.0)))
    private var playhead by mutableFloatStateOf(2f)
    private var reversed = false
    private var limits: ClosedFloatingPointRange<Double>? = null
    private var eases = true
    private var keep: ((UiKf, List<Double>) -> List<Double>)? = null
    private val view = KfView()
    /** What the owner was asked for; times in hundredths of a second. */
    private val log = ArrayList<String>()
    private var lives = 0
    private lateinit var shownIn: View

    private fun c(t: Float) = Math.round(t * 100)
    private fun ask(s: String) { log += s }

    /** The owner applies what it is asked for, as the engine would. */
    private fun anim() = AnimUi(
        "scale", keys, 2f, 12f, { playhead }, { ask("toggle") }, { ask("key") }, { ask("jump ${c(it)}"); playhead = it },
        { k, t -> ask("move ${k.mt} ${c(t)}"); keys = keys.map { if (it.mt == k.mt) it.copy(t = t) else it } },
        { ask("interp ${it.mt}") }, view = view,
        onEase = if (eases) ({ k: UiKf, e: String -> ask("ease ${k.mt} $e") }) else null,
        onInfluence = { k, i, o, e -> ask("influence ${k.mt} ${i?.let { Math.round(it * 100) }} ${o?.let { Math.round(it * 100) }} $e") },
        onValue = { k, v -> ask("value ${k.mt} ${v.map { Math.round(it) }}"); keys = keys.map { if (it.mt == k.mt) it.copy(v = v) else it } },
        onLive = { if (it != null) lives++ else ask("live over") }, onLiveDrop = { ask("live dropped") },
        onDelete = if (eases) ({ k: UiKf -> ask("delete ${k.mt}") }) else null, reversed = reversed, limits = limits,
        onEdits = { es ->
            ask("edits " + es.joinToString { e -> "${e.mt}" + (e.t?.let { " t${c(it)}" } ?: "") + (e.v?.let { v -> " v${v.map { Math.round(it) }}" } ?: "") })
            keys = keys.map { k -> es.firstOrNull { it.mt == k.mt }?.let { e -> k.copy(t = e.t ?: k.t, v = e.v ?: k.v) } ?: k }
        },
        keep = keep,
    )

    private fun show(width: Int, content: @Composable () -> Unit) {
        rule.setContent { shownIn = LocalView.current; KlippTheme { Box(Modifier.width(width.dp)) { content() } } }
        rule.waitForIdle()
        // (away from the clock's zero, where a first touch counts as the second of a double tap)
        rule.mainClock.advanceTimeBy(2000)
    }
    private var picked = 0
    private fun showLane() = show(300) { LaneTrack(anim(), Modifier.fillMaxWidth(), onPick = { picked++ }) }
    private var doubles = 0
    private fun showGraph() = show(332) {
        KfGraph(anim(), lead = 0.dp, zoomStrip = false, trail = 0.dp, onDoubleTap = { doubles++ }, choosing = true)
    }
    private val lane = "lane:scale"
    private val graph = "kfgraphview:scale"

    private fun drag(tag: String, x0: Float, y0: Float, x1: Float, y1: Float, end: String = "up") {
        rule.onNodeWithTag(tag).performTouchInput {
            down(Offset(x0, y0))
            for (i in 1..6) moveTo(Offset(x0 + (x1 - x0) * i / 6, y0 + (y1 - y0) * i / 6))
            if (end == "cancel") cancel() else up()
        }
        rule.waitForIdle()
    }
    private fun tap(tag: String, x: Float, y: Float) { rule.onNodeWithTag(tag).performTouchInput { click(Offset(x, y)) }; rule.waitForIdle() }
    private fun hold(tag: String, x: Float, y: Float) { rule.onNodeWithTag(tag).performTouchInput { longClick(Offset(x, y)) }; rule.waitForIdle() }

    /** Where value [v] lies in the graph at its first scale. */
    private fun y(v: Double) = (10 + (1 - (v - 94) / 52) * 430).toFloat()

    // ---------------------------------------------------------------- the lane

    @Test fun tapsOnTheLaneGoToAKeyframeOrAFrame() {
        showLane()
        tap(lane, 470f, 48f)
        tap(lane, 300f, 48f)
        assertEquals("the keyframe near the finger, else a whole frame", listOf("jump 700", "jump 532"), log)
        assertEquals(2, picked)
    }

    @Test fun aKeyframeIsDraggedAndCatchesOnAnotherLanes() {
        view.snapTimes = { if (it == "scale") listOf(8.12f, 30f) else emptyList() }
        showLane()
        drag(lane, 450f, 48f, 360f, 48f)
        assertEquals(listOf("move 700 600", "jump 600"), log)
        log.clear()
        drag(lane, 360f, 48f, 540f, 48f)
        assertEquals("8.0 is near 8.12", listOf("move 700 812", "jump 812"), log)
        assertNull("the line goes with the finger", view.snapAt)
        assertEquals("moving isn't choosing the property", 0, picked)
    }

    @Test fun besideTheKeyframesTheLaneScrubsAndCatches() {
        showLane()
        drag(lane, 300f, 48f, 430f, 48f)
        assertTrue(log.all { it.startsWith("jump ") })
        assertEquals("jump 700", log.last())
        assertTrue("on the way it followed the finger", log.size > 2)
    }

    @Test fun upwardDragsAndTakenGesturesMoveNoKeyframe() {
        showLane()
        drag(lane, 450f, 90f, 490f, 5f)
        drag(lane, 450f, 48f, 600f, 48f, end = "cancel")
        assertEquals(emptyList<String>(), log)
        assertEquals(7f, keys[1].t, 0f)
    }

    @Test fun aHeldKeyframeOpensItsMenu() {
        showLane()
        hold(lane, 450f, 48f)
        rule.onNodeWithTag("kfease:${KfEase.HOLD}").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("kfmenu:scale").assertDoesNotExist()
        hold(lane, 180f, 48f)
        rule.onNodeWithTag("kfdelete").performClick()
        rule.waitForIdle()
        hold(lane, 180f, 48f)
        rule.onNodeWithTag("kfmenugraph").performClick()
        rule.waitForIdle()
        assertEquals(listOf("ease 700 hold", "delete 400"), log)
        assertEquals(setOf("scale"), view.graphs)
    }

    @Test fun theMenuOfAReversedClipStoresTheOtherEase() {
        reversed = true
        showLane()
        hold(lane, 450f, 48f)
        rule.onNodeWithTag("kfease:${KfEase.IN}").performClick()
        rule.waitForIdle()
        assertEquals(listOf("ease 700 ${KfEase.OUT}"), log)
    }

    @Test fun withoutAMenuALongPressStepsTheInterpolation() {
        eases = false
        showLane()
        hold(lane, 720f, 48f)
        assertEquals(listOf("interp 1000"), log)
        assertEquals(listOf("autoBezier", "linear", "hold", "hold", "linear"), listOf("Linear", "Hold", "Bezier", "EaseIn", "?").map(::nextInterp))
    }

    @Test fun aPinchZoomsTheLanesAndThePlayheadStaysInView() {
        showLane()
        rule.onNodeWithTag(lane).performTouchInput {
            down(0, Offset(300f, 48f)); down(1, Offset(600f, 48f))
            updatePointerTo(0, Offset(150f, 48f)); updatePointerTo(1, Offset(750f, 48f)); move()
            up(0); up(1)
        }
        rule.waitForIdle()
        assertEquals(0.25f, view.a, 0.02f); assertEquals(0.75f, view.b, 0.02f)
        assertTrue(log.isEmpty())
        tap(lane, 90f, 48f)
        assertEquals("through the zoom", 5f, playhead, 0.2f)
        rule.runOnIdle { playhead = 11f }
        rule.waitForIdle()
        assertTrue("${view.a}–${view.b}", 0.9f in view.a..view.b && view.zoomed)
    }

    // ---------------------------------------------------------------- the row around it

    @Test fun steppingBetweenKeyframesAndTheGraphButton() {
        playhead = 11.96f
        keys = listOf(key(4f, 100.0), key(12f, 120.0))
        show(400) { Column { Stopwatch(anim()); KeyframeNav(anim()); KeyframeLane(anim()) } }
        assertEquals("a key at the clip's end is the last frame's", 1200L, anim().atPlayhead!!.mt)
        rule.onNodeWithTag("kfnext:scale").performClick()
        rule.waitForIdle()
        assertTrue("nothing after it", log.isEmpty())
        rule.onNodeWithTag("kfprev:scale").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("kfprev:scale").performClick()
        rule.onNodeWithTag("kf:scale").performClick()
        rule.onNodeWithTag("stopwatch:scale").performClick()
        assertEquals(listOf("jump 400", "key", "toggle"), log)
        rule.onNodeWithTag("kfgraph:scale").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag(graph).assertExists()
        rule.runOnIdle { keys = emptyList() }
        rule.waitForIdle()
        rule.onNodeWithTag(lane).assertDoesNotExist()
    }

    @Test fun theZoomBarsEndsMiddleAndSides() {
        show(300) { KfZoomBar(anim(), lead = 0.dp, side = 0.dp, quiet = true) }
        val bar = "kfzoom:scale"
        drag(bar, 895f, 20f, 445f, 20f)
        assertEquals(0f, view.a, 0f); assertEquals(0.5f, view.b, 0.01f)
        drag(bar, 225f, 20f, 405f, 20f)
        assertEquals("the thumb pans", 0.2f, view.a, 0.01f); assertEquals(0.7f, view.b, 0.01f)
        drag(bar, 182f, 20f, 272f, 20f)
        assertEquals("the left end alone", 0.3f, view.a, 0.01f); assertEquals(0.7f, view.b, 0.01f)
        tap(bar, 850f, 20f)
        assertEquals("beside the thumb: go there", 1f, view.b, 0.01f); assertEquals(0.6f, view.a, 0.01f)
        drag(bar, 545f, 20f, 899f, 20f)
        assertEquals("never closer than this", KfView.MIN_SPAN, view.b - view.a, 0.002f)
        rule.mainClock.advanceTimeBy(1000)
        rule.runOnIdle { view.set(0.2f, 0.8f) }
        rule.onNodeWithTag(bar).performTouchInput { doubleClick(Offset(450f, 20f)) }
        rule.waitForIdle()
        assertFalse(view.zoomed)
    }

    // ---------------------------------------------------------------- the graph

    @Test fun aPointDraggedChangesItsValueAndThePictureFollows() {
        showGraph()
        drag(graph, 450f, y(140.0), 450f, y(130.0))
        assertEquals(listOf("value 700 [130]", "live over"), log)
        assertTrue(lives > 1)
        log.clear()
        drag(graph, 450f, y(130.0), 450f, y(121.0))
        assertEquals("caught on the next keyframe's value", listOf("value 700 [120]", "live over"), log)
    }

    @Test fun valuesStopAtTheirLimitsAndAtWhatIsKept() {
        limits = 0.0..135.0
        showGraph()
        drag(graph, 720f, y(120.0), 720f, 12f)
        assertEquals("value 1000 [135]", log.first())
        log.clear()
        rule.runOnIdle { keep = { _, v -> v.map { it.coerceAtLeast(98.0) } }; keys = keys.map { it.copy(interp = "Bezier") } }
        rule.waitForIdle()
        drag(graph, 180f, y(100.0), 180f, 440f)
        assertEquals("value 400 [98]", log.first())
    }

    @Test fun aPointDraggedSidewaysMovesItsTime() {
        view.snapTimes = { listOf(5.12f) }
        showGraph()
        drag(graph, 180f, y(100.0), 272f, y(100.0))
        assertEquals(listOf("move 400 512", "jump 512"), log)
        log.clear()
        drag(graph, 450f, y(140.0), 540f, y(140.0))
        assertEquals("no other near: whole frames", listOf("move 700 800", "jump 800"), log)
        assertEquals("no live picture for a time", 0, lives)
    }

    @Test fun aHandleSetsTheInfluenceOfItsSide() {
        showGraph()
        drag(graph, 270f, y(100.0), 315f, y(100.0))
        assertEquals(listOf("influence 400 null 50 EaseOut", "live over"), log)
    }

    @Test fun onAReversedClipTheRightHandleIsTheIncomingSide() {
        reversed = true
        showGraph()
        drag(graph, 270f, y(100.0), 315f, y(100.0))
        assertEquals(listOf("influence 400 50 null EaseIn", "live over"), log)
    }

    @Test fun chosenKeyframesMoveTogether() {
        showGraph()
        hold(graph, 180f, y(100.0))
        tap(graph, 720f, y(120.0))
        assertEquals(listOf(4f, 10f), view.selTimes)
        assertTrue("choosing goes nowhere", log.isEmpty())
        drag(graph, 720f, y(120.0), 810f, y(120.0))
        assertEquals(listOf("edits 400 t500, 1000 t1100", "jump 1100"), log)
        assertEquals("the choice went along", listOf(5f, 11f), view.selTimes)
        log.clear()
        drag(graph, 270f, y(100.0), 270f, y(110.0))
        assertEquals(listOf("edits 400 v[110], 1000 v[130]", "live over"), log)
        log.clear()
        tap(graph, 810f, y(130.0))
        assertEquals("a tap drops one", listOf(5f), view.selTimes)
        tap(graph, 600f, 420f)
        assertNull("beside them: all let go", view.selKey)
        assertEquals(1, log.size)
    }

    @Test fun aBoxDrawnFromALongPressChoosesWhatIsInIt() {
        showGraph()
        rule.onNodeWithTag(graph).performTouchInput { down(Offset(100f, 20f)) }
        rule.mainClock.advanceTimeBy(900)
        rule.onNodeWithTag(graph).performTouchInput { moveTo(Offset(300f, 100f)); moveTo(Offset(560f, 200f)); up() }
        rule.waitForIdle()
        assertEquals("scale" to listOf(7f), view.selKey to view.selTimes)
        assertTrue(log.isEmpty())
        // another property's choice isn't this one's
        view.select("rotation", listOf(7f))
        assertTrue(view.chosen(anim()).isEmpty())
        view.select("rotation", emptyList())
        assertNull(view.selKey)
    }

    @Test fun thePlayheadLineScrubsAndGoesBackWhenTheGestureIsTaken() {
        playhead = 5.52f
        showGraph()
        drag(graph, 317f, 250f, 440f, 250f)
        assertEquals("jump 700", log.last())
        log.clear()
        rule.runOnIdle { playhead = 5.52f }
        drag(graph, 317f, 250f, 600f, 250f, end = "cancel")
        assertEquals("jump 552", log.last())
        log.clear()
        drag(graph, 450f, y(140.0), 450f, 200f, end = "cancel")
        assertEquals(listOf("live dropped"), log)
        assertEquals(140.0, keys[1].v[0], 0.0)
    }

    @Test fun emptyGraphPansOneWayPinchesAndDoubleTaps() {
        view.set(0.25f, 0.75f)
        showGraph()
        drag(graph, 600f, 420f, 510f, 425f)
        assertEquals(0.3f, view.a, 0.005f); assertEquals(0.8f, view.b, 0.005f)
        drag(graph, 600f, 420f, 603f, 300f)
        assertEquals("up and down is the values' way", 0.3f, view.a, 0.005f)
        assertTrue(log.isEmpty())
        rule.runOnIdle { view.fit() }
        rule.waitForIdle()
        assertFalse(view.zoomed)
        rule.onNodeWithTag(graph).performTouchInput {
            down(0, Offset(300f, 250f)); down(1, Offset(600f, 250f))
            updatePointerTo(0, Offset(150f, 250f)); updatePointerTo(1, Offset(750f, 250f)); move()
            up(0); up(1)
        }
        rule.waitForIdle()
        assertEquals(0.5f, view.b - view.a, 0.02f)
        rule.onNodeWithTag(graph).performTouchInput { doubleClick(Offset(600f, 420f)) }
        rule.waitForIdle()
        assertEquals(1, doubles)
    }

    @Test fun pointsOnTopOfEachOtherAreTakenInTurn() {
        keys = listOf(key(4f, 100.0, 100.0), key(10f, 140.0, 140.0))
        showGraph()
        repeat(2) { tap(graph, 180f, y(100.0)); rule.mainClock.advanceTimeBy(1000) }
        log.clear()
        drag(graph, 180f, y(100.0), 180f, y(120.0))
        assertEquals("the second curve's", "value 400 [100, 120]", log.first())
        assertEquals(0, doubles)
    }

    @Test fun theCurveIsDrawnAsItPlays() {
        showGraph()
        fun curveAt(x: Float, v: Double) = K75PropsPaint.of(shownIn).shows(graphColor(0), 48f + x, y(v))
        rule.runOnIdle { assertTrue("straight between them", curveAt(315f, 120.0)); assertFalse(curveAt(315f, 100.0)) }
        rule.runOnIdle { keys = listOf(key(4f, 100.0, interp = "Hold"), key(7f, 140.0), key(10f, 120.0)) }
        rule.waitForIdle()
        rule.runOnIdle { assertTrue("held", curveAt(330f, 100.0)); assertFalse(curveAt(315f, 120.0)) }
    }

    // ---------------------------------------------------------------- the numbers behind it

    @Test fun segmentsOfAHeldASmoothAndAReversedBox() {
        assertEquals(10.0, boxSegment(10.0, 20.0, 0.9, "Hold", false), 0.0)
        assertEquals("backwards the hold is the one before", 20.0, boxSegment(10.0, 20.0, 0.1, "Hold", true), 0.0)
        assertEquals(10.0, boxSegment(10.0, 20.0, 0.0, "Hold", true), 0.0)
        assertEquals(11.5625, boxSegment(10.0, 20.0, 0.25, "Bezier", false), 1e-9)
        assertEquals(20.0, boxSegment(10.0, 20.0, 3.0, "Linear", false), 0.0)
        val ks = listOf(key(1f, 10.0, interp = "Hold"), key(3f, 20.0))
        assertEquals(10.0, ks.graphValueAt(2f, 0, box = true)!!, 0.0)
        assertEquals(15.0, ks.graphValueAt(2f, 0, reversed = true, box = true)!!, 1e-9)
        assertEquals(listOf(10.0, 20.0), listOf(ks.graphValueAt(0f, 0), ks.graphValueAt(9f, 0)))
        assertNull(ks.graphValueAt(2f, 1)); assertNull(emptyList<UiKf>().graphValueAt(2f, 0))
    }

    @Test fun groupsStopAtTheClipAndTheLimits() {
        assertEquals(-1f, groupShift(listOf(3f, 5f), -4f, 2f, 11.96f), 1e-5f)
        assertEquals(6.96f, groupShift(listOf(3f, 5f), 40f, 2f, 11.96f), 1e-4f)
        assertEquals("one already outside goes no further", 0f, groupShift(listOf(1f, 5f), -1f, 2f, 11.96f), 0f)
        assertEquals(0f, groupShift(emptyList(), 3f, 0f, 9f), 0f)
        assertEquals(10.0, groupLift(listOf(50.0, 90.0), 30.0, 0.0..100.0), 0.0)
        assertEquals(-50.0, groupLift(listOf(50.0, 90.0), -80.0, 0.0..100.0), 0.0)
        assertEquals(30.0, groupLift(listOf(50.0), 30.0, null), 0.0)
    }

    @Test fun typedNumbersInTheUsersOwnWay() {
        assertEquals(listOf(12.5, -3.0, 40.0, 1000.0), listOf(parseKfNumber("12,5"), parseKfNumber("\u22123"), parseKfNumber(" 40 %", " %"), parseKfNumber("1 000")))
        for (bad in listOf("", "-", ".", "%", "1,2,3", "40 dB", "1e999")) assertNull(bad, parseKfNumber(bad, "%"))
    }

    @Test fun theScaleOfTheValues() {
        assertEquals(94.0 to 146.0, graphRange(keys))
        assertEquals("a flat curve gets a band", 90.0 to 110.0, graphRange(listOf(key(1f, 100.0))))
        assertEquals(0.0 to 1.0, graphRange(listOf(key(1f, Double.NaN))))
        assertEquals(107.0 to 133.0, zoomRange(94.0 to 146.0, 0.5))
        assertTrue(zoomRange(94.0 to 146.0, 1e-12).let { it.second > it.first })
        assertEquals(1e6, zoomRange(0.0 to 10.0, 1e12).let { it.second - it.first }, 1.0)
        assertEquals(0.0 to 10.0, rangeShowing(0.0 to 10.0, 5.0))
        assertEquals(12.4, rangeShowing(0.0 to 10.0, 12.0).second, 1e-9)
        assertEquals(-2.4, rangeShowing(0.0 to 10.0, -2.0).first, 1e-9)
        assertEquals(listOf(100.0, 110.0, 120.0, 130.0, 140.0), valueTicks(94.0 to 146.0, 5f))
        assertTrue(valueTicks(3.0 to 3.0, 5f).isEmpty() && valueTicks(0.0 to Double.POSITIVE_INFINITY, 5f).isEmpty())
    }

    @Test fun theSidesOfAKeyframeTurnRoundOnAReversedClip() {
        val ks = listOf(key(1f, 1.0, interp = "EaseOut").copy(inInf = 0.2, outInf = 0.7), key(2f, 2.0, interp = "Hold"), key(3f, 3.0))
        assertTrue(hasOut(ks, 0)); assertFalse("a step after it", hasOut(ks, 1)); assertFalse("the last", hasOut(ks, 2))
        assertTrue(hasIn(ks, 1)); assertFalse(hasIn(ks, 2)); assertFalse(hasIn(ks, 0))
        assertFalse("backwards the hold is on the other side", hasOut(ks, 0, true)); assertTrue(hasOut(ks, 1, true))
        assertEquals(listOf(0.7, 0.2, 0.2, 0.7), listOf(true to false, false to false, true to true, false to true).map { (right, rev) -> sideInfluence(ks[0], right, rev) })
        assertTrue(sideEases(ks, 0, true, false)); assertFalse(sideEases(ks, 0, true, true))
        assertEquals(ks[0], mediaPrev(ks, 1, false)); assertEquals(ks[2], mediaPrev(ks, 1, true)); assertNull(mediaPrev(ks, 0, false))
    }
}
