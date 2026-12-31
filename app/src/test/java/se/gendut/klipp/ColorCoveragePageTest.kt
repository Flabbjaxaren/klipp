package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.TouchInjectionScope
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.Curve
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.HslCurve
import se.gendut.klipp.engine.HslCurves
import se.gendut.klipp.engine.HslKind
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.Wheel
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack

/** The color page: the node menu, the clip's grade actions, the sliders, the hue curves, the droppers and the gallery. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorCoveragePageTest {
    @get:Rule val rule = createComposeRule()
    @get:Rule val tmp = TemporaryFolder()

    private val app = RuntimeEnvironment.getApplication()
    private val gs = GradeState()
    private val st = EditorState().apply { playhead = 2f; selected = null }
    private var steps = 0
    private val clips = listOf(ColorClip(1, "Intervju", 0f, 8f, null, 0.0, 0), ColorClip(2, "Hamn", 8f, 13f, null, 0.0, 0))

    private fun page(cs: List<ColorClip> = clips) {
        gs.history = { _, _, _ -> steps++ }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { ColorPage(st, gs, cs) { Text("tidslinje") } } } }
        rule.waitForIdle()
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }
    private fun slide(tag: String, to: Float) { rule.onNodeWithTag("prop:$tag").performScrollTo().dragAlong(to); rule.waitForIdle() }
    private fun say(id: Int) { rule.onNodeWithText(app.getString(id)).performClick(); rule.waitForIdle() }
    private fun menu(node: Int, row: Int) {
        rule.onNodeWithTag("node:$node").performTouchInput { longClick() }
        rule.waitForIdle()
        say(row)
    }
    private fun nodes(clip: Long = 1) = gs.of(clip).nodes

    // ------------------------------------------------------------------ nodes and the clip's grade

    @Test fun aNodesMenuSwitchesResetsAndDeletes() {
        val first = GradeNode(1, "Primär", sat = 1.4f)
        gs.set(1, ClipGrade(listOf(first, GradeNode(2, "Hud", contrast = 1.2f))), record = false)
        page()
        menu(2, R.string.colorpage_node_disable)
        assertFalse(nodes()[1].enabled)
        assertEquals("its settings stay", 1.2f, nodes()[1].contrast, 0f)
        menu(2, R.string.colorpage_node_enable)
        assertTrue(nodes()[1].enabled)
        menu(2, R.string.colorpage_node_reset)
        assertEquals("the name stays", GradeNode(2, "Hud"), nodes()[1])
        menu(2, R.string.colorpage_node_delete)
        assertEquals(listOf(first), nodes())
        assertEquals("an undo step each", 4, steps)
        // the last node can't be deleted
        rule.onNodeWithTag("node:1").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithText(app.getString(R.string.colorpage_node_delete)).assertDoesNotExist()
    }

    private fun tap2(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }

    /** Playback reads one cached picture per clip: caching another node moves the point there. */
    @Test fun onlyOneNodeIsCached() {
        gs.set(1, ClipGrade(listOf(GradeNode(1, sat = 1.4f, cache = true), GradeNode(2, contrast = 1.2f))), record = false)
        page()
        menu(2, R.string.colorpage_node_cache)
        assertEquals(listOf(false, true), nodes().map { it.cache })
        assertEquals(1, gs.of(1).cachePoint)
        menu(2, R.string.colorpage_node_uncache)
        assertEquals(-1, gs.of(1).cachePoint)
    }

    /** To all clips: the color, in one undo step; a track and the other clip's stabilization belong to their files. */
    @Test fun aGradeGoesToAllClipsAndIsReset() {
        val still = WindowTrack(0.0, 0.1, FloatArray(5), FloatArray(5), FloatArray(5) { 1f }, FloatArray(5) { 1f })
        val stab = Stabilization(still, 0.3f)
        gs.set(1, ClipGrade(listOf(GradeNode(1, sat = 1.4f, win = Window(shape = 1, cx = 0.3f, track = still)))), record = false)
        gs.set(2, ClipGrade(listOf(GradeNode(1, temp = 0.5f)), stab = stab), record = false)
        page()
        tap2("colorMore"); tap2("lower:grade"); tap("grade:all") // (the first two lie outside what scrolls)
        assertEquals(GradeNode(1, sat = 1.4f, win = Window(shape = 1, cx = 0.3f)), nodes(2).single())
        assertEquals(stab, gs.of(2).stab)
        assertNotNull("the clip itself keeps its track", nodes(1).single().win.track)
        assertEquals(1, steps)
        rule.runOnIdle { st.selected = 2L }
        rule.waitForIdle()
        tap("grade:reset")
        assertTrue(nodes(2).single().isNeutral)
        assertEquals("the stabilization is not the color page's to reset", stab, gs.of(2).stab)
        assertEquals(1.4f, nodes(1).single().sat, 0f)
    }

    // ------------------------------------------------------------------ sliders and wheels

    @Test fun adjustSetsAndResetsItsOpenPart() {
        gs.editor = 2
        page()
        slide("temp", 0.75f); slide("tint", 0.25f); slide("contrast", 0.75f); slide("pivot", 0.6f)
        nodes().single().let {
            assertEquals(0.5f, it.temp, 0.01f); assertEquals(-0.5f, it.tint, 0.01f)
            assertEquals(1.5f, it.contrast, 0.01f); assertEquals(0.6f, it.pivot, 0.01f)
        }
        rule.runOnIdle { gs.parts[2] = 1 }
        rule.waitForIdle()
        slide("sat", 0.75f); slide("hue", 0.75f); slide("density", 0.6f); slide("denoise", 0.4f); slide("mix", 0.5f)
        nodes().single().let {
            assertEquals(1.5f, it.sat, 0.01f); assertEquals(90f, it.hue, 1f); assertEquals(0.6f, it.density, 0.01f)
            assertEquals(0.4f, it.denoise, 0.01f); assertEquals(0.5f, it.mix, 0.01f)
        }
        val before = nodes().single()
        tap("adj:reset")
        assertEquals(before.copy(sat = 1f, hue = 0f, density = 0f, denoise = 0f, mix = 1f), nodes().single())
        rule.runOnIdle { gs.parts[2] = 0 }
        rule.waitForIdle()
        tap("adj:reset")
        assertNull("nothing left: the clip has no grade", gs.grades[1L])
        assertEquals(11, steps)
    }

    @Test fun theLogWheelsTheirLimitsAndTheirReset() {
        gs.set(1, ClipGrade(listOf(GradeNode(1, lift = Wheel(master = 0.1f)))), record = false)
        gs.parts[0] = 1
        page()
        tap("range:LogShadow")
        slide("master", 0.75f)
        assertEquals(0.5f, nodes().single().logShadow.master, 0.01f)
        tap("range:LogHi")
        slide("master", 0.25f)
        assertEquals(-0.5f, nodes().single().logHi.master, 0.01f)
        // the two limits keep five apart: low goes from 5 to 50, then high from low + 5 to 95
        slide("logLow", 0.8f)
        assertEquals(0.41f, nodes().single().logLow, 0.01f)
        slide("logHigh", 0.9f)
        val low = nodes().single().logLow
        assertEquals(low + 0.05f + 0.9f * (0.95f - low - 0.05f), nodes().single().logHigh, 0.01f)
        tap("wheels:reset")
        assertEquals("the primaries are the other part's", GradeNode(1, lift = Wheel(master = 0.1f)), nodes().single())
    }

    // ------------------------------------------------------------------ curves

    private var node by mutableStateOf(GradeNode(1))
    private var mode by mutableStateOf(-1)
    private var receive: PickedRgb? = null

    private fun curves(n: GradeNode, m: Int) {
        node = n; mode = m
        rule.setContent {
            KlippTheme { CurvesEditor(node, onLive = {}, onCommit = { node = it }, mode = mode, setMode = { mode = it }, onPick = { receive = it }) }
        }
        rule.waitForIdle()
    }

    /** A finger in a curve's box, from one place to another ([x], y up, 0..1). */
    private fun draw(tag: String, from: Pair<Float, Float>, to: Pair<Float, Float>) {
        rule.onNodeWithTag(tag).performTouchInput {
            down(Offset(width * from.first, height * (1 - from.second)))
            moveTo(Offset(width * to.first, height * (1 - to.second)))
            up()
        }
        rule.waitForIdle()
    }

    @Test fun aChannelsCurveIsItsOwn() {
        val green = Curve(listOf(0f to 0.1f, 1f to 1f))
        curves(GradeNode(1, curveG = green), -1)
        tap2("curveCh:1")
        draw("curve", 0.5f to 0.5f, 0.5f to 0.7f)
        assertEquals(3, node.curveR.points.size)
        assertEquals(0.5f, node.curveR.points[1].first, 0.01f)
        assertEquals(0.7f, node.curveR.points[1].second, 0.01f)
        assertTrue(node.curveY.isIdentity && node.curveB.isIdentity)
        // an end point keeps its place on the axis (taken just inside the corner: the corner itself is outside the box)
        draw("curve", 0.98f to 0.98f, 0.8f to 0.6f)
        assertEquals(1f, node.curveR.points.last().first, 0f)
        assertEquals(0.6f, node.curveR.points.last().second, 0.01f)
        tap2("curves:reset")
        assertTrue(node.curveR.isIdentity)
        assertEquals("only the open channel is reset", green, node.curveG)
    }

    private fun hueSat() = node.hsl[HslKind.HUE_SAT].points

    /** A swatch: a point at that color with its neighbours held, so only that color changes. */
    @Test fun aSwatchChangesOneHueOnly() {
        curves(GradeNode(1), HslKind.HUE_SAT.ordinal)
        tap2("hslSwatch:2") // green
        assertEquals(3, hueSat().size)
        for ((i, x) in listOf(1f / 6, 2f / 6, 3f / 6).withIndex()) assertEquals(x to 0.5f, hueSat()[i].let { (px, py) -> (if (kotlin.math.abs(px - x) < 1e-4f) x else px) to py })
        assertTrue("nothing changes yet", node.isNeutral)
        draw("hslCurve", 1f / 3 to 0.5f, 1f / 3 to 0.75f)
        assertEquals(0.75f, hueSat()[1].second, 0.01f)
        val green = floatArrayOf(0.2f, 0.7f, 0.2f); val blue = floatArrayOf(0.2f, 0.2f, 0.7f)
        GradeNode.apply(node.params(), green); GradeNode.apply(node.params(), blue)
        assertTrue("green is more saturated", green[1] - green[0] > 0.6f)
        assertEquals("blue is as it was", 0.5f, blue[2] - blue[0], 0.01f)
        // the same swatch again adds nothing; the point drawn out of the box goes
        tap2("hslSwatch:2")
        assertEquals(3, hueSat().size)
        rule.onNodeWithTag("hslCurve").performTouchInput {
            down(Offset(width / 3f, height * 0.25f)); moveTo(Offset(width / 3f, height + 60.dp.toPx())); up()
        }
        rule.waitForIdle()
        assertEquals(2, hueSat().size)
        assertTrue(node.isNeutral)
    }

    @Test fun theLumaAxisHasFixedEnds() {
        curves(GradeNode(1, hsl = HslCurves().with(HslKind.HUE_LUM, HslCurve(listOf(0.5f to 0.7f)))), HslKind.LUM_SAT.ordinal)
        rule.onNodeWithTag("hslSwatch:0").assertDoesNotExist() // (no hues on this axis)
        draw("hslCurve", 0.005f to 0.5f, 0.4f to 1f)
        val p = node.hsl[HslKind.LUM_SAT].points
        assertEquals(2, p.size)
        assertEquals(0f, p[0].first, 0f)
        assertEquals(1f, p[0].second, 0.01f)
        assertEquals(1f to 0.5f, p[1])
        tap2("curves:reset")
        assertEquals(HslCurve(), node.hsl[HslKind.LUM_SAT])
        assertEquals("the other curves stay", listOf(0.5f to 0.7f), node.hsl[HslKind.HUE_LUM].points)
    }

    /** The dropper on a curve: points at the picked color and beside it, on the curve as it is; none after leaving it. */
    @Test fun aPickedColorBecomesPointsOnItsOwnCurve() {
        curves(GradeNode(1), HslKind.HUE_SAT.ordinal)
        tap2("hslPick")
        val blue = floatArrayOf(0.1f, 0.2f, 0.9f)
        val got = receive!!
        rule.runOnIdle { got(blue) }
        rule.waitForIdle()
        val x = HslCurves.axis(HslKind.HUE_SAT, blue)
        assertEquals(3, hueSat().size)
        assertEquals(x, hueSat()[1].first, 1e-4f)
        assertEquals(x - 1f / 12, hueSat()[0].first, 1e-4f)
        assertTrue("the curve is still flat", hueSat().all { it.second == 0.5f })
        val before = node
        mode = HslKind.HUE_LUM.ordinal
        rule.waitForIdle()
        rule.runOnIdle { got(blue) }
        rule.waitForIdle()
        assertEquals("a color read too late lands nowhere", before, node)
    }

    // ------------------------------------------------------------------ the droppers and stills, from a frame

    /** The first clip with a frame at the playhead (2 s). */
    private fun withFrame(name: String): List<ColorClip> {
        val uri = Uri.parse("file:///color-coverage/$name.mp4")
        seedGradeFrame(uri, 2.0, twoColorFrame())
        return listOf(clips[0].copy(uri = uri), clips[1])
    }

    private fun rgb(c: Int) = floatArrayOf(android.graphics.Color.red(c) / 255f, android.graphics.Color.green(c) / 255f, android.graphics.Color.blue(c) / 255f)

    @Test fun theDropperReadsTheNodesInput() {
        val c = withFrame("input")[0]
        val g = ClipGrade(listOf(GradeNode(1, offset = Wheel(master = 0.4f)), GradeNode(2, sat = 0f)))
        runBlocking {
            val own = pickInput(app, c, 2f, g, 1, 0.75f, 0.5f)!!
            for (i in 0..2) assertEquals(rgb(GREEN)[i], own[i], 0.005f)
            // node 2 gets the picture node 1 made (+0.1), not its own output
            val next = pickInput(app, c, 2f, g, 2, 0.75f, 0.5f)!!
            for (i in 0..2) assertEquals(own[i] + 0.1f, next[i], 0.005f)
            // the hue curves come after the node's own adjustments: there it is gray
            val gray = pickHsl(app, c, 2f, g, 2, 0.75f, 0.5f)!!
            assertEquals(gray[0], gray[1], 0.005f); assertEquals(gray[1], gray[2], 0.005f)
            assertNull("a node that is gone", pickHsl(app, c, 2f, g, 9, 0.75f, 0.5f))
            assertNull(pickWhite(app, c, 2f, g, 9, 0.75f, 0.5f))
            val lost = c.copy(uri = null)
            assertNull("a clip without a file", pickColor(app, lost, 2f, g, 1, 0.75f, 0.5f))
            assertNull(grabStill(app, lost, 2f, g, Look.NONE))
        }
    }

    @Test fun aStillHasTheGrade() {
        val c = withFrame("still")[0]
        val out = runBlocking { grabStill(app, c, 2f, ClipGrade(listOf(GradeNode(1, sat = 0f))), Look.NONE) }!!
        assertEquals(64 to 36, out.width to out.height)
        val p = rgb(out.getPixel(50, 18))
        assertEquals(p[0], p[1], 0.01f); assertEquals(p[1], p[2], 0.01f)
        val luma = rgb(GREEN).let { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
        assertEquals(luma, p[0], 0.01f)
    }

    @Test fun pickingAColorInThePictureSetsTheQualifier() {
        gs.editor = 4
        page(withFrame("qualifier"))
        tap("qual:pick")
        rule.runOnIdle { val pick = gs.pick!!; gs.pick = null; pick(0.75f, 0.5f) }
        rule.waitUntil(5000) { nodes().single().qual.on }
        rule.waitForIdle()
        val q = nodes().single().qual
        assertEquals("the green's hue", 138f, q.hue, 1.5f)
        assertEquals(1, steps)
        // the button again puts an unused dropper away
        tap("qual:pick"); assertNotNull(gs.pick)
        tap("qual:pick"); assertNull(gs.pick)
    }

    @Test fun pickingWhiteMakesItNeutral() {
        gs.editor = 2
        page(withFrame("white"))
        tap("adj:wb")
        rule.runOnIdle { val pick = gs.pick!!; gs.pick = null; pick(0.25f, 0.5f) }
        rule.waitUntil(15_000) { nodes().single().temp != 0f }
        rule.waitForIdle()
        assertTrue("a warm gray is cooled", nodes().single().temp < 0f)
        val c = rgb(WARM)
        GradeNode.apply(nodes().single().params(), c)
        assertEquals(c[0], c[1], 0.01f); assertEquals(c[1], c[2], 0.01f)
    }

    /** Compare shows the clip without its color grade. */
    @Test fun compareReadsTheUngradedPicture() {
        val cs = withFrame("compare")
        gs.set(1, ClipGrade(listOf(GradeNode(1, sat = 0f))), record = false)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { ColorViewerTools(st, gs, cs, Look.NONE) } } }
        rule.waitForIdle()
        gs.wipe = 0.9f
        tap2("colorCompare")
        assertEquals("from the middle", 0.5f, gs.wipe, 0f)
        rule.waitUntil(5000) { gs.compareImage != null }
        val p = rgb(gs.compareImage!!.asAndroidBitmap().copy(Bitmap.Config.ARGB_8888, false).getPixel(50, 18))
        for (i in 0..2) assertEquals(rgb(GREEN)[i], p[i], 0.01f)
        tap2("colorCompare")
        assertNull(gs.compare); assertNull(gs.compareImage)
    }

    @Test fun aScopeIsChosenFromItsMenu() {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { ColorViewerTools(st, gs, clips, Look.NONE) } } }
        rule.waitForIdle()
        tap2("scopes"); tap2("scope:3")
        assertEquals(3, gs.scopeKind)
        rule.onNodeWithTag("scope:3").assertDoesNotExist()
        rule.onNodeWithTag("colorFullscreen").assertDoesNotExist() // (no full screen to go to)
        // while the dropper picks it has the whole picture
        rule.runOnIdle { gs.pick = { _, _ -> } }
        rule.waitForIdle()
        rule.onNodeWithTag("scopes").assertDoesNotExist()
    }

    // ------------------------------------------------------------------ gallery

    @Test fun aStillIsComparedAppliedAndDeleted() {
        StillStore.initAt(tmp.newFolder("stills"))
        val stab = Stabilization(WindowTrack(0.0, 0.1, FloatArray(5), FloatArray(5), FloatArray(5) { 1f }, FloatArray(5) { 1f }), 0.3f)
        val look = listOf(GradeNode(1, sat = 0.6f), GradeNode(3, contrast = 1.3f))
        val s = runBlocking { StillStore.add(twoColorFrame(), "Hamn", ClipGrade(look)) }
        gs.set(1, ClipGrade(listOf(GradeNode(1, temp = 0.2f)), stab = stab), record = false)
        try {
            page()
            tap2("colorMore")
            val tag = "still:${s.id}"
            tap2(tag); assertEquals(s.id, gs.compare?.id)
            tap2(tag); assertNull(gs.compare)
            fun row(id: Int) { rule.onNodeWithTag(tag).performTouchInput { longClick() }; rule.waitForIdle(); say(id) }
            row(R.string.colorpage_apply_still_grade)
            assertEquals(ClipGrade(look, stab = stab), gs.of(1))
            assertEquals(1, steps)
            row(R.string.colorpage_compare_split); assertEquals(s.id, gs.compare?.id)
            row(R.string.colorpage_delete_still)
            rule.waitUntil(5000) { StillStore.stills.isEmpty() && gs.compare == null }
            assertEquals("deleting it leaves the clip's grade", ClipGrade(look, stab = stab), gs.of(1))
            // a clip without a file gives no still
            tap2("grabStill")
            assertTrue(StillStore.stills.isEmpty())
        } finally {
            StillStore.stills.clear()
        }
    }

    private val rgbTag = "curve"
    private val hslTag = "hslCurve"
    private val tight = listOf(0f to .1f, .498f to .2f, .50f to .5f, .502f to .8f, 1f to .9f)
    private val spread = listOf(0f to .2f, .5f to .5f, 1f to .8f)

    private fun GradeNode.channel(k: String) = when (k) {
        "Y" -> curveY.points
        "R" -> curveR.points
        "G" -> curveG.points
        else -> curveB.points
    }

    private fun GradeNode.withChannel(k: String, p: List<Pair<Float, Float>>) = when (k) {
        "Y" -> copy(curveY = Curve(p))
        "R" -> copy(curveR = Curve(p))
        "G" -> copy(curveG = Curve(p))
        else -> copy(curveB = Curve(p))
    }

    private fun rgb(k: String, p: List<Pair<Float, Float>>): GradeNode {
        val start = GradeNode(1).withChannel(k, p)
        curves(start, -1)
        if (k != "Y") tap2("curveCh:${"YRGB".indexOf(k)}")
        rule.waitForIdle()
        return start
    }

    private fun hsl(kind: HslKind, p: List<Pair<Float, Float>>): GradeNode {
        val start = GradeNode(1, hsl = HslCurves().with(kind, HslCurve(p)))
        curves(start, kind.ordinal)
        return start
    }

    private fun TouchInjectionScope.at(x: Float, y: Float) = Offset(width * x, height * (1 - y))

    private fun doubleTap(tag: String, x: Float, y: Float) {
        repeat(2) {
            rule.onNodeWithTag(tag).performTouchInput { down(at(x, y)); up() }
            rule.waitForIdle()
        }
    }

    /** Drar långt ovanför rutan, med ytterligare en rörelse där ute. */
    private fun dragOut(tag: String, x: Float, y: Float) {
        rule.onNodeWithTag(tag).performTouchInput {
            down(at(x, y))
            moveTo(Offset(width * x, -120.dp.toPx()))
            moveTo(Offset(width * (x + .1f), -160.dp.toPx()))
            up()
        }
        rule.waitForIdle()
    }

    private fun assertPoints(expected: List<Pair<Float, Float>>, actual: List<Pair<Float, Float>>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) ->
            assertEquals(e.first, a.first, .003f)
            assertEquals(e.second, a.second, .01f)
        }
    }

    private fun tightRgbDrag(k: String) {
        val start = rgb(k, tight)
        draw(rgbTag, .50f to .5f, .7f to .65f)
        assertPoints(tight.toMutableList().apply { set(2, .5f to .65f) }, node.channel(k))
        assertEquals(tight[2].first, node.channel(k)[2].first, 0f)
        assertEquals(start, node.withChannel(k, tight)) // inget annat ändrat
    }

    @Test fun tightLumaPointsMoveOnlyInY() = tightRgbDrag("Y")

    @Test fun tightBluePointsMoveOnlyInY() = tightRgbDrag("B")

    private fun tightHslDrag(kind: HslKind) {
        val start = hsl(kind, tight)
        draw(hslTag, .50f to .5f, .3f to .65f)
        assertPoints(tight.toMutableList().apply { set(2, .5f to .65f) }, node.hsl[kind].points)
        assertEquals(tight[2].first, node.hsl[kind].points[2].first, 0f)
        assertEquals(start, node.copy(hsl = node.hsl.with(kind, HslCurve(tight))))
    }

    @Test fun tightHuePointsMoveOnlyInY() = tightHslDrag(HslKind.HUE_SAT)

    @Test fun tightLumaAxisPointsMoveOnlyInY() = tightHslDrag(HslKind.LUM_SAT)

    @Test fun firstHuePointWithACloseNeighbourDoesNotCrash() {
        val p = listOf(.001f to .5f, .003f to .8f, .6f to .5f)
        hsl(HslKind.HUE_SAT, p)
        draw(hslTag, .001f to .5f, .2f to .35f)
        assertEquals(p.first().first, hueSat().first().first, 0f)
        assertPoints(listOf(.001f to .35f, p[1], p[2]), hueSat())
    }

    @Test fun anRgbEndPointKeepsItsXAndCannotBeDraggedAway() {
        rgb("Y", spread)
        draw(rgbTag, .002f to .2f, .4f to .35f)
        assertPoints(listOf(0f to .35f, spread[1], spread[2]), node.channel("Y"))
        dragOut(rgbTag, .002f, .35f)
        assertEquals(3, node.channel("Y").size)
        assertEquals(0f, node.channel("Y")[0].first, .003f)
    }

    @Test fun aLumaAxisEndPointIsLocked() {
        hsl(HslKind.LUM_SAT, spread)
        doubleTap(hslTag, .998f, .8f)
        assertPoints(spread, node.hsl[HslKind.LUM_SAT].points)
        dragOut(hslTag, .998f, .8f)
        assertEquals(3, node.hsl[HslKind.LUM_SAT].points.size)
        assertEquals(1f, node.hsl[HslKind.LUM_SAT].points[2].first, .003f)
    }

    @Test fun doubleTapRemovesAMiddlePoint() {
        val start = rgb("R", spread)
        doubleTap(rgbTag, .5f, .5f)
        assertPoints(listOf(spread[0], spread[2]), node.channel("R"))
        assertEquals(start, node.withChannel("R", spread))
    }

    @Test fun doubleTapKeepsAnRgbEndPoint() {
        rgb("Y", spread)
        doubleTap(rgbTag, .002f, .2f)
        assertPoints(spread, node.channel("Y"))
    }

    @Test fun draggingFarOutRemovesOnlyOnePoint() {
        val p = listOf(.1f to .1f, .35f to .35f, .65f to .65f, .9f to .9f)
        val start = rgb("G", p)
        dragOut(rgbTag, .35f, .35f)
        assertPoints(listOf(p[0], p[2], p[3]), node.channel("G"))
        assertEquals(start, node.withChannel("G", p))
    }

    @Test fun draggingFarOutRemovesAHuePoint() {
        val p = listOf(.2f to .2f, .5f to .5f, .8f to .8f)
        hsl(HslKind.HUE_SAT, p)
        dragOut(hslTag, .5f, .5f)
        assertPoints(listOf(p[0], p[2]), hueSat())
    }

    @Test fun anRgbPointStopsShortOfItsNeighbours() {
        rgb("Y", spread)
        draw(rgbTag, .5f to .5f, 1.02f to .5f)
        assertPoints(listOf(spread[0], .99f to .5f, spread[2]), node.channel("Y"))
        draw(rgbTag, .99f to .5f, -.02f to .5f)
        assertPoints(listOf(spread[0], .01f to .5f, spread[2]), node.channel("Y"))
    }

    @Test fun aCancelledDragCommitsNothing() {
        val start = rgb("Y", spread)
        rule.onNodeWithTag(rgbTag).performTouchInput {
            down(at(.50f, .5f))
            moveTo(at(.7f, .65f))
            cancel()
        }
        rule.waitForIdle()
        assertEquals(start, node)
    }

    @Test fun doubleTapDeletesOnlyTheChosenHue() {
        val p = listOf(.2f to .2f, .5f to .5f, .8f to .8f)
        hsl(HslKind.HUE_SAT, p)
        doubleTap(hslTag, .5f, .5f)
        assertPoints(listOf(p[0], p[2]), hueSat())
    }
}
