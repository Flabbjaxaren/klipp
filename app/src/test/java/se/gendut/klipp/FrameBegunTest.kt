package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/** The timecode says the frame on screen, also where the player's whole milliseconds fall a hair before it. */
class FrameBegunTest {
    @Test fun everyFrameInWholeMilliseconds() {
        for (fps in listOf(23.976, 24.0, 25.0, 29.97, 30.0, 50.0, 59.94, 60.0, 120.0)) for (k in listOf(0, 1, 2, 7, 2349, 2350, 2351, 100_001)) {
            val ms = Math.round(k / fps * 1000) / 1000.0
            assertEquals("$fps fps, frame $k at $ms s", k, frameBegun(ms, fps))
        }
    }

    @Test fun theMiddleOfAFrameIsThatFrame() {
        assertEquals(2349, frameBegun(2349.5 / 30, 30.0))
        assertEquals(2349, frameBegun(2349.9 / 30, 30.0))
        assertEquals(0, frameBegun(-1.0, 30.0))
    }

    @Test fun halfSecondsAreSaid() {
        assertEquals("2", shortSeconds(2.0))
        assertEquals("1.5", shortSeconds(1.5).replace(',', '.'))
    }
}
