package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The alpha.14 review's R05: the voice-over's countdown can be called off – it had no way out but to wait. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class VoiceCountdownTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theCountdownHasACancel() {
        val vo = VoiceOverUi().apply { phase = 2 }
        var stops = 0
        vo.onStop = { stops++; vo.phase = 0 }
        rule.setContent { KlippTheme { VoiceOverCard(vo) } }
        rule.onNodeWithTag("voCancel").performClick()
        assertEquals(1, stops)
        assertEquals(0, vo.phase)
        rule.onNodeWithTag("voStart").assertExists()
    }
}
