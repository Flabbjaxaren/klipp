package se.gendut.klipp

import android.graphics.PixelFormat
import android.media.ImageReader
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.Size
import androidx.media3.transformer.Composition
import androidx.media3.transformer.CompositionPlayer
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.KlippPlayerOptions
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Test
import java.io.File
import se.gendut.klipp.engine.FrameHolds
import se.gendut.klipp.engine.FrameRateEffect
import se.gendut.klipp.engine.HoldImage
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.Perf
import se.gendut.klipp.engine.VideoHdr
import se.gendut.klipp.engine.PrerollDrop
import se.gendut.klipp.engine.TimeMap

/** Real codec, playback sink and GL rule. The bundled gap video is 600 seconds at 30 fps. */
class TimeMapGraphTest {
    @Test fun hdrFreezeThroughTheDecoderAndGl() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val gl = Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_OPEN_GL
        for ((name, kind) in listOf("hlg.mp4" to VideoHdr.Kind.HLG,
            "pq.mp4" to VideoHdr.Kind.PQ, "sdr.mp4" to null)) {
            val file = File.createTempFile("hold", name, context.cacheDir)
            try {
                instrumentation.context.assets.open("holds/$name").use { input -> file.outputStream().use { input.copyTo(it) } }
                val uri = Uri.fromFile(file)
                check(Perf.isHdr(context, uri) == (kind != null) && Perf.hdrKind(context, uri) == kind) { name }
                for (mode in listOf(gl, FrameHolds.HLG, Composition.HDR_MODE_TONE_MAP_HDR_TO_SDR_USING_MEDIACODEC)) {
                    val picture = FrameHolds.take(context, uri, 0.1, HoldPick.From, 256, 5000L, mode)
                    try {
                        val info = picture.info
                        val mapped = kind != null && mode != FrameHolds.HLG
                        check(info.has(HoldImage.FROM_CHAIN) && info.has(HoldImage.TONE_MAPPED) == mapped &&
                            info.toneMap == (if (mapped) mode else 0)) { "$name mode=$mode $info" }
                        val row = IntArray(info.width * 4)
                        picture.rows(info.height / 2, row)
                        check(row.any { it in 1..65534 }) { "$name mode=$mode empty row" }
                        android.util.Log.i("TimeMapGraphTest", "$name mode=$mode $info")
                    } finally { picture.release() }
                }
            } finally { file.delete() }
        }
    }

    @Test fun seekAndReplaceComposition() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val output = ImageReader.newInstance(256, 144, PixelFormat.RGBA_8888, 3)
        output.setOnImageAvailableListener({ it.acquireLatestImage()?.close() }, Handler(Looper.getMainLooper()))
        var player: CompositionPlayer? = null
        TimeMap.on()
        try {
            instrumentation.runOnMainSync {
                player = KlippPlayerOptions.videoPrewarming(CompositionPlayer.Builder(instrumentation.targetContext), false)
                    .build().apply { setVideoSurface(output.surface, Size(256, 144)) }
            }
            repeat(2) { build ->
                val run = TimeMap.run("play", true, TimeMap.Decision(true, "prototype"))!!
                val key = PrerollDrop(0).apply { timeMap = run.item(0) }
                val item = EditedMediaItem.Builder(MediaItem.fromUri("asset:///gap/black.mp4"))
                    .setDurationUs(600_000_000L).setRemoveAudio(true)
                    .setEffects(Effects(emptyList(), listOf(key))).build()
                val sequence = EditedMediaItemSequence.Builder(setOf(C.TRACK_TYPE_VIDEO)).addItem(item).build()
                val composition = Composition.Builder(listOf(sequence))
                    .setEffects(Effects(emptyList(), listOf(FrameRateEffect(30.0, timeMap = run)))).build()
                instrumentation.runOnMainSync {
                    player!!.setComposition(composition, 0)
                    if (build == 0) player!!.prepare()
                    player!!.play()
                }
                fun awaitFrames(previousFlushes: Long) {
                    var firstMapped: Long? = null
                    val deadline = SystemClock.elapsedRealtime() + 10_000
                    while (true) {
                        val status = run.status()
                        check(run.active && SystemClock.elapsedRealtime() < deadline) { "build=$build $status" }
                        if (status.getLong("flushes") > previousFlushes) {
                            val mapped = status.getLong("mapped")
                            if (firstMapped == null) firstMapped = mapped
                            if (mapped >= firstMapped + 3) {
                                check(status.getLong("graphGeneration") == status.getLong("graphBase") + status.getLong("flushes"))
                                android.util.Log.i("TimeMapGraphTest", "build=$build $status")
                                return
                            }
                        }
                        SystemClock.sleep(20)
                    }
                }
                awaitFrames(-1)
                for (ms in listOf(4000L, 500L, 4000L)) {
                    val before = run.status()
                    instrumentation.runOnMainSync { player!!.seekTo(ms) }
                    awaitFrames(before.getLong("flushes"))
                }
            }
        } finally {
            instrumentation.runOnMainSync { player?.release() }
            TimeMap.off()
            output.close()
        }
    }
}
