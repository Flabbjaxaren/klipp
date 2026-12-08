package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * The alpha.14 review's B01: the project settings start at the project's own frame rate, so saving a name (or Fill/Fit)
 * without picking a rate keeps it – they chose the list's nearest in its place (12 → 23.976, 90 → 100, 119.88 → 120).
 */
class ProjectFpsKeptTest {
    @Test fun theSettingsStartAtTheProjectsOwnRate() {
        for (fps in listOf(12.0, 15.0, 90.0, 119.88, 27.2, 1000.0)) assertEquals("$fps", fps, settingsFps(fps), 0.0)
        // the list's own entries are those entries
        for (fps in FRAME_RATES) assertEquals("$fps", fps, settingsFps(fps), 0.0)
        assertEquals(25.0, settingsFps(25.0000001), 0.0)
    }
}
