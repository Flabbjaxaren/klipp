package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows

/** The value graph: drags that end in nothing, are refused or taken away, several keyframes at once, and what is painted. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90KeyGraphTest : K90KeyRig() {
    private val graph = "kfgraphview:scale"
    private var doubles = 0
    private fun showGraph() = show(332) {
        KfGraph(anim(), lead = 0.dp, zoomStrip = false, trail = 0.dp, onDoubleTap = { doubles++ }, choosing = true)
    }

    /** Where value [v] lies at the scale [lo]–[hi] (the first one: 94–146). */
    private fun y(v: Double, lo: Double = 94.0, hi: Double = 146.0) = (10 + (1 - (v - lo) / (hi - lo)) * 430).toFloat()
    private fun p(x: Float, v: Double) = Offset(x, y(v))
    private fun label() = rule.onNodeWithTag("kfgraphvalue").fetchSemanticsNode().config[SemanticsProperties.Text].joinToString("") { it.text }
    /** A keyframe's square is drawn at [x], [v]: its right side, below the curve and the handles. */
    private fun square(x: Float, v: Double) = painted { shows(graphColor(0), 48 + x + 15, y(v) + 10, 2) }

    @Test fun lettingGoWhereItWasSavesNothing() {
        limits = 100.0..140.0
        keys = listOf(key(4f, 100.0, interp = "EaseOut").copy(outInf = 0.5), key(7f, 140.0), key(10f, 120.0))
        val before = keys
        showGraph()
        go(graph, p(450f, 140.0), Offset(450f, 12f))
        assertEquals("already at its limit", listOf("live over"), log); log.clear()
        go(graph, p(315f, 100.0), p(345f, 100.0), p(315f, 100.0))
        assertEquals("the handle back", listOf("live over"), log); log.clear()
        go(graph, p(180f, 100.0), p(210f, 100.0), p(180f, 100.0))
        assertEquals("the time back", emptyList<String>(), log)
        rule.runOnIdle { view.select("scale", listOf(4f, 10f)) }
        go(graph, p(180f, 100.0), p(210f, 100.0), p(180f, 100.0))
        assertEquals("the chosen ones' too", emptyList<String>(), log)
        go(graph, p(720f, 120.0), p(720f, 110.0))
        assertEquals("one of them can't go lower: none does", listOf("live over"), log)
        assertEquals(before, keys); assertEquals(listOf(4f, 10f), view.selTimes)
        assertEquals("", label())
    }

    @Test fun whatTheOwnerRefusesGoesBackAfterAMoment() {
        accepts = false
        showGraph()
        fun settles(shown: () -> Boolean) {
            assertTrue("kept while the answer is awaited", shown())
            rule.mainClock.advanceTimeBy(1700)
            rule.waitForIdle()
            assertFalse("then as it is", shown())
        }
        go(graph, p(180f, 100.0), p(180f, 110.0))
        settles { label() == "110 %" }
        go(graph, p(270f, 100.0), p(315f, 100.0))
        settles { label() == "Inverkan 50 %" }
        go(graph, p(180f, 100.0), p(270f, 100.0))
        settles { square(270f, 100.0) }
        rule.runOnIdle { view.select("scale", listOf(4f, 10f)) }
        go(graph, p(180f, 100.0), p(270f, 100.0))
        settles { square(270f, 100.0) }
        rule.runOnIdle { view.select("scale", listOf(4f, 10f)) }
        go(graph, p(180f, 100.0), p(180f, 110.0))
        settles { label() == "110 %" }
        assertEquals(listOf("value 400 [110]", "live over", "influence 400 null 50 EaseOut", "live over", "move 400 500", "jump 500",
            "edits 400 t500, 1000 t1100", "jump 500", "edits 400 v[110], 1000 v[130]", "live over"), log)
    }

    @Test fun aGraphThatGoesMidDragDropsTheLivePicture() {
        showGraph()
        go(graph, p(180f, 100.0), p(180f, 110.0), end = "stay")
        assertEquals("110 %", label())
        assertTrue(square(180f, 110.0))
        rule.runOnIdle { there = false }
        rule.waitForIdle()
        assertEquals(listOf("live dropped"), log)
        assertEquals(100.0, keys[0].v[0], 0.0)
    }

    @Test fun aTakenSidewaysDragOrTouchLeavesTimeAndPlayhead() {
        view.snapTimes = { listOf(5.12f) }
        playhead = 5.52f
        showGraph()
        go(graph, p(180f, 100.0), p(281f, 100.0), end = "cancel")
        assertNull(view.snapAt)
        go(graph, Offset(317f, 250f), end = "cancel")
        assertEquals(emptyList<String>(), log)
        assertTrue("drawn where it was", square(180f, 100.0)); assertFalse(square(281f, 100.0))
    }

    @Test fun chosenKeyframesCatchTogetherAndStopAtTheClipsEnd() {
        view.snapTimes = { listOf(5.12f, 8f, 40f) }
        view.select("scale", listOf(4f, 10f))
        showGraph()
        go(graph, p(180f, 100.0), p(280f, 100.0), end = "stay")
        assertEquals(5.12f, rule.runOnIdle { view.snapAt })
        assertTrue("shown there", square(280.8f, 100.0)); assertFalse(square(180f, 100.0))
        on(graph)
        assertEquals(listOf("edits 400 t512, 1000 t1112", "jump 512"), log); log.clear()
        go(graph, p(280.8f, 100.0), p(540f, 100.0), end = "stay")
        assertNull("the last one is at the clip's end before the catch", rule.runOnIdle { view.snapAt })
        on(graph)
        assertEquals(listOf("edits 400 t596, 1000 t1196", "jump 596"), log)
        assertEquals(listOf(5.96f, 11.96f), view.selTimes.map { Math.round(it * 100) / 100f })
    }

    @Test fun aHeldPointIsChosenAndGoesOnWithTheFinger() {
        showGraph()
        rule.onNodeWithTag(graph).performTouchInput { down(p(450f, 140.0)) }
        rule.mainClock.advanceTimeBy(900)
        assertEquals(listOf(7f), rule.runOnIdle { view.selTimes })
        rule.onNodeWithTag(graph).performTouchInput { moveTo(p(450f, 135.0)); moveTo(p(450f, 130.0)); up() }
        rule.waitForIdle()
        assertEquals(listOf("edits 700 v[130]", "live over"), log)
    }

    @Test fun aBoxAroundNothingKeepsTheChoice() {
        view.select("scale", listOf(4f))
        showGraph()
        rule.onNodeWithTag(graph).performTouchInput { down(Offset(100f, 20f)) }
        rule.mainClock.advanceTimeBy(900)
        rule.onNodeWithTag(graph).performTouchInput { moveTo(Offset(200f, 60f)); moveTo(Offset(300f, 100f)) }
        rule.waitForIdle()
        assertTrue("the box is drawn", painted { shows(K.Primary, 48 + 200f, 100f, 2) })
        on(graph)
        assertFalse(painted { shows(K.Primary, 48 + 200f, 100f, 2) })
        hold(graph, 100f, 20f)
        assertEquals(listOf(4f), view.selTimes)
        assertEquals("neither goes anywhere", emptyList<String>(), log)
    }

    @Test fun anOwnerOfSingleKeyframesHasNoChoosing() {
        many = false
        view.select("scale", listOf(4f, 10f))
        showGraph()
        hold(graph, 450f, y(140.0))
        assertEquals("a long press is a tap", listOf("jump 700"), log); log.clear()
        go(graph, p(180f, 100.0), p(180f, 110.0))
        assertEquals("only the one dragged", listOf("value 400 [110]", "live over"), log)
    }

    @Test fun aValueStopsWhereItWillBeKept() {
        keep = { _, v -> v.map { it.coerceAtMost(125.0) } }
        showGraph()
        go(graph, p(720f, 120.0), p(720f, 134.0), end = "stay")
        assertEquals("125 %", label())
        assertTrue("the point stops there under the finger", square(720f, 125.0))
        on(graph)
        assertEquals("value 1000 [125]", log.first())
    }

    @Test fun fingersAboveEachOtherZoomTheValuesOnly() {
        showGraph()
        rule.onNodeWithTag(graph).performTouchInput {
            down(0, Offset(315f, 150f)); down(1, Offset(315f, 330f))
            updatePointerTo(0, Offset(315f, 60f)); updatePointerTo(1, Offset(315f, 420f)); move()
            up(0); up(1)
        }
        rule.waitForIdle()
        assertFalse("not the time", view.zoomed)
        // twice as fine around the middle: 107–133
        go(graph, Offset(720f, 225f), Offset(720f, 139f))
        assertEquals(listOf("value 1000 [125]", "live over"), log)
    }

    @Test fun aSlantedDragMovesTimeAndValues() {
        view.set(0.25f, 0.75f)
        showGraph()
        go(graph, Offset(600f, 420f), Offset(510f, 330f))
        assertEquals(0.3f, view.a, 0.005f)
        rule.runOnIdle { view.reset() }
        val lo = 94 - 90 * 52 / 430.0
        val at = y(120.0, lo, lo + 52)
        go(graph, Offset(720f, at), Offset(720f, at + 43))
        assertEquals("the scale went along: 83–135", "value 1000 [115]", log.first())
    }

    @Test fun tapsFarApartAreNoDoubleTap() {
        showGraph()
        tap(graph, 600f, 420f)
        tap(graph, 300f, 250f)
        assertEquals(0, doubles)
        assertEquals(listOf("jump 868", "jump 532"), log)
    }

    @Test fun stackedPointsComeRoundToTheFirstAgain() {
        keys = listOf(key(4f, 100.0, 100.0), key(10f, 140.0, 140.0))
        showGraph()
        repeat(3) { tap(graph, 180f, y(100.0)); rule.mainClock.advanceTimeBy(1000) }
        log.clear()
        go(graph, p(180f, 100.0), p(180f, 120.0))
        assertEquals("value 400 [120, 100]", log.first())
    }

    @Test fun keyframesWithoutValuesDrawNoCurveButKeepTheTime() {
        keys = listOf(key(4f), key(7f, 140.0))
        showGraph()
        assertFalse(painted { shows(graphColor(0), 48 + 180f, y(140.0), 3) })
        tap(graph, 540f, 350f)
        rule.mainClock.advanceTimeBy(600)
        rule.runOnIdle { keys = emptyList() }
        tap(graph, 600f, 250f)
        assertEquals(listOf("jump 800", "jump 868"), log)
        val uneven = listOf(key(1f, 1.0, 5.0), key(3f, 2.0))
        assertEquals("a missing component keeps the one before", 5.0, uneven.graphValueAt(2f, 1)!!, 0.0)
    }

    @Test fun chosenKeyframesAreRingedAndTheOneAtThePlayheadFilled() {
        playhead = 7f
        showGraph()
        fun filled(x: Float, v: Double) = painted { shows(graphColor(0), 48 + x + 8, y(v) + 8, 1) }
        fun ringed(x: Float, v: Double) = painted { shows(K.OnSurface, 48 + x + 27, y(v) + 10, 2) }
        assertTrue(filled(450f, 140.0)); assertFalse(filled(180f, 100.0)); assertFalse(ringed(180f, 100.0))
        rule.runOnIdle { view.select("scale", listOf(4f)) }
        assertTrue(filled(180f, 100.0)); assertTrue(ringed(180f, 100.0)); assertFalse(ringed(450f, 140.0))
    }

    @Test fun aSideThatEasesHasALightHandleAndABoxNone() {
        showGraph()
        fun handle() = painted { shows(K.PrimarySoft, 48 + 270f, y(100.0), 2) }
        assertFalse("linear: gray", handle())
        rule.runOnIdle { keys = keys.map { it.copy(interp = "Bezier") } }
        assertTrue(handle())
        rule.runOnIdle { box = true }
        assertFalse(handle())
        assertTrue("smooth as the crop plays it", painted { shows(graphColor(0), 48 + 247.5f, y(106.25), 3) })
        go(graph, p(270f, 100.0), p(315f, 100.0))
        assertEquals("nothing to take there", emptyList<String>(), log)
    }

    // ---------------------------------------------------------------- the value scale and the zoom strip

    /** The whole graph: the scale 180 px wide, the graph 846 px, the strip 78 px. */
    private fun showAll() { accepts = false; show(400) { KfGraph(anim(), lead = 60.dp) } }

    /** What 43 px are worth now: the last keyframe (120, the scale's middle) is dragged that far, and refused. */
    private fun reach(): Long {
        log.clear()
        go(graph, Offset(676.8f, 225f), Offset(676.8f, 182f))
        rule.mainClock.advanceTimeBy(1700)
        rule.waitForIdle()
        return log.first().removePrefix("value 1000 [").removeSuffix("]").toLong()
    }

    @Test fun theStripZoomsTheValuesAndADoubleTapFitsThem() {
        val strip = "kfgraphzoom:scale"
        showAll()
        assertTrue("its track", painted { shows(K.OutlineVar, 48 + 180 + 846 + 45f, 225f, 2) })
        assertEquals(125, reach())
        go(strip, Offset(40f, 100f), Offset(40f, 311f))
        assertTrue("down: wider", reach() in 129..132)
        rule.onNodeWithTag(strip).performTouchInput { doubleClick(Offset(40f, 200f)) }
        rule.waitForIdle()
        assertEquals(125, reach())
        go(strip, Offset(40f, 311f), Offset(40f, 100f))
        assertTrue("up: finer", reach() in 122..123)
    }

    @Test fun theScaleZoomsFromItsNumbersOnly() {
        val scale = "kfgraphscale:scale"
        showAll()
        go(scale, Offset(2f, 100f), Offset(2f, 320f))
        assertEquals("beside the numbers the panel scrolls", 125, reach())
        go(scale, Offset(150f, 100f), Offset(150f, 320f))
        val wide = reach()
        assertTrue("$wide", wide >= 129)
        rule.onNodeWithTag(scale).performTouchInput { down(Offset(150f, 200f)); cancel() }
        tap(scale, 150f, 200f)
        assertEquals("a touch taken away is no first tap", wide, reach())
        rule.onNodeWithTag(scale).performTouchInput { doubleClick(Offset(150f, 200f)) }
        rule.waitForIdle()
        assertEquals("fitted", 125, reach())
        go(scale, Offset(150f, 320f), Offset(150f, 100f))
        assertTrue("up: finer", reach() in 121..123)
    }
}
