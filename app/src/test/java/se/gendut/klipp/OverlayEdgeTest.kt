package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Overlay
import se.gendut.klipp.engine.OverlayItem
import se.gendut.klipp.engine.TimeBase
import se.gendut.klipp.engine.TimedOverlay

/** A caption is on exactly its own frames in the export: its last word was still there on the first frame after it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OverlayEdgeTest {
    @Test fun aCaptionIsOnItsOwnFramesOnly() {
        for (fps in listOf(24000 / 1001.0, 24.0, 25.0, 30000 / 1001.0, 30.0, 50.0, 60000 / 1001.0, 60.0, 120.0)) for ((a, b) in listOf(2343 to 2404, 1 to 2, 7 to 100, 100_000 to 100_007)) {
            val o = TimedOverlay(listOf(OverlayItem(a / fps, b / fps, Overlay.Caption("sätta"))), true, 64, 36, TimeBase(b / fps + 1))
            // (whole microseconds, cut and rounded: both occur)
            for (k in listOf(a - 1, a, b - 1, b, b + 1)) for (us in listOf((k / fps * 1e6).toLong(), Math.round(k / fps * 1e6)))
                assertEquals("$fps fps, frame $k of $a–$b", k in a until b, o.at(us / 1e6) != null)
        }
    }
}
