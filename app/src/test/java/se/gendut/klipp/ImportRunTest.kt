package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ImportRun

/** A package import's clean-up (ImportRun). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ImportRunTest {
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
}
