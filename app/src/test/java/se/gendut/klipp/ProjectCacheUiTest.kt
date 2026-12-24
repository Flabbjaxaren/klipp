package se.gendut.klipp

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** F0664: a project's menu clears its cache, after a dialog that says how much goes and what stays. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class ProjectCacheUiTest {
    @get:Rule val rule = createComposeRule()

    private class Backend(val use: ProjectCacheUse?) : ProjectsBackend by FakeProjects() {
        val cleared = mutableListOf<String>()
        override suspend fun cacheUse(id: String) = use
        override fun clearCaches(id: String) { cleared += id }
    }

    private fun openDialog(id: String) {
        rule.onNodeWithTag("projectMenu:$id").performScrollTo().performClick()
        rule.waitForIdle()
        rule.onNodeWithTag("projectCache").performScrollTo().performClick()
        rule.waitForIdle()
    }

    @Test fun clearedOnlyWhenConfirmed() {
        val b = Backend(ProjectCacheUse(300_000_000, 40_000_000, 2_000_000, 2))
        rule.setContent { KlippTheme { ProjectsScreen(b) {} } }
        rule.waitForIdle()
        // (the open project first: its card is at the top, and the lazy grid lets go of it once scrolled past)
        openDialog("p1")
        rule.onNodeWithTag("projectCache:size").assertTextContains("342", substring = true)
        rule.onNodeWithTag("projectCache:shared").assertExists()
        rule.onNodeWithTag("projectCache:cancel").performClick()
        rule.waitForIdle()
        assertTrue(b.cleared.isEmpty())
        openDialog("p2")
        rule.onNodeWithTag("projectCache:clear").assertIsEnabled().performClick()
        rule.waitForIdle()
        assertEquals(listOf("p2"), b.cleared)
        rule.onNodeWithTag("projectCache:clear").assertDoesNotExist()
    }

    @Test fun nothingIsOfferedWhenItCantBeTold() {
        val b = Backend(null)
        rule.setContent { KlippTheme { ProjectsScreen(b) {} } }
        rule.waitForIdle()
        openDialog("p2")
        rule.onNodeWithTag("projectCache:size").assertTextContains(Str.t(R.string.project_cache_unknown))
        rule.onNodeWithTag("projectCache:clear").assertIsNotEnabled()
    }
}
