package se.gendut.klipp

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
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
 * A property's keyframes and their owner, as in [K75PropsKeyframeUiTest]: the clip lies at 2–12 s, a control is 900 px
 * wide (90 px a second), and a graph 450 px high shows 94–146. Here the owner may also refuse, and what it offers varies.
 */
abstract class K90KeyRig {
    @get:Rule val rule = createComposeRule()

    private var fps = 25.0
    @Before fun rate() { fps = projectFps; projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    protected fun key(t: Float, vararg v: Double, interp: String = "Linear") = UiKf(t, Math.round(t * 100.0), interp, v.toList())
    protected var keys by mutableStateOf(listOf(key(4f, 100.0), key(7f, 140.0), key(10f, 120.0)))
    protected var playhead by mutableFloatStateOf(2f)
    /** The control is on the screen, and it is in the clip sheet. */
    protected var there by mutableStateOf(true)
    protected var sheet by mutableStateOf(false)
    protected var reversed by mutableStateOf(false)
    protected var box by mutableStateOf(false)
    /** The owner does as it is asked. */
    protected var accepts = true
    protected var menuEases: List<String>? = KfEaseAll
    protected var deletes = true
    protected var valued = true
    protected var many = true
    protected var zoomBar = true
    protected var limits: ClosedFloatingPointRange<Double>? = null
    protected var keep: ((UiKf, List<Double>) -> List<Double>)? = null
    protected val view = KfView()
    protected val log = ArrayList<String>()
    private lateinit var shownIn: View

    private fun c(t: Float) = Math.round(t * 100)
    private fun change(to: List<UiKf>) { if (accepts) keys = to }

    protected fun anim() = AnimUi(
        "scale", keys, 2f, 12f, { playhead }, { log += "toggle" }, { log += "key" }, { log += "jump ${c(it)}"; playhead = it },
        { k, t -> log += "move ${k.mt} ${c(t)}"; change(keys.map { if (it.mt == k.mt) it.copy(t = t) else it }) },
        { log += "interp ${it.mt}" }, view = view, zoomBar = zoomBar,
        onEase = menuEases?.let { { k: UiKf, e: String -> log += "ease ${k.mt} $e" } }, eases = menuEases.orEmpty(),
        onInfluence = if (box) null else ({ k, i, o, e -> log += "influence ${k.mt} ${i?.let { Math.round(it * 100) }} ${o?.let { Math.round(it * 100) }} $e" }),
        onValue = if (valued) ({ k, v -> log += "value ${k.mt} ${v.map { Math.round(it) }}"; change(keys.map { if (it.mt == k.mt) it.copy(v = v) else it }) }) else null,
        onLive = { if (it == null) log += "live over" }, onLiveDrop = { log += "live dropped" },
        format = { "${Math.round(it)} %" }, onDelete = if (deletes) ({ k: UiKf -> log += "delete ${k.mt}" }) else null,
        reversed = reversed, limits = limits, boxEase = box, keep = keep,
        onEdits = if (many) ({ es ->
            log += "edits " + es.joinToString { e -> "${e.mt}" + (e.t?.let { " t${c(it)}" } ?: "") + (e.v?.let { v -> " v${v.map { Math.round(it) }}" } ?: "") }
            change(keys.map { k -> es.firstOrNull { it.mt == k.mt }?.let { e -> k.copy(t = e.t ?: k.t, v = e.v ?: k.v) } ?: k })
        }) else null,
    )

    protected fun show(width: Int, content: @Composable () -> Unit) {
        rule.setContent {
            shownIn = LocalView.current
            KlippTheme { CompositionLocalProvider(LocalClipSheet provides sheet) { Box(Modifier.width(width.dp)) { if (there) content() } } }
        }
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(2000)
    }

    protected fun <T> painted(look: Bitmap.() -> T): T = rule.runOnIdle { K75PropsPaint.of(shownIn).look() }

    /** A finger through [points]; [end] = up, cancel or stay (still down). */
    protected fun go(tag: String, first: Offset, second: Offset? = null, third: Offset? = null, end: String = "up") {
        val points = listOfNotNull(first, second, third)
        rule.onNodeWithTag(tag).performTouchInput {
            down(points[0])
            for ((a, b) in points.toList().zipWithNext()) for (i in 1..4) moveTo(a + (b - a) * (i / 4f))
            when (end) { "up" -> up(); "cancel" -> cancel() }
        }
        rule.waitForIdle()
    }
    protected fun on(tag: String) { rule.onNodeWithTag(tag).performTouchInput { up() }; rule.waitForIdle() }
    protected fun tap(tag: String, x: Float, y: Float) { rule.onNodeWithTag(tag).performTouchInput { click(Offset(x, y)) }; rule.waitForIdle() }
    protected fun hold(tag: String, x: Float, y: Float) { rule.onNodeWithTag(tag).performTouchInput { longClick(Offset(x, y)) }; rule.waitForIdle() }
    protected fun press(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    protected fun gone(tag: String) = rule.onNodeWithTag(tag).assertDoesNotExist()
}

/** The lane as it is painted, what it does without a menu or with little in it, and the row and zoom bar around it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90KeyLaneTest : K90KeyRig() {
    private val lane = "lane:scale"
    private fun at(x: Float) = Offset(x, 48f)
    private fun showLane(bare: Boolean = false, keysShown: Boolean = true) = show(300) { LaneTrack(anim(), Modifier.fillMaxWidth(), bare, keysShown) }

    @Test fun eachInterpolationHasItsShapeAndTheOneAtThePlayheadIsFilled() {
        keys = listOf(key(4f, 1.0, interp = "Hold"), key(7f, 1.0), key(10f, 1.0, interp = "Bezier"))
        playhead = 7f
        showLane()
        fun corner(x: Float) = painted { shows(K.Primary, x + 15, 63f, 1) }
        assertTrue("a hold is square", corner(180f)); assertFalse("linear a diamond", corner(450f)); assertFalse("smooth is round", corner(720f))
        fun filled(x: Float) = painted { shows(K.Primary, x + 6, 48f, 1) }
        assertEquals(listOf(false, true, false), listOf(180f, 450f, 720f).map(::filled))
        rule.runOnIdle { playhead = 10f }
        assertEquals(listOf(false, false, true), listOf(180f, 450f, 720f).map(::filled))
    }

    @Test fun aDraggedKeyframeIsDrawnUnderTheFingerAndBackIfTheLaneGoes() {
        view.snapTimes = { if (it == "scale") listOf(8.12f) else emptyList() }
        showLane()
        go(lane, at(720f), at(640f), end = "stay")
        assertTrue(painted { shows(K.Primary, 640f, 48f, 1) }); assertFalse(painted { shows(K.Primary, 720f, 48f, 1) })
        rule.onNodeWithTag(lane).performTouchInput { moveTo(at(552f)) }
        assertEquals("caught", 8.12f, rule.runOnIdle { view.snapAt })
        rule.runOnIdle { there = false }
        rule.waitForIdle()
        assertNull("the line goes with the lane", view.snapAt)
        rule.runOnIdle { there = true }
        assertTrue("where it was", painted { shows(K.Primary, 720f + 18, 48f, 3) })
        assertEquals("nothing saved", emptyList<String>(), log)
    }

    @Test fun aSecondFingerCallsTheMoveOffAndLettingGoOfACatchMovesOn() {
        view.snapTimes = { if (it == "scale") listOf(8.12f) else emptyList() }
        showLane()
        rule.onNodeWithTag(lane).performTouchInput {
            down(0, at(450f)); moveTo(0, at(500f)); moveTo(0, at(540f)); down(1, at(800f)); up(1); up(0)
        }
        rule.waitForIdle()
        assertEquals(emptyList<String>(), log)
        go(lane, at(450f), at(551f), at(640f))
        assertEquals(listOf("move 700 912", "jump 912"), log)
    }

    @Test fun underAnOpenCurveTheLaneOnlyKeepsTheTime() {
        showLane(keysShown = false)
        assertFalse("its keyframes are in the curve", painted { shows(K.Primary, 450f, 48f - 18, 3) })
        hold(lane, 455f, 48f)
        gone("kfmenu:scale")
        assertEquals("near a keyframe: there", listOf("jump 700"), log)
        go(lane, at(450f), at(540f))
        assertEquals("a drag scrubs", "jump 800", log.last())
        assertTrue(log.none { it.startsWith("move") })
    }

    @Test fun inTheGraphAKeyframeAtTheEdgeIsDrawnWholeUnlessTheViewEndsThere() {
        keys = listOf(key(7f, 1.0, interp = "Hold"), key(12f, 1.0, interp = "Hold"))
        playhead = 4f
        show(320) { LaneTrack(anim(), Modifier.width(300.dp), bare = true) }
        fun beyond() = painted { shows(K.Primary, 915f, 63f, 1) }
        assertTrue(beyond())
        assertFalse("no playhead of its own", painted { shows(K.Primary, 180f, 20f, 2) })
        rule.runOnIdle { view.set(0f, 0.5f) }
        assertFalse("zoomed in, what is past the view stays hidden", beyond())
    }

    @Test fun aLaneWithoutEasesStepsItsInterpolationFromTheMenu() {
        menuEases = null
        view.toggleGraph("scale")
        showLane()
        hold(lane, 450f, 48f)
        gone("kfease:${KfEase.EASY}")
        press("kfnextinterp")
        gone("kfmenu:scale")
        hold(lane, 450f, 48f)
        rule.onNodeWithText("Dölj graf").assertExists()
        press("kfmenugraph")
        assertEquals(listOf("interp 700"), log)
        assertTrue("the open graph closed", view.graphs.isEmpty())
    }

    @Test fun theMenuOffersOnlyWhatItsOwnerTakes() {
        menuEases = listOf(KfEase.LINEAR, KfEase.HOLD); deletes = false; valued = false
        showLane()
        hold(lane, 180f, 48f)
        for (no in listOf("kfease:${KfEase.EASY}", "kfease:${KfEase.IN}", "kfdelete", "kfmenugraph", "kfnextinterp")) gone(no)
        press("kfease:${KfEase.LINEAR}")
        assertEquals(listOf("ease 400 linear"), log)
    }

    @Test fun theMenusPicturesAreTheCurvesThatPlay() {
        show(300) {
            Row(Modifier.padding(10.dp), Arrangement.spacedBy(20.dp)) {
                for (e in KfEaseAll) EaseIcon(e, selected = true)
                EaseIcon(KfEase.HOLD, selected = false, reversed = true)
            }
        }
        fun has(i: Int, u: Float, v: Float) = painted { shows(if (i < 5) K.PrimarySoft else K.OnSurfaceVar, 30 + 126 * i + 66 * u, 30 + 66 * (1 - v), 2) }
        assertTrue("linear", has(0, 0.5f, 0.5f))
        assertTrue("easy starts slowly", has(1, 0.25f, 0.156f)); assertFalse(has(1, 0.25f, 0.36f))
        assertTrue("ease in lands softly", has(2, 0.5f, 0.625f)); assertFalse(has(2, 0.5f, 0.375f))
        assertTrue("ease out leaves softly", has(3, 0.5f, 0.375f)); assertFalse(has(3, 0.5f, 0.625f))
        assertTrue("held to the end", has(4, 0.5f, 0f)); assertFalse(has(4, 0.5f, 1f))
        assertTrue("backwards the step comes first", has(5, 0.5f, 1f)); assertFalse(has(5, 0.5f, 0f))
    }

    @Test fun steppingBringsTheKeyframeIntoTheZoomedView() {
        view.set(0f, 0.1f)
        show(300) { KeyframeNav(anim()) }
        rule.onNodeWithContentDescription("Lägg till nyckelruta").assertExists()
        press("kfprev:scale")
        assertEquals("nothing before", emptyList<String>(), log)
        press("kfnext:scale")
        assertEquals(0.15f, view.a, 0.001f); assertEquals(0.25f, view.b, 0.001f)
        rule.onNodeWithContentDescription("Ta bort nyckelruta").assertExists()
        rule.runOnIdle { playhead = 11f; view.set(0.9f, 1f) }
        press("kfprev:scale")
        assertEquals("the other way too", 0.75f, view.a, 0.001f)
        assertEquals(listOf("jump 400", "jump 1000"), log)
    }

    @Test fun inTheClipSheetTheButtonGoesToTheGraphPage() {
        sheet = true; zoomBar = false
        view.graphs = setOf("rotation")
        view.openGraph = { log += "graph $it" }
        show(400) { KeyframeLane(anim()) }
        gone("kfzoom:scale")
        press("kfgraph:scale")
        assertEquals(listOf("graph scale"), log); assertEquals(setOf("scale"), view.graphs)
        gone("kfgraphview:scale")
    }

    @Test fun aLaneWithoutValuesHasNoGraphButton() {
        valued = false
        view.graphs = setOf("scale")
        show(400) { KeyframeLane(anim()) }
        gone("kfgraph:scale"); gone("kfgraphview:scale")
        rule.onNodeWithTag("kfzoom:scale").assertExists()
    }

    @Test fun theZoomBarShowsThePlayheadInTheSheetsColorsAndOutsideIt() {
        var quiet by mutableStateOf(true)
        playhead = 5f
        show(300) { KfZoomBar(anim(), lead = 0.dp, side = 0.dp, quiet = quiet) }
        assertTrue(painted { shows(K.OnSurface, 270f, 33f, 2) })
        rule.runOnIdle { playhead = 6f }
        assertFalse(painted { shows(K.OnSurface, 270f, 33f, 2) }); assertTrue(painted { shows(K.OnSurface, 360f, 33f, 2) })
        rule.runOnIdle { quiet = false }
        // (the graph's zoom strip has its room beside it: 822 px)
        assertTrue(painted { shows(K.Primary, 329f, 39f, 2) })
        rule.runOnIdle { playhead = 5f }
        assertFalse(painted { shows(K.Primary, 329f, 39f, 2) })
    }

    @Test fun aNarrowThumbIsTakenByItsNearerEnd() {
        view.set(0.5f, 0.52f)
        show(300) { KfZoomBar(anim(), lead = 0.dp, side = 0.dp, quiet = true) }
        go("kfzoom:scale", Offset(466f, 20f), Offset(556f, 20f))
        assertEquals(0.5f, view.a, 0.001f); assertEquals(0.62f, view.b, 0.005f)
        go("kfzoom:scale", Offset(452f, 20f), Offset(362f, 20f))
        assertEquals(0.4f, view.a, 0.005f); assertEquals(0.62f, view.b, 0.005f)
    }
}
