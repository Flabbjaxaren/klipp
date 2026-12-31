package se.gendut.klipp

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.LiveLevel
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.ScrubHandoff

/**
 * PlaybackSync between the real controller and the real playback: play, scrub, dragged levels and another project. The
 * film's files are missing unless a test gives them, so what the player is asked is decided without any decoding.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75RealSyncTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()
    @get:Rule(order = 2) val rule = createComposeRule()

    private lateinit var playback: ProgramPlayback
    private val errors = ArrayList<String>()
    private var loop by mutableStateOf<ClosedFloatingPointRange<Double>?>(null)
    private var there by mutableStateOf(true)
    private val state get() = fix.state

    private fun sync(open: () -> Unit = { fix.openFilm() }) {
        open()
        state.playhead = 0f
        state.pictureAt = null
        playback = players.program()
        // (a drag and a playing film ask for frame after frame: the clock is stepped by hand)
        rule.mainClock.autoAdvance = false
        val activity = players.activity()
        rule.setContent {
            CompositionLocalProvider(LocalContext provides activity) {
                if (there) PlaybackSync(fix.controller, playback, state, loopRange = { loop }, loopKey = { loop }, onError = { errors += it })
            }
        }
        rule.k75Step()
    }

    private fun gain(clip: Long, project: String? = "film") = LiveLevel.gainFor(project, clip)

    // ---------------------------------------------------------------- play

    @Test fun missingFilesStopPlaybackAndAreSaid() {
        sync()
        assertFalse(playback.hasContent)
        assertNull(playback.shownPlan)
        assertTrue("nothing is said before play: $errors", errors.isEmpty())
        state.playhead = 1f
        state.playing = true
        rule.k75Step()
        val why = Str.p(R.plurals.playback_clips_missing_file, 2, 2, 2)
        assertEquals(listOf(Str.t(R.string.playback_could_not_start, why)), errors)
        assertFalse(state.playing)
        assertFalse(playback.wantsPlayback)
        assertEquals("the playhead stays", 1f, state.playhead, 0f)
    }

    @Test fun anEmptyTimelineHasNothingToPlay() {
        sync { fix.k75Open("empty") { it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() } }
        state.playing = true
        rule.k75Step()
        assertEquals(listOf(Str.t(R.string.playback_nothing_to_play)), errors)
        assertFalse(state.playing)
    }

    @Test fun aLoopIsEnteredFromItsStartOnlyFromOutsideIt() {
        sync()
        loop = 1.0..2.0
        fun playFrom(at: Float): Float {
            state.playhead = at
            state.playing = true
            rule.k75Step()
            assertFalse(state.playing)
            return state.playhead
        }
        assertEquals("after it", 1f, playFrom(4f), 0f)
        assertEquals("before it", 1f, playFrom(0.5f), 0f)
        assertEquals("inside it", 1.52f, playFrom(1.52f), 0f)
        assertEquals("on its last frame", 1f, playFrom(1.96f), 0f)
        assertEquals("the boundary goes with the play", Long.MAX_VALUE, playback.loopBoundaryUs)
    }

    @Test fun aVoiceOverGoesOnPastTheFilmsEnd() {
        sync()
        loop = 1.0..2.0
        playback.recordingMute = true
        state.playhead = 5f
        state.playing = true
        repeat(5) { rule.k75Step(50) }
        assertTrue("still recording", state.playing)
        assertTrue("no error: $errors", errors.isEmpty())
        assertTrue("the playhead follows the clock, not the loop: ${state.playhead}", state.playhead > 5f)
        state.playing = false
        rule.k75Step()
        val stopped = state.playhead
        rule.k75Step(500)
        assertEquals(stopped, state.playhead, 0f)
        assertFalse("where playback left it is no scrub", state.scrubbing)
    }

    @Test fun anErrorOfThePlayersStopsThePlayAndIsSaid() {
        sync()
        playback.recordingMute = true
        state.playhead = 5f
        state.playing = true
        rule.k75Step(50)
        assertTrue(state.playing)
        rule.runOnUiThread { playback.onError("the decoder died") }
        rule.k75Step()
        assertEquals(listOf("the decoder died"), errors)
        assertFalse(state.playing)
    }

    // ---------------------------------------------------------------- caption preview

    private val previewFps get() = fix.controller.snapshot.fps.takeIf { it > 0.0 } ?: 25.0

    private fun preview(limit: Float = 5f) =
        CaptionPreview(UiCaption(90L, 2f, 3f, "A", track = 1L), limit, previewFps, "film")

    private fun playPreviewAt(shown: CaptionPreview) {
        state.captionPreview = shown
        state.playhead = shown.start
        state.playing = true
        rule.k75Step(50)
    }

    @Test fun aPreviewIsNotMovedIntoTheLoopWhenFilesAreMissing() {
        sync()
        loop = 0.25..0.75
        val line = preview()
        playPreviewAt(line)
        assertEquals(1, errors.size)
        assertFalse(state.playing)
        assertEquals(line.start, state.playhead, 0f)
        assertNull(state.captionPreview)
        assertEquals(Long.MAX_VALUE, playback.loopBoundaryUs)
    }

    @Test fun thePlayAfterAFailedPreviewObeysTheLoopAgain() {
        sync()
        loop = 0.25..0.75
        val line = preview()
        playPreviewAt(line)
        assertFalse(state.playing)
        state.playhead = 4f
        state.playing = true
        rule.k75Step()
        assertNull(state.captionPreview)
        assertEquals(0.25f, state.playhead, 0f)
        assertEquals("both attempts are said", 2, errors.size)
    }


    // ---------------------------------------------------------------- scrub

    @Test fun aScrubLastsUntilTheFingerLeaves() {
        sync()
        val before = playback.handoffView.request
        state.scrubFinger = true
        state.playhead = 1f
        rule.k75Step(50)
        assertTrue(state.scrubbing)
        rule.k75Step(1000)
        assertTrue("a finger held still still scrubs", state.scrubbing)
        assertNull(state.landing)
        assertEquals("no landing is asked for yet", before, playback.handoffView.request)
        state.scrubFinger = false
        rule.k75Step(200)
        assertTrue("the landing had a request of its own", playback.handoffView.request > before)
        assertEquals("nothing to wait for", ScrubHandoff.Phase.CANCELLED, playback.handoffView.phase)
        assertAtRest()
        assertEquals(1f, state.playhead, 0f)
    }

    @Test fun movesWithoutAFingerSettleByThemselves() {
        sync()
        for (at in listOf(0.4f, 1.2f, 2f)) { state.playhead = at; rule.k75Step(16) }
        assertTrue(state.scrubbing)
        rule.k75Step(1500)
        assertAtRest()
        assertEquals(2f, state.playhead, 0f)
    }

    @Test fun lessThanAFrameIsNoScrub() {
        sync()
        state.playhead = 0.01f
        rule.k75Step(50)
        assertFalse(state.scrubbing)
        assertNull("the picture is still that frame's", state.pictureAt)
    }

    @Test fun playEndsAScrubAtOnce() {
        sync()
        state.scrubFinger = true
        state.playhead = 1f
        rule.k75Step(50)
        assertTrue(state.scrubbing)
        state.playing = true
        rule.k75Step()
        assertAtRest()
        assertEquals("play was tried from the scrub's place", 1, errors.size)
        assertEquals(1f, state.playhead, 0f)
    }

    @Test fun aValueDraggedInThePictureEndsAScrub() {
        sync()
        state.scrubFinger = true
        state.playhead = 1f
        rule.k75Step(50)
        assertTrue(state.scrubbing)
        state.live = assertProps(100).copy(scale = 150f)
        rule.k75Step()
        assertAtRest()
        // and the playhead moved meanwhile is no scrub until the value is let go of
        state.playhead = 2f
        rule.k75Step()
        assertFalse(state.scrubbing)
        state.live = null
        rule.k75Step(50)
        assertTrue(state.scrubbing)
        state.scrubFinger = false
        rule.k75Step(1500)
        assertAtRest()
    }

    private fun assertAtRest() {
        assertFalse("scrubbing", state.scrubbing)
        assertFalse("holdStill", state.holdStill)
        assertFalse("playerScrub", state.playerScrub)
        assertFalse("hidePlayer", state.hidePlayer)
        assertNull("landing", state.landing)
        assertNull("dragTarget", state.dragTarget)
        assertNull("pictureAt", state.pictureAt)
    }

    private fun assertProps(id: Long): ClipProps = fix.controller.props(id).also { assertNotNull("clip $id", it) }!!

    // ---------------------------------------------------------------- levels

    @Test fun aDraggedLevelIsHeardOnItsOwnClipAlone() {
        sync()
        val sound = assertProps(110)
        state.live = sound.copy(levelDb = sound.levelDb + 6f)
        rule.k75Step()
        assertEquals(1.995f, gain(110), 0.01f)
        assertEquals("its neighbour", 1f, gain(111), 0f)
        assertEquals("the same id in another project", 1f, gain(110, "other"), 0f)
        // the volume line in the timeline goes before the slider
        state.liveLevelClip = 111
        state.liveLevelDelta = -6f
        rule.k75Step()
        assertEquals(0.501f, gain(111), 0.01f)
        assertEquals(1f, gain(110), 0f)
        state.liveLevelDelta = null
        state.liveLevelClip = null
        state.live = null
        rule.k75Step()
        assertEquals(1f, gain(110), 0f)
        assertEquals(1f, gain(111), 0f)
    }

    @Test fun aPicturesLiveValuesChangeNoSound() {
        sync()
        state.live = assertProps(100).copy(levelDb = 12f, opacity = 50f)
        rule.k75Step()
        assertEquals(1f, gain(100), 0f)
        assertEquals(1f, gain(110), 0f)
    }

    // ---------------------------------------------------------------- another project, and away

    @Test fun anotherProjectStartsWithoutTheOldOnesDrag() {
        sync()
        assertEquals("film", playback.project)
        state.liveLevelClip = 110
        state.liveLevelDelta = 6f
        rule.k75Step()
        assertTrue(gain(110) > 1.9f)
        fix.k75Open("other")
        rule.k75Step()
        assertEquals("other", playback.project)
        assertEquals(1f, gain(110, "other"), 0f)
        assertEquals(1f, gain(110, "film"), 0f)
    }

    @Test fun aPreviewClosedInTheMiddleLeavesNothingBehind() {
        sync()
        state.liveLevelClip = 110
        state.liveLevelDelta = 6f
        state.scrubFinger = true
        state.playhead = 1f
        rule.k75Step(50)
        assertTrue(state.scrubbing)
        assertTrue(gain(110) > 1.9f)
        there = false
        rule.k75Step()
        assertAtRest()
        assertEquals(1f, gain(110), 0f)
        assertTrue(playback.handoffView.phase.final)
    }

    // ---------------------------------------------------------------- with files

    @Test fun thePlayerFollowsTheOpenProjectsTimeline() {
        sync { fix.k75Open("film", fix.k75Files()) }
        fun shown() = playback.shownPlan?.layers?.lastOrNull()?.segs?.map { it.clip?.id }
        assertTrue(playback.hasContent)
        assertEquals(listOf<Long?>(100L, 101L), shown())
        fix.k75Open("short", fix.k75Files()) { it.k75Clips("video").remove(1); it.k75Clips("audio").remove(1) }
        rule.k75Step()
        assertEquals(listOf<Long?>(100L), shown())
        // a project with nothing on its timeline takes the picture away
        fix.k75Open("empty") { it.k75NoClips("video"); it.k75NoClips("audio"); it.k75NoCaptions() }
        rule.k75Step()
        assertFalse(playback.hasContent)
        assertNull(playback.shownPlan)
    }

    @Test fun aScrubOverFilesRequestsTheReleasePosition() {
        sync { fix.k75Open("film", fix.k75Files()) }
        val before = playback.handoffView.request
        state.scrubFinger = true
        for (at in listOf(0.2f, 0.6f, 1.2f, 2.4f)) { state.playhead = at; rule.k75Step(50) }
        assertTrue(state.scrubbing)
        state.scrubFinger = false
        rule.k75Step(200)
        assertTrue("the player was sought for the place", playback.handoffView.request > before)
        assertEquals(2.4f, state.playhead, 0f)
        assertNull("the drag's own target is gone", state.dragTarget)
        // the preview closed while it still waits: nothing is left of the scrub
        there = false
        rule.k75Step()
        assertAtRest()
    }

    @Test fun identicalSnapshotFromNewVisitNotifiesOnce() {
        sync {
            fix.k75Open("film", fix.k75Files())
        }
        rule.k75Step()
        val c = fix.controller
        fix.call { refresh() }
        rule.k75Step()
        val revision = c.revision
        val epoch = c.snapshotEpoch
        val project = c.snapshotProject
        assertTrue(revision > 0)
        var calls = 0
        playback.beforePictureChange = { _, _ -> calls++; false }

        org.robolectric.util.ReflectionHelpers.setField(c, "projectEpoch", epoch + 1)
        fix.call { refresh() }
        rule.k75Step()
        assertEquals(revision, c.revision)
        assertEquals(project, c.snapshotProject)
        assertEquals(epoch + 1, c.snapshotEpoch)
        assertEquals(1, calls)

        fix.call { refresh() }
        rule.k75Step()
        assertEquals(1, calls)
    }

    private fun lateRead(force: Boolean, fails: Boolean) {
        sync { fix.k75Open("film", fix.k75Files()) }
        val c = fix.controller
        fix.call { refresh() }
        rule.k75Step()
        val revision = c.revision
        val epoch = c.snapshotEpoch
        val putBack = state.putBack
        val messages = fix.messages.toList()
        var calls = 0
        playback.beforePictureChange = { _, _ -> calls++; false }
        try {
            fix.engine.beforeSnapshot = {
                fix.engine.beforeSnapshot = null
                org.robolectric.util.ReflectionHelpers.setField(c, "projectEpoch", epoch + 1)
                if (fails) fix.engine.snapshotFailures = 1
            }
            fix.call { refresh(force = force) }
            rule.k75Step()
            assertNull(fix.engine.beforeSnapshot)
            assertEquals(epoch + 1, c.projectEpoch)
            assertEquals(epoch, c.snapshotEpoch)
            assertEquals(revision, c.revision)
            assertEquals(putBack, state.putBack)
            assertEquals(messages, fix.messages.toList())
            assertFalse(org.robolectric.util.ReflectionHelpers.getField<Boolean>(c, "snapshotLost"))
            assertEquals(0, calls)

            fix.call { refresh() }
            rule.k75Step()
            assertEquals(epoch + 1, c.snapshotEpoch)
            assertEquals(1, calls)
        } finally {
            fix.engine.beforeSnapshot = null
            fix.engine.snapshotFailures = 0
        }
    }

    @Test fun anOldSnapshotCannotSchedulePlayback() = lateRead(force = true, fails = false)
    @Test fun anOldSnapshotCannotUndoADrag() = lateRead(force = false, fails = false)
    @Test fun aLateFailureCannotMarkTheNewProjectUnreadable() = lateRead(force = true, fails = true)
}
