package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.SpeechChoice
import se.gendut.klipp.engine.WordAligner

/** The download button's size follows the "Exact word edges" switch at once (it counted the 1.3 GB model while off). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class WordEdgesDownloadTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun sizeFollowsTheSwitch() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        WordAligner.setEnabled(ctx, true)
        SpeechChoice.save(ctx, WordAligner.LANGUAGE, 0)
        val pick = SpeechPick(WordAligner.LANGUAGE, 0)
        rule.setContent {
            KlippTheme {
                Column {
                    SpeechPicker(pick, "t", words = true)
                    Text("${AutoCaptions.downloadBytes(LocalContext.current, pick.model, pick.language) / 1_000_000}", Modifier.testTag("mb"))
                }
            }
        }
        val model = pick.model.bytes / 1_000_000
        rule.onNodeWithTag("mb").assertTextEquals("${(pick.model.bytes + WordAligner.BYTES) / 1_000_000}")
        rule.onNodeWithTag("t:edges").performClick()
        rule.onNodeWithTag("mb").assertTextEquals("$model")
        rule.onNodeWithTag("t:edges").performClick()
        rule.onNodeWithTag("mb").assertTextEquals("${(pick.model.bytes + WordAligner.BYTES) / 1_000_000}")
    }
}
