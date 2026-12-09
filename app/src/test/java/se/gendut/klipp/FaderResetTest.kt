package se.gendut.klipp

import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The mixer's faders: a double tap goes back to 0 dB (and is saved there); a single tap changes nothing. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class FaderResetTest {
    @get:Rule val rule = createComposeRule()

    @Test fun doubleTapGoesBackToZeroDb() {
        val mix = AudioMix()
        val commits = mutableListOf<Double>()
        mix.onCommit = { i -> if (i == 0) commits += mix.db(0) }
        rule.setContent { KlippTheme { AudioPanel(mix, EditorState()) } }
        rule.waitForIdle()
        rule.runOnIdle { runBlocking { mix.gains[0].snapTo(0.3f) } }
        val fader = rule.onNodeWithTag("fader:A1").performScrollTo()
        fader.performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals("one tap: unchanged", 0.3f, mix.gains[0].value, 1e-4f)
        assertEquals(0, commits.size)
        rule.mainClock.advanceTimeBy(1000)
        fader.performTouchInput { click(center); advanceEventTime(120); click(center) }
        rule.waitForIdle()
        assertEquals(0.75f, mix.gains[0].value, 1e-3f)
        assertEquals(1, commits.size)
        assertEquals(0.0, commits[0], 0.01)
    }

    /**
     * A15-F36: a screen reader reads a fader (its level as a range and in dB) and sets it without dragging – saved as a
     * drag is; Mute and Solo say they are switches and whether they are on.
     */
    @Test fun aFaderIsReadAndSetWithoutDragging() {
        val mix = AudioMix()
        val commits = mutableListOf<Int>()
        mix.onCommit = { commits += it }
        rule.setContent { KlippTheme { AudioPanel(mix, EditorState()) } }
        rule.waitForIdle()
        val fader = rule.onNodeWithTag("fader:A1").performScrollTo()
        fader.assert(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo, ProgressBarRangeInfo(0.75f, 0f..1f)))
        fader.assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, gainToDb(0.75f)))
        fader.performSemanticsAction(SemanticsActions.SetProgress) { it(0.5f) }
        rule.waitForIdle()
        assertEquals(0.5f, mix.gains[0].value, 1e-4f)
        assertEquals(listOf(0), commits)
        val mute = rule.onAllNodesWithText("M")[0]
        mute.assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
        mute.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.Off))
        mute.performClick()
        rule.waitForIdle()
        assertTrue(mix.mute[0])
        mute.assert(SemanticsMatcher.expectValue(SemanticsProperties.ToggleableState, ToggleableState.On))
    }

    /**
     * The alpha.15 review's F03: Mute and Solo wrote the fader's level back with the flags – a track above the fader's
     * top (+2.5 dB, set by the agent bridge or a project edited by hand) was lowered by pressing Mute. They send the
     * flags alone now.
     */
    @Test fun muteAndSoloSendOnlyTheFlags() {
        val mix = AudioMix()
        val commits = mutableListOf<Int>(); val flags = mutableListOf<Int>()
        mix.onCommit = { commits += it }; mix.onFlags = { flags += it }
        rule.setContent { KlippTheme { AudioPanel(mix, EditorState()) } }
        rule.waitForIdle()
        rule.onAllNodesWithText("M")[0].performScrollTo().performClick()
        rule.onAllNodesWithText("S")[0].performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("no level written", emptyList<Int>(), commits)
        assertEquals(listOf(0, 0), flags)
        assertTrue(mix.mute[0] && mix.solo[0])
    }
}
