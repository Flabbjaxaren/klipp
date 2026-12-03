package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performTextInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A dialog that changes a name opens with the old name selected: what is typed replaces it (a project named by its
 * date, a clip by its file) – with the caret after the name, typing added to it and the old name had to be erased first.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class NameFieldTest {
    @get:Rule val rule = createComposeRule()

    @Test fun typingReplacesTheNameBeingChanged() {
        var name by mutableStateOf("Project 3 Dec 18:55")
        rule.setContent { TextInput("Name", name, focus = true) { name = it } }
        rule.waitForIdle()
        rule.onNode(hasSetTextAction()).performTextInput("Summer")
        rule.waitForIdle()
        assertEquals("Summer", name)
    }

    @Test fun anOrdinaryFieldIsTypedOnTo() {
        var name by mutableStateOf("Take")
        rule.setContent { TextInput("Name", name) { name = it } }
        rule.waitForIdle()
        rule.onNode(hasSetTextAction()).performTextInput(" 2")
        rule.waitForIdle()
        assertEquals("Take 2", name)
    }
}
