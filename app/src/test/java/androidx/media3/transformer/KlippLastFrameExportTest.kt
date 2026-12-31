package androidx.media3.transformer

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.*
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class KlippLastFrameExportTest {
    @get:Rule val process = K90DiagProcess()

    @Before fun setUp() {
        K75Exporting.setUp()
        CrashReport.install(K75Exporting.ctx)
    }

    @After fun tearDown() = K75Exporting.tearDown()

    @Test fun cancelledAttemptsDoNotReportLossAgainstTheNextFile() {
        val ctx = K75Exporting.ctx
        val st = ExportSettings(audio = false)
        val encoder = K75ExportingEncoder
        fun begin(name: String) = K75Exporting.begin {
            val comp = CompositionBuilder.build(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))), uriOf, output = st)!!
            Exporter.transform(ctx, comp, File(ctx.cacheDir, "$name.mp4"), st, false) {}
        }
        fun losses() = CrashReport.trail().filter { "encoder left out the last frame" in it }

        encoder.plan = { KlippLastFrame.noteLost() }
        val cancelled = begin("aborted")
        K75Exporting.drive(cancelled) { encoder.attempts.isNotEmpty() || cancelled.isCompleted }
        cancelled.cancel()
        K75Exporting.drive(cancelled)
        assertTrue(cancelled.isCancelled)

        encoder.plan = { it.finish() }
        assertTrue(K75Exporting.end(begin("complete")).isSuccess)
        assertEquals(emptyList<String>(), losses())

        encoder.plan = { KlippLastFrame.noteLost(); it.finish() }
        assertTrue(K75Exporting.end(begin("short")).isSuccess)
        assertTrue(losses().single().contains("last frame (1)"))
    }
}
