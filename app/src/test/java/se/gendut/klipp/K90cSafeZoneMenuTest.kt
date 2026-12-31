package se.gendut.klipp

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.SafeZones

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class K90cSafeZoneMenuTest {
    @get:Rule val rule = createComposeRule()

    private val state = EditorState(emptyList())
    private var vertical by mutableStateOf(true)
    private var changes = 0

    private fun open() {
        rule.onNodeWithTag("safeZoneButton").performClick()
        rule.onNodeWithTag("safeZoneMenu").assertExists()
    }

    private fun choose(key: String?, expectedChanges: Int) {
        rule.onNodeWithTag("safeZone:${key ?: "off"}").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("safeZoneMenu").assertDoesNotExist()
        assertEquals(key, state.safeZone)
        assertEquals(expectedChanges, changes)
        assertEquals(1.5f, state.playhead, 0f)
    }

    @Test fun switchWarnAndTurnOff() {
        val warning = ApplicationProvider.getApplicationContext<Context>()
            .getString(R.string.safezone_not_vertical)
        val (first, second) = SafeZones.Platform.entries.map { it.key }
        state.playhead = 1.5f
        rule.setContent { KlippTheme { SafeZoneButton(state, vertical, { changes++ }) } }
        assertNull(state.safeZone)

        open()
        choose(first, 1)
        open()
        rule.onNodeWithText(warning).assertDoesNotExist()
        choose(second, 2)

        rule.runOnIdle { vertical = false }
        open()
        rule.onNodeWithText(warning).performScrollTo().assertIsDisplayed()
        choose(null, 3)
        open()
        rule.onNodeWithText(warning).assertDoesNotExist()
    }
}
