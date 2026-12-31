package se.gendut.klipp

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.media3.transformer.Composition
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.Proxies
import se.gendut.klipp.engine.SdrHlg
import se.gendut.klipp.engine.StopGate
import se.gendut.klipp.engine.VideoStill
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/** Freeze frames: the pictures made in the background, tried again when they may be, and which frame a picture is of. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K75LayersFrameGrabber::class])
class K90EditFrameHoldsTest {
    private val app: Context get() = RuntimeEnvironment.getApplication()
    private val gate get() = ReflectionHelpers.getStaticField<StopGate>(VideoStill::class.java, "gate")
    private lateinit var film: File
    private val uri: Uri get() = Uri.fromFile(film)

    @Before fun setUp() {
        FrameHolds.init(app)
        film = File(app.cacheDir, "k90-${System.nanoTime()}.mp4").apply { writeText(K75LayersFrameGrabber.FILM + 2) }
        Perf.hdrForTest(uri, false)
        times(960_000, 1_000_000, 1_040_000)
    }

    private fun drainWorkers() {
        for (name in listOf("quickWorker", "worker")) {
            ReflectionHelpers.getStaticField<java.util.concurrent.ExecutorService>(FrameHolds::class.java, name)
                .submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS)
        }
    }

    @After fun tearDown() {
        drainWorkers()
        gate.stopped(9001)
        FrameHolds.taker = null
        FrameHolds.proxyOf = { u -> Proxies.videoUri(u).takeIf { it != u } }
        FrameHolds.chainRead = { c, u, sec, side, w, tone, hlg, from -> VideoStill.grabFrame(c, u, sec, side, w, tone, hlg = hlg, startUs = from) }
        FrameHolds.samplesOf = { c, u -> HoldTarget.media3(c, u) }
        FrameHolds.grabberForTest = false; FrameHolds.failFirstReadForTest = false; FrameHolds.shortWaitForTest = null
        Perf.hdrForTest(uri, null)
        File(app.filesDir, "holds").listFiles()?.forEach { it.delete() }
    }

    private fun times(vararg us: Long) { FrameHolds.samplesOf = { _, _ -> HoldTarget.Samples { _, _ -> HoldTarget.Read(us, 0L, true) } } }
    private fun frame(ptsUs: Long) = VideoStill.Frame(2, 1, ByteBuffer.allocateDirect(8), ByteBuffer.allocateDirect(8), ptsUs)
    private fun plain() = FrameHolds.Picture(HoldImage.Info(8, 4)) { _, dst -> dst.fill(30_000) }
    private fun take(mode: Int = Composition.HDR_MODE_KEEP_HDR, side: Int = 32, waitMs: Long = 1000) = FrameHolds.take(app, uri, 1.0, HoldPick.From, side, waitMs, mode)
    private fun row(p: FrameHolds.Picture) = IntArray(p.info.width * 4).also { p.rows(0, it) }.take(4)
    private fun samples(argb: Int) = listOf(16, 8, 0).map { HoldImage.sample((argb shr it and 255) / 255f) } + 65_535

    @Test fun theProxysPictureShowsUntilTheOriginalsTakesItsPlace() {
        val proxy = Uri.parse("file:///proxy-${film.name}")
        FrameHolds.proxyOf = { proxy }
        val asked = CopyOnWriteArrayList<Pair<Uri, Int>>()
        var works = false
        FrameHolds.taker = { _, u, _, side, _, _ -> asked += u to side; if (u == uri && !works) error("no decoder"); plain() }
        val hold = listOf(FrameHolds.Hold(uri, 1.0))
        val before = FrameHolds.revision
        FrameHolds.ensure(app, hold)
        K75MediaPlatform.until("the quick one, and the original tried") { FrameHolds.revision > before && asked.size == 2 }
        assertEquals(setOf(proxy to 1920, uri to 4096), asked.toSet())
        val quick = FrameHolds.quickFor(uri, 1.0)!!
        assertEquals(quick, FrameHolds.file(uri, 1.0))
        assertTrue(quick.inputStream().use { HoldImage.info(it) }!!.has(HoldImage.FROM_PROXY))
        assertNull("never the export's", FrameHolds.fullFile(uri, 1.0))
        assertEquals(4, FrameHolds.shortSide(quick))
        assertNull(FrameHolds.shortSide(film))

        FrameHolds.ensure(app, hold)
        drainWorkers()
        works = true
        K75MediaPlatform.offMain { runBlocking { FrameHolds.await(app, hold) } }
        assertEquals("the preview had not asked again, only the export", 3, asked.size)
        assertEquals("a failure rebuilds nothing", before + 1, FrameHolds.revision)
        FrameHolds.ensure(app, hold)
        assertFalse(quick.exists())
        assertEquals(FrameHolds.fullFor(uri, 1.0), FrameHolds.file(uri, 1.0))
        assertTrue(FrameHolds.describe(), FrameHolds.describe().startsWith("freeze frames: 1 full, 0 quick"))
    }

    @Test fun picturesHeldBackByAReadStillRunningAreTakenWhenItHasStopped() {
        fun set(name: String) = ReflectionHelpers.getStaticField<Set<String>>(FrameHolds::class.java, name)
        FrameHolds.proxyOf = { null }
        val asked = CopyOnWriteArrayList<Int>()
        FrameHolds.taker = { _, _, _, side, _, _ -> asked += side; if (gate.closed()) throw StopGate.Unstopped("read 9001"); plain() }
        gate.failed(9001, "test")
        val hold = listOf(FrameHolds.Hold(uri, 1.0))
        FrameHolds.ensure(app, hold)
        K75MediaPlatform.until("both held back") {
            set("heldFull").size == 1 && set("heldQuick").size == 1 && set("pending").let { p -> synchronized(p) { p.isEmpty() } }
        }
        FrameHolds.ensure(app, hold)
        val e = assertThrows(IllegalStateException::class.java) { K75MediaPlatform.offMain { runBlocking { FrameHolds.await(app, hold) } } }
        assertEquals(Str.t(R.string.holds_read_unstopped, film.name, 1.0), e.message)
        assertEquals("not asked for while held back, but by the export", 3, asked.size)
        val before = FrameHolds.revision
        gate.stopped(9001)
        K75MediaPlatform.until("playback asks again") { FrameHolds.revision > before }
        FrameHolds.ensure(app, hold)
        K75MediaPlatform.until("the picture") { FrameHolds.fullFile(uri, 1.0) != null && asked.size == 5 }
        assertTrue(set("heldFull").isEmpty() && set("heldQuick").isEmpty())
    }

    @Test fun aFrameFromAnotherTimeIsNoFrameAndTheGrabberTakesTheRightOne() {
        var reads = 0
        FrameHolds.chainRead = { _, _, _, _, _, _, _, _ -> if (++reads == 1) null else frame(960_000) }
        val p = take()
        assertEquals(2, reads)
        assertEquals(32 to 18, p.info.width to p.info.height)
        assertEquals("only the grabber's", HoldImage.FROM_GRABBER, p.info.flags)
        assertEquals("frame 25 of film 2", samples(K75LayersFrameGrabber.colorOf(2, 25)), row(p))
        FrameHolds.takenForTest().last().let { assertEquals(1_000_000L, it.targetUs); assertEquals(2, it.tries); assertFalse(it.chain) }
        film.writeText("damaged")
        assertThrows(Exception::class.java) { take() }
    }

    @Test fun anHdrFilmsPictureSaysHowItsColoursWereMade() {
        Perf.hdrForTest(uri, true)
        val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val codec = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC
        val asked = mutableListOf<Pair<Int, Boolean>>()
        FrameHolds.chainRead = { _, _, _, _, _, tone, hlg, _ -> asked += tone to hlg; frame(1_000_000) }
        assertEquals(HoldImage.Info(2, 1, HoldImage.FROM_CHAIN or HoldImage.TONE_MAPPED, codec), take(codec).info)
        assertEquals("its HLG signal as it is", HoldImage.Info(2, 1, HoldImage.FROM_CHAIN, 0), take(FrameHolds.HLG).info)
        assertEquals(listOf(codec to false, gl to true), asked)
        // the grabber gives SDR: as it is for the preview, as HLG code values for the HLG export
        FrameHolds.grabberForTest = true
        val color = K75LayersFrameGrabber.colorOf(2, 25)
        val sdr = take(codec)
        assertTrue(sdr.info.has(HoldImage.TONE_MAPPED))
        assertEquals(samples(color), row(sdr))
        val hlg = SdrHlg.bitmap(Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }).getPixel(0, 0)
        assertEquals(samples(hlg), row(take(FrameHolds.HLG)))
        assertEquals("the chain wasn't asked", 2, asked.size)
    }

    @Test fun aMissedOrTimedOutReadIsTriedOnce() {
        val waits = mutableListOf<Long>()
        FrameHolds.chainRead = { _, _, _, _, w, _, _, _ -> waits += w; if (w < 1000) null else frame(1_000_000) }
        FrameHolds.shortWaitForTest = 50L to 1
        assertEquals(HoldImage.FROM_CHAIN, take().info.flags)
        assertEquals(listOf(50L, 1000L), waits)
        FrameHolds.shortWaitForTest = null; FrameHolds.failFirstReadForTest = true
        assertEquals(HoldImage.FROM_CHAIN, take().info.flags)
        assertEquals("the first one was never run", listOf(50L, 1000L, 1000L), waits)
        assertEquals(2, FrameHolds.takenForTest().last().tries)
    }

    @Test fun theReadStartsAfterTheFrameBeforeTheChosenOne() {
        fun target(sec: Double) = FrameHolds.targetOf(app, uri, sec, HoldPick.From).run { Triple(us, readFromUs, reads) }
        assertEquals(Triple(1_000_000L, 999_000L, 1), target(1.0))
        times(0, 999_200, 1_000_000)
        assertEquals("a frame less than a millisecond before is not read", Triple(1_000_000L, 999_201L, 1), target(1.0003))
        assertEquals("the file's first frame", Triple(0L, 0L, 1), target(0.0))
        assertEquals("past the end: the last frame", Triple(1_000_000L, 999_201L, 2), target(1.9))
        times()
        assertNotNull(assertThrows(IllegalStateException::class.java) { target(1.0) }.message)
    }
}
