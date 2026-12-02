package se.gendut.klipp.engine

import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "sv")
class ProjectFitTest {
    @Test fun theFillSettingIsSavedWithTheProjectAndANewProjectFits() {
        ProjectFit.load(org.json.JSONObject().put("fit", "fill"))
        assertEquals(true, ProjectFit.fill)
        assertEquals("fill", ProjectFit.toJson())
        // a new project (no extra data) and an old one (saved before the setting existed) fit inside
        ProjectFit.load(org.json.JSONObject())
        assertEquals(false, ProjectFit.fill)
        ProjectFit.load(null)
        assertEquals(false, ProjectFit.fill)
    }
}
