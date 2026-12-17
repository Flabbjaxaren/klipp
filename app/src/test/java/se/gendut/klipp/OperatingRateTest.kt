package se.gendut.klipp

import androidx.media3.transformer.DefaultEncoderFactory
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The export encoders' operating rate (DefaultEncoderFactory.klippOperatingRate, vendored): "as fast as possible"
 * becomes the fastest rate the encoder lists for the size. The phone's HEVC encoder given Integer.MAX_VALUE or 1000
 * never found its bitrate again after a black stretch (0.1–1 of 7 Mbit/s for the rest of the film); at 240 or 480 it
 * did at once – measured on the OnePlus (test 509).
 */
class OperatingRateTest {
    @Test fun asFastAsPossibleBecomesTheListedRate() {
        assertEquals(480, DefaultEncoderFactory.klippOperatingRate(Int.MAX_VALUE, 480.0, 30))
        assertEquals(480, DefaultEncoderFactory.klippOperatingRate(1000, 480.0, 30))
        assertEquals(120, DefaultEncoderFactory.klippOperatingRate(Int.MAX_VALUE, 120.5, 60))
    }

    @Test fun aRealRateIsKept() {
        assertEquals(30, DefaultEncoderFactory.klippOperatingRate(30, 480.0, 30))
        assertEquals(240, DefaultEncoderFactory.klippOperatingRate(240, 480.0, 30))
    }

    @Test fun neverBelowTheFilmsRate() {
        assertEquals(60, DefaultEncoderFactory.klippOperatingRate(Int.MAX_VALUE, 30.0, 60))
    }

    @Test fun unknownListLeavesItAlone() {
        assertEquals(Int.MAX_VALUE, DefaultEncoderFactory.klippOperatingRate(Int.MAX_VALUE, Double.NaN, 30))
        assertEquals(1000, DefaultEncoderFactory.klippOperatingRate(1000, 0.0, 30))
    }
}
