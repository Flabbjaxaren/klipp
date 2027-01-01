package se.gendut.klipp

import android.view.View
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.junit4.createComposeRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportJobs

/** The screen is held on for an active export only, and the view gets its earlier value back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportScreenTest {
    @get:Rule val rule = createComposeRule()

    private var job by mutableStateOf<ExportJobs.Status?>(null)
    private var shown by mutableStateOf(true)
    private lateinit var view: View

    private fun show() {
        rule.setContent {
            view = LocalView.current
            if (shown) KeepScreenOnWhileExporting(job)
        }
        rule.waitForIdle()
    }

    private fun job(phase: ExportJobs.Phase, percent: Int = 0) = ExportJobs.Status(1L, "film", phase, percent)

    private fun set(next: ExportJobs.Status?) {
        rule.runOnIdle { job = next }
        rule.waitForIdle()
    }

    private fun screenOn(expected: Boolean) = rule.runOnIdle { assertEquals(expected, view.keepScreenOn) }

    @Test fun onFromStartToSaved() {
        show()
        screenOn(false)
        set(job(ExportJobs.Phase.STARTING))
        screenOn(true)
        set(job(ExportJobs.Phase.RUNNING))
        screenOn(true)
        set(job(ExportJobs.Phase.RUNNING, 60))
        screenOn(true)
        set(job(ExportJobs.Phase.SAVED, 100))
        screenOn(false)
        // the next export, then the screen has said the end of it
        set(job(ExportJobs.Phase.STARTING))
        screenOn(true)
        set(null)
        screenOn(false)
    }

    @Test fun offAfterAnExportThatDoesNotFinish() {
        show()
        for (end in listOf(ExportJobs.Phase.FAILED, ExportJobs.Phase.CANCELLED, ExportJobs.Phase.DENIED)) {
            set(job(ExportJobs.Phase.RUNNING))
            screenOn(true)
            set(job(end))
            screenOn(false)
        }
    }

    @Test fun offWhenLeftDuringAnExport() {
        job = job(ExportJobs.Phase.RUNNING)
        show()
        screenOn(true)
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        screenOn(false)
    }

    @Test fun anEarlierTrueStays() {
        show()
        rule.runOnIdle { view.keepScreenOn = true }
        set(job(ExportJobs.Phase.RUNNING))
        screenOn(true)
        set(job(ExportJobs.Phase.FAILED))
        screenOn(true)
        set(job(ExportJobs.Phase.RUNNING))
        rule.runOnIdle { shown = false }
        rule.waitForIdle()
        screenOn(true)
    }
}
