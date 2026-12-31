package se.gendut.klipp

import android.graphics.ImageFormat
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.CrawImport
import se.gendut.klipp.engine.CrawSettings
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer

/** The .CRAW take the decoder reads in these tests: 64×48, 25 fps. */
object K75MediaCrawTake {
    const val T0 = 9_000_000_000L
    @Volatile var openError: IOException? = null
    @Volatile var times = listOf<Long>()
    @Volatile var audioFrames = 0L
    @Volatile var rotation = 90L
    @Volatile var width = 64L
    @Volatile var onFrame: (Int) -> Unit = {}
    @Volatile var open = 0
    @Volatile var ei = -1
    @Volatile var strides = listOf<Int>()
    val pcm = ArrayList<Pair<Long, Int>>()

    fun reset() {
        openError = null; times = List(4) { T0 + it * 40_000_000L }; audioFrames = 0; rotation = 90; width = 64; onFrame = {}; open = 0; ei = -1; strides = emptyList()
        pcm.clear()
    }
}

@Implements(value = CrawImport::class, isInAndroidSdk = false)
class K75MediaCrawImportShadow {
    private val take = K75MediaCrawTake
    @Implementation fun open(fd: Int): Long { take.openError?.let { throw it }; take.open++; return 5L }
    @Implementation fun close(handle: Long) { take.open-- }
    @Implementation fun metadata(handle: Long): LongArray =
        longArrayOf(take.width, 48, take.times.size.toLong(), take.rotation, 25_000, 2, 48_000, take.audioFrames, take.T0)
    @Implementation fun configure(handle: Long, xyzToGamut: FloatArray, curve: FloatArray, ei: Int) {
        check(xyzToGamut.size == 9 && curve.size == 40_705 && curve.first() < curve.last())
        take.ei = ei
    }
    @Implementation fun decode(
        handle: Long, index: Int, width: Int, height: Int, y: ByteBuffer, yRow: Int, yPixel: Int,
        u: ByteBuffer, uRow: Int, uPixel: Int, v: ByteBuffer, vRow: Int, vPixel: Int,
    ): Long {
        take.onFrame(index)
        take.strides = listOf(yRow, yPixel, uRow, uPixel, vRow, vPixel)
        return take.times[index]
    }
    @Implementation fun pcm16(handle: Long, start: Long, frames: Int, output: ByteBuffer) { take.pcm += start to frames }
}

/** The descriptors in these tests are ordinary files. */
@Implements(Os::class)
class K75MediaOsShadow {
    companion object {
        @JvmStatic @Implementation fun fstat(fd: FileDescriptor?): StructStat = StructStat(0, 0, 0x8000 or 0x1A4, 1, 0, 0, 0, 3, 0, 0, 0, 4096, 1)
    }
}

