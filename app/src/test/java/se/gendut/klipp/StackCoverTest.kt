package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.BlendMode
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.Kf
import se.gendut.klipp.engine.KfKeys
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerFx
import se.gendut.klipp.engine.LayerMask
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.StackCover

/** Test 589: the preview plays only what can be seen – covered pictures out, a lone picture in the main player. */
class StackCoverTest {
    private val hd = StackCover.Picture(1920, 1080)
    private fun clip(id: Long, start: Double, dur: Double, item: Long = id, scale: Double = 100.0, opacity: Double = 100.0,
                     x: Double? = null, rotation: Double = 0.0, kf: Map<String, List<Kf>> = emptyMap()) =
        ClipSnap(id, item, "c$id", start, dur, 0.0, 1.0, null, x = x, scale = scale, rotation = rotation, opacity = opacity, kf = kf)
    private fun seg(c: ClipSnap, srcIn: Double = 0.0) = Seg(c.start, c.duration, SegSrc.Media(c.item, srcIn, 1.0), c)
    private fun plan(vararg layers: List<Seg>) = LayerPlan(1920, 1080, 30.0,
        layers.mapIndexed { i, s -> Layer("Video ${layers.size - i}", s) })
    private fun flat(p: LayerPlan, pic: (Long) -> StackCover.Picture? = { hd }, fx: (Long) -> LayerFx? = { null }) =
        StackCover.flatten(p, 30.0, pic, { id -> fx(id)?.let { se.gendut.klipp.engine.ClipGrade(layer = it) } })
    /** (to a tenth of a second: a clip taken up again begins inside the slot before, see pinAfter) */
    private fun spans(l: Layer) = l.segs.map { Triple(it.clip!!.id, Math.round(it.start * 10) / 10.0, Math.round(it.end * 10) / 10.0) }

    /** The user's case: V2 covers V1 – V1's picture is left out, V2 is played by the main player alone. */
    @Test fun aCoveringUpperClipIsPlayedAloneByTheMainPlayer() {
        val v2 = clip(2, 0.0, 25.0); val v1 = clip(1, 6.0, 30.0)
        val out = flat(plan(listOf(seg(v2)), listOf(seg(v1))))
        assertEquals(1, out.layers.size)
        // V2 for its whole length, V1 only after V2 ends – from its own second 19 on
        assertEquals(listOf(Triple(2L, 0.0, 25.0), Triple(1L, 25.0, 36.0)), spans(out.layers.single()))
        val rest = out.layers.single().segs[1]
        // taken up inside V2's last slot, its source along with it: every frame keeps its time
        assertTrue(rest.start > 25.0 - 1 / 30.0 && rest.start < 25.0)
        assertEquals(19.0 - (25.0 - rest.start), (rest.src as SegSrc.Media).srcIn, 1e-9)
        assertEquals(36.0, rest.end, 1e-9)
        assertEquals(rest.start, out.layers.single().segs[0].end, 1e-9)
        assertTrue("begins mid-clip", rest.cut)
    }

    /** Four tracks: the top full picture hides every one below it, whatever the track. */
    @Test fun theTopCoveringClipHidesEveryTrackBelow() {
        val v4 = clip(4, 2.0, 4.0); val v3 = clip(3, 0.0, 10.0, scale = 50.0); val v2 = clip(2, 0.0, 10.0); val v1 = clip(1, 0.0, 10.0)
        val out = flat(plan(listOf(seg(v4)), listOf(seg(v3)), listOf(seg(v2)), listOf(seg(v1))))
        // V3 is small (a picture in picture over V2): it stays a layer, but not while V4 covers it
        assertEquals(listOf(Triple(3L, 0.0, 2.0), Triple(3L, 6.0, 10.0)), spans(out.layers.first()))
        // the bottom: V2 around V4 (V1 is hidden all the time under V2), V4 itself in the middle
        assertEquals(listOf(Triple(2L, 0.0, 2.0), Triple(4L, 2.0, 6.0), Triple(2L, 6.0, 10.0)), spans(out.layers.last()))
        assertEquals(2, out.layers.size)
        // V3 comes back mid-clip after V4: begun inside the slot before, its in point along (its first slot's frame held)
        val back = out.layers.first().segs[1]
        assertTrue("${back.start}", back.start < 6.0 && back.start > 6.0 - 1 / 30.0 && back.cut)
        assertEquals(back.start, (back.src as SegSrc.Media).srcIn, 1e-9)
        assertEquals(10.0, back.end, 1e-9)
    }

