package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What the bridge sees of a Compose screen, and its taps on what it sees. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class K75BridgeScreenTest {
    @get:Rule(order = 0) val rule = createAndroidComposeRule<ComponentActivity>()
    @get:Rule(order = 1) val bridge = K75BridgeCalls()

    private var long by mutableIntStateOf(0)
    private var short by mutableIntStateOf(0)
    private var saved by mutableIntStateOf(0)

    @Before fun setUp() {
        rule.setContent {
            Column {
                Box(Modifier.size(80.dp, 40.dp).clickable { long++ }.testTag("k75:a-long"))
                Box(Modifier.size(80.dp, 40.dp).clickable { short++ }.testTag("k75:a"))
                Box(Modifier.size(80.dp, 40.dp).clickable { saved++ }) { BasicText("Spara filmen") }
                BasicText("Titel", Modifier.testTag("k75:title"))
                BasicTextField("Hav", {}, Modifier.testTag("k75:field"))
                Box(Modifier.size(20.dp).semantics { contentDescription = "Stäng" })
                Box(Modifier.size(0.dp).testTag("k75:hidden"))
                BasicText("   ")
            }
        }
        rule.waitForIdle()
        McpBridge.activity = rule.activity
    }

    private fun seen(filter: String) = bridge.tool("ui_nodes", "filter" to filter).also { assertFalse(it.text, it.error) }.text.lines()
    private fun bounds(line: String) = line.substringAfterLast('[').removeSuffix("]").split(',').map { it.toInt() }

    @Test fun elementsAreListedByTagTextAndDescriptionWithTheirBounds() {
        assertEquals("a tag and a text on one element", "#k75:title \"Titel\"", seen("K75:TITLE").single().substringBefore("  ["))
        assertTrue(seen("k75:field").single().contains("edit:\"Hav\""))
        assertEquals("desc:Stäng", seen("stäng").single().substringBefore("  ["))
        assertEquals("an element without size can't be touched", listOf("nothing matches"), seen("k75:hidden"))
        val all = seen("")
        assertFalse("blank text is nothing to find", all.any { it.startsWith("\" ") })
        assertTrue(all.size >= 6)
        val (l, t, r, b) = bounds(seen("k75:a-long").single())
        assertTrue("$l,$t,$r,$b", r > l && b > t)
        assertTrue("in the order of the screen", bounds(seen("k75:title").single())[1] >= b)
    }

    @Test fun aTapByNameTakesTheExactTagBeforeALongerOne() {
        assertEquals(2, seen("k75:a").size)
        assertFalse(bridge.tool("tap", "node" to "k75:a").error)
        rule.waitForIdle()
        assertEquals(listOf(0, 1, 0), listOf(long, short, saved))
        assertFalse(bridge.tool("tap", "node" to "spara").error)
        rule.waitForIdle()
        assertEquals("by a part of its text", listOf(0, 1, 1), listOf(long, short, saved))
    }

    @Test fun aTapByPixelsHitsWhatIsListedThere() {
        val (l, t, r, b) = bounds(seen("k75:a-long").single())
        assertEquals("tapped (${(l + r) / 2f}, ${(t + b) / 2f})", bridge.tool("tap", "x" to (l + r) / 2.0, "y" to (t + b) / 2.0).text)
        rule.waitForIdle()
        assertEquals(listOf(1, 0, 0), listOf(long, short, saved))
        val none = bridge.tool("tap", "node" to "k75:nowhere")
        assertTrue(none.error)
        assertEquals("IllegalStateException: no element \"k75:nowhere\" on screen", none.text)
        assertTrue(bridge.tool("tap", "x" to 4).error)
        rule.waitForIdle()
        assertEquals("nothing else was touched", listOf(1, 0, 0), listOf(long, short, saved))
    }
}
