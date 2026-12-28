package se.gendut.klipp

import android.media.MediaFormat
import android.net.Uri
import androidx.media3.common.ColorInfo
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.transformer.Codec
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.engine.*
import java.io.File

/**
 * The frame rate the export's encoder is told: the file's own, not the first source's. A 25 fps export whose encoder was
 * told 30 came out at 25/30 of its bitrate.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class ExportFrameRateTest {
    private val ctx get() = K75Exporting.ctx
    private val encoder = K75ExportingEncoder
    private val silent = ExportSettings(audio = false)

    @Before fun setUp() = K75Exporting.setUp()

    @After fun tearDown() = K75Exporting.tearDown()

    private fun export(settings: ExportSettings = silent, projectFps: Double = 25.0, kind: VideoHdr.Kind? = null): Result<Uri> {
        val source = K75Exporting.source(kind)
        val s = snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))).copy(fps = projectFps)
        return K75Exporting.run { Exporter.export(ctx, s, { source }, "Film", settings = settings, onProgress = {}) }
    }

    private fun source(fps: Float): Format = Format.Builder().setSampleMimeType(MimeTypes.VIDEO_H264)
        .setWidth(1280).setHeight(720).setFrameRate(fps).setColorInfo(ColorInfo.SDR_BT709_LIMITED).build()

    private class Seen : RuntimeException()

    /** The encoder's format, from the factory the export gave Media3, when the first source says [sourceFps]. */
    private fun told(a: K75ExportingEncoder.Attempt, sourceFps: Float): MediaFormat {
        var seen: MediaFormat? = null
        // (stopped there: no encoder is started)
        a.factory.videoFormatHook = java.util.function.BiConsumer { _, f -> seen = f; throw Seen() }
        try {
            (a.givenFactory as Codec.EncoderFactory).createForVideoEncoding(source(sourceFps), null)
            fail("the format was not seen")
        } catch (_: Seen) {}
        return seen!!
    }

    private fun MediaFormat.fps() = getInteger(MediaFormat.KEY_FRAME_RATE)
    private fun rates() = encoder.attempts.map { it.factory.klippOutputFrameRate }

    @Test fun theEncoderIsToldTheFilesRateWhateverTheFirstSourceSays() {
        assertTrue(export().isSuccess)
        val a = encoder.attempts.single()
        for (fps in listOf(30f, 60f, 24f, Format.NO_VALUE.toFloat())) assertEquals("source $fps", 25, told(a, fps).fps())
    }

    @Test fun aLowerChosenRateIsToldAndAHigherOneIsTheProjects() {
        for ((chosen, want) in listOf(12.0 to 12, 24.0 to 24, 60.0 to 25)) {
            encoder.reset()
            assertTrue(export(silent.copy(fps = chosen)).isSuccess)
            assertEquals("chosen $chosen", want, told(encoder.attempts.single(), 30f).fps())
        }
    }

    /** The key is a whole number, as before; the factory has the exact rate. */
    @Test fun fractionalRatesAreRoundedOnlyInTheEncodersKey() {
        for ((fps, want) in listOf(24000.0 / 1001 to 24, 30000.0 / 1001 to 30, 60000.0 / 1001 to 60)) {
            encoder.reset()
            assertTrue(export(projectFps = fps).isSuccess)
            assertEquals(fps.toFloat(), rates().single(), 0f)
            assertEquals(want, told(encoder.attempts.single(), 50f).fps())
        }
    }

    @Test fun onlyTheNominalRateChanges() {
        assertTrue(export(silent.copy(bitrateMbps = 10f)).isSuccess)
        val a = encoder.attempts.single()
        val now = told(a, 30f)
        a.factory.klippOutputFrameRate = Format.NO_VALUE.toFloat()
        val before = told(a, 30f)
        assertEquals("Media3's own value: the source's", 30, before.fps())
        assertEquals(25, now.fps())
        for (k in listOf(MediaFormat.KEY_OPERATING_RATE, MediaFormat.KEY_PRIORITY, MediaFormat.KEY_BIT_RATE, MediaFormat.KEY_BITRATE_MODE))
            assertEquals(k, before.getInteger(k), now.getInteger(k))
        assertEquals(10_000_000, now.getInteger(MediaFormat.KEY_BIT_RATE))
    }

    @Test fun hdrAndHlgFilesToo() {
        fun signal() = listOf("src", "app/src").map { File("$it/androidTest/assets/signals/hlg.mp4") }.first { it.exists() }.readBytes()
        // (the black for empty stretches at the file's rate, made before the export)
        for (fps in listOf(24, 25)) File(ctx.cacheDir, "hdr_black_v1_hlg_$fps.mp4").writeBytes(byteArrayOf(1))
        encoder.plan = { it.finish(bytes = signal()) }
        assertTrue(export(silent.copy(hdr = true), kind = VideoHdr.Kind.HLG).isSuccess)
        assertTrue(export(silent.copy(hdr = true, fps = 24.0), kind = VideoHdr.Kind.HLG).isSuccess)
        assertTrue(export(silent.copy(hlg = true)).isSuccess)
        assertEquals(listOf(25f, 24f, 25f), rates())
    }

    @Test fun everyNewTryKeepsTheRate() {
        fun failsFirst(e: ExportException) { encoder.reset(); encoder.plan = { if (it.number == 1) it.fail(e) else it.finish() } }
        // frames lost: once more at the encoder's ordinary pace
        failsFirst(encoder.lostFrames())
        assertTrue(export().isSuccess)
        assertEquals(listOf(25f, 25f), rates())
        assertEquals(25, told(encoder.attempts[1], 30f).fps())
        // the bitrate refused
        failsFirst(encoder.codecError(ExportException.ERROR_CODE_ENCODER_INIT_FAILED))
        assertTrue(export(silent.copy(bitrateMbps = 60f)).isSuccess)
        assertEquals(listOf(25f, 25f), rates())
        // the other tone mapping
        failsFirst(encoder.codecError(ExportException.ERROR_CODE_VIDEO_FRAME_PROCESSING_FAILED))
        assertTrue(export(kind = VideoHdr.Kind.HLG).isSuccess)
        assertEquals(listOf(25f, 25f), rates())
    }

    /** Pre-renders and other files name no rate: Media3's value, as before. */
    @Test fun aRenderThatNamesNoRateKeepsTheSources() {
        val comp = CompositionBuilder.build(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))), PlaybackCoverageFixture.uriOf, output = silent)!!
        val out = File(ctx.cacheDir, "fps-out.mp4")
        for (oneColor in listOf(true, false)) {
            encoder.reset()
            assertTrue(K75Exporting.run { Exporter.transform(ctx, comp, out, silent, false, note = false, oneColor = oneColor) {} }.isSuccess)
            val a = encoder.attempts.single()
            assertEquals(50, told(a, 50f).fps())
            assertEquals("a source without a rate", 30, told(a, Format.NO_VALUE.toFloat()).fps())
        }
    }

    @Test fun aRateThatIsNoneLeavesTheFormatAlone() {
        val f = source(30f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, Format.NO_VALUE.toFloat(), 0f, 0.4f))
            assertSame("$bad", f, DefaultEncoderFactory.klippWithOutputFrameRate(f, bad))
        val changed = DefaultEncoderFactory.klippWithOutputFrameRate(f, 1f)
        assertEquals(1f, changed.frameRate, 0f)
        assertEquals("nothing else changes", f, changed.buildUpon().setFrameRate(30f).build())
    }
}
