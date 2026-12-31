package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows

/** The color tools' building blocks on their own: the dock's owner, choices, switches and rows in each of their forms. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-mdpi")
class K90LookupControlsTest {
    @get:Rule val rule = createComposeRule()
    private var n by mutableStateOf(0)
    private var clicks = 0

    @Before fun start() { Help.shown = null }
    @After fun end() { Help.shown = null }

    private fun show(content: @Composable () -> Unit) {
        rule.setContent { KlippTheme { Box(Modifier.fillMaxSize().background(K.Bg)) { content() } } }
        rule.waitForIdle()
    }
    private fun to(v: Int) { rule.runOnIdle { n = v }; rule.waitForIdle() }
    private fun tap(tag: String) { rule.onNodeWithTag(tag).performClick(); rule.waitForIdle() }
    private fun gone(tag: String) = rule.onNodeWithTag(tag).assertDoesNotExist()
    private fun bounds(text: String) = rule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot()

    // ------------------------------------------------------------------ the dock

    @Test fun theDockHoldsTheShownToolsControlAndCallsItsDragOff() {
        val dock = ColorDock()
        var off = ""
        show {
            CompositionLocalProvider(LocalColorDock provides dock) {
                Column {
                    // 0: A alone; 1: A on its way out as B comes in; 2: only B
                    if (n < 2) CompositionLocalProvider(LocalToolShown provides (n == 0), LocalDragCancel provides { off += "A" }) {
                        ToolFooter { FooterButton("A$clicks", null, "a") { clicks++ } }
                    }
                    if (n in 1..2) CompositionLocalProvider(LocalDragCancel provides { off += "B" }) {
                        ToolFooter { val cancel = LocalDragCancel.current; FooterButton("B", null, "b") { cancel() } }
                    }
                    ColorDockContent(dock)
                }
            }
        }
        fun inDock(tag: String) {
            val d = rule.onNodeWithTag("colorDock").getUnclippedBoundsInRoot(); val c = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot()
            assertTrue(c.top >= d.top && c.bottom <= d.bottom)
        }
        inDock("a"); tap("a"); assertEquals(1, clicks)
        to(1); gone("a"); inDock("b")
        tap("b"); assertEquals("the tool's own cancel, though the dock lies outside it", "B", off)
        val held = dock.content
        to(2)
        assertEquals("A gone for good leaves B's control", held, dock.content); inDock("b")
        to(3); assertNull("the last tool takes its control along", dock.content); gone("b")
        rule.onNodeWithTag("colorDock").assertExists()
    }

    @Test fun withoutADockTheControlLiesInTheTool() {
        val space = HashMap<String, Dp>()
        show {
            Column {
                ToolFooter { Box(Modifier.size(20.dp).testTag("own")) }
                space["none"] = toolDockSpace()
                CompositionLocalProvider(LocalColorDock provides ColorDock()) {
                    CompositionLocalProvider(LocalBarSpace provides 80.dp) { space["bar"] = toolDockSpace() }
                    CompositionLocalProvider(LocalBarSpace provides 2.dp) { space["low"] = toolDockSpace() }
                }
            }
        }
        assertEquals("eight over it", 8.dp, rule.onNodeWithTag("own").getUnclippedBoundsInRoot().top)
        assertEquals(mapOf("none" to 0.dp, "bar" to 76.dp, "low" to 0.dp), space)
    }

    // ------------------------------------------------------------------ choices

    @Test fun aHeadersPartsSayWhichIsOpenAndInUse() {
        val chosen = ArrayList<Int>()
        show {
            ToolHeader(listOf("Ett", "Två", "Tre"), n, { chosen += it; n = it }, tag = { "part:$it" }, marked = { it != 0 }, markTag = { if (it == 1) "dot:$it" else null }) {
                HeaderIcon(Ic.Reset, "Återställ", "curves:reset") { clicks++ }
            }
        }
        rule.onNodeWithTag("part:0").assertIsSelected()
        rule.onNodeWithTag("dot:1", useUnmergedTree = true).assertExists()
        tap("part:1"); rule.onNodeWithTag("part:1").assertIsSelected(); rule.onNodeWithTag("part:0").assertIsNotSelected()
        rule.onNodeWithTag("dot:1", useUnmergedTree = true).assertExists()
        tap("part:1"); tap("part:2")
        assertEquals(listOf(1, 1, 2), chosen)
        rule.onNodeWithTag("curves:reset").performTouchInput { longClick() }; rule.waitForIdle()
        assertEquals("held: its help, not its action", "Återställ" to Str.raw(R.string.help_tool_reset), Help.shown)
        assertEquals(0, clicks)
        tap("curves:reset"); assertEquals(1, clicks)
    }

    @Test fun aGroupOfPillsAndItsCloserForm() {
        val chosen = ArrayList<Int>()
        show {
            Column {
                PillGroup(listOf("Rund", "Kant"), n, { chosen += it; n = it })
                PillGroup(listOf("Liten", "Stor"), n, {}, tag = { "s:$it" }, compact = true)
                PillGroup(listOf("Liten ", "Stor "), n, {}, tag = { "w:$it" })
                PillGroup(emptyList(), 0, {})
            }
        }
        rule.onNodeWithText("Kant").performClick(); rule.onNodeWithText("Kant").performClick(); rule.waitForIdle()
        assertEquals(listOf(1, 1), chosen)
        rule.onNodeWithText("Kant").assertIsSelected(); rule.onNodeWithTag("s:1").assertIsSelected()
        fun wide(tag: String) = rule.onNodeWithTag(tag).getUnclippedBoundsInRoot().let { it.right - it.left }
        assertTrue(wide("s:0") < wide("w:0"))
    }

    @Test fun anOptionsChoicesGoUnderItsNameWhenTheyDoNotFit() {
        show { Box(Modifier.width(if (n == 0) 300.dp else 120.dp)) { OptionRow("Storlek") { Box(Modifier.size(100.dp, 40.dp).testTag("g")) } } }
        fun group() = rule.onNodeWithTag("g").getUnclippedBoundsInRoot()
        assertEquals("at the right", 300.dp, group().right)
        val name = bounds("Storlek")
        assertTrue("on one line", name.top > group().top && name.bottom < group().bottom)
        to(1)
        assertEquals("under, from the left", 0.dp, group().left)
        assertTrue(group().top >= bounds("Storlek").bottom + 5.dp)
    }

    @Test fun aChoiceFromAListOnARow() {
        var value by mutableStateOf<String?>(null)
        var chosen by mutableStateOf("a")
        val options = listOf(Opt("a", "Ett", hint = "Det första", key = "ett"), Opt("b", "Två", enabled = false), Opt("c", "Tre"))
        show { DropRow("Papper", options, chosen, "k90", value = value) { chosen = it } }
        fun row() = rule.onNodeWithTag("k90")
        row().assertTextContains("Ett"); gone("k90:menu")
        tap("k90")
        rule.onNodeWithTag("k90:ett").assertTextContains("Det första")
        rule.onNodeWithTag("k90:1").assertIsNotEnabled().performTouchInput { click() }; rule.waitForIdle()
        assertEquals("a", chosen); rule.onNodeWithTag("k90:2").assertIsEnabled()
        tap("k90:2")
        assertEquals("c", chosen); gone("k90:menu"); row().assertTextContains("Tre")
        value = "Eget"; rule.waitForIdle(); row().assertTextContains("Eget")
        value = null; chosen = "okänd"; rule.waitForIdle()
        row().assertTextContains("–")
    }

    // ------------------------------------------------------------------ switches and buttons

    @Test fun switchesSayTheirStateAndADisabledIconDoesNothing() {
        show {
            Column {
                HeaderToggle("Invertera", n == 1, "win:inv") { n = 1 - n }
                HeaderSwitch(n == 1, "Film", "k90:switch") { n = 1 - n }
                HeaderIcon(Ic.Reset, "Återställ", "k90:icon", enabled = n == 1) { clicks++ }
            }
        }
        fun says(s: String) { for (t in listOf("win:inv", "k90:switch")) rule.onNodeWithTag(t).assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, s)) }
        says("Av")
        rule.onNodeWithTag("k90:icon").assertIsNotEnabled().performTouchInput { click() }; assertEquals(0, clicks)
        tap("win:inv"); says("På")
        tap("k90:icon"); assertEquals(1, clicks)
        tap("k90:switch"); says("Av")
        rule.onNodeWithTag("win:inv").performTouchInput { longClick() }; rule.waitForIdle()
        assertEquals("Invertera", Help.shown?.first); says("Av")
        Help.shown = null
        rule.onNodeWithTag("k90:switch").performTouchInput { longClick() }; rule.waitForIdle()
        assertNull("no help for it", Help.shown)
    }

    @Test fun theDocksButtonIsFilledWhenItIsTheStepOrWaits() {
        show { FooterButton("Välj färg", if (n == 0) null else Ic.Reset, "qual:pick", Modifier.width(300.dp), primary = n == 1, on = n == 2) { clicks++ } }
        fun filled() = rule.onNodeWithTag("qual:pick").captureToImage().asAndroidBitmap().let { b ->
            assertTrue(b.shows(if (n == 0) K.Bg else K.Primary, 20f, b.height / 2f, 1)); b.shows(K.Primary, 20f, b.height / 2f, 1)
        }
        assertEquals(false, filled())
        val alone = bounds("Välj färg").left
        to(1); assertEquals(true, filled())
        assertTrue("the icon before the name", bounds("Välj färg").left > alone)
        to(2); assertEquals(true, filled())
        tap("qual:pick"); assertEquals(1, clicks)
        rule.onNodeWithTag("qual:pick").performTouchInput { longClick() }; rule.waitForIdle()
        assertNotNull(Help.shown); assertEquals(1, clicks)
    }

    // ------------------------------------------------------------------ texts and rows

    @Test fun theDocksTextHasItsValueAndHint() {
        show { FooterText("Punkt", if (n and 1 != 0) "0,50" else null, if (n and 2 != 0) "Dra uppåt" else null, "k90:text") }
        for (i in 0..3) {
            to(i)
            rule.onNodeWithText("Punkt").assertExists()
            if (i and 1 != 0) assertTrue(bounds("0,50").left >= bounds("Punkt").right) else rule.onNodeWithText("0,50").assertDoesNotExist()
            if (i and 2 != 0) assertTrue(bounds("Dra uppåt").top >= bounds("Punkt").bottom) else rule.onNodeWithText("Dra uppåt").assertDoesNotExist()
        }
    }

    @Test fun aFoldedRowOpensAsACardOrAPlainLine() {
        var open by mutableStateOf(false)
        show { FoldRow("Läge", if (open) "öppen" else "stängd", open, "k90:fold", card = n == 0) { open = !open } }
        assertEquals("a card has a margin", 14.dp, bounds("Läge").left)
        tap("k90:fold"); rule.onNodeWithTag("k90:fold").assertTextContains("öppen")
        to(1); assertEquals("a plain line has none", 0.dp, bounds("Läge").left)
        tap("k90:fold"); rule.onNodeWithTag("k90:fold").assertTextContains("stängd")
    }
}
