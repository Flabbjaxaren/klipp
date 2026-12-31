package se.gendut.klipp

import android.content.Context
import android.media.Image
import android.media.MediaCodec
import android.media.MediaFormat
import androidx.media3.inspector.MediaExtractorCompat
import androidx.test.core.app.ApplicationProvider
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarker
import com.google.mediapipe.tasks.vision.facelandmarker.FaceLandmarkerResult
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.assertAllClosed
import se.gendut.klipp.TrackCoverageStage.Companion.box
import se.gendut.klipp.TrackCoverageStage.Companion.film
import se.gendut.klipp.engine.Engine
import se.gendut.klipp.engine.FaceCompute
import se.gendut.klipp.engine.FaceFollow
import se.gendut.klipp.engine.FaceLandmarks
import se.gendut.klipp.engine.FacePicture
import se.gendut.klipp.engine.FaceSmooth
import se.gendut.klipp.engine.MotionFlow
import se.gendut.klipp.engine.TrackCloud
import se.gendut.klipp.engine.Window
import se.gendut.klipp.engine.WindowTracker
import se.gendut.klipp.engine.WindowTracker.Sample
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** How the phone under the synthetic film ([Film]) misbehaves. */
object K90TrackPhone {
    /** The decoder is behind: often no room for input, and pictures long after it. */
    @Volatile var slow = false
    /** Frames the decoder gives no picture for. */
    @Volatile var missing: (Int) -> Boolean = { false }
    @Volatile var format: (Int, MediaFormat) -> MediaFormat = { _, f -> f }
    /** The engine's trackers can't start. */
    @Volatile var refuses = false
    /** The engine's answer for its n-th frame (from 0). */
    @Volatile var reply: (Int, FloatArray?) -> FloatArray? = { _, r -> r }
    @Volatile var flowEnd: FloatArray? = null
    /** This landmarker (counted from 1) can't be made; 0 = all can. */
    @Volatile var landmarkerFails = 0
    val landmarkers = AtomicInteger()
    val frames = AtomicInteger()

    fun reset() {
        slow = false; missing = { false }; format = { _, f -> f }; refuses = false; reply = { _, r -> r }
        flowEnd = null; landmarkerFails = 0; landmarkers.set(0); frames.set(0)
    }
}

@Implements(value = MediaExtractorCompat::class, isInAndroidSdk = false)
class K90TrackExtractor : TrackCoverageShadows.Extractor() {
    @Implementation override fun getTrackFormat(track: Int): MediaFormat = K90TrackPhone.format(track, super.getTrackFormat(track))
}

@Implements(MediaCodec::class)
class K90TrackCodec : TrackCoverageShadows.Codec() {
    private var fed = 0
    private var asked = 0
    private var time = 0L
    @Implementation override fun dequeueInputBuffer(timeoutUs: Long): Int =
        if (K90TrackPhone.slow && fed++ % 4 == 0) MediaCodec.INFO_TRY_AGAIN_LATER else super.dequeueInputBuffer(timeoutUs)
    @Implementation override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        if (K90TrackPhone.slow && asked++ % 3 != 2) return MediaCodec.INFO_TRY_AGAIN_LATER
        return super.dequeueOutputBuffer(info, timeoutUs).also { if (it >= 0) time = info.presentationTimeUs }
    }
    @Implementation override fun getOutputImage(index: Int): Image? = if (K90TrackPhone.missing(Film.frameAt(time))) null else super.getOutputImage(index)
}

