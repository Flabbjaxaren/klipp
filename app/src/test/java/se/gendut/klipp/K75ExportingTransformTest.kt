package se.gendut.klipp

import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.VideoEncoderSettings
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.PlaybackCoverageFixture.clip
import se.gendut.klipp.PlaybackCoverageFixture.snap
import se.gendut.klipp.PlaybackCoverageFixture.track
import se.gendut.klipp.PlaybackCoverageFixture.uriOf
import se.gendut.klipp.engine.*
import java.io.File

/** One encode and its single second try: frames the encoder lost, the pace asked of it, and the renders that aren't the user's export. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], shadows = [K75ExportingTransformerShadow::class, K75ExportingExtractorShadow::class])
class K75ExportingTransformTest {
    private val encoder = K75ExportingEncoder
    private val silent = ExportSettings(audio = false, bitrateMbps = 5f)
    private lateinit var out: File

    @Before fun setUp() {
        K75Exporting.setUp()
        out = File(K75Exporting.ctx.cacheDir, "k75-out.mp4")
    }

    @After fun tearDown() = K75Exporting.tearDown()

    private fun composition(): Composition =
        CompositionBuilder.build(snap(listOf(track(1, listOf(clip(1, 0.0, 2.0))))), uriOf, output = silent)!!

    private fun transform(
        comp: Composition = composition(), note: Boolean = true, oneColor: Boolean = false, calm: Boolean = false,
        tenBit: Boolean = false, rebuild: (() -> Composition?)? = null,
    ): Result<Unit> = K75Exporting.run {
        Exporter.transform(K75Exporting.ctx, comp, out, silent, tenBit, note = note, expect = 1280 to 720, oneColor = oneColor, calm = calm, rebuild = rebuild) {}
    }

    @Test fun lostFramesGiveOneMoreTryAtTheEncodersOrdinaryPace() {
        val first = composition()
        val fresh = composition()
        var rebuilt = 0
        var halfFileGone = false
        encoder.plan = { if (it.number == 1) it.fail(encoder.lostFrames()) else { halfFileGone = !out.exists(); it.finish() } }
        assertTrue(transform(first, rebuild = { rebuilt++; fresh }).isSuccess)
        assertEquals(1, rebuilt)
        assertTrue(halfFileGone)
        assertSame(first, encoder.attempts[0].composition)
        assertSame(fresh, encoder.attempts[1].composition)
        assertEquals(listOf(VideoEncoderSettings.NO_VALUE, VideoEncoderSettings.RATE_UNSET), encoder.attempts.map { it.video.operatingRate })
        assertEquals(listOf(VideoEncoderSettings.NO_VALUE, VideoEncoderSettings.RATE_UNSET), encoder.attempts.map { it.video.priority })
        assertArrayEquals(encoder.FILM, out.readBytes())
    }

    @Test fun framesLostTwiceFailAndLeaveNoFile() {
        val errors = listOf(encoder.lostFrames(), encoder.lostFrames())
        encoder.plan = { it.fail(errors[it.number - 1]) }
        val comp = composition()
        assertSame(errors[1], transform(comp).exceptionOrNull())
        assertEquals(2, encoder.attempts.size)
        assertTrue("without a rebuild the same film is tried", encoder.attempts.all { it.composition === comp })
        assertFalse(out.exists())
    }

    @Test fun theSecondTryKeepsItsOwnErrorWhenItIsAnother() {
        val other = encoder.codecError(ExportException.ERROR_CODE_ENCODING_FAILED)
        encoder.plan = { it.fail(if (it.number == 1) encoder.lostFrames() else other) }
        assertSame(other, transform().exceptionOrNull())
        assertEquals(2, encoder.attempts.size)
    }

    @Test fun onlyLostFramesInTheUsersExportAreTriedAgain() {
        val lost = encoder.lostFrames()
        encoder.plan = { it.fail(lost) }
        // a pre-render
        assertSame(lost, transform(note = false).exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
        // a film that can't be built anew
        encoder.reset()
        encoder.plan = { it.fail(lost) }
        assertSame(lost, transform(rebuild = { null }).exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
        // another error
        encoder.reset()
        val other = encoder.readError()
        encoder.plan = { it.fail(other) }
        assertSame(other, transform().exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
    }

    @Test fun aPreRenderHasOneColourDescriptionAndLeavesTheReceiptAlone() {
        val was = Exporter.lastResult
        encoder.plan = { it.finish(width = 320, height = 180) }
        assertTrue(transform(note = false, oneColor = true, calm = true).isSuccess)
        val a = encoder.attempts.single()
        assertNotSame("a factory of Klipp's around Media3's", a.factory, a.givenFactory)
        assertEquals(VideoEncoderSettings.RATE_UNSET, a.video.operatingRate)
        assertEquals(was, Exporter.lastResult)

        encoder.reset()
        assertTrue(transform().isSuccess)
        assertTrue(encoder.attempts.single().givenFactory is DefaultEncoderFactory)
        assertEquals("1280×720 · ${rateText(5_000_000)}", Exporter.lastResult)
    }

    /** H.264 has no Main 10: asked for ten bits anyway, its ordinary High profile is kept. */
    @Test fun tenBitsNeedACodecThatHasThem() {
        assertTrue(transform(tenBit = true).isSuccess)
        assertEquals(android.media.MediaCodecInfo.CodecProfileLevel.AVCProfileHigh, encoder.attempts.single().video.profile)
    }

    private fun pendingExport() = K75Exporting.begin {
        Exporter.transform(K75Exporting.ctx, composition(), out, silent, false) {}
    }.also { job ->
        K75Exporting.drive(job) { encoder.attempts.isNotEmpty() || job.isCompleted }
        assertFalse(job.isCompleted)
    }

    private fun cancelFromWorker(job: kotlinx.coroutines.Deferred<*>) {
        val task = java.util.concurrent.FutureTask<Unit> { job.cancel() }
        Thread(task).start()
        task.get(5, java.util.concurrent.TimeUnit.SECONDS)
        K75Exporting.drive(job)
        assertTrue(job.isCancelled)
        assertTrue(job.isCompleted)
        assertEquals(1, encoder.attempts.size)
    }

    @Test fun workerCancellationStopsTheEncoderOnItsApplicationThread() {
        encoder.plan = {}
        cancelFromWorker(pendingExport())
        assertEquals(listOf(android.os.Looper.getMainLooper()), encoder.cancelLoopers)
    }

    @Test fun cancellingWithCompletionQueuedDoesNotChangeTheExportReceipt() {
        encoder.plan = {}
        val before = Exporter.lastResult
        val job = pendingExport()
        encoder.attempts.single().finish(640, 360, 1_234_000)
        cancelFromWorker(job)
        assertEquals(before, Exporter.lastResult)
        // The completion message was already ahead of cancellation in the main queue.
        assertTrue(encoder.cancelLoopers.isEmpty())
    }

    @Test fun aSynchronousStartFailureCleansUpThePartialAttempt() {
        encoder.plan = { error("start failed") }
        val error = org.junit.Assert.assertThrows(IllegalStateException::class.java) { transform() }
        assertEquals("start failed", error.message)
        assertEquals(listOf(android.os.Looper.getMainLooper()), encoder.cancelLoopers)
    }

    @Test fun throwingCancelStillEndsTheJobOnMain() {
        encoder.plan = {}
        encoder.cancelThrows = true
        cancelFromWorker(pendingExport())
        assertEquals(listOf(android.os.Looper.getMainLooper()), encoder.cancelLoopers)
    }

    @Test fun progressFailureStopsTheEncoderAndReachesTheCaller() {
        encoder.plan = {}
        encoder.percent = 40
        val failure = IllegalStateException("progress")
        val result = K75Exporting.run {
            Exporter.transform(K75Exporting.ctx, composition(), out, silent, false) { throw failure }
        }
        assertSame(failure, result.exceptionOrNull())
        assertEquals(1, encoder.attempts.size)
        assertEquals(listOf(android.os.Looper.getMainLooper()), encoder.cancelLoopers)
    }

    @Test fun progressCancellationIsNotAnEncoderFailure() {
        encoder.plan = {}
        encoder.percent = 60
        val job = K75Exporting.begin {
            Exporter.transform(K75Exporting.ctx, composition(), out, silent, false) {
                throw kotlinx.coroutines.CancellationException("stop")
            }
        }
        K75Exporting.drive(job)
        assertTrue(job.isCancelled)
        assertEquals(1, encoder.attempts.size)
        assertEquals(listOf(android.os.Looper.getMainLooper()), encoder.cancelLoopers)
    }

    @Test fun aCancelledRenderIsNotTriedAgain() {
        encoder.plan = {}
        val comp = composition()
        val job = K75Exporting.begin { Exporter.transform(K75Exporting.ctx, comp, out, silent, false) {} }
        K75Exporting.drive(job) { encoder.attempts.isNotEmpty() }
        job.cancel()
        K75Exporting.drive(job)
        assertTrue(job.isCancelled)
        assertEquals(1, encoder.attempts.size)
        assertEquals(1, encoder.cancels)
    }

    @Test fun theSizeSaidIsTheFilmAsItPlays() {
        assertEquals(720 to 1280, Exporter.shownSize(720 to 1280, 1280, 720))
        assertEquals(1280 to 720, Exporter.shownSize(1920 to 1080, 1280, 720))
        assertEquals(1280 to 720, Exporter.shownSize(null, 1280, 720))
        assertNull(Exporter.sizeMismatch(1920 to 1080, 1920, 1088))
        assertNull(Exporter.sizeMismatch(1080 to 1920, 1920, 1080))
        assertNull(Exporter.sizeMismatch(1920 to 1080, 0, 0))
        assertEquals(Str.t(R.string.playback_export_size_mismatch, 1920, 1080), Exporter.sizeMismatch(1920 to 1080, 1280, 720))
    }
}
