package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.media3.transformer.Composition
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import se.gendut.klipp.engine.CaptionSnap
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.MainFrames
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.StopGate
import se.gendut.klipp.engine.TextSnap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** What the video chain answers in these tests; its frames are bluish, which no frame of [K75LayersFrameGrabber] is. */
object K90MonitorChain {
    class Read(val uri: Uri, val sec: Double, val hdrMode: Int?)

    val reads = CopyOnWriteArrayList<Read>()
    @Volatile var usable = true
    /** Whether the read at this source time gives a frame; it may also throw. */
    @Volatile var gives: (Double) -> Boolean = { true }
    /** The size of an HDR read's byte planes (16: a whole 2×2 frame). */
    @Volatile var planeBytes = 16

    fun reset() { reads.clear(); usable = true; gives = { true }; planeBytes = 16 }
    fun colorOf(frame: Int) = Color.rgb(0, frame, 200)
}

@Implements(value = VideoStill::class, isInAndroidSdk = false)
class K90MonitorChainShadow {
    @Implementation fun usable(context: Context, uri: Uri): Boolean = K90MonitorChain.usable

    @Implementation fun grab(context: Context, uri: Uri, sec: Double, box: Int, waitMs: Long): Bitmap? {
        K90MonitorChain.reads += K90MonitorChain.Read(uri, sec, null)
        if (!K90MonitorChain.gives(sec)) return null
        return Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(K90MonitorChain.colorOf(Math.round(sec * 25).toInt())) }
    }

    @Implementation fun grabFrame(context: Context, uri: Uri, sec: Double, box: Int, waitMs: Long, hdrMode: Int, hlg: Boolean, startUs: Long?, videoExpansion: Boolean): VideoStill.Frame? {
        K90MonitorChain.reads += K90MonitorChain.Read(uri, sec, hdrMode)
        if (!K90MonitorChain.gives(sec)) return null
        val n = K90MonitorChain.planeBytes
        return VideoStill.Frame(2, 2, ByteBuffer.allocateDirect(n), ByteBuffer.allocateDirect(n))
    }
}

/** A film with keyframes at 0, 2 and 4 s behind its sound track; the files in [soundOnly] have no picture. */
@Implements(MediaExtractor::class)
class K90MonitorKeyframes {
    private var uri: Uri? = null
    private var at = -1L

    @Implementation fun setDataSource(context: Context, uri: Uri, headers: Map<String, String>?) { this.uri = uri }
    @Implementation fun getTrackCount(): Int = if (uri in soundOnly) 1 else 2
    @Implementation fun getTrackFormat(index: Int): MediaFormat =
        if (index == 0) MediaFormat.createAudioFormat("audio/mp4a-latm", 48_000, 2) else MediaFormat.createVideoFormat("video/avc", 1280, 720)
    @Implementation fun selectTrack(index: Int) { check(index == 1) { "the sound was selected" } }
    @Implementation fun seekTo(timeUs: Long, mode: Int) {
        at = (if (mode == MediaExtractor.SEEK_TO_PREVIOUS_SYNC) KEYS.lastOrNull { it <= timeUs } else KEYS.firstOrNull { it >= timeUs }) ?: -1L
    }
    @Implementation fun getSampleTime(): Long = at
    @Implementation fun release() { uri?.let { released += it } }

    companion object {
        private val KEYS = listOf(0L, 2_000_000L, 4_000_000L)
        val soundOnly = CopyOnWriteArrayList<Uri>()
        val released = CopyOnWriteArrayList<Uri>()
    }
}

private fun monitorFilm(n: Int = 1): Uri =
    Uri.fromFile(File(RuntimeEnvironment.getApplication().filesDir, "k90-${UUID.randomUUID()}.mp4").apply { writeText(K75LayersFrameGrabber.FILM + n) })

private fun ImageBitmap.color(): Int = asAndroidBitmap().getPixel(0, 0)

