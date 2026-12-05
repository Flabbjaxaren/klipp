package se.gendut.klipp

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextEquals
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Auto reframe's row on a clip's card. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ReframeRowTest {
    @get:Rule val rule = createComposeRule()

    private fun shown(vararg tags: String) = tags.filter { rule.onAllNodesWithTag(it).fetchSemanticsNodes().isNotEmpty() }.toSet()

    private fun row(frozen: Boolean, busy: Boolean, message: String? = null, own: Boolean = false) = rule.setContent {
        KlippTheme { Column { ReframeRow(frozen, busy, if (busy) 0.4f else null, message, own, {}, {}, {}) } }
    }

    @Test fun aMovingClipHasTheButtons() {
        row(frozen = false, busy = false)
        assertEquals(setOf("reframe:start", "followPerson:open", "reframe:msg"), shown("reframe:start", "followPerson:open", "reframe:msg", "reframe:cancel", "reason:reframeFreeze"))
    }

    @Test fun aFreezeFrameHasTheReasonOnly() {
        row(frozen = true, busy = false, message = "another clip's")
        assertEquals(setOf("reason:reframeFreeze"), shown("reframe:start", "followPerson:open", "reframe:msg", "reframe:cancel", "reason:reframeFreeze"))
    }

    /** M6: a clip made a freeze frame while its reframe ran: the card hid the reframe's Cancel and progress. */
    @Test fun aReframeRunningOnAClipMadeAFreezeFrameKeepsItsCancel() {
        row(frozen = true, busy = true)
        assertEquals(setOf("reason:reframeFreeze", "reframe:cancel"), shown("reframe:start", "followPerson:open", "reframe:cancel", "reason:reframeFreeze"))
    }

    /** M6: … and how it went never showed there. */
    @Test fun itsMessageShowsWhenItEnds() {
        row(frozen = true, busy = false, message = "Följer ansiktet (12 nyckelbilder)", own = true)
        rule.onNodeWithTag("reframe:msg").assertTextEquals("Följer ansiktet (12 nyckelbilder)")
    }

    /** Review of M6: a moving clip's card showed how another clip's reframe went; only a freeze frame's was its own. */
    @Test fun aMovingClipShowsOnlyItsOwnMessage() {
        val hint = androidx.test.core.app.ApplicationProvider.getApplicationContext<android.content.Context>().getString(R.string.reframe_hint)
        row(frozen = false, busy = false, message = "another clip's", own = false)
        rule.onNodeWithTag("reframe:msg").assertTextEquals(hint)
    }

    @Test fun aMovingClipShowsItsOwnMessage() {
        row(frozen = false, busy = false, message = "Följer ansiktet (12 nyckelbilder)", own = true)
        rule.onNodeWithTag("reframe:msg").assertTextEquals("Följer ansiktet (12 nyckelbilder)")
    }
}