    /** Anything that lets the picture below through keeps it: transparency, blend, mask, a turn, a small size, a move. */
    @Test fun aClipThatCanShowWhatIsBelowKeepsIt() {
        val v1 = clip(1, 0.0, 10.0)
        fun kept(top: ClipSnap, fx: LayerFx? = null, pic: StackCover.Picture? = hd) =
            flat(plan(listOf(seg(top)), listOf(seg(v1))), { if (it == top.item) pic else hd }, { if (it == top.id) fx else null }).layers.last().segs.any { it.clip!!.id == 1L }
        assertTrue(kept(clip(2, 0.0, 10.0, opacity = 99.0)))
        assertTrue(kept(clip(2, 0.0, 10.0), fx = LayerFx(blend = BlendMode.MULTIPLY)))
        assertTrue(kept(clip(2, 0.0, 10.0), fx = LayerFx(mask = LayerMask())))
        assertTrue(kept(clip(2, 0.0, 10.0, rotation = 5.0)))
        assertTrue(kept(clip(2, 0.0, 10.0, scale = 90.0)))
        assertTrue(kept(clip(2, 0.0, 10.0, x = 1100.0)))
        assertTrue(kept(clip(2, 0.0, 10.0, kf = mapOf(KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(100.0)), Kf(0, 5.0, listOf(0.0)))))))
        // a picture whose size isn't known yet, or that may be transparent (a PNG)
        assertTrue(kept(clip(2, 0.0, 10.0), pic = null))
        assertTrue(kept(clip(2, 0.0, 10.0), pic = hd.copy(mayHaveAlpha = true)))
        // a 4:3 picture fitted in 16:9 leaves bars: not covering – unless it is scaled up to fill
        assertTrue(kept(clip(2, 0.0, 10.0), pic = StackCover.Picture(1440, 1080)))
        assertFalse(kept(clip(2, 0.0, 10.0, scale = 134.0), pic = StackCover.Picture(1440, 1080)))
        // sound level keyframes change nothing in the picture
        assertFalse(kept(clip(2, 0.0, 10.0, kf = mapOf(KfKeys.LEVEL to listOf(Kf(0, 0.0, listOf(0.0)), Kf(0, 5.0, listOf(-10.0)))))))
    }

    /** A picture in picture over nothing: drawn over black by the main player just the same – but not a blend mode. */
    @Test fun aLonePictureInPictureMovesDownButABlendedOneStays() {
        val v2 = clip(2, 0.0, 4.0, scale = 50.0); val v1 = clip(1, 4.0, 4.0)
        assertEquals(1, flat(plan(listOf(seg(v2)), listOf(seg(v1)))).layers.size)
        val blended = flat(plan(listOf(seg(v2)), listOf(seg(v1))), fx = { if (it == 2L) LayerFx(blend = BlendMode.SCREEN) else null })
        assertEquals(2, blended.layers.size)
    }

    /** Nothing to leave out, nothing alone: the very plan comes back (no needless rebuild of the players). */
    @Test fun aPlanWithRealMixingComesBackAsItIs() {
        val p = plan(listOf(seg(clip(2, 0.0, 10.0, opacity = 50.0))), listOf(seg(clip(1, 0.0, 10.0))))
        assertSame(p, flat(p))
        val one = plan(listOf(seg(clip(1, 0.0, 10.0))))
        assertSame(one, flat(one))
    }

    /** A freeze frame keeps its frame when cut; pieces stay in order and never overlap. */
    @Test fun piecesKeepTheirSourceAndOrder() {
        val v2 = clip(2, 3.0, 2.0); val v1 = clip(1, 0.0, 10.0)
        val still = Seg(0.0, 10.0, SegSrc.Still(1, 4.5), v1)
        val out = flat(plan(listOf(seg(v2)), listOf(still)))
        val b = out.layers.single().segs
        assertEquals(listOf(0.0, 3.0, 5.0), b.map { it.start })
        assertTrue(b.zipWithNext().all { (a, c) -> a.end <= c.start + 1e-9 })
        assertEquals(SegSrc.Still(1, 4.5), b[2].src)
    }
}

