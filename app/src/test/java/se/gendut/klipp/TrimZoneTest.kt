package se.gendut.klipp

import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TrimZoneTest {
    @Test fun theMiddleIsAlwaysLeftForMoving() {
        for (w in 1..200) for (most in listOf(12, 18, 24)) {
            val z = TrimZone.inside(w.dp, most.dp).value
            assertTrue("$w $most", z == 0f || (z in 6f..most.toFloat() && w - 2 * z >= 32f))
        }
        assertEquals(0f, TrimZone.inside(43.dp, 18.dp).value, 0f)
        assertEquals(6f, TrimZone.inside(44.dp, 18.dp).value, 0f)
        assertEquals(18f, TrimZone.inside(68.dp, 18.dp).value, 0f)
    }
}
