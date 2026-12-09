package se.gendut.klipp

import android.media.AudioFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.PeakAccumulator
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The alpha.15 review's F16: the waveform read every decoder output that wasn't float as 16-bit – 24-bit packed and
 * 32-bit integer PCM came out as noise (and so did the level-rise beat finder that reads it).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PeakPcmTest {
    private fun peak(bytes: ByteBuffer, size: Int, enc: Int): Float =
        PeakAccumulator(48000, 1, 1_000_000, perSecond = 10).apply { addPcm(0, bytes, size, enc) }.result().maxOrNull() ?: 0f

    @Test fun twentyFourAndThirtyTwoBitArePeaksOfTheirOwnScale() {
        // 100 frames of mono at 0.3 of full scale (half scale reads the same top byte as 16-bit would: no test)
        val b24 = ByteBuffer.allocate(300).order(ByteOrder.LITTLE_ENDIAN)
        repeat(100) { val v = 2_516_582; b24.put((v and 0xff).toByte()); b24.put((v shr 8 and 0xff).toByte()); b24.put((v shr 16).toByte()) }
        b24.flip()
        assertEquals(0.3f, peak(b24, 300, AudioFormat.ENCODING_PCM_24BIT_PACKED), 1e-3f)
        val b32 = ByteBuffer.allocate(400).order(ByteOrder.LITTLE_ENDIAN)
        repeat(100) { b32.putInt(644_245_094) }
        b32.flip()
        assertEquals(0.3f, peak(b32, 400, AudioFormat.ENCODING_PCM_32BIT), 1e-3f)
        val b16 = ByteBuffer.allocate(200).order(ByteOrder.LITTLE_ENDIAN)
        repeat(100) { b16.putShort(16384) }
        b16.flip()
        assertEquals(0.5f, peak(b16, 200, AudioFormat.ENCODING_PCM_16BIT), 1e-3f)
    }
}
