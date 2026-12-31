package se.gendut.klipp

import android.content.Context
import android.graphics.*
import android.media.*
import android.net.Uri
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.media3.inspector.MediaExtractorCompat
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.*
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.TrackCoverageShadows.Film
import se.gendut.klipp.TrackCoverageStage.Companion.until
import se.gendut.klipp.engine.ScrubFrames
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicInteger

/** The tracking tests' synthetic file, which also says how long it is – and counts how often it is opened. */
@Implements(value = MediaExtractorCompat::class, isInAndroidSdk = false)
class K90PreviewExtractor : TrackCoverageShadows.Extractor() {
    @Implementation override fun setDataSource(uri: Uri, offset: Long) { opens.incrementAndGet(); super.setDataSource(uri, offset) }
    @Implementation override fun getTrackFormat(track: Int): MediaFormat = super.getTrackFormat(track).also { if (track == 1) says(it) }

    companion object {
        val opens = AtomicInteger()
        @Volatile var says: (MediaFormat) -> Unit = {}
    }
}

/** Its decoder with colour planes: frame n is an even grey, 40 + 6 n in the file's limited range. */
@Implements(MediaCodec::class)
class K90PreviewCodec : TrackCoverageShadows.Codec() {
    private var us = 0L
    @Implementation override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
        super.dequeueOutputBuffer(info, timeoutUs).also { us = info.presentationTimeUs }
    @Implementation override fun getOutputImage(index: Int): Image {
        super.getOutputImage(index).close()
        val luma = 40 + 6 * Math.round(us * Film.fps / 1e6).toInt()
        return k90Image(Film.width, Film.height) { Triple(luma, 128, 128) }
    }
}

/** A 4:2:0 picture with (Y, U, V) for each column. */
private fun k90Image(w: Int, h: Int, format: Int = ImageFormat.YUV_420_888, yuv: (Int) -> Triple<Int, Int, Int>): Image {
    val img = K75MediaImage(format, w, h, 1)
    // (Android's own class answers for the crop only while the picture is open)
    ReflectionHelpers.setField(img, "mIsImageValid", true)
    val (py, pu, pv) = img.planes.map { it.buffer }
    for (y in 0 until h) for (x in 0 until w) {
        val (a, b, c) = yuv(x)
        py.put(y * w + x, a.toByte())
        if (x % 2 == 0 && y % 2 == 0) { pu.put(y / 2 * w + x, b.toByte()); pv.put(y / 2 * w + x, c.toByte()) }
    }
    return img
}

