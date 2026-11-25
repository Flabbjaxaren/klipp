package se.gendut.klipp

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The magnetic timeline's commands in the clip's dock: disconnecting a storyline clip's connected clips, Delete in Position mode. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class MagneticDockTest {
    @get:Rule val rule = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun magneticOn() {
        ctx.getSharedPreferences("klipp", 0).edit().putBoolean("experimental", true).putBoolean("magneticTimeline", true)
            .putString("appMode", "advanced").commit()
    }

    private fun clip(id: Long, kind: ClipKind, track: Int, start: Float, len: Float, link: Long? = null) =
        Clip(id, "c$id", kind, track, start, len, 0f, 100f, 0, item = 1, link = link)

    /** A (0–10), B (10–15), C (15–25) on V1 with sound on A1; a title on V2 over B (12–14). */
    private fun state() = EditorState(listOf(
        clip(1, ClipKind.VIDEO, 2, 0f, 10f, 1), clip(101, ClipKind.AUDIO, 3, 0f, 10f, 1),
        clip(2, ClipKind.VIDEO, 2, 10f, 5f, 2), clip(102, ClipKind.AUDIO, 3, 10f, 5f, 2),
        clip(3, ClipKind.VIDEO, 2, 15f, 10f, 3), clip(103, ClipKind.AUDIO, 3, 15f, 10f, 3),
        clip(10, ClipKind.TITLE, 1, 12f, 2f),
    ))

    private fun tap(tag: String) { rule.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle() }
    private fun has(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()

    @Test fun aStorylineClipDisconnectsItsConnectedClips() {
        val st = state()
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        assertTrue(st.magnetic)
        st.selected = 2
        rule.waitForIdle()
        if (!has("ctx:magnetic")) tap("ctx:more")
        tap("ctx:magnetic")
        tap("mag:disconnectAll")
        assertEquals(setOf(10L), st.magSide.disconnected)
        // the title now stays where it is when B goes
        st.requestRemove(2, ripple = true); st.finishRemove(2)
        rule.waitForIdle()
        assertEquals(12f, st.clips.first { it.id == 10L }.start, 1e-4f)
        assertEquals(10f, st.clips.first { it.id == 3L }.start, 1e-4f)
    }

    @Test fun deleteInPositionModeLeavesAGapClip() {
        val st = state()
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        st.positionMode = true
        st.selected = 2
        rule.waitForIdle()
        tap("ctx:delete")
        rule.mainClock.advanceTimeBy(2000)
        rule.waitForIdle()
        assertFalse(st.clips.any { it.id == 2L })
        // C stays where it was: B's place is a gap clip
        assertEquals(15f, st.clips.first { it.id == 3L }.start, 1e-4f)
        assertEquals(listOf(MGap(10f, 15f)), st.mag().gaps())
    }
}