/** Test 589: grades and pre-rendered pieces in the cover rule. */
/** Test 589, after the review: what almost covers keeps what is under it; fades, pieces and freeze frames. */
class StackCoverEdgeTest {
    private val hd = StackCover.Picture(1920, 1080)
    private fun clip(id: Long, start: Double, dur: Double, opacity: Double = 100.0, x: Double? = null, rotation: Double = 0.0) =
        ClipSnap(id, id, "c$id", start, dur, 0.0, 1.0, null, x = x, rotation = rotation, opacity = opacity)
    private fun seg(c: ClipSnap) = Seg(c.start, c.duration, SegSrc.Media(c.item, 0.0, 1.0), c)
    private fun plan(vararg layers: List<Seg>) = LayerPlan(1920, 1080, 30.0, layers.mapIndexed { i, s -> Layer("Video ${layers.size - i}", s) })
    private fun flat(p: LayerPlan, isChunk: (Long) -> Boolean = { false }) =
        StackCover.flatten(p, 30.0, { hd }, { null }, isChunk)

    @Test fun almostCoveringKeepsTheClipUnder() {
        for (top in listOf(clip(2, 0.0, 10.0, opacity = 99.95), clip(2, 0.0, 10.0, rotation = 0.005), clip(2, 0.0, 10.0, x = 960.4))) {
            val p = plan(listOf(seg(top)), listOf(seg(clip(1, 0.0, 10.0))))
            assertSame(p, flat(p))
        }
    }

    /** A fade to black on V1 0–4 s under a full-frame V2 1–3 s: V2 moves down and is not darkened. */
    @Test fun aFadeUnderACoveringClipStaysOnItsOwnPieces() {
        val v1 = seg(clip(1, 0.0, 4.0)).copy(ramp = se.gendut.klipp.engine.Ramp(0.0, 4.0, 1f, 0f))
        val out = flat(plan(listOf(seg(clip(2, 1.0, 2.0))), listOf(v1)))
        assertEquals(1, out.layers.size)
        val ramps = out.blackFades
        for (t in listOf(1.1, 2.0, 2.9)) assertTrue("V2 at $t", ramps.none { it.covers(t) })
        assertEquals(0.875f, ramps.first { it.covers(0.5) }.at(0.5), 1e-4f)
        assertEquals(0.125f, ramps.first { it.covers(3.5) }.at(3.5), 1e-4f)
    }

    /**
     * V2 covers V1 all along; a pre-rendered piece 5–10 s. After the piece V2 plays on in the main player, its first
     * frame pinned to the piece's last slot – and nothing of V1 (pinned before flattening, V1 was, and a sliver of it stayed).
     */
    @Test fun afterAPieceTheCoveringClipIsTheOneTakenUp() {
        val v2 = clip(2, 0.0, 20.0); val v1 = clip(1, 0.0, 20.0)
        val chunk = Seg(5.0, 5.0, SegSrc.Media(99, 0.0, 1.0), null)
        val v2a = seg(v2).copy(dur = 5.0); val v2b = seg(v2).copy(start = 10.0, dur = 10.0, src = SegSrc.Media(2, 10.0, 1.0))
        val v1a = seg(v1).copy(dur = 5.0); val v1b = seg(v1).copy(start = 10.0, dur = 10.0, src = SegSrc.Media(1, 10.0, 1.0))
        val out = flat(plan(listOf(v2a, v2b), listOf(v1a, chunk, v1b)), isChunk = { it == 99L })
        val base = out.layers.single().segs
        assertEquals(listOf(2L, 99L, 2L), base.map { it.src.item })
        assertTrue(base[2].start < 10.0 && base[2].start > 10.0 - 1 / 30.0)
        assertEquals(base[1].end, base[2].start, 1e-9)
        assertEquals(10.0 - (10.0 - base[2].start), (base[2].src as SegSrc.Media).srcIn, 1e-9)
    }

