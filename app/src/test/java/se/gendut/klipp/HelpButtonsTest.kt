package se.gendut.klipp

import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Holding the shell's, the dock's and the colour tools' own buttons shows their help – and does nothing else. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class HelpButtonsTest {
    @get:Rule val rule = createComposeRule()

    @After fun tearDown() { Help.shown = null }

    private fun hold(m: SemanticsMatcher, what: String) {
        rule.runOnIdle { Help.shown = null }
        rule.waitForIdle()
        rule.onNode(m).performTouchInput { longClick() }
        rule.runOnIdle { assertNotNull("no help on $what", Help.shown); Help.shown = null }
        rule.waitForIdle()
    }

    @Test fun theEditPagesButtonsHaveHelp() {
        val state = EditorState()
        val ui = AppUi()
        rule.setContent { KlippTheme { KlippApp(state, ui) } }
        rule.waitForIdle()
        for (t in listOf("projects:open", "export", "modeTab:0", "modeTab:1", "modeTab:2", "timecode", "tool:menu", "modes:menu", "appSettings", "undo", "redo",
            "trackToggle:V1", "trackToggle:A1", "addTrack:video")) hold(hasTestTag(t), t)
        hold(hasContentDescription("Spela"), "play")
        assertEquals("nothing was pressed", 0f, ui.page.value, 0.01f)
        assertEquals(false, state.playing)
        assertEquals(true, state.trackStates.all { it.enabled && !it.muted })
        rule.runOnIdle { state.selected = 1L }
        rule.waitForIdle()
        hold(hasTestTag("ctx:more"), "more")
        rule.onNode(hasTestTag("ctx:more")).performClick()
        rule.waitForIdle()
        for (t in listOf("dock:back", "ctx:freeze", "ctx:reverse")) hold(hasTestTag(t), t)
        rule.runOnIdle { assertEquals(false, state.clips.first { it.id == 1L }.reverse) }
        // an ordinary press still works
        rule.onNode(hasTestTag("dock:back")).performClick()
        rule.waitForIdle()
        rule.runOnIdle { assertNull(Help.shown) }
        rule.onNode(hasTestTag("ctx:more")).assertExists()
    }
}
