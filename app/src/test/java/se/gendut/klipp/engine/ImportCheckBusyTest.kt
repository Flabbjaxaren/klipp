package se.gendut.klipp.engine

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCrypto
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.MediaCodecInfoBuilder
import org.robolectric.shadows.ShadowMediaCodecList
import se.gendut.klipp.R
import se.gendut.klipp.Str
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/** What the phone's video decoders do, by name; as made, each gives a frame for every sample. */
internal object ImportCheckPhone {
    @Volatile var create: (String) -> Unit = {}
    @Volatile var configure: (String) -> Unit = {}
    @Volatile var output: (String) -> Unit = {}
    fun works() { create = {}; configure = {}; output = {} }
}

@Implements(MediaCodec::class)
internal class ImportCheckCodecShadow {
    private var own = ""
    private val input = ByteBuffer.allocateDirect(1 shl 20)
    private var queued = 0

    @Implementation fun getName(): String = own
    @Implementation fun configure(format: MediaFormat?, surface: Surface?, crypto: MediaCrypto?, flags: Int) = ImportCheckPhone.configure(own)
    @Implementation fun start() {}
    @Implementation fun release() {}
    @Implementation fun dequeueInputBuffer(timeoutUs: Long): Int = 0
    @Implementation fun getInputBuffer(index: Int): ByteBuffer? = input
    @Implementation fun queueInputBuffer(index: Int, offset: Int, size: Int, presentationTimeUs: Long, flags: Int) { queued++ }
    @Implementation fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
        ImportCheckPhone.output(own)
        if (queued == 0) return MediaCodec.INFO_TRY_AGAIN_LATER
        info.set(0, 1, 0, 0)
        return 0
    }
    @Implementation fun releaseOutputBuffer(index: Int, render: Boolean) {}

    companion object {
        @JvmStatic @Implementation fun createByCodecName(name: String): MediaCodec {
            ImportCheckPhone.create(name)
            return Shadow.newInstanceOf(MediaCodec::class.java).also { Shadow.extract<ImportCheckCodecShadow>(it).own = name }
        }
    }
}

/**
 * A decoder that is only busy says nothing of a file: the file comes in, and nothing is remembered against its kind. One
 * that is refused can be picked again. (What has decoded is remembered for the session: a test ends with the decode that
 * works, and each has a kind of stream of its own.)
 */
@OptIn(UnstableApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [SpeechCoverageDecoders::class, ImportCheckCodecShadow::class])
class ImportCheckBusyTest {
    private val ctx = RuntimeEnvironment.getApplication()
    private val dir = kotlin.io.path.createTempDirectory("import-busy").toFile()

    private fun reset() {
        SpeechCoverageNative.reset(); ImportCheckPhone.works()
        phoneHas()
        ProRes.clearForTest(); CameraLog.clearForTest()
    }

    /**
     * The phone from here on has [codecs]. Android reads its list once per process and keeps it, and Media3 keeps what it
     * found per type: after a check on a phone without decoders, one only added to the list would never be seen.
     */
    private fun phoneHas(vararg codecs: MediaCodecInfo) {
        ShadowMediaCodecList.reset(); MediaCodecUtil.clearDecoderInfoCache()
        codecs.forEach { ShadowMediaCodecList.addCodec(it) }
    }

    @Before fun setUp() { Str.init(ctx); reset() }
    @After fun tearDown() { reset(); dir.deleteRecursively() }

    private fun check(f: File) = ImportCheck.check(ctx, Uri.fromFile(f), f.name)

    /** Android's own exception, whose constructor is hidden. */
    private fun codecError(code: Int): MediaCodec.CodecException {
        val int = Int::class.javaPrimitiveType
        val c = MediaCodec.CodecException::class.java.declaredConstructors.first { it.parameterTypes.size >= 3 && it.parameterTypes[0] == int && it.parameterTypes[1] == int }
        val args: List<Any?> = c.parameterTypes.mapIndexed { i, t -> if (i == 0) code else if (t == int) 0 else if (t == String::class.java) "error $code" else null }
        c.isAccessible = true
        return c.newInstance(*args.toTypedArray()) as MediaCodec.CodecException
    }
    private val noRoom get() = codecError(MediaCodec.CodecException.ERROR_INSUFFICIENT_RESOURCE)
    private val takenBack get() = codecError(MediaCodec.CodecException.ERROR_RECLAIMED)

    // ------------------------------------------------------------------ sound

