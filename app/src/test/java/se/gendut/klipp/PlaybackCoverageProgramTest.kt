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

    private fun metadata() = org.robolectric.util.ReflectionHelpers
        .getField<androidx.media3.exoplayer.video.VideoFrameMetadataListener>(p.player, "videoFrameMetadataListener")

    private fun androidx.media3.exoplayer.video.VideoFrameMetadataListener.report(pts: Long) {
        onVideoFrameAboutToBeRendered(pts, pts * 1000, androidx.media3.common.Format.Builder().build(), null)
    }

    @Test fun oldMetadataCannotChangeTheLayerClockAfterReopening() {
        p.mixToken = { "film#1" }
        p.update(film, uriOf, 1.0)
        val old = metadata()
        old.report(100_000)
        assertEquals(100_000L, MainFrames.released.latest()?.first)
        p.mixToken = { "film#2" }
        p.update(film, uriOf, 1.0)
        assertNull(MainFrames.released.latest())
        metadata().report(200_000)
        old.report(300_000)
        assertEquals(200_000L, MainFrames.released.latest()?.first)
    }

    @Test fun decoderRecoveryRevokesTheFailedPlayersClock() {
        p.update(film, uriOf, 1.0)
        val old = metadata()
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertNull(p.start(1.0))
        metadata().report(100_000)
        old.report(200_000)
        assertEquals(100_000L, MainFrames.released.latest()?.first)
    }

    @Test fun emptyTimelineRevokesTheLayerClock() {
        p.update(film, uriOf, 1.0)
        val old = metadata()
        old.report(100_000)
        p.update(Snapshot.EMPTY, uriOf, 0.0)
        old.report(200_000)
        assertNull(MainFrames.released.latest())
        p.update(film, uriOf, 1.0)
        metadata().report(300_000)
        assertEquals(300_000L, MainFrames.released.latest()?.first)
    }

    @Test fun closingThePreviousMonitorPreservesTheCurrentClock() {
        p.update(film, uriOf, 1.0)
        val first = p
        val old = metadata()
        p = ProgramPlayback(context)
        try {
            p.update(film, uriOf, 1.0)
            val current = metadata()
            current.report(100_000)
            old.report(200_000)
            first.release()
            assertEquals(100_000L, MainFrames.released.latest()?.first)
            current.report(300_000)
            assertEquals(300_000L, MainFrames.released.latest()?.first)
            p.release()
            current.report(400_000)
            assertNull(MainFrames.released.latest())
        } finally { first.release() }
    }

    private fun frameEffect() = org.robolectric.util.ReflectionHelpers.getField<FrameRateEffect>(p, "frameOwner")

    @Test fun previousDragCannotSupplyTheNewDragsFrame() {
        p.update(film, uriOf, 1.0)
        p.awaitsDrag = true
        val old = checkNotNull(frameEffect().receipt)
        old.drawn(20_000, 0, 10)
        assertEquals(20_000L, p.dragDrawn.latest(10))
        p.awaitsDrag = false
        assertNull(frameEffect().receipt)
        old.drawn(40_000, 0, 20)
        assertNull(p.dragDrawn.latest(20))
        p.awaitsDrag = true
        old.drawn(60_000, 0, 30)
        assertNull(p.dragDrawn.latest(30))
        checkNotNull(frameEffect().receipt).drawn(80_000, 0, 40)
        assertEquals(80_000L, p.dragDrawn.latest(40))
    }

    @Test fun releasedMonitorStopsCollectingDragFrames() {
        p.update(film, uriOf, 1.0)
        p.awaitsDrag = true
        val effect = frameEffect()
        val late = checkNotNull(effect.receipt)
        p.release()
        late.drawn(100_000, 0, 100)
        assertNull(p.dragDrawn.latest(100))
        assertNull(effect.receipt)
    }

    @Test fun emptiedTimelineStopsCollectingDragFrames() {
        p.update(film, uriOf, 1.0)
        p.awaitsDrag = true
        val effect = frameEffect()
        val late = checkNotNull(effect.receipt)
        p.update(Snapshot.EMPTY, uriOf, 0.0)
        late.drawn(100_000, 0, 100)
        assertNull(p.dragDrawn.latest(100))
        assertNull(effect.receipt)
    }

    @Test fun replacedPlayerCannotRearmOldFrameOwner() {
        p.update(film, uriOf, 1.0)
        p.awaitsDrag = true
        val old = frameEffect()
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertNull(p.start(1.0))
        assertNotSame(old, frameEffect())
        assertNull(old.receipt)
        assertTrue(frameEffect().receipt != null)
    }

    @Test fun firstFrameNeedsBothReleaseAndDraw() = confirmOrigin(false)
    @Test fun firstFrameMayBeDrawnBeforeReleaseIsDelivered() = confirmOrigin(true)

    private fun confirmOrigin(drawFirst: Boolean) {
        p.update(film, uriOf, 1.0)
        assertNull(p.start(1.0))
        p.scrubSeek(0.0)
        assertEquals(ScrubHandoff.Phase.SEEKING, p.handoffView.phase)
        val receipt = checkNotNull(frameEffect().receipt)
        val main = shadowOf(Looper.getMainLooper())
        if (drawFirst) receipt.drawn(0, 0, 500) else metadata().report(0)
        main.idle()
        assertEquals(if (drawFirst) ScrubHandoff.Phase.SEEKING else ScrubHandoff.Phase.RELEASED, p.handoffView.phase)
        if (drawFirst) metadata().report(0) else receipt.drawn(0, 0, 500)
        main.idle()
        assertEquals(ScrubHandoff.Phase.CONFIRMED, p.handoffView.phase)
        assertNull(frameEffect().receipt)
    }

    @Test fun queuedOriginFrameCannotCompleteANewerRequest() {
        p.update(film, uriOf, 1.0)
        assertNull(p.start(1.0))
        val first = p.scrubSeek(0.0)
        metadata().report(0)
        checkNotNull(frameEffect().receipt).drawn(0, 0, 500)
        assertNotEquals(first, p.scrubSeek(0.0))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(ScrubHandoff.Phase.SEEKING, p.handoffView.phase)
    }

    @Test fun fallbackRejectsBufferedDraw() = fallback(queued = false)
    @Test fun fallbackRejectsQueuedReports() = fallback(queued = true)

    private fun fallback(queued: Boolean) {
        p.update(film, uriOf, 1.0)
        val request = p.scrubSeek(1.0)
        assertEquals(ScrubHandoff.Phase.PICKING, p.handoffView.phase)
        val main = shadowOf(Looper.getMainLooper())
        val old = checkNotNull(frameEffect().receipt)
        old.drawn(1_000_000, 0, 500)
        if (queued) metadata().report(1_000_000) else main.idle()

        org.robolectric.util.ReflectionHelpers.getField<Runnable>(p, "pickTimeout").run()
        main.idle()
        assertEquals(request, p.handoffView.request)
        assertEquals(ScrubHandoff.Phase.SEEKING, p.handoffView.phase)
        metadata().report(1_000_000)
        main.idle()
        assertEquals(ScrubHandoff.Phase.RELEASED, p.handoffView.phase)
        old.drawn(1_000_000, 0, 550)
        main.idle()
        assertEquals(ScrubHandoff.Phase.RELEASED, p.handoffView.phase)
        checkNotNull(frameEffect().receipt).drawn(1_000_000, 0, 600)
        main.idle()
        assertEquals(ScrubHandoff.Phase.CONFIRMED, p.handoffView.phase)
    }

    @Test fun repickDropsQueuedFramesOfTheFirstPick() = repeatPick(buffered = false)
    @Test fun repickDropsBufferedFramesOfTheFirstPick() = repeatPick(buffered = true)

    private fun repeatPick(buffered: Boolean) {
        p.update(film, uriOf, 1.0)
        val request = p.scrubSeek(1.0)
        fun gen() = org.robolectric.util.ReflectionHelpers.getField<Int>(p, "pauseGen")
        val first = gen()
        val main = shadowOf(Looper.getMainLooper())
        fun report() {
            metadata().report(1_000_000)
            checkNotNull(frameEffect().receipt).drawn(1_000_000, 0, 500)
        }
        report()
        if (buffered) main.idle()
        p.seek(1.0)
        main.idle()
        assertEquals(request, p.handoffView.request)
        assertEquals(ScrubHandoff.Phase.PICKING, p.handoffView.phase)
        assertNotEquals(first, gen())
        val result: PausedPick.Result = PausedPick.Result.Found(gen(), 1_000_000)
        org.robolectric.util.ReflectionHelpers.callInstanceMethod<Unit>(p, "onPicked",
            org.robolectric.util.ReflectionHelpers.ClassParameter.from(PausedPick.Result::class.java, result))
        assertEquals(ScrubHandoff.Phase.FOUND, p.handoffView.phase)
        report()
        main.idle()
        assertEquals(ScrubHandoff.Phase.CONFIRMED, p.handoffView.phase)
    }

    @Test fun queuedWorkerFrameCannotConfirmAfterRebuild() = queuedAcrossBuild(false)
    @Test fun queuedWorkerFrameCannotConfirmAfterProjectChange() = queuedAcrossBuild(true)

    private fun queuedAcrossBuild(reopen: Boolean) {
        p.mixToken = { "film#1" }
        p.update(film, uriOf, 1.0)
        assertNull(p.start(1.0))
        p.scrubSeek(0.0)
        val player = p.player
        val old = checkNotNull(frameEffect().receipt)
        val clock = metadata()
        val task = java.util.concurrent.FutureTask<Unit> {
            clock.report(0)
            old.drawn(0, 0, 500)
        }
        Thread(task).start()
        task.get(5, java.util.concurrent.TimeUnit.SECONDS)
        if (reopen) p.mixToken = { "film#2" }
        assertNull(p.update(film, uriOf, 1.0, force = true))
        if (reopen) {
            assertNotSame(player, p.player)
            assertFalse(p.wantsPlayback)
            assertNull(p.start(1.0))
        } else assertSame(player, p.player)
        p.scrubSeek(0.0)
        val current = checkNotNull(frameEffect().receipt)
        assertNotSame(old, current)
        val main = shadowOf(Looper.getMainLooper())
        main.idle()
        assertEquals(ScrubHandoff.Phase.SEEKING, p.handoffView.phase)
        metadata().report(0)
        main.idle()
        assertEquals(ScrubHandoff.Phase.RELEASED, p.handoffView.phase)
        current.drawn(0, 0, 600)
        main.idle()
        assertEquals(ScrubHandoff.Phase.CONFIRMED, p.handoffView.phase)
    }

    @Test fun oldDragReceiptIsIgnoredAfterRebuild() {
        p.update(film, uriOf, 1.0)
        p.awaitsDrag = true
        val old = checkNotNull(frameEffect().receipt)
        assertNull(p.update(film, uriOf, 1.0, force = true))
        old.drawn(20_000, 0, 10)
        assertNull(p.dragDrawn.latest(10))
        checkNotNull(frameEffect().receipt).drawn(40_000, 0, 20)
        assertEquals(40_000L, p.dragDrawn.latest(20))
    }

    @Test fun drawnFrameIsNotYetAPickedFrame() {
        assertFalse(p.canCopyMonitor)
        assertNull(p.update(film, uriOf, 1.0))
        assertFalse(p.pictureReady(true))
        assertFalse(p.canCopyFrame)
        listener.onRenderedFirstFrame()
        assertTrue(p.canCopyFrame)
        assertTrue(p.picking)
        assertFalse(p.pictureReady(true))
        p.seek(4.0) // no slot remains to pick at the end of the sequence
        assertTrue(p.pictureReady(true))
        assertFalse(p.pictureReady(false))
    }

    @Test fun soundAloneCopiesMonitorButNoFrame() {
        assertNull(p.update(sound, soundUri(), 1.0))
        assertTrue(p.canCopyMonitor)
        assertFalse(p.canCopyFrame)
    }

    @Test fun heldChangeIsBuiltOnlyWhenResumed() {
        p.mixToken = { "first" }
        assertNull(p.update(film, uriOf, 1.0))
        listener.onRenderedFirstFrame()
        val before = p.pictureGeneration
        var hold = true
        var asked = 0
        p.beforePictureChange = { _, _ -> asked++; hold }

        p.mixToken = { "second" }
        assertNull(p.update(film, uriOf, 1.0))
        assertEquals(1, asked)
        assertEquals(before, p.pictureGeneration)

        assertFalse(p.sameProjectAsShown)
        assertFalse(p.canCopyMonitor)
        assertFalse(p.canCopyFrame)
        hold = false
        p.resumePictureChange(1.0, true)
        assertTrue(p.sameProjectAsShown)
        assertEquals(before + 1, p.pictureGeneration)
        assertFalse(p.canCopyFrame)
        listener.onRenderedFirstFrame()
        assertTrue(p.canCopyFrame)
    }

    @Test fun lateFrameAfterReleaseAllowsNoCopy() {
        p.update(film, uriOf, 1.0)
        val old = listener
        old.onRenderedFirstFrame()
        assertTrue(p.canCopyMonitor)
        val generation = p.pictureGeneration
        p.release()
        old.onRenderedFirstFrame()
        p.resumePictureChange(1.0, true)
        assertFalse(p.canCopyMonitor)
        assertFalse(p.canCopyFrame)
        assertEquals(generation, p.pictureGeneration)
        assertTrue(errors.isEmpty())
    }

    @Test fun anIdenticalProjectStillNeedsItsOwnFirstFrame() {
        p.mixToken = { "film#1" }
        p.update(film, uriOf, 1.0)
        val old = listener
        old.onRenderedFirstFrame()
        assertTrue(p.compositionDrawn)
        p.update(film, uriOf, 1.0)
        org.junit.Assert.assertSame(old, listener)
        old.onRenderedFirstFrame()
        p.mixToken = { "film#2" }
        assertFalse(p.canCopyFrame)
        p.update(film, uriOf, 1.0)
        assertFalse(p.compositionDrawn)
        old.onRenderedFirstFrame()
        assertFalse(p.compositionDrawn)
        assertFalse(p.canCopyFrame)
        old.onPlayerError(PlaybackException("stale", java.io.IOException(), PlaybackException.ERROR_CODE_IO_UNSPECIFIED))
        assertTrue(errors.isEmpty())
        listener.onRenderedFirstFrame()
        assertTrue(p.compositionDrawn)
        assertTrue(p.canCopyFrame)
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
        val generation = p.pictureGeneration
        assertNull(p.refresh(1.0))
        assertFalse("the surface has the project before", p.surfaceWaits)
        assertEquals(generation, p.pictureGeneration)
        assertNull(p.update(film, uriOf, 1.0))
        assertFalse(p.surfaceWaits)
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

    // Run just the task under test. Draining the looper also delivers IO errors from the dummy film.
    private val handler get() = org.robolectric.util.ReflectionHelpers.getField<android.os.Handler>(p, "main")
    private fun queued(name: String): Runnable {
        val task = checkNotNull(org.robolectric.util.ReflectionHelpers.getField<Runnable?>(p, name))
        assertTrue(name, handler.hasCallbacks(task))
        return task
    }

    private fun deliver(name: String) {
        val task = queued(name)
        handler.removeCallbacks(task)
        task.run()
    }

    @Test fun changingProjectsBeforeTheRetryDropsThePreviousPlayRequest() {
        p.mixToken = { "a#1" }
        waitingToPlay()
        val old = p.player
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        p.mixToken = { "b#2" }
        deliver("pendingReload")
        assertSame(old, p.player)
        assertFalse(p.wantsPlayback)
        assertTrue(errors.isEmpty())
    }

    private fun retiredRetry(retire: () -> Unit) {
        waitingToPlay()
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        val old = queued("pendingReload")
        retire()
        val generation = p.pictureGeneration
        val owner = p.player
        assertFalse(handler.hasCallbacks(old))
        old.run()
        assertSame(owner, p.player)
        assertEquals(generation, p.pictureGeneration)
        assertTrue(errors.isEmpty())
    }

    @Test fun releaseRetiresTheQueuedRetry() = retiredRetry { p.release() }
    @Test fun clearingRetiresTheQueuedRetry() = retiredRetry { p.update(Snapshot.EMPTY, uriOf, 0.0) }
    @Test fun anExplicitReloadRetiresTheQueuedRetry() = retiredRetry { assertNull(p.reload(1.0)) }

    private fun readyPlayer() {
        p.update(film, uriOf, 1.0)
        org.robolectric.util.ReflectionHelpers.setField(p.player, "playbackState", Player.STATE_READY)
        androidx.media3.common.SimpleBasePlayer::class.java.getDeclaredMethod("invalidateState")
            .apply { isAccessible = true }.invoke(p.player)
        assertEquals(Player.STATE_READY, p.player.playbackState)
    }

    @Test fun readyPlayerWithoutFrameNotificationFallsBackOnlyOnce() {
        readyPlayer()
        listener.onPlaybackStateChanged(Player.STATE_READY)
        deliver("assumeShown")
        assertTrue(p.frameShown && p.surfaceHeld)
        assertFalse(p.canCopyFrame)
        assertEquals(1, p.framesShown)
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(assumeQueued())
    }

    @Test fun alreadyReadyWhenTheSurfaceChangesNeedsNoNewReadyEvent() {
        readyPlayer()
        listener.onRenderedFirstFrame()
        val previous = Any()
        val current = Any()
        p.monitorAttached(previous)
        p.monitorAttached(current)
        p.monitorDetached(previous)
        assertFalse(p.surfaceHeld)
        deliver("assumeShown")
        assertTrue(p.surfaceHeld)
        assertEquals(1, p.framesShown)
    }

    @Test fun detachedSurfaceCannotClaimAnAssumedOrLateFrame() {
        readyPlayer()
        val surface = Any()
        p.monitorAttached(surface)
        val late = queued("assumeShown")
        p.monitorDetached(surface)
        assertFalse(handler.hasCallbacks(late))
        late.run()
        listener.onPlaybackStateChanged(Player.STATE_READY)
        listener.onRenderedFirstFrame()
        assertFalse(assumeQueued())
        assertFalse(p.surfaceHeld)
        assertEquals(0, p.framesShown)
    }

    @Test fun unmonitoredSurfaceCannotClaimAHeldFrame() {
        readyPlayer()
        p.monitorAttached(Any(), tracked = false)
        deliver("assumeShown")
        assertTrue(p.frameShown)
        assertFalse(p.surfaceHeld)
        listener.onRenderedFirstFrame()
        assertFalse(p.surfaceHeld)
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(assumeQueued())
    }

    @Test fun callbacksFromBeforeClearingCannotReachTheRefilledTimeline() {
        p.update(film, uriOf, 1.0)
        val old = listener
        old.onRenderedFirstFrame()
        val before = p.framesShown
        repeat(2) { p.update(Snapshot.EMPTY, uriOf, 0.0) }
        p.update(film, uriOf, 0.0)
        assertNotSame(old, listener)
        old.onPlaybackStateChanged(Player.STATE_READY)
        old.onRenderedFirstFrame()
        old.onPlayerError(PlaybackException("old", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(before, p.framesShown)
        assertFalse(p.frameShown || p.surfaceHeld || assumeQueued())
        assertTrue(errors.isEmpty())
    }

    @Test fun reopeningTheSameProjectCannotInheritAPendingRetry() {
        var token = "a#1"
        p.mixToken = { token }
        waitingToPlay()
        val old = p.player
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        token = "b#2"
        assertFalse(p.canCopyFrame)
        token = "a#3"
        deliver("pendingReload")
        assertSame(old, p.player)
        assertFalse(p.wantsPlayback)
        assertTrue(errors.isEmpty())
    }

    @Test fun changingProjectsBeforeThePlayTimeoutDropsThePreviousPlayRequest() {
        p.mixToken = { "a#1" }
        waitingToPlay()
        p.mixToken = { "b#2" }
        deliver("deferredPlay")
        assertFalse(p.wantsPlayback)
    }

    @Test fun aFreshPlayWhileWaitingForTheNewProjectCanStartWithoutAFrameSignal() {
        p.mixToken = { "a#1" }
        waitingToPlay()
        val previous = queued("deferredPlay")
        p.mixToken = { "a#2" }
        waitingToPlay()
        previous.run()
        assertTrue(p.startPending)
        deliver("deferredPlay")
        assertTrue(p.player.playWhenReady)
        assertFalse(p.startPending)
    }

    @Test fun updateBeforeRetryCannotCarryPlayOverToAnotherProject() {
        p.mixToken = { "a#1" }
        waitingToPlay()
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        p.mixToken = { "b#2" }
        assertNull(p.update(film, uriOf, 1.0))
        assertFalse(p.wantsPlayback)
    }

    @Test fun runningPlaybackSurvivesOnlyRebuildsOfTheSameProject() {
        p.mixToken = { "a#1" }
        waitingToPlay()
        deliver("deferredPlay")
        assertNull(p.update(film, uriOf, 1.0, force = true))
        assertTrue(p.startPending)
        deliver("deferredPlay")
        p.mixToken = { "b#2" }
        assertNull(p.update(film, uriOf, 1.0))
        assertFalse(p.wantsPlayback)
    }

    private fun waitingToPlay() {
        assertNull(p.update(film, uriOf, 1.0))
        assertNull(p.start(1.0))
        assertTrue(p.startPending)
        assertFalse(p.player.playWhenReady)
    }

    private fun assumeQueued(): Boolean {
        val fallback = org.robolectric.util.ReflectionHelpers.getField<Runnable>(p, "assumeShown")
        return handler.hasCallbacks(fallback)
    }

    @Test fun terminalErrorCancelsFirstFrameWaitBeforeReportingIt() {
        waitingToPlay()
        var pending: Boolean? = null
        p.onError = { pending = p.wantsPlayback }
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals(false, pending)
        assertFalse(p.startPending)
        assertFalse(p.wantsPlayback)
    }

    @Test fun terminalDecoderErrorStopsAnAlreadyPlayingMonitor() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        p.start(1.0)
        assertTrue(p.player.playWhenReady)
        fail(PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED)
        assertEquals(listOf(Str.t(R.string.playback_decoder_failed)), errors)
        assertFalse(p.player.playWhenReady)
        assertFalse(p.wantsPlayback)
    }

    @Test fun secondTimeoutSupersedesTheQueuedRetry() {
        waitingToPlay()
        val old = p.player
        val generation = p.pictureGeneration
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertTrue(p.wantsPlayback)
        val retry = queued("pendingReload")
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertEquals(1, errors.size)
        assertFalse(handler.hasCallbacks(retry))
        retry.run()
        assertSame(old, p.player)
        assertEquals(generation, p.pictureGeneration)
        assertFalse(p.wantsPlayback)
    }

    @Test fun explicitRestartFromTheErrorHandlerIsNotCancelledByOldCleanup() {
        waitingToPlay()
        val old = p.player
        p.onError = { errors += it; assertNull(p.start(1.0)) }
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertEquals(1, errors.size)
        assertNotSame(old, p.player)
        assertTrue(p.wantsPlayback)
    }

    @Test fun pauseBeforeRetryKeepsTheReplacementPaused() {
        waitingToPlay()
        val old = p.player
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        assertTrue(p.startPending)
        p.pause()
        deliver("pendingReload")
        assertNotSame(old, p.player)
        assertFalse(p.wantsPlayback)
    }

    private val pausedSec get() = org.robolectric.util.ReflectionHelpers.getField<Double?>(p, "pausedSec")

    /** At 25 fps the pick for 1.44 s leaves the player in its pre-roll, at 1319 ms. */
    private fun pickInPreRoll() {
        assertNull(p.update(film, uriOf, 1.0))
        p.seek(1.44)
        assertEquals(1319L, p.player.currentPosition)
        assertEquals(1.44, pausedSec!!, 0.0)
    }

    @Test fun pausedRetriesKeepThePlayheadInsteadOfThePickPreRoll() {
        pickInPreRoll()
        repeat(3) {
            val old = p.player
            fail(PlaybackException.ERROR_CODE_TIMEOUT)
            deliver("pendingReload")
            assertNotSame(old, p.player)
            assertEquals(1.44, pausedSec!!, 0.0)
            assertEquals(1319L, p.player.currentPosition)
            assertFalse(p.wantsPlayback)
            p.onStableProgress()
        }
        assertTrue(errors.isEmpty())
    }

    /** An error inside setComposition: update() has cleared the pick and asks for it again only after the error. */
    private fun failDuringSwap() {
        pickInPreRoll()
        org.robolectric.util.ReflectionHelpers.setField(p, "pausedSec", null)
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
    }

    @Test fun errorDuringASwapReloadsAtThePickAskedForAfterIt() {
        failDuringSwap()
        val old = p.player
        p.seek(1.44, moves = false)
        deliver("pendingReload")
        assertNotSame(old, p.player)
        assertEquals(1.44, pausedSec!!, 0.0)
        assertEquals(1319L, p.player.currentPosition)
        assertFalse(p.wantsPlayback)
    }

    @Test fun aNewerPausedSeekBeforeTheRetryWins() {
        failDuringSwap()
        p.seek(1.44, moves = false)
        p.seek(3.0)
        deliver("pendingReload")
        assertEquals(3.0, pausedSec!!, 0.0)
    }

    @Test fun pausedRetryWithoutAPickKeepsThePlayersPosition() {
        pickInPreRoll()
        deliver("pickTimeout")
        assertNull(pausedSec)
        assertEquals(1440L, p.player.currentPosition)
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        deliver("pendingReload")
        assertEquals(1.44, pausedSec!!, 0.0)
    }

    @Test fun retryWhilePlayingKeepsThePlayersPosition() {
        assertNull(p.update(film, uriOf, 1.0))
        listener.onRenderedFirstFrame()
        assertNull(p.start(1.0))
        p.player.seekTo(1319)
        // a playhead left over from a pause must not win over where playback is
        org.robolectric.util.ReflectionHelpers.setField(p, "pausedSec", 1.44)
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        deliver("pendingReload")
        assertEquals(1319L, p.player.currentPosition)
        assertTrue(p.wantsPlayback)
    }

    @Test fun retryPreservesARequestedStartUntilTheReplacementGetsAFrame() {
        waitingToPlay()
        val old = listener
        fail(PlaybackException.ERROR_CODE_TIMEOUT)
        deliver("pendingReload")
        assertNotSame(old, listener)
        assertTrue(p.startPending)
        old.onRenderedFirstFrame()
        assertFalse(p.frameShown)
        assertTrue(p.startPending)
        listener.onRenderedFirstFrame()
        deliver("deferredPlay")
        assertFalse(p.startPending)
        assertTrue(p.player.playWhenReady)
    }

    @Test fun lateFrameFromDeadPlayerDoesNotAuthorizeACopy() {
        p.update(film, uriOf, 1.0)
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        val before = p.framesShown
        listener.onRenderedFirstFrame()
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(p.canCopyFrame)
        assertFalse(p.frameShown)
        assertEquals(before, p.framesShown)
        assertFalse(assumeQueued())
    }

    @Test fun readyAfterFirstFrameDoesNotArmAFakeSecondFrame() {
        p.update(film, uriOf, 1.0)
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertTrue(assumeQueued())
        listener.onRenderedFirstFrame()
        assertFalse(assumeQueued())
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertFalse(assumeQueued())
        assertEquals(1, p.framesShown)
    }

    @Test fun readyFallbackIsDroppedOnError() {
        p.update(film, uriOf, 1.0)
        listener.onPlaybackStateChanged(Player.STATE_READY)
        assertTrue(assumeQueued())
        fail(PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND)
        assertFalse(assumeQueued())
    }

    @Test fun clearingAPlayingTimelineDoesNotAutoPlayTheNextClip() {
        p.update(film, uriOf, 1.0)
        listener.onRenderedFirstFrame()
        assertNull(p.start(1.0))
        assertTrue(p.player.playWhenReady)
        p.update(Snapshot.EMPTY, uriOf, 0.0)
        assertFalse(p.hasContent)
        assertFalse(p.wantsPlayback)
        assertNull(p.update(film, uriOf, 0.0))
        assertFalse(p.wantsPlayback)
    }

    @Test fun clearingTheTimelineIgnoresDelayedFrameAndError() {
        waitingToPlay()
        val old = listener
        val count = p.framesShown
        p.update(Snapshot.EMPTY, uriOf, 0.0)
        old.onRenderedFirstFrame()
        old.onPlaybackStateChanged(Player.STATE_READY)
        old.onPlayerError(PlaybackException("old", null, PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND))
        assertEquals(count, p.framesShown)
        assertFalse(p.wantsPlayback)
        assertFalse(assumeQueued())
        assertTrue(errors.isEmpty())
    }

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
        deliver("pendingReload")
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

    private val photoId = 900L
    private val blendUri: (Long) -> Uri? = {
        Uri.parse("file:///media/$it.${if (it == 2L) "jpg" else "mp4"}")
    }
    private var token = "a#1"

    private fun load(s: Snapshot) = assertNull(p.update(s, blendUri, 1.0))

    private fun blendSnap(alone: Boolean = false): Snapshot {
        val top = track(2, listOf(clip(photoId, 0.0, 4.0, item = 2L)))
        return snap(if (alone) listOf(top) else listOf(track(1, listOf(clip(100, 0.0, 4.0, item = 1L))), top))
    }

    private fun withSizes(test: () -> Unit) {
        for (i in 1L..2L) CoverSizes.putForTest(blendUri(i)!!, StackCover.Picture(1280, 720))
        try {
            p.mixToken = { token }
            test()
        } finally {
            for (i in 1L..2L) CoverSizes.putForTest(blendUri(i)!!, null)
        }
    }

    private fun assertPrepared() {
        assertTrue(p.blendReady)
        assertTrue(photoId in p.planApart)
    }

    private fun assertReset() {
        assertFalse(p.blendReady)
        assertFalse(p.blendTried)
        assertFalse(photoId in p.planApart)
    }

    private fun prepare() {
        assertTrue(p.blendPreparable(photoId))
        assertNull(p.prepareBlend(photoId, 1.0))
        assertPrepared()
    }

    @Test fun prepareRepeatRefreshAndRelease() = withSizes {
        val s = blendSnap()
        load(s)
        assertReset()
        prepare()
        val count = p.blendsPrepared
        assertNull(p.prepareBlend(photoId, 1.0))
        assertEquals(count, p.blendsPrepared)
        load(s)
        assertPrepared()
        assertNull(p.prepareBlend(null, 1.0))
        assertFalse(p.blendReady)
        assertFalse(photoId in p.planApart)
        assertEquals(count + 1, p.blendsPrepared)
        assertNull(p.prepareBlend(null, 1.0))
        assertEquals(count + 1, p.blendsPrepared)
    }

    @Test fun filmUnknownAndLonePhotoAreNotPrepared() = withSizes {
        fun rejected(id: Long) {
            val count = p.blendsPrepared
            assertFalse(p.blendPreparable(id))
            assertNull(p.prepareBlend(id, 1.0))
            assertEquals(count, p.blendsPrepared)
            assertReset()
        }
        load(blendSnap())
        rejected(100)
        rejected(999)
        token = "b#2"
        load(blendSnap(alone = true))
        rejected(photoId)
    }

    @Test fun newTokenForgetsPreparation() = withSizes {
        val s = blendSnap()
        load(s)
        // A different project, then another visit to the same one.
        for (next in listOf("b#2", "b#3")) {
            prepare()
            token = next
            load(s)
            assertReset()
        }
    }

    @Test fun newTokenForgetsTriedBlendAfterNormal() = withSizes {
        val s = blendSnap()
        load(s)
        for (next in listOf("b#2", "b#3")) {
            prepare()
            p.grades = mapOf(photoId to ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE)))
            load(s)
            assertTrue(p.blendTried)
            p.grades = emptyMap()
            load(s)
            assertTrue(p.blendTried)
            assertPrepared()
            token = next
            load(s)
            assertReset()
        }
    }

    private val difference get() =
        mapOf(photoId to ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE)))

    @Test fun chosenBlendStaysInProjectButNotInNext() = withSizes {
        val s = blendSnap()
        load(s)
        p.grades = difference
        load(s)
        p.grades = emptyMap()
        load(s)
        assertTrue(p.blendTried)
        assertTrue(photoId in p.planApart)
        token = "b#2"
        load(s)
        assertFalse(p.blendTried)
        assertFalse(p.blendReady)
        assertFalse(photoId in p.planApart)
    }

    @Test fun savedBlendInNewProjectIsNotTried() = withSizes {
        val s = blendSnap()
        load(s)
        token = "b#2"
        p.grades = difference
        load(s)
        assertFalse(p.blendTried)
    }

    @Test fun deferredChangeResetsOnlyOnce() = withSizes {
        val s = blendSnap()
        load(s)
        prepare()
        p.beforePictureChange = { _, _ -> true }
        token = "b#2"
        load(s)
        assertFalse(p.blendReady)
        p.grades = difference
        load(s)
        assertTrue(p.blendTried)
        load(s)
        assertTrue(p.blendTried)
    }

    @Test fun prepareBeforeNewLoadDoesNotSeedNewProject() = withSizes {
        val s = blendSnap()
        load(s)
        token = "b#2"
        assertFalse(p.blendPreparable(photoId))
        assertNull(p.prepareBlend(photoId, 0.0))
        p.grades = difference
        load(s)
        assertFalse(p.blendTried)
    }

    @Test fun delayedCallsCannotRebuildThePreviousProject() = withSizes {
        val s = blendSnap()
        load(s)
        prepare()
        var calls = 0
        p.beforePictureChange = { _, _ -> calls++; false }
        token = "b#2"
        val count = p.blendsPrepared
        assertNull(p.refresh(1.0))
        assertEquals(0, calls)
        assertNull(p.reload(1.0))
        assertEquals(0, calls)
        assertNull(p.prepareBlend(null, 1.0))
        assertEquals(count, p.blendsPrepared)
        assertEquals(0, calls)
        load(s)
        assertEquals(1, calls)
        assertReset()
    }
}
