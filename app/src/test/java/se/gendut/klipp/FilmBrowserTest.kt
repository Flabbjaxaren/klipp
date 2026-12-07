package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Film

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class FilmBrowserTest {
    @get:Rule val rule = createComposeRule()

    @Test fun aTapPicksACardAndAHoldShowsItUntilReleased() {
        val items = listOf("a", "b").map { FilmCardItem(it, it.uppercase(), null, Film(film = it), null) }
        val log = mutableListOf<String>()
        rule.setContent { KlippTheme { FilmBrowser(items, "a", null, { log += "pick ${it.key}" }, { f -> log += "hold ${f?.film}" }, "film:stock") } }
        rule.onNodeWithTag("film:stock:b").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("film:stock:b").performTouchInput { longClick() }; rule.waitForIdle()
        assertEquals(listOf("pick b", "hold b", "hold null"), log)
        // while held, the card says it is only a preview; released, the mark goes
        rule.onNodeWithTag("film:stock:a").performTouchInput { down(center); advanceEventTime(1000); move() }
        rule.waitForIdle()
        rule.onNodeWithTag("film:stock:a:preview", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("film:stock:a").performTouchInput { up() }
        rule.waitForIdle()
        rule.onNodeWithTag("film:stock:a:preview", useUnmergedTree = true).assertDoesNotExist()
    }

    /** A card that goes away while it is held – the tool or the clip left under the finger – ends the hold, once. */
    @Test fun aHeldCardThatGoesAwayEndsTheHold() {
        val items = listOf(FilmCardItem("a", "A", null, Film(film = "a"), null))
        val log = mutableListOf<String>()
        var shown by androidx.compose.runtime.mutableStateOf(true)
        rule.setContent { KlippTheme { if (shown) FilmBrowser(items, "a", null, { }, { f -> log += "hold ${f?.film}" }, "film:stock") } }
        rule.onNodeWithTag("film:stock:a").performTouchInput { down(center); advanceEventTime(1000); move() }
        rule.waitForIdle()
        assertEquals(listOf("hold a"), log)
        rule.runOnUiThread { shown = false }
        rule.waitForIdle()
        assertEquals(listOf("hold a", "hold null"), log)
    }
}
