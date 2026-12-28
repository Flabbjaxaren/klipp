package se.gendut.klipp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowToast

/** Settings → About → Privacy policy: the page in the app's language, opened only when tapped; no browser is no crash. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class AboutPrivacyTest {
    @get:Rule val rule = createComposeRule()

    private fun openAbout(open: (String) -> Unit) {
        val links = object : UriHandler { override fun openUri(uri: String) = open(uri) }
        rule.setContent { CompositionLocalProvider(LocalUriHandler provides links) { KlippTheme { SettingsScreen(onClose = {}) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("set:cat:about").performScrollTo().performClick()
        rule.waitForIdle()
    }

    private fun opens(title: String, url: String) {
        val opened = mutableListOf<String>()
        openAbout { opened += it }
        rule.onNodeWithTag("about:privacy").performScrollTo()
        rule.onNodeWithText(title).assertIsDisplayed()
        assertEquals("nothing opens before the tap", emptyList<String>(), opened)
        rule.onNodeWithTag("about:privacy").performClick()
        rule.waitForIdle()
        assertEquals(listOf(url), opened)
    }

    @Test fun swedishOpensTheSwedishPolicy() = opens("Integritetspolicy", "https://klipp.gendutvideo.com/sv/integritet.html")

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-xxhdpi")
    fun englishOpensTheEnglishPolicy() = opens("Privacy policy", "https://klipp.gendutvideo.com/privacy.html")

    @Test fun withoutABrowserTheAddressIsShown() {
        // what Compose's own handler throws when no app can open the link
        openAbout { throw IllegalArgumentException("Can't open $it.") }
        rule.onNodeWithTag("about:privacy").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals("Ingen webbläsare hittades – policyn finns på https://klipp.gendutvideo.com/sv/integritet.html", ShadowToast.getTextOfLatestToast())
        rule.onNodeWithTag("about:privacy").assertIsDisplayed()
    }
}
