package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.VideoStill

/**
 * The video-chain still's read: 16 bits over −1..2 (the freeze frames' range, A15-F23: wide enough for the colours a
 * file's YUV gives outside 0..1) as a high and a low byte (as the encode shader writes them).
 */
class VideoStillTest {
    /** What the shader writes for a value: (high byte, low byte). */
    private fun encode(v: Float): Pair<Byte, Byte> {
        val u = Math.floor(((v + 1.0) / 3.0).coerceIn(0.0, 1.0) * 65535.0 + 0.5).toInt()
        return (u / 256).toByte() to (u % 256).toByte()
    }

    @Test fun valuesBeyondBlackAndWhiteComeBackWithin16BitSteps() {
        val step = 3.0 / 65535
        for (v in listOf(-0.9f, -0.5f, -0.07f, 0f, 0.18f, 0.5f, 1f, 1.068f, 1.09f, 1.5f, 1.787f, 1.93f)) {
            val (hi, lo) = encode(v)
            assertEquals("$v", v.toDouble(), VideoStill.value(hi, lo).toDouble(), step / 2 + 1e-6)
        }
        // the ends of the range
        assertEquals(-1f, VideoStill.value(0, 0), 0f)
        assertEquals(2f, VideoStill.value(-1, -1), 0f)
    }
}
