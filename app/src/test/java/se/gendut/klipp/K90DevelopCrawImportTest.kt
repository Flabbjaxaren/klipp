package se.gendut.klipp

import android.graphics.ImageFormat
import android.media.Image
import android.media.ImageWriter
import android.media.K75MediaImage
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import org.robolectric.shadows.ShadowParcelFileDescriptor
import org.robolectric.util.ReflectionHelpers
import se.gendut.klipp.engine.CrawImport
import se.gendut.klipp.engine.CrawSettings
import java.io.File
import java.io.FileDescriptor
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList

/** What these tests add to [K75MediaCrawTake]: the picture's height, and an encoder that takes its pictures through a surface. */
object K90DevelopCrawTake {
    @Volatile var height = 48L
    /** Run as the decoder opens the take. */
    @Volatile var onOpen: () -> Unit = {}
    /** The format of the pictures the encoder's surface hands out. */
    @Volatile var writerFormat = ImageFormat.YCBCR_P010
    val images = CopyOnWriteArrayList<K75MediaImage>()
    val writers = CopyOnWriteArrayList<K90DevelopWriterShadow>()
    /** What lies behind the pipe a cloud provider hands out, and the error its reading starts with. */
    @Volatile var piped: File? = null
    @Volatile var pipeError: IOException? = null

    fun reset() {
        height = 48; onOpen = {}; writerFormat = ImageFormat.YCBCR_P010
        images.clear(); writers.clear(); piped = null; pipeError = null
    }
}

@Implements(value = CrawImport::class, isInAndroidSdk = false)
class K90DevelopCrawImportShadow {
    private val k75 = K75MediaCrawImportShadow()
    @Implementation fun open(fd: Int): Long { K90DevelopCrawTake.onOpen(); return k75.open(fd) }
    @Implementation fun close(handle: Long) = k75.close(handle)
    @Implementation fun metadata(handle: Long): LongArray = k75.metadata(handle).also { it[1] = K90DevelopCrawTake.height }
    @Implementation fun configure(handle: Long, xyzToGamut: FloatArray, curve: FloatArray, ei: Int) = k75.configure(handle, xyzToGamut, curve, ei)
    @Implementation fun decode(
        handle: Long, index: Int, width: Int, height: Int, y: ByteBuffer, yRow: Int, yPixel: Int,
        u: ByteBuffer, uRow: Int, uPixel: Int, v: ByteBuffer, vRow: Int, vPixel: Int,
    ): Long = k75.decode(handle, index, width, height, y, yRow, yPixel, u, uRow, uPixel, v, vRow, vPixel)
    @Implementation fun pcm16(handle: Long, start: Long, frames: Int, output: ByteBuffer) = k75.pcm16(handle, start, frames, output)
}

@Implements(ImageWriter.Builder::class)
class K90DevelopWriterBuilderShadow {
    @Implementation fun build(): ImageWriter = Shadow.newInstanceOf(ImageWriter::class.java)
}

/** The way into the encoder's surface: a picture queued is a picture encoded, at the time it carries. */
@Implements(ImageWriter::class)
class K90DevelopWriterShadow {
    @Volatile var closed = false
        private set
    @Implementation fun dequeueInputImage(): Image {
        K90DevelopCrawTake.writers.addIfAbsent(this)
        return K75MediaImage(K90DevelopCrawTake.writerFormat, 64, 48, 2).also { K90DevelopCrawTake.images += it }
    }
    @Implementation fun queueInputImage(image: Image) {
        K75MediaPlatform.surfaceCodec.get()!!.frame(Shadow.extract<K90DevelopImageShadow>(image).ns / 1000)
    }
    @Implementation fun close() { closed = true }
}

@Implements(Image::class)
class K90DevelopImageShadow {
    var ns = -1L
        private set
    @Implementation fun setTimestamp(timestamp: Long) { ns = timestamp }
}

/** A descriptor that is a pipe: it can be read once from its start, not sought in. */
@Implements(Os::class)
class K90DevelopPipeOsShadow {
    companion object {
        @JvmStatic @Implementation fun fstat(fd: FileDescriptor?): StructStat = StructStat(0, 0, 0x1000 or 0x180, 1, 0, 0, 0, 0, 0, 0, 0, 4096, 0)
    }
}

@Implements(ParcelFileDescriptor::class)
class K90DevelopPipeShadow : ShadowParcelFileDescriptor() {
    companion object {
        @JvmStatic @Implementation(methodName = "dup") fun duplicatePipe(orig: FileDescriptor?): ParcelFileDescriptor {
            K90DevelopCrawTake.pipeError?.let { throw it }
            return ParcelFileDescriptor.open(K90DevelopCrawTake.piped!!, ParcelFileDescriptor.MODE_READ_ONLY)
        }
    }
}

