package se.gendut.klipp

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AfxSnap
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MotionBlur
import se.gendut.klipp.engine.WindowTrack

/** Simple mode's row of what was made in advanced mode: every kind is reached on a narrow phone, and Back stays (F0031). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class BadgeRowTest {
    @get:Rule val rule = createComposeRule()

    @Test fun everyKindIsReachedOnANarrowPhone() {
        val gs = GradeState()
        gs.set(1L, ClipGrade(
            nodes = listOf(GradeNode(1, sat = 1.5f), GradeNode(2, hue = 10f)),
            layer = LayerFx(key = ChromaKey(), mask = LayerMask(), blend = BlendMode.entries.last()),
            mblur = MotionBlur(WindowTrack.EMPTY),
        ))
        val st = EditorState().apply {
            props = FakeProps()
            clipExtras = mapOf(1L to ClipExtras(keyed = setOf("position"), afx = listOf(AfxSnap(0, "parametric_eq", true, emptyMap()))))
            switchMode(true)
            selected = 1L
        }
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.width(320.dp)) { Dock(st, { 0f }, emptyList()) } } }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("ctx:badges").performClick()
        rule.waitForIdle()
        val kinds = listOf(BadgeKind.COLOR, BadgeKind.KEYFRAMES, BadgeKind.MASK, BadgeKind.KEY, BadgeKind.BLEND, BadgeKind.MOTION_BLUR, BadgeKind.SOUND_FX)
        assertEquals(kinds, st.badgesOf(st.clips.first { it.id == 1L }, gs).map { it.kind })
        for (k in kinds) rule.onNodeWithTag("badge:${k.name}").performScrollTo().assertIsDisplayed()
        // motion blur, the sixth: its choices open
        rule.onNodeWithTag("badge:MOTION_BLUR").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("badgeDialog").assertExists()
        rule.onNodeWithTag("badge:close").performClick()
        rule.waitForIdle()
        // Back is in view however far the row is scrolled
        rule.onNodeWithTag("badge:SOUND_FX").performScrollTo()
        rule.onNodeWithContentDescription(RuntimeEnvironment.getApplication().getString(R.string.app_back)).assertIsDisplayed().performClick()
        rule.waitForIdle()
        assertEquals(DockRow.NONE, st.dockRow)
        rule.onNodeWithTag("ctx:badges").assertExists()
    }
}
