package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.KfEase

/** The clip sheet: its head and tools, the graph's choices and keyframe bar, typed values, and the sums behind them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K75DockClipSheetTest {
    @get:Rule val rule = createComposeRule()

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    private fun ui(f: () -> Unit) { rule.runOnUiThread(f); rule.waitForIdle() }

    // ------------------------------------------------------------------ the graph

    private val log = ArrayList<String>()
    private val view = KfView()
    private var playhead by mutableFloatStateOf(3f)
    private var tool by mutableStateOf("a")
    private var position by mutableStateOf(listOf(
        UiKf(1f, 10, "Linear", listOf(0.0, 5.0)), UiKf(3f, 30, "Hold", listOf(50.0, 5.0)), UiKf(5f, 50, "Linear", listOf(100.0, 5.0)),
    ))

    private fun anim(key: String, keys: List<UiKf>, curve: Boolean = true) = AnimUi(
        key, keys, 0f, 6f, { playhead }, onToggle = {}, onKey = { log += "key $key" }, onJump = { playhead = it; log += "jump" },
        onMove = { _, _ -> }, onInterp = {}, view = view,
        onEase = { k, e -> log += "ease ${k.mt} $e" }, onValue = if (curve) ({ _, _ -> }) else null, limits = 0.0..200.0,
        onEdits = { es -> log += es.joinToString { "${it.mt} ${it.v} ${it.t}" } },
        onDeleteMany = { ks -> log += "delete ${ks.map { it.mt }}" }, onEaseMany = { ks, e -> log += "eases ${ks.map { it.mt }} $e" }, unit = " %",
    )

    private fun graph() {
        rule.setContent {
            KlippTheme {
                CompositionLocalProvider(LocalInlineDialogs provides true) {
                    Column(Modifier.fillMaxSize()) {
                        ClipGraph(
                            listOf(
                                GraphGroup("a", "Position", Ic.Crop, listOf(
                                    GraphEntry(label = "Position", anim = anim("position", position), parts = listOf("X", "Y"), value = { "50, 5" }),
                                    GraphEntry(label = "Skala", anim = anim("scale", emptyList()), parts = emptyList(), value = { "100 %" }),
                                )),
                                GraphGroup("b", "Mask", Ic.Window, listOf(
                                    GraphEntry(label = "Mask", anim = anim("mask", emptyList(), curve = false), parts = emptyList(), value = { "–" }),
                                )),
                            ), tool, Modifier.height(480.dp),
                        )
                    }
                }
            }
        }
        rule.waitForIdle()
    }

    @Test fun oneCurveIsOpenAtATime() {
        graph()
        assertEquals("the tool's animated property", setOf("position"), view.graphs)
        assertTrue(has("graph:fill")); assertFalse(has("graph:noKeys"))
        tap("kfgraph:position")
        assertTrue("its name again closes it", view.graphs.isEmpty())
        assertTrue("Fit moves to the ruler", has("graph:fit")); assertFalse(has("graph:fill"))
        tap("kfgraph:position")
        assertEquals(setOf("position"), view.graphs)
        tap("kfgraph:scale")
        assertEquals(setOf("scale"), view.graphs)
        assertTrue(has("graph:noKeys")); assertTrue(has("kf:scale"))
        rule.onNodeWithTag("kfprev:scale").assertIsNotEnabled()
        rule.onNodeWithTag("graph:ease").assertIsNotEnabled()
        // a property without a curve opens none; another tool takes its own first property
        tap("kfgraph:mask")
        assertTrue(view.graphs.isEmpty())
        ui { tool = "b" }
        assertTrue(has("kf:mask"))
        ui { tool = "a" }
        assertTrue(has("kf:position"))
        assertEquals(setOf("position"), view.graphs)
    }

    @Test fun theCurveOverTheWholeSheetEndsWithItsKeyframes() {
        graph()
        tap("graph:fill")
        assertTrue(has("graph:big")); assertFalse(has("clipGraph"))
        val fits = view.fits
        ui { view.set(0.2f, 0.5f) }
        tap("graph:fit")
        assertEquals(0f to 1f, view.a to view.b)
        assertEquals(fits + 1, view.fits)
        tap("graph:back")
        assertTrue(has("clipGraph"))
        tap("graph:fill")
        ui { position = emptyList() }
        assertFalse("an undo took them", view.big)
        assertTrue(has("graph:noKeys"))
    }

    @Test fun theKeyBarStepsAddsAndEases() {
        graph()
        tap("kfnext:position")
        assertEquals(5f, playhead, 0f)
        rule.onNodeWithTag("kfnext:position").assertIsNotEnabled()
        tap("kfprev:position"); tap("kfprev:position")
        assertEquals(1f, playhead, 0f)
        rule.onNodeWithTag("kfprev:position").assertIsNotEnabled()
        log.clear()
        tap("kf:position"); tap("graph:ease"); tap("graphEase:${KfEase.EASY}")
        assertEquals(listOf("key position", "ease 10 ${KfEase.EASY}"), log)
        // between keyframes there is nothing to ease or type a value for
        ui { playhead = 2f }
        rule.onNodeWithTag("graph:ease").assertIsNotEnabled()
        // zoomed in elsewhere, a step brings its keyframe into view
        ui { view.set(0f, 0.2f) }
        tap("kfnext:position")
        assertTrue(view.a <= 0.5f && view.b >= 0.5f)
    }

    @Test fun chosenKeyframesAreChangedTogether() {
        graph()
        ui { view.select("position", listOf(1f, 3f)) }
        assertFalse(has("kf:position"))
        tap("graph:ease"); tap("graphEase:${KfEase.LINEAR}")
        tap("graph:chooseAll")
        assertEquals(listOf(1f, 3f, 5f), view.selTimes)
        rule.onNodeWithTag("graph:chooseAll").assertIsNotEnabled()
        // one value for all: X typed, Y left as each has it
        tap("graph:type")
        assertFalse("several have no one time", has("kfType:time"))
        rule.onNodeWithTag("kfType:0").performTextReplacement("250 %")
        tap("kfType:ok")
        assertEquals("held to the limit", listOf(10, 30, 50).joinToString { "$it [200.0, 5.0] null" }, log.last())
        tap("graph:deleteChosen")
        assertEquals("delete [10, 30, 50]", log.last())
        assertEquals("eases [10, 30] ${KfEase.LINEAR}", log.first())
        assertNull(view.selKey)
        ui { view.select("position", listOf(5f)) }
        tap("graph:unchoose")
        assertTrue(has("kf:position"))
        // the choice follows only keyframes that are there
        ui { view.select("position", listOf(1f, 3f)) }
        ui { position = position.drop(1) }
        assertEquals(listOf(3f), view.selTimes)
    }

    @Test fun aTypedValueAndTimeAreOneChange() {
        graph()
        tap("graph:type")
        rule.onNodeWithTag("kfType:0").performTextReplacement("abc")
        rule.waitForIdle()
        rule.onNodeWithTag("kfType:ok").assertIsNotEnabled()
        rule.onNodeWithTag("kfType:0").performTextReplacement("12,5")
        rule.onNodeWithTag("kfType:time").performTextReplacement("00:00:04:00")
        rule.waitForIdle()
        tap("kfType:ok")
        assertEquals(listOf("30 [12.5, 5.0] 4.0", "jump"), log)
        assertEquals(4f, playhead, 1e-3f)
        assertFalse(has("kfType"))
        // nothing changed, or cancelled: no step
        ui { playhead = 3f }
        tap("graph:type"); tap("kfType:ok")
        tap("graph:type"); rule.onNodeWithTag("kfType:0").performTextReplacement("1"); rule.waitForIdle(); tap("kfType:cancel")
        assertEquals(2, log.size)
        assertFalse(has("kfType"))
    }

    @Test fun theRulerCatchesOnKeyframes() {
        graph()
        ui { playhead = 0f }
        rule.onNodeWithTag("graph:ruler").performTouchInput { click(Offset(width * 0.51f, height / 2f)) }
        rule.waitForIdle()
        assertEquals("near one it is that one", 3f, playhead, 0f)
        rule.onNodeWithTag("graph:ruler").performTouchInput { click(Offset(width * 0.25f, height / 2f)) }
        rule.waitForIdle()
        assertEquals(1.5f, playhead, FRAME)
        rule.onNodeWithTag("graph:ruler").performTouchInput {
            down(Offset(width * 0.25f, height / 2f)); for (i in 1..5) moveTo(Offset(width * (0.25f + 0.1f * i), height / 2f)); up()
        }
        rule.waitForIdle()
        assertEquals(4.5f, playhead, FRAME)
        // a pull down belongs to the sheet
        rule.onNodeWithTag("graph:ruler").performTouchInput {
            down(Offset(width * 0.1f, 5f)); for (i in 1..5) moveTo(Offset(width * 0.1f, 5f + 25f * i)); up()
        }
        rule.waitForIdle()
        assertEquals(4.5f, playhead, FRAME)
    }

    // ------------------------------------------------------------------ the head and the rows

    @Test fun theHeadUndoesAndCloses() {
        val st = EditorState()
        val pressed = ArrayList<String>()
        st.undoRedo = { pressed += if (it) "undo" else "redo" }
        var undo by mutableStateOf(true)
        var subtitle by mutableStateOf<String?>("A003.mp4")
        rule.setContent { KlippTheme { ClipSheetHead("Klipp.mov", subtitle, st, undo, "0:04") { pressed += "done" } } }
        rule.waitForIdle()
        rule.onNodeWithTag("sheet:title").assertTextEquals("Klipp")
        rule.onNodeWithTag("sheet:subtitle").assertTextEquals("A003")
        rule.onNodeWithTag("sheet:undo").assertIsNotEnabled()
        ui { st.setLabel(listOf(1L), ClipLabel.RED) }
        tap("sheet:undo")
        rule.onNodeWithTag("sheet:redo").assertIsNotEnabled()
        ui { st.undo() }
        tap("sheet:redo"); tap("sheet:done")
        assertEquals(listOf("undo", "redo", "done"), pressed)
        ui { undo = false; subtitle = null }
        assertFalse(has("sheet:undo")); assertFalse(has("sheet:subtitle"))
    }

    @Test fun theToolsAndTheModeToggle() {
        var tab by mutableIntStateOf(0)
        var graph by mutableStateOf(false)
        var hasGraph by mutableStateOf(true)
        val tabs = listOf(ToolTab("Ett", Ic.Crop, "t:1"), ToolTab("Två", Ic.Window, "t:2", marked = true))
        rule.setContent { KlippTheme { ClipToolRow(tabs, tab, { tab = it }) { ClipModeToggle(graph, { graph = it }, hasGraph) } } }
        rule.waitForIdle()
        tap("t:2")
        assertEquals(1, tab)
        tap("propMode:graph")
        assertTrue(graph)
        tap("propMode:values")
        assertFalse(graph)
        ui { hasGraph = false }
        rule.onNodeWithTag("propMode:graph").assertIsNotEnabled()
    }

    @Test fun theTransportBesideThePictureStepsAndLoops() {
        val st = EditorState().apply { playhead = 5f }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { SideTransport(st, 120.dp, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
        fun press(res: Int) {
            rule.onNode(androidx.compose.ui.test.hasContentDescription(Str.t(res)) and androidx.compose.ui.test.hasClickAction())
                .performSemanticsAction(SemanticsActions.OnClick)
            rule.waitForIdle()
        }
        tap("loop")
        assertTrue(st.loop)
        press(R.string.app_next_frame)
        assertEquals(5f + FRAME, st.playhead, 1e-3f)
        press(R.string.app_prev_frame)
        assertEquals(5f, st.playhead, 1e-3f)
        press(R.string.app_next_edit)
        assertTrue("an edit later than the playhead", st.playhead > 5f && st.playhead <= 8f)
        press(R.string.design_prev_edit)
        assertTrue(st.playhead < 8f)
    }

    // ------------------------------------------------------------------ the sums

    @Test fun namesNumbersAndTimes() {
        assertEquals("A003", shownName("A003.mp4"))
        assertEquals("a number is no file type", "Tagning 1.25", shownName("Tagning 1.25"))
        assertEquals(".mp4", shownName(".mp4"))
        assertEquals("00:06", rulerLabel(6f, 1f))
        assertEquals("01:00:00", rulerLabel(3600f, 60f))
        assertEquals(shortTc(6.4f), rulerLabel(6.4f, 0.1f))
        assertEquals(listOf(0.04f, 1f, 5f, 3600f), listOf(0.1f, 4f, 20f, 1e6f).map { rulerStep(it) })
        assertEquals("3", plainNumber(3.0))
        assertEquals(50f, sideRoom(200.dp, 100.dp, 1f).value, 0f)
        assertEquals("a wide picture leaves none", 0f, sideRoom(100.dp, 100.dp, 2f).value, 0f)
        assertEquals(listOf(12.5, -3.0, 40.0, null, null, null, null),
            listOf("12,5", "\u22123", "40 %", "-", ".", "", "x").map { parseKfNumber(it, " %") })
        assertNull(parseKfNumber("NaN"))
    }

    @Test fun theGraphsScale() {
        assertEquals(0.0 to 1.0, graphRange(emptyList()))
        assertEquals(9.0 to 11.0, graphRange(listOf(UiKf(0f, 0, "Linear", listOf(10.0)))))
        val r = graphRange(listOf(UiKf(0f, 0, "Linear", listOf(0.0, 100.0))))
        assertEquals(-15.0, r.first, 1e-9); assertEquals(115.0, r.second, 1e-9)
        assertEquals(5.0 to 15.0, panRange(0.0 to 10.0, 5.0))
        assertEquals(2.5 to 7.5, zoomRange(0.0 to 10.0, 0.5))
        assertTrue("never to nothing", zoomRange(0.0 to 10.0, 0.0).let { it.second > it.first })
        assertEquals(0.0 to 20.4, rangeShowing(0.0 to 10.0, 20.0))
        assertEquals(-5.4 to 10.0, rangeShowing(0.0 to 10.0, -5.0))
        assertEquals(0.0 to 10.0, rangeShowing(0.0 to 10.0, 4.0))
        assertEquals(listOf(0.0, 2.0, 4.0, 6.0, 8.0, 10.0), valueTicks(0.0 to 10.0, 5f))
        assertTrue(valueTicks(1.0 to 1.0, 5f).isEmpty()); assertTrue(valueTicks(0.0 to Double.POSITIVE_INFINITY, 5f).isEmpty())
    }

    @Test fun keyframesTogetherStayInTheClip() {
        assertEquals(0f, groupShift(emptyList(), 3f, 0f, 10f), 0f)
        assertEquals(-1f, groupShift(listOf(1f, 4f), -3f, 0f, 10f), 0f)
        assertEquals(6f, groupShift(listOf(1f, 4f), 9f, 0f, 10f), 0f)
        assertEquals("one already outside goes no further out", 0f, groupShift(listOf(-2f, 12f), 5f, 0f, 10f), 0f)
        assertEquals(7.0, groupLift(listOf(1.0), 7.0, null), 0.0)
        assertEquals(20.0, groupLift(listOf(50.0, 80.0), 90.0, 0.0..100.0), 0.0)
        assertEquals(-50.0, groupLift(listOf(50.0, 80.0), -90.0, 0.0..100.0), 0.0)
        assertEquals(listOf("autoBezier", "linear", "hold", "hold", "linear"), listOf("Linear", "Hold", "EaseIn", "Bezier", "?").map { nextInterp(it) })
        assertEquals(10f - FRAME, lastFrame(0f, 10f), 1e-5f)
        assertEquals("a clip shorter than a frame", 5f, lastFrame(5f, 5.001f), 0f)
        assertEquals(0.0, boxSegment(0.0, 10.0, 0.5, "Hold", false), 0.0)
        assertEquals(10.0, boxSegment(0.0, 10.0, 0.5, "Hold", true), 0.0)
        assertEquals(0.0, boxSegment(0.0, 10.0, 0.0, "Hold", true), 0.0)
        assertEquals(1.5625, boxSegment(0.0, 10.0, 0.25, "Bezier", false), 1e-9)
        assertEquals(2.5, boxSegment(0.0, 10.0, 0.25, "Linear", false), 1e-9)
        val ks = position
        assertEquals(listOf(true, false, false), ks.indices.map { hasOut(ks, it) })
        assertEquals(listOf(false, true, false), ks.indices.map { hasIn(ks, it) })
        assertEquals("backwards the hold is before its keyframe", listOf(false, true, false), ks.indices.map { hasOut(ks, it, reversed = true) })
    }
}
