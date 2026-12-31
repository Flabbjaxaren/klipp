package se.gendut.klipp

import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CrawSettings
import se.gendut.klipp.engine.Drt
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.OpenDrt
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.TrackSnap

/** A CRAW clip's develop settings on the color page: chosen, called off, and what a develop under way or a new one does to them. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90DevelopCrawUiTest {
    @get:Rule val rule = createComposeRule()

    private val ctx get() = RuntimeEnvironment.getApplication()
    private val again get() = rule.onNodeWithText(ctx.getString(R.string.craw_develop_again))
    private var settings by mutableStateOf(CrawSettings())
    private var busy by mutableStateOf(false)
    private val developed = ArrayList<CrawSettings>()

    private fun click(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun choose(field: String, option: Int) { click(field); click("$field:$option") }
    private fun open() { rule.setContent { KlippTheme { Row { CrawDevelopButton(settings, busy) { developed += it } } } }; click("craw:open") }

    @Test fun theChoicesMadeAreWhatIsDeveloped() {
        open()
        rule.onNodeWithText(ctx.getString(R.string.craw_develop_auto)).assertIsDisplayed()
        again.assertIsNotEnabled()
        choose("crawLog", 1)
        rule.onNodeWithText(OpenDrt.Input.SLOG3.label).assertIsDisplayed()
        again.assertIsEnabled()
        // back to what it was developed with: nothing to do again
        choose("crawLog", 0)
        again.assertIsNotEnabled()
        choose("crawLog", 1); choose("crawEi", 4); choose("crawQuality", 1)
        rule.onNodeWithText("800").assertIsDisplayed()
        again.performClick()
        rule.waitForIdle()
        assertEquals(listOf(CrawSettings(OpenDrt.Input.SLOG3, 800, high = true)), developed)
        rule.onNodeWithTag("crawLog").assertDoesNotExist()
    }

    @Test fun choicesCalledOffAreForgotten() {
        open()
        choose("crawEi", 7)
        rule.onNodeWithText(ctx.getString(android.R.string.cancel)).performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("crawEi").assertDoesNotExist()
        click("craw:open")
        rule.onNodeWithText("6400").assertDoesNotExist()
        again.assertIsNotEnabled()
        assertEquals(emptyList<CrawSettings>(), developed)
    }

    @Test fun nothingOpensWhileADevelopRuns() {
        busy = true
        open()
        rule.onNodeWithTag("crawLog").assertDoesNotExist()
        rule.runOnIdle { busy = false }
        click("craw:open")
        rule.onNodeWithTag("crawLog").assertIsDisplayed()
    }

    /** The clip was developed anew (or another is selected) meanwhile: the old choices don't stay open over it. */
    @Test fun newSettingsCloseTheOldOnes() {
        open()
        choose("crawEi", 4)
        rule.runOnIdle { settings = CrawSettings(OpenDrt.Input.LOGC4, 200) }
        rule.waitForIdle()
        rule.onNodeWithTag("crawLog").assertDoesNotExist()
        click("craw:open")
        rule.onNodeWithText(OpenDrt.Input.LOGC4.label).assertIsDisplayed()
        rule.onNodeWithText("200").assertIsDisplayed()
        again.assertIsNotEnabled()
    }

    @Test fun anImportTakesTheSettingsAsTheyAre() {
        val order = ArrayList<String>()
        rule.setContent { KlippTheme { CrawDevelopDialog(settings, importing = true, onClose = { order += "closed" }) { order += "ei ${it.ei}" } } }
        choose("crawEi", 2)
        choose("crawEi", 0)
        rule.onNodeWithText(ctx.getString(R.string.craw_develop_import)).assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals("closed before the develop starts", listOf("closed", "ei 0"), order)
    }

    // ------------------------------------------------------------------ the grades

    @Test fun gradesFollowOnlyANewLogAndWithoutAnUndoStep() {
        val slog3 = OpenDrt.Input.SLOG3
        val gs = GradeState()
        var steps = 0
        gs.history = { _, _, _ -> steps++ }
        for (id in listOf(5L, 6L)) gs.set(id, ClipGrade(nodes = listOf(GradeNode(1, drt = Drt(input = slog3.key)))), record = false)
        fun track(id: Long, clip: Long) = TrackSnap(id, "V$id", false, false, listOf(ClipSnap(clip, 9, "a", 0.0, 2.0, 0.0, 1.0, null)))
        val seq = SequenceSnap(1920, 1080, 2.0, listOf(track(1, 5), track(2, 6)), emptyList())
        val was = gs.revision
        updateCrawGrades(gs, seq, 9, CrawSettings(slog3), CrawSettings(slog3, 1600, high = true))
        updateCrawGrades(gs, null, 9, CrawSettings(slog3), CrawSettings(OpenDrt.Input.DI))
        assertEquals("another exposure, or no timeline: nothing to draw again", was, gs.revision)
        updateCrawGrades(gs, seq, 9, CrawSettings(slog3), CrawSettings(OpenDrt.Input.DI))
        assertEquals("on every track", List(2) { OpenDrt.Input.DI.key }, listOf(5L, 6L).map { gs.of(it).nodes[0].drt?.input })
        assertEquals(0, steps)
    }
}
