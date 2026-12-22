package se.gendut.klipp

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.Look
import se.gendut.klipp.engine.LookOrder
import se.gendut.klipp.engine.LookPath
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc

/**
 * A15-F32: the timeline's look over stacked layers in the preview, in the export's order – the layers' own effects, the
 * composition, then the look once (then the matte, titles and captions). Android 13+ with the GPU path draws the look as
 * one screen effect over the whole stack; elsewhere (Android 10–12, or the GPU path unsupported/broken) the main player
 * applies it once and the stacked parts are shown only from their pre-rendered composite (made without the look) – never
 * with the look applied per layer (look(A)·(1−t)+look(B)·t instead of look(mix)).
 */
class LookOrderTest {
    private val look = Look(exposure = 0.5f, sat = 0.3f)

    @Test fun android10To12UseTheExportsOrder() {
        for (sdk in 29..32) for (stacked in listOf(true, false)) {
            val p = LookOrder.path(sdk, gpuSupported = false, gpuBroken = false, lookNeutral = false, stacked = stacked)
            assertEquals("sdk $sdk stacked $stacked", LookPath.RENDERED, p)
            assertEquals("no look per layer", Look.NONE, LookOrder.layerLook(p, look))
            assertEquals("once, after the composition, in the main player", look, LookOrder.playerLook(p, look))
            // the edit point layer is the bottom layer's own next clip (full frame, nothing below it shows): as the main player
            assertEquals(look, LookOrder.handoffLook(p, look))
            assertTrue(LookOrder.stackOnlyRendered(p))
        }
    }

    @Test fun android13WithTheGpuPathKeepsTheScreenEffect() {
        val p = LookOrder.path(33, gpuSupported = true, gpuBroken = false, lookNeutral = false, stacked = true)
        assertEquals(LookPath.SCREEN, p)
        assertEquals(Look.NONE, LookOrder.layerLook(p, look))
        assertEquals(Look.NONE, LookOrder.playerLook(p, look))
        assertEquals(Look.NONE, LookOrder.handoffLook(p, look))
        assertFalse(LookOrder.stackOnlyRendered(p))
        // nothing stacked: the main player's look is the whole picture's
        assertEquals(LookPath.MAIN, LookOrder.path(34, true, false, lookNeutral = false, stacked = false))
    }

    @Test fun android13WithoutTheGpuPathIsLikeAndroid10() {
        assertEquals(LookPath.RENDERED, LookOrder.path(33, gpuSupported = true, gpuBroken = true, lookNeutral = false, stacked = true))
        assertEquals(LookPath.RENDERED, LookOrder.path(35, gpuSupported = false, gpuBroken = false, lookNeutral = false, stacked = true))
    }

    @Test fun withoutALookTheLayersPlayLive() {
        val p = LookOrder.path(30, false, false, lookNeutral = true, stacked = true)
        assertEquals(LookPath.NONE, p)
        assertFalse(LookOrder.stackOnlyRendered(p))
    }

    // ------------------------------------------------------------------ the plan on the RENDERED path

    private var item = 1L
    private fun seg(a: Double, b: Double) = Seg(a, b - a, SegSrc.Media(item++, 10.0, 1.0), null)
    /** V2 at 2–6 s over V1 at 0–10 s, chunked at 0, 2, 4, 6, 10. */
    private val plan = LayerPlan(1920, 1080, 10.0, listOf(Layer("V2", listOf(seg(2.0, 6.0))), Layer("V1", listOf(seg(0.0, 10.0)))))
    private val chunks = listOf(
        RenderCache.Chunk(0.0, 2.0, "a", false), RenderCache.Chunk(2.0, 4.0, "b", true),
        RenderCache.Chunk(4.0, 6.0, "c", true), RenderCache.Chunk(6.0, 10.0, "d", false),
    )
    private val ready = { c: RenderCache.Chunk -> c.hash == "b" }

    @Test fun stackedPartsAreShownOnlyFromTheirRender() {
        val p = RenderCache.playPlan(plan, chunks, emptyList(), 30.0, ready, stackOnlyRendered = true)
        // 2–4 plays the rendered composite in the bottom layer (the main player's look goes over it once); 4–6 has no
        // upper layer until its render is there – never the layer with a look of its own
        assertEquals(1, p.layers.size)
        assertEquals(listOf(2.0..4.0), p.rendered)
        // what still waits for its render (said on the monitor)
        assertEquals(listOf(4.0..6.0), RenderCache.waitingStacks(plan, chunks, emptyList(), 30.0, ready))
        // and what the renders are made for: every stretch with an upper layer
        assertEquals(listOf(2.0..6.0), RenderCache.stackWindows(plan))
    }

    @Test fun withTheScreenEffectOrNoLookTheUpperLayerPlaysLive() {
        val p = RenderCache.playPlan(plan, chunks, emptyList(), 30.0, ready, stackOnlyRendered = false)
        assertEquals(2, p.layers.size)
        assertEquals(1, p.layers.first().segs.size)
        // (taken up after the rendered piece: begun inside the slot before, its source along with it – StackCover.pinReturns)
        val up = p.layers.first().segs.single()
        assertTrue("${up.start}", up.start < 4.0 && up.start > 4.0 - 1 / 30.0)
        assertEquals(10.0 + (up.start - 2.0), (up.src as SegSrc.Media).srcIn, 1e-9)
    }
}

/** A15-F32 on an Android 11 phone (API 30): the export's order is chosen and said. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class LookOrderApi30Test {
    @get:Rule val rule = createComposeRule()

    @Test fun theLookGoesAfterTheLayersFromTheirRender() {
        val p = LookOrder.current(lookNeutral = false, stacked = true)
        assertEquals(LookPath.RENDERED, p)
        assertEquals(Look.NONE, LookOrder.layerLook(p, Look(exposure = 1f)))
        rule.setContent { LookStack(p, Look(exposure = 1f)) {} }
        rule.onNodeWithTag("lookAfterLayers").assertExists()
        rule.onNodeWithTag("wholeLook").assertDoesNotExist()
    }
}

/** A15-F32 on Android 13 (API 33) with the GPU path: the screen effect over the whole stack, as before. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LookOrderApi33Test {
    @get:Rule val rule = createComposeRule()

    @Test fun theLookIsOneScreenEffectOverTheStack() {
        // (Robolectric's own fingerprint turns the GPU path off: a phone's)
        org.robolectric.shadows.ShadowBuild.setFingerprint("google/phone/phone:13/TQ1A/1:user/release-keys")
        try {
            assertTrue(se.gendut.klipp.engine.GpuGrade.supported)
            val p = LookOrder.current(lookNeutral = false, stacked = true)
            assertEquals(LookPath.SCREEN, p)
            rule.setContent { LookStack(p, Look(exposure = 1f)) {} }
            rule.onNodeWithTag("wholeLook").assertExists()
        } finally {
            org.robolectric.shadows.ShadowBuild.reset()
        }
    }

    @Test fun withoutTheGpuPathItIsTheRenderedOrder() {
        // Robolectric's fingerprint: GpuGrade unsupported
        assertFalse(se.gendut.klipp.engine.GpuGrade.supported)
        assertEquals(LookPath.RENDERED, LookOrder.current(lookNeutral = false, stacked = true))
    }
}