/** Where a still comes from – the video chain or Android's grabber – and what is kept of it. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90MonitorChainShadow::class, K90MonitorKeyframes::class, K75LayersFrameGrabber::class])
class K90MonitorStillsTest {
    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val mode = MainFrames.hdrMode

    @Before fun fresh() { K90MonitorChain.reset(); K90MonitorKeyframes.soundOnly.clear(); K90MonitorKeyframes.released.clear() }
    @After fun back() { K90MonitorChain.reset(); MainFrames.hdrMode = mode }

    // ---------------------------------------------------------------- the video chain

    @Test fun theChainsStillIsReadOnceAndIsWhatIsGraded() = runBlocking<Unit> {
        val film = monitorFilm()
        assertNull(Frames.cachedDeep(film, 1.0))
        val (at, img) = Frames.loadDeep(ctx, film, 1.0)!!
        assertEquals(1.0, at, 0.0)
        assertEquals(K90MonitorChain.colorOf(25), img.color())
        assertSame(img, Frames.loadDeep(ctx, film, 1.0)!!.second)
        assertSame(img, Frames.cachedDeep(film, 1.0))
        assertSame(img, Frames.gradeFrame(ctx, film, 1.0))
        assertEquals(1, K90MonitorChain.reads.size)
        assertNull("not handed out as the grabber's", Frames.cached(film, 1.0))
    }

    @Test fun twoThatAskForTheSameStillShareOneRead() = runBlocking<Unit> {
        for (hdr in listOf(false, true)) {
            val film = monitorFilm()
            Perf.hdrForTest(film, hdr)
            K90MonitorChain.reads.clear()
            val began = CountDownLatch(1)
            val go = CountDownLatch(1)
            K90MonitorChain.gives = { began.countDown(); check(go.await(20, TimeUnit.SECONDS)); true }
            val first = async(Dispatchers.IO) { Frames.loadDeep(ctx, film, 1.0, film = hdr) }
            assertTrue(began.await(20, TimeUnit.SECONDS))
            // (it has looked in the cache and waits for the worker when the first is let go)
            val second = async(start = CoroutineStart.UNDISPATCHED) { Frames.loadDeep(ctx, film, 1.0, film = hdr) }
            go.countDown()
            assertSame("hdr $hdr", first.await()!!.second, second.await()!!.second)
            assertEquals("hdr $hdr", 1, K90MonitorChain.reads.size)
        }
    }

    @Test fun aHeldBackChainIsNotReplacedByTheGrabberButAMissingOneIs() = runBlocking<Unit> {
        val film = monitorFilm()
        K90MonitorChain.gives = { throw StopGate.Unstopped("an earlier job still runs") }
        assertNull(Frames.loadDeep(ctx, film, 1.0))
        assertNull(Frames.gradeFrame(ctx, film, 1.0))
        assertNull("nothing else was read in its place", Frames.cached(film, 1.0))
        K90MonitorChain.gives = { false }
        assertEquals(K75LayersFrameGrabber.colorOf(1, 25), Frames.gradeFrame(ctx, film, 1.0)!!.color())
        // a phone or a file the chain can't carry: not even tried
        K90MonitorChain.usable = false
        K90MonitorChain.reads.clear()
        assertNull(Frames.loadDeep(ctx, film, 1.2))
        assertEquals(K75LayersFrameGrabber.colorOf(1, 30), Frames.gradeFrame(ctx, film, 1.2)!!.color())
        assertTrue(K90MonitorChain.reads.isEmpty())
        // and once it can be read, the failures aren't remembered
        K90MonitorChain.reset()
        assertEquals(K90MonitorChain.colorOf(25), Frames.gradeFrame(ctx, film, 1.0)!!.color())
    }

    @Test fun anHdrFileUnderAFilmIsReadToneMappedAsThePlayer() = runBlocking<Unit> {
        for (player in listOf(Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)) {
            val film = monitorFilm()
            Perf.hdrForTest(film, true)
            MainFrames.hdrMode = player
            K90MonitorChain.reads.clear()
            val img = Frames.loadDeep(ctx, film, 1.0, film = true)!!.second
            assertEquals(player, K90MonitorChain.reads.single().hdrMode)
            assertEquals(2 to 2, img.width to img.height)
            assertSame(img, Frames.loadDeep(ctx, film, 1.0, film = true)!!.second)
            assertSame(img, Frames.cachedDeep(film, 1.0, film = true))
            assertEquals(1, K90MonitorChain.reads.size)
            assertNull("only for a clip under a film", Frames.cachedDeep(film, 1.0))
        }
    }

    @Test fun anHdrStillThatFailsLeavesNothingBehind() = runBlocking<Unit> {
        val film = monitorFilm()
        Perf.hdrForTest(film, true)
        MainFrames.hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        suspend fun none(what: String) {
            assertNull(what, Frames.loadDeep(ctx, film, 1.0, film = true))
            assertNull(what, Frames.cachedDeep(film, 1.0, film = true))
        }
        K90MonitorChain.gives = { throw StopGate.Unstopped("held") }
        none("held back")
        K90MonitorChain.gives = { false }
        none("no frame")
        K90MonitorChain.reset()
        K90MonitorChain.planeBytes = 4
        none("half a frame")
        K90MonitorChain.reset()
        assertNotNull(Frames.loadDeep(ctx, film, 1.0, film = true))
    }

    /** Past the last sample a read would hold the worker until it times out: no sample found, no read. */
    @Test fun aClipsLastFrameIsLookedUpBeforeTheChainIsStarted() = runBlocking<Unit> {
        for (hdr in listOf(false, true)) {
            val film = monitorFilm()
            Perf.hdrForTest(film, hdr)
            assertNull(Frames.loadDeep(ctx, film, 1.96, outBounds = 1.0..2.0, film = hdr))
        }
        assertTrue(K90MonitorChain.reads.isEmpty())
    }

    // ---------------------------------------------------------------- keyframes and the grabber

    @Test fun aFastScrubTakesTheNearestKeyframeOfTheClipsOwnPart() = runBlocking<Unit> {
        val film = monitorFilm(2)
        suspend fun fast(sec: Double, lo: Double = 0.0, hi: Double = 10.0) = Frames.loadTimed(ctx, film, sec, exact = false, lo = lo, hi = hi)!!
        val (at, img) = fast(2.32)
        assertEquals(2.0, at, 0.0)
        assertEquals(K75LayersFrameGrabber.colorOf(2, 50), img.color())
        assertSame("the same keyframe is read once", img, fast(2.48).second)
        assertNull("a keyframe doesn't stand in for the exact frame", Frames.cached(film, 2.32))
        assertEquals(4.0, fast(3.2).first, 0.0)
        // trimmed away, or more than a second off: the frame itself
        val (own, exact) = fast(3.2, hi = 4.0)
        assertEquals(3.2, own, 0.0)
        assertEquals(K75LayersFrameGrabber.colorOf(2, 80), exact.color())
        assertEquals(5.2, fast(5.2).first, 0.0)
        assertSame(exact, Frames.cached(film, 3.2))
    }

    @Test fun aFileWithoutAPictureTrackIsLetGoEachTime() = runBlocking<Unit> {
        val film = monitorFilm()
        K90MonitorKeyframes.soundOnly += film
        assertEquals(2.32, Frames.loadTimed(ctx, film, 2.32, exact = false)!!.first, 0.0)
        assertEquals(2.72, Frames.loadTimed(ctx, film, 2.72, exact = false)!!.first, 0.0)
        assertEquals(listOf(film, film), K90MonitorKeyframes.released.toList())
    }

    @Test fun onlyTheThreeFilesUsedLastStayOpen() = runBlocking<Unit> {
        val films = List(4) { monitorFilm(it + 1) }
        for (f in films) Frames.load(ctx, f, 2.32, exact = false)
        assertTrue(films[0] in K90MonitorKeyframes.released)
        assertTrue(films.drop(1).none { it in K90MonitorKeyframes.released })
        // opened again when it is needed, and the one unused the longest goes
        assertEquals(K75LayersFrameGrabber.colorOf(1, 0), Frames.load(ctx, films[0], 0.2, exact = false)!!.color())
        assertTrue(films[1] in K90MonitorKeyframes.released)
        assertFalse(films[3] in K90MonitorKeyframes.released)
    }

    @Test fun aStillKeptBeforeItsColoursCouldBeComparedIsComparedLater() = runBlocking<Unit> {
        val film = monitorFilm()
        val kept = Frames.load(ctx, film, 1.0)!!
        assertSame("the same colours", kept, Frames.loadAlike(ctx, film, 1.0, kept)!!.second)
        val blue = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.BLUE) }.asImageBitmap()
        assertNull(Frames.loadAlike(ctx, film, 1.0, blue))
        assertFalse(Frames.trusts(film))
        assertNull(Frames.cached(film, 1.0))
        assertNull("the file is judged, not the frame", Frames.loadAlike(ctx, film, 3.0, null))
        // asked for as the last resort it is still there
        assertSame(kept, Frames.loadTimed(ctx, film, 1.0, like = blue)!!.second)
    }

    @Test fun aStillOfTheScrubsOwnSizeIsNotCopied() {
        val b = Bitmap.createBitmap(360, SCRUB_GRADE_PX, Bitmap.Config.ARGB_8888)
        assertSame(b, scrubSized(b))
    }
}

