package se.gendut.klipp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.assertAllClosed
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.FaceLandmarks

/** Auto reframe from its button to the engine's keyframes, on a synthetic film: the picture it ends in, and every way it can stop. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class TrackCoverageReframeTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private var stage: TrackCoverageStage? = null
    private val said = mutableListOf<String>()
    private val walk = { t: Double -> 0.3 + 0.2 * t }

    @Before fun setUp() = TrackCoverageStage.reset(ctx)

    @After fun tearDown() {
        Film.open.countDown()
        AutoReframe.cancel()
        AutoReframe.message = null
        try {
            until("nothing runs") { AutoReframe.target == null && Film.codecs.get() == 0 }
        } finally {
            // (whether MediaPipe runs is asked again)
            try { stage?.close() } finally { ReflectionHelpers.setStaticField(FaceLandmarks::class.java, "works", null) }
        }
    }

    /** The other tests in the same process find the frame rate and the callbacks as they were, after one stage or several. */
    @Test fun aClosedStageLeavesNothingBehind() {
        val before = ControllerGlobals.now()
        for (fps in listOf(24.0, 60.0)) {
            on(StageClip(1), fps = fps)
            val during = ControllerGlobals.now()
            assertEquals(fps, projectFps, 0.0)
            for (k in before.keys - setOf("projectFps", "ProjectFit.fill")) assertNotEquals("$k: set by the controller", before[k], during[k])
        }
        stage!!.close()
        assertEquals(before, ControllerGlobals.now())
    }

    private fun on(vararg clips: StageClip, fps: Double = 30.0): TrackCoverageStage {
        stage?.close()
        return TrackCoverageStage(fps, clips = clips).also { stage = it }
    }

    private fun start(s: TrackCoverageStage, clip: Long = 1) = AutoReframe.start(ctx, s.controller, clip) { said += it }
    private fun finish(s: TrackCoverageStage) { start(s); until("the reframe ends") { AutoReframe.target == null } }
    private fun failed(why: Int) = Str.t(R.string.reframe_failed, Str.t(why))

    @Test fun theFaceStandsInTheMiddleAtEveryFrameRate() {
        for (fps in listOf(24, 30, 60)) {
            Film.reset()
            Film.fps = fps; Film.frames = 2 * fps + 1
            film { t -> listOf(box(walk(t), 0.5)) }
            val s = on(StageClip(1), fps = fps.toDouble())
            finish(s)
            s.assertFramed("$fps fps", 1, face = walk)
            assertEquals("$fps fps: from the clip's first frame", 0.0, s.keys().first().first, 1e-6)
            assertEquals("$fps fps: to its last", 2.0 - 1.0 / fps, s.keys().last().first, 1.01 / fps)
            assertEquals(Str.t(R.string.reframe_done, s.keys().size), AutoReframe.message)
            assertEquals(1L, AutoReframe.messageFor)
            assertEquals("one undo step", listOf(Str.t(R.string.reframe_undo)), s.undoSteps())
            assertNull(AutoReframe.progress)
            assertAllClosed()
        }
        assertEquals(Str.t(R.string.reframe_working), said.first())
        assertEquals(AutoReframe.message, said.last())
    }

    /** A trimmed clip further on in the film, at double speed, forwards and backwards: the keys fit the frames it shows. */
    @Test fun aRetimedAndReversedClipIsFramedByWhatItShows() {
        for (reverse in listOf(false, true)) {
            Film.reset()
            Film.frames = 91
            film { t -> listOf(box(0.2 + 0.2 * t, 0.5)) }
            val s = on(StageClip(1, start = 4.0, duration = 1.0, sourceIn = 0.5, speed = 2.0, reverse = reverse))
            finish(s)
            s.assertFramed("reverse $reverse", 1) { 0.2 + 0.2 * it }
            assertTrue(s.keys().all { it.first in 4.0..5.0 })
        }
    }

    /** Someone at the picture's side: the pan stops where the clip's edge would come into the frame. */
    @Test fun aFaceAtTheSideNeverBringsTheEdgeIntoTheFrame() {
        film { listOf(box(0.06, 0.5)) }
        val s = on(StageClip(1))
        finish(s)
        val shown = 1080 * s.scales().single() / 100
        for (k in s.keys()) assertEquals(shown / 2, k.second, 0.5)
    }

    /** The face behind something for a while: the pan goes on evenly over it; another face there meanwhile is not taken. */
    @Test fun aHiddenFaceIsPannedOverAndNotExchangedForAnother() {
        film { t -> listOfNotNull(box(walk(t), 0.5).takeIf { t < 0.8 || t > 1.1 }, box(0.92, 0.5)) }
        val s = on(StageClip(1))
        finish(s)
        s.assertFramed("hidden", 1, face = walk)
        val last = FaceCompute.last!!
        assertTrue("found in ${last.found} of ${last.frames}", last.found < last.frames && last.found > last.frames / 2)
    }

    /** The frame at the clip's end is the next shot's: its face doesn't pull the pan's end. */
    @Test fun theNextShotsFirstFrameIsLeftOut() {
        film { t -> listOf(if (t < 1.0 - 1e-3) box(0.4, 0.5) else box(0.44, 0.5)) }
        val s = on(StageClip(1, duration = 1.0))
        finish(s)
        s.assertFramed("still", 1, within = 15.0) { 0.4 }
    }

    /** The GPU gives up midway: the analysis runs again on the CPU, and nothing the GPU found is in the result. */
    @Test fun aFailedGpuRunLeavesNothingInTheResult() {
        film { t -> listOf(box(walk(t), 0.5)) }
        Film.landmarkerFailsAt = 25
        Film.bias = 0.12
        val s = on(StageClip(1))
        finish(s)
        s.assertFramed("after the GPU", 1, face = walk)
        assertEquals(FaceCompute.Path.CPU, FaceCompute.last!!.path)
        assertNotNull(FaceCompute.last!!.fellBack)
        assertNotNull("not tried again", FaceCompute.gpuFailure)
        assertAllClosed()
    }

    /** Where MediaPipe can't run, the engine's own face finder does the same job. */
    @Test fun withoutMediaPipeTheEngineFollowsTheFace() {
        ReflectionHelpers.setStaticField(FaceLandmarks::class.java, "works", false)
        film { t -> listOfNotNull(box(walk(t), 0.5).takeIf { t !in 0.5..0.7 }) }
        val s = on(StageClip(1))
        finish(s)
        s.assertFramed("YuNet", 1, face = walk)
        assertEquals(FaceCompute.Path.YUNET, FaceCompute.last!!.path)
        assertEquals("no landmarker used", 0, Film.landmarkerCalls.get())
        assertAllClosed()
    }

    @Test fun whatCannotBeReframedSaysWhyAndChangesNothing() {
        film { listOf(box(0.5, 0.5)) }
        val cases = listOf<Pair<String, () -> Unit>>(
            failed(R.string.reframe_no_face) to { film { emptyList() } },
            failed(R.string.reframe_no_picture) to { Film.sizeUnknown = true },
            Str.t(R.string.reframe_failed, "the decoder broke") to { Film.failAt = 10 },
            Str.t(R.string.reframe_failed, "unreadable") to { Film.unreadable = true },
            Str.t(R.string.reframe_failed, "no video in the file") to { Film.soundOnly = true },
        )
        for ((why, breaks) in cases) {
            Film.reset()
            film { listOf(box(0.5, 0.5)) }
            val s = on(StageClip(1))
            breaks()
            finish(s)
            assertEquals(why, AutoReframe.message)
            assertEquals(why, said.last())
            assertTrue("$why: changed ${s.changed()}", s.changed().isEmpty())
            assertNull(AutoReframe.progress)
            assertAllClosed()
        }
    }

    @Test fun aFreezeFrameAMissingFileAndAGoneClipStartNothing() {
        val s = on(StageClip(1, hold = 0.5), StageClip(2, item = 2, start = 2.0))
        start(s, 1)
        assertEquals(Str.t(R.string.analysis_freeze_frame), AutoReframe.message)
        s.link(2, null)
        start(s, 2)
        assertEquals(Str.t(R.string.masktrack_file_missing), AutoReframe.message)
        assertEquals(2L, AutoReframe.messageFor)
        said.clear()
        start(s, 99)
        assertTrue("a clip that isn't there: $said", said.isEmpty())
        assertNull(AutoReframe.target)
        assertEquals("nothing was opened", 0, Film.extractors.get())
    }

    /** Holds the film at frame 20, with the reframe of [clip] under way. */
    private fun midway(s: TrackCoverageStage, clip: Long = 1) {
        Film.gateAt = 20
        start(s, clip)
        until("the film's twentieth frame") { Film.reached.count == 0L && (AutoReframe.progress ?: 0f) > 0f }
        assertEquals(clip, AutoReframe.target)
        assertTrue("${AutoReframe.progress}", AutoReframe.progress!! in 0.2f..0.4f)
    }

    @Test fun stoppedMidwayNothingLandsAndTheFileIsLetGo() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1))
        midway(s)
        AutoReframe.cancel()
        Film.open.countDown()
        until("it has stopped") { AutoReframe.target == null }
        assertEquals(Str.t(R.string.masktrack_canceled), AutoReframe.message)
        assertTrue(s.changed().isEmpty())
        assertAllClosed()
        assertEquals("a stopped run isn't tried again on the CPU", FaceCompute.Path.GPU to "cancelled", FaceCompute.last!!.let { it.path to it.outcome })
    }

    @Test fun leavingTheProjectSaysThatItStoppedForThat() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1))
        midway(s)
        AutoReframe.leave()
        assertNull(AutoReframe.message)
        Film.open.countDown()
        until("it has stopped") { AutoReframe.target == null }
        assertEquals(Str.t(R.string.analysis_left_project), AutoReframe.message)
        assertTrue(s.changed().isEmpty())
    }

    /** The clip was moved, its file exchanged, or another project opened while the face was followed. */
    @Test fun aResultForAClipThatChangedMeanwhileIsNotUsed() {
        val changes = listOf<Pair<String, (TrackCoverageStage) -> Unit>>(
            "moved" to { it.edit(StageClip(1, start = 1.0)) },
            "deleted" to { it.edit(StageClip(2, start = 1.0)) },
            "relinked" to { it.link(1, TrackCoverageStage.newFile()) },
            "another project" to { it.anotherProject() },
        )
        for ((name, change) in changes) {
            Film.reset()
            film { t -> listOf(box(walk(t), 0.5)) }
            val s = on(StageClip(1))
            midway(s)
            change(s)
            Film.open.countDown()
            until("$name: it ends") { AutoReframe.target == null }
            assertEquals(name, Str.t(R.string.analysis_not_kept), AutoReframe.message)
            assertTrue("$name: ${s.changed()}", s.changed().isEmpty())
        }
    }

    /** F108: a second clip's reframe takes over; the first one's end says nothing over it and changes nothing. */
    @Test fun aSecondReframeTakesOverFromTheFirst() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1), StageClip(2, item = 2, start = 2.0))
        midway(s)
        start(s, 2)
        assertEquals(2L, AutoReframe.target)
        Film.open.countDown()
        until("the second one ends") { AutoReframe.target == null }
        s.assertFramed("the second clip", 2, face = walk)
        assertEquals(setOf(2L), s.changed())
        assertEquals(2L, AutoReframe.messageFor)
        assertEquals(Str.t(R.string.reframe_done, s.keys().size), AutoReframe.message)
        assertAllClosed()
    }

    @Test fun cancelledBeforeItsFirstDispatchItStillCleansUp() {
        val s = on(StageClip(1))
        start(s)
        val old = requireNotNull(AutoReframe.job)
        AutoReframe.cancel()
        until("the cancelled job completes") { old.isCompleted }
        assertNull(AutoReframe.target)
        assertNull(AutoReframe.progress)
        assertNull(AutoReframe.job)
        assertEquals(Str.t(R.string.masktrack_canceled), AutoReframe.message)
        assertEquals(listOf(Str.t(R.string.reframe_working)), said)
        assertTrue(s.changed().isEmpty())
    }

    @Test fun aRefusalAfterCancelIsNotOverwritten() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1), StageClip(2, item = 2, start = 2.0, hold = 0.5))
        midway(s)
        val old = AutoReframe.job!!
        AutoReframe.cancel()
        start(s, 2)
        assertNull(AutoReframe.target)
        assertNull(AutoReframe.progress)
        Film.open.countDown()
        until("the old one ends") { old.isCompleted && Film.codecs.get() == 0 }
        assertEquals(Str.t(R.string.analysis_freeze_frame), AutoReframe.message)
        assertEquals(2L, AutoReframe.messageFor)
        assertTrue(s.changed().isEmpty())
    }

    @Test fun leavingAfterCancelSaysTheProjectWasLeft() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1))
        midway(s)
        val old = AutoReframe.job!!
        AutoReframe.cancel()
        AutoReframe.leave()
        Film.open.countDown()
        until("it ends") { old.isCompleted && AutoReframe.target == null }
        assertEquals(Str.t(R.string.analysis_left_project), AutoReframe.message)
    }

    @Test fun theWorkingCallbackCanCancelItsOwnJob() {
        val s = on(StageClip(1))
        var old: kotlinx.coroutines.Job? = null
        AutoReframe.start(ctx, s.controller, 1) {
            said += it
            if (it == Str.t(R.string.reframe_working)) {
                old = AutoReframe.job
                AutoReframe.cancel()
            }
        }
        val started = requireNotNull(old)
        until("the job ends") { started.isCompleted }
        assertNull(AutoReframe.target)
        assertNull(AutoReframe.progress)
        assertEquals(Str.t(R.string.masktrack_canceled), AutoReframe.message)
        assertEquals(listOf(Str.t(R.string.reframe_working)), said)
        assertTrue(s.changed().isEmpty())
        assertAllClosed()
    }

    private fun quiet(s: TrackCoverageStage) { AutoReframe.start(ctx, s.controller, 1, null) }

    @Test fun withoutNotifySuccessAndFailureStillEndTheJob() {
        for (fail in listOf(false, true)) {
            Film.reset()
            film { t -> listOf(box(walk(t), 0.5)) }
            if (fail) Film.failAt = 10
            val s = on(StageClip(1))
            quiet(s)
            until("it ends") { AutoReframe.target == null }
            val why = if (fail) Str.t(R.string.reframe_failed, "the decoder broke") else Str.t(R.string.reframe_done, s.keys().size)
            assertEquals(why, AutoReframe.message)
            if (fail) assertTrue("${s.changed()}", s.changed().isEmpty()) else s.assertFramed("quiet", 1, face = walk)
            assertNull(AutoReframe.progress)
        }
    }

    @Test fun withoutNotifyAChangedClipIsLeftAlone() {
        film { t -> listOf(box(walk(t), 0.5)) }
        val s = on(StageClip(1))
        Film.gateAt = 30
        quiet(s)
        until("the gate") { Film.reached.count == 0L }
        s.edit(StageClip(1, start = 1.0))
        Film.open.countDown()
        until("it ends") { AutoReframe.target == null }
        assertEquals(Str.t(R.string.analysis_not_kept), AutoReframe.message)
        assertTrue("${s.changed()}", s.changed().isEmpty())
    }
}
