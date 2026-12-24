package se.gendut.klipp

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.GradeNode
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask

/** The green screen's eyedropper: the color comes from the clip's own frame, and is set as one undo step. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ChromaPickTest {
    @get:Rule val rule = createComposeRule()

    private val left = 0x1EA046
    private val right = 0xC83214
    private val file = Uri.parse("file:///m/screen.mp4")
    private var info: ColorClip? = ColorClip(1L, "c", 0f, 8f, file, 10.0, 0, item = 3)
    private val undo = mutableListOf<() -> Unit>()
    private val redo = mutableListOf<() -> Unit>()
    private val asked = mutableListOf<Float>()

    /** Left half one color, right half another. */
    private fun picture(): Bitmap = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888).apply {
        for (y in 0 until height) for (x in 0 until width) setPixel(x, y, (if (x < width / 2) left else right) or (0xFF shl 24))
    }

    private fun grades(layer: LayerFx? = null) = GradeState().apply {
        clipInfo = { id -> info?.takeIf { it.id == id } }
        if (layer != null) set(1L, ClipGrade(nodes = listOf(GradeNode(1, "graded"), GradeNode(2)), layer = layer))
        history = { _, u, r -> undo += u; redo += r }
    }

    private fun open(gs: GradeState, st: EditorState = editor(), load: suspend () -> ImageBitmap? = { picture().asImageBitmap() }) {
        rule.setContent {
            KlippTheme {
                CompositionLocalProvider(LocalGradeState provides gs, LocalChromaFrame provides { _, _, t -> asked += t; load() }) {
                    Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } }
                }
            }
        }
        rule.waitForIdle()
        rule.onNodeWithTag("propTab:key").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:pick").performScrollTo().performClick(); rule.waitForIdle()
    }

    private fun editor() = EditorState().apply {
        props = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
        selected = 1L; inspecting = true; playhead = 2f
    }

    private fun tap(x: Float) {
        rule.onNodeWithTag("key:pick:picture").performTouchInput { click(Offset(width * x, height * 0.5f)) }
        rule.waitForIdle()
    }

    private fun key(gs: GradeState) = gs.of(1L).layer?.key

    @Test fun theColorIsTheMeanAroundThePlace() {
        val b = picture()
        assertEquals(left, ChromaPick.sample(b, 0.25f, 0.5f))
        assertEquals(right, ChromaPick.sample(b, 0.75f, 0.5f))
        // the corners and outside: the pixels that are there
        assertEquals(left, ChromaPick.sample(b, 0f, 0f))
        assertEquals(right, ChromaPick.sample(b, 1f, 1f))
        // one noisy pixel of 25 hardly shows
        b.setPixel(20, 20, 0xFFFFFFFF.toInt())
        val c = ChromaPick.sample(b, 20.5f / 80, 20.5f / 40)!!
        assertTrue("%06x".format(c), kotlin.math.abs((c shr 16 and 255) - 0x1E) <= 10 && kotlin.math.abs((c and 255) - 0x46) <= 10)
    }

    @Test fun transparentPixelsDontCount() {
        val b = picture()
        for (y in 0 until 40) for (x in 0 until 20) b.setPixel(x, y, 0)
        assertNull(ChromaPick.sample(b, 0.05f, 0.5f))
        // at the edge of the empty part: only the picture's own color, not darkened by it
        assertEquals(left, ChromaPick.sample(b, 20.5f / 80, 0.5f))
    }

    @Test fun theTimeIsTheClipsOwnFrame() {
        val c = info!!
        assertEquals(12.0, ChromaPick.sourceTime(c, 2f), 1e-4)
        assertEquals(14.0, ChromaPick.sourceTime(c.copy(speed = 2.0), 2f), 1e-4)
        assertEquals(16.0, ChromaPick.sourceTime(c.copy(reverse = true), 2f), 1e-4)
        assertEquals(11.5, ChromaPick.sourceTime(c.copy(hold = 11.5), 2f), 1e-9)
        // the playhead outside the clip: its first and last frame, never the material after its end
        assertEquals(10.0, ChromaPick.sourceTime(c.copy(start = 4f, end = 8f), 1f), 1e-4)
        assertTrue(ChromaPick.sourceTime(c, 20f) < 18.0)
        assertTrue(ChromaPick.sourceTime(c.copy(reverse = true), 0f) < 18.0)
    }

    @Test fun aTapAndUseSetsTheKeyInOneUndoStepAndKeepsTheRest() {
        val before = LayerFx(key = ChromaKey(tolerance = 0.2f, softness = 0.3f, spill = 0.4f), mask = LayerMask(w = 0.5f), blend = BlendMode.SCREEN)
        val gs = grades(before)
        val nodes = gs.of(1L).nodes
        val st = editor().apply { playing = true }
        open(gs, st)
        assertFalse("paused on the frame", st.playing)
        assertEquals(1, asked.size)
        assertEquals(2f, asked[0], 0.1f)
        rule.onNodeWithTag("key:pick:use").assertIsNotEnabled()
        tap(0.75f)
        rule.onNodeWithTag("key:pick:color").assertTextEquals("#C83214")
        // another place instead; nothing is set until it is confirmed
        tap(0.25f)
        rule.onNodeWithTag("key:pick:color").assertTextEquals("#1EA046")
        assertEquals(before, gs.of(1L).layer)
        assertTrue(undo.isEmpty())
        rule.onNodeWithTag("key:pick:use").assertIsEnabled().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:pick:picture").assertDoesNotExist()
        val picked = before.copy(key = before.key!!.copy(color = left or (0xFF shl 24)))
        assertEquals(picked, gs.of(1L).layer)
        assertEquals("the grade is untouched", nodes, gs.of(1L).nodes)
        assertEquals(1, undo.size)
        rule.runOnIdle { undo[0]() }
        assertEquals(before, gs.of(1L).layer)
        rule.runOnIdle { redo[0]() }
        assertEquals(picked, gs.of(1L).layer)
    }

    @Test fun fromOffTheKeyComesOnWithThePickedColor() {
        val gs = grades()
        open(gs)
        tap(0.25f)
        rule.onNodeWithTag("key:pick:use").performClick(); rule.waitForIdle()
        assertEquals(ChromaKey(color = left or (0xFF shl 24)), key(gs))
        assertEquals(1, undo.size)
    }

    @Test fun cancelChangesNothing() {
        val gs = grades()
        open(gs)
        tap(0.25f)
        rule.onNodeWithTag("key:pick:cancel").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:pick:picture").assertDoesNotExist()
        assertNull(key(gs))
        assertTrue(undo.isEmpty())
    }

    @Test fun closedWhileThePictureIsFetchedNothingComesLater() {
        val gs = grades()
        val late = CompletableDeferred<ImageBitmap?>()
        open(gs) { late.await() }
        rule.onNodeWithTag("key:pick:message").assertTextEquals("Hämtar bilden…")
        rule.onNodeWithTag("key:pick:use").assertIsNotEnabled()
        rule.onNodeWithTag("key:pick:cancel").performClick(); rule.waitForIdle()
        late.complete(picture().asImageBitmap()); rule.waitForIdle()
        rule.onNodeWithTag("key:pick:picture").assertDoesNotExist()
        assertNull(key(gs))
    }

    @Test fun aPictureThatCantBeReadIsSaidAndTriedAgain() {
        val gs = grades()
        var n = 0
        open(gs) { when (n++) { 0 -> null; 1 -> error("decoder"); else -> picture().asImageBitmap() } }
        rule.onNodeWithTag("key:pick:message").assertTextEquals("Klippets bild gick inte att läsa.")
        rule.onNodeWithTag("key:pick:retry").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:pick:message").assertTextEquals("Klippets bild gick inte att läsa.")
        rule.onNodeWithTag("key:pick:retry").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:pick:retry").assertDoesNotExist()
        tap(0.25f)
        rule.onNodeWithTag("key:pick:use").assertIsEnabled()
    }

    /** The clip's file was replaced, or another project opened, under the open dialog: the old picture's color isn't set. */
    @Test fun aColorOfAnotherFileIsNotSet() {
        val gs = grades()
        open(gs)
        tap(0.25f)
        info = info!!.copy(uri = Uri.parse("file:///m/other.mp4"))
        rule.onNodeWithTag("key:pick:use").performClick(); rule.waitForIdle()
        assertNull(key(gs))
        assertTrue(undo.isEmpty())
        rule.onNodeWithTag("key:pick:message").assertTextEquals("Klippet har ändrats. Stäng och öppna pipetten igen.")
        rule.onNodeWithTag("key:pick:use").assertIsNotEnabled()
    }
}
