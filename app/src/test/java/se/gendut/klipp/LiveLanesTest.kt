package se.gendut.klipp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import se.gendut.klipp.engine.Layer
import se.gendut.klipp.engine.LayerPlan
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.Seg
import se.gendut.klipp.engine.SegSrc

/**
 * More video tracks in playback: each upper layer is a player and a hardware decoder, so what live playback carries is
 * limited by the layers overlapping at a moment (RenderCache.LIVE_UPPER_LAYERS), not by the tracks. Up to that many upper
 * layers the plan stays as it was; beyond, tracks share players where they don't overlap, and where too many overlap the
 * span is pre-rendered (until then the top ones are left out).
 */
class LiveLanesTest {
    @Test fun wholeMillisecondTickKeepsTheIncomingFrameWhenPressingPlay() {
        for (fps in listOf(24.0, 25.0, 30.0, 50.0, 60.0, 120.0, 30000.0 / 1001, 24000.0 / 1001)) {
            for (i in 1..360) {
                val cut = i / fps
                val tick = Math.round(cut * 1000)
                val t = LayerSync.timelineSec(tick, fps)
                assertEquals(cut, t, 0.0000001)
                assertTrue(previewContains(t, cut, cut + 1))
                assertEquals(false, previewContains(t, 0.0, cut))
                assertEquals(false, previewContains(LayerSync.timelineSec(tick - 1, fps), cut, cut + 1))
                assertEquals((tick + 1) / 1000.0, LayerSync.timelineSec(tick + 1, fps), 0.0)
            }
        }
    }

    private var item = 1L
    private fun seg(a: Double, b: Double) = Seg(a, b - a, SegSrc.Media(item++, 10.0, 1.0), null)
    /** Layers top first (as LayerPlanner gives them), the bottom one last. */
    private fun plan(vararg layers: List<Seg>) = LayerPlan(1920, 1080, 60.0, layers.mapIndexed { i, s -> Layer("V${layers.size - i}", s) })
    private val live = RenderCache.LIVE_UPPER_LAYERS

    @Test fun theDefaultIsThreeLiveUpperLayers() {
        assertEquals(3, RenderCache.LIVE_UPPER_LAYERS)
    }

    @Test fun uptoTheLimitNothingChanges() {
        val p = plan(listOf(seg(0.0, 5.0)), listOf(seg(1.0, 4.0)), listOf(seg(2.0, 3.0)), listOf(seg(0.0, 60.0)))
        assertSame(p, RenderCache.liveLanes(p, live))
        assertTrue(RenderCache.overloadWindows(p, live).isEmpty())
    }

    @Test fun sixTracksUsedAtDifferentTimesShareFewPlayers() {
        // V2 … V6 each with a clip, one after the other with room between: one lane is enough
        val uppers = (0 until 5).map { k -> listOf(seg(k * 10.0, k * 10.0 + 5.0)) }.reversed()
        val base = listOf(seg(0.0, 60.0))
        val p = plan(*(uppers + listOf(base)).toTypedArray())
        assertTrue(RenderCache.overloadWindows(p, live).isEmpty())
        val l = RenderCache.liveLanes(p, live)
        assertEquals(2, l.layers.size)
        assertEquals(5, l.layers[0].segs.size)
        assertSame(base, l.layers.last().segs)
    }

    @Test fun higherTracksStayOnTop() {
        // V2..V5 overlap in pairs: V2 with V3 at 0–5, V4 with V5 at 10–15 (V5 over V4, V3 over V2)
        val v2 = seg(0.0, 5.0); val v3 = seg(1.0, 4.0); val v4 = seg(10.0, 15.0); val v5 = seg(11.0, 14.0)
        val p = plan(listOf(v5), listOf(v4), listOf(v3), listOf(v2), listOf(seg(0.0, 60.0)))
        val l = RenderCache.liveLanes(p, live)
        val uppers = l.layers.dropLast(1)
        assertTrue(uppers.size <= live)
        // lane of a segment (0 = top of the list = drawn last); higher track ⇒ drawn above
        fun laneOf(s: Seg) = uppers.indexOfFirst { l2 -> l2.segs.any { it.src == s.src } }
        assertTrue(laneOf(v3) < laneOf(v2))
        assertTrue(laneOf(v5) < laneOf(v4))
    }

