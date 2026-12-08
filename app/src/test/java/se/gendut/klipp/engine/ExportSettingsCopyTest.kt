package se.gendut.klipp.engine

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The alpha.14 review's B09: a copy exports as its project did – not as the last project exported. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ExportSettingsCopyTest {
    private val c get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun aCopyKeepsItsProjectsOwnSettings() {
        val a = ExportSettings(fps = 12.0, audio = false)
        val b = ExportSettings(fps = 60.0, audio = true)
        ExportSettings.save(c, "pA", a)
        ExportSettings.save(c, "pB", b)            // B exported last: its settings are "last"
        ExportSettings.copyOwn(c, "pA", "pCopy")
        assertEquals(12.0, ExportSettings.load(c, "pCopy").fps, 0.0)
        assertEquals(false, ExportSettings.load(c, "pCopy").audio)
        // the last used ones are left as they were
        assertEquals(60.0, ExportSettings.load(c, "pNew").fps, 0.0)
        // a project with none of its own: its copy falls back as it would
        ExportSettings.copyOwn(c, "pNone", "pNoneCopy")
        assertEquals(60.0, ExportSettings.load(c, "pNoneCopy").fps, 0.0)
        // deleted: its own go
        ExportSettings.forget(c, "pCopy")
        assertEquals(60.0, ExportSettings.load(c, "pCopy").fps, 0.0)
    }
}
