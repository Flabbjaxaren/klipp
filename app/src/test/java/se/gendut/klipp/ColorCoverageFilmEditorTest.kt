package se.gendut.klipp

import android.os.Looper
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.Spektra
import java.io.File

/**
 * What each control of the film panel does to the film: exactly its own setting, in the control's own steps, and nothing
 * else. The player gets a change at once ([FilmEditor]'s onLive); the grade gets it when its tables are made.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ColorCoverageFilmEditorTest {
    companion object {
        @BeforeClass @JvmStatic fun data() {
            Spektra.open = { File("src/main/assets/spektrafilm/$it").inputStream() }
        }
    }

    @get:Rule val rule = createComposeRule()

    private val live = mutableListOf<GradeNode>()
    private val saved = mutableListOf<GradeNode>()
    private var node by mutableStateOf(GradeNode(1, "A"))

    /**
     * The open part outlives the panel (one for the whole app): back to the first, or the next test class starts in
     * this one's. The rule is outside this, so the panel is still there, after a failure too. Nothing to press when the
     * panel was never shown or its film is off.
     */
    @After fun backToTheFirstPart() {
        val there = rule.onAllNodesWithTag("filmsec:stock").fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()
        if (!there) return
        tap("filmsec:stock")
        rule.onNodeWithTag("film:stock").assertExists() // (it did open)
    }

    /** The panel on [n]; the node stays as it is unless a test puts a change in it. */
    private fun show(n: GradeNode, log: OpenDrt.Input? = null) {
        node = n
        rule.setContent {
            KlippTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    FilmEditor(node, onCommit = { saved += it }, onLive = { live += it }, logHint = log)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }

    private fun open(film: Film, tab: String) { show(GradeNode(1, "A", film = film)); tap("filmsec:$tab") }

    /**
     * The slider [tag] drawn to [to]: the film is [want], and so is everything else in the node. The finger is held still
     * before it is lifted: what the drag showed is not taken for what letting go saved.
     */
    private fun slide(tag: String, to: Float, want: Film) {
        val expected = node.copy(film = want)
        val bar = rule.onNodeWithTag("prop:$tag").performScrollTo()
        rule.waitForIdle()
        val before = live.size
        // (the same way as dragAlong)
        val from = if (to < 0.5f) 0.95f else 0.05f
        bar.performTouchInput {
            down(Offset(width * from, height / 2f))
            moveTo(Offset(width * (from + to) / 2f, height / 2f))
            moveTo(Offset(width * to, height / 2f))
        }
        rule.waitForIdle()
        val dragged = live.size
        assertTrue("$tag: shown while dragging", dragged > before)
        assertTrue("$tag: saved before it was let go", saved.none { it == expected })
        bar.performTouchInput { up() }
        rule.waitForIdle()
        assertTrue("$tag: nothing came when it was let go", live.size > dragged)
        assertEquals(tag, expected, live.last())
        // the grade gets it too, once its tables are made
        val end = System.nanoTime() + 30_000_000_000L
        while (saved.lastOrNull() != expected && System.nanoTime() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            rule.waitForIdle()
            Thread.sleep(5)
        }
        assertEquals("$tag: saved", expected, saved.lastOrNull())
    }

    private fun choose(tag: String, want: Film) { tap(tag); assertEquals(tag, node.copy(film = want), live.last()) }

    /** A choice in a dropdown: its row, then the entry. */
    private fun pick(menu: String, key: String, want: Film) { tap(menu); choose("$menu:$key", want) }

    /** A card in a strip that scrolls sideways. */
    private fun card(strip: String, key: String, want: Film) {
        rule.onNodeWithTag(strip).performScrollTo().performScrollToNode(hasTestTag("$strip:$key"))
        rule.waitForIdle()
        rule.onNodeWithTag("$strip:$key").performClick()
        rule.waitForIdle()
        assertEquals("$strip:$key", node.copy(film = want), live.last())
    }

    @Test fun cameraSetsLensFormatAndFilter() {
        val f = Film(diffusion = "pro_mist")
        open(f, "camera")
        slide("filmLens", 0.5f, f.copy(lensBlur = 30f))
        card("film:format", "f12.5", f.copy(format = 12.5f))
        card("film:diffusion", "cinebloom", f.copy(diffusion = "cinebloom"))
        card("film:diffusion", "none", f.copy(diffusion = null))
        card("film:diffStrength", "s2.0", f.copy(diffusionStrength = 2f))
    }

    @Test fun negativeSetsGammaAndCouplers() {
        val f = Film()
        open(f, "negative")
        slide("filmGamma", 0.8f, f.copy(gamma = 1.3f))
        slide("filmDir", 0.25f, f.copy(couplers = 0.25f))
    }

    @Test fun halationSetsAmountsSizesAndTheBoost() {
        val f = Film(boostEv = 2f)
        open(f, "halation")
        slide("filmHal", 0.2f, f.copy(halation = 6f))
        slide("filmHalSize", 0.4f, f.copy(halationSize = 2.55f))
        slide("filmScatter", 0.75f, f.copy(scatter = 1.5f))
        slide("filmScatterSize", 0.4f, f.copy(scatterSize = 1.75f))
        slide("filmBoost", 0.5f, f.copy(boostEv = 6f))
        slide("filmProtect", 0.75f, f.copy(protectEv = 6f))
        slide("filmBoostRange", 0.8f, f.copy(boostRange = 0.8f))
        // without a boost there is nothing to protect from it
        node = node.copy(film = Film())
        rule.waitForIdle()
        rule.onNodeWithTag("prop:filmProtect").assertDoesNotExist()
        rule.onNodeWithTag("prop:filmBoostRange").assertDoesNotExist()
        rule.onNodeWithTag("prop:filmBoost").assertExists()
    }

    @Test fun grainSetsItsSizeAmountAndColor() {
        val f = Film()
        open(f, "grain")
        slide("filmGrain", 0.6f, f.copy(grainSize = 2.5f))
        slide("filmGrainBlur", 0.5f, f.copy(grainBlur = 1.5f))
        slide("filmGrainAmount", 0.5f, f.copy(grainAmount = 4f))
        slide("filmClouds", 0.5f, f.copy(grainClouds = 1.5f))
        slide("filmGrainColor", 0.3f, f.copy(grainColor = 0.3f))
        choose("film:grainLayers", f.copy(grainLayers = false))
        choose("film:grain", f.copy(grain = false))
        // switched off: its controls go, the switch stays
        node = node.copy(film = f.copy(grain = false))
        rule.waitForIdle()
        rule.onNodeWithTag("prop:filmGrain").assertDoesNotExist()
        rule.onNodeWithTag("film:grainLayers").assertDoesNotExist()
        choose("film:grain", f)
    }

    @Test fun printSetsExposureFiltersAndPaper() {
        val f = Film(enlargerDiffusion = "glimmerglass")
        open(f, "print")
        // (one stop up is twice the light)
        slide("filmPrint", 0.75f, f.copy(printExposure = 2f))
        slide("filmY", 0.25f, f.copy(yShift = -50f))
        slide("filmM", 0.9f, f.copy(mShift = 80f))
        slide("filmPrintGamma", 0.4f, f.copy(printGamma = 1.1f))
        slide("filmGlare", 0.2f, f.copy(glarePercent = 0.2f))
        slide("filmGlareRough", 0.3f, f.copy(glareRoughness = 0.3f))
        choose("film:lab", f.copy(labComp = false))
        choose("film:glare", f.copy(glare = false))
        pick("film:enlargerDiffusion", "pro_mist", f.copy(enlargerDiffusion = "pro_mist"))
        pick("film:enlargerDiffusion", "none", f.copy(enlargerDiffusion = null))
        pick("film:enlargerStrength", "e1.0", f.copy(enlargerDiffusionStrength = 1f))
    }

    @Test fun scannerAndExposure() {
        val f = Film()
        open(f, "scanner")
        slide("filmScanBlur", 0.5f, f.copy(scanBlur = 1.5f))
        slide("filmSharp", 0.25f, f.copy(sharpen = 0.5f))
        // the exposure is there whatever part is open
        slide("filmEv", 0.75f, f.copy(ev = 1.5f))
    }

    /** Another stock brings its own paper; a slide film is scanned, not printed. */
    @Test fun aStockBringsItsOwnPaper() {
        val f = Film(ev = 0.5f, grainAmount = 2f)
        open(f, "stock")
        val cine = Spektra.index.films.first { it.type != "positive" && it.targetPrint != null && it.targetPrint != f.print }
        card("film:stock", cine.id, f.copy(film = cine.id, print = cine.targetPrint))
        card("film:stock", "fujifilm_velvia_100", f.copy(film = "fujifilm_velvia_100", print = null))
        val paper = Spektra.printsFor(f.film).first { it.id != f.print }
        pick("film:print", paper.id, f.copy(print = paper.id))
        pick("film:input", OpenDrt.Input.VLOG.key, f.copy(input = OpenDrt.Input.VLOG.key))
    }

    /** The defaults button takes back the settings, not the choices of film, paper, input and display. */
    @Test fun defaultsKeepTheFilmPaperInputAndDisplay() {
        val chosen = Film(film = "kodak_vision3_500t", print = "kodak_2383", input = OpenDrt.Input.VLOG.key, display = 1)
        open(chosen.copy(ev = 1f, halation = 4f, grainAmount = 3f, diffusion = "pro_mist", glare = false), "stock")
        choose("film:defaults", chosen)
    }

    /** Effects only keeps the picture's own colors: what sets the film's colors isn't offered. */
    @Test fun effectsOnlyOffersNoColorControls() {
        val f = Film(effectsOnly = true)
        open(f, "stock")
        for (t in listOf("filmsec:negative", "film:print", "prop:filmEv")) rule.onNodeWithTag(t).assertDoesNotExist()
        tap("filmsec:print")
        for (t in listOf("film:lab", "prop:filmPrint", "prop:filmY", "prop:filmM", "prop:filmPrintGamma")) rule.onNodeWithTag(t).assertDoesNotExist()
        for (t in listOf("film:enlargerDiffusion", "film:glare")) rule.onNodeWithTag(t).assertExists()
        tap("filmsec:stock")
        rule.onNodeWithText(RuntimeEnvironment.getApplication().getString(R.string.colortools_film_mode_full)).performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(f.copy(effectsOnly = false), live.last().film)
    }

    @Test fun offKeepsTheSettingsAndOnBringsThemBack() {
        val f = Film(film = "kodak_ektar_100", ev = 0.7f, grainAmount = 2f)
        show(GradeNode(1, "A", sat = 1.2f, film = f))
        tap("film:off")
        val off = live.last()
        assertNull(off.film)
        assertEquals("kept for later", f, off.filmOff)
        assertEquals("the node's other settings stay", 1.2f, off.sat, 0f)
        node = off
        rule.waitForIdle()
        rule.onNodeWithTag("filmsec:stock").assertDoesNotExist()
        tap("film:on")
        assertEquals(f, live.last().film)
        assertNull(live.last().filmOff)
    }

    /** Turned on for the first time, the film reads the log curve the camera says it recorded; it can be taken later too. */
    @Test fun theCamerasLogCurveIsTheInput() {
        show(GradeNode(1), log = OpenDrt.Input.VLOG)
        rule.onNodeWithTag("logHint:use").assertDoesNotExist() // (nothing to change yet)
        tap("film:on")
        assertEquals(Film(input = OpenDrt.Input.VLOG.key), live.last().film)
        node = GradeNode(1, film = Film())
        rule.waitForIdle()
        tap("filmsec:stock")
        choose("logHint:use", Film(input = OpenDrt.Input.VLOG.key))
        node = GradeNode(1, film = Film(input = OpenDrt.Input.VLOG.key))
        rule.waitForIdle()
        rule.onNodeWithTag("logHint:use").assertDoesNotExist()
    }

    /** Two changes close together: the later one is what the grade ends up with, and the panel stops saying it computes. */
    @Test fun theLatestChangeIsSaved() {
        val f = Film()
        open(f, "scanner")
        rule.onNodeWithTag("prop:filmSharp").performScrollTo().dragAlong(0.25f)
        val first = org.robolectric.util.ReflectionHelpers.getStaticField<Array<kotlinx.coroutines.Job?>>(
            Class.forName("se.gendut.klipp.FilmBake"), "pending"
        )[0]!!
        rule.onNodeWithTag("prop:filmSharp").performScrollTo().dragAlong(0.75f)
        val want = f.copy(sharpen = 1.5f)
        assertNotEquals(want, node.film)
        rule.waitUntil(30_000) { shadowOf(Looper.getMainLooper()).idle(); first.isCompleted && saved.any { it.film == want } }
        rule.waitForIdle()
        assertEquals("nothing older after it", want, saved.last().film)
        rule.onNodeWithTag("film:baking").assertDoesNotExist()
    }
}
