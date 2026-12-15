package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test

/** The Graph ruler's labels say the time the playhead's pill says at their tick – at 29.97 fps too. */
class ClipRulerTest {
    private val was = projectFps

    @After fun back() { projectFps = was }

    @Test fun aTimecodeSecondIsLabelledAsItsOwnFrameAt2997() {
        projectFps = 30000.0 / 1001.0
        // the ruler's tick for 2 s of timecode sits at 2.002 s (60 frames); its label and the pill there agree
        val tick = 2f * FPS / projectFps.toFloat()
        assertEquals("00:02", rulerLabel(tick, 2f))
        assertEquals("00:02:00", shortTc(snapFrame(tick)))
        // (to the nearest frame: a time a hair before its frame still names it)
        assertEquals("00:02", rulerLabel(tick - 1e-5f, 2f))
        assertEquals("00:01:15", rulerLabel(1.5f * FPS / projectFps.toFloat(), 0.5f))
    }

    @Test fun at25TheyAreWholeSeconds() {
        projectFps = 25.0
        assertEquals("00:02", rulerLabel(2f, 2f))
        assertEquals("00:00:12", rulerLabel(0.48f, 0.2f))
    }
}
