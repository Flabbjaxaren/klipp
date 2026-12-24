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
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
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

    private fun <T> onMain(block: () -> T): T {
        var r: Result<T>? = null
        instrumentation.runOnMainSync { r = runCatching(block) }
        return r!!.getOrThrow()
    }

    /** [uri]'s proxy, made as the app makes it; says what it waited for when it doesn't come. */
    private suspend fun makeProxy(src: String, uri: Uri) {
        onMain { Proxies.request(context, uri) }
        var seen = false
        withTimeoutOrNull(60_000) {
            while (!Proxies.hasProxy(uri)) {
                // (a failure left from before the request is not this one's: only after it was seen in the queue)
                if (Proxies.isPending(uri)) seen = true
                else if (seen) onMain { Proxies.statusOf(uri) }.let { check(!it.startsWith("failed")) { "$src: the proxy failed: $it" } }
                delay(100)
            }
            true
        } ?: error("$src: no PROXY within 60 s: ${onMain { Proxies.waitForTest(uri) + "; " + Proxies.describe().trim() }}")
    }

    @Test fun compareSdr() = runBlocking {
        HdrDevice.init(context)
        val dir = File(context.cacheDir, "signals").apply { mkdirs() }
        // the app's own proxies (an open project's, in the same process) wait in their queue until the test is done
        onMain {
            Proxies.init(context)
            Proxies.onlyForTest(setOf("hlg", "pq").mapTo(HashSet()) { Uri.fromFile(File(dir, "$it.mp4")) })
        }
        try {
            compare(dir)
        } finally {
            onMain { Proxies.onlyForTest(null) }
        }
    }

    private suspend fun compare(dir: File) {
        val mode = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        // (as the app exports on this phone: 8 bits where 10 can't be made – check those with tools/hdr_preview.py --sdr8, the default wants 10)
        val ten = HdrDevice.tenBit
        val st = ExportSettings(codec = MimeTypes.VIDEO_H265, bitrateMbps = 12f, audio = false, bitDepth = if (ten) 10 else 8)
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
            makeProxy(src, uri)
            val proxy = Proxies.videoUri(uri)
            check(proxy != uri && Proxies.entryForTest(uri)?.madeTone == mode)
            val proxyPlay = checkNotNull(CompositionBuilder.buildFull(s, { uri }, videoUriOf = { proxy },
                hdrMode = Composition.HDR_MODE_KEEP_HDR, transitions = false))
            File(dir, "$src-proxy.csv").writeText(preview(proxyPlay.composition))
            val export = checkNotNull(CompositionBuilder.buildFull(s, { uri }, hdrMode = mode, output = st))
            val out = File(dir, "$src-sdr.mp4")
            out.delete()
            var percent = -1
            withTimeoutOrNull(60_000) {
                Exporter.transform(context, export.composition, out, st, tenBit = ten, expect = 640 to 512) { percent = it }.getOrThrow()
            } ?: error("$src: EXPORT not done within 60 s: at $percent %, ${out.length()} bytes written")
        }
        File(dir, "curve.txt").writeText(androidx.media3.effect.KlippVideoColor.VERSION)
    }
}