    /** A freeze frame's picture may not be made yet (playback leaves it out then): it never hides the clip under it. */
    @Test fun aFreezeFrameCoversNothing() {
        val hold = Seg(0.0, 3.0, SegSrc.Still(2, 1.0), clip(2, 0.0, 3.0))
        assertFalse(StackCover.covers(hold, 1920, 1080, hd, null))
        val p = plan(listOf(hold), listOf(seg(clip(1, 0.0, 10.0))))
        assertEquals(listOf(listOf(hold)), flat(p).layers.dropLast(1).map { it.segs })
    }

    /** One track and a pre-rendered piece 5–10 s, through playPlan: the clip after the piece is still pinned (review round 3). */
    @Test fun aLoneTrackIsStillPinnedAfterAPiece() {
        val v1 = Seg(0.0, 20.0, SegSrc.Media(1, 3.0, 1.0), null)
        val p = LayerPlan(1920, 1080, 30.0, listOf(Layer("V1", listOf(v1))))
        val play = se.gendut.klipp.engine.RenderCache.playPlan(p, listOf(se.gendut.klipp.engine.RenderCache.Chunk(5.0, 10.0, "5890a1b2c3d4", false)), emptyList(), 30.0, ready = { true })
        val segs = play.layers.single().segs
        assertEquals(3, segs.size)
        assertTrue(se.gendut.klipp.engine.RenderCache.isChunk(segs[1].src.item))
        assertTrue("pinned: ${segs[2].start}", segs[2].start < 10.0 && segs[2].start > 10.0 - 1 / 30.0)
        assertEquals(3.0 + segs[2].start, (segs[2].src as SegSrc.Media).srcIn, 1e-9)
    }

    /** A clip beginning at its file's first frame right after a piece keeps its start: there is no source before it. */
    @Test fun noSourceBeforeTheFileStart() {
        val piece = Seg(5.0, 5.0, SegSrc.Media(-5_000_000L, 0.0, 1.0), null)
        val next = Seg(10.0, 5.0, SegSrc.Media(1, 0.0, 1.0), null)
        val out = se.gendut.klipp.engine.RenderCache.liveAfterChunks(listOf(piece, next), listOf(piece), 30.0)
        assertSame(next, out[1])
    }

    /** A covering clip with an opacity channel at 100 % (liftable refuses it): the bottom is never left empty. */
    @Test fun aCoveringClipWithAnOpacityChannelGoesDown() {
        val top = ClipSnap(2, 2, "c2", 0.0, 10.0, 0.0, 1.0, null, kf = mapOf(KfKeys.OPACITY to listOf(Kf(0, 0.0, listOf(100.0)))))
        assertTrue(top.hasOpacity)
        val out = flat(plan(listOf(seg(top)), listOf(seg(clip(1, 0.0, 10.0)))))
        assertEquals(1, out.layers.size)
        assertEquals(listOf(2L), out.layers.single().segs.map { it.src.item })
    }

    @Test fun flatteningTwiceChangesNothingMore() {
        val p = plan(listOf(seg(clip(4, 2.0, 4.0))), listOf(seg(clip(3, 1.0, 8.0))), listOf(seg(clip(2, 0.0, 10.0))), listOf(seg(clip(1, 0.0, 12.0))))
        val once = flat(p)
        assertSame(once, flat(once))
    }
}

class StackCoverGradeTest {
    private fun clip(id: Long, start: Double, dur: Double) = ClipSnap(id, id, "c$id", start, dur, 0.0, 1.0, null)
    private fun seg(c: ClipSnap) = Seg(c.start, c.duration, SegSrc.Media(c.item, 0.0, 1.0), c)
    private val hd = StackCover.Picture(1920, 1080)

    /** Stabilization moves the picture and opens its edges: what is under it stays. */
    @Test fun aStabilizedClipCoversNothing() {
        val g = se.gendut.klipp.engine.ClipGrade(stab = se.gendut.klipp.engine.Stabilization(se.gendut.klipp.engine.WindowTrack(0.0, 0.04, FloatArray(4), FloatArray(4), FloatArray(4) { 1f }, FloatArray(4) { 1f }, smooth = 0f)))
        assertFalse(StackCover.covers(seg(clip(2, 0.0, 5.0)), 1920, 1080, hd, g))
        assertTrue(StackCover.covers(seg(clip(2, 0.0, 5.0)), 1920, 1080, hd, null))
    }

