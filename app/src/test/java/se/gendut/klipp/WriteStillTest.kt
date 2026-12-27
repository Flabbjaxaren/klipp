package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The phone's animations are off: Write is there and gone at once, with no way in between. */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class WriteStillTest {
    private object Off : MotionDurationScale { override val scaleFactor = 0f }

    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>(effectContext = Off)

    @Test fun withoutAnimationsWriteIsGoneAtOnce() {
        val st = EditorState().apply {
            captions = listOf(UiCaption(1, 0.5f, 2f, "Hej", track = 10)); playhead = 1f
            props = FakeProps().apply { tracks = listOf(CaptionTrackUi(10, "Tal", 1, true)) }
            writeMotion.page = true
        }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { EditPage(st, Tool.SELECT, {}, Toaster()) } } }
        rule.waitForIdle()
        fun there() = rule.onAllNodes(hasTestTag("captionInspector")).fetchSemanticsNodes()
        rule.mainClock.autoAdvance = false
        fun frames(n: Int) = repeat(n) { rule.mainClock.advanceTimeByFrame(); rule.waitForIdle() }
        for (i in 1..2) {
            rule.runOnUiThread { openCaptionWrite(st, 1, keyboard = false) }
            rule.waitForIdle()
            frames(4)
            assertTrue("open $i", there().isNotEmpty())
            val top = there().single().positionInRoot.y
            frames(4)
            assertEquals("already in place", top, there().single().positionInRoot.y, 0f)
            rule.runOnUiThread { closeCaptionWrite(st) }
            rule.waitForIdle()
            frames(4)
            assertFalse("gone $i", there().isNotEmpty())
        }
    }
}
