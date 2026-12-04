package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test
import se.gendut.klipp.engine.ZoomPreset

/** F41: choosing a zoom again – or the other one – stands on the clip's own scale, never on the last zoom's top. */
class ZoomPresetTest {
    private fun apply(keys: List<Double>, static: Double, zoomIn: Boolean): List<Double> =
        ZoomPreset.keys(ZoomPreset.base(keys, static), zoomIn).toList()

    @Test fun repeatedZoomsDoNotAddUp() {
        for (own in listOf(100.0, 133.3)) {
            var keys = emptyList<Double>()
            for (zoomIn in listOf(false, false, true, false, true, true)) {
                keys = apply(keys, own, zoomIn)
                assertEquals("from $own", own, minOf(keys[0], keys[1]), 1e-9)
                assertEquals(own * ZoomPreset.FACTOR, maxOf(keys[0], keys[1]), 1e-9)
            }
        }
    }

    @Test fun anyOtherCurveStandsOnItsFirstKey() {
        assertEquals(80.0, ZoomPreset.base(listOf(80.0, 200.0), 100.0), 1e-9)
        assertEquals(90.0, ZoomPreset.base(listOf(90.0, 95.0, 110.0), 100.0), 1e-9)
        assertEquals(100.0, ZoomPreset.base(emptyList(), 100.0), 1e-9)
    }
}
