package se.gendut.klipp.engine

import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class StorageUseTest {
    private fun use(gb: Double) = StorageUse.Use((gb * 0.5e9).toLong(), (gb * 0.25e9).toLong(), (gb * 0.25e9).toLong(), 0, 0, 0)

    @Test fun theWarningComesOnlyOverTheLimitAndNeverWhenOff() {
        assertNull(StorageUse.warning(20, use(19.0)))
        val w = StorageUse.warning(20, use(21.0))!!
        assertTrue(w, w.contains("21,0") && w.contains("20 GB"))
        assertNull("off", StorageUse.warning(0, use(500.0)))
    }
}
