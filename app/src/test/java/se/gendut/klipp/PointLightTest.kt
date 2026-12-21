package se.gendut.klipp

import org.junit.Assert.*
import org.junit.Test
import se.gendut.klipp.engine.Film
import se.gendut.klipp.engine.FilmFx

class PointLightTest {
    @Test fun smallLightsNeverExceedSelectedGain() {
        val raw = FloatArray(256 * 4 * 3) { 0.1f }
        raw[0] = 8f
        val mx = FilmFx.boostRef(raw, 256, 4)
        assertTrue(mx in 2.0..2.2)
        FilmFx.boost(raw, Film(boostEv = 1f, protectEv = 2f), mx)
        assertEquals(16f, raw[0], 0.0001f)
        assertEquals(0.1f, raw[1], 0f)
    }

    @Test fun gainIsMonotoneAndBoundedAcrossReference() {
        for (range in listOf(0f, .3f, 1f)) {
            val raw = FloatArray(1001) { it / 100f }
            FilmFx.boost(raw, Film(boostEv = 2f, protectEv = 2f, boostRange = range), 1.0)
            for ((i, x) in raw.withIndex()) {
                assertTrue(x in i / 100f..(4f * i / 100f + .00001f))
                if (i > 0) assertTrue(x >= raw[i - 1])
                if (i <= 73) assertEquals(i / 100f, x, 0f)
            }
            assertEquals(4f, raw[100], 0f)
        }
    }
}
