package se.gendut.klipp

import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.Size
import androidx.media3.effect.KlippPrecision
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.transformer.KlippPlayerOptions
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import se.gendut.klipp.engine.*

/** SDR preview before display calibration. Compare to the encoded SDR file using tools/hdr_preview.py. */
class HdrPreviewTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private suspend fun preview(composition: Composition): String {
        val output = ImageReader.newInstance(640, 512, PixelFormat.RGBA_8888, 3)
        val result = CompletableDeferred<String>()
        var player: CompositionPlayer? = null
        var count = 0
        output.setOnImageAvailableListener({ reader ->
            reader.acquireLatestImage()?.use { image ->
                if (++count != 3) return@use
                try {
                    val plane = image.planes.single()
                    val data = plane.buffer
                    result.complete((0 until 20).joinToString("\n") { i ->
                        val cx = i % 5 * 128 + 64
                        val cy = i / 5 * 128 + 64
                        (0..2).joinToString(",") { c ->
                            var sum = 0
                            for (y in cy-16 until cy+16) for (x in cx-16 until cx+16) {
                                sum += data.get(y * plane.rowStride + x * plane.pixelStride + c).toInt() and 255
                            }
                            (sum / 1024.0).toString()
                        }
                    })
                } catch (e: Exception) { result.completeExceptionally(e) }
            }
        }, Handler(Looper.getMainLooper()))
        try {
            instrumentation.runOnMainSync {
                player = KlippPlayerOptions.videoPrewarming(CompositionPlayer.Builder(context), false)
                    .setGlObjectsProvider(TenBitGlObjectsProvider(false)).build()
                player!!.setVideoSurface(output.surface, Size(640, 512))
                player!!.setComposition(composition, 0)
                player!!.prepare()
                player!!.play()
            }
            return withTimeout(15_000) { result.await() }
        } finally {
            instrumentation.runOnMainSync {
                player?.release()
                output.setOnImageAvailableListener(null, null)
                output.close()
            }
        }
    }

    @Test fun compareSdr() = runBlocking {
        VideoPipeline.init(context)
        instrumentation.runOnMainSync { Proxies.init(context) }
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        val st = ExportSettings(codec = MimeTypes.VIDEO_H265, bitrateMbps = 12f, audio = false, bitDepth = 10)
        for (src in listOf("hlg", "pq")) {
            val file = File(dir, "$src.mp4")
            instrumentation.context.assets.open("signals/$src.mp4").use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            val uri = Uri.fromFile(file)
            check(Perf.isHdr(context, uri) == true)
            val media = MediaInfo(8, src, file.path, 1.0, true, false, 640, 512, 30.0, null, null)
            val clip = ClipSnap(1, 8, src, 0.0, 1.0, 0.0, 1.0, null)
            val track = TrackSnap(1, "V1", false, false, listOf(clip))
            val s = Snapshot(0.0, 30.0, false, false, listOf(media),
                SequenceSnap(640, 512, 1.0, listOf(track), emptyList()))
            val play = checkNotNull(CompositionBuilder.buildFull(s, { uri }, hdrMode = mode, transitions = false))
            File(dir, "$src-preview.csv").writeText(preview(play.composition))
            Spektra.init(context)
            val film = Film(grain = false, glare = false, halation = 0f)
            val graded = checkNotNull(CompositionBuilder.buildFull(s, { uri }, hdrMode = mode, transitions = false,
                grades = mapOf(1L to ClipGrade(nodes = listOf(GradeNode(1, film = film))))))
            File(dir, "$src-film-preview.csv").writeText(preview(graded.composition))
            instrumentation.runOnMainSync { Proxies.request(context, uri) }
            withTimeout(60_000) {
                while (!Proxies.hasProxy(uri)) kotlinx.coroutines.delay(100)
            }
            val proxy = Proxies.videoUri(uri)
            check(proxy != uri && Proxies.entryForTest(uri)?.madeTone == mode)
            val proxyPlay = checkNotNull(CompositionBuilder.buildFull(s, { uri }, videoUriOf = { proxy },
                hdrMode = Composition.HDR_MODE_KEEP_HDR, transitions = false))
            File(dir, "$src-proxy.csv").writeText(preview(proxyPlay.composition))
            val export = checkNotNull(CompositionBuilder.buildFull(s, { uri }, hdrMode = mode, output = st))
            val out = File(dir, "$src-sdr.mp4")
            out.delete()
            withTimeout(60_000) {
                Exporter.transform(context, export.composition, out, st, tenBit = true, expect = 640 to 512) {}.getOrThrow()
            }
        }
        File(dir, "curve.txt").writeText(VideoPipeline.curveTag)
    }
}