/** A folder to develop into, and the check that a develop leaves nothing open or half-made in it. */
abstract class K90DevelopCrawBench {
    protected val ctx get() = RuntimeEnvironment.getApplication()
    protected val take = K75MediaCrawTake
    protected val more = K90DevelopCrawTake
    protected lateinit var dir: File
    protected lateinit var out: File
    protected lateinit var src: Uri

    @Before fun setUpBench() {
        K75MediaPlatform.reset(); take.reset(); more.reset()
        ReflectionHelpers.setStaticField(OsConstants::class.java, "S_IFMT", 0xF000)
        ReflectionHelpers.setStaticField(OsConstants::class.java, "S_IFREG", 0x8000)
        dir = File(ctx.cacheDir, "k90-craw").apply { deleteRecursively(); mkdirs() }
        out = File(dir, "take.mp4")
        src = Uri.fromFile(File(ctx.cacheDir, "k90.craw").apply { writeText("raw") })
    }

    @After fun tearDownBench() { K75MediaPlatform.reset(); take.reset(); more.reset(); dir.deleteRecursively() }

    protected fun develop(from: Uri = src) = runBlocking { CrawImport.convert(ctx, from, out, CrawSettings(ei = 400)) }

    protected fun nothingLeft(vararg files: String) {
        assertEquals(files.toList(), dir.list()!!.toList())
        assertEquals("open decoder handles", 0, take.open)
        assertEquals("open readers", 0, K75MediaPlatform.openExtractors.get())
        assertTrue(K75MediaPlatform.codecs.all { it.released } && K75MediaPlatform.muxers.all { it.released })
        assertTrue("writers left open", more.writers.all { it.closed })
    }
}

/** An RGB-cell .CRAW on phones whose encoders differ: those passed over, the ways a picture goes in, and what fails late. */
@RunWith(RobolectricTestRunner::class)
// Give this native singleton its own Robolectric sandbox. Its shadow lives as long as the class loader.
@Config(sdk = [35], instrumentedPackages = ["se.gendut.klipp.engine.CrawImport"], shadows = [K90DevelopCrawImportShadow::class, K75MediaOsShadow::class, K75MediaCodecShadow::class, K75MediaMuxerShadow::class,
    K75MediaExtractorShadow::class, K90DevelopWriterBuilderShadow::class, K90DevelopWriterShadow::class, K90DevelopImageShadow::class])
class K90DevelopCrawImportTest : K90DevelopCrawBench() {
    private val p010 = K75MediaPlatform.P010
    private val surface = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    private val everyFrame = listOf(0L, 40_000L, 80_000L, 120_000L)

