package se.gendut.klipp

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
import se.gendut.klipp.TrackCoverageStage.Companion.pass
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.CornerPin
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TitleFollow
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.WindowTracker

/** A pinned title's corners tracked ([PinTrackService]) on a synthetic film of a sign whose four corners drift to the right. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class K90TitlePinTrackTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file: Uri = TrackCoverageStage.newFile()
    private val gs = GradeState()
    private var steps = 0
    private val quad = floatArrayOf(0.3f, 0.3f, 0.7f, 0.3f, 0.7f, 0.7f, 0.3f, 0.7f)
    /** Over the middle second of the two seconds long clip. */
    private val title = Clip(5, "Skylt", ClipKind.TITLE, 0, 0.5f, 1f, 0f, 5f, 0)

    /** The sign's corners as they are at 1 s, a light spot in each, [inset] from the picture's middle; 0.1 to the right a second. */
    private fun sign(inset: Double, halfW: Double = 0.05, halfH: Double = 0.09, seen: (Double) -> Boolean = { true }) = film { t ->
        if (!seen(t)) emptyList()
        else listOf(-1 to -1, 1 to -1, 1 to 1, -1 to 1).map { (x, y) -> box(0.5 + x * inset + 0.1 * (t - 1), 0.5 + y * inset, halfW, halfH) }
    }

    @Before fun setUp() {
        TrackCoverageStage.reset(ctx)
        WindowTracker.faces = false
        PinTrackService.message = null
        // (a corner's window lies 30 % of the way to the middle)
        sign(0.14)
        gs.setPin(5, CornerPin(quad))
        gs.history = { _, _, _ -> steps++ }
    }

    @After fun tearDown() {
        Film.open.countDown()
        PinTrackService.leave()
        until("nothing runs") { PinTrackService.target == null && Film.codecs.get() == 0 && Film.extractors.get() == 0 }
        PinTrackService.message = null
        TitleFollow.publish(emptyMap(), emptyMap(), null)
    }

    private fun clip(reverse: Boolean = false, uri: Uri? = file) = ColorClip(1, "clip", 0f, 2f, uri, 0.0, 1, reverse = reverse, item = 7)

    private fun publish(scale: Double = 100.0, reverse: Boolean = false) = TitleFollow.publish(emptyMap(), emptyMap(),
        Snapshot(0.0, 30.0, false, false, listOf(MediaInfo(7, "a", "/a.mp4", 2.0, true, false, 1920, 1080, 30.0, null, null)),
            SequenceSnap(1920, 1080, 2.0, listOf(TrackSnap(1, "V1", false, false, listOf(ClipSnap(1, 7, "a", 0.0, 2.0, 0.0, 1.0, null, scale = scale, reverse = reverse)))), emptyList())),
        gs.pins.toMap())

    private fun begin(playhead: Float = 1f, c: ColorClip = clip(), t: Clip = title) = PinTrackService.start(ctx, gs, t, c, playhead)
    private fun track(playhead: Float = 1f, c: ColorClip = clip()) {
        begin(playhead, c)
        until("the tracking ends") { PinTrackService.target == null }
    }
    private fun midway() {
        Film.gateAt = 36
        begin()
        until("the film's thirty-sixth frame") { Film.reached.count == 0L && (PinTrackService.progress ?: 0f) > 0f }
    }

    /** What the message begins with when [secs] of the clip were tracked (how long it took is not known). */
    private fun said(secs: Double) = Str.t(R.string.titlepin_tracked, secs, 987.0).substringBefore("987")

    /** Every corner of the title at [t] is the pinned one moved [dx]. */
    private fun assertMoved(t: Double, dx: Double) {
        val q = TitleFollow.pinQuad(5, t)!!
        for (i in 0 until 4) {
            assertEquals("corner $i's x at $t", quad[2 * i] + dx, q[2 * i].toDouble(), 0.01)
            assertEquals("corner $i's y at $t", quad[2 * i + 1].toDouble(), q[2 * i + 1].toDouble(), 0.01)
        }
    }

    @Test fun theCornersFollowTheSignWhereTheTitleCoversIt() {
        publish()
        track()
        val made = gs.pins[5]!!.track!!
        assertEquals(1L, made.clip)
        assertEquals("the picture's shape is kept", 16f / 9, made.aspect!!, 1e-4f)
        for (w in made.wins) {
            assertEquals("only what the title covers", 0.5, w.track!!.t0, 0.05)
            assertEquals(1.5, w.track!!.end, 0.05)
        }
        publish()
        for (t in listOf(0.6, 1.0, 1.4)) assertMoved(t, 0.1 * (t - 1))
        assertTrue(PinTrackService.message, PinTrackService.message!!.startsWith(said(0.999)))
        assertFalse("nothing was uncertain", "·" in PinTrackService.message!!)
        assertNull(PinTrackService.progress)
        assertEquals("one undo step", 1, steps)
        assertAllClosed()
    }

    @Test fun onAReversedClipTheyGoTheOtherWay() {
        publish(reverse = true)
        track(c = clip(reverse = true))
        publish(reverse = true)
        for (t in listOf(0.6, 1.0, 1.4)) assertMoved(t, -0.1 * (t - 1))
    }

    /** At 200 % the corners lie nearer the middle in the clip's own picture, and what moves there moves twice as far on screen. */
    @Test fun aScaledClipIsTrackedInItsOwnPicture() {
        sign(0.07, 0.04, 0.05)
        publish(scale = 200.0)
        track()
        assertArrayEquals(floatArrayOf(0.4f, 0.4f, 0.6f, 0.4f, 0.6f, 0.6f, 0.4f, 0.6f), gs.pins[5]!!.track!!.corners, 1e-4f)
        assertArrayEquals("the pin itself is on the finished picture", quad, gs.pins[5]!!.quad, 1e-4f)
        publish(scale = 200.0)
        for (t in listOf(0.6, 1.0, 1.4)) assertMoved(t, 0.2 * (t - 1))
    }

    @Test fun trackingAgainStartsWhereTheCornersAreNow() {
        publish()
        track()
        publish()
        track(1.4f)
        val again = gs.pins[5]!!
        assertEquals(1.4, again.track!!.refT, 1e-4)
        assertEquals("not where they were first put", 0.34f, again.quad[0], 0.01f)
        publish()
        for (t in listOf(0.6, 1.0, 1.4)) assertMoved(t, 0.1 * (t - 1))
        assertEquals(2, steps)
    }

    /** The playhead outside the title: tracked from the nearest frame the title is on. */
    @Test fun thePlayheadIsTakenInsideTheTitle() {
        track(0f)
        assertEquals(0.5, gs.pins[5]!!.track!!.refT, 1e-6)
        track(9f)
        assertEquals(1.499, gs.pins[5]!!.track!!.refT, 1e-4)
    }

    @Test fun framesWithoutTheSignAreToldAsUncertain() {
        sign(0.14) { it !in 1.19..1.31 }
        track()
        val weak = gs.pins[5]!!.track!!.wins.sumOf { it.track!!.weak }
        assertTrue("all four corners lost it: $weak", weak >= 4)
        val m = PinTrackService.message!!
        assertTrue(m, m.startsWith(said(0.999)) && m.endsWith(" · " + Str.p(R.plurals.colortools_uncertain_frames, weak, weak)))
    }

    @Test fun whatCannotBeTrackedSaysWhyAndKeepsThePin() {
        begin(c = clip(uri = null))
        assertEquals(Str.t(R.string.colortools_clip_file_missing), PinTrackService.message)
        assertNull(PinTrackService.target)
        Film.failAt = 40
        track()
        assertEquals(Str.t(R.string.colortools_tracking_failed, "the decoder broke"), PinTrackService.message)
        Film.failAt = -1
        // (an error with no words of its own is told by its kind)
        Film.scene = TrackCoverageShadows.Scene { throw IllegalStateException() }
        track()
        assertEquals(Str.t(R.string.colortools_tracking_failed, "IllegalStateException"), PinTrackService.message)
        assertEquals(CornerPin(quad), gs.pins[5])
        assertEquals(0, steps)
        assertNull(PinTrackService.progress)
        assertAllClosed()
    }

    @Test fun aTitleWithoutAPinStartsNothing() {
        gs.pins.remove(5L)
        begin()
        assertNull(PinTrackService.target)
        assertNull(PinTrackService.progress)
        assertEquals(0, Film.extractors.get())
    }

    @Test fun stoppedOrLeftMidwayThePinIsAsBefore() {
        for (leave in listOf(false, true)) {
            Film.reset()
            sign(0.14)
            midway()
            assertEquals(5L, PinTrackService.target)
            assertTrue("the first of four corners: ${PinTrackService.progress}", PinTrackService.progress!! <= 0.25f)
            if (leave) PinTrackService.leave() else PinTrackService.cancel()
            Film.open.countDown()
            until("it has stopped") { PinTrackService.target == null }
            assertEquals(Str.t(if (leave) R.string.analysis_left_project else R.string.colortools_tracking_cancelled), PinTrackService.message)
            assertNull(PinTrackService.target)
            assertEquals(CornerPin(quad), gs.pins[5])
            assertEquals(0, steps)
            assertAllClosed()
        }
        // (nothing runs: leaving only takes the last message away)
        PinTrackService.leave()
        assertNull(PinTrackService.message)
    }

    /** Another title tracked before the first is done: the first ends without a word and without ending the second's. */
    @Test fun aLaterTrackingTakesOver() {
        gs.setPin(6, CornerPin(quad))
        midway()
        begin(t = title.copy(id = 6))
        assertEquals(6L, PinTrackService.target)
        Film.open.countDown()
        until("the second ends") { PinTrackService.target == null }
        assertNull(gs.pins[5]!!.track)
        assertNotNull(gs.pins[6]!!.track)
        assertTrue(PinTrackService.message, PinTrackService.message!!.startsWith(said(0.999)))
        assertAllClosed()
    }

    @Test fun aTrackNoLongerOfThisTitleIsNotKept() {
        val theirs = CornerPin.of(0.1f, 0.1f, 0.2f, 0.2f)
        val meanwhile = listOf<Pair<String, () -> CornerPin?>>(
            "changed pin" to { theirs.also { gs.setPin(5, it) } },
            "let go" to { gs.setPin(5, null); null },
            "another file" to { gs.clipInfo = { clip(uri = Uri.parse("content://media/other")).copy(item = 8) }; CornerPin(quad) },
            "another project" to { gs.clipInfo = null; gs.load(JSONObject().put("_pin", JSONObject().put("5", theirs.toJson()))); theirs },
        )
        for ((what, change) in meanwhile) {
            Film.reset()
            sign(0.14)
            gs.setPin(5, CornerPin(quad))
            midway()
            val left = change()
            val before = steps
            Film.open.countDown()
            until("it ends") { PinTrackService.target == null }
            assertEquals(what, Str.t(R.string.analysis_not_kept), PinTrackService.message)
            assertEquals(what, left, gs.pins[5])
            assertEquals(what, before, steps)
        }
    }

    @Test fun cancellingBeforeTheFirstFrameReleasesTheTitle() {
        for (leave in listOf(false, true)) {
            begin()
            assertEquals(5L, PinTrackService.target)
            PinTrackService.cancel()
            if (leave) PinTrackService.leave()
            pass(1000)
            assertNull(PinTrackService.target)
            assertNull(PinTrackService.progress)
            assertEquals(Str.t(if (leave) R.string.analysis_left_project else R.string.colortools_tracking_cancelled), PinTrackService.message)
            assertEquals(CornerPin(quad), gs.pins[5])
            assertEquals(0, steps)
            assertAllClosed()
        }
    }

    @Test fun replacingBeforeTheFirstFrameOnlyTracksTheNewTitle() {
        gs.setPin(6, CornerPin(quad))
        begin()
        begin(t = title.copy(id = 6))
        until("the replacement ends") { PinTrackService.target == null }
        pass(1000)
        assertNull(PinTrackService.progress)
        assertNull(gs.pins[5]!!.track)
        assertNotNull(gs.pins[6]!!.track)
        assertTrue(PinTrackService.message.orEmpty().startsWith(said(0.999)))
        assertAllClosed()
    }

    private fun clipAt(start: Float, end: Float) =
        ColorClip(1, "clip", start, end, file, 0.0, 1, item = 7)

    private fun noClip() = Str.t(R.string.titleui_follow_no_clip)

    private fun rejected() = listOf(
        clipAt(0f, title.start - 0.1f),
        clipAt(title.end + 0.1f, 2f),
        clipAt(0f, title.start),
        clipAt(title.end, 2f),
        clipAt(0f, title.start + 0.0005f),
        clipAt(title.end - 0.0005f, 2f),
    )

    @Test fun noUsableOverlapIsRefused() {
        for (c in rejected()) {
            PinTrackService.message = null
            PinTrackService.start(ctx, gs, title, c, title.start)
            assertEquals("${c.start}..${c.end}", noClip(), PinTrackService.message)
            assertNull(PinTrackService.target)
        }
        assertEquals(CornerPin(quad), gs.pins[5])
        assertAllClosed()
        assertEquals(0, steps)
    }

    @Test fun refusalLeavesRunningJobAlone() {
        midway()
        for (c in rejected()) {
            PinTrackService.message = null
            PinTrackService.start(ctx, gs, title, c, title.start)
            assertEquals(noClip(), PinTrackService.message)
            assertEquals(5L, PinTrackService.target)
        }
        Film.open.countDown()
        until("the tracking ends") { PinTrackService.target == null }
        assertTrue(PinTrackService.message!!.startsWith(said(0.999)))
        assertNotNull(gs.pins[5]!!.track)
        assertAllClosed()
        assertEquals(1, steps)
    }

    @Test fun twoMillisecondsOfOverlapIsNotRefused() {
        PinTrackService.start(ctx, gs, title, clipAt(title.end - 0.002f, 2f), title.end)
        assertEquals(5L, PinTrackService.target)
        PinTrackService.cancel()
        until("the short track stops") { PinTrackService.target == null }
        assertAllClosed()
    }
}
