package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import se.gendut.klipp.engine.RawMeter
import java.nio.ShortBuffer
import kotlin.math.pow

/** Auto exposure of a RAW frame: the green sites' average brought to 18 % grey, in one-third stops. */
class RawMeterTest {
    private val black = listOf(64.0, 64.0, 64.0, 64.0)
    private val white = 1023.0

    /** A frame where a site has the value [at] gives it (row, column). */
    private fun frame(width: Int = 32, rows: Int = 32, at: (Int, Int) -> Int): ShortBuffer =
        ShortBuffer.wrap(ShortArray(width * rows) { at(it / width, it % width).toShort() })

    /** A sensor value that is [part] of the way from black to white. */
    private fun level(part: Double) = (64 + part * (white - 64)).toInt()

    @Test fun aDarkerFrameGetsAHigherEi() {
        // EI = 25 / average
        assertEquals(100, RawMeter.ei(frame { _, _ -> level(0.25) }, 32, 32, "RGGB", black, white))
        assertEquals(800, RawMeter.ei(frame { _, _ -> level(1.0 / 32) }, 32, 32, "RGGB", black, white))
        assertEquals(1600, RawMeter.ei(frame { _, _ -> level(1.0 / 64) }, 32, 32, "RGGB", black, white))
    }

    @Test fun theEiStaysWithinWhatTheCurvesHold() {
        assertEquals(100, RawMeter.ei(frame { _, _ -> 1023 }, 32, 32, "RGGB", black, white))
        assertEquals(3200, RawMeter.ei(frame { _, _ -> 0 }, 32, 32, "RGGB", black, white))
    }

    @Test fun onlyGreenIsMeasuredWhateverTheSensorsPattern() {
        for (pattern in listOf("RGGB", "BGGR", "GRBG", "GBRG")) {
            val f = frame { y, x -> if (pattern[(y and 1) * 2 + (x and 1)] == 'G') level(1.0 / 32) else 1023 }
            assertEquals(pattern, 800, RawMeter.ei(f, 32, 32, pattern, black, white))
        }
    }

    @Test fun theBlackLevelIsTheGreenSitesOwn() {
        val own = listOf(0.0, 64.0, 0.0, 0.0)
        assertEquals(800, RawMeter.ei(frame { _, _ -> level(1.0 / 32) }, 32, 32, "RGGB", own, white))
    }

    @Test fun rowsBelowThePictureAreNotMeasured() {
        val f = frame { y, _ -> if (y < 16) level(1.0 / 32) else 0 }
        assertEquals(800, RawMeter.ei(f, 32, 16, "RGGB", black, white))
    }

    @Test fun theAverageIsInStops() {
        // half the picture two stops brighter than the other half: one stop between them
        val f = frame { y, _ -> level(if (y < 16) 2.0.pow(-4) else 2.0.pow(-6)) }
        assertEquals(800, RawMeter.ei(f, 32, 32, "RGGB", black, white))
    }

    @Test fun valuesAboveTheSignedRangeAreReadAsTheyAre() {
        // a 16-bit sensor: 40000 is negative as a Short
        assertEquals(100, RawMeter.ei(frame { _, _ -> 40000 }, 32, 32, "RGGB", List(4) { 0.0 }, 65535.0))
    }

    @Test fun aFrameWithoutPictureHasNoExposure() {
        assertNull(RawMeter.ei(frame { _, _ -> 500 }, 32, 0, "RGGB", black, white))
    }
}