    @Test fun tooManyAtOnceArePreRenderedAndTheTopOnesWaitForIt() {
        // five upper tracks: more than three at once from 2 to 3.5 s
        val ups = listOf(seg(0.0, 10.0), seg(1.0, 9.0), seg(2.0, 3.5), seg(2.0, 3.0), seg(2.5, 7.0)) // V2 … V6
        val p = plan(*(ups.reversed().map { listOf(it) } + listOf(listOf(seg(0.0, 60.0)))).toTypedArray())
        val w = RenderCache.overloadWindows(p, live)
        assertEquals(listOf(2.0..3.5), w.map { it.start..it.endInclusive })
        val l = RenderCache.liveLanes(p, live)
        val uppers = l.layers.dropLast(1)
        assertTrue(uppers.size <= live)
        // at no moment more than three upper segments live
        for (t in (0 until 120).map { it * 0.1 + 0.05 }) assertTrue("at $t", uppers.count { u -> u.segs.any { it.start <= t && it.end > t } } <= live)
        // outside the overloaded span the top track plays: V6 from 3.5 s on, its source following the cut
        val v6 = uppers.flatMap { it.segs }.filter { (it.src as SegSrc.Media).item == (ups[4].src as SegSrc.Media).item }
        assertEquals(1, v6.size)
        assertEquals(3.5, v6[0].start, 1e-9)
        assertEquals(11.0, (v6[0].src as SegSrc.Media).srcIn, 1e-9)
        // V5 lies wholly in the span: left out until it is rendered
        assertTrue(uppers.flatMap { it.segs }.none { (it.src as SegSrc.Media).item == (ups[3].src as SegSrc.Media).item })
    }

    @Test fun upperToBaseCutUsesOnePlayerWithOriginalTrimSpeedAndClipIds() {
        for (fps in listOf(24000.0 / 1001, 25.0, 30000.0 / 1001, 30.0, 50.0, 60.0, 120.0)) {
            val end = 339.0 / fps
            val clip = se.gendut.klipp.engine.ClipSnap(7, 1, "upper", 0.0, end, 2.0, 0.5, null)
            val a = seg(0.0, end).copy(src = SegSrc.Media(1, 2.0, 0.5), clip = clip)
            val b = seg(end, end + 4)
            val original = plan(listOf(a), listOf(b))
            val play = RenderCache.playPlan(original, emptyList(), emptyList(), fps)
            val layer = play.layers.single()
            assertEquals("V1", layer.name)
            assertSame(a, layer.at(end - 1 / fps))
            assertSame(b, layer.at(end))
            assertEquals(2, original.layers.size)
            assertSame(a, original.layers.first().segs.single())
        }
    }

    @Test fun overlappingAndNonAdjacentSegmentsRemainOnTheirTracks() {
        val a = seg(0.0, 11.3)
        val b = seg(11.3, 16.0)
        val fade = se.gendut.klipp.engine.Ramp(10.3, 11.3, 1f, 0f)
        for (p in listOf(
            plan(listOf(a), listOf(seg(10.0, 16.0))),
            plan(listOf(a.copy(ramp = fade)), listOf(b)),
        )) assertSame(p, RenderCache.playPlan(p, emptyList(), emptyList(), 30.0))
        // three tracks: the top one stays over the middle one; the middle one, with nothing under it, goes down (test 589)
        val middle = seg(1.0, 3.0)
        val three = RenderCache.playPlan(plan(listOf(a), listOf(middle), listOf(b)), emptyList(), emptyList(), 30.0)
        assertEquals(listOf(listOf(a), listOf(middle, b)), three.layers.map { it.segs })
    }

