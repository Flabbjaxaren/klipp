package se.gendut.klipp

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * F51: auto reframe and Follow person analysed the moving stretch of the file behind a freeze frame – keyframes for
 * frames the clip never shows. A freeze frame now gets neither: the dock doesn't offer them, the clip's card gives the
 * reason, and the jobs refuse it when started (with the same reason) – AnalysisGuard.reframeBlocked.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class FreezeFrameReframeTest {
    @get:Rule val rule = createComposeRule()
    private val ctx get() = ApplicationProvider.getApplicationContext<android.content.Context>()

    @Before fun advanced() { ctx.getSharedPreferences("klipp", 0).edit().putString("appMode", "advanced").commit() }

    @Test fun theRuleRefusesAFreezeFrameWithItsReason() {
        assertNull(AnalysisGuard.reframeBlocked(null))
        val why = AnalysisGuard.reframeBlocked(2.0)
        assertEquals(Str.t(R.string.analysis_freeze_frame), why)
        assertTrue(why!!.contains("frysbild", ignoreCase = true))
    }

    private fun clip(id: Long, hold: Boolean) =
        Clip(id, "c$id", ClipKind.VIDEO, 2, (id - 1) * 10f, 10f, 0f, 100f, 0, item = id, hold = hold, holdAt = if (hold) 2f else null)

    private fun offered(st: EditorState, id: Long): Set<String> {
        st.selected = id
        rule.waitForIdle()
        val tags = listOf("ctx:reframe", "ctx:followPerson")
        val seen = tags.filter { t -> rule.onAllNodesWithTag(t).fetchSemanticsNodes().isNotEmpty() }.toMutableSet()
        if (rule.onAllNodesWithTag("ctx:more").fetchSemanticsNodes().isNotEmpty()) {
            rule.onNodeWithTag("ctx:more").performSemanticsAction(SemanticsActions.OnClick); rule.waitForIdle()
            seen += tags.filter { t -> rule.onAllNodesWithTag(t).fetchSemanticsNodes().isNotEmpty() }
        }
        st.selected = null
        rule.waitForIdle()
        return seen
    }

    @Test fun theDockOffersThemForMovingVideoOnly() {
        val asked = mutableListOf<Long>()
        val st = EditorState(listOf(clip(1, hold = false), clip(2, hold = true))).apply {
            props = FakeProps(); onReframe = { asked += it }; onFollowPerson = { asked += it }
        }
        rule.setContent { KlippTheme { KlippApp(st) } }
        rule.waitForIdle()
        assertEquals("a moving clip", setOf("ctx:reframe", "ctx:followPerson"), offered(st, 1))
        assertFalse("offered for a freeze frame", offered(st, 2).any())
    }
}
