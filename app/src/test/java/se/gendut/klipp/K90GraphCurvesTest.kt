package se.gendut.klipp

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.FxCurves

/** The EQ's and the compressor's graphs: what they draw, their buttons, and the drags the other tests don't make. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90GraphCurvesTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var view: View
    private val live = ArrayList<Pair<String, Double>>()
    private val commits = ArrayList<Map<String, Double>>()
    private val cancels = HashMap<String, Double>()
    private var fx by mutableStateOf("")
    private var params by mutableStateOf(emptyMap<String, Double>())

    private fun show(content: @Composable () -> Unit) {
        rule.setContent { view = LocalView.current; KlippTheme { Column(Modifier.fillMaxSize()) { content() } } }
        rule.waitForIdle()
    }

    private fun eq(vararg p: Pair<String, Double>) {
        fx = "parametric_eq"; params = mapOf(*p)
        show { EqGraph(fx, params, { k, v -> live += k to v }, { commits += it }) { k, v -> cancels[k] = v } }
    }

    private fun comp(vararg p: Pair<String, Double>) {
        fx = "dynamics_rack"; params = mapOf(*p)
        show { CompGraph(fx, params, { k, v -> live += k to v }, { commits += it }) { k, v -> cancels[k] = v } }
    }

    private fun touch(tag: String, what: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag(tag).performTouchInput(what); rule.waitForIdle() }
    private fun onEq(what: TouchInjectionScope.(EqGeom) -> Unit) = touch("eqCanvas") { what(EqGeom(width.toFloat(), height.toFloat())) }
    private fun onComp(what: TouchInjectionScope.(CompGeom) -> Unit) = touch("compCanvas") { what(CompGeom(width.toFloat(), height.toFloat())) }
    private fun TouchInjectionScope.drag(from: Offset, to: Offset) { down(from); for (i in 1..8) moveTo(from + (to - from) * (i / 8f)) }
    private fun click(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }

    /** The screen's picture, and where the canvas [tag] begins in it. */
    private inner class Picture(tag: String) {
        private val at = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val w = at.width
        val h = at.height
        private val b: Bitmap = K75PropsPaint.of(view)
        fun has(c: Color, x: Float, y: Float, r: Int = 3) = b.shows(c, at.left + x, at.top + y, r)
    }

    private val dark = Color(0xFF0C0E12)
    private val midColor = Color(0xFF4DD0E1)
    private val b4Color = Color(0xFF64B5F6)
    private fun dp(v: Float) = v * rule.density.density

    // ---- the EQ

    @Test fun theEqDrawsItsCurveAndEachHandleAsItIs() {
        eq("mid_gain" to 12.0, "b4_on" to 0.0, "hp_on" to 1.0, "lp_on" to 1.0)
        val p = Picture("eqCanvas")
        val g = EqGeom(p.w, p.h)
        assertTrue("the boosted band", p.has(midColor, g.x(1000.0), g.y(12.0)))
        assertTrue("chosen: a white ring", p.has(Color.White, g.x(1000.0) + dp(13.5f), g.y(12.0)))
        assertTrue("a band that is off is hollow", p.has(dark, g.x(2000.0), g.y(0.0)) && !p.has(b4Color, g.x(2000.0), g.y(0.0)))
        assertTrue("low cut", p.has(K.Teal, g.x(30.0) + dp(3.5f), g.y(0.0) + dp(3.5f)))
        assertTrue("high cut", p.has(K.Teal, g.x(18_000.0) - dp(3.5f), g.y(0.0) + dp(3.5f)))
        for (f in listOf(700.0, 1400.0)) {
            val db = FxCurves.response("parametric_eq", params, doubleArrayOf(f))[0]
            assertTrue("$db dB at $f Hz", db > 3 && p.has(K.Primary, g.x(f), g.y(db)))
        }
    }

    @Test fun theCutsAreSwitchedAndShapedByTheirButtons() {
        eq()
        assertFalse("off: not drawn", Picture("eqCanvas").let { val g = EqGeom(it.w, it.h); it.has(K.Teal, g.x(30.0) + dp(3.5f), g.y(0.0) + dp(3.5f)) })
        click("eq:hp")
        val p = Picture("eqCanvas")
        val g = EqGeom(p.w, p.h)
        assertTrue(p.has(K.Teal, g.x(30.0) + dp(3.5f), g.y(0.0) + dp(3.5f)))
        assertTrue("and chosen", p.has(Color.White, g.x(30.0) + dp(11f), g.y(0.0)))
        click("eqSlope:2")
        click("eq:hp")
        click("eq:lp")
        click("eqSlope:1")
        val want = listOf("hp_on" to 1.0, "hp_slope" to 2.0, "hp_on" to 0.0, "lp_on" to 1.0, "lp_slope" to 1.0)
        assertEquals(want.map { mapOf(it) }, commits)
        assertEquals("heard as it is saved", want, live)
    }

    @Test fun aBandIsChosenSwitchedAndWidenedBelowTheGraph() {
        eq()
        rule.onNodeWithTag("eqBand:b1").performScrollTo()
        click("eqBand:b1")
        rule.onNodeWithTag("eqReadout").assertTextContains("200 Hz", substring = true)
        click("eqOn:b1"); click("eqOn:b1")
        assertEquals(listOf(mapOf("b1_on" to 0.0), mapOf("b1_on" to 1.0)), commits)
        touch("prop:eqQ_b1") { drag(Offset(width * 0.2f, height / 2f), Offset(width * 0.5f, height / 2f)); up() }
        assertEquals("half way from 0.1 to 10", 5.05, commits.last().getValue("b1_q"), 0.05)
        assertEquals(3, commits.size)
    }

    @Test fun aCutsHandleMovesOnlyItsFrequency() {
        eq("hp_on" to 1.0)
        onEq { g -> drag(Offset(g.x(30.0), g.y(0.0)), Offset(g.x(100.0), g.y(10.0))); up() }
        assertEquals(setOf("hp_freq"), commits.single().keys)
        assertEquals(100.0, commits.single().getValue("hp_freq"), 1.0)
        // the high cut is off: there is nothing to take hold of
        onEq { g -> drag(Offset(g.x(18_000.0), g.y(0.0)), Offset(g.x(12_000.0), g.y(0.0))); up() }
        assertEquals(1, commits.size)
    }

    @Test fun draggingABandThatIsOffTurnsItOn() {
        eq("mid_on" to 0.0)
        onEq { g -> drag(Offset(g.x(1000.0), g.y(0.0)), Offset(g.x(1000.0), g.y(-9.0))); up() }
        val c = commits.single()
        assertEquals(1.0, c.getValue("mid_on"), 0.0)
        assertEquals(-9.0, c.getValue("mid_gain"), 0.2)
        assertTrue("heard on while dragged", "mid_on" to 1.0 in live)
    }

    @Test fun tapsOnTwoBandsAreNoDoubleTap() {
        eq("mid_gain" to 6.0, "b5_gain" to 6.0, "hp_on" to 1.0)
        fun tap(f: Double, db: Double) = onEq { g -> down(Offset(g.x(f), g.y(db))); up() }
        tap(1000.0, 6.0); tap(5000.0, 6.0); tap(1000.0, 6.0)
        tap(30.0, 0.0); tap(30.0, 0.0) // (a cut has no level to put back)
        assertEquals(emptyList<Any>(), commits)
        assertEquals(emptyList<Any>(), live)
    }

    @Test fun aChangeFromElsewhereDoesntTakeTheHandleFromTheFinger() {
        eq("mid_gain" to 0.0)
        onEq { g -> drag(Offset(g.x(1000.0), g.y(0.0)), Offset(g.x(1000.0), g.y(9.0))) }
        val held = live.last { it.first == "mid_gain" }.second
        params = mapOf("mid_gain" to 0.0, "b1_gain" to 3.0)
        rule.waitForIdle()
        rule.onNodeWithTag("eqReadout").assertTextContains(db(held), substring = true)
        onEq { up() }
        assertEquals(held, commits.single().getValue("mid_gain"), 0.0)
        // let go: the engine's values count again
        params = mapOf("mid_gain" to 4.0)
        rule.waitForIdle()
        rule.onNodeWithTag("eqReadout").assertTextContains(db(4.0), substring = true)
    }

    // ---- the compressor

    @Test fun theCompressorDrawsItsCurveAndGrowsTheHandleHeld() {
        comp()
        rule.onNodeWithTag("compReadout").assertTextEquals("Knä −20,0 dB · 2,0:1 · dämpning vid 0 dB: −10,0 dB")
        val p = Picture("compCanvas")
        val g = CompGeom(p.w, p.h)
        val knee = Offset(g.x(-20.0), g.y(-20.0))
        val ratio = Offset(g.x(0.0) - dp(10f), g.y(-10.0))
        assertTrue("1:1 under the knee", p.has(K.Primary, g.x(-40.0), g.y(-40.0)))
        assertTrue("2:1 above it", p.has(K.Primary, g.x(-10.0), g.y(-15.0)))
        assertTrue(p.has(K.Primary, knee.x, knee.y) && p.has(K.PrimarySoft, ratio.x, ratio.y))
        assertFalse(p.has(K.Primary, knee.x - dp(10f), knee.y, 1))
        onComp { down(knee) }
        assertTrue("the knee held", Picture("compCanvas").has(K.Primary, knee.x - dp(10f), knee.y, 1))
        onComp { up() }
        assertFalse("and let go", Picture("compCanvas").has(K.Primary, knee.x - dp(10f), knee.y, 1))
        assertFalse(p.has(K.PrimarySoft, ratio.x - dp(8f), ratio.y, 1))
        onComp { down(ratio) }
        assertTrue("the ratio held", Picture("compCanvas").has(K.PrimarySoft, ratio.x - dp(8f), ratio.y, 1))
        onComp { up() }
        onComp { drag(Offset(g.x(-50.0), g.y(-5.0)), Offset(g.x(-30.0), g.y(-5.0))); up() }
        assertEquals("taps, and a drag beside the handles, change nothing", emptyList<Any>(), commits)
        assertEquals(emptyList<Any>(), live)
    }

    @Test fun theRatioStopsAtItsEndsAndTurnsTheCompressorOn() {
        comp("comp_on" to 0.0)
        onComp { g -> val x = g.x(0.0) - 10 * density; drag(Offset(x, g.y(0.0)), Offset(x, g.y(-35.0))); up() }
        assertEquals("under the knee: a limiter", mapOf("comp_ratio" to 30.0, "comp_on" to 1.0), commits.last())
        onComp { g -> val x = g.x(0.0) - 10 * density; drag(Offset(x, g.y(-20.0 + 20.0 / 30)), Offset(x, g.y(4.0))); up() }
        assertEquals("over 0 dB: no compression", mapOf("comp_ratio" to 1.0), commits.last())
        rule.onNodeWithTag("compReadout").assertTextContains("1,0:1", substring = true)
        assertEquals(2, commits.size)
    }

    @Test fun theRatioIsReadFromTheKneeWhereItIsNow() {
        comp()
        onComp { g -> drag(Offset(g.x(-20.0), g.y(-20.0)), Offset(g.x(-40.0), g.y(-20.0))); up() }
        assertEquals(mapOf("comp_threshold" to -40.0), commits.last())
        // −40 dB, 2:1: −20 dB out at 0; down to −30 dB is 4:1
        onComp { g -> val x = g.x(0.0) - 10 * density; drag(Offset(x, g.y(-20.0)), Offset(x, g.y(-30.0))); up() }
        assertEquals(4.0, commits.last().getValue("comp_ratio"), 0.1)
        // straight up from the knee: only sideways counts, so there is nothing to save
        onComp { g -> drag(Offset(g.x(-40.0), g.y(-40.0)), Offset(g.x(-40.0), g.y(-10.0))); up() }
        assertEquals(2, commits.size)
    }

    @Test fun aCompressorDragStoppedMidwayIsCalledOff() {
        comp("comp_threshold" to -20.0, "comp_ratio" to 2.0, "comp_on" to 0.0)
        onComp { g -> drag(Offset(g.x(-20.0), g.y(-20.0)), Offset(g.x(-35.0), g.y(-20.0))) }
        assertEquals("comp_threshold" to -35.0, live.last { it.first == "comp_threshold" })
        fx = "dynamics_rack " // (the graph shows another effect: its gesture is restarted)
        rule.waitForIdle()
        assertEquals(emptyList<Any>(), commits)
        assertEquals(mapOf("comp_threshold" to -20.0, "comp_on" to 0.0), cancels)
    }

    @Test fun aCompressorChangedElsewhereMidDragStaysWithTheFinger() {
        comp("comp_makeup" to 0.0)
        onComp { g -> drag(Offset(g.x(-20.0), g.y(-20.0)), Offset(g.x(-35.0), g.y(-20.0))) }
        params = mapOf("comp_makeup" to 3.0)
        rule.waitForIdle()
        rule.onNodeWithTag("compReadout").assertTextContains("Knä −35,0 dB", substring = true)
        onComp { up() }
        assertEquals(mapOf("comp_threshold" to -35.0), commits.single())
    }

    @Test fun aCancelledDragGoesBackAlsoWhereNobodyListens() {
        show {
            EqGraph("parametric_eq", emptyMap(), { k, v -> live += k to v }, { commits += it })
            CompGraph("dynamics_rack", emptyMap(), { k, v -> live += k to v }, { commits += it })
        }
        onEq { g -> drag(Offset(g.x(1000.0), g.y(0.0)), Offset(g.x(1000.0), g.y(9.0))); cancel() }
        onComp { g -> drag(Offset(g.x(-20.0), g.y(-20.0)), Offset(g.x(-35.0), g.y(-20.0))); cancel() }
        assertTrue(live.any { it.first == "mid_gain" } && live.any { it.first == "comp_threshold" })
        assertEquals(emptyList<Any>(), commits)
        rule.onNodeWithTag("eqReadout").assertTextContains(db(0.0), substring = true)
        rule.onNodeWithTag("compReadout").assertTextContains("Knä −20,0 dB", substring = true)
    }
}
