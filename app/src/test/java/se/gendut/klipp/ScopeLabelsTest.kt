package se.gendut.klipp

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What a control applies to is said where it is: the renders' app-wide settings, the mixer's faders. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ScopeLabelsTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theRenderDefaultsAreTheAppsAndSaySo() {
        rule.setContent { KlippTheme { SettingsScreen(onClose = {}) } }
        rule.waitForIdle()
        rule.onNodeWithTag("set:cat:playback").performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("set:renderAuto").performScrollTo()
        rule.onNodeWithText("Rendera automatiskt (alla projekt)").assertExists()
        rule.onNodeWithText("Ta bort renderingar (alla projekt)").performScrollTo()
    }

    @Test fun theMixerSaysWhatItsFadersAre() {
        rule.setContent { KlippTheme { AudioPanel(AudioMix(), EditorState()) } }
        rule.waitForIdle()
        rule.onNodeWithTag("mixer:scope").performScrollTo()
        rule.onNodeWithText("A1–A3: spårvolym (hela spåret). Mix: hela ljudet. Ett klipps egen volym ställs på klippet i Redigera.").assertExists()
    }

    /**
     * The line lies in view above the app's dock together with the strips – it came after strips that took all the
     * room above the dock, and lay half hidden behind it.
     */
    @Test fun theMixersLineIsInViewAboveTheDock() {
        val bar = 96
        rule.setContent {
            KlippTheme {
                androidx.compose.runtime.CompositionLocalProvider(LocalBarSpace provides androidx.compose.ui.unit.Dp(bar.toFloat())) {
                    // (the page as it lies under the picture and the transport: about 400 dp)
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxWidth().height(400.dp).testTag("page")) {
                        AudioPanel(AudioMix(), EditorState(), dockTabs = true)
                    }
                }
            }
        }
        rule.waitForIdle()
        fun box(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
        val d = rule.density.density
        val dockTop = box("page").bottom - bar * d
        org.junit.Assert.assertTrue("the line ends above the dock: ${box("mixer:scope").bottom} ≤ $dockTop", box("mixer:scope").bottom <= dockTop)
        // and the strips keep a height their faders, values and M/S fit in
        val strips = box("mixer:room").height - box("mixer:scope").height
        org.junit.Assert.assertTrue("strips ${strips / d} dp", strips / d >= 216f - 9f)
    }
}