    private fun hevc(name: String, color: Int, tenBit: Boolean = true, hardware: Boolean = true, encoder: Boolean = true) {
        val level = MediaCodecInfo.CodecProfileLevel().apply {
            profile = if (tenBit) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 else MediaCodecInfo.CodecProfileLevel.HEVCProfileMain
            level = MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel51
        }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_HEVC, 1920, 1080)).setIsEncoder(encoder)
            .setProfileLevels(arrayOf(level)).setColorFormats(intArrayOf(color)).build()
        ShadowMediaCodecList.addCodec(MediaCodecInfoBuilder.newBuilder().setName(name).setIsEncoder(encoder)
            .setIsHardwareAccelerated(hardware).setCapabilities(caps).build())
    }

    private fun used() = K75MediaPlatform.codecs.map { it.name }
    private fun colors() = K75MediaPlatform.codecs.map { it.format.getInteger(MediaFormat.KEY_COLOR_FORMAT) }

    /** Android's own exception, whose constructor is hidden. */
    private fun codecDied(message: String): MediaCodec.CodecException {
        val int = Int::class.javaPrimitiveType
        val c = MediaCodec.CodecException::class.java.declaredConstructors.first { it.parameterTypes.size >= 3 && it.parameterTypes[0] == int && it.parameterTypes[1] == int }
        c.isAccessible = true
        return c.newInstance(*c.parameterTypes.map { if (it == int) 0 else if (it == String::class.java) message else null }.toTypedArray<Any?>()) as MediaCodec.CodecException
    }

    // ------------------------------------------------------------------ which encoder

    @Test fun aSoftwareEncoderIsUsedOnlyWhenItMakesTenBits() {
        hevc("k90.decoder", p010, encoder = false)
        hevc("k90.soft8", K75MediaPlatform.YUV8, tenBit = false, hardware = false)
        assertEquals("No HEVC Main10 input worked at 64×48", assertThrows(IOException::class.java) { develop() }.message)
        assertEquals("neither was tried", emptyList<String>(), used())
        org.robolectric.shadows.ShadowMediaCodecList.reset()
        hevc("k90.soft10", p010, hardware = false)
        develop()
        assertEquals(listOf("k90.soft10"), used())
        assertEquals(everyFrame, K75MediaMovie.of(out).times("video"))
        nothingLeft("take.mp4")
    }

    @Test fun aHardwareEncoderIsTriedWithTenBitsItDoesntList() {
        K75MediaPlatform.addHevc("k90.quiet", tenBit = false)
        develop()
        assertEquals(listOf(p010), colors())
        assertEquals(everyFrame, K75MediaMovie.of(out).times("video"))
    }

    /** Android's own codec error ends the attempt, not the develop: the next encoder makes the take from its first picture. */
    @Test fun anEncoderThatDiesMidwayIsFollowedByTheNext() {
        K75MediaPlatform.addHevc("k90.first"); K75MediaPlatform.addHevc("k90.second")
        K75MediaPlatform.behaviour("k90.first").apply { failAtSample = 2; outputError = codecDied("taken back") }
        develop()
        assertEquals(listOf("k90.first", "k90.second"), used())
        assertEquals(everyFrame, K75MediaMovie.of(out).times("video"))
        nothingLeft("take.mp4")
        assertTrue(out.delete())
        K75MediaPlatform.behaviour("k90.second").outputError = codecDied("taken back too")
        val e = assertThrows(IOException::class.java) { develop() }
        assertEquals(setOf("taken back", "taken back too"), e.suppressed.map { it.message }.toSet())
        nothingLeft()
        // any other error is no word on the encoder: it stands as it is
        K75MediaPlatform.behaviour("k90.first").outputError = K75MediaPlatform.codecError("a fault of our own")
        assertEquals("a fault of our own", assertThrows(IllegalStateException::class.java) { develop() }.message)
        nothingLeft()
    }

    @Test fun parameterSetsInABufferOfTheirOwnAreNoPicture() {
        K75MediaPlatform.addHevc("k90.hevc")
        K75MediaPlatform.behaviour("k90.hevc").csd = "buffer"
        develop()
        val m = K75MediaMovie.of(out)
        assertEquals(everyFrame, m.times("video"))
        assertEquals(listOf(100), m.samples.filter { !it.end }.map { it.size }.distinct())
    }

    // ------------------------------------------------------------------ through a surface

    @Test fun anEncoderWithOnlyASurfaceGetsEveryPictureAtItsTime() {
        hevc("k90.surface", surface)
        develop()
        assertEquals(listOf(surface), colors())
        val m = K75MediaMovie.of(out)
        assertEquals(everyFrame, m.times("video"))
        assertEquals(160_000L, m.endOf("video"))
        assertEquals("nothing went in beside the surface", 0L, K75MediaPlatform.codecs.single().inputBytes)
        assertEquals(1, more.writers.size)
        assertEquals("a queued picture belongs to the encoder", listOf(false, false, false, false), more.images.map { it.closed })
        nothingLeft("take.mp4")
    }

    @Test fun aSurfaceThatGivesEightBitPicturesIsLeftForTheInputBuffers() {
        hevc("k90.surface", surface)
        more.writerFormat = ImageFormat.YUV_420_888
        develop()
        assertEquals(listOf(surface, p010), colors())
        assertEquals("the picture that wasn't queued is given back", listOf(true), more.images.map { it.closed })
        assertEquals(everyFrame, K75MediaMovie.of(out).times("video"))
        nothingLeft("take.mp4")
    }

    /** P010 into a surface needs Android 13. */
    @Test fun onAndroid12ASurfaceIsNotTried() {
        hevc("k90.surface", surface)
        val sdk = Build.VERSION.SDK_INT
        try {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", 32)
            develop()
        } finally {
            ReflectionHelpers.setStaticField(Build.VERSION::class.java, "SDK_INT", sdk)
        }
        assertEquals(listOf(p010), colors())
        assertTrue(more.writers.isEmpty())
        nothingLeft("take.mp4")
    }

    // ------------------------------------------------------------------ the take's shape

    @Test fun aPortraitTakeKeepsItsShape() {
        K75MediaPlatform.addHevc("k90.hevc")
        take.width = 32
        develop()
        assertEquals(32 to 48, K75MediaMovie.of(out).tracks.single().let { it.width to it.height })
    }

    /** Made smaller, a side of two pixels would be none: no encoder is asked for a picture without a side. */
    @Test fun aSliverIsNeverMadeSmallerThanAPicture() {
        K75MediaPlatform.addHevc("k90.hevc")
        K75MediaPlatform.behaviour("k90.hevc").imageFormat = null
        for ((w, h) in listOf(2L to 48L, 64L to 2L)) {
            take.width = w; more.height = h
            assertEquals("No HEVC Main10 input worked at $w×$h", assertThrows(IOException::class.java) { develop() }.message)
        }
        val asked = K75MediaPlatform.codecs.map { it.format.getInteger(MediaFormat.KEY_WIDTH) to it.format.getInteger(MediaFormat.KEY_HEIGHT) }
        assertTrue("$asked", asked.all { (w, h) -> w > 0 && h > 0 })
        nothingLeft()
        more.height = 1
        assertEquals("Invalid CRAW dimensions or frame count", assertThrows(IllegalArgumentException::class.java) { develop() }.message)
        nothingLeft()
    }

    // ------------------------------------------------------------------ what fails around it

    @Test fun aPhoneWithoutASoundEncoderMakesNoSilentClip() {
        K75MediaPlatform.addHevc("k90.hevc")
        take.audioFrames = 4800
        assertEquals("No compatible encoder for audio/mp4a-latm", assertThrows(IllegalStateException::class.java) { develop() }.message)
        nothingLeft()
        org.robolectric.shadows.ShadowMediaCodecList.reset()
        K75MediaPlatform.addHevc("k90.hevc")
        K75MediaPlatform.addAac("k90.aac")
        val busy = IOException("the sound encoder is busy")
        K75MediaPlatform.behaviour("k90.aac").openError = busy
        assertEquals(busy.message, assertThrows(IOException::class.java) { develop() }.message)
        nothingLeft()
        K75MediaPlatform.behaviour("k90.aac").openError = null
        develop()
        assertEquals("and with it the sound is there", 100_000L, K75MediaMovie.of(out).endOf("audio"))
        nothingLeft("take.mp4")
    }

    @Test fun anErrorWithoutWordsIsNotTakenForADamagedTake() {
        K75MediaPlatform.addHevc("k90.hevc")
        take.onFrame = { if (it == 1) throw IOException() }
        assertNull(assertThrows(IOException::class.java) { develop() }.message)
        nothingLeft()
    }

    @Test fun aProviderWithoutTheFileIsSaidBeforeTheDecoderIsAsked() {
        Robolectric.setupContentProvider(K90DevelopDocs::class.java, K90DevelopDocs.AUTHORITY)
        var asked = false
        more.onOpen = { asked = true }
        assertEquals("Cannot open CRAW source", assertThrows(IOException::class.java) { develop(K90DevelopDocs.uri("take.craw")) }.message)
        assertFalse(asked)
        nothingLeft()
    }

    @Test fun aClipThatCantTakeItsPlaceLeavesWhatIsThere() {
        K75MediaPlatform.addHevc("k90.hevc")
        val kept = File(out.apply { mkdirs() }, "kept.txt").apply { writeText("mine") }
        assertEquals("Could not save developed CRAW", assertThrows(IOException::class.java) { develop() }.message)
        assertEquals("mine", kept.readText())
        nothingLeft("take.mp4")
    }
}

