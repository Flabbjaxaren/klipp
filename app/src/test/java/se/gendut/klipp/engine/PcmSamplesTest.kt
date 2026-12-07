package se.gendut.klipp.engine

import android.media.AudioFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** F103/F117: every integer encoding read at its own width (they were all read as 16-bit). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PcmSamplesTest {
    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    @Test fun eachEncodingAtItsOwnWidth() {
        // half scale, negative quarter scale, in every encoding
        val want = floatArrayOf(0.5f, -0.25f)
        le(4).apply { putShort(16384); putShort(-8192); flip() }.let { assertArrayEquals(want, PcmSamples.floats(it, 4, AudioFormat.ENCODING_PCM_16BIT), 1e-6f) }
        le(6).apply { put(0); put(0); put(0x40); put(0); put(0); put(0xE0.toByte()); flip() }
            .let { assertArrayEquals(want, PcmSamples.floats(it, 6, AudioFormat.ENCODING_PCM_24BIT_PACKED), 1e-6f) }
        le(8).apply { putInt(0x40000000); putInt(-0x20000000); flip() }.let { assertArrayEquals(want, PcmSamples.floats(it, 8, AudioFormat.ENCODING_PCM_32BIT), 1e-6f) }
        le(8).apply { putFloat(0.5f); putFloat(-0.25f); flip() }.let { assertArrayEquals(want, PcmSamples.floats(it, 8, AudioFormat.ENCODING_PCM_FLOAT), 1e-6f) }
        le(2).apply { put(192.toByte()); put(96); flip() }.let { assertArrayEquals(want, PcmSamples.floats(it, 2, AudioFormat.ENCODING_PCM_8BIT), 1e-6f) }
        // big-endian 24-bit (a WAV is little, an AIFF big)
        ByteBuffer.allocate(3).order(ByteOrder.BIG_ENDIAN).apply { put(0x40); put(0); put(0); flip() }
            .let { assertArrayEquals(floatArrayOf(0.5f), PcmSamples.floats(it, 3, AudioFormat.ENCODING_PCM_24BIT_PACKED), 1e-6f) }
        // the old reading of 32-bit as 16-bit: two samples of nonsense per sample
        assertEquals(4, PcmSamples.bytesPer(AudioFormat.ENCODING_PCM_32BIT))
        assertEquals(3, PcmSamples.bytesPer(AudioFormat.ENCODING_PCM_24BIT_PACKED))
    }

    /** F117: the DNG import's WAV in 24-bit (and the rest) as 16-bit samples, not its bytes read two at a time. */
    @Test fun aDngSequencesWavInAnyDepth() {
        val b24 = byteArrayOf(0, 0, 0x40, 0, 0, 0xE0.toByte())
        assertArrayEquals(shortArrayOf(16384, -8192), toShorts(b24, AudioFormat.ENCODING_PCM_24BIT_PACKED))
        val b16 = byteArrayOf(0, 0x40, 0, 0xE0.toByte())
        assertArrayEquals(shortArrayOf(16384, -8192), toShorts(b16, AudioFormat.ENCODING_PCM_16BIT))
        val f = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putFloat(1.5f).putFloat(-0.25f).array()
        assertArrayEquals("clipped, not wrapped", shortArrayOf(32767, -8192), toShorts(f, AudioFormat.ENCODING_PCM_FLOAT))
        assertEquals(null, toShorts(b16, 12345))
    }

    @Test fun monoOfThePickedChannels() {
        val st = floatArrayOf(1f, 0f, 0.2f, 0.4f, 0f, 1f, 0.6f, 0.2f)
        assertArrayEquals(floatArrayOf(0.4f, 0.45f), PcmSamples.mono(st, 4), 1e-6f)
        assertArrayEquals(floatArrayOf(0.3f, 0.4f), PcmSamples.mono(st, 4, listOf(2, 3)), 1e-6f)
        assertArrayEquals(floatArrayOf(1f, 0f), PcmSamples.mono(st, 4, listOf(0)), 1e-6f)
        // a pick past the last channel reads the last
        assertArrayEquals(floatArrayOf(0.4f, 0.2f), PcmSamples.mono(st, 4, listOf(9)), 1e-6f)
    }

    /** F121: beats are in source time – a clip moved or trimmed gets them where its sound now plays; another file none. */
    @Test fun beatsFollowTheClipAsItIsWhenTheyLand() {
        val was = ClipSnap(7, 3, "c", 10.0, 4.0, 2.0, 1.0, null)
        val found = listOf(2.5, 3.0, 5.5, 6.5)
        assertEquals(listOf(10.5, 11.0, 13.5), beatTimes(found, was))
        // moved to 20 s and its In trimmed by 1 s: the same sound, later on the timeline
        val moved = was.copy(start = 20.0, sourceIn = 3.0, duration = 3.0)
        assertEquals(listOf(20.0, 22.5), beatTimes(found, moved))
        val f = android.net.Uri.parse("file:///m/3.mp4")
        assertEquals(true, beatsStillFit(was, f, moved, f))
        assertEquals(false, beatsStillFit(was, f, null, f))
        assertEquals(false, beatsStillFit(was, f, was.copy(item = 4), f))
        assertEquals(false, beatsStillFit(was, f, was.copy(audioStream = 1), f))
        assertEquals(false, beatsStillFit(was, f, was.copy(sourceChannels = listOf(2)), f))
        assertEquals(emptyList<Double>(), beatTimes(found, was.copy(reverse = true)))
    }
}
