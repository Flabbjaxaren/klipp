package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.CompositionBuilder

/**
 * Playback takes a manual crop's or mask's keyframes at the slot a frame is shown on, as the export does – not at the
 * camera frame's own time, up to half a slot away: a keyframe that closes a crop showed a sliver on its own frame.
 */
class PreviewSlotTest {
    private fun slot(tS: Double, firstUs: Long = Long.MIN_VALUE) = CompositionBuilder.previewSlotUs(Math.round(tS * 1e6), firstUs, 30.0)

    @Test fun aFrameIsTakenAtTheSlotNearestIt() {
        // the slot at 2.8 s (84 / 30): a frame a millisecond before it, and up to half a slot after
        assertEquals(2_800_000L, slot(2.799))
        assertEquals(2_800_000L, slot(2.790))
        assertEquals(2_800_000L, slot(2.816))
        // past half a slot (and the read-ahead): the next one
        assertEquals(2_833_333L, slot(2.819))
    }

    @Test fun notBeforeTheSegmentsFirstSlot() {
        val first = CompositionBuilder.previewSlotUs(1_010_000L, Long.MIN_VALUE, 30.0, first = true)
        assertEquals(1_033_333L, first)
        assertEquals(1_033_333L, slot(1.012, first))
    }
}