/** Gives one 16 MB picture for every frame: the cache counts it each time, the test's memory holds it once. */
@Implements(MediaMetadataRetriever::class)
class K90MonitorBigGrabber {
    @Implementation fun setDataSource(context: Context, uri: Uri) = Unit
    @Implementation fun getScaledFrameAtTime(timeUs: Long, option: Int, width: Int, height: Int): Bitmap = picture
    @Implementation fun extractMetadata(key: Int): String? = null
    @Implementation fun release() = Unit

    companion object { val picture: Bitmap by lazy { Bitmap.createBitmap(2048, 2048, Bitmap.Config.ARGB_8888) } }
}

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90MonitorBigGrabber::class])
class K90MonitorBudgetTest {
    @Test fun theStillsAreKeptBySizeAndTheOneUnusedLongestGoes() = runBlocking<Unit> {
        val film = monitorFilm()
        val ctx = RuntimeEnvironment.getApplication()
        // 128 MB: eight of them
        for (s in 0..7) assertNotNull(Frames.load(ctx, film, s.toDouble()))
        assertNotNull("looked at again", Frames.cached(film, 0.0))
        Frames.load(ctx, film, 8.0)
        assertNull(Frames.cached(film, 1.0))
        for (s in listOf(0, 2, 7, 8)) assertNotNull("$s s", Frames.cached(film, s.toDouble()))
    }
}

