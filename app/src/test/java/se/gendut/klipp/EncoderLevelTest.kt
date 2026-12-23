package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.EncoderLevel

/** The older codec layer wants a level with a profile (the trial's journalist, OnePlus 7 Pro on Android 11). */
class EncoderLevelTest {
    @Test fun onlyTheOlderLayerWithAProfileAndNoLevel() {
        assertTrue(EncoderLevel.needed("OMX.qcom.video.encoder.hevc", hasProfile = true, hasLevel = false))
        assertFalse(EncoderLevel.needed("OMX.qcom.video.encoder.hevc", hasProfile = true, hasLevel = true))
        assertFalse(EncoderLevel.needed("OMX.qcom.video.encoder.hevc", hasProfile = false, hasLevel = false))
        assertFalse(EncoderLevel.needed("c2.qti.hevc.encoder", hasProfile = true, hasLevel = false))
    }

    @Test fun theHighestLevelOfThatProfile() {
        assertEquals(4096, EncoderLevel.highest(listOf(1 to 65536, 2 to 1024, 2 to 4096), 2))
        assertNull(EncoderLevel.highest(listOf(1 to 65536), 2))
    }
}
