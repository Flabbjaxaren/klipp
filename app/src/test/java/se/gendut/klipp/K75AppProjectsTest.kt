package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ProjectFit
import se.gendut.klipp.engine.RenderCache

/** The projects page and the project's settings as the app opens them, over the real controller and its files. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K75AppProjectsTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open() {
        film.openFilm()
        app.show(film.state)
    }

    private fun projects() {
        app.click("projects:open")
        assertTrue(app.shown("projects"))
        app.await("projectMenu:film")
    }

    /** The page has slid out. */
    private fun gone(tag: String) {
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown(tag))
    }

    /** The open project's menu, and [row] in it. */
    private fun menu(id: String, row: Int) {
        rule.onNodeWithTag("projectMenu:$id").performScrollTo()
        app.click("projectMenu:$id")
        rule.onNodeWithText(Str.t(row)).performScrollTo().performClick()
        app.settle()
    }

    private fun settings() {
        app.click("modes:menu")
        app.click("projectTitle")
        assertTrue(app.shown("applySettings"))
    }

    @Test fun anotherProjectOpensFromThePage() {
        film.write("second", "Andra") { it.getJSONObject("sequence").put("width", 1080).put("height", 1920) }
        open()
        projects()
        app.await("projectMenu:second")
        menu("second", R.string.projectsscreen_open)
        assertEquals("second", film.controller.currentId)
        assertEquals("Andra", film.controller.currentName)
        assertEquals(1080 to 1920, film.seq.width to film.seq.height)
        gone("projects")
    }

    @Test fun backClosesThePageWithoutLeaving() {
        open()
        projects()
        app.back()
        gone("projects")
        assertFalse(rule.activity.isFinishing)
        assertEquals("film", film.controller.currentId)
    }

    @Test fun duplicateMakesAProjectOfItsOwn() {
        open()
        projects()
        val before = film.controller.listProjects().map { it.id }.toSet()
        menu("film", R.string.projectsscreen_duplicate)
        val made = film.controller.listProjects().map { it.id }.toSet() - before
        assertEquals(1, made.size)
        assertTrue(film.project(made.single()).exists())
        assertTrue(film.project("film").exists())
    }

    @Test fun deleteAsksFirst() {
        film.write("second", "Andra")
        open()
        projects()
        app.await("projectMenu:second")
        menu("second", R.string.projectsscreen_delete)
        rule.onNodeWithText(Str.t(R.string.projectsscreen_cancel)).performClick()
        app.settle()
        assertTrue("called off", film.project("second").exists())
        menu("second", R.string.projectsscreen_delete)
        rule.onNodeWithText(Str.t(R.string.projectsscreen_delete)).performClick()
        app.settle()
        assertTrue(film.controller.listProjects().none { it.id == "second" })
        assertTrue(film.controller.listProjects().any { it.id == "film" })
    }

    @Test fun aNewProjectLeavesTheOldOneSaved() {
        open()
        film.run { addMarker(1f) }
        projects()
        app.click("newProject")
        app.reach("fmtSimple:1")
        app.click("create")
        assertNotEquals("film", film.controller.currentId)
        assertEquals("nothing on the new timeline", 0, film.state.clips.size)
        assertTrue("the marker went to disk first", film.project("film").readText().contains("\"markers\":[{"))
        gone("projects")
    }

    @Test fun theAppsSettingsOpenOverThePage() {
        open()
        projects()
        app.rule.onNodeWithTag("projects").assertExists()
        app.back()
        gone("projects")
        app.click("appSettings")
        assertTrue(app.shown("settings"))
        app.click("set:cat:timeline")
        app.back()
        assertTrue("a page back, not out", app.shown("set:cat:timeline"))
        app.back()
        gone("settings")
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun aNewFormatIsOneStepAndUndoTakesItBack() {
        open()
        settings()
        app.choose("fmt", "Stående")
        app.click("applySettings")
        assertFalse(app.shown("applySettings"))
        assertTrue("a portrait frame: ${film.seq.width}x${film.seq.height}", film.seq.height > film.seq.width)
        assertEquals(1, film.engine.calls("sequence.settings").size)
        film.run { undo() }
        assertEquals(1280 to 720, film.seq.width to film.seq.height)
    }

    @Test fun savingUnchangedSettingsMakesNoEdit() {
        open()
        settings()
        app.click("applySettings")
        assertTrue(film.engine.calls("sequence.settings").isEmpty())
        assertEquals(0, film.steps)
        assertEquals("Filmen", film.controller.currentName)
    }

    /** A size New project wouldn't take: a new name makes no edit, and a new rate is sent with the size as it is. */
    @Test fun aNewNameOrRateKeepsAnUnusualSize() {
        film.write("odd", "Udda") { it.getJSONObject("sequence").put("width", 9001).put("height", 5063) }
        film.run { openProject("odd") }
        app.show(film.state)
        assertEquals(9001 to 5063, film.seq.width to film.seq.height)
        settings()
        rule.onNode(hasSetTextAction() and hasText("Udda")).performTextReplacement("Nytt")
        app.click("applySettings")
        assertEquals("Nytt", film.controller.currentName)
        assertTrue(film.engine.calls("sequence.settings").isEmpty())
        assertEquals(9001 to 5063, film.seq.width to film.seq.height)
        settings()
        app.choose("fps", "50")
        app.click("applySettings")
        assertEquals(50.0, film.controller.snapshot.fps, 0.0)
        assertEquals(9001 to 5063, film.seq.width to film.seq.height)
    }

    @Test fun fillIsKeptAsTheProjectsSetting() {
        open()
        settings()
        rule.onNodeWithTag("fmtFit").performScrollTo()
        app.reach("fmtFill")
        app.click("applySettings")
        assertTrue(ProjectFit.fill)
        settings()
        app.reach("fmtFit")
        app.click("applySettings")
        assertFalse(ProjectFit.fill)
    }

    @Test fun cancelledSettingsChangeNothing() {
        open()
        settings()
        app.reach("fmtFill")
        app.choose("fps", "50")
        rule.onNodeWithText(Str.t(R.string.projectsscreen_cancel)).performClick()
        app.settle()
        assertFalse(app.shown("applySettings"))
        assertFalse(ProjectFit.fill)
        assertEquals(25.0, film.controller.snapshot.fps, 0.0)
    }

    @Test fun theSettingsRowsLeadToRenderingAndTheAppsSettings() {
        open()
        RenderCache.halted = true
        settings()
        app.reach("preset:" + Str.t(R.string.app_render_timeline))
        assertFalse(app.shown("applySettings"))
        assertFalse("rendering was asked for", RenderCache.halted)
        settings()
        app.reach("preset:" + Str.t(R.string.app_app_settings))
        assertFalse(app.shown("applySettings"))
        assertTrue(app.shown("settings"))
        assertTrue(app.shown("set:cat:appearance"))
    }

    private fun second() = film.write("second", "Andra")

    private fun switchTo(id: String) {
        film.run { openProject(id) }
        app.settle()
        assertEquals(id, film.controller.currentId)
    }

    @Test fun switchClosesSettings() {
        second(); open(); settings()
        app.reach("fmtFill")
        switchTo("second")
        assertFalse(app.shown("applySettings"))
        assertFalse(ProjectFit.fill)
    }

    @Test fun applyDuringSwitchWritesNothing() {
        second(); open(); settings()
        app.reach("fmtFill")
        val apply = rule.onNodeWithTag("applySettings").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        rule.runOnUiThread {
            film.controller.openProject("second")
            apply() // switching != 0
        }
        app.settle()
        assertEquals("second", film.controller.currentId)
        assertFalse(ProjectFit.fill)
        switchTo("film")
        assertFalse(ProjectFit.fill) // inget sparades i A
    }

    @Test fun settingsWorkAfterSwitch() {
        second(); open()
        settings()
        rule.onNodeWithText(Str.t(R.string.projectsscreen_cancel)).performClick()
        app.settle()
        switchTo("second")
        settings()
        app.reach("fmtFill")
        app.click("applySettings")
        assertTrue(ProjectFit.fill)
    }

    @Test fun reopeningSameProjectKeepsDialog() {
        open(); settings()
        switchTo("film")
        assertTrue(app.shown("applySettings"))
    }

    @Test fun lateApplyBeforeRecompositionCannotChangeTheNewFilm() {
        second(); open(); settings()
        app.reach("fmtFill")
        val apply = rule.onNodeWithTag("applySettings").fetchSemanticsNode()
            .config[SemanticsActions.OnClick].action!!
        rule.runOnUiThread {
            film.run { openProject("second") }
            assertEquals("second", film.controller.currentId)
            assertEquals(0, film.controller.switching)
            apply() // still attached until the next composition
        }
        app.settle()
        assertFalse(app.shown("applySettings"))
        settings()
        assertTrue(app.shown("applySettings"))
        assertEquals("Andra", film.controller.currentName)
        assertFalse(ProjectFit.fill)
    }
}
