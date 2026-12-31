package se.gendut.klipp

import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.*

class PictureSwitchTest {
    private fun layer(id: Long) = Layer("V$id", listOf(Seg(1.0, 2.0, SegSrc.Media(7, 0.0, 1.0),
        ClipSnap(id, 7, "clip", 1.0, 2.0, 0.0, 1.0, null))))
    private val flat = LayerPlan(640, 360, 4.0, listOf(layer(10)))
    private val stack = flat.copy(layers = (10L downTo 1L).map { layer(it) })

    @Test fun eitherDirectionEvenWhenClipsShareOneFile() {
        assertTrue(PictureSwitch.needed(flat, stack, 1.0, false))
        assertTrue(PictureSwitch.needed(stack, flat, 2.0, false))
        assertFalse(PictureSwitch.needed(stack, stack, 2.0, false))
        assertFalse(PictureSwitch.needed(flat, stack, 3.0, false))
        assertFalse(PictureSwitch.needed(null, stack, 2.0, true))
        assertTrue(PictureSwitch.needed(stack, stack, 2.0, true))
    }

    @Test fun anotherBlendKeepsTheTexture() {
        val blend = LayerFx(blend = BlendMode.DIFFERENCE)
        assertTrue(PictureSwitch.routeChanged(null, blend))
        assertTrue(PictureSwitch.routeChanged(blend, LayerFx()))
        assertFalse(PictureSwitch.routeChanged(blend, LayerFx(blend = BlendMode.SCREEN)))
        assertTrue(PictureSwitch.needed(stack, stack, 2.0, false) { it == 8L })
        assertFalse(PictureSwitch.needed(stack, stack, 3.0, false) { it == 8L })
    }

    @Test fun maskEdgesButNotSliderMoves() {
        val mask = LayerFx(mask = LayerMask())
        assertTrue(PictureSwitch.routeChanged(null, mask))
        assertTrue(PictureSwitch.routeChanged(mask, null))
        assertFalse(PictureSwitch.routeChanged(mask, LayerFx(mask = LayerMask(w = 0.3f))))
    }

    @Test fun titleMovesWithTheWholePicture() {
        val title = Overlay.Title(TextSnap("A", 32.0, null, null))
        val item = OverlayItem(1.0, 3.0, title, flat.layers.single().segs.single().clip)
        val titled = flat.copy(layers = listOf(layer(1)), overlays = listOf(item))
        assertTrue(PictureSwitch.needed(flat, titled, 2.0, false))
        assertTrue(PictureSwitch.needed(titled, flat, 2.0, false))
    }

    @Test fun allLayersMustStayReadyTogether() {
        val gate = PictureSwitch.Gate()
        repeat(2) { assertFalse(gate.done(30, true, true)) }
        assertFalse(gate.done(70, true, false))
        assertFalse(gate.done(90, false, true))
        repeat(2) { assertFalse(gate.done(120, true, true)) }
        assertTrue(gate.done(170, true, true))
    }

    /** Three frames at 120 Hz are 17 ms: the buffers just submitted weren't on the screen yet. */
    @Test fun aFastDisplayWaitsAsLongAsASlowOne() {
        val gate = PictureSwitch.Gate()
        for (t in 0L..48L step 8) assertFalse("$t", gate.done(t, true, true))
        assertTrue(gate.done(56, true, true))
        // a slow one: never on fewer than three frames
        val slow = PictureSwitch.Gate()
        assertFalse(slow.done(0, true, true))
        assertFalse(slow.done(60, true, true))
        assertTrue(slow.done(120, true, true))
    }

    /** F0928: the second change was uncovered when the first one's time ran out. */
    @Test fun eachChangeGetsItsOwnTime() = runBlocking {
        var pending = true
        var applied = 0
        val end = PictureSwitch.settle({ pending }, { false }, limitMs = 400, apply = { applied++; pending = false }) {
            delay(250)
            if (applied == 1) pending = true // Normal pressed while Difference is on its way
            applied == 2
        }
        assertEquals(PictureSwitch.End.READY, end)
        assertEquals(2, applied)
    }

    @Test fun aChangeAsTheTimeRunsOutIsAppliedBehindTheOldPicture() = runBlocking {
        var pending = true
        var applied = 0
        val end = PictureSwitch.settle({ pending }, { false }, limitMs = 50, apply = { applied++; pending = false }) {
            if (applied == 1) { pending = true; delay(5000) }
            true
        }
        assertEquals(PictureSwitch.End.READY, end)
        assertEquals(2, applied)
    }

