package se.gendut.klipp

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class PlacementTest {
    @get:Rule val rule = createComposeRule()

    @Test fun timingMovesOnlyThePlayhead() {
        val state = EditorState().apply { props = FakeProps(); playhead = 3f }
        val clips = state.clips
        val open = mutableStateOf(true)
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            if (open.value) TitleSheet(state) { open.value = false }
        } } }
        rule.onNodeWithTag("placementStrip").assertDoesNotExist()
        rule.onNodeWithTag("choosePlacement").performClick()
        val strip = rule.onNodeWithTag("placementStrip")
        strip.assertIsDisplayed()
        assertTrue(strip.fetchSemanticsNode().boundsInRoot.bottom <=
            rule.onNodeWithTag("titleSheet").fetchSemanticsNode().boundsInRoot.top + 1)
        strip.performTouchInput { click(center) }
        rule.runOnIdle {
            assertNotEquals(3f, state.playhead)
            assertFalse(state.scrubbing)
            assertSame(clips, state.clips)
            assertNotNull(state.panelReserve)
        }
        rule.onNodeWithTag("choosePlacement").performClick()
        strip.assertDoesNotExist()
        rule.runOnIdle { open.value = false }
        rule.runOnIdle { assertNull(state.panelReserve) }
    }

    @Test fun writingKeepsDraftAcrossPartsAndDoesNotCoverTheStrip() {
        val state = EditorState().apply { props = FakeProps(); captionDraft = "Min rad" }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { CaptionsSheet(state) {} } } }
        rule.onNodeWithTag("capsPart:write").performClick()
        rule.onNodeWithTag("placementStrip").assertIsDisplayed()
        rule.onNodeWithTag("captionWriteAdd").assertIsDisplayed()
        rule.onNodeWithTag("capsPart:speech").performClick()
        rule.onNodeWithTag("placementStrip").assertDoesNotExist()
        rule.onNodeWithTag("capsPart:write").performClick()
        rule.onNodeWithTag("placementStrip").assertIsDisplayed()
        rule.runOnIdle { assertEquals("Min rad", state.captionDraft) }
    }

    @Test fun inputHasBoundsAndUsesFrameGrid() {
        assertEquals(0f, placementTime(0f, -23f, 20f, 6f))
        assertEquals(6f, placementTime(5f, 40f, 20f, 6f))
        assertEquals(snapFrame(2.31f), placementTime(2f, 31f, 100f, 9f))
        assertEquals(52, panelStripHeight(200f))
        assertEquals(100, panelStripHeight(430f))
    }

    @Test fun trackChoiceHonoursLocksAndCurrentTrack() {
        val state = EditorState(emptyList())
        val track = AudioPlacement(state).suggest(state.playhead, 1.0)!!
        assertEquals(state.tracks.audioRow(track),
            placementRows(Placement(state, PanelTask.SOUND, audioIndex = track)).first())
        state.trackStates = state.trackStates.map { it.copy(locked = true) }
        assertNull(AudioPlacement(state).suggest(state.playhead, 1.0))
    }

    @Test fun countdownAndRecordingKeepTheirSpaceAndBlockSeeking() {
        val state = EditorState().apply { playhead = 3f }
        val vo = VoiceOverUi()
        var behind = 0
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            Box(Modifier.fillMaxSize().clickable { behind++ })
            VoiceSheet(vo, state) {}
        } } }
        val strip = rule.onNodeWithTag("placementStrip")
        val top = strip.fetchSemanticsNode().boundsInRoot.top
        rule.runOnIdle { vo.phase = 3 }
        rule.onNodeWithTag("voCancel").assertIsDisplayed()
        assertEquals(top, strip.fetchSemanticsNode().boundsInRoot.top, 1f)
        rule.runOnIdle { vo.phase = -1 }
        rule.onNodeWithTag("voStop").assertIsDisplayed()
        assertEquals(top, strip.fetchSemanticsNode().boundsInRoot.top, 1f)
        strip.performTouchInput { click(center) }
        rule.runOnIdle { assertEquals(3f, state.playhead); assertEquals(0, behind) }
    }

    @Test fun manualHeightSurvivesAChangeOfTask() {
        val state = EditorState().apply { props = FakeProps() }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { CaptionsSheet(state) {} } } }
        rule.onNodeWithTag("capsPart:write").performClick()
        rule.onNodeWithTag("placementStrip").assertIsDisplayed()
        rule.onNodeWithTag("dockHandle").performClick()
        rule.onNodeWithTag("placementStrip").assertDoesNotExist()
        rule.onNodeWithTag("capsPart:speech").performClick()
        rule.onNodeWithTag("capsPart:write").performClick()
        rule.onNodeWithTag("placementStrip").assertDoesNotExist()
        rule.onNodeWithTag("dockHandle").performClick()
        rule.onNodeWithTag("placementStrip").assertIsDisplayed()
    }

    @Test @Config(qualifiers = "sv-w360dp-h640dp-xhdpi")
    fun smallScreenKeepsTitleActionsReachable() {
        val state = EditorState().apply { props = FakeProps() }
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) { TitleSheet(state) {} } } }
        rule.onNodeWithTag("choosePlacement").performClick()
        rule.onNodeWithTag("placementStrip").assertIsDisplayed()
        rule.onNodeWithTag("title:add").assertIsDisplayed()
        rule.onNodeWithTag("choosePlacement").assertIsDisplayed()
    }
    @Test fun editPageKeepsOneTimelineAndRestoresTheTools() {
        val state = EditorState().apply { props = FakeProps(); playhead = 3f }
        val vo = VoiceOverUi()
        val open = mutableStateOf(true)
        val clips = state.clips
        val toast = Toaster()
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize()) {
            EditPage(state, Tool.SELECT, {}, toast)
            if (open.value) androidx.compose.runtime.CompositionLocalProvider(LocalPlacementHost provides true) {
                VoiceSheet(vo, state) { open.value = false }
            }
        } } }
        rule.onAllNodesWithTag("timeline").assertCountEquals(1)
        rule.onNodeWithTag("appSettings").assertDoesNotExist()
        val lane = rule.onNodeWithTag("placementStrip")
        val zoom = rule.runOnIdle { state.timelineZoom.floatValue }
        assertTrue(lane.fetchSemanticsNode().boundsInRoot.bottom <= rule.onNodeWithTag("voiceSheet").fetchSemanticsNode().boundsInRoot.top + 1)
        rule.onNodeWithTag("placeRow:A1").performClick()
        rule.runOnIdle { assertEquals(0, vo.track) }
        rule.onNodeWithTag("voTrack:2").performClick()
        rule.runOnIdle { assertEquals(2, vo.track) }
        lane.performTouchInput { swipeLeft() }
        rule.runOnIdle {
            assertSame(clips, state.clips)
            assertFalse(state.scrubbing)
            assertEquals(zoom, state.timelineZoom.floatValue)
            vo.phase = 2
        }
        val ph = rule.runOnIdle { state.playhead }
        lane.performTouchInput { click(centerRight) }
        rule.runOnIdle { assertEquals(ph, state.playhead); vo.phase = 0; open.value = false }
        rule.onNodeWithTag("placementStrip").assertDoesNotExist()
        rule.onNodeWithTag("appSettings").assertIsDisplayed()
        rule.runOnIdle { assertNull(state.placementView); assertNull(state.panelReserve) }
    }

    @Test fun shortViewportKeepsTheDestinationEvenForHighTrackNumbers() {
        val state = EditorState(emptyList())
        val p = Placement(state, PanelTask.SOUND, audioIndex = 2)
        assertEquals(listOf(state.tracks.audioRow(2)), placementLanes(p, 40f))
        val full = placementLanes(p, 225f)
        assertTrue(state.tracks.v1Row in full && state.tracks.a1Row in full)
        assertEquals(full.distinct(), full)
    }

    @Test fun voicePrioritisesExistingSoundOverAnEmptyTrackInLandscape() {
        val audio = DEFAULT_TRACKS.audioRow(1)
        val state = EditorState(listOf(Clip(1, "Sound", ClipKind.AUDIO, audio, 0f, 4f, 0f, 4f, 0)))
        val p = Placement(state, PanelTask.VOICE, audioIndex = 2)
        assertEquals(listOf(state.tracks.audioRow(2), audio, state.tracks.v1Row), placementLanes(p, 109f))
    }

    @Test fun pinchChangesProjectZoomButNeverMovesAClip() {
        val state = EditorState().apply { props = FakeProps(); playhead = 3f }
        val clips = state.clips
        val vo = VoiceOverUi()
        rule.setContent { KlippTheme { Timeline(state, Tool.RAZOR, Modifier.fillMaxSize(),
            Placement(state, PanelTask.VOICE, audioIndex = vo.track, voice = vo, recording = vo.phase != 0)) } }
        val zoom = rule.runOnIdle { state.timelineZoom.floatValue }
        fun zoomIn() = rule.onNodeWithTag("placementStrip").performTouchInput {
            val a = Offset(90f, 0f)
            val b = Offset(250f, 0f)
            pinch(center - a, center - b, center + a, center + b, durationMillis = 400)
        }
        zoomIn()
        val after = rule.runOnIdle {
            assertSame(clips, state.clips)
            assertTrue(state.timelineZoom.floatValue > zoom)
            vo.phase = -1
            state.timelineZoom.floatValue
        }
        zoomIn()
        rule.runOnIdle {
            assertSame(clips, state.clips)
            assertEquals(after, state.timelineZoom.floatValue, 0f)
        }
    }

    @Test fun voiceSnapsToCutsAndMarkersAndRespectsTheMagnet() {
        val clips = listOf(
            Clip(1, "left", ClipKind.VIDEO, 2, 0f, 3f, 0f, 10f, 0),
            Clip(2, "right", ClipKind.VIDEO, 2, 3f, 3f, 0f, 10f, 0)
        )
        val state = EditorState(clips).apply { playhead = 1f; markers = listOf(5f); magnet = true }
        val vo = VoiceOverUi()
        val p = Placement(state, PanelTask.VOICE, voice = vo)
        rule.setContent { KlippTheme { PlacementInput(p, 100f, { 0f }, Modifier.fillMaxSize()) } }
        val lane = rule.onNodeWithTag("placementStrip")
        lane.performTouchInput { click(Offset(288f, 80f)) }
        rule.runOnIdle { assertEquals(3f, state.playhead, 0f) }
        lane.performTouchInput { swipe(Offset(320f, 80f), Offset(488f, 80f)) }
        rule.runOnIdle { assertEquals(5f, state.playhead, 0f); state.magnet = false }
        lane.performTouchInput { click(Offset(288f, 80f)) }
        rule.runOnIdle {
            assertEquals(snapFrame(2.88f), state.playhead, 0f)
            state.magnet = true
            state.centerPlayhead = true
            state.playhead = 1f
        }
        lane.performTouchInput { swipe(Offset(500f, 80f), Offset(310f, 80f)) }
        rule.runOnIdle {
            assertEquals(3f, state.playhead, 0f)
            assertFalse(state.scrubbing)
            vo.phase = 2
        }
        lane.performTouchInput { click(Offset(500f, 80f)) }
        rule.runOnIdle { assertEquals(3f, state.playhead, 0f); assertSame(clips, state.clips) }
    }

    /** Write's strip, also as it is with the keyboard up: the start, the markers and the chosen track's captions – no clip, no other track. */
    @Test fun writeSnapsOnlyToWhatItsStripIsAbout() {
        val clips = listOf(
            Clip(1, "left", ClipKind.VIDEO, 2, 0f, 3f, 0f, 10f, 0),
            Clip(2, "right", ClipKind.VIDEO, 2, 3f, 5f, 0f, 10f, 0)
        )
        val state = EditorState(clips).apply {
            playhead = 1f; markers = listOf(5f); magnet = true
            captions = listOf(UiCaption(1, 4f, 7f, "Vald", 7), UiCaption(2, 1f, 2f, "Annan", 8))
        }
        val track = mutableStateOf(7L)
        val shown = mutableListOf<Float?>()
        rule.setContent { KlippTheme { PlacementInput(Placement(state, PanelTask.CAPTION, captionTrack = track.value, flushCaption = {}),
            100f, { 0f }, Modifier.fillMaxSize(), onSnap = { shown += it }) } }
        val lane = rule.onNodeWithTag("placementStrip")
        fun tap(x: Float): Float { lane.performTouchInput { click(Offset(x, 80f)) }; return rule.runOnIdle { state.playhead } }
        assertEquals("a clip's edge", snapFrame(2.88f), tap(288f), 0f)
        assertEquals("another track", snapFrame(2.1f), tap(210f), 0f)
        assertEquals("a caption", 4f, tap(388f), 0f)
        assertEquals("a marker", 5f, tap(512f), 0f)
        assertEquals("the start", 0f, tap(20f), 0f)
        rule.runOnIdle { shown.clear() }
        lane.performTouchInput { swipe(Offset(320f, 80f), Offset(388f, 80f)) }
        rule.runOnIdle {
            assertEquals(4f, state.playhead, 0f)
            assertEquals("marked while it is held, and not after", listOf(4f, null), shown.distinct())
            assertNull(shown.last())
            state.magnet = false
            shown.clear()
        }
        assertEquals("the magnet off", snapFrame(3.88f), tap(388f), 0f)
        rule.runOnIdle { assertTrue(shown.all { it == null }); state.magnet = true; track.value = 8L }
        assertEquals("another track chosen", 2f, tap(210f), 0f)
    }

    /** Simple mode: Write's magnet frees the playhead there, with the keyboard up too; every other panel snaps as before. */
    @Test fun simpleModesMagnetFreesOnlyWritesPlayhead() {
        // (a cut where the caption begins: the other panels snap to clips, Write to captions)
        val state = EditorState(listOf(
            Clip(1, "a", ClipKind.VIDEO, 2, 0f, 4f, 0f, 10f, 0),
            Clip(2, "b", ClipKind.VIDEO, 2, 4f, 4f, 0f, 10f, 0)
        )).apply {
            simple = true; playhead = 1f; markers = emptyList(); captions = listOf(UiCaption(1, 4f, 7f, "Vald", 7))
            selectedCaption = 1; editingCaption = true
        }
        val write = Placement(state, PanelTask.CAPTION, captionTrack = 7, flushCaption = {})
        val shown = mutableStateOf(write)
        rule.setContent { KlippTheme { PlacementInput(shown.value, 100f, { 0f }, Modifier.fillMaxSize()) } }
        val lane = rule.onNodeWithTag("placementStrip")
        fun tap(): Float { lane.performTouchInput { click(Offset(388f, 80f)) }; return rule.runOnIdle { state.playhead } }
        for (keys in listOf(false, true)) {
            rule.runOnIdle { state.keyboard(keys); shown.value = write; state.writeMagnet = true }
            assertEquals("on, keyboard $keys", 4f, tap(), 0f)
            rule.runOnIdle { state.writeMagnet = false }
            assertEquals("off, keyboard $keys", snapFrame(3.88f), tap(), 0f)
            rule.runOnIdle { shown.value = Placement(state, PanelTask.VOICE, voice = VoiceOverUi()) }
            assertEquals("another panel, keyboard $keys", 4f, tap(), 0f)
        }
    }

    @Test fun aDraggedCaptionSnapsToThePlayheadButNotToItself() {
        val own = UiCaption(1, 4f, 7f, "Vald", 7)
        val state = EditorState(emptyList()).apply { markers = listOf(9f); captions = listOf(own, UiCaption(2, 10f, 12f, "Nästa", 7), UiCaption(3, 1f, 2f, "Annan", 8)) }
        val p = Placement(state, PanelTask.CAPTION, captionTrack = 7, flushCaption = {})
        state.playhead = 5f
        assertEquals(listOf(0f, 9f, 10f, 12f, 5f), writeSnapPoints(p, own))
        for (at in listOf(own.start, own.end, own.end - FRAME)) {
            state.playhead = at
            assertEquals("the playhead at $at", listOf(0f, 9f, 10f, 12f), writeSnapPoints(p, own))
        }
        assertEquals("the playhead itself", listOf(0f, 9f, 4f, 7f, 10f, 12f), writeSnapPoints(p))
    }

    @Test fun pausedMonitorAndPlayerAgreeAcrossCutsAtProjectRates() {
        val saved = projectFps
        val state = EditorState()
        try {
            for (fps in listOf(24000.0 / 1001, 24.0, 25.0, 30000.0 / 1001, 30.0, 50.0, 60000.0 / 1001, 60.0, 120.0)) {
                projectFps = fps
                val cut = 113.0 / fps
                val clips = listOf(
                    se.gendut.klipp.engine.ClipSnap(1, 1, "a", 0.0, cut, 0.0, 1.0, null),
                    se.gendut.klipp.engine.ClipSnap(2, 2, "b", cut, 2.0, 0.0, 1.0, null)
                )
                for (offset in listOf(-1.0, -0.51, -0.49, 0.0, 0.49, 1.0)) {
                    state.playhead = (cut + offset / fps).toFloat()
                    val at = state.monitorTime()
                    val right = offset > -0.5
                    assertEquals(if (right) 2L else 1L, previewClipAt(clips, at, cut + 2.0)?.id)
                    val ms = se.gendut.klipp.engine.CutSeek.ms(at, doubleArrayOf(cut), fps, false)
                    assertEquals(right, ms > cut * 1000)
                    if (right && offset < 0.5) assertEquals(cut, at, 1e-9)
                }
                state.playing = true
                state.playhead = (cut - 0.4 / fps).toFloat()
                assertEquals(state.playhead.toDouble(), state.monitorTime(), 0.0)
                state.playing = false
            }
        } finally { projectFps = saved }
    }
}
