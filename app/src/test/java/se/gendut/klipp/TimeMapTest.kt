package se.gendut.klipp

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import se.gendut.klipp.engine.ClipSnap
import se.gendut.klipp.engine.FillPlanner
import se.gendut.klipp.engine.FrameRateEffect
import se.gendut.klipp.engine.HoldPick
import se.gendut.klipp.engine.HoldPicks
import se.gendut.klipp.engine.HoldTarget
import se.gendut.klipp.engine.LayerPlanner
import se.gendut.klipp.engine.LiveCuts
import se.gendut.klipp.engine.MediaInfo
import se.gendut.klipp.engine.RenderCache
import se.gendut.klipp.engine.SegSrc
import se.gendut.klipp.engine.SequenceSnap
import se.gendut.klipp.engine.Snapshot
import se.gendut.klipp.engine.TimeMap
import se.gendut.klipp.engine.TrackSnap
import se.gendut.klipp.engine.TransitionSnap

/**
 * 526–527: the prototype that chooses frames at Klipp's item starts (TimeMap, off by default). Off it changes nothing; on,
 * only the frame CHOICE moves to the canonical time C = Kₙ + (τ − Sₙ) – per item, from that item's own mapping. 527: one
 * decision per plan for every path (scope, freeze frames' readiness), and a prototype run's first missing mapping,
 * conflict or broken assumption makes it invalid for good: none of its frames is passed on or decided, its file is not
 * published or installed, the preview is built again once in the baseline, other runs keep their own decision.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TimeMapTest {
    @After fun off() { TimeMap.off(); LiveCuts.oneRenderer = true }

    private val proto = TimeMap.Decision(true, "prototype")
    private fun playRun() = TimeMap.run("play", playback = true, proto)!!
    private fun exportRun(label: String = "export") = TimeMap.run(label, playback = false, proto)!!
    private fun planner(m: TimeMap.Item?) = FillPlanner(30.0, 0L, 2_066_667L, segStartUs = 1_066_667L, nominalUs = 16_667L, timeMap = m)

    // a one-layer timeline: clips of item 8 (a 30 fps video) back to back from 0
    private val file = android.net.Uri.parse("file:///media/8.mp4")
    private val uriOf: (Long) -> android.net.Uri? = { if (it == 8L) file else null }
    private fun media(kind: String = "movie", offline: Boolean = false) =
        MediaInfo(8, "a", "/media/8.mp4", 60.0, kind != "still", true, 1920, 1080, if (kind == "still") 0.0 else 30.0, null, null, offline = offline, kind = kind)
    private fun snap(vararg tracks: TrackSnap, duration: Double = 2.0, media: List<MediaInfo> = listOf(media())) =
        Snapshot(0.0, 30.0, false, false, media, SequenceSnap(1920, 1080, duration, tracks.toList(), emptyList()))
    private fun clip(id: Long, start: Double, dur: Double, hold: Double? = null, speed: Double = 1.0) =
        ClipSnap(id, 8, "a", start, dur, 0.5 + start, speed, null, hold = hold)
    private fun track(id: Long, vararg clips: ClipSnap, transitions: List<TransitionSnap> = emptyList(), enabled: Boolean = true) =
        TrackSnap(id, "V$id", false, false, clips.toList(), transitions = transitions, enabled = enabled)
    /** The decision as each path's plan makes it: the export's (with transitions) and the preview's (without). */
    private fun decisions(s: Snapshot, u: ((Long) -> android.net.Uri?)? = uriOf) =
        listOf(true, false).map { tr -> LayerPlanner.plan(s, tr, uriOf = u) { 60.0 }!!.timeMap }

    // 522's minimal case at 2×: two pieces of a 30 fps file at 2× (16 slots each), then a 60 fps file at 1×, all from 0.5 s.
    // The files' frame times as Media3 reads them (time base 1/15360: 512 and 256 ticks a frame).
    private val cfr = LongArray(120) { k -> k * 512L * 1_000_000L / 15360 }
    private val f60 = LongArray(240) { k -> k * 256L * 1_000_000L / 15360 }
    private val c = 499_000L                       // the clip start: in point 0.5 s less the 1 ms read ahead
    private val klipp = longArrayOf(0L, 533_333L, 1_066_667L)   // Klipp's item starts (the timeline's)
    private val media3 = longArrayOf(0L, 533_334L, 1_066_668L)  // Media3's (its rounded lengths summed; measured 525/526)
    private val speeds = doubleArrayOf(2.0, 2.0, 1.0)
    private val ends = longArrayOf(1_565_667L, 1_565_667L, 1_499_000L)

    /** Media3's time of a frame in its item: Math.round(media time / float speed), exact at 1×. */
    private fun local(s: Long, v: Double) = if (v == 1.0) s - c else Math.round((s - c).toDouble() / v.toFloat())

    /** Every frame of the three items in order: (item, file time, τ). */
    private fun frames(): List<Triple<Int, Long, Long>> = (0..2).flatMap { n ->
        (if (n < 2) cfr else f60).filter { it >= c && it < ends[n] }.map { s -> Triple(n, s, media3[n] + local(s, speeds[n])) }
    }

    /** The frame playback's rule puts on [slotUs] (preview: starts and nominal times as the trace showed them). */
    private fun shownAt(slotUs: Long, choice: (Triple<Int, Long, Long>) -> Long): Pair<Int, Long>? {
        val rule = FrameRateEffect.Streams(30.0, longArrayOf(533_333L, 1_066_667L), 0L, longArrayOf(16_667L, 16_667L, 0L), itemEnds = true)
        var at: Pair<Int, Long>? = null
        for (f in frames()) if (rule.next(f.third, choice(f)) == slotUs) at = f.first to f.second
        return at
    }

    @Test fun offTheChoiceIsTheFramesOwnTime() {
        // (the prototype's argument defaulting to the frame's own time: the rule is unchanged)
        val a = FrameRateEffect.Streams(30.0, longArrayOf(533_333L, 1_066_667L), 0L, longArrayOf(16_667L, 16_667L, 0L), itemEnds = true)
        val b = FrameRateEffect.Streams(30.0, longArrayOf(533_333L, 1_066_667L), 0L, longArrayOf(16_667L, 16_667L, 0L), itemEnds = true)
        for (f in frames()) assertEquals(a.next(f.third), b.next(f.third, f.third))
        // (switched off: no run, whatever the decision; on, the decision "off" gives none either)
        assertNull(TimeMap.run("play", playback = true, proto))
        TimeMap.on()
        assertNull(TimeMap.run("play", playback = true, TimeMap.Decision.OFF))
        assertTrue(LayerPlanner.plan(snap(track(1, clip(1, 0.0, 2.0)))) { 60.0 }!!.timeMap.prototype)
        TimeMap.off()
        assertEquals(TimeMap.Decision.OFF, LayerPlanner.plan(snap(track(1, clip(1, 0.0, 2.0)))) { 60.0 }!!.timeMap)
    }

    @Test fun theMinimalCaseAgreesWithTheFreezeFrameOnlyAtTheCanonicalTime() {
        val slot47 = 1_566_667L
        // today: Media3's start, 1 µs late, puts the 60 fps file's frame 59 on slot 47
        assertEquals(2 to f60[59], shownAt(slot47) { it.third })
        // the canonical time: frame 60
        val canon = shownAt(slot47) { (n, s, _) -> klipp[n] + local(s, speeds[n]) }
        assertEquals(2 to f60[60], canon)
        // the freeze frame put there (the piece before it from 0.5 s, from Klipp's start) holds the same frame – off and on
        val before = ClipSnap(12, 8, "n60", 1.0666666666666667, 0.5, 0.5, 1.0, null)
        val hold = ClipSnap(13, 8, "n60", 1.5666666666666667, 1.0, 1.0, 1.0, null, hold = 1.0)
        val samples = HoldTarget.Samples { _, _ -> HoldTarget.Read(f60, 0L, true) }
        for (m3 in listOf(false, true)) {
            val p = HoldPicks.forClip(30.0, listOf(before, hold), hold, m3) as HoldPick.Shown
            assertEquals(47L, p.slot)
            assertEquals(f60[60], HoldTarget.find(p, 1_000_000L, 500_000L, 16_667L, samples).us)
        }
    }

    @Test fun theFreezeFramesTagChangesOnlyWithThePrototype() {
        val before = ClipSnap(1, 8, "a", 0.0, 1.0, 0.5, 1.1, null)
        val hold = ClipSnap(2, 8, "a", 1.0, 1.0, 1.6, 1.1, null, hold = 1.6)
        val off = HoldPicks.forClip(30.0, listOf(before, hold), hold) as HoldPick.Shown
        val on = HoldPicks.forClip(30.0, listOf(before, hold), hold, media3Speed = true) as HoldPick.Shown
        assertFalse(off.tag.endsWith("/f"))
        assertEquals(off.tag + "/f", on.tag)
        // HoldPicks.of takes the plan's decision as it is given (the plan is where it is made)
        val s = se.gendut.klipp.engine.Snapshot(0.0, 30.0, false, false, emptyList(),
            se.gendut.klipp.engine.SequenceSnap(1920, 1080, 3.0, listOf(se.gendut.klipp.engine.TrackSnap(1, "V1", false, false, listOf(before, hold))), emptyList()))
        assertEquals(off, HoldPicks.of(s)[2L])
        assertEquals(on, HoldPicks.of(s, media3Speed = true)[2L])
    }

    @Test fun theFreezeFramesTimeTakesMedia3sFloatSpeed() {
        // a time in the piece where 1.1 as Media3's float rounds otherwise than as a double
        val v = 1.1
        val d = (1L..20_000_000L).first { Math.round(it / v) != Math.round(it.toDouble() / v.toFloat()) }
        val p = HoldPick.Shown(30.0, v, 0L, 1_000_000L, Long.MAX_VALUE, 500_000L, 60L)
        val ruleOff = HoldTarget.ShownRule(p, 500_000L, 0L)
        val ruleOn = HoldTarget.ShownRule(p.copy(media3Speed = true), 500_000L, 0L)
        val s = ruleOff.clipStart + d
        assertEquals(Math.round(d / v), ruleOff.tau(s) - ruleOff.tau(ruleOff.clipStart))
        assertEquals(Math.round(d.toDouble() / v.toFloat()), ruleOn.tau(s) - ruleOn.tau(ruleOn.clipStart))
        assertNotEquals(ruleOff.tau(s), ruleOn.tau(s))
    }

    @Test fun theScopeIsOneDecisionForEveryPath() {
        TimeMap.on()
        fun reason(s: Snapshot, u: ((Long) -> android.net.Uri?)? = uriOf): String {
            val d = decisions(s, u)
            assertEquals("the export's and the preview's plans decide alike", d[0], d[1])
            return d[0].reason
        }
        val a = clip(1, 0.0, 1.0); val b = clip(2, 1.0, 1.0)
        assertEquals("prototype", reason(snap(track(1, a, b))))
        assertTrue(reason(snap(track(1, a, clip(2, 1.5, 0.5)))).contains("an empty stretch at 1.000000"))
        assertTrue(reason(snap(track(1, a, b), duration = 2.5)).contains("(the end)"))
        assertTrue(reason(snap(track(1, a, b), media = listOf(media("still")))).contains("not a known video (still)"))
        assertTrue(reason(snap(track(1, a, b), media = emptyList())).contains("source is not known"))
        assertTrue(reason(snap(track(1, a, b), media = listOf(media(offline = true)))).contains("not resolved"))
        assertTrue(reason(snap(track(1, a, b.copy(reverse = true)))).contains("reversed"))
        // a second layer: out – hidden, it isn't in the picture
        assertTrue(reason(snap(track(1, a, b), track(2, clip(3, 0.0, 2.0)))).contains("more than one video layer"))
        assertEquals("prototype", reason(snap(track(1, a, b), track(2, clip(3, 0.0, 2.0), enabled = false))))
        // a transition between two clips adds a composition layer (the export's): out; a fade to black doesn't
        assertTrue(reason(snap(track(1, a, b, transitions = listOf(TransitionSnap(5, "cross", 0.8, 0.4, 1, 2)))))
            .contains("a transition between two clips"))
        assertEquals("prototype", reason(snap(track(1, a, b, transitions = listOf(TransitionSnap(6, "fade", 1.6, 0.4, 2, null))))))
        // the preview with more than one renderer has no item keys
        LiveCuts.oneRenderer = false
        assertTrue(reason(snap(track(1, a, b))).contains("more than one renderer"))
    }

    @Test fun hdrBesideAnSdrFreezeStaysBaselineThroughExportAliases() {
        TimeMap.on()
        val other = android.net.Uri.parse("file:///media/9.mp4")
        val copy = android.net.Uri.parse("file:///export-src/9.mp4")
        val s = snap(track(1, clip(1, 0.0, 1.0).copy(item = 9L), clip(2, 1.0, 1.0, hold = 1.5)),
            media = listOf(media(), media().copy(id = 9, path = "/media/9.mp4")))
        val perf = se.gendut.klipp.engine.Perf
        perf.hdrForTest(file, false)
        se.gendut.klipp.engine.ExportSources.aliasForTest(copy, other)
        try {
            for (kind in se.gendut.klipp.engine.VideoHdr.Kind.values()) {
                perf.hdrForTest(other, true, kind)
                val preview = decisions(s) { if (it == 9L) other else file }[1]
                val export = decisions(s) { if (it == 9L) copy else file }[0]
                assertEquals(preview, export)
                assertFalse(preview.prototype)
                assertTrue(preview.reason.contains("HDR clip"))
                assertTrue(preview.waiting.isEmpty())
            }
        } finally {
            perf.hdrForTest(file, null)
            perf.hdrForTest(other, null)
            se.gendut.klipp.engine.ExportSources.aliasForTest(copy, null)
        }
    }

    @Test fun freezeReadinessUsesTheSameFileAsTheHdrCheck() {
        TimeMap.on()
        val s = snap(track(1, clip(1, 0.0, 1.0), clip(2, 1.0, 1.0, hold = 1.5)))
        se.gendut.klipp.engine.Perf.hdrForTest(file, false)
        try {
            var queries = 0
            val d = TimeMap.decide(s, 1) { if (++queries == 1) file else null }
            assertEquals(file, d.waiting.single().uri)
            assertEquals(1, queries)
        } finally { se.gendut.klipp.engine.Perf.hdrForTest(file, null) }
    }

    @Test fun aFreezeFrameIsInScopeOnlyWhenItPlaysAsVideo() {
        TimeMap.on()
        val before = clip(1, 0.0, 1.0)
        val hold = clip(2, 1.0, 1.0, hold = 1.5)
        val s = snap(track(1, before, hold))
        // without the files the plan can't check it: out, with its reason – the picks stay the baseline's
        assertTrue(decisions(s, null)[0].reason.contains("freeze frames without the files"))
        // its source's HDR not known: out (an HDR source's freeze frame plays as a picture)
        se.gendut.klipp.engine.Perf.hdrForTest(file, null)
        assertTrue(decisions(s)[0].reason.contains("HDR is not known"))
        se.gendut.klipp.engine.Perf.hdrForTest(file, true)
        assertTrue(decisions(s)[0].reason.contains("an HDR clip beside a freeze frame"))
        // known SDR, its picture and video not made yet: baseline while it waits, the prototype's pick asked for
        se.gendut.klipp.engine.Perf.hdrForTest(file, false)
        try {
            val d = decisions(s)
            assertEquals(d[0], d[1])
            assertFalse(d[0].prototype)
            assertTrue(d[0].reason.startsWith("waiting"))
            val wanted = d[0].waiting.single()
            assertTrue(wanted.pick.tag.endsWith("/f"))
            // the plan's own pick is the baseline's (no "/f") – the same as the freeze frames' list for the export
            val plan = LayerPlanner.plan(s, uriOf = uriOf) { 60.0 }!!
            val st = plan.layers.single().segs.mapNotNull { it.src as? SegSrc.Still }.single()
            assertFalse(st.pick.tag.endsWith("/f"))
            val exportHolds = se.gendut.klipp.engine.FrameHolds.holdsOf(s, uriOf)
            assertEquals(listOf(st.pick), exportHolds.map { it.pick })
            // the preview's list also asks for the prototype's picture (so that it can start once it is made)
            val previewHolds = se.gendut.klipp.engine.FrameHolds.previewHoldsOf(s, uriOf)
            assertEquals(setOf(st.pick, wanted.pick), previewHolds.map { it.pick }.toSet())
            // the export reads its own copies of the sources: asked through a copy, the answer is the original's – the
            // same decision as the preview's (on the phone the export decided "waiting" while the preview played it)
            val copy = android.net.Uri.parse("file:///export-src/abc.mp4")
            se.gendut.klipp.engine.ExportSources.aliasForTest(copy, file)
            try {
                val viaCopy = LayerPlanner.plan(s, uriOf = { if (it == 8L) copy else null }) { 60.0 }!!.timeMap
                assertEquals(d[0], viaCopy)
                // (without the alias the copy's own answer would differ: its HDR isn't known)
                se.gendut.klipp.engine.ExportSources.aliasForTest(copy, null)
                assertNotEquals(d[0].reason, LayerPlanner.plan(s, uriOf = { if (it == 8L) copy else null }) { 60.0 }!!.timeMap.reason)
            } finally { se.gendut.klipp.engine.ExportSources.aliasForTest(copy, null) }
            // too long to play as video: out for good
            val long = snap(track(1, before, clip(2, 1.0, 1000.0, hold = 1.5)), duration = 1001.0)
            assertTrue(decisions(long)[0].reason.contains("too long"))
        } finally { se.gendut.klipp.engine.Perf.hdrForTest(file, null) }
    }

    @Test fun playbackMapsEachFrameByItsOwnEntryAndAMissEndsTheRun() {
        TimeMap.on()
        val run = playRun()
        val a = run.item(533_333L)!!
        // period 1 starts where Media3 put it: the canonical time moves by Kₙ − Sₙ
        assertEquals(533_334L, TimeMap.mediaStartUs(1, 533_334L))
        assertEquals(0L, TimeMap.mediaStartUs(0, -499_000L))
        run.put(533_834L, 7, 1, 1, a.n, a.startUs - 533_334L, 0L)
        run.put(567_167L, 7, 1, 1, a.n, a.startUs - 533_334L, 0L)
        assertEquals(533_833L, run.take(533_834L))
        // taken once: the same time again has no mapping – the run is invalid, the frame not passed on
        assertNull(run.take(533_834L))
        assertTrue(run.invalid!!.contains("no mapping for the frame at 533834"))
        // and nothing after it: a frame with its entry, a new report – none is passed on or registered
        assertNull(run.take(567_167L))
        run.put(600_500L, 7, 1, 1, a.n, 0L, 0L)
        assertNull(run.take(600_500L))
        assertEquals(1L, run.mapped)
        assertEquals(3L, run.dropped)
        assertEquals(2L, run.registered)
        assertEquals("invalid", run.status().getString("state"))
        // the first reason stays
        run.invalidate("later")
        assertTrue(run.invalid!!.contains("no mapping"))
    }

    @Test fun anInjectedMissMakesTheRunInvalidAtItsFrame() {
        TimeMap.on()
        TimeMap.inject(TimeMap.Inject("miss", "play", 2))
        // (the hook is the next prototype run's of its label: an export's run doesn't take it)
        exportRun()
        val run = playRun()
        run.put(100L, 7, 1, 0, 0, 0L, 0L)
        run.put(200L, 7, 1, 0, 0, 0L, 0L)   // dropped by the hook: never registered
        run.put(300L, 7, 1, 0, 0, 0L, 0L)
        assertEquals(100L, run.take(100L))
        assertNull(run.take(200L))
        assertTrue(run.invalid!!.contains("no mapping for the frame at 200"))
        assertNull(run.take(300L))
        assertTrue(TimeMap.baselineAfter!!.contains("play#${run.id}"))
        // new plans are baseline, with the reason
        val d = decisions(snap(track(1, clip(1, 0.0, 2.0))))[0]
        assertFalse(d.prototype)
        assertTrue(d.reason.startsWith("baseline after an invalid attempt"))
    }

    @Test fun theHookCanArmTheRunAlreadyPlaying() {
        TimeMap.on()
        val run = playRun()
        for (t in 1L..5L) run.put(t * 100, 7, 1, 0, 0, 0L, 0L)
        // two frames from now: the 7th registration
        TimeMap.inject(TimeMap.Inject("miss", "play", 2, current = true))
        run.put(600L, 7, 1, 0, 0, 0L, 0L)
        run.put(700L, 7, 1, 0, 0, 0L, 0L)
        // (the same buffer reported again while the sink waits: the injected miss stays a miss)
        run.put(700L, 7, 1, 0, 0, 0L, 0L)
        assertEquals(600L, run.take(600L))
        assertNull(run.take(700L))
        assertTrue(run.invalid!!.contains("no mapping for the frame at 700"))
        // a baseline run can't be armed
        val base = TimeMap.run("play", playback = true, TimeMap.Decision(false, "x"))!!
        try { base.arm(TimeMap.Inject("miss", "play", 1)); fail("armed a baseline run") } catch (_: IllegalArgumentException) {}
    }

    @Test fun aConflictMakesTheRunInvalidInjectedOrReal() {
        TimeMap.on()
        TimeMap.inject(TimeMap.Inject("conflict", "play", 1))
        val injected = playRun()
        injected.put(100L, 7, 1, 0, 0, 0L, 0L)
        assertTrue(injected.invalid!!.contains("(injected)"))
        assertNull(injected.take(100L))
        TimeMap.on()
        val run = playRun()
        run.put(100L, 7, 1, 0, 0, 0L, 0L)
        run.put(100L, 7, 2, 0, 0, 0L, 0L)   // the same frame offered again (another reset count): the same mapping, fine
        assertNull(run.invalid)
        run.put(100L, 7, 2, 1, 1, -1L, 0L)
        assertTrue(run.invalid!!.contains("another item or offset"))
        assertNull(run.take(100L))
    }

    @Test fun graphStampSurvivesRendererChangesButCannotLagTheRule() {
        TimeMap.on()
        val run = playRun()
        val key = se.gendut.klipp.engine.PrerollDrop(0L).apply { timeMap = run.item(0L) }
        val sink = androidx.media3.transformer.KlippFrameTimes.sink!!
        // The player has already flushed seven times in earlier compositions.
        sink.onFrame(key, 1, 0, 7, 0, 0, 100)
        assertEquals(100L, run.take(100))
        run.onChainFlush()
        sink.onReset(1)
        sink.onFrame(key, 2, 0, 8, 0, 0, 100)
        assertEquals(100L, run.take(100))
        sink.onFrame(key, 2, 0, 8, 0, 0, 200)
        sink.onFrame(key, 1, 0, 7, 0, 0, 200)
        assertTrue(run.invalid!!.contains("graph generation 7"))
        assertNull(run.take(200))
        assertEquals(7L, run.status().getLong("graphBase"))
    }

    @Test fun aGraphFlushWithoutARuleFlushInvalidatesEvenAnIdenticalRetry() {
        TimeMap.on()
        val run = playRun()
        run.put(100, 1, 0, 0, 0, 0, 0)
        run.put(100, 1, 0, 0, 0, 0, 1)
        assertTrue(run.invalid!!.contains("graph generation 1"))
        assertNull(run.take(100))
        assertEquals(0L, run.mapped)
    }

    @Test fun noGraphCounterCannotStartAPrototypeMapping() {
        TimeMap.on()
        val run = playRun()
        run.put(100, 1, 0, 0, 0, 0, -1)
        assertTrue(run.invalid!!.contains("missing graph generation"))
        assertNull(run.take(100))
    }

    @Test fun theChainsFlushIsTheBoundaryOfAGeneration() {
        // Media3's order (see the class comment of TimeMap): a frame is reported and registered on the playback thread;
        // a seek's flush of the sink, on the same thread, waits for the chain's flush – the rule's own flush – before the
        // renderer's reset is reported and its new frames are
        TimeMap.on()
        val run = playRun()
        run.put(100L, 7, 1, 0, 0, 5L, 0L)
        run.put(200L, 7, 1, 0, 0, 5L, 0L)
        assertEquals(105L, run.take(100L))
        // a seek: frame 200 was dropped by the flush, its entry with it
        run.onChainFlush()
        run.onRendererReset()
        assertEquals(1L, run.status().getLong("cleared"))
        // the frames read again after it map as before (the same τ, the same item and offset)
        run.put(200L, 7, 2, 0, 0, 5L, 1L)
        run.put(233L, 7, 2, 0, 0, 5L, 1L)
        assertEquals(205L, run.take(200L))
        assertEquals(238L, run.take(233L))
        // an extra flush without a seek (the decoder dropping to a keyframe), twice: the frame in between is gone with it
        run.put(266L, 7, 2, 0, 0, 5L, 1L)
        run.onChainFlush(); run.onChainFlush()
        run.put(300L, 7, 2, 0, 0, 5L, 3L)
        assertEquals(305L, run.take(300L))
        // a renderer disabled without a flush (another item's renderer takes over): its frames stay in the chain – and
        // their entries, as the next item's reported before the old program is released (the chain rebuilt at a change)
        run.put(333L, 7, 2, 0, 0, 5L, 3L)
        run.onRendererReset()
        run.put(366L, 8, 1, 1, 1, -4L, 3L)
        assertEquals(338L, run.take(333L))
        assertEquals(362L, run.take(366L))
        assertNull(run.invalid)
        // a frame from before a flush reaching the rule after it (Media3's order broken) is never decided on a mapping:
        // the run is invalid
        run.put(400L, 8, 1, 1, 1, -4L, 3L)
        run.onChainFlush()
        assertNull(run.take(400L))
        assertTrue(run.invalid!!.contains("no mapping for the frame at 400"))
    }

    @Test fun theSameTauWithAnotherItemAfterAFlushIsInvalid() {
        // (the assumption "the same τ is the same item and offset" is checked across the run, not trusted)
        TimeMap.on()
        val run = playRun()
        run.put(100L, 7, 1, 0, 0, 0L, 0L)
        run.onChainFlush()
        run.put(100L, 7, 2, 1, 1, 9L, 1L)
        assertTrue(run.invalid!!.contains("another item or offset"))
    }

    @Test fun aPreviewFailureLeavesARunningExportAlone() {
        TimeMap.on()
        val export = exportRun()
        val p = planner(export.item(1_066_667L)!!).also { it.onItemOffset(1_066_668L) }
        val play = playRun()
        p.next(1_067_668L)
        // the preview's run fails (here through the bridge's hook) while the export runs
        assertSame(play, TimeMap.invalidateLatest("play", "the bridge"))
        assertTrue(play.invalid!!.contains("the bridge (injected)"))
        assertNull(export.invalid)
        assertTrue(export.active)
        // the export goes on deciding on its own run, to its end, and may be published
        for (k in 1..20) p.next(1_067_668L + k * 16_667L)
        assertEquals(21L, export.mapped)
        assertNull(export.publishable())
        // only new plans are baseline
        assertFalse(decisions(snap(track(1, clip(1, 0.0, 2.0))))[0].prototype)
    }

    @Test fun thePreviewIsBuiltAgainOnceAndTheOldRunStaysInvalid() {
        TimeMap.on()
        val run = playRun()
        var told = 0
        run.whenInvalid { told++ }
        run.invalidate("first")
        run.invalidate("second")
        run.whenInvalid { told++ }
        assertEquals(1, told)
        assertTrue(run.invalid!!.contains("first"))
        // the rebuild: a new run, explicitly baseline, which maps nothing and can't be made invalid – no loop
        val d = decisions(snap(track(1, clip(1, 0.0, 2.0))))[0]
        val again = TimeMap.run("play", playback = true, d)!!
        assertFalse(again.prototype)
        assertTrue(again.id != run.id)
        assertEquals("baseline", again.status().getString("mode"))
        var toldAgain = 0
        again.whenInvalid { toldAgain++ }
        again.invalidate("never")
        assertNull(again.invalid)
        assertNull(again.item(0L))
        assertNull(again.take(100L))
        assertEquals(0, toldAgain)
        // the old run never comes back, also when the switch is set again (new runs map then)
        TimeMap.on()
        assertTrue(run.invalid != null && !run.active)
        assertTrue(decisions(snap(track(1, clip(1, 0.0, 2.0))))[0].prototype)
        // a listener set after the run is invalid is told at once
        val late = playRun()
        late.invalidate("before its owner")
        var lateTold = 0
        late.whenInvalid { lateTold++ }
        assertEquals(1, lateTold)
    }

    @Test fun theExportsFillChoosesAtTheCanonicalTimeAndKeepsTheFramesOwnForTheEffects() {
        TimeMap.on()
        val run = exportRun()
        val plain = planner(null)
        val mapped = planner(run.item(1_066_667L)!!).also { it.onItemOffset(1_066_668L) }
        val item2 = f60.filter { it >= c && it < ends[2] }
        var plainAt47: Long? = null; var mappedAt47: Long? = null
        for (s in item2) {
            val tau = 1_066_668L + local(s, 1.0)
            if (1_566_667L in plain.next(tau).toList()) plainAt47 = s
            val out = mapped.next(tau)
            if (1_566_667L in out.toList()) {
                mappedAt47 = s
                // the effects still get the frame's own time for the slot (sourceOf), not the canonical one
                assertEquals(tau, mapped.sourceOf(1_566_667L))
            }
        }
        assertEquals(f60[59], plainAt47)
        assertEquals(f60[60], mappedAt47)
        assertNull(run.invalid)
        assertEquals(item2.size.toLong(), run.mapped)
        assertNull(run.publishable())
    }

    private fun assertInvalid(f: () -> Unit): TimeMap.InvalidAttempt {
        try { f() } catch (e: TimeMap.InvalidAttempt) { return e }
        fail("expected an invalid attempt"); throw IllegalStateException()
    }

    @Test fun anExportItemWithoutItsOffsetFailsTheAttemptNeverRetried() {
        TimeMap.on()
        val run = exportRun()
        val p = planner(run.item(1_066_667L)!!)
        val e = assertInvalid { p.next(1_067_668L) }
        assertTrue(e.message!!.contains("no offset"))
        // every frame after it fails too – none is decided
        assertInvalid { p.next(1_084_335L) }
        // the export's attempts don't try again (another attempt would be the baseline's, saved as the prototype's)
        val wrapped = Result.failure<Unit>(RuntimeException("export", IllegalStateException("chain", e)))
        assertFalse(se.gendut.klipp.engine.ExportAttempts.retryable(wrapped))
        assertTrue(se.gendut.klipp.engine.ExportAttempts.retryable(Result.failure<Unit>(RuntimeException("encoder"))))
        assertTrue(run.publishable() is TimeMap.InvalidAttempt)
    }

    @Test fun anInjectedConflictInTheExportFailsAtItsFrame() {
        TimeMap.on()
        TimeMap.inject(TimeMap.Inject("conflict", "export", 3))
        val run = exportRun()
        val p = planner(run.item(1_066_667L)!!).also { it.onItemOffset(1_066_668L) }
        p.next(1_067_668L); p.next(1_084_335L)
        assertInvalid { p.next(1_101_002L) }
        assertTrue(run.invalid!!.contains("two offsets for the export's frame 3 (injected)"))
        assertInvalid { p.next(1_117_669L) }
        // and two offsets told for one item: invalid as well
        TimeMap.on()
        val other = exportRun("render")
        val q = planner(other.item(1_066_667L)!!).also { it.onItemOffset(1_066_668L); it.onItemOffset(1_066_667L) }
        assertInvalid { q.next(1_067_668L) }
        assertTrue(other.invalid!!.contains("two offsets"))
    }

    @Test fun aRunMadeInvalidAfterItsLastFrameIsNeitherPublishedNorInstalled() {
        TimeMap.on()
        // an export near its end: every frame decided, then (the hook) invalid before the save – the check after the
        // encode refuses it, whatever the chain did
        TimeMap.inject(TimeMap.Inject("late", "export", 0))
        val run = exportRun()
        val p = planner(run.item(1_066_667L)!!).also { it.onItemOffset(1_066_668L) }
        for (k in 0..29) p.next(1_067_668L + k * 16_667L)
        assertNull(run.invalid)
        assertTrue(run.publishable() is TimeMap.InvalidAttempt)
        assertTrue(run.invalid!!.contains("before publishing"))
        // a part render (a pre-rendered piece) likewise – and a piece keyed under one decision is never installed from
        // a build under the other
        TimeMap.on()
        TimeMap.inject(TimeMap.Inject("late", "render", 0))
        val render = exportRun("render")
        assertTrue(render.publishable() is TimeMap.InvalidAttempt)
        val chunk = RenderCache.Chunk(0.0, 1.0, "k", false, timeMap = true)
        assertTrue(RenderCache.keyMatches(render, chunk))
        assertFalse(RenderCache.keyMatches(TimeMap.run("render", false, TimeMap.Decision(false, "baseline")), chunk))
        assertFalse(RenderCache.keyMatches(null, chunk))
        assertTrue(RenderCache.keyMatches(null, chunk.copy(timeMap = false)))
    }

    @Test fun thePiecesKeysHoldTheDecisionAndAreUnchangedOff() {
        val s = snap(track(1, clip(1, 0.0, 1.0), clip(2, 1.0, 1.0)))
        val off = LayerPlanner.plan(s, uriOf = uriOf) { 60.0 }!!
        val keysOff = RenderCache.chunks(off, { null }, uriOf, 30.0, 1080)
        // (off: the plan as before 527 – its keys the same as a plan without the decision)
        assertEquals(keysOff.map { it.hash }, RenderCache.chunks(off.copy(timeMap = TimeMap.Decision.OFF), { null }, uriOf, 30.0, 1080).map { it.hash })
        TimeMap.on()
        val on = LayerPlanner.plan(s, uriOf = uriOf) { 60.0 }!!
        assertTrue(on.timeMap.prototype)
        val keysOn = RenderCache.chunks(on, { null }, uriOf, 30.0, 1080)
        assertEquals(keysOff.size, keysOn.size)
        for ((x, y) in keysOff.zip(keysOn)) { assertNotEquals(x.hash, y.hash); assertFalse(x.timeMap); assertTrue(y.timeMap) }
        // a baseline decision (switched on, out of scope) keys as off
        val baseline = on.copy(timeMap = TimeMap.Decision(false, "not supported: x"))
        assertEquals(keysOff.map { it.hash }, RenderCache.chunks(baseline, { null }, uriOf, 30.0, 1080).map { it.hash })
    }

    @Test fun theStatusIsTheSwitchsOwn() {
        TimeMap.on()
        playRun()
        assertEquals(1, TimeMap.status().getJSONArray("runs").length())
        TimeMap.off()
        assertEquals(0, TimeMap.status().getJSONArray("runs").length())
        assertNull(TimeMap.run("play", playback = true, proto))
        TimeMap.on()
        assertEquals(0, TimeMap.status().getJSONArray("runs").length())
        assertTrue(playRun().active)
    }
}
