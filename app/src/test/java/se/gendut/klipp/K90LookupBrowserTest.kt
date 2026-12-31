package se.gendut.klipp

import android.graphics.Bitmap
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.K75PropsPaint.shows
import se.gendut.klipp.engine.LutStore
import java.io.File

/** The LUT list, as a strip and as a grid: choosing one, selecting several, deleting them, and what its cards show. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w1280dp-h900dp-mdpi")
class K90LookupBrowserTest {
    @get:Rule val rule = createComposeRule()

    private lateinit var dir: File
    private var selected by mutableStateOf<String?>(null)
    private val picks = ArrayList<String?>()
    private var imports = 0

    @Before fun setUp() {
        dir = K90LookupLuts.open(RuntimeEnvironment.getApplication())
        for (n in listOf("Alfa", "Beta", "Natt/Blå", "Natt/Grå")) K90LookupLuts.put(dir, n)
        LutStore.init(RuntimeEnvironment.getApplication())
    }
    @After fun tearDown() = K90LookupLuts.close()

    private fun show(grid: Dp? = null, preview: LutPreview? = null, import: Boolean = true) {
        rule.setContent {
            KlippTheme {
                Box(Modifier.width(if (grid != null) 400.dp else 1280.dp)) {
                    LutBrowser(selected, { picks += it; selected = it }, preview, if (import) ({ imports++ }) else null, gridHeight = grid) { Text("under korten") }
                }
            }
        }
        rule.waitForIdle()
    }

    private fun card(n: String?) = rule.onNodeWithTag("nodeLut:${n ?: "none"}")
    private fun tap(n: String?) { card(n).performClick(); rule.waitForIdle() }
    private fun hold(n: String) { card(n).performTouchInput { longClick() }; rule.waitForIdle() }
    private fun press(text: String) { rule.onNodeWithText(text).performClick(); rule.waitForIdle() }
    private fun inDialog(text: String) { rule.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog())).performClick(); rule.waitForIdle(); K90LookupLuts.idle(); rule.waitForIdle() }
    private fun count(n: Int) = rule.onNodeWithText("$n valda").assertExists()
    private fun gone(text: String) = rule.onNodeWithText(text).assertDoesNotExist()
    private val hint = "Håll på en LUT för att välja flera (tryck sedan på ett gruppnamn för hela gruppen)"

    /** Everything a selection can do, the same in the strip and in the grid. */
    private fun selectAndDelete() {
        tap("Alfa"); tap(LutStore.BLEACH); tap(null); tap("Alfa")
        assertEquals(listOf("Alfa", LutStore.BLEACH, null, "Alfa"), picks)
        rule.onNodeWithText(hint).assertExists()
        // a group's name does nothing until something is selected; a built-in LUT can't be
        press("Natt"); hold(LutStore.BLEACH)
        card(null).assertExists(); gone("1 valda")
        picks.clear()

        hold("Beta"); count(1)
        card(null).assertDoesNotExist(); gone(hint)
        tap("Alfa"); count(2); tap("Alfa"); count(1)
        tap(LutStore.TEAL_ORANGE); count(1)
        press("Inbyggda"); count(1)
        press("Natt"); count(3); press("Natt"); count(1)
        tap("Natt/Grå"); press("Natt"); count(3) // (part of the group selected: the rest too)
        press("Avbryt"); gone("3 valda"); card(null).assertExists()

        hold("Beta"); press("Alla importerade"); count(4)
        press("Ta bort")
        rule.onNodeWithText("Ta bort 4 LUT:ar?").assertExists()
        inDialog("Avbryt")
        gone("Ta bort 4 LUT:ar?"); count(4)
        assertTrue(File(dir, "Alfa.cube").exists())
        press("Avbryt")

        // one that isn't in use: the clip keeps its LUT
        hold("Beta"); press("Ta bort"); inDialog("Ta bort")
        assertFalse(File(dir, "Beta.cube").exists())
        card("Beta").assertDoesNotExist(); card(null).assertExists()
        assertEquals("selecting and deleting picked nothing", emptyList<String?>(), picks)
        // the one in use among them: none is used, and the hint goes with the last imported one
        hold("Alfa"); press("Alla importerade"); count(3); press("Ta bort"); inDialog("Ta bort")
        assertEquals(listOf<String?>(null), picks)
        assertEquals(listOf(LutStore.TEAL_ORANGE, LutStore.BLEACH), LutStore.names.toList())
        assertFalse(File(dir, "Natt").exists())
        gone("Natt"); gone(hint)
    }

    @Test fun severalAreSelectedAndDeletedInTheStrip() {
        show()
        press("+ Importera .cube / .zip"); assertEquals(1, imports)
        selectAndDelete()
    }

    @Test fun severalAreSelectedAndDeletedInTheGrid() {
        show(grid = 800.dp)
        rule.onNodeWithText("under korten").assertIsDisplayed()
        rule.onNodeWithTag("lut:import").performClick(); assertEquals(1, imports)
        hold("Alfa"); rule.onNodeWithTag("lut:import").assertDoesNotExist(); press("Avbryt")
        selectAndDelete()
    }

    @Test fun withoutImportThereIsNoButton() {
        show(import = false)
        gone("+ Importera .cube / .zip")
        card("Natt/Blå").assertIsDisplayed()
    }

    @Test fun anEmptyLibraryStillOffersNoneAndImport() {
        LutStore.names.clear()
        show(grid = 400.dp)
        tap(null); assertEquals(listOf<String?>(null), picks)
        rule.onNodeWithTag("lut:import").performClick(); assertEquals(1, imports)
        rule.onNodeWithText("Inbyggda").assertIsDisplayed(); gone(hint)
    }

    private fun many() {
        for (i in 10..39) K90LookupLuts.put(dir, "L$i")
        LutStore.delete(emptyList()); K90LookupLuts.idle()
    }

    @Test fun theGridOpensAtTheLutInUse() {
        many(); selected = "L30"
        show(grid = 300.dp)
        card("L30").assertIsDisplayed()
        card(null).assertDoesNotExist()
        rule.onNodeWithTag("lut:import").assertDoesNotExist()
    }

    @Test fun theGridOpensAtTheGroupOfALutInItsFirstRows() {
        many(); selected = "Alfa"
        show(grid = 300.dp)
        rule.onNodeWithText("Importerade").assertIsDisplayed(); card("Alfa").assertIsDisplayed()
        card(null).assertDoesNotExist()
    }

    @Test fun theGridOpensAtItsTopForALutThatIsGone() {
        many(); selected = "Borttagen"
        show(grid = 300.dp)
        card(null).assertIsDisplayed()
    }

    @Test fun theStripOpensAtTheLutInUse() {
        many(); selected = "L30"
        show()
        card("L30").assertIsDisplayed(); card("L29").assertIsDisplayed()
        card(null).assertDoesNotExist()
    }

    private val red = Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.RED) }.asImageBitmap()
    private fun shot(n: String): Bitmap = card(n).captureToImage().asAndroidBitmap()

    /** The mark in the card's corner (its left part, beside the check). */
    private fun Bitmap.mark(c: Color) = shows(c, width - 20f, 13f, 0)

    @Test fun theCardsShowTheirPreviewsAndMarks() {
        selected = "Alfa"
        val asked = ArrayList<String?>()
        show(preview = { asked += it; if (it == "Beta") null else red })
        assertEquals((LutStore.names + null).toSet(), asked.toSet())
        assertTrue("the frame with the LUT", shot("Natt/Blå").shows(Color.Red, 20f, 40f))
        assertFalse("no frame: the name instead", shot("Beta").shows(Color.Red, 20f, 40f))
        assertTrue("in use", shot("Alfa").mark(K.Primary))
        assertTrue("not in use", shot("Natt/Blå").mark(Color.Red))
        hold("Natt/Blå")
        assertTrue("selected for deleting", shot("Natt/Blå").mark(K.Error))
        assertTrue("the one in use isn't marked meanwhile", shot("Alfa").mark(Color.Red))
    }

    /** In the grid the ring alone says which one is in use; the mark is for the selected ones. */
    @Test fun theGridMarksOnlyTheSelected() {
        selected = "Alfa"
        show(grid = 800.dp, preview = { red })
        val a = shot("Alfa")
        assertTrue(a.mark(Color.Red))
        assertTrue("the ring", a.shows(K.Primary, a.width / 2f, 0f, 1))
        hold("Beta")
        assertTrue(shot("Beta").mark(K.Error))
    }

    @Test fun aListFadesOnlyWhileThereIsMore() {
        var more by mutableStateOf(true)
        rule.setContent { Box(Modifier.size(100.dp).testTag("f").background(Color.Red)) { Box(Modifier.fillMaxSize().bottomFade(more).background(Color.Blue)) } }
        fun at(y: Int) = rule.onNodeWithTag("f").captureToImage().asAndroidBitmap().getPixel(50, y)
        assertEquals("above the fade", 255, android.graphics.Color.blue(at(50)))
        assertTrue("half way: both", android.graphics.Color.blue(at(88)) in 90..170)
        assertTrue("the end shows what is behind", android.graphics.Color.red(at(98)) > 200)
        more = false; rule.waitForIdle()
        assertEquals(255, android.graphics.Color.blue(at(98))); assertEquals(0, android.graphics.Color.red(at(98)))
    }
}
