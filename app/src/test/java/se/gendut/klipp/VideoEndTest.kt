package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.videoEndUs

/** A single DNG is a video one frame long, not 0 s (the trial's colorist: two such clips were missing from the export). */
class VideoEndTest {
    @Test fun oneFrameHasALength() {
        assertEquals(41_708L, videoEndUs(0, 24000.0 / 1001))
        assertEquals(1_040_000L, videoEndUs(1_000_000, 25.0))
        assertEquals("no rate known", 40_000L, videoEndUs(0, 0.0))
    }
}