/** An RGB-cell .CRAW developed on the CPU: the finished file, the encoders tried in turn, and every way it ends early. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75MediaCrawImportShadow::class, K75MediaOsShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class K75MediaCrawImportTest {
    private val ctx get() = RuntimeEnvironment.getApplication()
    private val take = K75MediaCrawTake
    private lateinit var dir: File
    private lateinit var out: File
    private lateinit var src: Uri

    @Before fun setUp() {
        K75MediaPlatform.reset(); take.reset()
        ReflectionHelpers.setStaticField(OsConstants::class.java, "S_IFMT", 0xF000)
        ReflectionHelpers.setStaticField(OsConstants::class.java, "S_IFREG", 0x8000)
        dir = File(ctx.cacheDir, "k75-craw").apply { deleteRecursively(); mkdirs() }
        out = File(dir, "take.mp4")
        src = Uri.fromFile(File(ctx.cacheDir, "take.craw").apply { writeText("raw") })
    }

    @After fun tearDown() { K75MediaPlatform.reset(); dir.deleteRecursively() }

    private fun develop(settings: CrawSettings = CrawSettings(ei = 400)) = runBlocking { CrawImport.convert(ctx, src, out, settings) }

    private fun nothingLeft(vararg files: String) {
        assertEquals(files.toList(), dir.list()!!.toList())
        assertEquals("open decoder handles", 0, take.open)
        assertEquals("open readers", 0, K75MediaPlatform.openExtractors.get())
        assertTrue(K75MediaPlatform.codecs.all { it.released } && K75MediaPlatform.muxers.all { it.released })
    }

    @Test fun picturesAndSoundEndUpInOneFile() {
        K75MediaPlatform.addHevc("k75.hevc"); K75MediaPlatform.addAac("k75.aac")
        take.audioFrames = 4800
        develop()
        val m = K75MediaMovie.of(out)
        assertEquals(90, m.rotation)
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), m.times("video"))
        assertEquals(160_000L, m.endOf("video"))
        assertEquals(listOf(0L, 42_666L, 85_333L), m.times("audio"))
        assertEquals(100_000L, m.endOf("audio"))
        assertEquals(listOf(0L to 2048, 2048L to 2048, 4096L to 704), take.pcm)
        assertEquals(400, take.ei)
        // P010: two bytes a sample, the chroma's interleaved
        assertEquals(listOf(128, 2, 128, 4, 128, 4), take.strides)
        val f = K75MediaPlatform.codecs.first { it.name == "k75.hevc" }.format
        assertEquals(MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10, f.getInteger(MediaFormat.KEY_PROFILE))
        assertEquals(CrawSettings.bitRate(64, 48, 25.0, false, Int.MAX_VALUE), f.getInteger(MediaFormat.KEY_BIT_RATE))
        nothingLeft("take.mp4")
    }

    @Test fun aSilentTakeWithAClockThatStandsStillKeepsItsPicturesApart() {
        K75MediaPlatform.addHevc("k75.hevc")
        take.rotation = 45
        take.times = listOf(0L, 0L, 200L, 100L).map { take.T0 + it * 1_000_000L }
        develop(CrawSettings(high = true))
        val m = K75MediaMovie.of(out)
        assertEquals("no quarter turn: as it lies", 0, m.rotation)
        assertEquals(listOf(0L, 40_000L, 200_000L, 240_000L), m.times("video"))
        assertEquals(280_000L, m.endOf("video"))
        assertEquals(-1, m.track("audio"))
        nothingLeft("take.mp4")
    }

    @Test fun anEncoderThatOnlyMakesEightBitsIsPassedOver() {
        K75MediaPlatform.addHevc("k75.eight"); K75MediaPlatform.addHevc("k75.ten")
        K75MediaPlatform.behaviour("k75.eight").profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
        develop()
        assertEquals(listOf("k75.eight", "k75.ten"), K75MediaPlatform.codecs.map { it.name })
        assertEquals("the take from its first picture again", 4, K75MediaMovie.of(out).times("video").size)
        nothingLeft("take.mp4")
    }

    /** Each way an encoder can be of no use, and what is said of it when there is no other. */
    @Test fun withoutAUsableEncoderEveryAttemptIsNamed() {
        fun refusal(words: String, set: K75MediaBehaviour.() -> Unit) {
            K75MediaPlatform.reset()
            K75MediaPlatform.addHevc("k75.hevc")
            K75MediaPlatform.behaviour("k75.hevc").set()
            val e = assertThrows(IOException::class.java) { develop() }
            assertEquals("No HEVC Main10 input worked at 64×48", e.message)
            assertTrue(words, e.suppressed.isNotEmpty() && e.suppressed.all { it.message!!.contains(words) })
            nothingLeft()
        }
        refusal("Cannot open k75.hevc") { openError = IOException("busy") }
        refusal("Cannot configure k75.hevc for P010") { configureError = IllegalArgumentException("no") }
        refusal("No direct P010 input image") { imageFormat = null }
        refusal("does not expose P010 planes") { imageFormat = ImageFormat.YUV_420_888 }
        refusal("8-bit HEVC") { profile = MediaCodecInfo.CodecProfileLevel.HEVCProfileMain }
        K75MediaPlatform.reset()
        assertEquals(0, assertThrows(IOException::class.java) { develop() }.suppressed.size)
        nothingLeft()
    }

    @Test fun aDamagedTakeIsSaidInTheUsersWordsAndOtherErrorsAsTheyAre() {
        K75MediaPlatform.addHevc("k75.hevc")
        take.openError = IOException("craw: bad magic")
        assertEquals(Str.t(R.string.craw_unreadable), assertThrows(IOException::class.java) { develop() }.message)
        nothingLeft()
        take.openError = null
        take.onFrame = { if (it == 2) throw IOException("craw: the file ended") }
        val cut = assertThrows(IOException::class.java) { develop() }
        assertEquals(Str.t(R.string.craw_unreadable), cut.message)
        assertEquals("craw: the file ended", cut.cause?.message)
        nothingLeft()
        take.onFrame = { if (it == 2) throw IOException("No space left on device") }
        assertEquals("No space left on device", assertThrows(IOException::class.java) { develop() }.message)
        nothingLeft()
        take.onFrame = {}
        take.width = 1
        assertEquals("Invalid CRAW dimensions or frame count", assertThrows(IllegalArgumentException::class.java) { develop() }.message)
        take.width = 64; take.times = emptyList()
        assertThrows(IllegalArgumentException::class.java) { develop() }
        nothingLeft()
    }

    @Test fun anEncoderThatStopsAnsweringEndsTheDevelop() {
        K75MediaPlatform.addHevc("k75.hevc")
        K75MediaPlatform.behaviour("k75.hevc").silent = true
        assertEquals("CRAW encoder stopped responding", assertThrows(IllegalStateException::class.java) { develop() }.message)
        nothingLeft()
    }

    @Test fun aSoundEncoderThatFailsLeavesNoFileWithoutSound() {
        K75MediaPlatform.addHevc("k75.hevc"); K75MediaPlatform.addAac("k75.aac")
        take.audioFrames = 4800
        K75MediaPlatform.behaviour("k75.aac").configureError = IllegalStateException("no sound codec")
        assertEquals("no sound codec", assertThrows(IllegalStateException::class.java) { develop() }.message)
        nothingLeft()
    }

    @Test fun aCancelledDevelopStopsAtItsNextPicture() {
        K75MediaPlatform.addHevc("k75.hevc")
        val seen = ArrayList<Int>()
        runBlocking {
            lateinit var job: Job
            take.onFrame = { seen += it; if (it == 1) job.cancel() }
            job = launch { CrawImport.convert(ctx, src, out, CrawSettings()) }
            job.join()
            assertTrue(job.isCancelled)
        }
        assertEquals(listOf(0, 1), seen)
        assertFalse(out.exists())
        nothingLeft()
    }

    @Test fun beforeAndroid12ItIsRefusedAtOnce() {
        val sdk = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 30)
            assertTrue(assertThrows(IllegalArgumentException::class.java) { develop() }.message!!.contains("Android 12"))
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
        nothingLeft()
    }

    private val faults = listOf<K75MediaBehaviour.() -> Unit>(
        { loses = 0 }, { loses = 1 }, { loses = 3 },
        { partialAt = 0 }, { partialAt = 3 }, { duplicateAt = 2 },
        { endAt = 0 }, { endAt = 1 },
    )

    private fun encoders(fault: K75MediaBehaviour.() -> Unit, vararg bad: String) {
        K75MediaPlatform.reset()
        bad.forEach {
            K75MediaPlatform.addHevc(it)
            K75MediaPlatform.behaviour(it).fault()
        }
    }

    @Test fun incompleteVideoFallsBack() = faults.forEach { fault ->
        encoders(fault, "k75.bad")
        K75MediaPlatform.addHevc("k75.good")
        develop()
        assertEquals(listOf("k75.bad", "k75.good"), K75MediaPlatform.codecs.map { it.name })
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), K75MediaMovie.of(out).times("video"))
        nothingLeft("take.mp4")
        assertTrue(out.delete())
    }

    @Test fun allIncompleteKeepsOldOutput() = faults.forEach { fault ->
        encoders(fault, "k75.a", "k75.b")
        out.writeText("old")
        val e = assertThrows(IOException::class.java) { develop() }
        assertEquals("No HEVC Main10 input worked at 64×48", e.message)
        assertTrue(e.suppressed.size >= 2)
        assertTrue(e.suppressed.all { it.message!!.contains("video picture") || it.message!!.contains("Incomplete video") })
        assertEquals(setOf("k75.a", "k75.b"), K75MediaPlatform.codecs.map { it.name }.toSet())
        assertEquals("old", out.readText())
        nothingLeft("take.mp4")
    }

    @Test fun onePictureMustArrive() {
        take.times = listOf(take.T0)
        encoders({}, "k75.ok")
        develop()
        assertEquals(1, K75MediaMovie.of(out).times("video").size)
        assertTrue(out.delete())
        encoders({ loses = 0 }, "k75.bad")
        assertThrows(IOException::class.java) { develop() }
        nothingLeft()
    }

    @Test fun aLongerSoundTrackDoesNotCountAsExtraPictures() {
        K75MediaPlatform.addHevc("k75.hevc")
        K75MediaPlatform.addAac("k75.aac")
        take.audioFrames = 12_000
        develop()
        val m = K75MediaMovie.of(out)
        assertEquals(4, m.times("video").size)
        assertEquals(250_000L, m.endOf("audio"))
        assertEquals(listOf("k75.hevc", "k75.aac"), K75MediaPlatform.codecs.map { it.name })
        nothingLeft("take.mp4")
    }

    @Test fun releaseFailureDoesNotHideTheMissingPicture() {
        encoders({ loses = 2 }, "k75.bad")
        K75MediaPlatform.muxerFault = { if (it == "release") error("failed to release") }
        val error = assertThrows(IOException::class.java) { develop() }
        assertTrue(error.suppressed.isNotEmpty())
        for (attempt in error.suppressed) {
            assertTrue(attempt.message!!.contains("Incomplete video"))
            assertEquals("failed to release", attempt.suppressed.single().message)
        }
        nothingLeft()
    }

    @Test fun busyEncodersAndNewBuffersLoseNothing() {
        K75MediaPlatform.addHevc("k75.hevc"); K75MediaPlatform.addAac("k75.aac")
        take.rotation = -90
        take.audioFrames = 4800
        listOf("k75.hevc", "k75.aac").forEach {
            K75MediaPlatform.behaviour(it).apply {
                inputBusy = 3
                signals = intArrayOf(android.media.MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED)
            }
        }
        develop()
        val m = K75MediaMovie.of(out)
        assertEquals(270, m.rotation)
        assertEquals(listOf(0L, 40_000L, 80_000L, 120_000L), m.times("video"))
        assertEquals(listOf(0L, 42_666L, 85_333L), m.times("audio"))
        // Three waits for each picture or PCM block and for the final EOS buffer.
        assertEquals(2, K75MediaPlatform.codecs.size)
        assertEquals(mapOf("k75.hevc" to 15, "k75.aac" to 12), K75MediaPlatform.codecs.associate { it.name to it.refused })
        nothingLeft("take.mp4")
    }

    private fun keepsOld(codec: String, words: String, fault: K75MediaBehaviour.() -> Unit) {
        K75MediaPlatform.reset()
        K75MediaPlatform.addHevc("k75.hevc"); K75MediaPlatform.addAac("k75.aac")
        take.audioFrames = 4800
        K75MediaPlatform.behaviour(codec).fault()
        out.writeText("old")
        val e = assertThrows(Exception::class.java) { develop() }
        fun messages(t: Throwable): List<String> = listOfNotNull(t.message) +
            (listOfNotNull(t.cause) + t.suppressed).flatMap(::messages)
        assertTrue("$words: $e", messages(e).any { words in it })
        assertEquals("old", out.readText())
        assertTrue(K75MediaPlatform.codecs.isNotEmpty())
        nothingLeft("take.mp4")
    }

    @Test fun missingAacInputKeepsOldFile() =
        keepsOld("k75.aac", "No audio encoder input buffer") { noInputBuffer = true }

    @Test fun tinyAacInputKeepsOldFile() =
        keepsOld("k75.aac", "Audio encoder buffer is too small") { inputCapacity = 1 }

    @Test fun missingVideoInputKeepsOldFile() =
        keepsOld("k75.hevc", "No direct encoder input buffer") { noInputBuffer = true }

    @Test fun missingVideoOutputKeepsOldFile() =
        keepsOld("k75.hevc", "No encoder output buffer") { noOutput = true }
}