    @Test fun leaveOnScrubOrTimeout() = runBlocking {
        var pending = true
        assertEquals(PictureSwitch.End.TIMEOUT,
            PictureSwitch.settle({ pending }, { false }, limitMs = 30, apply = { pending = false }) { delay(5000); true })
        var moved = false
        assertEquals(PictureSwitch.End.MOVED, PictureSwitch.settle({ false }, { moved }, apply = {}) { moved = true; false })
        // already moved: nothing is applied here, the caller does it as it leaves
        var applied = false
        assertEquals(PictureSwitch.End.MOVED, PictureSwitch.settle({ true }, { true }, apply = { applied = true }) { true })
        assertFalse(applied)
    }

    /** F0928: copies slower than their 150 ms were begun again until the time was out, and the change had no stand-in. */
    @Test fun aSlowCopyOfTheOldPictureIsWaitedFor() = runBlocking {
        var asked = 0
        assertEquals("old", PictureSwitch.capture({ false }, limitMs = 5000) { asked++; delay(450); "old" })
        assertEquals(1, asked)
        // one that fails is asked for again, not for ever
        asked = 0
        assertEquals("old", PictureSwitch.capture({ false }, limitMs = 5000) { if (++asked < 3) null else "old" })
        asked = 0
        assertEquals(null, PictureSwitch.capture<String>({ false }, limitMs = 5000) { asked++; null })
        assertEquals(3, asked)
        assertEquals(null, PictureSwitch.capture({ false }, limitMs = 50) { delay(60_000); "late" })
    }

    @Test fun aScrubEndsTheWaitForTheOldPicture() = runBlocking {
        var moved = false
        var ended = false
        val got = kotlinx.coroutines.withTimeout(10_000) {
            PictureSwitch.capture({ moved }, limitMs = 60_000) {
                try { moved = true; delay(60_000); "late" } finally { ended = true }
            }
        }
        assertEquals(null, got)
        assertTrue(ended)
    }

    /** Only a window that hides the surface everywhere stands for the whole picture. */
    @Test fun aWindowWithAHoleNeedsTheSurfaceToo() {
        assertTrue(PictureSwitch.opaque(1080, 608) { _, _ -> 255 })
        assertFalse(PictureSwitch.opaque(1080, 608) { _, _ -> 0 })
        assertFalse(PictureSwitch.opaque(1080, 608) { x, _ -> if (x == 1079) 254 else 255 })
        assertFalse(PictureSwitch.opaque(1080, 608) { x, y -> if (x in 500..560 && y in 280..330) 0 else 255 })
        assertFalse(PictureSwitch.opaque(0, 608) { _, _ -> 255 })
    }

