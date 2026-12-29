package se.gendut.klipp

import android.os.Looper
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import com.github.takahirom.roborazzi.captureRoboImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode

/**
 * The color tools' layout: each tool a header of parts with reset, one part at a time, and the tool's main control in
 * the dock beside undo and redo. Every control the tools had is still there, in its part.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorPanelLayoutTest {
    @get:Rule val rule = createComposeRule()
    private val dir = "build/shots"
    private val clips = listOf(ColorClip(1, "A003_intervju", 0f, 8f, null, 0.0, 2), ColorClip(2, "B-roll_hamn", 8f, 13f, null, 0.0, 2))

    private fun screen(g: ClipGrade? = null): GradeState {
        val st = EditorState().apply { playhead = 2f; selected = 1L }
        val gs = GradeState()
        if (g != null) gs.set(1, g, record = false)
        rule.setContent { KlippTheme { ColorScreen(st, gs, clips) } }
        rule.waitForIdle()
        return gs
    }

    private fun tap(tag: String) {
        // (the tool's header lies at the top of its column: back up there first)
        if (tag.contains(":part:") || tag.startsWith("filmsec:")) rule.onNodeWithTag("colorScroll").performTouchInput { swipeDown() }
        rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle(); rule.mainClock.advanceTimeBy(600)
    }
    /** A control in the tool's scrolling column: scrolled into view first. */
    private fun tapIn(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle(); rule.mainClock.advanceTimeBy(600) }
    private fun shot(name: String) = rule.onRoot().captureRoboImage("$dir/cp_$name.png")
    private fun has(vararg tags: String) { for (t in tags) rule.onNodeWithTag(t, useUnmergedTree = true).assertExists() }
    /** The tool's main control is in the dock, beside undo and redo. */
    private fun inDock(tag: String) {
        val dock = rule.onNodeWithTag("colorDock").getUnclippedBoundsInRoot()
        val b = rule.onNodeWithTag(tag, useUnmergedTree = true).assertIsDisplayed().getUnclippedBoundsInRoot()
        val undo = rule.onNodeWithTag("undoRedo").getUnclippedBoundsInRoot()
        assertTrue("$tag in the dock", b.top >= dock.top && b.bottom <= dock.bottom && b.left >= undo.right)
    }

    @Test fun wheelsCurvesAdjust() {
        val gs = screen()
        has("wheels:0", "wheels:1", "wheels:copy", "wheels:reset", "range:Lift", "range:Gamma", "range:Gain", "range:Offset")
        inDock("prop:master")
        // undo and redo lie beside the rail (which goes down to the bottom), level with its last tool
        val undo = rule.onNodeWithTag("undoRedo").getUnclippedBoundsInRoot()
        val film = rule.onNodeWithTag("editor:Film").getUnclippedBoundsInRoot()
        val head = rule.onNodeWithTag("wheels:0", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("undo right of the rail", undo.left >= film.right)
        assertTrue("undo level with the rail's last tool", (undo.top + undo.bottom) / 2 > film.top && (undo.top + undo.bottom) / 2 < film.bottom)
        assertTrue("undo under the header's first part (${undo.left} / ${head.left})", kotlin.math.abs(undo.left.value - head.left.value) < 16f)
        shot("1_hjul")
        tap("wheels:1"); has("wheel:LogMid", "range:LogShadow", "prop:logLow", "prop:logHigh"); inDock("prop:master"); shot("1b_log")
        tap("wheels:0")
        tap("editor:Kurvor")
        has("curveMode:-1", "curveMode:0", "curves:reset", "curve", "curveCh:0", "curveCh:1", "curveCh:2", "curveCh:3")
        rule.onNodeWithTag("curve").performTouchInput { down(center); for (i in 1..8) moveTo(Offset(center.x, center.y - height * 0.02f * i)); up() }
        rule.waitForIdle()
        inDock("curveReadout")
        shot("2_kurvor")
        tap("curves:reset")
        assertTrue("reset takes the curve back", gs.of(1).nodes[0].curveY.isIdentity)
        tap("curveMode:1"); has("hslCurve", "hslReadout"); inDock("hslPick"); shot("2b_hue_sat")
        tap("editor:Justera")
        has("adj:part:0", "adj:part:1", "adj:reset", "prop:temp", "prop:tint", "prop:contrast", "prop:pivot")
        inDock("adj:wb")
        shot("3_justera")
        tap("adj:part:1"); has("prop:sat", "prop:hue", "prop:density", "prop:denoise", "prop:mix"); shot("3b_farg_finish")
    }

    @Test fun aToolsMainControlLeavesTheDockAsSoonAsAnotherToolIsChosen() {
        screen()
        tap("editor:Justera")
        inDock("adj:wb")
        // LUT with no LUT chosen has nothing in the dock: white balance must go at once, not when Adjust has faded out
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("editor:LUT").performClick()
        rule.mainClock.advanceTimeByFrame(); rule.mainClock.advanceTimeByFrame()
        rule.onNodeWithTag("adj:wb", useUnmergedTree = true).assertDoesNotExist()
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        rule.onNodeWithTag("adj:wb", useUnmergedTree = true).assertDoesNotExist()
        // and back: Adjust's main control comes back into the dock
        tap("editor:Justera")
        inDock("adj:wb")
    }

    @Test fun lutQualifierWindowFilm() {
        val gs = screen(ClipGrade(listOf(GradeNode(1, "", lut = se.gendut.klipp.engine.LutStore.TEAL_ORANGE))))
        tap("editor:LUT")
        has("lut:part:0", "lut:part:1", "lut:reset", "lutGrid", "nodeLut:none")
        inDock("prop:nodeLutMix")
        shot("4_lut")
        tap("lut:part:1"); has("drt:off", "drt:on"); shot("4b_visning")
        tap("editor:Kvalificerare")
        has("qual:on", "qual:key", "qual:inv", "qual:reset"); inDock("qual:pick")
        tap("qual:on")
        has("range:qHueRange", "range:qSat", "range:qLum", "prop:qSoft")
        // the luma range's low edge dragged in: the range starts higher
        rule.onNodeWithTag("range:qLum").performTouchInput { down(Offset(2f, center.y)); for (i in 1..10) moveTo(Offset(2f + width * 0.03f * i, center.y)); up() }
        rule.waitForIdle()
        assertTrue("luma from (${gs.of(1).nodes[0].qual.lumLo})", gs.of(1).nodes[0].qual.lumLo > 0.2f)
        shot("5_urval")
        tap("editor:Fönster")
        has("win:part:0", "win:part:1", "win:part:2", "win:reset", "win:0", "win:1", "win:2", "win:vignette")
        tap("win:1")
        has("win:inv", "win:key", "prop:wSoft", "prop:wAngle", "win:posSize"); inDock("win:track")
        shot("6_fonster_form")
        tapIn("win:posSize"); has("prop:wX", "prop:wY", "prop:wRx", "prop:wRy"); shot("6a_fonster_position")
        tap("win:part:1"); has("wfx:0", "wfx:1", "wfx:2"); tap("wfx:1"); has("prop:wBlur"); shot("6b_fonster_effekt")
        tap("win:part:2"); has("trackSize:0", "trackSize:1"); inDock("win:track"); shot("6c_fonster_sparning")
        // tracked: the settings folded into a row, correct and continue, smoothing, remove; "track again" in the dock
        gs.set(1, gs.of(1).let { g -> g.copy(nodes = g.nodes.map { n ->
            n.copy(win = n.win.copy(track = se.gendut.klipp.engine.WindowTrack(0.0, 0.04, FloatArray(50), FloatArray(50), FloatArray(50) { 1f }, FloatArray(50) { 1f })))
        }) })
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(600)
        has("win:trackSettings", "win:correct", "win:continue", "prop:wSmooth", "win:trackClear"); inDock("win:track"); shot("6d_fonster_sparad")
        tapIn("win:trackSettings"); has("trackFollow:0", "trackPts:0", "trackSize:0"); shot("6e_fonster_sparad_installningar")
        tap("win:reset")
        assertEquals("the window's reset: shape, effect and tracking", 0, gs.of(1).nodes[0].win.shape)
        assertEquals(0f, gs.of(1).nodes[0].blur, 0f)
        tap("editor:Film")
        has("film:on"); shot("7_film_av")
        // (a film's table is baked in the background before it lands: the node gets one directly here)
        gs.set(1, gs.of(1).let { g -> g.copy(nodes = g.nodes.map { it.copy(film = se.gendut.klipp.engine.Film()) }) })
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(600)
        has("filmsec:stock", "filmsec:camera", "filmsec:negative", "filmsec:halation", "filmsec:grain", "filmsec:print", "filmsec:scanner", "film:off", "film:defaults",
            "film:mode", "film:stock", "film:stock:group", "film:print", "film:input")
        inDock("prop:filmEv")
        shot("7b_film")
        // a slider let go: nothing moves under the finger – not the sliders (the "computing" mark has its own room), not
        // the parts after the one that came into use (its dot lies in the pill's margin)
        tap("filmsec:negative")
        val couplers = gs.of(1).nodes[0].film!!.couplers
        val slider = rule.onNodeWithTag("prop:filmDir").getUnclippedBoundsInRoot()
        val next = rule.onNodeWithTag("filmsec:halation", useUnmergedTree = true).getUnclippedBoundsInRoot()
        rule.onNodeWithTag("film:baking").assertDoesNotExist()
        rule.onNodeWithTag("prop:filmDir").performTouchInput { down(Offset(width * 0.9f, height * 0.7f)); for (i in 1..8) moveTo(Offset(width * (0.9f - 0.06f * i), height * 0.7f)); up() }
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(600)
        has("film:baking")
        assertEquals("the slider stays where it was", slider.top, rule.onNodeWithTag("prop:filmDir").getUnclippedBoundsInRoot().top)
        // A virtual animation clock cannot finish the table being calculated on a worker.
        fun awaitFilm(ready: (se.gendut.klipp.engine.Film) -> Boolean) {
            rule.waitUntil(30_000) {
                shadowOf(Looper.getMainLooper()).idle()
                gs.of(1).nodes[0].film?.let(ready) == true && gs.live == null
            }
            rule.waitForIdle()
        }
        awaitFilm { it.couplers != couplers }
        val adjusted = gs.of(1).nodes[0].film!!
        has("filmsec:negative:changed")
        assertEquals("the next part stays where it was", next.left, rule.onNodeWithTag("filmsec:halation", useUnmergedTree = true).getUnclippedBoundsInRoot().left)
        tap("filmsec:stock")
        // the paper is chosen from a list on its row
        tapIn("film:print"); has("film:print:menu"); shot("7b_film_papper")
        val paper = se.gendut.klipp.engine.Spektra.printsFor(adjusted.film).first { it.id != adjusted.print }.id
        rule.onNodeWithTag("film:print:$paper").performScrollTo().performClick()
        awaitFilm { it.print == paper }
        assertEquals(adjusted.couplers, gs.of(1).nodes[0].film!!.couplers, 0f)
        for (k in listOf("camera", "negative", "halation", "grain", "print", "scanner")) { tap("filmsec:$k"); shot("7c_film_$k") }
        // the film switched off (here: the node loses its film, as when another clip is chosen): the switch's knob springs
        // back past its end – frame by frame, nothing may go under zero (a negative padding stopped the app)
        gs.set(1, gs.of(1).let { g -> g.copy(nodes = g.nodes.map { it.copy(film = null) }) })
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(1000)
        has("film:on")
        gs.set(1, gs.of(1).let { g -> g.copy(nodes = g.nodes.map { it.copy(film = se.gendut.klipp.engine.Film()) }) })
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(1000)
        has("film:off")
    }
    /**
     * A low panel (a small phone: the OnePlus, 360 × 792 dp). The hue curves' field keeps to the room over the dock – it
     * was as high as its width asked, went on under the dock and made the tool scroll – and a part chosen while it lies
     * beyond the row's end comes into the row whole.
     */
    @Config(sdk = [35], qualifiers = "sv-w360dp-h740dp-xxhdpi")
    @Test fun aLowPanelKeepsTheHueCurveOverTheDockAndTheChosenPartInItsRow() {
        val gs = screen()
        tap("editor:Kurvor"); tap("curveMode:1")
        val dock = rule.onNodeWithTag("colorDock").getUnclippedBoundsInRoot()
        val field = rule.onNodeWithTag("hslCurve").getUnclippedBoundsInRoot()
        assertTrue("the field ends over the dock (${field.bottom} ≤ ${dock.top})", field.bottom <= dock.top)
        shot("low_hue")
        // the last part, chosen from outside the row (as the state brings it back): whole before the reset button
        rule.runOnIdle { gs.parts[1] = 6 }
        rule.waitForIdle(); rule.mainClock.advanceTimeBy(800)
        val pill = rule.onNodeWithTag("curveMode:5").getUnclippedBoundsInRoot()
        val reset = rule.onNodeWithTag("curves:reset").getUnclippedBoundsInRoot()
        assertTrue("the chosen part lies whole in its row (${pill.left}–${pill.right}, reset at ${reset.left})", pill.right <= reset.left && pill.left >= 76.dp)
        shot("low_part")
    }
}
