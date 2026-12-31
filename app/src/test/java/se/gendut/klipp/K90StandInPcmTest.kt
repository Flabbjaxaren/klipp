package se.gendut.klipp

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCrypto
import android.media.MediaFormat
import android.net.Uri
import android.view.Surface
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.SpeechCoverageDecoder
import se.gendut.klipp.engine.SpeechCoverageDecoders
import java.io.File
import java.lang.reflect.InvocationTargetException
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.SpeechCoverageNative
import se.gendut.klipp.engine.MediaProbe
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The 16-bit stand-in WAV written by the app's own decoding loop. Rate 1000: one frame is one millisecond. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K90GraphDeviceExtractor::class, K90GraphPlayerExtractor::class, SpeechCoverageDecoders::class])
class K90StandInPcmTest {
    @get:Rule val tmp = TemporaryFolder()

    @Before fun setUp() {
        Str.init(RuntimeEnvironment.getApplication())
        K90GraphTape.reset()
        SpeechCoverageNative.reset()
    }
    @After fun tearDown() { K90GraphTape.reset(); SpeechCoverageNative.reset() }

    @Test fun sixteenBitIsKeptAsItIs() {
        tape(raw(4_000), 0L to pcm16(0, 1234, -32768, 32767))
        val decoder = SpeechCoverageDecoder()
        assertEquals(listOf(0, 1234, -32768, 32767), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun floatFromAnEncodedStreamIsClippedTo16Bit() {
        val said = K90GraphTape.format("audio/raw", 1000, 1, MediaFormat.KEY_PCM_ENCODING to AudioFormat.ENCODING_PCM_FLOAT)
        val data = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
        for (v in floatArrayOf(0f, 0.5f, -1f, 2f)) data.putFloat(v)
        tape(audio("audio/mp4a-latm", 4_000), 0L to data.array())
        val decoder = SpeechCoverageDecoder(said)
        assertEquals(listOf(0, 16383, -32767, 32767), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun bigEndianIsSwapped() {
        val format = raw(3_000).apply { setInteger("exo-pcm-encoding-int", 0x10000000) }
        tape(format, 0L to pcm16(1000, -2000, 16384, order = ByteOrder.BIG_ENDIAN))
        val decoder = SpeechCoverageDecoder()
        assertNear(listOf(1000, -2000, 16384), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun twentyFourBitFallsBackToTheDeviceExtractor() {
        val format = raw(3_000).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_24BIT_PACKED) }
        // little-endian: 0.5, -0.5, 0
        tape(format, 0L to byteArrayOf(0, 0, 0x40, 0, 0, 0xC0.toByte(), 0, 0, 0))
        val decoder = SpeechCoverageDecoder()
        assertNear(listOf(16384, -16384, 0), decode(decoder))
        assertTrue("player, then device", K90GraphTape.opened.get() >= 2)
        assertReleased(decoder)
    }

    @Test fun aTimeGapIsSilenceAndProgressFollowsTheTimes() {
        tape(raw(1_000_000), 0L to pcm16(1000, 2000), 500_000L to pcm16(3000, 4000))
        val progress = mutableListOf<Int>()
        val decoder = SpeechCoverageDecoder()
        val expected = MutableList(1000) { 0 }
        expected[0] = 1000; expected[1] = 2000; expected[500] = 3000; expected[501] = 4000
        assertEquals(expected, decode(decoder, progress))
        assertEquals(listOf(0, 50), progress)
        assertReleased(decoder)
    }

    @Test fun aLongerPictureIsPaddedButMetadataDoesNotCount() {
        K90GraphTape.formats = listOf(
            raw(2_000),
            K90GraphTape.format("video/avc", null, null).apply { setLong(MediaFormat.KEY_DURATION, 6_000) },
            K90GraphTape.format("application/x-camera-motion", null, null).apply { setLong(MediaFormat.KEY_DURATION, 60_000) },
        )
        K90GraphTape.blocks = listOf(K90GraphTape.Block(0, pcm16(5, 6)))
        val decoder = SpeechCoverageDecoder()
        assertEquals(listOf(5, 6, 0, 0, 0, 0), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun noAudioTrackIsSaidAndTheExtractorsAreFreed() {
        K90GraphTape.formats = listOf(K90GraphTape.format("video/avc", null, null))
        val decoder = SpeechCoverageDecoder()
        val e = assertThrows(Exception::class.java) { decode(decoder) }
        assertEquals("the file has no audio stream 1", e.message)
        assertEquals(0, decoder.released.get())
        assertExtractorsFreed()
    }

    @Test fun aFailedConfigureFreesEverything() {
        tape(raw(1_000), 0L to pcm16(1))
        val decoder = object : SpeechCoverageDecoder() {
            override fun configure(format: MediaFormat, surface: Surface?, crypto: MediaCrypto?, flags: Int) {
                throw IllegalStateException("bad config")
            }
        }
        val e = assertThrows(IllegalStateException::class.java) { decode(decoder) }
        assertEquals("bad config", e.message)
        assertReleased(decoder)
    }

    @Test fun aStuckDecoderGivesUpAndFreesEverything() {
        tape(raw(1_000), 0L to pcm16(1))
        val decoder = object : SpeechCoverageDecoder() {
            override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int =
                MediaCodec.INFO_TRY_AGAIN_LATER
        }
        val e = assertThrows(IllegalStateException::class.java) { decode(decoder) }
        assertEquals("the decoder stopped", e.message)
        assertReleased(decoder)
    }

    @Test fun headerFieldLimitsAreEnforced() {
        fun frames(rate: Int, channels: Int) = AudioStreams.checkedWavFrames(1, rate, channels, Long.MAX_VALUE)
        assertEquals(1L, frames(48_000, 32767))
        assertEquals(2148L, frames(Int.MAX_VALUE, 1))
        for ((rate, channels) in listOf(0 to 1, 1000 to 0, 1000 to 32768, 1_073_741_824 to 2)) {
            assertThrows(AudioStreams.NoStream::class.java) { frames(rate, channels) }
        }
    }

    @Test fun wholeFramesDetermineTheSpaceNeededEvenForAFraction() {
        val free = 64_000_004L
        assertEquals(1L, AudioStreams.checkedWavFrames(1000, 1000, 2, free))
        assertThrows(AudioStreams.StandInException::class.java) {
            AudioStreams.checkedWavFrames(1001, 1000, 2, free)
        }
    }

    @Test fun lastCompleteStereoFrameFitsButOneMoreMicrosecondDoesNot() {
        val last = AudioStreams.PcmPlacer.MAX_DATA / 4
        assertEquals(last, AudioStreams.checkedWavFrames(last, 1_000_000, 2, Long.MAX_VALUE))
        assertThrows(AudioStreams.StandInException::class.java) {
            AudioStreams.checkedWavFrames(last + 1, 1_000_000, 2, Long.MAX_VALUE)
        }
    }

    @Test fun impossibleDurationCannotWrapToAnEmptyFile() {
        tape(raw(Long.MAX_VALUE), 0L to pcm16(1))
        val decoder = SpeechCoverageDecoder()
        assertThrows(AudioStreams.StandInException::class.java) { decode(decoder) }
        assertReleased(decoder)
    }

    private class Changing(private val to: MediaFormat) : SpeechCoverageDecoder() {
        private var delivered = false
        var changed = false
        override fun dequeueOutputBuffer(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (delivered && !changed) {
                changed = true
                return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED
            }
            return super.dequeueOutputBuffer(info, timeoutUs).also { delivered = it >= 0 && info.size > 0 }
        }
        override val outputFormat get() = to
    }

    private fun changing(rate: Int, channels: Int): Changing {
        tape(audio("audio/mp4a-latm", 4_000), 0L to pcm16(1, 2), 2000L to pcm16(3, 4))
        return Changing(K90GraphTape.format("audio/raw", rate, channels))
    }

    @Test fun firstReportedFormatDeterminesDurationAndHeader() {
        tape(K90GraphTape.format("audio/mp4a-latm", 2000, 2).apply { setLong(MediaFormat.KEY_DURATION, 4000) }, 0L to pcm16(7, 8))
        val decoder = SpeechCoverageDecoder(raw(4000))
        assertEquals(listOf(7, 8, 0, 0), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun firstReportedFormatIsCheckedBeforeWriting() {
        tape(audio("audio/mp4a-latm", 2_000_000), 0L to pcm16(7, 8))
        val decoder = object : SpeechCoverageDecoder(K90GraphTape.format("audio/raw", 1_000_000_000, 2)) {
            // Never let an unchecked duration reach the padding loop.
            override fun getOutputBuffer(index: Int): ByteBuffer = throw AssertionError("should reject the new format before output")
        }
        assertThrows(AudioStreams.StandInException::class.java) { decode(decoder) }
        assertReleased(decoder)
    }

    @Test fun repeatedFormatKeepsAllSamples() {
        val decoder = changing(1000, 1)
        assertEquals(listOf(1, 2, 3, 4), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun aNewChannelCountCannotRelabelMonoAsStereo() {
        val decoder = changing(1000, 2)
        val error = assertThrows(AudioStreams.NoStream::class.java) { decode(decoder) }
        assertEquals(Str.t(R.string.audio_stream_unreadable), AudioStreams.whyNot(error))
        assertReleased(decoder)
    }

    @Test fun aNewRateCannotRetimeEarlierSamples() {
        val decoder = changing(2000, 1)
        val error = assertThrows(AudioStreams.NoStream::class.java) { decode(decoder) }
        assertEquals(Str.t(R.string.audio_stream_unreadable), AudioStreams.whyNot(error))
        assertReleased(decoder)
    }

    @Test fun rawFloatDoesNotGetReinterpretedAsShorts() {
        val format = raw(2_000).apply { setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_FLOAT) }
        tape(format, 0L to ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(0.5f).putFloat(-0.5f).array())
        val decoder = SpeechCoverageDecoder()
        assertEquals(listOf(16383, -16383), decode(decoder))
        assertReleased(decoder)
    }

    @Test fun aBrokenPacketReleasesTheDecoder() {
        tape(raw(1_000), 0L to pcm16(1))
        K90GraphTape.brokenAt = 0
        val decoder = SpeechCoverageDecoder()
        assertThrows(IllegalArgumentException::class.java) { decode(decoder) }
        assertReleased(decoder)
    }

    private fun audio(mime: String, durationUs: Long) =
        K90GraphTape.format(mime, 1000, 1).apply { setLong(MediaFormat.KEY_DURATION, durationUs) }

    private fun raw(durationUs: Long) = audio(MediaFormat.MIMETYPE_AUDIO_RAW, durationUs)

    private fun tape(format: MediaFormat, vararg blocks: Pair<Long, ByteArray>) {
        K90GraphTape.formats = listOf(format)
        K90GraphTape.blocks = blocks.map { K90GraphTape.Block(it.first, it.second) }
    }

    private fun pcm16(vararg samples: Int, order: ByteOrder = ByteOrder.LITTLE_ENDIAN): ByteArray {
        val b = ByteBuffer.allocate(samples.size * 2).order(order)
        for (s in samples) b.putShort(s.toShort())
        return b.array()
    }

    private fun decode(decoder: SpeechCoverageDecoder, progress: MutableList<Int> = mutableListOf()): List<Int> {
        SpeechCoverageNative.decoder = { decoder }
        val uri = Uri.fromFile(tmp.newFile())
        val out = File(tmp.newFolder(), "out.wav")
        MediaProbe.put(uri, MediaProbe.Info(0.0, null, null))
        val method = AudioStreams::class.java.declaredMethods.single { it.name == "decodeToWav" }.apply { isAccessible = true }
        val report: (Int) -> Unit = { progress.add(it) }
        try {
            method.invoke(AudioStreams, RuntimeEnvironment.getApplication(), uri, 0, out, report)
        } catch (e: InvocationTargetException) {
            throw e.targetException
        } finally { MediaProbe.sourceChanged(uri) }
        return samples(out.readBytes())
    }

    /** Checks the format chunk (mono, 1000 Hz, 16 bit) and returns the data chunk's samples. */
    private fun samples(bytes: ByteArray): List<Int> {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var at = 12
        var formatSeen = false
        while (at + 8 <= bytes.size) {
            val id = String(bytes, at, 4, Charsets.US_ASCII)
            val size = b.getInt(at + 4)
            if (id == "fmt ") {
                assertEquals(1, b.getShort(at + 10).toInt())
                assertEquals(1000, b.getInt(at + 12))
                assertEquals(16, b.getShort(at + 22).toInt())
                formatSeen = true
            }
            if (id == "data") {
                assertTrue(formatSeen)
                assertEquals(bytes.size - at - 8, size)
                return List(size / 2) { b.getShort(at + 8 + it * 2).toInt() }
            }
            at += 8 + size + (size and 1)
        }
        throw AssertionError("no data chunk")
    }

    private fun assertNear(expected: List<Int>, actual: List<Int>) {
        assertEquals(expected.size, actual.size)
        expected.zip(actual).forEach { (e, a) -> assertEquals(e.toDouble(), a.toDouble(), 1.0) }
    }

    private fun assertExtractorsFreed() {
        assertTrue(K90GraphTape.opened.get() > 0)
        assertEquals(K90GraphTape.opened.get(), K90GraphTape.released.get())
    }

    private fun assertReleased(decoder: SpeechCoverageDecoder) {
        if (decoder is Changing) assertTrue(decoder.changed)
        assertEquals(1, decoder.released.get())
        assertExtractorsFreed()
    }
}
