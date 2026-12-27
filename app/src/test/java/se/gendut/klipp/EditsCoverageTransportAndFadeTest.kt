package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The transport beside a tall picture, and the clip sheet's Reset and fades switched off. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class EditsCoverageTransportAndFadeTest {
    @get:Rule val rule = createComposeRule()

    private fun side(st: EditorState) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { SideTransport(st, 120.dp, Modifier.fillMaxSize()) } } }
        rule.waitForIdle()
    }

    private fun press(desc: String) { rule.onNodeWithContentDescription(desc).performClick(); rule.waitForIdle() }

    @Test fun framesAndEditsAreSteppedPausedAndStopAtTheEnds() {
        val st = EditorState().apply { playhead = 0f; playing = true }
        side(st)
        press("Föregående bildruta")
        assertEquals(0f, st.playhead, 0f); assertFalse(st.playing)
        press("Nästa bildruta")
        assertEquals(FRAME, st.playhead, 1e-4f)
        rule.runOnIdle { st.playhead = 8.5f; st.playing = true }
        press("Föregående klippkant")
        assertEquals(8f, st.playhead, 0f); assertFalse(st.playing)
        press("Nästa klippkant")
        assertEquals("the marker at 9 s", 9f, st.playhead, 0f)
        press("Nästa klippkant")
        assertEquals(13f, st.playhead, 0f)
        rule.runOnIdle { st.playhead = 31f }
        press("Nästa klippkant")
        assertEquals("nothing after the last marker", 31f, st.playhead, 0f)
    }

    @Test fun playAtTheEndStartsOverAndLoopIsAToggle() {
        val st = EditorState().apply { playhead = projectEnd }
        side(st)
        press("Spela")
        assertTrue(st.playing); assertEquals(0f, st.playhead, 0f)
        rule.runOnIdle { st.playhead = 5f }
        press("Pausa")
        assertFalse(st.playing)
        press("Spela")
        assertEquals("in the middle it goes on from there", 5f, st.playhead, 0f)
        rule.onNodeWithTag("loop").assertIsNotSelected().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("loop").assertIsSelected()
        assertTrue(st.loop)
    }

    @Test fun theRoomBesideThePictureIsNeverNegative() {
        assertEquals(143.75f, sideRoom(400.dp, 200.dp, 9f / 16f).value, 0.01f)
        assertEquals(0f, sideRoom(400.dp, 300.dp, 16f / 9f).value, 0f)
    }

    private fun sheet(fake: FakeProps): EditorState {
        fake.p = fake.p.copy(clipStart = 0f, clipEnd = 8f)
        val st = EditorState().apply { props = fake; selected = 1L; inspecting = true }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        rule.waitForIdle()
        return st
    }

    @Test fun resetPutsAMovedClipBack() {
        val fake = FakeProps().apply { p = p.copy(x = 100f, y = 200f, scale = 250f, rotation = 30f) }
        val st = sheet(fake)
        rule.onNodeWithTag("motion:reset").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(listOf("reset"), fake.log)
        assertEquals(100f, fake.p.scale, 0f); assertNull(fake.p.x)
        // with nothing selected the sheet says so and has no tools
        rule.runOnIdle { st.selected = null }
        rule.waitForIdle()
        rule.onNodeWithText("Markera ett klipp i tidslinjen").assertIsDisplayed()
        rule.onNodeWithTag("motion:reset").assertDoesNotExist()
    }

    @Test fun eachFadeIsSwitchedOffOnItsOwn() {
        val fake = FakeProps().apply { p = p.copy(fadeIn = 1f, fadeOut = 2f) }
        sheet(fake)
        rule.onNodeWithTag("propTab:fade").performScrollTo().performClick()
        rule.waitForIdle()
        // (the rows in order: in, out)
        rule.onAllNodesWithText("Av")[1].performClick()
        rule.waitForIdle()
        assertNull(fake.p.fadeOut); assertEquals(1f, fake.p.fadeIn!!, 0f)
        rule.onAllNodesWithText("Av")[0].performClick()
        rule.waitForIdle()
        assertNull(fake.p.fadeIn)
        assertEquals(listOf("fade ut null", "fade in null"), fake.log)
    }
}