    /**
     * Test 589 (StackCover): an upper picture with nothing under it is the only one seen – the main player plays it, also
     * with a gap after it, beginning mid-clip, or as a freeze frame (before, only one ending where the bottom resumed).
     */
    @Test fun aLoneUpperPictureIsPlayedByTheMainPlayer() {
        val a = seg(0.0, 11.3)
        val b = seg(11.3, 16.0)
        for (p in listOf(
            plan(listOf(a), listOf(seg(11.3 + 1.0 / 30, 16.0))),
            plan(listOf(a.copy(cut = true)), listOf(b)),
            plan(listOf(a.copy(src = SegSrc.Still(1, 0.0))), listOf(b))
        )) {
            val play = RenderCache.playPlan(p, emptyList(), emptyList(), 30.0)
            assertEquals(1, play.layers.size)
            assertEquals(p.layers.flatMap { it.segs }.sortedBy { it.start }, play.layers.single().segs)
        }
    }

    @Test fun aSeparateStackLaterDoesNotPreventTheCutOrGetFlattened() {
        val upper = seg(0.0, 11.3)
        val stacked = seg(13.0, 14.0)
        val base = seg(11.3, 16.0)
        val p = plan(listOf(upper, stacked), listOf(base))
        val play = RenderCache.playPlan(p, emptyList(), emptyList(), 30.0)
        assertEquals(listOf(upper, base), play.layers.last().segs)
        assertEquals(listOf(stacked), play.layers.first().segs)
    }

    @Test fun customBlendStaysInTheUpperPlayer() {
        val clip = se.gendut.klipp.engine.ClipSnap(7, 1, "upper", 0.0, 11.3, 0.0, 1.0, null)
        val p = plan(listOf(seg(0.0, 11.3).copy(clip = clip)), listOf(seg(11.3, 16.0)))
        val grade = se.gendut.klipp.engine.ClipGrade(layer =
            se.gendut.klipp.engine.LayerFx(blend = se.gendut.klipp.engine.BlendMode.MULTIPLY))
        assertSame(p, RenderCache.playPlan(p, emptyList(), emptyList(), 30.0, gradeOf = { grade }))
    }

    /**
     * The main player shows a plan's last layer, the layers over it the others. Planned with the same grades each clip has
     * one player; with grades of two moments (a blend mode just set or taken off) it had two, or none – so both
     * plan with the main player's ([se.gendut.klipp.engine.ProgramPlayback.planGrades]).
     */
    @Test fun aClipHasOnePlayerOnlyWhenBothPlanWithTheSameGrades() {
        val clip = se.gendut.klipp.engine.ClipSnap(7, 1, "upper", 0.0, 11.3, 0.0, 1.0, null)
        val p = plan(listOf(seg(0.0, 11.3).copy(clip = clip)), listOf(seg(11.3, 16.0)))
        fun planned(l: se.gendut.klipp.engine.LayerFx?) =
            RenderCache.playPlan(p, emptyList(), emptyList(), 30.0, gradeOf = { id -> l?.takeIf { id == 7L }?.let { se.gendut.klipp.engine.ClipGrade(layer = it) } })
        fun players(main: se.gendut.klipp.engine.LayerFx?, over: se.gendut.klipp.engine.LayerFx?) =
            planned(main).layers.last().segs.count { it.clip?.id == 7L } + planned(over).layers.dropLast(1).sumOf { l -> l.segs.count { it.clip?.id == 7L } }
        val alpha = listOf(null, se.gendut.klipp.engine.LayerFx(mask = se.gendut.klipp.engine.LayerMask()),
            se.gendut.klipp.engine.LayerFx(crop = se.gendut.klipp.engine.LayerMask()), se.gendut.klipp.engine.LayerFx(key = se.gendut.klipp.engine.ChromaKey()))
        val blend = se.gendut.klipp.engine.LayerFx(blend = se.gendut.klipp.engine.BlendMode.MULTIPLY)
        for (l in alpha + blend) assertEquals("$l", 1, players(l, l))
        // a key, a mask or a crop over nothing never moves the clip: one player whatever each knows of it
        for (x in alpha) for (y in alpha) { assertEquals("$x, $y", 1, players(x, y)); assertEquals(1, planned(x).layers.size) }
        assertEquals("a blend mode just set", 2, players(null, blend))
        assertEquals("a blend mode just taken off", 0, players(blend, null))
    }

