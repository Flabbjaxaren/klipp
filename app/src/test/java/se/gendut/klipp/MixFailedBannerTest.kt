package se.gendut.klipp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The alpha.14 review's B06: a silent preview says so, with Try again and the error behind Details. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class MixFailedBannerTest {
    @get:Rule val rule = createComposeRule()

    @Test fun saysItAndOffersToTryAgain() {
        var retries = 0
        rule.setContent { KlippTheme { MixFailedBanner("failed: IllegalStateException: decoder died") { retries++ } } }
        rule.onNodeWithText("Inget ljud i förhandsvisningen: mixen kunde inte förberedas").assertIsDisplayed()
        rule.onNodeWithTag("mixFailed:more").performClick()
        rule.onNodeWithTag("mixFailed:details").assertIsDisplayed()
        rule.onNodeWithText("IllegalStateException: decoder died").assertIsDisplayed()
        rule.onNodeWithTag("mixFailed:retry").performClick()
        assertEquals(1, retries)
    }
}
