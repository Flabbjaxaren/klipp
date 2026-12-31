package se.gendut.klipp

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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

/** What the clip sheet draws (tabs, ruler, the lines over the lanes), and its keyframe bar where something is missing. 3 px per dp. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90InspectorClipSheetTest {
    @get:Rule val rule = createComposeRule()

    private var fps = 25.0
    @Before fun rate() { fps = projectFps; projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private lateinit var shownIn: View
    private fun show(content: @Composable () -> Unit) {
        rule.setContent { shownIn = LocalView.current; KlippTheme { CompositionLocalProvider(LocalInlineDialogs provides true) { content() } } }
        rule.waitForIdle()
    }
    private fun painted(): Bitmap = rule.runOnIdle { K75PropsPaint.of(shownIn) }
    private fun box(tag: String): Rect = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }

    // ---------------------------------------------------------------- the graph

    private val log = ArrayList<String>()
    private val view = KfView()
    private var playhead by mutableFloatStateOf(3f)
    private var many = true
    private var reversed = false
    private var keys by mutableStateOf(listOf(
        UiKf(1f, 10, "Linear", listOf(0.0, 5.0)), UiKf(3f, 30, "Hold", listOf(50.0, 5.0)), UiKf(5f, 50, "Linear", listOf(100.0, 5.0)),
    ))

    private fun anim(key: String, ks: List<UiKf>) = AnimUi(
        key, ks, 0f, 6f, { playhead }, onToggle = {}, onKey = {}, onJump = { playhead = it }, onMove = { _, _ -> }, onInterp = {}, view = view,
        onEase = { k, e -> log += "ease ${k.mt} $e" }, onValue = { _, _ -> }, reversed = reversed,
        onEdits = { es ->
            log += es.joinToString { "${it.mt} ${it.v} ${it.t}" }
            keys = keys.map { k -> es.firstOrNull { it.mt == k.mt }?.let { e -> k.copy(t = e.t ?: k.t, v = e.v ?: k.v) } ?: k }.sortedBy { it.t }
        },
        onDeleteMany = if (many) ({ ks2 -> log += "delete ${ks2.size}" }) else null,
        onEaseMany = if (many) ({ ks2, e -> log += "eases ${ks2.size} $e" }) else null,
    )

    private var graphWidth by mutableIntStateOf(411)

    private fun graph(tool: String = "a") = show {
        Column(Modifier.size(graphWidth.dp, 891.dp)) {
            ClipGraph(listOf(GraphGroup("a", "Position", Ic.Crop, listOf(
                GraphEntry("Position", anim("position", keys), listOf("X", "Y")) { "50, 5" },
                GraphEntry("Skala", anim("scale", emptyList())) { "100 %" },
            ))), tool, Modifier.height(480.dp))
        }
    }

    /** Clip second [t] on the ruler and in the lanes (one time axis). */
    private fun x(t: Float) = box("graph:ruler").let { it.left + it.width * t / 6f }

    private fun narrowChecks() {
        val r = box("graph:ruler")
        assertEquals(24f, r.width, 1f)
        val b = painted()
        assertTrue("playhead", b.shows(K.OnSurface, x(3f), r.bottom - 9f, 1))
        assertFalse("no overflowing pill", b.shows(K.Primary, x(3f), r.bottom - 68f, 3))
        rule.onNodeWithTag("props:tc", useUnmergedTree = true).assertTextEquals(shortTc(3f))
    }

    @Test @Config(qualifiers = "sv-w150dp-h891dp-xxhdpi")
    fun narrowRulerKeepsThePlayhead() {
        graphWidth = 150
        graph()
        narrowChecks()
    }

    @Test fun rulerSurvivesCollapseAndComesBack() {
        graph()
        ui { graphWidth = 150 }
        narrowChecks()
        ui { graphWidth = 142 }
        assertEquals(0f, box("graph:ruler").width, 0.5f)
        ui { graphWidth = 411; playhead = 1f }
        val r = box("graph:ruler")
        val lane = box("graphTile:scale").center.y
        val b = painted()
        assertTrue("pill at new time", b.shows(K.Primary, x(1f), r.bottom - 68f, 3))
        assertTrue("line", b.shows(K.OnSurface, x(1f), lane))
        assertFalse("old line gone", b.shows(K.OnSurface, x(3f), lane))
    }

    @Test fun onePlayheadGoesFromTheRulerThroughTheLanes() {
        graph()
        val ruler = box("graph:ruler")
        val lane = box("graphTile:scale").center.y
        fun pill(b: Bitmap, t: Float) = b.shows(K.Primary, x(t), ruler.bottom - 68f, 3)
        painted().let {
            assertTrue("the pill with its time", pill(it, 3f)); assertFalse(pill(it, 1f))
            assertTrue("its line down to the last lane", it.shows(K.OnSurface, x(3f), lane)); assertFalse(it.shows(K.OnSurface, x(1f), lane))
        }
        ui { playhead = 1f }
        painted().let {
            assertTrue(pill(it, 1f)); assertFalse(pill(it, 3f))
            assertTrue(it.shows(K.OnSurface, x(1f), lane)); assertFalse(it.shows(K.OnSurface, x(3f), lane))
        }
        // a dragged keyframe caught on another one's time: a line there too
        assertFalse(painted().shows(K.Primary, x(2f), lane))
        ui { view.snapAt = 2f }
        assertTrue(painted().shows(K.Primary, x(2f), lane))
        // zoomed in on the other half: neither is in view, and none is drawn at the edge
        ui { view.set(0.5f, 1f) }
        painted().let { b ->
            assertTrue((ruler.left.toInt()..ruler.right.toInt() step 6).none { px -> b.shows(K.Primary, px.toFloat(), ruler.bottom - 68f, 3) })
            assertTrue((ruler.left.toInt() + 12..ruler.right.toInt() - 12 step 6).none { px -> b.shows(K.OnSurface, px.toFloat(), lane, 3) })
        }
    }

    @Test fun theCurveOverTheSheetHasThePlayheadToItsFoot() {
        graph()
        tap("graph:fill")
        val r = box("graph:big")
        // (60 dp of values beside it, 16 dp at the sides, 10 dp after it)
        val left = r.left + 76 * 3; val w = r.right - 26 * 3 - left
        fun line(t: Float) = painted().shows(K.OnSurface, left + w * t / 6f, r.bottom - 6f)
        assertTrue(line(3f)); assertFalse(line(2f))
        ui { playhead = 2f }
        assertTrue(line(2f)); assertFalse(line(3f))
    }

    @Test fun aReversedClipsEaseIsShownAndStoredTurnedRound() {
        reversed = true
        keys = keys.map { it.copy(interp = "EaseIn") }
        graph()
        tap("graph:ease")
        rule.onNodeWithTag("graphEase:${KfEase.OUT}").assertIsSelected()
        tap("graphEase:${KfEase.IN}")
        assertEquals(listOf("ease 30 ${KfEase.OUT}"), log)
    }

    @Test fun whatCantBeDoneToSeveralIsOff() {
        many = false
        graph()
        ui { view.select("position", listOf(1f, 3f)) }
        rule.onNodeWithTag("graph:deleteChosen").assertIsNotEnabled()
        rule.onNodeWithTag("graph:ease").assertIsNotEnabled()
        assertTrue(log.isEmpty())
    }

    @Test fun anEmptyFieldKeepsEachOnesOwnValue() {
        graph()
        ui { view.select("position", listOf(1f, 3f)) }
        tap("graph:type")
        // X differs between them, Y is the same in both
        rule.onNodeWithText(Str.t(R.string.clipsheet_type_keep), useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("kfType:1").performTextReplacement("7")
        rule.waitForIdle()
        tap("kfType:ok")
        assertEquals(listOf("10 [0.0, 7.0] null, 30 [50.0, 7.0] null"), log)
        tap("graph:type")
        rule.onNodeWithTag("kfType:1").performTextReplacement("")
        rule.waitForIdle()
        tap("kfType:ok")
        assertEquals("both empty: nothing", 1, log.size)
        rule.onNodeWithTag("kfType").assertDoesNotExist()
    }

    @Test fun aTypedTimeTakesTheChoiceAlongAndABadOneIsRefused() {
        graph()
        ui { view.select("position", listOf(3f)) }
        tap("graph:type")
        rule.onNodeWithTag("kfType:time").performTextReplacement("snart")
        rule.waitForIdle()
        rule.onNodeWithTag("kfType:ok").assertIsNotEnabled()
        rule.onNodeWithTag("kfType:time").performTextReplacement("00:00:04:00")
        rule.waitForIdle()
        tap("kfType:ok")
        assertEquals(listOf("30 null 4.0"), log)
        assertEquals("position" to listOf(4f), view.selKey to view.selTimes)
        assertEquals(4f, playhead, 0f)
    }

    @Test fun aGraphOfNothingAndAToolWithoutCurves() {
        var groups by mutableStateOf(emptyList<GraphGroup>())
        show { Column { ClipGraph(groups, "gone", Modifier.height(480.dp)) } }
        rule.onNodeWithTag("graph:keyBar").assertDoesNotExist()
        ui { groups = listOf(GraphGroup("a", "Skala", Ic.Crop, listOf(GraphEntry("Skala", anim("scale", keys)) { "100 %" }))) }
        rule.onNodeWithTag("kf:scale").assertExists()
        assertEquals("the first tool's", setOf("scale"), view.graphs)
    }

    @Test fun aNameAndItsValuesHaveTheirCurvesColors() {
        fun entry(parts: List<String>, v: String) = GraphEntry("Beskär", anim("crop", emptyList()), parts) { v }
        fun AnnotatedString.colorOf(s: String) = spanStyles.last { text.substring(it.start, it.end) == s }.item.color
        val two = entry(listOf("V", "H"), "10 %, 20 %")
        assertEquals("Beskär V | H", two.full); assertEquals("Beskär", entry(emptyList(), "").full)
        val name = two.colored(Color.Red)
        assertEquals("Beskär V | H", name.text)
        assertEquals(listOf(Color.Red, graphColor(0), graphColor(1)), listOf("Beskär", "V", "H").map { name.colorOf(it) })
        val value = two.coloredValue(Color.Red)
        assertEquals("10 %, 20 %", value.text)
        assertEquals(listOf(graphColor(0), graphColor(1), Color.Red), listOf("10 %", "20 %", ", ").map { value.colorOf(it) })
        assertEquals("a value that doesn't match its parts", Color.Red, entry(listOf("V", "H"), "–").coloredValue(Color.Red).colorOf("–"))
        assertEquals("one value", Color.Red, entry(emptyList(), "5 %").coloredValue(Color.Red).colorOf("5 %"))
    }

    // ---------------------------------------------------------------- the parts around it

    @Test fun theChosenTabHasTheBar() {
        var tab by mutableIntStateOf(0)
        show { ClipToolRow(listOf(ToolTab("Ett", Ic.Crop, "t:1"), ToolTab("Två", Ic.Window, "t:2", marked = true)), tab, { tab = it }) }
        fun bar(tag: String) = box(tag).let { painted().shows(K.Primary, it.center.x, it.bottom - 5f, 2) }
        assertTrue(bar("t:1")); assertFalse(bar("t:2"))
        tap("t:2")
        assertTrue(bar("t:2")); assertFalse(bar("t:1"))
        rule.onNodeWithTag("t:2:used", useUnmergedTree = true).assertExists()
    }

    @Test fun thePlayheadsTimeStaysInsideTheStrip() {
        val st = EditorState().apply { playhead = 4f }
        show { Box(Modifier.size(300.dp, 38.dp)) { PlayheadTime(st, 2f, 4f, Modifier.matchParentSize()) } }
        fun at() = box("props:tc")
        rule.onNodeWithTag("props:tc", useUnmergedTree = true).assertTextEquals(shortTc(2f))
        assertEquals("on the playhead", 450f, at().center.x, 2f)
        ui { st.playhead = 0f }
        assertTrue("${at()}", at().left in 15f..27f)
        rule.onNodeWithTag("props:tc", useUnmergedTree = true).assertTextEquals(shortTc(0f))
        ui { st.playhead = 90f }
        assertTrue("${at()}", at().right in 873f..885f)
        rule.onNodeWithTag("props:tc", useUnmergedTree = true).assertTextEquals(shortTc(4f))
    }

    @Test fun twoSlidersSitSideBySideWhereThereIsRoom() {
        var stack by mutableStateOf(false)
        var sheet by mutableStateOf(false)
        show {
            CompositionLocalProvider(LocalClipSheet provides sheet) { Column {
                SliderPair(stack, { Box(Modifier.fillMaxWidth().height(40.dp).testTag("a")) }, { Box(Modifier.fillMaxWidth().height(40.dp).testTag("b")) })
            } }
        }
        assertTrue(box("a").right <= box("b").left); assertEquals(box("a").top, box("b").top, 0f)
        ui { stack = true }
        assertTrue(box("b").top >= box("a").bottom)
        ui { stack = false; sheet = true }
        assertTrue("a row of its own in the clip sheet", box("b").top >= box("a").bottom)
    }
}
