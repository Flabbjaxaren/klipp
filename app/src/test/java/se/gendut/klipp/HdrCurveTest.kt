package se.gendut.klipp

import android.net.Uri
import androidx.media3.transformer.Composition
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HdrCurveTest {
    private val source = Uri.parse("file:///media/curve.mp4")
    private val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
    @Test fun previousHdrConversionsCannotSupplyTheCurrentPreview() {
        val current = Proxies.sig(1080, 1, 10, true, gl)
        val file = File("preview.mp4")
        try {
            for (legacy in listOf("", "-hlgPQ1", "-hlgMonitor1", "-hlgPQ1-hlgMonitor1")) {
                Proxies.putReadyForTest(source, file, "1080-1-10h~glc1$legacy", gl)
                assertFalse(Proxies.hasProxy(source))
                assertEquals(source, Proxies.videoUri(source))
            }
            Proxies.putReadyForTest(source, file, current, gl)
            assertTrue(Proxies.hasProxy(source))
            Proxies.putReadyForTest(source, file, "1080-1-8h")
            assertTrue(Proxies.hasProxy(source))
        } finally {
            Proxies.putReadyForTest(source, file, null)
        }
    }

    @Test fun derivedImagesCarryTheSharedTransformVersion() {
        val version = androidx.media3.effect.KlippVideoColor.VERSION
        Perf.hdrForTest(source, true)
        try {
            assertTrue(FrameHolds.colourOf(source, gl).contains(version))
            assertFalse(FrameHolds.colourOf(source, FrameHolds.HLG).contains(version))
            assertTrue(Proxies.sig(1080, 1, 10, tone = gl).endsWith(version))
            assertFalse(Proxies.sig(720, 1, 8).contains(version))
        } finally {
            Perf.hdrForTest(source, null)
        }
    }
}
