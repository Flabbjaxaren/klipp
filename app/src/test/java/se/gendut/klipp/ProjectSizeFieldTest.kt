package se.gendut.klipp

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The project's size typed in its settings: a size that can't be used is said, not saved as another one. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
// default size: in Robolectric, text fields in dialogs hang on larger screen configurations (see ProjectsTest)
@Config(sdk = [35])
class ProjectSizeFieldTest {
    @get:Rule val rule = createComposeRule()
    private val saved = mutableListOf<Pair<Int, Int>>()

    private fun show(w: Int, h: Int) {
        rule.setContent { KlippTheme { ProjectSettingsDialog("Film", w, h, 25.0, 48_000, {}) { _, sw, sh, _, _, _ -> saved += sw to sh } } }
        rule.waitForIdle()
    }

    private fun type(old: String, new: String) {
        rule.onNode(hasSetTextAction() and hasText(old)).performTextReplacement(new)
        rule.waitForIdle()
    }

    @Test fun anUnusableSizeIsSaidAndCantBeSaved() {
        show(1920, 1080)
        rule.onNodeWithTag("sizeError").assertDoesNotExist()
        type("1920", "9")
        rule.onNodeWithTag("sizeError").assertExists()
        rule.onNodeWithTag("applySettings").assertIsNotEnabled()
        type("9", "99999")
        rule.onNodeWithTag("applySettings").assertIsNotEnabled()
        type("99999", "1280")
        rule.onNodeWithTag("sizeError").assertDoesNotExist()
        rule.onNodeWithTag("applySettings").assertIsEnabled().performClick()
        assertEquals(listOf(1280 to 1080), saved)
    }

    @Test fun anEmptyWidthIsNotSavedAsTheOldOne() {
        show(1920, 1080)
        type("1920", "")
        rule.onNodeWithTag("sizeError").assertExists()
        rule.onNodeWithTag("applySettings").assertIsNotEnabled()
        assertEquals(emptyList<Pair<Int, Int>>(), saved)
    }
}
