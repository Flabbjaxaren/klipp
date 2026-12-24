package se.gendut.klipp

import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.util.Size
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

/** Test the actual player sampler before panel calibration with the charts in tools/hdr_signal.py. */
class HlgMonitorTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    private suspend fun patches(composition: Composition): List<Int> {
        val output = ImageReader.newInstance(640, 512, PixelFormat.RGBA_8888, 3)
        val result = CompletableDeferred<List<Int>>()
        var player: CompositionPlayer? = null
        output.setOnImageAvailableListener({ reader ->
            reader.acquireLatestImage()?.use { image ->
                if (result.isCompleted) return@use
                try {
                    val plane = image.planes.single()
                    val data = plane.buffer
                    result.complete(List(60) { index ->
                        val patch = index / 3
                        val x = 64 + 128 * (patch % 5)
                        val y = 64 + 128 * (patch / 5)
                        data.get(y * plane.rowStride + x * plane.pixelStride + index % 3).toInt() and 255
                    })
                } catch (e: Exception) {
                    result.completeExceptionally(e)
                }
            }
        }, Handler(Looper.getMainLooper()))
        try {
            instrumentation.runOnMainSync {
                player = KlippPlayerOptions.videoPrewarming(CompositionPlayer.Builder(context), false)
                    .setGlObjectsProvider(TenBitGlObjectsProvider(false)).build()
                player!!.setVideoSurface(output.surface, Size(640, 512))
                player!!.setComposition(composition, 0L)
                player!!.prepare()
                player!!.pause()
            }
            return withTimeout(30_000) { result.await() }
        } finally {
            instrumentation.runOnMainSync {
                player?.release()
                output.setOnImageAvailableListener(null, null)
                output.close()
            }
        }
    }

    @Test fun equalDisplayLightUsesTheSameRamp() = runBlocking {
        HdrDevice.init(context)
        instrumentation.runOnMainSync { Proxies.init(context) }
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        var previous: List<Int>? = null
        for (src in listOf("hlg", "pq")) {
            val file = File.createTempFile("monitor", ".mp4", context.cacheDir)
            try {
                instrumentation.context.assets.open("signals/$src.mp4").use { input ->
                    file.outputStream().use { input.copyTo(it) }
                }
                val uri = Uri.fromFile(file)
                check(Perf.isHdr(context, uri) == true)
                val media = listOf(MediaInfo(8L, src, file.path, 1.0, true, false, 640, 512, 30.0, null, null))
                val clip = ClipSnap(1, 8, src, 0.0, 1.0, 0.0, 1.0, null)
                val track = TrackSnap(1, "V1", false, false, listOf(clip))
                val snapshot = Snapshot(0.0, 30.0, false, false, media,
                    SequenceSnap(640, 512, 1.0, listOf(track), emptyList()))
                fun build() = checkNotNull(CompositionBuilder.buildFull(snapshot, { uri },
                    hdrMode = mode, transitions = false, liveGrades = true, forceSingle = true)).composition
                val rgb = patches(build())
                val expected = listOf(0, 25, 60, 107, 137, 175, 212, 234, 247, 255)
                for (i in 0 until 30) {
                    check(kotlin.math.abs(rgb[i] - expected[i / 3]) <= 4) { "$src channel $i = ${rgb[i]}, expected ${expected[i / 3]}; grays ${rgb.take(30)}; ${SdrYuvCheck.describe().trim()}" }
                }
                check((1..9).all { rgb[3 * it] > rgb[3 * it - 3] })
                previous?.let { first ->
                    for (i in 0 until 30) check(kotlin.math.abs(rgb[i] - first[i]) <= 3)
                }
                previous = rgb
            } finally {
                file.delete()
            }
        }
    }
}
