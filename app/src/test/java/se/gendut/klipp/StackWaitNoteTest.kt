package se.gendut.klipp

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.RenderCache

/**
 * A15-F32 on Android 10–12: stacked layers show only from their render (the look goes over the composed picture, as in
 * the export). A render that fails must be said where the layers wait – before, the monitor kept saying they would show
 * once rendered (found on an Android 10 emulator whose encoder fails).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StackWaitNoteTest {
    @get:Rule val rule = createComposeRule()

    @After fun clear() { RenderCache.failure = null }

    @Test fun waitingThenFailedIsSaid() {
        val st = EditorState().apply { playhead = 2f }
        rule.setContent { StackWaitNote(listOf(1.0..3.0), st) }
        rule.onNodeWithTag("stackWait").assertIsDisplayed()
        RenderCache.failure = "Codec exception"
        rule.waitForIdle()
        rule.onNodeWithTag("stackFailed").assertIsDisplayed()
        rule.onNodeWithText("Codec exception", substring = true).assertIsDisplayed()
    }

    @Test fun outsideTheStretchNothingIsSaid() {
        val st = EditorState().apply { playhead = 5f }
        RenderCache.failure = "x"
        rule.setContent { StackWaitNote(listOf(1.0..3.0), st) }
        rule.onNodeWithTag("stackFailed").assertDoesNotExist()
        rule.onNodeWithTag("stackWait").assertDoesNotExist()
    }

    /** The reason is the codec's error, not its whole configuration (the Android 10 emulator's note ran to 600 characters). */
    @Test fun theReasonIsShort() {
        val e = IllegalStateException("Codec exception: CodecInfo{type=VideoEncoder, configurationFormat={bitrate=7500000, width=1280}, name=c2.android.avc.encoder}")
        org.junit.Assert.assertEquals("Codec exception", RenderCache.reasonOf(e))
        org.junit.Assert.assertTrue(RenderCache.reasonOf(IllegalStateException("x".repeat(400))).length <= 120)
    }
}
