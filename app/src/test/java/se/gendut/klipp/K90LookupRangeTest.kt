package se.gendut.klipp

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The qualifier's bars under the finger: taps, edges, the whole range, and every way a gesture ends without a change.
 * One pixel is one dp here: the range bar is 400 wide, the hue bar 360 (a pixel a degree).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi")
class K90LookupRangeTest {
    @get:Rule val rule = createComposeRule()

    private var a by mutableStateOf(0f)
    private var b by mutableStateOf(0f)
    /** Raised for a new bar: nothing of the last gesture (its time for a double tap) stays. */
    private var turn by mutableStateOf(0)
    private var stolen = false
    private val live = ArrayList<Pair<Float, Float>>()
    private val saved = ArrayList<Pair<Float, Float>>()
    private var calledOff = 0

    private fun show(wide: Int, bar: @Composable () -> Unit) {
        rule.setContent {
            KlippTheme {
                // (a parent that takes the finger's moves when told to, as a page that began to scroll)
                Box(Modifier.width(wide.dp).pointerInput(Unit) {
                    awaitPointerEventScope { while (true) { val e = awaitPointerEvent(PointerEventPass.Initial); if (stolen) e.changes.forEach { if (it.positionChanged()) it.consume() } } }
                }) { key(turn) { CompositionLocalProvider(LocalDragCancel provides { calledOff++ }) { bar() } } }
            }
        }
    }
    private fun range() = show(400) { RangeBar("Luma", "", a, b, "k90", SolidColor(Color.Red), onLive = { x, y -> live += x to y }, onCommit = { x, y -> saved += x to y }) }
    private fun hue() = show(360) { HueRangeBar("Nyans", "", a, b, "k90", onLive = { x, y -> live += x to y }, onCommit = { x, y -> saved += x to y }) }

    private fun fresh(x: Float, y: Float) {
        rule.runOnIdle { a = x; b = y; turn++; live.clear(); saved.clear(); calledOff = 0; stolen = false }
        rule.waitForIdle()
    }
    private fun touch(act: TouchInjectionScope.() -> Unit) { rule.onNodeWithTag("range:k90").performTouchInput(act); rule.waitForIdle() }
    private fun at(x: Float, y: Float = 22f) = Offset(x, y)
    private fun TouchInjectionScope.drag(vararg xs: Float, lift: Boolean = true) { down(at(xs[0])); for (x in xs.drop(1)) moveTo(at(x)); if (lift) up() }

    private fun same(what: String, x: Float, y: Float, got: Pair<Float, Float>, d: Float) {
        assertEquals(what, x, got.first, d); assertEquals(what, y, got.second, d)
    }
    private fun savedOnce(what: String, x: Float, y: Float, d: Float = 0.003f) {
        assertEquals("$what: one undo step ($saved)", 1, saved.size)
        same(what, x, y, saved[0], d)
        assertEquals(what, 0, calledOff)
    }
    private fun nothing(what: String, dragged: Boolean) {
        assertTrue("$what saved $saved", saved.isEmpty())
        assertEquals("$what: live", dragged, live.isNotEmpty())
        assertEquals("$what: the saved picture comes back", if (dragged) 1 else 0, calledOff)
    }

    /** The gestures that change nothing, on either bar: [grab] a place that can be dragged, [to] where. */
    private fun endWithoutAChange(x: Float, y: Float, grab: Float, to: Float, inside: Float) {
        fresh(x, y); touch { click(at(inside)) }; nothing("a tap inside", false)
        fresh(x, y); touch { down(at(grab)); moveTo(at(grab + 2, 60f)); moveTo(at(to, 120f)); up() }; nothing("a scroll of the page", false)
        fresh(x, y); touch { down(at(grab)); cancel() }; nothing("a touch the system took", false)
        fresh(x, y); stolen = true; touch { drag(grab, (grab + to) / 2, to) }; nothing("a drag another control took", false)
        fresh(x, y); touch { drag(grab, (grab + to) / 2, to, lift = false); cancel() }; nothing("a drag the system took", true)
        fresh(x, y); touch { drag(grab, (grab + to) / 2, to, grab) }; nothing("a drag back to where it began", true)
    }

    // ------------------------------------------------------------------ the range

    @Test fun aRangesGesturesThatChangeNothing() {
        range()
        endWithoutAChange(0.3f, 0.7f, grab = 120f, to = 200f, inside = 200f)
        // the bar itself is back too: the next tap starts from the saved range
        fresh(0.3f, 0.7f)
        touch { drag(120f, 160f, 200f, lift = false); cancel() }
        touch { click(at(360f)) }
        same("after the drag called off", 0.3f, 0.9f, saved.single(), 0.003f)
    }

