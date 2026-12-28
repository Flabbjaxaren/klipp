package se.gendut.klipp

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import androidx.compose.ui.unit.width
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The top bar's workspaces on a 640×320 dp phone on its side, where the bar is about 288 dp wide: "Redigera" took the room
 * of the sound icon (at 2× of the color icon too). Every icon is whole now; the current one's name shows where it fits.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w640dp-h320dp-land-xhdpi")
class WorkspacesNarrowTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()

    private val names = listOf("Redigera", "Färg", "Ljud")
    private var barW by mutableStateOf(NARROW)
    private var fontScale by mutableFloatStateOf(1f)
    private var page by mutableFloatStateOf(0f)

    private fun show() {
        assertEquals("the test's language", names, MODES.map { rule.activity.getString(it) })
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                KlippTheme { Box(Modifier.width(barW)) { TopBar({ page }, { page = it.toFloat() }, {}, {}) } }
            }
        }
    }

    private fun pick(i: Int) {
        rule.onNodeWithTag("modeTab:$i").performClick()
        rule.waitForIdle()
        assertEquals("picked", i.toFloat(), page, 0f)
    }

    /** All the tabs in order inside the row, each with its whole icon and its name for a screen reader, [current] marked. */
    private fun tabsAreWhole(what: String, current: Int) {
        val row = rule.onNodeWithTag("modes").getUnclippedBoundsInRoot()
        val tabs = names.indices.map { rule.onNodeWithTag("modeTab:$it").getUnclippedBoundsInRoot() }
        assertTrue("$what: inside $row: $tabs", tabs.first().left >= row.left - SLACK && tabs.last().right <= row.right + SLACK)
        tabs.zipWithNext { a, b -> assertTrue("$what: $a before $b", a.right <= b.left + SLACK) }
        for ((i, name) in names.withIndex()) {
            val tab = tabs[i]
            assertTrue("$what: $name is wide enough to press: $tab", tab.width >= 44.dp - SLACK)
            val icon = rule.onNode(hasContentDescription(name) and hasAnyAncestor(hasTestTag("modeTab:$i")), useUnmergedTree = true).getUnclippedBoundsInRoot()
            assertEquals("$what: $name's icon", 20f, icon.width.value, 0.6f)
            assertEquals("$what: $name's icon", 20f, icon.height.value, 0.6f)
            assertTrue("$what: $name's icon $icon inside $tab", icon.left >= tab.left + 12.dp - SLACK && icon.right <= tab.right - 12.dp + SLACK)
            val node = rule.onNodeWithTag("modeTab:$i").assertContentDescriptionContains(name)
            if (i == current) node.assertIsSelected() else node.assertIsNotSelected()
        }
    }

    /** The names seen in the row; each that is seen is whole. */
    private fun namesSeen(what: String): List<String> = names.filterIndexed { i, name ->
        val found = rule.onAllNodes(hasText(name) and hasAnyAncestor(hasTestTag("modeTab:$i")), useUnmergedTree = true).fetchSemanticsNodes()
        for (n in found) {
            val out = ArrayList<TextLayoutResult>()
            rule.runOnUiThread { n.config[SemanticsActions.GetTextLayoutResult].action!!(out) }
            val needs = out.single().multiParagraph.maxIntrinsicWidth
            assertTrue("$what: $name is cut: $needs in ${n.size}", needs <= n.size.width + 1f)
        }
        found.isNotEmpty()
    }

    private fun eachWorkspace(width: androidx.compose.ui.unit.Dp, scale: Float, seen: (Int) -> List<String>) {
        rule.runOnIdle { barW = width; fontScale = scale }
        rule.waitForIdle()
        // (Edit last too: come back to, not only as it opens)
        for (i in listOf(0, 1, 2, 0)) {
            pick(i)
            val what = "$width, text at $scale, ${names[i]}"
            tabsAreWhole(what, i)
            assertEquals("$what: names", seen(i), namesSeen(what))
        }
    }

    @Test fun everyIconIsWholeInANarrowBar() {
        show()
        // (the short names fit beside the icons, "Redigera" doesn't)
        eachWorkspace(NARROW, 1f) { if (it == 0) emptyList() else listOf(names[it]) }
    }

    @Test fun everyIconIsWholeInANarrowBarWithDoubleText() {
        show()
        eachWorkspace(NARROW, 2f) { emptyList() }
    }

    /** With room the current one has its name, as before, at both text sizes. */
    @Test fun theNameShowsWhereItFits() {
        show()
        for (scale in listOf(1f, 2f)) eachWorkspace(411.dp, scale) { listOf(names[it]) }
    }

    /** Dragging along the narrow row still steps through the workspaces. */
    @Test fun draggingStepsInANarrowBar() {
        show()
        rule.onNodeWithTag("modes").performTouchInput {
            val item = width / MODES.size.toFloat()
            val from = Offset(item * 0.5f, height / 2f)
            down(from)
            for (i in 1..20) { advanceEventTime(30); moveTo(Offset(from.x + item * 2f * i / 20, from.y)) }
            advanceEventTime(300)
            up()
        }
        rule.waitForIdle()
        assertEquals(2f, page, 0f)
        tabsAreWhole("dragged to Ljud", 2)
    }

    private companion object {
        /** The bar's width on the AVD. */
        val NARROW = 288.dp
        val SLACK = 0.6.dp
    }
}
