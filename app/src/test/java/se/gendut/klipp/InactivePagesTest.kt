package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * A 640×320 dp phone on its side, as on the AVD: the pages have the right column, and the one before the shown page lies
 * out of sight over the left one. It took the top bar's taps there: on Färg, Ljud added a marker, and the projects and
 * Redigera did nothing. The taps here go through the screen at the button's place, as a finger's do.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w640dp-h320dp-land-xhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class InactivePagesTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }
    private var fontScale by mutableFloatStateOf(1f)

    private fun show(scale: Float) {
        fontScale = scale
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                KlippTheme { KlippApp(film.state, app.ui, film.controller) }
            }
        }
        app.settle()
    }

    private fun pick(page: Int, from: String) {
        app.click("modeTab:$page")
        assertEquals("$from: to page $page", page.toFloat(), app.ui.page.value, 0.01f)
        nothingElse("$from: to page $page")
    }

    /** No button of a page out of sight was pressed. */
    private fun nothingElse(what: String) {
        assertTrue("$what: no marker", film.seq.markers.isEmpty())
        assertEquals("$what: no edit", 0, film.steps)
        assertFalse("$what: no settings", app.shown("set:cat:timeline"))
    }

    private fun theTopBarWorksOnEveryPage(scale: Float) {
        film.openFilm()
        show(scale)
        // (every way between two pages, both directions)
        for ((from, to) in listOf(0 to 1, 1 to 2, 2 to 1, 1 to 0, 0 to 2, 2 to 0)) pick(to, "text at $scale, page $from")
        for (page in listOf(1, 2)) {
            pick(page, "text at $scale")
            app.click("projects:open")
            assertTrue("text at $scale: the projects from page $page", app.shown("projects"))
            app.back()
            rule.mainClock.advanceTimeBy(1000)
            app.settle()
            rule.waitUntil(10_000) { !app.shown("projects") }
            nothingElse("text at $scale: the projects from page $page")
        }
    }

    @Test fun theTopBarWorksOnEveryPage() = theTopBarWorksOnEveryPage(1f)

    @Test fun theTopBarWorksOnEveryPageWithDoubleText() = theTopBarWorksOnEveryPage(2f)

    /** While the pages still slide the bar is the bar's too: the page on its way out passes under it. */
    @Test fun theTopBarWorksWhileThePagesSlide() {
        film.openFilm()
        show(2f)
        pick(1, "at rest")
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("modeTab:2").performClick()
        rule.k75Step(96)
        assertTrue("on the way: ${app.ui.page.value}", app.ui.page.value > 1.01f && app.ui.page.value < 1.99f)
        rule.onNodeWithTag("modeTab:0").performClick()
        rule.k75Step(32)
        assertEquals("turned around", 0f, app.ui.page.targetValue, 0f)
        rule.mainClock.autoAdvance = true
        app.settle()
        assertEquals(0f, app.ui.page.value, 0.01f)
        nothingElse("turned around")
    }

    /** The page that is shown takes its own taps, also after it has been away. */
    @Test fun theShownPageStillTakesItsTaps() {
        film.openFilm()
        show(1f)
        rule.runOnUiThread { film.state.playhead = 1f }
        app.settle()
        pick(1, "edit")
        pick(0, "color")
        app.click("marker:add")
        assertEquals(1, film.seq.markers.size)
    }

    /** The color page's tools stand over a picture; without one the monitor is its import button's alone. */
    @Test fun theEmptyMonitorHasItsButtonAloneOnTheColorPage() {
        film.k75Open("new") { it.put("media", JSONArray()); it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }
        show(2f)
        app.click("modeTab:1")
        for (tag in listOf("colorCompare", "scopes", "colorFullscreen")) assertFalse("$tag over the import button", app.shown(tag))
        rule.onNodeWithText(film.context.getString(R.string.realmode_import_video)).performClick()
        app.settle()
        assertTrue("the import button opens the picker", app.shown("videoPicker"))
    }

    @Test fun thePictureKeepsItsToolsOnTheColorPage() {
        film.openFilm()
        show(1f)
        pick(1, "edit")
        for (tag in listOf("colorCompare", "scopes", "colorFullscreen")) assertTrue(tag, app.shown(tag))
    }
}