    @Test fun aRangesEdgesAndItsWhole() {
        range()
        fresh(0.3f, 0.7f); touch { click(at(40f)) }; savedOnce("a tap below", 0.1f, 0.7f)
        fresh(0.3f, 0.7f); touch { click(at(110f)) }; savedOnce("a tap just below", 0.275f, 0.7f)
        fresh(0.3f, 0.7f); touch { drag(120f, 200f, 390f) }; savedOnce("the low edge stops at the high one", 0.68f, 0.7f)
        fresh(0.3f, 0.7f); touch { drag(280f, 200f, 5f) }; savedOnce("the high edge stops at the low one", 0.3f, 0.32f)
        fresh(0.3f, 0.7f); touch { drag(200f, 100f, 0f) }; savedOnce("the whole range stops at the end", 0f, 0.4f)
        same("the picture followed", 0f, 0.4f, live.last(), 0.003f)
        fresh(0.3f, 0.7f); touch { doubleClick(at(200f)) }; savedOnce("two taps: all of it", 0f, 1f, 0f)
        assertTrue(live.isEmpty())
    }

    /** The saved value changes under the finger (an undo, another view): the drag goes on from where the finger is. */
    @Test fun aValueSavedMeanwhileDoesNotMoveTheHeldEdge() {
        range(); fresh(0.3f, 0.7f)
        touch { drag(120f, 140f, 160f, lift = false) }
        rule.runOnIdle { a = 0.1f }; rule.waitForIdle()
        touch { up() }
        savedOnce("the held edge", 0.4f, 0.7f)
        // at rest it follows what is saved
        rule.runOnIdle { a = 0.5f; b = 0.9f; saved.clear() }; rule.waitForIdle()
        touch { click(at(40f)) }
        same("from the new range", 0.1f, 0.9f, saved.single(), 0.003f)
    }

    // ------------------------------------------------------------------ the hue

    @Test fun theHuesGesturesThatChangeNothing() {
        hue()
        endWithoutAChange(120f, 60f, grab = 120f, to = 200f, inside = 120f)
        endWithoutAChange(120f, 60f, grab = 150f, to = 170f, inside = 100f)
    }

    @Test fun theHuesWindowIsMovedWidenedAndWraps() {
        hue()
        fresh(120f, 60f); touch { click(at(300f)) }; savedOnce("a tap outside", 300f, 60f, 1f)
        fresh(120f, 60f); touch { doubleClick(at(120f)) }; savedOnce("two taps: all hues", 120f, 360f, 0f)
        fresh(120f, 60f); touch { drag(90f, 80f, 70f) }; savedOnce("the left edge out, both sides", 120f, 100f, 0.5f)
        fresh(120f, 60f); touch { drag(150f, 120f, 60f) }; savedOnce("never narrower than two degrees", 120f, 2f, 0f)
        fresh(340f, 60f); touch { drag(340f, 355f, 380f) }; savedOnce("over the right end", 20f, 60f, 1f)
        fresh(20f, 60f); touch { drag(20f, 5f, -20f) }; savedOnce("over the left end", 340f, 60f, 1f)
        // the window lies over the end: its other edge is held at the bar's other side
        fresh(350f, 60f); touch { drag(20f, 30f, 40f) }; savedOnce("the edge past the end", 350f, 100f, 0.5f)
        fresh(120f, 360f); touch { drag(100f, 120f, 140f) }; savedOnce("all hues: only the middle", 160f, 360f, 0.5f)
    }

    @Test fun aHueSavedMeanwhileDoesNotMoveTheHeldWindow() {
        hue(); fresh(120f, 60f)
        touch { drag(120f, 140f, 160f, lift = false) }
        rule.runOnIdle { a = 200f }; rule.waitForIdle()
        touch { up() }
        savedOnce("the held window", 160f, 60f, 0.5f)
    }

    // ------------------------------------------------------------------ what they show

    private fun paint(): Bitmap = rule.onNodeWithTag("range:k90").captureToImage().asAndroidBitmap()
    /** Lit or dimmed at [x]: the strongest channel of the bar's own colors is over 200 when lit, under 130 when dimmed. */
    private fun Bitmap.lit(x: Int): Boolean {
        val c = getPixel(x, 22)
        val v = maxOf(c shr 16 and 255, c shr 8 and 255, c and 255)
        assertTrue("neither lit nor dimmed at $x: $v", v > 200 || v < 130)
        return v > 200
    }

    @Test fun theRangeIsLitAndTheRestDimmed() {
        range()
        fresh(0.25f, 0.75f); assertEquals(listOf(false, true, true, false), listOf(40, 120, 280, 360).let { xs -> val image = paint(); xs.map { image.lit(it) } })
        fresh(0f, 1f); assertEquals(listOf(true, true, true), listOf(20, 200, 380).let { xs -> val image = paint(); xs.map { image.lit(it) } })
    }

    @Test fun theHuesWindowIsLitAcrossTheEnds() {
        hue()
        val x = listOf(15, 100, 180, 260, 345)
        fresh(180f, 100f); assertEquals(listOf(false, false, true, false, false), x.let { xs -> val image = paint(); xs.map { image.lit(it) } })
        fresh(340f, 100f); assertEquals("past the right end", listOf(true, false, false, false, true), x.let { xs -> val image = paint(); xs.map { image.lit(it) } })
        fresh(20f, 100f); assertEquals("past the left end", listOf(true, false, false, false, true), x.let { xs -> val image = paint(); xs.map { image.lit(it) } })
        fresh(20f, 360f); assertEquals("all hues", List(5) { true }, x.let { xs -> val image = paint(); xs.map { image.lit(it) } })
    }
}
