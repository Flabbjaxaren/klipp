package se.gendut.klipp

import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AutoCaptions
import se.gendut.klipp.engine.CaptionProfile
import se.gendut.klipp.engine.HeardWords
import se.gendut.klipp.engine.SpeechLine
import se.gendut.klipp.engine.SpeechModel
import se.gendut.klipp.engine.SpeechModels
import se.gendut.klipp.engine.SpeechSource
import java.io.File

/** What automatic captions are made with, the model's file, and the check of what came out. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90CaptionAutoTest {
    @get:Rule(order = 0) val f = ProjectCoverageFixture()
    @get:Rule(order = 1) val rule = createComposeRule()
    private val ui by lazy { K75TitlesHost(rule, f) }

    @After fun nothingIsLeft() {
        AutoCaptions.cancel()
        until { !AutoCaptions.running }
        AutoCaptions.leave()
        for (m in SpeechModel.entries) SpeechModels.delete(f.context, m)
    }
    private fun until(done: () -> Boolean) = rule.waitUntil(5_000) { shadowOf(Looper.getMainLooper()).idle(); done() }

    // ---------------------------------------------------------------- the options

    private var choice by mutableStateOf(AutoCaptionChoice("en"))
    private fun options() = ui.show { AutoCaptionOptions(choice, modelReady = false, onChange = { choice = it }) { Text("filen", modifier = Modifier.testTag("files")) } }

    @Test fun everyValueOfTheProfileMakesItTheUsersOwn() {
        options()
        assertFalse("folded", ui.has("files") || ui.has("prop:asrChars"))
        ui.tap("asr:advanced")
        assertTrue(ui.has("files"))
        // the slider, where three quarters of the way is, how near, and the value it sets
        class Value(val tag: String, val at: Double, val near: Double, val of: (CaptionProfile) -> Number)
        val values = listOf(
            Value("asrChars", 49.0, 1.0) { it.maxChars }, Value("asrTargetCps", 20.0, 0.5) { it.targetCps },
            Value("asrMaxCps", 25.0, 0.5) { it.maxCps }, Value("asrMinSeconds", 2.325, 0.1) { it.minSeconds },
            Value("asrMaxSeconds", 9.25, 0.5) { it.maxSeconds }, Value("asrGap", 9.0, 1.0) { it.gapFrames },
            Value("asrPause", 1.15, 0.05) { it.pause }, Value("asrLongPause", 2.3, 0.05) { it.longPause },
            Value("asrExtension", 1.5, 0.1) { it.extension }, Value("asrSnapSeconds", 0.375, 0.02) { it.snapSeconds },
        )
        for (v in values) {
            ui.change { choice = AutoCaptionChoice("en") }
            ui.slide(v.tag)
            assertEquals(v.tag, CaptionPreset.CUSTOM, choice.preset)
            assertEquals(v.tag, v.at, v.of(choice.profile).toDouble(), v.near + 1e-6)
        }
        ui.change { choice = AutoCaptionChoice("en") }
        ui.slide("asrLines", 1f)
        assertEquals(CaptionProfile.TV.copy(maxLines = 3), choice.profile)
        ui.change { choice = AutoCaptionChoice("en") }
        ui.tap("asr:balance")
        assertEquals(CaptionProfile.TV.copy(balance = false), choice.profile)
    }

    /** The value that is changed stays; the other of its pair goes along rather than the two crossing. */
    @Test fun aValueTakesTheOtherOfItsPairAlong() {
        options()
        ui.tap("asr:advanced")
        ui.slide("asrTargetCps", 1f)
        assertEquals(24.0 to 24.0, choice.profile.targetCps to choice.profile.maxCps)
        ui.slide("asrMaxCps", 0f)
        assertEquals(10.0 to 10.0, choice.profile.targetCps to choice.profile.maxCps)
        ui.slide("asrMinSeconds", 1f)
        ui.slide("asrMaxSeconds", 0f)
        assertEquals(1.0 to 1.0, choice.profile.minSeconds to choice.profile.maxSeconds)
        ui.slide("asrPause", 1f)
        assertEquals(1.5 to 1.5, choice.profile.pause to choice.profile.longPause)
    }

    @Test fun aProfileChosenIsWhatTheNextChangeStartsFrom() {
        options()
        ui.tap("asr:profile")
        ui.press("asr:profile:SOCIAL")
        assertEquals(CaptionProfile.SOCIAL, choice.profile)
        ui.tap("asr:advanced")
        ui.slide("asrLines", 1f)
        assertEquals(CaptionProfile.SOCIAL.copy(maxLines = 3), choice.custom)
        ui.tap("asr:profile")
        ui.press("asr:profile:VERBATIM")
        assertEquals(CaptionProfile.VERBATIM, choice.profile)
        assertEquals("the own one is kept", 3, choice.custom.maxLines)
    }

    @Test fun theLanguageDecidesWhichChoicesThereAre() {
        choice = AutoCaptionChoice("sv")
        options()
        assertTrue(ui.has("asr:text0"))
        assertFalse("not for condensed text", ui.has("asr:tier2"))
        ui.tap("asr:text1")
        ui.tap("asr:tier2")
        assertEquals("each kind of text has its own quality", 2 to 1, choice.verbatimTier to choice.condensedTier)
        ui.tap("asr:text0")
        assertTrue(choice.condensed)
        assertEquals(1, choice.tier)
        ui.tap("asr:lang")
        ui.press("asr:lang:en")
        assertEquals("en", choice.language)
        assertFalse(ui.has("asr:text0"))
        assertTrue(ui.has("asr:tier2"))
    }

    // ---------------------------------------------------------------- the model's file

    @Test fun theModelsFileIsDeletedOnlyAfterTheQuestion() {
        val condensed = AutoCaptionChoice("sv").model
        val shared = AutoCaptionChoice("sv", wantsCondensed = false).model
        var model by mutableStateOf(condensed)
        var ready by mutableStateOf(false)
        var deleted = 0
        ui.show { CaptionModelFile(model, ready, hasPartial(f.context, model)) { deleted++; ready = false } }
        assertFalse("no file, no button", ui.has("asr:delete"))
        val file = SpeechModels.file(f.context, shared).apply { parentFile?.mkdirs(); writeText("modell") }
        ui.change { ready = true }
        ui.tap("asr:delete")
        rule.onNodeWithText(Str.t(R.string.autocaps_model_delete_body)).assertExists()
        ui.change { model = shared }
        assertFalse("another model: not asked about", ui.has("asr:deleteConfirm"))
        ui.tap("asr:delete")
        rule.onNodeWithText(Str.t(R.string.autocaps_model_delete_body_shared)).assertExists()
        rule.onNodeWithText(Str.t(R.string.titleui_cancel)).performClick()
        ui.settle()
        assertTrue(file.exists() && deleted == 0 && !ui.has("asr:deleteConfirm"))
        ui.tap("asr:delete")
        ui.press("asr:deleteConfirm")
        assertFalse(file.exists())
        assertEquals(1, deleted)
        assertFalse(ui.has("asr:delete"))
    }

    @Test fun aStoppedDownloadIsKnownByWhatItLeft() {
        val m = AutoCaptionChoice("sv").model
        assertFalse(hasPartial(f.context, m))
        for (end in listOf(".part", ".source", ".source.part")) {
            val left = File(SpeechModels.file(f.context, m).path + end).apply { parentFile?.mkdirs(); writeText("") }
            assertFalse("$end: nothing came", hasPartial(f.context, m))
            left.writeText("halva")
            assertTrue(end, hasPartial(f.context, m))
            assertTrue(left.delete())
        }
    }

    // ---------------------------------------------------------------- replacing

    @Test fun onlyTheLinesAskedAboutAreReplaced() {
        val s = EditorState(emptyList()).apply { captions = listOf(UiCaption(1, 0f, 1f, "Ett", 10), UiCaption(2, 0f, 1f, "Annat", 11)) }
        val tracks = listOf(CaptionTrackUi(10, "Tal", 1, true), CaptionTrackUi(11, "Annat", 1, true), CaptionTrackUi(12, "Tomt", 0, true))
        assertNull(AutoReplace.of(s, tracks, null))
        assertNull(AutoReplace.of(s, tracks, 99))
        assertNull("an empty track is filled without a question", AutoReplace.of(s, tracks, 12))
        val asked = checkNotNull(AutoReplace.of(s, tracks, 10))
        val again = ArrayList<AutoReplace?>()
        s.captions = s.captions.map { if (it.id == 2L) it.copy(text = "Ändrat") else it }
        assertTrue("another track's lines don't matter", autoReplaceStands(s, tracks, asked) { again += it })
        // (with nowhere to say it, it is refused all the same)
        s.captions = s.captions.map { if (it.id == 1L) it.copy(text = "Två") else it }
        assertFalse(autoReplaceStands(s, tracks, asked) { again += it })
        assertEquals(listOf("Två"), again.single()!!.lines.map { it.text })
        assertFalse(autoReplaceStands(s, tracks.drop(1), asked) { again += it })
        assertNull("the track is gone", again.last())
        s.captionWrite.showProject(s, "ett annat")
        s.captions = asked.lines
        assertFalse("another project's track with the same id", autoReplaceStands(s, tracks, asked) { again += it })
        assertNull(again.last())
    }

    // ---------------------------------------------------------------- the check

    @Test fun theCheckGoesBackwardsRoundAndOpensWhereItCameFrom() {
        f.openFilm()
        val toReview = listOf(f.caption(400), f.caption(401))
        var review by mutableStateOf(CaptionReview(2, emptyList(), 12.0))
        var edits = 0
        ui.show { CaptionReviewLine(f.state, review, CaptionsPart.EXISTING) { edits++ } }
        assertTrue(ui.has("asr:review"))
        assertFalse("all fine: nothing to step to", ui.has("asr:reviewNext") || ui.has("asr:reviewCount"))
        ui.change { review = CaptionReview(2, toReview, 12.0); f.state.playhead = 0f; f.state.playing = true }
        ui.tap("asr:reviewPrev")
        assertEquals("none before the playhead: the last", 401L, f.state.selectedCaption)
        assertEquals(2f, f.state.playhead, 1e-4f)
        assertFalse(f.state.playing)
        assertEquals(40L, f.state.captionTrack)
        ui.tap("asr:reviewPrev")
        assertEquals(400L, f.state.selectedCaption)
        ui.tap("asr:reviewPrev")
        assertEquals("round to the last", 401L, f.state.selectedCaption)
        ui.tap("asr:reviewEdit")
        assertTrue(f.state.captionWriteShown)
        assertEquals(CaptionsPart.EXISTING, f.state.captionWrite.back)
        assertEquals(1, edits)
    }

    /** A run whose words are already heard: no model is needed. */
    private class Heard : AutoCaptions.CaptionProject {
        override fun sameLoad() = true
        override fun importedTrack() = 40L
        override fun alignmentUnavailable() = true
        override suspend fun heard(sound: SpeechSource) = HeardWords(listOf(SpeechLine(1.5, 1.9, "hej"), SpeechLine(2.0, 2.4, "allihop")))
        override suspend fun import(srt: File) = true
        override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("all of it is heard")
    }

    @Test fun theCheckShowsOnTheTrackTheRunFilledOnly() {
        f.openFilm()
        f.run { newCaptionTrack("Engelska") {} }
        f.run { setCaptionText(400, "hej allihop") }
        val other = f.controller.captionTracks.first { it.id != 40L }.id
        f.state.captionTrack = 40L
        ui.show { CaptionReviewRow(f.state, f.controller, CaptionsPart.EXISTING) {} }
        assertFalse("no run yet", ui.has("asr:review"))
        rule.runOnIdle { AutoCaptions.captions(f.context, f.seq.audio.first().clips.take(1), Heard()) }
        until { !AutoCaptions.running }
        ui.settle()
        assertNotNull(AutoCaptions.report)
        assertTrue(ui.has("asr:review"))
        ui.change { f.state.captionTrack = other }
        assertFalse(ui.has("asr:review"))
        ui.change { f.state.captionTrack = 40L }
        assertTrue(ui.has("asr:review"))
    }

    @Test fun replacingWithoutANewTrackHasTwoAnswers() {
        var replaced = 0
        var left = 0
        ui.show { AutoReplaceDialog(AutoReplace(null, 10, "Intervjun", 3, emptyList()), { left++ }, null) { replaced++ } }
        assertFalse(ui.has("asr:newTrack"))
        assertEquals("the track is named", 1, rule.onAllNodesWithText("Intervjun", substring = true).fetchSemanticsNodes().size)
        rule.onNodeWithText(Str.t(R.string.titleui_cancel)).performClick()
        assertEquals(0 to 1, replaced to left)
        ui.press("asr:replace")
        assertEquals(1 to 1, replaced to left)
    }
}
