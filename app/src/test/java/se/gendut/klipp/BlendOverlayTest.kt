package se.gendut.klipp

import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.StaticOverlaySettings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.BlendOverlay

/**
 * A layer with a blend mode keeps its placement in the compositor (export, pre-render): OverlaySettings' getters are
 * Java default methods, which Kotlin's `by` delegation didn't forward – the blended layer came out at full size in the
 * middle, fully opaque.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@androidx.annotation.OptIn(UnstableApi::class)
class BlendOverlayTest {
    @Test fun aBlendedLayerKeepsItsPositionScaleRotationAndOpacity() {
        val base = StaticOverlaySettings.Builder().setAlphaScale(0.6f).setOverlayFrameAnchor(0.1f, -0.2f)
            .setBackgroundFrameAnchor(0.5f, 0.6f).setScale(0.4f, 0.4f).setRotationDegrees(12f).build()
        val b = BlendOverlay(base, 2)
        assertEquals(2, b.blendMode)
        assertEquals(0.6f, b.alphaScale, 0f)
        assertEquals(0.4f, b.scale.first, 0f); assertEquals(0.4f, b.scale.second, 0f)
        assertEquals(0.5f, b.backgroundFrameAnchor.first, 0f); assertEquals(0.6f, b.backgroundFrameAnchor.second, 0f)
        assertEquals(0.1f, b.overlayFrameAnchor.first, 0f); assertEquals(-0.2f, b.overlayFrameAnchor.second, 0f)
        assertEquals(12f, b.rotationDegrees, 0f)
        assertEquals(base.hdrLuminanceMultiplier, b.hdrLuminanceMultiplier, 0f)
    }
}
