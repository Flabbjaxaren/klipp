package se.gendut.klipp

import android.graphics.Bitmap
import android.view.View
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.After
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
import se.gendut.klipp.K75PropsPaint.shows

/**
 * The strip that places things in time: the rows it shows for each task, the read-only strip of Follow (drawn and
 * scrubbed), its headers, and the gesture surface over the timeline. 3 px per dp; times at 100 px a second.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class K90InspectorPlacementTest {
    @get:Rule val rule = createComposeRule()

    private var fps = 25.0
    @Before fun rate() { fps = projectFps; projectFps = 25.0 }
    @After fun rateBack() { projectFps = fps }

    private val title = Clip(5, "Titel", ClipKind.TITLE, 1, 0f, 3f, 0f, 3f, 0)
    private val film = Clip(6, "Film", ClipKind.VIDEO, 2, 3f, 5f, 0f, 9f, 0)
    private fun sound(id: Long, row: Int, on: Boolean = true) = Clip(id, "Ljud", ClipKind.AUDIO, row, 0f, 4f, 0f, 4f, 0, enabled = on)
    private fun state(vararg clips: Clip) = EditorState(clips.toList()).apply { playhead = 0f; markers = emptyList(); timelineZoom.floatValue = 100f }

    private val strip get() = rule.onNodeWithTag("placementStrip")
    private fun progress(to: Float) { strip.performSemanticsAction(SemanticsActions.SetProgress) { it(to) }; rule.waitForIdle() }

    // ---------------------------------------------------------------- which rows

    @Test fun captionsLieOverTheTrackThatSpeaks() {
        val st = state()
        fun rows(audio: Int? = null) = placementRows(Placement(st, PanelTask.CAPTION, audioIndex = audio))
        assertEquals("nothing is said: over the picture", listOf(-1, 2), rows())
        st.commit(listOf(sound(1, 3), sound(2, 4)))
        assertEquals("the target track", listOf(-1, 3), rows())
        assertEquals("the one asked for", listOf(-1, 4), rows(1))
        assertEquals("nothing on that one: the first that speaks", listOf(-1, 3), rows(2))
        st.trackStates = st.trackStates.mapIndexed { i, t -> if (i == 3) t.copy(muted = true) else t }
        assertEquals("a muted track says nothing", listOf(-1, 4), rows())
        st.commit(listOf(sound(1, 3), sound(2, 4, on = false)))
        assertEquals("nor does a clip that is off", listOf(-1, 2), rows())
    }

    @Test fun titlesFollowAndFiltersHaveTheirOwnRows() {
        val st = state(title, film)
        fun rows(t: PanelTask, clip: Long? = null) = placementRows(Placement(st, t, clipId = clip))
        assertEquals(listOf(0, 2), rows(PanelTask.TITLE))
        assertEquals(listOf(1, 2), rows(PanelTask.FOLLOW, 5))
        assertEquals("the base itself, once", listOf(2), rows(PanelTask.FOLLOW, 6))
        assertEquals("a clip that is gone", listOf(2), rows(PanelTask.FOLLOW, 99))
        assertTrue(rows(PanelTask.FILTER).isEmpty())
        st.targetAudio = 0
        assertEquals("a target that is no sound track: A1", listOf(3, 2), rows(PanelTask.SOUND))
        // the lanes: what is asked for first, A1 for company, and at least one however low the strip is
        assertEquals(listOf(0, 2, 3), placementLanes(Placement(st, PanelTask.TITLE), 200f))
        assertEquals(listOf(3), placementLanes(Placement(st, PanelTask.FILTER), 200f))
        assertEquals(listOf(-1, 2), placementLanes(Placement(st, PanelTask.CAPTION), 5f))
        assertEquals(listOf(52, 72, 72, 100), listOf(239.9f, 240f, 314f, 315f).map(::panelStripHeight))
    }

    // ---------------------------------------------------------------- the read-only strip

    private lateinit var shownIn: View
    private var high by mutableIntStateOf(100)
    private fun follow(st: EditorState, recording: Boolean = false) {
        rule.setContent {
            shownIn = LocalView.current
            KlippTheme { Box(Modifier.width(360.dp).height(high.dp)) { PlacementStrip(Placement(st, PanelTask.FOLLOW, clipId = 5, recording = recording), Modifier.fillMaxSize()) } }
        }
        rule.waitForIdle()
    }
    private fun painted(): Bitmap = rule.runOnIdle { K75PropsPaint.of(shownIn) }

    @Test fun aFingerOnTheFollowStripOnlyMovesThePlayhead() {
        val st = state(title, film)
        val clips = st.clips
        follow(st)
        rule.runOnIdle { st.playing = true }
        // the time starts 40 dp in
        strip.performTouchInput { click(Offset(420f, 200f)) }
        rule.runOnIdle { assertEquals(3f, st.playhead, 1e-3f); assertFalse(st.playing); assertFalse(st.scrubbing) }
        strip.performTouchInput { down(Offset(320f, 200f)); for (i in 1..10) moveTo(Offset(320f + 30f * i, 200f)) }
        rule.runOnIdle { assertTrue(st.scrubbing); assertEquals(5f, st.playhead, 0.09f) }
        strip.performTouchInput { up() }
        rule.runOnIdle { assertFalse(st.scrubbing); assertEquals(5f, st.playhead, 0.09f) }
        // left of the start and past the film's end
        strip.performTouchInput { click(Offset(10f, 200f)) }
        rule.runOnIdle { assertTrue("${st.playhead}", st.playhead < 0.5f) }
        rule.runOnIdle { st.playhead = 0f }
        strip.performTouchInput { click(Offset(1070f, 200f)) }
        rule.runOnIdle { assertEquals("the film is 8 s", 8f, st.playhead, 0f) }
        // taken by the system: no scrub is left hanging
        strip.performTouchInput { down(Offset(500f, 200f)); moveTo(Offset(560f, 200f)); cancel() }
        rule.runOnIdle { assertFalse(st.scrubbing); assertEquals(clips, st.clips) }
    }

    @Test fun theFollowStripIsReadAndSetByAScreenReader() {
        val st = state(title, film)
        follow(st)
        strip.assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf(Str.t(R.string.placement_seek))))
        progress(5.01f)
        rule.runOnIdle { assertEquals("on a frame", 5f, st.playhead, 1e-4f) }
        val info = strip.fetchSemanticsNode().config[SemanticsProperties.ProgressBarRangeInfo]
        assertEquals(5f, info.current, 1e-4f); assertEquals(0f..8f, info.range)
        progress(99f); rule.runOnIdle { assertEquals(8f, st.playhead, 0f) }
        progress(-3f); rule.runOnIdle { assertEquals(0f, st.playhead, 0f) }
    }

    @Test fun aTakeKeepsFingersOffTheFollowStrip() {
        val st = state(title, film).apply { playhead = 2f }
        follow(st, recording = true)
        strip.performTouchInput { click(Offset(800f, 200f)) }
        rule.runOnIdle { assertEquals(2f, st.playhead, 0f); assertFalse(st.scrubbing) }
        strip.assert(SemanticsMatcher.keyNotDefined(SemanticsActions.SetProgress))
    }

    /** Rows of 118 px under a ruler of 63: V2 with the title at 0–3 s, V1 with the film from 3 s. */
    @Test fun theFollowStripDrawsItsClipsAndThePlayhead() {
        val st = state(title, film).apply { playhead = 2f }
        follow(st)
        painted().let {
            assertTrue("the title's row", it.shows(ClipKind.TITLE.bg, 280f, 160f))
            assertFalse("it ends at 3 s", it.shows(ClipKind.TITLE.bg, 700f, 160f))
            assertTrue("the film under it", it.shows(ClipKind.VIDEO.bg, 700f, 280f))
            assertFalse("the film begins at 3 s", it.shows(ClipKind.VIDEO.bg, 250f, 280f))
            assertTrue("the playhead at 2 s", it.shows(K.Primary, 320f, 285f))
        }
        // further on the strip has moved along: the title is out of it, the playhead in the middle
        rule.runOnIdle { st.playhead = 8f }
        painted().let {
            assertFalse(it.shows(ClipKind.TITLE.bg, 160f, 160f))
            assertTrue(it.shows(K.Primary, 600f, 285f))
        }
        // low: only the clip's own row
        rule.runOnIdle { st.playhead = 2f; high = 52 }
        painted().let {
            assertTrue(it.shows(ClipKind.TITLE.bg, 280f, 145f))
            assertFalse(it.shows(ClipKind.VIDEO.bg, 700f, 110f))
        }
    }

    @Test fun withoutAZoomTheFollowStripHasItsOwnScale() {
        val st = state(title, film).apply { timelineZoom.floatValue = 0f }
        follow(st)
        strip.performTouchInput { click(Offset(120f + 96f, 200f)) }
        rule.runOnIdle { assertEquals("16 dp a second", 2f, st.playhead, 1e-3f); assertEquals("the zoom isn't set by it", 0f, st.timelineZoom.floatValue, 0f) }
    }

    // ---------------------------------------------------------------- the headers

    @Test fun aHeaderPicksTheTrackToRecordOnUntilTheCountdown() {
        val st = state(film)
        st.trackStates = st.trackStates.mapIndexed { i, t -> t.copy(locked = i == 4, muted = i == 5) }
        val vo = VoiceOverUi()
        var p by mutableStateOf(Placement(st, PanelTask.VOICE, voice = vo))
        rule.setContent { KlippTheme { Box(Modifier.height(400.dp)) { PlacementHeaders(p, 56.dp, 28.dp, 0.dp, listOf(0f, 0f, 120f, 120f, 120f, 120f), 3) } } }
        rule.onNodeWithTag("placementCorner", useUnmergedTree = true).assertExists()
        rule.onNodeWithTag("captionLaneHead").assertDoesNotExist()
        rule.onNodeWithTag("placeRow:V2").assertDoesNotExist()
        rule.onNodeWithTag("placeRow:V1").assertHasNoClickAction()
        rule.onNodeWithTag("placeRow:A3").performClick()
        rule.runOnIdle { assertEquals(2, vo.track); vo.phase = 3 }
        rule.onNodeWithTag("placeRow:A1").performClick()
        rule.runOnIdle { assertEquals("counting down: it stays", 2, vo.track); p = p.copy(recording = true) }
        rule.onNodeWithTag("placeRow:A1").assertHasNoClickAction()
    }

    // ---------------------------------------------------------------- over the timeline

    private val glides = ArrayList<Float>()
    private var running = false
    private fun over(p: Placement, below: Float = Float.MAX_VALUE, inGap: Boolean = false, captionAt: (Offset) -> Long? = { null }) {
        rule.setContent { KlippTheme {
            PlacementInput(p, 100f, { p.editor.timelineScroll.floatValue }, Modifier.fillMaxSize(), below = { below }, glide = { glides += it },
                stop = { running.also { running = false } }, captionAt = captionAt, inGap = { inGap })
        } }
        rule.waitForIdle()
    }
    private fun slide(from: Float, to: Float, y: Float, rest: Long = 0) {
        strip.performTouchInput {
            down(Offset(from, y)); for (i in 1..10) moveTo(Offset(from + (to - from) * i / 10, y))
            if (rest > 0) advanceEventTime(rest)
            up()
        }
        rule.waitForIdle()
    }

    @Test fun theGroundUnderTheRowsSlidesTheTimelineAndRunsOn() {
        val st = state(film).apply { playhead = 2f; timelineScroll.floatValue = 500f; magnet = false }
        over(Placement(st, PanelTask.SOUND), below = 300f)
        slide(600f, 400f, 400f)
        assertEquals("along with the finger", 696f, st.timelineScroll.floatValue, 4f)
        assertEquals("the playhead stays", 2f, st.playhead, 0f)
        assertTrue("$glides", glides.single() > 0f)
        slide(400f, 600f, 400f, rest = 200)
        assertEquals("let go after a rest it stands", 1, glides.size)
        assertEquals(500f, st.timelineScroll.floatValue, 8f)
        slide(100f, 1100f, 400f, rest = 200)
        assertEquals("not before the start", 0f, st.timelineScroll.floatValue, 0f)
        // a locked playhead: the time goes under it instead
        rule.runOnIdle { st.centerPlayhead = true; st.playhead = 4f }
        slide(600f, 500f, 400f)
        assertEquals(5f, st.playhead, 0.09f)
        assertEquals(0f, st.timelineScroll.floatValue, 0f)
        assertEquals(2, glides.size)
    }

    @Test fun aTouchThatStopsARunGoesNowhere() {
        val st = state(film).apply { playhead = 2.013f; magnet = false }
        over(Placement(st, PanelTask.SOUND))
        fun tap() { strip.performTouchInput { click(Offset(600f, 80f)) }; rule.waitForIdle() }
        running = true
        tap(); assertEquals(2.013f, st.playhead, 0f)
        rule.runOnIdle { st.centerPlayhead = true; running = true }
        tap(); assertEquals("a locked one comes to stand on a frame", 2f, st.playhead, 1e-4f)
        tap(); assertEquals("nothing ran: there it goes", 6f, st.playhead, 1e-4f)
    }

    @Test fun aPinchUnderALockedPlayheadZoomsAndLeavesNoScrub() {
        val st = state(film).apply { playhead = 4f; centerPlayhead = true; magnet = false }
        over(Placement(st, PanelTask.SOUND))
        strip.performTouchInput {
            down(0, Offset(300f, 200f)); down(1, Offset(600f, 200f))
            updatePointerTo(0, Offset(200f, 200f)); updatePointerTo(1, Offset(800f, 200f)); move()
            up(1)
            moveTo(0, Offset(900f, 200f)); up(0)
        }
        rule.runOnIdle {
            assertEquals("twice as far apart", 200f, st.timelineZoom.floatValue, 0.5f)
            assertEquals("50 px along with the fingers, and the finger left scrubs nothing", 3.76f, st.playhead, 0.021f)
            assertEquals(0f, st.timelineScroll.floatValue, 0f)
        }
    }

    @Test fun twoTapsOnAnEmptyStretchAskForALine() {
        val st = state(film)
        val asked = ArrayList<Pair<Float, Float>>()
        over(Placement(st, PanelTask.CAPTION, captionTrack = 7, flushCaption = {}, onGapTwice = { at, touched -> asked += at to touched }), inGap = true)
        strip.performTouchInput { click(Offset(260f, 80f)); advanceEventTime(100); click(Offset(263f, 80f)) }
        rule.waitForIdle()
        assertEquals("where the first tap was", 1, asked.size)
        assertEquals(2.6f, asked[0].first, 1e-3f); assertEquals(2.6f, asked[0].second, 1e-3f)
        assertEquals(2.6f, st.playhead, 1e-3f)
        // too slow, or too far apart: two taps
        strip.performTouchInput { advanceEventTime(1000); click(Offset(260f, 80f)); advanceEventTime(1000); click(Offset(260f, 80f)) }
        strip.performTouchInput { advanceEventTime(1000); click(Offset(260f, 80f)); advanceEventTime(100); click(Offset(660f, 80f)) }
        rule.waitForIdle()
        assertEquals(1, asked.size)
        assertEquals(6.6f, st.playhead, 1e-3f)
    }

    @Test fun aCaptionIsChosenThenEnteredAndHeldForItsMenu() {
        val st = state(film).apply { playhead = 1f; captions = listOf(UiCaption(11, 3f, 5f, "Rad", 7)) }
        val got = ArrayList<String>()
        over(Placement(st, PanelTask.CAPTION, captionTrack = 7, flushCaption = {}, onCaptionHold = { got += "hold $it" }, onCaptionTap = { got += "tap $it" }),
            captionAt = { if (it.x in 300f..500f) 11L else null })
        strip.performTouchInput { click(Offset(400f, 80f)) }
        rule.runOnIdle { assertEquals(listOf("tap 11"), got); assertEquals("choosing goes nowhere", 1f, st.playhead, 0f); st.selectedCaption = 11 }
        strip.performTouchInput { advanceEventTime(1000); click(Offset(400f, 80f)) }
        rule.runOnIdle { assertEquals(1, got.size); assertEquals("the chosen one: into it", 4f, st.playhead, 1e-3f) }
        strip.performTouchInput { advanceEventTime(1000); longClick(Offset(450f, 80f)) }
        rule.runOnIdle { assertEquals(listOf("tap 11", "hold 11"), got); assertEquals(4f, st.playhead, 1e-3f) }
        strip.performTouchInput { advanceEventTime(1000); click(Offset(700f, 80f)) }
        rule.runOnIdle { assertEquals(2, got.size); assertEquals("beside it: as ever", 7f, st.playhead, 1e-3f) }
    }

    @Test fun aCountdownHoldsThePlayheadForAScreenReaderToo() {
        val st = state(film).apply { playhead = 2f }
        val vo = VoiceOverUi().apply { phase = 2 }
        over(Placement(st, PanelTask.VOICE, voice = vo))
        progress(6f); assertEquals(2f, st.playhead, 0f)
        rule.runOnIdle { vo.phase = 0 }
        progress(6f); assertEquals(6f, st.playhead, 0f)
        progress(50f); assertEquals("no further than the film", 8f, st.playhead, 0f)
    }
}