@Implements(value = Engine::class, isInAndroidSdk = false)
class K90TrackEngine {
    companion object {
        private val phone = K90TrackPhone
        private fun answer(r: FloatArray?) = phone.reply(phone.frames.getAndIncrement(), r)
        @JvmStatic @Implementation fun nativeTrackNew(w: Int, h: Int): Long = if (phone.refuses) 0L else TrackCoverageShadows.Native.nativeTrackNew(w, h)
        @JvmStatic @Implementation fun nativeTrackFree(h: Long) = TrackCoverageShadows.Native.nativeTrackFree(h)
        @JvmStatic @Implementation fun nativeTrackDensity(h: Long, d: Float) {}
        @JvmStatic @Implementation fun nativeTrackFrame(h: Long, buf: ByteBuffer, off: Int, row: Int, step: Int, w: Int, hh: Int, reset: Boolean, cx: Float, cy: Float, rx: Float, ry: Float, shape: Int): FloatArray? =
            answer(TrackCoverageShadows.Native.nativeTrackFrame(h, buf, off, row, step, w, hh, reset, cx, cy, rx, ry, shape))
        @JvmStatic @Implementation fun nativeMotionFrame(h: Long, buf: ByteBuffer, off: Int, row: Int, step: Int, w: Int, hh: Int): FloatArray? =
            TrackCoverageShadows.Native.nativeMotionFrame(h, buf, off, row, step, w, hh)
        @JvmStatic @Implementation fun nativeFaceNew(w: Int, h: Int, rotation: Int): Long = if (phone.refuses) 0L else TrackCoverageShadows.Native.nativeFaceNew(w, h, rotation)
        @JvmStatic @Implementation fun nativeFaceFree(h: Long) = TrackCoverageShadows.Native.nativeFaceFree(h)
        @JvmStatic @Implementation fun nativeFaceFrame(h: Long, buf: ByteBuffer, off: Int, row: Int, step: Int, w: Int, hh: Int, reset: Boolean, cx: Float, cy: Float, rx: Float, ry: Float): FloatArray? =
            answer(TrackCoverageShadows.Native.nativeFaceFrame(h, buf, off, row, step, w, hh, reset, cx, cy, rx, ry))
        // (the motion analysis is one more thing to let go: counted with the trackers)
        @JvmStatic @Implementation fun nativeFlowNew(w: Int, h: Int): Long = if (phone.refuses) 0L else { Film.trackers.incrementAndGet(); 7L }
        @JvmStatic @Implementation fun nativeFlowFree(h: Long) { Film.trackers.decrementAndGet() }
        @JvmStatic @Implementation fun nativeFlowFrame(h: Long, buf: ByteBuffer, off: Int, row: Int, step: Int, w: Int, hh: Int): FloatArray? = answer(null)
        @JvmStatic @Implementation fun nativeFlowFinish(h: Long): FloatArray? = phone.flowEnd
    }
}

@Implements(value = FaceLandmarker::class, isInAndroidSdk = false)
class K90TrackLandmarker {
    @Implementation fun detectForVideo(image: MPImage, ms: Long): FaceLandmarkerResult = TrackCoverageShadows.Faces().detectForVideo(image, ms)
    @Implementation fun detect(image: MPImage): FaceLandmarkerResult = TrackCoverageShadows.Faces().detect(image)

    companion object {
        @JvmStatic @Implementation fun __staticInitializer__() {}
        @JvmStatic @Implementation fun createFromOptions(c: Context, o: FaceLandmarker.FaceLandmarkerOptions): FaceLandmarker {
            if (K90TrackPhone.landmarkers.incrementAndGet() == K90TrackPhone.landmarkerFails) throw IllegalStateException("no delegate")
            return TrackCoverageShadows.Faces.createFromOptions(c, o)
        }
    }
}