/** The edges of the rules for what a paused monitor shows. */
class K90MonitorEdgeRulesTest {
    private fun clip(id: Long, start: Double, end: Double) = ClipSnap(id, 1, "c$id", start, end - start, 0.0, 1.0, null)
    private fun title(id: Long, start: Double, end: Double) = clip(id, start, end).copy(text = TextSnap("Title", 24.0, null, null))
    private fun track(id: Long, vararg clips: ClipSnap) = TrackSnap(id, "V$id", false, false, clips.toList())
    private fun film(vararg video: TrackSnap) = SequenceSnap(1280, 720, 8.0, video.toList(), emptyList())

    @Test fun withoutARealFrameRateThereIsNoEdge() {
        val q = film(track(1, clip(1, 0.0, 2.0)))
        for (fps in listOf(Double.NaN, Double.POSITIVE_INFINITY, 0.0, 0.5)) assertNull("$fps", pausedPreviewEdge(q, 50, fps))
        assertNull(pausedPreviewEdge(q, -1, 25.0))
        assertEquals(PausedEdge(49, setOf(1L)), pausedPreviewEdge(q, 50, 25.0))
    }

    @Test fun onlyAPictureThatWasSeenEndsIntoNothing() {
        assertNull("a title's end", pausedPreviewEdge(film(track(1, title(1, 0.0, 2.0))), 50, 25.0))
        assertNull("shorter than a frame", pausedPreviewEdge(film(track(1, clip(1, 1.995, 2.005))), 50, 25.0))
        // it was covered on its last frame, and what covered it goes on being nobody's business
        assertNull(pausedPreviewEdge(film(track(1, clip(1, 0.0, 2.0)), track(2)), 50, 25.0) { if (it == 50L) 0 else 1 })
    }

    @Test fun aTransitionOrACaptionAtTheOutPointDecides() {
        val a = track(1, clip(1, 0.0, 2.0))
        // the fade's last frame is the clip's last: drawn by the transition's own renderer
        assertNull(pausedPreviewEdge(film(a.copy(transitions = listOf(TransitionSnap(5, "cross_dissolve", 1.0, 1.0, 1, null)))), 50, 25.0))
        val before = film(a).copy(captions = listOf(CaptionSnap(6, 1.0, 1.0, "Over")))
        assertEquals("a caption that ends here is over", PausedEdge(49, setOf(1L)), pausedPreviewEdge(before, 50, 25.0))
    }

    @Test fun aTitleOrAnEmptyClipIsNoPictureUnderThePlayer() {
        assertFalse(hasPreviewVideo(film(track(1, title(1, 0.0, 4.0))), 1.0))
        assertFalse(hasPreviewVideo(film(track(1, clip(1, 1.0, 1.0))), 1.0))
        assertTrue(hasPreviewVideo(film(track(1, title(1, 0.0, 4.0)), track(2, clip(2, 0.0, 4.0))), 1.0))
    }
}
