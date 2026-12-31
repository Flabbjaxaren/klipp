package se.gendut.klipp

import android.content.Context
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

/** The mask's tracking when something else happens meanwhile: the mask gone, tracking started again, the backward stretch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class, TrackCoverageShadows.Native::class])
class K90TrackMaskTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val gs = GradeState()
    private var steps = 0
    private val walk = { t: Double -> 0.3 + 0.1 * t }
    private val clip = ColorClip(1, "clip", 0f, 2f, TrackCoverageStage.newFile(), 0.0, 0, item = 1)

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

    private fun masked(at: Double = 0.0, stab: Stabilization? = null, keys: List<MaskKey> = emptyList()) =
        gs.set(1, ClipGrade(stab = stab, layer = LayerFx(mask = LayerMask(cx = walk(at).toFloat(), w = 0.2f, h = 0.3f, keys = keys))), record = false)
    private fun assertOnIt(vararg times: Double) { for (t in times) assertEquals("at $t", walk(t), gs.of(1).layer!!.mask!!.at(t).cx.toDouble(), 0.012) }
    private fun ends() = until("the tracking ends") { MaskTrackService.target == null }
    private fun held(at: Int, begin: () -> Unit) { Film.gateAt = at; begin(); until("the film's frame $at") { Film.reached.count == 0L } }

    /** The mask taken away while it is tracked (or the whole grade): none is made again, and nothing is said of a result. */
    @Test fun aMaskTakenAwayMeanwhileIsNotMadeAgain() {
        for (left in listOf(ClipGrade(), ClipGrade(layer = LayerFx()))) {
            Film.reset()
            film { t -> listOf(box(walk(t), 0.5)) }
            masked()
            held(30) { MaskTrackService.start(ctx, gs, clip, 0f) }
            gs.set(1, left, record = false)
            pass(250)
            Film.open.countDown()
            ends()
            assertNull(gs.shown(1)?.layer?.mask)
            assertNull(gs.live)
            assertNull(MaskTrackService.message)
            assertFalse(MaskTrackService.done)
            assertEquals(0, steps)
            MaskTrackService.start(ctx, gs, clip, 0f)
            assertNull("no mask: nothing starts", MaskTrackService.target)
            assertAllClosed()
        }
    }

    /** Started again before it was done: the first one's end neither says "canceled" nor clears the second one's result. */
    @Test fun aSecondTrackingReplacesTheFirstInSilence() {
        masked()
        held(30) { MaskTrackService.start(ctx, gs, clip, 0f) }
        Film.gateAt = -1
        MaskTrackService.start(ctx, gs, clip, 0f)
        ends()
        val said = MaskTrackService.message
        assertTrue(said, MaskTrackService.done)
        Film.open.countDown()
        until("the first one has ended") { Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        pass(1000)
        assertEquals(said, MaskTrackService.message)
        assertTrue(MaskTrackService.done)
        assertEquals("one undo step", 1, steps)
        assertOnIt(0.0, 1.0, 1.9)
        assertAllClosed()
    }

    /** Forward is done while backward still goes: the playhead goes over to the frame reached backward, and back at the end. */
    @Test fun thePlayheadGoesAlongBackwardWhenForwardIsDone() {
        Film.frames = 100
        masked(at = 3.0)
        val shown = mutableListOf<Float>()
        // (backward's first stretch is 3 to 1 s; it is held in the second)
        held(10) { MaskTrackService.start(ctx, gs, clip.copy(end = 3.2f), 3f) { shown += it } }
        until("the playhead is at the first stretch's end") { pass(250); shown.isNotEmpty() && near(shown.last().toDouble(), 1.0, 0.02) }
        assertEquals("the mask is seen along the part done", walk(1.5), gs.live!!.second.layer!!.mask!!.at(1.5).cx.toDouble(), 0.012)
        Film.open.countDown()
        ends()
        assertEquals(3f, shown.last(), 0f)
        assertOnIt(0.0, 1.0, 2.0, 3.1)
    }

    /** A stabilization that moves nothing (or has no path), of a file that doesn't tell its size: the mask lies on the object. */
    @Test fun aStillCameraLeavesTheTrackAsItIs() {
        val n = Film.frames
        val still = WindowTrack(0.0, 1.0 / 30, FloatArray(n), FloatArray(n), FloatArray(n) { 1f }, FloatArray(n) { 1f }, 0f)
        Film.sizeUnknown = true
        val before = MaskKey(0.1, 0.9f, 0.9f, 0.1f, 0.1f)
        val start = MaskKey(0.5, walk(0.5).toFloat(), 0.5f, 0.2f, 0.3f)
        for (path in listOf(WindowTrack.EMPTY, still)) {
            masked(stab = Stabilization(path, strength = 1f, mode = 1), keys = listOf(before, start))
            MaskTrackService.start(ctx, gs, clip.copy(srcIn = 0.5, end = 1f), 0f)
            ends()
            assertTrue(MaskTrackService.message, MaskTrackService.done)
            assertOnIt(0.5, 1.0, 1.5)
            assertEquals("the key before the clip stays", before, gs.of(1).layer!!.mask!!.keys.first())
        }
        assertAllClosed()
    }

    @Test fun anErrorWithoutWordsIsNamed() {
        masked()
        Film.scene = TrackCoverageShadows.Scene { f -> if (f == 12) throw IllegalStateException() else arrayOf(box(0.3, 0.5)) }
        MaskTrackService.start(ctx, gs, clip, 0f)
        ends()
        assertEquals(Str.t(R.string.masktrack_failed, "IllegalStateException"), MaskTrackService.message)
        assertFalse(gs.of(1).layer!!.mask!!.animated)
        assertAllClosed()
    }

    @Test fun aSourceTimeIsFoundOnTheTimeline() {
        val c = clip.copy(start = 4f, end = 6f, srcIn = 1.0, speed = 2.0)
        assertEquals(4.5f, c.timelineAt(2.0), 1e-5f)
        assertEquals("counted from the end", 5.5f, c.copy(reverse = true).timelineAt(2.0), 1e-5f)
        assertEquals(listOf(4f, 6f), listOf(c.timelineAt(0.0), c.timelineAt(99.0)))
        assertEquals("a freeze frame shows it all along", 4f, c.copy(hold = 2.0).timelineAt(2.0), 0f)
    }
}
