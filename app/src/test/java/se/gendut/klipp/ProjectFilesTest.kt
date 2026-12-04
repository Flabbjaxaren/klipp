package se.gendut.klipp

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.ProjectSwitch
import se.gendut.klipp.engine.SaveOutcome

/** A project's files: saving, switching and opening never mix or lose a generation (see engine/ProjectFiles.kt). */
class ProjectFilesTest {
    /** F01: a failed save keeps the project open – its unsaved work is in memory only. */
    @Test fun aFailedSaveStopsTheSwitch() {
        assertFalse(ProjectSwitch.mayLeave(SaveOutcome.FAILED))
        assertTrue(ProjectSwitch.mayLeave(SaveOutcome.SAVED))
        // nothing to save (an empty or a held-back damaged project): leaving stays possible
        assertTrue(ProjectSwitch.mayLeave(SaveOutcome.SKIPPED))
    }
}
