package se.gendut.klipp

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.ImportRun

/** A package import's clean-up (ImportRun) and the export settings it brings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportRunTest {
    private val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Test fun aFailedImportRemovesWhatItMadeLastFirst() {
        val run = ImportRun()
        val removed = mutableListOf<String>()
        run.made { removed += "folder" }
        run.made { removed += "luts"; error("can't") }
        run.made { removed += "settings" }
        assertTrue(run.failed())
        assertEquals(listOf("settings", "luts", "folder"), removed)
    }

    /**
     * M2: a step after the project was put in place (its message, a list refresh) that threw had the import told as
     * failed – "Couldn't import the project" – though the project was there, whole.
     */
    @Test fun anErrorAfterTheProjectIsInPlaceIsntAFailedImport() {
        val run = ImportRun()
        var removed = false
        run.made { removed = true }
        run.inPlace()
        assertFalse("told as failed with the project in place", run.failed())
        assertFalse(removed)
    }

    /**
     * M3: an import saved the package's export settings for its new id before the project was in place, and a failed
     * import left them; the package's settings also became the ones new projects start from.
     */
    @Test fun anImportsExportSettingsGoWithAFailedImportAndNeverBecomeTheDefault() {
        val mine = ExportSettings(height = 1080, bitrateMbps = 20f)
        val theirs = ExportSettings(height = 2160, bitrateMbps = 80f)
        ExportSettings.save(ctx, null, mine)
        val run = ImportRun()
        ExportSettings.save(ctx, "p9", theirs, last = false)
        run.made { ExportSettings.forget(ctx, "p9") }
        assertEquals("the default changed", mine, ExportSettings.load(ctx, null))
        assertEquals(theirs, ExportSettings.load(ctx, "p9"))
        assertTrue(run.failed())
        assertEquals("left for the failed import's id", mine, ExportSettings.load(ctx, "p9"))
    }
}