    /** A pre-rendered piece is the whole frame as composed: it covers; it isn't moved (it is the bottom's already). */
    @Test fun aRenderedPieceCovers() {
        val piece = Seg(0.0, 5.0, SegSrc.Media(-5, 0.0, 1.0), null)
        assertTrue(StackCover.covers(piece, 1920, 1080, hd, null))
        assertFalse(StackCover.liftable(piece, null) { true })
        assertTrue(StackCover.liftable(piece, null) { false })
    }

    /** Nothing covered and nothing alone: the plan is the same object (no rebuild). */
    @Test fun anUnchangedPlanIsTheSameObject() {
        val p = LayerPlan(1920, 1080, 10.0, listOf(Layer("Video 2", listOf(Seg(0.0, 5.0, SegSrc.Media(2, 0.0, 1.0), clip(2, 0.0, 5.0).copy(opacity = 50.0)))),
            Layer("Video 1", listOf(seg(clip(1, 0.0, 10.0))))))
        assertSame(p, StackCover.flatten(p, 30.0, { hd }, { null }))
    }
}

/** Test 590: a clip that covers only for a while (fades, a zoom that comes to rest); layers taken up after a rendered piece. */
class StackCoverPartlyTest {
    private val hd = StackCover.Picture(1920, 1080)
    private fun clip(id: Long, start: Double, dur: Double, kf: Map<String, List<Kf>> = emptyMap(), opacity: Double = 100.0) =
        ClipSnap(id, id, "c$id", start, dur, 0.0, 1.0, null, opacity = opacity, kf = kf)
    private fun seg(c: ClipSnap, ramp: se.gendut.klipp.engine.Ramp? = null) = Seg(c.start, c.duration, SegSrc.Media(c.item, c.sourceIn, 1.0), c, ramp)
    private fun plan(vararg layers: List<Seg>) = LayerPlan(1920, 1080, 30.0, layers.mapIndexed { i, s -> Layer("Video ${layers.size - i}", s) })
    private fun flat(p: LayerPlan, partial: Boolean = true) = StackCover.flatten(p, 30.0, { hd }, { null }, partial = partial)
    private fun keys(key: String, vararg k: Pair<Double, Double>) = mapOf(key to k.map { Kf(0, it.first, listOf(it.second)) })
    private fun spans(l: Layer) = l.segs.map { Triple(it.clip!!.id, Math.round(it.start * 1e3) / 1e3, Math.round(it.end * 1e3) / 1e3) }

    /** V2 comes in over the first 2 s: it stays whole in its own player, V1 is left out once it is hidden. */
    @Test fun afterAFadeInThePictureBelowIsLeftOut() {
        for (top in listOf(
            seg(clip(2, 0.0, 10.0, keys(KfKeys.OPACITY, 0.0 to 0.0, 2.0 to 100.0))),
            seg(clip(2, 0.0, 10.0, keys(KfKeys.SCALE, 0.0 to 50.0, 2.0 to 100.0))),
            seg(clip(2, 0.0, 10.0), se.gendut.klipp.engine.Ramp(0.0, 2.0, 0f, 1f)))) {
            val p = plan(listOf(top), listOf(seg(clip(1, 0.0, 12.0))))
            val out = flat(p)
            assertEquals(2, out.layers.size)
            assertSame("the covering clip is not cut", top, out.layers[0].segs.single())
            // V1 on until just after it is covered, and running again before V2 ends
            assertEquals(listOf(Triple(1L, 0.0, 2.1), Triple(1L, 9.5, 12.0)), spans(out.layers[1]))
            assertEquals(9.5, (out.layers[1].segs[1].src as SegSrc.Media).srcIn, 1e-9)
            assertSame(p, flat(p, partial = false))
        }
    }