    @Test fun upperStartsAtBaseOutAndLaterOverlapsAnotherBaseClip() {
        val cut = 238 / 30.0
        val resume = 311 / 30.0
        val room = seg(cut, 12.2)
        val p = plan(listOf(room), listOf(seg(185 / 30.0, cut), seg(resume, 13.4666667)))
        val played = RenderCache.playPlan(p, emptyList(), emptyList(), 30.0)
        val gaps = CoveredCuts(played)
        assertSame(room, played.layers.first().segs.single())
        assertEquals(10366667L, gaps.endFor(room))
        assertEquals(false, gaps.contains(7933332))
        assertTrue(gaps.contains(7933333))
        assertTrue(gaps.contains(10366666))
        assertEquals(false, gaps.contains(10366667))
        assertEquals(false, gaps.contains(12200000))
        assertTrue(CoveredCuts(played) { false }.empty)
    }

    @Test fun noHoldOverAnActualGapOrARealBasePicture() {
        val base = listOf(seg(0.0, 3.0), seg(6.0, 9.0))
        assertTrue(CoveredCuts(plan(listOf(seg(3.0 + 1.0 / 30, 8.0)), base)).empty)
        assertTrue(CoveredCuts(plan(listOf(seg(2.0, 7.0)), base)).empty)
        assertTrue(CoveredCuts(plan(listOf(seg(3.0, 8.0)), listOf(seg(0.0, 3.0), seg(3.0, 9.0)))).empty)
        assertTrue(CoveredCuts(plan(base)).empty)
    }

    @Test fun thirdTrackNeverMasksAnInterveningLowerPicture() {
        val top = seg(2.0, 7.0)
        val low = seg(3.0, 6.0)
        val base = listOf(seg(0.0, 2.0), seg(5.0, 10.0))
        val gaps = CoveredCuts(plan(listOf(top), listOf(low), base))
        assertEquals(3000000L, gaps.endFor(top))
        assertTrue(gaps.contains(2999999))
        assertEquals(false, gaps.contains(3000000))
        assertTrue(CoveredCuts(plan(listOf(top), listOf(seg(1.0, 4.0)), base)).empty)
    }

    @Test fun clearStaleBaseOnlyAfterTheUpperBackdropWasSubmitted() {
        val p = plan(listOf(seg(2.0, 2.5), seg(5.0, 6.0)), listOf(seg(0.0, 2.0), seg(3.0, 5.0)))
        val gaps = CoveredCuts(p)
        assertEquals(false, gaps.shouldHold(1999999))
        assertTrue(gaps.shouldHold(2000000))
        val shown = requireNotNull(gaps.scheduleBackdrop(2500000))
        assertTrue(gaps.scheduleBackdrop(2500000) == null)
        assertTrue(gaps.shouldHold(2010000))
        shown.run()
        assertEquals(false, gaps.shouldHold(2033333))
        assertTrue(gaps.shouldHold(5000000))
        assertEquals(false, gaps.shouldHold(6000000))
        gaps.resetBackdrop()
        val replay = requireNotNull(gaps.scheduleBackdrop(2500000))
        shown.run()
        assertTrue(gaps.shouldHold(2000000))
        replay.run()
        assertEquals(false, gaps.shouldHold(2033333))
    }

    @Test fun multipleCutsReleaseAtUpperOutEvenWhenBaseRemainsEmpty() {
        val p = plan(listOf(seg(2.0, 2.5), seg(5.0, 6.0)), listOf(seg(0.0, 2.0), seg(3.0, 5.0)))
        val gaps = CoveredCuts(p)
        assertTrue(gaps.contains(2000000))
        assertEquals(false, gaps.contains(2500000))
        assertEquals(false, gaps.contains(4000000))
        assertTrue(gaps.contains(5000000))
        assertEquals(false, gaps.contains(6000000))
    }
}
