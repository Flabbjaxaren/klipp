package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The alpha.14 review's R05: the voice-over's countdown can be called off – it had no way out but to wait. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class VoiceCountdownTest {
    @get:Rule val rule = createComposeRule()

    @Test fun theCountdownHasACancel() {
        val vo = VoiceOverUi().apply { phase = 2 }
        var stops = 0
        vo.onStop = { stops++; vo.phase = 0 }
        rule.setContent { KlippTheme { VoiceOverCard(vo) } }
        rule.onNodeWithTag("voCancel").performClick()
        assertEquals(1, stops)
        assertEquals(0, vo.phase)
        rule.onNodeWithTag("voStart").assertExists()
    }

    /** F07: the track's notice before recording; a locked track starts nothing; takes never placed are offered. */
    @Test fun noticeLockedAndLeftTakes() {
        val take = java.io.File.createTempFile("voiceover_x", ".m4a").apply { writeText("x") }
        var starts = 0
        val placed = mutableListOf<java.io.File>(); val dropped = mutableListOf<java.io.File>()
        val vo = VoiceOverUi().apply {
            track = 1
            onStart = { starts++ }
            locked = { it == 1 }
            notice = { if (it == 1) "A2 är låst" else null }
            findLeft = { listOf(take) }
            placeLeft = { placed += it }
            dropLeft = { dropped += it }
        }
        rule.setContent { KlippTheme { androidx.compose.foundation.layout.Column { VoiceOverCard(vo) } } }
        rule.waitForIdle()
        rule.onNodeWithTag("voNotice").assertExists()
        rule.onNodeWithTag("voStart").performClick()
        assertEquals("a locked track starts nothing", 0, starts)
        rule.onNodeWithTag("voLeft").assertExists()
        rule.onNodeWithTag("voLeft:drop").performClick()
        assertEquals("one tap only asks", 0, dropped.size)
        rule.onNodeWithTag("voLeft:place").performClick()
        assertEquals(listOf(take), placed)
        rule.onNodeWithTag("voLeft").assertDoesNotExist()
        take.delete()
    }

    @Test fun anUnsavedProjectSaysSoUntilItIsSaved() {
        var retries = 0
        rule.setContent { KlippTheme { SaveProblemBanner("Projektet kunde inte sparas: No space left on device") { retries++ } } }
        rule.onNodeWithTag("saveProblem").assertExists()
        rule.onNodeWithTag("saveProblem:retry").performClick()
        assertEquals(1, retries)
    }
}
