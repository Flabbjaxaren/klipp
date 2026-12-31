package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.MainFrames
import se.gendut.klipp.engine.ProgramPlayback
import se.gendut.klipp.engine.ScrubHandoff

/**
 * ProgramPlayback fed with the open project's timeline. Every test asks and reads in one turn of the main thread: what
 * the player's own threads find out about the files (they hold no video) comes after it and decides nothing here.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w411dp-h891dp-xxhdpi", shadows = [ProjectCoverageEngineShadow::class])
class K75RealPlaybackTest {
    @get:Rule(order = 0) val fix = ProjectCoverageFixture()
    @get:Rule(order = 1) val players = K75RealPlayers()

    private fun ProgramPlayback.show(at: Double, force: Boolean = false) = update(fix.controller.snapshot, fix.controller::uriOf, at, force)

    private fun withFiles(at: Double = 1.0): ProgramPlayback {
        fix.k75Open("film", fix.k75Files())
        return players.program().also {
            assertNull(it.show(at))
            assertTrue(it.hasContent)
        }
    }

    // ---------------------------------------------------------------- nothing to play

    @Test fun beforeAnyTimelineNothingHappens() {
        val p = players.program()
        assertNull(p.refresh(1.0))
        assertNull(p.reload(1.0))
        assertNull(p.renew(1.0))
        p.seek(1.0)
        p.dragSeek(1.0)
        p.redraw()
        assertEquals(0, p.seeksAsked)
        assertFalse(p.player.isScrubbingModeEnabled)
        assertFalse(p.wantsPlayback)
        assertEquals(Str.t(R.string.playback_nothing_to_play), p.start(0.0))
    }

    @Test fun aScrubWithNothingToPlayIsOverAtOnce() {
        fix.openFilm()
        val p = players.program()
        assertNull(p.show(0.0))
        val id = p.scrubSeek(1.0)
        assertEquals(id, p.handoffView.request)
        assertEquals(ScrubHandoff.Phase.CANCELLED, p.handoffView.phase)
        assertFalse(p.picking)
    }

    @Test fun theDiagnosticsSayWhyNothingPlays() {
        fix.openFilm()
        val p = players.program()
        p.show(0.0)
        val said = p.diagnostics()
        assertTrue(said, "look: none" in said)
        assertTrue(said, "first frame: none yet" in said)
        assertTrue(said, "build: " + Str.p(R.plurals.playback_clips_missing_file, 2, 2, 2) in said)
    }

    // ---------------------------------------------------------------- the build

    @Test fun theNewestTimelineIsBuiltAndHeldPaused() {
        val p = withFiles()
        assertEquals(listOf<Long?>(100L, 101L), p.shownPlan?.layers?.last()?.segs?.map { it.clip?.id })
        assertFalse(p.wantsPlayback)
        assertFalse(p.frameShown)
        assertTrue("the frame for the playhead is being chosen", p.picking)
        val generation = p.pictureGeneration
        assertNull(p.reload(1.0))
        assertEquals("a reload is a new composition", generation + 1, p.pictureGeneration)
    }

    @Test fun aChangeIsHeldBackWhileTheMonitorKeepsTheOldPicture() {
        val p = withFiles()
        val generation = p.pictureGeneration
        val asked = ArrayList<Pair<LayerPlan, Boolean>>()
        p.beforePictureChange = { plan, force -> asked += plan to force; true }
        p.master = 0.5f
        assertNull(p.refresh(1.0))
        assertNull(p.reload(1.0))
        assertEquals("not built while it is held", generation, p.pictureGeneration)
        assertEquals(listOf(false, true), asked.map { it.second })
        p.beforePictureChange = null
        p.resumePictureChange(1.0, force = true)
        assertEquals(generation + 1, p.pictureGeneration)
    }

    @Test fun aPlayerThatStoodStillIsReplacedAtTheSamePlace() {
        val p = withFiles()
        val old = p.player
        assertNull(p.renew(1.0))
        assertNotSame(old, p.player)
        assertTrue(p.hasContent)
        assertFalse(p.wantsPlayback)
    }

    @Test fun volumeFollowsTheDragAndARecordingSilencesIt() {
        val p = players.program()
        p.liveGain = 0.5f
        assertEquals(0.5f, p.player.volume, 0f)
        p.recordingMute = true
        assertEquals(0f, p.player.volume, 0f)
        p.liveGain = 0.8f
        assertEquals("still silent", 0f, p.player.volume, 0f)
        p.recordingMute = false
        assertEquals(0.8f, p.player.volume, 0f)
    }

    // ---------------------------------------------------------------- play and pause

    @Test fun playWaitsForTheFirstFrameAndPauseTakesItBack() {
        val p = withFiles()
        assertNull(p.start(1.0))
        assertTrue(p.startPending)
        assertTrue(p.wantsPlayback)
        assertFalse("the player itself waits", p.player.playWhenReady)
        assertFalse("the paused pick is over", p.picking)
        p.pause(1.0)
        assertFalse(p.startPending)
        assertFalse(p.wantsPlayback)
    }

    @Test fun aStartJustBeforeACutBeginsEarlierAndRemembersWhereItWasAsked() {
        val p = withFiles()
        assertNull(p.start(1.8))
        assertEquals(1.8, p.preRollTo!!, 0.0)
        p.pause(1.8)
        assertNull(p.start(1.0))
        assertNull("far from the cut it starts where it is asked", p.preRollTo)
        p.pause(1.0)
    }

    @Test fun aRebuildWhilePlayingPlaysOn() {
        val p = withFiles()
        assertNull(p.start(1.0))
        assertNull(p.reload(1.0))
        assertTrue(p.wantsPlayback)
        assertFalse("no paused frame is chosen", p.picking)
        p.pause()
        assertFalse(p.wantsPlayback)
    }

    @Test fun theStallWatchTouchesNothingThatIsPaused() {
        val p = withFiles()
        val player = p.player
        assertFalse(p.nudgeOn())
        assertNull(p.recoverBuffering())
        assertSame(player, p.player)
    }

    // ---------------------------------------------------------------- seeks

    @Test fun eachScrubHasItsOwnRequest() {
        val p = withFiles()
        val first = p.scrubSeek(1.0)
        assertEquals(first, p.handoffView.request)
        assertFalse(p.handoffView.phase.final)
        val second = p.scrubSeek(2.4)
        assertTrue(second > first)
        assertEquals(second, p.handoffView.request)
        p.cancelHandoff()
        assertEquals(ScrubHandoff.Phase.CANCELLED, p.handoffView.phase)
    }

    @Test fun playCallsOffAScrubThatWaits() {
        val p = withFiles()
        p.scrubSeek(1.0)
        assertFalse(p.handoffView.phase.final)
        assertNull(p.start(1.0))
        assertEquals(ScrubHandoff.Phase.CANCELLED, p.handoffView.phase)
        p.pause()
    }

    @Test fun aDragSeeksInScrubbingModeUntilItEnds() {
        val p = withFiles()
        p.dragSeek(1.2)
        assertTrue(p.player.isScrubbingModeEnabled)
        assertFalse(p.picking)
        p.endDrag()
        assertFalse(p.player.isScrubbingModeEnabled)
        // and never while it plays
        assertNull(p.start(1.0))
        p.dragSeek(1.4)
        assertFalse(p.player.isScrubbingModeEnabled)
        p.pause()
    }

    @Test fun aSeekPastTheEndIsPlainAndOneInsideChoosesItsFrame() {
        val p = withFiles()
        val asked = p.seeksAsked
        p.seek(99.0)
        assertEquals(asked + 1, p.seeksAsked)
        assertFalse(p.picking)
        p.seek(3.0)
        assertTrue(p.picking)
        assertEquals("a pick is no plain seek", asked + 1, p.seeksAsked)
    }

    @Test fun framesPastTheLoopsEndAreHeldBack() {
        val p = players.program()
        val origin = MainFrames.originUs
        try {
            MainFrames.originUs = 500_000L
            assertFalse("no loop", p.holdMonitorFrame(10_000_000L))
            p.loopBoundaryUs = 1_980_000L
            assertFalse(p.holdMonitorFrame(1_479_999L))
            assertTrue(p.holdMonitorFrame(1_480_000L))
        } finally {
            MainFrames.originUs = origin
        }
    }

    @Test fun aReleasedPlaybackIgnoresLateCalls() {
        fix.k75Open("film", fix.k75Files())
        val p = ProgramPlayback(fix.context)
        assertNull(p.show(1.0))
        val player = p.player
        p.release()
        assertNull(p.renew(1.0))
        assertNull(p.recoverBuffering())
        assertNull(p.prepareBlend(100, 1.0))
        assertFalse(p.blendPreparable(100))
        p.resumePictureChange(1.0, force = true)
        assertSame(player, p.player)
        assertTrue(p.handoffView.phase.final)
    }

    private fun playbackField(name: String) =
        ProgramPlayback::class.java.getDeclaredField(name).apply { isAccessible = true }

    private fun ProgramPlayback.task() = playbackField("deferredPlay").get(this) as Runnable?

    private fun ProgramPlayback.pendingTask(): Runnable {
        assertTrue(startPending)
        assertFalse(player.playWhenReady)
        return task()!!
    }

    private fun ProgramPlayback.assertStopped() {
        assertFalse(startPending)
        assertFalse(wantsPlayback)
        assertFalse(player.playWhenReady)
        assertNull(task())
    }

    private fun ProgramPlayback.assertStarted() {
        assertFalse(startPending)
        assertTrue(player.playWhenReady)
        assertNull(task())
    }

    private fun ProgramPlayback.preparedTime() = playbackField("preparedAt").getLong(this)

    private fun ProgramPlayback.atAge(ms: Long) {
        val delta = preparedTime() + ms - android.os.SystemClock.elapsedRealtime()
        assertTrue(delta >= 0)
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(delta))
        assertEquals(ms, android.os.SystemClock.elapsedRealtime() - preparedTime())
    }

    private fun ProgramPlayback.assertStallInputs() {
        assertTrue(hasContent)
        assertTrue(preparedTime() > 0L)
        assertFalse(player.playWhenReady)
        assertFalse(playbackField("renderedFirstFrame").getBoolean(this))
        assertFalse(frameShown)
        assertEquals(androidx.media3.common.Player.STATE_BUFFERING, player.playbackState)
        assertFalse(player.isLoading)
        assertFalse(se.gendut.klipp.engine.mix.MixPreview.anyWaiting)
    }

    @Test fun staleStartReplacesOnlyAtTheDeadline() {
        val p = withFiles(0.5)
        val original = p.player
        val prepared = p.preparedTime()

        p.atAge(1499)
        p.assertStallInputs()
        assertNull(p.start(1.0))
        assertSame(original, p.player)
        assertEquals(prepared, p.preparedTime())
        val old = p.pendingTask()
        val listener = playbackField("listener").get(p) as androidx.media3.common.Player.Listener

        p.atAge(1500)
        p.assertStallInputs()
        assertNull(p.start(1.25))
        val replacement = p.player
        val replacementPrepared = p.preparedTime()
        assertNotSame(original, replacement)
        assertEquals(android.os.SystemClock.elapsedRealtime(), replacementPrepared)
        assertEquals(1.25, p.positionSec, 0.002)
        val current = p.pendingTask()

        old.run()
        listener.onRenderedFirstFrame()
        assertFalse(p.frameShown)
        assertSame(current, p.pendingTask())

        assertNull(p.start(1.0))
        assertSame(replacement, p.player)
        assertEquals(replacementPrepared, p.preparedTime())
        p.pendingTask().run()
        p.assertStarted()
    }

    @Test fun aShownFramePreventsTheRebuild() {
        val p = withFiles()
        val original = p.player
        p.atAge(1500)
        p.assertStallInputs()
        val prepared = p.preparedTime()
        (playbackField("listener").get(p) as androidx.media3.common.Player.Listener).onRenderedFirstFrame()
        assertTrue(p.frameShown)

        assertNull(p.start(1.0))

        assertSame(original, p.player)
        assertEquals(prepared, p.preparedTime())
        p.assertStarted()
    }

    @Test fun theDeferredStartPlays() {
        val p = withFiles()
        assertNull(p.start(1.0))
        p.pendingTask().run()
        p.assertStarted()
    }

    @Test fun pauseMakesTheOldStartHarmless() {
        val p = withFiles()
        assertNull(p.start(1.0))
        val old = p.pendingTask()
        p.pause(1.0)
        old.run()
        p.assertStopped()
    }

    @Test fun aReplacedStartCannotTouchTheNewOne() {
        val p = withFiles()
        assertNull(p.start(1.0))
        val old = p.pendingTask()
        p.pause(1.0)
        assertNull(p.start(1.0))
        val current = p.pendingTask()
        assertNotSame(old, current)

        old.run()
        assertSame(current, p.pendingTask())

        current.run()
        p.assertStarted()
    }

    @Test fun reloadReplacesThePendingStart() {
        val p = withFiles()
        assertNull(p.start(1.0))
        val old = p.pendingTask()
        assertNull(p.reload(1.0))
        val current = p.pendingTask()
        assertNotSame(old, current)

        old.run()
        assertSame(current, p.pendingTask())

        current.run()
        p.assertStarted()
    }

    @Test fun aStartCallbackAfterReleaseDoesNothing() {
        fix.k75Open("film", fix.k75Files())
        val p = ProgramPlayback(fix.context)
        assertNull(p.show(1.0))
        assertNull(p.start(1.0))
        val old = p.pendingTask()
        p.release()
        old.run()
        p.assertStopped()
    }

    @Test fun anAlreadyRenderedFrameStartsAtOnce() {
        val p = withFiles()
        playbackField("renderedFirstFrame").setBoolean(p, true)
        assertNull(p.start(1.0))
        p.assertStarted()
    }

    @Test fun noExpectedVideoStartsAtOnce() {
        val p = withFiles()
        playbackField("videoExpected").setBoolean(p, false)
        assertNull(p.start(1.0))
        p.assertStarted()
    }

    private fun releasedPlayback(): ProgramPlayback {
        fix.k75Open("film", fix.k75Files())
        val p = ProgramPlayback(fix.context)
        try { assertNull(p.show(1.0)) } finally { p.release() }
        return p
    }

    private fun afterRelease(action: (ProgramPlayback) -> Unit) {
        val p = releasedPlayback()
        val cover = se.gendut.klipp.engine.Occlusion
        // A replacement player may already have hidden the same numbered clip.
        cover.hide(100L, 1000L)
        try {
            action(p)
            assertTrue("late action cleared the new player's cover", cover.hidden(100L, 1001L))
            p.assertStopped()
        } finally { cover.clear() }
    }

    @Test fun lateStartKeepsTheNextPlayersCover() = afterRelease { it.start(1.0) }
    @Test fun lateSeekKeepsTheNextPlayersCover() = afterRelease { it.seek(1.5) }
    @Test fun latePauseKeepsTheNextPlayersCover() = afterRelease { it.pause(1.0) }

    @Test fun lateReloadDoesNotBuildAnotherComposition() {
        val p = releasedPlayback()
        val generation = playbackField("compositionGen")
        val before = generation.getInt(p)
        assertNull(p.reload(1.0))
        assertEquals(before, generation.getInt(p))
    }

    @Test fun lateUpdateDoesNotResolveProjectFiles() {
        val p = releasedPlayback()
        assertNull(p.update(fix.controller.snapshot, { error("released player asked for $it") }, 1.0, force = true))
    }

    @Test fun lateScrubCannotWaitForAnotherFrame() = afterRelease { p ->
        val before = p.handoffView
        assertEquals(before.request, p.scrubSeek(2.0))
        assertEquals(before, p.handoffView)
        assertTrue(p.handoffView.phase.final)
    }

    @Test fun repeatedReleaseAndLateSurfaceLeaveThePlayerClosed() = afterRelease { p ->
        val generation = playbackField("compositionGen")
        val before = generation.getInt(p)
        p.release()
        p.onSurfaceAttached(1.0)
        p.onSurfaceAttached(1.0)
        p.endDrag()
        p.redraw()
        assertEquals(before, generation.getInt(p))
    }
}
