package se.gendut.klipp

import android.net.Uri
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Composition
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test
import se.gendut.klipp.engine.*

/** A capable device should be able to reopen its own Dolby Vision output as HLG. */
class HdrRoundTripTest {
    @Test fun dolbyVisionToHlg() = runBlocking {
        assumeTrue(EncoderCaps.dolbyVisionSupported && EncoderCaps.hlgSupported)
        val ins = InstrumentationRegistry.getInstrumentation()
        val context = ins.targetContext
        VideoPipeline.init(context)
        ins.runOnMainSync { Proxies.init(context) }
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        suspend fun render(source: File, out: File, dv: Boolean) {
            val uri = Uri.fromFile(source)
            check(Perf.isHdr(context, uri) == true)
            val item = MediaInfo(8, source.name, source.path, 1.0, true, false, 640, 512, 30.0, null, null)
            val clip = ClipSnap(1, 8, item.name, 0.0, 1.0, 0.0, 1.0, null)
            val track = TrackSnap(1, "V1", false, false, listOf(clip))
            val s = Snapshot(0.0, 30.0, false, false, listOf(item),
                SequenceSnap(640, 512, 1.0, listOf(track), emptyList()))
            val settings = ExportSettings(codec = if (dv) MimeTypes.VIDEO_DOLBY_VISION else MimeTypes.VIDEO_H265,
                bitrateMbps = 12f, hlg = true, dolby = dv, audio = false, bitDepth = 10)
            val built = checkNotNull(CompositionBuilder.buildFull(s, { uri }, hdrMode = mode, output = settings))
            out.delete()
            withTimeout(60_000) {
                Exporter.transform(context, built.composition, out, settings, tenBit = true, expect = 640 to 512) {}.getOrThrow()
            }
            HdrOutputCheck.verify(out, pq = false, dolby = dv)
        }
        for (src in listOf("hlg", "pq")) {
            val file = File(dir, "$src.mp4")
            file.writeBytes(ins.context.assets.open("signals/$src.mp4").use { it.readBytes() })
            val vision = File(dir, "$src-vision.mp4")
            render(file, vision, true)
            check(Perf.hdrKind(context, Uri.fromFile(vision)) == VideoHdr.Kind.HLG)
            render(vision, File(dir, "$src-roundtrip.mp4"), false)
        }
    }
}
