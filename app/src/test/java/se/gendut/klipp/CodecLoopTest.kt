package se.gendut.klipp

import android.media.MediaCodec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.CodecLoop

/** A15-F19: the RAW develop's sound codecs run to their end – or stop with an error when the codec stops answering. */
class CodecLoopTest {
    /** A codec that never gives a buffer: the loop ends with an error, not after the develop has waited for good. */
    @Test(timeout = 15_000) fun aCodecThatGivesNothingStops() {
        var rounds = 0
        val e = runCatching {
            CodecLoop.run(
                // (as the real dequeue: it waits its timeout, here 1 ms, before saying "try again later")
                dequeueIn = { Thread.sleep(1); MediaCodec.INFO_TRY_AGAIN_LATER },
                input = { error("no input buffer was given") },
                dequeueOut = { rounds++; Thread.sleep(1); MediaCodec.INFO_TRY_AGAIN_LATER },
                output = { error("no output buffer was given") },
            )
        }.exceptionOrNull()
        assertTrue("an error: $e", e is IllegalStateException)
        assertTrue("$rounds rounds", rounds in 100..2_000)
    }

    /** A codec that is slow now and then (quiet rounds between its buffers) runs to its end. */
    @Test(timeout = 15_000) fun aSlowCodecRunsToItsEnd() {
        var queued = 0
        var round = 0
        var taken = 0
        CodecLoop.run(
            dequeueIn = { if (queued < 10) 0 else MediaCodec.INFO_TRY_AGAIN_LATER },
            input = { queued++; queued == 10 },
            // a buffer every 300 rounds, the format first
            dequeueOut = { round++; when { round == 1 -> MediaCodec.INFO_OUTPUT_FORMAT_CHANGED; round % 300 == 0 -> 1; else -> MediaCodec.INFO_TRY_AGAIN_LATER } },
            output = { taken++; taken == 8 },
        )
        assertEquals(10, queued)
        assertEquals(8, taken)
    }
}
