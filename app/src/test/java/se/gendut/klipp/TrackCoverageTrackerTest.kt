package se.gendut.klipp

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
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
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.FaceLandmarks
import se.gendut.klipp.engine.FacePicture
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTrack
import se.gendut.klipp.engine.WindowTracker
import java.util.concurrent.ConcurrentLinkedQueue

/** The tracker's own work round the engine and the models: which frames, in which order, turned how, and everything closed after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [
    TrackCoverageShadows.Extractor::class, TrackCoverageShadows.Retriever::class, TrackCoverageShadows.Codec::class,
    TrackCoverageShadows.Native::class, TrackCoverageShadows.Faces::class, TrackCoverageShadows.Persons::class,
])
class TrackCoverageTrackerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file = TrackCoverageStage.newFile()
    private val x = { t: Double -> 0.25 + 0.1 * t }
    private val y = { t: Double -> 0.7 - 0.05 * t }

    @Before fun setUp() = TrackCoverageStage.reset(ctx)
    @After fun tearDown() {
        Film.open.countDown()
        WindowTracker.followSize = true
    }

    private fun window(t: Double) = Window(shape = 1, cx = x(t).toFloat(), cy = y(t).toFloat(), rx = 0.08f, ry = 0.08f)
    private fun assertOn(name: String, track: WindowTrack, ref: Double, times: Iterable<Double>, by: Double) {
        for (t in times) {
            val m = track.withSmooth(0f).at(t)
            assertEquals("$name: x at $t", x(t) - x(ref), m[0].toDouble(), by)
            assertEquals("$name: y at $t", y(t) - y(ref), m[1].toDouble(), by)
        }
    }

    /** Each way a phone stores its picture, at different frame rates; back over several stored stretches, and forward. */
    @Test fun anObjectIsFollowedBothWaysHoweverTheFileIsTurned() {
        for ((rotation, fps) in listOf(0 to 24, 90 to 30, 180 to 60, 270 to 25)) {
            val name = "$rotation°, $fps fps"
            Film.reset()
            Film.fps = fps; Film.frames = 3 * fps + 5; Film.rotation = rotation
            // (another thing where the window would be in a picture turned wrongly)
            film { t -> listOf(box(x(t), y(t), 0.06, 0.06), box(0.75, 0.25, 0.06, 0.06)) }
            val seen = ConcurrentLinkedQueue<WindowTracker.Sample>()
            val progress = ConcurrentLinkedQueue<Float>()
            val track = runBlocking { WindowTracker.track(ctx, file, 2.5, 0.0, 3.0, window(2.5), { progress += it }, { seen += it }, face = false) }
            assertEquals("$name: every frame once", 3 * fps + 1, track.size)
            assertEquals(name, 0.0, track.t0, 1e-6)
            assertOn(name, track, 2.5, (0..30).map { it / 10.0 }, 0.02)
            // the points shown over the picture lie on the object, upright
            for (s in seen) {
                assertEquals("$name: the point at ${s.t}", x(s.t), s.pts!![0].toDouble(), 0.02)
                assertEquals("$name: the point at ${s.t}", y(s.t), s.pts!![1].toDouble(), 0.02)
            }
            assertEquals(1f, progress.last(), 0f)
            assertTrue(progress.all { it in 0f..1f })
            assertAllClosed()
        }
    }

    @Test fun onlyForwardStartsAtTheFrameGivenAndTheSizeIsFollowedWhenAsked() {
        Film.frames = 64
        film { t -> listOf(box(0.5, 0.5, 0.05 + 0.05 * t, 0.1)) }
        fun run() = runBlocking { WindowTracker.track(ctx, file, 1.0, 0.0, 2.0, Window(shape = 2), {}, forwardOnly = true, face = false) }
        val grown = run()
        assertEquals(1.0, grown.t0, 1e-6)
        assertEquals(31, grown.size)
        assertEquals("from 0.1 to 0.15 wide", 1.5f, grown.s.last(), 0.05f)
        WindowTracker.followSize = false
        assertTrue(run().s.all { it == 1f })
    }

    /** A face followed both ways with MediaPipe in a file on its side; a second face in the picture is never taken. */
    @Test fun aFaceIsFollowedBothWaysAndNotSwapped() {
        Film.frames = 64
        Film.rotation = 90
        film { t -> listOf(box(x(t), y(t), 0.09, 0.05), box(0.75, 0.25, 0.09, 0.05)) }
        val track = runBlocking { WindowTracker.track(ctx, file, 1.0, 0.0, 2.0, window(1.0), {}, face = true) }
        assertEquals(61, track.size)
        assertOn("the face", track, 1.0, (0..20).map { it / 10.0 }, 0.02)
        val r = FaceCompute.last!!
        assertEquals(FaceCompute.Path.GPU to "done", r.path to r.outcome)
        // (the reference frame is read in both directions)
        assertEquals(62 to 62, r.frames to r.found)
        assertAllClosed()
    }

    /** No face at all is a result: a window that stays, with no confidence in any frame. */
    @Test fun aWindowWithoutAFaceStaysWhereItWasPut() {
        film { emptyList() }
        val track = runBlocking { WindowTracker.track(ctx, file, 0.0, 0.0, 1.0, window(0.0), {}, face = true) }
        assertEquals(track.size, track.weak)
        assertTrue(track.dx.all { it == 0f } && track.dy.all { it == 0f } && track.s.all { it == 1f })
        assertEquals(0, FaceCompute.last!!.found)
    }

    /** Some decoders refuse the operating rate asked for: they are set up without it. */
    @Test fun aDecoderThatRefusesTheRateIsUsedWithoutIt() {
        Film.refusesRate = true
        film { t -> listOf(box(x(t), y(t))) }
        val track = runBlocking { WindowTracker.track(ctx, file, 0.0, 0.0, 1.0, window(0.0), {}, face = false) }
        assertEquals(1, Film.resets.get())
        assertOn("without the rate", track, 0.0, listOf(0.5, 1.0), 0.02)
    }

    /** One direction breaks: the other stops with it, the error is the one that happened, and nothing is left open. */
    @Test fun aFailureInOneDirectionEndsBothAndClosesEverything() {
        for (face in listOf(false, true)) for ((why, breaks) in listOf<Pair<String, () -> Unit>>(
            "the decoder broke" to { Film.failAt = 5 }, "unreadable" to { Film.unreadable = true }, "no video in the file" to { Film.soundOnly = true },
        )) {
            Film.reset()
            film { t -> listOf(box(x(t), y(t))) }
            breaks()
            val e = runCatching { runBlocking { WindowTracker.track(ctx, file, 1.0, 0.0, 2.0, window(1.0), {}, face = face) } }.exceptionOrNull()
            assertEquals("face $face", why, e?.message)
            if (face) assertEquals("failed", FaceCompute.last!!.outcome)
            assertAllClosed()
        }
        assertNull("the file's fault, not the GPU's", FaceCompute.gpuFailure)
    }

    @Test fun aCancelledTrackingReadsNoFurther() {
        film { t -> listOf(box(x(t), y(t))) }
        Film.gateAt = 10
        val seen = ConcurrentLinkedQueue<Double>()
        val job = CoroutineScope(Dispatchers.Default).async {
            WindowTracker.track(ctx, file, 0.0, 0.0, 2.0, window(0.0), {}, { seen += it.t }, face = false)
        }
        until("the film's tenth frame") { Film.reached.count == 0L }
        job.cancel()
        Film.open.countDown()
        val e = runCatching { runBlocking { job.await() } }.exceptionOrNull()
        assertTrue("$e", e is CancellationException)
        assertTrue("read on to ${seen.last()}", seen.last() < 11.5 / 30)
        assertAllClosed()
    }

    /**
     * The camera's path is the frames' movements added up. Where nothing can be told – ten frames without anything to
     * see – the last movement goes on for two frames, then the camera is taken to stand still.
     */
    @Test fun theCamerasPathGoesOnBrieflyWhereNothingCanBeSeen() {
        // two pixels a frame
        val step = 2.0 / Film.width
        Film.scene = TrackCoverageShadows.Scene { f -> if (f in 30..39) emptyArray() else arrayOf(box(0.2 + step * f, 0.5)) }
        val progress = ConcurrentLinkedQueue<Float>()
        val (path, blur) = runBlocking { WindowTracker.cameraPath(ctx, file, 0.0, 2.0) { progress += it } }
        assertNull("no motion of the parts was asked for", blur)
        assertEquals(61, path.size)
        assertEquals("steady until then", 29 * step, path.dx[29].toDouble(), 1e-4)
        assertEquals("two frames more", 31 * step, path.dx[31].toDouble(), 1e-4)
        assertEquals("then still", 31 * step, path.dx[40].toDouble(), 1e-4)
        assertEquals("and on from there", (31 + 20) * step, path.dx[60].toDouble(), 1e-4)
        assertEquals("the frames without a movement of their own", 11, path.weak)
        assertTrue(path.dy.all { kotlin.math.abs(it) < 1e-5f } && path.s.all { it == 1f })
        assertEquals(1f, progress.last(), 1e-3f)
        assertAllClosed()
    }

    /** The search squares cover the whole region, overlapping, and never reach outside it. */
    @Test fun aWideSearchLooksEverywhere() {
        for ((w, h) in listOf(1280.0 to 720.0, 720.0 to 1280.0, 300.0 to 300.0, 640.0 to 80.0)) {
            val sides = FaceLandmarks.tiles(w, h)
            assertEquals("the whole region first", maxOf(w, h), sides[0], 0.0)
            for (side in sides) {
                val at = FaceLandmarks.tileCentres(10.0, 20.0, w, h, side)
                for (i in 0..20) for (j in 0..20) {
                    val px = 10 + w * i / 20; val py = 20 + h * j / 20
                    assertTrue("$w×$h, side $side: ($px, $py) is missed", at.any { kotlin.math.abs(it[0] - px) <= side / 2 + 1e-6 && kotlin.math.abs(it[1] - py) <= side / 2 + 1e-6 })
                }
                if (side <= w) assertTrue(at.all { it[0] - side / 2 >= 10 - 1e-6 && it[0] + side / 2 <= 10 + w + 1e-6 })
                if (side <= h) assertTrue(at.all { it[1] - side / 2 >= 20 - 1e-6 && it[1] + side / 2 <= 20 + h + 1e-6 })
            }
        }
        assertEquals("a small region needs no smaller squares", 1, FaceLandmarks.tiles(100.0, 100.0).size)
    }

    /** The analysed size: upright, at most 1280 on the long side, and never too small to crop from. */
    @Test fun theAnalysedSizeIsUprightAndBounded() {
        assertEquals(1280 to 720, FacePicture.workSize(3840, 2160, 0))
        assertEquals(720 to 1280, FacePicture.workSize(3840, 2160, 90))
        assertEquals(720 to 1280, FacePicture.workSize(3840, 2160, 270))
        assertEquals("not made larger", 320 to 180, FacePicture.workSize(320, 180, 180))
        assertEquals(1280 to 16, FacePicture.workSize(4000, 20, 0))
    }
}
