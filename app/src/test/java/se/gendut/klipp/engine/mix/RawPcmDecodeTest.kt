package se.gendut.klipp.engine.mix

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.PcmSamples
import java.nio.ByteBuffer

/**
 * Uncompressed audio through the device's decoder: the bytes are read in the input's encoding, also when the decoder's
 * output format says another (a OnePlus 7 Pro, Android 11: a 1 s 48 kHz stereo 24-bit WAV came out as 72000 frames,
 * a pulse L 1000 R 30000 at 0.5 s as L 45001 R 1500 at 0.001953 s – and the export reported success).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RawPcmDecodeTest {
    companion object {
        const val RATE = 48_000
        const val CH = 2
        const val CHUNK = 4_800
        const val PULSE = 24_000
    }

    /** One second of 24-bit packed stereo (or [bytes] per sample, [bigEndian]), silent but for frame [PULSE]: L 1000, R 30000 (16-bit scale). */
    private fun pcm(bytes: Int, bigEndian: Boolean = false): ByteArray {
        val out = ByteArray(RATE * CH * bytes)
        fun put(frame: Int, c: Int, v16: Int) {
            val v = v16 shl ((bytes - 2) * 8)
            val at = (frame * CH + c) * bytes
            for (b in 0 until bytes) out[at + (if (bigEndian) bytes - 1 - b else b)] = (v shr (8 * b)).toByte()
        }
        put(PULSE, 0, 1000); put(PULSE, 1, 30000)
        return out
    }

    /** A WAV as Media3's extractor gives it: samples of [CHUNK] frames, every one a sync point. */
    private class Extractor(val data: ByteArray, val format: () -> MediaFormat, val frameBytes: Int, val extra: Int = 0) : AudioExtractor {
        var idx = 0
        val chunk = CHUNK * frameBytes
        override val trackCount get() = 1
        override fun format(track: Int): MediaFormat = format()
        override fun select(track: Int) {}
        override fun seekTo(us: Long) { idx = (us * RATE / 1_000_000 / CHUNK).toInt() }
        override fun readSample(buf: ByteBuffer): Int {
            val from = idx * chunk
            if (from >= data.size) return -1
            val n = minOf(chunk, data.size - from)
            buf.clear(); buf.put(data, from, n)
            repeat(extra) { buf.put(0) }
            return n + extra
        }
        override val sampleTime get() = idx * CHUNK * 1_000_000L / RATE
        override fun advance() { idx++ }
        override fun close() {}
    }

    /** A raw decoder that passes the bytes through ([convertTo16]: converts 24-bit to 16-bit) and says [said] as its output encoding. */
    private class Codec(val said: Int?, val convertTo16: Boolean = false) : AudioCodec {
        private val input = ByteBuffer.allocate(1 shl 16)
        private val queue = ArrayDeque<Triple<ByteArray, Long, Boolean>>()
        private var told = false
        private var current = ByteArray(0)
        override fun configure(format: MediaFormat) {}
        override fun start() {}
        override fun dequeueInput(timeoutUs: Long) = 0
        override fun inputBuffer(i: Int): ByteBuffer = input.also { it.clear() }
        override fun queueInput(i: Int, size: Int, timeUs: Long, end: Boolean) {
            var b = input.array().copyOf(size)
            if (convertTo16) b = ByteArray(size / 3 * 2).also { o -> for (k in 0 until size / 3) { o[2 * k] = b[3 * k + 1]; o[2 * k + 1] = b[3 * k + 2] } }
            queue += Triple(b, timeUs, end)
        }
        override fun dequeueOutput(info: MediaCodec.BufferInfo, timeoutUs: Long): Int {
            if (!told) { told = true; return MediaCodec.INFO_OUTPUT_FORMAT_CHANGED }
            val p = queue.removeFirstOrNull() ?: return MediaCodec.INFO_TRY_AGAIN_LATER
            current = p.first
            info.set(0, p.first.size, p.second, if (p.third) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
            return 0
        }
        override val outputFormat: MediaFormat get() = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, RATE, CH).apply { said?.let { setInteger(MediaFormat.KEY_PCM_ENCODING, it) } }
        override fun outputBuffer(i: Int): ByteBuffer = ByteBuffer.wrap(current)
        override fun releaseOutput(i: Int) {}
        override fun stop() {}
        override fun release() {}
    }

    private fun format(pcmEncoding: Int? = null, exo: Int? = null): () -> MediaFormat = {
        MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_RAW, RATE, CH).apply {
            pcmEncoding?.let { setInteger(MediaFormat.KEY_PCM_ENCODING, it) }
            exo?.let { setInteger(PcmSamples.KEY_EXO_PCM_ENCODING, it) }
        }
    }

    private fun decoder(data: ByteArray, f: () -> MediaFormat, frameBytes: Int, codec: Codec, extra: Int = 0) =
        MediaPcmDecoder({ Extractor(data, f, frameBytes, extra) }, { codec })

    /** Every frame decoded, in order (interleaved). */
    private fun all(d: PcmDecoder): FloatArray {
        val out = ArrayList<Float>()
        while (true) { val b = d.next() ?: break; assertEquals(CH, b.channels); assertEquals(RATE, b.rate); b.samples.forEach { out += it } }
        return out.toFloatArray()
    }

    private fun assertPulseOnly(s: FloatArray, at: Int) {
        assertEquals("frames", RATE, s.size / CH)
        assertEquals(1000 / 32768f, s[at * CH], 1e-6f)
        assertEquals(30000 / 32768f, s[at * CH + 1], 1e-6f)
        for (k in s.indices) if (k / CH != at) assertEquals("sample $k", 0f, s[k], 0f)
    }

    @Test fun packed24BitIsReadAs24BitWhenTheDecoderSays16() {
        val d = decoder(pcm(3), format(AudioFormat.ENCODING_PCM_24BIT_PACKED), 6, Codec(said = AudioFormat.ENCODING_PCM_16BIT))
        assertPulseOnly(all(d), PULSE)
        d.close()
    }

    @Test fun packed24BitAlsoWhenTheDecoderSaysNothing() {
        val d = decoder(pcm(3), format(exo = AudioFormat.ENCODING_PCM_24BIT_PACKED), 6, Codec(said = null))
        assertPulseOnly(all(d), PULSE)
        d.close()
    }

    @Test fun sixteenBitStaysAsItWas() {
        val d = decoder(pcm(2), format(AudioFormat.ENCODING_PCM_16BIT), 4, Codec(said = AudioFormat.ENCODING_PCM_16BIT))
        assertPulseOnly(all(d), PULSE)
        d.close()
    }

    @Test fun aDecoderThatReallyConvertsIsReadAsItSays() {
        val d = decoder(pcm(3), format(AudioFormat.ENCODING_PCM_24BIT_PACKED), 6, Codec(said = AudioFormat.ENCODING_PCM_16BIT, convertTo16 = true))
        assertPulseOnly(all(d), PULSE)
        d.close()
    }

    @Test fun bigEndianByMedia3sOwnKey() {
        for ((bytes, exo) in listOf(2 to 0x10000000, 3 to 0x50000000, 4 to 0x60000000)) {
            val d = decoder(pcm(bytes, bigEndian = true), format(exo = exo), bytes * CH, Codec(said = AudioFormat.ENCODING_PCM_16BIT))
            assertPulseOnly(all(d), PULSE)
            d.close()
        }
    }

    @Test fun anEncodingThatCantBeReadFailsInsteadOfPlayingNoise() {
        try { decoder(pcm(2), format(exo = 0x7fff0000), 4, Codec(said = null)); fail("made") } catch (e: java.io.IOException) {}
        assertNull(PcmSamples.rawOf(format(exo = 0x7fff0000)()))
    }

    @Test fun bytesThatArentWholeFramesFail() {
        val d = decoder(pcm(3), format(AudioFormat.ENCODING_PCM_24BIT_PACKED), 6, Codec(said = AudioFormat.ENCODING_PCM_16BIT), extra = 1)
        try { all(d); fail("decoded") } catch (e: java.io.IOException) { assertTrue(e.message!!.contains("whole frames")) }
        d.close()
    }

    /** A clip from 0.5 s: seeking still lands, and its first frame is the pulse (24-bit, the decoder saying 16). */
    @Test fun aClipFromInsideTheFileStartsAtItsFrame() {
        val d = decoder(pcm(3), format(AudioFormat.ENCODING_PCM_24BIT_PACKED), 6, Codec(said = AudioFormat.ENCODING_PCM_16BIT))
        val src = ClipAudioSource(d, PULSE * 1_000_000L / RATE, 1.0, emptyList(), TrackFormat(RATE, CH), 1000)
        val out = FloatArray(1000 * CH)
        src.read(0, 1000, out)
        assertEquals(1000 / 32768f, out[0], 1e-6f)
        assertEquals(30000 / 32768f, out[1], 1e-6f)
        for (k in 2 until out.size) assertEquals("sample $k", 0f, out[k], 0f)
        src.close()
    }

    /** Whose numbering a file's audio streams follow (Dmulti.mov: Android lists one of two PCM streams, Media3 both). */
    @Test fun streamsAreNumberedByTheExtractorThatReadsMore() {
        assertEquals(true, AudioStreams.numberedByPlayer(1, 2))
        assertEquals(false, AudioStreams.numberedByPlayer(2, 2))
        assertEquals(false, AudioStreams.numberedByPlayer(3, 2))
        assertEquals(true, AudioStreams.numberedByPlayer(null, 2))
        assertEquals(false, AudioStreams.numberedByPlayer(2, null))
        assertNull(AudioStreams.numberedByPlayer(null, null))
    }
}
