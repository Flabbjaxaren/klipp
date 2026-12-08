package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTouchInput
import androidx.test.core.app.ApplicationProvider
import com.github.takahirom.roborazzi.captureRoboImage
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

/** The + on an edit point without a transition (advanced timeline) and the one-time tip about it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class TransitionPlusTest {
    @get:Rule
    val rule = createComposeRule()
    private val dir = "build/shots"
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before
    fun fresh() = AppPrefs.resetTips(ctx)

    private fun pt(sec: Float, yDp: Float): Offset {
        val d = rule.density.density
        return Offset(sec * 16f * d, (28f + yDp) * d)
    }

    @Test
    fun aBareVideoCutIsFoundAndATransitionThereHidesIt() {
        val st = EditorState()
        // the sample: A003 | B-roll meet at 8 s on V1
        assertTrue(st.hasBareVideoCut())
        st.transitions = st.cutPairs().filter { it.first.kind.track == TrackKind.VIDEO }
            .mapIndexed { i, (l, r) -> UiTransition(100L + i, l.track, r.start - 0.5f, r.start + 0.5f, 0, r.start) }
        assertFalse(st.hasBareVideoCut())
        // a fade at the edge is no transition between the clips
        st.transitions = st.transitions.map { it.copy(anchor = 1) }
        assertTrue(st.hasBareVideoCut())
    }

    @Test
    fun tappingThePlusSelectsTheEditPoint() {
        val st = EditorState().apply { props = FakeProps(); playhead = 30f }
        rule.setContent {
            KlippTheme {
                Box(Modifier.fillMaxSize().background(K.Bg)) {
                    Timeline(st, Tool.SELECT, Modifier.fillMaxSize())
                    CutBar(st, Modifier.align(Alignment.BottomCenter))
                }
            }
        }
        rule.waitForIdle()
        rule.onRoot().captureRoboImage("$dir/transition_plus.png")
        // the + sits on the edit point at 8 s, in the middle of V1
        rule.onNodeWithTag("timeline").performTouchInput { down(pt(8f, 106f)); up() }
        rule.waitForIdle()
        assertEquals(UiCut(2, 8f, 1L, 2L), st.selectedCut)
        rule.onNodeWithTag("cutbar").assertIsDisplayed()
    }

    @Test
    fun theTransitionTipComesFirstOnceWhenClipsMeet() {
        var ready by mutableStateOf(false)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { TipCard(true, cutReady = ready) } } }
        rule.waitForIdle()
        // no clips meeting yet: the gesture tips as before
        rule.onNodeWithTag("tip:knife").assertIsDisplayed()
        ready = true
        rule.waitForIdle()
        rule.onNodeWithTag("tip:transition").assertIsDisplayed()
        rule.onRoot().captureRoboImage("$dir/transition_tip.png")
        // read: saved, and the gesture tips go on
        rule.onNode(hasText("Nästa") and hasAnyAncestor(hasTestTag("tip:transition"))).performClick()
        rule.waitForIdle()
        assertTrue(AppPrefs.tipSeen(ctx, "transition"))
        rule.onNodeWithTag("tip:knife").assertIsDisplayed()
    }

    @Test
    fun hidingAllTipsHidesTheTransitionTipToo() {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { TipCard(true, cutReady = true) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("tip:transition").assertIsDisplayed()
        rule.onNode(hasContentDescription("Dölj tips") and hasAnyAncestor(hasTestTag("tip:transition"))).performClick()
        rule.waitForIdle()
        assertTrue(AppPrefs.tipSeen(ctx, "transition"))
        assertTrue(TIPS.all { AppPrefs.tipSeen(ctx, it.first) })
    }

}
