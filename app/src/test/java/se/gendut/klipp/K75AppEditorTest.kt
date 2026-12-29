package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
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
import se.gendut.klipp.engine.ProRes

/** The editor's screen over the real controller: what a press asks for is in the project, and its answer on the screen. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K75AppEditorTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open() {
        film.openFilm()
        app.show(film.state)
        assertEquals("Filmen", film.controller.currentName)
    }

    @Test fun theMarkerButtonAddsAndRemovesInTheProject() {
        open()
        rule.runOnUiThread { film.state.playhead = 1f }
        app.settle()
        app.click("marker:add")
        assertEquals(1.0, film.seq.markers.single().time, 1e-6)
        assertEquals(Str.t(R.string.app_marker_at, formatTc(1f)), app.said.last())
        // on the marker the same button takes it away
        app.click("marker:add")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_marker_removed), app.said.last())
    }

    @Test fun allMarkersGoInOneStepThatUndoBringsBack() {
        open()
        film.run { addMarker(1f) }
        film.run { addMarker(3f) }
        app.settle()
        app.click("modes:menu")
        app.click("markers:clear")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_markers_removed), app.said.last())
        rule.onNodeWithTag("redo").assertIsNotEnabled()
        app.click("undo")
        assertEquals(listOf(1.0, 3.0), film.seq.markers.map { it.time }.sorted())
        assertEquals(Str.t(R.string.app_undone), app.said.last())
        rule.onNodeWithTag("redo").assertIsEnabled()
        app.click("redo")
        assertTrue(film.seq.markers.isEmpty())
        assertEquals(Str.t(R.string.app_redone), app.said.last())
    }

    @Test fun aProjectWithoutMarkersOffersNoRemoval() {
        open()
        app.click("modes:menu")
        assertFalse(app.shown("markers:clear"))
        assertTrue(app.shown("projectTitle"))
        rule.onNodeWithTag("undo").assertIsNotEnabled()
    }

    @Test fun linkedSelectionIsTheProjectsOwn() {
        open()
        rule.onNodeWithTag("mode:link").assertIsSelected()
        app.click("mode:link")
        assertFalse(film.engine.calls("sequence.linkedSelection").last().getBoolean("on"))
        assertFalse(film.state.linkedSelection)
        rule.onNodeWithTag("mode:link").assertIsNotSelected()
        assertEquals(Str.t(R.string.app_linked_off), app.said.last())
        app.click("mode:link")
        assertTrue(film.state.linkedSelection)
        assertEquals(Str.t(R.string.app_linked_on), app.said.last())
    }

    @Test fun theMenusOwnModesChangeTheTimelineOnly() {
        open()
        app.click("modes:menu")
        app.click("mode:center")
        app.click("mode:vol")
        assertTrue(film.state.centerPlayhead)
        assertTrue(film.state.volLines)
        app.click("mode:vol")
        assertFalse(film.state.volLines)
        assertEquals("no edit was made", 0, film.steps)
    }

    @Test fun theToolMenuShowsTheToolPicked() {
        open()
        app.click("tool:menu")
        app.click("tool:RAZOR")
        assertFalse("the menu closed", app.shown("tool:RAZOR"))
        rule.runOnUiThread { film.state.magnetic = true }
        app.settle()
        app.click("tool:menu")
        // the magnetic timeline has Position in Ripple's place
        assertTrue(app.shown("tool:POSITION"))
        assertFalse(app.shown("tool:RIPPLE"))
        app.click("tool:POSITION")
        assertTrue(film.state.positionMode)
        rule.runOnUiThread { film.state.magnetic = false }
        app.settle()
        assertFalse(film.state.positionMode)
    }

    @Test fun theWorkspacesOpenAndBackComesHome() {
        open()
        for (page in listOf(1, 2)) {
            app.click("modeTab:$page")
            rule.mainClock.advanceTimeBy(1000)
            app.settle()
            assertEquals(page.toFloat(), app.ui.page.targetValue, 0f)
            rule.onNodeWithTag("modeTab:$page").assertIsSelected()
            app.back()
            rule.mainClock.advanceTimeBy(1000)
            app.settle()
            assertEquals(0f, app.ui.page.targetValue, 0f)
            assertFalse(rule.activity.isFinishing)
        }
        assertEquals("looking at the pages changed nothing", 0, film.steps)
    }

    @Test fun missingMediaIsNamedInsteadOfOpened() {
        open()
        app.click("add:media")
        assertTrue(app.shown("mediaSheet"))
        rule.onNode(hasText("beach.mp4") and hasAnyAncestor(hasTestTag("mediaGrid")), useUnmergedTree = true).performClick()
        app.settle()
        assertEquals(Str.t(R.string.app_source_still_converting, "beach.mp4"), app.said.last())
        assertTrue("the panel stays", app.shown("mediaSheet"))
        app.back()
        assertFalse(app.shown("mediaSheet"))
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun aProjectWithoutMediaGoesStraightToThePicker() {
        app.show(film.state)
        assertNull(film.controller.snapshot.sequence)
        app.click("add:media")
        assertTrue(app.shown("videoPicker"))
        assertFalse(app.shown("mediaSheet"))
        app.back()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown("videoPicker"))
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun aClipOpenedInItsPanelClosesTheAddSheet() {
        open()
        app.click("add:title")
        assertTrue(app.shown("titleSheet"))
        rule.runOnUiThread { film.state.selected = 100L; film.state.inspecting = true }
        app.settle()
        rule.mainClock.advanceTimeBy(1000)
        app.settle()
        assertFalse(app.shown("titleSheet"))
        // back closes the panel and leaves the clip selected, then lets go of it
        app.back()
        assertFalse(film.state.inspecting)
        assertEquals(100L, film.state.selected)
        app.back()
        assertNull(film.state.selected)
        assertFalse(rule.activity.isFinishing)
    }

    @Test fun selectingAClipLetsGoOfTheCaption() {
        open()
        rule.runOnUiThread { film.state.selectedCaption = 400L }
        app.settle()
        assertEquals(400L, film.state.selectedCaption)
        rule.runOnUiThread { film.state.selected = 101L }
        app.settle()
        assertNull(film.state.selectedCaption)
        rule.runOnUiThread { film.state.inspecting = true }
        app.settle()
        rule.runOnUiThread { film.state.selected = null }
        app.settle()
        assertFalse("nothing selected: no panel", film.state.inspecting)
    }

    @Test fun aFailedSaveIsSaidUntilTryAgainWorks() {
        open()
        film.engine.refuse("file.save", "No space left on device")
        film.run { addMarker(1f) }
        film.advance(60_000)
        app.settle()
        assertTrue(film.controller.saveProblem != null)
        assertTrue(app.shown("saveProblem"))
        // still full: the banner stays
        app.click("saveProblem:retry")
        assertTrue(app.shown("saveProblem"))
        film.engine.accept()
        app.click("saveProblem:retry")
        assertNull(film.controller.saveProblem)
        assertFalse(app.shown("saveProblem"))
        assertTrue("the marker is on disk", film.project("film").readText().contains("\"markers\":[{"))
    }

    @Test fun anApvFileIsAskedAboutAndCanBeSkipped() {
        open()
        val uri = android.net.Uri.parse("file:///nowhere/camera.apv")
        rule.runOnUiThread { ProRes.askApv(listOf(uri)) { "camera.apv" } }
        app.settle()
        try {
            assertTrue(app.shown("apvCopy"))
            app.click("apvSkip")
            assertTrue(ProRes.apvAsk.isEmpty())
            assertFalse(app.shown("apvCopy"))
        } finally {
            ProRes.apvAsk.clear()
        }
    }

    @Test fun simpleModeShowsTheProjectsNameAndKeepsTheFilm() {
        AppPrefs.setExperimental(film.context, true)
        open()
        val before = film.seq
        app.click("modes:menu")
        app.click("mode:simple")
        assertTrue(film.state.simple)
        assertTrue(AppPrefs.simpleMode(film.context))
        assertEquals(Str.t(R.string.simple_mode_on), app.said.last())
        assertTrue(app.shown("simpleTop"))
        assertFalse(app.shown("modeTab:1"))
        app.click("simple:end")
        assertEquals(film.state.projectEnd, film.state.playhead, 1e-3f)
        app.click("simple:start")
        assertEquals(0f, film.state.playhead, 0f)
        app.click("add:filter")
        assertTrue(app.shown("simpleFilter"))
        assertEquals(before, film.seq)
    }
}
