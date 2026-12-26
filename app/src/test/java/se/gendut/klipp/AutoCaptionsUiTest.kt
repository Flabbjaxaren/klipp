package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.CaptionProfile

/** The automatic captions' options as they are pressed, and the steps through the captions to check. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class AutoCaptionsUiTest {
    @get:Rule val rule = createComposeRule()

    private var choice by mutableStateOf(AutoCaptionChoice("sv"))

    private fun show() {
        rule.setContent { KlippTheme { Column(Modifier.verticalScroll(rememberScrollState())) { AutoCaptionOptions(choice, true, { choice = it }) } } }
        rule.waitForIdle()
    }

    private fun count(tag: String) = rule.onAllNodesWithTag(tag).fetchSemanticsNodes().size

    @Test fun theBestQualityIsOnlyForWordForWord() {
        show()
        assertEquals(0, count("asr:tier2"))
        rule.onNodeWithTag("asr:text1").performClick()
        rule.waitForIdle()
        assertFalse(choice.condensed)
        assertEquals(1, count("asr:tier2"))
    }

    @Test fun otherLanguagesHaveNoChoiceOfText() {
        choice = AutoCaptionChoice("en")
        show()
        assertEquals(0, count("asr:text0"))
        assertEquals(1, count("asr:tier2"))
    }

    @Test fun theAdvancedValuesAreFoldedAwayAndMakeAnOwnProfile() {
        show()
        assertEquals(0, count("asr:snap"))
        rule.onNodeWithTag("asr:advanced").performScrollTo().performClick()
        rule.waitForIdle()
        for (t in listOf("asrChars", "asrLines", "asrTargetCps", "asrMaxCps", "asrMinSeconds", "asrMaxSeconds", "asrGap", "asrPause", "asrLongPause", "asrExtension", "asrSnapSeconds"))
            assertEquals(t, 1, count("prop:$t"))
        rule.onNodeWithTag("asr:snap").performScrollTo().performClick()
        rule.waitForIdle()
        assertEquals(CaptionPreset.CUSTOM, choice.preset)
        assertEquals(CaptionProfile.TV.copy(snap = false), choice.profile)
        assertEquals("no distance to set while it is off", 0, count("prop:asrSnapSeconds"))
    }

    @Test fun theStepsSelectEachCaptionToCheckAndThePencilOpensIt() {
        val lines = listOf(UiCaption(2, 3f, 5f, "Ett", track = 7), UiCaption(4, 8f, 9f, "Två", track = 7))
        val st = EditorState().apply { playhead = 0f; captions = lines }
        val review = CaptionReview(5, lines, 13.2)
        var opened = false
        rule.setContent { KlippTheme { CaptionReviewLine(st, review) { opened = true } } }
        rule.waitForIdle()
        rule.onNodeWithTag("asr:reviewCount").assertTextEquals("2 behöver granskas")
        rule.onNodeWithTag("asr:reviewNext").performClick()
        rule.waitForIdle()
        assertEquals(2L, st.selectedCaption)
        assertEquals(3f, st.playhead, 0f)
        assertEquals(7L, st.captionTrack)
        rule.onNodeWithTag("asr:reviewNext").performClick()
        rule.waitForIdle()
        assertEquals(4L, st.selectedCaption)
        rule.onNodeWithTag("asr:reviewAt").assertTextEquals("2 av 2")
        assertFalse("only the pencil opens the editor", opened)
        rule.onNodeWithTag("asr:reviewEdit").performClick()
        rule.waitForIdle()
        assertTrue(opened)
        assertTrue(st.editingCaption)
        assertEquals("Done goes back to the automatic captions", CaptionsPart.SPEECH, st.captionWrite.back)
    }
}