    private fun sound(rate: Int) = speechCoverageWav(File(dir, "tone$rate.wav"), rate, rate / 2) { _, _ -> 0.5f }
    private fun refused(f: File) = ImportCheck.Refused(Str.t(R.string.import_sound_undecodable, f.name, "PCM"))
    private fun failing(e: () -> Exception): (String) -> MediaDecoder = {
        object : SpeechCoverageDecoder() {
            override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) { throw e() }
        }
    }

    @Test fun soundIsLetInWhileItsDecoderIsBusy() {
        val f = sound(32_000)
        SpeechCoverageNative.decoder = failing { noRoom }
        assertEquals("no room for the decoder", ImportCheck.Fine, check(f))
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder { _, _ -> throw takenBack } }
        assertEquals("taken back in the middle", ImportCheck.Fine, check(f))
    }

    @Test fun refusedSoundIsTriedAgainWhenPickedAgain() {
        val f = sound(22_050)
        SpeechCoverageNative.decoder = failing { IllegalArgumentException("not this format") }
        assertEquals(refused(f), check(f))
        SpeechCoverageNative.decoder = { SpeechCoverageDecoder() }
        assertEquals(ImportCheck.Fine, check(f))
    }

    @Test fun aSoundDecoderThePhoneHasButCantOpenNowIsNotAMissingOne() {
        val f = sound(16_000)
        SpeechCoverageNative.decoder = { throw IOException("can't be made") }
        assertEquals("the phone has none", refused(f), check(f))
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, 48_000, 2)).build()
        phoneHas(MediaCodecInfoBuilder.newBuilder().setName("test.raw.decoder").setCapabilities(caps).build())
        assertEquals("the phone has one", ImportCheck.Fine, check(f))
    }

    // ------------------------------------------------------------------ picture

    private fun avcDecoder(name: String): MediaCodecInfo {
        val level = MediaCodecInfo.CodecProfileLevel().apply {
            profile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh
            level = MediaCodecInfo.CodecProfileLevel.AVCLevel51
        }
        val caps = MediaCodecInfoBuilder.CodecCapabilitiesBuilder.newBuilder()
            .setMediaFormat(MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, 1920, 1080))
            .setProfileLevels(arrayOf(level)).setColorFormats(intArrayOf(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)).build()
        return MediaCodecInfoBuilder.newBuilder().setName(name).setCapabilities(caps).build()
    }

    @Test fun aFilmIsRefusedForItsPictureOnlyWhenADecoderSaysSo() {
        val f = File(dir, "film.mp4").apply { writeBytes(ImportCheckBusyTest::class.java.classLoader!!.getResource("audio_timing/noaudio.mp4")!!.readBytes()) }
        fun isRefused() = check(f) is ImportCheck.Refused
        assertTrue("no decoder at all", isRefused())
        phoneHas(avcDecoder("test.avc.hardware"), avcDecoder("test.avc.software"))

        ImportCheckPhone.create = { throw IOException("can't be made") }
        assertEquals("none can be made now", ImportCheck.Fine, check(f))
        ImportCheckPhone.works()
        ImportCheckPhone.configure = { throw noRoom }
        assertEquals("no room for any", ImportCheck.Fine, check(f))
        ImportCheckPhone.works()
        ImportCheckPhone.output = { throw takenBack }
        assertEquals("taken back in the middle", ImportCheck.Fine, check(f))
        // the hardware one is busy, and the fallback can't take the stream: that isn't the phone's last word
        ImportCheckPhone.configure = { if (it.endsWith("hardware")) throw noRoom }
        ImportCheckPhone.output = { throw IllegalStateException("not this stream") }
        assertEquals("only the fallback failed", ImportCheck.Fine, check(f))

        ImportCheckPhone.works()
        ImportCheckPhone.configure = { throw IllegalArgumentException("not this format") }
        assertTrue("refused by all of them", isRefused())
        ImportCheckPhone.works()
        ImportCheckPhone.output = { throw IllegalStateException("not this stream") }
        assertTrue("failed on the stream", isRefused())
        ImportCheckPhone.works()
        assertEquals("picked again, and it decodes", ImportCheck.Fine, check(f))
    }

    @Test fun largeSilentPacketsAreRefusedAndOnlyRealSoundIsRemembered() {
        val f = File(dir, "tone.flac")
        javaClass.classLoader!!.getResourceAsStream("audio_timing/tone.flac")!!.use { from ->
            f.outputStream().use { from.copyTo(it) }
        }
        val made = mutableListOf<SpeechCoverageDecoder>()
        val sizes = mutableListOf<Int>()
        fun decodeAs(output: (size: Int, packet: Int) -> ByteArray) {
            sizes.clear()
            SpeechCoverageNative.decoder = {
                SpeechCoverageDecoder { b, _ ->
                    sizes += b.size
                    output(b.size, sizes.size)
                }.also { made += it }
            }
        }

        decodeAs { _, _ -> ByteArray(0) }
        assertEquals("empty output is unknown", ImportCheck.Fine, check(f))
        val total = sizes.size // packets really fed up to EOS, at most 120
        assertTrue("needs a second packet, got $total", total in 2..120)
        assertTrue("packets must be large: $sizes", sizes.take(12).average() > 256)
        assertEquals(1, made.size)
        assertEquals(1, made[0].released.get())

        decodeAs { size, _ -> ByteArray(size) }
        val silent = check(f)
        assertTrue("only zeros must be refused, got $silent", silent is ImportCheck.Refused)
        assertEquals("unknown was not cached", 2, made.size)
        assertEquals(minOf(total, 12), sizes.size)
        assertEquals(1, made[1].released.get())

        decodeAs { size, packet -> ByteArray(size).also { if (packet == 2) it[it.lastIndex] = 1 } }
        assertEquals("sound in the last byte of packet two", ImportCheck.Fine, check(f))
        assertEquals("refusal was not cached", 3, made.size)
        assertEquals(2, sizes.size)
        assertEquals(1, made[2].released.get())

        sizes.clear()
        assertEquals("remembered", ImportCheck.Fine, check(f))
        assertEquals("no new decoder", 3, made.size)
        assertEquals(0, sizes.size)
        assertEquals(listOf(1, 1, 1), made.map { it.released.get() })
    }
}
