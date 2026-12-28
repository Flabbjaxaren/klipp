package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What a screen reader is told, large text on a small phone, and back in the media sheet's folders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi")
class UxAccessibilityTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private fun back() { rule.runOnUiThread { rule.activity.onBackPressedDispatcher.onBackPressed() }; rule.waitForIdle() }

    private fun large(scale: Float, content: @androidx.compose.runtime.Composable () -> Unit) = rule.setContent {
        val d = LocalDensity.current
        CompositionLocalProvider(LocalDensity provides Density(d.density, fontScale = scale)) { KlippTheme { content() } }
    }

    /** The row is the switch: one stop with its name and state (the inner switch was a second one, without a name). */
    @Test fun aSettingsSwitchIsOneNamedSwitch() {
        var row by mutableStateOf(false)
        var line by mutableStateOf(true)
        rule.setContent { KlippTheme { Column {
            SwitchRow("Vibration", "hjälp", row, "row") { row = it }
            SwitchLine("Brus", "hjälp", line, "line") { line = it }
        } } }
        rule.onAllNodes(isToggleable(), useUnmergedTree = true).fetchSemanticsNodes().let { assertEquals(2, it.size) }
        rule.onNodeWithTag("row").assertIsOff().performClick()
        rule.onNodeWithTag("row").assertIsOn()
        rule.onNodeWithTag("line").assertIsOn().performClick()
        rule.onNodeWithTag("line").assertIsOff()
        assertTrue(row)
        assertEquals(false, line)
    }

    @Test fun chosenChipsAndTabsSaySo() {
        rule.setContent { KlippTheme { Column {
            Row {
                SpringChip("Vald", true, {}, Modifier.testTag("chosen"))
                SpringChip("Rensa", false, {}, Modifier.testTag("action"))
                ToggleChip("På", true, {}, Modifier.testTag("on"))
                ToggleChip("Av", false, {}, Modifier.testTag("off"))
            }
            ToolTabs(listOf(ToolTab("Ett", Ic.Media, "t:0"), ToolTab("Två", Ic.Film, "t:1")), 1, {})
        } } }
        rule.onNodeWithTag("chosen").assertIsSelected()
        // (a plain action isn't "not selected")
        rule.onNodeWithTag("action").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Selected))
        rule.onNodeWithTag("on").assertIsOn()
        rule.onNodeWithTag("off").assertIsOff()
        rule.onNodeWithTag("t:0").assertIsNotSelected()
        rule.onNodeWithTag("t:1").assertIsSelected()
    }

    @Test fun colorLabelsHaveNames() {
        val l = ClipLabel.entries.first()
        rule.setContent { KlippTheme { Row { LabelPicker(l) {} } } }
        rule.onNodeWithTag("label:${l.name}").assertContentDescriptionEquals(Str.t(l.title)).assertIsSelected()
        rule.onNodeWithTag("label:none").assertContentDescriptionEquals(Str.t(R.string.app_label_none)).assertIsNotSelected()
    }

    @Test fun theSheetHandleIsNamedInTheAppsLanguage() {
        rule.setContent { KlippTheme { DockSheet("sheet", {}) { Text("innehåll") } } }
        rule.waitForIdle()
        rule.onNodeWithTag("dockHandle").assertContentDescriptionEquals("Arkets handtag")
    }

    /** Choosing several: a project is named and says whether it is chosen, and has no menu button that does something else. */
    @Test fun projectsSayWhetherTheyAreChosen() {
        val projects = FakeProjects()
        rule.setContent { KlippTheme { ProjectsScreen(projects) {} } }
        rule.waitForIdle()
        rule.onNodeWithTag("selectProjects").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("projectMenu:p2").assertDoesNotExist()
        rule.onNodeWithTag("project:p2").assertContentDescriptionEquals(projects.items.single { it.id == "p2" }.name).assertIsNotSelected().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("project:p2").assertIsSelected()
        rule.onNodeWithText("1 valt").assertExists()
    }

    /** Large text: the tile's name and date have the height of both their lines (18 + 16 sp). */
    @Test fun aProjectsNameAndDateAreWholeInLargeText() {
        large(2f) { ProjectsScreen(FakeProjects()) {} }
        rule.waitForIdle()
        rule.onNodeWithTag("searchProjects").performClick()
        rule.waitForIdle()
        val b = rule.onNodeWithTag("projectName:p1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        // (it was held at the button's 44 dp; the lines are up to 68, a little less where the font trims them)
        assertTrue("height ${b.bottom - b.top}", (b.bottom - b.top).value >= 56f)
    }

    @Test fun theSelectedMediasActionsFitInLargeText() {
        large(1.3f) { MediaSheet(true, FakeLibrary(), {}, {}, {}) }
        rule.waitForIdle()
        rule.onNodeWithTag("media:hamn.mp4").performTouchInput { longClick() }
        rule.waitForIdle()
        rule.onNodeWithTag("media:hamn.mp4").assertIsSelected()
        val root = rule.onRoot().getUnclippedBoundsInRoot()
        val count = rule.onNodeWithText("1 markerad", useUnmergedTree = true).getUnclippedBoundsInRoot()
        for (t in listOf("mediaMove", "mediaRename", "mediaDelete")) {
            val b = rule.onNodeWithTag(t).getUnclippedBoundsInRoot()
            assertTrue("$t inside the screen", b.left >= root.left && b.right <= root.right)
            assertTrue("$t under the count, which has the width", b.top >= count.bottom)
        }
    }

    /** Back goes up one folder at a time, as the arrow beside the path, and then closes the sheet. */
    @Test fun backLeavesTheFolderBeforeTheMediaSheet() {
        val lib = FakeLibrary().apply { newBin("A", null); newBin("B", 100L) }
        var open by mutableStateOf(true)
        val state = EditorState()
        rule.setContent { KlippTheme {
            EditorBack(state, of = { state.backState(open, false, false, 0, false) }) { if (it == BackLayer.MEDIA) open = false }
            MediaSheet(open, lib, {}, {}, { open = false })
        } }
        rule.waitForIdle()
        rule.onNodeWithTag("bin:A").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("bin:B").performClick(); rule.waitForIdle()
        back()
        rule.onNodeWithTag("bin:B").assertExists()
        back()
        rule.onNodeWithTag("bin:A").assertExists()
        assertTrue(open)
        back()
        assertEquals(false, open)
    }
}
