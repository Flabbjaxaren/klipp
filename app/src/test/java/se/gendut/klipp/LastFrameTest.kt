package se.gendut.klipp

import androidx.media3.common.C
import androidx.media3.transformer.KlippLastFrame
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** One lost picture is let through only when it is the last one (the trial's two Samsungs). */
class LastFrameTest {
    @Test fun onlyTheVeryLastFrameMayBeMissing() {
        assertTrue(KlippLastFrame.isOnlyLoss(127, 126, 4_166_667, 4_200_000))
        assertFalse("one from the middle", KlippLastFrame.isOnlyLoss(127, 126, 4_200_000, 4_200_000))
        assertFalse("two", KlippLastFrame.isOnlyLoss(127, 125, 4_133_333, 4_200_000))
        assertFalse("nothing written", KlippLastFrame.isOnlyLoss(1, 0, C.TIME_UNSET, 0))
    }
}
