package se.gendut.klipp

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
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
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.MaskKey

/** The clip sheet's mask, key, blend and crop: what is saved, one undo step each, and what is let go of with the tool. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "sv-w411dp-h891dp-xxhdpi")
class EditsCoverageLayerPanelTest {
    @get:Rule val rule = createComposeRule()

    private val fake = FakeProps().apply { p = p.copy(clipStart = 0f, clipEnd = 8f) }
    private val gs = GradeState()
    private val st = EditorState().apply { props = fake; selected = 1L; inspecting = true; playhead = 4f }

    private fun layer() = gs.of(1L).layer

    private fun open(tab: String, start: LayerFx? = null) {
        if (start != null) gs.set(1L, ClipGrade(layer = start))
        gs.clipInfo = { id -> if (id == 1L) ColorClip(1L, "A003.mp4", 0f, 8f, null, 0.0, 0) else null }
        gs.history = { l, u, r -> st.recordSide(l, u, r) }
        rule.setContent {
            KlippTheme { CompositionLocalProvider(LocalGradeState provides gs) { Box(Modifier.fillMaxSize().background(K.Bg)) { PropertiesPanel(st) { } } } }
        }
        press("propTab:$tab")
    }

    private fun press(tag: String) { rule.onNodeWithTag(tag).performScrollTo().performClick(); rule.waitForIdle() }

    /** Drags a slider to [to] (a fraction of its track) and lets go there. */
    private fun drag(tag: String, to: Float) {
        rule.onNodeWithTag("prop:$tag").performScrollTo().performTouchInput {
            val from = if (to > 0.5f) 0.2f else 0.8f
            down(Offset(width * from, height / 2f))
            for (i in 1..10) moveTo(Offset(width * (from + (to - from) * i / 10f), height / 2f))
            up()
        }
        rule.waitForIdle()
    }

    private fun undo() { rule.runOnIdle { assertTrue(st.undo()) }; rule.waitForIdle() }
    private fun redo() { rule.runOnIdle { assertTrue(st.redo()) }; rule.waitForIdle() }

    @Test fun aMaskIsShapedInvertedAndTakenOffOneStepAtATime() {
        open("mask")
        rule.onNodeWithTag("mask:invert").assertDoesNotExist()
        assertNull(st.maskEdit)
        press("mask:rect")
        assertEquals(LayerMask(), layer()!!.mask)
        assertEquals("its handles are on the picture", 1L, st.maskEdit)
        press("mask:ellipse")
        press("mask:invert")
        val oval = LayerMask(shape = LayerMask.ELLIPSE, invert = true)
        assertEquals(oval, layer()!!.mask)
        press("mask:off")
        assertNull(layer())
        assertNull(st.maskEdit)
        assertEquals(4, st.undoCount)
        undo()
        assertEquals("the whole mask is back", oval, layer()!!.mask)
        rule.onNodeWithTag("mask:invert").assertExists()
        undo(); undo()
        assertEquals(LayerMask(), layer()!!.mask)
        redo()
        assertEquals(LayerMask(shape = LayerMask.ELLIPSE), layer()!!.mask)
    }

    @Test fun aMaskSliderShowsLiveAndSavesOnceWhenLetGo() {
        val saved = LayerMask(w = 0.4f, h = 0.3f)
        open("mask", LayerFx(mask = saved))
        val x = rule.onNodeWithTag("prop:maskX").performScrollTo()
        x.performTouchInput { down(Offset(width * 0.3f, height / 2f)); for (i in 1..5) moveTo(Offset(width * (0.3f + 0.1f * i), height / 2f)) }
        rule.waitForIdle()
        assertEquals("not saved while dragged", saved, layer()!!.mask)
        assertEquals("shown live", 0.8f, gs.shown(1L)!!.layer!!.mask!!.cx, 0.01f)
        assertEquals(0, st.undoCount)
        x.performTouchInput { up() }
        rule.waitForIdle()
        val m = layer()!!.mask!!
        assertEquals(0.8f, m.cx, 0.01f)
        assertEquals("only what was dragged", saved, m.copy(cx = saved.cx))
        assertEquals(1, st.undoCount)
        rule.mainClock.advanceTimeBy(1200); rule.waitForIdle()
        assertNull("the live value goes after a moment", gs.live)
        undo()
        assertEquals(saved, layer()!!.mask)
    }

    @Test fun anAnimatedMaskGetsAKeyframeAtThePlayhead() {
        val ends = listOf(MaskKey(0.0, 0.2f, 0.5f, 0.4f, 0.4f), MaskKey(8.0, 0.6f, 0.5f, 0.4f, 0.4f))
        open("mask", LayerFx(mask = LayerMask(keys = ends)))
        drag("maskX", 0.8f)
        val keys = layer()!!.mask!!.keys
        assertEquals(3, keys.size)
        assertEquals("the others stay", ends, listOf(keys.first(), keys.last()))
        assertEquals(4.0, keys[1].t, 1e-6)
        assertEquals(0.8f, keys[1].cx, 0.01f)
        assertEquals(0.4f, keys[1].w, 1e-4f)
        // the same place again changes that keyframe
        drag("maskX", 0.3f)
        assertEquals(3, layer()!!.mask!!.keys.size)
        assertEquals(0.3f, layer()!!.mask!!.keys[1].cx, 0.01f)
        undo(); undo()
        assertEquals(ends, layer()!!.mask!!.keys)
    }

    @Test fun theKeysSlidersKeepEachOthersValues() {
        open("key", LayerFx(key = ChromaKey()))
        drag("keyTol", 0.8f)
        drag("keySoft", 0.9f)
        drag("keySpill", 0.2f)
        val k = layer()!!.key!!
        assertEquals(0.8f, k.tolerance, 0.01f)
        assertEquals("its range ends at 60 %", 0.54f, k.softness, 0.01f)
        assertEquals(0.2f, k.spill, 0.01f)
        assertEquals(ChromaKey.GREEN, k.color)
        assertEquals(3, st.undoCount)
        undo(); undo(); undo()
        assertEquals(ChromaKey(), layer()!!.key)
    }

    @Test fun aColorWithoutAHueHasNoSpillToSet() {
        val white = ChromaKey(0xFFFFFFFF.toInt())
        open("key", LayerFx(key = white))
        rule.onNodeWithTag("prop:keySpill").performScrollTo().assertIsNotEnabled()
        drag("keySpill", 0.1f)
        assertEquals(white, layer()!!.key)
        assertEquals(0, st.undoCount)
    }

    @Test fun aBlendModeKeepsTheMaskAndNormalTakesOnlyItselfAway() {
        val mask = LayerMask(cx = 0.3f)
        open("blend", LayerFx(mask = mask))
        assertEquals(1L, st.blendOpen)
        press("blend:MULTIPLY"); press("blend:DIFFERENCE")
        assertEquals(LayerFx(mask = mask, blend = BlendMode.DIFFERENCE), layer())
        press("blend:NORMAL")
        assertEquals(LayerFx(mask = mask), layer())
        undo(); undo()
        assertEquals(BlendMode.MULTIPLY, layer()!!.blend)
        press("propTab:mask")
        assertNull("let go of with the tool", st.blendOpen)
        assertEquals(1L, st.maskEdit)
    }

    @Test fun aCropFormatIsCentredFilledAndReset() {
        open("crop")
        assertEquals(1L, st.cropEdit)
        rule.onNodeWithTag("crop:fill").assertDoesNotExist()
        // the picture's own format crops nothing: no step
        press("crop:16:9")
        assertNull(layer()); assertEquals(0, st.undoCount)
        press("crop:9:16")
        val w = (9f / 16f) / (16f / 9f)
        val c = layer()!!.crop!!
        assertEquals(w, c.w, 1e-4f); assertEquals(1f, c.h, 1e-4f)
        assertEquals(0.5f, c.cx, 1e-4f); assertEquals(0.5f, c.cy, 1e-4f)
        press("crop:fill")
        assertEquals("the crop's width fills the frame", 100f / w, fake.p.scale, 0.1f)
        assertEquals(960f, fake.p.x!!, 0.1f); assertEquals(540f, fake.p.y!!, 0.1f)
        press("crop:reset")
        assertNull(layer())
        rule.onNodeWithTag("crop:fill").assertDoesNotExist()
        undo()
        assertEquals(c, layer()!!.crop)
    }

    /** A crop chosen while the mask is being tracked: the crop is saved, the half-made track shown meanwhile isn't. */
    @Test fun aCropDuringATrackingSavesNoHalfTrack() {
        val mask = LayerMask(cx = 0.3f, w = 0.4f, h = 0.4f)
        open("crop", LayerFx(mask = mask))
        @Suppress("UNCHECKED_CAST")
        val target = MaskTrackService::class.java.getDeclaredField("target\$delegate").apply { isAccessible = true }
            .get(MaskTrackService) as androidx.compose.runtime.MutableState<Long?>
        try {
            rule.runOnIdle {
                target.value = 1L
                gs.setLive(1L, ClipGrade(layer = LayerFx(mask = mask.copy(keys = listOf(
                    MaskKey(0.0, 0.3f, 0.5f, 0.4f, 0.4f, tracked = true), MaskKey(1.0, 0.6f, 0.5f, 0.4f, 0.4f, tracked = true))))))
            }
            rule.waitForIdle()
            press("crop:9:16")
            assertNotNull(layer()!!.crop)
            assertEquals("the mask as it was saved", mask, layer()!!.mask)
        } finally {
            rule.runOnIdle { target.value = null }
        }
    }

    @Test fun aFeatherAloneIsACrop() {
        open("crop")
        drag("cropFeather", 0.6f)
        val c = layer()!!.crop!!
        assertEquals(0.3f, c.feather, 0.01f)
        assertEquals(1f, c.w, 1e-4f); assertEquals(1f, c.h, 1e-4f)
        drag("cropFeather", 0f)
        assertNull("the whole hard frame is no crop", layer())
        undo()
        assertNotNull(layer()!!.crop)
    }

    @Test fun lettingGoOfTheClipLetsGoOfItsHandlesButKeepsTheMask() {
        val mask = LayerMask(cx = 0.4f)
        open("mask", LayerFx(mask = mask))
        assertEquals(1L, st.maskEdit)
        rule.runOnIdle { st.clearSelection() }
        rule.waitForIdle()
        rule.onNodeWithTag("mask:off").assertDoesNotExist()
        assertNull(st.maskEdit)
        assertEquals(mask, layer()!!.mask)
        assertEquals(0, st.undoCount)
    }
}