/** The scrub frames from the file to the finger: which are made, in what colour, what a stop leaves and what is never tried again. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], shadows = [K90PreviewExtractor::class, K90PreviewCodec::class])
class K90PreviewScrubFramesTest {
    private val ctx: Context = ApplicationProvider.getApplicationContext()
    private val rootBefore: File? = ReflectionHelpers.getStaticField(ScrubFrames::class.java, "root")
    private val root = File(ctx.cacheDir, "k90-scrub").apply { mkdirs() }
    private val times = listOf(0L, 200L, 360L, 520L, 680L, 840L, 1000L)
    private val opens get() = K90PreviewExtractor.opens.get()

    @Before fun setUp() {
        ScrubFrames.useRoot(root)
        K90PreviewExtractor.opens.set(0)
        film()
    }

    @After fun tearDown() {
        ScrubFrames.paused = false
        Film.open.countDown()
        idle()
        K90PreviewExtractor.says = {}
        ReflectionHelpers.setStaticField(ScrubFrames::class.java, "root", rootBefore)
    }

    /** One second at 25 fps. */
    private fun film(says: (MediaFormat) -> Unit = { it.setLong(MediaFormat.KEY_DURATION, 1_000_000L) }) {
        Film.reset()
        Film.fps = 25; Film.frames = 26; Film.width = 64; Film.height = 36
        K90PreviewExtractor.says = says
    }

    private fun idle() = until("the builds end") {
        ReflectionHelpers.getStaticField<Map<String, Job>>(ScrubFrames::class.java, "building").values.all { it.isCompleted }
    }
    private fun build(media: Uri) { ScrubFrames.ensure(ctx, media); idle() }
    private fun done(media: Uri) = ScrubFrames.isDone(ScrubFrames.keyOf(media))
    private fun folder(media: Uri) = File(root, ScrubFrames.dirName(ScrubFrames.keyOf(media)))
    private fun kept(media: Uri) = ScrubFrames.indexOf(ScrubFrames.keyOf(media)).keys.toList()
    private fun near(what: String, color: Int, b: Bitmap, x: Int, y: Int, tol: Int = 4) =
        assertTrue("$what: ${K75LayersStage.hex(b.getPixel(x, y))}", K75LayersStage.near(b.getPixel(x, y), color, tol))

    /** Play begins in the middle of a build: the decoder is given back, and the build goes on from there afterwards. */
    @Test fun playbackTakesTheDecoderAndTheBuildGoesOnAfterIt() {
        val media = TrackCoverageStage.newFile()
        Film.gateAt = 13
        ScrubFrames.ensure(ctx, media)
        until("the frame at 0.52 s") { Film.reached.count == 0L }
        ScrubFrames.paused = true
        Film.open.countDown()
        until("the decoder is let go") { Film.codecs.get() == 0 }
        assertEquals(times.take(3), kept(media))
        assertFalse(done(media))
        assertEquals("what there is can be used", 0.36, ScrubFrames.nearestTime(media, 0.5)!!, 1e-9)

        ScrubFrames.paused = false
        idle()
        assertTrue(done(media))
        assertEquals("each frame once, about six a second", times, kept(media))
        assertEquals((times.map { "$it.jpg" } + "key" + "klar").toSet(), folder(media).list()!!.toSet())
        assertEquals("the file was kept open, then everything closed", listOf(1, 0, 0), listOf(opens, Film.extractors.get(), Film.codecs.get()))

        val (at, picture) = runBlocking { ScrubFrames.load(media, 0.37) }!!
        assertEquals(0.36, at, 1e-9)
        val b = picture.asAndroidBitmap()
        assertEquals(640 to 360, b.width to b.height)
        near("frame 9 in the limited range", Color.rgb(91, 91, 91), b, 320, 180)
        assertSame("kept in memory", picture, ScrubFrames.peek(media, 0.37)!!.second)
        assertNull("nothing from the clip's end on", ScrubFrames.nearestTime(media, 0.37, lo = 0.3, hi = 0.36))
        assertEquals("nothing from before its in point", 0.52, ScrubFrames.nearestTime(media, 0.4, lo = 0.4)!!, 1e-9)
    }

    /** The app starts again: a half folder gets only what it lacks, a whole one is read. */
    @Test fun aNewStartBuildsOnlyWhatIsMissing() {
        val media = TrackCoverageStage.newFile()
        build(media)
        val d = folder(media)
        assertTrue(File(d, "klar").delete() && File(d, "360.jpg").delete())
        File(d, "200.jpg").writeText("as it was")
        for (start in listOf("half", "whole")) {
            ScrubFrames.useRoot(root)
            build(media)
            assertTrue(start, done(media))
            assertEquals("$start: opened once more for the half one only", 2, opens)
            assertEquals(start, times, kept(media))
            assertTrue(start, File(d, "360.jpg").length() > 0)
            assertEquals("not made again", "as it was", File(d, "200.jpg").readText())
        }
    }

    @Test fun aFileThatCannotBeBuiltIsTriedOnce() {
        val cases = listOf<Pair<String, () -> Unit>>(
            "HLG" to { film { it.setLong(MediaFormat.KEY_DURATION, 1_000_000L); it.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_HLG) } },
            "no length" to { film {} },
            "a length of nothing" to { film { it.setLong(MediaFormat.KEY_DURATION, 0L) } },
            "over half an hour" to { film { it.setLong(MediaFormat.KEY_DURATION, 1_801_000_000L) } },
            "unreadable" to { film(); Film.unreadable = true },
            "sound only" to { film(); Film.soundOnly = true },
            "breaks at a frame" to { film(); Film.failAt = 5 },
        )
        for ((why, broken) in cases) {
            broken()
            K90PreviewExtractor.opens.set(0)
            val media = TrackCoverageStage.newFile()
            build(media)
            assertEquals("$why: closed", 0, Film.extractors.get())
            film()
            build(media)
            assertEquals("$why: opened", 1, opens)
            assertFalse(why, done(media))
            assertEquals("$why: what was made before it broke", if (why == "breaks at a frame") listOf(0L) else emptyList<Long>(), kept(media))
        }
    }

    /** Over 400 MB the folders unused for longest go, and older versions' always (the files here are only long, they take no room). */
    @Test fun theCacheIsHeldWithinItsSizeWhenTheAppStarts() {
        val dir = File(ctx.cacheDir, "scrub").apply { deleteRecursively(); mkdirs() }
        fun used(key: String, at: Long) = File(dir, ScrubFrames.dirName(key)).apply {
            mkdirs()
            RandomAccessFile(File(this, "0.jpg"), "rw").use { it.setLength(150L shl 20) }
            assertTrue(setLastModified(at))
        }
        val folders = listOf(used("a", 1_700_000_900_000L), used("b", 1_700_000_000_000L), used("c", 1_700_000_500_000L), File(dir, "1a2b3c_27").apply { mkdirs() })
        ReflectionHelpers.setStaticField(ScrubFrames::class.java, "root", null)
        // (a build waits behind the cleaning)
        Film.unreadable = true
        build(TrackCoverageStage.newFile())
        assertEquals(listOf(true, false, true, false), folders.map { it.exists() })
    }

    /** Only the crop is shown, in the file's own colours, turned as the file says. */
    @Test fun aPictureIsCroppedColouredAndTurned() {
        val bt601 = ScrubFrames.Yuv.of(MediaFormat().apply { setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC) })
        // blue to the left, red to the right (BT.601's own values)
        val img = k90Image(8, 4) { x -> if (x < 4) Triple(41, 240, 110) else Triple(81, 90, 240) }
        val whole = ScrubFrames.small(img, 0, bt601)!!
        assertEquals(640 to 320, whole.width to whole.height)
        near("left", Color.BLUE, whole, 318, 0); near("right", Color.RED, whole, 321, 319)
        val turned = ScrubFrames.small(img, 90, bt601)!!
        assertEquals(320 to 640, turned.width to turned.height)
        near("the left side is up", Color.BLUE, turned, 160, 20); near("the right side is down", Color.RED, turned, 160, 620)
        img.cropRect = Rect(4, 0, 8, 4)
        val part = ScrubFrames.small(img, 0, bt601)!!
        assertEquals(640 to 640, part.width to part.height)
        for (x in listOf(0, 639)) near("nothing from outside the crop", Color.RED, part, x, 639 - x)
        img.cropRect = Rect(0, 0, 1, 4)
        assertNull("nothing left of it", ScrubFrames.small(img, 0))
        assertNull("another kind of picture", ScrubFrames.small(k90Image(4, 4, ImageFormat.NV21) { Triple(0, 0, 0) }, 0))

        val grey = k90Image(4, 2) { x -> Triple(if (x < 2) 128 else 0, 128, 128) }
        near("full range as it stands", Color.rgb(128, 128, 128), ScrubFrames.small(grey, 0, ScrubFrames.Yuv(true, 1.4f, 0.3f, 0.7f, 1.8f))!!, 0, 0, 0)
        val limited = ScrubFrames.small(grey, 0)!!
        near("limited range stretched", Color.rgb(130, 130, 130), limited, 0, 0, 0)
        near("below black is black", Color.BLACK, limited, 639, 0, 0)
    }

    @Test fun theFramesAheadAreReadWithinTheClipAndADamagedOneIsLeftOut() {
        val media = Uri.parse("content://media/k90/finger.mp4")
        val d = folder(media).apply { mkdirs() }
        val at = listOf(0L, 167L, 333L, 500L, 667L, 833L, 1000L)
        fun picture(ms: Long) = File(d, "$ms.jpg").outputStream().use {
            Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.rgb(200, 100, 50)) }.compress(Bitmap.CompressFormat.JPEG, 95, it)
        }
        for (ms in at) picture(ms)
        File(d, "500.jpg").writeText("damaged")
        File(d, "key").writeText(ScrubFrames.keyOf(media))
        assertNull("not read yet", ScrubFrames.nearestTime(media, 0.5))
        assertEquals(at, kept(media))

        ScrubFrames.prefetch(media, 0.5, 0.3, 0.9)
        until("the last one within the clip") { ScrubFrames.peek(media, 0.833) != null }
        assertEquals(listOf(333L, 667L, 833L), at.filter { ScrubFrames.peek(media, it / 1000.0) != null })
        assertNull(runBlocking { ScrubFrames.load(media, 0.5) })
        assertNull(ScrubFrames.peek(media, 0.5, read = true))
        // the file is whole again: the drawing doesn't try it at every frame, a load does – and then it is there for both
        picture(500L)
        assertNull("tried once", ScrubFrames.peek(media, 0.5, read = true))
        near("read", Color.rgb(200, 100, 50), runBlocking { ScrubFrames.load(media, 0.5) }!!.second.asAndroidBitmap(), 8, 4, 8)
        assertNotNull(ScrubFrames.peek(media, 0.5))
        assertNull("no frame within half a second", runBlocking { ScrubFrames.load(media, 1.6) })
    }
}
