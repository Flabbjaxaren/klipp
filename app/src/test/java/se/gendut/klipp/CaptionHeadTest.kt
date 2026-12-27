package se.gendut.klipp

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.text.TextLayoutResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The captions' five tabs: all of them whole on a 360 dp phone, whichever is chosen, and each always in the same place. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35])
class CaptionHeadTest {
    @get:Rule val rule = createComposeRule()

    private val tags = listOf("existing", "write", "speech", "style", "file").map { "capsPart:$it" }
    private var part by mutableStateOf(CaptionsPart.EXISTING)
    private var done = 0

    private fun show() {
        // (as in the app: Write has a Done of its own)
        rule.setContent { KlippTheme { CaptionStyleHead(part, { part = it }, if (part == CaptionsPart.WRITE) null else ({ done++ })) } }
        rule.waitForIdle()
    }
    private fun node(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode()

    /** The name has room for all of its line, sideways and in height, and nothing around it cuts that room. */
    private fun nameIsWhole(tag: String, what: String) {
        val n = rule.onNode(SemanticsMatcher.keyIsDefined(SemanticsActions.GetTextLayoutResult) and hasAnyAncestor(hasTestTag(tag)), useUnmergedTree = true).fetchSemanticsNode()
        val got = arrayListOf<TextLayoutResult>()
        n.config[SemanticsActions.GetTextLayoutResult].action!!(got)
        val t = got.single()
        val p = t.multiParagraph
        val b = n.boundsInRoot
        val all = "$what: \"${t.layoutInput.text}\" takes ${p.maxIntrinsicWidth} x ${p.height}, laid out in ${p.width}, has ${n.size}, seen $b, tab ${node(tag).size}, " +
            "overflow: width ${t.didOverflowWidth}, height ${t.didOverflowHeight}"
        assertEquals("one line. $all", 1, t.lineCount)
        assertTrue("cut sideways. $all", p.maxIntrinsicWidth <= n.size.width + 0.5f)
        assertTrue("cut in height. $all", p.height <= n.size.height + 0.5f)
        assertEquals("its room is cut sideways. $all", n.size.width.toFloat(), b.width, 1f)
        assertEquals("its room is cut in height. $all", n.size.height.toFloat(), b.height, 1f)
        assertFalse("overflow. $all", t.hasVisualOverflow)
    }

    /** Nothing is scrolled here: the tabs are looked at, and pressed, where they are. */
    private fun allFiveInView(done: String) {
        show()
        val dp = rule.density.density
        val right = rule.onRoot().fetchSemanticsNode().boundsInRoot.right
        var places: List<Float>? = null
        for ((i, p) in CaptionsPart.entries.withIndex()) {
            rule.onNodeWithTag(tags[i]).performClick()
            rule.waitForIdle()
            assertEquals("pressed where it is", p, part)
            rule.onNodeWithTag(tags[i]).assertIsSelected()
            for (tag in tags) {
                val what = "$tag with $p chosen"
                rule.onNodeWithTag(tag).assertIsDisplayed()
                val n = node(tag)
                val b = n.boundsInRoot
                assertEquals("$what: whole", n.size.width.toFloat(), b.width, 0.5f)
                assertTrue("$what: in the window: $b", b.left >= 0f && b.right <= right)
                assertTrue("$what: room for a finger: ${n.size}", n.size.width >= 44 * dp - 1f && n.size.height >= 44 * dp - 1f)
                nameIsWhole(tag, what)
            }
            val now = tags.map { node(it).boundsInRoot.left }
            places?.let { assertEquals("no tab moves as $p is chosen", it, now) }
            places = now
            if (p != CaptionsPart.WRITE) {
                val d = node("sheet:done")
                assertEquals(listOf(done), d.config[SemanticsProperties.ContentDescription])
                assertTrue("a finger's room: ${d.size}", d.size.width >= 48 * dp - 1f && d.size.height >= 44 * dp - 1f)
                assertTrue("clear of the tabs", d.boundsInRoot.left >= node(tags.last()).boundsInRoot.right - 0.5f && d.boundsInRoot.right <= right)
            }
        }
        rule.onNodeWithTag("sheet:done").performClick()
        assertEquals(1, this.done)
    }

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h792dp-xxhdpi") fun allFiveInEnglishOnANarrowPhone() = allFiveInView("Done")
    @Test @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi") fun allFiveInSwedishOnANarrowPhone() = allFiveInView("Klar")
    @Test @Config(sdk = [35], qualifiers = "en-rUS-w411dp-h891dp-xxhdpi") fun allFiveInEnglish() = allFiveInView("Done")
    @Test @Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi") fun allFiveInSwedish() = allFiveInView("Klar")

    @Test @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h792dp-xxhdpi") fun largeTextIsScrolled() = scrolled(2f)
    @Test @Config(sdk = [35], qualifiers = "en-rUS-w360dp-h792dp-xxhdpi") fun theLargestTextIsScrolled() = scrolled(3f)
    @Test @Config(sdk = [35], qualifiers = "sv-w360dp-h792dp-xxhdpi") fun theLargestTextIsScrolledInSwedish() = scrolled(3f)

    private fun scrolled(scale: Float) {
        RuntimeEnvironment.setFontScale(scale)
        show()
        for ((i, p) in CaptionsPart.entries.withIndex()) {
            rule.onNodeWithTag(tags[i]).performScrollTo().performClick()
            rule.waitForIdle()
            assertEquals(p, part)
            rule.onNodeWithTag(tags[i]).assertIsDisplayed()
            val n = node(tags[i])
            assertEquals("$p is whole", n.size.width.toFloat(), n.boundsInRoot.width, 1f)
            nameIsWhole(tags[i], "$p at $scale")
        }
    }

    @Test fun theRoomIsSharedOut() {
        val names = listOf(60, 30, 70, 30, 20)
        assertEquals("the most air there is any use for", listOf(84, 54, 94, 54, 44), captionTabWidths(names, 1000, 3, 12, 44))
        for (room in 240..340) {
            val w = captionTabWidths(names, room, 3, 12, 44)
            if (room >= 274) assertTrue("$room: $w", w.sum() <= room)
            assertTrue(w.indices.all { w[it] >= 44 && w[it] >= names[it] + 6 })
        }
        assertTrue("no room: it scrolls", captionTabWidths(names, 200, 3, 12, 44).sum() > 200)
    }
}
