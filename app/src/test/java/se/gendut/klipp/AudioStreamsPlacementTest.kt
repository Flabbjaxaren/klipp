package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import se.gendut.klipp.engine.AudioStreams
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A stand-in for audio stream k ≥ 1 keeps the file's times: a block of decoded sound lands at its own time, however
 * late the stream starts. The silence before a block used to be one write of at most 16 MiB (21.8 s of 8 channels at
 * 48 kHz), after which the block was written at once – a stream starting at 200 s began at 21.8 s, its first blocks
 * scattered as fragments – and a gap of an hour or more got no silence at all, shifting the whole stream earlier.
 */
class AudioStreamsPlacementTest {
    /** Counts what is written without keeping it, and where each write with sound in it starts. */
    private class Counting : OutputStream() {
        var count = 0L
        val sound = ArrayList<Long>()
        override fun write(b: Int) { if (b and 0xff != 0) sound += count; count++ }
        override fun write(b: ByteArray, off: Int, len: Int) {
            for (i in off until off + len) if (b[i].toInt() != 0) { sound += count; break }
            count += len
        }
    }

    /** A block of [frames] frames of sound (no zero byte in it). */
    private fun block(frames: Int, frameBytes: Int) = ByteArray(frames * frameBytes) { 0x11 }

    @Test fun aLateStreamsFirstBlockLandsAtItsTime() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(200_000_000L, 48_000, 16, block(1024, 16))
        assertEquals("the block's first byte", listOf(200L * 48_000 * 16), out.sound)
        assertEquals(9_600_000L + 1024, p.written)
    }

    @Test fun laterBlocksFollowWithoutFragmentsOrMoreSilence() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(200_000_000L, 48_000, 16, block(1024, 16))
        // the next block's time, rounded down as the decoder gives it
        p.put((9_600_000L + 1024) * 1_000_000 / 48_000, 48_000, 16, block(1024, 16))
        assertEquals(listOf(9_600_000L * 16, (9_600_000L + 1024) * 16), out.sound)
        assertEquals((9_600_000L + 2048) * 16, out.count)
        assertEquals(9_600_000L + 2048, p.written)
    }

    @Test fun aGapOfOverAnHourIsSilenceNotAShift() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(0, 8_000, 2, block(256, 2))
        p.put(3_700_000_000L, 8_000, 2, block(256, 2))
        assertEquals(listOf(0L, 3_700L * 8_000 * 2), out.sound)
        assertEquals(3_700L * 8_000 + 256, p.written)
    }

    @Test fun aStreamTooLateForAWavIsAnErrorBeforeAnythingIsWritten() {
        for (pts in listOf(6_000_000_000L, Long.MAX_VALUE / 2)) {
            val out = Counting()
            val p = AudioStreams.PcmPlacer(out)
            try {
                p.put(pts, 48_000, 16, block(1024, 16))
                fail("a block at $pts µs was written (at byte ${out.sound})")
            } catch (_: IllegalStateException) {}
            assertEquals("bytes written for a block at $pts µs", 0L, out.count)
            assertEquals(0L, p.written)
        }
    }

    @Test fun smallJitterAndOverlapAreWrittenStraightOnAsBefore() {
        val out = Counting()
        val p = AudioStreams.PcmPlacer(out)
        p.put(0, 48_000, 4, block(480, 4))
        // one frame later than where the last block ended: no silence
        p.put(481L * 1_000_000 / 48_000 + 1, 48_000, 4, block(480, 4))
        // a block that starts before the end of what is written (a priming overlap): straight after it
        p.put(0, 48_000, 4, block(480, 4))
        // a negative time (decoder priming): straight after it
        p.put(-21_333, 48_000, 4, block(480, 4))
        assertEquals(listOf(0L, 480L * 4, 960L * 4, 1440L * 4), out.sound)
        assertEquals(1920L, p.written)
    }

    @Test fun theHeaderSaysWhatWasWrittenAndRefusesWhatAWavCantHold() {
        val h = ByteBuffer.wrap(AudioStreams.PcmPlacer.wavHeader(48_000, 2, 1000)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(36 + 4000, h.getInt(4))
        assertEquals(2, h.getShort(22).toInt())
        assertEquals(48_000, h.getInt(24))
        assertEquals(4000, h.getInt(40))
        // 8 channels at 48 kHz for 100 minutes: more than the 32-bit sizes of a WAV can say
        val r = runCatching { AudioStreams.PcmPlacer.wavHeader(48_000, 8, 48_000L * 6000) }
        assertTrue("a header that wraps its sizes was made", r.exceptionOrNull() is IllegalStateException)
    }
}