    /** Equal keys are rest whatever comes around them; a move in the middle of it is not. */
    @Test fun onlyStretchesWhereNothingMoves() {
        val fade = keys(KfKeys.OPACITY, 0.0 to 0.0, 2.0 to 100.0, 10.0 to 100.0, 12.0 to 0.0)
        val v1 = listOf(seg(clip(1, 0.0, 12.0)))
        assertEquals(listOf(Triple(1L, 0.0, 2.1), Triple(1L, 9.5, 12.0)), spans(flat(plan(listOf(seg(clip(2, 0.0, 12.0, fade))), v1)).layers.last()))
        val move = fade + mapOf(KfKeys.POSITION to listOf(Kf(0, 5.0, listOf(960.0, 540.0)), Kf(0, 6.0, listOf(1000.0, 540.0)), Kf(0, 7.0, listOf(960.0, 540.0))))
        assertEquals(listOf(Triple(1L, 0.0, 2.1), Triple(1L, 4.5, 7.1), Triple(1L, 9.5, 12.0)), spans(flat(plan(listOf(seg(clip(2, 0.0, 12.0, move))), v1)).layers.last()))
        // at rest but not covering (80 %), or at rest for too short a while
        for (k in listOf(keys(KfKeys.SCALE, 0.0 to 50.0, 2.0 to 80.0), keys(KfKeys.OPACITY, 0.0 to 0.0, 10.6 to 100.0))) {
            val p = plan(listOf(seg(clip(2, 0.0, 12.0, k))), v1)
            assertSame(p, flat(p))
        }
    }

    /** V1 lies only where it is hidden: the main player isn't left without any picture. */
    @Test fun theBottomIsNeverLeftEmpty() {
        val p = plan(listOf(seg(clip(2, 0.0, 12.0, keys(KfKeys.OPACITY, 0.0 to 0.0, 2.0 to 100.0)))), listOf(seg(clip(1, 4.0, 3.0))))
        assertEquals(listOf(Triple(1L, 4.0, 7.0)), spans(flat(p).layers.last()))
    }

    /** The full stack: V3 fades in over V2 and V1 – both are left out meanwhile. */
    @Test fun everyTrackBelowIsLeftOut() {
        val out = flat(plan(listOf(seg(clip(3, 0.0, 10.0, keys(KfKeys.OPACITY, 0.0 to 0.0, 2.0 to 100.0)))), listOf(seg(clip(2, 0.0, 10.0, opacity = 50.0))), listOf(seg(clip(1, 0.0, 10.0)))))
        assertEquals(3, out.layers.size)
        // (V2 is an upper layer: begun inside the slot before)
        assertEquals(listOf(2.1, 10.0), out.layers[1].segs.map { it.end })
        assertEquals(9.5, out.layers[1].segs[1].start, 1 / 30.0)
        assertEquals(listOf(Triple(1L, 0.0, 2.1), Triple(1L, 9.5, 10.0)), spans(out.layers[2]))
    }

    /** A half-transparent V2 after a pre-rendered piece ending at 1.68 s (25 fps): its first frame may lie before the slot. */
    @Test fun anUpperLayerAfterAPieceBeginsInsideTheSlotBefore() {
        val p = plan(listOf(seg(clip(2, 0.0, 10.0, opacity = 50.0))), listOf(seg(clip(1, 0.0, 10.0))))
        val play = se.gendut.klipp.engine.RenderCache.playPlan(p, listOf(se.gendut.klipp.engine.RenderCache.Chunk(0.0, 1.68, "5890a1b2c3d5", false)), emptyList(), 25.0,
            ready = { true }, pictureOf = { hd })
        val s = play.layers.first().segs.single()
        // the 24 fps source's frame for that slot, 1.6667 s, is in it
        assertTrue("${s.start}", s.cut && s.start < 40 / 24.0 && s.start > 1.64)
        assertEquals(s.start, (s.src as SegSrc.Media).srcIn, 1e-9)
    }

