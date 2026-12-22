package se.gendut.klipp

import androidx.media3.transformer.CompositionPlayer
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** Test 590 (the vendored CompositionPlayer): a pause during scrubbing mode holds when the mode is turned off. */
@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class ScrubPauseTest {
    private fun player() = CompositionPlayer.Builder(ApplicationProvider.getApplicationContext<android.content.Context>()).build()

    /** A drag begun while playing: the mode came on a moment before the pause, and the film ran on after the drag. */
    @Test fun aPauseDuringScrubbingHolds() {
        val p = player()
        p.playWhenReady = true
        p.isScrubbingModeEnabled = true
        p.playWhenReady = false
        p.isScrubbingModeEnabled = false
        assertFalse(p.playWhenReady)
        p.release()
    }

    /** Without a pause Media3's own rule stands: playing before the mode, playing after it. */
    @Test fun withoutAPauseItPlaysOn() {
        val p = player()
        p.playWhenReady = true
        p.isScrubbingModeEnabled = true
        p.isScrubbingModeEnabled = false
        assertTrue(p.playWhenReady)
        p.release()
    }
}
