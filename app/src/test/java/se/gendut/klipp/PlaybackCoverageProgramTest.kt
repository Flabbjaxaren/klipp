package se.gendut.klipp

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.transformer.KlippAudio
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import java.io.File
import java.time.Duration

/**
 * The program monitor's playback around its player: builds, paused picks, scrubs, starts and errors. The films don't exist
 * and nothing is decoded; the sound is a real file ([soundFile]). The main looper is paused, so what the player's own
 * threads report arrives only where a test lets the looper run; the player's frames and errors are handed to playback's
 * own listener.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlaybackCoverageProgramTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val errors = ArrayList<String>()
    private lateinit var p: ProgramPlayback
    private var mixRate = 0
    private var originUs = 0L

    private val film = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0), clip(2, 2.0, 2.0)))))
    private val sound = snap(emptyList(), listOf(track(1, listOf(clip(1, 0.0, 4.0)))))

    @Before fun make() {
        mixRate = KlippAudio.playbackMixSampleRate
        originUs = MainFrames.originUs
        p = ProgramPlayback(context).also { it.onError = { e -> errors += e } }
    }

    @After fun drop() {
        p.release()
        KlippAudio.playbackMixSampleRate = mixRate
        MainFrames.originUs = originUs
        MainFrames.clipTime = null
        MainFrames.released.clear()
        AudioStreams.clearForTest()
        AudioStreams.deviceScanForTest = null
        soundFile?.delete()
    }

    private var soundFile: File? = null

    /**
     * The sound's file, 6 s and in time. Its timing is checked in the background when it is on the timeline: a file that
     * can't be read is left out of the mix as soon as the check has ended, and a timeline of it alone has nothing to play.
     * (Robolectric's extractor reads no real file: the device's reading is Media3's here.)
     */
    private fun soundUri(): (Long) -> Uri? {
        AudioStreams.deviceScanForTest = { c, u -> AudioTiming.scan(c, u, 0, AudioTiming.By.MEDIA3) }
        val f = File.createTempFile("coverage-sound", ".mp4", context.cacheDir).also { soundFile = it }
        f.writeBytes(javaClass.classLoader!!.getResource("audio_timing/regular.mp4")!!.readBytes())
        return { Uri.fromFile(f) }
    }

    private val listener: Player.Listener
        get() = ProgramPlayback::class.java.getDeclaredField("listener").apply { isAccessible = true }.get(p) as Player.Listener

    private fun fail(code: Int, cause: Throwable = java.io.IOException("lost")) = listener.onPlayerError(PlaybackException("player", cause, code))

    // ------------------------------------------------------------------------------------------- nothing to play

    @Test fun anEmptyTimelineSaysSo() {
        assertNull(p.refresh(0.0))
        assertNull(p.update(Snapshot.EMPTY, uriOf, 0.0))
        assertFalse(p.hasContent)
        assertNull(p.shownPlan)
        assertEquals(Str.t(R.string.playback_nothing_to_play), p.start(0.0))
        assertFalse(p.wantsPlayback)
    }

    @Test fun clipsWithoutFilesAreCounted() {
        assertNull(p.update(film, { null }, 0.0))
        assertFalse(p.hasContent)
        assertEquals(Str.t(R.string.playback_could_not_start, Str.p(R.plurals.playback_clips_missing_file, 2, 2, 2)), p.start(0.0))
        // the files are back: the same timeline plays
        assertNull(p.update(film, uriOf, 0.0))
        assertTrue(p.hasContent)
    }

    @Test fun withoutContentNothingIsSought() {
        val player = p.player
        p.seek(1.0)
        p.dragSeek(1.0)
        p.redraw()
        assertEquals(0, p.seeksAsked)
        assertFalse(p.nudgeOn())
        assertNull(p.renew(1.0))
        assertNull(p.recoverBuffering())
        assertNull(p.prepareBlend(1, 0.0))
        assertSame(player, p.player)
        assertEquals(0L, p.decoderWork())
        // a scrub is asked for and called off at once: nobody waits for its frame
        val id = p.scrubSeek(1.0)
        assertTrue(p.handoffView.phase.final)
        assertNotEquals(id, p.scrubSeek(1.0))
    }

    @Test fun anEmptiedTimelineDropsThePicture() {
        p.update(film, uriOf, 1.0)
        assertTrue(p.hasContent)
        assertNull(p.update(snap(listOf(track(1, emptyList()))), uriOf, 1.0))
        assertFalse(p.hasContent)
        assertNull(p.shownPlan)
        assertTrue(p.handoffView.phase.final)
    }

    // ------------------------------------------------------------------------------------------- builds

    @Test fun aBuildWaitsUntilTheOldPictureIsTaken() {
        val asked = ArrayList<Pair<Int, Boolean>>()
        var hold = true
        p.beforePictureChange = { plan, force -> asked += plan.layers.size to force; hold }
        assertNull(p.update(film, uriOf, 1.0))
        assertFalse(p.hasContent)
        assertEquals(0, p.pictureGeneration)
        hold = false
        p.resumePictureChange(1.0, force = true)
        assertEquals(listOf(1 to false, 1 to true), asked)
        assertTrue(p.hasContent)
        assertEquals(1, p.pictureGeneration)
        assertEquals(emptyList<String>(), errors)
    }

    @Test fun aNewBuildHasNoPictureUntilItsFirstFrame() {
        assertNull(p.update(film, uriOf, 1.0))
        assertEquals(1, p.shownPlan!!.layers.size)
        assertTrue(p.picking)
        assertFalse(p.compositionDrawn)
        listener.onRenderedFirstFrame()
        assertTrue(p.frameShown && p.surfaceHeld && p.compositionDrawn)
        assertEquals(1, p.framesShown)
        // the slot's own frame isn't chosen yet
        assertFalse(p.pictureReady(true))
        // on the film's very end there is none to choose
        p.seek(4.0)
        assertFalse(p.picking)
        assertTrue(p.pictureReady(true))
        assertFalse(p.pictureReady(false))
        // built again: the surface still holds the old picture, the new composition has drawn nothing
        assertNull(p.reload(1.0))
        assertEquals(2, p.pictureGeneration)
        assertTrue(p.surfaceHeld)
        assertFalse(p.compositionDrawn)
    }

    private fun graded(nodes: Int) = mapOf(1L to ClipGrade((1..nodes).map { GradeNode(it, gain = Wheel(master = 0.2f)) }))

    /** Another node while paused: the same place in another grade, so no still is needed until the new frame. */
    @Test fun onlyANewGradeOfTheSamePlaceIsLeftToTheSurface() {
        p.update(film, uriOf, 1.0)
        assertFalse("the first build: the surface has nothing", p.surfaceWaits)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertFalse(p.frameShown)
        assertTrue(p.surfaceWaits)
        // undone before the first frame: still the same place
        p.grades = emptyMap()
        assertNull(p.refresh(1.0))
        assertTrue(p.surfaceWaits)
        // loaded again (a new surface, no frame)
        assertNull(p.reload(1.0))
        assertFalse(p.surfaceWaits)
        listener.onRenderedFirstFrame()
        // another place
        p.grades = graded(1)
        assertNull(p.refresh(1.5))
        assertFalse(p.surfaceWaits)
        listener.onRenderedFirstFrame()
        // another timeline
        p.grades = graded(2)
        assertNull(p.update(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))), uriOf, 1.5))
        assertFalse(p.surfaceWaits)
    }

    @Test fun aSurfaceThatGetsNoFrameIsNotWaitedFor() {
        fun change(nodes: Int) {
            listener.onRenderedFirstFrame()
            p.grades = graded(nodes)
            assertNull(p.refresh(1.0))
            assertTrue(p.surfaceWaits)
        }
        p.update(film, uriOf, 1.0)
        change(1)
        p.seek(1.5)
        assertFalse("the playhead moved", p.surfaceWaits)
        p.seek(1.0)
        change(2)
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertFalse("the player failed", p.surfaceWaits)
    }

    /** The layers above change on surfaces of their own, at another moment: the still hides that. */
    @Test fun aNewGradeUnderAnotherLayerIsNotLeftToTheSurface() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 4.0))), track(2, listOf(clip(2, 1.0, 1.0).copy(opacity = 50.0)))))
        assertNull(p.update(s, uriOf, 1.5))
        assertEquals(2, p.shownPlan!!.layers.size)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.5))
        assertTrue("built again, a frame on its way", !p.frameShown && p.surfaceHeld && p.picking)
        assertFalse(p.surfaceWaits)
    }

    private val otherFiles: (Long) -> Uri? = { uriOf(it + 10) }

    /** Relinked: the timeline is the same, but the surface has the picture of another file. */
    @Test fun aNewGradeOfAnotherFileIsNotLeftToTheSurface() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.update(film, otherFiles, 1.0))
        assertFalse("built again", p.frameShown)
        assertFalse("the surface has the file before", p.surfaceWaits)
    }

    @Test fun anotherFileDuringTheWaitEndsIt() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertTrue(p.surfaceWaits)
        assertNull(p.update(film, otherFiles, 1.0))
        assertFalse("the surface has the file before", p.surfaceWaits)
        // still nothing of the new file's on the surface: another grade doesn't bring the wait back
        p.grades = graded(2)
        assertNull(p.refresh(1.0))
        assertFalse("the surface still has the file before", p.surfaceWaits)
        // its frame is there: a new grade is the surface's own business again
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertTrue(p.surfaceWaits)
    }

    /** The app's resolver is one and the same, and answers with the newest links: what was built from is kept apart. */
    @Test fun aRelinkBehindTheSameResolverIsSeen() {
        var links = uriOf
        val resolver: (Long) -> Uri? = { links(it) }
        p.update(film, resolver, 1.0)
        listener.onRenderedFirstFrame()
        links = otherFiles
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertFalse("built again", p.frameShown)
        assertFalse("the surface has the file before", p.surfaceWaits)
        listener.onRenderedFirstFrame()
        p.grades = graded(2)
        assertNull(p.refresh(1.0))
        assertTrue(p.surfaceWaits)
        // and once more, during the wait
        links = uriOf
        assertNull(p.refresh(1.0))
        assertFalse("the surface has the file before", p.surfaceWaits)
    }

    /** The build is put off until the old picture is taken: the wait is over at once all the same. */
    @Test fun anotherFileEndsTheWaitAlsoWhenItsBuildIsPutOff() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertTrue(p.surfaceWaits)
        val built = p.pictureGeneration
        var hold = true
        p.beforePictureChange = { _, _ -> hold }
        assertNull(p.update(film, otherFiles, 1.0))
        assertEquals("put off", built, p.pictureGeneration)
        assertFalse(p.surfaceWaits)
        hold = false
        p.resumePictureChange(1.0, force = false)
        assertEquals(built + 1, p.pictureGeneration)
        assertFalse(p.surfaceWaits)
    }

    /** A file replaced under its own address: the address says nothing, its content's generation does. */
    @Test fun aFileReplacedUnderItsAddressIsAnotherFile() {
        val file = uriOf(1)!!
        SourceIds.resetForTest()
        try {
            SourceIds.accept(context, file, "first")
            p.update(film, uriOf, 1.0)
            listener.onRenderedFirstFrame()
            SourceIds.accept(context, file, "second")
            p.grades = graded(1)
            assertNull(p.refresh(1.0))
            assertFalse("built again", p.frameShown)
            assertFalse("the surface has the content before", p.surfaceWaits)
            listener.onRenderedFirstFrame()
            p.grades = graded(2)
            assertNull(p.refresh(1.0))
            assertTrue(p.surfaceWaits)
            // replaced again during the wait, the grade the same
            SourceIds.accept(context, file, "third")
            assertNull(p.refresh(1.0))
            assertFalse("the surface has the content before", p.surfaceWaits)
        } finally { SourceIds.resetForTest() }
    }

    /** A copied project: the same clips, files and times, only the grade differs – its picture isn't the other one's. */
    @Test fun anotherProjectIsNotLeftToTheSurface() {
        p.mixToken = { "one#1" }
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertTrue("the same project", p.surfaceWaits)
        // opened during the wait, with nothing else changed
        p.mixToken = { "two#2" }
        assertNull(p.refresh(1.0))
        assertFalse("the surface has the project before", p.surfaceWaits)
        listener.onRenderedFirstFrame()
        p.grades = graded(2)
        assertNull(p.refresh(1.0))
        assertTrue("within the new project", p.surfaceWaits)
        listener.onRenderedFirstFrame()
        // opened with another grade
        p.mixToken = { "three#3" }
        p.grades = graded(1)
        assertNull(p.refresh(1.0))
        assertFalse("the surface has the project before", p.surfaceWaits)
    }

    @Test fun theLowerTrackPlaysAndTheUpperIsLeftToTheLayers() {
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 4.0))), track(2, listOf(clip(2, 1.0, 1.0).copy(opacity = 50.0)))))
        assertNull(p.update(s, uriOf, 0.0))
        assertEquals(listOf("T2", "T1"), p.shownPlan!!.layers.map { it.name })
    }

    @Test fun theVolumeFollowsToANewPlayer() {
        p.update(film, uriOf, 1.0)
        p.liveGain = 0.4f
        p.recordingMute = true
        assertEquals(0f, p.player.volume, 0f)
        val old = p.player
        assertNull(p.renew(1.0))
        assertNotSame(old, p.player)
        assertEquals("a voice-over is still being recorded", 0f, p.player.volume, 0f)
        p.recordingMute = false
        assertEquals(0.4f, p.player.volume, 1e-6f)
    }

    // ------------------------------------------------------------------------------------------- paused: picks and scrubs

    @Test fun aPickThatNeverFindsItsFrameGivesUp() {
        p.update(film, uriOf, 1.0)
        assertTrue(p.picking)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(8))
        assertFalse(p.picking)
        assertTrue(p.hasContent)
    }

    @Test fun aDragTakesOverThePickAndGivesItBack() {
        p.update(film, uriOf, 1.0)
        p.dragSeek(1.5)
        assertFalse(p.picking)
        assertTrue(p.player.isScrubbingModeEnabled)
        p.endDrag()
        assertFalse(p.player.isScrubbingModeEnabled)
        p.dragSeek(1.6)
        p.seek(1.2)
        assertTrue(p.picking)
        assertFalse("a pick never runs in the scrubbing mode", p.player.isScrubbingModeEnabled)
    }

    @Test fun eachScrubIsARequestOfItsOwn() {
        p.update(film, uriOf, 1.0)
        val first = p.scrubSeek(1.2)
        assertEquals(first, p.handoffView.request)
        assertEquals(ScrubHandoff.Phase.PICKING, p.handoffView.phase)
        val second = p.scrubSeek(1.4)
        assertNotEquals(first, second)
        assertEquals(second, p.handoffView.request)
        p.cancelHandoff()
        assertTrue(p.handoffView.phase.final)
    }

    @Test fun picturesDrawnDuringADragAreCountedAnew() {
        p.dragDrawn.add(40_000L, 10L)
        p.awaitsDrag = false
        assertEquals("nothing changed", 40_000L, p.dragDrawn.latest(10L))
        p.awaitsDrag = true
        assertNull(p.dragDrawn.latest(Long.MAX_VALUE))
    }

    @Test fun framesPastTheLoopAreHeld() {
        MainFrames.originUs = 0L
        assertFalse(p.holdMonitorFrame(Long.MAX_VALUE - 1))
        p.loopBoundaryUs = 2_000_000L
        assertFalse(p.holdMonitorFrame(1_999_999L))
        assertTrue(p.holdMonitorFrame(2_000_000L))
        MainFrames.originUs = 500_000L
        assertTrue(p.holdMonitorFrame(1_500_000L))
    }

    // ------------------------------------------------------------------------------------------- starts

    @Test fun playBeforeTheFirstFrameWaitsAndCanBeTakenBack() {
        p.update(film, uriOf, 1.0)
        assertNull(p.start(1.0))
        assertTrue(p.startPending && p.wantsPlayback)
        assertFalse(p.player.playWhenReady)
        assertFalse("play has taken over from the pick", p.picking)
        p.pause()
        assertFalse(p.startPending || p.wantsPlayback)
    }

    @Test fun playAfterTheFirstFrameStartsAtOnce() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        assertNull(p.start(1.0))
        assertFalse(p.startPending)
        assertTrue(p.player.playWhenReady)
        // a drag is for a paused player
        p.dragSeek(1.5)
        assertFalse(p.player.isScrubbingModeEnabled)
    }

    /** Sound alone has no first frame to wait for, and an edit while it plays plays on. */
    @Test fun soundAlonePlaysAtOnceAndPlaysOnAfterAnEdit() {
        val uri = soundUri()
        assertNull(p.update(sound, uri, 1.0))
        assertTrue(p.hasContent)
        assertTrue("there is no picture to wait for", p.pictureReady(false))
        assertNull(p.start(1.0))
        assertTrue(p.player.playWhenReady)
        assertFalse(p.startPending)
        val shorter = snap(emptyList(), listOf(track(1, listOf(clip(1, 0.0, 3.0)))))
        assertNull(p.update(shorter, uri, 1.0))
        assertTrue(p.hasContent)
        assertEquals(2, p.pictureGeneration)
        assertTrue(p.player.playWhenReady)
    }

    @Test fun aStallIsSteppedPastAndThenGetsANewPlayer() {
        assertNull(p.update(sound, soundUri(), 1.0))
        assertTrue(p.hasContent)
        assertFalse("paused: nothing has stalled", p.nudgeOn())
        assertNull(p.start(1.0))
        val at = p.positionSec
        assertTrue(p.nudgeOn())
        assertTrue(p.positionSec > at)
        val old = p.player
        assertNull(p.recoverBuffering())
        assertNotSame(old, p.player)
        assertTrue(p.player.playWhenReady)
    }

    // ------------------------------------------------------------------------------------------- errors

    @Test fun anErrorIsToldAndTheNextStartGetsANewPlayer() {
        p.update(film, uriOf, 1.0)
        val old = p.player
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals(1, errors.size)
        assertSame(old, p.player)
        assertTrue(p.diagnostics().contains("ERROR_CODE_IO_FILE_NOT_FOUND"))
        assertNull(p.start(1.0))
        assertNotSame(old, p.player)
        assertTrue(p.wantsPlayback)
    }

    @Test fun aPassingErrorIsReloadedQuietlyOnce() {
        p.update(film, uriOf, 1.0)
        val old = p.player
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertEquals(emptyList<String>(), errors)
        shadowOf(Looper.getMainLooper()).idle()
        assertNotSame(old, p.player)
        assertTrue(p.hasContent && p.pictureGeneration >= 2)
        errors.clear()
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertEquals("the second in a row is told", 1, errors.size)
        errors.clear()
        p.onStableProgress()
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertEquals("played on in between: quiet again", 0, errors.size)
    }

    @Test fun aDecoderInAWrongStateIsRetriedOncePerStart() {
        p.update(film, uriOf, 1.0)
        fail(PlaybackException.ERROR_CODE_DECODING_FAILED, IllegalStateException("queue"))
        assertEquals(emptyList<String>(), errors)
        fail(PlaybackException.ERROR_CODE_DECODING_FAILED, IllegalStateException("queue"))
        assertEquals(listOf(Str.t(R.string.playback_decoder_failed)), errors)
        p.start(1.0)
        fail(PlaybackException.ERROR_CODE_DECODING_FAILED, IllegalStateException("queue"))
        assertEquals(1, errors.size)
    }

    @Test fun aLookThatCannotBeDrawnFallsBackToThePlainLut() {
        var told = 0
        p.onLutFallback = { told++ }
        p.look = Look(exposure = 0.5f)
        p.update(film, uriOf, 1.0)
        fail(PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        assertTrue("first only a new player", p.look.tetra)
        fail(PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        assertFalse(p.look.tetra)
        assertEquals(0.5f, p.look.exposure, 0f)
        assertEquals(1, told)
        fail(PlaybackException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED)
        assertEquals("nothing left to try", 1, errors.size)
    }

    // ------------------------------------------------------------------------------------------- the source monitor

    @Test fun theSourceMonitorKeepsItsClipUntilAnotherIsOpened() {
        val s = SourcePlayback(context)
        try {
            assertNull(s.currentItem)
            s.open(1, uriOf(1)!!, 2.0)
            assertEquals(1L, s.currentItem)
            assertEquals(2.0, s.positionSec, 1e-6)
            s.open(1, uriOf(1)!!, 3.0)
            assertEquals(3.0, s.positionSec, 1e-6)
            s.seek(-5.0)
            assertEquals(0.0, s.positionSec, 0.0)
            // the same item with another file (a proxy, a relinked one) is opened anew
            s.open(1, uriOf(2)!!, 1.0)
            assertEquals(uriOf(2), s.player.currentMediaItem!!.localConfiguration!!.uri)
            s.close()
            assertNull(s.currentItem)
            assertEquals(0, s.player.mediaItemCount)
        } finally { s.release() }
    }
}
