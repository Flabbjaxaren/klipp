package se.gendut.klipp

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.LooperMode
import se.gendut.klipp.engine.*

/** A second action can arrive after the UI has been marked busy but before Main runs the job. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@LooperMode(LooperMode.Mode.PAUSED)
class K90nSpeechCancelTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>().also { Str.init(it) }

    private fun stopped(reason: Int) {
        shadowOf(Looper.getMainLooper()).idle()
        assertFalse(AutoCaptions.running)
        assertFalse(AutoCaptions.downloading)
        assertNull(AutoCaptions.item)
        assertNull(AutoCaptions.progress)
        assertEquals("", AutoCaptions.phase)
        assertEquals(Str.t(reason), AutoCaptions.message)
    }

    @Test fun cancelBeforeDownloadStarts() {
        AutoCaptions.download(ctx, SpeechModel.SV_FAST)
        assertTrue(AutoCaptions.downloading)
        AutoCaptions.cancel()
        stopped(R.string.transcribe_canceled)
    }

    @Test fun leavingBeforeTheFirstLookupDoesNotKeepTheRecognizerBusy() {
        val project = object : AutoCaptions.CaptionProject {
            override fun sameLoad() = true
            override suspend fun heard(sound: SpeechSource): HeardWords = error("lookup after leave")
            override suspend fun transcribe(run: AutoCaptions.Run, sounds: List<SpeechSource>, then: suspend () -> String): String = error("recognition after leave")
            override suspend fun import(srt: java.io.File): Boolean = error("import after leave")
        }
        val clips = listOf(ClipSnap(1, 1, "a", 0.0, 3.0, 0.0, 1.0, null))
        AutoCaptions.captions(ctx, clips, project)
        assertTrue(AutoCaptions.running)
        AutoCaptions.leave()
        stopped(R.string.analysis_left_project)
        AutoCaptions.captions(ctx, clips, project)
        AutoCaptions.cancel()
        stopped(R.string.transcribe_canceled)
    }

    @Test fun downloadStaysActiveAcrossLeaveAndRejectsAnOlderCancel() {
        val idle = AutoCaptions.cancelAction()
        idle()
        var previous = idle
        for (model in listOf(SpeechModel.SV_FAST, SpeechModel.SV_BEST)) {
            try {
                AutoCaptions.download(ctx, model)
                val job = AutoCaptions.cancelKey as kotlinx.coroutines.Job
                val current = AutoCaptions.cancelAction()
                idle()
                previous()
                AutoCaptions.leave()
                assertTrue(AutoCaptions.downloading)
                assertTrue(job.isActive)
                current()
                assertTrue(job.isCancelled)
                stopped(R.string.transcribe_canceled)
                current()
                assertFalse(AutoCaptions.running)
                assertEquals(Str.t(R.string.transcribe_canceled), AutoCaptions.message)
                previous = current
            } finally {
                // Main is paused. Never let a failing assertion start a real download.
                AutoCaptions.cancel()
                shadowOf(Looper.getMainLooper()).idle()
            }
        }
    }
}
