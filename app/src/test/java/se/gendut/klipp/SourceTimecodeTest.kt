package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/** The source monitor's timecode: in the clip's own frame rate, lengths to the nearest frame. */
class SourceTimecodeTest {
    @Test fun onlyZeroHoursAreOmitted() {
        assertEquals("05:00:00", sourceLengthTc(300.0, 25.0))
        assertEquals("01:05:00:00", sourceLengthTc(3900.0, 25.0))
        assertEquals("01:00:00:00", sourceLengthTc(3599.999, 25.0))
    }

    @Test fun aClipCountsItsOwnFramesWhateverTheProjectsRate() {
        // 30 fps clip: one frame on is the next frame number (at 25 fps both read 02:00)
        assertEquals("00:00:02:00", formatTcAt(2.0, 30.0))
        assertEquals("00:00:02:01", formatTcAt(2.0 + 1 / 30.0, 30.0))
        // 29.97 counts 30 frames a second
        assertEquals("00:00:01:00", formatTcAt(30 / 29.97, 29.97))
        assertEquals("00:01:00:12", formatTcAt(60.5, 24.0))
    }

    @Test fun aLengthIsTheNearestWholeFrame() {
        // in 2.0, out 5.0 (the out frame included): 91 frames of a 30 fps clip = 3 s 1 frame – was shown as 03:00
        val len = (5.0 - 2.0) + 1 / 30.0
        assertEquals("00:00:03:01", formatTcAt(len, 30.0, nearest = true))
        // a hair under a whole frame still counts as that frame
        assertEquals("00:00:01:00", formatTcAt(0.99999999, 25.0, nearest = true))
    }
}