    /** The first press of a clip still in the main player is not held up by the pause meant for drags. */
    @Test fun onlyAClipsFirstBlendModeGoesAtOnce() {
        val difference = mapOf(101L to ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE)))
        assertTrue(PictureSwitch.firstBlend(101, emptyMap(), difference, emptySet()))
        assertTrue(PictureSwitch.firstBlend(101, difference, emptyMap(), emptySet()))
        // a layer already: drawn at once anyway
        assertFalse(PictureSwitch.firstBlend(101, emptyMap(), difference, setOf(101L)))
        // no blend modes on the screen (a project opening), another clip, or a slider
        assertFalse(PictureSwitch.firstBlend(null, emptyMap(), difference, emptySet()))
        assertFalse(PictureSwitch.firstBlend(100, emptyMap(), difference, emptySet()))
        assertFalse(PictureSwitch.firstBlend(101, emptyMap(), mapOf(101L to ClipGrade(listOf(GradeNode(1, sat = 0.2f)))), emptySet()))
    }

    private fun seg(id: Long, item: Long, start: Double, dur: Double, ramp: Ramp? = null, kf: Map<String, List<Kf>> = emptyMap(), scale: Double = 100.0) =
        Seg(start, dur, SegSrc.Media(item, 0.0, 1.0), ClipSnap(id, item, "c$id", start, dur, 0.0, 1.0, null, scale = scale, kf = kf), ramp)
    /** A photo (item 2) at 1–3 s and another (item 3) at 3–4 s, over a street (item 1). */
    private fun photos(photo: Seg = seg(101, 2, 1.0, 2.0), overlays: List<OverlayItem> = emptyList()) = LayerPlan(640, 360, 4.0,
        listOf(Layer("V2", listOf(photo, seg(102, 3, 3.0, 1.0))), Layer("V1", listOf(seg(100, 1, 0.0, 4.0)))), overlays)
    private fun same(plan: LayerPlan?, from: Double, to: Double, grade: ClipGrade? = null, size: StackCover.Picture? = StackCover.Picture(1280, 720)) =
        PictureSwitch.samePhoto(plan, from, to, { it != 1L }, { size }, { grade })

    /** F0928: paused and sought inside the photo while its layer was on its way – the street stood bare for 0.4 s. */
    @Test fun aSeekInsideTheSamePhotoKeepsTheOldPicture() {
        assertTrue(same(photos(), 1.2, 1.1))
        assertTrue(same(photos(), 1.1, 2.9))
        // played by the main player alone (before the change), too
        assertTrue(same(photos().let { it.copy(layers = it.layers.take(1)) }, 1.2, 1.1))
        assertTrue(same(photos(), 1.2, 1.1, ClipGrade(layer = LayerFx())))
    }

    @Test fun aSeekToAnotherPictureLetsTheOldOneGo() {
        assertFalse("another photo", same(photos(), 2.9, 3.1))
        assertFalse("the photo's end", same(photos(), 2.9, 3.0))
        assertFalse("before it", same(photos(), 1.1, 0.5))
        assertFalse("the moving street", same(photos(), 0.2, 0.5))
        assertFalse("no plan", same(null, 1.2, 1.1))
    }

    @Test fun aPhotoThatDoesNotMakeTheWholePictureLetsItGo() {
        assertFalse("blended", same(photos(), 1.2, 1.1, ClipGrade(layer = LayerFx(blend = BlendMode.DIFFERENCE))))
        assertFalse("masked", same(photos(), 1.2, 1.1, ClipGrade(layer = LayerFx(mask = LayerMask()))))
        assertFalse("size unknown", same(photos(), 1.2, 1.1, size = null))
        assertFalse("small", same(photos(seg(101, 2, 1.0, 2.0, scale = 50.0)), 1.2, 1.1))
        assertFalse("fading", same(photos(seg(101, 2, 1.0, 2.0, ramp = Ramp(1.0, 3.0, 0f, 1f))), 1.2, 1.1))
        val zoom = mapOf(KfKeys.SCALE to listOf(Kf(0, 1.0, listOf(100.0)), Kf(1, 3.0, listOf(150.0))))
        assertFalse("zooming", same(photos(seg(101, 2, 1.0, 2.0, kf = zoom)), 1.2, 1.1))
    }

    /** F0928: just imported, the street was still on the surface and was held up as the photo's own old picture. */
    @Test fun aPhotoNotYetDrawnHasNoOldPictureToHold() {
        fun shown(plan: LayerPlan, still: Boolean? = null, main: Boolean = false, layers: Boolean = false) =
            PictureSwitch.photoShown(plan, 1.2, still, main) { layers }
        val alone = photos().let { it.copy(layers = it.layers.take(1)) }
        assertFalse("the main player has the photo but only the street is drawn", shown(alone))
        assertTrue(shown(alone, main = true))
        // the photo is a layer: the street drawn below it proves nothing
        assertFalse(shown(photos(), main = true))
        assertTrue(shown(photos(), layers = true))
        // the preview's own picture lies over both, and decides
        assertTrue("its still is up: no wait for the players", shown(alone, still = true))
        assertFalse("a still of another picture", shown(alone, still = false, main = true, layers = true))
    }

    @Test fun theTitlesOverThePhotoMustBeTheSame() {
        val title = OverlayItem(1.15, 2.0, Overlay.Title(TextSnap("A", 32.0, null, null)))
        assertTrue(same(photos(overlays = listOf(title)), 1.2, 1.9))
        assertFalse(same(photos(overlays = listOf(title)), 1.2, 1.1))
    }

    /** F0928: paused, a surface that came after the prepare stayed black, and Difference over black looks like Normal. */
    @Test fun aSurfaceThatComesLateIsPreparedAgain() {
        val old = Any()
        val new = Any()
        assertTrue(PictureSwitch.lateSurface(old, new, true))
        assertTrue(PictureSwitch.lateSurface(null, new, true))
        assertFalse(PictureSwitch.lateSurface(old, new, false))
        assertFalse(PictureSwitch.lateSurface(new, new, true))
        assertFalse(PictureSwitch.lateSurface(old, null, false))
    }

    /** F0928: on a layer already apart the press is drawn at once; anywhere else the plan's blend stands until the change. */
    @Test fun aPressOnASeparateLayerIsDrawnBeforeTheRefresh() {
        val difference = LayerFx(blend = BlendMode.DIFFERENCE)
        assertEquals(BlendMode.DIFFERENCE, PictureSwitch.drawnBlend(null, difference, apart = true))
        assertEquals(BlendMode.SCREEN, PictureSwitch.drawnBlend(difference, LayerFx(blend = BlendMode.SCREEN), apart = true))
        // back to Normal: the grade is gone altogether
        assertEquals(null, PictureSwitch.drawnBlend(difference, null, apart = true))
        // still in the main player, or on its way out of it
        assertEquals(null, PictureSwitch.drawnBlend(null, difference, apart = false))
        assertEquals(BlendMode.DIFFERENCE, PictureSwitch.drawnBlend(difference, null, apart = false))
        // a mask that comes with it is another effect chain: both together, from the plan
        assertEquals(null, PictureSwitch.drawnBlend(null, difference.copy(mask = LayerMask()), apart = true))
    }

    /** F0928: a seek waiting for its frame is a place chosen; a finger, a drag or another place is not. */
    @Test fun aSeekThatHasLandedRestsAtItsPlace() {
        fun rests(scrubbing: Boolean = false, landing: Double? = null, drag: Double? = null, finger: Boolean = false) =
            PictureSwitch.rests(scrubbing, landing, drag, finger, 30.4)
        assertTrue(rests())
        assertTrue(rests(scrubbing = true, landing = 30.4))
        // (its still held after 700 ms: no longer scrubbing)
        assertTrue(rests(landing = 30.4))
        assertFalse(rests(scrubbing = true))
        assertFalse(rests(scrubbing = true, landing = 30.0))
        assertFalse(rests(landing = 30.0))
        assertFalse(rests(scrubbing = true, landing = 30.4, finger = true))
        assertFalse(rests(drag = 30.4))
    }

    @Test fun aBlendAloneKeepsTheLayersEffects() {
        val difference = LayerFx(blend = BlendMode.DIFFERENCE)
        assertEquals(PictureSwitch.effectStructure(null), PictureSwitch.effectStructure(ClipGrade(layer = difference)))
        assertEquals(PictureSwitch.effectStructure(ClipGrade()), PictureSwitch.effectStructure(ClipGrade(layer = difference)))
        val masked = LayerFx(mask = LayerMask())
        assertEquals(PictureSwitch.effectStructure(ClipGrade(layer = masked)),
            PictureSwitch.effectStructure(ClipGrade(layer = masked.copy(blend = BlendMode.DIFFERENCE))))
        assertNotEquals(PictureSwitch.effectStructure(null), PictureSwitch.effectStructure(ClipGrade(layer = masked)))
        assertNotEquals(PictureSwitch.effectStructure(null), PictureSwitch.effectStructure(ClipGrade(listOf(GradeNode(1, sat = 0.2f)), layer = difference)))
    }

    /** F0928: only a later part of the layer changed (a render taken in or no longer valid) – the picture shown stays. */
    @Test fun aLayerKeepsItsPictureWhenOnlyOtherSegmentsChange() {
        fun seg(id: Long, start: Double, dur: Double, srcIn: Double = 0.0, item: Long = 7) =
            Seg(start, dur, SegSrc.Media(item, srcIn, 1.0), ClipSnap(id, item, "c$id", 10.5, 5.0, 0.0, 1.0, null))
        val short = listOf(seg(1, 10.5, 1.17))
        val whole = listOf(seg(1, 10.5, 5.0))
        assertEquals(0, LayerKeep.index(short, listOf(0L), 0, whole, listOf(0L)))
        assertEquals(0, LayerKeep.index(whole, listOf(0L), 0, short, listOf(0L)))
        assertEquals("a segment before it came", 1, LayerKeep.index(short, listOf(0L), 0, listOf(seg(2, 2.0, 1.0)) + whole, listOf(0L, 0L)))
        assertEquals("another file", null, LayerKeep.index(short, listOf(0L), 0, listOf(seg(1, 10.5, 5.0, item = 8)), listOf(0L)))
        assertEquals("another place in it", null, LayerKeep.index(short, listOf(0L), 0, listOf(seg(1, 10.5, 5.0, srcIn = 1.0)), listOf(0L)))
        assertEquals("another start", null, LayerKeep.index(short, listOf(0L), 0, listOf(seg(1, 11.0, 5.0)), listOf(0L)))
        assertEquals("another lead", null, LayerKeep.index(short, listOf(0L), 0, whole, listOf(80L)))
        assertEquals("nothing on the surface", null, LayerKeep.index(short, listOf(0L), -1, whole, listOf(0L)))
    }

    private fun chunk() = seg(0, Long.MIN_VALUE, 1.0, 2.0).copy(clip = null)

    @Test fun renderedAgainstLiveDependsOnUpperLayer() {
        val rendered = flat.copy(layers = listOf(Layer("V1", listOf(chunk()))))
        val bottom = Layer("V1", listOf(seg(1, 1, 0.0, 4.0)))
        for ((start, expected) in listOf(1.0 to true, 3.0 to false)) {
            val live = flat.copy(layers = listOf(Layer("V2", listOf(seg(2, 2, start, 1.0))), bottom))
            assertEquals(expected, PictureSwitch.needed(rendered, live, 1.5, false))
            assertEquals(expected, PictureSwitch.needed(live, rendered, 1.5, false))
        }
    }

    @Test fun overlayUsesShownLimits() {
        val item = OverlayItem(1.0, 3.0, Overlay.Title(TextSnap("A", 32.0, null, null)),
            flat.layers.single().segs.single().clip, shownFrom = 1.5, shownTo = 2.5)
        val titled = flat.copy(layers = listOf(layer(1)), overlays = listOf(item))
        val from = item.shownFrom - OverlayItem.MARGIN
        val to = item.shownTo - OverlayItem.MARGIN
        for ((at, expected) in listOf(Math.nextDown(from) to false, from to true,
                                      Math.nextDown(to) to true, to to false)) {
            assertEquals("$at", expected, PictureSwitch.needed(flat, titled, at, false))
            assertEquals("$at", expected, PictureSwitch.needed(titled, flat, at, false))
        }
    }

    @Test fun blankAndEmptyHaveNoMovedClip() {
        val empty = flat.copy(layers = emptyList())
        val blank = flat.copy(layers = listOf(Layer("V1", listOf(chunk().copy(src = SegSrc.Media(7, 0.0, 1.0))))))
        assertFalse(PictureSwitch.needed(flat, null, 1.5, true))
        assertFalse(PictureSwitch.opaque(16, 0) { _, _ -> error("no pixels") })
        for (plan in listOf(empty, blank)) {
            assertFalse(PictureSwitch.needed(plan, stack, 1.5, false))
            assertFalse(PictureSwitch.needed(stack, plan, 1.5, false))
            assertFalse(same(plan, 1.2, 1.8))
        }
    }

    @Test fun splitPhotoRequiresBothPiecesToCover() {
        val first = seg(101, 2, 1.0, 1.0)
        val next = seg(101, 2, 2.0, 1.0).copy(src = SegSrc.Media(2, 1.0, 1.0))
        fun plan(second: Seg) = photos().let {
            it.copy(layers = listOf(Layer("V2", listOf(first, second)), it.layers.last()))
        }
        assertTrue(same(plan(next), 1.5, 2.5))
        assertFalse(same(plan(next.copy(src = SegSrc.Media(3, 0.0, 1.0))), 1.5, 2.5))
        assertFalse(same(plan(next.copy(clip = null)), 1.5, 2.5))
        val one = flat.copy(layers = listOf(Layer("V1", listOf(first))))
        assertFalse(same(one, 1.5, 2.5))
        assertFalse(same(one, 2.5, 1.5))
        val small = seg(101, 2, 2.0, 1.0, scale = 50.0).copy(src = next.src)
        assertFalse(same(plan(small), 1.5, 2.5))
    }

    @Test fun nullAndExplicitNormalBlend() {
        val normal = LayerFx(blend = BlendMode.NORMAL)
        val grade = mapOf(101L to ClipGrade(layer = normal))
        assertFalse(PictureSwitch.firstBlend(101L, emptyMap(), grade, emptySet()))
        assertFalse(PictureSwitch.routeChanged(normal, null))
        assertNull(PictureSwitch.drawnBlend(null, null, false))
        assertFalse(PictureSwitch.routeChanged(null, normal))
        assertNull(PictureSwitch.drawnBlend(normal, null, true))
    }

    @Test fun settleAsksAgainAfterFalse() {
        var calls = 0
        val end = runBlocking {
            PictureSwitch.settle({ false }, { false }, apply = { error("apply") },
                shown = { ++calls == 2 })
        }
        assertEquals(PictureSwitch.End.READY, end)
        assertEquals(2, calls)
    }

    @Test fun photoShownAsksLayersOnlyWhenNeeded() {
        val unused = { error("layersDrawn") }
        for (still in listOf(true, false))
            assertEquals(still, PictureSwitch.photoShown(photos(), 1.5, still, false, unused))
        // The upper layer has a gap here.
        val gap = photos(seg(101, 2, 1.0, 0.25))
        assertTrue(PictureSwitch.photoShown(gap, 1.5, null, true, unused))
    }
}
