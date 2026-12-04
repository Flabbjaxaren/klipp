package se.gendut.klipp

import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * What the live preview keeps between compositions belongs to the project it was made in ([ForProject]). The graded
 * stills are kept while the preview rests (so a rebuild shows the last graded picture at once), and they were found by
 * clip id alone – but clip ids start at 1 in every project, and the projects page opens another project with the
 * preview still in place: the other project's graded picture was shown for a clip with the same id.
 *
 * The content here is LivePreview's pattern in small: a map remembered at the top, filled by one grading per clip
 * (`key(id) { LaunchedEffect(Unit) }`) that lives as long as the clip is in sight, and read for what is drawn.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LivePreviewProjectTest {
    @get:Rule val rule = createComposeRule()

    private var project by mutableStateOf("a")
    private var other by mutableStateOf(0)
    private val grades = mapOf("a" to CompletableDeferred<String>(), "b" to CompletableDeferred())
    private var shown: String? = null

    private fun host() = rule.setContent {
        ForProject(project) {
            val graded = remember { mutableStateMapOf<Long, String>() }
            val p = project
            key(1L) {
                LaunchedEffect(Unit) { graded[1L] = grades.getValue(p).await() }
            }
            // (something else the preview reads: a recomposition within the project)
            @Suppress("UNUSED_EXPRESSION") other
            val img = graded[1L]
            SideEffect { shown = img }
        }
    }

    @Test fun anotherProjectsGradedStillIsNotShownForTheSameClipId() {
        host()
        rule.runOnIdle { grades.getValue("a").complete("graded in a") }
        rule.waitForIdle()
        assertEquals("graded in a", shown)
        // project b opens, its clip 1 not graded yet: nothing graded to show – not a's picture
        rule.runOnIdle { project = "b" }
        rule.waitForIdle()
        assertNull("project b showed project a's graded still for clip 1", shown)
        rule.runOnIdle { grades.getValue("b").complete("graded in b") }
        rule.waitForIdle()
        assertEquals("graded in b", shown)
    }

    @Test fun aGradingOfTheProjectLeftNeverLandsInTheNewOne() {
        host()
        // a's grading is still running when b opens; it finishes afterwards
        rule.runOnIdle { project = "b" }
        rule.waitForIdle()
        rule.runOnIdle { grades.getValue("a").complete("graded in a") }
        rule.waitForIdle()
        assertNull("project a's late grading was shown in project b", shown)
        rule.runOnIdle { grades.getValue("b").complete("graded in b") }
        rule.waitForIdle()
        assertEquals("graded in b", shown)
    }

    @Test fun withinAProjectTheKeptStillStays() {
        host()
        rule.runOnIdle { grades.getValue("a").complete("graded in a") }
        rule.waitForIdle()
        rule.runOnIdle { other++ }
        rule.waitForIdle()
        assertEquals("graded in a", shown)
    }
}
