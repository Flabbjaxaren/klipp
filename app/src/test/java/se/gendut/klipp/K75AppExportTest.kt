package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import org.json.JSONObject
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
import se.gendut.klipp.engine.ExportJobs
import se.gendut.klipp.engine.ExportSettings

/**
 * Export from the editor over the real controller, up to the job handed to the service (which is never started here).
 * Sound only: Robolectric has no video encoders. (Default size: text fields in dialogs hang on larger screens there.)
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class, K75SurfaceViewShadow::class])
class K75AppExportTest {
    @get:Rule(order = 0) val globals = K75AppGlobals()
    @get:Rule(order = 1) val film = ProjectCoverageFixture()
    @get:Rule(order = 2) val rule = createAndroidComposeRule<ComponentActivity>()

    private val app by lazy { K75AppRig(rule, { rule.activity }, film) }

    private fun open(change: (JSONObject) -> Unit = {}) {
        AppPrefs.setNotifyAsked(film.context)
        film.write("film", "Filmen", change = change)
        film.run { openProject("film") }
        app.show(film.state)
        assertTrue("the film is open: ${film.messages}", film.controller.snapshot.sequence != null)
    }

    /** The export's progress never stands still: the clock is moved by hand while one is on the screen. */
    private fun handClock(ms: Long = 600) {
        rule.mainClock.autoAdvance = false
        // (what the press or the job changed is given to the composition first: the paused clock doesn't do it)
        rule.k75Step(ms)
    }

    /** A button in the refused start's dialog, by its own click action: the dialog is a window of its own over a small screen. */
    private fun press(tag: String) {
        rule.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test fun anEmptyProjectHasNothingToExport() {
        AppPrefs.setNotifyAsked(film.context)
        app.show(film.state)
        app.click("export")
        assertEquals(Str.t(R.string.app_timeline_empty), app.said.last())
        assertFalse(app.shown("exportDialog"))
        assertTrue(globals.asked.isEmpty())
    }

    @Test fun cancelLeavesTheDialogWithNothingStarted() {
        open()
        app.click("export")
        assertTrue(app.shown("exportDialog"))
        rule.onNodeWithTag("exp:video").assertIsSelected()
        rule.onNodeWithText(Str.t(R.string.app_cancel)).performClick()
        app.settle()
        assertFalse(app.shown("exportDialog"))
        assertTrue(globals.asked.isEmpty())
        assertNull(ExportJobs.status)
    }

    @Test fun missingFilesStopTheExportByName() {
        open { c -> c.getJSONArray("media").let { m -> for (i in 0 until m.length()) m.getJSONObject(i).put("offline", true) } }
        app.click("export")
        app.reach("exp:soundOnly")
        app.click("exp:go")
        assertEquals(Str.t(R.string.app_export_missing_media, "beach.mp4, forest.mp4"), app.said.last())
        assertTrue(globals.asked.isEmpty())
        assertNull(ExportJobs.status)
        // the choice is kept for the project all the same
        assertTrue(ExportSettings.load(film.context, "film").soundOnly)
    }

    @Test fun aRefusedStartIsOfferedAgainAndTheNextOneCanBeCancelled() {
        open()
        app.click("export")
        app.reach("exp:soundOnly")
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("exp:go").performClick()
        handClock()
        assertEquals(1, globals.asked.size)
        assertEquals(ExportJobs.Phase.STARTING, ExportJobs.status?.phase)
        // (the job tells its sound format only once the file is saved: here the project's own choice)
        assertTrue("a sound file", ExportSettings.load(film.context, "film").soundOnly)
        // Android refused the service: nothing was made, and it can be tried again
        rule.runOnUiThread { ExportJobs.denied(globals.asked.last(), IllegalStateException("not allowed")) }
        handClock(1500)
        assertTrue(app.shown("exportDenied"))
        assertFalse(app.shown("exportProgress"))
        press("exportDeniedRetry")
        handClock()
        assertEquals("the same export again", 2, globals.asked.size)
        assertFalse(app.shown("exportDenied"))
        rule.onNodeWithTag("exportCancel").performClick()
        handClock(1500)
        assertNull("said and done", ExportJobs.status)
        assertEquals(ExportJobs.Reason.USER, ExportJobs.last?.reason)
        assertTrue(Str.t(R.string.app_export_cancelled) in app.said)
        assertFalse(app.shown("exportProgress"))
    }

    @Test fun aRefusedStartCanBeLeft() {
        open()
        app.click("export")
        app.reach("exp:soundOnly")
        rule.mainClock.autoAdvance = false
        rule.onNodeWithTag("exp:go").performClick()
        handClock()
        rule.runOnUiThread { ExportJobs.denied(globals.asked.last(), IllegalStateException("not allowed")) }
        handClock(1500)
        assertEquals(ExportJobs.Phase.DENIED, ExportJobs.status?.phase)
        press("exportDeniedClose")
        handClock()
        assertNull("the refusal is read", ExportJobs.status)
        assertFalse(app.shown("exportDenied"))
        assertEquals(1, globals.asked.size)
    }
}
