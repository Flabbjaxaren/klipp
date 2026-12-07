package se.gendut.klipp

import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.PinTrack

/** F109: a tap on a tracked title's corner keeps its tracking; only a drag lets go of it (the corners are then yours). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PinCornerTapTest {
    @get:Rule val rule = createComposeRule()

    private val quad = floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.7f, 0.7f, 0.3f, 0.7f)

    private fun setUp(): Pair<GradeState, EditorState> {
        val st = EditorState(listOf(Clip(5, "T", ClipKind.TITLE, 0, 0f, 5f, 0f, 5f, 0)))
        st.pinEdit = 5
        val gs = GradeState()
        gs.setPin(5, CornerPin(quad, PinTrack(9, 1.0, quad, emptyList())))
        rule.setContent { KlippTheme { PinOverlay(st, gs, Modifier.size(400.dp, 400.dp)) } }
        rule.waitForIdle()
        return gs to st
    }

    @Test fun aTapOnACornerKeepsTheTracking() {
        val (gs, _) = setUp()
        rule.onNodeWithTag("pinOverlay").performTouchInput { down(Offset(width * 0.3f, height * 0.3f)); up() }
        rule.waitForIdle()
        assertNotNull("tracking kept", gs.pins[5]?.track)
    }

    @Test fun aDragOfACornerLetsGoOfTheTracking() {
        val (gs, _) = setUp()
        rule.onNodeWithTag("pinOverlay").performTouchInput {
            down(Offset(width * 0.3f, height * 0.3f))
            moveTo(Offset(width * 0.25f, height * 0.28f))
            moveTo(Offset(width * 0.2f, height * 0.25f))
            up()
        }
        rule.waitForIdle()
        assertNull("a moved corner is the user's", gs.pins[5]?.track)
        assertNotNull(gs.pins[5])
    }

    /** F112: a title over a freeze frame isn't "tracked" over its one picture: said, the pin left as it is. */
    @Test fun aTitleOverAFreezeFrameIsNotTracked() {
        val gs = GradeState()
        gs.setPin(5, CornerPin(quad))
        val title = Clip(5, "T", ClipKind.TITLE, 0, 0f, 5f, 0f, 5f, 0)
        val still = ColorClip(9, "v", 0f, 5f, android.net.Uri.parse("file:///m/v.mp4"), 1.0, 0, hold = 2.0)
        PinTrackService.start(org.robolectric.RuntimeEnvironment.getApplication(), gs, title, still, 1f)
        org.junit.Assert.assertNull(PinTrackService.target)
        org.junit.Assert.assertEquals(Str.t(R.string.titlepin_freeze_frame), PinTrackService.message)
        assertNull(gs.pins[5]?.track)
    }
}
