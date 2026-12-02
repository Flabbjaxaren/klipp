package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class MatteTest {
    @Test fun aWiderShapeLeavesBarsAtTheTopAndBottomANarrowerOneAtTheSides() {
        val (kx, ky) = Matte(2.39f).keep(5.0, 16f / 9f)
        assertEquals(1f, kx, 1e-4f); assertEquals((16f / 9f) / 2.39f, ky, 1e-4f)
        val (nx, ny) = Matte(1.85f).keep(null, 2.39f)
        assertEquals(1.85f / 2.39f, nx, 1e-4f); assertEquals(1f, ny, 1e-4f)
    }

    @Test fun theRevealOpensSmoothlyFromThePlayhead() {
        val m = Matte(2.39f, Matte.OPEN, at = 10.0, dur = 2.0)
        val full = (16f / 9f) / 2.39f
        assertEquals(full, m.keep(9.0, 16f / 9f).second, 1e-4f)
        assertEquals((1f + full) / 2f, m.keep(11.0, 16f / 9f).second, 1e-4f)
        assertEquals(1f, m.keep(12.5, 16f / 9f).second, 1e-4f)
        val close = Matte(2.39f, Matte.CLOSE, at = 10.0, dur = 2.0)
        assertEquals(1f, close.keep(9.0, 16f / 9f).second, 1e-4f)
        assertEquals(full, close.keep(12.0, 16f / 9f).second, 1e-4f)
    }

    @Test fun itIsSavedAndReadBackAndNonsenseIsNone() {
        val m = Matte(2.76f, Matte.CLOSE, 3.5, 5.0)
        assertEquals(m, Matte.fromJson(m.toJson()))
        assertNull(Matte.fromJson(org.json.JSONObject().put("aspect", 0.0)))
        assertNull(Matte.fromJson(null))
        ProjectMatte.load(m.toJson()); assertEquals(m, ProjectMatte.value)
        ProjectMatte.load(null); assertNull(ProjectMatte.value)
    }
}
