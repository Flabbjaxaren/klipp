package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A sound's waveform in the source monitor. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SourceWaveTest {
    @get:Rule val rule = createComposeRule()

    @Test fun quietSpeechIsSeenAndSilenceIsNot() {
        assertEquals(0f, waveHeight(0f), 0f)
        assertEquals(1f, waveHeight(1f), 1e-4f)
        assertTrue("−30 dB is over a third high", waveHeight(0.0316f) > 0.33f)
        assertTrue(waveHeight(0.003f) >= 0.03f)
    }

    @Test fun aTapScrubsToItsPlaceOnTheScrubBarsScale() {
        val sought = mutableListOf<Double>()
        rule.setContent {
            KlippTheme { Box(Modifier.size(340.dp, 200.dp).testTag("box")) { SourceWave(Uri.parse("file:///none.wav"), 10.0, { 0.0 }, null, null, { sought += it }) } }
        }
        rule.waitForIdle()
        // (20 dp in from each side, as the scrub bar: the middle is 5 s, the bar's left end 0 s)
        rule.onNodeWithTag("box").performTouchInput { down(center); up() }
        rule.waitForIdle()
        assertEquals(5.0, sought.last(), 0.05)
        rule.onNodeWithTag("box").performTouchInput { down(Offset(21.dp.toPx(), centerY)); up() }
        rule.waitForIdle()
        assertTrue(sought.last() < 0.1)
    }
}
