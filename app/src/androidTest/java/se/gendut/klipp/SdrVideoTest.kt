package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import se.gendut.klipp.engine.*

/** Run on an HDR HEVC editing device. tools/hdr_signal.py compares the encoded pixels on the host. */
class SdrVideoTest {
    @Test fun exportReferenceRamp() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        HdrDevice.init(context)
        HdrDevice.assumeHdrExport()
        instrumentation.runOnMainSync { Proxies.init(context) }
        Spektra.init(context)
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        val file = File(dir, "sdr-ramp.mp4")
        file.writeBytes(instrumentation.context.assets.open("signals/sdr-ramp.mp4").use { it.readBytes() })
        check(Perf.isHdr(context, Uri.fromFile(file)) == false)
        val media = MediaInfo(8, "ramp", file.path, 1.0, true, false, 640, 512, 30.0, null, null)
        val clip = ClipSnap(1, 8, "ramp", 0.0, 1.0, 0.0, 1.0, null)
        val track = TrackSnap(1, "V1", false, false, listOf(clip))
        val s = Snapshot(0.0, 30.0, false, false, listOf(media),
            SequenceSnap(640, 512, 1.0, listOf(track), emptyList()))
        val uriOf: (Long) -> Uri? = { Uri.fromFile(file) }
        val st = ExportSettings(codec = MimeTypes.VIDEO_H265, bitrateMbps = 12f,
            hlg = true, audio = false, bitDepth = 10)
        val built = checkNotNull(CompositionBuilder.buildFull(s, uriOf,
            hdrMode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL, output = st))
        val out = File(dir, "sdr-hlg.mp4")
        out.delete()
        withTimeout(60_000) {
            Exporter.transform(context, built.composition, out, st, tenBit = true, expect = 640 to 512) {}.getOrThrow()
        }
        Unit
    }
}
