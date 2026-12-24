package se.gendut.klipp

import androidx.media3.common.PlaybackException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.CodecLoss

/** F0928 (S21 Ultra): a codec the phone takes back is tried again a few times, a file that can't be decoded is told. */
class CodecLossTest {
    private val failed = PlaybackException.ERROR_CODE_DECODING_FAILED
    private val init = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED

    @Test fun aTakenCodecIsToldFromAFileThatCannotBeDecoded() {
        val t = 1_000_000L
        assertFalse(CodecLoss.seen(failed, emptyList(), t))
        assertFalse(CodecLoss.seen(failed, listOf(-1010), t))
        assertFalse(CodecLoss.seen(init, emptyList(), t))
        // 0xffffffe0, as the S21 Ultra said it
        assertTrue(CodecLoss.seen(failed, listOf(0xffffffe0.toInt()), t))
        // the next decoder's failed start belongs to it, one long after doesn't
        assertTrue(CodecLoss.seen(init, emptyList(), t + 1_000))
        assertTrue(CodecLoss.seen(init, emptyList(), t + 4_999))
        assertFalse(CodecLoss.seen(init, emptyList(), t + 5_000))
        assertFalse(CodecLoss.seen(failed, emptyList(), t + 1_000))
        assertTrue(CodecLoss.seen(PlaybackException.ERROR_CODE_DECODING_RESOURCES_RECLAIMED, emptyList(), t + 60_000))
    }

    @Test fun theTriesEnd() {
        val r = CodecLoss.Retry()
        val first = r.next()!!
        assertTrue(r.next()!! > first)
        assertNull(r.next())
        r.reset()
        assertEquals(first, r.next())
    }

    @Test fun aLayerWaitsForItsCodecAndGivesUpInTheEnd() {
        val f = LayerFault()
        var now = 1_000L
        repeat(2) {
            f.codecLost(0, now)
            assertTrue(f.awaitsCodec(now))
            now += 1_000
            assertFalse(f.awaitsCodec(now))
            assertEquals(LayerFault.Action.RETRY, f.poll(0, true, now))
        }
        f.codecLost(0, now)
        assertFalse(f.awaitsCodec(now))
        assertEquals(LayerFault.Action.STOP, f.poll(0, true, now))
        // another item, or a new start, has its own tries
        f.codecLost(1, now)
        assertTrue(f.awaitsCodec(now))
        f.reset()
        assertFalse(f.awaitsCodec(now))
        assertEquals(LayerFault.Action.RETRY, f.poll(0, true, now))
    }

    @Test fun onlyALayerWithNothingNearLetsGoOfItsDecoder() {
        assertTrue(LayerRest.rests(true, null))
        assertTrue(LayerRest.rests(true, LayerRest.NEAR_S + 0.1))
        assertFalse(LayerRest.rests(true, LayerRest.NEAR_S))
        // codecs to spare: it waits ready as before
        assertFalse(LayerRest.rests(false, null))
        assertFalse(LayerRest.rests(false, 60.0))
    }
}
