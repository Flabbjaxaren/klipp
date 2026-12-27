package se.gendut.klipp

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class CaptionPreviewTest {
    @get:Rule val rule = createComposeRule()

    private fun editor() = EditorState(emptyList()).apply {
        captions = listOf(UiCaption(1, 0f, 1f, "Första"), UiCaption(2, 1f, 3f, "Andra"), UiCaption(3, 3f, 4f, "Sista"))
        openCaptionWrite(this, 2, keyboard = true)
        keyboard(true)
        playhead = 3.5f // the selected line, not the one under the playhead
        loop = true
    }

    @Test fun splitFromMenuKeepsFocusAtStartOfRightText() {
        val s = editor()
        s.captions = s.captions.map { if (it.id == 2L) it.copy(text = "Två ord") else it }
        var finish: (() -> Unit)? = null
        s.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(0, "Text", 3, true)) }) {
            override fun splitAtCaptionCaret(expected: UiCaption, gap: Int, done: (Long?) -> Unit) {
                finish = {
                    s.captions = s.captions.map { if (it.id == 2L) it.copy(end = 2f, text = "Två") else it } +
                        UiCaption(4, 2f, 3f, "ord")
                    done(4)
                }
            }
        }
        s.hasCaptionLane = true
        rule.setContent { KlippTheme { CaptionInspector(s) } }
        val text = rule.onNodeWithTag("captionText")
        text.assertIsFocused().performTextInputSelection(androidx.compose.ui.text.TextRange(3))
        rule.onNodeWithTag("captionWriteMore").performClick()
        rule.onNodeWithTag("captionSplitCursor").performClick()
        text.assertIsFocused()
        rule.runOnIdle { finish!!() }
        text.assertIsFocused().assertTextEquals("ord")
        text.performTextInput("N")
        text.assertTextEquals("Nord")
    }

    @Test fun cursorSplitWaitsForSuccessAndNeverCrossesProjects() {
        val s = editor()
        s.captions = s.captions.map { if (it.id == 2L) it.copy(text = "Två ord") else it }
        val typing = CaptionTyping().apply { current = { "Två ord" } }
        val replies = mutableListOf<(Long?) -> Unit>()
        val backend = object : PropsBackend by FakeProps() {
            override fun splitAtCaptionCaret(expected: UiCaption, gap: Int, done: (Long?) -> Unit) {
                assertEquals(2L, expected.id)
                assertEquals(1, gap)
                replies += done
            }
        }
        fun cut() = splitAtCursor(s, backend, typing, 2L,
            androidx.compose.ui.text.input.TextFieldValue("Två ord", androidx.compose.ui.text.TextRange(3)))
        cut()
        cut()
        assertEquals(1, replies.size)
        replies.removeAt(0)(null)
        assertFalse(typing.busy)
        assertEquals(2L, s.selectedCaption)
        cut()
        replies.removeAt(0)(3L)
        assertEquals(3L, s.selectedCaption)
        assertEquals(3L, s.captionWrite.cursorAtStart)
        openCaptionWrite(s, 2, keyboard = true)
        s.keyboard(true)
        cut()
        s.captionWrite.showProject(s, "different")
        val before = s.selectedCaption
        replies.removeAt(0)(3L)
        assertEquals(before, s.selectedCaption)
    }

    @Test fun contextIsWholeFramesAndProgressOnlyCoversTheLine() {
        for ((fps, frames) in listOf(23.976 to 8, 24.0 to 8, 25.0 to 8, 29.97 to 9, 30.0 to 9, 50.0 to 15, 60.0 to 18)) {
            for (end in listOf(2f, 4f)) {
                val line = UiCaption(1, end - 1f, end, "Hej")
                val preview = CaptionPreview(line, 9f, fps, null)
                assertEquals(kotlin.math.ceil(end * fps).toLong() + frames, Math.round(preview.end * fps))
                assertEquals(kotlin.math.ceil(line.start * fps).toLong() - frames, Math.round(preview.start * fps))
                assertEquals(0f, preview.progress(line.start), 0f)
                assertEquals(1f, preview.progress(line.end), 0f)
            }
        }
    }

    @Test fun replayReturnsToTheFirstVisibleFrameAfterASharedEdge() {
        val line = UiCaption(2, 2.01f, 4f, "Ny rad")
        assertEquals(2.04, CaptionPreview(line, 6f, 25.0, null).returnTime, 1e-8)
        assertEquals(61 / 29.97, CaptionPreview(line, 6f, 29.97, null).returnTime, 1e-8)
        assertEquals(2.0, CaptionPreview(line.copy(end = 2.012f), 6f, 25.0, null).returnTime, 1e-8)
    }

    @Test fun returningFromTheListenDoesNotResumeTheOldAudioSession() {
        val mix = se.gendut.klipp.engine.mix.MixStarts()
        val stop = CaptionReturn()
        val s = editor()
        s.transportPlay()
        assertTrue(s.finishCaptionPreview(3.35))
        var playerPosition = 3.35
        stop.finish(playerPosition, { mix.paused(it, 0) }) { playerPosition = s.playhead.toDouble() }
        if (!stop.alreadyPaused(false)) mix.paused(playerPosition, 0)
        s.transportPlay(wholeTimeline = true)
        assertTrue(mix.starting(true, s.playhead.toDouble(), false, 0))
        assertFalse(stop.alreadyPaused(false))
        stop.finish(3.35, { mix.paused(it, 0) }) {}
        stop.starting()
        assertFalse(stop.alreadyPaused(false))
    }

    @Test fun playsOnceWithContextAndCanBeRepeated() {
        val s = editor()
        repeat(2) {
            s.transportPlay()
            assertTrue(s.playing)
            val p = checkNotNull(s.captionPreview)
            assertEquals(2L, p.id)
            assertEquals(0.68f, s.playhead, 0.0001f)
            assertEquals(3.32, p.end, 0.0001)
            assertEquals(0f, p.progress(-1f), 0f)
            assertEquals(0.5f, p.progress(2f), 0.0001f)
            assertEquals(1f, p.progress(7f), 0f)
            assertFalse(s.finishCaptionPreview(3.29))
            assertTrue(s.finishCaptionPreview(3.38))
            assertEquals(1f, s.playhead, 0.0001f)
            assertFalse(s.playing)
            assertNull(s.captionPreview)
            assertTrue(s.loop)
            assertEquals(2L, s.selectedCaption)
        }
    }

    @Test fun endsOfTheFilmAndInterruption() {
        val s = editor()
        openCaptionWrite(s, 1, keyboard = true)
        s.transportPlay()
        assertEquals(0f, s.playhead, 0f)
        s.playing = false
        assertNull(s.captionPreview)
        assertFalse(s.finishCaptionPreview(5.0))
        openCaptionWrite(s, 3, keyboard = true)
        s.transportPlay()
        assertEquals(4.0, s.captionPreview!!.end, 0.0)
        assertTrue(s.finishCaptionPreview(3.99, ended = true))
        assertFalse(s.playing)
        assertEquals(3f, s.playhead, 0f)
        s.playhead = s.projectEnd
        s.keyboard(false)
        s.transportPlay()
        assertTrue(s.playing)
        assertNull(s.captionPreview)
        assertEquals(0f, s.playhead, 0f)
    }

    @Test fun tapPausesAndHoldingTheSameButtonPlaysTheTimeline() = controls(false)
    @Test fun theSimplePlayerHasTheSameGestures() = controls(true)
    private fun controls(simple: Boolean) {
        val s = editor().apply { this.simple = simple }
        rule.setContent { KlippTheme { Transport(s) } }
        val play = rule.onNodeWithTag(if (simple) "simple:play" else "transportPlay")
        if (!simple) play.assertContentDescriptionEquals("Spela undertext")
        play.performClick()
        rule.waitForIdle()
        assertNotNull(s.captionPreview)
        if (!simple) play.assertContentDescriptionEquals("Pausa")
        play.performClick()
        rule.waitForIdle()
        assertFalse(s.playing)
        assertNull(s.captionPreview)
        rule.runOnIdle { s.playhead = 2.5f }
        play.performTouchInput { longClick() }
        rule.waitForIdle()
        assertTrue(s.playing)
        assertEquals(2.5f, s.playhead, 0f)
        assertNull(s.captionPreview)
        assertTrue(s.loop)
    }

    @Test fun leavingTypingStopsOnlyTheBoundedPlay() {
        val s = editor()
        rule.setContent { CaptionWriteKeeper(s, "film") }
        rule.runOnIdle { s.transportPlay() }
        rule.runOnIdle { s.keyboard(false) }
        rule.waitForIdle()
        assertFalse(s.playing)
        rule.runOnIdle { s.keyboard(true); s.transportPlay(wholeTimeline = true) }
        rule.runOnIdle { s.keyboard(false) }
        rule.waitForIdle()
        assertTrue(s.playing)
    }

    @Test fun lateAnswersCannotChangeTheDestinationOrCrossProjects() {
        val s = editor().apply { captionWrite.showProject(this, "first") }
        val answers = mutableListOf<() -> Unit>()
        val backend = object : PropsBackend by FakeProps() {
            override fun afterCaptionEdits(done: () -> Unit) { answers += done }
        }
        val typing = CaptionTyping().apply { current = { "Andra" } }
        fun tap(id: Long) = switchTypedCaption(s, backend, typing, 2, id)
        tap(1)
        s.transportPlay()
        s.playing = false
        answers.removeAt(0)()
        assertEquals(2L, s.selectedCaption)
        tap(1)
        tap(3)
        answers.removeAt(0)()
        assertEquals(2L, s.selectedCaption)
        answers.removeAt(0)()
        assertEquals(3L, s.selectedCaption)
        openCaptionWrite(s, 2, keyboard = true)
        tap(1)
        s.captionWrite.showProject(s, "another")
        answers.removeAt(0)()
        assertEquals(2L, s.selectedCaption)
        tap(3)
        typing.current = { "Still typing" }
        answers.removeAt(0)()
        assertEquals(2L, s.selectedCaption)
    }

    @Test fun doneSupersedesAPendingTap() = supersede("captionDone")
    @Test fun cancelSupersedesAPendingTap() = supersede("captionCancel")
    @Test fun touchingTheSameLineSupersedesAPendingTap() = supersede("same")
    @Test fun draggingSupersedesAPendingTap() = supersede("drag")

    private fun supersede(action: String) {
        val s = editor()
        val answers = mutableListOf<() -> Unit>()
        s.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(0, "Text", 3, true)) }) {
            override fun afterCaptionEdits(done: () -> Unit) { answers += done }
        }
        s.hasCaptionLane = true
        s.timelineZoom.floatValue = 50f * rule.density.density
        rule.setContent { KlippTheme { CaptionInspector(s) } }
        val strip = rule.onNodeWithTag("placementStrip")
        val lane = rule.onNodeWithTag("captionLaneHead").fetchSemanticsNode().boundsInRoot
        val y = lane.center.y - strip.fetchSemanticsNode().boundsInRoot.top
        fun at(t: Float) = Offset(t * s.timelineZoom.floatValue, y)
        strip.performTouchInput { click(at(3.5f)) }
        rule.waitForIdle()
        assertNotNull(s.captionWrite.switchRequest)
        when (action) {
            "same" -> strip.performTouchInput { click(at(2f)) }
            "drag" -> strip.performTouchInput { down(at(2f)); moveTo(at(2.7f)); up() }
            else -> rule.onNodeWithTag(action).performClick()
        }
        rule.runOnIdle { answers.toList().forEach { it() } }
        assertEquals(2L, s.selectedCaption)
        assertNull(s.captionWrite.switchRequest)
    }

    @Test fun changingLineKeepsTheEditorAndReplaysTheNewLineOnlyAfterSaving() {
        val s = editor()
        var refuse = true
        val undoSessions = mutableListOf<Any?>()
        s.props = object : PropsBackend by FakeProps().apply({ tracks = listOf(CaptionTrackUi(0, "Text", 3, true)) }) {
            override fun setCaptionText(id: Long, text: String, session: Any?) {
                if (refuse) return
                undoSessions += session
                s.captions = s.captions.map { if (it.id == id) it.copy(text = text) else it }
            }
        }
        s.hasCaptionLane = true
        s.timelineZoom.floatValue = 50f * rule.density.density
        rule.setContent { KlippTheme {
            androidx.compose.foundation.layout.Column {
                Transport(s)
                CaptionInspector(s)
            }
        } }
        val text = rule.onNodeWithTag("captionText")
        text.assertIsFocused()
        val field = text.fetchSemanticsNode().id
        fun tapAt(seconds: Float) {
            val strip = rule.onNodeWithTag("placementStrip")
            val lane = rule.onNodeWithTag("captionLaneHead").fetchSemanticsNode().boundsInRoot
            val y = lane.center.y - strip.fetchSemanticsNode().boundsInRoot.top
            strip.performTouchInput { click(Offset(seconds * s.timelineZoom.floatValue, y)) }
            rule.waitForIdle()
        }
        tapAt(2f)
        assertEquals(2f, s.playhead, 0.001f)
        assertEquals(2L, s.selectedCaption)
        text.assertIsFocused()
        text.performTextReplacement("Redigerad")
        tapAt(3.5f)
        assertEquals(2L, s.selectedCaption)
        text.assertTextEquals("Redigerad").assertIsFocused()
        refuse = false
        tapAt(3.5f)
        assertEquals(3L, s.selectedCaption)
        assertEquals(3f, s.playhead, 0f)
        assertEquals("Redigerad", s.captions[1].text)
        assertEquals(field, text.fetchSemanticsNode().id)
        text.assertTextEquals("Sista").assertIsFocused()
        text.performTextInput("!")
        rule.mainClock.advanceTimeBy(800)
        rule.waitForIdle()
        assertEquals("Sista!", s.captions.last().text)
        assertEquals(2, undoSessions.distinct().size)
        rule.onNodeWithTag("transportPlay").performClick()
        rule.waitForIdle()
        text.assertIsFocused()
        assertEquals(3L, s.captionPreview?.id)
        assertEquals(2.68f, s.playhead, 0.0001f)
        rule.runOnIdle { s.playing = false }
        rule.onNodeWithTag("captionCancel").performClick()
        rule.waitForIdle()
        assertEquals(listOf("Första", "Redigerad", "Sista"), s.captions.map { it.text })
    }
}

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [ProjectCoverageEngineShadow::class])
class CaptionPreviewSyncTest {
    @get:Rule(order = 0) val project = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = androidx.compose.ui.test.junit4.v2.createComposeRule()

    @Test fun anExistingLoopCannotOverrideTheListenAndAStartErrorClearsItsBoundary() {
        project.openFilm()
        val s = project.state
        val playback = players.program()
        val activity = players.activity()
        val errors = mutableListOf<String>()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalContext provides activity) {
                PlaybackSync(project.controller, playback, s, loopRange = { 0.0..0.5 }, onError = { errors += it })
            }
        }
        rule.k75Step()
        s.captions = listOf(UiCaption(20, 2f, 4f, "Hej"))
        openCaptionWrite(s, 20, keyboard = true)
        s.keyboard(true)
        s.loop = true
        s.transportPlay()
        rule.k75Step()
        assertTrue("missing media", errors.isNotEmpty())
        assertEquals(1.68f, s.playhead, 0.001f)
        assertFalse(s.playing)
        assertNull(s.captionPreview)
        assertTrue(s.loop)
        assertEquals(Long.MAX_VALUE, playback.loopBoundaryUs)
    }
}
