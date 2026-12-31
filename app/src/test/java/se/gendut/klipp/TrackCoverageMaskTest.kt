package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.assertAllClosed
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.TrackCoverageStage.Companion.near
import se.gendut.klipp.TrackCoverageStage.Companion.pass
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey
import se.gendut.klipp.engine.Stabilization
import se.gendut.klipp.engine.WindowTrack
import se.gendut.klipp.engine.WindowTracker
import kotlin.math.PI
import kotlin.math.sin

/** The layer mask's tracking ([MaskTrackService]) on a synthetic film: the mask lies on the object, and lands only where it was made for. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class TrackCoverageMaskTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file: Uri = TrackCoverageStage.newFile()
    private val gs = GradeState()
    private var steps = 0
    private val shown = mutableListOf<Float>()
    private val walk = { t: Double -> 0.3 + 0.2 * t }

    @Before fun setUp() {
        TrackCoverageStage.reset(ctx)
        WindowTracker.faces = false
        film { t -> listOf(box(walk(t), 0.5)) }
        gs.history = { _, _, _ -> steps++ }
    }

    @After fun tearDown() {
        Film.open.countDown()
        MaskTrackService.leave()
        until("nothing runs") { MaskTrackService.target == null && Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        pass(1000)
    }

    private fun clip(start: Float = 0f, end: Float = 2f, speed: Double = 1.0, reverse: Boolean = false, hold: Double? = null, uri: Uri? = file) =
        ColorClip(1, "clip", start, end, uri, 0.0, 0, speed = speed, reverse = reverse, hold = hold, item = 1)

    private fun masked(m: LayerMask, stab: Stabilization? = null) { gs.set(1, ClipGrade(stab = stab, layer = LayerFx(mask = m))); steps = 0 }
    private fun mask() = gs.of(1).layer!!.mask!!
    private fun begin(c: ColorClip, playhead: Float) = MaskTrackService.start(ctx, gs, c, playhead) { shown += it }
    private fun track(c: ColorClip, playhead: Float) {
        begin(c, playhead)
        until("the tracking ends") { MaskTrackService.target == null }
    }

    /** Placed on the object in the middle of the clip: it lies on it from the first frame to the last, in few keyframes. */
    @Test fun theMaskFollowsTheObjectBothWaysFromThePlayhead() {
        masked(LayerMask(shape = LayerMask.ELLIPSE, cx = 0.5f, cy = 0.5f, w = 0.2f, h = 0.3f, feather = 0.1f, invert = true))
        track(clip(), 1f)
        val m = mask()
        for (i in 0..20) {
            val at = m.at(i / 10.0)
            assertEquals("at ${i / 10.0}", walk(i / 10.0), at.cx.toDouble(), 0.01)
            assertEquals(0.5f, at.cy, 0.01f)
            assertEquals(0.2f, at.w, 0.02f)
        }
        assertTrue("${m.keys.size} keyframes", m.keys.size < 30)
        assertTrue("they follow the picture", m.keys.all { it.tracked })
        assertEquals("its look is kept", LayerMask.ELLIPSE to true, m.shape to m.invert)
        assertEquals(0.1f, m.feather, 0f)
        assertEquals("one undo step", 1, steps)
        assertTrue(MaskTrackService.done)
        assertEquals(1L, MaskTrackService.lastClip)
        assertNull(MaskTrackService.progress)
        pass(1000)
        assertNull(MaskTrackService.progress)
        assertEquals("the playhead is back where it was", 1f, shown.last(), 0f)
        assertAllClosed()
    }

    /** Backwards at double speed: the playhead's frame is counted from the clip's end. The keys outside the clip stay. */
    @Test fun aReversedFastClipIsTrackedFromTheFrameItShows() {
        val outside = MaskKey(5.0, 0.9f, 0.9f, 0.1f, 0.1f)
        val inside = MaskKey(0.7, 0.44f, 0.5f, 0.2f, 0.2f)
        masked(LayerMask(keys = listOf(inside, outside)))
        // 0.65 s into the clip: source 2 − 1.3 = 0.7, where the mask was placed
        track(clip(start = 4f, end = 5f, speed = 2.0, reverse = true), 4.65f)
        for (t in listOf(0.0, 0.7, 1.9)) assertEquals("at $t", walk(t), mask().at(t).cx.toDouble(), 0.012)
        assertTrue(outside in mask().keys)
        assertFalse("replaced by the track", inside in mask().keys)
    }

    /** The object gone for a third of a second: the frames are told as uncertain, and it is picked up again. */
    @Test fun framesWithoutTheObjectAreToldAsUncertain() {
        film { t -> listOfNotNull(box(walk(t), 0.5).takeIf { t < 0.99 || t > 1.32 }) }
        masked(LayerMask(cx = 0.3f, w = 0.2f, h = 0.3f))
        track(clip(), 0f)
        assertTrue(MaskTrackService.message, MaskTrackService.message!!.endsWith(Str.p(R.plurals.masktrack_weak_frames, 10, 10)))
        assertEquals(walk(1.9), mask().at(1.9).cx.toDouble(), 0.01)
    }

    /**
     * A slow shake of the camera that the stabilization takes out: the object stands still in the picture seen, and so
     * does the mask – tracked in the file, it swung with the camera.
     */
    @Test fun onAStabilizedClipTheMaskStandsStillWithThePicture() {
        val (cx, stab) = stabilizedMask()
        track(clip(), 0f)
        assertTrue(MaskTrackService.message, MaskTrackService.done)
        for (i in 0..58) assertEquals("frame $i", cx, mask().at(i / 30.0).cx, 0.015f)
        assertEquals("the stabilization stays", stab, gs.of(1).stab)
    }

    private fun midway() {
        masked(LayerMask(cx = 0.3f, w = 0.2f, h = 0.3f))
        Film.gateAt = 30
        begin(clip(), 0f)
        until("the film's thirtieth frame") { Film.reached.count == 0L && (MaskTrackService.progress ?: 0f) > 0f }
    }

    /** While it runs the mask is seen going along, and the playhead with it; nothing is saved of that. */
    @Test fun theTrackSoFarIsShownWhileItRuns() {
        midway()
        pass(250)
        until("the track so far is shown") { gs.live != null && shown.isNotEmpty() }
        val live = gs.live!!.second.layer!!.mask!!
        assertTrue("${live.keys.last().t}", near(live.keys.last().t, 29 / 30.0, 0.02))
        assertEquals(walk(0.9), live.at(0.9).cx.toDouble(), 0.01)
        assertTrue("$shown", near(shown.last().toDouble(), 29 / 30.0, 0.02))
        assertFalse(mask().animated)
        assertEquals(0, steps)
        Film.open.countDown()
        until("the tracking ends") { MaskTrackService.target == null }
        pass(1000)
        assertNull("the preview is let go", gs.live)
        assertTrue(mask().animated)
    }

    @Test fun stoppedOrLeftMidwayTheMaskIsAsBefore() {
        for (leave in listOf(false, true)) {
            Film.reset()
            film { t -> listOf(box(walk(t), 0.5)) }
            midway()
            if (leave) MaskTrackService.leave() else MaskTrackService.cancel()
            Film.open.countDown()
            until("it has stopped") { MaskTrackService.target == null }
            assertEquals(Str.t(if (leave) R.string.analysis_left_project else R.string.masktrack_canceled), MaskTrackService.message)
            assertFalse(MaskTrackService.done)
            assertFalse(mask().animated)
            assertEquals(0, steps)
            pass(1000)
            assertNull(MaskTrackService.progress)
            assertNull(gs.live)
            assertAllClosed()
        }
    }

    /** Another project opened meanwhile, whose clip 1 has a mask of its own: it keeps it. */
    @Test fun anotherProjectsMaskIsLeftAlone() {
        midway()
        val theirs = LayerMask(cx = 0.8f)
        gs.load(org.json.JSONObject().put("1", ClipGrade(layer = LayerFx(mask = theirs)).toJson()))
        Film.open.countDown()
        until("it ends") { MaskTrackService.target == null }
        assertEquals(Str.t(R.string.analysis_not_kept), MaskTrackService.message)
        assertFalse(MaskTrackService.done)
        assertEquals(0.8f, mask().cx, 1e-5f)
        assertFalse(mask().animated)
        assertEquals(0, steps)
    }

    @Test fun whatCannotBeTrackedSaysWhy() {
        begin(clip(uri = null), 0f)
        assertEquals(Str.t(R.string.masktrack_file_missing), MaskTrackService.message)
        begin(clip(hold = 1.0), 0f)
        assertEquals(Str.t(R.string.masktrack_freeze_frame), MaskTrackService.message)
        begin(clip(), 0f)
        assertNull("no mask: nothing starts", MaskTrackService.target)
        masked(LayerMask(cx = 0.3f))
        Film.failAt = 12
        track(clip(), 0f)
        assertEquals(Str.t(R.string.masktrack_failed, "the decoder broke"), MaskTrackService.message)
        assertFalse(mask().animated)
        assertFalse(MaskTrackService.done)
        assertAllClosed()
    }

    @Test fun cancellingBeforeTheFirstFrameLeavesOtherLiveChangesAlone() {
        masked(LayerMask(cx = 0.3f, w = 0.2f, h = 0.3f))
        val before = mask()
        for (leave in listOf(false, true)) {
            gs.setLive(99, ClipGrade())
            begin(clip(), 0f)
            assertEquals(1L, MaskTrackService.target)
            if (leave) MaskTrackService.leave() else MaskTrackService.cancel()
            pass(1200)
            assertNull(MaskTrackService.target)
            assertNull(MaskTrackService.progress)
            assertEquals(Str.t(if (leave) R.string.analysis_left_project else R.string.masktrack_canceled), MaskTrackService.message)
            assertEquals(99L, gs.live?.first)
            assertEquals(before, mask())
            assertEquals(0, steps)
            assertAllClosed()
        }
    }

    @Test fun cancelledMaskLeavesANewerPreviewAlone() {
        midway()
        until("the live mask") { pass(250); gs.live != null }
        MaskTrackService.cancel()
        gs.setLive(99, ClipGrade())
        Film.open.countDown()
        until("the tracking ends") { MaskTrackService.target == null }
        pass(1200)
        assertEquals(99L, gs.live?.first)
        assertEquals(0, steps)
        assertAllClosed()
    }

    private fun stabilizedMask(): Pair<Float, Stabilization> {
        val shake = { i: Int -> 0.04 * sin(2 * PI * i / 20) }
        Film.scene = TrackCoverageShadows.Scene { f -> arrayOf(box(0.6 + shake(f), 0.5)) }
        val n = Film.frames
        val path = WindowTrack(0.0, 1.0 / 30, FloatArray(n) { shake(it).toFloat() }, FloatArray(n), FloatArray(n) { 1f }, FloatArray(n) { 1f }, 0f)
        val stab = Stabilization(path, strength = 1f, mode = 1, maxZoom = 1.4f)
        // on the object as the stabilized picture shows it in the first frame
        val at = stab.transform(0.0, 16f / 9 * 1000, 1000f).map(0.1f * 16f / 9 * 1000, 0f)
        val cx = at[0] / (16f / 9 * 1000) + 0.5f
        masked(LayerMask(cx = cx, w = 0.2f, h = 0.3f), stab)
        return cx to stab
    }

    private fun currentJob() = runningMaskJob()

    private fun release(previous: kotlinx.coroutines.Job? = null, current: kotlinx.coroutines.Job = currentJob()) {
        assertTrue(previous !== current)
        Film.open.countDown()
        until("both tracking jobs end") { previous?.isCompleted != false && current.isCompleted && Film.codecs.get() == 0 }
        assertNull(MaskTrackService.target)
        pass(1200)
    }

    @Test fun aMaskRemovedOrProjectChangedUnderTheJobGetsNoTrack() {
        for (withPreview in listOf(false, true)) for (switch in listOf(false, true)) {
            Film.reset()
            film { t -> listOf(box(walk(t), 0.5)) }
            if (withPreview) {
                midway()
                until("partial mask is visible") { pass(250); gs.live?.second?.layer?.mask?.animated == true }
            } else {
                // Hold the first picture before any sample can reach the preview ticker.
                masked(LayerMask(cx = 0.3f, w = 0.2f, h = 0.3f))
                Film.gateAt = 0
                begin(clip(), 0f)
                until("first picture") { Film.reached.count == 0L }
                assertNull("no preview yet", gs.live)
            }
            if (switch) gs.load(org.json.JSONObject()) else gs.set(1, ClipGrade())
            steps = 0
            pass(250)
            release()
            assertNull(gs.live)
            assertEquals(if (switch) Str.t(R.string.analysis_not_kept) else null, MaskTrackService.message)
            assertNull(gs.of(1).layer?.mask)
            assertFalse(MaskTrackService.done)
            assertEquals(0, steps)
        }
    }

    @Test fun aLateDragCannotRestoreARemovedMaskWithTheFinishedTrack() {
        midway()
        val dragged = gs.of(1)
        // Removing the mask leaves another layer effect. A queued drag still has the old mask.
        gs.set(1, ClipGrade(layer = LayerFx(crop = LayerMask(w = 0.6f))))
        gs.setLive(1, dragged)
        val token = gs.liveToken
        steps = 0
        shown.clear()
        until("preview tick after drag") { pass(250); shown.isNotEmpty() }
        assertEquals(dragged, gs.live?.second)
        assertEquals(token, gs.liveToken)
        release()
        assertEquals(dragged, gs.live?.second)
        assertEquals(token, gs.liveToken)
        assertNull(gs.of(1).layer!!.mask)
        assertEquals(0.6f, gs.of(1).layer!!.crop!!.w, 0f)
        assertFalse(MaskTrackService.done)
        assertEquals(0, steps)
        gs.dropLive()
    }

    @Test fun aReplacingJobAloneLandsItsTrack() {
        midway()
        val old = currentJob()
        begin(clip(), 0f)
        val next = currentJob()
        release(old, next)
        assertTrue(MaskTrackService.message, MaskTrackService.done)
        assertTrue(mask().animated)
        assertEquals(1, steps)
        assertAllClosed()
    }

    @Test fun cancelledBeforeDispatchAfterAPreviewLeavesNothingLive() {
        midway()
        until("the live mask") { pass(250); gs.live != null }
        val before = gs.of(1).layer!!.mask
        val old = currentJob()
        begin(clip(), 0f)
        val next = currentJob()
        MaskTrackService.cancel()
        release(old, next)
        assertEquals(Str.t(R.string.masktrack_canceled), MaskTrackService.message)
        assertNull(gs.live)
        assertEquals(before, mask())
        assertEquals(0, steps)
        assertAllClosed()
    }

    @Test fun theStabilizedPreviewStandsStillWithThePicture() {
        val (cx, stab) = stabilizedMask()
        Film.gateAt = 30
        begin(clip(), 0f)
        until("the partial preview at the gate") {
            pass(250)
            Film.reached.count == 0L && (gs.live?.second?.layer?.mask?.keys?.lastOrNull()?.t ?: 0.0) > 0.5
        }
        assertEquals(cx, gs.live!!.second.layer!!.mask!!.at(0.5).cx, 0.015f)
        assertEquals(stab, gs.live!!.second.stab)
        release()
        assertTrue(MaskTrackService.done)
        assertNull(gs.live)
        assertAllClosed()
    }
}

internal fun runningMaskJob() = checkNotNull(
    org.robolectric.util.ReflectionHelpers.getStaticField<androidx.compose.runtime.State<kotlinx.coroutines.Job?>>(
        MaskTrackService::class.java, "job\$delegate",
    ).value,
)
