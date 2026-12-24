package se.gendut.klipp

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import se.gendut.klipp.engine.AudioStreams
import se.gendut.klipp.engine.ChromaKey
import se.gendut.klipp.engine.ClipGrade
import se.gendut.klipp.engine.CompositionBuilder
import se.gendut.klipp.engine.ExportSettings
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerFxEffect
import se.gendut.klipp.engine.LiveGrades
import se.gendut.klipp.engine.Snapshot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The chroma key on any color (F0242): the math, the ready-made colors as before, saving, export, undo and the panel. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class ChromaColorTest {
    @get:Rule val rule = createComposeRule()

    @Before fun checkedInTime() { AudioStreams.timingForTest = { AudioStreams.Timing.REGULAR } }
    @After fun noTimingHook() { AudioStreams.timingForTest = null }

    private fun argb(c: Int) = c or (0xFF shl 24)
    private fun rgb(c: Int, k: Float = 1f) = floatArrayOf(((c shr 16) and 255) / 255f * k, ((c shr 8) and 255) / 255f * k, (c and 255) / 255f * k)

    @Test fun anyClearColorIsRemovedAndTheRestStays() {
        for (c in listOf(0xE01020, 0xFF00FF, 0xFFD400, 0x00C8C8, 0x7A20E0)) {
            val k = ChromaKey(argb(c))
            val name = "%06x".format(c)
            assertFalse(name, k.neutral)
            assertEquals("$name itself", 0f, k.apply(rgb(c)), 0.02f)
            assertEquals("$name in shadow", 0f, k.apply(rgb(c, 0.7f)), 0.02f)
            for (o in listOf(0xFFFFFF, 0x808080, 0x000000, c xor 0xFFFFFF)) assertEquals("$name keeps %06x".format(o), 1f, k.apply(rgb(o)), 0.02f)
        }
    }

    @Test fun whiteGrayAndBlackAreRemovedByBrightnessWithoutSpill() {
        val white = ChromaKey(argb(0xFFFFFF)); val gray = ChromaKey(argb(0x808080)); val black = ChromaKey(argb(0x000000))
        for (k in listOf(white, gray, black)) { assertTrue(k.neutral); assertEquals(-1, k.spillFrom) }
        assertEquals(0f, white.apply(rgb(0xFFFFFF)), 1e-6f)
        assertEquals("over white", 0f, white.apply(floatArrayOf(1.3f, 1.3f, 1.3f)), 1e-6f)
        for (o in listOf(0xE0AC90, 0x00B140, 0x000000)) assertEquals("%06x".format(o), 1f, white.apply(rgb(o)), 0.02f)
        assertEquals(0f, gray.apply(rgb(0x909090)), 1e-6f)
        assertEquals(1f, gray.apply(rgb(0xFFFFFF)), 1e-6f)
        assertEquals(0f, black.apply(rgb(0x000000)), 1e-6f)
        assertEquals(1f, black.apply(rgb(0xFFFFFF)), 1e-6f)
        // a green thing in the picture keeps its color
        val px = floatArrayOf(0.2f, 0.7f, 0.3f)
        white.apply(px)
        assertEquals(listOf(0.2f, 0.7f, 0.3f), px.toList())
    }

    @Test fun aMixedColorsSpillIsTakenFromBothItsChannels() {
        val yellow = ChromaKey(argb(0xFFD400)); val cyan = ChromaKey(argb(0x00C8C8)); val magenta = ChromaKey(argb(0xFF00FF))
        assertEquals(listOf(5, 3, 4), listOf(yellow, cyan, magenta).map { it.spillFrom })
        fun after(k: ChromaKey, vararg v: Float) = v.also { k.apply(it) }
        // 60 % of what the weaker of the two has over the third
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.62f, 0.52f, 0.4f), after(yellow, 0.8f, 0.7f, 0.4f), 1e-5f)
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.4f, 0.62f, 0.52f), after(cyan, 0.4f, 0.8f, 0.7f), 1e-5f)
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.62f, 0.4f, 0.52f), after(magenta, 0.8f, 0.4f, 0.7f), 1e-5f)
        // no cast of that color: unchanged
        org.junit.Assert.assertArrayEquals(floatArrayOf(0.2f, 0.3f, 0.9f), after(yellow, 0.2f, 0.3f, 0.9f), 0f)
    }

    /** The key as it was when only green and blue could be chosen. */
    private fun before(k: ChromaKey, rgb: FloatArray): Float {
        val (pb, pr) = ChromaKey.cbcr(rgb[0], rgb[1], rgb[2])
        val c = rgb(k.color)
        val (kcb, kcr) = ChromaKey.cbcr(c[0], c[1], c[2])
        val kk = max(kcb * kcb + kcr * kcr, 0.0025f)
        val along = (pb * kcb + pr * kcr) / kk
        val perp = sqrt((pb - along * kcb) * (pb - along * kcb) + (pr - along * kcr) * (pr - along * kcr)) / sqrt(kk)
        val t = ((perp / max(along, 0.2f) + max(0f, 0.6f - along) - k.tolerance) / (k.tolerance + k.softness + 1e-4f - k.tolerance)).coerceIn(0f, 1f)
        val i = if (k.color == ChromaKey.GREEN) 1 else 2
        val lim = if (i == 1) max(rgb[0], rgb[2]) else max(rgb[0], rgb[1])
        rgb[i] = rgb[i] + (min(rgb[i], lim) - rgb[i]) * k.spill
        return t * t * (3f - 2f * t)
    }

    @Test fun greenAndBlueKeyExactlyAsBefore() {
        for (k in listOf(ChromaKey(), ChromaKey(ChromaKey.BLUE), ChromaKey(tolerance = 0.2f, softness = 0.4f, spill = 1f)))
            for (r in 0..8) for (g in 0..8) for (b in 0..8) {
                val new = floatArrayOf(r / 8f, g / 8f, b / 8f); val old = new.copyOf()
                assertEquals("$r $g $b", before(k, old), k.apply(new), 1e-5f)
                org.junit.Assert.assertArrayEquals("$r $g $b", old, new, 1e-6f)
            }
    }

    @Test fun anyColorIsSavedAndOldProjectsOpenAsTheyWere() {
        val g = ClipGrade(layer = LayerFx(ChromaKey(argb(0xE07A12), 0.4f, 0.2f, 0.5f)))
        assertEquals(g.layer, ClipGrade.fromJson(JSONObject(g.toJson().toString())).layer)
        // as projects have it since the green screen came (the color a signed number), and without values: the defaults
        assertEquals(ChromaKey(ChromaKey.GREEN, 0.35f, 0.15f, 0.6f), ChromaKey.fromJson(JSONObject("""{"color":-16731840,"tol":0.35,"soft":0.15,"spill":0.6}""")))
        assertEquals(ChromaKey(ChromaKey.BLUE), ChromaKey.fromJson(JSONObject("""{"color":-16758853}""")))
        assertEquals(ChromaKey(), ChromaKey.fromJson(JSONObject("{}")))
    }

    @Test fun thePreviewsAlphaAndTheExportUseTheChosenColor() {
        val fx = LayerFx(ChromaKey(argb(0xFF00FF)))
        // the paused picture's alpha: magenta gone, green (the ready-made key) kept
        val bmp = android.graphics.Bitmap.createBitmap(intArrayOf(argb(0xFF00FF), argb(0x00B140)), 2, 1, android.graphics.Bitmap.Config.ARGB_8888)
        val a = LayerAlpha.make(fx, bmp.asImageBitmap()).asAndroidBitmap()
        assertEquals(0, a.getPixel(0, 0) ushr 24); assertEquals(255, a.getPixel(1, 0) ushr 24)
        // playback reads the live values: another color needs no rebuild
        assertEquals(LiveGrades.structureOf(ClipGrade(layer = LayerFx(ChromaKey()))), LiveGrades.structureOf(ClipGrade(layer = fx)))
        // the export's key pass has the color
        val s = Snapshot.parse(JSONObject(javaClass.classLoader!!.getResource("snapshot.json")!!.readText()))
        val c = CompositionBuilder.build(s, { Uri.parse("file:///media/$it.mp4") }, grades = mapOf(14L to ClipGrade(layer = fx)), output = ExportSettings())!!
        fun field(e: LayerFxEffect, n: String) = LayerFxEffect::class.java.getDeclaredField(n).apply { isAccessible = true }.get(e)
        val keys = c.sequences.flatMap { it.editedMediaItems }.flatMap { it.effects.videoEffects }.filterIsInstance<LayerFxEffect>().filter { field(it, "part") == LayerFxEffect.KEY }
        assertTrue(keys.isNotEmpty())
        for (k in keys) assertEquals(argb(0xFF00FF), (field(k, "fx") as LayerFx).key!!.color)
    }

    private var steps = 0
    private fun panel(gs: GradeState): EditorState {
        val st = EditorState().apply { props = FakeProps(); selected = 1L; inspecting = true }
        gs.history = { l, u, r -> steps++; st.recordSide(l, u, r) }
        rule.setContent { KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } } }
        rule.onNodeWithTag("propTab:key").performScrollTo().performClick(); rule.waitForIdle()
        return st
    }

    @Test fun anyColorIsChosenInThePanelAndUndone() {
        val gs = GradeState()
        val st = panel(gs)
        fun key() = gs.of(1L).layer?.key
        rule.onNodeWithTag("key:off").assertIsSelected()
        rule.onNodeWithTag("key:blue").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:blue").assertIsSelected()
        rule.onNodeWithTag("keyColor:hex").assertDoesNotExist()
        // the picker opens on the color there is: nothing changed yet
        rule.onNodeWithTag("key:own").performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:own").assertIsSelected(); rule.onNodeWithTag("key:blue").assertIsNotSelected()
        assertEquals(1, steps); assertEquals(ChromaKey.BLUE, key()!!.color)
        // a hex code: one step, opaque
        rule.onNodeWithTag("keyColor:hex").performScrollTo().performTextReplacement("#ff00ff"); rule.waitForIdle()
        assertEquals(argb(0xFF00FF), key()!!.color); assertEquals(2, steps)
        // a drag shows live and is one step when it is let go
        val sv = rule.onNodeWithTag("keyColor:sv").performScrollTo()
        sv.performTouchInput { down(Offset(width * 0.9f, height * 0.1f)); for (i in 1..5) moveTo(Offset(width * (0.9f - 0.04f * i), height * 0.2f)) }
        rule.waitForIdle()
        assertEquals("not saved while dragged", argb(0xFF00FF), key()!!.color)
        assertNotEquals("shown live", argb(0xFF00FF), gs.shown(1L)!!.layer!!.key!!.color)
        sv.performTouchInput { up() }
        rule.waitForIdle()
        val dragged = key()!!.color
        assertNotEquals(argb(0xFF00FF), dragged); assertEquals(3, steps)
        rule.runOnIdle { st.undo() }
        assertEquals(argb(0xFF00FF), key()!!.color); assertEquals(argb(0xFF00FF), gs.shown(1L)!!.layer!!.key!!.color)
        rule.runOnIdle { st.redo() }
        assertEquals(dragged, key()!!.color)
        rule.runOnIdle { st.undo(); st.undo() }
        assertEquals(ChromaKey.BLUE, key()!!.color)
        // a ready-made color closes the picker
        rule.onNodeWithTag("key:green").performScrollTo().performClick(); rule.waitForIdle()
        rule.onNodeWithTag("key:green").assertIsSelected()
        rule.onNodeWithTag("keyColor:hex").assertDoesNotExist()
        assertEquals(ChromaKey(), key())
        rule.onNodeWithTag("key:off").performClick(); rule.waitForIdle()
        assertNull(key())
    }

    @Test fun aSavedColorShowsAndACancelledDragLeavesNothingLive() {
        val gs = GradeState()
        val saved = ChromaKey(argb(0xE01020), 0.42f, 0.1f, 0.3f)
        gs.set(1L, ClipGrade(layer = LayerFx(saved)))
        panel(gs)
        rule.onNodeWithTag("key:own").assertIsSelected()
        rule.onNodeWithTag("keyColor:hex").assertTextContains("E01020")
        rule.onNodeWithTag("keyColor:hue").performScrollTo().performTouchInput {
            down(Offset(width * 0.3f, height / 2f)); for (i in 1..5) moveTo(Offset(width * (0.3f + 0.05f * i), height / 2f)); cancel()
        }
        rule.waitForIdle()
        assertEquals(saved, gs.of(1L).layer!!.key); assertEquals(0, steps)
        assertNull("no live value left", gs.live)
        // another color keeps the clip's own values; one of the ready-made ones typed leaves the picker open
        rule.onNodeWithTag("keyColor:hex").performScrollTo().performTextReplacement("00B140"); rule.waitForIdle()
        assertEquals(saved.copy(color = ChromaKey.GREEN), gs.of(1L).layer!!.key)
        rule.onNodeWithTag("keyColor:hex").assertExists()
        rule.onNodeWithTag("key:neutral").assertDoesNotExist()
        rule.onNodeWithTag("keyColor:hex").performTextReplacement("FFFFFF"); rule.waitForIdle()
        rule.onNodeWithTag("key:neutral").assertExists()
    }
}
