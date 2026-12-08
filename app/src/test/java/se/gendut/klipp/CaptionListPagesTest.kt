package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The alpha.14 review's B08: a track's caption list beyond 300 rows is reached with "Show more" (they were cut off). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionListPagesTest {
    @get:Rule val rule = createComposeRule()

    @Test fun rowsAfter300AreReachable() {
        val fake = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", 450, true)) }
        val st = EditorState().apply { props = fake; captions = (1..450).map { UiCaption(it.toLong(), it * 2f, 1.5f, "Rad $it", track = 10) } }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { CaptionsSheet(st) {} } } }
        rule.waitForIdle()
        rule.onNodeWithTag("caption:row:300").assertExists()
        rule.onNodeWithTag("caption:row:301").assertDoesNotExist()
        rule.onNodeWithTag("capShowMore").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("caption:row:450").assertExists()
        rule.onNodeWithTag("capShowMore").assertDoesNotExist()
    }
}