/** The tracker where the phone, the file or the engine doesn't do as expected: what is told of each frame, and that all is let go. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90TrackExtractor::class, K90TrackCodec::class, K90TrackEngine::class, K90TrackLandmarker::class, TrackCoverageShadows.Retriever::class])
class K90TrackTrackerTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val file = TrackCoverageStage.newFile()
    private val phone = K90TrackPhone
    private val seen = ConcurrentLinkedQueue<Sample>()
    private val x = { t: Double -> 0.25 + 0.1 * t }

    @Before fun setUp() { TrackCoverageStage.reset(ctx); again() }
    @After fun tearDown() { stabDown(); phone.reset(); Film.reset(); mediaPipe(null); FaceCompute.setMode(ctx, FaceCompute.Mode.AUTO) }

    private fun again() { Film.reset(); phone.reset(); seen.clear(); film { t -> listOf(box(x(t), 0.5)) } }
    private fun mediaPipe(works: Boolean?) = ReflectionHelpers.setStaticField(FaceLandmarks::class.java, "works", works)
    private fun track(ref: Double, lo: Double, hi: Double, face: Boolean, at: Double = ref, forward: Boolean = false, restart: () -> Unit = {}) = runBlocking {
        WindowTracker.track(ctx, file, ref, lo, hi, Window(shape = 1, cx = x(at).toFloat(), cy = 0.5f, rx = 0.08f, ry = 0.08f), {}, { seen += it }, restart, forward, face)
    }
    private fun failure(run: () -> Unit) = runCatching(run).exceptionOrNull()?.message

    @Test fun aFileIsReadHoweverItsFormatIsWritten() {
        fun rotation(set: (MediaFormat) -> Unit): Int {
            // (the first track doesn't say what it is: passed over)
            phone.format = { track, f -> if (track == 0) MediaFormat() else f.also(set) }
            val v = WindowTracker.open(ctx, file)
            assertEquals(1, v.track)
            v.ex.release()
            return v.rotation
        }
        assertEquals(90, rotation { it.setFloat(MediaFormat.KEY_ROTATION, 90f) })
        assertEquals("anticlockwise", 270, rotation { it.setInteger(MediaFormat.KEY_ROTATION, -90) })
        assertEquals(0, rotation { it.setString(MediaFormat.KEY_ROTATION, "sideways") })
        for (set in listOf<(MediaFormat) -> Unit>({ it.setString(MediaFormat.KEY_FRAME_RATE, "fast") }, { it.setFloat(MediaFormat.KEY_FRAME_RATE, Float.NaN) }, { it.setInteger(MediaFormat.KEY_FRAME_RATE, 0) }))
            assertEquals(30.0, WindowTracker.frameRate(MediaFormat().also(set)), 0.0)
        val v = WindowTracker.open(ctx, file)
        assertEquals("unknown codec", failure { runBlocking { WindowTracker.decode(WindowTracker.Video(v.ex, v.track, MediaFormat(), 0), 0.0, 1.0) { _, _ -> } } })
        v.ex.release()
        assertAllClosed()
    }

    /** A decoder far behind its input, a film shorter than asked for, and a frame without a picture: each picture once, at its own time. */
    @Test fun aSlowDecoderLosesNoPictures() {
        phone.slow = true
        phone.missing = { it == 10 }
        Film.frames = 45
        val t = track(0.0, 0.0, 2.0, face = false)
        assertEquals((0 until 45).filter { it != 10 }, seen.map { Math.round(it.t * 30).toInt() })
        assertEquals(45, t.size)
        for (i in 0..44) assertEquals("frame $i", x(i / 30.0) - x(0.0), t.withSmooth(0f).at(i / 30.0)[0].toDouble(), 0.01)
        assertAllClosed()
    }

    /** The engine has no answer for one frame, half of one for the next and no points for a third, in an upright file. */
    @Test fun framesTheEngineCannotAnswerForAreUncertain() {
        mediaPipe(false)
        for (face in listOf(false, true)) {
            again()
            Film.width = 180; Film.height = 320
            phone.reply = { n, r -> when (n) { 5 -> null; 6 -> FloatArray(3); 7 -> r!!.copyOf(6); else -> r } }
            val t = track(0.0, 0.0, 1.0, face)
            val s = seen.toList()
            assertEquals(31, s.size)
            assertEquals("face $face", listOf(1f, 0f, 0f, 1f, 1f), s.subList(4, 9).map { it.q })
            assertEquals(listOf(true, false, false, false, true), s.subList(4, 9).map { it.pts != null })
            // (a face not found is left out and filled in; a lost object is told)
            assertEquals(if (face) 0 else 2, t.weak)
            for (at in listOf(0.0, 0.5, 1.0)) assertEquals(x(at) - x(0.0), t.withSmooth(0f).at(at)[0].toDouble(), 0.02)
            assertAllClosed()
        }
    }

    @Test fun anEngineThatCannotStartSaysSo() {
        mediaPipe(false)
        phone.refuses = true
        for (face in listOf(false, true)) assertEquals("the tracker could not be started", failure { track(1.0, 0.0, 2.0, face) })
        assertAllClosed()
    }

    /** Past the film's end: points have nothing to go by, a face just isn't found – the window stays where it is. */
    @Test fun aRangeWithoutPicturesIsAnErrorForPointsAndNoFaceForFaces() {
        assertEquals("no frames to track", failure { track(5.0, 5.0, 6.0, face = false, at = 0.0) })
        val t = track(5.0, 5.0, 6.0, face = true, at = 0.0, forward = true)
        assertEquals(Triple(1, 5.0, 1), Triple(t.size, t.t0, t.weak))
        assertEquals(0 to 0, FaceCompute.last!!.let { it.frames to it.found })
        assertAllClosed()
    }

    private class Range(val face: Boolean, val ref: Double, val lo: Double, val hi: Double, val first: Int, val last: Int, val twice: Int)

    /** Backward goes in stretches: wherever their borders fall between frames, no frame is lost or handed on twice. */
    @Test fun stretchesMeetWithoutLosingOrRepeatingAFrame() {
        // (first: a stretch that ends just before the range does; then: a reference nearer the next frame)
        for (r in listOf(Range(false, 2.51, 0.505, 2.6, 15, 78, 1), Range(true, 1.51, 0.505, 1.6, 15, 48, 1), Range(false, 1.52, 0.0, 1.6, 0, 48, 0), Range(true, 1.52, 0.0, 1.6, 0, 48, 0))) {
            again()
            Film.frames = 100
            val name = "face ${r.face} from ${r.ref}"
            val t = track(r.ref, r.lo, r.hi, r.face)
            val frames = seen.map { Math.round(it.t * 30).toInt() }
            assertEquals(name, (r.first..r.last).toList(), frames.distinct().sorted())
            // (the reference frame itself is read in both directions)
            assertEquals(name, r.last - r.first + 1 + r.twice, frames.size)
            assertEquals(name, r.first / 30.0, t.t0, 1e-5)
            assertAllClosed()
        }
    }

    /** A file whose first second gives no pictures: tracked back to where they begin. */
    @Test fun picturesThatBeginLateAreTrackedFromTheirBeginning() {
        for (face in listOf(false, true)) {
            again()
            Film.frames = 101
            phone.missing = { it < 30 }
            val ref = if (face) 2.0 else 3.0
            val t = track(ref, 0.5, ref + 0.2, face)
            assertEquals("face $face", 1.0, t.t0, 1e-5)
            assertEquals(ref + 0.2, t.end, 1e-3)
            assertEquals(x(1.0) - x(ref), t.withSmooth(0f).at(1.0)[0].toDouble(), 0.02)
            phone.missing = { it <= 30 }
            assertEquals("nothing before it", 31 / 30.0, track(1.0, 0.0, 1.5, face, at = 31 / 30.0).t0, 1e-5)
            assertAllClosed()
        }
    }

    /** Something taken for a face beside the window for a moment, both ways: withdrawn, and the face that comes is followed. */
    @Test fun aFalseStartLeavesNothingInTheTrack() {
        Film.scene = TrackCoverageShadows.Scene { f -> when (f) { in 29..31 -> arrayOf(box(0.4, 0.5)); in 20..40 -> emptyArray(); else -> arrayOf(box(0.35, 0.5)) } }
        val t = track(1.0, 0.0, 2.0, face = true)
        assertEquals("both directions' frames, and those with the face", 62 to 40, FaceCompute.last!!.let { it.frames to it.found })
        assertEquals(61, t.size)
        assertTrue("the false one is 0.05 aside", t.dx.all { kotlin.math.abs(it) < 0.005f })
        assertAllClosed()
    }

    /** The GPU can't be set up: from the start on the CPU. The CPU's own failures are told as they are, and not tried again. */
    @Test fun whereTheFaceModelCannotBeMadeOrRun() {
        assertTrue(FaceLandmarks.available(ctx))
        phone.landmarkers.set(0); phone.landmarkerFails = 1
        var restarts = 0
        val t = track(0.0, 0.0, 1.0, face = true, forward = true) { restarts++ }
        assertEquals(x(1.0) - x(0.0), t.withSmooth(0f).at(1.0)[0].toDouble(), 0.02)
        assertEquals(1, restarts)
        assertEquals(FaceCompute.Path.CPU to "GPU init: no delegate", FaceCompute.last!!.let { it.path to it.fellBack })
        FaceCompute.setMode(ctx, FaceCompute.Mode.CPU)
        phone.landmarkers.set(0)
        assertEquals("no delegate", failure { track(0.0, 0.0, 1.0, face = true, forward = true) })
        assertEquals("one try", 1, phone.landmarkers.get())
        phone.landmarkerFails = 0; Film.landmarkerCalls.set(0); Film.landmarkerFailsAt = 3
        assertEquals("the GPU gave up", failure { track(0.0, 0.0, 1.0, face = true, forward = true) })
        assertEquals("failed", FaceCompute.last!!.outcome)
        assertAllClosed()
    }

    /** MediaPipe doesn't get going here: the engine finds the face, and MediaPipe isn't tried for every clip. */
    @Test fun withoutAWorkingModelTheEngineTakesOverForGood() {
        mediaPipe(null)
        phone.landmarkerFails = 2
        repeat(2) {
            assertEquals(x(1.0) - x(0.5), track(0.5, 0.0, 1.0, face = true).withSmooth(0f).at(1.0)[0].toDouble(), 0.02)
            assertEquals(FaceCompute.Path.YUNET, FaceCompute.last!!.path)
        }
        assertEquals("tried once", 2, phone.landmarkers.get())
        assertAllClosed()
    }

    /** Motion blur's motion, upright, at the frame it belongs to: the engine's answer is the frame before's. */
    @Test fun theMotionOfThePartsIsKeptWithTheCamerasPath() {
        val grid = FloatArray(2 + 3 * 2 * 2) { if (it == 0) 3f else if (it == 1) 2f else if (it % 2 == 0) 4.8f else -5.4f }
        val out = File(ctx.cacheDir, "k90.kflw")
        for (end in listOf(grid, null)) {
            again()
            Film.frames = 10; Film.rotation = 90
            // (nothing to see in the first frames, so no movement before them to go on with)
            Film.scene = TrackCoverageShadows.Scene { f -> if (f < 3) emptyArray() else arrayOf(box(0.5, 0.5)) }
            phone.reply = { n, _ -> if (n == 0) null else if (n == 5) FloatArray(0) else grid }
            phone.flowEnd = end
            val (path, w) = runBlocking { WindowTracker.cameraPath(ctx, file, 0.0, 0.3, { MotionFlow.Writer(out, it) }) {} }
            assertEquals(Triple(10, 3, 0f), Triple(path.size, path.weak, path.dx.maxOf { kotlin.math.abs(it) }))
            assertTrue(w!!.close())
            MotionFlow.Field(out).use { f ->
                assertEquals(listOf(0, 1, 2, 3, 5, 6, 7, 8) + listOfNotNull(9.takeIf { end != null }), f.times.map { Math.round(it * 30).toInt() })
                assertEquals("turned upright", 2 to 3, f.gw to f.gh)
                assertEquals(0.02f, f.frame(0)[0], 2e-4f)
                assertEquals(0.01f, f.frame(0)[1], 2e-4f)
            }
            assertAllClosed()
        }
        val flow = { r: Int -> MotionFlow.Writer(out, r) }
        assertEquals("no frames to track", failure { runBlocking { WindowTracker.cameraPath(ctx, file, 5.0, 6.0, flow) {} } })
        phone.refuses = true
        assertEquals("the tracker could not be started", failure { runBlocking { WindowTracker.cameraPath(ctx, file, 0.0, 0.3, flow) {} } })
        assertAllClosed()
    }

    @Test fun fewSamplesAreStillATrack() {
        val one = Sample(2.0, 0.1f, 0.2f, 1.5f, 0.4f, floatArrayOf(0.3f, 0.4f), 0.3f)
        val t = WindowTracker.merge(listOf(one), sized = false)
        assertEquals(listOf(0.1f, 0.2f, 1f, 0.3f), t.at(9.0).toList())
        assertEquals(1.5f, WindowTracker.merge(listOf(one), sized = true).s.single(), 0f)
        assertEquals("the first of two at one time", 0.1f, WindowTracker.merge(listOf(one, Sample(2.0, 0.9f, 0f, 1f, 1f))).dx.single(), 0f)
        val later = Sample(2.04, 0f, 0f, 1f, 1f, floatArrayOf(0.5f, 0.5f))
        assertSame(later, TrackCloud(listOf(later, one)).at(2.03))
        assertSame(one, TrackCloud(listOf(one)).at(2.04))
        assertNull(TrackCloud(listOf(one)).at(2.06))
        assertNull("no points", TrackCloud(listOf(Sample(2.0, 0f, 0f, 1f, 1f))).at(2.0))
        val lost = Sample(1.0, 0f, 0f, 1f, 0f)
        assertEquals("too few to smooth", listOf(one, later), FaceSmooth.apply(listOf(later, lost, one)))
        assertEquals("never found", listOf(lost), FaceSmooth.apply(listOf(lost)))
    }

    /** A crop reaching outside the picture on every side: grey there, and each pixel upright inside. */
    @Test fun aCropOutsideThePictureIsGrey() {
        val b = ByteBuffer.wrap(ByteArray(8) { (10 * it).toByte() })
        val out = IntArray(64)
        for ((rot, rows) in mapOf(0 to listOf(listOf(0, 10, 20, 30), listOf(40, 50, 60, 70)), 90 to listOf(listOf(40, 0), listOf(50, 10), listOf(60, 20), listOf(70, 30)))) {
            val w = rows[0].size; val h = rows.size
            FacePicture(b, 0, 4, 1, 4, 2, rot, w, h).crop(w / 2.0, h / 2.0, 8.0, 8, out)
            for (j in 0..7) for (i in 0..7)
                assertEquals("$rot°: $i, $j", rows.getOrNull(j - (4 - h / 2))?.getOrNull(i - (4 - w / 2)) ?: 128, out[j * 8 + i] and 255)
        }
    }

    /** A wide search adds the faces the crop didn't show, each once; one that lies outside the picture looks at nothing. */
    @Test fun aWideSearchAddsOnlyNewFaces() {
        film { listOf(box(0.25, 0.5), box(0.75, 0.5)) }
        val img = Film.picture(0)
        val p = img.planes[0]
        val pic = FacePicture(p.buffer, p.buffer.position(), p.rowStride, p.pixelStride, 320, 180, 0, 320, 180)
        FaceLandmarks(ctx, 320, 180).use { lm ->
            fun look(vararg search: Double) = lm.look(pic, FaceFollow.Request(80.0, 90.0, 100.0, search.takeIf { it.isNotEmpty() })).map { it.cx }.sorted()
            assertEquals(80.0, look().single(), 1.0)
            val both = look(160.0, 90.0, 160.0)
            assertEquals(2, both.size)
            assertEquals(240.0, both[1], 1.5)
            for (outside in listOf(doubleArrayOf(500.0, 90.0, 50.0), doubleArrayOf(160.0, -200.0, 50.0))) {
                val before = Film.landmarkerCalls.get()
                assertEquals(1, look(*outside).size)
                assertEquals("the crop alone", before + 1, Film.landmarkerCalls.get())
            }
        }
        img.close()
        assertNotNull(p)
    }

    private val both = listOf(false, true)
    private fun grades() = GradeState()
    private fun clip(from: Double = 0.0, id: Long = 1) =
        ColorClip(id, "clip", 0f, 0.3f, file, from, 0)
    private fun analyze(gs: GradeState, blur: Boolean, c: ColorClip = clip()) =
        StabService.start(ctx, gs, c, 0.5f, blurOnly = blur)
    private fun finish() {
        TrackCoverageStage.until("analysis or gate") { StabService.target == null }
        TrackCoverageStage.pass(1000)
        assertNull(StabService.progress)
        assertAllClosed()
    }
    private fun cancelled(blur: Boolean) = Str.t(
        if (blur) R.string.colortools_motion_blur_cancelled else R.string.colortools_stab_cancelled)
    private fun untouched(gs: GradeState) {
        assertNull(gs.of(1).stab)
        assertNull(gs.of(1).mblur)
    }

    private fun stabDown() {
        Film.open.countDown()
        StabService.leave()
        TrackCoverageStage.until("analysis stops") { StabService.target == null }
        StabService.message = null
    }

    @Test fun stabCancelledBeforeDispatch() = both.forEach { blur ->
        again(); val gs = grades()
        analyze(gs, blur); StabService.cancel(); finish()
        assertEquals(cancelled(blur), StabService.message)
        untouched(gs)
    }

    @Test fun stabLeftProject() = both.forEach { blur ->
        for (cancelFirst in both) {
            again(); val gs = grades()
            analyze(gs, blur)
            if (cancelFirst) StabService.cancel()
            StabService.leave(); finish()
            assertEquals(Str.t(R.string.analysis_left_project), StabService.message)
            untouched(gs)
        }
    }

    @Test fun stabSucceedsAndReplacementWins() = both.forEach { blur ->
        again(); Film.frames = 10; val gs = grades()
        analyze(gs, blur)
        analyze(gs, blur, clip(id = 2))
        assertEquals(2L, StabService.target)
        finish()
        untouched(gs)
        if (blur) assertNotNull(gs.of(2).mblur) else assertNotNull(gs.of(2).stab)
        if (!blur) assertNotNull(StabService.message) else assertNull(StabService.message)
    }

    @Test fun stabBrokenFilm() = both.forEach { blur ->
        again(); val gs = grades()
        analyze(gs, blur, clip(from = 5.0)); finish()
        assertEquals(Str.t(if (blur) R.string.colortools_motion_blur_failed else R.string.colortools_stab_failed,
            "no frames to track"), StabService.message)
        untouched(gs)
    }

    @Test fun stabNoLateErrorOrProgress() = both.forEach { blur ->
        again(); Film.frames = 10; val gs = grades()
        val entered = java.util.concurrent.CountDownLatch(1); val release = java.util.concurrent.CountDownLatch(1)
        Film.scene = TrackCoverageShadows.Scene {
            entered.countDown(); release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            throw IllegalStateException("late")
        }
        try {
            analyze(gs, blur)
            TrackCoverageStage.until("analysis or gate") { entered.count == 0L }
            StabService.cancel()
            assertEquals(1L, StabService.target)
        } finally { release.countDown() }
        finish()
        assertEquals(cancelled(blur), StabService.message)
        untouched(gs)
    }

    @Test fun stabKeepsShutter() {
        Film.frames = 10; val gs = grades()
        analyze(gs, true); finish()
        val g = gs.of(1)
        gs.set(1, g.copy(mblur = se.gendut.klipp.engine.MotionBlur(g.mblur!!.path, 90f)))
        analyze(gs, true); finish()
        assertEquals(90f, gs.of(1).mblur!!.shutter, 0f)
    }

    @Test fun stabRejectsResultsWhenTheProjectChangedDuringAnalysis() = both.forEach { blur ->
        again()
        val gs = grades()
        Film.gateAt = 5
        analyze(gs, blur)
        TrackCoverageStage.until("progress before the change") { Film.reached.count == 0L && (StabService.progress ?: 0f) > 0f }
        gs.load(null)
        Film.open.countDown()
        finish()
        assertEquals(Str.t(R.string.analysis_not_kept), StabService.message)
        untouched(gs)
    }
}