/** A .CRAW from a cloud provider that hands out a pipe: the decoder has to seek, so it gets a copy. */
@RunWith(RobolectricTestRunner::class)
// Give this native singleton its own Robolectric sandbox. Its shadow lives as long as the class loader.
@Config(sdk = [35], instrumentedPackages = ["se.gendut.klipp.engine.CrawImport"], shadows = [K90DevelopCrawImportShadow::class, K90DevelopPipeOsShadow::class, K90DevelopPipeShadow::class, K75MediaCodecShadow::class,
    K75MediaMuxerShadow::class, K75MediaExtractorShadow::class])
class K90DevelopCrawPipeTest : K90DevelopCrawBench() {
    private val bytes = ByteArray(300_000) { (it * 31 + (it shr 8)).toByte() }
    private lateinit var cloud: File

    @Before fun setUp() {
        K75MediaPlatform.addHevc("k90.hevc")
        cloud = File(ctx.cacheDir, "k90-cloud.craw").apply { writeBytes(bytes) }
        more.piped = cloud
    }

    @After fun tearDown() { cloud.delete() }

    @Test fun thePipeIsCopiedWholeAndTheCopyRemoved() {
        var copy: ByteArray? = null
        more.onOpen = { copy = dir.listFiles()!!.single { it.name.endsWith(".input") }.readBytes() }
        develop()
        assertArrayEquals("all of it, before the decoder opens it", bytes, copy)
        assertEquals(4, K75MediaMovie.of(out).times("video").size)
        nothingLeft("take.mp4")
    }

    @Test fun aDamagedTakeFromAPipeLeavesNoCopy() {
        take.openError = IOException("craw: bad magic")
        assertEquals(Str.t(R.string.craw_unreadable), assertThrows(IOException::class.java) { develop() }.message)
        nothingLeft()
    }

    @Test fun aPipeThatCantBeReadNeverReachesTheDecoder() {
        var asked = false
        more.onOpen = { asked = true }
        more.pipeError = IOException("the connection was lost")
        assertEquals("the connection was lost", assertThrows(IOException::class.java) { develop() }.message)
        assertFalse(asked)
        nothingLeft()
    }
}