    /** More upper tracks than players: the covering clip may be the one left out – then what is under it stays. */
    @Test fun withMoreTracksThanPlayersNothingIsLeftOutForAWhile() {
        fun pip(id: Long, a: Double, b: Double) = listOf(seg(clip(id, a, b - a).copy(scale = 40.0)))
        val p = plan(listOf(seg(clip(5, 6.0, 8.0, keys(KfKeys.OPACITY, 6.0 to 0.0, 7.0 to 100.0)))), pip(4, 4.0, 7.0), pip(3, 2.0, 5.0), pip(2, 0.0, 3.0), listOf(seg(clip(1, 0.0, 16.0))))
        val out = se.gendut.klipp.engine.RenderCache.playPlan(p, emptyList(), emptyList(), 30.0, pictureOf = { hd }, partial = true)
        assertTrue(out.layers.last().segs.any { it.start <= 10.0 && it.end > 10.0 })
    }

    /** Play is moved back only from an edge of the main player's own where a doubtful piece begins or ends. */
    @Test fun aStartIsMovedBackOnlyFromTheMainPlayersDoubtfulEdges() {
        val base = Layer("V1", listOf(seg(clip(1, 0.0, 4.0)), seg(clip(2, 4.0, 4.0)), seg(clip(3, 9.0, 4.0)), seg(clip(4, 13.0, 4.0))))
        val s = se.gendut.klipp.engine.Snapshot(0.0, 30.0, false, false, emptyList(), null)
        fun edges(d: (Long) -> Boolean) = se.gendut.klipp.engine.CutSeek.edgesOf(s, base, audio = false) { d(it.src.item) }.toList()
        assertEquals(emptyList<Double>(), edges { false })
        assertEquals(listOf(8.0, 9.0, 13.0), edges { it == 3L })
        assertEquals(listOf(4.0, 8.0, 9.0, 13.0, 17.0), edges { true })
    }

    /**
     * A 25 fps clip on 30 fps coming back when the clip over it ends, at every slot: the first slot shows what the
     * uncut clip shows there – also where that is a frame held from the slot before (test 592) – in both layers.
     */
    @Test fun aSlowerSourceComesBackOnTheFrameItHolds() {
        fun shown(from: Double, frames: List<Double>, cut: Boolean, slots: LongRange): Map<Long, Double> {
            val s = se.gendut.klipp.engine.SourceSampler(30.0)
            s.startSegment(Math.round(from * 1e6), 40_000, pinFirst = !cut)
            val out = HashMap<Long, Double>()
            for (f in frames) if (f >= from - 0.001) s.next(Math.round(f * 1e6))?.let { out.putIfAbsent(Math.round(it * 30 / 1e6), f) }
            // (a slot without a frame of its own holds the one before)
            var last: Double? = null
            return (0L..slots.last).mapNotNull { k -> out[k]?.let { last = it }; last?.let { k to it } }.toMap().filterKeys { it in slots }
        }
        val frames = (0..200).map { it * 0.04 }
        val whole = shown(0.0, frames, false, 0L..90L)
        var held = 0
        for (k in 60L..77L) {
            val end = k / 30.0
            val v1 = clip(1, 0.0, 6.0); val cover = clip(2, 1.0, end - 1.0)
            for (upper in listOf(false, true)) {
                val out = if (!upper) StackCover.flatten(plan(listOf(seg(cover)), listOf(seg(v1))), 30.0, { hd }, { null }, fpsOf = { if (it == 1L) 25.0 else 30.0 })
                    else StackCover.flatten(plan(listOf(seg(cover)), listOf(seg(v1.copy(opacity = 50.0))), listOf(seg(clip(3, 0.0, 6.0)))), 30.0, { hd }, { null }, fpsOf = { if (it == 1L) 25.0 else 30.0 })
                val back = out.layers.flatMap { it.segs }.last { it.clip!!.id == 1L }
                val got = shown(back.start, frames, back.cut, k..k + 6)
                for (j in k..k + 6) assertEquals("slot $j after a return at $k, upper=$upper", whole[j], got[j])
                assertEquals(back.start, (back.src as SegSrc.Media).srcIn, 1e-9)
                if (!back.cut) held++
                // the covering clip keeps its last slot
                assertTrue(back.start > (k - 1) / 30.0 + 0.001)
            }
        }
        assertTrue("some slots hold a frame: $held", held >= 6)
    }
}
